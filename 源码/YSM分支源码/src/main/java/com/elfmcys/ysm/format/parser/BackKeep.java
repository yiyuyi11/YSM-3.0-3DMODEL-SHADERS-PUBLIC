package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringBonesProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringChainProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringColliderProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringJointProto;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/**
 * Keeps the strands that hang behind the body (veils, back hair, capes) from swinging round to its front: humanoid.json
 * "back_keep", opt-in. Runs on the finished springs (YSM rest space, model units; the model faces -Z) after
 * {@link AntiClip}, whose body proxy gives the back, and after the cloth islands.
 * <ul>
 * <li><b>Back chains</b>: strands (runs of spring joints down the bone tree, whatever chains the conversion split them
 * into) that hang from the upper torso, the neck or the head (their top joint above the middle between the hips and
 * the shoulders and not on an arm: capes and veils, not skirts or sleeves), reach below the shoulders, and whose rest
 * tails there all lie behind the torso's frontal plane by more than {@link #BEHIND_SHARE} of the back's depth. Both
 * come from the proxy's upper torso bands (those UpBody carries), in the upper torso's frame at rest: the frontal plane
 * through their mean axis, the back surface touching the band that reaches furthest back. Side locks, front hair,
 * breasts ({@link SpringTune#BREAST_BONE}) and every strand with a tail in front of that are left alone.
 * "back_keep_bones" makes the listed bones' joints and the spring joints below them back joints, "back_keep_exclude"
 * leaves them out (it wins).</li>
 * <li><b>Back plane</b>, the only constraint by default: every back joint whose rest tail lies below the shoulders
 * collides with a one-sided plane facing backward, carried by the bone of the band reaching furthest back (the chest
 * that carries the back), which keeps the tail's centre the clearance ("back_keep": true for
 * {@link #DEFAULT_CLEARANCE}, or a number of model units) behind the back surface; where the rest tail lies nearer, its
 * rest distance less {@link #REST_MARGIN}, so the rest pose is never pushed. The plane sits the joint's hit radius in
 * front of that (the native keeps a tail its hit radius off a plane), so a joint just below one without a plane keeps
 * room to reach behind it. Behind the plane the tails swing sideways, backward and toward the back as before; they
 * only cannot cross to the front. Joints above the shoulders move with the head and get no plane.</li>
 * <li><b>Following the animation</b>, optional: "back_keep_stiffness" multiplies the back joints' stiffness and
 * "back_keep_cone" bounds each one without an authored limit to that many degrees about its animated direction.</li>
 * <li><b>Hair gap</b> ("back_keep_hair_gap", model units): a back joint other than hair whose chain keeps a collider a
 * hair joint moves (it yields to that hair, {@link MmdPhysics#oneWayColliders}: a veil over the hair) collides with
 * that collider widened by the gap, or by less where its rest tail and bone lie nearer, less {@link #REST_MARGIN}.
 * Hair: a bone named as hair ({@link HumanoidImport.Layout#HAIR_NAME}) or one below it. The whole-body cloth island
 * ("xpbd_body") turns colliders its joints move into segment pairs at the joints' hit radii, so there the gap does
 * not apply.</li>
 * </ul>
 * Rest distances are the least over the bind pose and the default pose (rest rotations).
 */
final class BackKeep {
    /** Clearance between the back and the back joints' tails for "back_keep": true, model units. */
    static final float DEFAULT_CLEARANCE = 0.02f;
    /** Back strands' rest tails below the shoulders lie this share of the back's depth behind the torso's axis. */
    static final float BEHIND_SHARE = 0.5f;
    /** Rest clearance the planes and widened colliders keep from the rest tails and bones, model units. */
    static final float REST_MARGIN = 0.002f;
    /** Length of a plane collider from its head to its tail (its normal), model units. */
    private static final float NORMAL_LENGTH = 0.1f;
    private static final Matrix4f IDENTITY = new Matrix4f();

    private BackKeep() {}

    /**
     * humanoid.json's back_keep settings: clearance and hair gap in model units, cone in degrees (0: none), stiffness
     * factor, and the listed and excluded bones.
     */
    record Options(float clearance, float coneDegrees, float stiffness, float hairGap, Set<String> bones,
        Set<String> exclude) {
    }

