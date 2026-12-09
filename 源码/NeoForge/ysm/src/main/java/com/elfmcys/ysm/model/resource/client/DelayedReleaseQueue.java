package com.elfmcys.ysm.model.resource.client;

import com.elfmcys.ysm.YesSteveModel;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Delays the release of render resources by whole client ticks, then runs the due releases on the render thread within
 * a time budget per tick, like {@code CustomTextureManager}'s removals. Until its release runs, a key can be cancelled,
 * so its owner revives the resource instead of building it again (an evicted target acquired again, a shared texture
 * taken again).
 *
 * <p>
 * Keys use their own equality; owners schedule identity-equal objects. Releases run oldest first: the delay is fixed, so
 * insertion order is due order.
 *
 * <p>
 * Execution: schedule, cancel and the queries are thread-safe. Only the thread allowed to run the releases (the render
 * thread) calls {@link #tick()} and {@link #flush()}; a release runs outside this queue's monitor, so it may call back
 * into the queue or take its owner's monitor.
 */
public final class DelayedReleaseQueue<K> {
    /** Time per tick for releases once one has run, as in {@code CustomTextureManager}. */
    public static final long TICK_BUDGET_NANOS = 5_000_000L;

    private final int delayTicks;
    private final long budgetNanos;
    private final LongSupplier clock;
    private final LinkedHashMap<K, Pending> pending = new LinkedHashMap<>();
    private long tick;

    public DelayedReleaseQueue(int delayTicks) {
        this(delayTicks, TICK_BUDGET_NANOS, System::nanoTime);
    }

    public DelayedReleaseQueue(int delayTicks, long budgetNanos, LongSupplier clock) {
        if (delayTicks < 0 || budgetNanos < 0) {
            throw new IllegalArgumentException("Release delay and budget cannot be negative");
        }
        this.delayTicks = delayTicks;
        this.budgetNanos = budgetNanos;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Runs {@code release} once at least {@code delayTicks} ticks from now, unless the key is cancelled first.
     *
     * @throws IllegalStateException if the key already waits for a release
     */
    public synchronized void schedule(K key, Runnable release) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(release, "release");
        if (pending.putIfAbsent(key, new Pending(tick + delayTicks, release)) != null) {
            throw new IllegalStateException("A release is already scheduled for " + key);
        }
    }

    /** Withdraws the key's release; false when it has none waiting (never scheduled, or already taken to run). */
    public synchronized boolean cancel(K key) {
        return pending.remove(key) != null;
    }

    public synchronized boolean isScheduled(K key) {
        return pending.containsKey(key);
    }

    public synchronized int size() {
        return pending.size();
    }

    /**
     * Runs the releases now due, oldest first, until the time budget is spent, then advances one tick; at least one due
     * release runs each tick, so the queue always drains. A release scheduled with no delay before this call runs in
     * it; one with a delay of N ticks runs N calls later.
     *
     * @return the number of releases run
     */
    public int tick() {
        final long now;
        synchronized (this) {
            now = tick++;
        }
        var started = clock.getAsLong();
        var ran = 0;
        while (true) {
            final Runnable release;
            synchronized (this) {
                var iterator = pending.values().iterator();
                if (!iterator.hasNext()) {
                    return ran;
                }
                var next = iterator.next();
                if (next.due > now) {
                    return ran;
                }
                iterator.remove();
                release = next.release;
            }
            run(release);
            ran++;
            if (clock.getAsLong() - started >= budgetNanos) {
                return ran;
            }
        }
    }

    /** Runs every waiting release now, regardless of its delay (owner shutdown). */
    public int flush() {
        var ran = 0;
        while (true) {
            final Runnable release;
            synchronized (this) {
                var iterator = pending.values().iterator();
                if (!iterator.hasNext()) {
                    return ran;
                }
                release = iterator.next().release;
                iterator.remove();
            }
            run(release);
            ran++;
        }
    }

    private static void run(Runnable release) {
        try {
            release.run();
        } catch (RuntimeException failure) {
            YesSteveModel.LOGGER.error("Delayed render resource release failed", failure);
        }
    }

    private record Pending(long due, Runnable release) {
    }
}
