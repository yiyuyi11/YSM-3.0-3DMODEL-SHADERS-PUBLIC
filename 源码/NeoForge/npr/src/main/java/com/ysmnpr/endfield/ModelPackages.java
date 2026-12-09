package com.ysmnpr.endfield;

import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.config.ClientConfig;
import com.elfmcys.ysm.model.catalog.client.entry.ClientCatalogEntry;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.service.ClientModelService;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.jetbrains.annotations.Nullable;

/**
 * The NPR package of each YSM model, by model hash (AnimatableEntity#getModelHash). The package travels inside the
 * model (VRM extension ENDFIELD_npr, carried by the patched YSM import into the player target's data blob, see
 * ModelPackageData), so it arrives with YSM's own download, ysmguard's encryption and the server's content policy; it
 * is read back from YSM's client store (the data blob is there once YSM loaded the model to draw it) when the model is
 * first drawn, decoded on a worker thread and uploaded on the render thread. Until then, and for models without a
 * package, the generic look is used.
 *
 * <p>GPU memory: every uploaded package knows its bytes ({@link ModelPackage#gpuBytes}). In {@link #update}, before
 * the frame's {@link #get} calls, {@link PackageBudget} picks the packages to free: those not drawn for
 * {@code packageIdleSeconds}, and while the total exceeds {@code packageBudgetMB} the least recently drawn of those
 * not drawn in the last 2 s; never one drawn this frame, never the generic one. A freed package's entry goes back to
 * unread: the next draw of its model shows the generic look and reads the package again (its per-material maps through
 * the map cache's hit path, NprMapCache) until that read is uploaded. Its textures are deleted one frame later
 * (GlTexture).
 *
 * <p>Read-ahead ({@code packagePreload}, off by default; -Dysm.preload=false keeps it off): every 5 s in a world, the
 * models YSM's background preload holds get an entry whose worker job only builds and stores their map cache entry (no
 * image decode, nothing on the GPU); the package itself is read when the model is first drawn ({@link #preload}).
 * Render thread only, except the worker's jobs.
 */
