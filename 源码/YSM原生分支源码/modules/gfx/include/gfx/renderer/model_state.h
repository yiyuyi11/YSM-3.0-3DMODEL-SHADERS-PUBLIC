#pragma once

#include <array>
#include <cstddef>
#include <cstdint>
#include <memory>
#include <span>
#include <type_traits>
#include <vector>

#include <absl/status/statusor.h>

#include "gfx/math/pose_stack.h"
#include "gfx/bake/baked_model.h"
#include "bone_attribute.h"
#include "color.h"
#include "schedule.h"

namespace ysm::gfx::renderer {
struct alignas(64) BonePose {
    mat4 pose = GLM_MAT4_IDENTITY_INIT;
    mat3 normal = GLM_MAT3_IDENTITY_INIT;

    bool uniform_scale = true;
    float tangent_orientation = 1.0f;
    float normal_scale = 1.0f;

    Color color{.packed = 0xFFFFFFFF};
    uint8_t glowing = 0xFFu;
};

static_assert(std::is_standard_layout_v<BonePose>);
static_assert(std::is_trivially_copyable_v<BonePose>);
static_assert(alignof(BonePose) == 64);
static_assert(sizeof(bool) == 1);
static_assert(offsetof(BonePose, normal) == 64);
static_assert(offsetof(BonePose, uniform_scale) == 100);
static_assert(offsetof(BonePose, tangent_orientation) == 104);
static_assert(offsetof(BonePose, normal_scale) == 108);
static_assert(offsetof(BonePose, color) == 112);
static_assert(offsetof(BonePose, glowing) == 116);
static_assert(sizeof(BonePose) == 128);

struct ModelPoseView {
    std::span<const BonePose> bone_poses;
    std::span<const uint16_t> render_bone_indices;
    // Nonzero when the latest extraction wrote the bone's pose.
    std::span<const uint8_t> bone_visited;
};

// Host motion for one spring bone step, all in the current model space.
struct PhysicsFrame {
    // A block beside the body (boxes): its center and its three half axes
    // (orthogonal: a world box turned into model space).
    struct Box {
        std::array<float, 3> center{};
        std::array<std::array<float, 3>, 3> axes{};
    };
    // At most this many boxes.
    static constexpr size_t kMaxBoxes = 8;
    // Packed lengths (Unpack): without and with the floor, and with the floor
    // and the boxes.
    static constexpr size_t kFloatCount = 21;
    static constexpr size_t kFloorFloatCount = 23;
    static constexpr size_t kEnvironmentFloatCount = kFloorFloatCount + 1 + kMaxBoxes * 12;

    // Seconds since the previous extraction. Springs integrate them in fixed
    // steps and draw between the last two; 0 re-poses without integrating.
    float delta_seconds = 0.0f;
    // Restarts every spring from its animated pose.
    bool reset = false;
    // World down, any length.
    std::array<float, 3> gravity{0.0f, -1.0f, 0.0f};
    // Column-major map from the previous step's model space to the current one.
    mat4 motion = GLM_MAT4_IDENTITY_INIT;
    // Floor: a rider's seat (the vehicle seats it there), else the ground
    // under the feet; model units along up (against gravity) from the model
    // origin. The springs keep above a one-way plane there, lowered to the
    // body's lowest point where that lies below it (spring_physics.cc).
    bool floor = false;
    float floor_height = 0.0f;
    // Blocks beside the body (walls, stairs, slabs, fences): the springs keep
    // out of them through a side their head is on (spring_physics.cc).
    uint32_t box_count = 0;
    std::array<Box, kMaxBoxes> boxes{};

