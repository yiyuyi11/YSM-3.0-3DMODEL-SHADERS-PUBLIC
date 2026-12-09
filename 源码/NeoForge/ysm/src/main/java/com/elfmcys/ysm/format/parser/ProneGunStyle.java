package com.elfmcys.ysm.format.parser;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.jetbrains.annotations.Nullable;
import org.joml.Matrix3f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/**
 * Lying prone and crawling without a gun in hand, as the model's own rifle prone: climbing (lying still) and climb
 * (crawling) are copies of {@link TaczRetarget}'s tac:climbing:rifle and tac:climb:rifle, every channel, so the body
 * and legs move as they do with a rifle and the held item sits where the rifle sits (RightHandLocator). A hand that
 * holds nothing goes down flat ({@link EmptyHands}): each arm, forearm and hand key reads
 * "ysm.has_mainhand ? rifle : empty" (the left one "ysm.has_offhand || ctrl.tac_hold_gun ? …", {@link #LEFT_HELD}).
 * Before, an empty right arm mirrored the rifle's support arm, which left both hands in the air at shoulder height,
 * palms up and in, moving together (user, v19.7). The procedural prone of revision 19 that the shipped models carry
 * looked odd to the user, the rifle prone right. humanoid.json "prone_gun_style": false keeps the procedural clips
 * ({@link HumanoidMotion#addProne}).
 */
final class ProneGunStyle {
    /** The clips this replaces; bfm:prone_enter and bfm:prone_exit are rebuilt to meet the new climbing. */
    static final List<String> CLIPS = List.of("climb", "climbing", "bfm:prone_enter", "bfm:prone_exit");
    private static final String CRAWLING = "tac:climb:rifle";
    private static final String LYING = "tac:climbing:rifle";
    private static final String MAIN_HAND = "ysm.has_mainhand";
    /**
     * The left hand is busy: it holds something, or it supports a TACZ gun. A gun's prone clips (another controller,
     * over this one) key the arms but not the hands, so on "ysm.has_offhand" alone the planted empty hand's turn
     * twisted the support hand on the gun about 45 to 55 degrees (v19.8, v19.9).
     */
    private static final String LEFT_HELD = "ysm.has_offhand || ctrl.tac_hold_gun";
    /** Crawling with a pistol, rebuilt by {@link #addPistolCrawl}. */
    static final String PISTOL_CRAWL = "tac:climb:pistol";
    /**
     * A pistol's grip base in the RightHandLocator frame (gun pixels before the item scale; -y toward the muzzle,
     * +z down): TACZ's default pistols end their grips at z 1.0 to 1.7 (glock_17 1.27), about a pixel behind the
     * locator.
     */
    private static final Vector3f GRIP_BASE = new Vector3f(0f, 1.0f, 1.3f);

    /** Whether the prone clips follow the rifle prone, or why not. */
    record Outcome(boolean applied, String skipped) {
    }

    private ProneGunStyle() {
    }

    /** climbing from the model's rifle prone, or null when it has none or its skeleton lacks a bone the hands need. */
    static @Nullable JsonObject lying(JsonObject animations, Map<String, TaczRetarget.Bone> skeleton) {
        return fromRifle(animations, LYING, skeleton, false);
    }

    /** climb from the model's rifle crawl, or null when it has none or its skeleton lacks a bone the hands need. */
    static @Nullable JsonObject crawling(JsonObject animations, Map<String, TaczRetarget.Bone> skeleton) {
        return fromRifle(animations, CRAWLING, skeleton, true);
    }

    private static @Nullable JsonObject fromRifle(JsonObject animations, String name,
        Map<String, TaczRetarget.Bone> skeleton, boolean crawl) {
        var rifle = animations.get(name);
        if (rifle == null || !rifle.isJsonObject() || !rifle.getAsJsonObject().has("bones")) {
            return null;
        }
        var clip = rifle.getAsJsonObject().deepCopy();
        var bones = clip.getAsJsonObject("bones");
        var seconds = crawl && clip.has("animation_length") ? clip.get("animation_length").getAsFloat() : 0f;
        var target = new EndfieldLocomotion.Target(skeleton);
        var rifleBones = rifle.getAsJsonObject().getAsJsonObject("bones");
        var empty = EmptyHands.solve(target, rifleBones, seconds, EmptyHands.ground(target, rifleBones, seconds), null);
        if (empty == null) {
            return null;
        }
        for (var side : List.of("Left", "Right")) {
            var test = side.equals("Right") ? MAIN_HAND : LEFT_HELD;
            for (var part : List.of("Arm", "ForeArm", "Hand")) {
                var bone = side + part;
                var channels = bones.has(bone) ? bones.getAsJsonObject(bone) : new JsonObject();
                channels.add("rotation", choose(test, channels.get("rotation"), empty.get(bone)));
                bones.add(bone, channels);
            }
        }
        return clip;
    }

