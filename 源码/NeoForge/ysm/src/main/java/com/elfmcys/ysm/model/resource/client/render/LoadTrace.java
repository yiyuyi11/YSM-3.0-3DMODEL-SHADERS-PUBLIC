package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import java.util.Locale;
import java.util.Objects;
import org.jetbrains.annotations.Nullable;

/**
 * Stage timings of one render-target load, logged as one INFO line when its target is published: definition read and
 * parse, the rest of the shared preparation (expressions, animations, sounds), geometry bake with cache hits and misses,
 * mesh LOD, the textures (each from the shared texture table, the L2 cache or a decode), and the render-thread
 * publication with the video memory it uploaded. A candidate that is rejected logs nothing.
 *
 * <p>
 * Execution: stages record from whichever thread runs them, one after another; the methods synchronize so the
 * publication thread reads them whole. Bake and LOD record through {@link #current()}, which the build stage binds to
 * its worker, because the mesh LOD runtime re-enters the bake reflectively.
 */
public final class LoadTrace {
    private static final ThreadLocal<LoadTrace> CURRENT = new ThreadLocal<>();
    private static final double MIB = 1024.0 * 1024.0;

    private final long startedAt;
    private final String model;
    private final String target;
    private final ModelResourcePurpose purpose;
    private final String source;
    private long definitionNanos = -1;
    private long preparationNanos = -1;
    private long commonPreparationNanos = -1;
    private long mainPreparationNanos = -1;
    private long armPreparationNanos = -1;
    private long bakeNanos;
    private int bakeHits;
    private int bakeMisses;
    private long lodNanos;
    private int lodDepth;
    private long textureNanos;
    private String textures = "none";

    /**
     * @param model display path or hash of the model
     * @param target render target id and texture name
     * @param source where the model comes from (local, server, builtin)
     */
    public LoadTrace(long startedAt, String model, String target, ModelResourcePurpose purpose, String source) {
        this.startedAt = startedAt;
        this.model = Objects.requireNonNull(model, "model");
        this.target = Objects.requireNonNull(target, "target");
        this.purpose = Objects.requireNonNull(purpose, "purpose");
        this.source = Objects.requireNonNull(source, "source");
    }

    static @Nullable LoadTrace current() {
        return CURRENT.get();
    }

    /** Binds this trace to the calling worker until the returned scope closes. */
    Scope bind() {
        var previous = CURRENT.get();
        CURRENT.set(this);
        return () -> {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        };
    }

    synchronized void definition(long nanos) {
        definitionNanos = nanos;
    }

    synchronized void preparation(long nanos) {
        preparationNanos = nanos;
    }

    synchronized void commonPreparation(long nanos) {
        commonPreparationNanos = nanos;
    }

    synchronized void animationPreparation(long main, long arm) {
        mainPreparationNanos = main;
        armPreparationNanos = arm;
    }

    /** One geometry bake outside the LOD levels: a cache hit read the bake file, a miss baked it. */
    synchronized void bake(boolean hit, long nanos) {
        if (lodDepth > 0) {
            return;
        }
        bakeNanos += nanos;
        if (hit) {
            bakeHits++;
        } else {
            bakeMisses++;
        }
    }

    synchronized void enterLod() {
        lodDepth++;
    }

    synchronized void exitLod(long nanos) {
        if (--lodDepth == 0) {
            lodNanos += nanos;
        }
    }

    /** The textures' preparation time and each component's source, e.g. {@code uv=decode normal=l2}. */
    synchronized void textures(long nanos, String sources) {
        textureNanos = nanos;
        textures = sources;
    }

    /**
     * Logs the finished load.
     *
     * @param publishNanos render-thread publication, the upload included
     * @param uploadedBytes video memory this publication uploaded; zero when the textures came from the shared table
     * @param gpuBytes video memory the target accounts, shared textures included
     */
    synchronized void published(long publishNanos, long uploadedBytes, long gpuBytes) {
        YesSteveModel.LOGGER.info(
            "Model render target ready: model={} target={} purpose={} source={} totalMs={} definitionMs={} "
                + "preparationMs={} commonMs={} mainMs={} fpArmMs={} bakeMs={} (hits={} misses={}) lodMs={} textureMs={} [{}] publishMs={} "
                + "uploadedMiB={} gpuMiB={}",
            model, target, purpose.name().toLowerCase(Locale.ROOT), source, millis(System.nanoTime() - startedAt),
            definitionNanos < 0 ? "shared" : millis(definitionNanos),
            preparationNanos < 0 ? "shared" : millis(preparationNanos),
            optionalMillis(commonPreparationNanos), optionalMillis(mainPreparationNanos),
            optionalMillis(armPreparationNanos), millis(bakeNanos), bakeHits, bakeMisses,
            millis(lodNanos), millis(textureNanos), textures, millis(publishNanos), mib(uploadedBytes), mib(gpuBytes));
    }

    private static String optionalMillis(long nanos) {
        return nanos < 0 ? "-" : millis(nanos);
    }

    private static String millis(long nanos) {
        return Long.toString(Math.round(nanos / 1_000_000.0));
    }

    private static String mib(long bytes) {
        return String.format(Locale.ROOT, "%.1f", bytes / MIB);
    }

    /** Restores the previous binding of the worker. */
    @FunctionalInterface
    interface Scope extends AutoCloseable {
        @Override
        void close();
    }
}
