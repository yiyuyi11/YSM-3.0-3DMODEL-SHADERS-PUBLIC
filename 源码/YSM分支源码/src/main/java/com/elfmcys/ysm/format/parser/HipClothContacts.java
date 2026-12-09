package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringBonesProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringClothPairProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringColliderProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.SpringLinkProto;
import it.unimi.dsi.fastutil.floats.FloatList;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import org.joml.Vector3f;

/**
 * Adds a bounded set of opt-in contacts between headwear and clothes near the hips, or tags those two groups for the
 * native cloth island ("cloth_solver": "xpbd"; the whole-body island, {@link ClothIsland}, shares its groups and
 * baking rules).
 */
final class HipClothContacts {
    private static final Pattern HEADWEAR = Pattern.compile("hair|头纱|頭紗");
    private static final int MAX_CONTACTS_PER_JOINT = 2;
    private static final float SEARCH_GAP = 0.11f;
    /** A contact keeps at least this much of the rest clearance between its two sides. */
    static final float REST_GAP = 0.0015f;
    /** Contacts that would keep their sides less than this far apart never touch. */
    static final float MIN_RADIUS = 0.004f;
    /** Island segment pairs closer than this at rest decide which chain lies outside which, and which cross. */
    static final float LAYER_WINDOW = 0.2f;
    /** A chain radially inside another by more than this at one such pair and outside by as much at another crosses it. */
    static final float CROSS_DEPTH = 0.01f;
    /** A sheet lies outside another when it holds this share of their pairs' radial votes. */
    private static final float LAYER_SHARE = 0.75f;
    /** A pair's radial vote falls off with its rest distance over this many model units. */
    static final float VOTE_FALLOFF = 0.05f;
    /** The native cloth island's tether slack (spring_physics.cc kIslandTetherSlack). */
    static final float TETHER_SLACK = 0.02f;
    /** SpringLinkProto.solver: a link only the island's form keeps (its lateral links). */
    static final int SOLVER_ISLAND = 1;
    /** SpringLinkProto.solver: a link only the default springs keep (one the island replaces). */
    static final int SOLVER_DEFAULT = 2;

    private HipClothContacts() {}

    static SpringBonesProto apply(SpringBonesProto springs, AntiClip.Skeleton skeleton, boolean rings) {
        if (springs == null)
            return null;
        var groups = groups(springs, skeleton, rings);
        if (groups == null)
            return springs;
        var colliders = new ArrayList<Capsule>();
        for (int i = 0; i < springs.colliders().size(); i++) {
            var collider = springs.colliders().get(i);
            if (collider.type() == 0 && groups[collider.bone()] != null && collider.radius() >= MIN_RADIUS)
                colliders.add(new Capsule(i, collider, point(collider.head()), point(collider.tail())));
        }

        var out = springs.toBuilder().clearJoints();
        int nextChain = springs.chains().size();
        int nextCollider = springs.colliders().size();
        var headwearContacts = 0;
        var clothContacts = 0;
        var headwearJoints = 0;
        var clothJoints = 0;
        for (var joint : springs.joints()) {
            int bone = joint.bone();
            var group = groups[bone];
            if (group == null) {
                out.addJoints(joint);
                continue;
            }
            var original = springs.chains().get(joint.chain());
            var origin = pivot(skeleton, bone);
            var tail = point(joint.tail());
            var candidates = new ArrayList<Contact>();
            for (var capsule : colliders) {
                var other = capsule.collider.bone();
                if (groups[other] == group || original.colliders().contains(capsule.index)
                    || ancestor(skeleton, bone, other) || ancestor(skeleton, other, bone))
                    continue;
                float distance = MmdPhysics.segmentDistance(origin, tail, capsule.head, capsule.tail);
                float gap = distance - capsule.collider.radius() - joint.hitRadius();
                float radius = Math.min(capsule.collider.radius(), distance - joint.hitRadius() - REST_GAP);
                if (gap > SEARCH_GAP || radius < Math.max(MIN_RADIUS, capsule.collider.radius() * 0.5f))
                    continue;
                candidates.add(new Contact(capsule, gap, radius));
            }
            candidates.sort(Comparator.comparingDouble(contact -> Math.abs(contact.gap)));
            if (candidates.isEmpty()) {
                out.addJoints(joint);
                continue;
            }
            var chain = original.toBuilder();
            int assigned = Math.min(MAX_CONTACTS_PER_JOINT, candidates.size());
            for (int i = 0; i < assigned; i++) {
                var contact = candidates.get(i);
                int index = contact.capsule.index();
                if (contact.radius < contact.capsule.collider.radius()) {
                    index = nextCollider++;
                    out.addColliders(contact.capsule.collider.withRadius(contact.radius));
                }
                chain.addColliders(index);
            }
            out.addChains(chain.build());
            out.addJoints(joint.toBuilder().setChain(nextChain++).build());
            if (group == Group.HEADWEAR) {
                headwearJoints++;
                headwearContacts += assigned;
            } else {
                clothJoints++;
                clothContacts += assigned;
            }
        }
        System.out.printf(Locale.ROOT,
            "[YSM] hip cloth contacts: headwear %d joints / %d pairs, cloth %d joints / %d pairs, %d radius-adjusted colliders%n",
            headwearJoints, headwearContacts, clothJoints, clothContacts, nextCollider - springs.colliders().size());
        return out.build();
    }

