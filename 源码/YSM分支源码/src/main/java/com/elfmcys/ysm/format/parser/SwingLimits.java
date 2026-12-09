package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringBonesProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringJointProto;
import java.util.Arrays;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix3f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/**
 * Aesthetic swing limits of the gacha style (humanoid.json "gacha_springs", see {@link SpringTune#gachaDefaults}),
 * one-sided and set by where a strand hangs. Runs on the tuned springs (YSM rest space, model units; the model faces
 * -Z) before {@link AntiClip}, whose hem limit leaves these joints alone; a joint with a limit of its own keeps it.
 * <ul>
 * <li><b>Below the hips</b> (strands hung from the torso that reach below the hips: skirts, coat tails, long
 * ribbons): a spherical limit in the plane through the legs' axis (midway between the hip joints) and across it.
 * Toward the axis a strand swings at most {@link #LOWER_IN_FRONT} degrees past its rest direction at the front, so
 * it never goes between the legs, and {@link #LOWER_IN_SIDE} / {@link #LOWER_IN_BACK} at the sides and the back; away
 * from it {@link #LOWER_OUT_FRONT} at the front, a little past a thigh swung forward in a sprint, and
 * {@link #LOWER_OUT_SIDE} at the sides and the back; around the hips {@link #LOWER_ACROSS_FRONT},
 * {@link #LOWER_ACROSS_SIDE} where the thighs swing past and {@link #LOWER_ACROSS_BACK}. Every strand's top joint
 * gets one; the joints below it ({@link #DEEP_SHARE} of the angles, as their limit space turns with the swing above
 * them) only on the strands whose top lies between the hip joints, the front and back panels that could swing in
 * between the legs: on a side strand they would fight the thigh draping it (千咲 1.03's outer skirt shook at 1.5
 * blocks/s after a stop).</li>
 * <li><b>Hair</b> (strands hung from the head or the neck): the top joint gets a cone about an axis tilted away from
 * the face (forward and in toward the head's axis): side locks swing at most {@link #HAIR_FORWARD_SIDE} degrees
 * toward it, so they stay out of the face, and {@link #HAIR_BACK_SIDE} away; back hair swings at most
 * {@link #HAIR_BACK} and front hair {@link #HAIR_FRONT} degrees either way, so neither flips over the head. The joints
 * below are left free: limits that turn with a swinging strand whip its tip round (莉莉's veil flew over her head and
 * 1.8 m off its place).</li>
 * </ul>
 * Between the front, the sides and the back the angles blend by the cosine of the bearing of the strand's top joint
 * about the legs' or the head's vertical axis. A limit bounds the swing about the animated pose and never holds one.
 * Breasts ({@link SpringTune#BREAST_BONE}), sleeves and other strands hung from the arms or the legs are left alone,
 * and so are joints whose bone or one of its ancestors has a rest rotation (their limit space would need it).
 * Measured with the native ReplayClothMetrics (60 fps, recipe defaults on): strands between the legs in 2.0% of the
 * frames on 莉莉 (6.2% without the limits) and 12.3% on 秧秧 (25.5%), no hair over the head or in front of the face on
 * either. Heavy skirts ({@link SpringTune#heavy}) swing within {@link SpringTune#HEAVY_SWING_SHARE} of the angles below
 * the hips.
 */
final class SwingLimits {
    /** Below the hips, degrees past the rest direction toward the legs' axis, away from it and around it. */
    static final float LOWER_IN_FRONT = 5f;
    static final float LOWER_IN_SIDE = 20f;
    static final float LOWER_IN_BACK = 15f;
    static final float LOWER_OUT_FRONT = 65f;
    static final float LOWER_OUT_SIDE = 80f;
    static final float LOWER_ACROSS_FRONT = 30f;
    static final float LOWER_ACROSS_SIDE = 60f;
    static final float LOWER_ACROSS_BACK = 45f;
    /** Share of the angles the joints below a strand's top joint get, below the hips. */
    static final float DEEP_SHARE = 0.6f;
    /** Hair, degrees past the rest direction: side locks toward the face and away from it, back and front hair. */
    static final float HAIR_FORWARD_SIDE = 15f;
    static final float HAIR_BACK_SIDE = 70f;
    static final float HAIR_BACK = 60f;
    static final float HAIR_FRONT = 30f;
    /**
     * A joint whose bone points within this sine of where it must not go gets a cone about its rest direction with the
     * mean of the two angles.
     */
    private static final float MIN_ACROSS = 0.2f;

