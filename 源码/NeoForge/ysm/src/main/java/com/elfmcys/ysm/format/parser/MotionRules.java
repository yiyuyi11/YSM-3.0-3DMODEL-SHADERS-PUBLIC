package com.elfmcys.ysm.format.parser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.DoubleFunction;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import org.jetbrains.annotations.Nullable;

/**
 * Default motion clips made by rule from a model's own clips, merged into its main set ({@link ImportMotionDefaults}).
 * The rules are the steps of the v19.63 overlay scripts the 93 shipped models' overlays came from, run on what this
 * import generated ("motion_set" "humanmega"), its classic arms ({@link HumanoidImport#classicAnimation}), its
 * skeleton, YSM's builtin default clips and the HumanMega reference data the scripts took from the pack's FBX files
 * ({@link RuleRig}):
 * <ul>
 * <li>Stances and transitions (idle, walk, walk_back, walk_slow, run, sneak, sneak_back, sneaking, loco:*, tac:run*):
 * the classic arm channels (arms, hands, clavicles) wherever the HumanMega ones differ (pose_patch classic_arms), so
 * the HumanMega arms stay only on the prone, gun and tool clips; with them the classic hand locators (the item's turn
 * in the classic hand: the sprint carries' gun), which pose_patch left HumanMega's.</li>
 * <li>Upper-body clips shared with lying prone (tac:aim / hold / fire / reload / draw / melee / grenade, the crossbow
 * and bow uses and holds, swing_hand / swing_offhand) and YSM's builtin item clips the model inherits (holds, uses and
 * swings of items): {@code (ctrl.climb || ctrl.climbing) ? corrected : original} per key component of the trunk, head,
 * shoulder girdle and arm channels, corrected = the prone aim's torso and head, the girdle at rest, the arms soft-limited
 * into ranges a lying body reaches (low_crawl correction); the crossbow clips' hands and DownBody take a fixed prone
 * pose (pose_patch). Builtin clips come in whole (replace); the five tool holds' arms are soft-limited first, food and
 * drink take the finger grasp of the generated carry clip (stage:carry's first key).</li>
 * <li>Walking backwards and stopping: walk_back's and tac:walk_back's thigh-to-foot pitch keys record themselves in
 * entity variables, from which idle's legs blend back to its own in 0.32 s (reach_brake).</li>
 * <li>Prone: lying and crawling empty-handed (climbing, climb): the legs on a sine gait (crawling: a stroke over the
 * clip), the trunk, neck and head turned back toward the view, the girdle at rest, the arms held forward (crawling:
 * reaching in turn with the reference crawl's arm accent). With a gun (tac:climbing* / tac:climb*): the same legs, the
 * generated upper body (shoulder girdle included), the three classes' lying arms 0.32 of the reference's lying idle
 * less its aim, easing to the aim while aiming (v.ads_mix), crawling arms easing to the lying aim (low_crawl,
 * reach_brake, gun_ref); ImportMotionDefaults then puts the hands back on the gun ({@link MotionRulesGunGrip}).
 * coherent's girdle clamp ({@link #girdle}), which the scripts gave every model but the one named pelica, is left out:
 * it pulled the left shoulder out of reach of the gun.
 * bfm:prone_enter / exit: the reference's Prone01-Begin / -End retargeted whole onto the skeleton, the arms on its
 * elbow hinge (coherent, swim_hinge); bfm:dive blended into the lying pose by the Root's tilt (low_crawl); bfm:slide
 * and bfm:slide_crouch: the RunSlide01 arm accents on the clip's arms (extra_fbx).</li>
 * <li>The tool swings, parallel6, the sword combo variants and the fishing, shield and spear accents
 * ({@link MotionRulesSwing}); the full-body stage clips and the airborne jump ({@link MotionRulesStage}).</li>
 * </ul>
 * Numbers inside the Molang strings are written as the scripts' Python wrote them (repr, round, fixed decimals), so
 * the clips equal the shipped overlays' clip for clip.
 */
