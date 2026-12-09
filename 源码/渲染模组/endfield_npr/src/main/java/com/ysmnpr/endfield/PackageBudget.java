package com.ysmnpr.endfield;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Which model packages leave the GPU ({@link ModelPackages}), decided from the resident packages alone. Plain Java, no
 * Minecraft or GL types: tools/budget-check.sh tests it offline.
 * <ol>
 * <li>Never the generic package (the look of every model without one; its bytes do not count) and never a package
 * drawn in the current frame.</li>
 * <li>Idle: a package not drawn for {@code idleNanos} goes ({@code idleNanos} &lt;= 0: never by time).</li>
 * <li>Budget: while the packages' bytes exceed {@code budgetBytes}, the least recently drawn of those not drawn in the
 * last {@code recentNanos} go, oldest first. Packages drawn more recently stay, even over the budget.</li>
 * </ol>
 */
final class PackageBudget {
    enum Reason { IDLE, BUDGET }

    /**
     * One package on the GPU.
     *
     * @param bytes its GPU memory
     * @param drawnNanos System.nanoTime() of its last draw
     * @param drawnFrame the frame of its last draw
     * @param generic the shared generic package
     */
    record Resident<K>(K key, long bytes, long drawnNanos, long drawnFrame, boolean generic) {
    }

    /** A package to free, why, and how long it has not been drawn. */
    record Eviction<K>(K key, long bytes, Reason reason, long idleNanos) {
    }

    private PackageBudget() {}

    /** The packages to free at {@code now} in {@code frame}: the idle ones, then the budget ones oldest first. */
    static <K> List<Eviction<K>> select(List<Resident<K>> residents, long now, long frame, long budgetBytes,
        long idleNanos, long recentNanos) {
        var evictions = new ArrayList<Eviction<K>>();
        var candidates = new ArrayList<Resident<K>>();
        var total = 0L;
        for (var r : residents) {
            if (r.generic()) {
                continue;
            }
            total += r.bytes();
            if (r.drawnFrame() == frame) {
                continue; // drawn in this frame: stays, whatever the clock says
            }
            var idle = now - r.drawnNanos(); // a difference: System.nanoTime() values compare only that way
            if (idleNanos > 0L && idle >= idleNanos) {
                evictions.add(new Eviction<>(r.key(), r.bytes(), Reason.IDLE, idle));
                total -= r.bytes();
            } else if (idle >= recentNanos) {
                candidates.add(r);
            }
        }
        if (total > budgetBytes) {
            // least recently drawn first: the longest since the last draw, then the oldest frame
            candidates.sort(Comparator.<Resident<K>>comparingLong(r -> r.drawnNanos() - now)
                .thenComparingLong(Resident::drawnFrame));
            for (var r : candidates) {
                if (total <= budgetBytes) {
                    break;
                }
                evictions.add(new Eviction<>(r.key(), r.bytes(), Reason.BUDGET, now - r.drawnNanos()));
                total -= r.bytes();
            }
        }
        return evictions;
    }
}