    /**
     * A rotation channel choosing at every key, on the keys of both, between the rifle's value (that hand holds
     * something) and the empty hand's: a constant vector when both are.
     */
    private static JsonElement choose(String test, @Nullable JsonElement rifle, JsonObject empty) {
        var times = new TreeSet<Float>();
        if (rifle != null && rifle.isJsonObject() && !rifle.getAsJsonObject().has("vector")
            && !rifle.getAsJsonObject().has("pre") && !rifle.getAsJsonObject().has("post")) {
            rifle.getAsJsonObject().keySet().forEach(key -> times.add(Float.parseFloat(key)));
        }
        empty.keySet().forEach(key -> times.add(Float.parseFloat(key)));
        if (times.size() <= 1) {
            return choice(test, held(rifle, 0f), PosedSkeleton.sample(empty, 0f));
        }
        var keys = new JsonObject();
        for (var time : times) {
            keys.add(String.format(Locale.ROOT, "%.4f", time), choice(test, held(rifle, time),
                PosedSkeleton.sample(empty, time)));
        }
        return keys;
    }

    private static float[] held(@Nullable JsonElement rifle, float time) {
        var value = PosedSkeleton.sample(rifle, time);
        return value == null ? new float[3] : value;
    }

    private static JsonArray choice(String test, float[] held, float[] empty) {
        var result = new JsonArray();
        for (var axis = 0; axis < 3; axis++) {
            result.add(String.format(Locale.ROOT, "%s ? %s : %s", test, number(held[axis]), number(empty[axis])));
        }
        return result;
    }

    /**
     * Crawling with a pistol (tac:climb:pistol) the way the empty hands crawl ({@link EmptyHands}): the fitted TACZ
     * crawl spread both arms far out to the sides with the gun out to the right, muzzle outward (user, v19.8). Its
     * body and legs stay; the left palm goes down and takes turns as an empty hand does; the gun hand takes the other
     * turns, the pistol upright with its muzzle ahead and its grip's base on the ground (the forearm on its edge, as a
     * pistol is carried crawling), gripped as the standing hold (tac:hold:pistol) grips it. The bones between the arms
     * and the torso are pinned ({@link #pinShoulders}). The clip joins the outcome with the fitted one it replaces, so a
     * static set takes it only over that. Lying still with a pistol (tac:climbing:pistol) is the prone aim that firing
     * and reloading start from, and stays.
     */
    static void addPistolCrawl(JsonObject animations, Set<String> authored, Map<String, TaczRetarget.Bone> skeleton,
        float itemScale, TacReference.Outcome outcome) {
        var fitted = animations.getAsJsonObject(PISTOL_CRAWL);
        var rifle = animations.getAsJsonObject(CRAWLING);
        var hold = animations.getAsJsonObject("tac:hold:pistol");
        var lying = animations.getAsJsonObject("tac:climbing:pistol");
        if (authored.contains(PISTOL_CRAWL) || fitted == null || rifle == null || hold == null || lying == null
            || !fitted.has("animation_length") || !rifle.has("animation_length")) {
            return;
        }
        var holdLocator = hold.getAsJsonObject("bones").getAsJsonObject("RightHandLocator");
        var grip = holdLocator == null ? null : PosedSkeleton.sample(holdLocator.get("rotation"), 0f);
        var target = new EndfieldLocomotion.Target(skeleton);
        if (grip == null || !target.bones.containsKey("RightHandLocator")) {
            return;
        }
        var rifleBones = rifle.getAsJsonObject("bones");
        var ground = EmptyHands.ground(target, rifleBones, rifle.get("animation_length").getAsFloat());
        var gun = new EmptyHands.GunHand(PosedSkeleton.local(target, "RightHandLocator", grip),
            new Vector3f(GRIP_BASE).mul(itemScale));
        var seconds = fitted.get("animation_length").getAsFloat();
        var clip = fitted.deepCopy();
        var bones = clip.getAsJsonObject("bones");
        pinShoulders(target, bones, lying.getAsJsonObject("bones"));
        var hands = EmptyHands.solve(target, bones, seconds, ground, gun);
        if (hands == null) {
            return;
        }
        hands.forEach((bone, rotation) -> {
            var channels = bones.has(bone) ? bones.getAsJsonObject(bone) : new JsonObject();
            channels.add("rotation", rotation);
            bones.add(bone, channels);
        });
        var locator = bones.has("RightHandLocator") ? bones.getAsJsonObject("RightHandLocator") : new JsonObject();
        locator.add("rotation", vector(grip));
        locator.add("position", vector(new float[3]));
        bones.add("RightHandLocator", locator);
        outcome.replaced().add(PISTOL_CRAWL, fitted.deepCopy());
        animations.add(PISTOL_CRAWL, clip);
    }

