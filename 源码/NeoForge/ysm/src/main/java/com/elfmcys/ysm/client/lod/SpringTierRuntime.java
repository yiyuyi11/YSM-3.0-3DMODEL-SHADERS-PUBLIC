package com.elfmcys.ysm.client.lod;

import com.elfmcys.ysm.api.rendering.event.RenderModelEvent;
import com.elfmcys.ysm.config.ClientConfig;
import com.elfmcys.ysm.geckolib3.geo.animated.GeoModelState;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;

/**
 * Crowd tiers of the spring physics (docs/architecture/rendering/crowd-physics.md), after Unreal's animation budget
 * allocator: with many characters in view only a few run the full secondary physics.
 * <ul>
 * <li>ISLAND: the local player (config OwnClothIsland) and the nearest ClothIslandNearest others within
 * ClothIslandDistance blocks run their model's XPBD cloth island at the full rate;</li>
 * <li>MID: other characters run the model's default springs (as the model would without "cloth_solver": "xpbd") at
 * CrowdSpringRate steps per second, drawn between steps in the body's frame (no lag behind a walking body);</li>
 * <li>OFF: beyond SpringsOffDistance blocks, or beyond the nearest SpringsNearest others, no springs step: every chain
 * keeps the shape it had, carried by its bones, and the springs go on from there at rest when the character comes
 * nearer (never from the animated pose).</li>
 * </ul>
 * A character not drawn for a quarter of a second (off screen, culled) is OFF until it is drawn again. Native
 * (NativeModelState.setSpringTier) keeps the tails across a change and blends the drawn tails, carried by their bones,
 * over 0.5 s; here, a character must want a new tier for half a second before it changes (at once when it comes back
 * into view), island members rank as if 15% nearer, and a distance limit holds 5% beyond itself for those already
 * inside it, so characters at a boundary do not flip back and forth.
 *
 * <p>Hooks: {@code GeoReplacedEntityRenderer.renderPrepared} passes each level-pass RenderModelEvent to
 * {@link #observe}; {@code AnimationParallelTicker.scheduleAll} calls {@link #beginFrame} before the frame's
 * extractions; {@code GeoModelState.extract} calls {@link #apply} on the extracting thread. States never drawn in the
 * level pass (GUI and paper-doll states, the local player in first person) keep their tier or the native default, the
 * island at the full rate.
 */
public final class SpringTierRuntime {
    /** Tier codes of {@link State}; NONE leaves the native default. */
    static final int NONE = -1;
    static final int ISLAND = 0;
    static final int FULL = 1;
    static final int MID = 2;
    static final int OFF = 3;

    private static final float FULL_RATE = 120f;
    private static final long DWELL_NANOS = 500_000_000L;
    private static final long UNSEEN_NANOS = 250_000_000L;
    private static final double MEMBER_RANK = 0.85;
    private static final double MARGIN = 0.05;

    private static final ArrayList<Observed> OBSERVED = new ArrayList<>();
    private static final ArrayList<Observed> OTHERS = new ArrayList<>();
    /** Every state observed as another character, for the unseen rule; weak, they go with their entity. */
    private static final Map<State, Boolean> KNOWN = Collections.synchronizedMap(new WeakHashMap<>());
    private static long frame;
    /** Shadow pass: this frame's candidates (entity id to camera distance), and last frame's ranking. */
    private static final it.unimi.dsi.fastutil.ints.Int2DoubleOpenHashMap SHADOW_SEEN =
        new it.unimi.dsi.fastutil.ints.Int2DoubleOpenHashMap();
    private static it.unimi.dsi.fastutil.ints.IntOpenHashSet shadowCasters = new it.unimi.dsi.fastutil.ints.IntOpenHashSet();
    private static it.unimi.dsi.fastutil.ints.IntOpenHashSet shadowRanked = new it.unimi.dsi.fastutil.ints.IntOpenHashSet();
    private static double shadowDistance = 16.0;
    private static volatile float midRate = 30f;

