package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringBonesProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringChainProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringJointProto;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.regex.Pattern;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/**
 * Spring response on top of the model's own spring parameters.
 * <ul>
 * <li>Per kind of chain: hair (chains hung from the head or the neck, the chains {@link AntiClip} gives the hair
 * colliders) and cloth (every other chain: hems, skirts, coat tails, ribbons, tails). Damping d (humanoid.json
 * "spring_damping_hair" / "spring_damping_cloth", 0..1) takes a share of the velocity the drag leaves: drag + (1 -
 * drag) * d, so 0 keeps the model's drag and 1 stops the swing; stiffness multipliers ("spring_stiffness_hair" /
 * "spring_stiffness_cloth") scale how hard a joint is pulled back to its animated direction.</li>
 * <li>Body velocity time ("spring_body_velocity_seconds", 0..1 s, default {@link #BODY_VELOCITY_SECONDS}): the
 * native drag carries the tails on with the body's velocity (all but the air drag share), averaged over this time
 * constant. The native default of 0.1 s (0 here) lags a stop or a landing so long that the drag keeps pushing hair
 * and hems on past their rest; 0.03 s lets them stop with the body.</li>
 * <li>Breasts ({@link #BREAST_BONE}), always: soft tissue jiggle about the animated pose, see {@link #breast}.</li>
 * <li>Skirt float ("skirt_float", 0..1, default 0): cloth chains that hang below the hips get softer and lighter
 * toward their tips and trail further in a run's wind, see {@link #skirtDepth}.</li>
 * <li>Gacha style ("gacha_springs"; on by default for PMX / PMD, see {@link #gachaDefaults}), by class of strand (a
 * run of spring joints down the bone tree, {@link Strands}): hair (hung from the head or the neck: hair, veils,
 * headwear) plays in slow motion along the strand ({@link #GACHA_HAIR_FLOAT}, no lift or extra air drag: those carry
 * it over the head in a fall); skirts (cloth that reaches below the hips: skirts, coat tails, capes and long ribbons,
 * from their top joint down, also where it starts above the hips) float only by an explicit "skirt_float"; ribbons and
 * accessories (every other strand hung from the torso, the shoulders or the legs: short capes and coats, collars, ties)
 * float by {@link #GACHA_RIBBON_FLOAT}. Each class gets a least damping ratio at its joints' own natural frequency
 * (see {@link #dampedDrag}). Heavy skirts ({@link #heavy}: long skirts hugging the legs, or "skirt_weight": "heavy")
 * swing like heavy cloth: critically damped, trailing less in a run's wind and within narrower swing limits. Breasts
 * and strands hung from the arms (sleeves) get none of this (skirt float still floats a sleeve that reaches below the
 * hips, as it did). {@link SwingLimits} bounds the swing.</li>
 * </ul>
 */