    /**
     * The springs with the back joints' planes, stiffness, cones and hair gaps; the same when no strand hangs behind
     * the back. capsuleNames: the names of springs.body()'s capsules ({@link AntiClip.Report#capsules}).
     */
    @Nullable
    static SpringBonesProto apply(@Nullable SpringBonesProto springs, AntiClip.Skeleton skeleton,
        List<String> capsuleNames, Options options) {
        if (springs == null || springs.joints().isEmpty()) {
            return springs;
        }
        var names = skeleton.names();
        var parents = skeleton.parents();
        var named = Arrays.asList(names);
        var upBody = named.indexOf("UpBody");
        var allBody = named.indexOf("AllBody");
        var leftArm = named.indexOf("LeftArm");
        var rightArm = named.indexOf("RightArm");
        // The proxy's upper torso bands: the frontal plane through their mean axis, the back behind the furthest one.
        var body = springs.body();
        var furthest = -1;
        var back = new Vector3f();
        var axis = 0f;
        var bands = 0;
        for (var k = 0; k < Math.min(body.size(), capsuleNames.size()) && upBody >= 0; k++) {
            var capsule = body.get(k);
            if (!capsuleNames.get(k).startsWith("torso")
                || !HipClothContacts.ancestor(skeleton, upBody, capsule.bone())) {
                continue;
            }
            var center = HipClothContacts.point(capsule.head()).add(HipClothContacts.point(capsule.tail())).mul(0.5f);
            var reach = center.z + Math.max(capsule.radius(), capsule.tailRadius());
            if (furthest < 0 || reach > back.z) {
                furthest = k;
                back.set(center.x, center.y, reach);
            }
            axis += center.z;
            bands++;
        }
        if (bands == 0 || allBody < 0 || leftArm < 0 || rightArm < 0) {
            System.out.println("[YSM] back keep: no upper torso in the body proxy (anti_clip off?), nothing kept");
            return springs;
        }
        var carrier = body.get(furthest).bone();
        axis /= bands;
        var shoulders =
            0.5f * (HipClothContacts.pivot(skeleton, leftArm).y + HipClothContacts.pivot(skeleton, rightArm).y);
        var middle = 0.5f * (HipClothContacts.pivot(skeleton, allBody).y + shoulders);
        var behind = BEHIND_SHARE * (back.z - axis);

        var joints = springs.joints();
        var count = joints.size();
        var jointOf = new int[names.length];
        Arrays.fill(jointOf, -1);
        for (var j = 0; j < count; j++) {
            jointOf[joints.get(j).bone()] = j;
        }
        // Each joint's strand: its top joint, the highest spring joint at or above it.
        var top = new int[count];
        for (var j = 0; j < count; j++) {
            top[j] = j;
            for (var at = parents[joints.get(j).bone()]; at >= 0; at = parents[at]) {
                if (jointOf[at] >= 0) {
                    top[j] = jointOf[at];
                }
            }
        }
        // Per strand (at its top joint): whether it reaches below the shoulders and every tail there lies behind.
        var reaches = new boolean[count];
        var clear = new boolean[count];
        Arrays.fill(clear, true);
        for (var j = 0; j < count; j++) {
            var joint = joints.get(j);
            var tail = HipClothContacts.point(joint.tail());
            if (tail.y < shoulders) {
                reaches[top[j]] = true;
                clear[top[j]] &= tail.z - axis > behind;
            }
            clear[top[j]] &= !SpringTune.BREAST_BONE.matcher(names[joint.bone()]).matches();
        }
        var backJoint = new boolean[count];
        var backJoints = 0;
        for (var j = 0; j < count; j++) {
            var first = joints.get(top[j]).bone();
            var hung = parents[first];
            backJoint[j] = reaches[top[j]] && clear[top[j]] && hung >= 0
                && HipClothContacts.ancestor(skeleton, upBody, hung)
                && !HipClothContacts.ancestor(skeleton, leftArm, hung)
                && !HipClothContacts.ancestor(skeleton, rightArm, hung)
                && HipClothContacts.pivot(skeleton, first).y > middle;
            if (listed(options.exclude(), joints.get(j).bone(), skeleton)) {
                backJoint[j] = false;
            } else if (listed(options.bones(), joints.get(j).bone(), skeleton)) {
                backJoint[j] = true;
            }
            backJoints += backJoint[j] ? 1 : 0;
        }
        if (backJoints == 0) {
            System.out.println("[YSM] back keep: no strand hangs behind the back");
            return springs;
        }

        var rest = defaultPose(skeleton);
        var hair = options.hairGap() > 0f ? hairJoints(springs, skeleton) : new boolean[count];
        // The joint that moves each collider: the nearest spring joint at or above its bone (-1: the skeleton).
        var colliders = springs.colliders();
        var owner = new int[colliders.size()];
        for (var c = 0; c < owner.length; c++) {
            owner[c] = -1;
            for (var at = colliders.get(c).bone(); at >= 0 && owner[c] < 0; at = parents[at]) {
                owner[c] = jointOf[at];
            }
        }
        var outColliders = new ArrayList<>(colliders);
        var chains = new ArrayList<>(springs.chains());
        var chainIndex = new HashMap<SpringChainProto, Integer>();
        for (var c = 0; c < chains.size(); c++) {
            chainIndex.putIfAbsent(chains.get(c), c);
        }
        var planes = new HashMap<Integer, Integer>();
        var widened = new HashMap<Long, Integer>();
        var tops = new TreeSet<String>();
        var planeJoints = 0;
        var nearer = 0;
        var coned = 0;
        var gaps = 0;
        var out = springs.toBuilder().clearJoints();
        for (var j = 0; j < count; j++) {
            var joint = joints.get(j);
            if (!backJoint[j]) {
                out.addJoints(joint);
                continue;
            }
            tops.add(names[joints.get(top[j]).bone()]);
            var tuned = joint.toBuilder();
            if (options.stiffness() != 1f) {
                tuned.setStiffness(joint.stiffness() * options.stiffness());
            }
            if (options.coneDegrees() > 0f && joint.limit() == 0) {
                var direction =
                    HipClothContacts.point(joint.tail()).sub(HipClothContacts.pivot(skeleton, joint.bone()));
                if (direction.lengthSquared() > 1e-12f) {
                    direction.normalize();
                    // The native limit frame is the bone's pose times this rotation, so +Y must end on the rest
                    // direction: the cone turns with the animated one.
                    var frame = new Quaternionf().rotationTo(0f, 1f, 0f, direction.x, direction.y, direction.z);
                    tuned.setLimit(HumanoidSource.SpringLimit.CONE).clearLimitRotation()
                        .addLimitRotation(frame.x, frame.y, frame.z, frame.w)
                        .setLimitAngle((float)Math.toRadians(options.coneDegrees())).setLimitYaw(0f);
                    coned++;
                }
            }
            var chain = springs.chains().get(joint.chain());
            var list = new IntArrayList(chain.colliders());
            var changed = false;
            for (var k = 0; options.hairGap() > 0f && !hair[j] && k < list.size(); k++) {
                var c = list.getInt(k);
                var collider = colliders.get(c);
                if (collider.type() != HumanoidSource.SpringCollider.OUTSIDE || owner[c] < 0 || !hair[owner[c]]
                    || top[owner[c]] == top[j]) {
                    continue;
                }
                var gap = widening(joint, collider, skeleton, rest, options.hairGap());
                if (gap > 0f) {
                    var key = ((long)c << 32) | (Float.floatToIntBits(gap) & 0xFFFFFFFFL);
                    list.set(k, (int)widened.computeIfAbsent(key, ignored -> {
                        outColliders.add(collider.withRadius(collider.radius() + gap));
                        return outColliders.size() - 1;
                    }));
                    changed = true;
                    gaps++;
                }
            }
            if (HipClothContacts.point(joint.tail()).y < shoulders) {
                // The native keeps a tail its hit radius off a plane: the plane sits that far in front of where the
                // tail's centre may come.
                var clearance = Math.min(options.clearance(), restDepth(joint, carrier, back, rest) - REST_MARGIN);
                var offset = clearance - joint.hitRadius();
                list.add((int)planes.computeIfAbsent(Float.floatToIntBits(offset), bits -> {
                    var head = new Vector3f(back.x, back.y, back.z + offset);
                    outColliders.add(SpringColliderProto.newBuilder().setBone(carrier).addHead(head.x, head.y, head.z)
                        .addTail(head.x, head.y, head.z + NORMAL_LENGTH).setType(HumanoidSource.SpringCollider.PLANE)
                        .build());
                    return outColliders.size() - 1;
                }));
                changed = true;
                planeJoints++;
                nearer += clearance < options.clearance() ? 1 : 0;
            }
            if (changed) {
                var collides = chain.toBuilder().clearColliders().addAllColliders(list).build();
                tuned.setChain(chainIndex.computeIfAbsent(collides, key -> {
                    chains.add(key);
                    return chains.size() - 1;
                }));
            }
            out.addJoints(tuned.build());
        }
        System.out.printf(Locale.ROOT,
            "[YSM] back keep: %d strands %s, %d joints; %d below the shoulders behind %d planes on %s, %.3f behind the"
                + " back (%d nearer, at their rest tails)%s%s%s%n",
            tops.size(), tops, backJoints, planeJoints, planes.size(), names[carrier], options.clearance(), nearer,
            options.stiffness() != 1f ? ", stiffness x" + options.stiffness() : "",
            coned > 0 ? ", " + options.coneDegrees() + " degree cones on " + coned + " joints" : "",
            options.hairGap() > 0f ? ", hair gap " + options.hairGap() + " on " + gaps + " joint-collider pairs" : "");
        return out.clearColliders().addAllColliders(outColliders).clearChains().addAllChains(chains).build();
    }

