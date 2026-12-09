package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringBonesProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringChainProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringJointProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringLinkProto;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/**
 * Skirt links (humanoid.json "skirt_links", off by default): level links between the neighbouring strands of a skirt
 * in the default springs, for rigs whose spring chains are not one per strand. {@link AntiClip}'s hem links need one
 * spring chain per strand, and so does the native solver's level stepping (a linked chain's joints share one chain
 * index); MMD conversions group joints by their collider lists ({@link MmdPhysics}), a strand spans several of those,
 * so a PMX skirt's strands never get linked and swing apart: the mesh between them tears open (鸣潮 洛瑟拉一形态: the
 * thigh shoves one front strand 65 cm forward while the centre strand stays; 叶瞬光: the front panels, held by their
 * {@link SwingLimits}, stay while the side panels trail in a run).
 * <ul>
 * <li>Strands: spring joints at the top of a strand hung from the torso whose strand reaches below the hips (not
 * breasts), each followed down through the child joint of the same name stem (else the longest run): a ribbon that
 * branches off a skirt strand stays out.</li>
 * <li>Skirts: strands sharing at least {@link AntiClip#HEM_SHARED_VERTICES} vertices (more than
 * {@link AntiClip#BODY_WEIGHT} on both) carry one piece of cloth; a piece of at least {@link #MIN_STRANDS} strands is
 * ordered round the legs' axis and each strand is linked level by level to the next one that shares vertices with it,
 * past at most {@link #MAX_SKIP} that do not (叶瞬光's bow hangs between two skirt strands); the ring closes where the
 * last and the first share vertices, and separate layers and pieces never link to each other.</li>
 * <li>Each linked strand's joints get one chain: the union of their collider lists. Links keep each pair of tails
 * within humanoid.json "skirt_link_stretch" (default {@link AntiClip#LINK_STRETCH}) over and {@link #LINK_COMPRESSION}
 * under their rest distance (when the model has no links of its own; else its own limits stand), without points along
 * them ({@link AntiClip}'s link collision points made both models bounce seated). Firm links can shake a seated
 * skirt whose front strands the thighs lift (洛瑟拉二形态: 14.6 reversals per second at 0.12, 1.0 at 0.3).</li>
 * <li>Linked joints without a swing limit get {@link AntiClip#HEM_SWING_LIMIT}'s cone about their animated bone, as
 * AntiClip's linked hem joints do; "skirt_links": "cone" also puts that cone in place of the swing limits of the
 * joints below each strand's top (the deep limits {@link SwingLimits} gives the front and back panels hold them
 * straight while the links pull them along); on a tight skirt the thighs then fold the front up (洛瑟拉: flipped in
 * 60% of the run).</li>
 * </ul>
 * Measured with the native ReplayClothMetrics (65 fps walk and run; worst hem stretch over the run / rest area of
 * lower-body triangles with an edge past twice its rest length, mean over the run; seated reversals per second):
 * 洛瑟拉一形态 (true) 2954% / 3500 cm2 to 546% / 263 cm2, between the legs 1.99 to 1.29 joints per frame, seated
 * 0.02 to 0.01; 洛瑟拉二形态 (true, stretch 0.3) 2954% / 5187 cm2 to 594% / 967 cm2, seated 0.01 to 1.0 (run
 * high-frequency swing 6.0 to 7.8 degrees); 叶瞬光 ("cone", stretch 0.5) 2781% / 1094 cm2 to 1020% / 437 cm2, seated
 * 0.00 to 0.09.
 */
final class SkirtLinks {
    /** humanoid.json "skirt_links": off (false, the default), links (true) or links with cones ("cone"). */
    enum Mode { OFF, LINKS, CONE }

    /** A skirt has at least this many strands in one piece of cloth. */
    static final int MIN_STRANDS = 3;
    /** Strands that share no vertices with a strand a link may pass over to reach its next neighbour round the skirt. */
    static final int MAX_SKIP = 2;
    /**
     * Link compression limit, share of the rest distance: looser than AntiClip's 0.35, which kept 叶瞬光's side
     * panels shaking against the thighs seated (4.5 reversals per second, 2.6 at 0.6).
     */
    static final float LINK_COMPRESSION = 0.6f;