final class SpringTune {
    /**
     * Default extra damping of hair and of cloth chains. Hair: with the quick body velocity the drag no longer holds a
     * stopped model's hair forward, and the hair (VRM drag 0.5 on every Endfield model) swings back through its rest
     * more often; 0.3 brings its overshoots below REVISION 27's (24-model bounce harness).
     */
    static final float DAMPING_HAIR = 0.3f;
    static final float DAMPING_CLOTH = 0f;
    /** Default body velocity time constant, seconds (0: the native 0.1 s). */
    static final float BODY_VELOCITY_SECONDS = 0.03f;
    /** Upper bound of the stiffness multipliers. */
    static final float MAX_STIFFNESS = 10f;
    // Match anatomical secondary-motion joints, excluding garments, accessories and the torso driver.
    private static final Pattern UPPER_TORSO_BONE = Pattern.compile(
        "^(?:[左右]胸(?:[上下])?[0-9]*|(?:[lr][_. -]?)?(?:breast|bust)(?:[_. -]?[lr])?(?:[_. -]?[0-9]+)?)$",
        Pattern.CASE_INSENSITIVE);
    /**
     * Breast joints: MMD 左胸/右胸 (上, 下, 先, numbered), 左乳/右乳, おっぱい, English breast/bust/boob with an optional
     * side, VRoid's J_Sec_L_Bust1, Endfield's L_breast_01_jnt / breast_L_01_jnt / breast_base_L_a_01_jnt(_ctrl), Girls'
     * Frontline 2's Chest_L (bone0400_Chest_L; its vertices are the left breast, checked on 芙洛伦 and 罗蕾莱) and Wuthering
     * Waves' Bone_Chest001_L. Whole names only, so ribbons and garments named after the chest stay cloth, and a side
     * is required for "chest", which alone is the humanoid torso bone.
     */
    static final Pattern BREAST_BONE = Pattern.compile(
        "^(?:[左右](?:胸|乳)(?:[上下先中])?[0-9]*|(?:おっぱい|オッパイ|乳)(?:[左右lr])?[0-9]*"
            + "|(?:j_sec_)?(?:[lr][_. -]?)?(?:breast|bust|boob)(?:[_. -]?[lr])?(?:[_. -]?[0-9]+)?"
            + "|(?:[lr]_)?breast(?:_base)?(?:_[lr])?(?:_[a-z])?(?:_[0-9]+)?_jnt(?:_ctrl)?"
            + "|(?:bone[0-9]+_)?chest_[lr]|bone_chest[0-9]*_[lr])$",
        Pattern.CASE_INSENSITIVE);
    /** Length of an installed breast spring that has no breast bone below it, as a share of the skeleton's height. */
    static final float INSTALLED_BREAST_LENGTH = 0.035f;
    /** The native solver's fixed step (spring_physics.cc kFixedStepSeconds) and drag reference rate (kDragReferenceHz). */
    private static final float STEP_SECONDS = 1f / 120f;
    private static final float DRAG_REFERENCE_HZ = 60f;
    /**
     * Breast jiggle about the animated pose: natural frequency, damping ratio and the widest swing. Minecraft stops a
     * fall within a tick: in a single-joint replay of the native step (0.06-block bone, body smoothing 0.03 s), stepping
     * off a 1-block ledge swings a 5 Hz / 0.45 joint 45 degrees and a jump landing 69; 7 Hz / 0.55 swings 27 and 46,
     * capped at the 20 degree cone, and settles within 1 degree in 0.17-0.19 s. The old MMD conversion (gravity 1,
     * stiffness about 1.2) rests 40 degrees below the modeled shape and swings to 59.
     */
    static final float BREAST_HZ = 7f;
    static final float BREAST_DAMPING_RATIO = 0.55f;
    static final float BREAST_CONE_DEGREES = 20f;
    /**
     * Skirt float at 1 on a strand's last joint: share of its speed it loses (natural frequency and drag rate) and share
     * of its weight relative to its stiffness, i.e. of how far gravity bends it below the animated direction.
     */
    static final float SKIRT_FLOAT_SLOWDOWN = 0.6f;
    static final float SKIRT_FLOAT_LIFT = 0.5f;
    /**
     * Skirt float at 1 on a strand's last joint: its air drag share (SpringJointProto air_drag), from the native
     * {@link #NATIVE_AIR_DRAG} at the top of the strand.
     */
    static final float SKIRT_FLOAT_AIR_DRAG = 0.25f;
    /** The native solver's air drag share (spring_physics.cc kAirDrag), which a joint without air_drag keeps. */
    static final float NATIVE_AIR_DRAG = 0.15f;
    /**
     * Gacha style: float amounts (as skirt float's, along the strand) of hair (slow motion only) and of ribbons and
     * accessories. Skirts float only by "skirt_float" (0 by default: 莉莉's 0.6, the default up to v19.36, made long
     * skirts and qipao hems fly up in a run and tore their meshes).
     */
    static final float GACHA_HAIR_FLOAT = 0.25f;
    static final float GACHA_RIBBON_FLOAT = 0.3f;
    /**
     * Gacha style: least damping ratios of hair, skirt and ribbon joints. MMD conversions ring at 9-20 Hz with damping
     * ratios of 0.4-0.6 per joint (莉莉 and 千咲 1.03: drag 0.8 on 3-6 cm joints with stiffness 1.3-2 and gravity 1.3),
     * a shimmer after every stop and contact. 千咲's 前, a small ribbon resting on her neckerchief, kept shaking at
     * float 0.8 and ratio 0.7; her hair settled later at 1 than at 0.8.
     */
    static final float GACHA_HAIR_DAMPING_RATIO = 0.8f;
    static final float GACHA_SKIRT_DAMPING_RATIO = 0.7f;
    static final float GACHA_RIBBON_DAMPING_RATIO = 1f;
    /**
     * Heavy skirts ({@link #heavy}): their joints' least damping ratio, their air drag share (SpringJointProto
     * air_drag, against the native {@link #NATIVE_AIR_DRAG}: a run's wind trails them less) and the share of
     * {@link SwingLimits}' angles below the hips they get.
     */
    static final float HEAVY_SKIRT_DAMPING_RATIO = 1f;
    static final float HEAVY_AIR_DRAG = 0.05f;
    static final float HEAVY_SWING_SHARE = 0.6f;
    /**
     * Heavy by geometry ({@link #heavy}): at least {@link #HEAVY_LONG_SHARE} of the skirt strands reach
     * {@link #HEAVY_DROP} thighs below the hip joints (the knees), and at knee height those long strands lie at most
     * {@link #HEAVY_TIGHT} thighs (median) from the nearer knee, across: qipao 0.24, 绯雪's dress 0.19, 心's 0.40;
     * 莉莉 (5 of 27 strands long, 0.61) and the short skirts of 千咲 stay light.
     */
    static final float HEAVY_LONG_SHARE = 0.5f;
    static final float HEAVY_DROP = 1f;
    static final float HEAVY_TIGHT = 0.5f;