    /**
     * Keys every bone between the arms and the nearest ancestor the clip keys (the clavicles, the arms' group, the
     * upper spine) as the still clip keys it, or at rest. The arms were solved in the frame these give; a bone the clip
     * leaves out takes its pose from whatever else plays, and the main crawl (climb, the rifle crawl) turns the arms'
     * group about 98 degrees, which swung the pistol crawl's arms straight up over the back (user, v19.9). Taking the
     * still clip's values keeps a prone reload, solved over that clip, in place while crawling too.
     */
    private static void pinShoulders(EndfieldLocomotion.Target target, JsonObject bones, JsonObject still) {
        for (var side : List.of("LeftArm", "RightArm")) {
            for (var bone = target.bone(side).parent(); bone != null && !bones.has(bone);
                bone = target.bone(bone).parent()) {
                var held = still.getAsJsonObject(bone);
                var channels = new JsonObject();
                for (var channel : List.of("rotation", "position")) {
                    var value = held == null ? null : PosedSkeleton.sample(held.get(channel), 0f);
                    channels.add(channel, vector(value == null ? new float[3] : value));
                }
                bones.add(bone, channels);
            }
        }
    }

    private static JsonArray vector(float[] value) {
        var array = new JsonArray();
        for (var axis = 0; axis < 3; axis++) {
            array.add(value[axis]);
        }
        return array;
    }

    /**
     * Empty hands planted palm down, fingers forward and a little in, as when crawling low on the forearms. Lying
     * still both palms rest on the ground ahead of the shoulders; crawling they take turns: one reaches forward, is put
     * down and pulls back under the shoulder while the other lifts and goes forward, each hand in step with the
     * opposite knee of the crawl's legs (the right reaching furthest as the left knee comes furthest up). The ground is
     * where the rifle prone's elbows rest. The palm's facing comes from the model's own hand: fingers along the middle
     * finger's base (else the palm locator), the palm normal across the knuckles (index to little), facing the thigh at
     * rest; the arm reaches it by two-bone IK with the elbow out, back and down, raised as far as needed to stay off the
     * ground. A gun hand ({@link GunHand}) takes the right hand's turns holding the gun upright on its grip's base.
     */
    static final class EmptyHands {
        /** Seconds between crawl keys. */
        private static final float STEP = 0.05f;
        /** Lying: palms this far ahead of the shoulders (arm lengths) and this far in toward the body's middle. */
        private static final float LYING_AHEAD = 0.62f;
        private static final float INWARD = 0.10f;
        /** Crawling: a palm reaches this far ahead, is pulled back to this, and is lifted this high going forward. */
        private static final float REACH = 0.85f;
        private static final float PULL = 0.40f;
        private static final float LIFT = 0.10f;
        /** Share of the crawl cycle a palm is down. */
        private static final float STANCE = 0.6f;
        /** The palm locator above the ground, the elbow's least clearance, and the fingers' turn inward (degrees). */
        private static final float PALM_HEIGHT = 0.03f;
        private static final float ELBOW_CLEARANCE = 0.02f;
        private static final float FINGERS_IN = 15f;
        /**
         * A gun's grip base relative to the ground line (arm lengths): down where planted hands touch, their curled
         * fingertips a tenth of the arm below it (pelica, chen).
         */
        private static final float GRIP_HEIGHT = -0.10f;
        /**
         * The left palm raised by this while a gun is held: the finger layer curls that hand round a support grip
         * (HumanoidImport's GUN_SUPPORT), which reaches about this much lower than a relaxed hand.
         */
        private static final float FIST_RAISE = 0.05f;
        /** The elbow's pole starts this far down (against out 1, back 0.5) and rises by this until the elbow clears. */
        private static final float ELBOW_DOWN = -0.3f;
        private static final float ELBOW_RAISE = 0.1f;
        /** The share of the hand's turn about the forearm that the forearm takes. */
        private static final float FOREARM_TWIST = 0.5f;
        private static final String[] BONES = {"LeftArm", "LeftForeArm", "LeftHand", "LeftHandLocator", "RightArm",
            "RightForeArm", "RightHand", "RightHandLocator", "UpBody", "DownBody", "Head", "LeftLowerLeg"};

