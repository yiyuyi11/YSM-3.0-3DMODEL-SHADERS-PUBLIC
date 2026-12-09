package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringBonesProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringChainProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringClothPairProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringLinkProto;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import org.joml.Vector3f;

/**
 * The whole-body cloth island (humanoid.json "cloth_solver": "xpbd_body"): the spring joints of a model whose parts
 * collide with each other ({@link #covers}) solve as one XPBD system, so parts that touch (hair, veils, skirts,
 * ribbons, accessories) push each other within one step instead of one after the other through colliders.
 * <ul>
 * <li><b>Members</b>: every spring joint but the breasts ({@link SpringTune#BREAST_BONE}), which keep their cone about
 * the animated pose, and the arms' (joints hanging from LeftArm, LeftForeArm, LeftHand or the right ones: sleeves and
 * arm ribbons), whose contacts with the hands and legs the island keeps far less steadily than the per-joint path
 * (莉莉: sleeve flips 223 against 39); the joints below either stay out too, and their colliders stay as they are. As
 * the native takes them, a joint below an island joint and the partner of an island joint's link join too. Cloth group
 * 1 for the joints the head carries, 2 for the others.</li>
 * <li><b>Links</b>: the model's own joints between simulated bones neither of which hangs from the other (MMD joints
 * between neighbouring strips of a skirt or a veil) link their island joints at their rest distance.</li>
 * <li><b>Contacts</b>: a collider the island moves (on an island joint's bone or below it) that an island joint's chain
 * names becomes a pair of the two joints' segments (each joint's bone from its head to its tail) and leaves that
 * chain, so an island joint is never pushed by another one's collider. The MMD conversion encodes the model's
 * collision groups and masks in these lists ({@link MmdPhysics}), so the pairs follow the author's intent. Colliders
 * on the skeleton and on joints outside the island stay colliders. Near the hips headwear and cloth segments
 * ({@link HipClothContacts}' groups) also touch wherever they can reach each other, named or not. A named pair keeps
 * its segments their hit radii apart ({@link MmdPhysics} sizes a hit radius to the rest clearance from every collider
 * the joint may touch, while the bodies of neighbouring parts often overlap at rest and would keep them touching: veil
 * switches 2015 against 723), a pair near the hips their radii (the hit radius or the largest collider on the bone),
 * but no farther than their rest distance less {@link HipClothContacts#REST_GAP}; a pair closer than
 * {@link HipClothContacts#MIN_RADIUS} at rest never touches, and neither does one out of reach (a segment stays within
 * its spring joints' length, and the island's tether slack, of the animated bone they hang from).</li>
 * <li><b>Layers</b>: chains joined by links make a sheet. Near pairs vote, by their radial offset from a vertical
 * axis, which sheet lies outside which: the head's for two parts the head carries (it sits ahead of the hips), the
 * legs' centre line otherwise. A sheet lies a layer above every sheet inside it (innermost 1); every island joint gets
 * its sheet's layer and its segment's outward direction, away from the head's axis for the parts the head carries and
 * the legs' for the others. Of two touching segments in different layers the native pushes only the outer one, out
 * along the inner one's outward direction; two of one layer share the push by their inverse masses. A chain that lies
 * inside a chain at one near pair and outside it at another (a strand passing through a veil) crosses it: its pairs
 * with that chain's sheet are left out, keeping only its tether.</li>
 * </ul>
 */
final class ClothIsland {
    private ClothIsland() {}

    /**
     * Whether the model's simulated parts collide with each other: a collider rides on a spring joint's bone (or below
     * it), or the model has joints between neighbouring strips (crossJoints: flat bone pairs). A model without either
     * (VRM) gains nothing over the hip island ({@link HipClothContacts#island}) and is less stable whole-body (Endfield
     * Chen settles 1.35 s after a stop instead of 0.5 s).
     */
    static boolean covers(SpringBonesProto springs, AntiClip.Skeleton skeleton, int[] crossJoints) {
        if (springs == null || springs.joints().isEmpty())
            return false;
        if (crossJoints.length > 0)
            return true;
        var jointOf = jointOf(springs, skeleton);
        for (var collider : springs.colliders())
            if (owner(skeleton.parents(), jointOf, collider.bone()) >= 0)
                return true;
        return false;
    }

