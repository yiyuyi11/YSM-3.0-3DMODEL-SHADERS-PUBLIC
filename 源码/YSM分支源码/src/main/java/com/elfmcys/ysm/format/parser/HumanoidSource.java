package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.util.Closeable;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/**
 * Format-neutral humanoid read from VRM, PMX or PMD: a node tree with rest positions and a triangle mesh already
 * skinned into the rest pose. Space is right-handed, Y up, meters; facing is resolved later.
 */
final class HumanoidSource implements Closeable {
    java.util.Set<String> bakedSpringPreviewBones = java.util.Set.of();
    boolean hipClothContacts;
    /** humanoid.json "cloth_solver": "xpbd": the hip cloth groups solve as one native XPBD island. */
    boolean clothIsland;
    /** humanoid.json "cloth_solver": "xpbd_body": the spring joints but the breasts' and the arms' do. */
    boolean clothBody;
    /**
     * humanoid.json "cloth_damping": "magica" (with "cloth_solver": "xpbd" only): the island's cloth pieces take Magica
     * Cloth 2's velocity attenuation, contact friction and particle speed limit.
     */
    boolean clothDampingMagica;
    /**
     * humanoid.json "cloth_softness" (0..1, with "cloth_solver": "xpbd" only): 0, the default, keeps the island's lateral
     * links as they are; toward 1 they pull less and stretch further, for looser, more swinging cloth (qipaos).
     */
    float clothSoftness;
    /**
     * humanoid.json "cloth_solver": "magica": the "xpbd" island stepped as Magica Cloth 2 BoneCloth (its damping, masses
     * by depth and triangle bending of the cloth panels).
     */
    boolean clothMagica;
    /** Magica Cloth 2's bending stiffness the skirts and clothes of the reference profiles use. */
    static final float DEFAULT_CLOTH_BEND = 0.55f;
    /** humanoid.json "cloth_bend" (0..1, with "cloth_solver": "magica" only): the triangle bending stiffness. */
    float clothBend = DEFAULT_CLOTH_BEND;
    /**
     * humanoid.json "material_alpha": material name to its opacity, 0..1, replacing the file's
     * ({@link MaterialOpacity}).
     */
    java.util.Map<String, Float> materialAlpha = java.util.Map.of();
    /**
     * MMD joints between simulated bones neither of which hangs from the other (a skirt's or a veil's neighbouring
     * strips), node pairs; the cloth islands link them ({@link HipClothContacts#island}, {@link ClothIsland}).
     */
    final IntArrayList mmdCrossJoints = new IntArrayList();
    static final int OPAQUE = 0;
    static final int MASK = 1;
    /** Partial alpha; imports dither it to cutout coverage (see {@link TextureAtlas}). */
    static final int BLEND = 2;

    /** Joint value for vertices attached to the synthetic YSM root. */
    static final int ROOT_JOINT = -1;

    /** @param outline the toon outline drawn around this material's surfaces, or null for none */
    record Material(String name, @Nullable HumanoidTexture texture, float r, float g, float b, float a, int alphaMode,
        float cutoff, @Nullable Outline outline) {
    }

    /**
     * Inverted-hull outline: the surface pushed out along its normal by width meters and drawn from the inside in a
     * solid color, so only a rim shows around the silhouette and creases.
     */
    record Outline(float r, float g, float b, float width) {

        /** Thinner outlines vanish at the distances a player model is seen from; thicker ones look like a shell. */
        static final float MIN_WIDTH = 0.002f;
        static final float MAX_WIDTH = 0.012f;

        static Outline of(float r, float g, float b, float width) {
            return new Outline(clamp01(r), clamp01(g), clamp01(b), Math.min(Math.max(width, MIN_WIDTH), MAX_WIDTH));
        }

        private static float clamp01(float value) {
            return Float.isFinite(value) ? Math.min(Math.max(value, 0f), 1f) : 0f;
        }
    }

    record Metadata(String name, List<String> authors, String license) {
    }

    /**
     * A simulated bone: it swings about its rest position so that it points at a tail that follows inertia, gravity and
     * stiffness. tail and the gravity direction are in rest space; gravity (0, -1, 0) is world down.
     *
     * @param limit the range the bone's direction may take, or null for none
     */
    record SpringJoint(int node, Vector3f tail, float hitRadius, float stiffness, float drag, float gravityPower,
        Vector3f gravity, int chain, @Nullable SpringLimit limit) {
        SpringJoint(int node, Vector3f tail, float hitRadius, float stiffness, float drag, float gravityPower,
            Vector3f gravity, int chain) {
            this(node, tail, hitRadius, stiffness, drag, gravityPower, gravity, chain, null);
        }

        SpringJoint withHitRadius(float radius) {
            return new SpringJoint(node, tail, radius, stiffness, drag, gravityPower, gravity, chain, limit);
        }
    }

