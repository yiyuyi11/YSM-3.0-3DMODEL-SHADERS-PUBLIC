package com.elfmcys.ysm.model.resource.client.work;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.util.ThreadScheduling;
import com.elfmcys.ysm.util.ThreadScheduling.ThreadPolicy;
import com.elfmcys.ysm.util.ThreadScheduling.ThreadRole;

import java.util.ArrayDeque;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiFunction;

/**
 * Owns execution capacity; resource owners retain cancellation and cleanup responsibility.
 *
 * <p>
 * Execution: queue operations, promotion, withdrawal, and shutdown are serialized internally. One worker serves
 * local-player work only. Every other worker takes the most urgent queued work ({@link WorkPriority}: a visible
 * player's before a nearby one's, before previews, before preload), first in first out within a priority, so queued
 * preload work never delays more urgent work by more than the tasks already running. Boost workers (the preload
 * screen's extra cores) take work only while {@link #boost} is on. Tasks in one dispatch may run concurrently. Worker
 * count is bounded; the queues do not impose an admission quota.
 *
 * <p>
 * Requires: submitted actions own frozen inputs and complete finite work without waiting for network, host callbacks,
 * other workers, or a Flight. Each action publishes its domain terminal result and releases its inputs even if
 * execution fails; logging an escaped failure is not completion.
 *
 * <p>
 * Seam: implements [scheduling versus domain completion](docs/architecture/runtime/overview.md#调度与领域终态交接) and [priority
 * isolation](docs/architecture/runtime/overview.md#客户端资源调度).
 */
public final class ClientResourceScheduler {
    private static final PromotionLink NO_PROMOTION = () -> {
    };
    private static final WorkPriority[] SHARED_ORDER =
        {WorkPriority.VISIBLE, WorkPriority.NEARBY, WorkPriority.BACKGROUND, WorkPriority.PRELOAD};

    private final Object lock = new Object();
    @SuppressWarnings("unchecked")
    private final ArrayDeque<QueuedTask>[] queues = new ArrayDeque[WorkPriority.values().length];
    private final Thread[] workers;
    /** Index of the first boost worker; workers from here on only claim while {@link #boost} is on. */
    private final int boostFrom;
    private final Executor backgroundExecutor = action -> dispatch(WorkPriority.BACKGROUND).execute(action);
    private boolean shutdown;
    private boolean boost;

    /**
     * Starts dedicated daemon workers immediately, without boost workers.
     *
     * @param workerCount total worker count, at least two
     * @throws IllegalArgumentException if fewer than two workers are requested
     */
    public ClientResourceScheduler(int workerCount) {
        this(workerCount, 0);
    }

    /**
     * @param workerCount workers that always run, at least two (one of them for the local player)
     * @param boostWorkers extra workers that only take work while {@link #boost} is on
     */
    public ClientResourceScheduler(int workerCount, int boostWorkers) {
        this(workerCount, boostWorkers, (policy, body) -> ThreadScheduling.entry(policy == ThreadPolicy.NORMAL
            ? ThreadRole.CLIENT_LOCAL_PLAYER_RESOURCE : ThreadRole.CLIENT_BACKGROUND_RESOURCE, policy, body));
    }

    ClientResourceScheduler(int workerCount, BiFunction<ThreadPolicy, Runnable, Runnable> entries) {
        this(workerCount, 0, entries);
    }

    ClientResourceScheduler(int workerCount, int boostWorkers, BiFunction<ThreadPolicy, Runnable, Runnable> entries) {
        if (workerCount < 2) {
            throw new IllegalArgumentException("At least two resource workers are required");
        }
        if (boostWorkers < 0) {
            throw new IllegalArgumentException("Boost worker count cannot be negative");
        }
        Objects.requireNonNull(entries, "entries");
        for (var index = 0; index < queues.length; index++) {
            queues[index] = new ArrayDeque<>();
        }
        boostFrom = workerCount;
        workers = new Thread[workerCount + boostWorkers];
        for (var index = 0; index < workers.length; index++) {
            var policy = index == 0 ? ThreadPolicy.NORMAL : ThreadPolicy.BELOW_NORMAL;
            var worker = index;
            var thread = new Thread(entries.apply(policy, () -> runWorker(worker)),
                index == 0 ? "YSM Local Player Resource Worker"
                    : index < boostFrom ? "YSM Background Resource Worker " + index
                        : "YSM Boost Resource Worker " + (index - boostFrom + 1));
            thread.setDaemon(true);
            if (policy == ThreadPolicy.NORMAL) {
                thread.setPriority(Thread.NORM_PRIORITY);
            }
            workers[index] = thread;
        }
        try {
            for (var worker : workers) {
                worker.start();
            }
        } catch (Throwable failure) {
            shutdown();
            throw failure;
        }
    }

