package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringBonesProto;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jetbrains.annotations.Nullable;

/**
 * Idle breeze: hair and cloth sway a little while the model stands, as the scene wind moves them in Arknights:
 * Endfield (Magica Cloth 2 wind on every cloth component: frequency 1, turbulence 1, sine / noise blend 0.7,
 * synchronization 0.7). The springs have no wind, so standing still every strand hung dead still.
 *
 * <p>
 * One parallel layer ({@link #LAYER}, looping, faded out by the ground speed: full standing, none from
 * {@link #FADE_SPEED} blocks per second up) turns the top joint of each spring strand (a run of spring joints down the
 * bone tree, {@link SpringTune#strands}) about its rest; the springs follow the moved animated pose with their own lag
 * (the default springs, the XPBD cloth island and Magica Cloth 2 teams all pull toward it), so the rest of the strand
 * swings on its own. Peak turn by the segment the strand hangs from ({@link AntiClip#segments}): hair and headwear
 * (head, neck) {@link Kind#HAIR}, cloth reaching below the hips (skirts, coat tails, capes, long ribbons; as
 * {@link SpringTune}'s skirt float takes them) {@link Kind#SKIRT}, sleeves (upper arm, forearm) {@link Kind#SLEEVE},
 * every other strand (collars, short capes, ties, tails) {@link Kind#CLOTH}; a long strand turns less, so its tip moves
 * at most {@link #TIP_CAP_LEGS} of the leg (5 cm on a 79 cm leg). Twice Endfield's endminf, whose idle additive swings
 * a 62-83 cm cloak 1.2-1.7 degrees (hems 1.3-2.3 cm) and 6-15 cm hair strands 1-3.2 degrees: at her strength the
 * sway read as too faint in Minecraft's open scenes (user, 2026-12-09). Breasts
 * ({@link SpringTune#BREAST_BONE}), strands hung from a hand and strands hung from no body segment stay as they are.
 *
 * <p>
 * Every strand takes the same signal: pitch (about X) = 0.3 x a 2 s sine + 0.7 x noise (harmonics 1, 2, 3, 5 and 6 of
 * the {@link #LOOP_SECONDS} loop, fixed phases picked for a low crest factor), peak 1; roll (about Z) =
 * {@link #ROLL_SHARE} x a second such noise. A gust travels through the figure: each strand lags by its top joint's
 * place along {@link #GUST_X} / {@link #GUST_Z} ({@link #GUST_SECONDS_PER_LEG} per leg length), so neighbouring
 * strands move nearly together (linked skirt panels stay slack) without the whole body moving in lockstep. Keys every
 * {@link #STEP_SECONDS} s, the last one the first again.
 *
 * <p>
 * The 26 Endfield characters' own models (resource {@value #ROOT}: index.json names per character six cloth
 * bones only its model has; &lt;character&gt;.json "wind": per bone of its quieter cloth teams the game's wind
 * influence over the character's strongest team's) scale a strand by its bones' share (laevat's hair and ribbons 0.2,
 * her skirt 1). endminf plays her own 3C idle hair / cloth layer (&lt;character&gt;.json "layer": per bone the YSM
 * rotation keys of A_actor_endminf_idle_loop_additive about its loop mean, its length and key step) on the bones her
 * model has; only her strands it leaves still get the breeze. humanoid.json "idle_breeze": false leaves the layer out.
 */
final class IdleBreeze {
    /** The parallel layer the breeze plays on. */
    static final String LAYER = "parallel5";
    /** Loop length and key step, seconds. */
    static final float LOOP_SECONDS = 8f;
    static final float STEP_SECONDS = 0.125f;
    /** Ground speed (blocks per second, ysm.ground_speed2) from which the breeze is gone; linear below. */
    static final float FADE_SPEED = 1.5f;
    /** Largest tip travel of a strand, share of the leg (hip to ankle): 5 cm on a 79 cm leg. */
    static final float TIP_CAP_LEGS = 0.064f;
    /** Gust travel: seconds per leg length along the gust's direction (model space, horizontal, unit). */
    static final float GUST_SECONDS_PER_LEG = 0.6f;
    static final float GUST_X = 0.6f;
    static final float GUST_Z = 0.8f;
    /** Roll's share of the pitch's peak. */
    static final double ROLL_SHARE = 0.4;