    /**
     * VRMC_springBone_limit angle limit. frame is the limit space in rest space: its +Y is the cone / hinge axis, the
     * hinge turns about +X, spherical pitch turns about +X and yaw toward +X. angle is the cone or hinge angle or the
     * spherical pitch, yaw the spherical yaw, in radians.
     */
    record SpringLimit(int type, Quaternionf frame, float angle, float yaw) {
        static final int CONE = 1;
        static final int HINGE = 2;
        static final int SPHERICAL = 3;
    }

    /**
     * Capsule from head to tail in rest space carried by a node; a sphere when both coincide. {@link #OUTSIDE} keeps
     * tails out of it, {@link #INSIDE} keeps them in it; a {@link #PLANE} passes through head with its normal toward
     * tail and keeps tails on the normal's side (radius unused).
     */
    record SpringCollider(int node, Vector3f head, Vector3f tail, float radius, int type) {
        static final int OUTSIDE = 0;
        static final int INSIDE = 1;
        static final int PLANE = 2;

        SpringCollider(int node, Vector3f head, Vector3f tail, float radius) {
            this(node, head, tail, radius, OUTSIDE);
        }
    }

    /**
     * The {@link #springColliders} indices a chain's joints collide with, and the node whose space carries the chain's
     * inertia (VRM spring center; -1 for world space).
     */
    record SpringChain(int[] colliders, int center) {
    }

    /** humanoid.json "skirt_weight": auto (heavy by {@link SpringTune#heavy}), light or heavy skirts. */
    enum SkirtWeight { AUTO, LIGHT, HEAVY }

    /**
     * A facial expression or other shape key: rest-space vertex offsets at full weight, summed when several sources
     * move the same vertex. Names follow VRM 1.0 presets where the source has an equivalent (blink, aa, happy, ...).
     */
    static final class Expression {
        final String name;
        final IntArrayList vertices = new IntArrayList();
        final FloatArrayList deltas = new FloatArrayList();
        private final Int2IntOpenHashMap slots = new Int2IntOpenHashMap();

        Expression(String name) {
            this.name = name;
            slots.defaultReturnValue(-1);
        }

        void add(int vertex, float x, float y, float z) {
            if (x == 0f && y == 0f && z == 0f) {
                return;
            }
            var slot = slots.get(vertex);
            if (slot < 0) {
                slots.put(vertex, vertices.size());
                vertices.add(vertex);
                deltas.add(x);
                deltas.add(y);
                deltas.add(z);
            } else {
                deltas.set(slot * 3, deltas.getFloat(slot * 3) + x);
                deltas.set(slot * 3 + 1, deltas.getFloat(slot * 3 + 1) + y);
                deltas.set(slot * 3 + 2, deltas.getFloat(slot * 3 + 2) + z);
            }
        }
    }

    /** Default rendered height in blocks, feet to the top of the mesh: two blocks, like a tall player model. */
    static final float DEFAULT_HEIGHT = 2f;
    /** Rendered height in blocks; humanoid.json may set it. */
    float height = DEFAULT_HEIGHT;
    /**
     * Default scale of held items. Items keep the default model's size, sized for its blocky limbs; at two blocks tall
     * a humanoid's limbs are far slimmer, and full-size items look oversized in its hands.
     */
    static final float DEFAULT_ITEM_SCALE = 0.7f;
    /** Scale of held items; humanoid.json may set it. */
    float itemScale = DEFAULT_ITEM_SCALE;
    /**
     * Whether the model's own toon outlines (PMX edges, MToon outlines) become inverted hulls; humanoid.json may turn
     * them on. Off by default: the stylized-PBR shading separates the figure with rim light instead.
     */
    boolean outline;
    /**
     * Whether skirt-like spring chains get leg colliders fitted to the mesh ({@link ClothColliders}). Off by default
     * but for PMX / PMD ({@link SpringTune#gachaDefaults}): the author's own colliders come first; humanoid.json's
     * "cloth_colliders" turns it on or off.
     */
    boolean clothColliders;
    /**
     * Whether the upper part of those skirts follows the thighs in part through its skin weights. Off by default;
     * humanoid.json's "cloth_follow": true turns it on.
     */
    boolean clothFollow;
    /**
     * Per-model leg collider tuning for {@link ClothColliders} (humanoid.json, model units = metres at the model's own
     * scale): "cloth_collider_skin", how far the fitted colliders stand out of the skin (negative: the default share of
     * the thigh); "cloth_collider_rest_depth", how deep a skirt joint may rest inside one before it shrinks (negative:
     * the default).
     */
    float clothColliderSkin = -1f;
    float clothColliderRestDepth = -1f;
    /** "cloth_collider_scale": radius multipliers of the thigh, calf, knee and between-thighs colliders. */
    float[] clothColliderScale = {1f, 1f, 1f, 1f};
    /** "cloth_collider_bands": how many capsules fit each thigh and each calf. */
    int clothThighBands = 4;
    int clothCalfBands = 2;
    /**
     * "cloth_collider_chains": spring bones whose chains get the leg colliders, in place of the skirt detection (null:
     * detect).
     */
    @Nullable
    List<String> clothColliderChains;
    /** "cloth_colliders_manual": the leg colliders as written, in place of the fitted ones (null: fit). */
    @Nullable
    List<ManualCollider> clothCollidersManual;

