package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.format.parser.EndfieldLocomotion.Clip;
import com.elfmcys.ysm.format.parser.EndfieldLocomotion.Data;
import com.elfmcys.ysm.format.parser.EndfieldLocomotion.Frame;
import com.elfmcys.ysm.format.parser.EndfieldLocomotion.Keys;
import com.elfmcys.ysm.format.parser.EndfieldLocomotion.Mount;
import com.elfmcys.ysm.format.parser.EndfieldLocomotion.Target;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/**
 * Walk and run starts and stops retargeted from Endfield's own girl clips (A_actor_girl_run / sprint _start_l and
 * _stop_l, mounts prepared by motion/from_locodata.py) through {@link EndfieldLocomotion}'s IK, warped to Minecraft's
 * movement so that planted feet stay planted.
 *
 * <p>
 * Minecraft moves the body itself: from rest it pushes a fixed amount per tick against a ground friction of 0.546 per
 * tick, and on release the speed decays by that friction (a walk stops in 0.26 blocks, a sprint in 0.34). The clips
 * keep their own timing; only their feet are placed anew. Every contact a clip makes is pinned to the world: feet
 * planted when the transition begins stay where the loop put them, later contacts are anchored to the end of the
 * transition (the stop's final stance is the idle stance exactly) and, for the start, blend from the start of the
 * clip to the loop it hands off to. Between contacts a foot follows the clip's own swing, stretched between the
 * pinned spots. The body (chest, hands, head) plays the clip as it is, blended from the loop over its first
 * {@link #BLEND} seconds (stops) or into the loop over its last (starts).
 *
 * <p>
 * Stops: the loop plays at N ticks per cycle (N = its length in ticks, rounded; the runtime plays it at that pace), so a
 * release always falls on one of N phases. Each phase k gets loco:walk_stop_k_l or _r: the game's stop entered where
 * its sync phase meets the loop's (the stop clip covers half a gait cycle before its braking step; the other half is
 * the mirrored clip, braking on the right foot). From the moment nothing depends on the entry any more, the stops of a
 * side share loco:walk_settle_l / _r, which ends exactly on idle's first frame. Starts: loco:walk_start leaves idle's
 * first frame and ends exactly on the loop at the phase the game's start hands off to (snapped to the tick grid).
 *
 * <p>
 * The sprint stop (gait run) is a stomp brake rather than the game's crouch and small steps (user request, references
 * in ~/ysm/refs/brake): the braking foot is thrust forward over at least STOMP_KICK seconds and planted heel first well
 * ahead of the hips (pose() drops the hips onto the nearly straight front leg), skids a few centimetres with ease-out
 * and slaps flat with a short dip. Only the legs and where the body is change: trunk, head and arms play the game's stop
 * as every stop does, and the feet keep only the clip's pitch (toes up or down), pointing along the travel as idle's.
 * The walk's stops and the armed run's (the jog's stop at sprint speed) stay the game's.
 */
final class LocoTransitions {
    static final String PREFIX = "loco:";
    private static final float TICK = 0.05f;
    /** Ground friction per tick (block slipperiness 0.6 times 0.91). */
    private static final float FRICTION = 0.546f;
    /**
     * Seconds over which the body goes from the loop into a stop, or from a start into the loop (the sprint stop leans
     * back some 30 degrees from its first frame; quicker blends whip the trunk and legs).
     */
    private static final float BLEND = 0.25f;
    /** Seconds over which a start leaves the idle stance for the game's first frame. */
    private static final float START_BLEND = 0.1f;
    /** Seconds after a stop's entry by which Minecraft's body is at rest (0.546^9: under 0.5 % still to go). */
    private static final float AT_REST = 0.45f;
    /** Seconds over which a settle eases into idle's first frame. */
    private static final float IDLE_BLEND = 0.25f;
    /** A loop's ankle counts as planted within this height of its lowest (2 cm on the source body). */
    static final float PLANTED_PX = 0.02f * 20f / 0.946f;
    /**
     * A stop's braking foot swings to its first contact at most this many times as fast as the loop would have swung it
     * down (the game's compressed lead-in otherwise snaps a trailing foot forward).
     */
    private static final float BRAKE_PACE = 1.25f;
    /** Share of the way from the loop's held-item pose mean to idle's at which a stop hands over to its settle. */
    private static final float SETTLE_MEAN = 0.5f;
    /** Where a stomp's braking foot rests, ahead of the body, in leg lengths. */
    private static final float STOMP_AHEAD = 0.62f;
    /** Its heel skid after touchdown (leg lengths, about 5 cm), easing out over STOMP_SKID_TIME seconds. */
    private static final float STOMP_SKID = 0.06f;
    private static final float STOMP_SKID_TIME = 0.12f;
    /** Toes up at the touchdown (heel first), flat STOMP_SLAP seconds later. */
    private static final float STOMP_TOE = (float)Math.toRadians(28);
    private static final float STOMP_SLAP = 0.07f;
    /** Hip dip at the impact (leg lengths). */
    private static final float STOMP_DIP = 0.07f;
    /** A stomp's braking foot comes forward at up to twice the loop's pace (a thrust, not a step) ... */
    private static final float STOMP_PACE = 2f;
    /** ... over no less than this many seconds, easing in and out (a trailing foot otherwise pops forward). */
    private static final float STOMP_KICK = 0.25f;

    private LocoTransitions() {}

    /**
     * How a generated clip joins the stances it plays between, for {@link HeldItems}: its held poses swing about a mean
     * that moves from meanFrom's (weight 0) to meanTo's (weight 1), weightStart at its start to weightEnd at its end,
     * and its first key shows startOn at startTime, its last endOn at endTime (null where the neighbouring clip ends or
     * starts on the same pose, solved alike). Where body is not null HeldItems poses the body by it instead (a stomp's
     * stop or settle: the same clip without the stomp, so the arms are that clip's exactly, held items included).
     */
    record Join(String meanFrom, String meanTo, float weightStart, float weightEnd, @Nullable String startOn,
        float startTime, @Nullable String endOn, float endTime, @Nullable JsonObject body) {
        float weight(float share) {
            return weightStart + (weightEnd - weightStart) * smoother(share);
        }

        /** The same join with its own copy of the body (which the stance arms write into). */
        Join copy() {
            return new Join(meanFrom, meanTo, weightStart, weightEnd, startOn, startTime, endOn, endTime,
                body == null ? null : body.deepCopy());
        }
    }

    /**
     * What an import made of the transitions: each generated clip's join by name; the gun legs (tac:loco:*, TACZ's main
     * channel, which hand off to tac:idle, tac:walk and tac:run); or why there are none.
     */
    record Outcome(Map<String, Join> joins, List<String> gun, @Nullable String skipped) {
    }

    /** A start or stop of the game: mounts at rate, forward root motion (pixels), gait phase, contacts per side. */
    record Transition(float rate, List<Frame> frames, float[] motion, float[] phase, float[][][] contacts) {
        float duration() {
            return (frames.size() - 1) / rate;
        }
    }

    /** A loop's start and stop and its cycle in mount frames (the mount loops are sampled at 20 fps). */
    record Gait(float cycle, Transition start, Transition stop) {
    }

    static Map<String, Gait> parse(JsonObject transitions) {
        var gaits = new HashMap<String, Gait>();
        for (var entry : transitions.entrySet()) {
            var gait = entry.getValue().getAsJsonObject();
            gaits.put(entry.getKey(), new Gait(gait.get("cycle").getAsFloat(), transition(gait.getAsJsonObject("start")),
                transition(gait.getAsJsonObject("stop"))));
        }
        return gaits;
    }

