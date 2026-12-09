package com.elfmcys.ysm.format.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.elfmcys.ysm.proto.mixel.asset.model.data.BodyCapsuleProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringBonesProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringChainProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringColliderProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringJointProto;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

class BackKeepTest {
    /**
     * Hips at 1.0, shoulders at 1.4 (blocks; the model faces -Z). A veil of three joints and a back hair hang from the
     * head behind the back, a cape from the chest; a side lock, front hair, a breast, a short hair above the shoulders,
     * a skirt hung from the waist and a sleeve on the left arm do not count.
     */
    private static final String[] NAMES = {"Root", "AllBody", "UpBody", "Chest", "Arm", "LeftArm", "RightArm",
        "AllHead", "Head", "Veil_1", "Veil_2", "Veil_3", "SideLock", "FrontHair", "左胸", "Skirt", "Cape", "ShortHair",
        "Hair_1", "Sleeve"};
    private static final int[] PARENTS = {-1, 0, 1, 2, 3, 4, 4, 3, 7, 8, 9, 10, 8, 8, 3, 2, 3, 8, 8, 5};
    private static final float[][] PIVOTS = {{0f, 0f, 0f}, {0f, 1f, 0f}, {0f, 1f, 0f}, {0f, 1.2f, 0f},
        {0f, 1.4f, 0f}, {-0.15f, 1.4f, 0f}, {0.15f, 1.4f, 0f}, {0f, 1.45f, 0f}, {0f, 1.5f, 0f}, {0f, 1.6f, 0.08f},
        {0f, 1.35f, 0.2f}, {0f, 1.1f, 0.22f}, {0.1f, 1.5f, 0f}, {0f, 1.55f, -0.1f}, {-0.06f, 1.3f, -0.08f},
        {0f, 1.05f, 0.12f}, {0f, 1.38f, 0.12f}, {0f, 1.6f, 0.1f}, {0.05f, 1.55f, 0.12f}, {-0.2f, 1.35f, 0.05f}};
    /** Joint bones, their rest tails and hit radii. */
    private static final int[] JOINT_BONES = {9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19};
    private static final float[][] TAILS = {{0f, 1.35f, 0.2f}, {0f, 1.1f, 0.22f}, {0f, 0.85f, 0.24f},
        {0.15f, 1.3f, 0.02f}, {0f, 1.3f, -0.15f}, {-0.06f, 1.28f, -0.14f}, {0f, 0.8f, 0.2f}, {0f, 1.1f, 0.2f},
        {0f, 1.5f, 0.15f}, {0.05f, 1.3f, 0.16f}, {-0.2f, 1.1f, 0.15f}};
    private static final float[] HITS = {0.02f, 0.02f, 0.02f, 0.01f, 0.01f, 0f, 0.01f, 0.01f, 0.01f, 0.04f, 0.01f};
    private static final int VEIL_1 = 0;
    private static final int VEIL_2 = 1;
    private static final int VEIL_3 = 2;
    private static final int CAPE = 7;
    private static final int HAIR = 9;
    private static final int SLEEVE = 10;
    /** The torso proxy: hips (not UpBody's), the waist on UpBody, the chest reaching furthest back, the head. */
    private static final List<String> CAPSULES = List.of("torso0", "torso1", "torso2", "head");
    private static final float BACK = 0.11f;
    private static final float CLEARANCE = 0.02f;
    private static final BackKeep.Options DEFAULTS =
        new BackKeep.Options(CLEARANCE, 0f, 1f, 0f, Set.of(), Set.of());

    private static AntiClip.Skeleton skeleton(float leftArmPitch) {
        var pivots = new float[3 * NAMES.length];
        for (var bone = 0; bone < NAMES.length; bone++) {
            for (var axis = 0; axis < 3; axis++) {
                pivots[3 * bone + axis] = 16f * PIVOTS[bone][axis];
            }
        }
        var rotations = new float[3 * NAMES.length];
        rotations[3 * 5] = leftArmPitch;
        return new AntiClip.Skeleton(NAMES, PARENTS, pivots, rotations);
    }

    private static BodyCapsuleProto capsule(int bone, float x0, float x1, float y, float z, float radius) {
        return BodyCapsuleProto.newBuilder().setBone(bone).addHead(x0, y, z).addTail(x1, y, z).setRadius(radius)
            .setTailRadius(radius).build();
    }

