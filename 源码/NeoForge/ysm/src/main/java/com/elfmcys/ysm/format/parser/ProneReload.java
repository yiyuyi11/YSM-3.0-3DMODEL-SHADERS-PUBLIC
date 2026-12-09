package com.elfmcys.ysm.format.parser;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reloading while prone: tac:climbing:reload:&lt;class&gt; for rifles and pistols, and tac:climbing:reload$&lt;gun&gt;
 * wherever the standing reload has a per-gun clip, with the same feed and cooldown times. YSM played the standing
 * reload over the prone pose, whose chest, head and arms point the gun into the ground.
 *
 * <p>The clip starts and ends on the class's prone hold (tac:climbing:&lt;class&gt;, the fitted pose) and keys only the
 * arms and hands, so the hold channel keeps the lying body, the look-follow and the gun's place in the hand. The gun
 * rolls onto its right side and comes back toward the stock while the right hand keeps its grip (two-bone IK of the
 * right arm to the wrist the gun carries); the left palm leaves its hold place for the magazine (rifle) or drops below
 * the grip (pistol), fetches a new magazine from the left chest just above the ground (the forearms' level), brings it
 * up from below and seats it at TACZ's feed time, racks a pistol's slide, and returns as the gun rolls back. Palm
 * targets on the gun are gun-pixel points that move with it, the chest point stays where the lying body has it;
 * between targets the palm eases (smoothstep), and the left hand keeps its hold turn relative to the gun near it and
 * relative to the body at the chest. The first and last keys are the hold's own: the solved turns are corrected
 * toward them near both ends, so the fire channel takes over and hands back without a jump.
 */
final class ProneReload {
    static final String PREFIX = "tac:climbing:reload";
    /** Seconds between keys. */
    private static final float STEP = 0.05f;
    private static final String[] ARM_BONES = {"RightArm", "RightForeArm", "RightHand", "LeftArm", "LeftForeArm",
        "LeftHand"};

    /** Where the left palm goes: a point on the gun (gun pixels; x is set to the gun's left side) or the chest. */
    private enum Place {
        HOLD, GUN, CHEST
    }

    /**
     * One waypoint: when (seconds, from feed and cooldown), where the palm is, the gun point (gun pixels before the
     * item scale, in the RightHandLocator frame TACZ's model sits in: -y toward the muzzle, +z down toward the
     * magazine; x in units of the gun's left side), and how far the gun has rolled and come back (0 hold, 1 full).
     */
    private record Waypoint(float time, Place place, @Nullable Vector3f point, float gun) {
    }

    /** A class's motion: the gun's full roll (degrees) and its move back and up (gun pixels), and the palm's path. */
    private record Motion(float roll, float back, float lift, List<Waypoint> path) {
    }

    private ProneReload() {}

    private static Motion motion(String cls, float feed, float cooldown) {
        var after = cooldown - feed;
        var path = new ArrayList<Waypoint>();
        if (cls.equals("pistol")) {
            path.add(new Waypoint(0f, Place.HOLD, null, 0f));
            path.add(new Waypoint(0.08f * feed, Place.HOLD, null, 0f));
            // The magazine drops free; the hand follows it down below the grip on its way to the chest.
            path.add(new Waypoint(0.25f * feed, Place.GUN, new Vector3f(1f, 0.6f, 3.2f), 1f));
            path.add(new Waypoint(0.50f * feed, Place.CHEST, null, 1f));
            path.add(new Waypoint(0.62f * feed, Place.CHEST, null, 1f));
            path.add(new Waypoint(0.85f * feed, Place.GUN, new Vector3f(1f, 0.6f, 4.4f), 1f));
            path.add(new Waypoint(feed, Place.GUN, new Vector3f(1f, 0.6f, 1.6f), 1f));
            // Over the slide's rear, pulled back, let go.
            path.add(new Waypoint(feed + 0.25f * after, Place.GUN, new Vector3f(0.6f, 1.0f, -3.8f), 1f));
            path.add(new Waypoint(feed + 0.42f * after, Place.GUN, new Vector3f(0.6f, 2.8f, -3.8f), 1f));
            path.add(new Waypoint(feed + 0.55f * after, Place.GUN, new Vector3f(0.8f, 1.6f, -3.4f), 0.8f));
            path.add(new Waypoint(feed + 0.85f * after, Place.HOLD, null, 0f));
            path.add(new Waypoint(cooldown, Place.HOLD, null, 0f));
            return new Motion(25f, 2.5f, 0.5f, path);
        }
        path.add(new Waypoint(0f, Place.HOLD, null, 0f));
        path.add(new Waypoint(0.10f * feed, Place.HOLD, null, 0f));
        // Hand on the magazine (the left side of the well), drawn out downward.
        path.add(new Waypoint(0.30f * feed, Place.GUN, new Vector3f(1f, -4.5f, 1.2f), 1f));
        path.add(new Waypoint(0.42f * feed, Place.GUN, new Vector3f(1f, -4.4f, 5.5f), 1f));
        path.add(new Waypoint(0.60f * feed, Place.CHEST, null, 1f));
        path.add(new Waypoint(0.72f * feed, Place.CHEST, null, 1f));
        // The new magazine comes up from below and seats at the feed time.
        path.add(new Waypoint(0.90f * feed, Place.GUN, new Vector3f(1f, -4.5f, 4.8f), 1f));
        path.add(new Waypoint(feed, Place.GUN, new Vector3f(1f, -4.5f, 1.3f), 1f));
        path.add(new Waypoint(feed + 0.20f * after, Place.GUN, new Vector3f(1f, -4.5f, 0.8f), 1f));
        path.add(new Waypoint(feed + 0.50f * after, Place.HOLD, null, 0.4f));
        path.add(new Waypoint(feed + 0.80f * after, Place.HOLD, null, 0f));
        path.add(new Waypoint(cooldown, Place.HOLD, null, 0f));
        return new Motion(35f, 1.5f, 0.8f, path);
    }

    /**
     * Adds the prone reloads of every class whose prone hold the set has (clips the model ships itself stay); the
     * clips written join the outcome's (new ones, so a static set takes them only where it has none of that name).
     */
    static void addTo(JsonObject animations, Set<String> authored, Map<String, TaczRetarget.Bone> skeleton,
        float itemScale, TacReference.Outcome outcome) throws IOException {
        var target = new EndfieldLocomotion.Target(skeleton);
        for (var name : new String[] {"rifle", "pistol"}) {
            var times = TacReference.reloadTimes(name);
            var holdClip = animations.getAsJsonObject("tac:climbing:" + name);
            if (times == null || holdClip == null || !holdClip.has("bones")) {
                continue;
            }
            var hold = Hold.of(target, holdClip.getAsJsonObject("bones"), itemScale);
            if (hold == null) {
                continue;
            }
            var clips = new LinkedHashMap<String, float[]>();
            clips.put(PREFIX + ":" + name, new float[] {times.feed(), times.cooldown()});
            times.guns().forEach((gun, t) -> clips.put(PREFIX + "$" + gun, t));
            for (var clip : clips.entrySet()) {
                if (authored.contains(clip.getKey())) {
                    continue;
                }
                var json = hold.reload(motion(name, clip.getValue()[0], clip.getValue()[1]), clip.getValue()[1]);
                var previous = animations.get(clip.getKey());
                outcome.replaced().add(clip.getKey(), previous == null ? JsonNull.INSTANCE : previous.deepCopy());
                animations.add(clip.getKey(), json);
            }
        }
    }

    /** The prone hold, posed: local turns and position offsets of the bones it keys, and what follows from them. */
    private static final class Hold {
        private final EndfieldLocomotion.Target target;
        private final JsonObject bones;
        private final float itemScale;
        private final PosedSkeleton pose;
        /** The hold's own local turns of the arm bones (rest where it keys none). */
        private final Map<String, Matrix3f> raw = new HashMap<>();
        private Matrix4f gun;
        private Vector3f rightShoulder;
        private Vector3f leftShoulder;
        private Vector3f rightWrist;
        private Matrix3f rightHand;
        private Matrix3f leftHand;
        private Vector3f leftPalm;
        private Vector3f rightPole;
        private Vector3f leftPole;
        private Vector3f chest;
        /** The gun's left side along its x axis (+1 or -1), and the roll's sense that turns its top to the right. */
        private float left;
        private float rollSign;

        private Hold(EndfieldLocomotion.Target target, JsonObject bones, float itemScale) {
            this.target = target;
            this.bones = bones;
            this.itemScale = itemScale;
            this.pose = PosedSkeleton.of(target, bones, 0f);
        }

        @Nullable
        static Hold of(EndfieldLocomotion.Target target, JsonObject bones, float itemScale) {
            for (var bone : new String[] {"RightArm", "RightForeArm", "RightHand", "RightHandLocator", "LeftArm",
                "LeftForeArm", "LeftHand", "LeftHandLocator", "UpBody", "DownBody"}) {
                if (!target.bones.containsKey(bone)) {
                    return null;
                }
            }
            if (!bones.has("RightHandLocator")) {
                return null;
            }
            var hold = new Hold(target, bones, itemScale);
            for (var bone : ARM_BONES) {
                hold.raw.put(bone, new Matrix3f(hold.pose.turns.getOrDefault(bone, target.rest(bone))));
            }
            hold.measure();
            return hold;
        }

        private void measure() {
            gun = new Matrix4f(pose.transform("RightHandLocator")).translate(target.pivot("RightHandLocator"));
            rightShoulder = pose.joint("RightArm");
            leftShoulder = pose.joint("LeftArm");
            rightWrist = pose.joint("RightHand");
            rightHand = pose.rotation("RightHand");
            leftHand = pose.rotation("LeftHand");
            leftPalm = pose.joint("LeftHandLocator");
            rightPole = pole(rightShoulder, pose.joint("RightForeArm"), rightWrist);
            leftPole = pole(leftShoulder, pose.joint("LeftForeArm"), pose.joint("LeftHand"));
            chest = chestPoint();
            var toLeft = new Matrix4f(gun).invert().transformPosition(new Vector3f(leftShoulder));
            left = toLeft.x >= 0 ? 1f : -1f;
            var right = new Vector3f(rightShoulder).sub(leftShoulder);
            var up = new Vector3f(0, 0, -1);
            rollSign = new Matrix3f(gunRotation()).mul(new Matrix3f().rotationY((float)Math.toRadians(30f)))
                .transform(new Vector3f(up)).dot(right) >= 0 ? 1f : -1f;
        }

        /** Where the left hand takes a magazine: by the left ribs, out from the side, above the forearms' level. */
        private Vector3f chestPoint() {
            var upBody = pose.joint("UpBody");
            var hips = pose.joint("DownBody");
            var length = length("Left");
            var down = new Vector3f(hips).sub(upBody).normalize();
            var out = new Vector3f(leftShoulder).sub(rightShoulder).normalize();
            var point = new Vector3f(leftShoulder).fma(0.30f * length, down).fma(0.08f * length, out);
            var ground = Math.min(pose.joint("LeftForeArm").y, pose.joint("RightForeArm").y);
            point.y = ground + 0.15f * length;
            return point;
        }

        private Matrix3f gunRotation() {
            return gun.get3x3(new Matrix3f());
        }

        /** The gun's frame at share s of its full roll and move back and up. */
        private Matrix4f gunAt(Motion motion, float s) {
            return new Matrix4f(gun).translate(0, motion.back * s * itemScale, -motion.lift * s * itemScale)
                .rotateY((float)Math.toRadians(rollSign * motion.roll * s));
        }

        JsonObject reload(Motion motion, float seconds) {
            var keys = new EndfieldLocomotion.Keys(target);
            var count = Math.round(seconds / STEP);
            // The solved turns at the hold itself, to correct toward the hold's own near the ends.
            var solvedHold = solve(motion, 0f, Place.HOLD, null, Place.HOLD, null, 0f, 0f);
            var corrections = new HashMap<String, Quaternionf>();
            for (var bone : ARM_BONES) {
                corrections.put(bone, new Quaternionf().setFromNormalized(
                    new Matrix3f(solvedHold.get(bone)).transpose().mul(raw.get(bone))).normalize());
            }
            var path = motion.path;
            var easeOutStart = path.get(1).time();
            var easeOutEnd = path.get(2).time();
            var easeInStart = path.get(path.size() - 3).time();
            var easeInEnd = path.get(path.size() - 2).time();
            for (var k = 0; k <= count; k++) {
                var time = k == count ? seconds : Math.min(k * STEP, seconds);
                if (k == 0 || k == count) {
                    // The hold's own keys, as written: the fire channel takes over and hands back on them exactly.
                    for (var bone : ARM_BONES) {
                        if (k == count) {
                            keys.spliceTo(bone, time, written(bone));
                        }
                        keys.raw(bone, "rotation", time, written(bone));
                    }
                    continue;
                }
                var i = 0;
                while (i + 2 < path.size() && path.get(i + 1).time() <= time) {
                    i++;
                }
                var a = path.get(i);
                var b = path.get(i + 1);
                var span = b.time() - a.time();
                var e = smooth(span <= 1e-6f ? 1f : (time - a.time()) / span);
                var s = a.gun() + (b.gun() - a.gun()) * e;
                var locals = solve(motion, s, a.place(), a.point(), b.place(), b.point(), e, time);
                // 1 at the hold (before the first move, after the last), easing to 0 over the first and last steps.
                var w = time <= easeOutStart || time >= easeInEnd ? 1f
                    : time < easeOutEnd ? 1f - smooth((time - easeOutStart) / (easeOutEnd - easeOutStart))
                    : time > easeInStart ? smooth((time - easeInStart) / (easeInEnd - easeInStart)) : 0f;
                for (var bone : ARM_BONES) {
                    var local = locals.get(bone);
                    if (w > 0f) {
                        local = new Matrix3f(local).mul(new Matrix3f().set(new Quaternionf().slerp(corrections.get(bone),
                            w)));
                    }
                    keys.rotation(bone, time, local);
                }
            }
            var clip = keys.clip(seconds, false);
            var out = clip.getAsJsonObject("bones");
            for (var bone : new String[] {"RightArm", "RightForeArm", "LeftArm", "LeftForeArm"}) {
                var channels = bones.getAsJsonObject(bone);
                var position = channels == null ? null : PosedSkeleton.sample(channels.get("position"), 0f);
                if (position != null && out.has(bone)) {
                    var constant = new JsonArray();
                    for (var value : position) {
                        constant.add(value);
                    }
                    out.getAsJsonObject(bone).add("position", constant);
                }
            }
            return clip;
        }

        /** The hold's key of an arm bone as written (degrees), zero where it keys none (the rest). */
        private float[] written(String bone) {
            var channels = bones.getAsJsonObject(bone);
            var value = channels == null ? null : PosedSkeleton.sample(channels.get("rotation"), 0f);
            return value == null ? new float[3] : value;
        }

        /** Arm and hand local turns with the gun at share s and the palm e of the way from place a to place b. */
        private Map<String, Matrix3f> solve(Motion motion, float s, Place a, @Nullable Vector3f pointA, Place b,
            @Nullable Vector3f pointB, float e, float time) {
            var frame = gunAt(motion, s);
            var gunTurn = frame.get3x3(new Matrix3f()).mul(new Matrix3f(gunRotation()).transpose());
            var result = new HashMap<String, Matrix3f>();
            var scratch = new EndfieldLocomotion.Keys(target);
            // Right: the wrist the gun carries, the hand turned with the gun.
            var wrist = frame.transformPosition(new Matrix4f(gun).invert().transformPosition(new Vector3f(rightWrist)));
            var hand = new Matrix3f(gunTurn).mul(rightHand);
            arm("Right", rightShoulder, wrist, hand, rightPole, scratch, result);
            // Left: the palm between its two places, the hand turned with the gun near it and with the body at the chest.
            var palmA = place(frame, a, pointA);
            var palmB = place(frame, b, pointB);
            var palm = new Vector3f(palmA).lerp(palmB, e);
            var onGun = (a == Place.CHEST ? 0f : 1f) * (1 - e) + (b == Place.CHEST ? 0f : 1f) * e;
            var gunHand = new Quaternionf().setFromNormalized(new Matrix3f(gunTurn).mul(leftHand));
            var bodyHand = new Quaternionf().setFromNormalized(leftHand);
            var leftTurn = new Matrix3f().set(new Quaternionf(bodyHand).slerp(gunHand, onGun).normalize());
            var leftWrist = new Vector3f(palm).sub(palmOffset("Left").mul(leftTurn));
            var pole = new Vector3f(leftPole).lerp(new Vector3f(leftShoulder).sub(rightShoulder).normalize()
                .add(0, 1, 0).normalize(), 1 - onGun).normalize();
            arm("Left", leftShoulder, leftWrist, leftTurn, pole, scratch, result);
            return result;
        }

        private Vector3f place(Matrix4f frame, Place place, @Nullable Vector3f point) {
            return switch (place) {
                case HOLD -> frame.transformPosition(new Matrix4f(gun).invert().transformPosition(new Vector3f(leftPalm)));
                case CHEST -> new Vector3f(chest);
                case GUN -> frame.transformPosition(new Vector3f(point).mul(left, 1, 1).mul(itemScale));
            };
        }

        private void arm(String side, Vector3f shoulder, Vector3f wrist, Matrix3f handWorld, Vector3f pole,
            EndfieldLocomotion.Keys scratch, Map<String, Matrix3f> result) {
            var parent = pose.parentRotation(side + "Arm");
            var upper = new Matrix3f();
            var lower = EndfieldLocomotion.limb(target, scratch, 0f, side + "Arm", side + "ForeArm", side + "Hand",
                new Vector3f(1, 0, 0), shoulder, wrist, pole, parent, upper);
            result.put(side + "Arm", new Matrix3f(parent).transpose().mul(upper));
            result.put(side + "ForeArm", new Matrix3f(upper).transpose().mul(lower));
            result.put(side + "Hand", new Matrix3f(lower).transpose().mul(handWorld));
        }

        private Vector3f palmOffset(String side) {
            return new Vector3f(target.pivot(side + "HandLocator")).sub(target.pivot(side + "Hand"));
        }

        private float length(String side) {
            return target.pivot(side + "Arm").distance(target.pivot(side + "ForeArm"))
                + target.pivot(side + "ForeArm").distance(target.pivot(side + "Hand"));
        }

        /** Where the elbow bends toward: from the shoulder-wrist midpoint to the elbow. */
        private static Vector3f pole(Vector3f shoulder, Vector3f elbow, Vector3f wrist) {
            var middle = new Vector3f(shoulder).add(wrist).mul(0.5f);
            var pole = new Vector3f(elbow).sub(middle);
            return pole.lengthSquared() < 1e-8f ? new Vector3f(0, -1, 0) : pole.normalize();
        }
    }

    private static float smooth(float f) {
        var x = Math.max(0f, Math.min(1f, f));
        return x * x * (3 - 2 * x);
    }

}
