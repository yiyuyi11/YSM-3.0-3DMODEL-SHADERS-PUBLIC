package com.elfmcys.ysm.format.parser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * How the relaxed gun follows the view.
 * <ul>
 * <li>Pitch: the rule clips' standing holds ({@code tac:hold:<class>}) and the melee strikes that start from them
 * ({@code tac:melee:<class>}) turn the Arm group (both clavicles, the arms and the gun) by the view pitch
 * ({@code ysm.head_pitch}) at about the view's own rate, so looking up 75 degrees stood the gun on end and 85 tipped
 * it back over the head. Here the Arm group's channel reads the view pitch through a soft stop: as given up to
 * {@value #FOLLOW} degrees either way, then easing (the rate falling evenly to none) to its full
 * {@code (FOLLOW + STOP) / 2} at {@value #STOP} and beyond. The chest, neck and head keep following the whole view
 * pitch, so the gun points no more than about 55 degrees up or down while the head still turns. Aims and throws keep
 * the whole view pitch.</li>
 * <li>Yaw: the rifle hold and aim (the class every gun but pistols and launchers plays) turn the chest
 * ({@code UpperBody}, from the generated clip) with the head's turn against the body only one way,
 * {@code ((ysm.head_yaw>0)?(-ysm.head_yaw+a):(a))}: with the head turned right of the body (standing, up to 50 degrees
 * before the body follows) the gun kept pointing along the body, left of the view. The rule clip gets the chest's
 * channel with that turn both ways, {@code (-ysm.head_yaw+a)}, as the pistol and launcher clips already follow.</li>
 * <li>Head: standing with a gun but not aiming, the reference holds' chest lean and head keys left the face
 * {@value #HEAD_LIFT} degrees below a level view (YSM's FK, every class, VRM and PMX alike); the standing hold's
 * Head keys lift it by that much (the prone branch stays). Aims keep it as a cheek weld.</li>
 * </ul>
 */
final class MotionRulesGunPitch {
    /** View pitch (degrees, either way) the Arm group follows as the clip gives it. */
    private static final int FOLLOW = 25;
    /** View pitch where the Arm group's turn stops growing. */
    private static final int STOP = 65;
    private static final String ARM = "Arm";
    private static final String CHEST = "UpperBody";
    private static final String HEAD = "Head";
    /** How far the standing holds' head looked below a level view (degrees). */
    private static final double HEAD_LIFT = 4.9;
    private static final Pattern PITCH = Pattern.compile("\\bysm\\.head_pitch\\b");
    /** The chest's one-way turn with the head (both offsets the same number). */
    private static final Pattern ONE_WAY =
        Pattern.compile("\\(\\(ysm\\.head_yaw>0\\)\\?\\(-ysm\\.head_yaw\\+([-0-9.]+)\\):\\(\\1\\)\\)");
    /** The view pitch through the soft stop (odd, continuous with its slope). */
    static final String LIMITED;

    static {
        var magnitude = "(math.clamp(math.abs(ysm.head_pitch)," + FOLLOW + "," + STOP + ")-" + FOLLOW + ")";
        LIMITED = "(math.clamp(ysm.head_pitch,-" + FOLLOW + "," + FOLLOW + ")+(ysm.head_pitch<0?-1:1)*" + magnitude
            + "*(1-" + magnitude + "/" + 2 * (STOP - FOLLOW) + "))";
    }

    private MotionRulesGunPitch() {}

    /**
     * Limits the rule clips in place (see the class); generated: the import's generated set (the chest's channel).
     * Returns, per clip it changed, the canonical hash of the clip before: the form the shipped overlays carry, which
     * then gives way to the changed clip.
     */
    static Map<String, Set<String>> limit(JsonObject rules, JsonObject generated) {
        var before = new LinkedHashMap<String, Set<String>>();
        for (var entry : rules.entrySet()) {
            var name = entry.getKey();
            if (!(entry.getValue() instanceof JsonObject clip) || !(clip.get("bones") instanceof JsonObject bones)) {
                continue;
            }
            var hash = ImportMotionDefaults.canonicalHash(clip);
            var changed = false;
            if ((name.startsWith("tac:hold:") || name.startsWith("tac:melee:"))
                && bones.get(ARM) instanceof JsonObject arm && arm.has("rotation")) {
                var limited = rewrite(arm.get("rotation"), PITCH, Matcher.quoteReplacement(LIMITED));
                if (!limited.equals(arm.get("rotation"))) {
                    arm.add("rotation", limited);
                    changed = true;
                }
            }
            if ((name.startsWith("tac:hold:") || name.startsWith("tac:aim:")) && !bones.has(CHEST)
                && generated.get(name) instanceof JsonObject source && source.get("bones") instanceof JsonObject from
                && from.get(CHEST) instanceof JsonObject chest) {
                var turned = rewrite(chest, ONE_WAY, "(-ysm.head_yaw+$1)");
                if (!turned.equals(chest)) {
                    bones.add(CHEST, turned);
                    changed = true;
                }
            }
            if (name.startsWith("tac:hold:") && bones.get(HEAD) instanceof JsonObject head && head.has("rotation")) {
                head.add("rotation", lifted(head.get("rotation")));
                changed = true;
            }
            if (changed) {
                before.put(name, Set.of(hash));
            }
        }
        return before;
    }

    /** A Head rotation channel (keys or one value) with each X lifted by HEAD_LIFT outside the prone branch. */
    private static JsonElement lifted(JsonElement value) {
        if (value instanceof JsonArray array && array.size() == 3) {
            var result = array.deepCopy();
            result.set(0, new JsonPrimitive("(" + array.get(0).getAsString()
                + ")-((ctrl.climb || ctrl.climbing) ? 0 : " + HEAD_LIFT + ")"));
            return result;
        }
        if (value instanceof JsonObject object) {
            var result = new JsonObject();
            object.entrySet().forEach(e -> result.add(e.getKey(),
                e.getKey().equals("lerp_mode") ? e.getValue() : lifted(e.getValue())));
            return result;
        }
        return value;
    }

    /** A channel (keys, values or Molang) with pattern replaced in every expression. */
    private static JsonElement rewrite(JsonElement value, Pattern pattern, String replacement) {
        if (value instanceof JsonObject object) {
            var result = new JsonObject();
            object.entrySet().forEach(e -> result.add(e.getKey(), rewrite(e.getValue(), pattern, replacement)));
            return result;
        }
        if (value instanceof JsonArray array) {
            var result = new JsonArray();
            array.forEach(e -> result.add(rewrite(e, pattern, replacement)));
            return result;
        }
        if (value instanceof JsonPrimitive primitive && primitive.isString()) {
            return new JsonPrimitive(pattern.matcher(primitive.getAsString()).replaceAll(replacement));
        }
        return value;
    }
}
