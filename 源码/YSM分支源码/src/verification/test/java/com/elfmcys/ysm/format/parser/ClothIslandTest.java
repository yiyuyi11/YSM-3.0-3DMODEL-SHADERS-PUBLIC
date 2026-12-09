package com.elfmcys.ysm.format.parser;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.elfmcys.ysm.proto.mixel.asset.model.data.BodyCapsuleProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringBonesProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringChainProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringColliderProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringJointProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringLinkProto;
import it.unimi.dsi.fastutil.ints.IntList;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ClothIslandTest {
    private static final String[] NAMES = {"AllBody", "DownBody", "LeftLeg", "RightLeg", "Head", "スカート_0_1",
        "スカート_1_1", "スカート_2_1", "头纱尾_1", "头纱尾_2", "头纱尾_3", "hair_1", "hair_2", "hair_3"};
    private static final int[] PARENTS = {-1, 0, 1, 1, 0, 1, 5, 6, 4, 8, 9, 4, 11, 12};

    /**
     * Hips (AllBody and DownBody) 1 block up, legs 0.1 to either side, facing -Z. Three strips of three 0.15 bones
     * hang behind: the skirt (bones 5-7) at z 0.1 from the hips down, the veil (8-10) at z 0.25 and a hair strand
     * (11-13) whose four points lie at the given depths z.
     */
    private record Rig(AntiClip.Skeleton skeleton, float[][] points) {
        static Rig of(float... hair) {
            var points = new float[14][];
            var pivots = new float[3 * NAMES.length];
            setPivot(pivots, 0, 0f, 1f, 0f);
            setPivot(pivots, 1, 0f, 1f, 0f);
            setPivot(pivots, 2, -0.1f, 0.95f, 0f);
            setPivot(pivots, 3, 0.1f, 0.95f, 0f);
            setPivot(pivots, 4, 0f, 1.75f, 0f);
            for (int k = 0; k < 4; k++) {
                points[k] = new float[] {0.05f, 1f - 0.15f * k, 0.1f};
                points[4 + k] = new float[] {0.05f, 1.05f - 0.15f * k, 0.25f};
                points[8 + k] = new float[] {0.02f, 1f - 0.15f * k, hair[k]};
            }
            for (int k = 0; k < 3; k++) {
                setPivot(pivots, 5 + k, points[k]);
                setPivot(pivots, 8 + k, points[4 + k]);
                setPivot(pivots, 11 + k, points[8 + k]);
            }
            return new Rig(new AntiClip.Skeleton(NAMES, PARENTS, pivots, new float[3 * NAMES.length]), points);
        }

        private static void setPivot(float[] pivots, int bone, float... point) {
            for (int axis = 0; axis < 3; axis++)
                pivots[3 * bone + axis] = 16f * point[axis];
        }

        /** One joint per bone toward the next point of its strip, radius 0.02, a chain each. */
        SpringBonesProto springs() {
            var out = SpringBonesProto.newBuilder();
            for (int bone = 5; bone <= 13; bone++) {
                var strip = (bone - 5) / 3;
                var tail = points[4 * strip + (bone - 5) % 3 + 1];
                out.addChains(SpringChainProto.newBuilder().build());
                out.addJoints(SpringJointProto.newBuilder().setBone(bone).addTail(tail).setHitRadius(0.02f)
                    .setStiffness(1f).setDrag(0.4f).setGravityPower(1f).addGravityDir(0f, -1f, 0f)
                    .setChain(bone - 5).build());
            }
            return out.build();
        }
    }

    /** Whether a pair joins the strip whose first bone is first with the one whose first bone is second. */
    private static boolean paired(SpringBonesProto springs, int first, int second) {
        for (var pair : springs.clothPairs()) {
            var a = 5 + (pair.a() - 5) / 3 * 3;
            var b = 5 + (pair.b() - 5) / 3 * 3;
            if ((a == first && b == second) || (a == second && b == first))
                return true;
        }
        return false;
    }

    /** A skeleton built bone by bone (pivots in model units) with spring joints, each with its own chain. */
    private static final class Model {
        private final List<String> names = new ArrayList<>();
        private final List<Integer> parents = new ArrayList<>();
        private final List<float[]> pivots = new ArrayList<>();
        private final SpringBonesProto.Builder springs = SpringBonesProto.newBuilder();
        private int chains;
        private int colliders;

        int bone(String name, int parent, float x, float y, float z) {
            names.add(name);
            parents.add(parent);
            pivots.add(new float[] {x, y, z});
            return names.size() - 1;
        }

        /** A joint on the bone toward the tail point, hit radius 0.02, whose own chain lists the colliders. */
        void joint(int bone, float x, float y, float z, int... colliders) {
            springs.addChains(SpringChainProto.newBuilder().addColliders(colliders).build());
            springs.addJoints(SpringJointProto.newBuilder().setBone(bone).addTail(x, y, z).setHitRadius(0.02f)
                .setStiffness(1f).setDrag(0.4f).setGravityPower(1f).addGravityDir(0f, -1f, 0f).setChain(chains++)
                .build());
        }

        /** A collider carried by the bone from its pivot to the point. */
        int collider(int bone, float radius, float x, float y, float z) {
            springs.addColliders(SpringColliderProto.newBuilder().setBone(bone).addHead(pivots.get(bone))
                .addTail(x, y, z).setRadius(radius).build());
            return colliders++;
        }

        SpringBonesProto.Builder springs() {
            return springs;
        }

        AntiClip.Skeleton skeleton() {
            var count = names.size();
            var parentArray = new int[count];
            var pivotArray = new float[3 * count];
            for (int bone = 0; bone < count; bone++) {
                parentArray[bone] = parents.get(bone);
                for (int axis = 0; axis < 3; axis++)
                    pivotArray[3 * bone + axis] = 16f * pivots.get(bone)[axis];
            }
            return new AntiClip.Skeleton(names.toArray(String[]::new), parentArray, pivotArray, new float[3 * count]);
        }
    }

    /** The joint on the bone. */
    private static SpringJointProto joint(SpringBonesProto springs, int bone) {
        for (var joint : springs.joints())
            if (joint.bone() == bone)
                return joint;
        throw new AssertionError("no joint on bone " + bone);
    }

    /** The colliders the chain of the joint on the bone lists. */
    private static IntList chainColliders(SpringBonesProto springs, int bone) {
        return springs.chains().get(joint(springs, bone).chain()).colliders();
    }

    /** The contact distance of the pair of the two bones' segments, or -1 when they do not touch. */
    private static float pairDistance(SpringBonesProto springs, int a, int b) {
        for (var pair : springs.clothPairs())
            if ((pair.a() == a && pair.b() == b) || (pair.a() == b && pair.b() == a))
                return pair.distance();
        return -1f;
    }

    @Test
    void theVeilAndAStrandOutsideTheSkirtLieALayerAboveItAndOutwardPointsAwayFromTheLegs() {
        var rig = Rig.of(0.15f, 0.17f, 0.19f, 0.21f);
        var springs = ClothIsland.apply(rig.springs(), rig.skeleton(), new int[0]);
        for (var joint : springs.joints()) {
            assertEquals(joint.bone() <= 7 ? 1 : 2, joint.clothLayer(), NAMES[joint.bone()]);
            assertEquals(3, joint.clothOutward().size());
            assertEquals(0f, joint.clothOutward().getFloat(1));
            assertTrue(joint.clothOutward().getFloat(2) > 0.85f, "outward points back, away from the legs");
        }
        // The skirt's first bone: from (0.05, 1, 0.1) to (0.05, 0.85, 0.1), the legs' centre line at x = z = 0.
        var skirt = springs.joints().get(0).clothOutward();
        assertEquals(0.05f / (float)Math.hypot(0.05f, 0.1f), skirt.getFloat(0), 1e-5f);
        assertEquals(0.1f / (float)Math.hypot(0.05f, 0.1f), skirt.getFloat(2), 1e-5f);
        // Skirt and veil, skirt and hair touch (cloth and headwear); veil and hair, both headwear, do not.
        assertTrue(paired(springs, 5, 8));
        assertTrue(paired(springs, 5, 11));
        assertFalse(paired(springs, 8, 11));
        for (var pair : springs.clothPairs())
            assertTrue(pair.distance() <= 0.04f + 1e-6f && pair.distance() >= 0.004f);
    }

    @Test
    void aStrandCrossingTheSkirtAtRestLeavesItsPairsWithTheSkirtOut() {
        // Well inside the skirt (z 0.1) at the top, outside it below: more than CROSS_DEPTH on both sides where
        // their bones come closest.
        var rig = Rig.of(0f, 0.07f, 0.14f, 0.21f);
        var springs = ClothIsland.apply(rig.springs(), rig.skeleton(), new int[0]);
        assertFalse(paired(springs, 5, 11));
        assertTrue(paired(springs, 5, 8), "the veil still stays outside the skirt");
        for (var joint : springs.joints()) {
            if (joint.bone() <= 7)
                assertEquals(1, joint.clothLayer());
            else if (joint.bone() <= 10)
                assertEquals(2, joint.clothLayer());
        }
    }

    @Test
    void everyJointButTheBreastsAndThoseBelowThemJoinsAndTheHeadsPartsGoAroundTheHead() {
        var model = new Model();
        var root = model.bone("root", -1, 0f, 0f, 0f);
        var hips = model.bone("DownBody", root, 0f, 1f, 0f);
        model.bone("LeftLeg", hips, -0.1f, 0.95f, 0f);
        model.bone("RightLeg", hips, 0.1f, 0.95f, 0f);
        var chest = model.bone("UpBody", root, 0f, 1.1f, 0f);
        var head = model.bone("Head", chest, 0f, 1.6f, 0f);
        var breast = model.bone("左胸上", chest, 0.08f, 1.35f, -0.08f);
        var breastTip = model.bone("左胸上2", breast, 0.08f, 1.3f, -0.12f);
        var tassel = model.bone("tassel", breastTip, 0.08f, 1.25f, -0.13f);
        var hair = model.bone("hair_1", head, 0.05f, 1.7f, -0.05f);
        var skirt = model.bone("skirt_1", hips, 0.15f, 1f, 0.05f);
        model.joint(breast, 0.08f, 1.3f, -0.12f);
        model.joint(breastTip, 0.08f, 1.25f, -0.13f);
        model.joint(tassel, 0.08f, 1.15f, -0.13f);
        model.joint(hair, 0.05f, 1.55f, -0.05f);
        model.joint(skirt, 0.15f, 0.85f, 0.05f);
        // The head's proxy capsule: its centre lies 0.05 ahead of the hips' axis.
        model.springs().addBody(BodyCapsuleProto.newBuilder().setBone(head).addHead(0f, 1.65f, -0.05f)
            .addTail(0f, 1.75f, -0.05f).setRadius(0.1f).setTailRadius(0.1f).build());
        var springs = ClothIsland.apply(model.springs().build(), model.skeleton(), new int[0]);
        for (var bone : new int[] {breast, breastTip, tassel}) {
            assertEquals(0, joint(springs, bone).clothGroup(), "the breast and the joints below it stay out");
            assertEquals(0, joint(springs, bone).clothLayer());
            assertEquals(0, joint(springs, bone).clothOutward().size());
        }
        assertEquals(1, joint(springs, hair).clothGroup(), "the head carries the hair");
        assertEquals(2, joint(springs, skirt).clothGroup());
        assertEquals(1, joint(springs, skirt).clothLayer());
        // The hair at x 0.05 beside the head's centre (x 0, z -0.05): straight out to the side, where the hips' axis
        // (x 0, z 0) would put it 45 degrees to the front.
        var outward = joint(springs, hair).clothOutward();
        assertEquals(1f, outward.getFloat(0), 1e-5f);
        assertEquals(0f, outward.getFloat(2), 1e-5f);
    }

    @Test
    void aColliderTheIslandMovesBecomesASegmentPairAndLeavesTheIslandJointsChain() {
        var model = new Model();
        var root = model.bone("root", -1, 0f, 0f, 0f);
        var hips = model.bone("DownBody", root, 0f, 1f, 0f);
        var chest = model.bone("UpBody", root, 0f, 1.1f, 0f);
        var head = model.bone("Head", chest, 0f, 1.6f, 0f);
        var hair1 = model.bone("hair_1", head, 0.1f, 1.6f, 0.05f);
        var hair2 = model.bone("hair_2", hair1, 0.1f, 1.45f, 0.05f);
        var veil1 = model.bone("veil_1", head, 0.1f, 1.6f, 0.12f);
        var veil2 = model.bone("veil_2", veil1, 0.1f, 1.45f, 0.12f);
        var breast = model.bone("左胸上", chest, 0.08f, 1.35f, -0.08f);
        var onVeil = model.collider(veil1, 0.05f, 0.1f, 1.45f, 0.12f);
        var onHair = model.collider(hair2, 0.015f, 0.1f, 1.3f, 0.05f);
        var onHead = model.collider(head, 0.09f, 0f, 1.7f, 0f);
        model.joint(hair1, 0.1f, 1.45f, 0.05f, onVeil, onHead, onHair);
        model.joint(hair2, 0.1f, 1.3f, 0.05f, onVeil);
        model.joint(veil1, 0.1f, 1.45f, 0.12f);
        model.joint(veil2, 0.1f, 1.3f, 0.12f, onHair);
        model.joint(breast, 0.08f, 1.3f, -0.12f, onHair, onHead);
        var springs = ClothIsland.apply(model.springs().build(), model.skeleton(),
            new int[] {hair2, veil2, breast, hair1, hips, veil1});
        // Parallel bones 0.07 apart: their hit radii (0.02 each), not the veil's body (0.05), which reaches the hair.
        assertEquals(0.04f, pairDistance(springs, hair1, veil1), 1e-6f);
        assertEquals(0.04f, pairDistance(springs, hair2, veil1), 1e-6f);
        assertEquals(0.04f, pairDistance(springs, veil2, hair2), 1e-6f, "one direction is enough");
        assertEquals(3, springs.clothPairs().size(), "hair_1 carries its own swing's collider on hair_2: no pair");
        assertArrayEquals(new int[] {onHead}, chainColliders(springs, hair1).toIntArray(),
            "the head's collider stays a collider");
        assertArrayEquals(new int[0], chainColliders(springs, hair2).toIntArray());
        assertArrayEquals(new int[0], chainColliders(springs, veil2).toIntArray());
        assertArrayEquals(new int[] {onHair, onHead}, chainColliders(springs, breast).toIntArray(),
            "outside the island: unchanged");
        // The model's own joint between two island strips links them; one with a breast or the skeleton does not.
        assertEquals(1, springs.links().size());
        SpringLinkProto link = springs.links().get(0);
        assertEquals(hair2, link.a());
        assertEquals(veil2, link.b());
        assertEquals(0.07f, link.rest(), 1e-6f);
    }

    @Test
    void theArmsJointsStayOnTheirOwnWithTheirCollidersAndTheIslandKeepsTheirsAsColliders() {
        var model = new Model();
        var root = model.bone("root", -1, 0f, 0f, 0f);
        model.bone("DownBody", root, 0f, 1f, 0f);
        var chest = model.bone("UpBody", root, 0f, 1.1f, 0f);
        var head = model.bone("Head", chest, 0f, 1.6f, 0f);
        var arm = model.bone("LeftArm", chest, -0.3f, 1.5f, 0f);
        var forearm = model.bone("LeftForeArm", arm, -0.3f, 1.25f, 0f);
        var sleeve = model.bone("袖_1", forearm, -0.35f, 1.3f, 0f);
        var ribbon = model.bone("ribbon_1", arm, -0.38f, 1.35f, 0f);
        var hair = model.bone("hair_1", head, -0.25f, 1.6f, 0f);
        var onSleeve = model.collider(sleeve, 0.01f, -0.35f, 1.15f, 0f);
        var onRibbon = model.collider(ribbon, 0.01f, -0.38f, 1.2f, 0f);
        var onHair = model.collider(hair, 0.01f, -0.25f, 1.45f, 0f);
        model.joint(sleeve, -0.35f, 1.15f, 0f, onHair);
        model.joint(ribbon, -0.38f, 1.2f, 0f, onSleeve, onHair);
        model.joint(hair, -0.25f, 1.45f, 0f, onRibbon);
        var springs = ClothIsland.apply(model.springs().build(), model.skeleton(), new int[] {ribbon, hair});
        for (var bone : new int[] {sleeve, ribbon}) {
            assertEquals(0, joint(springs, bone).clothGroup(), "the arms' joints stay out");
            assertEquals(0, joint(springs, bone).clothOutward().size());
        }
        assertArrayEquals(new int[] {onHair}, chainColliders(springs, sleeve).toIntArray(), "untouched");
        assertArrayEquals(new int[] {onSleeve, onHair}, chainColliders(springs, ribbon).toIntArray(), "untouched");
        assertEquals(1, joint(springs, hair).clothGroup());
        assertArrayEquals(new int[] {onRibbon}, chainColliders(springs, hair).toIntArray(),
            "a collider on a joint outside the island stays a collider");
        assertEquals(0, springs.clothPairs().size());
        assertEquals(0, springs.links().size(), "no link to a joint outside the island");
    }

    @Test
    void onlyModelsWhosePartsCollideWithEachOtherGoWholeBody() {
        var model = new Model();
        var root = model.bone("root", -1, 0f, 0f, 0f);
        var chest = model.bone("UpBody", root, 0f, 1.1f, 0f);
        var head = model.bone("Head", chest, 0f, 1.6f, 0f);
        var hair1 = model.bone("hair_1", head, 0.1f, 1.6f, 0.05f);
        var hair2 = model.bone("hair_2", head, -0.1f, 1.6f, 0.05f);
        // VRM: colliders on the skeleton only, no joints between strips.
        var onHead = model.collider(head, 0.09f, 0f, 1.7f, 0f);
        model.joint(hair1, 0.1f, 1.45f, 0.05f, onHead);
        model.joint(hair2, -0.1f, 1.45f, 0.05f, onHead);
        assertFalse(ClothIsland.covers(model.springs().build(), model.skeleton(), new int[0]));
        assertTrue(ClothIsland.covers(model.springs().build(), model.skeleton(), new int[] {hair1, hair2}),
            "MMD joints between strips");
        // MMD: a body on a simulated bone.
        model.collider(hair2, 0.01f, -0.1f, 1.45f, 0.05f);
        assertTrue(ClothIsland.covers(model.springs().build(), model.skeleton(), new int[0]));
    }
}