    private SpringTune() {}

    /**
     * The springs with the chains' damping and stiffness, the body velocity time, skirt float and, with gacha, the
     * gacha style's float and damping set (heavy: its skirts as heavy cloth, see {@link #heavy}); the same when
     * unchanged.
     */
    @Nullable
    static SpringBonesProto apply(@Nullable SpringBonesProto springs, AntiClip.Skeleton skeleton, float hairDamping,
        float clothDamping, float hairStiffness, float clothStiffness, float bodyVelocitySeconds,
        float upperTorsoDamping, float skirtFloat, boolean gacha, boolean heavy) {
        if (springs == null || springs.joints().isEmpty()) {
            return springs;
        }
        springs = installBreasts(springs, skeleton);
        var out = springs.toBuilder();
        if (bodyVelocitySeconds > 0f) {
            out.setBodyVelocitySeconds(bodyVelocitySeconds);
        }
        var hair = AntiClip.hairChains(springs, skeleton);
        var rest = restRotations(skeleton);
        var strands = skirtFloat > 0f || gacha ? strands(springs, skeleton) : null;
        var depth = strands != null ? skirtDepth(springs, skeleton, hair, strands) : null;
        out.clearJoints();
        var breasts = 0;
        var limited = 0;
        var floating = 0;
        var hairs = 0;
        var skirts = 0;
        var ribbons = 0;
        for (var j = 0; j < springs.joints().size(); j++) {
            var joint = springs.joints().get(j);
            var isHair = joint.chain() < hair.length && hair[joint.chain()];
            var damping = isHair ? hairDamping : clothDamping;
            var tuned = joint.toBuilder();
            var drag = joint.drag();
            var stiffness = joint.stiffness();
            var gravity = joint.gravityPower();
            var isBreast = BREAST_BONE.matcher(skeleton.names()[joint.bone()]).matches();
            if (isBreast) {
                var breast = breast(joint, skeleton, rest, tuned);
                if (breast != null) {
                    drag = breast[0];
                    stiffness = breast[1];
                    gravity = 0f;
                    breasts++;
                    limited += breast[2] > 0f ? 1 : 0;
                }
            }
            drag += (1f - drag) * damping;
            stiffness *= isHair ? hairStiffness : clothStiffness;
            if (upperTorsoDamping != 0f && UPPER_TORSO_BONE.matcher(skeleton.names()[joint.bone()]).matches()) {
                drag += (1f - drag) * upperTorsoDamping;
                stiffness *= 1f + 0.5f * upperTorsoDamping;
                gravity *= 1f - 0.8f * upperTorsoDamping;
            }
            var skirt = depth != null && depth[j] >= 0f;
            if (skirt && skirtFloat > 0f) {
                var floated = floated(skirtFloat, depth[j], true, drag, stiffness, gravity, tuned);
                drag = floated[0];
                stiffness = floated[1];
                gravity = floated[2];
                floating++;
            }
            if (gacha && !isBreast && !strands.fromArm(j)) {
                var fromHead = !skirt && strands.fromHead(j);
                if (!skirt) {
                    var floated = floated(fromHead ? GACHA_HAIR_FLOAT : GACHA_RIBBON_FLOAT, strands.depth(j),
                        !fromHead, drag, stiffness, gravity, tuned);
                    drag = floated[0];
                    stiffness = floated[1];
                    gravity = floated[2];
                }
                var ratio = skirt ? heavy ? HEAVY_SKIRT_DAMPING_RATIO : GACHA_SKIRT_DAMPING_RATIO
                    : fromHead ? GACHA_HAIR_DAMPING_RATIO : GACHA_RIBBON_DAMPING_RATIO;
                if (skirt && heavy && !(skirtFloat > 0f)) {
                    // An explicit skirt float sets its own air drag.
                    tuned.setAirDrag(HEAVY_AIR_DRAG);
                }
                drag = Math.max(drag, dampedDrag(joint, skeleton, stiffness, gravity, ratio));
                skirts += skirt ? 1 : 0;
                hairs += fromHead ? 1 : 0;
                ribbons += skirt || fromHead ? 0 : 1;
            }
            out.addJoints(tuned.setDrag(drag).setStiffness(stiffness).setGravityPower(gravity).build());
        }
        if (floating > 0) {
            System.out.println("[YSM] skirt float " + skirtFloat + ": " + floating + " cloth joints below the hips");
        }
        if (gacha) {
            System.out.println("[YSM] gacha springs: " + hairs + " hair joints floating " + GACHA_HAIR_FLOAT
                + ", damping ratio at least " + GACHA_HAIR_DAMPING_RATIO + "; " + skirts + (heavy ? " heavy" : "")
                + " skirt joints, " + (heavy ? HEAVY_SKIRT_DAMPING_RATIO + ", air drag " + HEAVY_AIR_DRAG
                : GACHA_SKIRT_DAMPING_RATIO) + "; " + ribbons + " ribbon and accessory joints floating "
                + GACHA_RIBBON_FLOAT + ", " + GACHA_RIBBON_DAMPING_RATIO);
        }
        if (breasts > 0) {
            System.out.println("[YSM] breast springs: " + breasts + " joints without gravity sag, " + BREAST_HZ + " Hz, "
                + "damping ratio " + BREAST_DAMPING_RATIO + ", " + limited + " with a " + BREAST_CONE_DEGREES
                + " degree cone about the animated direction");
        }
        return out.build();
    }