    /** Workers that take work other than the local player's while boost is off. */
    public int sharedWorkers() {
        return boostFrom - 1;
    }

    /** Workers that take work other than the local player's while boost is on. */
    public int boostedWorkers() {
        return workers.length - 1;
    }

    /**
     * Lets the boost workers take work (the preload screen: every core but one) or parks them again once their current
     * action ends.
     */
    public void boost(boolean on) {
        synchronized (lock) {
            if (boost != on) {
                boost = on;
                lock.notifyAll();
            }
        }
    }

    /** Returns an independent priority group, not a serial executor or a domain-operation owner. */
    public Dispatch dispatch(WorkPriority initial) {
        return new Dispatch(Objects.requireNonNull(initial, "initial"));
    }

    /** Returns a borrowed executor using background priority; each action keeps the class-level obligations. */
    public Executor backgroundExecutor() {
        return backgroundExecutor;
    }

    /**
     * Rejects later submissions and wakes workers to drain accepted actions; does not cancel or await them. Repeated
     * calls are harmless. Domain owners must separately terminate work they withdraw.
     */
    public void shutdown() {
        synchronized (lock) {
            shutdown = true;
            lock.notifyAll();
        }
    }

    /**
     * Waits for every worker to exit without a timeout.
     *
     * <p>
     * Requires: shutdown has been requested and the caller is not one of these workers. Returning proves executor
     * termination, not that a domain owner delivered every result.
     *
     * @throws InterruptedException if the waiting caller is interrupted
     */
    public void awaitTermination() throws InterruptedException {
        for (var worker : workers) {
            worker.join();
        }
    }

    private ArrayDeque<QueuedTask> queue(WorkPriority priority) {
        return queues[priority.ordinal()];
    }

    /** Under the lock: raises the dispatch (and its dependencies) to {@code target}, moving its queued work. */
    private void promoteLocked(Dispatch dispatch, WorkPriority target) {
        if (!target.above(dispatch.priority)) {
            return;
        }
        var from = queue(dispatch.priority);
        dispatch.priority = target;
        var to = queue(target);
        for (var task : dispatch.queued) {
            from.remove(task);
            to.addLast(task);
        }
        for (var link : dispatch.dependencies) {
            promoteLocked(link.dependency, target);
        }
        lock.notifyAll();
    }

    /** Under the lock: the queue worker {@code index} takes its next action from, or null when it waits. */
    private ArrayDeque<QueuedTask> claimable(int index) {
        if (index == 0) {
            var local = queue(WorkPriority.LOCAL_PLAYER);
            return local.isEmpty() ? null : local;
        }
        if (index >= boostFrom && !boost && !shutdown) {
            return null;
        }
        for (var priority : SHARED_ORDER) {
            var candidate = queue(priority);
            if (!candidate.isEmpty()) {
                return candidate;
            }
        }
        return null;
    }

