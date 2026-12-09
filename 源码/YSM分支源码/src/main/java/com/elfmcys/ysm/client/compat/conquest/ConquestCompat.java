package com.elfmcys.ysm.client.compat.conquest;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.capability.PlayerAnimatableCapabilityProvider;
import com.elfmcys.ysm.config.ClientConfig;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.player.Player;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.fml.ModList;
import org.jetbrains.annotations.Nullable;

/**
 * Gd656conquest's client pose API (org.mods.gd656conquest.api.client.ConquestPoseApi, version {@value #API_VERSION}),
 * linked once by method handles, so YSM never links against a conquest class. The API answers on the client thread
 * only, while YSM evaluates its models on its own workers: at the end of every client tick the poses of the level's
 * players (the flags, the revive's progress, the bleed-out, the side a patient's reviver kneels on) are copied into
 * a snapshot the workers read ({@link #pose}). YSM registers itself as conquest's external pose owner of every player
 * YSM draws with a model that has the downed and revive clips ({@link ConquestPosePlayback}) while the ConquestPoses
 * toggle is on: conquest then plays no PlayerAnimator pose for that player.
 */
public final class ConquestCompat {
    public static final int DOWNED = 1;
    public static final int BEING_REVIVED = 2;
    public static final int REVIVING = 4;
    public static final int CALLING_HELP = 8;
    private static final String MOD_ID = "gd656conquest";
    private static final String API = "org.mods.gd656conquest.api.client.ConquestPoseApi";
    private static final int API_VERSION = 1;
    /** A reviver this near a patient (squared blocks) kneels by it; its offset across the body this far is a full side. */
    private static final double REVIVER_RANGE_SQR = 9;
    private static final double SIDE_REACH = 0.6;
    /** Ticks between drops of the clip knowledge of players no longer in the level. */
    private static final int PRUNE_TICKS = 100;

    /** A player's conquest pose as of the last client tick. */
    public record Pose(int flags, float reviveProgress, float bleedOut, float reviverSide) {
        public boolean has(int flag) {
            return (flags & flag) != 0;
        }
    }

    private static MethodHandle flags;
    private static MethodHandle reviveProgress;
    private static MethodHandle bleedOut;
    private static MethodHandle revision;
    private static MethodHandle setOwner;
    private static volatile boolean installed;
    private static boolean ownerRegistered;
    private static long lastRevision = Long.MIN_VALUE;
    /** Whether the snapshot has a patient being revived: its reviver's side follows the players' moves every tick. */
    private static boolean revived;
    private static int ticks;
    private static volatile Map<UUID, Pose> poses = Map.of();
    /** Per player, whether its model has the clips, as its pose controller last saw. */
    private static final Map<UUID, Boolean> CLIPS = new ConcurrentHashMap<>();

    private ConquestCompat() {}

    public static void init() {
        if (!ModList.get().isLoaded(MOD_ID)) {
            return;
        }
        try {
            var api = Class.forName(API, true, ConquestCompat.class.getClassLoader());
            var lookup = MethodHandles.publicLookup();
            var version = (int)lookup.findStaticGetter(api, "API_VERSION", int.class).invokeExact();
            if (version != API_VERSION) {
                YesSteveModel.LOGGER.warn("Conquest pose API version {} (YSM knows {}): conquest poses are off",
                    version, API_VERSION);
                return;
            }
            var ofPlayer = MethodType.methodType(float.class, UUID.class);
            flags = lookup.findStatic(api, "flags", MethodType.methodType(int.class, UUID.class));
            reviveProgress = lookup.findStatic(api, "reviveProgress", ofPlayer);
            bleedOut = lookup.findStatic(api, "bleedOut", ofPlayer);
            revision = lookup.findStatic(api, "revision", MethodType.methodType(long.class));
            setOwner = lookup.findStatic(api, "setExternalPoseOwner",
                MethodType.methodType(void.class, Predicate.class));
        } catch (Throwable missing) {
            YesSteveModel.LOGGER.warn("Conquest pose API unavailable: conquest poses are off", missing);
            return;
        }
        installed = true;
        MinecraftForge.EVENT_BUS.addListener(ConquestCompat::onClientTick);
    }

    public static boolean isInstalled() {
        return installed;
    }

