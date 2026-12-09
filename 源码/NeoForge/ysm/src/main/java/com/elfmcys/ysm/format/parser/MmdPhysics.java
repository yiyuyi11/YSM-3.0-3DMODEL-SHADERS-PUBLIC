package com.elfmcys.ysm.format.parser;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.joml.Matrix3f;
import org.joml.Vector3f;

/**
 * Approximates MMD rigid-body physics with spring bones. A physics body swings the bone it is attached to toward that
 * bone's child (or across the body when the bone has none). Mass and restitution are not modeled. Like the hair and
 * skirt rigs of anime games, a chain keeps its modeled shape near its root and hangs freely toward its tip: stiffness
 * falls off along the chain and gravity outweighs it, so hair modeled splayed out of the way (common in game rips)
 * falls and swings instead of holding the bind pose. Joints say how far a body may turn: a tightly limited joint keeps
 * its stiffness high so parts such as tails keep their modeled curve and only sway. Animal tails and ears (by bone
 * name) also take only the share of gravity their joint's range allows, and the rest pulls toward the modeled pose
 * instead: MMD's limits hold them up. With full gravity Wuthering Waves 心's 1.4 m tail, limited to 2-10° per joint,
 * hung its tip 1.1 m below the modeled one (68° off) and her locked ears flopped 81° (offline, YSM's spring step);
 * now 6° and 0°, and the tail settles after a quick turn about as fast as before (0.9 s, from 0.7). Hair and skirts
 * keep full gravity even where tightly limited (648 of 心's 649 joints are): game rips model them splayed out of the
 * way, and they must still fall into place and hang when she lies down.
 * <ul>
 * <li><b>Body types</b>: bone-follow bodies (0) are moved by their bone. Physics bodies (1) drive their bone entirely,
 * position included, and MMD ignores the bone's parent: the bone hangs from the body its joint attaches it to, so the
 * skeleton follows the joint. Physics + bone position bodies (2) take only their rotation from the simulation; MMD puts
 * the bone back where its own parent carries it after every step, so such a bone keeps its skeleton parent (an anklet
 * jointed to the knee body stays on the ankle).</li>
 * <li><b>Colliders</b>: every body is a collider carried by its bone, physics bodies included: those move with the
 * simulated bone (the solver poses colliders on simulated bones as last simulated), so parts collide with each other
 * per the PMX collision groups and non-collision masks (Bullet: two bodies collide when each one's mask admits the
 * other's group). A joint never collides with bodies its own swing carries, and a body moving with the simulation that
 * the bone already overlaps at rest is left out for that joint: the modeled pose would otherwise be pushed apart on the
 * first frame. Nor with one farther from the bone at rest than {@link #NEAR_LENGTHS} bone lengths (at least
 * {@link #NEAR_MIN}): Bullet's broadphase made all-pairs collision free in MMD, the spring solver tests every pair
 * every step, and game rips give every hair strand and frill a body (Wuthering Waves 莉莉: 782 colliders, 751 joints,
 * 384,869 pairs per step, 1,500 times Pelica's), while a strand only ever touches its neighbours. A body the skeleton
 * carries collides with the joints whose chain can reach it ({@link #REACH_MARGIN}): hair does not need the feet; a
 * body the torso or head carries needs less margin for a chain hanging from them too ({@link #CORE_REACH_MARGIN}),
 * and such a hanging chain never reaches the bodies more than {@link #RISE} of its length above its top: a skirt never
 * reaches the neck. Bodies on the skeleton that cannot matter collide with nothing: those on fingers, those thinner
 * than {@link #MIN_RADIUS} (hair roots, ties) and those inside another body the same humanoid bone carries. Of the
 * rest a joint takes the {@link #MAX_SKELETON_COLLIDERS} nearest to its bone at rest, and every leg body within reach
 * when its tail hangs below the hip joints (a strand that loses one swings between the legs). Bodies no joint collides
 * with are dropped. Wuthering Waves rips in the native cloth replay: 千咲 1.03 went from 24,301 joint-collider pairs
 * per step to 8,055 (extraction 2.33 to 1.45 ms per frame), 秧秧 from 11,345 to 6,482 (1.27 to 1.03 ms) and 莉莉 from
 * 16,906 to 7,198 (1.75 to 1.23 ms), with as many tails inside the legs and between them. Two simulated parts that
 * would push each other (each collides with the other's bodies) push one way only: the outer part yields to the inner
 * one, see {@link #oneWayColliders} (humanoid.json "mmd_mutual_colliders": true keeps both).</li>
 * <li><b>Several physics bodies on one bone</b>: only the last in the file drives the bone, as in MMD; the others still
 * collide, as colliders carried by the bone.</li>
 * <li><b>Bodies without a bone</b>: a physics body joined to another body rides on that body's bone as a collider (PMD
 * models attach extra bodies to a bone this way); a bone-follow body stays where it was modeled in the model's own
 * space, carried by the skeleton root. A physics body with neither a bone nor a joint is dropped.</li>
 * </ul>
 */
final class MmdPhysics {
    static final int SPHERE = 0;
    static final int BOX = 1;
    static final int CAPSULE = 2;

