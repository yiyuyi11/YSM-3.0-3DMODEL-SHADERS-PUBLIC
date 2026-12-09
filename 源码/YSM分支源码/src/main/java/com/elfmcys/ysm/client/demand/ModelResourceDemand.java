package com.elfmcys.ysm.client.demand;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.model.resource.client.AcquireResult;
import com.elfmcys.ysm.model.resource.client.ResourceFailure;
import com.elfmcys.ysm.model.resource.client.ResourceLease;
import com.elfmcys.ysm.model.resource.client.ResourceRequest;
import com.elfmcys.ysm.model.resource.client.work.WorkPriority;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.function.LongSupplier;

/**
 * Advances one consumer's demand without waiting for its asynchronous acquisitions.
 *
 * <p>
 * <b>Retry:</b> nothing fails for good unless the resource owner calls the failure deterministic (broken content) or
 * the request itself is invalid. A transient failure (cancelled or stalled Flight, lost transfer, memory pressure, a
 * lease that is no longer current) is retried at the allowed level after 1, 2, 4, 8, 16 and then every 30 s; a Ready
 * result resets the backoff. A failed offline attempt (even a deterministic one, e.g. a damaged local chunk) also gets
 * one online recovery as soon as online work is allowed, without waiting for the backoff. {@link #failure()} keeps the
 * latest cause; {@link #retrying()} tells whether another attempt is scheduled.
 *
 * <p>
 * <b>Execution:</b> The demand owner serializes advance, inspection and close. A shared preparation does not merge this
 * consumer's lease or failure with another use.
 *
 * <p>
 * <b>Ownership:</b> This object owns every acquisition until advance returns its Ready lease. The receiving consumer
 * then owns closure. Readiness only transfers a retained use; the accepting receiver commits delivery. Closing the
 * demand cancels only untransferred interests; the resource owner terminates its own work and unadopted results.
 *
 * <p>
 * <b>Seam:</b> [independent demand reception](docs/architecture/model-management/demand/overview.md#用途准备与独立接收).
 */
public final class ModelResourceDemand implements AutoCloseable {
    public enum Mode {
        READY, OFFLINE, ONLINE
    }

    public interface Access {
        boolean permitsAcquisition(ResourceRequest request);

        /** Not permitted yet only because the server's model list is still being activated: the demand waits. */
        default boolean awaitsActivation(ResourceRequest request) {
            return false;
        }

        Optional<ResourceLease> findReady(ResourceRequest request);

        ResourceLease getOrStartOffline(ResourceRequest request, WorkPriority priority);

        ResourceLease getOrStart(ResourceRequest request, WorkPriority priority);
    }

    /** Delay before the first retry; each further transient failure doubles it up to {@link #MAX_RETRY_MILLIS}. */
    static final long FIRST_RETRY_MILLIS = 1_000;
    static final long MAX_RETRY_MILLIS = 30_000;
    private static final LongSupplier SYSTEM_MILLIS = () -> System.nanoTime() / 1_000_000L;

    private final Access access;
    private final ResourceRequest request;
    private final LongSupplier clock;
    private WorkPriority priority;
    private ResourceLease lease;
    private Mode attempted;
    /** The level whose lease just came back Missing; consumed by the same advance. */
    private Mode missed;
    private Throwable failure;
    private boolean finalFailure;
    private int transientFailures;
    private long retryAt;
    private boolean mayRetryOnline;
    private boolean onlineRecoveryAttempted;
    private boolean denied;
    private boolean closed;

    public ModelResourceDemand(Access access, ResourceRequest request) {
        this(access, request, WorkPriority.BACKGROUND);
    }

    public ModelResourceDemand(Access access, ResourceRequest request, WorkPriority priority) {
        this(access, request, priority, SYSTEM_MILLIS);
    }