    /**
     * The springs with the island's joints tagged (cloth group, layer, outward direction), their links, their chains
     * without the colliders the island moves and the island's contact pairs. crossJoints: flat bone pairs, the model's
     * own joints between neighbouring strips.
     */
    static SpringBonesProto apply(SpringBonesProto springs, AntiClip.Skeleton skeleton, int[] crossJoints) {
        if (springs == null || springs.joints().isEmpty())
            return springs;
        var joints = springs.joints();
        var count = skeleton.names().length;
        var jointOf = jointOf(springs, skeleton);
        var member = members(springs, skeleton, jointOf);
        // Segments: the island joints' bones, in joint order.
        var segmentOf = new int[count];
        Arrays.fill(segmentOf, -1);
        var segmentBones = new IntArrayList();
        for (int i = 0; i < joints.size(); i++) {
            if (member[i]) {
                segmentOf[joints.get(i).bone()] = segmentBones.size();
                segmentBones.add(joints.get(i).bone());
            }
        }
        if (segmentBones.isEmpty())
            return springs;
        var links = new ArrayList<>(springs.links());
        var linked = new HashSet<Long>();
        for (var link : links)
            linked.add(HipClothContacts.pairKey(link.a(), link.b()));
        for (int i = 0; i + 1 < crossJoints.length; i += 2) {
            int a = crossJoints[i];
            int b = crossJoints[i + 1];
            if (a < 0 || b < 0 || a >= count || b >= count || segmentOf[a] < 0 || segmentOf[b] < 0
                || HipClothContacts.ancestor(skeleton, a, b) || HipClothContacts.ancestor(skeleton, b, a)
                || !linked.add(HipClothContacts.pairKey(a, b)))
                continue;
            var rest = HipClothContacts.point(joints.get(jointOf[a]).tail())
                .distance(HipClothContacts.point(joints.get(jointOf[b]).tail()));
            links.add(SpringLinkProto.newBuilder().setA(a).setB(b).setRest(rest).build());
        }
        var crossLinks = links.size() - springs.links().size();

        // The colliders the island moves: those whose nearest joint at or above is an island joint. An island joint's
        // chain drops them; one that keeps tails out pairs the two joints' segments, unless the joint's own swing
        // carries it.
        var colliders = springs.colliders();
        var carrier = new int[colliders.size()];
        for (int c = 0; c < carrier.length; c++) {
            var owner = owner(skeleton.parents(), jointOf, colliders.get(c).bone());
            carrier[c] = owner >= 0 && member[owner] ? owner : -1;
        }
        var chainIndex = new HashMap<SpringChainProto, Integer>();
        var chains = new ArrayList<SpringChainProto>();
        var chainOf = new int[joints.size()];
        var named = new TreeSet<Long>();
        var dropped = 0;
        for (int i = 0; i < joints.size(); i++) {
            var joint = joints.get(i);
            var chain = springs.chains().get(joint.chain());
            if (member[i]) {
                var listed = chain.colliders();
                var kept = new IntArrayList(listed.size());
                for (int k = 0; k < listed.size(); k++) {
                    var c = listed.getInt(k);
                    if (carrier[c] < 0) {
                        kept.add(c);
                        continue;
                    }
                    dropped++;
                    var collider = colliders.get(c);
                    if (collider.type() == 0 && !HipClothContacts.ancestor(skeleton, joint.bone(), collider.bone()))
                        named.add(HipClothContacts.pairKey(segmentOf[joint.bone()],
                            segmentOf[joints.get(carrier[c]).bone()]));
                }
                if (kept.size() < listed.size())
                    chain = chain.toBuilder().clearColliders().addAllColliders(kept).build();
            }
            chainOf[i] = chainIndex.computeIfAbsent(chain, key -> {
                chains.add(key);
                return chains.size() - 1;
            });
        }

        var head = new boolean[segmentBones.size()];
        for (int s = 0; s < head.length; s++)
            head[s] = region(skeleton, segmentBones.getInt(s)) == Region.HEAD;
        var baked = bake(springs, skeleton, jointOf, segmentOf, segmentBones, head, named, links);
        var out = springs.toBuilder().clearJoints().clearChains().addAllChains(chains).clearLinks().addAllLinks(links);
        var headwear = 0;
        for (int i = 0; i < joints.size(); i++) {
            var joint = joints.get(i).toBuilder().setChain(chainOf[i]);
            var s = segmentOf[joints.get(i).bone()];
            if (s >= 0) {
                var outward = baked.outward()[s];
                joint.setClothGroup(head[s] ? 1 : 2).setClothLayer(baked.layer()[s])
                    .addClothOutward(outward.x, outward.y, outward.z);
                headwear += head[s] ? 1 : 0;
            }
            out.addJoints(joint.build());
        }
        out.addAllClothPairs(baked.pairs());
        System.out.printf(Locale.ROOT,
            "[YSM] whole-body cloth island (XPBD): %d of %d spring joints (%d the head carries; breasts and arms stay "
                + "out), %d cross links; %d chain entries of colliders the island moves dropped for %d segment pairs, "
                + "%d pairs near the hips; %d layers, %d contact pairs (%d left out as touching at rest, %d as out of "
                + "reach, %d as crossing at rest)%n",
            segmentBones.size(), joints.size(), headwear, crossLinks, dropped, named.size(), baked.hip(),
            baked.layers(), baked.pairs().size(), baked.touching(), baked.unreachable(), baked.crossing());
        return out.build();
    }