    /** Body types: bone-follow, physics, physics + bone position alignment. */
    static final int STATIC = 0;
    static final int DYNAMIC = 1;
    static final int ALIGNED = 2;

    /** Pull toward the animated direction, per second, of a chain's first simulated bone. */
    private static final float ROOT_STIFFNESS = 0.6f;
    /** How far, in the joint's own bone lengths, a body moving with the simulation may lie at rest to collide. */
    private static final float NEAR_LENGTHS = 1f;
    /** ... and at least this far, meters. */
    private static final float NEAR_MIN = 0.02f;
    /** Of two simulated parts that push each other, the outer one by more than this, meters, yields (else the later). */
    private static final float OUTER_MARGIN = 0.002f;
    /**
     * A body on the skeleton collides with a joint whose chain, hanging from its first simulated bone at rest, reaches
     * within this margin of it, meters: the skeleton moves under the chain (an arm swung or raised).
     */
    private static final float REACH_MARGIN = 0.3f;
    /**
     * The same, meters, for a body the torso, neck or head carries when the chain hangs from one of them too: they
     * move against each other only as far as the spine bends and the neck turns.
     */
    private static final float CORE_REACH_MARGIN = 0.1f;
    /**
     * How far above its top, as a share of its length, a chain hanging from the torso or head can lift its tail in the
     * body's frame: sin 20°, swung 110° from hanging.
     */
    private static final float RISE = 0.34f;
    /** Bodies on the skeleton thinner than this (radius, meters) collide with nothing. */
    private static final float MIN_RADIUS = 0.015f;
    /** A joint collides with at most this many bodies on the skeleton, the nearest to its bone at rest. */
    private static final int MAX_SKELETON_COLLIDERS = 5;
    /** Body parts by the humanoid bone that carries a node: torso, neck, head and the root; arms; legs; fingers. */
    private static final int CORE = 0;
    private static final int ARM = 1;
    private static final int LEG = 2;
    private static final int FINGER = 3;
    /** Each simulated bone further down a chain keeps this fraction of its parent's stiffness. */
    private static final float STIFFNESS_FALLOFF = 0.75f;
    private static final float MIN_STIFFNESS = 0.08f;
    /** Stiffness of a joint that may not turn at all; it falls to nothing at {@link #LIMIT_FREE_DEGREES}. */
    private static final float LIMIT_STIFFNESS = 1.5f;
    private static final float LIMIT_FREE_DEGREES = 45f;
    /** Gravity, model units per second. */
    private static final float GRAVITY = 1f;
    /**
     * Animal tail and ear bones (not ponytails, earrings or other hair): their gravity is {@link #GRAVITY} times the
     * square of the share of {@link #LIMIT_FREE_DEGREES} their joint may turn (none when locked, 5% at 10°), and the
     * gravity taken off is added to their stiffness.
     */
    private static final java.util.regex.Pattern ANIMAL_PART = java.util.regex.Pattern.compile(
        "(?i)(?<![a-z])tail|尻尾|しっぽ|シッポ|尾巴|(?<![a-z])ear(?!ring)|耳(?!飾|环|環|坠|墜)");

    /**
     * One rigid body in rest space. size holds the MMD shape parameters in meters: sphere radius in x; capsule radius
     * in x and cylinder height in y along the local Y axis; box half extents. bone is -1 for none.
     */
    record Body(int bone, int group, int mask, int shape, Vector3f size, Vector3f position, Matrix3f rotation,
        float linearDamping, int mode) {
        boolean dynamic() {
            return mode != STATIC;
        }
    }

    /**
     * A 6-DOF spring joint between two bodies (indices into the body list); B hangs from A. Rotation limits are radians
     * about the joint's axes; a lower limit above the upper one leaves that axis free, as in Bullet.
     */
    record Joint(int bodyA, int bodyB, Vector3f rotationLower, Vector3f rotationUpper) {
    }

    private MmdPhysics() {}

    /** Rest-space rotation of MMD Euler angles (radians, applied Y, X, Z) in left-handed space with Z mirrored. */
    static Matrix3f rotation(float x, float y, float z) {
        var mirror = new Matrix3f().scaling(1f, 1f, -1f);
        return new Matrix3f(mirror).mul(new Matrix3f().rotateY(y).rotateX(x).rotateZ(z)).mul(mirror);
    }