    private static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END || !installed) {
            return;
        }
        try {
            if (!ownerRegistered) {
                Predicate<UUID> owner = ConquestCompat::owns;
                setOwner.invokeExact(owner);
                ownerRegistered = true;
            }
            refresh();
        } catch (Throwable failure) {
            YesSteveModel.LOGGER.error("Conquest pose API failed: conquest poses are off", failure);
            installed = false;
            poses = Map.of();
            CLIPS.clear();
        }
    }

    /** The level's players' poses into the snapshot: again when the API's revision moves or a patient is revived. */
    private static void refresh() throws Throwable {
        var level = Minecraft.getInstance().level;
        if (level == null) {
            poses = Map.of();
            lastRevision = Long.MIN_VALUE;
            revived = false;
            CLIPS.clear();
            return;
        }
        if (++ticks % PRUNE_TICKS == 0) {
            CLIPS.keySet().removeIf(player -> level.getPlayerByUUID(player) == null);
        }
        var now = (long)revision.invokeExact();
        if (now == lastRevision && !revived) {
            return;
        }
        lastRevision = now;
        var players = level.players();
        var raw = new HashMap<UUID, Integer>();
        for (var player : players) {
            var value = (int)flags.invokeExact(player.getUUID());
            if (value != 0) {
                raw.put(player.getUUID(), value);
            }
        }
        var next = new HashMap<UUID, Pose>();
        revived = false;
        for (var player : players) {
            var value = raw.get(player.getUUID());
            if (value == null) {
                continue;
            }
            var side = 0f;
            if ((value & BEING_REVIVED) != 0) {
                revived = true;
                side = reviverSide(player, players, raw);
            }
            next.put(player.getUUID(), new Pose(value, (float)reviveProgress.invokeExact(player.getUUID()),
                (float)bleedOut.invokeExact(player.getUUID()), side));
        }
        poses = Map.copyOf(next);
    }

    /**
     * The side of the patient its nearest reviver kneels on, as ysm.head_yaw turns (-1 its left, 1 its right): the
     * reviver's offset across the patient's body facing over {@value #SIDE_REACH} block; 0 without one in range.
     */
    private static float reviverSide(Player patient, Iterable<? extends Player> players, Map<UUID, Integer> raw) {
        Player nearest = null;
        var best = REVIVER_RANGE_SQR;
        for (var other : players) {
            var value = raw.get(other.getUUID());
            if (other == patient || value == null || (value & REVIVING) == 0) {
                continue;
            }
            var distance = other.distanceToSqr(patient);
            if (distance < best) {
                best = distance;
                nearest = other;
            }
        }
        if (nearest == null) {
            return 0;
        }
        var yaw = Math.toRadians(patient.yBodyRot);
        var across = -(nearest.getX() - patient.getX()) * Math.cos(yaw) - (nearest.getZ() - patient.getZ()) * Math.sin(yaw);
        return (float)Math.max(-1, Math.min(1, across / SIDE_REACH));
    }

    /** The player's pose as of the last client tick, null when it has none (any thread). */
    @Nullable
    public static Pose pose(UUID player) {
        return poses.get(player);
    }

    /** From the pose controller (any thread): whether this player's model has the clips. */
    static void observe(UUID player, boolean clips) {
        CLIPS.put(player, clips);
    }

    /** Conquest's external pose owner (client thread): see {@link #owns(Player)}. */
    private static boolean owns(UUID player) {
        var level = Minecraft.getInstance().level;
        var entity = level == null ? null : level.getPlayerByUUID(player);
        return entity != null && owns(entity);
    }

    /**
     * Whether YSM poses the player for conquest: the toggle is on and YSM draws the player with a model that has the
     * clips (its model shown, not a spectator).
     */
    private static boolean owns(Player player) {
        if (!installed || !ClientConfig.ENABLE_CONQUEST_POSES.get() || !CLIPS.getOrDefault(player.getUUID(), false)
            || player.isSpectator()) {
            return false;
        }
        var self = player == Minecraft.getInstance().player;
        if (self ? ClientConfig.DISABLE_SELF_MODEL.get() : ClientConfig.DISABLE_OTHER_MODEL.get()) {
            return false;
        }
        var model = player.getCapability(PlayerAnimatableCapabilityProvider.CAP).orElse(null);
        return model != null && model.isPresentationAllowed();
    }

    /** Whether YSM poses this player for conquest right now: it has a pose and YSM owns it (client thread). */
    public static boolean ownsActivePose(Player player) {
        return poses.containsKey(player.getUUID()) && owns(player);
    }
}