    /**
     * Per joint, whether it joins the island: every joint but the breasts', the arms' and those below them, and as the
     * native takes them, a joint below an island joint and a link's partner.
     */
    private static boolean[] members(SpringBonesProto springs, AntiClip.Skeleton skeleton, int[] jointOf) {
        var joints = springs.joints();
        var parents = skeleton.parents();
        var member = new boolean[joints.size()];
        for (int i = 0; i < member.length; i++) {
            member[i] = region(skeleton, joints.get(i).bone()) != Region.ARM;
            for (int node = joints.get(i).bone(); node >= 0 && member[i]; node = parents[node])
                member[i] = jointOf[node] < 0 || !SpringTune.BREAST_BONE.matcher(skeleton.names()[node]).matches();
        }
        for (var grown = true; grown;) {
            grown = false;
            for (int i = 0; i < member.length; i++) {
                var above = owner(parents, jointOf, parents[joints.get(i).bone()]);
                if (!member[i] && above >= 0 && member[above])
                    member[i] = grown = true;
            }
            for (var link : springs.links()) {
                int a = jointOf[link.a()];
                int b = jointOf[link.b()];
                if (a >= 0 && b >= 0 && member[a] != member[b])
                    member[a] = member[b] = grown = true;
            }
        }
        return member;
    }

