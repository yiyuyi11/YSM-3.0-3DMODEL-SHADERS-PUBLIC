package com.elfmcys.ysm.format.parser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.DoubleFunction;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import org.jetbrains.annotations.Nullable;

/**
 * The tool swings, the sword combo variants and the item accent clips made by rule ({@link MotionRules} merges them),
 * as the v19.63 overlay scripts made them from the model's generated clips, its skeleton, YSM's builtin item clips and
 * the HumanMega reference data ({@link MotionRulesSwingRig}), the steps in their order:
 * <ul>
 * <li>low_crawl: the prone branch {@code (ctrl.climb || ctrl.climbing) ? corrected : value} on the trunk, head, girdle,
 * clavicle and arm channels of every clip here that plays over lying prone; the builtin item clips copied in whole
 * ("replace").</li>
 * <li>extra_fbx: the item clips' upper arms and forearms take the reference's arm accent (Fishing01 - Loop,
 * FishingThrow01, BlockShield01 - Loop, AttackPolearm01; the off-hand rod and the main-hand shield mirrored), faded in
 * and out over 15 %.</li>
 * <li>The tool swings (swing:sword / axe / pickaxe / shovel) become whole clips slowed 1.15 times, and parallel6's mining
 * cycle with them (an unshipped step, "挥动减速"; recovered from the overlays: the clip keys and parallel6's 0.6325 s
 * cycle).</li>
 * <li>reach_brake: the tool swings and fishing clips stretched to their lengths (0.59 / 0.62 / 0.57 / 0.60, 1.65,
 * 0.82 s), the arms on authored poses with 0.92 / 0.14 / 0.33 of the reference's accent and a prone variant.</li>
 * <li>tool_sweep: the clavicles (and the trunk and arms, rebuilt below) follow the reference's chest turn; parallel6's
 * mining gain 1.25 (trunk, right arm) and 1.12 (left arm, clavicles).</li>
 * <li>coherent: the tool swings' trunk, arms and hands on the reference's swing (Attack1H03_R, TreeChopping01 - Loop,
 * MiningOneHand01_R - Wall / - Ground) retargeted onto the skeleton, soft-capped and faded at the ends, standing and
 * prone; parallel6's trunk and arms on the mining loops' piecewise curves against their mean.</li>
 * <li>ref_upper with handed.arm_paths: standing, the trunk, arms and hands of the tool swings, the fishing clips and
 * parallel6 take the reference's own (arm directions on the model's elbow and hand pivots); prone keeps the above.</li>
 * <li>sword_variants: stage:sword_1 / 2 / 4 from Attack1H01_R / 02_R / 04_R, the swing's 0.59 s to the reference's 1.3
 * s scale, its v.tool_slash timeline.</li>
 * <li>A forward lean of the trunk while swinging, sin squared over the clip: 5 degrees (axe 6) on the swings, the
 * variants and parallel6 (an unshipped step, "腾空肘轴与挥动前倾"; recovered from the overlays), then pack_balanced's 8
 * (axe 7) on the sword and axe swings and the variants with the head -8 against it, and parallel6's axe lean.</li>
 * </ul>
 * Numbers inside the Molang strings are written as the scripts' Python wrote them (repr, round, fixed decimals), so
 * the clips equal the shipped overlays' clip for clip.
 */
