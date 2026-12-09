package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringBonesProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringLinkProto;
import it.unimi.dsi.fastutil.floats.FloatList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import org.joml.Vector3f;

/**
 * The cloth island's pieces and the lateral links that hold their strands together.
 *
 * <p>Follows Magica Cloth 2's bone cloth mesh (VirtualMeshInputOutput: AutomaticMesh root ordering and loop test;
 * DistanceConstraint: horizontal edges between neighbouring roots only). A piece is a set of strands (an island
 * joint's chain from its topmost island joint, or from a bone branching off the side of an island bone, down the
 * child that continues each bone from its tail) that the model's own joints between strips (PMX cross joints) join,
 * so front, back, slit and decorative layers stay apart. Its roots are ordered nearest-neighbour
 * from the first: a root farther than SPACING_JUMP times the running spacing reverses the order and grows it from the
 * other end; a piece of three or more strands whose first and last roots lie within SPACING_JUMP times the spacing
 * closes into a ring, else it stays open (a slit or a flat panel). A lone strand is an independent tail. Neighbouring
 * strands are linked joint by joint along their normalised lengths, both ways: a joint's tail pairs with the point
 * at the same share of the other strand's length, between two of its tails for strands of unequal lengths.
 */
final class ClothPieces {
    /** Magica Cloth's bone cloth jump and loop test: a root this many times the running spacing away. */
    private static final float SPACING_JUMP = 1.5f;
    /** Points this close to a tail pair with that tail alone. */
    private static final float SHARE_EPSILON = 1e-3f;
    /** A child whose head lies this close to a bone's tail continues the bone (spring_physics.cc kPivotGap). */
    private static final float CONTINUATION_GAP = 0.001f;

    private ClothPieces() {}