    /**
     * The island's contacts from the rest pose: the named segment pairs and, near the hips, every headwear and cloth
     * segment pair of different chains; their layers and outward directions. head: per segment, whether the head
     * carries it.
     */
    private static Baked bake(SpringBonesProto springs, AntiClip.Skeleton skeleton, int[] jointOf, int[] segmentOf,
        IntArrayList segmentBones, boolean[] head, TreeSet<Long> named, List<SpringLinkProto> links) {
        var parents = skeleton.parents();
        var joints = springs.joints();
        var n = segmentBones.size();
        var heads = new Vector3f[n];
        var tails = new Vector3f[n];
        var radii = new float[n];
        var chain = new int[n];
        var anchors = new Vector3f[n];
        var reach = new float[n];
        for (int s = 0; s < n; s++) {
            int bone = segmentBones.getInt(s);
            var joint = joints.get(jointOf[bone]);
            heads[s] = HipClothContacts.pivot(skeleton, bone);
            tails[s] = HipClothContacts.point(joint.tail());
            radii[s] = joint.hitRadius();
            // A chain: the topmost island joint at or above.
            chain[s] = s;
            for (int node = parents[bone]; node >= 0; node = parents[node])
                if (segmentOf[node] >= 0)
                    chain[s] = segmentOf[node];
            // The segment stays within its spring joints' length (any simulated ones above the island included),
            // and the island's tether slack, of the animated bone the topmost one hangs from.
            var top = bone;
            var length = 0f;
            for (int node = bone; node >= 0; node = parents[node]) {
                if (jointOf[node] >= 0) {
                    top = node;
                    length += HipClothContacts.pivot(skeleton, node)
                        .distance(HipClothContacts.point(joints.get(jointOf[node]).tail()));
                }
            }
            anchors[s] = HipClothContacts.pivot(skeleton, top);
            reach[s] = length * (1f + HipClothContacts.TETHER_SLACK);
        }
        for (var collider : springs.colliders())
            if (collider.type() == 0 && segmentOf[collider.bone()] >= 0)
                radii[segmentOf[collider.bone()]] = Math.max(radii[segmentOf[collider.bone()]], collider.radius());
        // Near the hips: headwear and cloth segments of different chains, a joint in the group of the nearest grouped
        // joint at or above it.
        var keys = new TreeSet<>(named);
        var nearHips = new HashSet<Long>();
        var groups = HipClothContacts.groups(springs, skeleton, false);
        if (groups != null) {
            var solved = new HipClothContacts.Group[n];
            for (int s = 0; s < n; s++)
                for (int node = segmentBones.getInt(s); node >= 0 && solved[s] == null; node = parents[node])
                    solved[s] = groups[node];
            for (int a = 0; a < n; a++)
                for (int b = a + 1; b < n; b++)
                    if (solved[a] != null && solved[b] != null && solved[a] != solved[b] && chain[a] != chain[b])
                        nearHips.add(HipClothContacts.pairKey(a, b));
        }
        keys.addAll(nearHips);
        var hip = keys.size() - named.size();
        var body = bodyAxis(skeleton);
        var headAxis = headAxis(springs, skeleton, body);
        var pairs = new ArrayList<Pair>();
        var touching = 0;
        var unreachable = 0;
        var p = new Vector3f();
        var q = new Vector3f();
        for (long key : keys) {
            int a = (int)(key >>> 32);
            int b = (int)key;
            HipClothContacts.closest(heads[a], tails[a], heads[b], tails[b], p, q);
            var rest = p.distance(q);
            var contact = nearHips.contains(key) ? radii[a] + radii[b]
                : joints.get(jointOf[segmentBones.getInt(a)]).hitRadius()
                    + joints.get(jointOf[segmentBones.getInt(b)]).hitRadius();
            var distance = Math.min(contact, rest - HipClothContacts.REST_GAP);
            if (distance < HipClothContacts.MIN_RADIUS) {
                touching++;
                continue;
            }
            if (anchors[a].distance(anchors[b]) > reach[a] + reach[b] + distance) {
                unreachable++;
                continue;
            }
            pairs.add(new Pair(a, b, rest, distance, radial(p, q, head[a] && head[b] ? headAxis : body)));
        }
        // Sheets: chains joined by links.
        var sheet = new int[n];
        for (int s = 0; s < n; s++)
            sheet[s] = s;
        for (var link : links) {
            var a = segmentOf[link.a()];
            var b = segmentOf[link.b()];
            if (a >= 0 && b >= 0)
                sheet[HipClothContacts.find(sheet, chain[a])] = HipClothContacts.find(sheet, chain[b]);
        }
        for (int s = 0; s < n; s++)
            sheet[s] = HipClothContacts.find(sheet, chain[s]);
        // A chain crossing another at rest leaves out its pairs with that chain's sheet.
        var ranges = new HashMap<Long, float[]>();
        for (var pair : pairs) {
            if (pair.rest() >= HipClothContacts.LAYER_WINDOW || chain[pair.a()] == chain[pair.b()])
                continue;
            // How far the lower chain lies outside the higher one.
            var offset = chain[pair.a()] < chain[pair.b()] ? pair.radial() : -pair.radial();
            var range = ranges.computeIfAbsent(HipClothContacts.pairKey(chain[pair.a()], chain[pair.b()]),
                key -> new float[] {Float.MAX_VALUE, -Float.MAX_VALUE});
            range[0] = Math.min(range[0], offset);
            range[1] = Math.max(range[1], offset);
        }
        // Directed: a chain and a sheet whose pairs are left out.
        var excluded = new HashSet<Long>();
        for (var entry : ranges.entrySet()) {
            var range = entry.getValue();
            if (range[0] < -HipClothContacts.CROSS_DEPTH && range[1] > HipClothContacts.CROSS_DEPTH) {
                int a = (int)(entry.getKey() >>> 32);
                int b = (int)(long)entry.getKey();
                excluded.add(((long)a << 32) | sheet[b]);
                excluded.add(((long)b << 32) | sheet[a]);
            }
        }
        var kept = new ArrayList<Pair>();
        for (var pair : pairs) {
            long a = chain[pair.a()];
            long b = chain[pair.b()];
            if (!excluded.contains((a << 32) | sheet[pair.b()]) && !excluded.contains((b << 32) | sheet[pair.a()]))
                kept.add(pair);
        }
        // Layers: near pairs vote which sheet lies outside; a sheet outside another lies a layer above it at least.
        var votes = new HashMap<Long, float[]>();
        for (var pair : kept) {
            int a = sheet[pair.a()];
            int b = sheet[pair.b()];
            if (a == b || pair.rest() >= HipClothContacts.LAYER_WINDOW)
                continue;
            var share = pair.radial() / Math.max(pair.rest(), 1e-6f);
            var weight = share * share * (float)Math.exp(-pair.rest() / HipClothContacts.VOTE_FALLOFF);
            // [the lower sheet outside, the higher sheet outside]
            var vote = votes.computeIfAbsent(HipClothContacts.pairKey(a, b), key -> new float[2]);
            vote[(pair.radial() > 0f) == (a < b) ? 0 : 1] += weight;
        }
        var sheetLayer = HipClothContacts.layers(n, sheet, votes);
        var layer = new int[n];
        var outward = new Vector3f[n];
        var layers = 0;
        for (int s = 0; s < n; s++) {
            layer[s] = sheetLayer[sheet[s]];
            layers = Math.max(layers, layer[s]);
            outward[s] = outward(new Vector3f(heads[s]).add(tails[s]).mul(0.5f), head[s] ? headAxis : body);
        }
        var out = new ArrayList<SpringClothPairProto>(kept.size());
        for (var pair : kept) {
            out.add(SpringClothPairProto.newBuilder().setA(segmentBones.getInt(pair.a()))
                .setB(segmentBones.getInt(pair.b())).setDistance(pair.distance()).build());
        }
        return new Baked(layer, outward, out, layers, hip, touching, unreachable, pairs.size() - kept.size());
    }