    /**
     * Slow motion by slow = 1 - {@link #SKIRT_FLOAT_SLOWDOWN} * amount * t (see {@link #skirtDepth}): the natural
     * frequency and the drag rate both drop by it, so the damping ratio stays; gravity drops with the stiffness so the
     * joint hangs at the same angle. Airy, it then lifts and more of the drag acts against the air (set on tuned), so a
     * run trails the joint further.
     *
     * @return {drag, stiffness, gravity}
     */
    private static float[] floated(float amount, float t, boolean airy, float drag, float stiffness, float gravity,
        SpringJointProto.Builder tuned) {
        var slow = 1f - SKIRT_FLOAT_SLOWDOWN * amount * t;
        var air = NATIVE_AIR_DRAG + (SKIRT_FLOAT_AIR_DRAG - NATIVE_AIR_DRAG) * amount * t;
        if (airy && air > NATIVE_AIR_DRAG) {
            tuned.setAirDrag(air);
        }
        return new float[] {1f - (float)Math.pow(1f - drag, slow), stiffness * (slow * slow),
            gravity * (slow * slow * (airy ? 1f - SKIRT_FLOAT_LIFT * amount * t : 1f))};
    }

    /**
     * The least drag that gives a joint the damping ratio: its pull (stiffness along its rest direction plus gravity,
     * per second) turns it back at omega = sqrt(pull / (length * dt)) (see {@link #breast}), and the drag keeps (1 -
     * drag)^(dt * 60) of its relative velocity per step, which is exp(-2 ratio omega dt); 0 for a degenerate bone.
     */
    private static float dampedDrag(SpringJointProto joint, AntiClip.Skeleton skeleton, float stiffness, float gravity,
        float ratio) {
        var pivots = skeleton.pivots();
        var bone = joint.bone();
        var axis = new Vector3f(joint.tail().getFloat(0), joint.tail().getFloat(1), joint.tail().getFloat(2))
            .sub(pivots[3 * bone] / 16f, pivots[3 * bone + 1] / 16f, pivots[3 * bone + 2] / 16f);
        var length = axis.length();
        if (!(length > 1e-4f)) {
            return 0f;
        }
        var gravityDir = joint.gravityDir();
        var down = gravityDir.size() == 3
            ? new Vector3f(gravityDir.getFloat(0), gravityDir.getFloat(1), gravityDir.getFloat(2))
            : new Vector3f(0f, -1f, 0f);
        var pull = axis.div(length).mul(stiffness).add(down.mul(gravity)).length();
        var omega = Math.sqrt(pull / (length * STEP_SECONDS));
        return 1f - (float)Math.exp(-2.0 * ratio * omega / DRAG_REFERENCE_HZ);
    }

    /**
     * The gacha style that PMX / PMD models (MMD rigs, Wuthering Waves and Girls' Frontline 2 ports among them) get
     * unless humanoid.json, read after, says otherwise (its values, false included, win): 莉莉's hand-tuned recipe, each
     * part acting only where the rig has what it needs: leg colliders fitted to skirt chains ({@link ClothColliders},
     * "cloth_colliders") and back planes for the strands hanging behind the back ({@link BackKeep}, "back_keep"); and
     * "gacha_springs": the per-class float and damping of {@link #apply} and the swing limits of {@link SwingLimits}.
     * Skirts no longer float by default ("skirt_float" 0).
     */
    static void gachaDefaults(HumanoidSource source) {
        source.clothColliders = true;
        source.backKeep = true;
        source.gachaSprings = true;
    }