    private static Transition transition(JsonObject object) {
        var contacts = new float[2][][];
        var sides = object.getAsJsonObject("contacts");
        for (var s = 0; s < 2; s++) {
            var list = sides.getAsJsonArray(s == 0 ? "left" : "right");
            contacts[s] = new float[list.size()][2];
            for (var i = 0; i < list.size(); i++) {
                contacts[s][i][0] = list.get(i).getAsJsonArray().get(0).getAsFloat();
                contacts[s][i][1] = list.get(i).getAsJsonArray().get(1).getAsFloat();
            }
        }
        return new Transition(object.get("rate").getAsFloat(), EndfieldLocomotion.frames(object.getAsJsonArray("frames")),
            floats(object.getAsJsonArray("motion")),
            object.get("phase").isJsonNull() ? null : floats(object.getAsJsonArray("phase")), contacts);
    }

    private static float[] floats(JsonArray array) {
        var result = new float[array.size()];
        for (var i = 0; i < result.length; i++) {
            result[i] = array.get(i).getAsFloat();
        }
        return result;
    }

    // ---- static animation sets -----------------------------------------------------------------------------------

    static final List<String> STANCES = List.of("idle", "walk", "run");
    /** The stances the gun legs (tac:loco:*) hand off to, besides the idle their settles end on. */
    static final List<String> GUN_STANCES = List.of("idle", "tac:idle", "tac:walk", "tac:run");
    /** HeldItems' arm value: the held poses when the hand holds something, else the free pose (a number). */
    private static final Pattern HELD =
        Pattern.compile("^ysm\\.has_(?:mainhand|offhand) \\? \\(.*\\) : \\((-?[0-9.]+)\\)$");

    /**
     * The run (sprint loop) of the 24 models shipped with this mod as an earlier revision of this importer wrote it into
     * their static main.animation.json, before the sprint's stride became two footsteps a cycle (43f6db75), by
     * {@link ProneGunStyle#fingerprint}: a static set whose run is one of these hands off to the transitions with today's
     * run in its place (RawModelAssembler); a run an author changed never matches.
     */
    static final Set<String> EARLIER_RUNS = Set.of(
        "2bf1cd8ad81fa2d2c89c3ebb2bc52789f5b3435133fdaa9da26f4cebb7c4afc4", "4d5981497e5f0354b37b620a16b8b9d215428ebf1d7bdf108f49e43978c9adde",
        "52428e8dbad74643644c8d6d8da940b38dc0457e37c58e663e579490ed4429a5", "69d7509c5ee20cdf2fab23bfbe19c8fdd6d6b8be707a3d89e0c1d611602e6dbe",
        "6b94b3d5af8579e0215977554ebcf007b475ae69043024ae74cc63da9cd7f9b6", "6e9d658010119f7fb499525fbd2ea8479411bafb8bded7fa9cc62cae382632fb",
        "6f73ea8e6f4469d7689f16d6dcd2ae11666bad745f3cd92b2258c838ab6f8d59", "79be54c562c220bcb74cd7512ed8e5db3c4a87a3b5ed2c8069ae13358f332aa8",
        "7da7772a184ca6436af7fe3c9c6a9e3a31f78423e55222a3d7581adc712d47b1", "7ebd9be18f93dd6b63c6bdf642cef4b08ff0116a19194cf61e1f13cc661b12ff",
        "89d6984d07853a4b4fbaf13a5c1f47f8e9e8e6eb91a5e39dc239e87fbffcc1dd", "9b323db4561f205ae33d863237328b6082d59311dc339a3079309ec960e58107",
        "a37da3c68555244fe0c7d9dfee633093127faf4adcc0d143cf0ad1084d516761", "af8d6ab2ab645f8ec6c0c534f02e26beb6a960f3ef124ea6da3d5b1933bdb5f0",
        "b6c904b1dc6f306a023bd60765f915363b05140fabf61d7818c201b0c8d63561", "b6eea7713bc2f2d4bf66008cca0037472956fda92a5961128037e2b30582fccf",
        "bbd7c53315a3810e2a99bc4186fc538eed01e03c5be8489309d9366596d88252", "cff88d33954155d0a74b36ec67fd02e9898e3b25ef569ecc3fae730cb5c49b49",
        "e32aaccbc9b1f470ab46dae16f230184b98f25a92cc6b3d71d8864a01dc6f361", "eca275d3db76736fabd74929cab904050f7ce2fbc4786a84d0f52ef51c5ef0c4",
        "eeb24d96eb43d2156ca56c876131c76d2fcf4dbe7308f4d9339e5dbbb7ab5fee", "eec13bc2c345b4a919cc050c31fc1b650bfb5dd4c853fc10ce38b5e092895ff8",
        "ef892375b223bf1bf99999c1431ed6b2aa4b4d8759f23ba3fd27b4c6d0768968", "f07809f08533559ccc75c59dd61741d1ae7682f5f7713ad695b86a7e9660ca0f");

    /** Whether a static set's run is one an earlier revision generated ({@link #EARLIER_RUNS}). */
    static boolean earlierRun(JsonObject shipped) {
        var run = shipped.get("run");
        return run != null && EARLIER_RUNS.contains(ProneGunStyle.fingerprint(run));
    }

    /**
     * Why a static animation set's named stances (of {@link #STANCES}, {@link #GUN_STANCES}) are not the clips the
     * transitions hand off to (null when they are): legs, trunk and head as generated exactly, the arms on their free
     * (empty-handed) branch, so an older importer's held-item poses (HeldItems) may differ.
     */
    @Nullable
    static String mismatch(JsonObject shipped, JsonObject generated, List<String> stances) {
        for (var name : stances) {
            var a = shipped.get(name);
            var b = generated.get(name);
            if (a == null || !a.isJsonObject() || b == null || !b.isJsonObject()) {
                return "no " + name;
            }
            var reason = mismatch(a.getAsJsonObject(), b.getAsJsonObject(), name);
            if (reason != null) {
                return reason;
            }
        }
        return null;
    }

    @Nullable
    private static String mismatch(JsonObject a, JsonObject b, String name) {
        var keys = new TreeSet<>(a.keySet());
        keys.addAll(b.keySet());
        for (var key : keys) {
            if (!key.equals("bones") && !Objects.equals(a.get(key), b.get(key))) {
                return name + " has another " + key;
            }
        }
        var bonesA = a.getAsJsonObject("bones");
        var bonesB = b.getAsJsonObject("bones");
        if (bonesA == null || bonesB == null || !bonesA.keySet().equals(bonesB.keySet())) {
            return name + " animates other bones";
        }
        for (var bone : bonesA.keySet()) {
            var x = bonesA.get(bone);
            var y = bonesB.get(bone);
            if (bone.matches("(Left|Right)(Arm|ForeArm|Hand)") ? !free(x).equals(free(y)) : !x.equals(y)) {
                return name + " differs at " + bone;
            }
        }
        return null;
    }