    private SkirtLinks() {}

    /**
     * The springs with the skirts' strands linked (stretch: how far a link may stretch, share of its rest distance;
     * humanoid.json "skirt_link_stretch"); the same when the mode is off or no skirt is found.
     */
    static SpringBonesProto apply(SpringBonesProto springs, AntiClip.Skeleton skeleton, int[] vertexJoints,
        float[] weights, Mode mode, float stretch) {
        if (mode == Mode.OFF || springs == null || springs.joints().isEmpty()) {
            return springs;
        }
        var names = skeleton.names();
        var parents = skeleton.parents();
        var pivots = skeleton.pivots();
        var named = Arrays.asList(names);
        var allBody = named.indexOf("AllBody");
        var leftLeg = named.indexOf("LeftLeg");
        var rightLeg = named.indexOf("RightLeg");
        if (allBody < 0 || leftLeg < 0 || rightLeg < 0) {
            return springs;
        }
        var hipsY = pivots[3 * allBody + 1] / 16f;
        var axis = pivot(pivots, leftLeg).add(pivot(pivots, rightLeg)).mul(0.5f);
        var joints = springs.joints();
        var bones = names.length;
        var jointOfBone = new int[bones];
        Arrays.fill(jointOfBone, -1);
        for (var j = 0; j < joints.size(); j++) {
            jointOfBone[joints.get(j).bone()] = j;
        }
        // Joints already linked (AntiClip's hems) stay as they are.
        var linkedBefore = new HashSet<Integer>();
        for (var link : springs.links()) {
            linkedBefore.add(link.a());
            linkedBefore.add(link.b());
        }
        var strands = SpringTune.strands(springs, skeleton);
        // Each joint's nearest spring joint above it.
        var up = new int[joints.size()];
        for (var j = 0; j < joints.size(); j++) {
            up[j] = -1;
            for (var at = parents[joints.get(j).bone()]; at >= 0; at = parents[at]) {
                if (jointOfBone[at] >= 0) {
                    up[j] = jointOfBone[at];
                    break;
                }
            }
        }
        var below = new ArrayList<List<Integer>>(joints.size());
        for (var j = 0; j < joints.size(); j++) {
            below.add(new ArrayList<>());
        }
        for (var j = 0; j < joints.size(); j++) {
            if (up[j] >= 0) {
                below.get(up[j]).add(j);
            }
        }
        // Strands: top joint and the path down.
        var paths = new ArrayList<int[]>();
        var strandOfBone = new int[bones];
        Arrays.fill(strandOfBone, -1);
        for (var j = 0; j < joints.size(); j++) {
            var bone = joints.get(j).bone();
            if (strands.above()[j] != 0 || !"torso".equals(strands.hung()[j]) || !strands.reaches(j, hipsY)
                || SpringTune.BREAST_BONE.matcher(names[bone]).matches()) {
                continue;
            }
            var path = new ArrayList<Integer>();
            for (int at = j; at >= 0; ) {
                path.add(at);
                var stem = stem(names[joints.get(at).bone()]);
                var next = -1;
                for (var k : below.get(at)) {
                    if (next < 0 || better(k, next, stem, joints, names, strands)) {
                        next = k;
                    }
                }
                at = next;
            }
            if (path.stream().anyMatch(k -> linkedBefore.contains(joints.get(k).bone()))) {
                continue;
            }
            strandOfBone[bone] = paths.size();
            paths.add(path.stream().mapToInt(Integer::intValue).toArray());
        }
        if (paths.size() < MIN_STRANDS) {
            return springs;
        }
        // Each bone's strand: the nearest strand top at or above it.
        var owner = new int[bones];
        for (var b = 0; b < bones; b++) {
            owner[b] = -1;
            for (var at = b; at >= 0; at = parents[at]) {
                if (strandOfBone[at] >= 0) {
                    owner[b] = strandOfBone[at];
                    break;
                }
            }
        }
        // Vertices two strands share.
        var shared = new HashMap<Long, Integer>();
        var seen = new int[4];
        for (var v = 0; v < weights.length / 4; v++) {
            var n = 0;
            for (var k = 0; k < 4; k++) {
                var bone = vertexJoints[v * 4 + k];
                if (weights[v * 4 + k] <= AntiClip.BODY_WEIGHT || bone < 0 || bone >= bones || owner[bone] < 0) {
                    continue;
                }
                var known = false;
                for (var i = 0; i < n; i++) {
                    known |= seen[i] == owner[bone];
                }
                if (!known) {
                    seen[n++] = owner[bone];
                }
            }
            for (var x = 0; x < n; x++) {
                for (var y = x + 1; y < n; y++) {
                    shared.merge(key(seen[x], seen[y], paths.size()), 1, Integer::sum);
                }
            }
        }
        // Pieces of cloth: strands joined by shared vertices.
        var piece = new int[paths.size()];
        for (var s = 0; s < piece.length; s++) {
            piece[s] = s;
        }
        for (var entry : shared.entrySet()) {
            if (entry.getValue() >= AntiClip.HEM_SHARED_VERTICES) {
                var a = find(piece, (int)(entry.getKey() / paths.size()));
                var b = find(piece, (int)(entry.getKey() % paths.size()));
                piece[Math.max(a, b)] = Math.min(a, b);
            }
        }
        var members = new HashMap<Integer, List<Integer>>();
        for (var s = 0; s < piece.length; s++) {
            members.computeIfAbsent(find(piece, s), k -> new ArrayList<>()).add(s);
        }
        // Neighbours round the legs' axis within each piece: each strand links to the next one that shares vertices
        // with it, past at most MAX_SKIP that do not (a bow or a ribbon on the skirt between two of its strands).
        var pairs = new ArrayList<int[]>();
        var paired = new HashSet<Long>();
        var skirts = 0;
        for (var list : members.values()) {
            if (list.size() < MIN_STRANDS) {
                continue;
            }
            var bearing = new HashMap<Integer, Double>();
            for (var s : list) {
                var top = pivot(pivots, joints.get(paths.get(s)[0]).bone());
                bearing.put(s, Math.atan2(top.x - axis.x, -(top.z - axis.z)));
            }
            list.sort((a, b) -> Double.compare(bearing.get(a), bearing.get(b)));
            var before = pairs.size();
            for (var i = 0; i < list.size(); i++) {
                for (var step = 1; step <= Math.min(MAX_SKIP + 1, list.size() - 1); step++) {
                    var a = list.get(i);
                    var b = list.get((i + step) % list.size());
                    var pair = key(a, b, paths.size());
                    if (shared.getOrDefault(pair, 0) >= AntiClip.HEM_SHARED_VERTICES) {
                        if (paired.add(pair)) {
                            pairs.add(new int[] {a, b});
                        }
                        break;
                    }
                }
            }
            skirts += pairs.size() > before ? 1 : 0;
        }
        if (pairs.isEmpty()) {
            return springs;
        }
        var linked = new boolean[paths.size()];
        pairs.forEach(pair -> {
            linked[pair[0]] = true;
            linked[pair[1]] = true;
        });
        // One chain per linked strand: its joints' colliders together.
        var out = springs.toBuilder();
        var chains = new ArrayList<SpringChainProto>(springs.chains());
        var chainOf = new HashMap<List<Integer>, Integer>();
        var jointList = new ArrayList<SpringJointProto>(joints);
        var rest = SpringTune.restRotations(skeleton);
        var strandCount = 0;
        var coned = 0;
        var replaced = 0;
        for (var s = 0; s < paths.size(); s++) {
            if (!linked[s]) {
                continue;
            }
            strandCount++;
            var path = paths.get(s);
            var union = new java.util.TreeSet<Integer>();
            for (var j : path) {
                var colliders = chains.get(joints.get(j).chain()).colliders();
                for (var k = 0; k < colliders.size(); k++) {
                    union.add(colliders.getInt(k));
                }
            }
            var center = chains.get(joints.get(path[0]).chain()).center();
            var chainKey = new ArrayList<>(union);
            chainKey.add(-1 - center);
            var chain = chainOf.computeIfAbsent(List.copyOf(chainKey), k -> {
                var builder = SpringChainProto.newBuilder().setCenter(center);
                for (var collider : union) {
                    builder.addColliders((int)collider);
                }
                chains.add(builder.build());
                return chains.size() - 1;
            });
            for (var level = 0; level < path.length; level++) {
                var j = path[level];
                var joint = jointList.get(j).withChain(chain);
                var free = joint.limit() == 0;
                if ((free || mode == Mode.CONE && level > 0) && rest[joint.bone()] != null) {
                    var direction = new Vector3f(joint.tail().getFloat(0), joint.tail().getFloat(1),
                        joint.tail().getFloat(2)).sub(pivot(pivots, joint.bone()));
                    if (direction.lengthSquared() > 1e-12f) {
                        direction.normalize();
                        var frame = new Quaternionf().rotationTo(0f, 1f, 0f, direction.x, direction.y, direction.z);
                        joint = joint.toBuilder().setLimit(HumanoidSource.SpringLimit.CONE).clearLimitRotation()
                            .addLimitRotation(frame.x, frame.y, frame.z, frame.w)
                            .setLimitAngle(AntiClip.HEM_SWING_LIMIT).setLimitYaw(0f).build();
                        coned++;
                        replaced += free ? 0 : 1;
                    }
                }
                jointList.set(j, joint);
            }
        }
        var links = 0;
        for (var pair : pairs) {
            var p = paths.get(pair[0]);
            var q = paths.get(pair[1]);
            for (var level = 0; level < Math.min(p.length, q.length); level++) {
                var a = joints.get(p[level]);
                var b = joints.get(q[level]);
                var distance = tail(a).distance(tail(b));
                if (distance > 1e-4f) {
                    out.addLinks(SpringLinkProto.newBuilder().setA(a.bone()).setB(b.bone()).setRest(distance).build());
                    links++;
                }
            }
        }
        if (springs.links().isEmpty()) {
            out.setLinkStretch(stretch).setLinkCompression(LINK_COMPRESSION);
        }
        out.clearJoints();
        jointList.forEach(out::addJoints);
        out.clearChains();
        chains.forEach(out::addChains);
        System.out.println("[YSM] skirt links (" + mode.name().toLowerCase() + "): " + skirts + " skirts, "
            + strandCount + " strands, " + links + " links stretching at most "
            + (springs.links().isEmpty() ? stretch : springs.linkStretch()) + "; " + coned + " joints with a "
            + Math.round(Math.toDegrees(AntiClip.HEM_SWING_LIMIT)) + " degree cone, " + replaced
            + " of them in place of their swing limit");
        return out.build();
    }