    /**
     * Strands: runs of spring joints down the bone tree, whatever chains the conversion split them into (莉莉's MMD
     * skirt strands come in several chains). Per joint: its strand's top joint, how many spring joints lie above it,
     * the longest run of spring joints below it, the lowest rest tail at or under it (y, model units) and the body
     * segment ({@link AntiClip#segments}) its strand hangs from (the top joint's parent's), null for none.
     */
    record Strands(int[] top, int[] above, int[] below, float[] lowest, String[] hung) {
        /** The joint's depth along its strand: 0 at the top joint, 1 at the tip (1 for a lone joint). */
        float depth(int j) {
            var run = above[j] + below[j];
            return run == 0 ? 1f : (float)above[j] / run;
        }

        /** Whether the joint's strand hangs from the head or the neck (hair, headwear). */
        boolean fromHead(int j) {
            return "head".equals(hung[j]) || "neck".equals(hung[j]);
        }

        /** Whether the joint's strand hangs from an arm or a hand (sleeves). */
        boolean fromArm(int j) {
            return hung[j] != null && (hung[j].startsWith("upperarm") || hung[j].startsWith("forearm")
                || "hand".equals(hung[j]));
        }

        /** Whether the joint's strand reaches below y with a rest tail. */
        boolean reaches(int j, float y) {
            return lowest[top[j]] < y;
        }
    }

    static Strands strands(SpringBonesProto springs, AntiClip.Skeleton skeleton) {
        var joints = springs.joints();
        var parents = skeleton.parents();
        var jointOfBone = new int[skeleton.names().length];
        Arrays.fill(jointOfBone, -1);
        for (var j = 0; j < joints.size(); j++) {
            jointOfBone[joints.get(j).bone()] = j;
        }
        // Per joint: the nearest spring joint above it, the strand's top joint and how many spring joints lie above.
        var up = new int[joints.size()];
        var top = new int[joints.size()];
        var above = new int[joints.size()];
        for (var j = 0; j < joints.size(); j++) {
            up[j] = -1;
            top[j] = j;
            for (var at = parents[joints.get(j).bone()]; at >= 0; at = parents[at]) {
                if (jointOfBone[at] >= 0) {
                    if (up[j] < 0) {
                        up[j] = jointOfBone[at];
                    }
                    top[j] = jointOfBone[at];
                    above[j]++;
                }
            }
        }
        // The longest run of spring joints below each joint and the lowest rest tail under it, deepest joints first.
        var below = new int[joints.size()];
        var lowest = new float[joints.size()];
        var order = new Integer[joints.size()];
        for (var j = 0; j < joints.size(); j++) {
            lowest[j] = joints.get(j).tail().get(1);
            order[j] = j;
        }
        Arrays.sort(order, (a, b) -> Integer.compare(above[b], above[a]));
        for (var j : order) {
            if (up[j] >= 0) {
                below[up[j]] = Math.max(below[up[j]], below[j] + 1);
                lowest[up[j]] = Math.min(lowest[up[j]], lowest[j]);
            }
        }
        var segment = AntiClip.segments(skeleton);
        var hung = new String[joints.size()];
        for (var j = 0; j < joints.size(); j++) {
            var parent = parents[joints.get(top[j]).bone()];
            hung[j] = parent >= 0 ? segment[parent] : null;
        }
        return new Strands(top, above, below, lowest, hung);
    }