    // Packed as delta_seconds, reset (0 or 1), gravity xyz, motion; with
    // kFloorFloatCount floats then floor (0 or 1) and floor_height; with
    // kEnvironmentFloatCount then the box count and per box its center and
    // half axes (12 floats). Fewer floats: no floor, no boxes.
    static PhysicsFrame Unpack(std::span<const float> packed);
};

// Contact statistics of the spring steps, for offline replays: collected
// while a ModelState has them set (SetSpringStats), never otherwise. One
// record per joint (baked order) and fixed step; the cloth island counts its
// contacts between particles too.
struct SpringStats {
    // Collider codes beside SpringCollider indices: a joint's backstop
    // (kBackstop | body capsule index), another island joint (kIsland | joint),
    // the floor (PhysicsFrame::floor), a block (kBox | PhysicsFrame box).
    static constexpr uint32_t kNone = UINT32_MAX;
    static constexpr uint32_t kBox = 0x10000000u;
    static constexpr uint32_t kFloor = 0x20000000u;
    static constexpr uint32_t kBackstop = 0x40000000u;
    static constexpr uint32_t kIsland = 0x80000000u;

    struct Joint {
        // Fixed steps the tail was pushed out of something.
        uint32_t contact_steps = 0;
        // Touch, free, touch again within switch_steps fixed steps.
        uint32_t switches = 0;
        // Consecutive contact steps whose push normals point apart (dot < 0).
        uint32_t flips = 0;
        // Largest push-out in one step (model units) and tail speed (model
        // units per second, in model space).
        float max_push = 0.0f;
        float max_speed = 0.0f;
        // What the latest switch touched.
        uint32_t switch_collider = kNone;
        // Latest contact: step + 1 (0: none), what and along which normal;
        // whether the latest step touched.
        uint64_t last_contact = 0;
        uint32_t last_collider = kNone;
        std::array<float, 3> last_normal{};
        bool touching = false;
    };

    uint32_t switch_steps = 12;
    // Fixed steps so far.
    uint64_t steps = 0;
    std::vector<Joint> joints;
    // Seconds the cloth island's fixed steps took, summed (callers reset it),
    // and of that before the substeps and in the substeps' phases (the chain
    // constraints and links, colliders and backstops, segment contacts, the
    // velocity update); segment pairs and colliders near each other, summed
    // over steps, and contacts, summed over substeps.
    double island_seconds = 0.0;
    double island_setup_seconds = 0.0;
    std::array<double, 4> island_phase_seconds{};
    uint64_t island_candidates = 0;
    uint64_t island_colliders = 0;
    uint64_t island_contacts = 0;
    // After each fixed step's last projections: the deepest a tail stayed in
    // a capsule (model units) and how many tails stayed deeper than 1 mm,
    // summed over steps.
    float island_residual = 0.0f;
    uint64_t island_residual_tails = 0;
};

// Where the spring steps of a ModelState spend their time, for offline
// profiling: summed while a ModelState has it set (SetSpringProfile), never
// otherwise (callers reset it). Every second between a step's start and end
// goes to exactly one part.
struct SpringProfile {
    enum Part : uint32_t {
        // Per extraction and fixed step: the plan, carrying the tails with
        // the model, blending the animated poses, centers.
        kPrepare,
        // The default springs (joints outside the cloth island): the
        // animated frame (pose read, leg sync, limit space), inertia,
        // stiffness and gravity, colliders and backstops, bone length and
        // angle limits, anti-clip links between chains, the tail's commit
        // and turning the bones (and the moving colliders' ends).
        kAnimate,
        kIntegrate,
        kCollide,
        kLimits,
        kLinks,
        kWriteBack,
        // The cloth island: its setup (pose read, colliders and segment
        // pairs in reach), prediction and the bones' turn, the XPBD chain
        // constraints (length, bending, attraction, tether), angle limits,
        // lateral links, colliders and backstops (tails, bones, link
        // edges), segment contacts, the velocity update (friction, contact
        // response) and the write-back (turning the bones).
        kIslandSetup,
        kIslandIntegrate,
        kIslandChain,
        kIslandLimits,
        kIslandLinks,
        kIslandCollide,
        kIslandContacts,
        kIslandVelocity,
        kIslandWriteBack,
        // Per extraction: the drawn pose of every joint.
        kDraw,
        kCount,
    };
    static constexpr std::array<const char*, kCount> kNames{
        "prepare",          "animate",         "integrate",      "collide",
        "limits",           "links",           "write-back",     "island setup",
        "island integrate", "island chain",    "island limits",  "island links",
        "island collide",   "island contacts", "island velocity", "island write-back",
        "draw"};
    std::array<double, kCount> seconds{};
    // Fixed steps so far.
    uint64_t steps = 0;
};

class ModelState {
   public:
    struct ExtractOutput {
        uint32_t vertex_count = 0;
        // Separate outline pass output; excluded from vertex_count.
        uint32_t outline_vertex_count = 0;
        uint32_t locator_count = 0;
        bool schedule_updated = false;
    };