    private static final String ROOT = "/ysm/endfield_idle/";
    private static final int[] HARMONICS = {1, 2, 3, 5, 6};
    private static final double[] WEIGHTS = {0.45, 0.6, 0.8, 1.0, 0.85};
    private static final double[] PITCH_PHASES = {2.96, 0.71, 6.21, 4.74, 4.13};
    private static final double[] ROLL_PHASES = {1.55, 2.26, 3.58, 2.35, 0.36};
    private static final double SINE_SECONDS = 2.0;
    private static final double SINE_PHASE = 3.14;
    private static final double SINE_SHARE = 0.3;
    private static final double PITCH_NOISE_PEAK = peak(t -> noise(t, PITCH_PHASES));
    private static final double ROLL_NOISE_PEAK = peak(t -> noise(t, ROLL_PHASES));
    private static final double PITCH_PEAK = peak(IdleBreeze::rawPitch);

    /** Kinds of strand and their peak turn at the top joint, degrees. */
    enum Kind {
        HAIR(5f), CLOTH(4f), SKIRT(3f), SLEEVE(3f);

        final float degrees;

        Kind(float degrees) {
            this.degrees = degrees;
        }
    }

    /** An Endfield character's resource: per bone its wind share, and its own idle layer or null. */
    private record Role(String name, Map<String, Float> wind, @Nullable Layer layer) {
        /** The share of the first of the bones the wind lists, else 1. */
        float share(List<String> bones) {
            for (var bone : bones) {
                var share = wind.get(bone);
                if (share != null) {
                    return share;
                }
            }
            return 1f;
        }
    }

    /** An authored idle layer: per bone its rotation keys (one per step over the loop, the first not repeated). */
    private record Layer(String source, float length, Map<String, float[][]> bones) {
    }

    /** The index, read once (null without the resource). */
    private static final class Index {
        @Nullable
        static final JsonObject INDEX = read("index.json");
    }

    private IdleBreeze() {}

    /**
     * Adds the breeze layer unless the model brings its own or humanoid.json turns it off; returns what it did, for
     * the model's log line.
     *
     * @param springs the finished springs, or null
     * @param leg the leg's length (hip to ankle), pixels
     */
    static String addTo(JsonObject animations, Set<String> authored, @Nullable SpringBonesProto springs,
        AntiClip.Skeleton skeleton, float leg, boolean enabled) {
        if (!enabled) {
            return "off (idle_breeze is false in humanoid.json)";
        }
        if (authored.contains(LAYER)) {
            return "none (the model has its own " + LAYER + ")";
        }
        var names = skeleton.names();
        var role = role(names);
        var layer = role == null ? null : role.layer();
        var layerBones = new LinkedHashMap<String, float[][]>();
        if (layer != null) {
            var present = new HashSet<>(Arrays.asList(names));
            layer.bones().forEach((bone, keys) -> {
                if (present.contains(bone)) {
                    layerBones.put(bone, keys);
                }
            });
        }
        var strands = strands(springs, skeleton, leg, role, layerBones.keySet());
        if (strands.channels.isEmpty() && layerBones.isEmpty()) {
            return "none (" + (springs == null || springs.joints().isEmpty() ? "no spring joints"
                : "no strand it moves") + ")" + strands.skipped();
        }
        // The authored layer repeats over the breeze's loop when strands it leaves still get the breeze.
        var length = strands.channels.isEmpty() ? layer.length() : LOOP_SECONDS;
        var repeats = Math.round(length / (layer == null ? length : layer.length()));
        var bones = new JsonObject();
        layerBones.forEach((bone, keys) -> bones.add(bone, layerChannel(keys, layer.length(), repeats)));
        strands.channels.forEach(bones::add);
        var animation = new JsonObject();
        animation.addProperty("loop", true);
        animation.addProperty("animation_length", length);
        animation.addProperty("blend_weight", "math.clamp(1 - ysm.ground_speed2 / " + FADE_SPEED + ", 0, 1)");
        animation.add("bones", bones);
        animations.add(LAYER, animation);
        var counts = new StringBuilder();
        for (var kind : Kind.values()) {
            counts.append(counts.length() == 0 ? "" : ", ").append(kind.name().toLowerCase(Locale.ROOT)).append(' ')
                .append(strands.counts[kind.ordinal()]);
        }
        return LAYER + ": " + strands.channels.size() + " strands (" + counts + "), peak turn " + String.format(
            Locale.ROOT, "%.2f", strands.peak) + " deg" + (role == null ? "" : ", Endfield " + role.name()
                + " (" + strands.shared + " strands at its quieter teams' wind share" + (layerBones.isEmpty() ? ""
                    : "; its own idle layer " + layer.source() + " on " + layerBones.size() + " bones, "
                        + strands.covered + " strands moved by it") + ")") + strands.skipped();
    }