    /**
     * Chain 0 has no colliders; chain 1, the first two veil joints', has the back hair's capsule (collider 0): the veil
     * yields to the hair under it.
     */
    private static SpringBonesProto springs() {
        var out = SpringBonesProto.newBuilder().addChains(SpringChainProto.newBuilder().build())
            .addChains(SpringChainProto.newBuilder().addColliders(0).build())
            .addColliders(SpringColliderProto.newBuilder().setBone(18).addHead(0.05f, 1.55f, 0.12f)
                .addTail(0.05f, 1.3f, 0.16f).setRadius(0.02f).build())
            .addBody(capsule(1, -0.05f, 0.05f, 1.05f, 0.02f, 0.12f)).addBody(capsule(2, -0.05f, 0.05f, 1.15f, 0f, 0.1f))
            .addBody(capsule(3, -0.04f, 0.04f, 1.3f, 0.01f, 0.1f)).addBody(capsule(8, 0f, 0f, 1.6f, 0f, 0.1f));
        for (var j = 0; j < JOINT_BONES.length; j++) {
            out.addJoints(SpringJointProto.newBuilder().setBone(JOINT_BONES[j]).addTail(TAILS[j][0], TAILS[j][1],
                TAILS[j][2]).setHitRadius(HITS[j]).setStiffness(1f).setDrag(0.4f).setGravityPower(1f)
                .addGravityDir(0f, -1f, 0f).setChain(j < 2 ? 1 : 0).build());
        }
        return out.build();
    }

    /** The plane collider in the joint's chain, or null. */
    private static SpringColliderProto plane(SpringBonesProto springs, int joint) {
        SpringColliderProto found = null;
        for (var c : springs.chains().get(springs.joints().get(joint).chain()).colliders()) {
            var collider = springs.colliders().get(c);
            if (collider.type() == HumanoidSource.SpringCollider.PLANE) {
                assertNull(found, "one plane per joint");
                found = collider;
            }
        }
        return found;
    }

    private static Vector3f point(it.unimi.dsi.fastutil.floats.FloatList xyz) {
        return new Vector3f(xyz.getFloat(0), xyz.getFloat(1), xyz.getFloat(2));
    }

    /** How far the tail lies on the plane's normal side, both as the given matrices carry them. */
    private static float side(SpringColliderProto plane, Matrix4f planePose, Vector3f tail, Matrix4f tailPose) {
        var head = planePose.transformPosition(point(plane.head()));
        var normal = planePose.transformPosition(point(plane.tail())).sub(head).normalize();
        return tailPose.transformPosition(new Vector3f(tail)).sub(head).dot(normal);
    }

    private static Vector3f tail(int joint) {
        return new Vector3f(TAILS[joint][0], TAILS[joint][1], TAILS[joint][2]);
    }

    @Test
    void onlyStrandsHangingBehindTheBackBelowTheShouldersGetAPlane() {
        var kept = BackKeep.apply(springs(), skeleton(0f), CAPSULES, DEFAULTS);
        for (var j = 0; j < JOINT_BONES.length; j++) {
            var expected = j == VEIL_1 || j == VEIL_2 || j == VEIL_3 || j == CAPE || j == HAIR;
            assertEquals(expected, plane(kept, j) != null, NAMES[JOINT_BONES[j]]);
            // The plane is the only constraint by default: no cone, no stiffness change.
            assertEquals(0, kept.joints().get(j).limit(), NAMES[JOINT_BONES[j]]);
            assertEquals(1f, kept.joints().get(j).stiffness(), NAMES[JOINT_BONES[j]]);
        }
        // Left alone: the side lock, front hair, breast, skirt, short hair and sleeve keep their chain.
        for (var j : new int[] {3, 4, 5, 6, 8, SLEEVE}) {
            assertEquals(0, kept.joints().get(j).chain(), NAMES[JOINT_BONES[j]]);
        }
    }