    // physics: steps the model's spring bones after posing; null clears them
    // and leaves bones at their animated pose.
    template <typename SimdTag>
    absl::StatusOr<ExtractOutput> Extract(
        SimdTag tag,
        const std::shared_ptr<bake::BakedModel>& baked_model,
        std::span<const BoneAttribute> bone_attributes,
        size_t locator_capacity, const PhysicsFrame* physics = nullptr);

    template <typename SimdTag>
    absl::StatusOr<ExtractOutput> ExtractSubtree(
        SimdTag tag,
        const std::shared_ptr<bake::BakedModel>& baked_model,
        std::span<const BoneAttribute> bone_attributes,
        size_t locator_capacity, size_t root_index);

    void Invalidate() noexcept { valid_ = false; }

    [[nodiscard]] std::span<const uint16_t> StagedLocatorBoneIndices(
        size_t count) const {
        return std::span(locator_bone_indices_scratch_).first(count);
    }

    [[nodiscard]] bool IsValid() const noexcept { return valid_; }

    [[nodiscard]] const std::shared_ptr<bake::BakedModel>& Model() const {
        return baked_model_;
    }

    [[nodiscard]] size_t RenderBoneSize() const noexcept {
        return render_bone_indices_.size();
    }

    [[nodiscard]] const RenderSchedule& Schedule() const { return schedule_; }

    [[nodiscard]] ModelPoseView PoseView() const {
        return {bone_poses_, render_bone_indices_, bone_visited_};
    }

    // Per mesh morph target, its weight from the latest extraction; all zero
    // or empty when nothing deforms.
    [[nodiscard]] std::span<const float> MorphWeights() const {
        return morph_weights_;
    }

    [[nodiscard]] bool HasActiveMorphs() const noexcept {
        return morphs_active_;
    }

    // Spring LOD: per spring chain, 0 simulates it (FULL), 1 holds it
    // (HOLD): from the next extraction the chain keeps the shape it had then,
    // in its joints' animated frames (carried by its bones), with no
    // integration or collision; on return to FULL it goes on from where it
    // was held at the body's speed. Chains past the span are FULL. A chain holds only
    // when every chain of its piece asks to: those it hangs from or that hang
    // from it, and those a link ties to it (a held chain under a simulated one
    // would ride its swing while the steps hold it still, and the two throw
    // each other). Neither change moves a tail.
    void SetSpringModes(std::span<const uint8_t> modes) {
        spring_chain_modes_.assign(modes.begin(), modes.end());
        spring_holds_dirty_ = true;
    }

    // Crowd tier (YSM client.lod.SpringTierRuntime): whether the model's
    // cloth island runs (false: its joints step as the model's default
    // springs, as the model would without "cloth_solver": "xpbd", when it
    // carries that form, BakedSprings::default_form; else the island stays)
    // and the rate the springs integrate at, in fixed steps per second
    // (within [10, 120]; the island always runs at 120). A rate of 0 turns
    // the springs off: every chain holds as HOLD does (SetSpringModes), in
    // the form and at the rate it had, and nothing steps once all are held;
    // turned on again they go on from the held tails at rest, never from the
    // animated pose. Other changes keep the tails where they are and at their
    // speed, and the drawn tails blend over kTierBlendSeconds from where they
    // were drawn, carried by their bones, so neither form's first steps pop.
    // Default: island on, 120.
    void SetSpringTier(bool island, float rate);