    /** An arm channel with every value on its free branch, as numbers. */
    static JsonElement free(JsonElement element) {
        if (element.isJsonObject()) {
            var result = new JsonObject();
            element.getAsJsonObject().entrySet().forEach(entry -> result.add(entry.getKey(), free(entry.getValue())));
            return result;
        }
        if (element.isJsonArray()) {
            var result = new JsonArray();
            element.getAsJsonArray().forEach(value -> result.add(free(value)));
            return result;
        }
        if (element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()) {
            var text = element.getAsString();
            var held = HELD.matcher(text);
            try {
                return new JsonPrimitive(Double.parseDouble(held.matches() ? held.group(1) : text));
            } catch (NumberFormatException molang) {
                return element;
            }
        }
        if (element.isJsonPrimitive() && element.getAsJsonPrimitive().isNumber()) {
            return new JsonPrimitive(element.getAsDouble());
        }
        return element;
    }

    // ---- clips -------------------------------------------------------------------------------------------------------

    /**
     * Puts the start, the stops and the settles of one gait (name "walk" or "run") into clips, and how each joins the
     * stances around it into joins; loopClip is the generated clip of that name and source its mounts, idleClip the
     * generated idle; speed in blocks per second, acceleration the push per tick; stomp makes its stops stomp brakes.
     */
    static void addTo(Map<String, JsonObject> clips, Map<String, Join> joins, Data data, Target target,
        JsonObject idleClip, String name, boolean stomp, JsonObject loopClip, Clip source, Gait gait, float speed,
        float acceleration, float blocksPerSourcePixel) {
        if (gait == null || gait.stop.phase == null || gait.start.phase == null) {
            return;
        }
        var loop = new Loop(source, loopClip, gait.cycle);
        var steady = speed * TICK / blocksPerSourcePixel;
        var context = new Context(data, target, loop, steady, acceleration / (speed * TICK), stomp);
        // A stomp changes only the legs and where the body is: HeldItems poses the arms by the same clips without it.
        var plain = context.stomp ? new Context(data, target, loop, steady, context.push(), false) : null;
        // Stops: one clip per phase of the tick grid, each up to where nothing depends on its entry any more; from there
        // on the stops of a braking side share one settle.
        var sync = Sync.of(gait.stop, loop);
        var stops = new Stop[loop.phases];
        var plainStops = new Stop[loop.phases];
        var settleStart = new float[2];
        for (var k = 0; k < loop.phases; k++) {
            var entry = sync.entry(loop.truePhase(k / (float)loop.phases));
            stops[k] = new Stop(context, gait.stop, entry, k);
            plainStops[k] = plain == null ? null : new Stop(plain, gait.stop, entry, k);
            var side = stops[k].mirrored ? 1 : 0;
            settleStart[side] = Math.max(settleStart[side], stops[k].independent());
        }
        var settles = new JsonObject[2];
        var plainSettles = new JsonObject[2];
        for (var side = 0; side < 2; side++) {
            var settleName = PREFIX + name + "_settle_" + (side == 0 ? "l" : "r");
            settles[side] = new Settle(context, gait.stop, side == 1, settleStart[side]).clip(idleClip);
            plainSettles[side] =
                plain == null ? null : new Settle(plain, gait.stop, side == 1, settleStart[side]).clip(idleClip);
            clips.put(settleName, settles[side]);
            joins.put(settleName, new Join(name, "idle", SETTLE_MEAN, 1f, null, 0f, "idle", 0f, plainSettles[side]));
        }
        for (var k = 0; k < loop.phases; k++) {
            var stop = stops[k];
            var side = stop.mirrored ? 1 : 0;
            var stopName = String.format(Locale.ROOT, "%s%s_stop_%02d_%s", PREFIX, name, stop.k, side == 0 ? "l" : "r");
            clips.put(stopName, stop.clip(settles[side], settleStart[side]));
            joins.put(stopName, new Join(name, "idle", 0f, SETTLE_MEAN, name, stop.startPhase * loop.seconds,
                PREFIX + name + "_settle_" + (side == 0 ? "l" : "r"), 0f,
                plain == null ? null : plainStops[k].clip(plainSettles[side], settleStart[side])));
        }
        var start = new Start(context, gait.start, idleClip);
        clips.put(PREFIX + name + "_start", start.clip());
        joins.put(PREFIX + name + "_start",
            new Join("idle", name, 0f, 1f, "idle", 0f, name, start.endPhase * loop.seconds, null));
    }

    /** Where a stop is entered: the clip mirrored or not and the clip time whose sync phase meets the loop's. */
    private record Entry(boolean mirrored, float time) {
    }

    /** The braking foot of a stop (0 left): off the ground at the clip's start, the later of the two to land. */
    private static int braking(Transition stop) {
        var left = stop.contacts[0].length == 0 ? stop.duration() : stop.contacts[0][0][0];
        var right = stop.contacts[1].length == 0 ? stop.duration() : stop.contacts[1][0][0];
        return left >= right ? 0 : 1;
    }

    /**
     * A stop's entries: clip times[i] meet gait phases[i], which rise through half a cycle (the mirrored clip takes the
     * other half). The game's own sync curve where it rises before the braking foot lands (the run stop: 0.4 to 0.9
     * over its first 0.192 s); otherwise (the sprint stop's curve rises over the whole clip, standing included) the
     * half cycle up to the loop's touchdown of the braking foot, over the clip's time before that foot lands.
     */
    private record Sync(float[] times, float[] phases) {
        static Sync of(Transition stop, Loop loop) {
            var braking = braking(stop);
            var landing = stop.contacts[braking].length == 0 ? stop.duration() : stop.contacts[braking][0][0];
            var phases = stop.phase;
            var top = 0;
            while (top + 1 < phases.length && phases[top + 1] > phases[top]) {
                top++;
            }
            if (top / stop.rate < landing) {
                var times = new float[top + 1];
                for (var i = 0; i <= top; i++) {
                    times[i] = i / stop.rate;
                }
                return new Sync(times, Arrays.copyOf(phases, top + 1));
            }
            var touchdown = loop.touchdown(braking == 0);
            return new Sync(new float[] {0f, Math.max(0f, landing - 1 / stop.rate)},
                new float[] {touchdown - 0.5f, touchdown});
        }

        Entry entry(float phase) {
            var last = phases.length - 1;
            var low = phases[0];
            var direct = fraction(phase - low);
            var mirrored = fraction(phase - 0.5f - low);
            var width = fraction(phases[last] - low);
            boolean mirror;
            float within;
            if (direct <= width) {
                mirror = false;
                within = direct;
            } else if (mirrored <= width) {
                mirror = true;
                within = mirrored;
            } else {
                // In neither half (a sync range under half a cycle): the nearer end.
                mirror = Math.min(direct - width, 1 - direct) > Math.min(mirrored - width, 1 - mirrored);
                within = (mirror ? mirrored : direct) > (1 + width) / 2 ? 0 : width;
            }
            // Clip time at which the phase has risen by within.
            for (var i = 0; i < last; i++) {
                var a = fraction(phases[i] - low);
                var b = fraction(phases[i + 1] - low);
                if (within <= b) {
                    return new Entry(mirror,
                        times[i] + (times[i + 1] - times[i]) * (within - a) / Math.max(b - a, 1e-6f));
                }
            }
            return new Entry(mirror, times[last]);
        }
    }

    private static float fraction(float value) {
        return value - (float)Math.floor(value);
    }

    // ---- shared machinery --------------------------------------------------------------------------------------------

    /** The loop's mounts by phase, its contacts, its generated keys, and the tick grid it is played on. */
    private static final class Loop {
        final List<Frame> frames;
        final JsonObject clip;
        final float seconds;
        final float cycle;
        final int phases;