        /**
         * A right hand holding a gun: grip, the RightHandLocator's local turn (rest included) that seats the gun in
         * the hand; base, the grip's base in the locator frame (model pixels; -y toward the muzzle, +z down).
         */
        record GunHand(Matrix3f grip, Vector3f base) {
        }

        private EmptyHands() {
        }

        /** One key lying (seconds 0), keys every STEP over the cycle crawling. */
        private static List<Float> times(float seconds) {
            var times = new ArrayList<Float>();
            if (seconds <= 0f) {
                times.add(0f);
            } else {
                for (var k = 0; k * STEP < seconds - 1e-4f; k++) {
                    times.add(k * STEP);
                }
            }
            return times;
        }

        /** The ground under a rifle prone clip: the lowest its elbows come, less the forearm's own depth. */
        static float ground(EndfieldLocomotion.Target target, JsonObject rifle, float seconds) {
            var ground = Float.MAX_VALUE;
            for (var time : times(seconds)) {
                var pose = PosedSkeleton.of(target, rifle, time);
                ground = Math.min(ground, Math.min(pose.joint("LeftForeArm").y, pose.joint("RightForeArm").y));
            }
            return ground - 0.02f * target.arm;
        }

        /**
         * The arms' rotation channels (arm, forearm, hand per side) over a prone clip's body: one key lying (seconds
         * 0), keys every STEP over the cycle crawling; the right hand holds gun when given. Null when the skeleton
         * lacks a bone they need.
         */
        static @Nullable Map<String, JsonObject> solve(EndfieldLocomotion.Target target, JsonObject body,
            float seconds, float ground, @Nullable GunHand gun) {
            for (var bone : BONES) {
                if (!target.bones.containsKey(bone)) {
                    return null;
                }
            }
            var rest = new PosedSkeleton(target);
            var palms = new HashMap<String, Matrix3f>();
            for (var side : List.of("Left", "Right")) {
                palms.put(side, palmFrame(target, rest, side));
            }
            var times = times(seconds);
            var length = target.arm;
            // Crawling, the right hand reaches furthest as the left knee is furthest forward.
            var rightReach = seconds <= 0f ? 0f : kneeForward(target, body, times) / seconds;
            var keys = new EndfieldLocomotion.Keys(target);
            for (var time : times) {
                var pose = PosedSkeleton.of(target, body, time);
                var forward = flat(new Vector3f(pose.joint("Head")).sub(pose.joint("DownBody")));
                var left = flat(new Vector3f(pose.joint("LeftArm")).sub(pose.joint("RightArm")));
                left.sub(new Vector3f(forward).mul(left.dot(forward))).normalize();
                for (var side : List.of("Left", "Right")) {
                    var inward = new Vector3f(left).mul(side.equals("Left") ? -1f : 1f);
                    float ahead;
                    float lift;
                    if (seconds <= 0f) {
                        ahead = LYING_AHEAD;
                        lift = 0f;
                    } else {
                        var phase = time / seconds - rightReach + (side.equals("Left") ? 0.5f : 0f);
                        phase -= (float)Math.floor(phase);
                        if (phase < STANCE) {
                            ahead = REACH + (PULL - REACH) * (phase / STANCE);
                            lift = 0f;
                        } else {
                            var swing = (phase - STANCE) / (1f - STANCE);
                            ahead = PULL + (REACH - PULL) * swing * swing * (3 - 2 * swing);
                            lift = LIFT * (float)Math.sin(Math.PI * swing);
                        }
                    }
                    var fingers = new Vector3f(forward).mul((float)Math.cos(Math.toRadians(FINGERS_IN)))
                        .fma((float)Math.sin(Math.toRadians(FINGERS_IN)), inward).normalize();
                    var shoulder = pose.joint(side + "Arm");
                    Matrix3f hand;
                    float height;
                    if (gun != null && side.equals("Right")) {
                        // The gun upright, muzzle along the fingers' heading, its grip's base on the ground.
                        var up = new Vector3f(0, 1, 0);
                        var frame = new Matrix3f(new Vector3f(fingers).cross(up), new Vector3f(fingers).negate(),
                            new Vector3f(up).negate());
                        hand = new Matrix3f(frame).mul(new Matrix3f(gun.grip()).transpose());
                        height = GRIP_HEIGHT * length + gun.base().z;
                    } else {
                        hand = handTurn(palms.get(side), fingers);
                        height = (PALM_HEIGHT + (gun != null ? FIST_RAISE : 0f)) * length;
                    }
                    var palm = new Vector3f(shoulder.x, ground + height + lift * length, shoulder.z)
                        .fma(ahead * length, forward).fma(INWARD * length, inward);
                    // Elbow out and back, from a little down, raised until it clears the ground.
                    for (var raise = ELBOW_DOWN; ; raise += ELBOW_RAISE) {
                        var pole = new Vector3f(inward).negate().fma(-0.5f, forward).add(0, raise, 0).normalize();
                        var elbow = arm(target, pose, keys, time, side, shoulder, palm, hand, pole);
                        if (elbow.y >= ground + ELBOW_CLEARANCE * length || raise >= 1f) {
                            break;
                        }
                    }
                }
            }
            var clip = keys.clip(seconds, seconds > 0f).getAsJsonObject("bones");
            var result = new HashMap<String, JsonObject>();
            for (var side : List.of("Left", "Right")) {
                for (var part : List.of("Arm", "ForeArm", "Hand")) {
                    result.put(side + part, clip.getAsJsonObject(side + part).getAsJsonObject("rotation"));
                }
            }
            return result;
        }