    private SwingLimits() {}

    /** The springs with the joints' limits (heavy: the model's skirts are heavy); the same when no joint gets one. */
    @Nullable
    static SpringBonesProto apply(@Nullable SpringBonesProto springs, AntiClip.Skeleton skeleton, boolean heavy) {
        if (springs == null || springs.joints().isEmpty()) {
            return springs;
        }
        var names = skeleton.names();
        var named = Arrays.asList(names);
        var head = named.indexOf("Head");
        var allBody = named.indexOf("AllBody");
        var leftLeg = named.indexOf("LeftLeg");
        var rightLeg = named.indexOf("RightLeg");
        var pivots = skeleton.pivots();
        var headAxis = head >= 0 ? pivot(pivots, head) : null;
        var legsAxis = allBody >= 0 && leftLeg >= 0 && rightLeg >= 0
            ? pivot(pivots, leftLeg).add(pivot(pivots, rightLeg)).mul(0.5f) : null;
        var hipsY = allBody >= 0 ? pivots[3 * allBody + 1] / 16f : 0f;
        var hipJoint = legsAxis != null ? Math.abs(pivots[3 * leftLeg] / 16f - legsAxis.x) : 0f;
        var strands = SpringTune.strands(springs, skeleton);
        var rest = SpringTune.restRotations(skeleton);
        var joints = springs.joints();
        var out = springs.toBuilder().clearJoints();
        var hair = 0;
        var lower = 0;
        for (var j = 0; j < joints.size(); j++) {
            var joint = joints.get(j);
            var bone = joint.bone();
            var deep = strands.above()[j] > 0;
            var isHair = !deep && strands.fromHead(j) && headAxis != null;
            var isLower = "torso".equals(strands.hung()[j]) && legsAxis != null && strands.reaches(j, hipsY);
            if (joint.limit() != 0 || rest[bone] == null || !(isHair || isLower)
                || SpringTune.BREAST_BONE.matcher(names[bone]).matches()) {
                out.addJoints(joint);
                continue;
            }
            // The bearing of the strand's top joint about the head's or the legs' vertical axis; front: its cosine to
            // the model's front (-Z).
            var top = pivot(pivots, joints.get(strands.top()[j]).bone());
            var centre = isHair ? headAxis : legsAxis;
            var bearing = new Vector3f(top.x - centre.x, 0f, top.z - centre.z);
            var direction = new Vector3f(joint.tail().getFloat(0), joint.tail().getFloat(1), joint.tail().getFloat(2))
                .sub(pivot(pivots, bone));
            if (!(bearing.length() > 1e-4f) || !(direction.length() > 1e-4f)
                || deep && Math.abs(top.x - centre.x) >= hipJoint) {
                out.addJoints(joint);
                continue;
            }
            bearing.normalize();
            direction.normalize();
            var front = -bearing.z;
            if (isHair) {
                // Where hair must not go: the face, forward and in toward the head's axis (front hair: either way).
                var face = new Vector3f(0f, 0f, -1f).sub(bearing);
                var avoid = face.length() > 1e-3f ? face.normalize() : new Vector3f(0f, 0f, -1f);
                out.addJoints(cone(joint, direction, avoid, blend(front, HAIR_FRONT, HAIR_FORWARD_SIDE, HAIR_BACK),
                    blend(front, HAIR_FRONT, HAIR_BACK_SIDE, HAIR_BACK)));
                hair++;
            } else {
                // Where a strand below the hips must not go: the legs' axis, inward.
                var share = (deep ? DEEP_SHARE : 1f) * (heavy ? SpringTune.HEAVY_SWING_SHARE : 1f);
                out.addJoints(spherical(joint, direction, bearing,
                    share * blend(front, LOWER_IN_FRONT, LOWER_IN_SIDE, LOWER_IN_BACK),
                    share * blend(front, LOWER_OUT_FRONT, LOWER_OUT_SIDE, LOWER_OUT_SIDE),
                    share * blend(front, LOWER_ACROSS_FRONT, LOWER_ACROSS_SIDE, LOWER_ACROSS_BACK)));
                lower++;
            }
        }
        if (hair + lower == 0) {
            return springs;
        }
        System.out.println("[YSM] swing limits: " + hair + " hair strands, " + lower + " joints below the hips");
        return out.build();
    }

