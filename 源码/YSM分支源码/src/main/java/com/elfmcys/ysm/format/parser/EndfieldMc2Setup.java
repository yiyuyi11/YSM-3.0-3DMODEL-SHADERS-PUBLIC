package com.elfmcys.ysm.format.parser;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/**
 * Arknights: Endfield characters' original Magica Cloth 2 setups: the game's cloth components (BoneCloth teams: root
 * bones, fixed / moving bones, per-team gravity, damping, angle restoration and limit, tether, inertia, friction,
 * particle radius by depth) and their capsule / sphere colliders on named bones, as the resource
 * {@code /ysm/endfield_mc2/<model>.json} (one JSON per model). A model takes a setup when every bone its teams name exists by name and lies where the
 * setup has it (the VRM rest pose is the game's bind pose); humanoid.json "endfield_mc2": false keeps the model's own
 * springs. The springs then are the teams' moving bones only (cloth island particles stepped as Magica Cloth 2 does,
 * SpringJoint.team), with the game's colliders instead of the fitted leg colliders.
 */
final class EndfieldMc2Setup {
    private static final String ROOT = "/ysm/endfield_mc2/";
    /** How far (meters) a bone may lie from the setup's place before the setup is taken for another model. */
    private static final float MATCH_DISTANCE = 0.003f;
    /**
     * Offline tuning only: -Dysm.endfield.mc2.fitLegs=true / false overrides each setup's "fit_legs" (whether its
     * skirt teams also take the leg colliders fitted to the mesh, measured per model).
     */
    private static final String FIT_LEGS = System.getProperty("ysm.endfield.mc2.fitLegs");

    /** A team particle's Magica parameters on the joint whose tail it is. */
    record Joint(int team, float restoration, float depth) {
    }

    /** A team's parameters, in the setup's units (meters, degrees per second). */
    record Team(String name, float gravityFalloff, float restorationFalloff, float restorationAttenuation,
        float limitStiffness, float tetherCompression, float friction, float particleSpeedLimit, float worldInertia,
        float rotationSpeedLimit, float movementSpeedLimit, float localInertia, float depthInertia) {
    }

    /**
     * The setup the springs took: per joint node its team particle, the teams, per collider index its radius at the
     * tail (tapered capsules).
     */
    record Applied(String model, Map<Integer, Joint> joints, List<Team> teams, Map<Integer, Float> tailRadius,
        boolean fitLegs) {
    }

    private EndfieldMc2Setup() {
    }

    /** Replaces source's springs by the matching setup's; null when no setup matches (springs untouched). */
    @Nullable
    static Applied apply(HumanoidSource source) throws IOException {
        if (!source.endfieldMc2) {
            return null;
        }
        var index = resource("index.tsv");
        if (index == null) {
            return null;
        }
        var nodes = new HashMap<String, Integer>();
        for (var i = 0; i < source.nodeNames.size(); i++) {
            nodes.putIfAbsent(source.nodeNames.get(i), i);
        }
        for (var line : new String(index, StandardCharsets.UTF_8).split("\n")) {
            var parts = line.strip().split("\t");
            if (parts.length < 2) {
                continue;
            }
            var signature = parts[1].split(",");
            var all = signature.length > 0;
            for (var bone : signature) {
                all &= nodes.containsKey(bone);
            }
            if (!all) {
                continue;
            }
            var data = resource(parts[0] + ".json");
            if (data == null) {
                continue;
            }
            var setup = JsonParser.parseString(new String(data, StandardCharsets.UTF_8)).getAsJsonObject();
            var applied = apply(source, nodes, parts[0], setup);
            if (applied != null) {
                return applied;
            }
        }
        return null;
    }

    @Nullable
    private static byte[] resource(String name) throws IOException {
        try (InputStream stream = EndfieldMc2Setup.class.getResourceAsStream(ROOT + name)) {
            return stream == null ? null : stream.readAllBytes();
        }
    }

