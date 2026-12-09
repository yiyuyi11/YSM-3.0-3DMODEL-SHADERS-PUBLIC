package com.elfmcys.ysm.format.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringBonesProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringChainProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringJointProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringLinkProto;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ClothPiecesTest {
    /**
     * Strands hanging from a root bone at angles (degrees) around a 0.15 circle; strand s has lengths[s] bones of 0.1;
     * cross joints join each strand to the next, and the last to the first when closed.
     */
    private record Rig(AntiClip.Skeleton skeleton, SpringBonesProto springs, int[] firstBone, int[] crossJoints) {
        static Rig of(double[] angles, int[] lengths, boolean closed) {
            var pairs = new ArrayList<int[]>();
            for (int s = 1; s < angles.length; s++)
                pairs.add(new int[] {s - 1, s});
            if (closed)
                pairs.add(new int[] {angles.length - 1, 0});
            var names = new ArrayList<String>();
            var parents = new ArrayList<Integer>();
            var pivots = new ArrayList<Float>();
            names.add("root");
            parents.add(-1);
            pivots.addAll(List.of(0f, 16f, 0f));
            var springs = SpringBonesProto.newBuilder();
            var first = new int[angles.length];
            var cross = new ArrayList<Integer>();
            var chain = 0;
            for (int s = 0; s < angles.length; s++) {
                var x = 0.15f * (float)Math.sin(Math.toRadians(angles[s]));
                var z = 0.15f * (float)Math.cos(Math.toRadians(angles[s]));
                first[s] = names.size();
                for (int k = 0; k < lengths[s]; k++) {
                    var bone = names.size();
                    names.add("スカート_" + k + "_" + s);
                    parents.add(k == 0 ? 0 : bone - 1);
                    pivots.addAll(List.of(16f * x, 16f * (1f - 0.1f * k), 16f * z));
                    springs.addChains(SpringChainProto.newBuilder().build());
                    springs.addJoints(SpringJointProto.newBuilder().setBone(bone)
                        .addTail(x, 1f - 0.1f * (k + 1), z).setStiffness(1f).setDrag(0.4f).setGravityPower(1f)
                        .addGravityDir(0f, -1f, 0f).setChain(chain++).build());
                }
            }
            for (var pair : pairs) {
                cross.add(first[pair[0]]);
                cross.add(first[pair[1]]);
            }
            var pivotArray = new float[pivots.size()];
            for (int i = 0; i < pivotArray.length; i++)
                pivotArray[i] = pivots.get(i);
            var skeleton = new AntiClip.Skeleton(names.toArray(String[]::new),
                parents.stream().mapToInt(Integer::intValue).toArray(), pivotArray, new float[pivotArray.length]);
            return new Rig(skeleton, springs.build(), first, cross.stream().mapToInt(Integer::intValue).toArray());
        }

        List<SpringLinkProto> links() {
            var island = new boolean[skeleton.names().length];
            for (int bone = 1; bone < island.length; bone++)
                island[bone] = true;
            return ClothPieces.links(springs, skeleton, island, crossJoints);
        }

        int strand(int bone) {
            var strand = 0;
            while (strand + 1 < firstBone.length && firstBone[strand + 1] <= bone)
                strand++;
            return strand;
        }
    }

    private static boolean joins(Rig rig, List<SpringLinkProto> links, int a, int b) {
        for (var link : links) {
            var from = rig.strand(link.a());
            var to = rig.strand(link.b());
            if ((from == a && to == b) || (from == b && to == a))
                return true;
        }
        return false;
    }

    @Test
    void aSkirtAllAroundClosesIntoARingAndLinksNeighboursOnly() {
        var angles = new double[8];
        var lengths = new int[8];
        for (int s = 0; s < 8; s++) {
            angles[s] = 45.0 * s;
            lengths[s] = 4;
        }
        var rig = Rig.of(angles, lengths, true);
        var links = rig.links();
        for (int s = 0; s < 8; s++)
            assertTrue(joins(rig, links, s, (s + 1) % 8), "strand " + s);
        assertFalse(joins(rig, links, 0, 2));
        assertFalse(joins(rig, links, 1, 5));
        // Equal lengths: every tail pairs with its level's tail alone, both ways: 8 pairs x 4 levels x 2.
        assertEquals(64, links.size());
        for (var link : links)
            assertEquals(0, link.c());
    }

    @Test
    void aSlitStaysOpenAndUnequalStrandsPairAlongTheirLength() {
        // A half skirt: the first and last strands lie 180 degrees apart, far beyond the spacing.
        var rig = Rig.of(new double[] {-90, -45, 0, 45, 90}, new int[] {4, 3, 4, 4, 2}, false);
        var links = rig.links();
        assertFalse(joins(rig, links, 0, 4), "the slit stays open");
        assertTrue(joins(rig, links, 0, 1) && joins(rig, links, 3, 4));
        // Strand 0 (four bones) to strand 1 (three): its second tail, at half its length, lies half way between
        // strand 1's first and second tails.
        var interpolated = 0;
        for (var link : links) {
            if (rig.strand(link.a()) == 0 && rig.strand(link.b()) == 1 && link.c() != 0) {
                interpolated++;
                assertTrue(link.share() > 0f && link.share() < 1f);
                assertEquals(rig.strand(link.c() - 1), 1);
            }
        }
        assertTrue(interpolated > 0);
    }

    @Test
    void anOpenCoatDoesNotCloseAcrossItsOpeningEvenWhenItsEdgesAreClose() {
        // Seven strands from 30 to 330 degrees: the front opening (60 degrees) is close to their spacing (50), but
        // no joint closes it.
        var angles = new double[7];
        var lengths = new int[7];
        for (int s = 0; s < 7; s++) {
            angles[s] = 30.0 + 50.0 * s;
            lengths[s] = 3;
        }
        var rig = Rig.of(angles, lengths, false);
        assertFalse(joins(rig, rig.links(), 0, 6));
    }

    @Test
    void neighboursInRootOrderTheModelsJointsDoNotJoinStayApart() {
        // A half skirt from the front (-28) round the side to the back (-145), its roots in this order: grown from
        // the front, the gap before the last one (29 degrees) turns the order round, and the last one is then put
        // next to the front strand, 117 degrees away. The model's joints join only the neighbours around the side.
        var rig = Rig.of(new double[] {-28, -51, -71, -88, -101, -116, -145}, new int[] {3, 3, 3, 3, 3, 3, 3}, false);
        var links = rig.links();
        assertFalse(joins(rig, links, 0, 6), "no link cuts across the body");
        for (int s = 0; s < 6; s++)
            assertTrue(joins(rig, links, s, s + 1), "strand " + s);
    }
}