    /**
     * The lateral links of the island's pieces. island: per bone, whether its joint is an island joint; crossJoints:
     * flat bone pairs of the model's joints between strips. A piece closes into a ring only where those joints also
     * join its first and last strands, so a coat open at the front never closes across the opening and around the
     * legs, whatever its roots' spacing.
     */
    static List<SpringLinkProto> links(SpringBonesProto springs, AntiClip.Skeleton skeleton, boolean[] island,
        int[] crossJoints) {
        var count = skeleton.names().length;
        var parents = skeleton.parents();
        var jointOf = new int[count];
        Arrays.fill(jointOf, -1);
        for (int i = 0; i < springs.joints().size(); i++)
            jointOf[springs.joints().get(i).bone()] = i;
        // Strands: from each island joint that does not continue the strand above it (a topmost island joint, or a
        // branch off the side of an island bone) down the island joint below each that continues it.
        var strandOf = new int[count];
        Arrays.fill(strandOf, -1);
        var strands = new ArrayList<int[]>();
        for (int bone = 0; bone < count; bone++) {
            if (jointOf[bone] < 0 || !island[bone] || strandOf[bone] >= 0)
                continue;
            var strand = new ArrayList<Integer>();
            for (int node = bone; node >= 0; node = next(springs, skeleton, jointOf, island, node))
                strand.add(node);
            for (var node : strand)
                strandOf[node] = strands.size();
            strands.add(strand.stream().mapToInt(Integer::intValue).toArray());
        }
        // Pieces: strands the cross joints join.
        var piece = new int[strands.size()];
        for (int s = 0; s < piece.length; s++)
            piece[s] = s;
        var joined = new HashSet<Long>();
        for (int i = 0; i + 1 < crossJoints.length; i += 2) {
            var a = strandFor(parents, strandOf, crossJoints[i]);
            var b = strandFor(parents, strandOf, crossJoints[i + 1]);
            if (a < 0 || b < 0 || a == b)
                continue;
            piece[find(piece, a)] = find(piece, b);
            joined.add(key(a, b));
        }
        // The roots' middle, for the debug lines' azimuths (0: the front, -Z).
        var middle = new Vector3f();
        for (var strand : strands)
            middle.add(pivot(skeleton, strand[0]));
        middle.div(Math.max(strands.size(), 1));
        var out = new ArrayList<SpringLinkProto>();
        var rings = 0;
        var open = 0;
        var tails = 0;
        for (int p = 0; p < strands.size(); p++) {
            if (find(piece, p) != p)
                continue;
            var members = new ArrayList<Integer>();
            for (int s = 0; s < strands.size(); s++)
                if (find(piece, s) == p)
                    members.add(s);
            if (members.size() == 1) {
                tails++;
                continue;
            }
            var order = new ArrayList<Integer>();
            var ring = order(members, strands, skeleton, order)
                && joined.contains(key(order.get(0), order.get(order.size() - 1)));
            // Neighbours in that order the model's joints do not join (the order jumped across the piece) stay
            // unlinked: such a link would cut across the body.
            var before = out.size();
            var unjoined = 0;
            var azimuths = new StringBuilder();
            for (int k = 0; k + 1 < order.size() || (ring && k < order.size()); k++) {
                var s0 = order.get(k);
                var s1 = order.get((k + 1) % order.size());
                var root = pivot(skeleton, strands.get(s0)[0]);
                azimuths.append(String.format(Locale.ROOT, " %d (%.1f cm)",
                    Math.round(Math.toDegrees(Math.atan2(root.x - middle.x, middle.z - root.z))),
                    100f * root.distance(pivot(skeleton, strands.get(s1)[0]))));
                if (!joined.contains(key(s0, s1))) {
                    unjoined++;
                    continue;
                }
                pair(springs, skeleton, jointOf, strands.get(s0), strands.get(s1), out);
                pair(springs, skeleton, jointOf, strands.get(s1), strands.get(s0), out);
            }
            if (!ring) {
                var root = pivot(skeleton, strands.get(order.get(order.size() - 1))[0]);
                azimuths.append(' ').append(Math.round(Math.toDegrees(Math.atan2(root.x - middle.x, middle.z - root.z))));
            }
            // A ring only if every neighbour, the last and first included, is linked.
            var closed = ring && unjoined == 0;
            if (closed)
                rings++;
            else
                open++;
            System.out.printf(Locale.ROOT,
                "[YSM] cloth piece: %s, %d strands (%s .. %s), roots at%s degrees (to the next), %d lateral links, "
                    + "%d neighbours the model's joints do not join left apart%n",
                closed ? "ring" : "open", order.size(), skeleton.names()[strands.get(order.get(0))[0]],
                skeleton.names()[strands.get(order.get(order.size() - 1))[0]], azimuths, out.size() - before, unjoined);
        }
        System.out.printf(Locale.ROOT, "[YSM] cloth pieces: %d rings, %d open (slit or flat), %d independent tails%n",
            rings, open, tails);
        return out;
    }

    /** Two strands' key in the set of strands the model's joints join. */
    private static long key(int a, int b) {
        return ((long)Math.min(a, b) << 32) | Math.max(a, b);
    }

    /**
     * Orders a piece's strands by their roots (Magica's AutomaticMesh): nearest neighbour from the first, reversing on
     * a jump; returns whether the order closes into a ring.
     */
    private static boolean order(List<Integer> members, List<int[]> strands, AntiClip.Skeleton skeleton,
        List<Integer> order) {
        var pool = new ArrayList<>(members);
        order.add(pool.remove(0));
        var spacing = 0f;
        while (!pool.isEmpty()) {
            var last = pivot(skeleton, strands.get(order.get(order.size() - 1))[0]);
            var nearest = 0;
            var distance = Float.MAX_VALUE;
            for (int i = 0; i < pool.size(); i++) {
                var d = last.distance(pivot(skeleton, strands.get(pool.get(i))[0]));
                if (d < distance) {
                    distance = d;
                    nearest = i;
                }
            }
            if (spacing == 0f || distance < SPACING_JUMP * spacing) {
                order.add(pool.remove(nearest));
                spacing = spacing == 0f ? distance : (spacing + distance) / 2f;
            } else {
                java.util.Collections.reverse(order);
                spacing = 0f;
            }
        }
        return order.size() >= 3 && pivot(skeleton, strands.get(order.get(0))[0])
            .distance(pivot(skeleton, strands.get(order.get(order.size() - 1))[0])) < SPACING_JUMP * spacing;
    }