    static void apply(HumanoidSource source, List<Body> bodies, List<Joint> joints) {
        var count = bodies.size();
        // The body that drives each simulated bone: the last physics body on it.
        var drivers = new TreeMap<Integer, Integer>();
        var extraBodies = 0;
        for (var i = 0; i < count; i++) {
            var body = bodies.get(i);
            if (body.dynamic() && valid(source, body) && drivers.put(body.bone, i) != null) {
                extraBodies++;
            }
        }
        var unanchored = new IntArrayList(source.skeletonParents);
        var anchoring = anchor(source, bodies, joints, drivers);
        // A bone a joint moved to another parent never ends that parent's swing: its own continuation does.
        var children = new HashMap<Integer, List<Integer>>();
        for (var node = 0; node < source.nodeCount(); node++) {
            var parent = source.skeletonParents.getInt(node);
            if (parent == unanchored.getInt(node)) {
                children.computeIfAbsent(parent, ignored -> new ArrayList<>()).add(node);
            }
        }

        // Tails of the simulated bones; those on humanoid bones are left to the default animations on import. A bone
        // with no child to swing toward swings across its body, or, when the body sits on its head (the weight ("錘")
        // bones that hang mass at a strand's end) and vertices hang on it, continues its parent's direction by the
        // body's size. A leaf no vertex hangs on (nor on a bone below it) moves nothing when it turns: only its body (a
        // collider) remains. Such bodies are helpers (the "+" twins of 绝区零 rigs' skirt, hair and tie bones: capsules
        // 20-70 cm long, locked to the twin's body); swung across them, the bones were a metre long under the skirt,
        // their tails 30 cm below the floor (3.1蕾米埃尔-泳装: 150 of 623 joints), and the cloth island's two-way bone
        // lengths and contacts dragged the drawn strands after them (standing still 16 m/s).
        var weighted = new boolean[source.nodeCount()];
        for (var v = 0; v < source.joints.size(); v++) {
            if (source.joints.getInt(v) >= 0 && source.weights.getFloat(v) > 0f) {
                weighted[source.joints.getInt(v)] = true;
            }
        }
        var carries = new boolean[source.nodeCount()];
        for (var node = 0; node < source.nodeCount(); node++) {
            for (int current = node, steps = 0; weighted[node] && current >= 0 && !carries[current]
                && steps <= source.nodeCount(); current = source.skeletonParents.getInt(current), steps++) {
                carries[current] = true;
            }
        }
        var tails = new TreeMap<Integer, Vector3f>();
        var noTail = 0;
        var helpers = 0;
        for (var entry : drivers.entrySet()) {
            var bone = entry.getKey();
            var body = bodies.get(entry.getValue());
            var head = position(source, bone);
            var tail = tail(source, children.getOrDefault(bone, List.of()), drivers, head);
            var across = new Vector3f(body.position).sub(head);
            if (tail == null && across.lengthSquared() >= 1e-8f) {
                if (!carries[bone]) {
                    helpers++;
                    continue;
                }
                tail = across.mul(2f).add(head);
            }
            var parent = source.skeletonParents.getInt(bone);
            if (tail == null && weighted[bone] && parent >= 0) {
                var along = new Vector3f(head).sub(position(source, parent));
                if (along.lengthSquared() > 1e-8f) {
                    tail = along.normalize(Math.max(2f * radius(body), 0.01f)).add(head);
                }
            }
            if (tail == null) {
                noTail++;
            } else {
                tails.put(bone, tail);
            }
        }
        var humanoidNodes = new HashSet<>(source.humanoid.values());
        var humanoidDrivers = (int)tails.keySet().stream().filter(humanoidNodes::contains).count();
        var moving = new boolean[source.nodeCount()];
        for (var node = 0; node < source.nodeCount(); node++) {
            for (int current = node, steps = 0; current >= 0 && steps <= source.nodeCount();
                current = source.skeletonParents.getInt(current), steps++) {
                if (tails.containsKey(current) && !humanoidNodes.contains(current)) {
                    moving[node] = true;
                    break;
                }
            }
        }
        // Joints between simulated bones neither of which hangs from the other hold neighbouring strips (a skirt's, a
        // veil's) together; the cloth islands turn them into links (HipClothContacts.island, ClothIsland.apply),
        // nothing else uses them.
        for (var joint : joints) {
            if (joint.bodyA < 0 || joint.bodyA >= count || joint.bodyB < 0 || joint.bodyB >= count) {
                continue;
            }
            var bodyA = bodies.get(joint.bodyA);
            var bodyB = bodies.get(joint.bodyB);
            if (!valid(source, bodyA) || !valid(source, bodyB) || bodyA.bone == bodyB.bone
                || !tails.containsKey(bodyA.bone) || !tails.containsKey(bodyB.bone)
                || descendsFrom(source, bodyA.bone, bodyB.bone) || descendsFrom(source, bodyB.bone, bodyA.bone)) {
                continue;
            }
            source.mmdCrossJoints.add(bodyA.bone);
            source.mmdCrossJoints.add(bodyB.bone);
        }

        // Every body becomes a collider carried by its bone (or the bone standing in for it).
        var root = root(source);
        var first = source.springColliders.size();
        var colliderBodies = new IntArrayList();
        var colliderCarriers = new IntArrayList();
        var boneless = new int[2];
        var droppedBodies = 0;
        for (var i = 0; i < count; i++) {
            var body = bodies.get(i);
            // A body with a broken (NaN) rotation, as 奇塔's PMX has, would make a NaN collider and NaN hit radii for
            // every joint near it, and the native runtime rejects the whole model's springs.
            if (!body.position.isFinite() || !body.size.isFinite() || !body.rotation.isFinite()) {
                droppedBodies++;
                continue;
            }
            var carrier = valid(source, body) ? body.bone : body.dynamic() ? partnerBone(source, bodies, joints, i)
                : root;
            if (carrier < 0) {
                droppedBodies++;
                continue;
            }
            if (!valid(source, body)) {
                boneless[body.dynamic() ? 1 : 0]++;
            }
            source.springColliders.add(collider(body, carrier));
            colliderBodies.add(i);
            colliderCarriers.add(carrier);
        }

        // Bodies on the skeleton that never matter: on fingers, too thin, or inside another body the same humanoid
        // bone carries (of two alike, the later one).
        var parts = new int[source.nodeCount()];
        var carriedBy = carriers(source, parts);
        var idle = new boolean[colliderBodies.size()];
        var idleColliders = 0;
        for (var k = 0; k < colliderBodies.size(); k++) {
            var carrier = colliderCarriers.getInt(k);
            if (moving[carrier]) {
                continue;
            }
            var collider = source.springColliders.get(first + k);
            idle[k] = parts[carrier] == FINGER || collider.radius() < MIN_RADIUS;
            for (var m = 0; m < colliderBodies.size() && !idle[k]; m++) {
                var other = colliderCarriers.getInt(m);
                idle[k] = m != k && !moving[other] && carriedBy[other] == carriedBy[carrier]
                    && inside(collider, source.springColliders.get(first + m))
                    && (m < k || !inside(source.springColliders.get(first + m), collider));
            }
            idleColliders += idle[k] ? 1 : 0;
        }
        // The hip joints' height (no legs: none).
        var legTop = Float.NEGATIVE_INFINITY;
        for (var side : new String[] {"leftUpperLeg", "rightUpperLeg"}) {
            var leg = source.humanoid.get(side);
            if (leg != null) {
                legTop = Math.max(legTop, position(source, leg).y);
            }
        }

        var chains = new HashMap<List<Integer>, Integer>();
        var overlapping = 0;
        var cappedColliders = 0;
        var dynamicColliders = 0;
        var farColliders = 0;
        var limitedJoints = 0;
        for (var entry : tails.entrySet()) {
            var bone = entry.getKey();
            var tail = entry.getValue();
            var body = bodies.get(drivers.get(bone));
            var head = position(source, bone);
            var near = Math.max(NEAR_LENGTHS * tail.distance(head), NEAR_MIN);
            // How far this joint's tail can get from its chain's first simulated bone: the chain's length down to it,
            // plus a margin for the skeleton moving under the chain (a hand raised to the hair)
            var reach = tail.distance(head);
            var top = head;
            var topBone = (int)bone;
            for (int parent = source.skeletonParents.getInt(bone), steps = 0;
                parent >= 0 && tails.containsKey(parent) && steps < source.nodeCount();
                parent = source.skeletonParents.getInt(parent), steps++) {
                top = position(source, parent);
                topBone = parent;
                reach += tails.get(parent).distance(top);
            }
            var anchor = source.skeletonParents.getInt(topBone);
            var anchorPart = anchor >= 0 ? parts[anchor] : CORE;
            // The bodies this one collides with, and the joint's rest clearance from them: from the tail for bodies
            // the animation carries, from the whole bone for bodies that move with the simulation (the solver also
            // keeps the bone out of those). Of the bodies on the skeleton only the nearest MAX_SKELETON_COLLIDERS to
            // the bone at rest.
            var admitted = new ArrayList<Integer>();
            var skeleton = new ArrayList<float[]>();
            var clearance = Float.POSITIVE_INFINITY;
            for (var k = 0; k < colliderBodies.size(); k++) {
                var other = bodies.get(colliderBodies.getInt(k));
                var carrier = colliderCarriers.getInt(k);
                if (idle[k] || !collides(body, other) || descendsFrom(source, carrier, bone)) {
                    continue;
                }
                var collider = source.springColliders.get(first + k);
                var gap = segmentDistance(head, tail, collider.head(), collider.tail()) - collider.radius();
                if (moving[carrier]) {
                    if (!(gap > 0f)) {
                        overlapping++;
                        continue;
                    }
                    if (gap > near) {
                        farColliders++;
                        continue;
                    }
                    clearance = Math.min(clearance, gap);
                    dynamicColliders++;
                    admitted.add(first + k);
                } else {
                    var core = parts[carrier] == CORE && anchorPart == CORE;
                    var margin = core ? CORE_REACH_MARGIN : REACH_MARGIN;
                    // A chain hanging from the torso or head rises at most RISE of its length above its top in the
                    // body's frame (swung out past level by a turn, or lying down), so the bodies above stay clear.
                    var low = Math.min(collider.head().y, collider.tail().y) - collider.radius();
                    if (segmentDistance(top, top, collider.head(), collider.tail()) - collider.radius()
                        > reach + margin || core && tail.y < top.y && low > top.y + RISE * reach + margin) {
                        farColliders++;
                        continue;
                    }
                    // Legs are never capped for a joint whose tail hangs at their height: a strand they leave out
                    // swings between them.
                    skeleton.add(new float[] {gap, k, parts[carrier] == LEG && tail.y < legTop ? 1f : 0f});
                }
            }
            skeleton.sort((a, b) -> Float.compare(a[0], b[0]));
            var kept = 0;
            for (var candidate : skeleton) {
                var k = (int)candidate[1];
                if (candidate[2] == 0f && kept++ >= MAX_SKELETON_COLLIDERS) {
                    cappedColliders++;
                    continue;
                }
                var collider = source.springColliders.get(first + k);
                clearance = Math.min(clearance,
                    segmentDistance(tail, tail, collider.head(), collider.tail()) - collider.radius());
                admitted.add(first + k);
            }
            admitted.sort(null);
            var chain = chains.computeIfAbsent(List.copyOf(admitted), list -> {
                source.springChains.add(
                    new HumanoidSource.SpringChain(list.stream().mapToInt(Integer::intValue).toArray(), -1));
                return source.springChains.size() - 1;
            });
            var length = tail.distance(head);
            // Authors often model hair resting against the body, held there by stiff joint springs this model lacks;
            // a hit sphere no larger than the rest clearance leaves the modeled pose where it is.
            var hitRadius = Math.max(0f, Math.min(Math.min(radius(body), 0.5f * length), clearance));
            // Rigid bodies damp far less than they look: MMD's joint springs and solver iterations absorb motion this
            // model does not have. Character hair in action games follows the body and settles without swinging back
            // (dynamic-bone damping around 0.7), so the floor is high.
            var drag = Math.min(Math.max(0.7f + 0.3f * body.linearDamping, 0.7f), 0.8f);
            var hanging =
                ROOT_STIFFNESS * (float)Math.pow(STIFFNESS_FALLOFF, simulatedAncestors(source, bone, drivers));
            var range = Math.min(anchoring.limits.getOrDefault(bone, 180f) / LIMIT_FREE_DEGREES, 1f);
            var limited = LIMIT_STIFFNESS * (1f - range);
            var stiffness = Math.max(MIN_STIFFNESS, Math.max(hanging, limited));
            var name = source.nodeNames.get(bone);
            var gravity = GRAVITY;
            if (range < 1f && ANIMAL_PART.matcher(name).find()
                && !HumanoidImport.Layout.HAIR_NAME.matcher(name).find()) {
                gravity *= range * range;
                stiffness += GRAVITY - gravity;
                limitedJoints++;
            }
            source.springJoints.add(new HumanoidSource.SpringJoint(bone, tail, hitRadius, stiffness, drag, gravity,
                new Vector3f(0f, -1f, 0f), chain));
        }
        // Joint order does not matter to the importer; keep it stable for reproducible output.
        source.springJoints.sort(java.util.Comparator.comparingInt(HumanoidSource.SpringJoint::node));
        // Bodies no joint collides with go: the solver poses every collider a simulated bone carries each step, tested
        // or not (千咲 1.03: 485 of 922).
        var listed = new boolean[source.springColliders.size()];
        for (var chain : source.springChains) {
            for (var c : chain.colliders()) {
                listed[c] = true;
            }
        }
        var renumbered = new int[listed.length];
        var unlisted = 0;
        for (var c = first; c < listed.length; c++) {
            renumbered[c] = c - unlisted;
            unlisted += listed[c] ? 0 : 1;
        }
        for (var c = 0; c < first; c++) {
            renumbered[c] = c;
        }
        if (unlisted > 0) {
            for (var c = listed.length - 1; c >= first; c--) {
                if (!listed[c]) {
                    source.springColliders.remove(c);
                }
            }
            for (var i = 0; i < source.springChains.size(); i++) {
                var chain = source.springChains.get(i);
                source.springChains.set(i, new HumanoidSource.SpringChain(
                    Arrays.stream(chain.colliders()).map(c -> renumbered[c]).toArray(), chain.center()));
            }
        }

        var modes = new int[3];
        bodies.forEach(body -> modes[Math.min(Math.max(body.mode, 0), 2)]++);
        // One line per model, so the conversion can be checked against the PMX's own counts.
        System.out.println("[YSM] MMD physics: " + count + " bodies (" + modes[STATIC] + " bone-follow, "
            + modes[DYNAMIC] + " physics, " + modes[ALIGNED] + " physics + bone position), " + joints.size()
            + " joints -> " + (tails.size() - humanoidDrivers) + " spring joints (" + anchoring.reparented
            + " hung from their joint's body, " + anchoring.aligned + " physics + bone position bones kept on their"
            + " skeleton parent, " + limitedJoints + " limited tail and ear joints with less gravity), "
            + colliderBodies.size() + " colliders (" + boneless[0]
            + " bone-follow bodies without a bone on the root, " + boneless[1]
            + " physics bodies without a bone on their joint partner's bone, " + extraBodies
            + " extra physics bodies on an already driven bone; " + idleColliders + " on the skeleton collide with"
            + " nothing: on fingers, thinner than " + MIN_RADIUS + " m or inside another; " + unlisted
            + " no joint collides with dropped), " + dynamicColliders
            + " joint-collider pairs moving with the simulation, " + overlapping + " pairs left out as overlapping at"
            + " rest, " + cappedColliders + " beyond a joint's nearest " + MAX_SKELETON_COLLIDERS + " on the skeleton, "
            + farColliders + " as too far apart to touch; not simulated: "
            + noTail + " unweighted leaf bones without a tail (weight bodies; collide only), " + helpers
            + " unweighted leaves with a body off the bone (helpers; collide only), " + humanoidDrivers
            + " humanoid bones; " + droppedBodies + " bodies dropped (no bone and no joint, or malformed)");
    }