    /** Whether bone or one of its ancestors is listed. */
    private static boolean listed(Set<String> bones, int bone, AntiClip.Skeleton skeleton) {
        if (bones.isEmpty()) {
            return false;
        }
        for (var at = bone; at >= 0; at = skeleton.parents()[at]) {
            if (bones.contains(skeleton.names()[at])) {
                return true;
            }
        }
        return false;
    }

    /** Per joint: whether its bone or an ancestor is named as hair. */
    private static boolean[] hairJoints(SpringBonesProto springs, AntiClip.Skeleton skeleton) {
        var joints = springs.joints();
        var hair = new boolean[joints.size()];
        for (var j = 0; j < hair.length; j++) {
            for (var at = joints.get(j).bone(); at >= 0 && !hair[j]; at = skeleton.parents()[at]) {
                hair[j] = HumanoidImport.Layout.HAIR_NAME.matcher(skeleton.names()[at]).find();
            }
        }
        return hair;
    }

    /**
     * How far the joint's rest tail lies behind back along +Z as carrier carries the plane, least over the bind and the
     * default pose.
     */
    private static float restDepth(SpringJointProto joint, int carrier, Vector3f back, Matrix4f[] rest) {
        var tail = HipClothContacts.point(joint.tail());
        var posed = rest[joint.bone()].transformPosition(new Vector3f(tail));
        var origin = rest[carrier].transformPosition(new Vector3f(back));
        var normal = rest[carrier].transformDirection(new Vector3f(0f, 0f, 1f)).normalize();
        return Math.min(tail.z - back.z, posed.sub(origin).dot(normal));
    }