        Loop(Clip source, JsonObject clip, float cycle) {
            this.frames = source.frames();
            this.clip = clip;
            this.seconds = clip.get("animation_length").getAsFloat();
            this.cycle = cycle;
            this.phases = Math.max(2, Math.round(seconds * 20f));
        }

        /** The game's gait phase of loop phase (mount frame f sits at f / cycle; the last frame closes the cycle). */
        float truePhase(float loopPhase) {
            var n = frames.size();
            var f = fraction(loopPhase) * n;
            return f < n - 1 ? f / cycle : ((n - 1) + (f - (n - 1)) * (cycle - (n - 1))) / cycle;
        }

        /** Loop phase of a game gait phase. */
        float loopPhase(float truePhase) {
            var n = frames.size();
            var g = fraction(truePhase) * cycle;
            return g < n - 1 ? g / n : ((n - 1) + (g - (n - 1)) / (cycle - (n - 1))) / n;
        }

        Frame at(float loopPhase) {
            var n = frames.size();
            var f = fraction(loopPhase) * n;
            var i = (int)Math.floor(f);
            return lerp(frames.get(i % n), frames.get((i + 1) % n), f - i);
        }

        /** Whether the loop has a foot on the ground at loop phase: within PLANTED_PX of the foot's lowest. */
        boolean planted(boolean left, float loopPhase) {
            return at(loopPhase).foot(left).position().y - lowest(left) <= PLANTED_PX;
        }

        /**
         * The game gait phase at which the loop sets a foot down: where its ankle comes within PLANTED_PX of its lowest
         * (linear between the mount frames).
         */
        float touchdown(boolean left) {
            var n = frames.size();
            var threshold = lowest(left) + PLANTED_PX;
            for (var f = 0; f < n; f++) {
                var y = frames.get(f).foot(left).position().y;
                var before = frames.get((f + n - 1) % n).foot(left).position().y;
                if (y <= threshold && before > threshold) {
                    return truePhase((f - (threshold - y) / (before - y)) / n);
                }
            }
            return 0f;
        }

        /** Seconds, at the tick grid's pace, from loop phase to the loop's next touchdown of a foot. */
        float untilTouchdown(boolean left, float loopPhase) {
            return fraction(loopPhase(touchdown(left)) - loopPhase) * phases * TICK;
        }

        private float lowest(boolean left) {
            var lowest = Float.MAX_VALUE;
            for (var frame : frames) {
                lowest = Math.min(lowest, frame.foot(left).position().y);
            }
            return lowest;
        }
    }

    /**
     * What every transition of a gait shares: data, target, loop, Minecraft's per-tick movement (pixels) and whether its
     * stops are stomp brakes (the sprint's).
     */
    private record Context(Data data, Target target, Loop loop, float steady, float push, boolean stomp) {
        /** Source pixels the body has moved t seconds into a stop (from full speed) or a start (from rest). */
        float moved(boolean stopping, float t) {
            var ticks = t / TICK;
            var whole = (int)Math.floor(ticks);
            var total = 0f;
            for (var j = 1; j <= whole + 1; j++) {
                var step = stopping ? steady * (float)Math.pow(FRICTION, j) : steady * (1 - (float)Math.pow(FRICTION, j));
                total += j <= whole ? step : step * (ticks - whole);
            }
            return total;
        }

        /** A stop's whole distance. */
        float stopDistance() {
            return steady * FRICTION / (1 - FRICTION);
        }

        /** Loop phase t seconds after phase k / phases on the tick grid (the loop plays one phase per tick). */
        float loopPhase(float start, float t) {
            return start + t / (TICK * loop.phases);
        }
    }

    /** One foot's plan: pinned contacts (model position at the transition's end) and the clip's swings between them. */
    private static final class FootPlan {
        final List<float[]> contacts = new ArrayList<>();
        final List<Vector3f> pins = new ArrayList<>();
        /** True when the pin is world-fixed from t = 0 (moves back with the body); else anchored at the end. */
        final List<Boolean> fromStart = new ArrayList<>();
        /** When the first contact lands later than the clip has it (a paced braking foot): the clip's own landing. */
        float clipLanding = Float.NaN;
    }

    // ---- stops -------------------------------------------------------------------------------------------------------

    /** The common part of a stop: the clip (mirrored or not) with its feet pinned against Minecraft's stop. */
    private static class StopBase {
        final Context context;
        final Transition clip;
        final boolean mirrored;
        final float motionEnd;
        /** The braking foot (0 left, mirroring applied) and its first contact's start (clip time), for the stomp. */
        final int brakeSide;
        final float brakeStart;

        StopBase(Context context, Transition clip, boolean mirrored) {
            this.context = context;
            this.clip = clip;
            this.mirrored = mirrored;
            this.motionEnd = clip.motion[clip.motion.length - 1];
            var braking = braking(clip);
            this.brakeSide = mirrored ? 1 - braking : braking;
            this.brakeStart = clip.contacts[braking].length == 0 ? -1f : clip.contacts[braking][0][0];
        }

        Frame game(float time) {
            var frame = sample(clip, time);
            return mirrored ? mirror(frame, context.data.idle()) : frame;
        }

        float motion(float time) {
            return interpolate(clip.motion, time * clip.rate);
        }

        float[][] contacts(int side) {
            return clip.contacts[mirrored ? 1 - side : side];
        }

        /**
         * Model position, at the end of the stop, of a contact starting at clip time start. A stomp's braking contact
         * lies STOMP_AHEAD leg lengths ahead of the body (the clip's own sideways placement).
         */
        Vector3f endAnchored(int side, float start, boolean last) {
            if (last) {
                return new Vector3f(context.data.idle().foot(side == 0).position());
            }
            var position = new Vector3f(game(start).foot(side == 0).position());
            if (context.stomp && side == brakeSide && Math.abs(start - brakeStart) < 1e-4f) {
                return position.set(position.x, position.y, -STOMP_AHEAD * context.data.leg());
            }
            return position.add(0, 0, motionEnd - motion(start));
        }

        /** The clip's world-space foot (model axes, relative to its start) at clip time. */
        Vector3f gameWorld(int side, float time) {
            return new Vector3f(game(time).foot(side == 0).position()).add(0, 0, -motion(time));
        }

        /**
         * A clip's foot orientation as the stop plays it: a stomp's keeps only its turn about the body's sideways axis
         * from idle's (toes up or down, its pitch), so the foot points along the travel as idle's, never turned in with
         * the game's sideways skid nor rolled onto an edge.
         */
        Quaternionf level(int side, Quaternionf rotation) {
            if (!context.stomp) {
                return rotation;
            }
            var idle = context.data.idle().foot(side == 0).rotation();
            var forward = new Vector3f(0, 0, -1).rotate(new Quaternionf(rotation).mul(new Quaternionf(idle).conjugate()));
            return new Quaternionf().rotationX((float)Math.asin(Math.max(-1f, Math.min(1f, forward.y)))).mul(idle)
                .normalize();
        }
    }

    /** A stop entered at one phase of the tick grid, up to the shared settle. */
    private static final class Stop extends StopBase {
        final Entry entry;
        final int k;
        final float startPhase;
        final FootPlan[] plans;
        /** Ankle heights at the entry (left, right): the loop's and the clip's. */
        final float[] entryLoop;
        final float[] entryGame;
        /** A stomp's touchdown (clip time from the entry), NaN for other stops. */
        final float brakeLanding;