    /**
     * Tags the joints {@link #apply} groups for the native cloth island ("cloth_solver": "xpbd"): cloth_group 1 for
     * headwear, 2 for cloth. The native solver takes them, every joint below them and their links as one XPBD island,
     * so a contact between the two groups pushes both sides in the same step instead of one after the other. The
     * island's strands are grouped into pieces and held together by lateral links ({@link ClothPieces}), which
     * replace the links between island joints (crossJoints, flat bone pairs of the model's own joints between
     * neighbouring strips, only decide the pieces). A model without such joints (VRM: no MMD joints) has no pieces to
     * find; with hemLinks (humanoid.json "island_hem_links") its links between island joints (AntiClip's hem links:
     * neighbouring chains level by level, the ring closed where they go all the way round, as Magica Cloth 2's
     * BoneCloth SequentialLoopMesh connects its roots) stay as the island's lateral links instead of leaving the
     * strands unlinked. The island's contacts are baked
     * from the rest pose ({@link #bakeContacts}). The replaced links stay in the model for the default springs
     * (solver {@link #SOLVER_DEFAULT}, the lateral ones {@link #SOLVER_ISLAND}, default_form set): the client's crowd
     * tiers run the island for the local player and the nearest others only, and the rest of a crowd as the model
     * would step without "cloth_solver".
     */
    static SpringBonesProto island(SpringBonesProto springs, AntiClip.Skeleton skeleton, int[] crossJoints,
        boolean rings, boolean hemLinks) {
        if (springs == null)
            return null;
        var groups = groups(springs, skeleton, rings);
        if (groups == null)
            return springs;
        var count = skeleton.names().length;
        var jointOf = new int[count];
        Arrays.fill(jointOf, -1);
        for (int i = 0; i < springs.joints().size(); i++)
            jointOf[springs.joints().get(i).bone()] = i;
        // The group a joint solves in: that of the nearest tagged joint at or above it.
        var solved = new Group[count];
        for (var joint : springs.joints()) {
            for (int node = joint.bone(); node >= 0; node = skeleton.parents()[node]) {
                if (groups[node] != null) {
                    solved[joint.bone()] = groups[node];
                    break;
                }
            }
        }
        var out = springs.toBuilder().clearJoints();
        var tagged = new int[Group.values().length];
        for (var joint : springs.joints()) {
            var group = groups[joint.bone()];
            if (group == null) {
                out.addJoints(joint);
                continue;
            }
            out.addJoints(joint.toBuilder().setClothGroup(group == Group.HEADWEAR ? 1 : 2).build());
            tagged[group.ordinal()]++;
        }
        var island = new boolean[count];
        for (var joint : springs.joints())
            island[joint.bone()] = solved[joint.bone()] != null;
        // hemLinks ("island_hem_links"): without joints between strips there are no pieces; the links the model has
        // between island joints stay.
        var keep = hemLinks && crossJoints.length == 0;
        out.clearLinks();
        for (var link : springs.links())
            if (keep || !island[link.a()] || !island[link.b()])
                out.addLinks(link);
        var lateral = keep ? List.<SpringLinkProto>of() : ClothPieces.links(springs, skeleton, island, crossJoints);
        lateral.forEach(out::addLinks);
        var links = keep ? (int)springs.links().stream().filter(link -> island[link.a()] && island[link.b()]).count()
            : lateral.size();
        var baked = bakeContacts(out.build(), skeleton, solved);
        System.out.printf(Locale.ROOT,
            "[YSM] cloth island (XPBD): %d headwear and %d cloth joints tagged, %d lateral links; %d layers, %d contact "
                + "pairs (%d left out as out of reach, %d as crossing at rest)%n",
            tagged[Group.HEADWEAR.ordinal()], tagged[Group.CLOTH.ordinal()], links, baked.layers(), baked.pairs(),
            baked.unreachable(), baked.crossing());
        // Both solver forms from the one model, each with its links in their original order.
        var forms = baked.springs().toBuilder().clearLinks();
        for (var link : springs.links())
            forms.addLinks(keep || !island[link.a()] || !island[link.b()] ? link : link.withSolver(SOLVER_DEFAULT));
        lateral.forEach(link -> forms.addLinks(link.withSolver(SOLVER_ISLAND)));
        return forms.setDefaultForm(true).build();
    }

