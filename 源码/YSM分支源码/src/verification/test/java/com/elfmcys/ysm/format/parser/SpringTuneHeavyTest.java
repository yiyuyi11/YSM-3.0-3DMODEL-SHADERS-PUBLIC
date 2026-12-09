package com.elfmcys.ysm.format.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringBonesProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringChainProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringJointProto;
import org.junit.jupiter.api.Test;

class SpringTuneHeavyTest {
    /**
     * Hips at 16 px, hip joints at 15 px 1.6 px off the middle, knees 8 px below them (thigh 0.5 model units), and two
     * skirt strands of two joints each under DownBody, one per side, 3 px off the middle and 1 px in front.
     */
    private static final AntiClip.Skeleton SKELETON = new AntiClip.Skeleton(
        new String[] {"AllBody", "DownBody", "LeftLeg", "LeftLowerLeg", "RightLeg", "RightLowerLeg", "Skirt_L1",
            "Skirt_L2", "Skirt_R1", "Skirt_R2"},
        new int[] {-1, 0, 1, 2, 1, 4, 1, 6, 1, 8},
        new float[] {0f, 16f, 0f, 0f, 16f, 0f, -1.6f, 15f, 0f, -1.6f, 7f, 0f, 1.6f, 15f, 0f, 1.6f, 7f, 0f, -3f, 15f,
            -1f, -3f, 9f, -1f, 3f, 15f, -1f, 3f, 9f, -1f},
        new float[3 * 10]);

    private static SpringJointProto joint(int bone, int chain, float x, float y, float z) {
        return SpringJointProto.newBuilder().setBone(bone).addTail(x / 16f, y / 16f, z / 16f).setStiffness(2f)
            .setDrag(0.3f).setGravityPower(1f).addGravityDir(0f, -1f, 0f).setChain(chain).build();
    }

    /** Both strands with their lower joint's tail at (outward, y, z) px from the side's upper joint. */
    private static SpringBonesProto skirt(float out, float y, float z) {
        return SpringBonesProto.newBuilder().addChains(SpringChainProto.newBuilder().build())
            .addChains(SpringChainProto.newBuilder().build())
            .addJoints(joint(6, 0, -3f, 9f, -1f), joint(7, 0, -3f - out, y, z), joint(8, 1, 3f, 9f, -1f),
                joint(9, 1, 3f + out, y, z))
            .build();
    }

    @Test
    void longSkirtsThatHugTheLegsAreHeavy() {
        // Straight down to 3 px: at knee height 1.7 px (0.21 thighs) across from the knee.
        assertTrue(SpringTune.heavy(skirt(0f, 3f, -1f), SKELETON));
    }

    @Test
    void shortOrFlaredSkirtsAreLight() {
        // Down to 8 px only: 7/8 of a thigh below the hip joints.
        assertFalse(SpringTune.heavy(skirt(0f, 8f, -1f), SKELETON));
        // Down to 3 px but flared 12 px out and 5 px forward: at knee height 0.75 thighs from the knee.
        var flared = SpringBonesProto.newBuilder().addChains(SpringChainProto.newBuilder().build())
            .addChains(SpringChainProto.newBuilder().build())
            .addJoints(joint(6, 0, -3f, 9f, -1f), joint(7, 0, -15f, 3f, -6f), joint(8, 1, 3f, 9f, -1f),
                joint(9, 1, 15f, 3f, -6f))
            .build();
        assertFalse(SpringTune.heavy(flared, SKELETON));
    }

    @Test
    void heavySkirtsAreDampedHarderAndTrailLessInTheWind() {
        var light = SpringTune.apply(skirt(0f, 3f, -1f), SKELETON, 0f, 0f, 1f, 1f, 0f, 0f, 0f, true, false).joints();
        var heavy = SpringTune.apply(skirt(0f, 3f, -1f), SKELETON, 0f, 0f, 1f, 1f, 0f, 0f, 0f, true, true).joints();
        for (var j = 0; j < 4; j++) {
            assertTrue(heavy.get(j).drag() > light.get(j).drag(), "joint " + j);
            assertEquals(0f, light.get(j).airDrag());
            assertEquals(SpringTune.HEAVY_AIR_DRAG, heavy.get(j).airDrag());
            assertEquals(light.get(j).stiffness(), heavy.get(j).stiffness());
        }
    }
}