    /**
     * Skirt float: per joint its depth t along its strand ({@link Strands#depth}: 0 at the waist, 1 at the hem) when
     * the strand is cloth that hangs below the hips, else -1; null without an AllBody bone. It hangs below the hips
     * when the lowest rest tail under its top joint is under the AllBody pivot: skirts, dresses whose skirt hangs from
     * the upper body as on 莉莉, coat tails, long ribbons; never hair chains and breasts. {@link #apply} plays such a
     * joint in slow motion ({@link #floated}) by slow = 1 - {@link #SKIRT_FLOAT_SLOWDOWN} * amount * t: stiffness times
     * slow^2 (the natural frequency, the square root of stiffness over length and step, times slow), the drag rate
     * times slow (1 - drag becomes (1 - drag)^slow, so the damping ratio stays) and gravity times slow^2 (it hangs at
     * the same angle) and times 1 - {@link #SKIRT_FLOAT_LIFT} * amount * t (it sags less, as if the air held it up),
     * and its air drag share goes amount * t of the way from the native {@link #NATIVE_AIR_DRAG} to
     * {@link #SKIRT_FLOAT_AIR_DRAG} (a run's wind trails it further). A swing starts at the waist and reaches the hem
     * late, and the hem sways and settles slowly. 莉莉's skirt (drag 0.8, stiffness 2 on 4-5 cm joints: 11 Hz at
     * damping ratio 0.7) gets 4.4 Hz at the hem at 1. The cloth island (XPBD) derives its pose attraction and bending
     * from the same stiffness and its damping from the same drag. Measured at 0.6 (native ReplayClothResponse and
     * ReplayClothMetrics against the v19.26 conversion, 60 fps): 莉莉 on the default solver trails 42 instead of 26
     * degrees at a sprint, its hem lags a run's sway 64-68 instead of 47-48 ms, swings 26% past its rest after a stop
     * and every tail settles within 1.22 s, with no more contact switches, flips or pushes; laevat trails 24 instead of
     * 20 degrees and settles within 0.55 s. With "cloth_solver": "xpbd" the island's largest push-out grows from 38 to
     * about 100 cm, so the cloth island is better left without it.
     */
    @Nullable
    private static float[] skirtDepth(SpringBonesProto springs, AntiClip.Skeleton skeleton, boolean[] hair,
        Strands strands) {
        var joints = springs.joints();
        var names = skeleton.names();
        var hips = Arrays.asList(names).indexOf("AllBody");
        if (hips < 0) {
            return null;
        }
        var hipsY = skeleton.pivots()[3 * hips + 1] / 16f;
        var out = new float[joints.size()];
        for (var j = 0; j < joints.size(); j++) {
            var joint = joints.get(j);
            var chain = joint.chain();
            var floats = !(chain < hair.length && hair[chain]) && !BREAST_BONE.matcher(names[joint.bone()]).matches()
                && strands.reaches(j, hipsY);
            out[j] = floats ? strands.depth(j) : -1f;
        }
        return out;
    }

    /**
     * The gacha style's skirt joints (the "skirt joints" {@link #apply} reports): per joint, whether it is cloth that
     * hangs below the hips ({@link #skirtDepth}) on a strand that does not hang from an arm (sleeves get none of the
     * gacha style); null without an AllBody bone. The cloth island takes its cloth from them
     * ({@link HipClothContacts#groups}).
     */
    @Nullable
    static boolean[] skirts(SpringBonesProto springs, AntiClip.Skeleton skeleton) {
        var strands = strands(springs, skeleton);
        var depth = skirtDepth(springs, skeleton, AntiClip.hairChains(springs, skeleton), strands);
        if (depth == null) {
            return null;
        }
        var out = new boolean[depth.length];
        for (var j = 0; j < depth.length; j++) {
            out[j] = depth[j] >= 0f && !strands.fromArm(j);
        }
        return out;
    }

    /**
     * Whether the model's skirts are heavy cloth by their rest geometry (humanoid.json "skirt_weight": "auto"): at
     * least {@link #HEAVY_LONG_SHARE} of its skirt strands ({@link #skirts}, by top joint) have a rest tail
     * {@link #HEAVY_DROP} thighs or more below the hip joints, and where those long strands cross knee height they lie
     * no more than {@link #HEAVY_TIGHT} thighs (median) across from the nearer knee: qipao, long coats, dresses that
     * reach below the knees and hug the legs. False without the leg bones or skirts, and for a model without spring
     * bones (an MMD model without rigid bodies), which used to fail its import here.
     */
    static boolean heavy(@Nullable SpringBonesProto springs, AntiClip.Skeleton skeleton) {
        if (springs == null) {
            return false;
        }
        var skirts = skirts(springs, skeleton);
        var named = Arrays.asList(skeleton.names());
        var legs = new int[] {named.indexOf("LeftLeg"), named.indexOf("RightLeg"), named.indexOf("LeftLowerLeg"),
            named.indexOf("RightLowerLeg")};
        if (skirts == null || Arrays.stream(legs).anyMatch(bone -> bone < 0)) {
            return false;
        }
        var pivots = skeleton.pivots();
        var hipL = pivot(pivots, legs[0]);
        var hipR = pivot(pivots, legs[1]);
        var kneeL = pivot(pivots, legs[2]);
        var kneeR = pivot(pivots, legs[3]);
        var thigh = 0.5f * (hipL.distance(kneeL) + hipR.distance(kneeR));
        if (!(thigh > 1e-4f)) {
            return false;
        }
        var crotchY = 0.5f * (hipL.y + hipR.y);
        var kneeY = 0.5f * (kneeL.y + kneeR.y);
        var strands = strands(springs, skeleton);
        var joints = springs.joints();
        var total = 0;
        var across = new ArrayList<Float>();
        for (var t = 0; t < joints.size(); t++) {
            if (!skirts[t] || strands.top()[t] != t) {
                continue;
            }
            total++;
            if (crotchY - strands.lowest()[t] < HEAVY_DROP * thigh) {
                continue;
            }
            // Where the strand's bones cross knee height, across from the nearer knee.
            for (var j = 0; j < joints.size(); j++) {
                if (strands.top()[j] != t || !skirts[j]) {
                    continue;
                }
                var head = pivot(pivots, joints.get(j).bone());
                var tail = new Vector3f(joints.get(j).tail().getFloat(0), joints.get(j).tail().getFloat(1),
                    joints.get(j).tail().getFloat(2));
                if ((head.y - kneeY) * (tail.y - kneeY) > 0f || head.y == tail.y) {
                    continue;
                }
                var at = new Vector3f(head).lerp(tail, (kneeY - head.y) / (tail.y - head.y));
                across.add(Math.min((float)Math.hypot(at.x - kneeL.x, at.z - kneeL.z),
                    (float)Math.hypot(at.x - kneeR.x, at.z - kneeR.z)) / thigh);
                break;
            }
        }
        if (total == 0 || across.size() < HEAVY_LONG_SHARE * total) {
            return false;
        }
        across.sort(null);
        return across.get(across.size() / 2) <= HEAVY_TIGHT;
    }

