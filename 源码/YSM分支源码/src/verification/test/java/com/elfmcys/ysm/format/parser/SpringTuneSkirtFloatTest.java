package com.elfmcys.ysm.format.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringBonesProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringChainProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringJointProto;
import org.junit.jupiter.api.Test;

class SpringTuneSkirtFloatTest {
    /**
     * Hips at 12 px with a three-joint skirt strand under DownBody, a short cape under UpBody that ends above the hips,
     * and a two-joint dress strand under UpBody that hangs below them (莉莉's skirt hangs from the upper body).
     */
    private static final AntiClip.Skeleton SKELETON = new AntiClip.Skeleton(
        new String[] {"AllBody", "DownBody", "Skirt_1", "Skirt_2", "Skirt_3", "UpBody", "Cape_1", "Cape_2", "Dress_1",
            "Dress_2"},
        new int[] {-1, 0, 1, 2, 3, 0, 5, 6, 5, 8},
        new float[] {0f, 12f, 0f, 0f, 12f, 0f, 0f, 11f, -2f, 0f, 8f, -2.5f, 0f, 5f, -3f, 0f, 13f, 0f, 0f, 20f, 2f, 0f,
            17f, 2.5f, 1f, 14f, -2f, 1f, 9f, -2.5f},
        new float[3 * 10]);

    private static SpringJointProto joint(int bone, int chain, float tailY, float tailZ) {
        return SpringJointProto.newBuilder().setBone(bone).addTail(0f, tailY / 16f, tailZ / 16f).setStiffness(2f)
            .setDrag(0.3f).setGravityPower(1f).addGravityDir(0f, -1f, 0f).setChain(chain).build();
    }

    private static SpringBonesProto springs() {
        return SpringBonesProto.newBuilder().addChains(SpringChainProto.newBuilder().build())
            .addChains(SpringChainProto.newBuilder().build()).addChains(SpringChainProto.newBuilder().build())
            .addJoints(joint(2, 0, 8f, -2.5f), joint(3, 0, 5f, -3f), joint(4, 0, 2f, -3.5f), joint(6, 1, 17f, 2.5f),
                joint(7, 1, 14f, 3f), joint(8, 2, 9f, -2.5f), joint(9, 2, 4f, -3f))
            .build();
    }

    @Test
    void clothBelowTheHipsPlaysInSlowMotionTowardTheTip() {
        var tuned = SpringTune.apply(springs(), SKELETON, 0f, 0f, 1f, 1f, 0f, 0f, 1f, false, false).joints();
        // Skirt: depth 0, 0.5, 1 along the strand, slow 1, 0.7, 0.4: stiffness and gravity times slow^2, the drag rate
        // times slow, and gravity also times 1 - 0.5 * depth.
        assertEquals(2f, tuned.get(0).stiffness(), 1e-6f);
        assertEquals(1f, tuned.get(0).gravityPower(), 1e-6f);
        assertEquals(0.3f, tuned.get(0).drag(), 1e-6f);
        assertEquals(2f * 0.49f, tuned.get(1).stiffness(), 1e-5f);
        assertEquals(0.49f * 0.75f, tuned.get(1).gravityPower(), 1e-6f);
        assertEquals(1f - (float)Math.pow(0.7, 0.7), tuned.get(1).drag(), 1e-6f);
        assertEquals(2f * 0.16f, tuned.get(2).stiffness(), 1e-5f);
        assertEquals(0.16f * 0.5f, tuned.get(2).gravityPower(), 1e-6f);
        assertEquals(1f - (float)Math.pow(0.7, 0.4), tuned.get(2).drag(), 1e-6f);
        // The cape ends above the hips: left alone.
        assertEquals(2f, tuned.get(3).stiffness(), 1e-6f);
        assertEquals(2f, tuned.get(4).stiffness(), 1e-6f);
        assertEquals(1f, tuned.get(4).gravityPower(), 1e-6f);
        // The dress hangs from the upper body past the hips: it floats too.
        assertEquals(2f, tuned.get(5).stiffness(), 1e-6f);
        assertEquals(2f * 0.16f, tuned.get(6).stiffness(), 1e-5f);
        assertEquals(0.08f, tuned.get(6).gravityPower(), 1e-6f);
    }

    @Test
    void theAirDragShareGrowsTowardTheTip() {
        var tuned = SpringTune.apply(springs(), SKELETON, 0f, 0f, 1f, 1f, 0f, 0f, 0.6f, false, false).joints();
        // Skirt depth 0, 0.5, 1 at 0.6: the native share (left unset) at the top, then 0.6 * depth of the way from
        // 0.15 to 0.25.
        assertEquals(0f, tuned.get(0).airDrag());
        assertEquals(0.18f, tuned.get(1).airDrag(), 1e-6f);
        assertEquals(0.21f, tuned.get(2).airDrag(), 1e-6f);
        // The cape above the hips keeps the native share; the dress's tip trails like the skirt's.
        assertEquals(0f, tuned.get(3).airDrag());
        assertEquals(0f, tuned.get(4).airDrag());
        assertEquals(0f, tuned.get(5).airDrag());
        assertEquals(0.21f, tuned.get(6).airDrag(), 1e-6f);
    }

    @Test
    void zeroLeavesTheSpringsAsTheyAre() {
        var before = springs();
        var after = SpringTune.apply(before, SKELETON, 0f, 0f, 1f, 1f, 0f, 0f, 0f, false, false);
        assertEquals(before.joints(), after.joints());
    }
}
