package com.elfmcys.ysm.format.parser;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/** Synthetic humanoid model files, the smallest that the humanoid importer converts. */
public final class SyntheticHumanoidModels {
    /**
     * MMD standard bones in an A-pose (arms 45 degrees down), left at +X, plus 左足D copying 左足 with a detail bone 左足EX
     * below it, and the index finger.
     */
    private static final String[] NAMES_PMX = {"全ての親", "センター", "上半身", "首", "頭", "左肩", "左腕", "左ひじ", "左手首", "右肩", "右腕",
        "右ひじ", "右手首", "下半身", "左足", "左ひざ", "左足首", "右足", "右ひざ", "右足首", "左足D", "左人指１", "左人指２", "左人指３", "左足EX"};
    private static final int[] PARENTS_PMX =
        {-1, 0, 1, 2, 3, 2, 5, 6, 7, 2, 9, 10, 11, 1, 13, 14, 15, 13, 17, 18, 13, 8, 21, 22, 20};
    private static final float D = (float)(3 / Math.sqrt(2));
    private static final float[][] POSITIONS_PMX = {{0, 0, 0}, {0, 8, 0}, {0, 10, 0}, {0, 16, 0}, {0, 17, 0},
        {1, 15, 0}, {2, 15, 0}, {2 + D, 15 - D, 0}, {2 + 2 * D, 15 - 2 * D, 0}, {-1, 15, 0}, {-2, 15, 0},
        {-2 - D, 15 - D, 0}, {-2 - 2 * D, 15 - 2 * D, 0}, {0, 10, 0}, {1, 9, 0}, {1, 5, 0}, {1, 1, 0}, {-1, 9, 0},
        {-1, 5, 0}, {-1, 1, 0}, {1, 9, 0}, {2 + 2.1f * D, 15 - 2.1f * D, 0}, {2 + 2.2f * D, 15 - 2.2f * D, 0},
        {2 + 2.3f * D, 15 - 2.3f * D, 0}, {1, 7, 0}};

    private SyntheticHumanoidModels() {}

    public static ByteBuffer syntheticPmx() {
        return syntheticPmx(null);
    }

    /**
     * One triangle: upper arm, lower arm and the 足D-weighted thigh each own one vertex; the material uses the given
     * external texture path when one is given.
     */
    static ByteBuffer syntheticPmx(@org.jetbrains.annotations.Nullable String texture) {
        var out = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN);
        out.put("PMX ".getBytes(StandardCharsets.US_ASCII)).putFloat(2.0f).put((byte)8);
        out.put(new byte[] {1, 0, 4, 4, 4, 4, 4, 4});
        pmxText(out, "probe");
        pmxText(out, "");
        pmxText(out, "");
        pmxText(out, "");
        float[][] vertices = {{2 + D / 2, 15 - D / 2, 0}, {2 + D, 15 - D, 0}, {1, 7, 0.5f}};
        int[] bones = {6, 7, 20};
        out.putInt(3);
        for (var v = 0; v < 3; v++) {
            out.putFloat(vertices[v][0]).putFloat(vertices[v][1]).putFloat(vertices[v][2]);
            out.putFloat(0).putFloat(0).putFloat(-1).putFloat(0).putFloat(0);
            if (v == 2) {
                // BDEF2: half on 左足D, half on the detail bone 左足EX below it; then the edge scale.
                out.put((byte)1).putInt(20).putInt(24).putFloat(0.5f).putFloat(1);
            } else {
                out.put((byte)0).putInt(bones[v]).putFloat(1);
            }
        }
        out.putInt(3).putInt(0).putInt(1).putInt(2);
        if (texture == null) {
            out.putInt(0);
        } else {
            out.putInt(1);
            pmxText(out, texture);
        }
        out.putInt(1);
        pmxText(out, "material");
        pmxText(out, "");
        out.putFloat(1).putFloat(1).putFloat(1).putFloat(1);
        out.put(new byte[12 + 4 + 12]).put((byte)0).put(new byte[16 + 4]);
        out.putInt(texture == null ? -1 : 0).putInt(-1).put((byte)0).put((byte)1).put((byte)0);
        pmxText(out, "");
        out.putInt(3);
        out.putInt(NAMES_PMX.length);
        for (var i = 0; i < NAMES_PMX.length; i++) {
            pmxText(out, NAMES_PMX[i]);
            pmxText(out, "");
            out.putFloat(POSITIONS_PMX[i][0]).putFloat(POSITIONS_PMX[i][1]).putFloat(POSITIONS_PMX[i][2]);
            out.putInt(PARENTS_PMX[i]).putInt(0);
            var append = NAMES_PMX[i].equals("左足D");
            out.putShort((short)(0x001A | (append ? 0x0100 : 0)));
            out.putFloat(0).putFloat(0).putFloat(0);
            if (append) {
                out.putInt(14).putFloat(1f);
            }
        }
        // Morphs: vertex morph まばたき moves the thigh vertex; group morph 笑い applies half of it.
        out.putInt(2);
        pmxText(out, "まばたき");
        pmxText(out, "");
        out.put((byte)1).put((byte)1).putInt(1);
        out.putInt(2).putFloat(1).putFloat(0).putFloat(1);
        pmxText(out, "笑い");
        pmxText(out, "");
        out.put((byte)3).put((byte)0).putInt(1);
        out.putInt(0).putFloat(0.5f);
        out.putInt(0); // display frames
        out.putInt(0); // rigid bodies
        return ByteBuffer.allocateDirect(out.position()).put(out.flip()).flip();
    }

    private static void pmxText(ByteBuffer out, String text) {
        var bytes = text.getBytes(StandardCharsets.UTF_8);
        out.putInt(bytes.length).put(bytes);
    }
}