    /** Links each of a's tails to the point at the same share of b's length. */
    private static void pair(SpringBonesProto springs, AntiClip.Skeleton skeleton, int[] jointOf, int[] a, int[] b,
        List<SpringLinkProto> out) {
        var aTails = tails(springs, jointOf, a);
        var bTails = tails(springs, jointOf, b);
        var aShare = shares(skeleton, a, aTails);
        var bShare = shares(skeleton, b, bTails);
        for (int k = 0; k < a.length; k++) {
            // The first of b's tails at or beyond the share; between it and the one before.
            var j = 0;
            while (j + 1 < b.length && bShare[j] < aShare[k])
                j++;
            int first;
            int second = -1;
            var share = 0f;
            if (j == 0 || bShare[j] <= aShare[k]) {
                first = j;
            } else {
                first = j - 1;
                second = j;
                share = (aShare[k] - bShare[first]) / Math.max(bShare[second] - bShare[first], 1e-6f);
                if (share < SHARE_EPSILON) {
                    second = -1;
                } else if (share > 1f - SHARE_EPSILON) {
                    first = second;
                    second = -1;
                }
            }
            var point = second < 0 ? bTails[first]
                : new Vector3f(bTails[first]).lerp(bTails[second], share);
            var link = SpringLinkProto.newBuilder().setA(a[k]).setB(b[first]).setRest(aTails[k].distance(point));
            if (second >= 0)
                link.setC(b[second] + 1).setShare(share);
            out.add(link.build());
        }
    }

    private static Vector3f[] tails(SpringBonesProto springs, int[] jointOf, int[] strand) {
        var out = new Vector3f[strand.length];
        for (int k = 0; k < strand.length; k++)
            out[k] = point(springs.joints().get(jointOf[strand[k]]).tail());
        return out;
    }

    /** Each tail's share of the strand's length from its root's head. */
    private static float[] shares(AntiClip.Skeleton skeleton, int[] strand, Vector3f[] tails) {
        var out = new float[strand.length];
        var length = 0f;
        var head = pivot(skeleton, strand[0]);
        for (int k = 0; k < strand.length; k++) {
            length += head.distance(tails[k]);
            out[k] = length;
            head = tails[k];
        }
        for (int k = 0; k < strand.length; k++)
            out[k] = length > 0f ? out[k] / length : (k + 1f) / strand.length;
        return out;
    }

    /**
     * The island joint below node that continues its strand: the one whose head is node's tail (the bone's own
     * continuation; a bone branching off the side of node's starts a strand of its own), else the first (lowest bone)
     * whose nearest joint above is node's; -1 for none. 3.1蕾米埃尔-泳装's back skirt column went on into the centre
     * strand off the side of its fourth bone, leaving its eleven lower bones unlinked.
     */
    private static int next(SpringBonesProto springs, AntiClip.Skeleton skeleton, int[] jointOf, boolean[] island,
        int node) {
        var parents = skeleton.parents();
        var tail = point(springs.joints().get(jointOf[node]).tail());
        var first = -1;
        for (int bone = node + 1; bone < parents.length; bone++) {
            if (jointOf[bone] < 0 || !island[bone])
                continue;
            for (int above = parents[bone]; above >= 0; above = parents[above]) {
                if (jointOf[above] >= 0) {
                    if (above == node) {
                        if (pivot(skeleton, bone).distance(tail) <= CONTINUATION_GAP)
                            return bone;
                        if (first < 0)
                            first = bone;
                    }
                    break;
                }
            }
        }
        return first;
    }

    /** The strand of the bone or of the nearest bone above it that has one, or -1. */
    private static int strandFor(int[] parents, int[] strandOf, int bone) {
        for (int node = bone; node >= 0 && node < strandOf.length; node = parents[node])
            if (strandOf[node] >= 0)
                return strandOf[node];
        return -1;
    }

    private static int find(int[] parent, int node) {
        while (parent[node] != node) {
            parent[node] = parent[parent[node]];
            node = parent[node];
        }
        return node;
    }

    private static Vector3f pivot(AntiClip.Skeleton skeleton, int bone) {
        var pivots = skeleton.pivots();
        return new Vector3f(pivots[3 * bone], pivots[3 * bone + 1], pivots[3 * bone + 2]).div(16f);
    }

    private static Vector3f point(FloatList point) {
        return new Vector3f(point.getFloat(0), point.getFloat(1), point.getFloat(2));
    }
}
