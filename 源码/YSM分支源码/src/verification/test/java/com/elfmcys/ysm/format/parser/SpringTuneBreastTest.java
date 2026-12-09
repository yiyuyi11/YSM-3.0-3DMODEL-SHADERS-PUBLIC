package com.elfmcys.ysm.format.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringBonesProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringChainProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringJointProto;
import java.util.List;
import org.junit.jupiter.api.Test;

class SpringTuneBreastTest {
    @Test
    void breastBonesOfMmdVroidEnglishEndfieldAndGf2RigsMatch() {
        for (var name : List.of("左胸", "右胸", "左胸上", "左胸上2", "右胸下", "左胸先", "左乳", "おっぱい", "乳L",
            "Breast_L", "breast.R", "L_Breast", "Bust_R_1", "J_Sec_L_Bust1", "J_Sec_R_Bust2", "boob_l",
            "L_breast_01_jnt", "breast_R_02_jnt", "breast_base_L_a_01_jnt", "breast_base_R_a_01_jnt_ctrl", "Chest_L",
            "bone0404_Chest_R", "Bone_Chest001_L")) {
            assertTrue(SpringTune.BREAST_BONE.matcher(name).matches(), name);
        }
    }

    @Test
    void chestGarmentsAndDriversStayCloth() {
        for (var name : List.of("胸リボン", "胸飾り", "上半身2", "Chest", "UpperChest", "breastplate", "胸元布", "BustRibbon",
            "J_Sec_L_SkirtBack1", "スカート前", "Chest_ribbon_L", "chest_strap_R", "breast_pocket_L", "Spine_Chest")) {
            assertFalse(SpringTune.BREAST_BONE.matcher(name).matches(), name);
        }
    }

    /** A 1.8-block rig facing -Z: two bones under the chest, a third below the left one, and a hair strand. */
    private static AntiClip.Skeleton rig(String left, String right, String belowLeft) {
        var names = new String[] {"root", "Chest", left, right, belowLeft, "Hair_01", "Head"};
        var parents = new int[] {-1, 0, 1, 1, 2, 6, 1};
        var pivots = new float[] {
            0f, 0f, 0f, // root at the feet
            0f, 22f, 0.5f, // Chest
            1.5f, 21f, -1f, // left
            -1.5f, 21f, -1f, // right
            1.5f, 20.6f, -2.4f, // below the left one
            0f, 27f, 1.5f, // Hair_01
            0f, 28.8f, 0f}; // Head (top of the skeleton)
        return new AntiClip.Skeleton(names, parents, pivots, new float[3 * names.length]);
    }

    private static SpringBonesProto hairOnly() {
        return SpringBonesProto.newBuilder().addChains(SpringChainProto.newBuilder().build())
            .addJoints(SpringJointProto.newBuilder().setBone(5).addTail(0f, 25f / 16f, 2f / 16f).setStiffness(1f)
                .setDrag(0.4f).setGravityPower(1f).addGravityDir(0f, -1f, 0f).setChain(0).build())
            .build();
    }

    @Test
    void unsprungBreastBonesGetOneJiggleJointPerSide() {
        var skeleton = rig("L_breast_01_jnt", "R_breast_01_jnt", "L_breast_02_jnt");
        var springs = SpringTune.installBreasts(hairOnly(), skeleton);
        assertEquals(3, springs.joints().size());
        assertEquals(3, springs.chains().size());
        var left = springs.joints().get(1);
        var right = springs.joints().get(2);
        assertEquals(2, left.bone());
        assertEquals(3, right.bone());
        assertTrue(left.chain() != right.chain() && left.chain() != 0 && right.chain() != 0);
        // The left breast continues to the breast bone below it; the right one has none and points 3.5% of the
        // skeleton's height forward (-Z, the converted model's front).
        assertEquals(1.5f / 16f, left.tail().get(0), 1e-6f);
        assertEquals(-2.4f / 16f, left.tail().get(2), 1e-6f);
        var reach = SpringTune.INSTALLED_BREAST_LENGTH * 28.8f / 16f;
        assertEquals(-1.5f / 16f, right.tail().get(0), 1e-6f);
        assertEquals(21f / 16f, right.tail().get(1), 1e-6f);
        assertEquals(-1f / 16f - reach, right.tail().get(2), 1e-5f);

        // apply installs and tunes them like every breast joint: no gravity, a cone about the animated direction.
        var tuned = SpringTune.apply(hairOnly(), skeleton, 0f, 0f, 1f, 1f, 0f, 0f, 0f, false, false);
        assertEquals(3, tuned.joints().size());
        for (var j = 1; j < 3; j++) {
            assertEquals(0f, tuned.joints().get(j).gravityPower());
            assertEquals(1, tuned.joints().get(j).limit());
            assertTrue(tuned.joints().get(j).stiffness() > 0f);
        }
        assertEquals(1f, tuned.joints().get(0).gravityPower());
    }

    @Test
    void rigsThatAlreadySpringABreastStayAsTheyAre() {
        var skeleton = rig("Chest_L", "Chest_R", "Chest_L_end");
        var sprung = hairOnly().toBuilder().addChains(SpringChainProto.newBuilder().build())
            .addJoints(SpringJointProto.newBuilder().setBone(2).addTail(1.5f / 16f, 21f / 16f, -2f / 16f)
                .setStiffness(1f).setDrag(0.4f).setGravityPower(1f).addGravityDir(0f, -1f, 0f).setChain(1).build())
            .build();
        assertSame(sprung, SpringTune.installBreasts(sprung, skeleton));
        // Without breast bones nothing is added either.
        var plain = hairOnly();
        assertSame(plain, SpringTune.installBreasts(plain, rig("Arm_L", "Arm_R", "Hand_L")));
    }
}