    /**
     * @param clock milliseconds on a monotonic clock, for the retry backoff
     */
    public ModelResourceDemand(Access access, ResourceRequest request, WorkPriority priority, LongSupplier clock) {
        this.access = Objects.requireNonNull(access, "access");
        this.request = Objects.requireNonNull(request, "request");
        this.priority = Objects.requireNonNull(priority, "priority");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** The latest failure, cleared by a Ready result; see {@link #retrying()}. */
    public @Nullable Throwable failure() {
        return failure;
    }

    /** Whether the latest failure is transient: another attempt starts once its backoff has passed. */
    public boolean retrying() {
        return failure != null && !finalFailure;
    }

    /** The latest failure when no further attempt will start (deterministic content failure); else null. */
    public @Nullable Throwable finalFailure() {
        return finalFailure ? failure : null;
    }

    public boolean denied() {
        return denied;
    }

    public ResourceRequest request() {
        return request;
    }

    public WorkPriority priority() {
        return priority;
    }

    /** Transient failures since the last Ready result. */
    public int attempts() {
        return transientFailures;
    }

    public boolean hasUnfinishedWork() {
        return lease != null || retrying();
    }

    /**
     * {@link #advance(Mode)} after raising this demand's priority to {@code raised} (never lowering it); work already
     * pending is promoted with it.
     */
    public @Nullable ResourceLease advance(Mode allowed, WorkPriority raised) {
        if (!closed && raised.above(priority)) {
            priority = raised;
            if (lease != null)
                lease.promote(raised);
        }
        return advance(allowed);
    }

    /** Ready lookup alone does not count as an admitted preparation attempt. */
    public boolean hasAttemptedPreparation() {
        return attempted != null;
    }

    /** A successor can reuse the interest while it can still deliver for this use. */
    public boolean canContinue() {
        if (lease == null || !lease.isCurrent(request))
            return false;
        var result = lease.poll();
        return result instanceof AcquireResult.Pending || result instanceof AcquireResult.Ready;
    }

    /**
     * Tries the allowed acquisition level and transfers at most one Ready lease. A lower level retires an incompatible
     * pending attempt. A prior local failure does not prevent reuse of a Ready target produced by another consumer.
     *
     * @param allowed the non-null maximum acquisition level permitted by current demand admission
     * @return an independently owned Ready lease, or null when closed, pending, denied, absent, failed or waiting for
     *         a retry; inspect {@link #failure()}, {@link #retrying()} and {@link #denied()}
     */
    public @Nullable ResourceLease advance(Mode allowed) {
        if (closed)
            return null;
        try {
            if (attempted != null && allowed.ordinal() < attempted.ordinal()) {
                replaceLease(null);
                attempted = null;
            }
            var newUse = lease == null;
            if (newUse && !access.permitsAcquisition(request)) {
                // Just after joining the server's models are activated asynchronously; until then they are pending.
                denied = !access.awaitsActivation(request);
                attempted = null;
                return null;
            }
            denied = false;
            var ready = takeReady();
            if (ready != null)
                return ready;
            if (lease == null || attempted == Mode.OFFLINE) {
                var published = access.findReady(request).orElse(null);
                if (published != null) {
                    replaceLease(published);
                    ready = takeReady();
                }
            }
            if (ready != null)
                return ready;
            // Absent online: nothing would ever start it again, so it backs off and retries. Absent offline: online,
            // once allowed, starts at once; until then the miss stands (cards, dwell).
            var missedAt = missed;
            missed = null;
            if (missedAt == Mode.ONLINE && lease == null && allowed == Mode.ONLINE)
                recordFailure(new IllegalStateException("Resource missing online"), false, false);
            // A failed offline attempt gets one online recovery as soon as online work is allowed, without backoff.
            var retryOnline = allowed == Mode.ONLINE && mayRetryOnline;
            if (failure != null && !retryOnline) {
                if (finalFailure || lease != null || clock.getAsLong() < retryAt)
                    return null;
                // The backoff has passed: start over at the allowed level.
                attempted = null;
            }
            if (allowed == Mode.READY || !retryOnline && attempted != null && attempted.ordinal() >= allowed.ordinal())
                return null;
            // Polling a retained interest can retire it, so its admission cannot authorize a replacement.
            if (!newUse && !access.permitsAcquisition(request)) {
                denied = lease == null && !access.awaitsActivation(request);
                return null;
            }
            if (retryOnline) {
                onlineRecoveryAttempted = true;
                mayRetryOnline = false;
                failure = null;
                finalFailure = false;
            }

            attempted = allowed;
            var next = switch (allowed) {
                case OFFLINE -> access.getOrStartOffline(request, priority);
                case ONLINE -> access.getOrStart(request, priority);
                case READY -> throw new IllegalStateException("Ready acquisition was already inspected");
            };
            // Receiving use is established before the old use can release the last retained target.
            replaceLease(next);
            ready = takeReady();
            if (ready == null && missed != null) {
                missed = null;
                if (allowed == Mode.ONLINE)
                    recordFailure(new IllegalStateException("Resource missing online"), false, false);
            }
            return ready;
        } catch (RuntimeException error) {
            // An invalid request (unknown model, foreign bake profile or binding) does not get better by retrying.
            recordFailure(error, error instanceof IllegalArgumentException, false);
            replaceLease(null);
            return null;
        }
    }

    private @Nullable ResourceLease takeReady() {
        if (lease == null)
            return null;
        if (!lease.isCurrent(request)) {
            recordFailure(new CancellationException("Resource owner is no longer current"), false, false);
            replaceLease(null);
            return null;
        }
        var result = lease.poll();
        if (result instanceof AcquireResult.Ready) {
            var ready = lease;
            lease = null;
            failure = null;
            finalFailure = false;
            transientFailures = 0;
            retryAt = 0;
            mayRetryOnline = false;
            onlineRecoveryAttempted = false;
            return ready;
        }
        if (result instanceof AcquireResult.Failed failed) {
            recordFailure(failed.failure().cause(), failed.failure().kind() == ResourceFailure.Kind.DETERMINISTIC
                && !failed.failure().isMemoryFailure(), failed.failure().offlineCorruption());
            replaceLease(null);
        } else if (result instanceof AcquireResult.Missing) {
            missed = attempted;
            replaceLease(null);
        } else if (result instanceof AcquireResult.Ended) {
            recordFailure(new CancellationException("Resource use ended"), false, false);
            replaceLease(null);
        }
        return null;
    }

    /**
     * Records a failure: a final one stops this demand, a transient one schedules the next attempt. A failed offline
     * attempt (or offline corruption) also earns one online recovery that does not wait for the backoff.
     */
    private void recordFailure(Throwable cause, boolean deterministic, boolean offlineCorruption) {
        failure = cause;
        mayRetryOnline = !onlineRecoveryAttempted && (attempted == Mode.OFFLINE || offlineCorruption);
        finalFailure = deterministic;
        if (deterministic)
            return;
        transientFailures++;
        var delay = Math.min(MAX_RETRY_MILLIS, FIRST_RETRY_MILLIS << Math.min(transientFailures - 1, 5));
        retryAt = clock.getAsLong() + delay;
        YesSteveModel.LOGGER.info("[YSM] model acquisition failed, retrying in {} ms (attempt {}): model={} target={} "
            + "purpose={} priority={} cause={}", delay, transientFailures, request.modelId(), request.targetId(),
            request.purpose(), priority, cause.toString());
    }

    private void replaceLease(@Nullable ResourceLease next) {
        var previous = lease;
        lease = next;
        if (previous != null)
            previous.close();
    }

    @Override
    public void close() {
        closed = true;
        replaceLease(null);
    }

}