    // Builds the model's spring step plans (both solver forms) ahead of its
    // first extraction, on the caller's thread (the bake worker), so no
    // model state builds them while extracting.
    static void PrepareSprings(const bake::BakedModel& model);

    // Debug: records every fixed step into stats until set to null.
    void SetSpringStats(SpringStats* stats) { spring_stats_ = stats; }

    // Debug: times the parts of every spring step into profile until set to
    // null.
    void SetSpringProfile(SpringProfile* profile) { spring_profile_ = profile; }

   private:
    template <typename SimdTag>
    struct Extraction;

    struct SpringTail {
        std::array<float, 3> current{};
        std::array<float, 3> previous{};
        // The tail as the latest two fixed steps left it, each in the model
        // space of its own step (the body's frame then; not moved with the
        // world since): a coarse step draws between them.
        std::array<float, 3> stepped{};
        std::array<float, 3> stepped_before{};
        // False until seeded from the animated pose.
        bool live = false;
        // HOLD: the tail in the joint bone's animated frame, set on entry
        // (holding: it was held at the latest extraction, carried by its
        // bones, not left in the world).
        std::array<float, 3> held{};
        bool holding = false;
        // Where the latest extraction drew the tail (valid: it was drawn),
        // and during a tier blend where it was drawn before the change, both
        // in the joint bone's animated frame as its pose stood before the
        // joint aimed it (carried by the bones like a held tail).
        std::array<float, 3> drawn{};
        std::array<float, 3> blend{};
        bool drawn_valid = false;
        bool blending = false;
    };

    // A chain's center bone (VRM spring center) across fixed steps.
    struct SpringCenter {
        // The center's pose at the latest fixed step, in the latest model
        // space; and its motion over the current step.
        mat4 pose = GLM_MAT4_IDENTITY_INIT;
        mat4 delta = GLM_MAT4_IDENTITY_INIT;
        // pose holds a step; delta holds this step's motion; the chain runs
        // in the center's space this step.
        bool valid = false;
        bool moved = false;
        bool active = false;
    };

    // A collider's ends as the latest fixed step left them, kept for the
    // colliders on simulated bones (moving), which collide where their bones
    // last swung.
    struct SpringColliderEnds {
        std::array<float, 3> head{};
        std::array<float, 3> tail{};
        std::array<float, 3> head_step{};
        std::array<float, 3> tail_step{};
        bool moving = false;
        bool valid = false;
    };

    // A linked joint's working state within its level's step (anti-clip
    // links): its animated head, direction (leg sync applied) and length,
    // the bone's posed direction (to turn it from), limit space and how far
    // the limit lets go (seated), the tail it is heading for and its contact
    // so far.
    struct SpringLinkState {
        std::array<float, 3> head{};
        std::array<float, 3> direction{};
        std::array<float, 3> posed{};
        std::array<float, 3> limit_x{};
        std::array<float, 3> limit_y{};
        std::array<float, 3> limit_z{};
        std::array<float, 3> next{};
        std::array<float, 3> contact_normal{};
        std::array<float, 3> contact_motion{};
        std::array<float, 3> predicted_step{};
        unsigned moving_contacts = 0;
        float length = 0.0f;
        float seat = 0.0f;
        bool limited = false;
        bool contact = false;
        bool live = false;
        bool moved = false;
    };