        Stop(Context context, Transition clip, Entry entry, int k) {
            super(context, clip, entry.mirrored);
            this.entry = entry;
            this.k = k;
            this.startPhase = k / (float)context.loop.phases;
            this.plans = new FootPlan[] {plan(0, brakeSide == 0), plan(1, brakeSide == 1)};
            var loop = context.loop.at(startPhase);
            var game = game(entry.time);
            this.entryLoop = new float[] {loop.leftFoot().position().y, loop.rightFoot().position().y};
            this.entryGame = new float[] {game.leftFoot().position().y, game.rightFoot().position().y};
            var brake = plans[brakeSide];
            this.brakeLanding = context.stomp && !brake.contacts.isEmpty() && !brake.fromStart.get(0)
                ? brake.contacts.get(0)[0] : Float.NaN;
        }

        /**
         * Clip time from which nothing depends on the entry any more: the body blended into the clip and at rest, and
         * every foot on a contact the settle shares (a foot that swung at the entry landed, a foot planted where the
         * entry put it lifted and landed again).
         */
        float independent() {
            var result = Math.max(BLEND, AT_REST);
            for (var plan : plans) {
                var contacts = plan.contacts;
                for (var i = 0; i < contacts.size(); i++) {
                    if (i == 0 && !plan.fromStart.get(0)) {
                        result = Math.max(result, contacts.get(0)[0] + TICK);
                    } else if (plan.fromStart.get(i)) {
                        result = Math.max(result, i + 1 == contacts.size() ? clip.duration() - entry.time
                            : contacts.get(i + 1)[0] + TICK);
                    }
                }
            }
            return entry.time + result;
        }

        /** The keys from the loop's at the entry to the settle's first at settleStart (clip time). */
        JsonObject clip(JsonObject settle, float settleStart) {
            var duration = settleStart - entry.time;
            var keys = new Keys(context.target);
            var ticks = (int)Math.ceil(duration / TICK - 1e-4f);
            // The loop's own keys first (the solved keys unwrap onto their branches), the settle's first keys last. A
            // stomp's pelvis stops counter-turning against the chest over BLEND (pose()).
            exact(keys, sampleKeys(context.loop.clip, startPhase * context.loop.seconds), 0f, null);
            for (var j = 1; j <= ticks; j++) {
                var t = Math.min(j * TICK, duration);
                EndfieldLocomotion.pose(context.data, frame(t), context.target, keys, t, j % 2 == 0 || j == ticks,
                    context.stomp ? 1 - smoother(t / BLEND) : 1f);
            }
            exact(keys, sampleKeys(settle, 0f), duration, keys);
            return keys.clip(duration, false);
        }

        /**
         * A foot's contacts from the entry on. A foot planted at the entry stays where the loop has it, world-fixed;
         * if the loop has it in the air (a trailing foot just lifted), it sets down over BLEND where the clip has it by
         * the stop's end instead (pinning it far behind would stretch the leg and pull the hips down). A braking foot
         * the loop has off the ground lands no sooner than BRAKE_PACE times the loop's own pace allows, so it never
         * snaps forward from a trailing swing; a stomp's no sooner than STOMP_PACE allows nor STOMP_KICK after the entry.
         */
        private FootPlan plan(int side, boolean braking) {
            var plan = new FootPlan();
            var contacts = contacts(side);
            for (var i = 0; i < contacts.length; i++) {
                var contact = contacts[i];
                if (contact[1] <= entry.time) {
                    continue;
                }
                var last = i == contacts.length - 1;
                var start = contact[0] - entry.time;
                var end = contact[1] - entry.time;
                if (contact[0] <= entry.time) {
                    if (context.loop.planted(side == 0, startPhase)) {
                        plan.contacts.add(new float[] {start, end});
                        plan.pins.add(loopFoot(side, 0f));
                        plan.fromStart.add(true);
                    } else {
                        plan.contacts.add(new float[] {Math.min(BLEND, end), end});
                        plan.pins.add(endAnchored(side, entry.time, last));
                        plan.fromStart.add(false);
                    }
                    continue;
                }
                if (plan.contacts.isEmpty() && braking && !context.loop.planted(side == 0, startPhase)) {
                    var paced = context.stomp
                        ? Math.max(STOMP_KICK, context.loop.untilTouchdown(side == 0, startPhase) / STOMP_PACE)
                        : context.loop.untilTouchdown(side == 0, startPhase) / BRAKE_PACE;
                    paced = Math.min(end, paced);
                    if (paced > start) {
                        plan.clipLanding = start;
                        start = paced;
                    }
                }
                plan.contacts.add(new float[] {start, end});
                plan.pins.add(endAnchored(side, contact[0], last));
                plan.fromStart.add(false);
            }
            return plan;
        }

        private Vector3f loopFoot(int side, float t) {
            return new Vector3f(context.loop.at(context.loopPhase(startPhase, t)).foot(side == 0).position());
        }

        private Frame frame(float t) {
            var time = entry.time + t;
            var loop = context.loop.at(context.loopPhase(startPhase, t));
            var game = game(time);
            var w = smoother(t / BLEND);
            var body = lerp(loop, game, w);
            var feet = new Mount[2];
            for (var side = 0; side < 2; side++) {
                feet[side] = foot(side, t, plans[side], loop.foot(side == 0), game.foot(side == 0), w);
            }
            if (Float.isNaN(brakeLanding)) {
                return new Frame(body.head(), body.chest(), feet[0], feet[1], body.leftHand(), body.rightHand());
            }
            // The stomp moves the body only (trunk, head and arms keep the game's poses; pose() puts Root under the
            // chest): the hips over Minecraft's body and at the loop's height into the touchdown, a short dip at impact.
            var u = t - brakeLanding;
            var hold = t < brakeLanding ? smoother(t / brakeLanding) : 1 - smoother((u - 0.08f) / 0.25f);
            var shift = hips(body.chest(), hold);
            shift.y -= STOMP_DIP * context.data.leg() * bump(u, 0f, 0.07f, 0.3f);
            return new Frame(shifted(body.head(), shift), shifted(body.chest(), shift), feet[0], feet[1],
                shifted(body.leftHand(), shift), shifted(body.rightHand(), shift));
        }

        /**
         * How far a stomp moves the body (source pixels) by share: the hips over Minecraft's body (the game's own root
         * runs on ahead of its stop) and up to the loop's height at the entry (the game crouches; the stomp lands on a
         * nearly straight leg).
         */
        private Vector3f hips(Mount chest, float share) {
            var idle = context.data.idle().chest();
            var root = root(chest, idle);
            return new Vector3f(0, Math.max(0f, root(context.loop.at(startPhase).chest(), idle).y - root.y) * share,
                -root.z * share);
        }

        /** Where pose() puts the body (Root, source pixels) for a chest mount: the source pelvis under it. */
        private Vector3f root(Mount chest, Mount idle) {
            var data = context.data;
            var delta = new org.joml.Matrix3f().set(chest.rotation())
                .mul(new org.joml.Matrix3f().set(idle.rotation()).transpose());
            return new Vector3f(chest.position()).sub(new Vector3f(data.chest()).sub(data.upBody()).mul(delta))
                .sub(data.upBody());
        }