final class MotionRulesSwing {
    private static final String PRONE = "ctrl.climb || ctrl.climbing";
    private static final String MODE = AnimationOverlay.MODE_KEY;
    private static final String BUILTIN = "/assets/ysm/builtin/default/animations/";
    private static final Pattern SHOULDER =
        Pattern.compile("肩|鎖骨|clavic|collar|shoulder", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern PY_FLOAT = Pattern.compile("[+-]?(?:\\d(?:_?\\d)*(?:\\.(?:\\d(?:_?\\d)*)?)?"
        + "|\\.\\d(?:_?\\d)*)(?:[eE][+-]?\\d(?:_?\\d)*)?|[+-]?(?:inf|infinity|nan)", Pattern.CASE_INSENSITIVE);
    /** The tool swings and their reference clips. */
    private static final Map<String, String> TOOLS = linked("swing:sword", "Attack1H03_R", "swing:axe",
        "TreeChopping01 - Loop", "swing:pickaxe", "MiningOneHand01_R - Wall", "swing:shovel",
        "MiningOneHand01_R - Ground");
    /** The fishing clips reach_brake and ref_upper rework, and their reference clips. */
    private static final Map<String, String> FISHING = linked("hold_mainhand:fishing", "Fishing01 - Loop",
        "swing:fishing_rod", "FishingThrow01", "swing_offhand:fishing_rod", "FishingThrow01");
    /** extra_fbx's item clips and their reference clips. */
    private static final Map<String, String> TARGETS = linked("hold_mainhand:fishing", "Fishing01 - Loop",
        "swing:fishing_rod", "FishingThrow01", "swing_offhand:fishing_rod", "FishingThrow01", "use_offhand:shield",
        "BlockShield01 - Loop", "use_mainhand:shield", "BlockShield01 - Loop", "swing:spear", "AttackPolearm01");
    /** reach_brake's lengths (s). */
    private static final Map<String, Double> DURATION = durations();
    /** ref_upper's clips and the reference whose arm paths they take. */
    private static final Map<String, String> UPPER = linked("swing:sword", "Attack1H03_R", "swing:axe",
        "TreeChopping01 - Loop", "swing:pickaxe", "MiningOneHand01_R - Wall", "swing:shovel",
        "MiningOneHand01_R - Ground", "hold_mainhand:fishing", "Fishing01 - Loop", "swing:fishing_rod", "FishingThrow01",
        "swing_offhand:fishing_rod", "FishingThrow01");
    /** parallel6's mining loops by held tool. */
    private static final Map<String, String> LOOPS = linked("axe", "TreeChopping01 - Loop", "pickaxe",
        "MiningOneHand01_R - Wall", "shovel", "MiningOneHand01_R - Ground");
    private static final List<String> NAMES = List.of("swing:sword", "swing:axe", "swing:pickaxe", "swing:shovel",
        "parallel6", "stage:sword_1", "stage:sword_2", "stage:sword_4", "hold_mainhand:fishing", "swing:fishing_rod",
        "swing_offhand:fishing_rod", "use_offhand:shield", "use_mainhand:shield", "swing:spear");
    private static final String[] SHARED = {"swing", "hold_mainhand", "hold_offhand", "use_mainhand", "use_offhand",
        "tac:melee", "tac:mainhand", "tac:offhand", "tac:aim", "tac:hold", "tac:draw", "tac:reload"};
    private static final List<String> ACCENTS = List.of("LeftArm", "LeftForeArm", "RightArm", "RightForeArm");
    private static final List<String> LIMBS = List.of("LeftArm", "RightArm", "LeftForeArm", "RightForeArm");
    private static final List<String> BODY = List.of("UpBody", "LeftArm", "RightArm", "LeftForeArm", "RightForeArm",
        "LeftHand", "RightHand");
    private static final List<String> CONTINUOUS = List.of("UpBody", "LeftArm", "LeftForeArm", "RightArm",
        "RightForeArm");
    /** Prone torso and head: the body lies pitched 90 degrees, spine, neck and head turn back toward the view. */
    private static final Map<String, List<Object>> AIM = Map.of("UpBody", List.of("-10", "0", "0"), "AllHead",
        List.of("-38+math.clamp(ysm.head_pitch,-45,45)*0.10", "math.clamp(ysm.head_yaw,-60,60)*0.17", "0"), "Head",
        List.of("-42+math.clamp(ysm.head_pitch,-45,45)*0.22", "math.clamp(ysm.head_yaw,-60,60)*0.38", "0"));
    /** parallel6's mining cycle, which the slowed swings stretched 1.15 times. */
    private static final Pattern CYCLE =
        Pattern.compile("(math\\.mod\\(query\\.life_time - v\\.tool_cycle - 0\\.2 \\+ )([\\d.]+), ([\\d.]+)\\) / ([\\d.]+)");
    private static final String MINING_TERM = " : t.f * (";

    private MotionRulesSwing() {}

    private static Map<String, String> linked(String... pairs) {
        var result = new LinkedHashMap<String, String>();
        for (var i = 0; i < pairs.length; i += 2) {
            result.put(pairs[i], pairs[i + 1]);
        }
        return Collections.unmodifiableMap(result);
    }

    private static Map<String, Double> durations() {
        var result = new LinkedHashMap<String, Double>();
        result.put("swing:sword", .59);
        result.put("swing:axe", .62);
        result.put("swing:pickaxe", .57);
        result.put("swing:shovel", .60);
        result.put("hold_mainhand:fishing", 1.65);
        result.put("swing:fishing_rod", .82);
        result.put("swing_offhand:fishing_rod", .82);
        return Collections.unmodifiableMap(result);
    }

    private static final class Builtin {
        static final JsonObject MAIN = load("main.animation.json");
        static final JsonObject ARM = load("arm.animation.json");

        static JsonObject load(String file) {
            try (var stream = MotionRulesSwing.class.getResourceAsStream(BUILTIN + file)) {
                if (stream == null) {
                    throw new IOException("YSM's builtin default clips are missing: " + BUILTIN + file);
                }
                return JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8)).getAsJsonObject()
                    .getAsJsonObject("animations");
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
    }

    /**
     * The clips by name (whole clips with "replace", parallel6 a merge clip), from the generated set's clips (as its
     * JSON text has them) and the model's skeleton; none without the HumanMega reference data. A tool swing the set
     * lacks (or parallel6 in another form) is not made; neither are the sword variants without swing:sword. Nothing
     * here aliases the arguments.
     */
    static Map<String, JsonObject> clips(JsonObject current, Map<String, TaczRetarget.Bone> skeleton) {
        var result = new LinkedHashMap<String, JsonObject>();
        if (!MotionRulesSwingRig.available()) {
            return result;
        }
        var rig = RuleRig.joints(skeleton);
        var posable = MotionRulesSwingRig.posable(rig);
        var a = new LinkedHashMap<String, JsonObject>();
        // low_crawl: the prone branch on the shared clips, builtin ones copied whole.
        for (var name : NAMES) {
            var clip = base(current, name);
            if (clip == null || !shared(name)) {
                continue;
            }
            var made = lowCrawl(clip, a.get(name), !current.has(name));
            if (boneSet(made).size() > 0) {
                a.put(name, made);
            }
        }
        // extra_fbx: the item clips whole, the arms with the reference's accent.
        for (var name : TARGETS.keySet()) {
            var base = current.get(name) instanceof JsonObject own ? own
                : Builtin.ARM.get(name) instanceof JsonObject arm ? arm
                : Builtin.MAIN.get(name) instanceof JsonObject main ? main : null;
            if (base == null) {
                continue;
            }
            if (!current.has(name)) {
                var clip = base.deepCopy();
                update(clip, a.get(name));
                clip.addProperty(MODE, AnimationOverlay.REPLACE);
                a.put(name, clip);
            }
            transplant(name, a.computeIfAbsent(name, key -> clip(new JsonObject())), base);
        }
        // The tool swings whole and slowed 1.15 times, parallel6's cycle with them.
        for (var name : TOOLS.keySet()) {
            if (!(current.get(name) instanceof JsonObject own) || !posable
                || number(own.has("animation_length") ? py(own.get("animation_length")) : 0L) == 0) {
                a.remove(name);
                continue;
            }
            var clip = own.deepCopy();
            update(clip, a.get(name));
            clip.addProperty(MODE, AnimationOverlay.REPLACE);
            a.put(name, clip);
            rescale(clip, number(py(clip.get("animation_length"))) * 1.15);
        }
        var cycle = current.get("parallel6") instanceof JsonObject own && posable ? mining(own) : null;
        if (cycle != null) {
            a.put("parallel6", cycle);
        }
        // reach_brake: the swings' and fishing clips' lengths, their authored arms.
        for (var entry : DURATION.entrySet()) {
            var clip = a.get(entry.getKey());
            if (clip != null) {
                rescale(clip, entry.getValue());
                reachArms(entry.getKey(), clip, entry.getValue());
            }
        }
        // tool_sweep, coherent, ref_upper (with handed.arm_paths).
        sweep(a);
        for (var name : TOOLS.keySet()) {
            var clip = a.get(name);
            if (clip != null) {
                bodytool(name, clip, rig);
            }
        }
        if (a.containsKey("parallel6")) {
            continuous(a.get("parallel6"), rig);
        }
        if (posable) {
            upper(a, rig);
        } else {
            FISHING.keySet().forEach(a::remove);
        }
        // sword_variants, the swing lean, pack_balanced.
        var sword = a.get("swing:sword");
        if (sword != null && sword.has("timeline")) {
            variants(sword, rig, a);
        }
        lean(a);
        balanced(a);
        for (var name : NAMES) {
            if (a.containsKey(name)) {
                result.put(name, a.get(name));
            }
        }
        return result;
    }

    /** low_crawl's clip of a name: the generated one, else builtin (main's swings and uses before the arm set's). */
    @Nullable
    private static JsonObject base(JsonObject current, String name) {
        if (current.get(name) instanceof JsonObject own) {
            return own;
        }
        if ((name.startsWith("swing") || name.startsWith("use_")) && Builtin.MAIN.get(name) instanceof JsonObject main) {
            return main;
        }
        return Builtin.ARM.get(name) instanceof JsonObject arm ? arm : null;
    }

    /** A clip's fields and bones taken over from another (dict.update: kept places, new ones appended). */
    private static void update(JsonObject clip, @Nullable JsonObject from) {
        if (from == null) {
            return;
        }
        for (var field : from.entrySet()) {
            if (!field.getKey().equals("bones")) {
                clip.add(field.getKey(), field.getValue().deepCopy());
            }
        }
        var bones = boneSet(clip);
        for (var bone : boneSet(from).entrySet()) {
            bones.add(bone.getKey(), bone.getValue().deepCopy());
        }
    }

    private static JsonObject clip(JsonObject bones) {
        var clip = new JsonObject();
        clip.add("bones", bones);
        return clip;
    }

    private static JsonObject object(JsonObject parent, String key) {
        return parent.get(key) instanceof JsonObject child ? child : new JsonObject();
    }

    private static JsonObject boneSet(JsonObject clip) {
        if (!(clip.get("bones") instanceof JsonObject)) {
            clip.add("bones", new JsonObject());
        }
        return clip.getAsJsonObject("bones");
    }

    private static JsonObject bone(JsonObject bones, String name) {
        if (!(bones.get(name) instanceof JsonObject)) {
            bones.add(name, new JsonObject());
        }
        return bones.getAsJsonObject(name);
    }

    private static boolean shared(String name) {
        for (var prefix : SHARED) {
            if (name.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> shoulders(JsonObject bones) {
        var result = new ArrayList<String>();
        for (var name : bones.keySet()) {
            if (SHOULDER.matcher(name).find()) {
                result.add(name);
            }
        }
        return result;
    }

    private static String swap(String joint) {
        return joint.replace("Left", "Temp").replace("Right", "Left").replace("Temp", "Right");
    }

    // ---- low_crawl, extra_fbx ----------------------------------------------------------------------------------------

    /**
     * low_crawl's shared-clip pass: the clip's trunk, head, girdle, clavicle and upper arm / forearm rotations as
     * {@code (prone) ? correction : value} per key component, their positions as {@code (prone) ? 0 : value} (not the
     * forearms'); a builtin clip (fallback) copied whole first.
     */
    private static JsonObject lowCrawl(JsonObject clip, @Nullable JsonObject earlier, boolean fallback) {
        var replacement = fallback || earlier != null && earlier.has(MODE)
            && AnimationOverlay.REPLACE.equals(earlier.get(MODE).getAsString());
        var result = earlier != null && earlier.size() > 0 ? earlier.deepCopy()
            : fallback ? clip.deepCopy() : new JsonObject();
        if (replacement) {
            result.addProperty(MODE, AnimationOverlay.REPLACE);
        }
        var bones = object(clip, "bones");
        var target = boneSet(result);
        var joints = new LinkedHashSet<>(shoulders(bones));
        joints.addAll(List.of("Head", "AllHead", "UpBody", "Arm", "LeftArm", "RightArm", "LeftForeArm", "RightForeArm"));
        for (var joint : joints) {
            if (!(bones.get(joint) instanceof JsonObject channels) || !channels.has("rotation")) {
                continue;
            }
            var source = channels.get("rotation");
            if (replacement && target.get(joint) instanceof JsonObject own && own.has("rotation")) {
                source = own.get("rotation");
            }
            var into = bone(target, joint);
            into.add("rotation", vectors(source, vector -> {
                var corrected = correction(joint, vector);
                var branched = new ArrayList<Object>();
                for (var i = 0; i < Math.min(vector.size(), corrected.size()); i++) {
                    branched.add(branch(vector.get(i), corrected.get(i)));
                }
                return branched;
            }));
            if (channels.has("position") && !joint.equals("LeftForeArm") && !joint.equals("RightForeArm")) {
                into.add("position", vectors(channels.get("position"), vector -> {
                    var branched = new ArrayList<Object>();
                    for (var value : vector) {
                        branched.add(branch(value, 0L));
                    }
                    return branched;
                }));
            }
        }
        return result;
    }

    private static String branch(Object value, Object corrected) {
        var a = str(value);
        var b = str(corrected);
        return a.equals(b) ? b : "(" + PRONE + ") ? (" + b + ") : (" + a + ")";
    }

    private static List<Object> correction(String joint, List<Object> vector) {
        var aim = AIM.get(joint);
        if (aim != null) {
            return aim;
        }
        if (joint.equals("Arm")) {
            return List.of(0L, 0L, 0L);
        }
        double[][] axes;
        if (joint.endsWith("ForeArm")) {
            axes = new double[][] {{-70, 50}, {0, 29}, {0, 29}};
        } else if (joint.equals("LeftArm") || joint.equals("RightArm")) {
            axes = new double[][] {{-51, 41}, {0, 31}, {joint.startsWith("Left") ? -22 : 22, 22}};
        } else {
            axes = new double[][] {{0, 7}, {0, 9}, {0, 6}};
        }
        var result = new ArrayList<Object>();
        for (var i = 0; i < Math.min(vector.size(), 3); i++) {
            result.add(bound(vector.get(i), (long)axes[i][0], (long)axes[i][1]));
        }
        return result;
    }

    /** A value soft-limited to mid +- half (tanh, 4 decimals), Molang clamped to it. */
    private static Object bound(Object value, long mid, long half) {
        var number = toFloat(value);
        if (number != null) {
            return MotionRules.round(mid + half * StrictMath.tanh((number - mid) / half), 4);
        }
        return "math.clamp((" + str(value) + ")," + (mid - half) + "," + (mid + half) + ")";
    }

    /**
     * extra_fbx.transplant on an item clip: per upper arm and forearm the reference's accent (the joint's turn from its
     * first frame, soft-capped, in the body's axes; mirrored for the off-hand rod and the main-hand shield) added to
     * the builtin clip's keys and a 24 per second grid, faded in and out over the first and last 15 % (smoothstep),
     * with the prone branch.
     */
    private static void transplant(String name, JsonObject anim, JsonObject base) {
        var mirrored = name.equals("swing_offhand:fishing_rod") || name.equals("use_mainhand:shield");
        var bones = object(base, "bones");
        for (var joint : ACCENTS) {
            var original = object(bones, joint).get("rotation");
            if (original == null) {
                continue;
            }
            var accent = MotionRulesSwingRig.curve(TARGETS.get(name), mirrored ? swap(joint) : joint);
            var keys = frames(original);
            var length = base.has("animation_length") ? number(py(base.get("animation_length"))) : 0;
            if (length == 0) {
                length = keys.isEmpty() ? 0 : Collections.max(keys.keySet());
            }
            if (length == 0) {
                length = 1.0;
            }
            var times = new TreeSet<>(keys.keySet());
            var count = Math.max(5, (long)Math.rint(length * 24) + 1);
            for (var i = 0; i < count; i++) {
                times.add(i == count - 1 ? length : i * (length / (count - 1)));
            }
            var channel = new JsonObject();
            for (var time : times) {
                var phase = Math.min(1, time / length);
                var amp = Math.min(1, Math.min(phase / .15, (1 - phase) / .15));
                amp = amp * amp * (3 - 2 * amp);
                var old = sample(keys, time);
                var at = phase * (accent.length - 1);
                var low = (int)at;
                var high = Math.min(low + 1, accent.length - 1);
                var values = new ArrayList<Object>();
                for (var c = 0; c < Math.min(old.size(), 3); c++) {
                    var sign = mirrored && c > 0 ? -1 : 1;
                    var dx = sign * accent[low][c] + (sign * accent[high][c] - sign * accent[low][c]) * (at - low);
                    var value = toFloat(old.get(c));
                    values.add(value != null ? (Object)RuleRig.round(value + amp * dx, 4)
                        : "(" + str(old.get(c)) + ")+(" + MotionRules.fixed(amp * dx, 4) + ")");
                }
                var fixed = correction(joint, values);
                var vector = new JsonArray();
                for (var c = 0; c < Math.min(values.size(), fixed.size()); c++) {
                    vector.add(branch(values.get(c), fixed.get(c)));
                }
                channel.add(MotionRules.fixed(time, 6), vector);
            }
            bone(boneSet(anim), joint).add("rotation", channel);
        }
    }

    // ---- the slowed swings, reach_brake ------------------------------------------------------------------------------

    /** reach_brake's stretch: every keyed channel's times scaled to a new length (old: the clip's, else unchanged). */
    private static void rescale(JsonObject clip, double length) {
        var old = clip.has("animation_length") ? number(py(clip.get("animation_length"))) : 0;
        if (old == 0) {
            old = length;
        }
        for (var bone : boneSet(clip).entrySet()) {
            if (!(bone.getValue() instanceof JsonObject channels)) {
                continue;
            }
            for (var name : new ArrayList<>(channels.keySet())) {
                if (channels.get(name) instanceof JsonObject keys) {
                    var moved = new JsonObject();
                    for (var key : keys.entrySet()) {
                        moved.add(MotionRules.fixed(Double.parseDouble(key.getKey()) * length / old, 6), key.getValue());
                    }
                    channels.add(name, moved);
                }
            }
        }
        clip.addProperty("animation_length", length);
    }

    /**
     * parallel6 as the slowed swings left it: the generated clip's bones (a merge clip), the mining cycle's period and
     * offset 1.15 times (4 decimals); null when it is not the generated form (Molang rotations with that cycle, a
     * return on the trunk, arms and hands, the mining term on the trunk, arms and clavicles).
     */
    @Nullable
    private static JsonObject mining(JsonObject generated) {
        var bones = object(generated, "bones").deepCopy();
        for (var name : MotionRulesSwingRig.PATH_JOINTS) {
            if (!(object(bones, name).get("rotation") instanceof JsonArray rotation)) {
                return null;
            }
            for (var element : rotation) {
                if (!(element instanceof JsonPrimitive text) || !text.isString()
                    || !text.getAsString().contains("return ")) {
                    return null;
                }
            }
        }
        for (var bone : bones.entrySet()) {
            if (!(bone.getValue() instanceof JsonObject channels) || !(channels.get("rotation") instanceof JsonArray)) {
                continue;
            }
            var rotation = channels.getAsJsonArray("rotation");
            var gained = CONTINUOUS.contains(bone.getKey()) || SHOULDER.matcher(bone.getKey()).find();
            for (var i = 0; i < rotation.size(); i++) {
                if (!(rotation.get(i) instanceof JsonPrimitive text) || !text.isString()) {
                    return null;
                }
                var matcher = CYCLE.matcher(text.getAsString());
                if (!matcher.find() || gained && !text.getAsString().contains(MINING_TERM)) {
                    return null;
                }
                rotation.set(i, new JsonPrimitive(text.getAsString().substring(0, matcher.start())
                    + matcher.group(1) + slowed(matcher.group(2)) + ", " + slowed(matcher.group(3)) + ") / "
                    + slowed(matcher.group(4)) + text.getAsString().substring(matcher.end())));
            }
        }
        return clip(bones);
    }

    private static String slowed(String number) {
        return repr(MotionRules.round(Double.parseDouble(number) * 1.15, 4));
    }

    /**
     * reach_brake's arms on a tool swing or fishing clip (20 steps): a fixed pose (holding, resting or casting arm)
     * with the reference's accent (0.92 swinging, 0.14 waiting, 0.33 fishing) eased in and out by sin^0.75, and a
     * prone variant: the lying reach plus 0.62 of the clip's own move.
     */
    private static void reachArms(String name, JsonObject clip, double length) {
        var reference = TOOLS.containsKey(name) ? TOOLS.get(name) : FISHING.get(name);
        var mode = name.startsWith("hold") ? "wait" : name.contains("fishing") ? "fish" : "tool";
        var lefty = name.contains("offhand");
        for (var joint : LIMBS) {
            var accent = MotionRulesSwingRig.curve(reference, lefty ? swap(joint) : joint);
            var lying = reach(joint);
            var neutral = authored(joint, 0, accent, mode, lefty);
            bone(boneSet(clip), joint).add("rotation", timeline(length, t -> {
                var v = authored(joint, t, accent, mode, lefty);
                var result = new ArrayList<Object>();
                for (var c = 0; c < 3; c++) {
                    result.add(branch(v[c], MotionRules.round(lying[c] + .62 * (v[c] - neutral[c]), 4)));
                }
                return result;
            }, 20));
        }
    }

    /** reach_brake.reach of a limb lying still: the upper arm or forearm held forward. */
    private static double[] reach(String limb) {
        var s = limb.startsWith("Left") ? 1 : -1;
        var u = .65;
        return limb.endsWith("Arm") && !limb.contains("Fore") ? new double[] {-60 - 58 * u, 4 * s, -10 * s}
            : new double[] {-82 + 48 * u, 0, 2 * s};
    }

    /** reach_brake.authored: a limb's pose at a phase (accent: the reference's curve of its source joint). */
    private static double[] authored(String joint, double t, double[][] accent, String action, boolean lefty) {
        var side = joint.startsWith("Left");
        var sgn = side ? 1 : -1;
        var active = side == lefty;
        var fish = action.equals("fish");
        var idle = action.equals("wait");
        int[] baseline;
        if (idle || fish) {
            baseline = !joint.contains("Fore") ? new int[] {active ? -28 : -12, 3 * sgn, -6 * sgn}
                : new int[] {active ? -47 : -17, 0, 0};
        } else {
            baseline = !joint.contains("Fore") ? new int[] {active ? -28 : -9, 2 * sgn, -10 * sgn}
                : new int[] {active ? -37 : -18, 0, 0};
        }
        var amount = idle ? .14 : fish ? .33 : .92;
        var i = t * (accent.length - 1);
        var lo = (int)i;
        var hi = Math.min(lo + 1, accent.length - 1);
        var env = StrictMath.pow(StrictMath.sin(Math.PI * t), .75);
        var result = new double[3];
        for (var c = 0; c < 3; c++) {
            var delta = (accent[lo][c] + (i - lo) * (accent[hi][c] - accent[lo][c])) * amount;
            if (lefty && c > 0) {
                delta = -delta;
            }
            result[c] = MotionRules.round(baseline[c] + delta * env, 4);
        }
        return result;
    }

    // ---- tool_sweep --------------------------------------------------------------------------------------------------

    /**
     * tool_sweep: the tool swings' trunk, clavicles and arms add the reference's chest turn (0.72 trunk, 0.17
     * clavicles) or arm accent (0.90 right, 0.55 left), capped and faded (smoothstep over the first 15 % and last
     * 18 %), lying 0.65 of it, on their keys and a 24-step grid (the sword's sideways turn flips with v.tool_slash, the
     * tools' none while mining); parallel6's mining signal gained 1.25 (trunk, right arm) and 1.12 (left arm,
     * clavicles).
     */
    private static void sweep(Map<String, JsonObject> a) {
        for (var tool : TOOLS.entrySet()) {
            var clip = a.get(tool.getKey());
            if (clip == null) {
                continue;
            }
            var sword = tool.getKey().equals("swing:sword");
            var bones = boneSet(clip);
            var length = number(py(clip.get("animation_length")));
            var chest = MotionRulesSwingRig.torso(tool.getValue());
            var joints = new ArrayList<String>();
            joints.add("UpBody");
            joints.addAll(shoulders(bones));
            joints.addAll(LIMBS);
            for (var joint : joints) {
                if (!object(bones, joint).has("rotation")) {
                    continue;
                }
                var keys = frames(object(bones, joint).get("rotation"));
                var times = new TreeSet<>(keys.keySet());
                for (var i = 0; i < 25; i++) {
                    times.add(MotionRules.round(length * i / 24, 6));
                }
                var arm = ACCENTS.contains(joint) ? MotionRulesSwingRig.curve(tool.getValue(), joint) : null;
                var output = new JsonObject();
                for (var time : times) {
                    var u = Math.min(1, time / length);
                    var base = sample(keys, time);
                    var delta = arm != null ? wave(arm, u, 30, joint.startsWith("Right") ? .90 : .55)
                        : wave(chest, u, 24, joint.equals("UpBody") ? .72 : .17);
                    var vector = new JsonArray();
                    for (var axis = 0; axis < Math.min(base.size(), 3); axis++) {
                        var x = base.get(axis);
                        var y = MotionRules.round(delta[axis], 3);
                        if (y == 0) {
                            vector.add(json(List.of(x)).get(0));
                            continue;
                        }
                        var add = branch(y, MotionRules.round(y * .65, 3));
                        if (sword && axis == 1) {
                            add = "((v.tool_slash>0.5)?1:-1)*(" + add + ")";
                        }
                        if (!sword) {
                            add = "((v.tool_mining>0.5)?0:(" + add + "))";
                        }
                        vector.add("(" + str(x) + ")+(" + add + ")");
                    }
                    output.add(MotionRules.fixed(time, 6), vector);
                }
                object(bones, joint).add("rotation", output);
            }
        }
        var parallel = a.get("parallel6");
        if (parallel != null) {
            for (var bone : boneSet(parallel).entrySet()) {
                var name = bone.getKey();
                var big = name.equals("UpBody") || name.equals("RightArm") || name.equals("RightForeArm");
                if (!big && !name.equals("LeftArm") && !name.equals("LeftForeArm") && !SHOULDER.matcher(name).find()
                    || !(object(boneSet(parallel), name).get("rotation") instanceof JsonArray rotation)) {
                    continue;
                }
                for (var i = 0; i < rotation.size(); i++) {
                    var text = rotation.get(i).getAsString();
                    var at = text.indexOf(MINING_TERM);
                    rotation.set(i, new JsonPrimitive(text.substring(0, at) + " : " + (big ? "1.25" : "1.12")
                        + " * t.f * (" + text.substring(at + MINING_TERM.length())));
                }
            }
        }
    }

    /** tool_sweep.wave: a curve at a phase (by frame index), capped, faded in over 15 % and out over 18 %, scaled. */
    private static double[] wave(double[][] curve, double t, double limit, double scale) {
        var i = t * (curve.length - 1);
        var j = (int)i;
        var k = Math.min(j + 1, curve.length - 1);
        var w = Math.min(1, Math.min(t / .15, (1 - t) / .18));
        var fade = w * w * (3 - 2 * w);
        var result = new double[3];
        for (var c = 0; c < 3; c++) {
            var v = curve[j][c] + (curve[k][c] - curve[j][c]) * (i - j);
            result[c] = Math.min(Math.max(v, -limit), limit) * fade * scale;
        }
        return result;
    }

    // ---- coherent ----------------------------------------------------------------------------------------------------

    /**
     * coherent.bodytool on a tool swing: the trunk, arms and hands follow the reference's swing retargeted onto the
     * skeleton ({@link MotionRulesSwingRig#toolPaths}), standing on a relaxed pose (0.80 trunk, 0.78 limbs) and lying on
     * the prone support pose (0.40 right side, 0.21 left), as {@code (prone) ? low : main} on the reference's frames
     * over the clip (the tools none while mining).
     */
    private static void bodytool(String name, JsonObject clip, Map<String, RuleRig.Joint> rig) {
        var wanted = new ArrayList<String>();
        wanted.add("AllBody");
        wanted.addAll(BODY);
        var target = MotionRulesSwingRig.retarget(TOOLS.get(name), rig, wanted);
        var body = target.bones().get("AllBody");
        var sword = name.equals("swing:sword");
        var length = number(py(clip.get("animation_length")));
        var sec = target.length();
        var ts = new double[target.times().size()];
        var u = new double[ts.length];
        for (var i = 0; i < ts.length; i++) {
            ts[i] = Double.parseDouble(target.times().get(i));
            u[i] = ts[i] / sec;
        }
        for (var joint : BODY) {
            var turns = target.bones().get(joint);
            if (turns == null) {
                continue;
            }
            var right = joint.startsWith("Right");
            var paths = MotionRulesSwingRig.toolPaths(joint, turns, joint.equals("UpBody") ? body : null, u,
                joint.equals("UpBody") ? .80 : .78, restPose(joint), right ? .40 : .21, pronePose(joint));
            var track = new JsonObject();
            for (var i = 0; i < ts.length; i++) {
                var vector = new JsonArray();
                for (var axis = 0; axis < 3; axis++) {
                    var value = branch(paths[0][i][axis], paths[1][i][axis]);
                    vector.add(sword ? value : "((v.tool_mining>0.5)?0:(" + value + "))");
                }
                track.add(MotionRules.fixed(ts[i] / sec * length, 6), vector);
            }
            bone(boneSet(clip), joint).add("rotation", track);
        }
    }

    private static double[] restPose(String joint) {
        return switch (joint) {
            case "RightArm" -> new double[] {-28, -2, 10};
            case "LeftArm" -> new double[] {-9, 2, -10};
            case "RightForeArm" -> new double[] {-37, 0, 0};
            case "LeftForeArm" -> new double[] {-18, 0, 0};
            default -> new double[] {0, 0, 0};
        };
    }

    private static double[] pronePose(String joint) {
        return switch (joint) {
            case "UpBody" -> new double[] {-10, 0, 0};
            case "RightArm" -> new double[] {-100, -4, 10};
            case "LeftArm" -> new double[] {-90, 4, -10};
            case "RightForeArm" -> new double[] {-48, 0, -2};
            case "LeftForeArm" -> new double[] {-70, 0, 2};
            default -> new double[] {0, 0, 0};
        };
    }

    /**
     * coherent.continuous on parallel6: the trunk's and arms' mining signal replaced by the held tool's loop
     * (TreeChopping01 - Loop, MiningOneHand01_R - Wall / - Ground) against its mean turn, soft-capped (42 degrees,
     * trunk 24) as a 12-piece curve of the cycle, lying 0.32 of it.
     */
    private static void continuous(JsonObject parallel, Map<String, RuleRig.Joint> rig) {
        var wanted = new ArrayList<String>();
        wanted.add("AllBody");
        wanted.addAll(CONTINUOUS);
        var curves = new HashMap<String, Map<String, String[]>>();
        for (var loop : LOOPS.entrySet()) {
            var target = MotionRulesSwingRig.retarget(loop.getValue(), rig, wanted);
            var byJoint = new HashMap<String, String[]>();
            for (var joint : CONTINUOUS) {
                var signal = MotionRulesSwingRig.centered(target.bones().get(joint),
                    joint.equals("UpBody") ? target.bones().get("AllBody") : null, joint.equals("UpBody") ? 24 : 42);
                var axes = new String[3];
                for (var c = 0; c < 3; c++) {
                    axes[c] = piecewise(column(signal, c), 12, 5);
                }
                byJoint.put(joint, axes);
            }
            curves.put(loop.getKey(), byJoint);
        }
        var bones = boneSet(parallel);
        for (var joint : CONTINUOUS) {
            var rotation = object(bones, joint).getAsJsonArray("rotation");
            for (var i = 0; i < rotation.size(); i++) {
                var text = rotation.get(i).getAsString();
                var at = text.indexOf("return ");
                var prefix = at < 0 ? text : text.substring(0, at);
                var value = curves.get("axe").get(joint)[i];
                for (var tool : new String[] {"pickaxe", "shovel"}) {
                    value = "(ctrl.hold('mainhand', ':" + tool + "') ? " + curves.get(tool).get(joint)[i] + " : " + value
                        + ")";
                }
                rotation.set(i, new JsonPrimitive(prefix + "return (v.tool_mining<0.5 || t.f<=0)?0:(t.f*((" + PRONE
                    + ")?0.32:1)*" + value + ");"));
            }
        }
    }

    /**
     * coherent.continuous' curve (pieces 12, time places 5) and ref_upper.loop_expr's (16, 4: the last two samples
     * reconciled to close the loop): the samples at the pieces' ends, the last the first, as nested Molang ternaries
     * on t.s of straight pieces (values and slopes 2 decimals).
     */
    private static String piecewise(double[] values, int pieces, int places) {
        var t = MotionRulesSwingRig.linspace(0, 1, values.length);
        var at = MotionRulesSwingRig.linspace(0, 1, pieces + 1);
        var z = new double[pieces + 1];
        for (var i = 0; i <= pieces; i++) {
            z[i] = RuleRig.interp(at[i], t, values);
        }
        if (pieces == 16) {
            z[pieces - 1] += .35 * (z[0] - z[pieces]);
        }
        z[pieces] = z[0];
        return segment(z, 0, pieces, pieces, places);
    }

    private static String segment(double[] z, int lo, int hi, int pieces, int places) {
        if (hi - lo == 1) {
            return "(" + MotionRules.fixed(z[lo], 2) + "+(t.s-" + MotionRules.fixed((double)lo / pieces, places) + ")*"
                + MotionRules.fixed(pieces * (z[hi] - z[lo]), 2) + ")";
        }
        var mid = (lo + hi) / 2;
        return "(t.s<" + MotionRules.fixed((double)mid / pieces, places) + "?" + segment(z, lo, mid, pieces, places)
            + ":" + segment(z, mid, hi, pieces, places) + ")";
    }

    private static double[] column(double[][] rows, int c) {
        var result = new double[rows.length];
        for (var i = 0; i < rows.length; i++) {
            result[i] = rows[i][c];
        }
        return result;
    }

    // ---- ref_upper, sword_variants -----------------------------------------------------------------------------------

    /**
     * ref_upper with handed.arm_paths: standing, the tool swings' and fishing clips' trunk, arms and hands take the
     * reference's arm paths (the off-hand rod mirrored; the tools none while mining) on their keys (a joint without
     * keys: the reference's frames), {@code ((prone)?(value before):(path))}; parallel6's trunk, arms and hands the
     * mining loops' paths as 16-piece curves of the cycle, lying the signal before.
     */
    private static void upper(Map<String, JsonObject> a, Map<String, RuleRig.Joint> rig) {
        var paths = new HashMap<String, Map<String, double[][]>>();
        for (var reference : UPPER.values()) {
            paths.computeIfAbsent(reference, key -> MotionRulesSwingRig.armPaths(key, rig));
        }
        for (var entry : UPPER.entrySet()) {
            var name = entry.getKey();
            var clip = a.get(name);
            if (clip == null) {
                continue;
            }
            var tool = TOOLS.containsKey(name) && !name.equals("swing:sword");
            var mirror = name.startsWith("swing_offhand");
            var length = number(py(clip.get("animation_length")));
            var bones = boneSet(clip);
            for (var joint : MotionRulesSwingRig.PATH_JOINTS) {
                var values = paths.get(entry.getValue()).get(mirror ? swap(joint) : joint);
                var grid = MotionRulesSwingRig.linspace(0, 1, values.length);
                var channels = bone(bones, joint);
                var track = channels.has("rotation") ? channels.get("rotation") : new JsonObject();
                var keys = new ArrayList<String>();
                if (track instanceof JsonObject keyed) {
                    keys.addAll(keyed.keySet());
                    keys.sort((x, y) -> Double.compare(Double.parseDouble(x), Double.parseDouble(y)));
                }
                var times = keys.isEmpty() ? MotionRulesSwingRig.linspace(0, length, values.length)
                    : keys.stream().mapToDouble(Double::parseDouble).toArray();
                var result = new JsonObject();
                for (var ix = 0; ix < times.length; ix++) {
                    List<Object> raw;
                    if (!keys.isEmpty()) {
                        var key = track.getAsJsonObject().get(keys.get(ix));
                        if (key instanceof JsonObject prePost) {
                            key = prePost.has("post") ? prePost.get("post") : prePost.get("pre");
                        }
                        raw = values(key.getAsJsonArray());
                    } else if (track instanceof JsonArray constant) {
                        raw = values(constant);
                    } else {
                        raw = List.of(0L, 0L, 0L);
                    }
                    var vector = new JsonArray();
                    for (var axis = 0; axis < 3; axis++) {
                        var column = column(values, axis);
                        if (mirror && axis > 0) {
                            for (var i = 0; i < column.length; i++) {
                                column[i] = -column[i];
                            }
                        }
                        var number = repr(RuleRig.round(RuleRig.interp(times[ix] / length, grid, column), 2));
                        vector.add("((" + PRONE + ")?(" + str(raw.get(axis)) + "):("
                            + (tool ? "((v.tool_mining>0.5)?0:" + number + ")" : number) + "))");
                    }
                    result.add(MotionRules.fixed(times[ix], 6), vector);
                }
                channels.add("rotation", result);
            }
        }
        var parallel = a.get("parallel6");
        if (parallel != null) {
            var bones = boneSet(parallel);
            for (var joint : MotionRulesSwingRig.PATH_JOINTS) {
                var rotation = object(bones, joint).getAsJsonArray("rotation");
                for (var axis = 0; axis < rotation.size(); axis++) {
                    var text = rotation.get(axis).getAsString();
                    var at = text.indexOf("return ");
                    var legacy = text.substring(at + "return ".length()).replaceFirst(";+$", "");
                    var choices = new HashMap<String, String>();
                    for (var loop : LOOPS.entrySet()) {
                        choices.put(loop.getKey(), piecewise(column(paths.get(loop.getValue()).get(joint), axis), 16, 4));
                    }
                    var value = choices.get("pickaxe");
                    for (var tool : new String[] {"axe", "shovel"}) {
                        value = "(ctrl.hold('mainhand', ':" + tool + "')?" + choices.get(tool) + ":" + value + ")";
                    }
                    rotation.set(axis, new JsonPrimitive(text.substring(0, at) + "return ((" + PRONE + ")?(" + legacy
                        + "):((v.tool_mining<0.5 || t.f<=0)?0:t.f*" + value + "));"));
                }
            }
        }
    }

    /**
     * sword_variants: stage:sword_1 / 2 / 4 from Attack1H01_R / 02_R / 04_R, their trunk, arms and hands on the
     * reference's arm paths (3 decimals) over the swing's length scaled by the reference's against Attack1H03_R's 1.3
     * s, with the swing's v.tool_slash timeline; not looping, whole clips.
     */
    private static void variants(JsonObject sword, Map<String, RuleRig.Joint> rig, Map<String, JsonObject> a) {
        var swing = number(py(sword.get("animation_length")));
        for (var i : new int[] {1, 2, 4}) {
            var reference = "Attack1H0" + i + "_R";
            var paths = MotionRulesSwingRig.armPaths(reference, rig);
            var length = RuleRig.round(swing * MotionRulesSwingRig.clip(reference).length() / 1.3, 5);
            var bones = new JsonObject();
            for (var path : paths.entrySet()) {
                var values = path.getValue();
                var times = MotionRulesSwingRig.linspace(0, length, values.length);
                var track = new JsonObject();
                for (var k = 0; k < values.length; k++) {
                    var vector = new JsonArray();
                    for (var c = 0; c < 3; c++) {
                        vector.add(RuleRig.round(values[k][c], 3));
                    }
                    track.add(MotionRules.fixed(times[k], 6), vector);
                }
                var channels = new JsonObject();
                channels.add("rotation", track);
                bones.add(path.getKey(), channels);
            }
            var clip = new JsonObject();
            clip.addProperty("animation_length", length);
            clip.addProperty("loop", false);
            clip.addProperty(MODE, AnimationOverlay.REPLACE);
            clip.add("timeline", sword.get("timeline").deepCopy());
            clip.add("bones", bones);
            a.put("stage:sword_" + i, clip);
        }
    }

    // ---- the swing lean, pack_balanced -------------------------------------------------------------------------------

    /**
     * The swing lean: the trunk's pitch plus peak * sin^2 over the clip, 5 degrees (axe 6) on the swings (not prone, the
     * tools not while mining) and the variants (numbers, 3 decimals); parallel6's trunk 5 over the mining cycle.
     */
    private static void lean(Map<String, JsonObject> a) {
        for (var name : new String[] {"swing:sword", "swing:axe", "swing:pickaxe", "swing:shovel", "stage:sword_1",
            "stage:sword_2", "stage:sword_4"}) {
            var clip = a.get(name);
            if (clip == null) {
                continue;
            }
            var stage = name.startsWith("stage:");
            var condition = stage ? "" : PRONE + (name.equals("swing:sword") ? "" : " || v.tool_mining>0.5");
            var peak = name.equals("swing:axe") ? 6 : 5;
            leanTrack(clip, "UpBody", f -> value -> !stage
                ? "(" + str(value) + ")+((" + condition + ")?0:" + repr(MotionRules.round(peak * f, 3)) + ")"
                : (Object)MotionRules.round(number(value) + peak * f, 3));
        }
        var parallel = a.get("parallel6");
        if (parallel != null) {
            append(parallel, "UpBody", ")+((" + PRONE + " || v.tool_mining<0.5)?0:t.f*(2.5-2.5*math.cos(360*t.s)));");
        }
    }

    /**
     * pack_balanced: the sword and axe swings' and the variants' trunk pitch plus 8 (axe 7) * sin^2 over the clip, the
     * head -8 * sin^2 (a head track keyed as the trunk where there was none; the swings not prone, the axe not while
     * mining); parallel6's trunk and head 7 / -7 over the cycle while mining with an axe.
     */
    private static void balanced(Map<String, JsonObject> a) {
        for (var name : new String[] {"swing:sword", "swing:axe", "stage:sword_1", "stage:sword_2", "stage:sword_4"}) {
            var clip = a.get(name);
            if (clip == null || !(object(object(clip, "bones"), "UpBody").get("rotation") instanceof JsonObject body)) {
                continue;
            }
            var condition = name.startsWith("swing:") ? PRONE + (name.equals("swing:axe") ? " || v.tool_mining>0.5" : "")
                : "";
            var head = bone(boneSet(clip), "Head");
            if (!head.has("rotation")) {
                var keys = new JsonObject();
                for (var time : body.keySet()) {
                    keys.add(time, json(List.of(0L, 0L, 0L)));
                }
                head.add("rotation", keys);
            }
            var lift = name.equals("swing:axe") ? 7 : 8;
            for (var entry : new Object[][] {{"UpBody", lift}, {"Head", -8}}) {
                var peak = (int)entry[1];
                leanTrack(clip, (String)entry[0], f -> value -> balance(value, peak * f, condition));
            }
        }
        var parallel = a.get("parallel6");
        if (parallel != null) {
            for (var entry : new Object[][] {{"UpBody", 7}, {"Head", -7}}) {
                var half = (int)entry[1] / 2.0;
                append(parallel, (String)entry[0], ")+((" + PRONE + " || v.tool_mining<0.5 || !ctrl.hold('mainhand', "
                    + "':axe'))?0:t.f*" + repr(half) + "*(1-math.cos(360*t.s)));");
            }
        }
    }

    /** pack_balanced.add: a number plus the offset (3 decimals), else Molang adding it (not under the condition). */
    private static Object balance(Object value, double offset, String condition) {
        if (value instanceof Number && condition.isEmpty()) {
            return MotionRules.round(number(value) + offset, 3);
        }
        return condition.isEmpty() ? "(" + str(value) + ")+(" + MotionRules.fixed(offset, 3) + ")"
            : "(" + str(value) + ")+(" + condition + "?0:" + MotionRules.fixed(offset, 3) + ")";
    }

    /**
     * A keyed track's pitch component through fn(sin^2 of the key's phase in the clip) where that is above 1e-5 (the
     * scripts' lean, keys and the other components kept).
     */
    private static void leanTrack(JsonObject clip, String joint, DoubleFunction<UnaryOperator<Object>> fn) {
        if (!(object(object(clip, "bones"), joint).get("rotation") instanceof JsonObject keys)) {
            return;
        }
        var length = number(py(clip.get("animation_length")));
        for (var key : keys.entrySet()) {
            if (!(key.getValue() instanceof JsonArray vector) || vector.size() == 0) {
                continue;
            }
            var s = StrictMath.sin(Math.PI * Double.parseDouble(key.getKey()) / length);
            var f = s * s;
            if (f > .00001) {
                vector.set(0, json(List.of(fn.apply(f).apply(py(vector.get(0))))).get(0));
            }
        }
    }

    /** A Molang term added to the first rotation component of a parallel6 bone (after its last "return "). */
    private static void append(JsonObject parallel, String joint, String term) {
        if (!(object(boneSet(parallel), joint).get("rotation") instanceof JsonArray rotation) || rotation.size() == 0) {
            return;
        }
        var text = rotation.get(0).getAsString();
        var at = text.lastIndexOf("return ");
        if (at < 0) {
            return;
        }
        rotation.set(0, new JsonPrimitive(text.substring(0, at) + "return (" + text.substring(at + "return ".length())
            .replaceFirst(";+$", "") + term));
    }

    // ---- keyframes ---------------------------------------------------------------------------------------------------

    /** pose_patch.timeline: n + 1 keys of fn over the length ("%.6f" times), or fn(0) alone when the length is 0. */
    private static JsonElement timeline(double length, DoubleFunction<List<Object>> fn, int n) {
        if (length == 0) {
            return json(fn.apply(0));
        }
        var keys = new JsonObject();
        for (var i = 0; i <= n; i++) {
            keys.add(MotionRules.fixed(i * length / n, 6), json(fn.apply((double)i / n)));
        }
        return keys;
    }

    /** Every vector of a channel (a constant, or keys with pre / post) through fn; key times and lerp modes kept. */
    private static JsonElement vectors(JsonElement channel, UnaryOperator<List<Object>> fn) {
        if (channel instanceof JsonArray array) {
            return json(fn.apply(values(array)));
        }
        if (channel instanceof JsonObject keys) {
            var result = new JsonObject();
            for (var entry : keys.entrySet()) {
                result.add(entry.getKey(), entry.getKey().equals("lerp_mode") ? entry.getValue().deepCopy()
                    : vectors(entry.getValue(), fn));
            }
            return result;
        }
        return channel.deepCopy();
    }

    /** pose_patch.frames: key times to vectors (a pre / post key's post), a constant at 0. */
    private static LinkedHashMap<Double, List<Object>> frames(JsonElement track) {
        var result = new LinkedHashMap<Double, List<Object>>();
        if (track instanceof JsonObject keys) {
            for (var entry : keys.entrySet()) {
                var value = entry.getValue() instanceof JsonObject key ? key.get("post") : entry.getValue();
                result.put(Double.parseDouble(entry.getKey()), value instanceof JsonArray array ? values(array)
                    : List.of());
            }
        } else if (track instanceof JsonArray array) {
            result.put(0.0, values(array));
        }
        return result;
    }

    private static List<Object> sample(LinkedHashMap<Double, List<Object>> track, double time) {
        var keys = new ArrayList<>(track.keySet());
        Collections.sort(keys);
        var index = 0;
        while (index < keys.size() && keys.get(index) <= time) {
            index++;
        }
        if (index == 0) {
            return track.get(keys.get(0));
        }
        if (index == keys.size()) {
            return track.get(keys.get(keys.size() - 1));
        }
        double a = keys.get(index - 1);
        double b = keys.get(index);
        var from = track.get(a);
        var to = track.get(b);
        var result = new ArrayList<Object>();
        for (var i = 0; i < Math.min(from.size(), to.size()); i++) {
            result.add(mix(from.get(i), to.get(i), (time - a) / (b - a)));
        }
        return result;
    }

    private static Object mix(Object a, Object b, double t) {
        if (equal(a, b) || t == 0) {
            return a;
        }
        if (t == 1) {
            return b;
        }
        var x = toFloat(a);
        var y = x == null ? null : toFloat(b);
        if (y != null) {
            return MotionRules.round(x + (y - x) * t, 5);
        }
        return "((" + str(a) + ")+((" + str(b) + ")-(" + str(a) + "))*" + MotionRules.fixed(t, 6) + ")";
    }

    // ---- Python values -----------------------------------------------------------------------------------------------
    // The scripts read the JSON with Python's json (integer literals to int, other numbers to float) and wrote numbers
    // into Molang with str(), round() and format(): these do the same on String / Long / Double.

    private static List<Object> values(JsonArray array) {
        var result = new ArrayList<Object>(array.size());
        for (var element : array) {
            result.add(py(element));
        }
        return result;
    }

    private static Object py(JsonElement element) {
        if (!(element instanceof JsonPrimitive primitive)) {
            return element.toString();
        }
        if (primitive.isString()) {
            return primitive.getAsString();
        }
        if (primitive.isBoolean()) {
            return primitive.getAsBoolean() ? 1L : 0L;
        }
        var text = primitive.getAsNumber().toString();
        if (text.matches("-?\\d{1,18}")) {
            return Long.parseLong(text);
        }
        return Double.parseDouble(text);
    }

    private static JsonArray json(List<Object> vector) {
        var array = new JsonArray();
        for (var value : vector) {
            if (value instanceof String text) {
                array.add(text);
            } else {
                array.add((Number)value);
            }
        }
        return array;
    }

    /** A number's value, 0 for anything else. */
    private static double number(Object value) {
        var number = toFloat(value);
        return number == null || number.isNaN() ? 0 : number;
    }

    /** Python's float(value), null where it raises ValueError. */
    @Nullable
    private static Double toFloat(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        var text = value.toString().strip();
        if (!PY_FLOAT.matcher(text).matches()) {
            return null;
        }
        var lower = text.toLowerCase(Locale.ROOT).replace("_", "");
        if (lower.endsWith("inf") || lower.endsWith("infinity")) {
            return lower.startsWith("-") ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
        }
        if (lower.endsWith("nan")) {
            return Double.NaN;
        }
        return Double.parseDouble(lower);
    }

    /** Python's ==: numbers by value, strings by text. */
    private static boolean equal(Object a, Object b) {
        if (a instanceof Number x && b instanceof Number y) {
            return x instanceof Long && y instanceof Long ? x.longValue() == y.longValue()
                : x.doubleValue() == y.doubleValue();
        }
        return a.equals(b);
    }

    /** Python's str(). */
    private static String str(Object value) {
        if (value instanceof Double number) {
            return repr(number);
        }
        return value.toString();
    }

    private static String repr(double value) {
        return MotionRules.repr(value);
    }
}