    /**
     * Makes collisions between simulated parts one way, unless humanoid.json "mmd_mutual_colliders" keeps them:
     * {@link #apply} gives a joint the bodies of other simulated parts as colliders when the PMX groups and masks let
     * them collide. When joint a is pushed by a collider that joint b moves and b by one that a moves, each step one
     * pushes the other back and the jitter travels through every part they touch (莉莉: 601 such pairs; hair and veil,
     * the veil and its flowers, the skirt and its ribbons). Of the two, the one whose rest tail lies farther from the
     * hips' vertical axis (by more than {@link #OUTER_MARGIN}; else the later bone) yields: it keeps the other's
     * colliders and the inner one drops the outer's, as the cloth island's layers push only the outer cloth. Runs after
     * humanoid.json is read (the PMX and PMD readers call {@link #apply} before). Returns how many joint-collider pairs
     * went.
     */
    static int oneWayColliders(HumanoidSource source) {
        var joints = source.springJoints;
        var jointOf = new int[source.nodeCount()];
        Arrays.fill(jointOf, -1);
        for (var j = 0; j < joints.size(); j++) {
            jointOf[joints.get(j).node()] = j;
        }
        // The joint that moves each collider: the nearest spring joint at or above its bone (-1: the skeleton).
        var colliders = source.springColliders;
        var owner = new int[colliders.size()];
        for (var c = 0; c < owner.length; c++) {
            owner[c] = -1;
            for (int node = colliders.get(c).node(), steps = 0; node >= 0 && steps <= source.nodeCount();
                node = source.skeletonParents.getInt(node), steps++) {
                if (jointOf[node] >= 0) {
                    owner[c] = jointOf[node];
                    break;
                }
            }
        }
        // The joints whose colliders push each joint.
        var movers = new ArrayList<Set<Integer>>(joints.size());
        for (var j = 0; j < joints.size(); j++) {
            var pushers = new HashSet<Integer>();
            var chain = joints.get(j).chain();
            if (chain >= 0 && chain < source.springChains.size()) {
                for (var c : source.springChains.get(chain).colliders()) {
                    if (owner[c] >= 0 && owner[c] != j) {
                        pushers.add(owner[c]);
                    }
                }
            }
            movers.add(pushers);
        }
        var hips = source.humanoid.get("hips");
        var axis = hips != null ? position(source, hips) : new Vector3f();
        var drop = new TreeMap<Integer, Set<Integer>>(); // inner joint -> outer joints whose colliders it stops taking
        for (var a = 0; a < joints.size(); a++) {
            for (var b : movers.get(a)) {
                if (a < b && movers.get(b).contains(a)) {
                    var ra = radial(joints.get(a).tail(), axis);
                    var rb = radial(joints.get(b).tail(), axis);
                    var aOuter = Math.abs(ra - rb) > OUTER_MARGIN ? ra > rb
                        : joints.get(a).node() > joints.get(b).node();
                    drop.computeIfAbsent(aOuter ? b : a, k -> new HashSet<>()).add(aOuter ? a : b);
                }
            }
        }
        var chains = new HashMap<List<Integer>, Integer>();
        for (var c = 0; c < source.springChains.size(); c++) {
            chains.putIfAbsent(Arrays.stream(source.springChains.get(c).colliders()).boxed().toList(), c);
        }
        var removed = 0;
        for (var entry : drop.entrySet()) {
            var joint = joints.get(entry.getKey());
            var chain = source.springChains.get(joint.chain());
            var kept = new ArrayList<Integer>();
            for (var c : chain.colliders()) {
                if (owner[c] >= 0 && entry.getValue().contains(owner[c])) {
                    removed++;
                } else {
                    kept.add(c);
                }
            }
            var index = chains.computeIfAbsent(List.copyOf(kept), list -> {
                source.springChains.add(new HumanoidSource.SpringChain(
                    list.stream().mapToInt(Integer::intValue).toArray(), chain.center()));
                return source.springChains.size() - 1;
            });
            joints.set(entry.getKey(), new HumanoidSource.SpringJoint(joint.node(), joint.tail(), joint.hitRadius(),
                joint.stiffness(), joint.drag(), joint.gravityPower(), joint.gravity(), index, joint.limit()));
        }
        return removed;
    }