    @Test
    void planesKeepTheTailCentresTheClearanceBehindTheBackButNeverPushTheRestPose() {
        // 6 cm: the veil and the cape rest further behind, the back hair (5 cm behind) nearer.
        var clearance = 0.06f;
        var kept = BackKeep.apply(springs(), skeleton(0f), CAPSULES,
            new BackKeep.Options(clearance, 0f, 1f, 0f, Set.of(), Set.of()));
        var identity = new Matrix4f();
        for (var j : new int[] {VEIL_1, VEIL_2, VEIL_3, CAPE, HAIR}) {
            var plane = plane(kept, j);
            assertEquals(3, plane.bone(), "carried by the chest, whose band reaches furthest back");
            var normal = point(plane.tail()).sub(point(plane.head())).normalize();
            assertEquals(1f, normal.z, 1e-6f);
            // The native keeps the tail its hit radius off the plane: the rest tail is clear by the margin.
            assertTrue(side(plane, identity, tail(j), identity) >= HITS[j] + BackKeep.REST_MARGIN - 1e-6f,
                NAMES[JOINT_BONES[j]]);
            // Where the tail's centre may come: the clearance behind the back, or nearer for the back hair.
            var limit = plane.head().getFloat(2) + HITS[j];
            assertEquals(j == HAIR ? TAILS[HAIR][2] - BackKeep.REST_MARGIN : BACK + clearance, limit, 1e-6f,
                NAMES[JOINT_BONES[j]]);
        }
        // One plane per hit radius: the veil's joints share theirs, and the first two their new chain.
        assertEquals(plane(kept, VEIL_1), plane(kept, VEIL_3));
        assertEquals(kept.joints().get(VEIL_1).chain(), kept.joints().get(VEIL_2).chain());
        // The veil's first two joints keep their own collider (the hair's) beside the plane.
        var chain = kept.chains().get(kept.joints().get(VEIL_1).chain()).colliders();
        assertEquals(2, chain.size());
        assertEquals(0, chain.getInt(0));
    }

    @Test
    void listedBonesJoinOrLeaveAndTheDefaultPoseIsKeptToo() {
        // The left arm's rest rotation pitches the sleeve forward, in front of the back: its plane goes in front of it.
        var pitch = 0.5f;
        var kept = BackKeep.apply(springs(), skeleton(pitch), CAPSULES,
            new BackKeep.Options(CLEARANCE, 0f, 1f, 0f, Set.of("Sleeve"), Set.of("Cape")));
        assertNull(plane(kept, CAPE));
        var plane = plane(kept, SLEEVE);
        assertNotNull(plane);
        var arm = new Vector3f(PIVOTS[5][0], PIVOTS[5][1], PIVOTS[5][2]);
        var posed = new Matrix4f().translate(arm).rotateX(pitch).translate(-arm.x, -arm.y, -arm.z);
        var identity = new Matrix4f();
        assertTrue(side(plane, identity, tail(SLEEVE), posed) >= HITS[SLEEVE] + BackKeep.REST_MARGIN - 1e-5f);
        assertTrue(side(plane, identity, tail(SLEEVE), identity) >= HITS[SLEEVE] + BackKeep.REST_MARGIN - 1e-5f);
        assertTrue(plane.head().getFloat(2) < 0f, "the default pose put the sleeve's tail in front of the back");
    }

    @Test
    void theConeAndTheStiffnessAreOptional() {
        var authored = springs().toBuilder().clearJoints();
        for (var joint : springs().joints()) {
            authored.addJoints(joint.bone() == 11 ? joint.toBuilder().setLimit(2).setLimitAngle(0.3f).build() : joint);
        }
        var kept = BackKeep.apply(authored.build(), skeleton(0f), CAPSULES,
            new BackKeep.Options(CLEARANCE, 30f, 2f, 0f, Set.of(), Set.of()));
        for (var j = 0; j < JOINT_BONES.length; j++) {
            var joint = kept.joints().get(j);
            var back = j == VEIL_1 || j == VEIL_2 || j == VEIL_3 || j == CAPE || j == HAIR;
            assertEquals(back ? 2f : 1f, joint.stiffness(), NAMES[JOINT_BONES[j]]);
            if (j == VEIL_3) {
                assertEquals(2, joint.limit(), "an authored limit stays");
                continue;
            }
            assertEquals(back ? HumanoidSource.SpringLimit.CONE : 0, joint.limit(), NAMES[JOINT_BONES[j]]);
            if (back) {
                assertEquals((float)Math.toRadians(30.0), joint.limitAngle(), 1e-6f);
                var rotation = joint.limitRotation();
                var axis = new Quaternionf(rotation.getFloat(0), rotation.getFloat(1), rotation.getFloat(2),
                    rotation.getFloat(3)).transform(new Vector3f(0f, 1f, 0f));
                var pivot = PIVOTS[JOINT_BONES[j]];
                var rest = tail(j).sub(pivot[0], pivot[1], pivot[2]).normalize();
                assertTrue(axis.distance(rest) < 1e-5f, "the cone is about the rest direction");
            }
        }
    }