    /**
     * Gives a rig breast springs when it has breast bones ({@link #BREAST_BONE}) but none of them is a spring joint:
     * 10 of the 24 Endfield models (L_breast_01_jnt and similar under Bip001_Spine2, skinned but never in
     * VRMC_springBone) and the Girls' Frontline 2 rigs with Chest_L / Chest_R. Per side the top-most breast bone gets
     * one joint in a chain of its own (world centre, no colliders): its tail is the deepest breast bone below it, or,
     * without one, a point {@link #INSTALLED_BREAST_LENGTH} of the skeleton's height in front of it (-Z: the converted
     * model faces -Z). {@link #apply} then tunes it like every breast joint.
     * A rig that already springs a breast bone (MMD breast bodies, VRoid busts) is left as it is.
     */
    static SpringBonesProto installBreasts(SpringBonesProto springs, AntiClip.Skeleton skeleton) {
        var names = skeleton.names();
        for (var joint : springs.joints()) {
            if (BREAST_BONE.matcher(names[joint.bone()]).matches()) {
                return springs;
            }
        }
        var parents = skeleton.parents();
        var tops = new ArrayList<Integer>();
        for (var bone = 0; bone < names.length; bone++) {
            if (BREAST_BONE.matcher(names[bone]).matches()
                && (parents[bone] < 0 || !BREAST_BONE.matcher(names[parents[bone]]).matches())) {
                tops.add(bone);
            }
        }
        if (tops.isEmpty() || tops.size() > 2) {
            if (tops.size() > 2) {
                System.out.println("[YSM] breast springs not installed: " + tops.size() + " top-level breast bones");
            }
            return springs;
        }
        var pivots = skeleton.pivots();
        var minY = Float.MAX_VALUE;
        var maxY = -Float.MAX_VALUE;
        for (var bone = 0; bone < names.length; bone++) {
            minY = Math.min(minY, pivots[3 * bone + 1]);
            maxY = Math.max(maxY, pivots[3 * bone + 1]);
        }
        var length = INSTALLED_BREAST_LENGTH * (maxY - minY) / 16f;
        if (!(length > 1e-3f)) {
            return springs;
        }
        var out = springs.toBuilder();
        var installed = new ArrayList<String>();
        for (var bone : tops) {
            var head = pivot(pivots, bone);
            var tail = new Vector3f(head.x, head.y, head.z - length); // the converted model faces -Z
            var deepest = deepestBreastBelow(bone, skeleton);
            if (deepest != bone && pivot(pivots, deepest).distance(head) > 0.01f) {
                tail = pivot(pivots, deepest);
            }
            var chain = springs.chains().size() + installed.size();
            out.addChains(SpringChainProto.newBuilder().setCenter(0).build());
            out.addJoints(SpringJointProto.newBuilder().setBone(bone).addTail(tail.x, tail.y, tail.z).setHitRadius(0f)
                .setStiffness(1f).setDrag(0.5f).setGravityPower(0f).addGravityDir(0f, -1f, 0f).setChain(chain)
                .build());
            installed.add(names[bone]);
        }
        System.out.println("[YSM] breast springs installed on " + installed);
        return out.build();
    }

    /** The breast bone furthest down from bone along breast bones, or bone itself. */
    private static int deepestBreastBelow(int bone, AntiClip.Skeleton skeleton) {
        var names = skeleton.names();
        var parents = skeleton.parents();
        var best = bone;
        var bestDepth = 0;
        for (var other = 0; other < names.length; other++) {
            if (other == bone || !BREAST_BONE.matcher(names[other]).matches()) {
                continue;
            }
            var depth = 0;
            var at = other;
            while (at >= 0 && at != bone && BREAST_BONE.matcher(names[at]).matches()) {
                at = parents[at];
                depth++;
            }
            if (at == bone && depth > bestDepth) {
                best = other;
                bestDepth = depth;
            }
        }
        return best;
    }