    /**
     * The island's contacts from the rest pose. Its segments (each island joint's bone from its head to its tail)
     * touch in pairs of two chains of different groups, or that a chain's colliders name, kept their radii apart but
     * no more than their rest distance less REST_GAP (pairs closer than MIN_RADIUS never touch), and only where they
     * can reach each other: a segment stays within its spring joints' length (simulated ones above the island
     * included), and the island's tether slack, of the animated bone they hang from. Chains joined by links make a
     * sheet. Near pairs vote, by their radial offset from the hip axis (the legs' centre line), which sheet lies
     * outside which; the sheets' layers follow (innermost 1), and every island joint gets its sheet's layer and its
     * segment's outward direction (horizontal, away from the axis). A chain that lies radially inside a chain at one
     * near pair and outside it at another (a strand passing through a veil) crosses it: its pairs with that chain's
     * sheet are left out, keeping only its tether.
     */
    private static Baked bakeContacts(SpringBonesProto springs, AntiClip.Skeleton skeleton, Group[] solved) {
        var count = skeleton.names().length;
        var parents = skeleton.parents();
        var jointOf = new int[count];
        Arrays.fill(jointOf, -1);
        for (int i = 0; i < springs.joints().size(); i++)
            jointOf[springs.joints().get(i).bone()] = i;
        // Segments in joint order.
        var segmentOf = new int[count];
        Arrays.fill(segmentOf, -1);
        var segmentBones = new ArrayList<Integer>();
        for (var joint : springs.joints()) {
            if (solved[joint.bone()] != null) {
                segmentOf[joint.bone()] = segmentBones.size();
                segmentBones.add(joint.bone());
            }
        }
        var n = segmentBones.size();
        var heads = new Vector3f[n];
        var tails = new Vector3f[n];
        var radii = new float[n];
        var chain = new int[n];
        var anchors = new Vector3f[n];
        var reach = new float[n];
        for (int s = 0; s < n; s++) {
            int bone = segmentBones.get(s);
            var joint = springs.joints().get(jointOf[bone]);
            heads[s] = pivot(skeleton, bone);
            tails[s] = point(joint.tail());
            radii[s] = joint.hitRadius();
            // A chain: the topmost island joint at or above.
            chain[s] = s;
            for (int node = parents[bone]; node >= 0; node = parents[node])
                if (segmentOf[node] >= 0)
                    chain[s] = segmentOf[node];
            // The segment stays within its spring joints' length (simulated ones above the island included), and
            // the island's tether slack, of the animated bone the topmost one hangs from.
            var top = bone;
            var length = 0f;
            for (int node = bone; node >= 0; node = parents[node]) {
                if (jointOf[node] >= 0) {
                    top = node;
                    length += pivot(skeleton, node).distance(point(springs.joints().get(jointOf[node]).tail()));
                }
            }
            anchors[s] = pivot(skeleton, top);
            reach[s] = length * (1f + TETHER_SLACK);
        }
        for (var collider : springs.colliders())
            if (collider.type() == 0 && segmentOf[collider.bone()] >= 0)
                radii[segmentOf[collider.bone()]] = Math.max(radii[segmentOf[collider.bone()]], collider.radius());
        // Pairs a chain's colliders name: those an island joint carries.
        var named = new HashSet<Long>();
        for (int s = 0; s < n; s++) {
            var colliders = springs.chains().get(springs.joints().get(jointOf[segmentBones.get(s)]).chain()).colliders();
            for (int i = 0; i < colliders.size(); i++) {
                for (int node = springs.colliders().get(colliders.getInt(i)).bone(); node >= 0; node = parents[node]) {
                    if (jointOf[node] >= 0) {
                        if (segmentOf[node] >= 0)
                            named.add(pairKey(s, segmentOf[node]));
                        break;
                    }
                }
            }
        }
        var axis = hipAxis(skeleton);
        var pairs = new ArrayList<Pair>();
        var unreachable = 0;
        var p = new Vector3f();
        var q = new Vector3f();
        for (int a = 0; a < n; a++) {
            for (int b = a + 1; b < n; b++) {
                if (chain[a] == chain[b]
                    || (solved[segmentBones.get(a)] == solved[segmentBones.get(b)] && !named.contains(pairKey(a, b))))
                    continue;
                closest(heads[a], tails[a], heads[b], tails[b], p, q);
                var rest = p.distance(q);
                var distance = Math.min(radii[a] + radii[b], rest - REST_GAP);
                if (distance < MIN_RADIUS)
                    continue;
                if (anchors[a].distance(anchors[b]) > reach[a] + reach[b] + distance) {
                    unreachable++;
                    continue;
                }
                pairs.add(new Pair(a, b, rest, distance, radial(p, q, axis)));
            }
        }
        // Sheets: chains joined by links.
        var sheet = new int[n];
        for (int s = 0; s < n; s++)
            sheet[s] = s;
        for (var link : springs.links()) {
            var a = segmentOf[link.a()];
            var b = segmentOf[link.b()];
            if (a >= 0 && b >= 0)
                sheet[find(sheet, chain[a])] = find(sheet, chain[b]);
        }
        for (int s = 0; s < n; s++)
            sheet[s] = find(sheet, chain[s]);
        // A chain crossing another at rest leaves out its pairs with that chain's sheet.
        var ranges = new HashMap<Long, float[]>();
        for (var pair : pairs) {
            if (pair.rest() >= LAYER_WINDOW)
                continue;
            // How far the lower chain lies outside the higher one.
            var offset = chain[pair.a()] < chain[pair.b()] ? pair.radial() : -pair.radial();
            var range = ranges.computeIfAbsent(pairKey(chain[pair.a()], chain[pair.b()]),
                key -> new float[] {Float.MAX_VALUE, -Float.MAX_VALUE});
            range[0] = Math.min(range[0], offset);
            range[1] = Math.max(range[1], offset);
        }
        // Directed: a chain and a sheet whose pairs are left out.
        var excluded = new HashSet<Long>();
        for (var entry : ranges.entrySet()) {
            var range = entry.getValue();
            if (range[0] < -CROSS_DEPTH && range[1] > CROSS_DEPTH) {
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
            if (a == b || pair.rest() >= LAYER_WINDOW)
                continue;
            var share = pair.radial() / Math.max(pair.rest(), 1e-6f);
            var weight = share * share * (float)Math.exp(-pair.rest() / VOTE_FALLOFF);
            // [the lower sheet outside, the higher sheet outside]
            var vote = votes.computeIfAbsent(pairKey(a, b), key -> new float[2]);
            vote[(pair.radial() > 0f) == (a < b) ? 0 : 1] += weight;
        }
        var layer = layers(n, sheet, votes);
        var layers = 0;
        for (int s = 0; s < n; s++)
            layers = Math.max(layers, layer[sheet[s]]);
        var out = springs.toBuilder().clearJoints();
        for (var joint : springs.joints()) {
            var s = segmentOf[joint.bone()];
            if (s < 0) {
                out.addJoints(joint);
                continue;
            }
            var outward = outward(new Vector3f(heads[s]).add(tails[s]).mul(0.5f), axis);
            out.addJoints(joint.toBuilder().setClothLayer(layer[sheet[s]])
                .addClothOutward(outward.x, outward.y, outward.z).build());
        }
        for (var pair : kept) {
            out.addClothPairs(SpringClothPairProto.newBuilder().setA(segmentBones.get(pair.a()))
                .setB(segmentBones.get(pair.b())).setDistance(pair.distance()).build());
        }
        return new Baked(out.build(), layers, kept.size(), unreachable, pairs.size() - kept.size());
    }

    /**
     * Per sheet (indexed by its root segment), its layer: 1 for a sheet no other lies inside, else one above the
     * highest sheet inside it, a sheet lying inside another when that holds LAYER_SHARE of their votes. A cycle loses
     * its weakest vote.
     */
    static int[] layers(int n, int[] sheet, HashMap<Long, float[]> votes) {
        var edges = new ArrayList<Edge>();
        var keys = new ArrayList<>(votes.keySet());
        keys.sort(null);
        for (var key : keys) {
            int a = (int)(key >>> 32);
            int b = (int)(long)key;
            var vote = votes.get(key);
            var total = vote[0] + vote[1];
            if (vote[0] > 0f && vote[0] >= LAYER_SHARE * total)
                edges.add(new Edge(b, a, vote[0]));
            else if (vote[1] > 0f && vote[1] >= LAYER_SHARE * total)
                edges.add(new Edge(a, b, vote[1]));
        }
        var sheets = 0;
        for (int s = 0; s < n; s++)
            if (sheet[s] == s)
                sheets++;
        var layer = new int[n];
        while (true) {
            var below = new int[n];
            for (var edge : edges)
                below[edge.outer()]++;
            Arrays.fill(layer, 1);
            var open = new ArrayDeque<Integer>();
            for (int s = 0; s < n; s++)
                if (sheet[s] == s && below[s] == 0)
                    open.add(s);
            var done = 0;
            while (!open.isEmpty()) {
                int inner = open.poll();
                done++;
                for (var edge : edges) {
                    if (edge.inner() != inner)
                        continue;
                    layer[edge.outer()] = Math.max(layer[edge.outer()], layer[inner] + 1);
                    if (--below[edge.outer()] == 0)
                        open.add(edge.outer());
                }
            }
            if (done == sheets)
                return layer;
            edges.remove(edges.stream().min(Comparator.comparingDouble(Edge::weight)).orElseThrow());
        }
    }

    /** The legs' centre line (between LeftLeg and RightLeg), else DownBody's; only x and z count. */
    private static Vector3f hipAxis(AntiClip.Skeleton skeleton) {
        var names = Arrays.asList(skeleton.names());
        var left = names.indexOf("LeftLeg");
        var right = names.indexOf("RightLeg");
        return left >= 0 && right >= 0 ? pivot(skeleton, left).add(pivot(skeleton, right)).mul(0.5f)
            : pivot(skeleton, names.indexOf("DownBody"));
    }

    /** The horizontal unit direction from the hip axis to point (+Z, the back, on the axis). */
    private static Vector3f outward(Vector3f point, Vector3f axis) {
        var out = new Vector3f(point.x - axis.x, 0f, point.z - axis.z);
        return out.lengthSquared() > 1e-12f ? out.normalize() : new Vector3f(0f, 0f, 1f);
    }

    /** How far p lies outside q, radially from the hip axis at their middle. */
    private static float radial(Vector3f p, Vector3f q, Vector3f axis) {
        return new Vector3f(p).sub(q).dot(outward(new Vector3f(p).add(q).mul(0.5f), axis));
    }

    /** The closest points of segments [p0, p1] and [q0, q1] (Ericson, Real-Time Collision Detection 5.1.9). */
    static void closest(Vector3f p0, Vector3f p1, Vector3f q0, Vector3f q1, Vector3f p, Vector3f q) {
        var dp = new Vector3f(p1).sub(p0);
        var dq = new Vector3f(q1).sub(q0);
        var r = new Vector3f(p0).sub(q0);
        var pp = dp.dot(dp);
        var qq = dq.dot(dq);
        var qr = dq.dot(r);
        float s = 0f;
        float t = 0f;
        if (pp < 1e-12f && qq >= 1e-12f) {
            t = clamp01(qr / qq);
        } else if (pp >= 1e-12f) {
            var pr = dp.dot(r);
            if (qq < 1e-12f) {
                s = clamp01(-pr / pp);
            } else {
                var pq = dp.dot(dq);
                var denominator = pp * qq - pq * pq;
                s = denominator > 1e-12f * pp * qq ? clamp01((pq * qr - pr * qq) / denominator) : 0f;
                t = (pq * s + qr) / qq;
                if (t < 0f) {
                    t = 0f;
                    s = clamp01(-pr / pp);
                } else if (t > 1f) {
                    t = 1f;
                    s = clamp01((pq - pr) / pp);
                }
            }
        }
        p.set(p0).fma(s, dp);
        q.set(q0).fma(t, dq);
    }

    private static float clamp01(float value) {
        return Math.min(Math.max(value, 0f), 1f);
    }

    static int find(int[] parent, int node) {
        while (parent[node] != node) {
            parent[node] = parent[parent[node]];
            node = parent[node];
        }
        return node;
    }

    /**
     * Per bone, the group of its joint when that hangs near the hips (null otherwise): headwear by name, cloth when it
     * is one of the gacha style's skirt joints ({@link SpringTune#skirts}) off the body's centre plane; null without a
     * DownBody bone. A skirt's centre strands (front and back, |x| at most 0.035) stay on the default solver: in the
     * island the legs press them from both sides (千咲 1.03 legs 13.0 -> 41.4% of frames, 莉莉 65.1 -> 96.4% at 60 fps
     * with them; at skirt float 0 千咲 1.03 20.7 -> 38.1%, 莉莉 73.4 -> 92.2%). The price: the panels on either side of
     * them are open pieces, and the hem's mesh across the two seams stretches in a run (its worst edge 5.8 times its
     * length on 千咲泳装, 15 on OTs14, 29 on 心 at skirt float 0; 3.5, 2.6 and about 11 with the centre strands in).
     * With rings (humanoid.json "skirt_rings": true, per model) the centre strands are cloth too, so the panels and
     * they close into rings where the model's joints join them ({@link ClothPieces}).
     */
    static Group[] groups(SpringBonesProto springs, AntiClip.Skeleton skeleton, boolean rings) {
        var hip = Arrays.asList(skeleton.names()).indexOf("DownBody");
        if (hip < 0)
            return null;
        float hipHeight = pivot(skeleton, hip).y;
        var skirts = SpringTune.skirts(springs, skeleton);
        var groups = new Group[skeleton.names().length];
        for (int j = 0; j < springs.joints().size(); j++) {
            var joint = springs.joints().get(j);
            int bone = joint.bone();
            var origin = pivot(skeleton, bone);
            float height = Math.min(origin.y, joint.tail().getFloat(1));
            if (height < hipHeight - 0.39f || height > hipHeight + 0.13f)
                continue;
            if (HEADWEAR.matcher(skeleton.names()[bone].toLowerCase(Locale.ROOT)).find()) {
                groups[bone] = Group.HEADWEAR;
            } else if (skirts != null && skirts[j] && (rings || Math.abs(origin.x) > 0.035f)) {
                groups[bone] = Group.CLOTH;
            }
        }
        return groups;
    }

    static long pairKey(int a, int b) {
        return ((long)Math.min(a, b) << 32) | Math.max(a, b);
    }

    static boolean ancestor(AntiClip.Skeleton skeleton, int parent, int child) {
        for (int node = child; node >= 0; node = skeleton.parents()[node])
            if (node == parent)
                return true;
        return false;
    }

    static Vector3f pivot(AntiClip.Skeleton skeleton, int bone) {
        var pivots = skeleton.pivots();
        return new Vector3f(pivots[3 * bone], pivots[3 * bone + 1], pivots[3 * bone + 2]).div(16f);
    }

    static Vector3f point(FloatList point) {
        return new Vector3f(point.getFloat(0), point.getFloat(1), point.getFloat(2));
    }

    enum Group { HEADWEAR, CLOTH }

    private record Capsule(int index, SpringColliderProto collider, Vector3f head, Vector3f tail) {}

    private record Contact(Capsule capsule, float gap, float radius) {}

    /** Two island segments that may touch: rest distance, contact distance, and how far a lies outside b at rest. */
    private record Pair(int a, int b, float rest, float distance, float radial) {}

    /** A sheet lying inside another, and how strongly the pairs between them say so. */
    private record Edge(int inner, int outer, float weight) {}

    private record Baked(SpringBonesProto springs, int layers, int pairs, int unreachable, int crossing) {}
}