    private static Vector3f vector(JsonArray array) {
        return new Vector3f(array.get(0).getAsFloat(), array.get(1).getAsFloat(), array.get(2).getAsFloat());
    }

    private static Vector3f rest(HumanoidSource source, int node) {
        return new Vector3f(source.nodePositions.getFloat(node * 3), source.nodePositions.getFloat(node * 3 + 1),
            source.nodePositions.getFloat(node * 3 + 2));
    }

    @Nullable
    private static Applied apply(HumanoidSource source, Map<String, Integer> nodes, String model, JsonObject setup) {
        var teamsJson = setup.getAsJsonArray("teams");
        // Every bone the teams name that the model has must lie where the setup has it.
        for (var t : teamsJson) {
            for (var p : t.getAsJsonObject().getAsJsonArray("particles")) {
                var particle = p.getAsJsonObject();
                var node = nodes.get(particle.get("bone").getAsString());
                if (node != null && particle.get("pos").isJsonArray()
                    && rest(source, node).distance(vector(particle.getAsJsonArray("pos"))) > MATCH_DISTANCE) {
                    System.out.println("[YSM] endfield mc2: " + model + " does not fit this model ("
                        + particle.get("bone").getAsString() + " lies elsewhere)");
                    return null;
                }
            }
        }
        var joints = new ArrayList<HumanoidSource.SpringJoint>();
        var extras = new HashMap<Integer, Joint>();
        var teams = new ArrayList<Team>();
        var colliders = new ArrayList<HumanoidSource.SpringCollider>();
        var tailRadius = new HashMap<Integer, Float>();
        var chains = new ArrayList<HumanoidSource.SpringChain>();
        var collidersJson = setup.getAsJsonArray("colliders");
        var colliderIndex = new int[collidersJson.size()];
        for (var c = 0; c < collidersJson.size(); c++) {
            var collider = collidersJson.get(c).getAsJsonObject();
            var node = collider.get("bone").isJsonNull() ? null : nodes.get(collider.get("bone").getAsString());
            colliderIndex[c] = -1;
            if (node == null) {
                continue;
            }
            colliderIndex[c] = colliders.size();
            var radius = collider.get("radius").getAsFloat();
            var tail = collider.get("tail_radius").getAsFloat();
            if (tail != radius) {
                tailRadius.put(colliders.size(), tail);
            }
            colliders.add(new HumanoidSource.SpringCollider(node, vector(collider.getAsJsonArray("head")),
                vector(collider.getAsJsonArray("tail")), radius));
        }
        var dropped = 0;
        for (var t = 0; t < teamsJson.size(); t++) {
            var team = teamsJson.get(t).getAsJsonObject();
            var particles = team.getAsJsonArray("particles");
            var count = particles.size();
            var parent = new int[count];
            var moving = new boolean[count];
            var subtree = new int[count];
            for (var k = 0; k < count; k++) {
                var particle = particles.get(k).getAsJsonObject();
                parent[k] = particle.get("parent").getAsInt();
                moving[k] = particle.get("attr").getAsString().equals("move") && particle.get("pos").isJsonArray();
            }
            for (var k = count - 1; k >= 0; k--) {
                subtree[k]++;
                if (parent[k] >= 0) {
                    subtree[parent[k]] += subtree[k];
                }
            }
            var chainColliders = new ArrayList<Integer>();
            for (var c : team.getAsJsonArray("colliders")) {
                if (colliderIndex[c.getAsInt()] >= 0) {
                    chainColliders.add(colliderIndex[c.getAsInt()]);
                }
            }
            chains.add(new HumanoidSource.SpringChain(chainColliders.stream().mapToInt(Integer::intValue).toArray(),
                -1));
            var chain = chains.size() - 1;
            var useLimit = team.get("limit").getAsBoolean();
            var gravity = team.get("gravity").getAsFloat();
            var gravityDir = vector(team.getAsJsonArray("gravity_dir"));
            if (gravityDir.lengthSquared() > 0f) {
                gravityDir.normalize();
            }
            teams.add(new Team(team.get("name").getAsString(), team.get("gravity_falloff").getAsFloat(),
                team.get("restoration_falloff").getAsFloat(), team.get("restoration_attenuation").getAsFloat(),
                team.get("limit_stiffness").getAsFloat(), team.get("tether_compression").getAsFloat(),
                team.get("friction").getAsFloat(), Math.max(team.get("particle_speed_limit").getAsFloat(), 0f),
                team.get("world_inertia").getAsFloat(), Math.max(team.get("rotation_speed_limit").getAsFloat(), 0f),
                Math.max(team.get("movement_speed_limit").getAsFloat(), 0f), team.get("local_inertia").getAsFloat(),
                team.get("depth_inertia").getAsFloat()));
            // A joint per bone with a moving child: its tail the child with the most bones below (the others,
            // branches, hang from its pivot through their own joints' pivot particles).
            for (var k = 0; k < count; k++) {
                var particle = particles.get(k).getAsJsonObject();
                var attr = particle.get("attr").getAsString();
                if (attr.equals("invalid")) {
                    continue;
                }
                var child = -1;
                for (var c = k + 1; c < count; c++) {
                    if (parent[c] == k && moving[c] && (child < 0 || subtree[c] > subtree[child])) {
                        child = c;
                    }
                }
                var node = nodes.get(particle.get("bone").getAsString());
                if (child < 0) {
                    continue;
                }
                if (node == null) {
                    dropped++;
                    continue;
                }
                if (extras.containsKey(node)) {
                    continue;  // a bone two teams share keeps its first
                }
                var tip = particles.get(child).getAsJsonObject();
                var tail = vector(tip.getAsJsonArray("pos"));
                var damping = Math.min(Math.max(tip.get("damping").getAsFloat(), 0f), 1f);
                // Magica damps velocity by damping per 90 Hz step; the joint's drag is per 1/60 s.
                var drag = 1f - (float)Math.pow(1f - damping, 1.5);
                HumanoidSource.SpringLimit limit = null;
                var axis = new Vector3f(tail).sub(rest(source, node));
                if (useLimit && axis.lengthSquared() > 1e-12f) {
                    axis.normalize();
                    limit = new HumanoidSource.SpringLimit(HumanoidSource.SpringLimit.CONE,
                        new Quaternionf().rotationTo(0f, 1f, 0f, axis.x, axis.y, axis.z),
                        (float)Math.toRadians(Math.min(Math.max(tip.get("limit_angle").getAsFloat(), 0f), 180f)), 0f);
                }
                extras.put(node, new Joint(teams.size(), Math.min(Math.max(tip.get("restoration").getAsFloat()
                    * 0.2f, 0f), 1f), Math.min(Math.max(tip.get("depth").getAsFloat(), 0f), 1f)));
                joints.add(new HumanoidSource.SpringJoint(node, tail, Math.max(tip.get("radius").getAsFloat(), 0f),
                    1f, drag, gravity, new Vector3f(gravityDir), chain, limit));
            }
        }
        if (joints.isEmpty()) {
            return null;
        }
        // Joints ascend by node so a parent steps before its child.
        joints.sort(java.util.Comparator.comparingInt(HumanoidSource.SpringJoint::node));
        source.springJoints.clear();
        source.springJoints.addAll(joints);
        source.springColliders.clear();
        source.springColliders.addAll(colliders);
        source.springChains.clear();
        source.springChains.addAll(chains);
        System.out.println("[YSM] endfield mc2: " + model + " original cloth setup, " + teams.size() + " teams, "
            + joints.size() + " joints, " + colliders.size() + " colliders"
            + (dropped > 0 ? ", " + dropped + " bones the model lacks" : ""));
        var fitLegs = FIT_LEGS != null ? Boolean.parseBoolean(FIT_LEGS)
            : setup.has("fit_legs") && setup.get("fit_legs").getAsBoolean();
        return new Applied(model, extras, teams, tailRadius, fitLegs);
    }
}