        /** World z offset of the stomping heel behind its spot: the skid, easing out from the touchdown. */
        private float skid(int side, int i, float t) {
            if (Float.isNaN(brakeLanding) || side != brakeSide || i != 0) {
                return 0f;
            }
            var u = clamp((t - brakeLanding) / STOMP_SKID_TIME);
            return STOMP_SKID * context.data.leg() * (1 - u) * (1 - u);
        }

        /** The stomping foot's turn toes up: heel first into the touchdown, slapped flat after it. */
        private Quaternionf heel(int side, int i, float t, Quaternionf rotation) {
            if (Float.isNaN(brakeLanding) || side != brakeSide || i != 0) {
                return rotation;
            }
            var rise = Math.min(0.12f, brakeLanding);
            var up = t < brakeLanding ? smoother((t - (brakeLanding - rise)) / Math.max(rise, 1e-4f))
                : 1 - smoother((t - brakeLanding) / STOMP_SLAP);
            return new Quaternionf().rotationX(STOMP_TOE * up).mul(rotation);
        }

        /** Model position of a pinned contact at t. */
        private Vector3f pinned(FootPlan plan, int i, float t) {
            var pin = new Vector3f(plan.pins.get(i));
            var moved = context.moved(true, t);
            return plan.fromStart.get(i) ? pin.add(0, 0, moved) : pin.add(0, 0, moved - context.stopDistance());
        }

        private Mount foot(int side, float t, FootPlan plan, Mount loop, Mount game, float w) {
            var contacts = plan.contacts;
            // A stomp's braking foot is down, and turned as the clip has it, by its touchdown.
            var thrust = !Float.isNaN(brakeLanding) && side == brakeSide;
            var fade = thrust ? smoother(t / brakeLanding) : w;
            for (var i = 0; i < contacts.size(); i++) {
                var contact = contacts.get(i);
                if (t >= contact[0] && t <= contact[1]) {
                    var position = pinned(plan, i, t);
                    position.z += skid(side, i, t);
                    position.y = game.position().y + (entryLoop[side] - entryGame[side]) * (1 - fade);
                    return new Mount(position,
                        heel(side, i, t, new Quaternionf(loop.rotation()).slerp(level(side, game.rotation()), fade)));
                }
                if (t < contact[0]) {
                    if (context.stomp && i == 0) {
                        return landing(side, t, plan, game, w);
                    }
                    // Swinging towards contact i, from the previous contact or from where the loop has the foot.
                    float t0;
                    Vector3f from;
                    var swing = game;
                    var now = entry.time + t;
                    var landing = entry.time + contact[0];
                    if (i > 0) {
                        t0 = contacts.get(i - 1)[1];
                        from = world(pinned(plan, i - 1, t0), t0);
                        // A foot planted where the entry put it swings from there, so its settle starts on landing.
                    } else {
                        // The loop's own world path (it moves the body at full speed), so a foot it has planted stays.
                        t0 = 0f;
                        from = new Vector3f(loop.position()).add(0, 0, -context.steady * t / TICK);
                        if (!Float.isNaN(plan.clipLanding)) {
                            // A paced braking foot follows the clip's swing slowed down to its later landing.
                            now = entry.time + t * plan.clipLanding / contact[0];
                            landing = entry.time + plan.clipLanding;
                            swing = game(now).foot(side == 0);
                        }
                    }
                    var to = world(pinned(plan, i, contact[0]), contact[0]).add(0, 0, skid(side, i, contact[0]));
                    // A stomp's steps are far longer than the clip's shuffles: eased in and out, so the hips the far
                    // stance held down rise as the foot comes in, not at once when it lifts.
                    var share = (t - t0) / Math.max(contact[0] - t0, 1e-4f);
                    var s = context.stomp ? smoother(share) : progress(side, entry.time + t0, landing, now, share);
                    var position = new Vector3f(from).lerp(to, s);
                    // The clip's lift at once; only the loop's height difference at the entry fades over BLEND.
                    position.y = swing.position().y + (entryLoop[side] - entryGame[side]) * (1 - w);
                    return new Mount(local(position, t),
                        heel(side, i, t, new Quaternionf(loop.rotation()).slerp(level(side, swing.rotation()), w)));
                }
            }
            // After its last contact (none here: the last lasts to the end).
            return new Mount(new Vector3f(game.position()),
                new Quaternionf(loop.rotation()).slerp(level(side, game.rotation()), w));
        }

        /**
         * A stomp's foot onto its first contact, easing in and out. The braking foot plays the loop's own swing on to
         * the loop's touchdown by its landing (the joints move as the loop's, at most STOMP_PACE times as fast), shifted
         * on to the spot ahead and down to the clip's height; a straight line from a trailing foot to the spot would fold
         * the leg and whip the knee up. A trailing foot, just lifted, sets down from where the loop has it.
         */
        private Mount landing(int side, float t, FootPlan plan, Mount game, float w) {
            var landing = plan.contacts.get(0)[0];
            var s = smoother(t / landing);
            var loop = context.loop;
            if (side != brakeSide) {
                var lifted = loop.at(startPhase).foot(side == 0);
                var to = world(pinned(plan, 0, landing), landing);
                var position = local(world(new Vector3f(lifted.position()), t).lerp(to, s), t);
                position.y = game.position().y + (entryLoop[side] - entryGame[side]) * (1 - w);
                return new Mount(position, new Quaternionf(lifted.rotation()).slerp(level(side, game.rotation()), w));
            }
            var until = loop.untilTouchdown(side == 0, startPhase);
            var swing = loop.at(context.loopPhase(startPhase, t * until / landing)).foot(side == 0);
            var down = loop.at(context.loopPhase(startPhase, until)).foot(side == 0);
            var planted = game(entry.time + landing).foot(side == 0);
            var spot = pinned(plan, 0, landing).add(0, 0, skid(side, 0, landing));
            var position = spot.sub(down.position()).mul(s).add(swing.position());
            position.y = swing.position().y + (planted.position().y - down.position().y) * s;
            return new Mount(position,
                heel(side, 0, t, new Quaternionf(swing.rotation()).slerp(level(side, planted.rotation()), s)));
        }

        /** World position (model axes, Minecraft's body at the start) of a model position at t. */
        private Vector3f world(Vector3f model, float t) {
            return model.add(0, 0, -context.moved(true, t));
        }

        private Vector3f local(Vector3f world, float t) {
            return world.add(0, 0, context.moved(true, t));
        }

        /** How far along its swing the clip's foot is (its forward travel, or time when it hardly travels). */
        private float progress(int side, float from, float to, float now, float timeShare) {
            var a = gameWorld(side, from).z;
            var b = gameWorld(side, to).z;
            if (Math.abs(b - a) < 1f) {
                return smoother(timeShare);
            }
            return clamp((gameWorld(side, now).z - a) / (b - a));
        }
    }

    /** The shared end of a side's stops: from settleStart (Minecraft's body at rest) into idle's first frame. */
    private static final class Settle extends StopBase {
        final float start;
        final float duration;

        Settle(Context context, Transition clip, boolean mirrored, float start) {
            super(context, clip, mirrored);
            this.start = start;
            this.duration = Math.max(clip.duration() - start, IDLE_BLEND);
        }

