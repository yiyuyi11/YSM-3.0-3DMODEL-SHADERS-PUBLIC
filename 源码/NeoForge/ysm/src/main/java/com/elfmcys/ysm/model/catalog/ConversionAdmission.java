package com.elfmcys.ysm.model.catalog;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import org.jetbrains.annotations.Nullable;

/**
 * Admits the process's memory-heavy model work against one memory budget: raw model conversions on the catalog's
 * workers and the preload screen's warm jobs. A PMX or VRM conversion decodes its textures, packs and encodes a
 * 4096 x 4096 atlas and holds several hundred MB of heap and native memory at its peak, so a scan that finds many new
 * models must not run all of them at once (eight together ran a client with a 15 GB heap out of native memory).
 *
 * <p>
 * Every admission reserves an estimate of its peak ({@link ConversionEstimate}). A conversion starts while fewer than
 * {@link #conversionThreads ConversionThreads} run and all reservations, its own included, fit the budget: 40% of the
 * maximum heap, and no more than the memory the operating system reports available. Otherwise it waits until a
 * reservation is released or the available memory grows. With nothing reserved one is always admitted, whatever its
 * estimate. A preload job never waits: it starts only when its reservation fits and no conversion is waiting. While
 * paused (the client starts its integrated server or loads a world) no new conversion starts; work already running
 * goes on. The preload screen opens once the world is loaded, so its jobs do not wait for the pause.
 *
 * <p>
 * Thread-safe; permits may be released on any thread.
 */
public final class ConversionAdmission {
    /** Share of the maximum heap that all reservations may take together. */
    static final double HEAP_SHARE = 0.4;
    /** Conversions at once when the client config does not say (ConversionThreads; a dedicated server). */
    public static final int DEFAULT_CONVERSION_THREADS = 2;
    /** A waiting conversion looks at the budget again this often without a release: available memory changes too. */
    private static final long RECHECK_NANOS = TimeUnit.MILLISECONDS.toNanos(500);
    private static final Path MEMINFO = Path.of("/proc/meminfo");
    private static final boolean HAS_MEMINFO = Files.isReadable(MEMINFO);
    private static final ConversionAdmission SHARED = new ConversionAdmission(ConversionAdmission::systemBudget);

    private final LongSupplier budget;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private volatile IntSupplier conversionThreads = () -> DEFAULT_CONVERSION_THREADS;
    private long reserved;
    private int conversions;
    private int waiting;
    private boolean paused;

    /** @param budget bytes all reservations may take together, read at every admission */
    ConversionAdmission(LongSupplier budget) {
        this.budget = Objects.requireNonNull(budget, "budget");
    }

    /** The process's admission, which the catalog's conversions and the client preloader share. */
    public static ConversionAdmission shared() {
        return SHARED;
    }

    /** Sets the source of the conversion limit, read at every admission (values below 1 count as 1). */
    public void conversionThreads(IntSupplier threads) {
        conversionThreads = Objects.requireNonNull(threads, "threads");
        signal();
    }

    /**
     * Reserves {@code bytes} for one conversion, waiting until the conversion limit and the budget admit it.
     *
     * @throws InterruptedException when interrupted while waiting; nothing is reserved then
     */
    public Permit acquireConversion(long bytes) throws InterruptedException {
        lock.lockInterruptibly();
        try {
            if (!admitsConversion(bytes)) {
                waiting++;
                try {
                    do {
                        changed.awaitNanos(RECHECK_NANOS);
                    } while (!admitsConversion(bytes));
                } finally {
                    waiting--;
                }
            }
            return reserve(bytes, true);
        } finally {
            lock.unlock();
        }
    }

    /** Reserves {@code bytes} for one conversion if admitted now, without waiting; null otherwise. */
    @Nullable
    public Permit tryAcquireConversion(long bytes) {
        lock.lock();
        try {
            return admitsConversion(bytes) ? reserve(bytes, true) : null;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Reserves {@code bytes} for one preload job if they fit the budget now and no conversion waits; null otherwise.
     * Never waits.
     */
    @Nullable
    public Permit tryAcquirePreload(long bytes) {
        lock.lock();
        try {
            return waiting == 0 && fits(bytes) ? reserve(bytes, false) : null;
        } finally {
            lock.unlock();
        }
    }

    /** Stops (true) or resumes (false) admitting new work; running work is not affected. */
    public void pause(boolean value) {
        lock.lock();
        try {
            if (paused != value) {
                paused = value;
                changed.signalAll();
            }
        } finally {
            lock.unlock();
        }
    }

    public boolean paused() {
        lock.lock();
        try {
            return paused;
        } finally {
            lock.unlock();
        }
    }

    /** Bytes reserved by the permits not yet released. */
    public long reserved() {
        lock.lock();
        try {
            return reserved;
        } finally {
            lock.unlock();
        }
    }

    /** Conversions waiting for admission. */
    int waiting() {
        lock.lock();
        try {
            return waiting;
        } finally {
            lock.unlock();
        }
    }

    private boolean admitsConversion(long bytes) {
        return !paused && conversions < Math.max(1, conversionThreads.getAsInt()) && fits(bytes);
    }

    private boolean fits(long bytes) {
        return reserved == 0 || reserved + bytes <= budget.getAsLong();
    }

    private Permit reserve(long bytes, boolean conversion) {
        if (bytes < 0) {
            throw new IllegalArgumentException("Negative reservation: " + bytes);
        }
        reserved += bytes;
        if (conversion) {
            conversions++;
        }
        return new Permit(bytes, conversion);
    }

    private void signal() {
        lock.lock();
        try {
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** 40% of the maximum heap, at most the memory the operating system has available now. */
    static long systemBudget() {
        return Math.min((long)(HEAP_SHARE * Runtime.getRuntime().maxMemory()), availableMemory());
    }

    /**
     * Physical memory the operating system can hand out without swapping: MemAvailable on Linux (the OS bean reports
     * only the free pages there, without the page cache it would give back), the OS bean's free memory elsewhere (the
     * available physical memory on Windows). Unknown is unlimited, which leaves the heap share.
     */
    static long availableMemory() {
        if (HAS_MEMINFO) {
            try (var lines = Files.lines(MEMINFO)) {
                var available = lines.filter(line -> line.startsWith("MemAvailable:")).findFirst();
                if (available.isPresent()) {
                    return Long.parseLong(available.get().replaceAll("[^0-9]", "")) * 1024;
                }
            } catch (Exception ignored) {
                // fall back to the OS bean
            }
        }
        try {
            if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os) {
                return os.getFreeMemorySize();
            }
        } catch (RuntimeException | LinkageError ignored) {
            // a JVM without the platform bean
        }
        return Long.MAX_VALUE;
    }

    /** One admitted reservation; closing releases it (more closes do nothing). */
    public final class Permit implements AutoCloseable {
        private final long bytes;
        private final boolean conversion;
        private boolean released;

        private Permit(long bytes, boolean conversion) {
            this.bytes = bytes;
            this.conversion = conversion;
        }

        public long bytes() {
            return bytes;
        }

        @Override
        public void close() {
            lock.lock();
            try {
                if (released) {
                    return;
                }
                released = true;
                reserved -= bytes;
                if (conversion) {
                    conversions--;
                }
                changed.signalAll();
            } finally {
                lock.unlock();
            }
        }
    }
}