    /**
     * A cone of half the two angles (degrees) about the rest direction tilted away from avoid by half their
     * difference: toward avoid the bone swings the half angle less the tilt, away from it the half angle plus the tilt.
     */
    private static SpringJointProto cone(SpringJointProto joint, Vector3f direction, Vector3f avoid, float toward,
        float away) {
        var axis = new Vector3f(direction);
        var across = new Vector3f(avoid).sub(new Vector3f(direction).mul(avoid.dot(direction)));
        if (across.length() > MIN_ACROSS) {
            across.normalize();
            var tilt = Math.toRadians(0.5 * (away - toward));
            axis.mul((float)Math.cos(tilt)).sub(across.mul((float)Math.sin(tilt))).normalize();
        }
        // The native limit frame is the bone's pose times this rotation, so its +Y is the cone's axis at rest.
        var frame = new Quaternionf().rotationTo(0f, 1f, 0f, axis.x, axis.y, axis.z);
        return joint.toBuilder().setLimit(HumanoidSource.SpringLimit.CONE).clearLimitRotation()
            .addLimitRotation(frame.x, frame.y, frame.z, frame.w)
            .setLimitAngle((float)Math.toRadians(0.5 * (toward + away))).setLimitYaw(0f).build();
    }

    /**
     * A spherical limit (native: pitch about the frame's +X toward +Z, then yaw toward +X): pitch in the plane of the
     * rest direction and outward (horizontal, away from the legs' axis) from inward degrees toward the axis to away
     * degrees from it, about a frame tilted outward by half their difference; yaw across that plane up to across
     * degrees either way. A bone pointing along outward gets a cone of the mean of inward and away.
     */
    private static SpringJointProto spherical(SpringJointProto joint, Vector3f direction, Vector3f outward,
        float inward, float away, float across) {
        var radial = new Vector3f(outward).sub(new Vector3f(direction).mul(outward.dot(direction)));
        if (!(radial.length() > MIN_ACROSS)) {
            return cone(joint, direction, new Vector3f(outward).negate(), inward, away);
        }
        radial.normalize();
        var tilt = Math.toRadians(0.5 * (away - inward));
        var cos = (float)Math.cos(tilt);
        var sin = (float)Math.sin(tilt);
        var y = new Vector3f(direction).mul(cos).add(new Vector3f(radial).mul(sin)).normalize();
        var z = new Vector3f(radial).mul(cos).sub(new Vector3f(direction).mul(sin)).normalize();
        var x = new Vector3f(y).cross(z);
        // Columns +X, +Y, +Z: the native limit frame is the bone's pose times this rotation.
        var frame = new Quaternionf().setFromNormalized(new Matrix3f(x, y, z));
        return joint.toBuilder().setLimit(HumanoidSource.SpringLimit.SPHERICAL).clearLimitRotation()
            .addLimitRotation(frame.x, frame.y, frame.z, frame.w)
            .setLimitAngle((float)Math.toRadians(0.5 * (inward + away)))
            .setLimitYaw((float)Math.toRadians(Math.min(across, 90f))).build();
    }

    /** The angle at a bearing whose cosine to the front is front: atFront at 1, atSide at 0, atBack at -1. */
    private static float blend(float front, float atFront, float atSide, float atBack) {
        return front >= 0f ? atSide + (atFront - atSide) * front : atSide + (atBack - atSide) * -front;
    }

    /** A bone's pivot in model units (the skeleton keeps pixels). */
    private static Vector3f pivot(float[] pivots, int bone) {
        return new Vector3f(pivots[3 * bone], pivots[3 * bone + 1], pivots[3 * bone + 2]).div(16f);
    }
}