    /** One hand-written collider: the bone (model or humanoid name) carrying it, its rest-pose ends and radius. */
    record ManualCollider(String bone, Vector3f head, Vector3f tail, float radius) {
    }

    /**
     * Anti-clip layers ({@link AntiClip}), each on by default: hair chains collide with the fitted body proxy
     * (humanoid.json "anti_clip_colliders"), joints keep a backstop against it ("anti_clip_backstop") and soft
     * vertices are pushed out of it after skinning ("anti_clip_push"); hems (skirts, dress hems) get rest-clear
     * colliders and the proxy's legs ("anti_clip_hem_colliders"), links between neighbouring chains
     * ("anti_clip_hem_links", with points along them kept out of the legs: "anti_clip_hem_link_collision"), leg sync
     * ("anti_clip_hem_sync") and a smooth push ("anti_clip_push_smooth"); the push also keeps cloth out of the legs'
     * skin ("anti_clip_push_skin"); "anti_clip": false turns all of them off.
     */
    boolean antiClip = true;
    boolean antiClipColliders = true;
    boolean antiClipBackstop = true;
    boolean antiClipPush = true;
    boolean antiClipHemColliders = true;
    boolean antiClipHemLinks = true;
    boolean antiClipHemLinkCollision = true;
    boolean antiClipHemSync = true;
    boolean antiClipPushSmooth = true;
    boolean antiClipPushSkin = true;
    /**
     * Inertia limits ({@link AntiClip}), on by default ("anti_clip_inertia"): spring tails stay behind in the world
     * for at most "anti_clip_inertia_turn_limit" degrees of turn and "anti_clip_inertia_move_limit" model units of
     * travel per second (0: no limit), faster motion carries them with the model; "anti_clip_world_inertia" (0..1) is
     * the share of the motion within the limits they feel.
     */
    boolean antiClipInertia = true;
    float antiClipInertiaTurnLimit = AntiClip.INERTIA_TURN_LIMIT;
    float antiClipInertiaMoveLimit = AntiClip.INERTIA_MOVE_LIMIT;
    float antiClipWorldInertia = 1f;
    /**
     * Bones of the spring chains that make the model's hem (humanoid.json "anti_clip_hem_chains", any joint's bone of
     * each chain), for cloth the hem rule does not find; empty: found by rule.
     */
    java.util.Set<String> antiClipHemChains = java.util.Set.of();
    /**
     * Spring response ({@link SpringTune}): extra damping of hair and cloth chains (humanoid.json
     * "spring_damping_hair" / "spring_damping_cloth", 0..1), stiffness multipliers ("spring_stiffness_hair" /
     * "spring_stiffness_cloth") and the time constant of the body velocity the drag follows
     * ("spring_body_velocity_seconds", 0: the native 0.1 s).
     */
    float springDampingHair = SpringTune.DAMPING_HAIR;
    float springDampingCloth = SpringTune.DAMPING_CLOTH;
    float springDampingUpperTorso;
    float springStiffnessHair = 1f;
    float springStiffnessCloth = 1f;
    float springBodyVelocitySeconds = SpringTune.BODY_VELOCITY_SECONDS;
    /**
     * Skirt float ({@link SpringTune}, humanoid.json "skirt_float", 0..1; 0, the default, leaves lower-body cloth as it
     * is).
     */
    float skirtFloat;
    /**
     * Gacha style springs ({@link SpringTune#apply}'s per-class float and damping, {@link SwingLimits}): humanoid.json
     * "gacha_springs"; on by default for PMX / PMD with the rest of the style ({@link SpringTune#gachaDefaults}), off
     * for the other formats.
     */
    boolean gachaSprings;
    /**
     * Skirt weight in the gacha style (humanoid.json "skirt_weight"): heavy skirts swing as heavy cloth
     * ({@link SpringTune#heavy}); auto, the default, takes long skirts that hug the legs for heavy.
     */
    SkirtWeight skirtWeight = SkirtWeight.AUTO;
    /** humanoid.json "skirt_rings": a skirt's centre strands join the cloth island ({@link HipClothContacts#groups}). */
    boolean skirtRings;
    /**
     * humanoid.json "island_hem_links": a model without joints between strips (VRM) keeps its links between island
     * joints (AntiClip's hem links) as the island's lateral links ({@link HipClothContacts#island}); off by default.
     */
    boolean islandHemLinks;
    /**
     * humanoid.json "hair_look" (default true): the strands hanging from the head follow the neck by how far below the
     * head's pivot they hang, so looking up does not swing back hair through the chest ({@link HairLook}).
     */
    boolean hairLook = true;
    /**
     * humanoid.json "endfield_mc2" (default true): an Arknights: Endfield character whose original Magica Cloth 2
     * setup ships with the mod gets it in place of its springs ({@link EndfieldMc2Setup}); false keeps the model's own.
     */
    boolean endfieldMc2 = true;
    /** The original Magica Cloth 2 setup the springs took ({@link EndfieldMc2Setup#apply}), or null. */
    @Nullable
    EndfieldMc2Setup.Applied mc2;
    /**
     * humanoid.json "skirt_links": true links a skirt's neighbouring strands level by level in the default springs,
     * "cone" also puts a wide cone in place of the swing limits below each linked strand's top ({@link SkirtLinks});
     * off by default. "skirt_link_stretch" (0..1): how far those links may stretch, share of their rest distance.
     */
    SkirtLinks.Mode skirtLinks = SkirtLinks.Mode.OFF;
    float skirtLinkStretch = AntiClip.LINK_STRETCH;
    /**
     * humanoid.json "stockings": the materials, by name, that are stockings, tights or pantyhose (class
     * {@link SpecularAtlas#STOCKING}), in place of the name rule ({@link HumanoidImport}'s STOCKING_NAME); an empty list
     * turns the rule off. Null: the rule.
     */
    @Nullable
    java.util.Set<String> stockings;
    /**
     * humanoid.json "woven_materials" (material names) and "woven_vertex_ranges" (source vertices): the cloth, unknown
     * and (by vertex only) skin triangles that become woven cloth ({@link SpecularAtlas#WOVEN}).
     */
    java.util.Set<String> wovenMaterials = java.util.Set.of();
    java.util.BitSet wovenVertices = new java.util.BitSet();
    /**
     * Back keep ({@link BackKeep}), off by default but for PMX / PMD: humanoid.json "back_keep": true, or a clearance
     * in model units, puts a one-sided plane behind the back that the strands hanging behind the body (veils, back hair,
     * capes) cannot cross to the front. Optional: "back_keep_cone" (degrees, 0: none) and "back_keep_stiffness" (a
     * factor, 1: unchanged) hold them nearer the animated pose, "back_keep_hair_gap" (model units) keeps them further
     * off the hair they yield to, and "back_keep_bones" / "back_keep_exclude" add or leave out bones and the joints
     * below them.
     */
    boolean backKeep;
    float backKeepClearance = BackKeep.DEFAULT_CLEARANCE;
    float backKeepCone;
    float backKeepStiffness = 1f;
    float backKeepHairGap;
    java.util.Set<String> backKeepBones = java.util.Set.of();
    java.util.Set<String> backKeepExclude = java.util.Set.of();
    /**
     * Two simulated PMX parts that collide with each other's bodies push each other ({@link MmdPhysics}); by default
     * only the outer one yields. humanoid.json "mmd_mutual_colliders": true keeps both directions.
     */
    boolean mmdMutualColliders;
    /**
     * Walk and run starts and stops ({@link LocoTransitions}), on by default; humanoid.json "loco_transitions": false
     * leaves idle, walk and run as the only locomotion clips.
     */
    boolean locoTransitions = true;
    /**
     * Ground speed (blocks per second) under which Endfield's walk loop blends in ({@link EndfieldLocomotion}): it walks
     * alone at and under the figure's own walk speed (at most {@link EndfieldLocomotion#SLOW_BAND} of this).
     * humanoid.json "slow_walk_below"; 0 leaves the slow walk out.
     */
    float slowWalkBelow = EndfieldLocomotion.SLOW_WALK_BELOW;
    /**
     * Motion-captured TACZ gun clips ({@link TacReference}) in place of the fitted default ones, on by default;
     * humanoid.json "tac_reference": false keeps {@link TaczRetarget}'s clips.
     */
    boolean tacReference = true;
    /**
     * Lying prone and crawling without a gun as the model's own rifle prone ({@link ProneGunStyle}), on by default;
     * humanoid.json "prone_gun_style": false keeps the procedural clips.
     */
    boolean proneGunStyle = true;
    /**
     * Hair and cloth sway a little while standing ({@link IdleBreeze}: the springs' top joints turned by an emulated
     * scene wind, faded out by the ground speed), on by default; humanoid.json "idle_breeze": false leaves it out.
     */
    boolean idleBreeze = true;
    /**
     * Where the generated clips' arms come from ({@link HumanMegaArms}): humanoid.json "motion_set" "humanmega" (the
     * default) puts the HumanMega reference's arms on the stances, "classic" keeps the clips as they were before it.
     */
    String motionSet = HumanMegaArms.HUMANMEGA;