    /** A GeoModelState's tier. */
    public static final class State {
        /** The tier the next extraction applies (render thread writes, the extracting thread reads). */
        volatile int want = NONE;
        // extracting thread only: the tier and rate the latest extraction applied
        int applied = NONE;
        float appliedRate;
        // render thread only
        int current = NONE;
        int pending = NONE;
        long pendingSince;
        long seenNanos;
        long observedFrame = -1;
        boolean unseen;
    }

    private record Observed(State state, double distance, boolean local) {
    }

    private SpringTierRuntime() {
    }

    /** A RenderModelEvent about to be posted: level-pass draws of characters record their distance to the camera. */
    public static void observe(Object posted) {
        if (!(posted instanceof RenderModelEvent event) || !(event.target() instanceof Entity entity)) {
            return;
        }
        var data = event.renderData();
        var ctx = data.ctx;
        if (ctx == null || !ctx.immutable() || !ctx.level() || ctx.irisShadow() || ctx.firstPersonMod()
            || ctx.inventory() || ctx.paperDoll() || ctx.offScreen()) {
            return;
        }
        var state = data.modelState.springTier();
        if (state.observedFrame == frame) {
            return; // second level-pass draw of the same state this frame
        }
        state.observedFrame = frame;
        var mc = Minecraft.getInstance();
        var cam = mc.gameRenderer.getMainCamera().getPosition();
        var pos = entity.getPosition(mc.getTimer().getGameTimeDeltaPartialTick(false));
        double dx = pos.x - cam.x, dy = pos.y + entity.getBbHeight() * 0.5 - cam.y, dz = pos.z - cam.z;
        OBSERVED.add(new Observed(state, Math.sqrt(dx * dx + dy * dy + dz * dz), entity == mc.player));
    }

    /** Start of a frame (render thread, before the frame's extractions): last frame's draws choose the tiers. */
    public static void beginFrame() {
        frame++;
        var now = System.nanoTime();
        var config = Config.read();
        midRate = config.midRate;
        chooseShadowCasters(config);
        for (var observed : OBSERVED) {
            observed.state.seenNanos = now;
            if (observed.local) {
                decide(observed.state, config.ownIsland ? ISLAND : FULL, now, true);
            } else {
                OTHERS.add(observed);
                KNOWN.put(observed.state, Boolean.TRUE);
            }
        }
        OBSERVED.clear();
        OTHERS.sort(Comparator.comparingDouble(o -> o.distance * (o.state.current == ISLAND ? MEMBER_RANK : 1.0)));
        var islands = 0;
        for (var rank = 0; rank < OTHERS.size(); rank++) {
            var state = OTHERS.get(rank).state;
            var distance = OTHERS.get(rank).distance;
            int want;
            if (config.springsNearest > 0 && rank >= config.springsNearest || config.offDistance > 0
                && distance > config.offDistance * (state.current == OFF ? 1 - MARGIN : 1 + MARGIN)) {
                want = OFF;
            } else if (islands < config.islandNearest
                && distance < config.islandDistance * (state.current == ISLAND ? 1 + MARGIN : 1 - MARGIN)) {
                want = ISLAND;
                islands++;
            } else {
                want = MID;
            }
            decide(state, want, now, state.unseen);
            state.unseen = false;
        }
        OTHERS.clear();
        // characters not drawn for a while (off screen, culled) run no springs until they are drawn again
        synchronized (KNOWN) {
            for (var state : KNOWN.keySet()) {
                if (state.current != OFF && state.current != NONE && now - state.seenNanos > UNSEEN_NANOS) {
                    state.current = OFF;
                    state.pending = NONE;
                    state.want = OFF;
                    state.unseen = true;
                }
            }
        }
    }