    /** The part a bone hangs from: the nearest of the head (neck included) and the arms above it, else the body. */
    private static Region region(AntiClip.Skeleton skeleton, int bone) {
        for (int node = bone; node >= 0; node = skeleton.parents()[node]) {
            switch (skeleton.names()[node]) {
                case "Head", "MHead", "AllHead" -> {
                    return Region.HEAD;
                }
                case "LeftArm", "LeftForeArm", "LeftHand", "RightArm", "RightForeArm", "RightHand" -> {
                    return Region.ARM;
                }
                default -> {
                }
            }
        }
        return Region.BODY;
    }

    /** A point on the body's vertical axis: the legs' centre (else DownBody's pivot, else the origin). */
    private static Vector3f bodyAxis(AntiClip.Skeleton skeleton) {
        var names = Arrays.asList(skeleton.names());
        var left = names.indexOf("LeftLeg");
        var right = names.indexOf("RightLeg");
        var hips = names.indexOf("DownBody");
        return left >= 0 && right >= 0
            ? HipClothContacts.pivot(skeleton, left).add(HipClothContacts.pivot(skeleton, right)).mul(0.5f)
            : hips >= 0 ? HipClothContacts.pivot(skeleton, hips) : new Vector3f();
    }

    /** A point on the head's vertical axis: its anti-clip proxy capsule's centre, else its bone's pivot. */
    private static Vector3f headAxis(SpringBonesProto springs, AntiClip.Skeleton skeleton, Vector3f body) {
        var head = Arrays.asList(skeleton.names()).indexOf("Head");
        if (head < 0)
            return body;
        for (var capsule : springs.body())
            if (capsule.bone() == head)
                return HipClothContacts.point(capsule.head()).add(HipClothContacts.point(capsule.tail())).mul(0.5f);
        return HipClothContacts.pivot(skeleton, head);
    }

    /** The horizontal unit direction from the vertical axis through axis to point (+Z, the back, on the axis). */
    private static Vector3f outward(Vector3f point, Vector3f axis) {
        var out = new Vector3f(point.x - axis.x, 0f, point.z - axis.z);
        return out.lengthSquared() > 1e-12f ? out.normalize() : new Vector3f(0f, 0f, 1f);
    }

    /** How far p lies outside q, radially from the vertical axis through axis at their middle. */
    private static float radial(Vector3f p, Vector3f q, Vector3f axis) {
        return new Vector3f(p).sub(q).dot(outward(new Vector3f(p).add(q).mul(0.5f), axis));
    }

    /** Per bone, the index of its spring joint, or -1. */
    private static int[] jointOf(SpringBonesProto springs, AntiClip.Skeleton skeleton) {
        var jointOf = new int[skeleton.names().length];
        Arrays.fill(jointOf, -1);
        for (int i = 0; i < springs.joints().size(); i++)
            jointOf[springs.joints().get(i).bone()] = i;
        return jointOf;
    }

    /** The joint of the bone or of the nearest bone above it that has one, or -1. */
    private static int owner(int[] parents, int[] jointOf, int bone) {
        for (int node = bone; node >= 0; node = parents[node])
            if (jointOf[node] >= 0)
                return jointOf[node];
        return -1;
    }

    /** The body parts the island tells apart: the arms' joints stay out, the head's go around its own axis. */
    private enum Region { BODY, HEAD, ARM }

    /** Two island segments that may touch: rest distance, contact distance, and how far a lies outside b at rest. */
    private record Pair(int a, int b, float rest, float distance, float radial) {}

    /**
     * Per segment its layer and outward direction; the pairs kept, the layer count, how many pairs the hips added and
     * how many were left out as touching at rest, out of reach and crossing at rest.
     */
    private record Baked(int[] layer, Vector3f[] outward, List<SpringClothPairProto> pairs, int layers, int hip,
        int touching, int unreachable, int crossing) {}
}