        /**
         * Keys one arm with its palm at palm and the hand turned to hand (world), elbow toward pole; returns where the
         * elbow is. The forearm takes FOREARM_TWIST of the hand's turn about it beyond the rest, as the forearm, not
         * the wrist, turns a palm over, so the wrist does not pinch (the palm-down hand turns 45 to 65 degrees).
         */
        private static Vector3f arm(EndfieldLocomotion.Target target, PosedSkeleton pose, EndfieldLocomotion.Keys keys,
            float time, String side, Vector3f shoulder, Vector3f palm, Matrix3f hand, Vector3f pole) {
            var offset = new Vector3f(target.pivot(side + "HandLocator")).sub(target.pivot(side + "Hand"));
            var wrist = new Vector3f(palm).sub(new Matrix3f(hand).transform(offset));
            var parent = pose.parentRotation(side + "Arm");
            var upper = new Matrix3f();
            var lower = EndfieldLocomotion.limb(target, keys, time, side + "Arm", side + "ForeArm", side + "Hand",
                new Vector3f(1, 0, 0), shoulder, wrist, pole, parent, upper);
            var axis = new Vector3f(target.pivot(side + "Hand")).sub(target.pivot(side + "ForeArm")).normalize();
            var turn = new Quaternionf().setFromNormalized(new Matrix3f(lower).transpose().mul(hand)
                .mul(new Matrix3f(target.rest(side + "Hand")).transpose()));
            var sign = turn.w < 0 ? -1f : 1f;
            var twist = 2f * (float)Math.atan2(sign * (turn.x * axis.x + turn.y * axis.y + turn.z * axis.z),
                sign * turn.w);
            lower.mul(new Matrix3f().rotation(FOREARM_TWIST * twist, axis));
            keys.rotation(side + "ForeArm", time, new Matrix3f(upper).transpose().mul(lower));
            keys.rotation(side + "Hand", time, new Matrix3f(lower).transpose().mul(hand));
            var upperLength = target.pivot(side + "Arm").distance(target.pivot(side + "ForeArm"));
            var along = new Vector3f(target.pivot(side + "ForeArm")).sub(target.pivot(side + "Arm")).normalize();
            return new Vector3f(shoulder).add(new Matrix3f(upper).transform(along).mul(upperLength));
        }

        /**
         * The hand's palm frame in its own bone frame: columns fingers, palm normal (out of the palm) and their cross;
         * measured at rest, where the palm faces the thigh.
         */
        private static Matrix3f palmFrame(EndfieldLocomotion.Target target, PosedSkeleton rest, String side) {
            var hand = rest.joint(side + "Hand");
            var fingers = target.bones.containsKey(side + "Middle1")
                ? rest.joint(side + "Middle1").sub(hand) : rest.joint(side + "HandLocator").sub(hand);
            fingers.normalize();
            var inward = new Vector3f(rest.joint("UpBody").x - hand.x, 0, 0);
            Vector3f normal;
            if (target.bones.containsKey(side + "Index1") && target.bones.containsKey(side + "Little1")) {
                var across = rest.joint(side + "Index1").sub(rest.joint(side + "Little1"));
                normal = new Vector3f(fingers).cross(across);
            } else {
                normal = new Vector3f(inward);
            }
            normal.sub(new Vector3f(fingers).mul(normal.dot(fingers)));
            if (normal.lengthSquared() < 1e-8f) {
                normal = new Vector3f(inward).sub(new Vector3f(fingers).mul(inward.dot(fingers)));
            }
            normal.normalize();
            if (normal.dot(inward) < 0) {
                normal.negate();
            }
            var world = new Matrix3f(fingers, normal, new Vector3f(fingers).cross(normal));
            return new Matrix3f(rest.rotation(side + "Hand")).transpose().mul(world);
        }