    @Test
    void aVeilYieldingToTheHairKeepsTheGapWhereItsRestPoseAllows() {
        var gap = 0.05f;
        var kept = BackKeep.apply(springs(), skeleton(0f), CAPSULES,
            new BackKeep.Options(CLEARANCE, 0f, 1f, gap, Set.of(), Set.of()));
        var original = springs().colliders().get(0);
        var a = point(original.head());
        var b = point(original.tail());
        var widths = new float[2];
        for (var j : new int[] {VEIL_1, VEIL_2}) {
            var c = kept.chains().get(kept.joints().get(j).chain()).colliders().getInt(0);
            var collider = kept.colliders().get(c);
            assertEquals(18, collider.bone());
            assertTrue(collider.radius() > original.radius() && collider.radius() <= original.radius() + gap + 1e-6f);
            widths[j] = collider.radius() - original.radius();
            // The rest tail stays clear, and so does the bone, whose head is clear of the widened capsule.
            var head = new Vector3f(PIVOTS[JOINT_BONES[j]][0], PIVOTS[JOINT_BONES[j]][1], PIVOTS[JOINT_BONES[j]][2]);
            var reach = collider.radius() + HITS[j];
            assertTrue(AntiClip.distanceToSegment(tail(j), a, b) - reach >= BackKeep.REST_MARGIN - 1e-5f);
            if (AntiClip.distanceToSegment(head, a, b) >= reach) {
                assertTrue(AntiClip.segmentDistance(new Vector3f(head).lerp(tail(j), 0.05f), tail(j), a, b) - reach
                    >= BackKeep.REST_MARGIN - 1e-5f);
            }
        }
        // The veil's second joint hangs far below the hair: the whole gap; its first rests near the hair: less.
        assertEquals(gap, widths[VEIL_2], 1e-6f);
        assertTrue(widths[VEIL_1] < gap);
        // The original collider stays for everyone else.
        assertEquals(original, kept.colliders().get(0));
    }

    @Test
    void nothingChangesWithoutATorsoProxyOrAStrandBehindTheBack() {
        var springs = springs();
        assertSame(springs, BackKeep.apply(springs, skeleton(0f), List.of(), DEFAULTS));
        var front = springs.toBuilder().clearJoints();
        for (var j : new int[] {3, 4, 5, 6, 8}) {
            front.addJoints(springs.joints().get(j));
        }
        var none = front.build();
        assertSame(none, BackKeep.apply(none, skeleton(0f), CAPSULES, DEFAULTS));
    }

    @Test
    void humanoidJsonKeysAreOptIn() throws IOException {
        var source = new HumanoidSource();
        source.addNode("Veil_1", -1, 0f, 0f, 0f);
        source.addNode("Cape", -1, 0f, 0f, 0f);
        assertTrue(!source.backKeep && source.backKeepCone == 0f && source.backKeepStiffness == 1f
            && source.backKeepHairGap == 0f);
        HumanoidMapping.applyOverride(source, json("{\"back_keep\": true}"));
        assertTrue(source.backKeep);
        assertEquals(BackKeep.DEFAULT_CLEARANCE, source.backKeepClearance);
        HumanoidMapping.applyOverride(source, json("{\"back_keep\": 0.03, \"back_keep_cone\": 25, "
            + "\"back_keep_stiffness\": 1.5, \"back_keep_hair_gap\": 0.01, \"back_keep_bones\": [\"Veil_1\"], "
            + "\"back_keep_exclude\": [\"Cape\"]}"));
        assertEquals(0.03f, source.backKeepClearance);
        assertEquals(25f, source.backKeepCone);
        assertEquals(1.5f, source.backKeepStiffness);
        assertEquals(0.01f, source.backKeepHairGap);
        assertEquals(Set.of("Veil_1"), source.backKeepBones);
        assertEquals(Set.of("Cape"), source.backKeepExclude);
        HumanoidMapping.applyOverride(source, json("{\"back_keep\": false}"));
        assertTrue(!source.backKeep);
        assertThrows(IOException.class, () -> HumanoidMapping.applyOverride(source, json("{\"back_keep\": \"on\"}")));
        assertThrows(IOException.class, () -> HumanoidMapping.applyOverride(source, json("{\"back_keep\": 1}")));
        assertThrows(IOException.class,
            () -> HumanoidMapping.applyOverride(source, json("{\"back_keep_bones\": [\"Nope\"]}")));
    }

    private static ByteBuffer json(String text) {
        return ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
    }
}