    /**
     * How much wider, at most limit, the collider may get for the joint while its rest tail, and its bone where the
     * native tests the bone (head outside the collider), stay {@link #REST_MARGIN} clear in the bind and the default
     * pose; not positive when it may not.
     */
    private static float widening(SpringJointProto joint, SpringColliderProto collider, AntiClip.Skeleton skeleton,
        Matrix4f[] rest, float limit) {
        var gap = limit;
        for (var iteration = 0; iteration < 3; iteration++) {
            var before = gap;
            for (var pose = 0; pose < 2; pose++) {
                var carried = pose == 0 ? IDENTITY : rest[collider.bone()];
                var moved = pose == 0 ? IDENTITY : rest[joint.bone()];
                var a = carried.transformPosition(HipClothContacts.point(collider.head()));
                var b = carried.transformPosition(HipClothContacts.point(collider.tail()));
                var head = moved.transformPosition(HipClothContacts.pivot(skeleton, joint.bone()));
                var tail = moved.transformPosition(HipClothContacts.point(joint.tail()));
                var reach = collider.radius() + joint.hitRadius();
                gap = Math.min(gap, AntiClip.distanceToSegment(tail, a, b) - reach - REST_MARGIN);
                if (AntiClip.distanceToSegment(head, a, b) >= reach + gap) {
                    var from = new Vector3f(head).lerp(tail, 0.05f);
                    gap = Math.min(gap, AntiClip.segmentDistance(from, tail, a, b) - reach - REST_MARGIN);
                }
            }
            if (gap == before) {
                break;
            }
        }
        return gap;
    }

    /** Bone matrices of the default pose: T(pivot) Rz Ry Rx T(-pivot), parent first, as the native pose stack does. */
    private static Matrix4f[] defaultPose(AntiClip.Skeleton skeleton) {
        var out = new Matrix4f[skeleton.names().length];
        for (var bone = 0; bone < out.length; bone++) {
            defaultPose(bone, skeleton, out);
        }
        return out;
    }

    private static Matrix4f defaultPose(int bone, AntiClip.Skeleton skeleton, Matrix4f[] out) {
        if (out[bone] == null) {
            var parent = skeleton.parents()[bone];
            var p = HipClothContacts.pivot(skeleton, bone);
            var r = skeleton.rotations();
            out[bone] = (parent >= 0 ? new Matrix4f(defaultPose(parent, skeleton, out)) : new Matrix4f()).translate(p)
                .rotateZ(r[3 * bone + 2]).rotateY(r[3 * bone + 1]).rotateX(r[3 * bone]).translate(-p.x, -p.y, -p.z);
        }
        return out[bone];
    }
}