    // Cloth island (spring_physics.cc): one particle per island joint, its
    // tail, in baked joint order, so a particle comes after the one its head
    // hangs from. These are a particle's fixed fields (the plan's); its state
    // lives field by field in SpringIsland.
    struct SpringIslandParticle {
        static constexpr uint32_t kPinned = UINT32_MAX;
        // Contacts a tail may keep from one fixed step to the next.
        static constexpr size_t kKeptContacts = 4;
        uint32_t joint = 0;
        // The particle whose tail is this joint's head; kPinned: the head
        // follows the posed bones.
        uint32_t parent = kPinned;
        // A pivot particle (Magica Cloth 2 BoneCloth: every bone's pivot is a
        // particle): the head of joint's bone where it is not the tail of the
        // particle above it (a branch off the side of a bone, overlapping
        // bones). It hangs from the pivot of joint `pivot` (the joint above)
        // as a bone of its own, and the joint's tail particle hangs from it.
        // kPinned: an ordinary particle (the joint's tail).
        uint32_t pivot = kPinned;
        // A pivot particle's frame: the tail particle of joint `pivot`, the
        // bone it sits on. That bone's turn, not the pivot's own swing,
        // carries the pivot's target and the frame of the branch hanging from
        // it. kPinned: an ordinary particle, or a Magica Cloth 2 team's pivot
        // (Magica's angle constraint turns a branch with its edge).
        uint32_t frame = kPinned;
        // The chain (SpringIsland::chain_bounds index), and the colliders its
        // joint's chain names but the island does not carry
        // (SpringPlan::collider_refs[refs_first, + refs_count)).
        uint32_t chain = 0;
        uint32_t refs_first = 0;
        uint32_t refs_count = 0;
        // Whether the joint belongs to a cloth piece (a ring or open sheet of
        // laterally linked cloth strands, not headwear) of a model with Magica
        // cloth damping: only its particles take Magica Cloth's velocity
        // shares, contact friction and speed limit.
        bool piece = false;
        // Magica Cloth 2's particle depth (cloth_damping kMagicaCloth): its
        // level below the pinned head over its chain's deepest level, 1 at
        // the tip; the particle's mass grows toward the root (MathUtility
        // CalcInverseMass).
        float depth = 1.0f;
        // Magica Cloth 2 team (BakedSprings::teams index + 1, 0 none): the
        // particle steps as that team's BoneCloth (spring_physics.cc).
        uint32_t team = 0;
    };
    // A cloth island phase's items (particles or links) in lane batches,
    // items[offsets[b], offsets[b + 1]) for batch b: no two items of a batch
    // touch one particle, and every item comes after the items before it
    // (one by one) that touch its particles, so the batches step exactly as
    // the items one by one.
    struct SpringLaneBatches {
        std::vector<uint32_t> items;
        std::vector<uint32_t> offsets;
    };
    // A collider near a particle this step: its ends at the step's start and
    // end (substeps sweep from one to the other), their motion per second
    // (colliders on simulated bones), how seated the particle's joint is
    // against it (spring_physics.cc SeatShare), whether the tail touches it.
    struct SpringIslandCollider {
        std::array<float, 3> head{};
        std::array<float, 3> tail{};
        std::array<float, 3> old_head{};
        std::array<float, 3> old_tail{};
        std::array<float, 3> head_velocity{};
        std::array<float, 3> tail_velocity{};
        float radius = 0.0f;
        // Radius at tail (radius when the capsule is not tapered).
        float tail_radius = 0.0f;
        float seat = 0.0f;
        uint32_t index = 0;
        bake::SpringColliderType type = bake::SpringColliderType::kOutside;
        bool moving = false;
        bool active = false;
    };
    // A lateral link from particle a to the point share of the way from b
    // toward c (UINT32_MAX: b alone).
    struct SpringIslandLink {
        uint32_t a = 0;
        uint32_t b = 0;
        uint32_t c = UINT32_MAX;
        float share = 0.0f;
        float rest = 0.0f;
    };
    // Two segments that may touch, how close they may come and which stays
    // outside (cloth layers): 1 a, -1 b, 0 both pushed apart.
    struct SpringIslandPair {
        uint32_t a = 0;
        uint32_t b = 0;
        float distance = 0.0f;
        int32_t order = 0;
    };
    // The pairs [first, end) between two chains, and the largest distance of
    // theirs: chains whose bounds stay farther apart skip them all.
    struct SpringIslandGroup {
        uint32_t a_chain = 0;
        uint32_t b_chain = 0;
        uint32_t first = 0;
        uint32_t end = 0;
        float distance = 0.0f;
    };
    // A substep's contact: points shares s and t along segments (a0, a1) and
    // (b0, b1) of particles (kPinned: a pinned head, or a collider's side),
    // pushed apart along normal; surface: the collider's velocity. One-sided:
    // only a moves (b is a lower layer's segment). Resting: within the
    // contact band, nothing was pushed.
    struct SpringIslandContact {
        uint32_t a0 = 0;
        uint32_t a1 = 0;
        uint32_t b0 = 0;
        uint32_t b1 = 0;
        float s = 1.0f;
        float t = 1.0f;
        std::array<float, 3> normal{};
        std::array<float, 3> surface{};
        bool pair = false;
        bool one_sided = false;
        bool resting = false;
    };
    // A model's spring step plan for one solver form: what the fixed steps
    // read that depends only on the baked model, built once per model and
    // form (BakedModel::Derived) and shared by every state that draws it.
    struct SpringPlan {
        // SpringFingerprint of the model: a state keeps its tails going
        // across plans alike in it (the other form, a mesh LOD level).
        uint64_t fingerprint = 0;
        // Whether the cloth island runs in this form.
        bool island = false;
        // Whether a default-form joint turns a bone the island reads or
        // carries a collider: an island step between the default springs'
        // steps poses their bones first.
        bool island_follows = false;
        // Whether the island's lateral links close a ring of strands (a skirt
        // around both legs): only then its shields leave the gap between the
        // thighs (spring_physics.cc kIslandOwnSide); open pieces keep them.
        bool island_rings = false;
        // Magica Cloth 2 BoneCloth (cloth_damping kMagicaCloth): masses by
        // depth, and the triangle bending pairs of the cloth pieces' panels
        // (two triangles sharing an edge: their far corners, then the shared
        // edge, as TriangleBendingConstraint.cs orders them).
        bool island_magica = false;
        // Whether the island has Magica Cloth 2 team particles: it then steps
        // at Magica's 90 Hz, one pass a step (spring_physics.cc).
        bool island_teams = false;
        std::vector<std::array<uint32_t, 4>> island_bends;
        // Bones the fixed steps read (joints, colliders, centers): only these
        // are blended and restored per step.
        std::vector<uint32_t> read_bones;
        // Per collider, whether a simulated bone carries it.
        std::vector<uint8_t> moving;
        // Cloth island: its particles with their fixed fields set, in joint
        // order, and its chain count; per joint, whether the island has it;
        // per collider, whether an island joint carries it (its contacts are
        // then between particles); the segment pairs that may touch (the
        // baked cloth pairs, grouped by chains); links between particles; the
        // colliders the island's chains name, and per particle those it may
        // touch (particle refs). Empty without an island.
        std::vector<SpringIslandParticle> particles;
        uint32_t chains = 0;
        std::vector<uint8_t> member;
        std::vector<uint8_t> carried;
        std::vector<SpringIslandPair> pairs;
        std::vector<SpringIslandGroup> groups;
        std::vector<SpringIslandLink> links;
        std::vector<uint32_t> colliders;
        std::vector<uint32_t> collider_refs;
        // kFixRestAllowance / kFixRenderReach (spring_physics.cc
        // ColliderReach): how much farther than its hit radius a joint keeps
        // from an outside collider's surface, per particle ref (aligned with
        // collider_refs) and per joint and collider of its chain for the
        // default springs (chain_extra[chain_extra_first[j] + k], k counting
        // the chain's colliders). Empty without.
        std::vector<float> collider_extra;
        std::vector<uint32_t> chain_extra_first;
        std::vector<float> chain_extra;
        // Cloth island lanes: the particles by depth (the bones' turn), in
        // the order of their chain constraints (a particle, its parent and
        // the bones above) and of their collider contacts (a particle and its
        // parent), and the lateral links (their constraint and edges).
        SpringLaneBatches island_depths;
        SpringLaneBatches island_chains;
        SpringLaneBatches island_colliders;
        SpringLaneBatches island_links;
        // Anti-clip links: the joints of linked chains level by level
        // (link_order[link_level_offsets[l], [l + 1])), the same-level links
        // per level likewise, per joint whether its chain is linked, and the
        // joint at which the linked chains step. Empty without (usable)
        // links.
        std::vector<uint32_t> link_order;
        std::vector<uint32_t> link_level_offsets;
        std::vector<uint32_t> link_links;
        std::vector<uint32_t> link_link_offsets;
        std::vector<uint8_t> linked;
        size_t link_first = 0;
        // Head look (BakedSprings::look_bone): per bone of the look bone's
        // subtree from look_first on, the look share its pose keeps out of the
        // head's turn (the nearest joint's at or above it) and whether a joint
        // at or above it has one; per joint whether the head carries it: it
        // keeps its side of colliders and backstops (spring_physics.cc
        // kFixKeepSide). Empty without.
        std::vector<float> look_shares;
        std::vector<uint8_t> look_carried;
        std::vector<uint8_t> keep_side;
        uint32_t look_first = 0;
        uint32_t look_end = 0;
    };
    // A bone's head look turn (CompensateLook): its rotation, the
    // translation after it, and its share.
    struct SpringLookDelta {
        std::array<float, 9> rotation{};
        std::array<float, 3> translation{};
        float share = 0.0f;
    };
    // A state's cloth island across fixed steps: its particles' state field
    // by field (spring_physics.cc IslandValue, IslandWord, IslandFlag): value
    // f of particle s at values[f * stride + s] (stride: the particle count
    // rounded up to whole SIMD lanes), words alike, flag bits per particle;
    // whether each pair touched at the latest step; and per step scratch:
    // collider ends (by collider index) and across steps their ends at the
    // previous one (ends_seen: valid), the colliders near each particle, its
    // bounds and its chain's, the pairs near each other (pairs indices) and
    // their lane batches; a substep's contacts, each with the particle (or
    // candidate) whose one by one order it takes, and their reordering.
    struct SpringIsland {
        uint32_t count = 0;
        uint32_t stride = 0;
        // The substep length whose drag the particles' kept velocity holds.
        float substep = 0.0f;
        std::vector<float> values;
        std::vector<uint32_t> words;
        std::vector<uint32_t> flags;
        std::vector<uint8_t> active;
        std::vector<std::array<float, 6>> ends;
        std::vector<std::array<float, 6>> ends_old;
        std::vector<uint8_t> ends_seen;
        std::vector<SpringIslandCollider> near;
        std::vector<std::array<float, 6>> bounds;
        std::vector<std::array<float, 6>> chain_bounds;
        std::vector<uint32_t> candidates;
        SpringLaneBatches candidate_batches;
        std::vector<uint32_t> batch_scratch;
        std::vector<SpringIslandContact> contacts;
        std::vector<uint32_t> contact_keys;
        std::vector<uint64_t> contact_order;
        std::vector<SpringIslandContact> contact_scratch;
        // Magica Cloth 2 BoneCloth (SpringPlan::island_magica): per particle
        // its Magica inverse mass for the lateral links and the bending, and
        // the bending corrections summed (x, y, z, count).
        std::vector<float> cloth_mass;
        std::vector<std::array<float, 4>> bend_sums;
    };