    /** Horizontal distance of point from the vertical axis through axis. */
    private static float radial(Vector3f point, Vector3f axis) {
        return (float)Math.hypot(point.x - axis.x, point.z - axis.z);
    }

    /** Joint limits per simulated bone, and how many bones were re-parented or kept by their body type. */
    private record Anchoring(Map<Integer, Float> limits, int reparented, int aligned) {
    }

    /**
     * Takes from the joint that hangs each driving body how far (degrees, the widest swing axis) it lets the bone
     * turn, and hangs physics (type 1) bones in the skeleton from the bone of the body that joint attaches them to.
     * Physics + bone position (type 2) bones keep their skeleton parent: MMD resets their position to it.
     */
    private static Anchoring anchor(HumanoidSource source, List<Body> bodies, List<Joint> joints,
        Map<Integer, Integer> drivers) {
        var limits = new HashMap<Integer, Float>();
        var reparented = 0;
        var aligned = 0;
        for (var joint : joints) {
            if (joint.bodyA < 0 || joint.bodyA >= bodies.size() || joint.bodyB < 0 || joint.bodyB >= bodies.size()) {
                continue;
            }
            var parentBody = bodies.get(joint.bodyA);
            var childBody = bodies.get(joint.bodyB);
            var bone = childBody.bone;
            if (!childBody.dynamic() || !Integer.valueOf(joint.bodyB).equals(drivers.get(bone))
                || !valid(source, parentBody) || parentBody.bone == bone || limits.containsKey(bone)) {
                continue;
            }
            limits.put(bone, swing(joint));
            if (source.skeletonParents.getInt(bone) == parentBody.bone) {
                continue;
            }
            if (childBody.mode == ALIGNED) {
                aligned++;
            } else if (!descendsFrom(source, parentBody.bone, bone)) {
                source.skeletonParents.set(bone, parentBody.bone);
                reparented++;
            }
        }
        return new Anchoring(limits, reparented, aligned);
    }