    /** The first tier and changes out of view apply at once; others once wanted for the dwell. */
    private static void decide(State state, int want, long now, boolean immediate) {
        if (want == state.current) {
            state.pending = NONE;
            return;
        }
        if (!immediate && state.current != NONE) {
            if (want != state.pending) {
                state.pending = want;
                state.pendingSince = now;
                return;
            }
            if (now - state.pendingSince < DWELL_NANOS) {
                return;
            }
        }
        state.current = want;
        state.pending = NONE;
        state.want = want;
    }

    /** Before {@code GeoModelState.extract} hands its state to native (extracting thread): its tier, when it changed. */
    public static void apply(GeoModelState geoState) {
        var state = geoState.springTier();
        var want = state.want;
        if (want == NONE) {
            return;
        }
        var rate = switch (want) {
            case MID -> midRate;
            case OFF -> 0f;
            default -> FULL_RATE;
        };
        if (want == state.applied && rate == state.appliedRate) {
            return;
        }
        if (geoState.getNativeState().setSpringTier(want == ISLAND, rate)) {
            state.applied = want;
            state.appliedRate = rate;
        }
    }

    /**
     * Shader pack shadow pass (a player's draw in the Iris/Oculus shadow pass, render thread): whether this character
     * casts a shadow. The local player always does; of the others, the nearest ShadowCasterNearest within
     * ShadowCasterDistance blocks of the camera, ranked by last frame's shadow pass (a character it did not see casts
     * while within the distance). The rest are skipped, YSM's draw and the vanilla one alike.
     */
    public static boolean castsShadow(Entity entity) {
        var mc = Minecraft.getInstance();
        if (entity == mc.player) {
            return true;
        }
        var cam = mc.gameRenderer.getMainCamera().getPosition();
        var distance = Math.sqrt(entity.distanceToSqr(cam));
        SHADOW_SEEN.put(entity.getId(), distance);
        return shadowCasters.contains(entity.getId())
            || !shadowRanked.contains(entity.getId()) && distance < shadowDistance;
    }

    private static void chooseShadowCasters(Config config) {
        shadowDistance = config.shadowDistance;
        shadowRanked = new it.unimi.dsi.fastutil.ints.IntOpenHashSet(SHADOW_SEEN.keySet());
        var ids = SHADOW_SEEN.keySet().toIntArray();
        it.unimi.dsi.fastutil.ints.IntArrays.quickSort(ids,
            (a, b) -> Double.compare(SHADOW_SEEN.get(a), SHADOW_SEEN.get(b)));
        var casters = new it.unimi.dsi.fastutil.ints.IntOpenHashSet();
        for (var i = 0; i < ids.length && i < config.shadowNearest; i++) {
            if (SHADOW_SEEN.get(ids[i]) < config.shadowDistance) {
                casters.add(ids[i]);
            }
        }
        shadowCasters = casters;
        SHADOW_SEEN.clear();
    }

    /** The tier configuration, read once per frame. */
    private record Config(boolean ownIsland, int islandNearest, double islandDistance, float midRate, double offDistance,
        int springsNearest, int shadowNearest, double shadowDistance) {
        static Config read() {
            try {
                return new Config(ClientConfig.OWN_CLOTH_ISLAND.get(), ClientConfig.CLOTH_ISLAND_NEAREST.get(),
                    ClientConfig.CLOTH_ISLAND_DISTANCE.get(), ClientConfig.CROWD_SPRING_RATE.get(),
                    ClientConfig.SPRINGS_OFF_DISTANCE.get(), ClientConfig.SPRINGS_NEAREST.get(),
                    ClientConfig.SHADOW_CASTER_NEAREST.get(), ClientConfig.SHADOW_CASTER_DISTANCE.get());
            } catch (IllegalStateException | NullPointerException e) {
                return new Config(true, 2, 16.0, 30f, 24.0, 0, 4, 16.0); // config not loaded yet: the defaults
            }
        }
    }
}