    final List<String> nodeNames = new ArrayList<>();
    final IntArrayList parents = new IntArrayList();
    /** Parent in the YSM skeleton; differs from the source parent where a constraint drives the node. */
    final IntArrayList skeletonParents = new IntArrayList();
    final FloatArrayList nodePositions = new FloatArrayList();

    /**
     * VRM humanoid bone names to nodes. Required: hips, spine, head and the upper/lower arm, hand, upper/lower leg and
     * foot of both sides. Optional: neck, chest, shoulders, and lowerBody (a pelvis bone between hips and legs).
     */
    final Map<String, Integer> humanoid = new HashMap<>();

    final FloatArrayList positions = new FloatArrayList();
    final FloatArrayList normals = new FloatArrayList();
    final FloatArrayList uvs = new FloatArrayList();
    /** Four node indices per vertex; {@link #ROOT_JOINT} where weight is zero or the vertex is unparented. */
    final IntArrayList joints = new IntArrayList();
    final FloatArrayList weights = new FloatArrayList();
    final IntArrayList triangles = new IntArrayList();
    final IntArrayList triangleMaterials = new IntArrayList();
    final List<Material> materials = new ArrayList<>();
    /** glTF material index of every material (VRM only, -1 elsewhere), for the rig export. */
    final IntArrayList materialGltf = new IntArrayList();
    /** glTF image index of every material's base colour texture (VRM only, -1 for none), for the rig export. */
    final IntArrayList materialImage = new IntArrayList();
    /** Per-vertex outline width factor (PMX edge scale); empty means 1 for every vertex. */
    final FloatArrayList edgeScales = new FloatArrayList();
    Metadata metadata = new Metadata("", List.of(), "");