    /**
     * The bone of the body a joint connects body to (as B, else as A), or -1: where a physics body without a bone
     * rides.
     */
    private static int partnerBone(HumanoidSource source, List<Body> bodies, List<Joint> joints, int body) {
        var partner = -1;
        for (var joint : joints) {
            var other = joint.bodyB == body ? joint.bodyA : joint.bodyA == body ? joint.bodyB : -1;
            if (other < 0 || other >= bodies.size() || !valid(source, bodies.get(other))) {
                continue;
            }
            if (joint.bodyB == body) {
                return bodies.get(other).bone;
            }
            if (partner < 0) {
                partner = bodies.get(other).bone;
            }
        }
        return partner;
    }

    /**
     * The topmost skeleton ancestor of the body (PMX's root bone, 全ての親), or -1 when a humanoid bone is the top
     * (it would move with the animation). The hips are not mapped yet; the lower and upper body are.
     */
    private static int root(HumanoidSource source) {
        var body = source.humanoid.getOrDefault("lowerBody", source.humanoid.get("spine"));
        if (body == null) {
            return -1;
        }
        var top = (int)body;
        for (var steps = 0; source.skeletonParents.getInt(top) >= 0 && steps <= source.nodeCount(); steps++) {
            top = source.skeletonParents.getInt(top);
        }
        return source.humanoid.containsValue(top) ? -1 : top;
    }