    // The model's plan for a form, built on first use (PrepareSprings builds
    // both early); a model without a default form or without an island has
    // one plan for both.
    static std::shared_ptr<const SpringPlan> SpringPlanOf(
        const bake::BakedModel& model, bool island);
    static std::shared_ptr<const SpringPlan> BuildSpringPlan(
        const bake::BakedModel& model, bool island);

    void StepSprings(const PhysicsFrame& frame);
    // Head look: turns the bones of joints with a look share back from the
    // head's turn against its parent in bone_poses_ (spring_physics.cc).
    void CompensateLook(const SpringPlan& plan);

    void UpdateMorphWeights(std::span<const BoneAttribute> bone_attributes);

    std::shared_ptr<bake::BakedModel> baked_model_;
    std::vector<BonePose> bone_poses_;
    std::vector<uint16_t> render_bone_indices_;
    std::vector<uint8_t> bone_visited_;
    std::vector<uint16_t> locator_bone_indices_scratch_;
    RenderSchedule schedule_;
    size_t schedule_worker_count_ = 0;
    bool schedule_valid_ = false;
    bool valid_ = false;
    // Spring tails in the latest model space, one per baked joint: the state
    // after the latest fixed step and the one before it.
    std::vector<SpringTail> spring_tails_;
    // The plan of the latest step, and the baked model and form it was
    // looked up for.
    std::shared_ptr<const SpringPlan> spring_plan_;
    const bake::BakedModel* spring_plan_model_ = nullptr;
    bool spring_plan_island_ = true;
    // Spring LOD (SetSpringModes): the modes asked for; per chain whether it
    // holds (its piece asks to), resolved again when the modes or the plan
    // change; whether every joint's chain holds.
    std::vector<uint8_t> spring_chain_modes_;
    std::vector<uint8_t> spring_chain_held_;
    bool spring_holds_dirty_ = true;
    bool spring_all_held_ = false;
    // Crowd tier (SetSpringTier): island wanted, fixed step seconds (and the
    // step the tails' previous positions are one step behind at), springs
    // off; seconds left of a tier change's blend, and whether the next
    // extraction starts one.
    bool spring_island_on_ = true;
    float spring_step_ = 1.0f / 120.0f;
    float spring_stepped_ = 1.0f / 120.0f;
    bool spring_off_ = false;
    float spring_blend_left_ = 0.0f;
    bool spring_blend_start_ = false;
    // Every live joint was held at the latest extraction: while every chain
    // still holds, nothing steps (frozen).
    bool spring_frozen_ = false;
    // Seconds received but not yet integrated, below one fixed step.
    float spring_accumulator_ = 0.0f;
    // Body velocity in model units per second, smoothed across extractions.
    std::array<float, 3> spring_body_velocity_{};
    // How much that estimate changed since the latest fixed step: the next
    // one gives the tails their body_carry share of it; the island's since
    // its own latest step.
    std::array<float, 3> spring_body_velocity_change_{};
    std::array<float, 3> spring_island_velocity_change_{};
    // Animated poses, restored before each fixed step and the final pose.
    std::vector<BonePose> spring_animated_poses_;
    // The previous extraction's animated poses and visited flags, moved into
    // the current model space; fixed steps blend from them to the current
    // animated poses.
    std::vector<BonePose> spring_previous_poses_;
    std::vector<uint8_t> spring_previous_visited_;
    // Per chain, its center's state; per collider, its moving ends.
    std::vector<SpringCenter> spring_centers_;
    std::vector<SpringColliderEnds> spring_collider_ends_;
    // Per joint working state of the anti-clip links (SpringPlan link_*).
    std::vector<SpringLinkState> spring_link_states_;
    // The cloth island; empty without cloth groups.
    SpringIsland spring_island_;
    // Per bone scratch of CompensateLook.
    std::vector<SpringLookDelta> spring_look_deltas_;
    SpringStats* spring_stats_ = nullptr;
    SpringProfile* spring_profile_ = nullptr;
    std::vector<float> morph_weights_;
    bool morphs_active_ = false;
};
}  // namespace ysm::gfx::renderer