    /** Whether joint k continues a strand whose joint has this name stem better than joint other. */
    private static boolean better(int k, int other, String stem, List<SpringJointProto> joints, String[] names,
        SpringTune.Strands strands) {
        var kStem = stem(names[joints.get(k).bone()]).equals(stem);
        var otherStem = stem(names[joints.get(other).bone()]).equals(stem);
        if (kStem != otherStem) {
            return kStem;
        }
        if (strands.below()[k] != strands.below()[other]) {
            return strands.below()[k] > strands.below()[other];
        }
        return joints.get(k).bone() < joints.get(other).bone();
    }

    /** A bone name up to its first digit (スカート_3_2: スカート_; 左qd1_3_0: 左qd). */
    private static String stem(String name) {
        var end = 0;
        while (end < name.length() && !Character.isDigit(name.charAt(end))) {
            end++;
        }
        return name.substring(0, end);
    }

    private static long key(int a, int b, int count) {
        return (long)Math.min(a, b) * count + Math.max(a, b);
    }

    private static int find(int[] parent, int s) {
        while (parent[s] != s) {
            parent[s] = parent[parent[s]];
            s = parent[s];
        }
        return s;
    }

    private static Vector3f tail(SpringJointProto joint) {
        return new Vector3f(joint.tail().getFloat(0), joint.tail().getFloat(1), joint.tail().getFloat(2));
    }

    /** A bone's pivot in model units (the skeleton keeps pixels). */
    private static Vector3f pivot(float[] pivots, int bone) {
        return new Vector3f(pivots[3 * bone], pivots[3 * bone + 1], pivots[3 * bone + 2]).div(16f);
    }
}