    /** The widest swing (X or Z) a joint allows, in degrees; 180 when either swing axis is free. */
    private static float swing(Joint joint) {
        var widest = 0f;
        for (var axis : new int[] {0, 2}) {
            var lower = joint.rotationLower.get(axis);
            var upper = joint.rotationUpper.get(axis);
            if (!(lower <= upper)) {
                return 180f;
            }
            widest = Math.max(widest, Math.max(Math.abs(lower), Math.abs(upper)));
        }
        return (float)Math.toDegrees(widest);
    }

    private static boolean descendsFrom(HumanoidSource source, int node, int ancestor) {
        var steps = 0;
        for (var current = node; current >= 0 && steps <= source.nodeCount();
            current = source.skeletonParents.getInt(current), steps++) {
            if (current == ancestor) {
                return true;
            }
        }
        return false;
    }

    /**
     * Per node, the humanoid bone that carries it (itself or its nearest humanoid ancestor; -1 above them all), with
     * that bone's body part into parts: nothing between them moves on its own but spring joints.
     */
    private static int[] carriers(HumanoidSource source, int[] parts) {
        var partOf = new HashMap<Integer, Integer>();
        for (var entry : source.humanoid.entrySet()) {
            var key = entry.getKey();
            partOf.put(entry.getValue(), key.matches("(left|right)(Thumb|Index|Middle|Ring|Little).*") ? FINGER
                : key.endsWith("Shoulder") || key.endsWith("Arm") || key.endsWith("Hand") ? ARM
                    : key.endsWith("Leg") || key.endsWith("Foot") || key.endsWith("Toes") ? LEG : CORE);
        }
        var carriers = new int[source.nodeCount()];
        for (var node = 0; node < carriers.length; node++) {
            carriers[node] = -1;
            parts[node] = CORE;
            for (int at = node, steps = 0; at >= 0 && steps <= carriers.length;
                at = source.skeletonParents.getInt(at), steps++) {
                var part = partOf.get(at);
                if (part != null) {
                    carriers[node] = at;
                    parts[node] = part;
                    break;
                }
            }
        }
        return carriers;
    }

