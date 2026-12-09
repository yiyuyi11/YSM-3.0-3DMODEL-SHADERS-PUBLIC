package com.elfmcys.ysm.model.catalog;

import com.elfmcys.ysm.model.catalog.source.ModelSourceResolver;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Counters of one finished catalog scan: how its model sources reached the catalog and where the time went.
 *
 * @param discovered model sources found by discovery
 * @param reused raw and legacy sources taken from the converted index under a matching reuse hint
 * @param converted sources this scan converted
 * @param direct current containers used in place
 * @param failed sources whose resolution failed
 * @param scanMillis wall time from the scan's start to its final candidate
 * @param conversionMillis conversion time summed over sources; workers convert in parallel
 * @param conversionWallMillis wall time from the first conversion's start to the last one's end
 * @param slowest the slowest conversions, slowest first, at most {@value #SLOWEST}
 */
public record CatalogScanStats(long scanId, ReloadStatus status, int discovered, int reused, int converted,
    int direct, int failed, long scanMillis, long conversionMillis, long conversionWallMillis,
    List<Conversion> slowest) {
    static final int SLOWEST = 3;

    public CatalogScanStats {
        Objects.requireNonNull(status, "status");
        slowest = List.copyOf(slowest);
    }

    /** The log line of this scan. */
    @Override
    public String toString() {
        return "Catalog scan " + scanId + " " + status + ": " + discovered + " sources, " + reused + " reused, "
            + converted + " converted, " + direct + " direct, " + failed + " failed in " + scanMillis
            + " ms; conversion " + conversionMillis + " ms summed, " + conversionWallMillis + " ms wall; slowest "
            + (slowest.isEmpty() ? "none"
                : slowest.stream().map(value -> value.location() + " " + value.millis() + " ms")
                    .collect(Collectors.joining(", ")));
    }

    /** @param location the converted source's catalog location */
    public record Conversion(String location, long millis) {
        public Conversion {
            Objects.requireNonNull(location, "location");
        }
    }

    /** Accumulates the outcomes of one scan; confined to its coordinator. */
    static final class Tally {
        private final long startedNanos = System.nanoTime();
        private final List<Timed> slowest = new ArrayList<>(SLOWEST + 1);
        private int discovered;
        private int reused;
        private int converted;
        private int direct;
        private int failed;
        private long conversionNanos;
        private long firstConversionStart = Long.MAX_VALUE;
        private long lastConversionEnd = Long.MIN_VALUE;

        void discovered(int sources) {
            discovered = sources;
        }

        void add(CatalogReconciler.ResolvedSource source) {
            if (source.error() != null) {
                failed++;
                return;
            }
            switch (source.origin()) {
                case DIRECT -> direct++;
                case REUSED -> reused++;
                case CONVERTED -> converted(source);
            }
        }

        private void converted(CatalogReconciler.ResolvedSource source) {
            ModelSourceResolver.Conversion conversion = source.conversion();
            converted++;
            conversionNanos += conversion.nanos();
            firstConversionStart = Math.min(firstConversionStart, conversion.startNanos());
            lastConversionEnd = Math.max(lastConversionEnd, conversion.endNanos());
            var key = source.observation().key();
            slowest.add(new Timed(key.root().location(key.relativePath()).value(), conversion.nanos()));
            slowest.sort(Comparator.comparingLong(Timed::nanos).reversed());
            if (slowest.size() > SLOWEST)
                slowest.remove(SLOWEST);
        }

        CatalogScanStats finish(long scanId, ReloadStatus status) {
            return new CatalogScanStats(scanId, status, discovered, reused, converted, direct, failed,
                millis(System.nanoTime() - startedNanos), millis(conversionNanos),
                converted == 0 ? 0 : millis(lastConversionEnd - firstConversionStart),
                slowest.stream().map(value -> new Conversion(value.location(), millis(value.nanos()))).toList());
        }

        private static long millis(long nanos) {
            return TimeUnit.NANOSECONDS.toMillis(nanos);
        }

        private record Timed(String location, long nanos) {
        }
    }
}
