package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.client.demand.ClientDemandCoordinator;
import com.elfmcys.ysm.client.demand.ClientDemandCoordinator.Installation;
import com.elfmcys.ysm.client.demand.ClientDemandCoordinator.InstallationResult;
import com.elfmcys.ysm.client.demand.ModelResourceDemand;
import com.elfmcys.ysm.client.demand.ModelResourceDemand.Mode;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.resource.client.*;
import com.elfmcys.ysm.model.resource.client.work.WorkPriority;
import com.elfmcys.ysm.model.selection.SwitchCooldown;
import org.jetbrains.annotations.Nullable;
import java.lang.ref.WeakReference;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Owns an entity's preparation interests and Ready anchors. Frame-managed entities acquire their own receiving leases
 * and report completed installations after handoff.
 *
 * <p>
 * Execution: the main-thread owner serializes advancement, frame acquisition and closure. An accepted GUI task owns its
 * independent candidate until the existing frame join.
 *
 * <p>
 * Seam: implements [entity installation demand](docs/architecture/animation/entity-lifecycle.md#模型使用与完整安装).
 */
public final class EntityModelDemand implements AutoCloseable {
    private final WeakReference<Installation> endpoint;
    private final SwitchCooldown cooldown = new SwitchCooldown();
    private @Nullable Use currentUse;
    private Operation operation;
    private Operation fallback;
    private Throwable resourceFailure;
    private Throwable reportedFailure;
    /** The model the host asked for at its last demand tick (the preload screen orders worn models first). */
    private @Nullable ResourceRequest requested;
    private boolean ended;

    private boolean frameInstallation;
    private boolean worldInstallation;
    private java.util.function.BooleanSupplier pageClosed = () -> false;
    /** Installs a pending compiled replacement after this long even without a quiet moment. */
    private static final long REPLACEMENT_DEADLINE_MILLIS = 30_000;
    /**
     * The longest a ready model waits for the per-tick setup budget (EntitySetupBudget); after this it installs in the
     * next demand tick whatever the budget says, so a crowd can delay a player by at most this long.
     */
    static final long SETUP_DEFER_CAP_MILLIS = 1_000;
    private long replacementSince = -1;
    private long deferredSince = -1;

    private final ClientDemandCoordinator.Resources resources;
    private final LongSupplier clock;
    private final java.util.function.Consumer<EntityModelDemand> unregister;
    private final WorkPriority priority;

    public EntityModelDemand(Installation endpoint, WorkPriority priority, ClientDemandCoordinator.Resources resources,
        LongSupplier clock, java.util.function.Consumer<EntityModelDemand> unregister) {
        this.resources = resources;
        this.clock = clock;
        this.unregister = unregister;
        this.priority = Objects.requireNonNull(priority);
        this.endpoint = new WeakReference<>(Objects.requireNonNull(endpoint));
    }

    /** The model this entity asked for at its last demand tick, or null. */
    public @Nullable ResourceRequest requested() {
        return ended ? null : requested;
    }

    public boolean isClosed() {
        return ended;
    }

    public @Nullable Throwable failure() {
        return resourceFailure;
    }

    boolean failed(ResourceRequest request, Object operation) {
        var use = currentUse;
        return resourceFailure != null && !(resourceFailure instanceof java.util.concurrent.CancellationException)
            && use != null && use.selectionOperation == operation
            && use.matches(request, resources.content(request.modelId()));
    }

    public boolean hasUnfinishedWork() {
        return !ended && (operation != null && operation.unfinished() || fallback != null && fallback.unfinished());
    }

    /** GUI scopes opt into their page's installation window. */
    public void useFrameInstallation() {
        if (ended || pageClosed.getAsBoolean())
            throw new IllegalStateException("Demand scope is closed");
        frameInstallation = true;
    }

    void useWorldInstallation() {
        worldInstallation = true;
        frameInstallation = true;
    }

    public boolean hasReadyInstallation() {
        return readyCandidate() != null;
    }

    /** The frame owns an independent candidate; the source survives rejection or Busy. */
    public @Nullable ReadyCandidate claimReadyInstallation() {
        var candidate = readyCandidate();
        if (candidate == null)
            return null;
        var lease = findReady(candidate.request);
        return lease == null ? null
            : new ReadyCandidate(candidate.request, lease, candidate == fallback, candidate.selectionOperation);
    }

    private @Nullable ResourceLease findReady(ResourceRequest request) {
        if (!resources.permitsAcquisition(request))
            return null;
        return resources.findReady(request).orElse(null);
    }

    private @Nullable Operation readyCandidate() {
        if (ended || pageClosed.getAsBoolean() || !frameInstallation)
            return null;
        var host = endpoint.get();
        if (host == null)
            return null;
        var input = host.assignment();
        if (!input.permitted())
            return null;
        var ready = readyOperation(host, operation, input.request(), input.operation());
        if (ready != null) {
            if (ready != operation) {
                try {
                    currentUse =
                        new Use(ready.request, resources.content(ready.request.modelId()), input.operation(), null);
                } catch (RuntimeException | Error failure) {
                    cleanup(failure, ready::close);
                    throw failure;
                }
                resourceFailure = null;
                replaceOperation(ready);
            }
            return ready;
        }
        if (host.hasInstallation())
            return null;
        ready = readyOperation(host, fallback, input.fallback(), input.operation());
        if (ready != null && ready != fallback) {
            var previous = fallback;
            fallback = ready;
            if (previous != null)
                previous.close();
        }
        return ready;
    }

    private @Nullable Operation readyOperation(Installation host, @Nullable Operation candidate,
        @Nullable ResourceRequest request, Object selectionOperation) {
        if (request == null || request.purpose() != ModelResourcePurpose.GUI || host.matches(request, false)
            || host.failure(request) != null || !resources.permitsAcquisition(request))
            return null;
        if (candidate != null && candidate.request.equals(request) && candidate.selectionOperation == selectionOperation
            && candidate.ready() && candidate.anchor.isCurrent(request))
            return candidate;
        // A miss cannot lower the admission of work already in flight.
        var lease = findReady(request);
        if (lease == null)
            return null;
        var ready = new Operation(request, priority, selectionOperation);
        ready.anchor = lease;
        return ready;
    }

    /** One frame's independently owned candidate; no installation outcome returns to demand. */
    public static final class ReadyCandidate implements AutoCloseable {
        private final ResourceRequest request;
        private final boolean fallback;
        private final Object operation;
        private ResourceLease lease;

        private ReadyCandidate(ResourceRequest request, ResourceLease lease, boolean fallback, Object operation) {
            this.operation = operation;
            this.request = request;
            this.lease = lease;
            this.fallback = fallback;
        }

        public ResourceRequest request() {
            return request;
        }

        public Object operation() {
            return operation;
        }

        public boolean fallback() {
            return fallback;
        }

        public ResourceLease takeLease() {
            if (lease == null)
                throw new IllegalStateException("Candidate lease has already transferred");
            var transferred = lease;
            lease = null;
            return transferred;
        }

        @Override
        public void close() {
            var owned = lease;
            lease = null;
            if (owned != null)
                owned.close();
        }
    }

    public void bindPage(java.util.function.BooleanSupplier pageClosed) {
        this.pageClosed = pageClosed;
    }

    void reportInstalledUse(@Nullable ResourceRequest installed) {
        if (installed != null)
            resources.reportActiveModelUse(installed);
    }

    /** The joined entity owner reads its binding's publication before retiring source uses. */
    void observeInstallation(@Nullable ResourceRequest installed) {
        Throwable failure = null;
        var use = currentUse;
        if (use != null && use.request.equals(installed))
            resourceFailure = null;
        if (operation != null && operation.request.equals(installed)) {
            var previous = operation;
            operation = null;
            failure = cleanup(failure, previous::close);
        }
        if (installed != null && fallback != null) {
            var previous = fallback;
            fallback = null;
            failure = cleanup(failure, previous::close);
        }
        throwCleanup(failure);
    }

    /** A frame can publish a world assignment before the demand tick sees that assignment. */
    void observeWorldInstallation(ResourceRequest installed, @Nullable ModelContent content,
        Object selectionOperation) {
        if (usesCooldown(installed)) {
            var now = clock.getAsLong();
            var use = observeTarget(installed, content, selectionOperation, now);
            use.selectionOperation = selectionOperation;
            recordAdmission(use, now);
            resourceFailure = null;
            // The published binding already owns its own lease, including when a tick still tracks the old use.
            replaceOperation(null);
        }
        observeInstallation(installed);
    }

    public void advance(long now) {
        var host = endpoint.get();
        if (ended || host == null) {
            close();
            return;
        }
        if (pageClosed.getAsBoolean())
            return;
        var input = host.assignment();
        if (!input.permitted()) {
            clearOperations();
            return;
        }
        var request = input.request();
        requested = request;
        // the requested model is ready but waits for a later tick's setup budget: no fallback meanwhile
        var deferred = false;
        if (request != null) {
            var content = resources.content(request.modelId());
            var previousUse = currentUse;
            var use = observeTarget(request, content, input.operation(), now);
            if (previousUse != use || use.selectionOperation != input.operation()) {
                use.selectionOperation = input.operation();
                resourceFailure = null;
                if (previousUse == use && use.cooldownBase != null && operation != null && operation.canContinue()) {
                    operation.selectionOperation = input.operation();
                } else {
                    replaceOperation(new Operation(request, priority, input.operation()));
                }
            }
            var replacing = host.replacementPending();
            if (!replacing)
                replacementSince = -1;
            else if (replacementSince < 0)
                replacementSince = now;
            if (host.matches(request, false) && !replacing) {
                recordAdmission(use, now);
                resourceFailure = null;
                replaceOperation(null);
            } else if (host.failure(request) != null) {
                resourceFailure = host.failure(request);
                replaceOperation(null);
            } else {
                if (operation == null)
                    operation = new Operation(request, priority, input.operation());
                var mode = !use.admitted && use.cooldownBase != null
                    && use.cooldownBase.waiting(now, content instanceof ManagedContainer) ? Mode.READY : input.mode();
                // GUI previews keep their registered priority; world entities rise to VISIBLE while on screen
                operation.advance(mode,
                    frameInstallation ? priority : WorkPriority.max(priority, host.acquisitionPriority()));
                if (operation.ready() || operation.acquisition.hasAttemptedPreparation())
                    recordAdmission(use, now);
                // Transient failures are retried by the demand itself; only a final one (or a denial) is reported.
                resourceFailure = operation.failure();
                // a compiled replacement is acquired at once and installed at a quiet moment (or after the deadline)
                if (!frameInstallation && (!replacing || now - replacementSince >= REPLACEMENT_DEADLINE_MILLIS
                    || host.quietForReplacement(now, replacementSince))) {
                    // a crowd's models install a few per tick (EntitySetupBudget), but none waits past the cap
                    var budgeted = host.setupBudgeted() && operation.ready();
                    if (budgeted && !EntitySetupBudget.admits()) {
                        if (deferredSince < 0)
                            deferredSince = now;
                        deferred = now - deferredSince < SETUP_DEFER_CAP_MILLIS;
                    }
                    if (!deferred) {
                        var started = System.nanoTime();
                        install(host, operation, false);
                        if (budgeted)
                            EntitySetupBudget.charge(System.nanoTime() - started);
                        deferredSince = -1;
                    }
                }
                if (host.matches(request, false) && !host.replacementPending())
                    replaceOperation(null);
            }
        } else {
            currentUse = null;
            resourceFailure = null;
            replaceOperation(null);
        }
        if (!worldInstallation)
            advanceFallback(host, input, deferred);
        if (resourceFailure != null && resourceFailure != reportedFailure && request != null) {
            reportedFailure = resourceFailure;
            var content = resources.content(request.modelId());
            if (content != null && !request.modelId().isIntrinsicDefault())
                resources.reportActiveModelFailure(content, input.fallback() != null);
        }
        if (host.hasInstallation() && fallback != null) {
            fallback.close();
            fallback = null;
        }
        // nothing installed yet: renderers read this flag without joining the entity's pending update task
        host.setupDeferred(deferred && !host.hasInstallation());
    }

    private boolean usesCooldown(ResourceRequest request) {
        return worldInstallation && priority != WorkPriority.LOCAL_PLAYER && !request.modelId().isIntrinsicDefault();
    }

    private Use observeTarget(ResourceRequest request, @Nullable ModelContent content, Object selectionOperation,
        long now) {
        if (currentUse == null || !currentUse.matches(request, content)) {
            var base = usesCooldown(request) ? cooldown.request(now) : null;
            currentUse = new Use(request, content, selectionOperation, base);
        }
        return currentUse;
    }

    private void recordAdmission(Use use, long now) {
        if (use.cooldownBase != null && !use.admitted) {
            use.admitted = true;
            cooldown.admit(now);
        }
    }

    private void replaceOperation(@Nullable Operation next) {
        var previous = operation;
        operation = next;
        if (previous != null)
            previous.close();
    }

    private void advanceFallback(Installation host, ClientDemandCoordinator.Assignment input, boolean deferred) {
        if (input.fallback() != null && host.failure(input.fallback()) != null) {
            if (fallback != null)
                fallback.close();
            fallback = null;
        } else if (input.fallback() != null && !host.hasInstallation() && !deferred) {
            if (fallback == null
                || (!fallback.request.equals(input.fallback()) || fallback.selectionOperation != input.operation())) {
                if (fallback != null)
                    fallback.close();
                fallback = new Operation(input.fallback(), priority, input.operation());
            }
            fallback.advance(ModelResourceDemand.Mode.ONLINE);
            if (!frameInstallation)
                install(host, fallback, true);
        }
    }

    private void install(Installation host, Operation candidate, boolean intrinsic) {
        if (!candidate.ready())
            return;
        // This scope already acquired its independent receiving lease with its original admission.
        var lease = candidate.anchor;
        candidate.anchor = null;
        final InstallationResult result;
        try {
            result = host.install(candidate.request, lease, intrinsic, false, candidate.selectionOperation);
        } catch (RuntimeException | Error failure) {
            candidate.close();
            throw failure;
        }
        if (result == InstallationResult.INSTALLED)
            lease.recordDelivery();
        else if (result == InstallationResult.BUSY)
            candidate.anchor = lease;
        if (result == InstallationResult.REJECTED) {
            resourceFailure = Objects.requireNonNullElseGet(host.failure(candidate.request),
                () -> new IllegalStateException("Model installation was rejected"));
            candidate.close();
        }
    }

    private void clearOperations() {
        var previous = operation;
        var previousFallback = fallback;
        operation = null;
        fallback = null;
        currentUse = null;
        resourceFailure = null;
        Throwable failure = null;
        try {
            if (previous != null)
                previous.close();
        } catch (RuntimeException | Error primary) {
            failure = primary;
        }
        try {
            if (previousFallback != null)
                previousFallback.close();
        } catch (RuntimeException | Error cleanupFailure) {
            if (failure == null) {
                failure = cleanupFailure;
            } else if ((cleanupFailure instanceof VirtualMachineError && !(cleanupFailure instanceof OutOfMemoryError)
                || cleanupFailure instanceof ThreadDeath)
                && !(failure instanceof VirtualMachineError || failure instanceof ThreadDeath)) {
                cleanupFailure.addSuppressed(failure);
                failure = cleanupFailure;
            } else if (failure != cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
        }
        if (failure instanceof RuntimeException runtime)
            throw runtime;
        if (failure instanceof Error error)
            throw error;
    }

    @Override
    public void close() {
        if (ended)
            return;
        ended = true;
        unregister.accept(this);
        clearOperations();
    }

    private final class Operation implements AutoCloseable {
        private final ResourceRequest request;
        private Object selectionOperation;
        private final ModelResourceDemand acquisition;
        private ResourceLease anchor;

        private Operation(ResourceRequest request, WorkPriority priority, Object selectionOperation) {
            this.selectionOperation = selectionOperation;
            this.request = request;
            acquisition = new ModelResourceDemand(resources, request, priority, clock);
        }

        private void advance(ModelResourceDemand.Mode mode) {
            advance(mode, priority);
        }

        private void advance(ModelResourceDemand.Mode mode, WorkPriority current) {
            if (anchor != null && !anchor.isCurrent(request)) {
                anchor.close();
                anchor = null;
            }
            if (anchor == null)
                anchor = acquisition.advance(mode, current);
        }

        private boolean ready() {
            return anchor != null;
        }

        private boolean unfinished() {
            return anchor != null || acquisition.hasUnfinishedWork();
        }

        private boolean canContinue() {
            return anchor != null && anchor.isCurrent(request) || acquisition.canContinue();
        }

        /** A denial or a final failure; a transient failure is retried and not reported. */
        private Throwable failure() {
            return acquisition.denied() ? new IllegalStateException("Current content policy denies new model use")
                : acquisition.finalFailure();
        }

        @Override
        public void close() {
            var owned = anchor;
            anchor = null;
            var failure = cleanup(null, acquisition::close);
            if (owned != null)
                failure = cleanup(failure, owned::close);
            throwCleanup(failure);
        }
    }

    private static final class Use {
        final ResourceRequest request;
        final @Nullable ModelContent content;
        final @Nullable SwitchCooldown.Base cooldownBase;
        Object selectionOperation;
        boolean admitted;

        Use(ResourceRequest request, @Nullable ModelContent content, Object selectionOperation,
            @Nullable SwitchCooldown.Base cooldownBase) {
            this.request = request;
            this.content = content;
            this.selectionOperation = selectionOperation;
            this.cooldownBase = cooldownBase;
        }

        boolean matches(ResourceRequest request, @Nullable ModelContent content) {
            return this.request.equals(request) && this.content == content;
        }
    }

    private static Throwable cleanup(@Nullable Throwable failure, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException | Error cleanupFailure) {
            if (failure == null)
                return cleanupFailure;
            if (failure != cleanupFailure)
                failure.addSuppressed(cleanupFailure);
        }
        return failure;
    }

    private static void throwCleanup(@Nullable Throwable failure) {
        if (failure instanceof RuntimeException runtime)
            throw runtime;
        if (failure instanceof Error error)
            throw error;
    }

}