        /** The hand's world turn that lays its palm frame down: fingers along fingers, palm normal straight down. */
        private static Matrix3f handTurn(Matrix3f palm, Vector3f fingers) {
            var down = new Vector3f(0, -1, 0);
            var target = new Matrix3f(fingers, down, new Vector3f(fingers).cross(down));
            return target.mul(new Matrix3f(palm).transpose());
        }

        /** When, over the times, the left knee is furthest ahead of the hips along the body. */
        private static float kneeForward(EndfieldLocomotion.Target target, JsonObject rifle, List<Float> times) {
            var best = -Float.MAX_VALUE;
            var when = 0f;
            for (var time : times) {
                var pose = PosedSkeleton.of(target, rifle, time);
                var forward = flat(new Vector3f(pose.joint("Head")).sub(pose.joint("DownBody")));
                var ahead = new Vector3f(pose.joint("LeftLowerLeg")).sub(pose.joint("DownBody")).dot(forward);
                if (ahead > best) {
                    best = ahead;
                    when = time;
                }
            }
            return when;
        }

        /** A direction laid on the ground (y dropped), normalized. */
        private static Vector3f flat(Vector3f direction) {
            direction.y = 0;
            return direction.lengthSquared() < 1e-8f ? new Vector3f(0, 0, -1) : direction.normalize();
        }
    }

    private static String number(float value) {
        return String.format(Locale.ROOT, "%.3f", value);
    }