    /** A bone's pivot in blocks (the skeleton keeps pixels). */
    private static Vector3f pivot(float[] pivots, int bone) {
        return new Vector3f(pivots[3 * bone], pivots[3 * bone + 1], pivots[3 * bone + 2]).div(16f);
    }

    /**
     * Breast joints jiggle about the modeled shape instead of hanging from it. A spring joint's tail settles where its
     * stiffness pull along the animated direction and its gravity pull add up (native predict: the step adds
     * stiffness * dt along the animated direction and gravityPower * dt along gravity, then goes back to the bone's
     * length), so it hangs atan(gravityPower / stiffness) below the animated direction: about 40 degrees for MMD breast
     * bodies converted with gravity 1 and stiffness about 1.2. The modeled breast already has its shape under gravity,
     * so gravity is taken off and the tail rests on the animated direction; the jiggle comes from the body's motion
     * (the solver keeps the tail's velocity relative to the body). Stiffness and drag are set from the bone's length for
     * a {@link #BREAST_HZ} oscillation with a {@link #BREAST_DAMPING_RATIO} damping ratio: the pull turns the bone by
     * k = stiffness * dt / length of its deviation per step, so k = (2 pi f dt)^2; the drag keeps (1 - drag)^(dt * 60)
     * of the relative velocity per step, which is exp(-2 zeta omega dt) for that ratio. A cone of
     * {@link #BREAST_CONE_DEGREES} about the animated direction bounds a landing's swing; a joint that has its own
     * limit keeps it, and one whose bone or ancestors have a rest rotation gets no cone (its limit space would need it).
     *
     * @return {drag, stiffness, 1 when a cone was set else 0}, or null for a degenerate bone (left as it was)
     */
    @Nullable
    private static float[] breast(SpringJointProto joint, AntiClip.Skeleton skeleton, Quaternionf[] rest,
        SpringJointProto.Builder tuned) {
        var pivots = skeleton.pivots();
        var bone = joint.bone();
        var head = new Vector3f(pivots[3 * bone], pivots[3 * bone + 1], pivots[3 * bone + 2]).div(16f);
        var tail = new Vector3f(joint.tail().getFloat(0), joint.tail().getFloat(1), joint.tail().getFloat(2));
        var axis = tail.sub(head, new Vector3f());
        var length = axis.length();
        if (!(length > 1e-4f)) {
            return null;
        }
        axis.div(length);
        var omegaDt = (float)(2.0 * Math.PI * BREAST_HZ * STEP_SECONDS);
        var stiffness = omegaDt * omegaDt * length / STEP_SECONDS;
        var keep = (float)Math.exp(-2.0 * BREAST_DAMPING_RATIO * omegaDt);
        var drag = 1f - (float)Math.pow(keep, 1.0 / (STEP_SECONDS * DRAG_REFERENCE_HZ));
        var cone = 0f;
        if (joint.limit() == 0 && rest[bone] != null) {
            // The native limit frame is the bone's pose times this rotation, so +Y must end on the rest direction.
            var frame = new Quaternionf().rotationTo(0f, 1f, 0f, axis.x, axis.y, axis.z);
            tuned.setLimit(HumanoidSource.SpringLimit.CONE).clearLimitRotation()
                .addLimitRotation(frame.x, frame.y, frame.z, frame.w)
                .setLimitAngle((float)Math.toRadians(BREAST_CONE_DEGREES)).setLimitYaw(0f);
            cone = 1f;
        }
        return new float[] {drag, stiffness, cone};
    }

    /** Per bone: identity when it and all its ancestors have no rest rotation, else null. */
    static Quaternionf[] restRotations(AntiClip.Skeleton skeleton) {
        var count = skeleton.names().length;
        var out = new Quaternionf[count];
        var state = new byte[count]; // 0 unknown, 1 identity, 2 rotated
        for (var bone = 0; bone < count; bone++) {
            out[bone] = identityChain(bone, skeleton, state) ? new Quaternionf() : null;
        }
        return out;
    }

    private static boolean identityChain(int bone, AntiClip.Skeleton skeleton, byte[] state) {
        if (state[bone] != 0) {
            return state[bone] == 1;
        }
        var r = skeleton.rotations();
        var still = Math.abs(r[3 * bone]) < 1e-6f && Math.abs(r[3 * bone + 1]) < 1e-6f
            && Math.abs(r[3 * bone + 2]) < 1e-6f;
        var parent = skeleton.parents()[bone];
        var identity = still && (parent < 0 || identityChain(parent, skeleton, state));
        state[bone] = (byte)(identity ? 1 : 2);
        return identity;
    }
}