final class MotionRules {
    private static final String PRONE = "ctrl.climb || ctrl.climbing";
    private static final String MODE = AnimationOverlay.MODE_KEY;
    private static final String BUILTIN = "/assets/ysm/builtin/default/animations/";
    private static final Pattern SHOULDER =
        Pattern.compile("肩|鎖骨|clavic|collar|shoulder", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    /** The stances whose arms go back to classic (pose_patch also listed swim and swim_stand, dropped later). */
    private static final Set<String> STANCES =
        Set.of("idle", "sneaking", "walk", "walk_back", "walk_slow", "run", "sneak", "sneak_back");
    private static final List<String> ARM = List.of("LeftArm", "LeftForeArm", "LeftHand", "RightArm", "RightForeArm",
        "RightHand");
    /** The hands' item locators: the held item's turn in each hand, belonging with that hand's pose. */
    private static final List<String> HAND_LOCATORS = List.of("RightHandLocator", "LeftHandLocator");
    /** Name prefixes of the clips that play over lying prone (low_crawl's shared clips). */
    private static final String[] SHARED = {"swing", "hold_mainhand", "hold_offhand", "use_mainhand", "use_offhand",
        "tac:melee", "tac:mainhand", "tac:offhand", "tac:aim", "tac:hold", "tac:draw", "tac:reload"};
    /** Shared clips a later script rewrote whole (tool swings, FBX item accents): MotionRulesSwing makes those. */
    private static final Set<String> LATER = Set.of("swing:sword", "swing:axe", "swing:pickaxe", "swing:shovel",
        "hold_mainhand:fishing", "swing:fishing_rod", "swing_offhand:fishing_rod", "use_mainhand:shield",
        "use_offhand:shield", "swing:spear");
    /** The tool holds whose arms are soft-limited: per side upper arm and forearm limits by axis (pose_patch). */
    private static final Set<String> TOOLS = Set.of("sword", "pickaxe", "axe", "hoe", "shovel");
    private static final double[] UPPER_LIMITS = {84, 32, 34};
    private static final double[] FORE_LIMITS = {112, 38, 40};
    private static final List<String> LEGS =
        List.of("LeftLeg", "RightLeg", "LeftLowerLeg", "RightLowerLeg", "LeftFoot", "RightFoot");
    /** Prone torso and head: the body lies pitched 90 degrees, spine, neck and head turn back toward the view. */
    private static final Map<String, List<Object>> AIM = Map.of("UpBody", List.of("-10", "0", "0"), "AllHead",
        List.of("-38+math.clamp(ysm.head_pitch,-45,45)*0.10", "math.clamp(ysm.head_yaw,-60,60)*0.17", "0"), "Head",
        List.of("-42+math.clamp(ysm.head_pitch,-45,45)*0.22", "math.clamp(ysm.head_yaw,-60,60)*0.38", "0"));
    private static final Pattern PY_FLOAT = Pattern.compile("[+-]?(?:\\d(?:_?\\d)*(?:\\.(?:\\d(?:_?\\d)*)?)?"
        + "|\\.\\d(?:_?\\d)*)(?:[eE][+-]?\\d(?:_?\\d)*)?|[+-]?(?:inf|infinity|nan)", Pattern.CASE_INSENSITIVE);

    private MotionRules() {}

    /** A generated clip whose classic arms the rules need ({@link HumanoidImport} keeps those). */
    static boolean classicClip(String name) {
        return STANCES.contains(name) || name.startsWith("loco:") || name.startsWith("tac:loco:")
            || name.startsWith("tac:run");
    }

    private static final class Builtin {
        static final JsonObject MAIN = load("main.animation.json");
        static final JsonObject ARM = load("arm.animation.json");

        static JsonObject load(String file) {
            try (var stream = MotionRules.class.getResourceAsStream(BUILTIN + file)) {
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
     * The rule clips by name (merge clips without a mode, whole clips with "replace"), from the generated set's clips
     * (as its JSON text has them), the same clips with classic arms (null: none differ), the model's skeleton and its
     * name (the model file's, without extension: the scripts' per-model exceptions). Nothing here aliases the
     * arguments.
     */
    static JsonObject clips(JsonObject current, @Nullable JsonObject classic, Map<String, TaczRetarget.Bone> skeleton,
        String model) {
        var out = new LinkedHashMap<String, JsonObject>();
        // pose_patch: classic arms on the stances and transitions, the crossbow's prone pose, the tool holds' limits.
        for (var entry : current.entrySet()) {
            var name = entry.getKey();
            if (!entry.getValue().isJsonObject()) {
                continue;
            }
            var bones = object(entry.getValue().getAsJsonObject(), "bones");
            if (classicClip(name)) {
                var reference = classic != null && classic.get(name) instanceof JsonObject clip ? clip
                    : Builtin.MAIN.get(name) instanceof JsonObject clip ? clip : null;
                if (reference != null && reference.size() > 0) {
                    var arms = classicArms(bones, object(reference, "bones"));
                    if (arms.size() > 0) {
                        out.put(name, clip(arms));
                    }
                }
            } else if (name.contains("crossbow") && (name.startsWith("use_") || name.startsWith("hold_"))) {
                var arms = crossbow(name, entry.getValue().getAsJsonObject(), bones);
                if (arms.size() > 0) {
                    out.put(name, clip(arms));
                }
            }
        }
        for (var entry : Builtin.ARM.entrySet()) {
            var name = entry.getKey();
            var item = name.substring(name.lastIndexOf(':') + 1);
            if ((name.startsWith("hold_mainhand:") || name.startsWith("hold_offhand:")) && TOOLS.contains(item)) {
                out.put(name, toolHold(name, current.get(name) instanceof JsonObject own ? own
                    : entry.getValue().getAsJsonObject()));
            }
        }
        // low_crawl: the prone branch on every clip that plays over lying prone, builtin ones copied in whole.
        var base = new LinkedHashMap<String, JsonObject>();
        for (var entry : Builtin.ARM.entrySet()) {
            base.put(entry.getKey(), entry.getValue().getAsJsonObject());
        }
        for (var entry : Builtin.MAIN.entrySet()) {
            if (entry.getKey().startsWith("swing") || entry.getKey().startsWith("use_")) {
                base.put(entry.getKey(), entry.getValue().getAsJsonObject());
            }
        }
        for (var entry : current.entrySet()) {
            if (entry.getValue().isJsonObject()) {
                base.put(entry.getKey(), entry.getValue().getAsJsonObject());
            }
        }
        for (var entry : base.entrySet()) {
            var name = entry.getKey();
            if (!shared(name) || LATER.contains(name)) {
                continue;
            }
            var result = proneBranch(name, entry.getValue(), out.get(name), !current.has(name));
            if (result != null) {
                out.put(name, result);
            }
        }
        var carry = MotionRulesStage.clips(skeleton, model, current, out);
        // stage_export: food and drink hold the carried prop's finger grasp.
        if (carry != null) {
            for (var side : new String[] {"mainhand", "offhand"}) {
                for (var act : new String[] {"eat", "drink"}) {
                    var name = "use_" + side + ":" + act;
                    if (!out.containsKey(name) && !(Builtin.ARM.get(name) instanceof JsonObject)) {
                        continue;
                    }
                    var clip = out.computeIfAbsent(name, key -> Builtin.ARM.getAsJsonObject(key).deepCopy());
                    clip.addProperty(MODE, AnimationOverlay.REPLACE);
                    grasp(clip, carry, side.equals("mainhand") ? "Right" : "Left");
                }
            }
        }
        // reach_brake: the backward stride's leg pitch, carried into idle.
        reverseLegs(current, out);
        // The prone clips: lying, crawling, their transitions and the slide (low_crawl ... swim_hinge).
        prone(current, skeleton).forEach(out::put);
        MotionRulesSwing.clips(current, skeleton).forEach(out::put);
        // Wraps and one-key spikes the linear Euler blend would play as a spin or twitch.
        var result = new JsonObject();
        out.forEach((name, clip) -> result.add(name, RuleKeyJumps.fix(clip)));
        return result;
    }

    private static JsonObject clip(JsonObject bones) {
        var clip = new JsonObject();
        clip.add("bones", bones);
        return clip;
    }

    private static JsonObject object(JsonObject parent, String key) {
        return parent.get(key) instanceof JsonObject child ? child : new JsonObject();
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

    // ---- pose_patch ------------------------------------------------------------------------------------------------

    /**
     * The reference's arm, clavicle and hand locator channels wherever the current clip's differ (a missing arm or
     * clavicle channel: neutral; a locator channel only where the reference keys it). The locators carry the held
     * item's turn in the hand that goes with the reference's hands: pose_patch took the arms alone, so the HumanMega
     * sprint carries (tac:run:rifle / rpg) turned the gun in the classic hands (the left palm 12-14 cm off the
     * handguard, the muzzle swinging 45 degrees a stride).
     */
    private static JsonObject classicArms(JsonObject current, JsonObject reference) {
        var joints = new LinkedHashSet<>(ARM);
        joints.addAll(shoulders(current));
        joints.addAll(shoulders(reference));
        joints.addAll(HAND_LOCATORS);
        var result = new JsonObject();
        for (var joint : joints) {
            var now = object(current, joint);
            var old = object(reference, joint);
            for (var channel : new String[] {"position", "rotation", "scale"}) {
                if (HAND_LOCATORS.contains(joint) && !old.has(channel)) {
                    continue;
                }
                var neutral = constant(channel.equals("scale") ? 1 : 0);
                var track = old.has(channel) ? old.get(channel) : neutral;
                var given = now.has(channel) ? now.get(channel) : neutral;
                if (!given.equals(track)) {
                    if (!result.has(joint)) {
                        result.add(joint, new JsonObject());
                    }
                    result.getAsJsonObject(joint).add(channel, track.deepCopy());
                }
            }
        }
        return result;
    }

    private static JsonArray constant(long value) {
        var array = new JsonArray();
        for (var i = 0; i < 3; i++) {
            array.add(value);
        }
        return array;
    }

    /**
     * A crossbow use or hold lying prone: trunk, head and arms on a fixed prone aim (the loading arm reaching, the shot
     * recoiling) on a 9-key grid, as {@code (prone) ? fixed : original} over the clip's own keys.
     */
    private static JsonObject crossbow(String name, JsonObject clip, JsonObject bones) {
        var main = name.contains("mainhand");
        var length = clip.has("animation_length") ? number(py(clip.get("animation_length"))) : 0;
        var joints = new LinkedHashSet<>(ARM);
        joints.addAll(List.of("Head", "UpBody", "DownBody"));
        joints.addAll(shoulders(bones));
        var result = new JsonObject();
        for (var joint : joints) {
            if (!bones.has(joint)) {
                continue;
            }
            var channels = object(bones, joint);
            var track = channels.has("rotation") ? channels.get("rotation") : constant(0);
            var fixed = new LinkedHashMap<Double, List<Object>>();
            if (length != 0) {
                for (var i = 0; i <= 8; i++) {
                    fixed.put(Double.parseDouble(fixed(i * length / 8, 6)), angles(name, joint, i / 8.0, main));
                }
            } else {
                fixed.put(0.0, angles(name, joint, 0, main));
            }
            var channel = new JsonObject();
            channel.add("rotation", cond(frames(track), fixed));
            result.add(joint, channel);
        }
        return result;
    }

    private static List<Object> angles(String name, String joint, double f, boolean main) {
        var load = name.startsWith("use_");
        var shot = name.endsWith(":crossbow") && !load;
        long sign = main ? 1 : -1;
        Object reach = load ? square(StrictMath.sin(Math.PI * f)) : (Object)0L;
        Object recoil = shot ? square(StrictMath.sin(Math.PI * Math.min(1, f * 3))) : (Object)0L;
        var holding = joint.startsWith("Right") == main;
        if (joint.equals("Head")) {
            return List.of(fixed(number(sum(-74L, recoil, -1)), 3) + "+math.clamp(ysm.head_pitch,-45,45)*0.26",
                "math.clamp(ysm.head_yaw,-55,55)*0.65", "0");
        }
        if (joint.equals("UpBody")) {
            return List.of(-7L, 0L, "math.clamp(ysm.head_yaw,-55,55)*0.10");
        }
        if (joint.equals("DownBody")) {
            return List.of(-2L, 0L, 0L);
        }
        if (joint.endsWith("ForeArm")) {
            return List.of(holding ? sum(-52L, recoil, -3) : sum(-78L, reach, 16), sign * (holding ? 3 : 8), 0L);
        }
        if (joint.endsWith("Arm")) {
            return List.of(holding ? sum(-49L, recoil, -2) : sum(-64L, reach, 8), sign * (holding ? -6 : 16),
                sign * (holding ? 18 : -22));
        }
        if (joint.endsWith("Hand")) {
            return List.of(-4L, sign * (holding ? 3 : -10), sign * (holding ? 5 : -6));
        }
        return List.of(0L, 0L, 0L);
    }

    private static double square(double value) {
        return value * value;
    }

    /** Python's {@code a + factor * b} for an int a and an int 0 or float b (int stays int). */
    private static Object sum(long a, Object b, long factor) {
        return b instanceof Long whole ? (Object)(a + factor * whole) : (Object)(a + factor * (Double)b);
    }

    /** pose_patch.cond: over both tracks' key times, {@code (prone) ? new : old} where they differ. */
    private static JsonElement cond(LinkedHashMap<Double, List<Object>> old, LinkedHashMap<Double, List<Object>> now) {
        var times = new ArrayList<Double>(old.keySet());
        for (var time : now.keySet()) {
            if (!times.contains(time)) {
                times.add(time);
            }
        }
        Collections.sort(times);
        var result = new LinkedHashMap<String, JsonArray>();
        for (var time : times) {
            var a = sample(old, time);
            var b = sample(now, time);
            var vector = new JsonArray();
            for (var i = 0; i < Math.min(a.size(), b.size()); i++) {
                var x = a.get(i);
                var y = b.get(i);
                vector.add(equal(x, y) ? str(x) : "(" + PRONE + ") ? (" + str(y) + ") : (" + str(x) + ")");
            }
            result.put(fixed(time, 6), vector);
        }
        if (result.size() == 1) {
            return result.values().iterator().next();
        }
        var keys = new JsonObject();
        result.forEach(keys::add);
        return keys;
    }

    /** A builtin tool hold with the holding arm's upper arm and forearm soft-limited per axis (tanh), whole. */
    private static JsonObject toolHold(String name, JsonObject source) {
        var clip = source.deepCopy();
        var side = name.contains("offhand") ? "Left" : "Right";
        var bones = object(clip, "bones");
        for (var limb : new String[] {"Arm", "ForeArm"}) {
            if (!(bones.get(side + limb) instanceof JsonObject channels) || !channels.has("rotation")) {
                continue;
            }
            var limits = limb.equals("Arm") ? UPPER_LIMITS : FORE_LIMITS;
            var keys = new JsonObject();
            for (var key : frames(channels.get("rotation")).entrySet()) {
                var vector = new JsonArray();
                var values = key.getValue();
                for (var i = 0; i < Math.min(values.size(), 3); i++) {
                    var number = toFloat(values.get(i));
                    vector.add(number == null ? json(List.of(values.get(i))).get(0)
                        : new JsonPrimitive(round(limits[i] * StrictMath.tanh(number / limits[i]), 4)));
                }
                keys.add(fixed(key.getKey(), 6), vector);
            }
            channels.add("rotation", keys);
        }
        clip.addProperty(MODE, AnimationOverlay.REPLACE);
        return clip;
    }

    // ---- low_crawl -------------------------------------------------------------------------------------------------

    /**
     * low_crawl's shared-clip pass: the clip's trunk, head, girdle, clavicle and upper arm / forearm rotations as
     * {@code (prone) ? correction : value} per key component, their positions as {@code (prone) ? 0 : value} (not the
     * forearms'). earlier = what pose_patch made of the clip; fallback = a builtin clip the set does not have (copied
     * whole).
     */
    @Nullable
    private static JsonObject proneBranch(String name, JsonObject clip, @Nullable JsonObject earlier,
        boolean fallback) {
        var replacement = fallback || earlier != null && earlier.has(MODE)
            && AnimationOverlay.REPLACE.equals(earlier.get(MODE).getAsString());
        var result = earlier != null && earlier.size() > 0 ? earlier.deepCopy()
            : fallback ? clip.deepCopy() : new JsonObject();
        if (replacement) {
            result.addProperty(MODE, AnimationOverlay.REPLACE);
        }
        var bones = object(clip, "bones");
        if (!(result.get("bones") instanceof JsonObject)) {
            result.add("bones", new JsonObject());
        }
        var target = result.getAsJsonObject("bones");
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
            if (!(target.get(joint) instanceof JsonObject)) {
                target.add(joint, new JsonObject());
            }
            var into = target.getAsJsonObject(joint);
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
        return target.size() > 0 ? result : null;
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
            var diff = number - mid;
            return round(mid + half * StrictMath.tanh(diff / half), 4);
        }
        return "math.clamp((" + str(value) + ")," + (mid - half) + "," + (mid + half) + ")";
    }

    // ---- stage_export, reach_brake ---------------------------------------------------------------------------------

    private static void grasp(JsonObject clip, JsonObject carry, String side) {
        if (!(clip.get("bones") instanceof JsonObject)) {
            clip.add("bones", new JsonObject());
        }
        var bones = clip.getAsJsonObject("bones");
        for (var entry : carry.entrySet()) {
            var bone = entry.getKey();
            if (!bone.startsWith(side) || !(bone.contains("Thumb") || bone.contains("Index") || bone.contains("Middle")
                || bone.contains("Ring") || bone.contains("Pinky")) || !(entry.getValue() instanceof JsonObject channels)) {
                continue;
            }
            var rotation = channels.get("rotation");
            JsonElement first = rotation instanceof JsonObject keys && keys.size() > 0
                ? keys.entrySet().iterator().next().getValue() : rotation;
            if (first == null) {
                continue;
            }
            var channel = new JsonObject();
            channel.add("rotation", first.deepCopy());
            bones.add(bone, channel);
        }
    }

    private static void reverseLegs(JsonObject current, Map<String, JsonObject> out) {
        for (var name : new String[] {"walk_back", "tac:walk_back"}) {
            if (!(current.get(name) instanceof JsonObject walk)) {
                continue;
            }
            var bones = boneSet(out.computeIfAbsent(name, key -> clip(new JsonObject())));
            for (var leg : LEGS) {
                var into = bone(bones, leg);
                var track = into.has("rotation") ? into.get("rotation")
                    : object(object(walk, "bones"), leg).get("rotation");
                if (!(track instanceof JsonObject)) {
                    continue;
                }
                var variable = "v.reverse_" + leg.toLowerCase(Locale.ROOT);
                into.add("rotation", vectors(track, vector -> {
                    var result = new ArrayList<>(vector);
                    result.set(0, variable + " = (" + str(vector.get(0)) + "); v.reverse_seen = 1; "
                        + "v.reverse_time = query.life_time; return " + variable + ";");
                    return result;
                }));
            }
        }
        var idle = current.get("idle") instanceof JsonObject own ? object(own, "bones") : new JsonObject();
        var bones = boneSet(out.computeIfAbsent("idle", key -> clip(new JsonObject())));
        for (var leg : LEGS) {
            var into = bone(bones, leg);
            var track = into.has("rotation") ? into.get("rotation") : object(idle, leg).get("rotation");
            if (track == null) {
                continue;
            }
            var variable = "v.reverse_" + leg.toLowerCase(Locale.ROOT);
            into.add("rotation", vectors(track, vector -> {
                var result = new ArrayList<>(vector);
                var x = str(vector.get(0));
                result.set(0, "t.f = math.clamp((query.life_time-v.reverse_time)/0.32,0,1); t.s = t.f*t.f*(3-2*t.f); "
                    + "return (v.reverse_seen && t.f < 1) ? (" + variable + "*(1-t.s)+(" + x + ")*t.s) : (" + x + ");");
                return result;
            }));
        }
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

    // ---- prone: lying, crawling, their transitions, the slide ------------------------------------------------------

    /** gun_ref's gun classes (its lying references: idle and aim per class, in the reference data). */
    private static final Set<String> GUN_CLASSES = Set.of("rifle", "pistol", "rpg");
    private static final List<String> GUN_JOINTS = List.of("LeftArm", "LeftForeArm", "LeftHand", "RightArm",
        "RightForeArm", "RightHand", "RightHandLocator");
    private static final List<String> LIMBS = List.of("LeftArm", "RightArm", "LeftForeArm", "RightForeArm");
    private static final List<String> LEG_PARTS = List.of("Leg", "LowerLeg", "Foot");
    private static final Pattern ENDPOINT = Pattern.compile("return \\(([-+.eE\\d]+)\\)\\+\\(\\(([-+.eE\\d]+)\\)-");

    /** A prone clip the rules make: climb, climbing, tac:climb*, bfm:dive, bfm:prone_enter / exit, bfm:slide(_crouch). */
    static boolean proneClip(String name) {
        return name.equals("climb") || name.equals("climbing") || name.startsWith("tac:climb")
            || name.equals("bfm:dive") || name.equals("bfm:prone_enter") || name.equals("bfm:prone_exit")
            || name.equals("bfm:slide") || name.equals("bfm:slide_crouch");
    }

    /**
     * The prone clips as the scripts' steps left them, in their order: pose_patch (DownBody, the girdle), low_crawl
     * (legs on a sine gait, trunk and head turned back toward the view, girdle and arms soft-limited; bfm:dive blended
     * into the lying pose by the Root's tilt), extra_fbx (the slide's arm accents), reach_brake (the crawl's leg stroke
     * and reaching arms), gun_ref (the gun clips' upper body as generated; the lying arms 0.32 of the reference's idle
     * less its aim, aiming fading them to the aim), coherent (bfm:prone_enter / exit retargeted whole from the
     * reference; its girdle clamp on the gun clips left out, see the class) and swim_hinge (those two's arms on the
     * reference's elbow hinge). None without the HumanMega reference data ({@link RuleRig}).
     */
    private static Map<String, JsonObject> prone(JsonObject current, Map<String, TaczRetarget.Bone> skeleton) {
        var out = new LinkedHashMap<String, JsonObject>();
        if (!RuleRig.available()) {
            return out;
        }
        var rig = RuleRig.joints(skeleton);
        for (var entry : current.entrySet()) {
            if (entry.getValue() instanceof JsonObject clip) {
                lyingPose(entry.getKey(), clip, out);
            }
        }
        for (var entry : current.entrySet()) {
            if (entry.getValue() instanceof JsonObject clip) {
                lowCrawl(entry.getKey(), clip, out);
            }
        }
        for (var name : new String[] {"bfm:slide", "bfm:slide_crouch"}) {
            if (current.get(name) instanceof JsonObject clip) {
                slide(clip, boneSet(out.computeIfAbsent(name, key -> clip(new JsonObject()))));
            }
        }
        crawl(current, out);
        gunArms(current, out);
        for (var pair : new String[][] {{"bfm:prone_enter", "Prone01-Begin"}, {"bfm:prone_exit", "Prone01-End"}}) {
            if (current.get(pair[0]) instanceof JsonObject source && source.has("animation_length")) {
                out.put(pair[0], transition(pair[1], source.get("animation_length"), rig));
            }
        }
        out.keySet().removeIf(name -> !proneClip(name));
        return out;
    }

    /**
     * pose_patch's lying and crawling pose, the parts the later steps keep: DownBody (crawling: a 2 degree sway), the
     * girdle and the upper arms' place at rest (its legs, UpBody and Head are low_crawl's on every clip here).
     */
    private static void lyingPose(String name, JsonObject clip, Map<String, JsonObject> out) {
        var bones = object(clip, "bones");
        if (!(name.equals("climb") || name.equals("climbing")
            || name.startsWith("tac:climb") && !name.contains("reload") && bones.has("LeftLeg"))) {
            return;
        }
        var moving = name.equals("climb") || name.startsWith("tac:climb:") || name.startsWith("tac:climb$");
        var length = clip.has("animation_length") ? number(py(clip.get("animation_length"))) : 0;
        var result = new JsonObject();
        bone(result, "DownBody").add("rotation", timeline(moving ? length != 0 ? length : 1 : 0,
            f -> List.of(-2L, 0L, moving ? (Object)round(2 * StrictMath.sin(2 * Math.PI * f), 4) : (Object)0L), 16));
        if (bones.has("Arm")) {
            bone(result, "Arm").add("rotation", json(List.of(-91L, 0L, 0L)));
            bone(result, "Arm").add("position", constant(0));
        }
        for (var side : new String[] {"LeftArm", "RightArm"}) {
            if (object(bones, side).has("position")) {
                bone(result, side).add("position", constant(0));
            }
        }
        out.put(name, clip(result));
    }

    /**
     * low_crawl on a lying or crawling clip (climb, climbing, tac:climb*): the legs on its gait (crawling: a sine stroke
     * over the clip, lying: fixed), the trunk and head on the prone aim, girdle, clavicles and arms soft-limited, their
     * positions 0 (climb and climbing drop the earlier arms and hands first). bfm:dive (a transition): trunk, head, arms
     * and legs blended from the clip into the lying pose as the Root tilts from 45 to 90 degrees (smoothstep).
     * bfm:prone_enter / exit went through it as well, but coherent rebuilds those whole.
     */
    private static void lowCrawl(String name, JsonObject clip, Map<String, JsonObject> out) {
        var dedicated = name.equals("climb") || name.equals("climbing") || name.startsWith("tac:climb");
        var transition = name.equals("bfm:dive");
        if (!dedicated && !transition) {
            return;
        }
        var earlier = out.get(name);
        var result = earlier != null && earlier.size() > 0 ? earlier.deepCopy() : new JsonObject();
        var bones = object(clip, "bones");
        var into = boneSet(result);
        var full = name.equals("climb") || name.equals("climbing") || dedicated && bones.has("LeftLeg");
        var moving = name.equals("climb") || name.startsWith("tac:climb:") || name.startsWith("tac:climb$");
        var length = clip.has("animation_length") ? number(py(clip.get("animation_length"))) : 0;
        if (name.equals("climb") || name.equals("climbing") || transition) {
            into.keySet().removeIf(bone -> ARM.contains(bone) || SHOULDER.matcher(bone).find());
        }
        if (full) {
            for (var side : new String[] {"Left", "Right"}) {
                for (var part : LEG_PARTS) {
                    bone(into, side + part).add("rotation", timeline(moving ? length != 0 ? length : 1 : 0,
                        t -> gait(part, side, t, moving), 16));
                }
                for (var part : LEG_PARTS) {
                    if (object(bones, side + part).has("position")) {
                        bone(into, side + part).add("position", constant(0));
                    }
                }
            }
        }
        var joints = new LinkedHashSet<>(shoulders(bones));
        joints.addAll(List.of("Head", "AllHead", "UpBody", "Arm", "LeftArm", "RightArm", "LeftForeArm", "RightForeArm"));
        var tilt = new LinkedHashMap<Double, List<Object>>();
        var neutral = new LinkedHashMap<String, List<Object>>();
        if (transition) {
            tilt = frames(object(bones, "Root").get("rotation"));
            if (tilt.isEmpty()) {
                return;
            }
            for (var side : new String[] {"Left", "Right"}) {
                for (var part : LEG_PARTS) {
                    neutral.put(side + part, gait(part, side, 0, false));
                }
            }
            joints.addAll(neutral.keySet());
        }
        for (var joint : joints) {
            var has = object(bones, joint).has("rotation");
            if (!has && !((full || transition) && AIM.containsKey(joint))) {
                continue;
            }
            var source = has ? object(bones, joint).get("rotation") : constant(0);
            JsonElement rotation;
            if (transition) {
                var original = frames(source);
                var times = new TreeSet<>(original.keySet());
                times.addAll(tilt.keySet());
                var keys = new JsonObject();
                for (var time : times) {
                    var u = Math.max(0, Math.min(1, (number(sample(tilt, time).get(0)) - 45) / 45));
                    u = u * u * (3 - 2 * u);
                    var value = sample(original, time);
                    var fixed = neutral.containsKey(joint) ? neutral.get(joint) : correction(joint, value);
                    var vector = new JsonArray();
                    for (var i = 0; i < Math.min(value.size(), fixed.size()); i++) {
                        vector.add(str(mix(value.get(i), fixed.get(i), u)));
                    }
                    keys.add(fixed(time, 6), vector);
                }
                rotation = keys;
            } else {
                rotation = vectors(source, value -> {
                    var text = new ArrayList<Object>();
                    for (var fixed : correction(joint, value)) {
                        text.add(str(fixed));
                    }
                    return text;
                });
            }
            bone(into, joint).add("rotation", rotation);
            if (dedicated && object(bones, joint).has("position") && !joint.equals("LeftForeArm")
                && !joint.equals("RightForeArm")) {
                bone(into, joint).add("position", vectors(object(bones, joint).get("position"),
                    value -> List.of(0L, 0L, 0L)));
            }
        }
        if (into.size() > 0) {
            out.put(name, result);
        }
    }

    /** low_crawl.gait: a leg part's turn, crawling at a phase of the stroke (one leg drawn up as the other stretches). */
    private static List<Object> gait(String part, String side, double phase, boolean moving) {
        var sign = side.equals("Left") ? 1 : -1;
        var u = moving ? (1 + sign * StrictMath.cos(2 * Math.PI * phase)) * .5 : .35;
        return switch (part) {
            case "Leg" -> List.of(-3 - 8 * u, -sign * (2 + 3 * u), -sign * (1 + u));
            case "LowerLeg" -> List.of(6 + 14 * u, 0L, 0L);
            default -> List.of(4 - 3 * u, 0L, 0L);
        };
    }

    /**
     * extra_fbx.transplant on a slide: per upper arm and forearm the reference's accent (RunSlide01: the joint's turn
     * from its first frame, soft-capped, in the body's axes) added to the clip's keys and a 24 per second grid, faded in
     * and out over the first and last 15 % (smoothstep).
     */
    private static void slide(JsonObject base, JsonObject into) {
        var bones = object(base, "bones");
        for (var joint : new String[] {"LeftArm", "LeftForeArm", "RightArm", "RightForeArm"}) {
            if (!(bones.get(joint) instanceof JsonObject channels) || !channels.has("rotation")) {
                continue;
            }
            var accent = RuleRig.curve("RunSlide01", joint);
            var keys = frames(channels.get("rotation"));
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
                var vector = new JsonArray();
                for (var c = 0; c < Math.min(old.size(), 3); c++) {
                    var turn = amp * (accent[low][c] + (accent[high][c] - accent[low][c]) * (at - low));
                    var value = toFloat(old.get(c));
                    vector.add(value != null ? repr(RuleRig.round(value + turn, 4))
                        : "(" + str(old.get(c)) + ")+(" + fixed(turn, 4) + ")");
                }
                channel.add(fixed(time, 6), vector);
            }
            bone(into, joint).add("rotation", channel);
        }
    }

    /**
     * reach_brake on the empty-hand crawl and lying: crawling legs on a deeper stroke, the arms reaching forward in
     * turn (crawling, with 0.14 of the reference crawl's arm accent, Prone01_Crawling01_Forward01) or held forward
     * (lying). It eased the gun clips' arms toward that reach as well, but gun_ref puts back their whole upper body.
     */
    private static void crawl(JsonObject current, Map<String, JsonObject> out) {
        for (var entry : out.entrySet()) {
            var name = entry.getKey();
            var empty = name.equals("climb") || name.equals("climbing");
            if (!empty && !name.startsWith("tac:climb:") && !name.startsWith("tac:climbing:")) {
                continue;
            }
            var moving = name.equals("climb") || name.startsWith("tac:climb:");
            var bones = boneSet(entry.getValue());
            var clip = object(current, name);
            var length = clip.has("animation_length") ? number(py(clip.get("animation_length"))) : 1;
            if (moving) {
                for (var side : new String[] {"Left", "Right"}) {
                    for (var part : LEG_PARTS) {
                        if (bones.get(side + part) instanceof JsonObject leg) {
                            leg.add("rotation", timeline(length, t -> stroke(part, side, t), 16));
                        }
                    }
                }
            }
            if (empty) {
                for (var limb : LIMBS) {
                    if (bones.get(limb) instanceof JsonObject arm) {
                        arm.add("rotation", timeline(moving ? length : 0, t -> reach(limb, t, moving), 16));
                    }
                }
            }
        }
    }

    /** reach_brake's crawl stroke of a leg part at a phase (4 decimals). */
    private static List<Object> stroke(String part, String side, double phase) {
        var sign = side.equals("Left") ? 1 : -1;
        var u = (1 + sign * StrictMath.cos(2 * Math.PI * phase)) / 2;
        return switch (part) {
            case "Leg" -> List.of(round(-5 - 24 * u, 4), round(-sign * (2 + 3 * u), 4), round(-sign * (1 + 2 * u), 4));
            case "LowerLeg" -> List.of(round(9 + 36 * u, 4), 0.0, 0.0);
            default -> List.of(round(4 + 5 * u, 4), 0.0, 0.0);
        };
    }

    /** reach_brake's reaching arm (upper arm or forearm) at a phase of the crawl, or held forward lying (4 decimals). */
    private static List<Object> reach(String limb, double phase, boolean moving) {
        var s = limb.startsWith("Left") ? 1 : -1;
        var u = moving ? (1 - s * StrictMath.cos(2 * Math.PI * phase)) / 2 : .65;
        var base = limb.endsWith("Arm") && !limb.contains("Fore") ? new double[] {-60 - 58 * u, 4 * s, -10 * s}
            : new double[] {-82 + 48 * u, 0, 2 * s};
        var result = new ArrayList<Object>();
        if (!moving) {
            for (var value : base) {
                result.add(round(value, 4));
            }
            return result;
        }
        var accent = RuleRig.curve("Prone01_Crawling01_Forward01", limb);
        var at = phase * (accent.length - 1);
        var low = (int)at;
        var high = Math.min(low + 1, accent.length - 1);
        var sin = StrictMath.sin(Math.PI * phase);
        for (var c = 0; c < 3; c++) {
            result.add(round(base[c] + (accent[low][c] + (at - low) * (accent[high][c] - accent[low][c])) * .14 * sin, 4));
        }
        return result;
    }

    /**
     * gun_ref on the gun clips (tac:climb:* and tac:climbing:*; not the $-named per-gun ones): the upper body back to the
     * generated clip's; for the three classes' lying and crawling clips each arm, hand and the gun locator keyed on the
     * clip's keys and a 25-key grid, lying with 0.32 of the reference's lying idle less aim added to the arm turns, as
     * {@code value + (aim - value) * v.ads_mix} where v.ads_mix follows aiming at 5 per second and aim is the lying
     * clip's own key at the same phase.
     */
    private static void gunArms(JsonObject current, Map<String, JsonObject> out) {
        for (var entry : out.entrySet()) {
            var name = entry.getKey();
            if (!(name.startsWith("tac:climb:") || name.startsWith("tac:climbing:"))
                || !(current.get(name) instanceof JsonObject source)) {
                continue;
            }
            var target = object(source, "bones");
            var bones = boneSet(entry.getValue());
            bones.keySet().removeIf(MotionRules::upperBody);
            for (var bone : target.entrySet()) {
                if (upperBody(bone.getKey())) {
                    bones.add(bone.getKey(), bone.getValue().deepCopy());
                }
            }
            var type = name.substring(name.lastIndexOf(':') + 1);
            if (!GUN_CLASSES.contains(type) || !name.equals("tac:climbing:" + type) && !name.equals("tac:climb:" + type)
                || !(current.get("tac:climbing:" + type) instanceof JsonObject still)) {
                continue;
            }
            // A clip without a length (the classic set's lying rifle) is a still pose: phase 0 throughout (the
            // scripts only met the HumanMega set, whose gun clips all have one).
            var moving = name.startsWith("tac:climb:");
            var duration = source.has("animation_length") ? number(py(source.get("animation_length"))) : 0;
            var stillLength = still.has("animation_length") ? number(py(still.get("animation_length"))) : 0;
            var stillBones = object(still, "bones");
            for (var joint : GUN_JOINTS) {
                if (!target.has(joint) || !stillBones.has(joint)) {
                    continue;
                }
                for (var property : new String[] {"rotation", "position"}) {
                    var own = object(target, joint).get(property);
                    var lying = object(stillBones, joint).get(property);
                    if (own == null || lying == null) {
                        continue;
                    }
                    var f = frames(own);
                    var g = frames(lying);
                    var times = new TreeSet<>(f.keySet());
                    for (var i = 0; i <= 24; i++) {
                        times.add(round(i * duration / 24, 6));
                    }
                    var track = new JsonObject();
                    for (var time : times) {
                        var u = duration == 0 ? 0 : Math.min(1, time / duration);
                        var value = sample(f, time);
                        var aim = sample(g, u * stillLength);
                        if (!moving && !joint.equals("RightHandLocator") && property.equals("rotation")) {
                            var offset = RuleRig.aimOffset(type, joint)[(int)Math.rint(u * 24)];
                            var shifted = new ArrayList<Object>();
                            for (var c = 0; c < Math.min(value.size(), 3); c++) {
                                var y = offset[c] * (c < 2 ? -.32 : .32);
                                var x = value.get(c);
                                shifted.add(numeral(str(x)) ? (Object)round(number(x) + y, 4)
                                    : "(" + str(x) + ")+(" + fixed(y, 4) + ")");
                            }
                            value = shifted;
                        }
                        var vector = new JsonArray();
                        for (var c = 0; c < Math.min(value.size(), aim.size()); c++) {
                            vector.add(json(List.of(adsMix(value.get(c), aim.get(c)))).get(0));
                        }
                        track.add(fixed(time, 6), vector);
                    }
                    object(bones, joint).add(property, track);
                }
            }
        }
    }

    /** gun_ref's upper body: every bone but the legs, feet and DownBody. */
    private static boolean upperBody(String bone) {
        return !bone.contains("Leg") && !bone.contains("Foot") && !bone.equals("DownBody");
    }

    /** gun_ref's test for a number: digits with at most one point and leading minus signs. */
    private static boolean numeral(String text) {
        var digits = text.replaceFirst("\\.", "").replaceFirst("^-+", "");
        return !digits.isEmpty() && digits.chars().allMatch(Character::isDigit);
    }

    /** gun_ref.smooth: the value, eased to the aim value while aiming (v.ads_mix, 5 per second). */
    private static Object adsMix(Object value, Object aim) {
        if (equal(value, aim)) {
            return value;
        }
        return "t.ads = ctrl.tac_is_aim ? 1 : 0; t.now = query.life_time; t.dt = math.clamp(t.now-v.ads_last,0,0.2); "
            + "v.ads_mix = v.ads_mix + math.clamp(t.ads-v.ads_mix,-t.dt*5,t.dt*5); v.ads_last=t.now; return ("
            + str(value) + ")+((" + str(aim) + ")-(" + str(value) + "))*v.ads_mix;";
    }

    /**
     * coherent.shoulder on a gun clip: the girdle (Arm, the clip's own or the class's lying one) clamped to pitch +-24
     * and +-10 otherwise, each upper arm's turn recomputed through the helper bones so it keeps its place, standing
     * and aiming (the clip's ADS mix kept), the girdle's slide dropped. Unchanged when an arm or the girdle is not
     * there, or a key is no number and no ADS mix (the script stopped there). The rules no longer apply it; the shipped
     * overlays carry the gun clips with it (all models but pelica), so {@link MotionRulesGunGrip} rebuilds that form to
     * know their copies.
     */
    static void girdle(JsonObject clip, JsonObject source, @Nullable JsonObject base,
        Map<String, RuleRig.Joint> rig) {
        var bones = boneSet(clip);
        var own = object(source, "bones");
        var old = own.get("Arm") instanceof JsonObject arm ? arm
            : base != null && object(base, "bones").get("Arm") instanceof JsonObject arm ? arm : new JsonObject();
        if (!old.has("rotation") || !rig.containsKey("Arm")) {
            return;
        }
        var shoulder = old.get("rotation");
        var turned = new LinkedHashMap<String, JsonObject>();
        JsonObject clamped = null;
        for (var side : new String[] {"Left", "Right"}) {
            var upper = side + "Arm";
            if (!(bones.get(upper) instanceof JsonObject channels) || !channels.has("rotation")
                || !rig.containsKey(upper)) {
                return;
            }
            var tracks = channels.get("rotation");
            var chain = new ArrayList<String>();
            var parent = rig.get(upper).parent();
            while (rig.containsKey(parent) && !parent.equals("Arm")) {
                chain.add(0, parent);
                parent = rig.get(parent).parent();
            }
            if (!parent.equals("Arm")) {
                return;
            }
            var keys = frames(tracks);
            var all = new TreeSet<>(keys.keySet());
            all.addAll(frames(shoulder).keySet());
            all.add(0.0);
            var length = source.has("animation_length") ? number(py(source.get("animation_length"))) : 0;
            if (length == 0 && keys.isEmpty()) {
                return;
            }
            var end = length != 0 ? length : Collections.max(keys.keySet());
            var times = all.stream().filter(time -> time <= end + .0001).mapToDouble(Double::doubleValue).toArray();
            var arm = interpolate(shoulder, times, 0);
            var stand = interpolate(tracks, times, 0);
            var aim = interpolate(tracks, times, 1);
            var links = new ArrayList<RuleRig.Joint>();
            var turns = new ArrayList<double[][]>();
            for (var link : chain) {
                var channel = bones.has(link) ? object(bones, link) : object(own, link);
                var turn = interpolate(channel.has("rotation") ? channel.get("rotation") : constant(0), times, 0);
                if (turn == null) {
                    return;
                }
                links.add(rig.get(link));
                turns.add(turn);
            }
            if (arm == null || stand == null || aim == null) {
                return;
            }
            var result = RuleRig.girdle(arm, links, turns, rig.get("Arm"), rig.get(upper), stand, aim);
            var track = new JsonObject();
            clamped = new JsonObject();
            for (var i = 0; i < times.length; i++) {
                var vector = new JsonArray();
                var reduced = new JsonArray();
                for (var c = 0; c < 3; c++) {
                    vector.add(json(List.of(adsMix(RuleRig.round(result[0][i][c], 3), RuleRig.round(result[1][i][c],
                        3)))).get(0));
                    reduced.add(RuleRig.round(result[2][i][c], 4));
                }
                track.add(fixed(times[i], 6), vector);
                clamped.add(fixed(times[i], 6), reduced);
            }
            turned.put(upper, track);
        }
        turned.forEach((upper, track) -> object(bones, upper).add("rotation", track));
        bone(bones, "Arm").add("rotation", clamped);
        bone(bones, "Arm").add("position", constant(0));
    }

    /** coherent.interpolate: per axis NumPy's interp at the times (ads: an ADS mix's aim end), null if not numbers. */
    @Nullable
    private static double[][] interpolate(JsonElement track, double[] times, int ads) {
        var keys = frames(track);
        if (keys.isEmpty()) {
            return null;
        }
        var at = new ArrayList<>(keys.keySet());
        Collections.sort(at);
        var xp = new double[at.size()];
        var columns = new double[3][at.size()];
        for (var k = 0; k < at.size(); k++) {
            xp[k] = at.get(k);
            var vector = keys.get(at.get(k));
            if (vector.size() < 3) {
                return null;
            }
            for (var c = 0; c < 3; c++) {
                var value = toFloat(vector.get(c));
                if (value == null) {
                    var mixed = ENDPOINT.matcher(vector.get(c).toString());
                    value = mixed.find() ? toFloat(mixed.group(1 + ads)) : null;
                }
                if (value == null) {
                    return null;
                }
                columns[c][k] = value;
            }
        }
        var result = new double[times.length][3];
        for (var i = 0; i < times.length; i++) {
            for (var c = 0; c < 3; c++) {
                result[i][c] = RuleRig.interp(times[i], xp, columns[c]);
            }
        }
        return result;
    }

    /**
     * coherent's prone transition: the reference clip (Prone01-Begin / Prone01-End) retargeted whole onto the skeleton
     * (stage_motion.retarget) and stretched to the clip's length, keys thinned within 0.55 degrees / 0.04, the girdle
     * at rest; then swim_hinge's arms on the reference's elbow hinge. A whole clip ("replace").
     */
    private static JsonObject transition(String reference, JsonElement length, Map<String, RuleRig.Joint> rig) {
        var duration = number(py(length));
        var retargeted = RuleRig.retarget(reference, rig);
        var bones = new JsonObject();
        var tracks = new HashMap<String, RuleRig.Track>();
        for (var bone : retargeted.bones().entrySet()) {
            var channels = new JsonObject();
            for (var channel : bone.getValue().entrySet()) {
                var keys = RuleRig.thin(channel.getValue(), channel.getKey().equals("rotation") ? .55 : .04);
                var track = new JsonObject();
                var times = new double[keys.times().size()];
                for (var i = 0; i < times.length; i++) {
                    var time = fixed(Double.parseDouble(keys.times().get(i)) * duration / retargeted.length(), 6);
                    times[i] = Double.parseDouble(time);
                    track.add(time, vector(keys.values().get(i), keys.ints()));
                }
                channels.add(channel.getKey(), track);
                if (channel.getKey().equals("rotation")) {
                    tracks.put(bone.getKey(), new RuleRig.Track(times, keys.values().toArray(double[][]::new), false));
                }
            }
            bones.add(bone.getKey(), channels);
        }
        bone(bones, "Arm").add("rotation", constant(0));
        bone(bones, "Arm").add("position", constant(0));
        tracks.put("Arm", new RuleRig.Track(new double[] {0}, new double[][] {{0, 0, 0}}, true));
        for (var hinged : RuleRig.hinge(reference, duration, tracks, rig).entrySet()) {
            var keys = hinged.getValue();
            var track = new JsonObject();
            for (var i = 0; i < keys.times().size(); i++) {
                track.add(keys.times().get(i), vector(keys.values().get(i), false));
            }
            bone(bones, hinged.getKey()).add("rotation", track);
        }
        var clip = new JsonObject();
        clip.add("animation_length", length.deepCopy());
        clip.addProperty(MODE, AnimationOverlay.REPLACE);
        clip.add("bones", bones);
        return clip;
    }

    /** A retargeted key as JSON (ints: a position whose x and z are the integer 0). */
    private static JsonArray vector(double[] values, boolean ints) {
        var array = new JsonArray();
        for (var c = 0; c < 3; c++) {
            if (ints && c != 1) {
                array.add(0L);
            } else {
                array.add(values[c]);
            }
        }
        return array;
    }

    /** pose_patch.timeline: n + 1 keys of fn over the length ("%.6f" times), or fn(0) alone when the length is 0. */
    private static JsonElement timeline(double length, DoubleFunction<List<Object>> fn, int n) {
        if (length == 0) {
            return json(fn.apply(0));
        }
        var keys = new JsonObject();
        for (var i = 0; i <= n; i++) {
            keys.add(fixed(i * length / n, 6), json(fn.apply((double)i / n)));
        }
        return keys;
    }

    // ---- keyframes -------------------------------------------------------------------------------------------------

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
            return round(x + (y - x) * t, 5);
        }
        return "((" + str(a) + ")+((" + str(b) + ")-(" + str(a) + "))*" + fixed(t, 6) + ")";
    }

    // ---- Python values ---------------------------------------------------------------------------------------------
    // The scripts read the generated JSON with Python's json (integer literals to int, other numbers to float) and
    // wrote numbers into Molang with str(), round() and format(): these do the same on String / Long / Double.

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

    /** Python's repr of a float: the shortest digits that read back, exponent form below 1e-4 and from 1e16. */
    static String repr(double value) {
        if (Double.isNaN(value)) {
            return "nan";
        }
        if (Double.isInfinite(value)) {
            return value > 0 ? "inf" : "-inf";
        }
        if (value == 0) {
            return 1 / value < 0 ? "-0.0" : "0.0";
        }
        var shortest = new BigDecimal(Double.toString(Math.abs(value))).stripTrailingZeros();
        var digits = shortest.unscaledValue().toString();
        var exponent = digits.length() - 1 - shortest.scale();
        var sign = value < 0 ? "-" : "";
        if (exponent < -4 || exponent >= 16) {
            var mantissa = digits.length() == 1 ? digits : digits.charAt(0) + "." + digits.substring(1);
            var power = Math.abs(exponent);
            return sign + mantissa + "e" + (exponent < 0 ? "-" : "+") + (power < 10 ? "0" : "") + power;
        }
        if (exponent >= digits.length() - 1) {
            return sign + digits + "0".repeat(exponent - digits.length() + 1) + ".0";
        }
        if (exponent >= 0) {
            return sign + digits.substring(0, exponent + 1) + "." + digits.substring(exponent + 1);
        }
        return sign + "0." + "0".repeat(-exponent - 1) + digits;
    }

    /** Python's round(value, places): half to even on the exact binary value, the sign of a zero kept. */
    static double round(double value, int places) {
        if (!Double.isFinite(value)) {
            return value;
        }
        var rounded = new BigDecimal(value).setScale(places, RoundingMode.HALF_EVEN).doubleValue();
        return rounded == 0 ? Math.copySign(0.0, value) : rounded;
    }

    /** Python's format(value, '.Nf'). */
    static String fixed(double value, int places) {
        var text = new BigDecimal(value).setScale(places, RoundingMode.HALF_EVEN).abs().toPlainString();
        return value < 0 || value == 0 && 1 / value < 0 ? "-" + text : text;
    }
}