    private void runWorker(int index) {
        var label = index == 0 ? WorkPriority.LOCAL_PLAYER : null;
        var interrupted = false;
        try {
            while (true) {
                QueuedTask task;
                Runnable action;
                synchronized (lock) {
                    var queue = claimable(index);
                    while (queue == null && !shutdown) {
                        try {
                            lock.wait();
                        } catch (InterruptedException ignored) {
                            interrupted = true;
                        }
                        queue = claimable(index);
                    }
                    if (queue == null) {
                        return;
                    }
                    task = queue.removeFirst();
                    task.queued = false;
                    task.dispatch.queued.remove(task);
                    action = task.action;
                    task.action = null;
                }

                try {
                    action.run();
                } catch (Throwable failure) {
                    YesSteveModel.LOGGER.error("Uncaught client resource worker action failure", failure);

                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** A shared priority group; promotion affects queued work and dependencies, never restarts a running action. */
    public final class Dispatch implements Executor {
        private WorkPriority priority;
        private final LinkedHashSet<QueuedTask> queued = new LinkedHashSet<>();
        private final LinkedHashSet<Link> dependencies = new LinkedHashSet<>();

        private Dispatch(WorkPriority initial) {
            priority = initial;
        }

        public WorkPriority priority() {
            synchronized (lock) {
                return priority;
            }
        }

        /**
         * Accepts one non-null action and returns its withdrawal handle. The action may start before return.
         *
         * <p>
         * Ownership: acceptance transfers execution responsibility only. Rejection leaves the input and terminal-result
         * obligations with the submitter; action failure is logged on its worker.
         *
         * @throws RejectedExecutionException if shutdown has sealed submission
         */
        public QueuedTask enqueue(Runnable action) {
            Objects.requireNonNull(action, "action");
            QueuedTask task;

            synchronized (lock) {
                if (shutdown) {
                    throw new RejectedExecutionException("Client resource scheduler is shut down");
                }
                task = new QueuedTask(this, action);
                queued.add(task);
                queue(priority).addLast(task);
                lock.notifyAll();
            }
            return task;
        }

        @Override
        public void execute(Runnable action) {
            enqueue(action);
        }

        /** {@link #promote} to the local player's worker. */
        public void promoteLocalPlayer() {
            promote(WorkPriority.LOCAL_PLAYER);
        }

        /**
         * Raises this group (and the groups it forwards promotion to) to at least {@code target}: queued work moves to
         * the end of that priority's queue; work already claimed runs on. Never lowers a priority; does nothing after
         * shutdown.
         */
        public void promote(WorkPriority target) {
            Objects.requireNonNull(target, "target");
            synchronized (lock) {
                // A drained worker must never receive work after shutdown.
                if (!shutdown) {
                    promoteLocked(this, target);
                }
            }
        }

        /**
         * Forwards current and future promotion to a distinct dispatch from this scheduler. The caller owns the
         * returned link and closes it when the dependency ends. Closing a link removes forwarding only; it does not
         * undo promotion or cancel dependent work.
         *
         * @throws IllegalArgumentException if dependency is this dispatch or belongs to another scheduler
         */
        public PromotionLink forwardPromotionTo(Dispatch dependency) {
            Objects.requireNonNull(dependency, "dependency");
            if (dependency == this || dependency.scheduler() != ClientResourceScheduler.this) {
                throw new IllegalArgumentException("Promotion requires a distinct dispatch from the same scheduler");
            }
            synchronized (lock) {
                if (shutdown) {
                    return NO_PROMOTION;
                }
                var link = new Link(this, dependency);
                dependencies.add(link);
                if (priority.above(dependency.priority)) {
                    promoteLocked(dependency, priority);
                }
                return link;
            }
        }

        private ClientResourceScheduler scheduler() {
            return ClientResourceScheduler.this;
        }
    }

    public final class QueuedTask {
        private final Dispatch dispatch;
        private Runnable action;
        private boolean queued = true;

        private QueuedTask(Dispatch dispatch, Runnable action) {
            this.dispatch = dispatch;
            this.action = action;
        }

        /**
         * Atomically withdraws an unclaimed action without running it or closing its inputs.
         *
         * @return true if this call withdrew the action and the original owner must settle its result and inputs; false
         *         if already claimed or withdrawn, which does not prove completion
         */
        public boolean withdraw() {
            synchronized (lock) {
                if (!queued) {
                    return false;
                }
                queue(dispatch.priority).remove(this);
                dispatch.queued.remove(this);
                queued = false;
                action = null;
                return true;
            }
        }
    }

    public interface PromotionLink extends AutoCloseable {
        @Override
        void close();
    }

    private final class Link implements PromotionLink {
        private Dispatch source;
        private Dispatch dependency;

        private Link(Dispatch source, Dispatch dependency) {
            this.source = source;
            this.dependency = dependency;
        }

        @Override
        public void close() {
            synchronized (lock) {
                if (source != null) {
                    source.dependencies.remove(this);
                    source = null;
                    dependency = null;
                }
            }
        }
    }
}