    /** The strands the breeze turns: per top joint's bone its rotation channel, and the tally for the log. */
    private static final class Strands {
        final Map<String, JsonObject> channels = new LinkedHashMap<>();
        final int[] counts = new int[Kind.values().length];
        int breasts;
        int hands;
        int loose;
        int covered;
        int shared;
        float peak;

        String skipped() {
            var parts = new ArrayList<String>();
            if (breasts > 0) {
                parts.add(breasts + " breast");
            }
            if (hands > 0) {
                parts.add(hands + " hung from a hand");
            }
            if (loose > 0) {
                parts.add(loose + " hung from no body segment");
            }
            return parts.isEmpty() ? "" : "; left still: " + String.join(", ", parts);
        }
    }

    private static Strands strands(@Nullable SpringBonesProto springs, AntiClip.Skeleton skeleton, float leg,
        @Nullable Role role, Set<String> layerBones) {
        var out = new Strands();
        if (springs == null || springs.joints().isEmpty()) {
            return out;
        }
        var names = skeleton.names();
        var parents = skeleton.parents();
        var pivots = skeleton.pivots();
        var joints = springs.joints();
        var strands = SpringTune.strands(springs, skeleton);
        var top = strands.top();
        var hips = Arrays.asList(names).indexOf("AllBody");
        // Per top joint: its strand's bones (top first) and the farthest rest tail from its pivot, pixels.
        var members = new HashMap<Integer, List<String>>();
        var reach = new float[joints.size()];
        for (var j = 0; j < joints.size(); j++) {
            var t = top[j];
            members.computeIfAbsent(t, k -> new ArrayList<>()).add(names[joints.get(j).bone()]);
            var pivot = 3 * joints.get(t).bone();
            var tail = joints.get(j).tail();
            var dx = tail.getFloat(0) * 16f - pivots[pivot];
            var dy = tail.getFloat(1) * 16f - pivots[pivot + 1];
            var dz = tail.getFloat(2) * 16f - pivots[pivot + 2];
            reach[t] = Math.max(reach[t], (float)Math.sqrt(dx * dx + dy * dy + dz * dz));
        }
        var hipsY = hips >= 0 ? pivots[3 * hips + 1] / 16f : Float.NaN;
        for (var j = 0; j < joints.size(); j++) {
            if (top[j] != j) {
                continue;
            }
            var bone = joints.get(j).bone();
            var name = names[bone];
            if (SpringTune.BREAST_BONE.matcher(name).matches()) {
                out.breasts++;
                continue;
            }
            var hung = strands.hung()[j];
            if (hung == null) {
                out.loose++;
                continue;
            }
            if (hung.equals("hand")) {
                out.hands++;
                continue;
            }
            if (!layerBones.isEmpty() && moved(members.get(j), bone, parents, names, layerBones)) {
                out.covered++;
                continue;
            }
            var kind = strands.fromHead(j) ? Kind.HAIR : strands.fromArm(j) ? Kind.SLEEVE
                : hips >= 0 && strands.reaches(j, hipsY) ? Kind.SKIRT : Kind.CLOTH;
            var share = role == null ? 1f : role.share(members.get(j));
            if (share < 1f) {
                out.shared++;
            }
            var degrees = kind.degrees * share;
            if (reach[j] > 0f) {
                degrees = Math.min(degrees, (float)Math.toDegrees(TIP_CAP_LEGS * leg / reach[j]));
            }
            var at = 3 * bone;
            var along = hips >= 0 ? (pivots[at] - pivots[3 * hips]) * GUST_X
                + (pivots[at + 2] - pivots[3 * hips + 2]) * GUST_Z : 0f;
            out.channels.put(name, breezeChannel(degrees, along / leg * GUST_SECONDS_PER_LEG));
            out.counts[kind.ordinal()]++;
            out.peak = Math.max(out.peak, degrees);
        }
        return out;
    }

    /** Whether the authored layer keys one of the strand's bones or a bone above its top joint. */
    private static boolean moved(List<String> strand, int top, int[] parents, String[] names, Set<String> layer) {
        for (var bone : strand) {
            if (layer.contains(bone)) {
                return true;
            }
        }
        for (var at = parents[top]; at >= 0; at = parents[at]) {
            if (layer.contains(names[at])) {
                return true;
            }
        }
        return false;
    }

    /** The breeze on a strand's top joint: peak degrees, delay seconds behind the signal. */
    private static JsonObject breezeChannel(float degrees, double delay) {
        var frames = new JsonObject();
        var steps = Math.round(LOOP_SECONDS / STEP_SECONDS);
        for (var k = 0; k <= steps; k++) {
            var t = k * STEP_SECONDS;
            frames.add(time(t), vector(degrees * (float)pitch(t - delay), 0f, degrees * (float)roll(t - delay)));
        }
        var channel = new JsonObject();
        channel.add("rotation", frames);
        return channel;
    }

