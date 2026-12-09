package com.elfmcys.ysm.format.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringBonesProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringChainProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringJointProto;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class HipClothContactsTest {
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
            return of(NAMES, hair);
        }

        static Rig of(String[] names, float... hair) {
            var points = new float[14][];
            var pivots = new float[3 * names.length];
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
            return new Rig(new AntiClip.Skeleton(names, PARENTS, pivots, new float[3 * names.length]), points);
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

    @Test
    void theVeilAndAStrandOutsideTheSkirtLieALayerAboveItAndOutwardPointsAwayFromTheLegs() {
        var rig = Rig.of(0.15f, 0.17f, 0.19f, 0.21f);
        var springs = HipClothContacts.island(rig.springs(), rig.skeleton(), new int[0], false);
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
    void theLinksTheIslandReplacesStayForTheDefaultSprings() {
        var rig = Rig.of(0.15f, 0.17f, 0.19f, 0.21f);
        var link = com.elfmcys.ysm.proto.mixel.asset.model.data.SpringLinkProto.newBuilder().setA(5).setB(8)
            .setRest(0.1f).build();
        var springs = HipClothContacts.island(rig.springs().toBuilder().addLinks(link).build(), rig.skeleton(),
            new int[0], false);
        assertTrue(springs.defaultForm(), "the crowd tiers may run the default springs");
        assertEquals(1, springs.links().size());
        assertEquals(HipClothContacts.SOLVER_DEFAULT, springs.links().get(0).solver());
        assertEquals(5, springs.links().get(0).a());
    }

    @Test
    void aStrandCrossingTheSkirtAtRestLeavesItsPairsWithTheSkirtOut() {
        // Well inside the skirt (z 0.1) at the top, outside it below: more than CROSS_DEPTH on both sides where
        // their bones come closest.
        var rig = Rig.of(0f, 0.07f, 0.14f, 0.21f);
        var springs = HipClothContacts.island(rig.springs(), rig.skeleton(), new int[0], false);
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
    void theClothIsTheGachaStylesSkirtWhateverItsBonesAreCalled() {
        // 卡萝's Skirt_*, 绯雪's DressA_*: no name the island knew; the gacha style takes them for a skirt.
        var names = NAMES.clone();
        for (int k = 0; k < 3; k++)
            names[5 + k] = "Skirt_" + k + "_1";
        var rig = Rig.of(names, 0.15f, 0.17f, 0.19f, 0.21f);
        var skirts = SpringTune.skirts(rig.springs(), rig.skeleton());
        var springs = HipClothContacts.island(rig.springs(), rig.skeleton(), new int[0], false);
        for (int j = 0; j < 3; j++) {
            assertTrue(skirts[j]);
            assertEquals(1, springs.joints().get(j).clothLayer(), "the whole skirt solves in the island");
        }
        // Near the hips its joints are cloth; the veil and the hair stay headwear.
        assertEquals(2, springs.joints().get(0).clothGroup());
        assertEquals(2, springs.joints().get(1).clothGroup());
        assertEquals(1, springs.joints().get(3).clothGroup());
        assertEquals(1, springs.joints().get(6).clothGroup());
        assertTrue(paired(springs, 5, 8));
        assertTrue(paired(springs, 5, 11));
    }

    @Test
    void magicaClothDampingIsOptInAndAnyOtherValueKeepsItOff() throws IOException {
        var source = new HumanoidSource();
        assertFalse(source.clothDampingMagica);
        HumanoidMapping.applyOverride(source, json("{\"cloth_solver\": \"xpbd\", \"cloth_damping\": \"magica\"}"));
        assertTrue(source.clothIsland && source.clothDampingMagica);
        HumanoidMapping.applyOverride(source, json("{\"cloth_damping\": \"Magica\"}"));
        assertFalse(source.clothDampingMagica);
        HumanoidMapping.applyOverride(source, json("{\"cloth_damping\": true}"));
        assertFalse(source.clothDampingMagica);
    }

    private static ByteBuffer json(String text) {
        return ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
    }
}
