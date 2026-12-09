package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.util.ThreadScheduling;
import com.elfmcys.ysm.util.ThreadScheduling.ThreadPolicy;
import com.elfmcys.ysm.util.ThreadScheduling.ThreadRole;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.jetbrains.annotations.Nullable;

/**
 * Stages of one model conversion that need only results already final (a built humanoid import's atlas, specular
 * texels and mesh; a generated clip set's own copy), run on background threads all conversions share while the
 * converting thread goes on. A stage is taken where the conversion used to make its result, which then goes into the
 * container at the same place: the container is byte for byte the one a conversion on one thread writes. A stage no
 * background thread has begun when it is taken runs on the taking thread, so a busy pool never makes a conversion
 * slower than on one thread.
 *
 * <p>
 * Close waits for every begun stage (they read the import's native memory, which the conversion frees after this),
 * keeps the others from running and closes the results nobody took. The converting thread starts, takes and closes;
 * only stage bodies run elsewhere.
 */
final class ConversionStages implements AutoCloseable {
    /** Background threads of all conversions (each conversion runs a few stages beside its own thread). */
    static final int THREADS = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors() / 2));
    private static final ExecutorService POOL = Executors.newFixedThreadPool(THREADS, runnable -> {
        var thread = new Thread(ThreadScheduling.entry(ThreadRole.CATALOG_WORKER, ThreadPolicy.BELOW_NORMAL, runnable),
            "YSM Conversion Stage");
        thread.setDaemon(true);
        return thread;
    });

    private final List<Stage<?>> started = new ArrayList<>();

    /** A stage's work; its IOException is thrown again where the stage is taken. */
    @FunctionalInterface
    interface Body<T> {
        T run() throws IOException;
    }

    /** Starts body. release closes a result nobody takes (null: a result holds nothing to close). */
    <T> Stage<T> start(Body<T> body, @Nullable Consumer<? super T> release) {
        var stage = new Stage<>(body, release);
        started.add(stage);
        POOL.execute(stage::runUnclaimed);
        return stage;
    }

    /**
     * Starts body once {@code after} has ended, however it ended: stages that each hold much memory (a lossless
     * encode's working set) run one after the other.
     */
    <T> Stage<T> after(Stage<?> after, Body<T> body, @Nullable Consumer<? super T> release) {
        var stage = new Stage<>(body, release);
        started.add(stage);
        after.done.whenComplete((ignored, failure) -> POOL.execute(stage::runUnclaimed));
        return stage;
    }

    /**
     * Starts body outside any conversion's stages, for work forked and joined within one call: the caller takes it, or
     * on a failing path {@link Stage#cancel cancels} it, before the call returns.
     */
    static <T> Stage<T> fork(Body<T> body) {
        var stage = new Stage<>(body, null);
        POOL.execute(stage::runUnclaimed);
        return stage;
    }

    @Override
    public void close() {
        for (var stage : started) {
            stage.cancel();
        }
        started.clear();
    }

    /** One stage: run once (on a background thread or by its taker), taken at most once. */
    static final class Stage<T> {
        private final Body<T> body;
        @Nullable
        private final Consumer<? super T> release;
        private final AtomicBoolean claimed = new AtomicBoolean();
        private final CompletableFuture<T> done = new CompletableFuture<>();
        private boolean taken;

        private Stage(Body<T> body, @Nullable Consumer<? super T> release) {
            this.body = body;
            this.release = release;
        }

        private void runUnclaimed() {
            if (claimed.compareAndSet(false, true)) {
                run();
            }
        }

        private void run() {
            try {
                done.complete(body.run());
            } catch (Throwable failure) {
                done.completeExceptionally(failure);
            }
        }

        /** Whether the result was taken already. */
        boolean taken() {
            return taken;
        }

        /**
         * The result, which the caller then owns: waited for, or made here when no background thread has begun it. The
         * stage's failure is thrown here as the body threw it.
         */
        T take() throws IOException {
            if (taken) {
                throw new IllegalStateException("Conversion stage taken twice");
            }
            taken = true;
            runUnclaimed();
            try {
                return done.join();
            } catch (CompletionException failure) {
                var cause = failure.getCause();
                if (cause instanceof IOException io) {
                    throw io;
                }
                if (cause instanceof RuntimeException runtime) {
                    throw runtime;
                }
                if (cause instanceof Error error) {
                    throw error;
                }
                throw failure;
            }
        }

        /**
         * Keeps the stage from running if no thread has begun it, else waits for it to end; closes its result unless it
         * was taken. Its failure is dropped.
         */
        void cancel() {
            if (claimed.compareAndSet(false, true)) {
                done.cancel(false);
                return;
            }
            T result;
            try {
                result = done.join();
            } catch (RuntimeException ignored) {
                return;
            }
            if (!taken && result != null && release != null) {
                release.accept(result);
            }
        }
    }
}