    /** An authored layer's keys over repeats of its loop, closed by its first key. */
    private static JsonObject layerChannel(float[][] keys, float length, int repeats) {
        var frames = new JsonObject();
        var count = keys.length * repeats;
        for (var k = 0; k <= count; k++) {
            var key = keys[k % keys.length];
            frames.add(time(length * k / keys.length), vector(key[0], key[1], key[2]));
        }
        var channel = new JsonObject();
        channel.add("rotation", frames);
        return channel;
    }

    /** The breeze's pitch at t seconds, peak 1. */
    static double pitch(double t) {
        return rawPitch(t) / PITCH_PEAK;
    }

    /** The breeze's roll at t seconds, peak {@link #ROLL_SHARE}. */
    static double roll(double t) {
        return ROLL_SHARE * noise(t, ROLL_PHASES) / ROLL_NOISE_PEAK;
    }

    private static double rawPitch(double t) {
        return SINE_SHARE * Math.sin(2 * Math.PI * t / SINE_SECONDS + SINE_PHASE)
            + (1 - SINE_SHARE) * noise(t, PITCH_PHASES) / PITCH_NOISE_PEAK;
    }

    private static double noise(double t, double[] phases) {
        var sum = 0.0;
        for (var i = 0; i < HARMONICS.length; i++) {
            sum += WEIGHTS[i] * Math.sin(2 * Math.PI * HARMONICS[i] * t / LOOP_SECONDS + phases[i]);
        }
        return sum;
    }

    /** The largest magnitude of a loop-periodic signal, sampled 4096 times over the loop. */
    private static double peak(java.util.function.DoubleUnaryOperator signal) {
        var peak = 0.0;
        for (var i = 0; i < 4096; i++) {
            peak = Math.max(peak, Math.abs(signal.applyAsDouble(LOOP_SECONDS * i / 4096.0)));
        }
        return peak;
    }

    private static String time(float seconds) {
        return String.format(Locale.ROOT, "%.4f", seconds);
    }

    private static JsonArray vector(float x, float y, float z) {
        var array = new JsonArray();
        for (var value : new float[] {x, y, z}) {
            var rounded = Math.round(value * 100f) / 100f;
            array.add(rounded == 0f ? 0f : rounded);
        }
        return array;
    }

    /** The Endfield character whose six index bones the skeleton all has, with its data; else null. */
    @Nullable
    private static Role role(String[] names) {
        var index = Index.INDEX;
        if (index == null) {
            return null;
        }
        var present = new HashSet<>(Arrays.asList(names));
        for (var entry : index.entrySet()) {
            var bones = entry.getValue().getAsJsonArray();
            var all = bones.size() > 0;
            for (var bone : bones) {
                all &= present.contains(bone.getAsString());
            }
            if (!all) {
                continue;
            }
            var data = read(entry.getKey() + ".json");
            if (data == null) {
                return null;
            }
            var wind = new HashMap<String, Float>();
            data.getAsJsonObject("wind").entrySet().forEach(e -> wind.put(e.getKey(), e.getValue().getAsFloat()));
            Layer layer = null;
            if (data.has("layer")) {
                var json = data.getAsJsonObject("layer");
                var keys = new LinkedHashMap<String, float[][]>();
                for (var bone : json.getAsJsonObject("bones").entrySet()) {
                    var list = bone.getValue().getAsJsonArray();
                    var values = new float[list.size()][3];
                    for (var k = 0; k < list.size(); k++) {
                        var key = list.get(k).getAsJsonArray();
                        for (var c = 0; c < 3; c++) {
                            values[k][c] = key.get(c).getAsFloat();
                        }
                    }
                    keys.put(bone.getKey(), values);
                }
                var length = json.get("length").getAsFloat();
                // The layer repeats over the breeze's loop: only one whose loop divides it.
                var repeats = Math.round(LOOP_SECONDS / length);
                if (repeats >= 1 && Math.abs(repeats * length - LOOP_SECONDS) < 1e-3f) {
                    layer = new Layer(json.get("source").getAsString(), length, keys);
                }
            }
            return new Role(entry.getKey(), wind, layer);
        }
        return null;
    }

    @Nullable
    private static JsonObject read(String name) {
        try (InputStream stream = IdleBreeze.class.getResourceAsStream(ROOT + name)) {
            return stream == null ? null
                : JsonParser.parseString(new String(stream.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