        JsonObject clip(JsonObject idleClip) {
            var keys = new Keys(context.target);
            var ticks = (int)Math.ceil(duration / TICK - 1e-4f);
            var idle = context.data.idle();
            for (var j = 0; j <= ticks; j++) {
                var t = Math.min(j * TICK, duration);
                var frame = settleFrame(start + t);
                var w = smoother((t - (duration - IDLE_BLEND)) / IDLE_BLEND);
                EndfieldLocomotion.pose(context.data, lerp(frame, idle, w), context.target, keys, t,
                    j % 2 == 0 || j == ticks, context.stomp ? 0f : 1f);
            }
            exact(keys, sampleKeys(idleClip, 0f), duration, keys);
            return keys.clip(duration, false);
        }

        /** The clip at time with every foot on its end-anchored contacts (Minecraft's body at rest). */
        Frame settleFrame(float time) {
            var game = game(time);
            var feet = new Mount[2];
            for (var side = 0; side < 2; side++) {
                var foot = game.foot(side == 0);
                var contacts = contacts(side);
                Vector3f position = null;
                for (var i = 0; i < contacts.length && position == null; i++) {
                    var last = i == contacts.length - 1;
                    if (time >= contacts[i][0] && time <= contacts[i][1]) {
                        position = endAnchored(side, contacts[i][0], last);
                        position.y = foot.position().y;
                    } else if (time < contacts[i][0] && i > 0) {
                        // Minecraft's body is at rest: end-anchored model positions are world positions.
                        var from = endAnchored(side, contacts[i - 1][0], false);
                        var to = endAnchored(side, contacts[i][0], last);
                        var a = gameWorld(side, contacts[i - 1][1]).z;
                        var b = gameWorld(side, contacts[i][0]).z;
                        var s = Math.abs(b - a) < 1f
                            ? smoother((time - contacts[i - 1][1]) / Math.max(contacts[i][0] - contacts[i - 1][1], 1e-4f))
                            : clamp((gameWorld(side, time).z - a) / (b - a));
                        position = from.lerp(to, s);
                        position.y = foot.position().y;
                    }
                }
                feet[side] = new Mount(position == null ? new Vector3f(foot.position()) : position,
                    level(side, foot.rotation()));
            }
            return new Frame(game.head(), game.chest(), feet[0], feet[1], game.leftHand(), game.rightHand());
        }
    }

    // ---- start -------------------------------------------------------------------------------------------------------

    /** The game's start from idle, its feet pinned against Minecraft's acceleration, ending on the loop's grid. */
    private static final class Start {
        final Context context;
        final Transition clip;
        final JsonObject idleClip;
        final float duration;
        final float scale;
        final float endPhase;
        final float motionEnd;

        Start(Context context, Transition clip, JsonObject idleClip) {
            this.context = context;
            this.clip = clip;
            this.idleClip = idleClip;
            this.duration = Math.max(TICK, Math.round(clip.duration() / TICK) * TICK);
            this.scale = clip.duration() / duration;
            var phases = context.loop.phases;
            var gamePhase = clip.phase[clip.phase.length - 1];
            this.endPhase = Math.round(context.loop.loopPhase(gamePhase) * phases) % phases / (float)phases;
            this.motionEnd = clip.motion[clip.motion.length - 1];
        }

        JsonObject clip() {
            var keys = new Keys(context.target);
            var ticks = Math.round(duration / TICK);
            var plans = new FootPlan[] {plan(0), plan(1)};
            exact(keys, sampleKeys(idleClip, 0f), 0f, null);
            for (var j = 1; j <= ticks; j++) {
                var t = j * TICK;
                EndfieldLocomotion.pose(context.data, frame(t, plans), context.target, keys, t, j % 2 == 0 || j == ticks);
            }
            exact(keys, sampleKeys(context.loop.clip, endPhase * context.loop.seconds), duration, keys);
            return keys.clip(duration, false);
        }

        private Frame game(float t) {
            return sample(clip, t * scale);
        }

        private float motion(float t) {
            return interpolate(clip.motion, t * scale * clip.rate);
        }

        private Frame loop(float t) {
            return context.loop.at(context.loopPhase(endPhase, t - duration));
        }

        private FootPlan plan(int side) {
            var plan = new FootPlan();
            var contacts = clip.contacts[side];
            var end = context.moved(false, duration);
            for (var contact : contacts) {
                var start = contact[0] / scale;
                var stop = contact[1] / scale;
                plan.contacts.add(new float[] {start, stop});
                if (start <= 0) {
                    plan.pins.add(world(new Vector3f(context.data.idle().foot(side == 0).position()), 0f));
                } else if (stop >= duration - 1e-4f) {
                    plan.pins.add(world(new Vector3f(loop(duration).foot(side == 0).position()), duration));
                } else {
                    // Between the two anchors: the clip's own world spot, measured from its start and from its end.
                    var position = new Vector3f(game(start).foot(side == 0).position());
                    var fromStart = new Vector3f(position).add(0, 0, -motion(start));
                    var fromEnd = new Vector3f(position).add(0, 0, motionEnd - motion(start) - end);
                    plan.pins.add(fromStart.lerp(fromEnd, smoother(start / duration)));
                }
                plan.fromStart.add(true);
            }
            return plan;
        }

        /** World position (model axes; Minecraft's body at the start) of a model position at t. */
        private Vector3f world(Vector3f model, float t) {
            return model.add(0, 0, -context.moved(false, t));
        }

        private Vector3f local(Vector3f world, float t) {
            return world.add(0, 0, context.moved(false, t));
        }

        private Frame frame(float t, FootPlan[] plans) {
            var game = game(t);
            var idle = context.data.idle();
            var loop = loop(t);
            var w0 = smoother(t / START_BLEND);
            var w1 = smoother((t - (duration - BLEND)) / BLEND);
            var body = lerp(lerp(idle, game, w0), loop, w1);
            var feet = new Mount[2];
            for (var side = 0; side < 2; side++) {
                var gameFoot = game.foot(side == 0);
                var position = footPosition(side, t, plans[side], gameFoot);
                // The final swing (a foot airborne at the hand-off) runs into the loop's foot.
                position.lerp(loop.foot(side == 0).position(), w1);
                position.y = lerpf(lerpf(idle.foot(side == 0).position().y, gameFoot.position().y, w0),
                    loop.foot(side == 0).position().y, w1);
                var rotation = new Quaternionf(idle.foot(side == 0).rotation()).slerp(gameFoot.rotation(), w0)
                    .slerp(loop.foot(side == 0).rotation(), w1);
                feet[side] = new Mount(position, rotation);
            }
            return new Frame(body.head(), body.chest(), feet[0], feet[1], body.leftHand(), body.rightHand());
        }

        private Vector3f footPosition(int side, float t, FootPlan plan, Mount game) {
            var contacts = plan.contacts;
            for (var i = 0; i < contacts.size(); i++) {
                var contact = contacts.get(i);
                if (t >= contact[0] && t <= contact[1]) {
                    return local(new Vector3f(plan.pins.get(i)), t);
                }
                if (t < contact[0]) {
                    // Swinging from the previous contact, or from the idle stance, onto contact i's pin.
                    var t0 = i == 0 ? 0f : contacts.get(i - 1)[1];
                    var from = i == 0 ? new Vector3f(context.data.idle().foot(side == 0).position())
                        : plan.pins.get(i - 1);
                    var to = plan.pins.get(i);
                    var a = gameWorld(side, t0);
                    var b = gameWorld(side, contact[0]);
                    var s = Math.abs(b - a) < 1f ? smoother((t - t0) / Math.max(contact[0] - t0, 1e-4f))
                        : clamp((gameWorld(side, t) - a) / (b - a));
                    return local(new Vector3f(from).lerp(to, s), t);
                }
            }
            // Airborne after its last contact: the clip's swing from the pinned lift spot, carried by Minecraft's body
            // (the last BLEND seconds then run into the loop's foot).
            if (contacts.isEmpty()) {
                return new Vector3f(game.position());
            }
            var lift = contacts.get(contacts.size() - 1)[1];
            var world = new Vector3f(plan.pins.get(contacts.size() - 1));
            world.x = game.position().x;
            world.z += gameWorld(side, t) - gameWorld(side, lift);
            return local(world, t);
        }