final class ModelPackages {
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        var thread = new Thread(r, "endfield_npr model packages");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });
    private static final long RETRY_NANOS = 2_000_000_000L;
    private static final int MAX_ATTEMPTS = 30;
    private static final Map<ModelId, Entry> ENTRIES = new HashMap<>();
    /** -Dysm.preload=false, YSM's switch for its own background model preload, turns the package read-ahead off too. */
    private static final boolean PRELOAD = !"false".equalsIgnoreCase(System.getProperty("ysm.preload"));
    /** Between read-ahead scans, and from the first update in a world to the first scan. */
    private static final long PRELOAD_NANOS = 5_000_000_000L;
    /** Over the budget, packages drawn this recently stay. */
    private static final long RECENT_NANOS = 2_000_000_000L;
    /** The eviction check runs at most this often, and after every upload. */
    private static final long CHECK_NANOS = 1_000_000_000L;
    /** At most one summary line this often, only after a change. */
    private static final long SUMMARY_NANOS = 60_000_000_000L;
    /** When the next read-ahead scan is due; 0 until the first update after {@link #clear}. */
    private static long nextPreload;
    private static long nextCheck;
    /** When the last summary was logged (the first update after {@link #clear} starts the clock); 0 = not started. */
    private static long summaryAt;
    /** A package was uploaded or freed since the last summary. */
    private static boolean changed;
    @Nullable
    private static ModelPackage generic;

    private enum Kind { FOUND, NONE, RETRY, WARMED }

    /** A worker job's outcome; {@code nanos}: how long the job ran (store read, parse, decodes, maps). */
    private record Result(Kind kind, @Nullable ModelPackage.Decoded decoded, String detail, long nanos) {
    }

    private static final class Entry {
        /** The uploaded package, the generic one (none, unreadable), or null: not read (new, read-ahead, freed). */
        @Nullable
        ModelPackage ready;
        @Nullable
        CompletableFuture<Result> loading;
        /** Reads (and read-aheads) start from this time on (System.nanoTime: its origin is arbitrary). */
        long retryAt = System.nanoTime();
        int attempts;
        /** Drawn since the entry was made or its package freed: {@link #update} reads the package in full. */
        boolean wanted;
        /** Read-ahead done (the map cache entry stored, or none needed): no warm job for it. */
        boolean warmed;
        /** The last {@link #get} (System.nanoTime) and its frame (NprLod.frame): the budget's recency. */
        long drawnNanos = System.nanoTime();
        long drawnFrame = -1L;
    }

    /** YSM's store does not hold the model's data (yet): a RETRY result. */
    private static final class NotStored extends Exception {
        NotStored(String detail) {
            super(detail, null, false, false);
        }
    }

    private ModelPackages() {}

    static ModelPackage generic() {
        if (generic == null) {
            generic = ModelPackage.generic();
        }
        return generic;
    }

    /**
     * Takes in finished reads (uploads their textures), frees packages past the budget or idle, and starts due reads;
     * from NprRenderer's draws, outside entity rendering (so the uploads never disturb another renderer's GL state),
     * before the frame's {@link #get} calls.
     */
    static void update() {
        generic();
        var now = System.nanoTime();
        if (summaryAt == 0L) {
            summaryAt = now;
        }
        var uploaded = false;
        for (var it = ENTRIES.entrySet().iterator(); it.hasNext(); ) {
            var e = it.next();
            var hash = e.getKey();
            var entry = e.getValue();
            var loading = entry.loading;
            if (loading == null || !loading.isDone()) {
                continue;
            }
            entry.loading = null;
            var result = loading.getNow(new Result(Kind.RETRY, null, "read failed", 0L));
            switch (result.kind()) {
                case FOUND -> {
                    var start = System.nanoTime();
                    var p = ModelPackage.upload(hash.toString(), result.decoded());
                    entry.ready = p;
                    uploaded = true;
                    changed = true;
                    EndfieldNpr.LOG.info("Endfield NPR package of model {}: {} MB on the GPU, read and decoded in {} "
                        + "ms, uploaded in {} ms (SDF {}, highlight {}, matcap {}, LUT {}, {} overlay layers, {} silk "
                        + "stocking values)", hash, mb(p.gpuBytes), result.nanos() / 1_000_000,
                        (System.nanoTime() - start) / 1_000_000, p.hasSdf(), p.hasHighlight(), p.hasMatcap(),
                        p.lut != 0, p.overlays.size(), p.silkOverrides);
                }
                case WARMED -> entry.warmed = true;
                case NONE -> {
                    entry.ready = generic;
                    EndfieldNpr.LOG.info("Endfield NPR: model {} carries no NPR package ({}); generic look", hash,
                        result.detail());
                }
                case RETRY -> {
                    if (!entry.wanted) {
                        // read-ahead of a model YSM has not stored yet (a server model it has not downloaded): a later
                        // scan takes it again
                        it.remove();
                        continue;
                    }
                    if (++entry.attempts >= MAX_ATTEMPTS) {
                        entry.ready = generic;
                        EndfieldNpr.LOG.warn("Endfield NPR: could not read the NPR package of model {} ({}); "
                            + "generic look", hash, result.detail());
                    } else {
                        if (entry.attempts == 1) {
                            EndfieldNpr.LOG.info("Endfield NPR: NPR package of model {} not readable yet ({}); "
                                + "retrying", hash, result.detail());
                        }
                        entry.retryAt = now + RETRY_NANOS;
                    }
                }
            }
        }
        // A first load drew its per-material layers as RGBA8; their BC7 copy takes their place once encoded.
        for (var e : ENTRIES.entrySet()) {
            var p = e.getValue().ready;
            if (p != null && p != generic && p.takeMapsUpgrade()) {
                changed = true;
                EndfieldNpr.LOG.info("Endfield NPR: per-material maps of model {} now BC7: {} MB on the GPU",
                    e.getKey(), mb(p.gpuBytes));
            }
        }
        if (uploaded || now - nextCheck >= 0L) {
            nextCheck = now + CHECK_NANOS;
            evict(now);
        }
        // full reads of the drawn models first; a read-ahead only while the worker is idle, so a model drawn meanwhile
        // waits behind one warm job at most
        var busy = false;
        for (var e : ENTRIES.entrySet()) {
            var entry = e.getValue();
            if (entry.wanted && entry.ready == null && entry.loading == null && now - entry.retryAt >= 0L) {
                var hash = e.getKey();
                var settings = NprMapCache.Settings.current();
                entry.loading = CompletableFuture.supplyAsync(() -> read(hash, settings), WORKER)
                    .exceptionally(failure -> new Result(Kind.RETRY, null, failure.toString(), 0L));
            }
            busy |= entry.loading != null;
        }
        if (!busy && preloadOn()) {
            for (var e : ENTRIES.entrySet()) {
                var entry = e.getValue();
                if (!entry.wanted && !entry.warmed && entry.ready == null && now - entry.retryAt >= 0L) {
                    var hash = e.getKey();
                    var settings = NprMapCache.Settings.current();
                    entry.loading = CompletableFuture.supplyAsync(() -> warm(hash, settings), WORKER)
                        .exceptionally(failure -> new Result(Kind.RETRY, null, failure.toString(), 0L));
                    break;
                }
            }
        }
        preload(now);
        summary(now);
    }

    /**
     * Frees the packages {@link PackageBudget} picks (packageIdleSeconds, packageBudgetMB). The entry goes back to
     * unread: its model shows the generic look on its next draw, which reads the package again.
     */
    private static void evict(long now) {
        var residents = new ArrayList<PackageBudget.Resident<ModelId>>();
        for (var e : ENTRIES.entrySet()) {
            var entry = e.getValue();
            var p = entry.ready;
            if (p != null) {
                residents.add(new PackageBudget.Resident<>(e.getKey(), p == generic ? 0L : p.gpuBytes,
                    entry.drawnNanos, entry.drawnFrame, p == generic));
            }
        }
        var budgetMB = Math.max(0f, NprConfig.f("packageBudgetMB"));
        var idleSeconds = Math.max(0f, NprConfig.f("packageIdleSeconds"));
        var evictions = PackageBudget.select(residents, now, NprLod.frame, (long)(budgetMB * (1 << 20)),
            (long)(idleSeconds * 1e9), RECENT_NANOS);
        for (var eviction : evictions) {
            var entry = ENTRIES.get(eviction.key());
            var p = entry.ready;
            entry.ready = null;
            entry.wanted = false; // read again on its next draw
            entry.warmed = true; // its maps are in the map cache: the read-ahead leaves it alone
            entry.attempts = 0;
            entry.retryAt = now;
            p.close();
            changed = true;
            var seconds = eviction.idleNanos() / 1_000_000_000L;
            EndfieldNpr.LOG.info("Endfield NPR: package of model {} freed from the GPU ({} MB, {})", eviction.key(),
                mb(eviction.bytes()), eviction.reason() == PackageBudget.Reason.IDLE
                    ? "not drawn for " + seconds + " s, packageIdleSeconds " + fmt(idleSeconds)
                    : "over packageBudgetMB " + fmt(budgetMB) + ", least recently drawn, " + seconds + " s ago");
        }
    }

    /** At most every minute, after a change: how many packages are on the GPU and their size. */
    private static void summary(long now) {
        if (!changed || now - summaryAt < SUMMARY_NANOS) {
            return;
        }
        changed = false;
        summaryAt = now;
        var count = 0;
        var bytes = 0L;
        for (var entry : ENTRIES.values()) {
            if (entry.ready != null && entry.ready != generic) {
                count++;
                bytes += entry.ready.gpuBytes;
            }
        }
        EndfieldNpr.LOG.info("Endfield NPR: {} model packages on the GPU, {} MB (packageBudgetMB {})", count, mb(bytes),
            fmt(NprConfig.f("packageBudgetMB")));
    }

    private static boolean preloadOn() {
        return PRELOAD && NprConfig.bool("packagePreload");
    }

    /**
     * Every {@link #PRELOAD_NANOS} in a world with {@code packagePreload}, the models YSM's background preload holds
     * (the server's and local models the content policy permits, not YSM's builtin models; the first
     * ModelRetentionCount by path) get a read-ahead entry: {@link #warm} stores their map cache entry, so a switch to
     * one of them reads its maps from the cache. A model whose data YSM has not stored yet is dropped on its failed
     * read and taken again by a later scan.
     */
    private static void preload(long now) {
        if (!preloadOn()) {
            return;
        }
        if (nextPreload == 0) {
            nextPreload = now + PRELOAD_NANOS;
        }
        if (now - nextPreload < 0) {
            return;
        }
        nextPreload = now + PRELOAD_NANOS;
        var service = ClientModelService.current().orElse(null);
        if (service == null) {
            return;
        }
        try {
            var catalog = service.catalog();
            catalog.models().values().stream()
                .filter(m -> !m.builtin() && catalog.permitsRuntimeContent(m.modelHash()))
                .sorted(Comparator.comparing(ClientCatalogEntry::displayPath))
                .limit(ClientConfig.MODEL_RETENTION_COUNT.get()).map(ClientCatalogEntry::modelHash)
                .filter(hash -> !ENTRIES.containsKey(hash)).forEach(hash -> ENTRIES.put(hash, new Entry()));
        } catch (RuntimeException notReady) {
            // YSM's catalog or its config is not ready yet: the next scan tries again
        }
    }

    /**
     * The model's package, or the generic one (no package, or not read yet: the next {@link #update} starts the read);
     * after this frame's {@link #update}. Marks the package drawn now, for the budget.
     */
    static ModelPackage get(@Nullable ModelId hash) {
        if (hash == null) {
            return generic();
        }
        var entry = ENTRIES.get(hash);
        if (entry == null) {
            entry = new Entry();
            ENTRIES.put(hash, entry);
        }
        if (!entry.wanted && entry.ready == null) {
            EndfieldNpr.LOG.info("Endfield NPR: reading the NPR package of model {}", hash);
        }
        entry.wanted = true;
        entry.drawnNanos = System.nanoTime();
        entry.drawnFrame = NprLod.frame;
        return entry.ready != null ? entry.ready : generic();
    }

    /**
     * Whether the model's package as uploaded now says sheer (sheerFabric), for its depth prepass in the pack's gbuffer
     * phase, before this frame's {@link #update} and {@link #get}: marks nothing drawn and starts no read. When this
     * frame's update then uploads or frees her package, her cloth is drawn opaque this frame (NprRenderer blends it only
     * after a prepass that left it out).
     */
    static boolean sheer(@Nullable ModelId hash) {
        var entry = hash != null ? ENTRIES.get(hash) : null;
        return entry != null && entry.ready != null && entry.ready.sheer;
    }

    /** Frees every package (leaving a server: hashes may come back, packages are read again). */
    static void clear() {
        for (var entry : ENTRIES.values()) {
            if (entry.ready != null && entry.ready != generic) {
                entry.ready.close();
            }
            if (entry.loading != null) {
                entry.loading.thenAccept(r -> {
                    if (r.decoded() != null) {
                        r.decoded().close();
                    }
                });
            }
        }
        ENTRIES.clear();
        GlTexture.deleteQueued(); // the world is gone: no draw of these packages follows
        nextPreload = 0;
        nextCheck = 0;
        summaryAt = 0;
        changed = false;
    }

    /** Worker thread: the package bytes from YSM's store of this model, parsed and decoded. */
    private static Result read(ModelId hash, NprMapCache.Settings settings) {
        var start = System.nanoTime();
        byte[] bytes;
        try {
            bytes = stored(hash);
        } catch (NotStored failure) {
            return new Result(Kind.RETRY, null, failure.getMessage(), System.nanoTime() - start);
        }
        if (bytes == null) {
            return new Result(Kind.NONE, null, "no " + ModelPackageData.GEO_KEY + " entry", System.nanoTime() - start);
        }
        try {
            var parsed = ModelPackageData.parse(bytes);
            var decoded = ModelPackage.decode(parsed, bytes, hash.toString(), settings);
            return new Result(Kind.FOUND, decoded, "", System.nanoTime() - start);
        } catch (Exception failure) {
            return new Result(Kind.NONE, null, "malformed package: " + failure, System.nanoTime() - start);
        }
    }

    /**
     * Worker thread, read-ahead: only the model's per-material map cache entry (built and stored when missing); no
     * lookup image is decoded and nothing waits for the GPU. A model without a package resolves to the generic look.
     */
    private static Result warm(ModelId hash, NprMapCache.Settings settings) {
        var start = System.nanoTime();
        byte[] bytes;
        try {
            bytes = stored(hash);
        } catch (NotStored failure) {
            return new Result(Kind.RETRY, null, failure.getMessage(), System.nanoTime() - start);
        }
        if (bytes == null) {
            return new Result(Kind.NONE, null, "no " + ModelPackageData.GEO_KEY + " entry", System.nanoTime() - start);
        }
        ModelPackageData.Parsed parsed;
        try {
            parsed = ModelPackageData.parse(bytes);
        } catch (Exception failure) {
            return new Result(Kind.NONE, null, "malformed package: " + failure, System.nanoTime() - start);
        }
        if (!parsed.materials().isEmpty()) {
            try {
                NprMapCache.warm(parsed, bytes, settings, NprMapCache.directory(), hash.toString());
            } catch (IOException | RuntimeException failure) {
                // the full read on the model's first draw meets the same failure and settles its look
                EndfieldNpr.LOG.warn("Endfield NPR: read-ahead of the per-material maps of model {} failed ({})",
                    hash, failure.toString());
            }
        }
        return new Result(Kind.WARMED, null, "", System.nanoTime() - start);
    }

    /** Worker thread: the endfield_npr entry of the model's data blob in YSM's store, null when it has none. */
    @Nullable
    private static byte[] stored(ModelId hash) throws NotStored {
        var service = ClientModelService.current();
        if (service.isEmpty()) {
            throw new NotStored("YSM client model service not running");
        }
        var entry = service.get().catalog().find(hash);
        if (entry.isEmpty()) {
            throw new NotStored("model not in YSM's client catalog");
        }
        var content = entry.get().content();
        // a server model's data blob is read from what YSM cached when it loaded the model (never fetched here):
        // a remote model's chunk source reads YSM's verified local cache only
        var chunks = content.chunks();
        try {
            var view = content.modelFile();
            var player = view.getPlayer();
            var data = view.getFileView().readBlobPayload(() -> false, chunks, player.descriptor().blobId(),
                BufferType.ARRAY);
            return ModelPackageData.findGeoEntry(data.nio(), ModelPackageData.GEO_KEY);
        } catch (Exception failure) {
            throw new NotStored(failure.toString());
        }
    }

    private static String mb(long bytes) {
        return String.format(Locale.ROOT, "%.1f", bytes / (double)(1 << 20));
    }

    private static String fmt(float value) {
        return value == (long)value ? Long.toString((long)value) : Float.toString(value);
    }
}