    /** Whether capsule a lies inside capsule b (both ends' spheres do: a capsule is convex). */
    private static boolean inside(HumanoidSource.SpringCollider a, HumanoidSource.SpringCollider b) {
        return segmentDistance(a.head(), a.head(), b.head(), b.tail()) + a.radius() <= b.radius()
            && segmentDistance(a.tail(), a.tail(), b.head(), b.tail()) + a.radius() <= b.radius();
    }

    /** How many simulated bones lie directly above this one: 0 for the first bone of a chain. */
    private static int simulatedAncestors(HumanoidSource source, int bone, Map<Integer, Integer> drivers) {
        var count = 0;
        for (var parent = source.skeletonParents.getInt(bone);
            parent >= 0 && drivers.containsKey(parent) && count < source.nodeCount();
            parent = source.skeletonParents.getInt(parent)) {
            count++;
        }
        return count;
    }

    private static boolean valid(HumanoidSource source, Body body) {
        return body.bone >= 0 && body.bone < source.nodeCount() && body.position.isFinite() && body.size.isFinite()
            && body.rotation.isFinite();
    }

    /** Bullet semantics: two bodies collide when each one's mask includes the other's group. */
    private static boolean collides(Body a, Body b) {
        return ((a.mask >> b.group) & 1) != 0 && ((b.mask >> a.group) & 1) != 0;
    }

    private static Vector3f position(HumanoidSource source, int node) {
        return new Vector3f(source.nodePositions.getFloat(node * 3), source.nodePositions.getFloat(node * 3 + 1),
            source.nodePositions.getFloat(node * 3 + 2));
    }

    /** Distance between segments [p0, p1] and [q0, q1] (either may be a point). */
    static float segmentDistance(Vector3f p0, Vector3f p1, Vector3f q0, Vector3f q1) {
        var dp = new Vector3f(p1).sub(p0);
        var dq = new Vector3f(q1).sub(q0);
        var r = new Vector3f(p0).sub(q0);
        var pp = dp.dot(dp);
        var qq = dq.dot(dq);
        var qr = dq.dot(r);
        float s;
        float t;
        if (pp < 1e-12f && qq < 1e-12f) {
            s = t = 0f;
        } else if (pp < 1e-12f) {
            s = 0f;
            t = clamp01(qr / qq);
        } else {
            var pr = dp.dot(r);
            if (qq < 1e-12f) {
                t = 0f;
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
        return new Vector3f(p0).fma(s, dp).sub(new Vector3f(q0).fma(t, dq)).length();
    }

    private static float clamp01(float value) {
        return Math.min(Math.max(value, 0f), 1f);
    }

    /**
     * The next simulated child (the centroid of several, so a bone fanning out into many strands swings along their
     * mean direction rather than along whichever strand comes first), any offset child, or null.
     */
    private static Vector3f tail(HumanoidSource source, List<Integer> children, Map<Integer, Integer> drivers,
        Vector3f head) {
        Vector3f fallback = null;
        var simulated = new Vector3f();
        var simulatedCount = 0;
        for (var child : children) {
            var position = position(source, child);
            if (position.distanceSquared(head) < 1e-8f) {
                continue;
            }
            if (drivers.containsKey(child)) {
                simulated.add(position);
                simulatedCount++;
            } else if (fallback == null) {
                fallback = position;
            }
        }
        if (simulatedCount > 0 && simulated.div(simulatedCount).distanceSquared(head) >= 1e-8f) {
            return simulated;
        }
        return fallback;
    }

    private static float radius(Body body) {
        return switch (body.shape) {
            case BOX -> Math.min(body.size.x, Math.min(body.size.y, body.size.z));
            default -> body.size.x;
        };
    }

    /**
     * The body as a collider carried by the given bone. Spheres stay spheres; capsules keep their axis; boxes become
     * capsules along their longest axis.
     */
    private static HumanoidSource.SpringCollider collider(Body body, int bone) {
        Vector3f axis;
        float half;
        float radius;
        switch (body.shape) {
            case CAPSULE -> {
                axis = new Vector3f(0f, 1f, 0f);
                half = body.size.y * 0.5f;
                radius = body.size.x;
            }
            case BOX -> {
                var e = body.size;
                var longest = e.x >= e.y && e.x >= e.z ? 0 : e.y >= e.z ? 1 : 2;
                axis = new Vector3f(longest == 0 ? 1f : 0f, longest == 1 ? 1f : 0f, longest == 2 ? 1f : 0f);
                var others = longest == 0 ? new float[] {e.y, e.z}
                    : longest == 1 ? new float[] {e.x, e.z} : new float[] {e.x, e.y};
                radius = (others[0] + others[1]) * 0.5f;
                half = Math.max(e.get(longest) - radius, 0f);
            }
            default -> {
                axis = new Vector3f();
                half = 0f;
                radius = body.size.x;
            }
        }
        body.rotation.transform(axis).mul(half);
        return new HumanoidSource.SpringCollider(bone, new Vector3f(body.position).sub(axis),
            new Vector3f(body.position).add(axis), Math.max(radius, 0f));
    }
}