    /** At most one joint per node. */
    final List<SpringJoint> springJoints = new ArrayList<>();
    final List<SpringCollider> springColliders = new ArrayList<>();
    /** Per chain, the colliders its joints collide with and its center. */
    final List<SpringChain> springChains = new ArrayList<>();

    /** Unique names; empty expressions are dropped on import. */
    final List<Expression> expressions = new ArrayList<>();

    /** The expression of that name, created on first use. */
    Expression expression(String name) {
        for (var expression : expressions) {
            if (expression.name.equals(name)) {
                return expression;
            }
        }
        var created = new Expression(name);
        expressions.add(created);
        return created;
    }

    int addNode(String name, int parent, float x, float y, float z) {
        nodeNames.add(name);
        parents.add(parent);
        skeletonParents.add(parent);
        nodePositions.add(x);
        nodePositions.add(y);
        nodePositions.add(z);
        return nodeNames.size() - 1;
    }

    int nodeCount() {
        return nodeNames.size();
    }

    int vertexCount() {
        return positions.size() / 3;
    }

    @Override
    public void close() {
        var closed = new IdentityHashMap<HumanoidTexture, Boolean>();
        for (var material : materials) {
            if (material.texture() != null && closed.put(material.texture(), Boolean.TRUE) == null) {
                material.texture().close();
            }
        }
    }
}