        /** The clip's forward world coordinate of a foot (model z, from its start) at start time t. */
        private float gameWorld(int side, float t) {
            return game(t).foot(side == 0).position().z - motion(t);
        }
    }

    // ---- keys and mounts ---------------------------------------------------------------------------------------------

    /**
     * Writes keys exactly at time (the frame YSM shows of the clip they came from), so the hand-off is seamless and on
     * the same Euler angles; at a clip's end (after solved keys) the solved rotations move onto those angles' branch
     * ({@link Keys#spliceTo}).
     */
    private static void exact(Keys keys, Map<String, Map<String, float[]>> values, float time, Keys after) {
        for (var bone : values.entrySet()) {
            for (var channel : bone.getValue().entrySet()) {
                var value = channel.getValue().clone();
                if (after != null && channel.getKey().equals("rotation")) {
                    keys.spliceTo(bone.getKey(), time, value);
                }
                keys.raw(bone.getKey(), channel.getKey(), time, value);
            }
        }
    }

    /** The values YSM interpolates (linearly, per component) from a clip's numeric keys at time (looping clips wrap). */
    static Map<String, Map<String, float[]>> sampleKeys(JsonObject clip, float time) {
        var length = clip.get("animation_length").getAsFloat();
        var loop = clip.get("loop").isJsonPrimitive() && clip.get("loop").getAsJsonPrimitive().isBoolean()
            && clip.get("loop").getAsBoolean();
        if (loop && length > 0) {
            time = time - (float)Math.floor(time / length) * length;
        }
        var result = new LinkedHashMap<String, Map<String, float[]>>();
        for (var bone : clip.getAsJsonObject("bones").entrySet()) {
            var channels = new LinkedHashMap<String, float[]>();
            for (var channel : bone.getValue().getAsJsonObject().entrySet()) {
                if (channel.getKey().equals("rotation") || channel.getKey().equals("position")) {
                    channels.put(channel.getKey(), sampleChannel(channel.getValue(), time));
                }
            }
            result.put(bone.getKey(), channels);
        }
        return result;
    }

    private static float[] sampleChannel(JsonElement element, float time) {
        if (element.isJsonArray()) {
            return vector(element);
        }
        var keys = new TreeMap<Float, float[]>();
        for (var entry : element.getAsJsonObject().entrySet()) {
            var value = entry.getValue();
            if (value.isJsonObject()) {
                value = value.getAsJsonObject().has("post") ? value.getAsJsonObject().get("post")
                    : value.getAsJsonObject().get("pre");
            }
            keys.put(Float.parseFloat(entry.getKey()), vector(value));
        }
        var before = keys.floorEntry(time);
        var after = keys.ceilingEntry(time);
        if (before == null) {
            return after.getValue().clone();
        }
        if (after == null || after.getKey().equals(before.getKey())) {
            return before.getValue().clone();
        }
        var f = (time - before.getKey()) / (after.getKey() - before.getKey());
        var result = new float[3];
        for (var axis = 0; axis < 3; axis++) {
            result[axis] = before.getValue()[axis] + (after.getValue()[axis] - before.getValue()[axis]) * f;
        }
        return result;
    }

    private static float[] vector(JsonElement element) {
        var array = element.getAsJsonArray();
        var result = new float[3];
        for (var axis = 0; axis < 3; axis++) {
            result[axis] = array.get(Math.min(axis, array.size() - 1)).getAsFloat();
        }
        return result;
    }

    /** The transition's mounts at time (seconds), interpolated between its samples. */
    private static Frame sample(Transition clip, float time) {
        var f = Math.max(0, Math.min(time * clip.rate, clip.frames.size() - 1));
        var i = Math.min((int)Math.floor(f), clip.frames.size() - 2);
        return lerp(clip.frames.get(i), clip.frames.get(i + 1), f - i);
    }

    private static float interpolate(float[] values, float index) {
        var f = Math.max(0, Math.min(index, values.length - 1));
        var i = Math.min((int)Math.floor(f), values.length - 2);
        return values[i] + (values[i + 1] - values[i]) * (f - i);
    }

    static Frame lerp(Frame a, Frame b, float w) {
        if (w <= 0) {
            return a;
        }
        if (w >= 1) {
            return b;
        }
        return new Frame(lerp(a.head(), b.head(), w), lerp(a.chest(), b.chest(), w), lerp(a.leftFoot(), b.leftFoot(), w),
            lerp(a.rightFoot(), b.rightFoot(), w), lerp(a.leftHand(), b.leftHand(), w), lerp(a.rightHand(), b.rightHand(), w));
    }

    private static Mount lerp(Mount a, Mount b, float w) {
        return new Mount(new Vector3f(a.position()).lerp(b.position(), w),
            new Quaternionf(a.rotation()).slerp(b.rotation(), w).normalize());
    }

    /**
     * The mirror image across the body's middle plane: x negated, left and right swapped. A mount's local axes are not
     * the mirror image of its counterpart's (reflecting an orientation itself turns the chest and feet half over), so
     * each mount turns from its idle orientation by the mirror image of the turn its counterpart makes from its own.
     */
    private static Frame mirror(Frame frame, Frame idle) {
        return new Frame(mirror(frame.head(), idle.head(), idle.head()),
            mirror(frame.chest(), idle.chest(), idle.chest()),
            mirror(frame.rightFoot(), idle.rightFoot(), idle.leftFoot()),
            mirror(frame.leftFoot(), idle.leftFoot(), idle.rightFoot()),
            mirror(frame.rightHand(), idle.rightHand(), idle.leftHand()),
            mirror(frame.leftHand(), idle.leftHand(), idle.rightHand()));
    }

    /** source mirrored onto the counterpart mount whose idle orientation is idle (sourceIdle: source's own). */
    private static Mount mirror(Mount source, Mount sourceIdle, Mount idle) {
        var p = source.position();
        var turn = new Quaternionf(source.rotation()).mul(new Quaternionf(sourceIdle.rotation()).conjugate());
        return new Mount(new Vector3f(-p.x, p.y, p.z),
            new Quaternionf(turn.x, -turn.y, -turn.z, turn.w).mul(idle.rotation()).normalize());
    }

    private static float smoother(float x) {
        var t = clamp(x);
        return t * t * t * (t * (6 * t - 15) + 10);
    }

    private static float clamp(float x) {
        return Math.max(0, Math.min(1, x));
    }

    /** 0 before rise, easing up to 1 at peak and back to 0 at end. */
    private static float bump(float x, float rise, float peak, float end) {
        return x < peak ? smoother((x - rise) / (peak - rise)) : 1 - smoother((x - peak) / (end - peak));
    }

    private static Mount shifted(Mount mount, Vector3f shift) {
        return new Mount(new Vector3f(mount.position()).add(shift), mount.rotation());
    }

    private static float lerpf(float a, float b, float w) {
        return a + (b - a) * w;
    }
}