    /** A clip's identity in {@link #LEGACY}: SHA-256 of its JSON text as Gson writes it back. */
    static String fingerprint(JsonElement clip) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(clip.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /**
     * The prone clips (climb, climbing, bfm:prone_enter, bfm:prone_exit) of the 24 models shipped with this mod, as an
     * earlier revision of this importer wrote them into their static main.animation.json (tools/ysmgen GenProneHash):
     * a static set whose four prone clips are all here, or already the ones generated today, gets the rifle prone in
     * memory; clips an author changed never match, so they stay.
     */
    static final Set<String> LEGACY = Set.of(
        "009bcbc819efe3194432bc3bad19230e8b36f40c06103f24844a42820899427f", "0485481a0cad39f023a7aa7140d44d670f50810afa71d14962c3206fb6fa279f",
        "06acceb40e7f1a197618fa0dff2601bf8ce6c278a27ded238fb467acc1b5fdf5", "082daf3c8aac316b8297f60a88851eab0b84b965195fb6254b74d631043ec1c5",
        "0a3257aba3a5cfd711e1f57de92706f01dca0ea087fbed1a39e9c5d8bbd71c90", "0aad886945f0c9f64eb9d903ed58c17c83e7d9d5c8cc742148797d6921c76daf",
        "0e30b9497777a2d67761b5caf9a4a9571d576a70df6a4954884fb42a8b682f34", "0e74616623630bfb7c999b81f429f91d85594d6cedf634b94588501fcba914df",
        "0fd9ad9a80cf6b6f59e62e424cc88547d596f53a1fb3c635884ccbd6595d622a", "14357b7a5a5bcc11edb652dcf6a6c4eca16f337e925514adcc263dcb67330c5b",
        "1f01cbffa0f77ee918b092c2712faea6a1c0e29bc69c7d280a89b4ef791e1d69", "207b596709bee093790d0efc2f71a3c8c539a93525328b4963b3328e63299076",
        "2cb7bc04ccc41af02a076ceb525422fe4e5a1a5e3d5c3c956d314418b95daf24", "2e381e1f8d19d74df778b6a19979a9f33f377cde094a05e6245968dad299b2db",
        "2f3f41821cc25bf72998b14ad3c9f4ba4aa5aecaace236f32cfd1d382c3cf357", "2febf46e96703bc725250f1d3d0db33c8ad6df6fdc66ee1b6216afdc80b9b492",
        "32353307907e1145d7df2edad8b8f376206a4d43141bf41bc91e0f000d8b05cc", "323938abe8ab61bb5458dc547b0c72601fa36a0c7db5d539cd8cb56a7b108f41",
        "3e215bcedab25323db9a085004d5c935eec6f14c30366b936425372e7be29302", "44a2ea1d1f42332a8ada8c5cae9437015f77ab61726952c834838f5090a3091b",
        "453a3b9b6238e570cdf97e2a8d8b088b23061e6ca613bc2472c694c45ca27d84", "46131ef1562ff202c63a44629a5320463377faaca5c41faf63295d6afecd7d6a",
        "47ea19c98db6601ee704786e05f7d18c89d483fa8c8dd2b1d45241df36bfa718", "487f75af75a909521f989e7c59fc27b28eaeb807d5cd3d773e0db64a68545d6a",
        "4b806246e6b4cac8b53e413ae839f9399e57a1890e5ca923e951a95a10d511b2", "511c795ce6196a30677c079d4873cb644831addce88f214bb98d4b207e4a7e81",
        "52366dee1a7389ee38a70cf759199b65fbc7172ed5d36617c63b14cc0d38ffd9", "55877469a10a9dfe368aadc1a57ec206a8c14938a4a58c23901c47d7477eb815",
        "5773a1c3554df2bf88b75dedee998796dc495fd932b7e33c8f6bbb11dd569bfc", "58585e62bcc7c59fbc3d2e22565af6097f7663cf97f6b68d7c71b8751d9952e8",
        "59be5146726a2062ee7c76a5aa749dae47d7a669221a0c05097e3c80e224eadc", "5b514f3fbfe22737a7eb74e0a1feaad385595dff3372f6bc44caeda0c3aaa5b3",
        "5b9d1a5fdc4e014e6c5e23f2866adef976b2f7d646aa84aafb117b2ca0cc1530", "5c39098aca6e9a702af2f50dd7eb0b3df2a0e16016ef9b01dd0676d2419ca3ef",
        "5feb4aa8aa6fde652783ec23b272ae5a2d6ddaaf9c9eace7a9b7f143b9b749cc", "62d4a96467f09be3182b8e11b6e8c5dbba3565522d814e1bf3ccdab6e1ceb4e8",
        "639a876924b4053734ce6ef1347f8c98e213a9e8c2f1388befa2702c5c7ddf19", "64337503bc36d76b0b5b0de19772a540f2fa427715dbeefec8ff0245c8787bc7",
        "65fd51b1a6ea5c0a971e5d7dc396a83353f481978f29e2687eae0b851d4866b9", "667cd38873e9ba8e5d8b27b65172f722b51186882a4582fb1f9d30a06b79aba1",
        "707e0d5068d7e64fb299fcd964d53f6e05003039c5dd3a791221417ab2951a71", "7262cc15d07b7170eb922f875d4bad944f8688d1d7be033f2fd1b30aa9fa1520",
        "72d11abd86a4b54537442b0595d467c3b43c44767e280098f90e23284b36cf5c", "750c97f4dc18022d4a2777bf5949601f7c207ba99ce298bba611691a18a4d5c2",
        "78381350e494de376febf36b76ed7a04e3a1cb71ceba6b90f1644c5ac11a2eb9", "7bf88c425eb86946b1fa24fbd271eb953363163e9f570e4b07bbf31aa690cc54",
        "7ef12f371b6eec4c3bd51e3939eb71b563bf4b8e6edf0b8271123f85f9b4557d", "87469fa406a6343685aa1ca889c66230ffa04d13b27c6e65d99e7415ee4091dd",
        "8d18e73d699d7e046d8378e48e1b3aff4cadb61859240ee4401c1ca4ecc9dab1", "90210b6f6d3ee4995874c4a76cfb11364ecc7c7f43f0d7e2cad86ecedc13c2e6",
        "91435d45c62ba9910f11817b3d89509248eb8f8277f6508fa193a71758879b9e", "95da4dc3fd04f58ab7503f6569f15cf4323f0f7aa53f1ec0284320e0a3c3596d",
        "961644539e55070610ca2b32d9406250297edb0d4412ba2784c14ab94008f5c3", "96cd4fc3e2bc9a5c38d0c63142e893ab8b6ac37838087c34dd046a48ff6f37a1",
        "9c0cdae23de74d5432f9132fc149e501bde348db736d8d48bdc38331edcaa72c", "9c7cd6490c135b1858d6d789716d0116f0eaae015516be269725042ff10d340a",
        "9d1b40751c6655976883afda292e4fe93a81980887dafd1901ec9b7478fdeafd", "9df51fafeadb31d59201a140631394669473787f84d0fd5f830797ae00c15397",
        "9e19acefce05450f50afb2b5c3ac163f0084c1f55578f0a36a7d5f582dbfe2d6", "a16da296db523600ccdfc67e8122eee9e5c984e04e1c7b493da6c9265ccb9523",
        "a77e815ca7d1b50775d80e8a88278becae2474a0a814154b100cc073d98e9ec2", "a98c03c629ec485baf301ecb0b59df38338e4037b298cb048304cdda0ee3534c",
        "ad3740a50f376eec813e95eef6aae4cba6d41f8e290a047e3d58c17813a2dd95", "ae4f5ea646ba4484d1c36a832da3b92aeb18b1321d9c09333de1f316f8bcb6f0",
        "af13daffeedbc3b7addab931fb95600857c8e166d307183a071764490338f252", "af84833dfb1c2014a613671241ade87fa1a606aeab6da7742ca075ddd7a1106b",
        "b192c9265f7ed5ba54f57fa41eebbe32c549160172b1f8608f2f3a5e44d8c0e4", "b3101a7a91927eef4c11783c5633441cc8b007c9c4480d089641c03ec2859790",
        "b5c291f523af717ba7a4542a260dc552c1fc05f8012bdc9acb5178f3db57afd9", "b67028c9e944f0414d542ba496449eeda55aa7d44bf954e2d94ffd880f0004b0",
        "b789040747d0f3f8513d9c7c8b9925d3cfbeb8207718a88e44984ca921956ab1", "b83ab0016789b738c5da66cc473974c7500f821671a9f079b4b9e5dad5894222",
        "bb829a2d542e2a11e10ccf4489c1c7bfe5919d501deda7a0a5e6aafff370a2d1", "bd2260d0831c88018fcb0d736b2d58472486c8867aa70200d26c30a9274b6f76",
        "c41ec3ea1b5588c9a3aa4e987482c5c5188d396f8510f8a32729f26359c93346", "cab7e1af53fb49f83398e9c35c139bf080e6ec9c7ef1ab490dbf1efbd97628fd",
        "cd6ba68f450dd48a16441f3b2b7f88c10645a1232ad5f3318fd347395ac8852a", "d029c97a0cbe84cb2a423ef3293b48623ed73e5ad785999645b4f8759052a9d2",
        "d0bf3205c89a113ce665ba08c39469c06aa8506dd78af86fe5972398e9527f68", "d0e1a0d0cc7b289eea1647a512f7322dd113113598c1585c7e165ee22cea854e",
        "d6d8b76371adf27ea5535472cecc41ec67f9ccffcce3bd162cf92141e4fbfcb3", "d9f815e8c694006ae444f51f0c903879bbc6081d18659a753d86c04b9a77e5c6",
        "dcea4bc315023c972b8efdb1932b62a80d620c164853f53469e68d73e0916118", "e02c99d5fc22e2d689cecc347946db236022278da68a616d66d231f7c8d577dc",
        "e681980bfc84e9cfb0d60f4f3c0cf18e66b463f58b1104a547d71ecfba3fb10a", "e739d51539edcca26e14c84987fab5febadcb6f249f9a61c6cccd0ab1ba821b9",
        "e771d3a4bf2ee83011b393f8b0f54ef9c8c2e9205c281cbc0362f4b6d652020c", "e97720a1dff00ef183914c457b1cb65281d59d049dd1041e7c2efd011b0780a5",
        "ec8458df804f966ca410175c00a7e028891b8a3b53b1a5488100316f6676a6f1", "ee1e78c8cb42a65d48f982db949fe2344cee734c875bc89efcabf179c82786c2",
        "ef6b428b17b8ca9d5052393a6ac3f4e30b91953893b3896b445fc4f3c5fce5eb", "f36be4b9912b502dbc81e77e9a03e44d7a00a3282bb79d641049699ec0df992d",
        "f4327fed63041b220998fedbe57967bcb10369bb942abc769075823a7e65ba4e", "f6af9782951c567ed52e5dabfecaa1d1ffc2f3f59f0d85a2676c552b2b497eae",
        "f7e94be7524e2d48871470cda90e39a2d5a25887c152e0d2fc51da7bffd4ca91", "fe63335125c23390ff53fe5bb92d93f53a11e86ae7d9108774d86d4172a9b27d");
}
