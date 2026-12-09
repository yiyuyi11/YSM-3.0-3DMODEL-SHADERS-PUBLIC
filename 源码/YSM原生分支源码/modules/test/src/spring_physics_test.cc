#include <algorithm>
#include <array>
#include <cctype>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <memory>
#include <numeric>
#include <string>
#include <string_view>
#include <vector>

#include <cglm/affine.h>
#include <gtest/gtest.h>
#include <ylt/struct_pb.hpp>

#include "buffer.h"
#include "cpu.h"
#include "gfx/bake/baked_model.h"
#include "gfx/bake/baked_serializer.h"
#include "gfx/renderer/model_state.h"
#include "proto/asset/model/data/geo_model.proto.h"
#include "scope_guard.h"

namespace ysm::test {
namespace {
namespace model_proto = proto::asset::model::data;
using Vec3 = std::array<float, 3>;
constexpr simd::Tag<simd::Type::kNone> kGenericTag;
constexpr float kFrame = 1.0f / 60.0f;

// "root" at the origin; "hair" pivots 2 blocks up and points +X length blocks
// to its rest tail; "tip" hangs off the hair's end and must follow it.
model_proto::GeoModel MakeHair(float stiffness, float gravity_power,
                               float length = 1.0f) {
    model_proto::GeoModel model;
    model.bones.resize(3);
    model.bones[0].name = "root";
    model.bones[0].pivot = {0, 0, 0};
    model.bones[0].rotate = {0, 0, 0};
    model.bones[1].name = "hair";
    model.bones[1].parent = "root";
    model.bones[1].pivot = {0, 32, 0};
    model.bones[1].rotate = {0, 0, 0};
    model.bones[2].name = "tip";
    model.bones[2].parent = "hair";
    model.bones[2].pivot = {16 * length, 32, 0};
    model.bones[2].rotate = {0, 0, 0};
    auto& springs = model.springs.emplace();
    springs.chains.resize(1);
    springs.joints.push_back(model_proto::SpringJoint(
        1, {length, 2, 0}, 0.0f, stiffness, 0.4f, gravity_power, {0, -1, 0}, 0));
    return model;
}

std::shared_ptr<gfx::bake::BakedModel> Bake(const model_proto::GeoModel& model) {
    std::array<gfx::bake::Pixel, 4> pixels{};
    gfx::bake::Texture texture(pixels.data(), 2, 2);
    std::string protobuf;
    struct_pb::to_pb(model, protobuf);
    auto baked =
        gfx::bake::BakeModel(StrBuf(protobuf), texture, {.origin_ver = 29});
    EXPECT_TRUE(baked.ok()) << baked.status();
    return baked.ok() ? std::shared_ptr<gfx::bake::BakedModel>(std::move(*baked))
                      : nullptr;
}

std::vector<gfx::renderer::BoneAttribute> IdentityAttributes(size_t count) {
    std::vector<gfx::renderer::BoneAttribute> attributes(count);
    for (auto& attribute : attributes) {
        attribute.scale[0] = 1.0f;
        attribute.scale[1] = 1.0f;
        attribute.scale[2] = 1.0f;
    }
    return attributes;
}

Vec3 Transform(const mat4 m, const Vec3& p) {
    return {m[0][0] * p[0] + m[1][0] * p[1] + m[2][0] * p[2] + m[3][0],
            m[0][1] * p[0] + m[1][1] * p[1] + m[2][1] * p[2] + m[3][1],
            m[0][2] * p[0] + m[1][2] * p[1] + m[2][2] * p[2] + m[3][2]};
}

class SpringHarness {
   public:
    explicit SpringHarness(const model_proto::GeoModel& model)
        : baked_(Bake(model)), attributes_(IdentityAttributes(model.bones.size())) {}

    bool Step(const gfx::renderer::PhysicsFrame* frame) {
        return StepModel(baked_, frame);
    }

    // One extraction with another baked model (a mesh LOD level).
    bool StepModel(const std::shared_ptr<gfx::bake::BakedModel>& baked,
                   const gfx::renderer::PhysicsFrame* frame) {
        auto extracted = state_.Extract(kGenericTag, baked, attributes_,
                                        attributes_.size(), frame);
        EXPECT_TRUE(extracted.ok()) << extracted.status();
        return extracted.ok();
    }

    void SetSpringModes(std::vector<uint8_t> modes) {
        state_.SetSpringModes(modes);
    }

    void Run(int frames, const gfx::renderer::PhysicsFrame& frame) {
        for (int i = 0; i < frames; ++i) {
            ASSERT_TRUE(Step(&frame));
        }
    }

    // World position of a rest point carried by a bone (by original index).
    Vec3 Posed(size_t original_bone, const Vec3& rest) const {
        return Transform(state_.PoseView().bone_poses[BakedIndex(original_bone)].pose, rest);
    }

    // Animation input by original bone index, applied from the next step (the
    // state reads attributes in baked order, which imported models' bone
    // lists rarely follow).
    gfx::renderer::BoneAttribute& Attribute(size_t original_bone) {
        return attributes_[BakedIndex(original_bone)];
    }

    const std::shared_ptr<gfx::bake::BakedModel>& Baked() const { return baked_; }

    // FNV-1a over every bone's pose after the latest extraction, chained
    // onto hash: two replays hash alike only when every bit matches.
    uint64_t PoseHash(uint64_t hash) const {
        for (const auto& pose : state_.PoseView().bone_poses) {
            const auto* bytes = reinterpret_cast<const unsigned char*>(&pose);
            for (size_t i = 0; i < offsetof(gfx::renderer::BonePose, uniform_scale); ++i) {
                hash = (hash ^ bytes[i]) * 0x100000001B3ULL;
            }
        }
        return hash;
    }

    void SetSpringStats(gfx::renderer::SpringStats* stats) {
        state_.SetSpringStats(stats);
    }

    // Springs off (the far tier): the bones keep the animated pose, the head
    // look's turn back included (the springs' target).
    void SpringsOff() { state_.SetSpringTier(true, 0.0f); }

    // Crowd tier (ModelState::SetSpringTier).
    void SetSpringTier(bool island, float rate) { state_.SetSpringTier(island, rate); }

    gfx::renderer::ModelPoseView PoseView() const { return state_.PoseView(); }

   private:
    // The baked (depth-first) index of a bone by its original index.
    size_t BakedIndex(size_t original_bone) const {
        const auto& sorted = baked_->Bones().sorted_bone_indices;
        size_t baked_index = 0;
        while (sorted[baked_index] != original_bone) {
            ++baked_index;
        }
        return baked_index;
    }

    std::shared_ptr<gfx::bake::BakedModel> baked_;
    std::vector<gfx::renderer::BoneAttribute> attributes_;
    gfx::renderer::ModelState state_;
};

gfx::renderer::PhysicsFrame Frame(float seconds = kFrame) {
    gfx::renderer::PhysicsFrame frame;
    frame.delta_seconds = seconds;
    return frame;
}

void ExpectNear(const Vec3& actual, const Vec3& expected, float tolerance) {
    for (size_t axis = 0; axis < 3; ++axis) {
        EXPECT_NEAR(actual[axis], expected[axis], tolerance) << "axis " << axis;
    }
}

TEST(SpringPhysicsTest, GravitySwingsHairDownAndCarriesDescendants) {
    InitCpuInfo();
    SpringHarness harness(MakeHair(0.0f, 2.0f));
    ASSERT_NE(harness.Baked(), nullptr);
    ASSERT_EQ(harness.Baked()->Springs().joints.size(), 1U);

    // The first step seeds the tail at the animated pose.
    ASSERT_TRUE(harness.Step(nullptr));
    ExpectNear(harness.Posed(1, {1, 2, 0}), {1, 2, 0}, 1e-5f);

    harness.Run(600, Frame());
    // Hangs straight down from the pivot, keeping its one-block length.
    ExpectNear(harness.Posed(1, {1, 2, 0}), {0, 1, 0}, 0.02f);
    // The tip bone's pivot sat on the hair's rest tail and moves with it.
    ExpectNear(harness.Posed(2, {1, 2, 0}), harness.Posed(1, {1, 2, 0}), 1e-5f);
}

TEST(SpringPhysicsTest, WithoutPhysicsBonesKeepTheAnimatedPose) {
    InitCpuInfo();
    SpringHarness harness(MakeHair(0.0f, 2.0f));
    harness.Run(30, Frame());
    ASSERT_TRUE(harness.Step(nullptr));
    ExpectNear(harness.Posed(1, {1, 2, 0}), {1, 2, 0}, 1e-5f);
}

TEST(SpringPhysicsTest, BodyMotionLagsTheTailAndStiffnessRestoresIt) {
    InitCpuInfo();
    SpringHarness harness(MakeHair(4.0f, 0.0f));
    harness.Run(5, Frame());
    ExpectNear(harness.Posed(1, {1, 2, 0}), {1, 2, 0}, 1e-4f);

    // The body moves 0.3 blocks along +Z in the world: world-fixed points
    // shift by -0.3 Z in the new model space, so the tail trails toward -Z.
    auto moved = Frame();
    vec3 shift{0.0f, 0.0f, -0.3f};
    glm_translate_make(moved.motion, shift);
    harness.Run(1, moved);
    const auto lagged = harness.Posed(1, {1, 2, 0});
    EXPECT_LT(lagged[2], -0.05f);
    EXPECT_NEAR(std::hypot(lagged[0], lagged[1] - 2.0f, lagged[2]), 1.0f, 1e-3f);

    harness.Run(600, Frame());
    ExpectNear(harness.Posed(1, {1, 2, 0}), {1, 2, 0}, 0.01f);
}

TEST(SpringPhysicsTest, SteadyMovementOnlyTrailsSlightly) {
    InitCpuInfo();
    SpringHarness harness(MakeHair(1.0f, 0.0f));
    harness.Run(5, Frame());
    // Sprinting 5.6 blocks per second along -Z for five seconds.
    auto moving = Frame();
    vec3 shift{0.0f, 0.0f, 5.6f * kFrame};
    glm_translate_make(moving.motion, shift);
    float peak = 0.0f;
    for (int i = 0; i < 300; ++i) {
        harness.Run(1, moving);
        peak = std::max(peak, harness.Posed(1, {1, 2, 0})[2]);
    }
    // The start kicks the tail back (+Z, against the motion) ...
    EXPECT_GT(peak, 0.1f);
    // ... but at constant speed only air drag remains: well short of being
    // dragged straight back, which world-relative drag would do.
    const auto steady = harness.Posed(1, {1, 2, 0});
    EXPECT_GT(steady[2], 0.0f);
    EXPECT_LT(steady[2], 0.7f);
    EXPECT_GT(steady[0], 0.7f);
}

TEST(SpringPhysicsTest, HostDownTurnsGravity) {
    InitCpuInfo();
    SpringHarness harness(MakeHair(0.0f, 2.0f));
    // The host reports world down along +Z in model space (the body lies on
    // its back): the +X hair swings toward +Z instead of -Y.
    auto frame = Frame();
    frame.gravity = {0.0f, 0.0f, 1.0f};
    harness.Run(600, frame);
    ExpectNear(harness.Posed(1, {1, 2, 0}), {0, 2, 1}, 0.05f);
}

TEST(SpringPhysicsTest, UnevenExtractionFollowsTheSameMotion) {
    InitCpuInfo();
    // A shader pack's shadow pass extracts a second time a few milliseconds
    // after each frame's main pass. The tail must follow the same path as with
    // one extraction per frame instead of jumping back and forth.
    SpringHarness even(MakeHair(1.0f, 2.0f));
    SpringHarness uneven(MakeHair(1.0f, 2.0f));
    constexpr float kShadowGap = 0.002f;
    float worst = 0.0f;
    for (int i = 0; i < 240; ++i) {
        // The body walks along -Z for two seconds, then stands.
        auto walk = Frame();
        vec3 shift{0.0f, 0.0f, i < 120 ? 4.3f * kFrame : 0.0f};
        glm_translate_make(walk.motion, shift);
        ASSERT_TRUE(even.Step(&walk));

        auto main_pass = walk;
        main_pass.delta_seconds = kFrame - kShadowGap;
        ASSERT_TRUE(uneven.Step(&main_pass));
        const auto shadow_pass = Frame(kShadowGap);
        ASSERT_TRUE(uneven.Step(&shadow_pass));

        const auto a = even.Posed(1, {1, 2, 0});
        const auto b = uneven.Posed(1, {1, 2, 0});
        worst = std::max(worst, std::hypot(a[0] - b[0], a[1] - b[1], a[2] - b[2]));
    }
    EXPECT_LT(worst, 0.02f);
}

TEST(SpringPhysicsTest, CollidersPushTheTailOut) {
    InitCpuInfo();
    auto model = MakeHair(0.0f, 2.0f);
    auto& springs = *model.springs;
    // A sphere of radius 0.3 on the root, centered where the hair would hang.
    springs.colliders.push_back(
        model_proto::SpringCollider(0, {0, 1, 0}, {0, 1, 0}, 0.3f));
    springs.chains[0].colliders = {0};
    springs.joints[0].hit_radius = 0.05f;
    SpringHarness harness(model);
    harness.Run(600, Frame());
    const auto tail = harness.Posed(1, {1, 2, 0});
    const auto distance = std::hypot(tail[0], tail[1] - 1.0f, tail[2]);
    EXPECT_GE(distance, 0.349f);
    EXPECT_NEAR(std::hypot(tail[0], tail[1] - 2.0f, tail[2]), 1.0f, 1e-3f);
    EXPECT_LT(tail[1], 1.5f);
}

TEST(SpringPhysicsTest, BackstopReturnsATrappedTailToTheAnimatedSide) {
    InitCpuInfo();
    auto model = MakeHair(1.0f, 0.0f);
    auto& springs = *model.springs;
    // A bar along Z lying on the tail's swing circle just below the rest tail
    // (1, 2, 0); it reaches 0.15 with the tail's hit radius.
    springs.colliders.push_back(model_proto::SpringCollider(
        0, {0.95f, 1.7f, -1}, {0.95f, 1.7f, 1}, 0.1f));
    springs.chains[0].colliders = {0};
    springs.joints[0].hit_radius = 0.05f;
    SpringHarness harness(model);
    // The tail is seeded with the hair animated pointing down, then the
    // animation snaps back to +X: the tail swings up into the bar from below,
    // the far side from the animated tail, and can't pass along the circle.
    harness.Attribute(1).rotation[2] = -GLM_PI_2f;
    harness.Run(1, Frame());
    ExpectNear(harness.Posed(1, {1, 2, 0}), {0, 1, 0}, 1e-4f);
    harness.Attribute(1).rotation[2] = 0.0f;

    int recovered = -1;
    for (int i = 0; i < 240; ++i) {
        harness.Run(1, Frame());
        const auto tail = harness.Posed(1, {1, 2, 0});
        const auto dx = tail[0] - 0.95f;
        const auto dy = tail[1] - 1.7f;
        // The animated tail sits (0.05, 0.3) off the bar's axis.
        const bool animated_side = dx * 0.05f + dy * 0.3f > 0.0f;
        const bool outside = std::hypot(dx, dy) >= 0.149f;
        if (recovered < 0) {
            if (animated_side && outside) {
                recovered = i;
            }
            continue;
        }
        EXPECT_TRUE(animated_side && outside) << "frame " << i;
    }
    EXPECT_GE(recovered, 0);
    EXPECT_LE(recovered, 60);
    ExpectNear(harness.Posed(1, {1, 2, 0}), {1, 2, 0}, 0.02f);
}

TEST(SpringPhysicsTest, TheBoneCannotPassThroughACollider) {
    InitCpuInfo();
    // A two-block hair whose middle crosses a bar along Z 0.1 below it, which
    // reaches 0.25 with the hit radius; the tail is a block clear of the bar.
    auto model = MakeHair(1.0f, 0.0f, 2.0f);
    auto& springs = *model.springs;
    springs.colliders.push_back(model_proto::SpringCollider(
        0, {1, 1.9f, -1}, {1, 1.9f, 1}, 0.2f));
    springs.chains[0].colliders = {0};
    springs.joints[0].hit_radius = 0.05f;
    SpringHarness harness(model);
    harness.Run(300, Frame());

    const auto head = harness.Posed(1, {0, 2, 0});
    const auto tail = harness.Posed(1, {2, 2, 0});
    float closest = 1e9f;
    for (int i = 0; i <= 400; ++i) {
        const auto share = static_cast<float>(i) / 400.0f;
        closest = std::min(closest,
                           std::hypot(head[0] + (tail[0] - head[0]) * share - 1.0f,
                                      head[1] + (tail[1] - head[1]) * share - 1.9f));
    }
    EXPECT_GE(closest, 0.248f);
    // Turned up to the side of the bar the animated bone lies on, at its
    // length.
    EXPECT_GT(tail[1], 2.0f);
    EXPECT_NEAR(std::hypot(tail[0] - head[0], tail[1] - head[1], tail[2] - head[2]),
                2.0f, 1e-3f);
}

TEST(SpringPhysicsTest, SpringsSurviveTheBakedCacheAndRejectBadBones) {
    InitCpuInfo();
    auto model = MakeHair(1.0f, 0.5f);
    model.springs->colliders.push_back(
        model_proto::SpringCollider(0, {0, 1, 0}, {0, 1.5f, 0}, 0.2f));
    model.springs->chains[0].colliders = {0};
    auto baked = Bake(model);
    ASSERT_NE(baked, nullptr);
    const auto bytes = gfx::bake::SerializeBakedModel(*baked);
    auto restored = gfx::bake::ReadBakedModel(bytes);
    ASSERT_TRUE(restored.ok()) << restored.status();
    const auto& springs = (*restored)->Springs();
    ASSERT_EQ(springs.joints.size(), 1U);
    EXPECT_FLOAT_EQ(springs.joints[0].stiffness, 1.0f);
    ASSERT_EQ(springs.colliders.size(), 1U);
    EXPECT_FLOAT_EQ(springs.colliders[0].tail[1], 1.5f);
    EXPECT_EQ(springs.chain_colliders, (std::vector<uint32_t>{0}));
    EXPECT_EQ(springs.chain_centers, (std::vector<uint32_t>{0}));

    // Limits, collider types and centers survive too.
    auto extended = model;
    extended.springs->joints[0].limit = 1;
    extended.springs->joints[0].limit_rotation = {0, 0, -2, 2};
    extended.springs->joints[0].limit_angle = 0.5f;
    extended.springs->colliders[0].type = 1;
    extended.springs->chains[0].center = 1;
    auto extended_baked = Bake(extended);
    ASSERT_NE(extended_baked, nullptr);
    auto extended_restored =
        gfx::bake::ReadBakedModel(gfx::bake::SerializeBakedModel(*extended_baked));
    ASSERT_TRUE(extended_restored.ok()) << extended_restored.status();
    const auto& extended_springs = (*extended_restored)->Springs();
    EXPECT_EQ(extended_springs.joints[0].limit, gfx::bake::SpringLimit::kCone);
    EXPECT_NEAR(extended_springs.joints[0].limit_rotation[2], -std::sqrt(0.5f), 1e-6f);
    EXPECT_FLOAT_EQ(extended_springs.joints[0].limit_angle, 0.5f);
    EXPECT_EQ(extended_springs.colliders[0].type,
              gfx::bake::SpringColliderType::kInside);
    ASSERT_EQ(extended_springs.chain_centers.size(), 1U);
    EXPECT_NE(extended_springs.chain_centers[0], 0U);

    model.springs->joints[0].bone = 7;
    std::array<gfx::bake::Pixel, 4> pixels{};
    std::string protobuf;
    struct_pb::to_pb(model, protobuf);
    EXPECT_FALSE(gfx::bake::BakeModel(StrBuf(protobuf),
                                      gfx::bake::Texture(pixels.data(), 2, 2),
                                      {.origin_ver = 29})
                     .ok());
}

// The angle between the hair's rest direction (+X) and its posed direction.
float SwingDegrees(const SpringHarness& harness) {
    const auto head = harness.Posed(1, {0, 2, 0});
    const auto tail = harness.Posed(1, {1, 2, 0});
    const auto length = std::hypot(tail[0] - head[0], tail[1] - head[1], tail[2] - head[2]);
    return std::acos(std::clamp((tail[0] - head[0]) / length, -1.0f, 1.0f)) *
           180.0f / GLM_PIf;
}

TEST(SpringPhysicsTest, ACenterCarriesItsChain) {
    InitCpuInfo();
    // The body's travel lags a world-space tail (BodyMotionLagsTheTail...);
    // with the root as the chain's center the tail moves with it instead.
    auto model = MakeHair(4.0f, 0.0f);
    model.springs->chains[0].center = 1;
    SpringHarness harness(model);
    harness.Run(5, Frame());
    auto moved = Frame();
    vec3 shift{0.0f, 0.0f, -0.3f};
    glm_translate_make(moved.motion, shift);
    for (int i = 0; i < 30; ++i) {
        harness.Run(1, moved);
        ExpectNear(harness.Posed(1, {1, 2, 0}), {1, 2, 0}, 1e-4f);
    }

    // The center bone turning 90° about Y at once: in world space the tail
    // would trail behind; in the center's space it turns along rigidly.
    harness.Attribute(0).rotation[1] = GLM_PI_2f;
    harness.Run(1, Frame());
    const auto turned = harness.Posed(0, {1, 2, 0});
    ExpectNear(harness.Posed(1, {1, 2, 0}), turned, 1e-3f);

    SpringHarness world(MakeHair(4.0f, 0.0f));
    world.Run(5, Frame());
    world.Attribute(0).rotation[1] = GLM_PI_2f;
    world.Run(1, Frame());
    const auto lagging = world.Posed(1, {1, 2, 0});
    const auto target = world.Posed(0, {1, 2, 0});
    EXPECT_GT(std::hypot(lagging[0] - target[0], lagging[2] - target[2]), 0.3f);
}

TEST(SpringPhysicsTest, AnInsideColliderKeepsTheTailIn) {
    InitCpuInfo();
    // Gravity would hang the tail at (0, 1, 0); a sphere of radius 0.5 around
    // the rest tail (1, 2, 0) keeps it within 0.45 of that point.
    auto model = MakeHair(0.0f, 2.0f);
    auto& springs = *model.springs;
    springs.colliders.push_back(
        model_proto::SpringCollider(0, {1, 2, 0}, {1, 2, 0}, 0.5f, 1));
    springs.chains[0].colliders = {0};
    springs.joints[0].hit_radius = 0.05f;
    SpringHarness harness(model);
    harness.Run(600, Frame());
    const auto tail = harness.Posed(1, {1, 2, 0});
    EXPECT_LE(std::hypot(tail[0] - 1.0f, tail[1] - 2.0f, tail[2]), 0.451f);
    EXPECT_NEAR(std::hypot(tail[0], tail[1] - 2.0f, tail[2]), 1.0f, 1e-3f);
    // Pressed against the boundary by gravity, not left at rest.
    EXPECT_LT(tail[1], 1.8f);
}

TEST(SpringPhysicsTest, APlaneKeepsTheTailOnItsSide) {
    InitCpuInfo();
    // A floor 0.4 below the pivot, normal up: the hanging tail rests on it.
    auto model = MakeHair(0.0f, 2.0f);
    auto& springs = *model.springs;
    springs.colliders.push_back(
        model_proto::SpringCollider(0, {0, 1.6f, 0}, {0, 2.6f, 0}, 0.0f, 2));
    springs.chains[0].colliders = {0};
    springs.joints[0].hit_radius = 0.05f;
    SpringHarness harness(model);
    harness.Run(600, Frame());
    const auto tail = harness.Posed(1, {1, 2, 0});
    EXPECT_GE(tail[1], 1.649f);
    EXPECT_LT(tail[1], 1.7f);
    EXPECT_NEAR(std::hypot(tail[0], tail[1] - 2.0f, tail[2]), 1.0f, 1e-3f);
}

// The seated floor (PhysicsFrame::floor: a rider's springs) keeps a hanging
// tail its hit radius, at most 2 cm, above the seat in the default springs,
// the cloth island and a Magica Cloth 2 team alike, lowered to the body
// proxy's lowest axis point where that hangs below the seat; under a head
// more than 2 cm below it the tail hangs bit for bit as without a floor.
TEST(SpringPhysicsTest, ASeatedFloorHoldsTheTailAboveIt) {
    InitCpuInfo();
    for (const int form : {0, 1, 2}) {
        SCOPED_TRACE(form == 0 ? "default springs" : form == 1 ? "cloth island" : "Magica Cloth 2 team");
        const auto make = [&](bool legs) {
            auto model = MakeHair(0.0f, 2.0f);
            auto& springs = *model.springs;
            auto& joint = springs.joints[0];
            joint.hit_radius = 0.05f;
            joint.cloth_group = form == 1 ? 2 : 0;
            if (form == 2) {
                springs.teams.emplace_back();
                joint.team = 1;
                joint.gravity_power = 9.8f;
            }
            if (legs) {
                // A leg beside the hair whose axis reaches down to 1.3.
                springs.body.push_back(model_proto::BodyCapsule(0, {0, 1.8f, 0.5f}, {0, 1.3f, 0.5f}, 0.1f, 0.1f));
            }
            return model;
        };
        const auto seated = [](float height) {
            auto frame = Frame();
            frame.floor = true;
            frame.floor_height = height;
            return frame;
        };
        SpringHarness free(make(false));
        SpringHarness seat(make(false));
        SpringHarness legs(make(true));
        SpringHarness high(make(false));
        free.Run(600, Frame());
        seat.Run(600, seated(1.6f));
        legs.Run(600, seated(1.6f));
        high.Run(600, seated(2.03f));
        const auto free_tail = free.Posed(1, {1, 2, 0});
        const auto seat_tail = seat.Posed(1, {1, 2, 0});
        const auto legs_tail = legs.Posed(1, {1, 2, 0});
        EXPECT_LT(free_tail[1], 1.1f);
        EXPECT_GE(seat_tail[1], 1.615f);
        EXPECT_LT(seat_tail[1], 1.65f);
        EXPECT_NEAR(std::hypot(seat_tail[0], seat_tail[1] - 2.0f, seat_tail[2]), 1.0f, 1e-3f);
        EXPECT_GE(legs_tail[1], 1.315f);
        EXPECT_LT(legs_tail[1], 1.35f);
        const auto high_tail = high.Posed(1, {1, 2, 0});
        EXPECT_EQ(std::memcmp(high_tail.data(), free_tail.data(), sizeof(Vec3)), 0);
    }
}

// A block (PhysicsFrame::boxes) keeps a tail out of it through a face its
// head or its own last place is outside of, its hit radius (at most 2 cm)
// beyond it, in the default springs, the cloth island and a Magica Cloth 2
// team alike: a wall beside the hanging hair, a block it swings onto. A block
// around the head leaves the tail hanging bit for bit as without it.
TEST(SpringPhysicsTest, ABlockKeepsTheTailOutOnItsSide) {
    InitCpuInfo();
    for (const int form : {0, 1, 2}) {
        SCOPED_TRACE(form == 0 ? "default springs" : form == 1 ? "cloth island" : "Magica Cloth 2 team");
        auto model = MakeHair(0.0f, 2.0f);
        auto& joint = model.springs->joints[0];
        joint.hit_radius = 0.05f;
        joint.cloth_group = form == 1 ? 2 : 0;
        if (form == 2) {
            model.springs->teams.emplace_back();
            joint.team = 1;
            joint.gravity_power = 9.8f;
        }
        struct Block {
            Vec3 low;
            Vec3 high;
        };
        const auto with = [](const Block& block) {
            auto frame = Frame();
            frame.box_count = 1;
            for (int axis = 0; axis < 3; ++axis) {
                frame.boxes[0].center[axis] = 0.5f * (block.low[axis] + block.high[axis]);
                frame.boxes[0].axes[axis][axis] = 0.5f * (block.high[axis] - block.low[axis]);
            }
            return frame;
        };
        // How far the point lies outside the block (negative: inside).
        const auto outside = [](const Block& block, const Vec3& point) {
            auto apart = -INFINITY;
            for (int axis = 0; axis < 3; ++axis) {
                apart = std::max({apart, block.low[axis] - point[axis], point[axis] - block.high[axis]});
            }
            return apart;
        };
        const Block wall{{0.3f, 0.0f, -2.0f}, {1.3f, 3.0f, 2.0f}};
        const Block step{{-0.5f, 0.5f, -0.5f}, {0.5f, 1.6f, 0.5f}};
        const Block around{{-1.5f, 0.5f, -1.5f}, {1.5f, 2.5f, 1.5f}};
        SpringHarness free(model);
        free.Run(600, Frame());
        const auto free_tail = free.Posed(1, {1, 2, 0});
        for (const auto& block : {wall, step}) {
            SpringHarness harness(model);
            harness.Run(600, with(block));
            const auto tail = harness.Posed(1, {1, 2, 0});
            EXPECT_GE(outside(block, tail), 0.015f) << tail[0] << " " << tail[1] << " " << tail[2];
            EXPECT_NEAR(std::hypot(tail[0], tail[1] - 2.0f, tail[2]), 1.0f, 1e-3f);
        }
        SpringHarness inside(model);
        inside.Run(600, with(around));
        const auto inside_tail = inside.Posed(1, {1, 2, 0});
        EXPECT_EQ(std::memcmp(inside_tail.data(), free_tail.data(), sizeof(Vec3)), 0);
    }
}

TEST(SpringPhysicsTest, AConeLimitBoundsTheSwing) {
    InitCpuInfo();
    // Limit space +Y along the bone (+X): 90° about -Z. Gravity alone would
    // hang the hair 90° down; the 30° cone stops it at its rim.
    auto model = MakeHair(0.0f, 2.0f);
    auto& joint = model.springs->joints[0];
    joint.limit = 1;
    joint.limit_rotation = {0, 0, -std::sqrt(0.5f), std::sqrt(0.5f)};
    joint.limit_angle = GLM_PIf / 6.0f;
    SpringHarness harness(model);
    harness.Run(600, Frame());
    EXPECT_NEAR(SwingDegrees(harness), 30.0f, 0.5f);
    EXPECT_LT(harness.Posed(1, {1, 2, 0})[1], 2.0f);
}

TEST(SpringPhysicsTest, AHingeLimitKeepsTheSwingInItsPlane) {
    InitCpuInfo();
    // Limit space +Y along the bone (+X) and +X (the hinge axis) along world
    // +Z: the hair may only turn in the XY plane, up to 60°. Gravity pulls it
    // down and toward -Z.
    auto model = MakeHair(0.0f, 2.0f);
    auto& joint = model.springs->joints[0];
    joint.gravity_dir = {0, -std::sqrt(0.5f), -std::sqrt(0.5f)};
    joint.limit = 2;
    joint.limit_rotation = {-0.5f, -0.5f, -0.5f, 0.5f};
    joint.limit_angle = GLM_PIf / 3.0f;
    SpringHarness harness(model);
    harness.Run(600, Frame());
    const auto tail = harness.Posed(1, {1, 2, 0});
    EXPECT_NEAR(tail[2], 0.0f, 1e-3f);
    EXPECT_NEAR(SwingDegrees(harness), 60.0f, 0.5f);
    EXPECT_LT(tail[1], 2.0f);
}

TEST(SpringPhysicsTest, ASphericalLimitBoundsPitchAndYaw) {
    InitCpuInfo();
    // Limit space as for the cone: +Y along the bone, +X down (yaw turns the
    // hair down), +Z along world +Z (pitch turns it sideways). Gravity down
    // and toward +Z: yaw stops at 20°, pitch at 10°.
    auto model = MakeHair(0.0f, 2.0f);
    auto& joint = model.springs->joints[0];
    joint.gravity_dir = {0, -std::sqrt(0.5f), std::sqrt(0.5f)};
    joint.limit = 3;
    joint.limit_rotation = {0, 0, -std::sqrt(0.5f), std::sqrt(0.5f)};
    joint.limit_angle = GLM_PIf / 18.0f;
    joint.limit_yaw = GLM_PIf / 9.0f;
    SpringHarness harness(model);
    harness.Run(600, Frame());
    const auto tail = harness.Posed(1, {1, 2, 0});
    // tail = (cos yaw cos pitch, -sin yaw, cos yaw sin pitch) from the pivot.
    EXPECT_NEAR(std::asin(2.0f - tail[1]) * 180.0f / GLM_PIf, 20.0f, 0.5f);
    EXPECT_NEAR(std::atan2(tail[2], tail[0]) * 180.0f / GLM_PIf, 10.0f, 0.5f);
}

// "root"; "b" (bone 1) pivots at (0, 2, 0) along +X like the hair; "a" (bone
// 2) pivots at (0, 2, 0.3) along +X. Both hang under gravity, in one chain
// each; a sphere on b's end (radius 0.3) moves with b's simulation.
model_proto::GeoModel MakeTwoStrands() {
    model_proto::GeoModel model;
    model.bones.resize(3);
    model.bones[0].name = "root";
    model.bones[0].pivot = {0, 0, 0};
    model.bones[0].rotate = {0, 0, 0};
    model.bones[1].name = "b";
    model.bones[1].parent = "root";
    model.bones[1].pivot = {0, 32, 0};
    model.bones[1].rotate = {0, 0, 0};
    model.bones[2].name = "a";
    model.bones[2].parent = "root";
    model.bones[2].pivot = {0, 32, 4.8f};
    model.bones[2].rotate = {0, 0, 0};
    auto& springs = model.springs.emplace();
    springs.colliders.push_back(
        model_proto::SpringCollider(1, {1, 2, 0}, {1, 2, 0}, 0.3f));
    // b collides with its own sphere (which its swing carries: ignored), a
    // with b's.
    springs.chains.push_back(model_proto::SpringChain({0}));
    springs.chains.push_back(model_proto::SpringChain({0}));
    springs.joints.push_back(model_proto::SpringJoint(
        1, {1, 2, 0}, 0.05f, 0.0f, 0.4f, 2.0f, {0, -1, 0}, 0));
    springs.joints.push_back(model_proto::SpringJoint(
        2, {1, 2, 0.3f}, 0.05f, 0.0f, 0.4f, 2.0f, {0, -1, 0}, 1));
    return model;
}

// Colliders on simulated bones stay where the animation poses their bones
// (Magica Cloth 2 reads them after the animator; spring_physics.cc
// kFixAnimatedColliders, a default): one-way, so chains colliding with each
// other's colliders cannot push each other round in cycles.
TEST(SpringPhysicsTest, CollidersOnSimulatedBonesStayAtTheirAnimatedPose) {
    InitCpuInfo();
    SpringHarness harness(MakeTwoStrands());
    harness.Run(600, Frame());
    // b ignores the sphere it carries and hangs straight down.
    const auto b = harness.Posed(1, {1, 2, 0});
    ExpectNear(b, {0, 1, 0}, 0.02f);
    // a meets b's sphere where b's animation holds it, at (1, 2, 0), out of
    // reach once a hangs down: it hangs at (0, 1, 0.3), 0.3 from b's end,
    // where the sphere as b swung would have pushed it to 0.35.
    const auto a = harness.Posed(2, {1, 2, 0.3f});
    ExpectNear(a, {0, 1, 0.3f}, 0.02f);
    EXPECT_NEAR(std::hypot(a[0], a[1] - 2.0f, a[2] - 0.3f), 1.0f, 1e-3f);
}

TEST(SpringPhysicsTest, LookingUpLeavesHairBelowTheHeadHangingFromTheNeck) {
    InitCpuInfo();
    // A neck, a head pivoting on it, and a strand hanging below the head's
    // pivot behind it with look share 1 (HairLook): looking up 60 degrees, its
    // springs' target (the animated pose with the springs off) hangs straight
    // down from where the head carries its pivot; looking down it turns with
    // the head as animated.
    model_proto::GeoModel model;
    model.bones.resize(4);
    const std::array<std::pair<const char*, std::array<float, 3>>, 4> layout{
        {{"root", {0, 0, 0}}, {"neck", {0, 24, 0}}, {"head", {0, 28, 0}}, {"hair", {0, 26, 2}}}};
    for (size_t bone = 0; bone < layout.size(); ++bone) {
        model.bones[bone].name = layout[bone].first;
        model.bones[bone].pivot = {layout[bone].second[0], layout[bone].second[1], layout[bone].second[2]};
        model.bones[bone].rotate = {0, 0, 0};
        if (bone != 0) {
            model.bones[bone].parent = layout[bone - 1].first;
        }
    }
    auto& springs = model.springs.emplace();
    springs.chains.resize(1);
    springs.joints.push_back(model_proto::SpringJoint(3, {0, 18.0f / 16, 2.0f / 16}, 0.0f, 1.0f, 0.4f, 1.0f,
                                                      {0, -1, 0}, 0));
    springs.joints[0].look_share = 1.0f;
    springs.look_bone = 3;
    springs.look_neck = 2;
    for (const auto look : {60.0f, -60.0f}) {
        SpringHarness harness(model);
        harness.SpringsOff();
        harness.Attribute(2).rotation[0] = look * 3.14159265f / 180.0f;
        harness.Run(1, Frame());
        const auto pivot = harness.Posed(3, {0, 26.0f / 16, 2.0f / 16});
        const auto tail = harness.Posed(3, {0, 18.0f / 16, 2.0f / 16});
        const auto head_carried = harness.Posed(2, {0, 18.0f / 16, 2.0f / 16});
        ExpectNear(pivot, harness.Posed(2, {0, 26.0f / 16, 2.0f / 16}), 1e-5f);
        if (look > 0.0f) {
            ExpectNear(tail, {pivot[0], pivot[1] - 0.5f, pivot[2]}, 1e-4f);
            EXPECT_GT(std::abs(head_carried[2] - tail[2]), 0.3f);
        } else {
            ExpectNear(tail, head_carried, 1e-5f);
        }
    }
}

TEST(SpringPhysicsTest, PivotsFollowTheirAnimatedParentAndOnlyTurn) {
    InitCpuInfo();
    // MMD's physics + bone position bodies: the bone stays where its parent
    // carries it while the simulation only turns it. A spring joint's pivot
    // follows the animated parent exactly, the direction lags.
    SpringHarness harness(MakeHair(4.0f, 0.0f));
    harness.Run(5, Frame());
    harness.Attribute(0).position[2] = 8.0f;
    harness.Run(1, Frame());
    const auto parent_carried = harness.Posed(0, {0, 2, 0});
    EXPECT_GT(std::abs(parent_carried[2]), 0.1f);
    ExpectNear(harness.Posed(1, {0, 2, 0}), parent_carried, 1e-5f);
    const auto tail = harness.Posed(1, {1, 2, 0});
    EXPECT_GT(std::abs(tail[2] - parent_carried[2]), 0.05f);
    EXPECT_NEAR(std::hypot(tail[0] - parent_carried[0], tail[1] - parent_carried[1],
                           tail[2] - parent_carried[2]),
                1.0f, 1e-3f);
}

// The GeoModel protobuf a replay reads (YSM_SPRING_REPLAY_MODEL), or false.
bool ReadReplayModel(const char* path, model_proto::GeoModel& model) {
    FILE* file = std::fopen(path, "rb");
    if (file == nullptr) {
        return false;
    }
    std::string protobuf;
    char buffer[1 << 16];
    size_t read;
    while ((read = std::fread(buffer, 1, sizeof(buffer), file)) > 0) {
        protobuf.append(buffer, read);
    }
    std::fclose(file);
    struct_pb::from_pb(model, protobuf);
    return true;
}

// Offline replay of an imported model (YSM_SPRING_REPLAY_MODEL: a GeoModel
// protobuf written by tools/ysmgen GenGeoDump): ten seconds at 60 fps of the
// body running in a circle, turning and stopping; reports the time per
// extraction and a hash of every pose (two natives replay a model alike only
// when the hashes match).
TEST(SpringPhysicsTest, ReplayImportedModel) {
    const auto* path = std::getenv("YSM_SPRING_REPLAY_MODEL");
    if (path == nullptr) {
        GTEST_SKIP() << "YSM_SPRING_REPLAY_MODEL not set";
    }
    InitCpuInfo();
    model_proto::GeoModel model;
    ASSERT_TRUE(ReadReplayModel(path, model)) << path;
    SpringHarness harness(model);
    ASSERT_NE(harness.Baked(), nullptr);
    const auto& springs = harness.Baked()->Springs();
    double seconds = 0.0;
    auto hash = 0xCBF29CE484222325ULL;
    for (int i = 0; i < 600; ++i) {
        auto frame = Frame();
        const auto running = (i / 120) % 2 == 0;
        mat4 turn;
        glm_rotate_make(turn, running ? 0.05f : 0.0f, vec3{0.0f, 1.0f, 0.0f});
        vec3 shift{0.0f, 0.0f, running ? 5.6f * kFrame : 0.0f};
        glm_translate(turn, shift);
        glm_mat4_copy(turn, frame.motion);
        const auto start = std::chrono::steady_clock::now();
        ASSERT_TRUE(harness.Step(&frame));
        seconds += std::chrono::duration<double>(std::chrono::steady_clock::now() - start).count();
        hash = harness.PoseHash(hash);
    }
    std::printf("replay %s: %zu joints, %zu colliders, %zu chain colliders: %.3f ms per extraction, pose hash %016llx\n",
                path, springs.joints.size(), springs.colliders.size(),
                springs.chain_colliders.size(), seconds * 1000.0 / 600.0,
                static_cast<unsigned long long>(hash));
}

#if defined(YSM_X64)
// The cloth island's lanes (spring_lanes.inc) step the replay's model
// (YSM_SPRING_REPLAY_MODEL) alike on every instruction set this CPU runs: the
// base lanes, SSE4.1 and AVX2 hash every pose of the replay alike.
TEST(SpringPhysicsTest, ReplayLanesStepAlike) {
    const auto* path = std::getenv("YSM_SPRING_REPLAY_MODEL");
    if (path == nullptr) {
        GTEST_SKIP() << "YSM_SPRING_REPLAY_MODEL not set";
    }
    InitCpuInfo();
    const auto supported = simd::kSupported;
    const auto restore = ScopeGuard([&] { simd::Mock(supported); });
    model_proto::GeoModel model;
    ASSERT_TRUE(ReadReplayModel(path, model)) << path;
    std::vector<uint64_t> hashes;
    for (const auto type : {simd::Type::kNone, simd::Type::SSE41, simd::Type::AVX2}) {
        if (static_cast<int>(type) > static_cast<int>(supported)) {
            continue;
        }
        simd::Mock(type);
        SpringHarness harness(model);
        ASSERT_NE(harness.Baked(), nullptr);
        auto hash = 0xCBF29CE484222325ULL;
        for (int i = 0; i < 300; ++i) {
            auto frame = Frame();
            const auto running = (i / 120) % 2 == 0;
            glm_rotate_make(frame.motion, running ? 0.05f : 0.0f, vec3{0.0f, 1.0f, 0.0f});
            vec3 shift{0.0f, 0.0f, running ? 5.6f * kFrame : 0.0f};
            glm_translate(frame.motion, shift);
            ASSERT_TRUE(harness.Step(&frame));
            hash = harness.PoseHash(hash);
        }
        std::printf("lanes %.*s: pose hash %016llx\n",
                    static_cast<int>(magic_enum::enum_name(type).size()),
                    magic_enum::enum_name(type).data(), static_cast<unsigned long long>(hash));
        hashes.push_back(hash);
    }
    for (const auto hash : hashes) {
        EXPECT_EQ(hash, hashes.front());
    }
}
#endif

bool SameBits(const Vec3& a, const Vec3& b) {
    return std::memcmp(a.data(), b.data(), sizeof(Vec3)) == 0;
}

TEST(SpringPhysicsTest, ALevelSwapKeepsTheSprings) {
    InitCpuInfo();
    // Mesh LOD: every extraction may hand another baked model with the same
    // bones and spring table. The springs must go on exactly as without the
    // swaps; a model with another spring table still restarts them.
    const auto hair = MakeHair(1.0f, 2.0f);
    SpringHarness steady(hair);
    SpringHarness swapped(hair);
    const auto level = Bake(hair);
    ASSERT_NE(level, nullptr);
    ASSERT_NE(level.get(), swapped.Baked().get());
    for (int i = 0; i < 90; ++i) {
        auto walk = Frame(i % 3 == 0 ? 3.0f * kFrame : kFrame);
        vec3 shift{0.0f, 0.0f, i < 45 ? 4.3f * kFrame : 0.0f};
        glm_translate_make(walk.motion, shift);
        ASSERT_TRUE(steady.Step(&walk));
        ASSERT_TRUE(i % 2 == 0 ? swapped.StepModel(level, &walk)
                               : swapped.Step(&walk));
        ASSERT_TRUE(SameBits(steady.Posed(1, {1, 2, 0}), swapped.Posed(1, {1, 2, 0})))
            << "frame " << i;
        ASSERT_TRUE(SameBits(steady.Posed(2, {1, 2, 0}), swapped.Posed(2, {1, 2, 0})))
            << "frame " << i;
    }
    // Mid-swing, a model whose spring differs restarts at the animated pose.
    const auto stiffer = Bake(MakeHair(2.0f, 2.0f));
    ASSERT_GT(std::abs(swapped.Posed(1, {1, 2, 0})[1] - 2.0f), 0.05f);
    ASSERT_TRUE(swapped.StepModel(stiffer, nullptr));
    auto still = Frame(0.0f);
    ASSERT_TRUE(swapped.StepModel(stiffer, &still));
    ExpectNear(swapped.Posed(1, {1, 2, 0}), {1, 2, 0}, 1e-5f);
}

TEST(SpringPhysicsTest, HoldKeepsTheShapeAndNeitherEntryNorExitJumps) {
    InitCpuInfo();
    // Spring LOD: HOLD freezes a chain's shape in its bones' frames. Entering
    // draws where FULL would have; held, body motion and gravity no longer
    // move it; leaving resumes from the held tail at rest.
    SpringHarness full(MakeHair(0.0f, 2.0f));
    SpringHarness hold(MakeHair(0.0f, 2.0f));
    full.Run(4, Frame());
    hold.Run(4, Frame());
    hold.SetSpringModes({1});
    const auto frame = Frame();
    ASSERT_TRUE(full.Step(&frame));
    ASSERT_TRUE(hold.Step(&frame));
    const auto entered = hold.Posed(1, {1, 2, 0});
    ASSERT_TRUE(SameBits(entered, full.Posed(1, {1, 2, 0})));
    // still mid-swing: FULL keeps falling
    ASSERT_GT(entered[1], 1.2f);

    for (int i = 0; i < 30; ++i) {
        auto walk = Frame();
        vec3 shift{0.0f, 0.0f, -4.3f * kFrame};
        glm_translate_make(walk.motion, shift);
        ASSERT_TRUE(hold.Step(&walk));
        ExpectNear(hold.Posed(1, {1, 2, 0}), entered, 1e-5f);
    }
    full.Run(30, Frame());
    const auto fell = full.Posed(1, {1, 2, 0});
    EXPECT_GT(std::hypot(fell[0] - entered[0], fell[1] - entered[1],
                         fell[2] - entered[2]),
              0.1f);

    // Leaving: the first FULL frame starts from the held tail with no
    // velocity, so it moves only by one frame of gravity from rest: two
    // fixed steps of gravity_power 2 are at most 3 * 2 / 120 = 0.05.
    hold.SetSpringModes({0});
    ASSERT_TRUE(hold.Step(&frame));
    const auto left = hold.Posed(1, {1, 2, 0});
    const auto exit_move = std::hypot(left[0] - entered[0], left[1] - entered[1],
                                      left[2] - entered[2]);
    EXPECT_LE(exit_move, 0.0501f);
    std::printf("hold exit: tail moved %.4f in the first FULL frame\n", exit_move);
    // and then it swings on down as usual
    hold.Run(600, Frame());
    ExpectNear(hold.Posed(1, {1, 2, 0}), {0, 1, 0}, 0.02f);

    // Without forces, leaving does not move the tail at all.
    SpringHarness rest(MakeHair(0.0f, 0.0f));
    rest.Run(5, Frame());
    rest.SetSpringModes({1});
    rest.Run(5, Frame());
    const auto held = rest.Posed(1, {1, 2, 0});
    rest.SetSpringModes({0});
    rest.Run(3, Frame());
    ExpectNear(rest.Posed(1, {1, 2, 0}), held, 1e-5f);
}

// Every spring layer at once: "body" (bone 1) carries a sphere and a body
// capsule; strands a (a1 -> a2) and b (b1 -> b2) hang off the root along +X
// 0.3 apart, linked level by level, a colliding with a capsule b1's swing
// carries, a2 cone-limited with a backstop, b2 leg-synced; h (h1 -> h2)
// hangs down in the root's space (a center); a floor plane under them all.
model_proto::GeoModel MakeEveryLayer() {
    model_proto::GeoModel model;
    const std::array<std::pair<const char*, const char*>, 8> names{{
        {"root", nullptr}, {"body", "root"}, {"a1", "root"}, {"a2", "a1"},
        {"b1", "root"}, {"b2", "b1"}, {"h1", "root"}, {"h2", "h1"}}};
    const std::array<std::array<float, 3>, 8> pivots{{
        {0, 0, 0}, {0, 24, 0}, {0, 32, 0}, {8, 32, 0},
        {0, 32, 4.8f}, {8, 32, 4.8f}, {0, 36, -4.8f}, {0, 28, -4.8f}}};
    model.bones.resize(names.size());
    for (size_t i = 0; i < names.size(); ++i) {
        model.bones[i].name = names[i].first;
        if (names[i].second != nullptr) {
            model.bones[i].parent = names[i].second;
        }
        model.bones[i].pivot = {pivots[i][0], pivots[i][1], pivots[i][2]};
        model.bones[i].rotate = {0, 0, 0};
    }
    auto& springs = model.springs.emplace();
    springs.colliders.push_back(
        model_proto::SpringCollider(1, {0.6f, 1.4f, 0.15f}, {0.6f, 1.4f, 0.15f}, 0.25f));
    springs.colliders.push_back(
        model_proto::SpringCollider(4, {0.25f, 2, 0.3f}, {0.5f, 2, 0.3f}, 0.1f));
    springs.colliders.push_back(model_proto::SpringCollider(0, {0, 1, 0}, {0, 2, 0}, 0.0f, 2));
    springs.chains.push_back(model_proto::SpringChain({0, 1, 2}));
    springs.chains.push_back(model_proto::SpringChain({0, 2}));
    springs.chains.push_back(model_proto::SpringChain({0, 2}, 1));
    springs.body.push_back(model_proto::BodyCapsule(1, {0, 1.2f, 0}, {0, 1.8f, 0}, 0.2f, 0.15f));
    const auto joint = [&](uint32_t bone, std::vector<float> tail, float stiffness,
                           uint32_t chain) -> model_proto::SpringJoint& {
        springs.joints.push_back(model_proto::SpringJoint(
            bone, std::move(tail), 0.05f, stiffness, 0.4f, 1.0f, {0, -1, 0}, chain));
        return springs.joints.back();
    };
    joint(2, {0.5f, 2, 0}, 1.0f, 0);
    auto& a2 = joint(3, {1, 2, 0}, 0.5f, 0);
    a2.limit = 1;
    a2.limit_rotation = {0, 0, -std::sqrt(0.5f), std::sqrt(0.5f)};
    a2.limit_angle = 1.0f;
    a2.backstop = 1;
    a2.backstop_allowance = 0.02f;
    joint(4, {0.5f, 2, 0.3f}, 1.0f, 1);
    auto& b2 = joint(5, {1, 2, 0.3f}, 0.5f, 1);
    b2.sync = 1;
    b2.sync_share = 0.5f;
    joint(6, {0, 1.75f, -0.3f}, 2.0f, 2);
    joint(7, {0, 1.25f, -0.3f}, 1.0f, 2);
    springs.links.push_back(model_proto::SpringLink(2, 4, 0.3f));
    springs.links.push_back(model_proto::SpringLink(3, 5, 0.3f, 0.01f));
    springs.link_stretch = 0.1f;
    springs.link_compression = 0.3f;
    springs.link_points = 2;
    springs.inertia_turn_limit = 6.0f;
    springs.inertia_move_limit = 4.0f;
    springs.inertia_damping = 0.1f;
    return model;
}

// The pose hash of MakeEveryLayer driven through uneven extractions, a
// hitch, body travel and turns, animation and a hold: models without a cloth
// group must keep stepping bit for bit the same. Recorded by the native
// before the cloth island (native-merge 1713912c, reference toolchain), then
// again when colliders on simulated bones went to their animated pose
// (kFixAnimatedColliders a default; the previous hash 0x5b43db37b700cc2b is
// what YSM_SPRING_FIX=0 still steps), then when a held chain went on at the
// body's speed instead of at rest in the world (the hold ends at frame 130
// of a walk; 0x0696f538accd3d9d before).
TEST(SpringPhysicsTest, StepsWithoutAClothGroupMatchTheRecordedReplay) {
    InitCpuInfo();
    SpringHarness harness(MakeEveryLayer());
    ASSERT_NE(harness.Baked(), nullptr);
    const std::array<float, 6> gaps{kFrame, 2.0f * kFrame, 1.0f / 144.0f, 0.002f,
                                    kFrame, 1.0f / 30.0f};
    auto hash = 0xCBF29CE484222325ULL;
    for (int i = 0; i < 360; ++i) {
        auto frame = Frame(i == 150 ? 0.1f : gaps[i % gaps.size()]);
        mat4 motion;
        glm_rotate_make(motion, i < 200 ? 0.03f * std::sin(0.05f * i) : 0.0f,
                        vec3{0.0f, 1.0f, 0.0f});
        vec3 shift{0.0f, i > 240 && i < 250 ? -0.05f : 0.0f,
                   i < 200 ? 4.0f * frame.delta_seconds : 0.0f};
        glm_translate(motion, shift);
        glm_mat4_copy(motion, frame.motion);
        harness.Attribute(0).rotation[1] = 0.4f * std::sin(0.04f * i);
        harness.Attribute(1).position[0] = 4.0f * std::sin(0.07f * i);
        harness.SetSpringModes({0, 0, i >= 100 && i < 130 ? uint8_t{1} : uint8_t{0}});
        ASSERT_TRUE(harness.Step(&frame));
        hash = harness.PoseHash(hash);
    }
    EXPECT_EQ(hash, 0xec80f8230e8424e0ULL) << std::hex << hash;
}

// A joint's own air drag share (air_drag) sets how far a steady run trails
// its tail: the native share written out steps bit for bit as the default, a
// larger one trails much further; the cloth island honours it alike.
TEST(SpringPhysicsTest, AnAirDragShareSetsHowFarARunTrailsTheTail) {
    InitCpuInfo();
    for (const bool island : {false, true}) {
        const auto make = [&](float air_drag) {
            auto model = MakeHair(1.0f, 0.0f);
            auto& joint = model.springs->joints[0];
            joint.air_drag = air_drag;
            joint.cloth_group = island ? 2 : 0;
            return model;
        };
        SpringHarness native(make(0.0f));
        SpringHarness written(make(0.15f));
        SpringHarness windy(make(0.6f));
        // Sprinting 5.6 blocks per second along -Z for five seconds.
        auto moving = Frame();
        vec3 shift{0.0f, 0.0f, 5.6f * kFrame};
        glm_translate_make(moving.motion, shift);
        for (int i = 0; i < 300; ++i) {
            ASSERT_TRUE(native.Step(&moving));
            ASSERT_TRUE(written.Step(&moving));
            ASSERT_TRUE(windy.Step(&moving));
            ASSERT_TRUE(SameBits(native.Posed(1, {1, 2, 0}), written.Posed(1, {1, 2, 0})))
                << "frame " << i;
        }
        const auto trailed = native.Posed(1, {1, 2, 0})[2];
        const auto windier = windy.Posed(1, {1, 2, 0})[2];
        std::printf("air drag share (%s): a run trails the tail %.3f at 0.15, %.3f at 0.6\n",
                    island ? "island" : "verlet", trailed, windier);
        EXPECT_GT(trailed, 0.05f);
        EXPECT_GT(windier, 2.5f * trailed);
    }
}

// A joint's body carry (body_carry) gives its tail that share of every change
// in the body's velocity at once: a steady run trails it as without, but at a
// sudden stop it swings back from where it trailed instead of flying on past
// its rest with the run's momentum; verlet and cloth island alike.
TEST(SpringPhysicsTest, ABodyCarryStopsTheTailWithTheBody) {
    InitCpuInfo();
    for (const bool island : {false, true}) {
        const auto make = [&](float body_carry) {
            auto model = MakeHair(1.0f, 0.0f);
            model.springs->body_velocity_seconds = 0.03f;
            auto& joint = model.springs->joints[0];
            joint.drag = 0.1f;
            joint.air_drag = 0.6f;
            joint.body_carry = body_carry;
            joint.cloth_group = island ? 2 : 0;
            return model;
        };
        SpringHarness inert(make(0.0f));
        SpringHarness carried(make(0.9f));
        auto moving = Frame();
        vec3 shift{0.0f, 0.0f, 5.6f * kFrame};
        glm_translate_make(moving.motion, shift);
        for (int i = 0; i < 180; ++i) {
            ASSERT_TRUE(inert.Step(&moving));
            ASSERT_TRUE(carried.Step(&moving));
        }
        const auto trailed = inert.Posed(1, {1, 2, 0})[2];
        EXPECT_GT(trailed, 0.1f);
        EXPECT_NEAR(carried.Posed(1, {1, 2, 0})[2], trailed, 2e-3f);
        // The body stops dead: how far past its rest (-Z) the tail swings.
        const auto still = Frame();
        float inert_swing = 0.0f;
        float carried_swing = 0.0f;
        for (int i = 0; i < 120; ++i) {
            ASSERT_TRUE(inert.Step(&still));
            ASSERT_TRUE(carried.Step(&still));
            inert_swing = std::max(inert_swing, -inert.Posed(1, {1, 2, 0})[2]);
            carried_swing = std::max(carried_swing, -carried.Posed(1, {1, 2, 0})[2]);
        }
        std::printf("body carry (%s): trailed %.3f, swings %.3f past rest without, %.3f "
                    "with 0.9\n",
                    island ? "island" : "verlet", trailed, inert_swing, carried_swing);
        EXPECT_GT(inert_swing, trailed);
        EXPECT_LT(carried_swing, trailed);
        EXPECT_LT(carried_swing, 0.3f * inert_swing);
    }
}

// Chains hung off the root, a bone per segment between consecutive points
// (blocks), each bone carrying a capsule of radius along itself; every chain
// collides with the other chains' capsules, as HipClothContacts sets up.
struct ChainSpec {
    std::vector<Vec3> points;
    uint32_t cloth_group = 0;
    float stiffness = 0.0f;
};

model_proto::GeoModel MakeChains(const std::vector<ChainSpec>& chains, float radius) {
    model_proto::GeoModel model;
    auto& root = model.bones.emplace_back();
    root.name = "root";
    root.pivot = {0, 0, 0};
    root.rotate = {0, 0, 0};
    auto& springs = model.springs.emplace();
    std::vector<std::vector<uint32_t>> capsules(chains.size());
    for (size_t chain = 0; chain < chains.size(); ++chain) {
        const auto& points = chains[chain].points;
        for (size_t k = 0; k + 1 < points.size(); ++k) {
            const auto bone = static_cast<uint32_t>(model.bones.size());
            auto& value = model.bones.emplace_back();
            value.name = "c" + std::to_string(chain) + "_" + std::to_string(k);
            value.parent = k == 0 ? "root" : model.bones[bone - 1].name;
            value.pivot = {points[k][0] * 16, points[k][1] * 16, points[k][2] * 16};
            value.rotate = {0, 0, 0};
            capsules[chain].push_back(static_cast<uint32_t>(springs.colliders.size()));
            springs.colliders.push_back(model_proto::SpringCollider(
                bone, {points[k][0], points[k][1], points[k][2]},
                {points[k + 1][0], points[k + 1][1], points[k + 1][2]}, radius));
            auto& joint = springs.joints.emplace_back(model_proto::SpringJoint(
                bone, {points[k + 1][0], points[k + 1][1], points[k + 1][2]}, radius,
                chains[chain].stiffness, 0.4f, 1.0f, {0, -1, 0},
                static_cast<uint32_t>(chain)));
            joint.cloth_group = chains[chain].cloth_group;
        }
    }
    for (size_t chain = 0; chain < chains.size(); ++chain) {
        auto& value = springs.chains.emplace_back();
        for (size_t other = 0; other < chains.size(); ++other) {
            if (other != chain) {
                value.colliders.insert(value.colliders.end(), capsules[other].begin(),
                                       capsules[other].end());
            }
        }
    }
    return model;
}

// Distance between segments [p0, p1] and [q0, q1] (Ericson, Real-Time
// Collision Detection 5.1.9).
float SegmentDistance(const Vec3& p0, const Vec3& p1, const Vec3& q0, const Vec3& q1) {
    const auto dot = [](const Vec3& a, const Vec3& b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    };
    const Vec3 d1{p1[0] - p0[0], p1[1] - p0[1], p1[2] - p0[2]};
    const Vec3 d2{q1[0] - q0[0], q1[1] - q0[1], q1[2] - q0[2]};
    const Vec3 r{p0[0] - q0[0], p0[1] - q0[1], p0[2] - q0[2]};
    const auto a = dot(d1, d1);
    const auto e = dot(d2, d2);
    const auto f = dot(d2, r);
    float s = 0.0f;
    float t = 0.0f;
    constexpr float kTiny = 1e-12f;
    if (a <= kTiny && e <= kTiny) {
        // both points
    } else if (a <= kTiny) {
        t = std::clamp(f / e, 0.0f, 1.0f);
    } else {
        const auto c = dot(d1, r);
        if (e <= kTiny) {
            s = std::clamp(-c / a, 0.0f, 1.0f);
        } else {
            const auto b = dot(d1, d2);
            const auto denominator = a * e - b * b;
            s = denominator > kTiny ? std::clamp((b * f - c * e) / denominator, 0.0f, 1.0f)
                                    : 0.0f;
            t = (b * s + f) / e;
            if (t < 0.0f) {
                t = 0.0f;
                s = std::clamp(-c / a, 0.0f, 1.0f);
            } else if (t > 1.0f) {
                t = 1.0f;
                s = std::clamp((b - c) / a, 0.0f, 1.0f);
            }
        }
    }
    return std::hypot(r[0] + d1[0] * s - d2[0] * t, r[1] + d1[1] * s - d2[1] * t,
                      r[2] + d1[2] * s - d2[2] * t);
}

// The cloth pairs HipClothContacts bakes for MakeChains' chains: every two
// segments of different chains, kept the sum of their radii apart, but no
// more than their rest distance less 1.5 mm; pairs left closer than 4 mm out.
void AddClothPairs(model_proto::GeoModel& model, float radius) {
    auto& springs = *model.springs;
    const auto point = [&](uint32_t bone) {
        const auto& pivot = model.bones[bone].pivot;
        return Vec3{pivot[0] / 16.0f, pivot[1] / 16.0f, pivot[2] / 16.0f};
    };
    const auto tail = [](const model_proto::SpringJoint& joint) {
        return Vec3{joint.tail[0], joint.tail[1], joint.tail[2]};
    };
    for (size_t a = 0; a < springs.joints.size(); ++a) {
        for (size_t b = a + 1; b < springs.joints.size(); ++b) {
            const auto& first = springs.joints[a];
            const auto& second = springs.joints[b];
            if (first.chain == second.chain) {
                continue;
            }
            const auto rest = SegmentDistance(point(first.bone), tail(first),
                                              point(second.bone), tail(second));
            const auto distance = std::min(2.0f * radius, rest - 0.0015f);
            if (distance >= 0.004f) {
                springs.cloth_pairs.emplace_back(first.bone, second.bone, distance);
            }
        }
    }
}

// A loose chain (h) hangs 0.2 behind a stiff one (c); gravity tilted toward
// -Z swings h into c while the body sways: without contacts h passes right
// through c. With them both keep 0.12 between their bones (radii 0.06).
// Stepped one by one, each side collides with where the other's capsules
// were a step before and only the side stepping moves, so contacts come and
// go; in the cloth island both are pushed apart at once and the contact
// holds.
TEST(SpringPhysicsTest, AClothIslandSeparatesCrossingChainsWithFewerSwitches) {
    InitCpuInfo();
    enum class Mode { kFree, kJoints, kIsland };
    struct Result {
        float closest = 1e9f;
        uint32_t switches = 0;
        uint32_t contact_steps = 0;
    };
    const auto run = [](Mode mode, Result& result) {
        const bool island = mode == Mode::kIsland;
        auto model = MakeChains(
            {{{{0, 2, 0.1f}, {0, 1.6f, 0.1f}, {0, 1.2f, 0.1f}, {0, 0.8f, 0.1f}},
              island ? 1u : 0u, 0.5f},
             {{{0, 2, -0.1f}, {0, 1.6f, -0.1f}, {0, 1.2f, -0.1f}, {0, 0.8f, -0.1f}},
              island ? 2u : 0u, 4.0f}},
            0.06f);
        if (mode == Mode::kFree) {
            for (auto& chain : model.springs->chains) {
                chain.colliders.clear();
            }
        }
        if (island) {
            AddClothPairs(model, 0.06f);
        }
        SpringHarness harness(model);
        ASSERT_NE(harness.Baked(), nullptr);
        gfx::renderer::SpringStats stats;
        harness.SetSpringStats(&stats);
        for (int i = 0; i < 240; ++i) {
            auto frame = Frame();
            frame.gravity = {0.0f, -0.5f, -1.0f};
            glm_rotate_make(frame.motion, 0.04f * std::sin(0.1f * i), vec3{0.0f, 1.0f, 0.0f});
            ASSERT_TRUE(harness.Step(&frame));
            if (i < 30) {
                continue;
            }
            for (size_t a = 1; a <= 3; ++a) {
                for (size_t b = 4; b <= 6; ++b) {
                    const auto head_a = harness.Posed(a, {0, 2.4f - 0.4f * a, 0.1f});
                    const auto tail_a = harness.Posed(a, {0, 2.0f - 0.4f * a, 0.1f});
                    const auto head_b = harness.Posed(b, {0, 2.4f - 0.4f * (b - 3), -0.1f});
                    const auto tail_b = harness.Posed(b, {0, 2.0f - 0.4f * (b - 3), -0.1f});
                    result.closest =
                        std::min(result.closest, SegmentDistance(head_a, tail_a, head_b, tail_b));
                }
            }
        }
        for (const auto& joint : stats.joints) {
            result.switches += joint.switches;
            result.contact_steps += joint.contact_steps;
        }
    };
    Result free;
    Result joints;
    Result island;
    run(Mode::kFree, free);
    run(Mode::kJoints, joints);
    run(Mode::kIsland, island);
    std::printf("crossing chains: without contacts closest %.4f; one by one %u switches in %u "
                "contact steps, closest %.4f; island %u switches in %u contact steps, closest "
                "%.4f\n",
                free.closest, joints.switches, joints.contact_steps, joints.closest,
                island.switches, island.contact_steps, island.closest);
    EXPECT_LT(free.closest, 0.01f);
    EXPECT_GT(island.contact_steps, 0U);
    EXPECT_GE(island.closest, 0.11f);
    EXPECT_LT(island.switches, joints.switches);
}

// Two strips of three 0.4 bones hang from the root with +Z as their outward
// direction (away from the body's axis, the Y axis): a stiff inner one
// (layer 1) at z 0.1 and a loose outer one (layer 2) at z 0.2, radii 0.04.
// Gravity tilted toward -Z presses the outer strip into the inner one while
// the body sways. The outer strip stays outside, its contact normals never
// flip, and the inner strip moves bit for bit as it does without contacts: a
// lower layer is never pushed. Pushed both ways instead (no layers), the
// inner strip is pushed in.
TEST(SpringPhysicsTest, AnOuterLayerPressedIntoAnInnerOneStaysOutsideWithoutFlips) {
    InitCpuInfo();
    enum class Mode { kAlone, kLayered, kBoth };
    struct Result {
        std::vector<Vec3> inner;
        float outside = 1e9f;
        float closest = 1e9f;
        uint32_t flips = 0;
        uint32_t contact_steps = 0;
    };
    const auto run = [](Mode mode, Result& result) {
        auto model = MakeChains(
            {{{{0, 2, 0.1f}, {0, 1.6f, 0.1f}, {0, 1.2f, 0.1f}, {0, 0.8f, 0.1f}}, 2u, 4.0f},
             {{{0, 2, 0.2f}, {0, 1.6f, 0.2f}, {0, 1.2f, 0.2f}, {0, 0.8f, 0.2f}}, 1u, 0.5f}},
            0.04f);
        if (mode == Mode::kLayered) {
            for (auto& joint : model.springs->joints) {
                joint.cloth_layer = joint.chain == 0 ? 1u : 2u;
                joint.cloth_outward = {0, 0, 1};
            }
        }
        if (mode != Mode::kAlone) {
            AddClothPairs(model, 0.04f);
        }
        SpringHarness harness(model);
        ASSERT_NE(harness.Baked(), nullptr);
        gfx::renderer::SpringStats stats;
        harness.SetSpringStats(&stats);
        for (int i = 0; i < 240; ++i) {
            auto frame = Frame();
            frame.gravity = {0.0f, -0.5f, -1.0f};
            glm_rotate_make(frame.motion, 0.04f * std::sin(0.1f * i), vec3{0.0f, 1.0f, 0.0f});
            ASSERT_TRUE(harness.Step(&frame));
            for (size_t k = 1; k <= 3; ++k) {
                const auto inner_head = harness.Posed(k, {0, 2.4f - 0.4f * k, 0.1f});
                const auto inner_tail = harness.Posed(k, {0, 2.0f - 0.4f * k, 0.1f});
                const auto outer_head = harness.Posed(k + 3, {0, 2.4f - 0.4f * k, 0.2f});
                const auto outer_tail = harness.Posed(k + 3, {0, 2.0f - 0.4f * k, 0.2f});
                result.inner.push_back(inner_tail);
                result.outside = std::min(result.outside, outer_tail[2] - inner_tail[2]);
                result.closest = std::min(
                    result.closest, SegmentDistance(inner_head, inner_tail, outer_head, outer_tail));
            }
        }
        const auto& joints = harness.Baked()->Springs().joints;
        for (size_t index = 0; index < joints.size(); ++index) {
            if (joints[index].chain == 1) {
                result.flips += stats.joints[index].flips;
                result.contact_steps += stats.joints[index].contact_steps;
            }
        }
    };
    Result alone;
    Result layered;
    Result both;
    run(Mode::kAlone, alone);
    run(Mode::kLayered, layered);
    run(Mode::kBoth, both);
    bool pushed_in = false;
    for (size_t k = 0; k < alone.inner.size() && k < both.inner.size(); ++k) {
        pushed_in = pushed_in || !SameBits(both.inner[k], alone.inner[k]);
    }
    std::printf("layers: the outer strip at least %.4f outside the inner one, bones %.4f apart, "
                "%u flips in %u contact steps; pushed both ways %.4f apart, inner strip %s\n",
                layered.outside, layered.closest, layered.flips, layered.contact_steps,
                both.closest, pushed_in ? "pushed" : "untouched");
    EXPECT_GT(layered.contact_steps, 0U);
    EXPECT_EQ(layered.flips, 0U);
    EXPECT_GT(layered.outside, 0.06f);
    EXPECT_GE(layered.closest, 0.07f);
    ASSERT_EQ(layered.inner.size(), alone.inner.size());
    for (size_t k = 0; k < alone.inner.size(); ++k) {
        ASSERT_TRUE(SameBits(layered.inner[k], alone.inner[k])) << "sample " << k;
    }
    EXPECT_TRUE(pushed_in);
}

// A strand (s, layer 2) hangs through a strip (c, layer 1): its head 0.05
// inside c, its tail 0.05 outside, as Bone_Hair074_R crosses a veil, and an
// outer strip (o, layer 3) hangs farther out. HipClothContacts leaves the
// pairs of a strand crossing a strip at rest out of the baked cloth pairs:
// then s never touches c and comes to rest after the body stops swaying,
// while o is still kept outside both. Baked in, s is pushed.
TEST(SpringPhysicsTest, ACrossingStrandLeftOutOfTheClothPairsPassesFreely) {
    InitCpuInfo();
    struct Result {
        uint32_t strand_contacts = 0;
        uint32_t outer_contacts = 0;
        float strand_speed = 0.0f;
    };
    const auto run = [](bool excluded, Result& result) {
        auto model = MakeChains(
            {{{{0, 2, 0.1f}, {0, 1.6f, 0.1f}, {0, 1.2f, 0.1f}, {0, 0.8f, 0.1f}}, 2u, 4.0f},
             {{{0.03f, 2, 0.05f}, {0.03f, 1.6f, 0.0833f}, {0.03f, 1.2f, 0.1167f}, {0.03f, 0.8f, 0.15f}},
              1u, 1.0f},
             {{{0, 2, 0.3f}, {0, 1.6f, 0.3f}, {0, 1.2f, 0.3f}, {0, 0.8f, 0.3f}}, 1u, 0.5f}},
            0.04f);
        for (auto& joint : model.springs->joints) {
            joint.cloth_layer = joint.chain + 1;
            joint.cloth_outward = {0, 0, 1};
        }
        AddClothPairs(model, 0.04f);
        auto& pairs = model.springs->cloth_pairs;
        const auto chain_of = [&](uint32_t bone) { return (bone - 1) / 3; };
        if (excluded) {
            std::erase_if(pairs, [&](const model_proto::SpringClothPair& pair) {
                return chain_of(pair.a) + chain_of(pair.b) == 1;
            });
        } else {
            for (auto& joint : model.springs->joints) {
                if (joint.chain == 1) {
                    joint.cloth_layer = 0;  // round 1: both pushed apart
                }
            }
        }
        SpringHarness harness(model);
        ASSERT_NE(harness.Baked(), nullptr);
        gfx::renderer::SpringStats stats;
        harness.SetSpringStats(&stats);
        const std::array<Vec3, 4> strand{Vec3{0.03f, 2, 0.05f}, Vec3{0.03f, 1.6f, 0.0833f},
                                         Vec3{0.03f, 1.2f, 0.1167f}, Vec3{0.03f, 0.8f, 0.15f}};
        std::array<Vec3, 3> previous{};
        for (int i = 0; i < 300; ++i) {
            auto frame = Frame();
            frame.gravity = {0.0f, -0.5f, -1.0f};
            glm_rotate_make(frame.motion, i < 120 ? 0.04f * std::sin(0.1f * i) : 0.0f,
                            vec3{0.0f, 1.0f, 0.0f});
            ASSERT_TRUE(harness.Step(&frame));
            for (size_t k = 0; k < 3; ++k) {
                const auto tail = harness.Posed(4 + k, strand[k + 1]);
                if (i >= 240) {
                    result.strand_speed =
                        std::max(result.strand_speed,
                                 std::hypot(tail[0] - previous[k][0], tail[1] - previous[k][1],
                                            tail[2] - previous[k][2]) /
                                     kFrame);
                }
                previous[k] = tail;
            }
        }
        const auto& joints = harness.Baked()->Springs().joints;
        for (size_t index = 0; index < joints.size(); ++index) {
            if (joints[index].chain == 1) {
                result.strand_contacts += stats.joints[index].contact_steps;
            } else if (joints[index].chain == 2) {
                result.outer_contacts += stats.joints[index].contact_steps;
            }
        }
    };
    Result excluded;
    Result baked;
    run(true, excluded);
    run(false, baked);
    std::printf("crossing strand: left out %u contact steps, its tails at most %.4f blocks/s at "
                "rest, the outer strip %u contact steps; baked in %u contact steps\n",
                excluded.strand_contacts, excluded.strand_speed, excluded.outer_contacts,
                baked.strand_contacts);
    EXPECT_EQ(excluded.strand_contacts, 0U);
    EXPECT_LT(excluded.strand_speed, 0.1f);
    EXPECT_GT(excluded.outer_contacts, 0U);
    EXPECT_GT(baked.strand_contacts, 0U);
}

// Two strands 0.15 apart of unequal bones (four of 0.2 and three of 0.267,
// one length) held together by lateral links along their normalised length,
// as ClothPieces pairs them: a tail half way down the long strand links to
// the point half way between two of the short one's tails. Tilted gravity
// swings the loose strand away from the stiff one while the body sways: no
// link stretches far beyond kIslandLinkStretchCap (28%).
TEST(SpringPhysicsTest, LateralLinksBetweenUnequalStrandsStayNearTheirCap) {
    InitCpuInfo();
    auto model = MakeChains({{{{0, 2, 0}, {0, 1.8f, 0}, {0, 1.6f, 0}, {0, 1.4f, 0}, {0, 1.2f, 0}},
                              2u, 4.0f},
                             {{{0.15f, 2, 0}, {0.15f, 1.7333f, 0}, {0.15f, 1.4667f, 0}, {0.15f, 1.2f, 0}},
                              2u, 0.3f}},
                            0.03f);
    for (auto& chain : model.springs->chains) {
        chain.colliders.clear();
    }
    // Bones 1-4: the long strand's; 5-7: the short one's.
    const auto link = [&](uint32_t a, uint32_t b, uint32_t c, float share, float rest) {
        auto& value = model.springs->links.emplace_back(a, b, rest);
        value.c = c == 0 ? 0 : c + 1;
        value.share = share;
    };
    link(1, 5, 0, 0.0f, std::hypot(0.15f, 0.0667f));
    link(2, 5, 6, 0.5f, 0.15f);
    link(3, 6, 7, 0.25f, 0.15f);
    link(4, 7, 0, 0.0f, 0.15f);
    SpringHarness harness(model);
    ASSERT_NE(harness.Baked(), nullptr);
    const std::array<Vec3, 4> long_tails{Vec3{0, 1.8f, 0}, Vec3{0, 1.6f, 0}, Vec3{0, 1.4f, 0},
                                         Vec3{0, 1.2f, 0}};
    const std::array<Vec3, 3> short_tails{Vec3{0.15f, 1.7333f, 0}, Vec3{0.15f, 1.4667f, 0},
                                          Vec3{0.15f, 1.2f, 0}};
    float stretch = 0.0f;
    for (int i = 0; i < 240; ++i) {
        auto frame = Frame();
        frame.gravity = {1.0f, -0.4f, 0.0f};
        glm_rotate_make(frame.motion, 0.05f * std::sin(0.1f * i), vec3{0.0f, 1.0f, 0.0f});
        ASSERT_TRUE(harness.Step(&frame));
        const auto at = [&](uint32_t bone) {
            return bone <= 4 ? harness.Posed(bone, long_tails[bone - 1])
                             : harness.Posed(bone, short_tails[bone - 5]);
        };
        for (const auto& value : model.springs->links) {
            const auto a = at(value.a);
            auto b = at(value.b);
            if (value.c != 0) {
                const auto c = at(value.c - 1);
                for (int axis = 0; axis < 3; ++axis) {
                    b[axis] += (c[axis] - b[axis]) * value.share;
                }
            }
            stretch = std::max(stretch, std::hypot(a[0] - b[0], a[1] - b[1], a[2] - b[2]) /
                                                value.rest -
                                            1.0f);
        }
    }
    std::printf("lateral links between unequal strands: max stretch %.1f%%\n", 100.0f * stretch);
    EXPECT_GT(stretch, 0.0f);
    EXPECT_LT(stretch, 0.33f);
}

// Magica cloth damping (SpringBones cloth_damping 1) steps only the cloth
// pieces as Magica Cloth 2 does: two linked strands swing differently with
// it, an unlinked strand beside them (an independent tail) bit for bit as
// without it. The baked cache keeps the setting; an unknown one does not bake.
TEST(SpringPhysicsTest, MagicaClothDampingStepsOnlyTheClothPieces) {
    InitCpuInfo();
    const auto make = [](uint32_t damping) {
        auto model = MakeChains({{{{0, 2, 0}, {0, 1.8f, 0}, {0, 1.6f, 0}}, 2u, 1.0f},
                                 {{{0.15f, 2, 0}, {0.15f, 1.8f, 0}, {0.15f, 1.6f, 0}}, 2u, 1.0f},
                                 {{{1, 2, 0}, {1, 1.8f, 0}, {1, 1.6f, 0}}, 2u, 1.0f}},
                                0.03f);
        for (auto& chain : model.springs->chains) {
            chain.colliders.clear();
        }
        // Bones 1-2: the first strand's, 3-4: the second's, 5-6: the lone one's.
        for (const auto& [a, b] : {std::pair{1u, 3u}, std::pair{3u, 1u}, std::pair{2u, 4u},
                                   std::pair{4u, 2u}}) {
            model.springs->links.emplace_back(a, b, 0.15f);
        }
        model.springs->cloth_damping = damping;
        return model;
    };
    SpringHarness plain(make(0));
    SpringHarness magica(make(1));
    ASSERT_NE(magica.Baked(), nullptr);
    EXPECT_EQ(magica.Baked()->Springs().cloth_damping, gfx::bake::SpringClothDamping::kMagica);
    bool pieces_differ = false;
    for (int i = 0; i < 120; ++i) {
        auto frame = Frame();
        frame.gravity = {1.0f, -0.4f, 0.0f};
        glm_rotate_make(frame.motion, 0.05f * std::sin(0.1f * i), vec3{0.0f, 1.0f, 0.0f});
        ASSERT_TRUE(plain.Step(&frame));
        ASSERT_TRUE(magica.Step(&frame));
        ASSERT_TRUE(SameBits(plain.Posed(6, {1, 1.6f, 0}), magica.Posed(6, {1, 1.6f, 0})))
            << "frame " << i;
        pieces_differ = pieces_differ ||
                        !SameBits(plain.Posed(2, {0, 1.6f, 0}), magica.Posed(2, {0, 1.6f, 0}));
    }
    EXPECT_TRUE(pieces_differ);
    auto restored = gfx::bake::ReadBakedModel(gfx::bake::SerializeBakedModel(*magica.Baked()));
    ASSERT_TRUE(restored.ok()) << restored.status();
    EXPECT_EQ((*restored)->Springs().cloth_damping, gfx::bake::SpringClothDamping::kMagica);
    std::array<gfx::bake::Pixel, 4> pixels{};
    std::string protobuf;
    struct_pb::to_pb(make(3), protobuf);
    EXPECT_FALSE(gfx::bake::BakeModel(StrBuf(protobuf), gfx::bake::Texture(pixels.data(), 2, 2),
                                      {.origin_ver = 29})
                     .ok());
}

// Two cloth strands hang 0.2 apart, a lateral link between their tails, and a
// leg capsule (radius 0.05, reach 0.07 with the tails' 0.02) walks through
// between them. Both tails stay 0.1 or more from its axis, outside it, so
// only the link's own edge contact against the capsule's sweep keeps the leg
// from passing through the cloth: the link is pushed along instead.
TEST(SpringPhysicsTest, ALateralLinkKeepsOutOfALegWalkingBetweenItsStrands) {
    InitCpuInfo();
    auto model = MakeChains({{{{-0.1f, 2, 0}, {-0.1f, 1.6f, 0}}, 2u, 4.0f},
                             {{{0.1f, 2, 0}, {0.1f, 1.6f, 0}}, 2u, 4.0f}},
                            0.02f);
    const auto leg = static_cast<uint32_t>(model.bones.size());
    auto& bone = model.bones.emplace_back();
    bone.name = "leg";
    bone.parent = "root";
    bone.pivot = {0, 1.6f * 16, 0.3f * 16};
    bone.rotate = {0, 0, 0};
    const auto capsule = static_cast<uint32_t>(model.springs->colliders.size());
    model.springs->colliders.push_back(
        model_proto::SpringCollider(leg, {0, 1.45f, 0.3f}, {0, 1.75f, 0.3f}, 0.05f));
    for (auto& chain : model.springs->chains) {
        chain.colliders = {capsule};
    }
    model.springs->links.emplace_back(1, 2, 0.2f);
    SpringHarness harness(model);
    ASSERT_NE(harness.Baked(), nullptr);
    harness.Run(30, Frame());
    // Which way the leg's animated position moves it.
    const auto start = harness.Posed(leg, {0, 1.6f, 0.3f});
    harness.Attribute(leg).position[2] = 0.5f;
    harness.Run(1, Frame());
    const auto sign = harness.Posed(leg, {0, 1.6f, 0.3f})[2] > start[2] ? 1.0f : -1.0f;
    float link_clearance = 1e9f;
    float tail_clearance = 1e9f;
    float pushed = 0.0f;
    for (int i = 0; i <= 60; ++i) {
        // From z = 0.3 to -0.15 in 36 frames (0.75 blocks/s), then still.
        harness.Attribute(leg).position[2] = sign * 16.0f * -0.45f * std::min(i / 36.0f, 1.0f);
        auto frame = Frame();
        ASSERT_TRUE(harness.Step(&frame));
        const auto left = harness.Posed(1, {-0.1f, 1.6f, 0});
        const auto right = harness.Posed(2, {0.1f, 1.6f, 0});
        const auto head = harness.Posed(leg, {0, 1.45f, 0.3f});
        const auto tail = harness.Posed(leg, {0, 1.75f, 0.3f});
        link_clearance = std::min(link_clearance, SegmentDistance(left, right, head, tail));
        tail_clearance = std::min({tail_clearance, SegmentDistance(left, left, head, tail),
                                   SegmentDistance(right, right, head, tail)});
        pushed = std::max(pushed, -std::min(left[2], right[2]));
    }
    std::printf("lateral link against a leg walking through: %.4f from its axis (tails %.4f), "
                "pushed %.3f back\n",
                link_clearance, tail_clearance, pushed);
    EXPECT_GT(tail_clearance, 0.07f);
    EXPECT_GT(link_clearance, 0.06f);
    EXPECT_GT(pushed, 0.15f);
}

// A cloth strip (three linked cloth chains of five 0.2 bones, 0.15 apart)
// hangs from the root while the body walks and stops: at 30 and 120 fps and
// through a 100 ms hitch every bone keeps its length, no chain gets longer
// than itself from its root, nothing flies off, and it settles hanging
// straight down with its links at their rest length.
TEST(SpringPhysicsTest, AClothIslandStripKeepsItsLengthAtAnyRate) {
    InitCpuInfo();
    std::vector<ChainSpec> chains;
    for (int chain = 0; chain < 3; ++chain) {
        ChainSpec spec;
        spec.cloth_group = 2;
        for (int k = 0; k <= 5; ++k) {
            spec.points.push_back({0.15f * (chain - 1), 2.0f - 0.2f * k, 0.0f});
        }
        chains.push_back(spec);
    }
    auto model = MakeChains(chains, 0.04f);
    for (auto& chain : model.springs->chains) {
        chain.colliders.clear();
    }
    for (uint32_t chain = 0; chain + 1 < 3; ++chain) {
        for (uint32_t k = 0; k < 5; ++k) {
            model.springs->links.push_back(
                model_proto::SpringLink(1 + chain * 5 + k, 1 + (chain + 1) * 5 + k, 0.15f));
        }
    }
    struct Rate {
        float seconds;
        int hitch;
    };
    for (const auto rate : {Rate{1.0f / 30.0f, -1}, Rate{1.0f / 120.0f, -1},
                            Rate{1.0f / 60.0f, 40}}) {
        SpringHarness harness(model);
        ASSERT_NE(harness.Baked(), nullptr);
        const auto frames = static_cast<int>(4.0f / rate.seconds);
        std::vector<Vec3> previous;
        float fastest = 0.0f;
        for (int i = 0; i < frames; ++i) {
            auto frame = Frame(i == rate.hitch ? 0.1f : rate.seconds);
            const auto walking = i * rate.seconds < 1.5f;
            vec3 shift{0.0f, 0.0f, walking ? 4.3f * frame.delta_seconds : 0.0f};
            glm_rotate_make(frame.motion, walking ? 1.5f * frame.delta_seconds : 0.0f,
                            vec3{0.0f, 1.0f, 0.0f});
            glm_translate(frame.motion, shift);
            ASSERT_TRUE(harness.Step(&frame));
            std::vector<Vec3> tails;
            for (int chain = 0; chain < 3; ++chain) {
                const auto root = harness.Posed(1 + chain * 5, chains[chain].points[0]);
                for (int k = 0; k < 5; ++k) {
                    const auto bone = static_cast<size_t>(1 + chain * 5 + k);
                    const auto head = harness.Posed(bone, chains[chain].points[k]);
                    const auto tail = harness.Posed(bone, chains[chain].points[k + 1]);
                    ASSERT_TRUE(std::isfinite(tail[0]) && std::isfinite(tail[1]) &&
                                std::isfinite(tail[2]));
                    EXPECT_NEAR(std::hypot(tail[0] - head[0], tail[1] - head[1], tail[2] - head[2]),
                                0.2f, 0.002f);
                    EXPECT_LE(std::hypot(tail[0] - root[0], tail[1] - root[1], tail[2] - root[2]),
                              0.2f * (k + 1) * 1.01f);
                    tails.push_back(tail);
                }
            }
            if (!previous.empty()) {
                for (size_t k = 0; k < tails.size(); ++k) {
                    fastest = std::max(fastest, std::hypot(tails[k][0] - previous[k][0],
                                                           tails[k][1] - previous[k][1],
                                                           tails[k][2] - previous[k][2]) /
                                                    frame.delta_seconds);
                }
            }
            previous = tails;
        }
        // Settled: straight down, the links at rest.
        for (int chain = 0; chain < 3; ++chain) {
            const auto tip = harness.Posed(5 + chain * 5, chains[chain].points[5]);
            EXPECT_LT(tip[1], 2.0f - 0.97f) << "chain " << chain;
        }
        for (uint32_t chain = 0; chain + 1 < 3; ++chain) {
            for (uint32_t k = 0; k < 5; ++k) {
                const auto a = harness.Posed(1 + chain * 5 + k, chains[chain].points[k + 1]);
                const auto b = harness.Posed(1 + (chain + 1) * 5 + k, chains[chain + 1].points[k + 1]);
                EXPECT_NEAR(std::hypot(a[0] - b[0], a[1] - b[1], a[2] - b[2]), 0.15f, 0.0015f)
                    << "level " << k;
            }
        }
        std::printf("cloth strip at %.4f s per frame%s: fastest tail %.2f blocks/s\n",
                    rate.seconds, rate.hitch >= 0 ? " with a 100 ms hitch" : "", fastest);
        EXPECT_LT(fastest, 25.0f);
    }
}

// Four laterally linked cloth strands of three 0.1 bones hang 0.04 apart over
// a horizontal capsule (a seated thigh along Z, radius 0.07; tails 0.02):
// their tails come to rest on it, and the links between neighbours cross it
// by their chords' sagitta. The links leave the tails resting on the capsule
// to their own contacts: at 60 and 144 fps, a second after three seconds of
// settling, no tail moves faster than 0.02 blocks/s.
TEST(SpringPhysicsTest, ALinkedStripRestingOnACapsuleStaysStill) {
    InitCpuInfo();
    std::vector<ChainSpec> chains;
    for (int chain = 0; chain < 4; ++chain) {
        ChainSpec spec;
        spec.cloth_group = 2;
        spec.stiffness = 0.5f;
        for (int k = 0; k <= 3; ++k) {
            spec.points.push_back({0.04f * (static_cast<float>(chain) - 1.5f), 1.25f - 0.1f * k, 0.0f});
        }
        chains.push_back(spec);
    }
    auto model = MakeChains(chains, 0.02f);
    const auto thigh = static_cast<uint32_t>(model.bones.size());
    auto& bone = model.bones.emplace_back();
    bone.name = "thigh";
    bone.parent = "root";
    bone.pivot = {0, 16, 0};
    bone.rotate = {0, 0, 0};
    const auto capsule = static_cast<uint32_t>(model.springs->colliders.size());
    model.springs->colliders.push_back(
        model_proto::SpringCollider(thigh, {0, 1.0f, -0.2f}, {0, 1.0f, 0.2f}, 0.07f));
    for (auto& chain : model.springs->chains) {
        chain.colliders = {capsule};
    }
    // Bones 1-3: the first strand's, 4-6 the second's, ...
    for (uint32_t chain = 0; chain + 1 < 4; ++chain) {
        for (uint32_t k = 0; k < 3; ++k) {
            model.springs->links.push_back(
                model_proto::SpringLink(1 + chain * 3 + k, 1 + (chain + 1) * 3 + k, 0.04f));
        }
    }
    for (const auto rate : {60.0f, 144.0f}) {
        SpringHarness harness(model);
        ASSERT_NE(harness.Baked(), nullptr);
        gfx::renderer::SpringStats stats;
        harness.SetSpringStats(&stats);
        const auto seconds = 1.0f / rate;
        const auto settle = static_cast<int>(3.0f * rate);
        std::vector<Vec3> previous;
        float fastest = 0.0f;
        float lowest = 1e9f;
        for (int i = 0; i < settle + static_cast<int>(rate); ++i) {
            const auto frame = Frame(seconds);
            ASSERT_TRUE(harness.Step(&frame));
            std::vector<Vec3> tails;
            for (int chain = 0; chain < 4; ++chain) {
                for (int k = 0; k < 3; ++k) {
                    const auto tail = harness.Posed(static_cast<size_t>(1 + chain * 3 + k),
                                                    chains[chain].points[k + 1]);
                    lowest = std::min(lowest, tail[1]);
                    tails.push_back(tail);
                }
            }
            if (i > settle) {
                for (size_t k = 0; k < tails.size(); ++k) {
                    fastest = std::max(fastest, std::hypot(tails[k][0] - previous[k][0],
                                                           tails[k][1] - previous[k][1],
                                                           tails[k][2] - previous[k][2]) /
                                                    seconds);
                }
            }
            previous = tails;
        }
        uint32_t contact_steps = 0;
        for (const auto& joint : stats.joints) {
            contact_steps += joint.contact_steps;
        }
        std::printf("linked strip resting on a capsule at %.0f fps: fastest tail %.4f blocks/s "
                    "after 3 s, lowest tail %.3f, %u contact steps\n",
                    rate, fastest, lowest, contact_steps);
        EXPECT_LT(lowest, 1.0f);  // draped over the capsule's sides
        EXPECT_LT(fastest, 0.02f);
    }
}

// A cape strand of four bones and a ribbon of three hanging off its third
// bone, as endminf's left cape and ribbon (pifeng_L_a, piaodai_b): the
// ribbon's root bone sits on the cape bone near its head, so the ribbon's
// first joint hangs from a point 4.7 cm off the cape joint's tail, the joint
// above it. Held still for three seconds at 60 and 144 fps, a second later no
// tail moves faster than 0.02 blocks/s.
TEST(SpringPhysicsTest, AnIslandChainAtRestStaysStill) {
    InitCpuInfo();
    model_proto::GeoModel model;
    auto& springs = model.springs.emplace();
    springs.chains.resize(2);
    const auto add_bone = [&](const std::string& name, const std::string& parent, const Vec3& pivot) {
        auto& bone = model.bones.emplace_back();
        bone.name = name;
        if (!parent.empty()) {
            bone.parent = parent;
        }
        bone.pivot = {pivot[0] * 16, pivot[1] * 16, pivot[2] * 16};
        bone.rotate = {0, 0, 0};
    };
    const auto add_joint = [&](const Vec3& tail, float stiffness, float drag, float gravity,
                               uint32_t chain, uint32_t group) {
        auto& joint = springs.joints.emplace_back(model_proto::SpringJoint(
            static_cast<uint32_t>(model.bones.size() - 1), {tail[0], tail[1], tail[2]}, 0.033f,
            stiffness, drag, gravity, {0, -1, 0}, chain));
        joint.cloth_group = group;
    };
    add_bone("root", "", {0, 0, 0});
    add_bone("cape", "root", {-0.099f, 1.628f, -0.144f});
    const std::vector<Vec3> points{{-0.115f, 1.495f, -0.14f}, {-0.148f, 1.314f, -0.134f},
                                   {-0.192f, 1.135f, -0.126f}, {-0.24f, 0.941f, -0.117f},
                                   {-0.283f, 0.768f, -0.11f}};
    std::string parent = "cape";
    for (int k = 0; k < 4; ++k) {
        const auto name = "a" + std::to_string(k);
        add_bone(name, parent, points[k]);
        add_joint(points[k + 1], 2.114f, 0.7f, 0.396f, 0, k < 3 ? 2u : 0u);
        parent = name;
    }
    add_bone("ribbon", "a2", {-0.247f, 1.13f, -0.093f});
    const std::vector<Vec3> strand{{-0.278f, 0.965f, -0.102f}, {-0.287f, 0.84f, -0.112f},
                                   {-0.296f, 0.731f, -0.116f}, {-0.303f, 0.625f, -0.119f}};
    parent = "ribbon";
    for (int k = 0; k < 3; ++k) {
        const auto name = "b" + std::to_string(k);
        add_bone(name, parent, strand[k]);
        add_joint(strand[k + 1], 1.454f, 0.58f, 0.33f, 1, 0);
        parent = name;
    }
    for (const auto rate : {60.0f, 144.0f}) {
        SpringHarness harness(model);
        ASSERT_NE(harness.Baked(), nullptr);
        const auto seconds = 1.0f / rate;
        const auto settle = static_cast<int>(3.0f * rate);
        std::vector<Vec3> previous;
        float fastest = 0.0f;
        for (int i = 0; i < settle + static_cast<int>(rate); ++i) {
            const auto frame = Frame(seconds);
            ASSERT_TRUE(harness.Step(&frame));
            std::vector<Vec3> tails;
            for (int k = 0; k < 4; ++k) {
                tails.push_back(harness.Posed(static_cast<size_t>(2 + k), points[k + 1]));
            }
            for (int k = 0; k < 3; ++k) {
                tails.push_back(harness.Posed(static_cast<size_t>(7 + k), strand[k + 1]));
            }
            if (i > settle) {
                for (size_t k = 0; k < tails.size(); ++k) {
                    fastest = std::max(fastest, std::hypot(tails[k][0] - previous[k][0],
                                                           tails[k][1] - previous[k][1],
                                                           tails[k][2] - previous[k][2]) /
                                                    seconds);
                }
            }
            previous = tails;
        }
        std::printf("cape strand with a ribbon off its side at %.0f fps: fastest tail %.4f "
                    "blocks/s after 3 s\n",
                    rate, fastest);
        EXPECT_LT(fastest, 0.02f);
    }
}

// The cape and its ribbon off the side of a bone (a pivot particle, kFixPivots)
// walking: the pivot is carried with the body as the tails are, so a steady
// walk draws the ribbon smoothly and it settles after the stop. Left where
// the body was, the pivot met its bone a frame's travel away every frame
// (3.1蕾米埃尔-泳装's wings flailed 10-25 cm a frame).
TEST(SpringPhysicsTest, AnIslandBranchWalksWithItsBone) {
    InitCpuInfo();
    model_proto::GeoModel model;
    auto& springs = model.springs.emplace();
    springs.chains.resize(2);
    const auto add_bone = [&](const std::string& name, const std::string& parent, const Vec3& pivot) {
        auto& bone = model.bones.emplace_back();
        bone.name = name;
        if (!parent.empty()) {
            bone.parent = parent;
        }
        bone.pivot = {pivot[0] * 16, pivot[1] * 16, pivot[2] * 16};
        bone.rotate = {0, 0, 0};
    };
    const auto add_joint = [&](const Vec3& tail, float stiffness, float drag, float gravity, uint32_t chain) {
        auto& joint = springs.joints.emplace_back(model_proto::SpringJoint(
            static_cast<uint32_t>(model.bones.size() - 1), {tail[0], tail[1], tail[2]}, 0.033f, stiffness,
            drag, gravity, {0, -1, 0}, chain));
        joint.cloth_group = 2;
    };
    add_bone("root", "", {0, 0, 0});
    add_bone("cape", "root", {-0.099f, 1.628f, -0.144f});
    const std::vector<Vec3> points{{-0.115f, 1.495f, -0.14f}, {-0.148f, 1.314f, -0.134f},
                                   {-0.192f, 1.135f, -0.126f}, {-0.24f, 0.941f, -0.117f}};
    std::string parent = "cape";
    for (int k = 0; k < 3; ++k) {
        add_bone("a" + std::to_string(k), parent, points[k]);
        add_joint(points[k + 1], 2.114f, 0.7f, 0.396f, 0);
        parent = "a" + std::to_string(k);
    }
    add_bone("ribbon", "a1", {-0.247f, 1.13f, -0.093f});
    const std::vector<Vec3> strand{{-0.278f, 0.965f, -0.102f}, {-0.287f, 0.84f, -0.112f},
                                   {-0.296f, 0.731f, -0.116f}, {-0.303f, 0.625f, -0.119f}};
    parent = "ribbon";
    for (int k = 0; k < 3; ++k) {
        add_bone("b" + std::to_string(k), parent, strand[k]);
        add_joint(strand[k + 1], 1.454f, 0.58f, 0.33f, 1);
        parent = "b" + std::to_string(k);
    }
    SpringHarness harness(model);
    ASSERT_NE(harness.Baked(), nullptr);
    constexpr int kRate = 60;
    std::array<std::vector<Vec3>, 3> tails;
    float walk_jerk = 0.0f;
    float settled = 0.0f;
    for (int i = 0; i < 7 * kRate; ++i) {
        // Idle 1 s, walk at 4.3 blocks/s to 3 s, stand to 7 s.
        auto frame = Frame(1.0f / kRate);
        const bool walking = i >= kRate && i < 3 * kRate;
        vec3 shift{0.0f, 0.0f, walking ? 4.3f / kRate : 0.0f};
        glm_translate_make(frame.motion, shift);
        ASSERT_TRUE(harness.Step(&frame));
        std::rotate(tails.rbegin(), tails.rbegin() + 1, tails.rend());
        tails[0].clear();
        for (int k = 0; k < 3; ++k) {
            tails[0].push_back(harness.Posed(static_cast<size_t>(6 + k), strand[k + 1]));
        }
        if (tails[2].empty()) {
            continue;
        }
        for (size_t k = 0; k < tails[0].size(); ++k) {
            const auto jerk = std::hypot(tails[0][k][0] - 2.0f * tails[1][k][0] + tails[2][k][0],
                                         tails[0][k][1] - 2.0f * tails[1][k][1] + tails[2][k][1],
                                         tails[0][k][2] - 2.0f * tails[1][k][2] + tails[2][k][2]);
            const auto speed = std::hypot(tails[0][k][0] - tails[1][k][0], tails[0][k][1] - tails[1][k][1],
                                          tails[0][k][2] - tails[1][k][2]) *
                               kRate;
            if (i >= 2 * kRate && i < 3 * kRate) {
                walk_jerk = std::max(walk_jerk, jerk);
            }
            if (i >= 6 * kRate) {
                settled = std::max(settled, speed);
            }
        }
    }
    std::printf("ribbon off a cape bone walking at 60 fps: largest second difference in the steady walk %.2f mm, "
                "fastest tail 3 s after the stop %.4f blocks/s\n",
                walk_jerk * 1000.0f, settled);
    EXPECT_LT(walk_jerk, 0.005f);
    EXPECT_LT(settled, 0.02f);
}

// Cloth metrics of an imported model (YSM_SPRING_REPLAY_MODEL, as
// ReplayImportedModel) through scripted body motions: idle, walk, stop, run
// start, a 180° turn in 0.25 s, a sudden stop, a jump and its landing, at 30,
// 60 and 120 fps and at 60 fps with a 100 ms hitch. Its headwear and cloth
// near the hips are found by HipClothContacts' rule (names and heights,
// joints below them included); per run it prints the share of frames where a
// headwear segment and a cloth segment come closer than their radii (the
// collider on each bone) allow, or their rest distance if that is less, and
// how deep; contact switches (touch, free, touch within 0.1 s), normal
// flips, largest push-out and speed (contact statistics); the time until the
// fastest tail stays under 0.1 blocks/s after the stop and the landing; the
// largest distance of a tail from its animated place; the time per
// extraction and in the cloth island (P50/P95); and for the back chains (see
// below) how often and how far their tails come in front of the torso. The
// 60 fps run also lists the joints whose contacts switched most.
TEST(SpringPhysicsTest, ReplayClothMetrics) {
    const auto* path = std::getenv("YSM_SPRING_REPLAY_MODEL");
    if (path == nullptr) {
        GTEST_SKIP() << "YSM_SPRING_REPLAY_MODEL not set";
    }
    InitCpuInfo();
    model_proto::GeoModel model;
    ASSERT_TRUE(ReadReplayModel(path, model)) << path;
    // YSM_SPRING_REPLAY_SOFTNESS (0..1): the model's cloth_softness instead of the dump's.
    if (const auto* softness = std::getenv("YSM_SPRING_REPLAY_SOFTNESS"); softness != nullptr && model.springs) {
        model.springs->cloth_softness = std::strtof(softness, nullptr);
    }
    // YSM_SPRING_REPLAY_MAGICA_BEND (0..1): the Magica Cloth 2 form
    // (cloth_damping 2) with this triangle bending stiffness.
    if (const auto* bend = std::getenv("YSM_SPRING_REPLAY_MAGICA_BEND"); bend != nullptr && model.springs) {
        model.springs->cloth_damping = 2;
        model.springs->cloth_bend = std::strtof(bend, nullptr);
    }
    // YSM_SPRING_REPLAY_DAMPING (0, 1, 2): the model's cloth_damping instead.
    if (const auto* damping = std::getenv("YSM_SPRING_REPLAY_DAMPING"); damping != nullptr && model.springs) {
        model.springs->cloth_damping = static_cast<uint32_t>(std::strtoul(damping, nullptr, 10));
    }
    // YSM_SPRING_REPLAY_LOOK_FOLLOW (a factor, 0 off): instead of the dump's head look shares, every joint below the
    // Head takes smoothstep of how far its rest tail hangs below the Head's pivot over the factor times the drop from
    // the Head's pivot to the shoulders (LeftArm), against AllHead; 0 drops the dump's.
    if (const auto* follow = std::getenv("YSM_SPRING_REPLAY_LOOK_FOLLOW"); follow != nullptr && model.springs) {
        const auto factor = std::strtof(follow, nullptr);
        const auto index_of = [&](std::string_view name) {
            for (size_t index = 0; index < model.bones.size(); ++index) {
                if (model.bones[index].name == name) {
                    return index;
                }
            }
            return model.bones.size();
        };
        const auto head = index_of("Head");
        const auto neck = index_of("AllHead");
        const auto shoulder = index_of("LeftArm");
        model.springs->look_bone = 0;
        model.springs->look_neck = 0;
        for (auto& joint : model.springs->joints) {
            joint.look_share = 0.0f;
        }
        if (factor > 0.0f && head < model.bones.size() && neck < model.bones.size() &&
            shoulder < model.bones.size()) {
            const auto drop = factor * (model.bones[head].pivot[1] - model.bones[shoulder].pivot[1]);
            const auto below_head = [&](size_t bone) {
                for (auto at = bone; at < model.bones.size();) {
                    if (at == head) {
                        return true;
                    }
                    const auto& parent = model.bones[at].parent;
                    at = parent ? index_of(*parent) : model.bones.size();
                }
                return false;
            };
            model.springs->look_bone = static_cast<uint32_t>(head) + 1;
            model.springs->look_neck = static_cast<uint32_t>(neck) + 1;
            // YSM_SPRING_REPLAY_LOOK_BY=pivot: by the joint's pivot instead of its rest tail.
            const auto* by = std::getenv("YSM_SPRING_REPLAY_LOOK_BY");
            const bool by_pivot = by != nullptr && std::string_view(by) == "pivot";
            for (auto& joint : model.springs->joints) {
                if (drop > 0.0f && below_head(joint.bone)) {
                    const auto height = by_pivot ? model.bones[joint.bone].pivot[1] : 16.0f * joint.tail[1];
                    const auto t = std::clamp((model.bones[head].pivot[1] - height) / drop, 0.0f, 1.0f);
                    joint.look_share = t * t * (3.0f - 2.0f * t);
                }
            }
        }
    }
    SpringHarness probe(model);
    ASSERT_NE(probe.Baked(), nullptr);
    const auto& baked = *probe.Baked();
    const auto& springs = baked.Springs();
    const auto& joints = springs.joints;
    const auto& bones = baked.Bones().list;
    const auto& sorted = baked.Bones().sorted_bone_indices;
    const auto original_of = [&](uint32_t baked_bone) { return sorted[baked_bone]; };
    std::vector<size_t> baked_of(model.bones.size());
    for (size_t index = 0; index < sorted.size(); ++index) {
        baked_of[sorted[index]] = index;
    }
    const auto bone_named = [&](std::string_view name) {
        for (size_t index = 0; index < model.bones.size(); ++index) {
            if (model.bones[index].name == name) {
                return index;
            }
        }
        return model.bones.size();
    };
    const auto hip = bone_named("DownBody");
    ASSERT_LT(hip, model.bones.size());
    const auto hip_height = model.bones[hip].pivot[1] / 16.0f;
    // The hip cloth groups (HipClothContacts): 1 headwear, 2 cloth.
    std::vector<uint32_t> group(joints.size(), 0);
    for (size_t index = 0; index < joints.size(); ++index) {
        const auto& joint = joints[index];
        const auto& bone = model.bones[original_of(joint.bone)];
        const auto height = std::min(bone.pivot[1] / 16.0f, joint.tail[1]);
        if (height < hip_height - 0.39f || height > hip_height + 0.13f) {
            continue;
        }
        std::string name = bone.name;
        for (auto& c : name) {
            if (c >= 'A' && c <= 'Z') {
                c = static_cast<char>(c - 'A' + 'a');
            }
        }
        const auto has = [&](std::string_view part) {
            return name.find(part) != std::string::npos;
        };
        const auto piao = name.find("bone_piao07");
        const bool ribbon = piao != std::string::npos && piao + 14 <= name.size() &&
                            name[piao + 11] >= '3' && name[piao + 11] <= '5' &&
                            name[piao + 12] == '_' &&
                            (name[piao + 13] == 'l' || name[piao + 13] == 'r');
        if (has("hair") || has("头纱") || has("頭紗")) {
            group[index] = 1;
        } else if ((has("スカート") || has("后带子") || has("後带子") || ribbon) &&
                   std::abs(bone.pivot[0] / 16.0f) > 0.035f) {
            group[index] = 2;
        }
    }
    // Joints below a grouped one take its group (joints ascend by bone).
    for (size_t index = 0; index < joints.size(); ++index) {
        if (group[index] != 0) {
            continue;
        }
        for (size_t above = index; above-- > 0;) {
            if (group[above] != 0 && joints[index].bone >= joints[above].bone &&
                joints[index].bone < bones[joints[above].bone].subtree_end) {
                group[index] = group[above];
                break;
            }
        }
    }
    // Radius: the largest outside collider on the bone, else the hit radius.
    std::vector<float> radius(joints.size());
    std::vector<Vec3> rest_head(joints.size());
    std::vector<size_t> headwear;
    std::vector<size_t> cloth;
    for (size_t index = 0; index < joints.size(); ++index) {
        radius[index] = joints[index].hit_radius;
        for (const auto& collider : springs.colliders) {
            if (collider.bone == joints[index].bone &&
                collider.type == gfx::bake::SpringColliderType::kOutside) {
                radius[index] = std::max(radius[index], collider.radius);
            }
        }
        const auto& pivot = bones[joints[index].bone].pivot;
        rest_head[index] = {pivot[0] / 16.0f, pivot[1] / 16.0f, pivot[2] / 16.0f};
        if (group[index] == 1) {
            headwear.push_back(index);
        } else if (group[index] == 2) {
            cloth.push_back(index);
        }
    }
    // Headwear-cloth pairs and how close each may come: the radii, or the
    // rest distance where that is less.
    struct Pair {
        size_t a;
        size_t b;
        float distance;
    };
    std::vector<Pair> pairs;
    for (const auto a : headwear) {
        for (const auto b : cloth) {
            const auto rest = SegmentDistance(rest_head[a], joints[a].tail, rest_head[b],
                                              joints[b].tail);
            // HipClothContacts' REST_GAP / MIN_RADIUS: the rest pose crosses
            // nothing, pairs overlapping at rest by design are left out.
            const auto distance = std::min(radius[a] + radius[b], rest - 0.0015f);
            if (distance >= 0.004f) {
                pairs.push_back({a, b, distance});
            }
        }
    }
    std::vector<size_t> tagged = headwear;
    tagged.insert(tagged.end(), cloth.begin(), cloth.end());
    size_t island_joints = 0;
    for (const auto& joint : joints) {
        island_joints += joint.cloth_group != 0 ? 1 : 0;
    }
    std::printf("cloth metrics %s: %zu joints, %zu headwear and %zu cloth by the hip rule, "
                "%zu with a cloth group, %zu links\n",
                path, joints.size(), headwear.size(), cloth.size(), island_joints,
                springs.links.size());
    // Back chains (the importer's opt-in "back_keep"), chosen from the rest
    // pose alone so that conversions with and without it count the same
    // joints: joints the head carries whose rest tail hangs below the
    // shoulders more than kBehind behind the torso's frontal plane (through
    // UpBody's pivot; the model faces -Z). Per frame: how many of their tails
    // lie in front of that plane as UpBody now carries it, and how far.
    constexpr float kBehind = 0.05f;
    const auto head_bone = bone_named("Head");
    const auto upper_bone = bone_named("UpBody");
    const auto shoulder_bone = bone_named("LeftArm");
    std::vector<size_t> back;
    if (head_bone < model.bones.size() && upper_bone < model.bones.size() &&
        shoulder_bone < model.bones.size()) {
        const auto head_baked = baked_of[head_bone];
        const auto shoulder = model.bones[shoulder_bone].pivot[1] / 16.0f;
        const auto axis = model.bones[upper_bone].pivot[2] / 16.0f;
        for (size_t index = 0; index < joints.size(); ++index) {
            const auto& joint = joints[index];
            if (joint.bone >= head_baked && joint.bone < bones[head_baked].subtree_end &&
                joint.tail[1] < shoulder && joint.tail[2] - axis > kBehind) {
                back.push_back(index);
            }
        }
    }
    // Body proxy parts (the anti-clip capsules by their bone's name): legs,
    // torso (hips and spine) and head (head and neck); arms are left out. Per
    // frame: how much deeper than its animated tail any tail lies inside a
    // capsule of each part (its own swing never carries one).
    constexpr int kLegs = 0;
    constexpr int kTorso = 1;
    constexpr int kHead = 2;
    std::vector<int> capsule_part(springs.body.size(), -1);
    size_t left_thigh = springs.body.size();
    size_t right_thigh = springs.body.size();
    size_t head_capsule = springs.body.size();
    for (size_t c = 0; c < springs.body.size(); ++c) {
        const auto& name = model.bones[original_of(springs.body[c].bone)].name;
        const auto has = [&](std::string_view part) {
            return name.find(part) != std::string::npos;
        };
        capsule_part[c] = has("Arm") || has("Hand") ? -1
                          : has("Leg") || has("Foot") ? kLegs
                          : name == "Head" || name == "AllHead" ? kHead
                                                                : kTorso;
        left_thigh = name == "LeftLeg" ? c : left_thigh;
        right_thigh = name == "RightLeg" ? c : right_thigh;
        if (name == "Head" && (head_capsule == springs.body.size() ||
                               springs.body[c].radius > springs.body[head_capsule].radius)) {
            head_capsule = c;
        }
    }
    const auto capsule_depth = [&](const gfx::bake::BodyCapsule& capsule, const mat4 pose,
                                   const Vec3& point) {
        const auto head = Transform(pose, capsule.head);
        const auto tail = Transform(pose, capsule.tail);
        const Vec3 axis{tail[0] - head[0], tail[1] - head[1], tail[2] - head[2]};
        const auto squared = axis[0] * axis[0] + axis[1] * axis[1] + axis[2] * axis[2];
        const auto t = squared > 0.0f
                           ? std::clamp(((point[0] - head[0]) * axis[0] + (point[1] - head[1]) * axis[1] +
                                         (point[2] - head[2]) * axis[2]) /
                                            squared,
                                        0.0f, 1.0f)
                           : 0.0f;
        const auto radius = capsule.radius + (capsule.tail_radius - capsule.radius) * t;
        return radius - std::hypot(point[0] - head[0] - t * axis[0], point[1] - head[1] - t * axis[1],
                                   point[2] - head[2] - t * axis[2]);
    };
    // Between the legs: a point between the two thigh axes (closest points
    // on them) and within kSlotDepth of the smaller radius off the line
    // joining them. Counted for the joints whose rest tail lies outside that
    // slot and below the hips (front and back strands, skirt panels).
    constexpr float kSlotDepth = 0.6f;
    const auto between_legs = [&](const auto& poses_of, const Vec3& point) {
        if (left_thigh >= springs.body.size() || right_thigh >= springs.body.size()) {
            return false;
        }
        Vec3 axis_point[2];
        for (int side = 0; side < 2; ++side) {
            const auto& capsule = springs.body[side == 0 ? left_thigh : right_thigh];
            const auto head = Transform(poses_of(capsule.bone), capsule.head);
            const auto tail = Transform(poses_of(capsule.bone), capsule.tail);
            const Vec3 axis{tail[0] - head[0], tail[1] - head[1], tail[2] - head[2]};
            const auto squared = axis[0] * axis[0] + axis[1] * axis[1] + axis[2] * axis[2];
            const auto t = squared > 0.0f
                               ? std::clamp(((point[0] - head[0]) * axis[0] + (point[1] - head[1]) * axis[1] +
                                             (point[2] - head[2]) * axis[2]) /
                                                squared,
                                            0.0f, 1.0f)
                               : 0.0f;
            axis_point[side] = {head[0] + t * axis[0], head[1] + t * axis[1], head[2] + t * axis[2]};
        }
        const Vec3 across{axis_point[1][0] - axis_point[0][0], axis_point[1][1] - axis_point[0][1],
                          axis_point[1][2] - axis_point[0][2]};
        const auto width = across[0] * across[0] + across[1] * across[1] + across[2] * across[2];
        if (!(width > 0.0f)) {
            return false;
        }
        const Vec3 offset{point[0] - axis_point[0][0], point[1] - axis_point[0][1],
                          point[2] - axis_point[0][2]};
        const auto u = (offset[0] * across[0] + offset[1] * across[1] + offset[2] * across[2]) / width;
        if (u <= 0.0f || u >= 1.0f) {
            return false;
        }
        const auto off_line = std::hypot(offset[0] - u * across[0], offset[1] - u * across[1],
                                         offset[2] - u * across[2]);
        return off_line < kSlotDepth * std::min(springs.body[left_thigh].radius,
                                                springs.body[right_thigh].radius);
    };
    // Hair (joints the head carries) over the head: a tail above the head
    // capsule's top whose animated tail hangs below its centre; in front of
    // the face: a tail in the box in front of the face (forward of 0.8 of the
    // head's radius, within 0.6 of it sideways, from 1.2 below the centre to
    // 0.3 above) that its animated tail is not in. The model faces -Z.
    const auto head_frame = [&](const auto& poses_of, Vec3& centre, Vec3& up, Vec3& forward,
                                Vec3& side) {
        const auto& capsule = springs.body[head_capsule];
        const auto& pose = poses_of(capsule.bone);
        const auto head = Transform(pose, capsule.head);
        const auto tail = Transform(pose, capsule.tail);
        centre = {0.5f * (head[0] + tail[0]), 0.5f * (head[1] + tail[1]), 0.5f * (head[2] + tail[2])};
        const auto origin = Transform(pose, {0.0f, 0.0f, 0.0f});
        const auto along = [&](const Vec3& direction) {
            const auto moved = Transform(pose, direction);
            return Vec3{moved[0] - origin[0], moved[1] - origin[1], moved[2] - origin[2]};
        };
        up = along({0.0f, 1.0f, 0.0f});
        forward = along({0.0f, 0.0f, -1.0f});
        side = along({1.0f, 0.0f, 0.0f});
    };
    const auto dot = [](const Vec3& a, const Vec3& b) { return a[0] * b[0] + a[1] * b[1] + a[2] * b[2]; };
    const auto in_face_box = [&](const Vec3& offset, const Vec3& up, const Vec3& forward,
                                 const Vec3& side, float radius) {
        const auto height = dot(offset, up);
        return dot(offset, forward) > 0.8f * radius && std::abs(dot(offset, side)) < 0.6f * radius &&
               height > -1.2f * radius && height < 0.3f * radius;
    };
    std::vector<size_t> strands;
    std::vector<size_t> hair;
    if (left_thigh < springs.body.size() && right_thigh < springs.body.size()) {
        const auto rest_pose = [&](uint32_t) -> const mat4& {
            static mat4 identity = GLM_MAT4_IDENTITY_INIT;
            return identity;
        };
        for (size_t index = 0; index < joints.size(); ++index) {
            if (joints[index].tail[1] < hip_height && !between_legs(rest_pose, joints[index].tail)) {
                strands.push_back(index);
            }
        }
    }
    if (head_capsule < springs.body.size() && head_bone < model.bones.size()) {
        const auto head_baked = baked_of[head_bone];
        for (size_t index = 0; index < joints.size(); ++index) {
            if (joints[index].bone >= head_baked && joints[index].bone < bones[head_baked].subtree_end) {
                hair.push_back(index);
            }
        }
    }
    // Inside a thigh: per frame, how much deeper than at rest any point of a
    // bone below the hips (its tail and kSegmentPoints - 1 points toward its
    // head) lies in a thigh capsule (the body proxy's on LeftLeg and
    // RightLeg) that the thigh does not carry it with: cloth in a thigh's own
    // volume, unlike the gap between the thighs, which cloth may enter.
    constexpr int kSegmentPoints = 8;
    struct ThighCheck {
        size_t joint;
        size_t capsule;
        float rest;
    };
    const auto thigh_depth = [&](const auto& poses_of, size_t index, size_t c) {
        const auto& joint = joints[index];
        const auto& capsule = springs.body[c];
        const auto& pivot = bones[joint.bone].pivot;
        const auto head = Transform(poses_of(joint.bone), {pivot[0] / 16.0f, pivot[1] / 16.0f, pivot[2] / 16.0f});
        const auto tail = Transform(poses_of(joint.bone), joint.tail);
        auto deepest = -1.0e9f;
        for (int k = 1; k <= kSegmentPoints; ++k) {
            const auto t = static_cast<float>(k) / kSegmentPoints;
            const Vec3 point{head[0] + (tail[0] - head[0]) * t, head[1] + (tail[1] - head[1]) * t,
                             head[2] + (tail[2] - head[2]) * t};
            deepest = std::max(deepest, capsule_depth(capsule, poses_of(capsule.bone), point));
        }
        return deepest;
    };
    std::vector<ThighCheck> thigh_checks;
    {
        const auto rest_pose = [&](uint32_t) -> const mat4& {
            static mat4 identity = GLM_MAT4_IDENTITY_INIT;
            return identity;
        };
        for (size_t c = 0; c < springs.body.size(); ++c) {
            const auto& capsule = springs.body[c];
            const auto& name = model.bones[original_of(capsule.bone)].name;
            if (name != "LeftLeg" && name != "RightLeg") {
                continue;
            }
            for (size_t index = 0; index < joints.size(); ++index) {
                const auto bone = joints[index].bone;
                if (joints[index].tail[1] < hip_height &&
                    !(bone >= capsule.bone && bone < bones[capsule.bone].subtree_end)) {
                    thigh_checks.push_back({index, c, thigh_depth(rest_pose, index, c)});
                }
            }
        }
    }

    // The script: per frame its length, body travel (forward, up), turn and
    // leg swing.
    struct Step {
        float seconds;
        float forward;
        float up;
        float turn;
        float swing;
    };
    constexpr float kStop = 5.75f;
    constexpr float kLanding = 7.85f;
    constexpr float kEnd = 9.35f;
    // YSM_SPRING_REPLAY_RATE_SPREAD (fps): with YSM_SPRING_REPLAY_RATE, that run's frame rates vary uniformly by up to
    // this much around it, a fixed sequence: a host's uneven frames.
    const auto* spread_value = std::getenv("YSM_SPRING_REPLAY_RATE_SPREAD");
    const auto* spread_rate = std::getenv("YSM_SPRING_REPLAY_RATE");
    const float spread = spread_value != nullptr && spread_rate != nullptr
                             ? std::strtof(spread_value, nullptr)
                             : 0.0f;
    const float spread_at = spread_rate != nullptr ? std::strtof(spread_rate, nullptr) : 0.0f;
    const auto script = [&](float rate, bool hitch) {
        std::vector<Step> steps;
        float time = 0.0f;
        float height = 0.0f;
        bool hitched = false;
        uint32_t seed = 12345u;
        while (time < kEnd - 1e-4f) {
            auto seconds = 1.0f / rate;
            if (spread > 0.0f && rate == spread_at && !hitch) {
                seed = seed * 1664525u + 1013904223u;
                const auto unit = static_cast<float>(seed >> 8) / 16777216.0f;
                seconds = 1.0f / (rate + spread * (2.0f * unit - 1.0f));
            }
            if (hitch && !hitched && time >= 4.5f) {
                seconds = 0.1f;
                hitched = true;
            }
            const auto middle = time + 0.5f * seconds;
            float speed = 0.0f;
            float swing = 0.0f;
            float frequency = 0.0f;
            if (middle >= 1.0f && middle < 3.0f) {
                speed = 4.3f;  // walk
                swing = 0.45f;
                frequency = 1.8f;
            } else if (middle >= 3.5f && middle < kStop) {
                speed = 5.6f * std::min((middle - 3.5f) / 0.15f, 1.0f);  // run start
                swing = 0.7f;
                frequency = 2.6f;
            }
            Step step{seconds, speed * seconds, 0.0f, 0.0f,
                      swing * std::sin(6.2831853f * frequency * middle)};
            if (middle >= 5.0f && middle < 5.25f) {
                step.turn = 3.14159265f * seconds / 0.25f;  // 180° in 0.25 s
            }
            constexpr float kJump = 7.25f;
            if (time + seconds > kJump && time < kLanding) {
                // 1.25 blocks up and down in 0.6 s.
                const auto at = [](float t) {
                    t = std::clamp(t, 0.0f, 0.6f);
                    return 8.333f * t - 13.889f * t * t;
                };
                const auto next = at(time + seconds - kJump);
                step.up = next - height;
                height = next;
            }
            steps.push_back(step);
            time += seconds;
        }
        return steps;
    };
    const auto left_leg = bone_named("LeftLeg");
    const auto right_leg = bone_named("RightLeg");
    // YSM_SPRING_REPLAY_SIT (radians): instead of the script's travel and leg swing, the model stands still and from
    // 0.5 s sits down over 0.3 s, both thighs pitching by the angle and the knees back by it, and holds the seat.
    const auto* sit_value = std::getenv("YSM_SPRING_REPLAY_SIT");
    const float sit = sit_value != nullptr ? std::strtof(sit_value, nullptr) : 0.0f;
    const auto left_knee = bone_named("LeftLowerLeg");
    const auto right_knee = bone_named("RightLowerLeg");
    // YSM_SPRING_REPLAY_BOAT (model units): instead of the script's travel and leg swing, the model stands still and
    // from 0.5 s sits down over 0.3 s into YSM's builtin boat clip (thighs raised forward, knees up, torso and head
    // forward, hands at the oars), AllBody lowered so LeftLeg's pivot (the hips) ends this far above the vehicle
    // seat (kBoatSeat: 0.6 above the feet, where every vehicle seats its rider, MotionRulesSeat), and holds it.
    // YSM_SPRING_REPLAY_FLOOR=1: from 0.5 s on the frames carry the seated floor at the seat, as the host gives a
    // rider's springs (PhysicsFrame::floor). The run then reports how far below the seat the springs' bones reach.
    const auto* boat_value = std::getenv("YSM_SPRING_REPLAY_BOAT");
    const bool boat = boat_value != nullptr;
    const float boat_hips = boat ? std::strtof(boat_value, nullptr) : 0.0f;
    const auto* floor_value = std::getenv("YSM_SPRING_REPLAY_FLOOR");
    const bool seat_floor = floor_value != nullptr && std::strtol(floor_value, nullptr, 10) != 0;
    constexpr float kBoatSeat = 0.6f;
    struct ClipBone {
        const char* name;
        float x;
        float y;
        float z;
    };
    // The builtin boat clip's rotations (degrees, Bedrock axes: the host turns x and y the other way).
    constexpr std::array<ClipBone, 13> kBoatClip{{{"UpBody", 30.0f, 0.0f, 0.0f},
                                                  {"LeftArm", -31.50407f, -34.90771f, -30.83522f},
                                                  {"LeftForeArm", -47.5f, 0.0f, 0.0f},
                                                  {"RightArm", -31.50407f, 34.90771f, 30.83522f},
                                                  {"RightForeArm", -47.5f, 0.0f, 0.0f},
                                                  {"LeftLeg", -111.53263f, -1.57828f, -15.08504f},
                                                  {"LeftLowerLeg", 60.02687f, 1.91486f, 1.60757f},
                                                  {"LeftFoot", 35.0f, 0.0f, 0.0f},
                                                  {"RightLeg", -111.53263f, 1.57828f, 15.08504f},
                                                  {"RightLowerLeg", 60.02687f, -1.91486f, -1.60757f},
                                                  {"RightFoot", 40.0f, 0.0f, 0.0f},
                                                  {"Head", -27.5f, 0.0f, 0.0f},
                                                  {"DownBody", 0.0f, 0.0f, 0.0f}}};
    const auto all_body = bone_named("AllBody");
    // The boat pose a share of the way from standing, AllBody lowered by drop (pixels) besides the clip's (0, -3, 5).
    const auto pose_boat = [&](SpringHarness& side, float share, float drop) {
        constexpr float kRadians = 3.14159265f / 180.0f;
        for (const auto& clip_bone : kBoatClip) {
            const auto bone = bone_named(clip_bone.name);
            if (bone < model.bones.size()) {
                auto& rotation = side.Attribute(bone).rotation;
                rotation[0] = -clip_bone.x * kRadians * share;
                rotation[1] = -clip_bone.y * kRadians * share;
                rotation[2] = clip_bone.z * kRadians * share;
            }
        }
        if (all_body < model.bones.size()) {
            auto& position = side.Attribute(all_body).position;
            position[1] = (-3.0f - drop) * share;
            position[2] = 5.0f * share;
        }
    };
    // The drop that puts the posed hips boat_hips above the seat.
    float boat_drop = 0.0f;
    if (boat && left_leg < model.bones.size()) {
        SpringHarness seat_probe(model);
        pose_boat(seat_probe, 1.0f, 0.0f);
        ASSERT_TRUE(seat_probe.Step(nullptr));
        const auto& pivot = model.bones[left_leg].pivot;
        const auto hips = seat_probe.Posed(left_leg, {pivot[0] / 16.0f, pivot[1] / 16.0f, pivot[2] / 16.0f});
        boat_drop = 16.0f * (hips[1] - kBoatSeat - boat_hips);
        std::printf("boat seat: hips %.3f above the seat, AllBody lowered %.2f pixels below the clip's; seated "
                    "floor %s\n",
                    boat_hips, boat_drop, seat_floor ? "on" : "off");
    }
    // The other scenes, standing on the ground at 0 with what a host gathers around the body (the ground, blocks):
    // YSM_SPRING_REPLAY_PRONE=1: from 0.5 s the body lies down face first over 0.3 s (AllBody pitched 90 degrees and
    // lowered until the body proxy rests on the ground) and stays; YSM_SPRING_REPLAY_SLAB=<top> with
    // YSM_SPRING_REPLAY_SIT: AllBody lowered with the sitting so the thighs' proxy rests on a slab of that top whose
    // front edge is at the knees (the legs hang over it); YSM_SPRING_REPLAY_WALL=<z>: a wall behind the body from z
    // (the model faces -Z) up to 3 blocks. YSM_SPRING_REPLAY_FLOOR=1 passes the ground and the blocks (in the boat its
    // seat) to the frames from 0.5 s; the run reports how deep the springs' bones reach into them.
    const bool prone = std::getenv("YSM_SPRING_REPLAY_PRONE") != nullptr;
    const auto* slab_value = std::getenv("YSM_SPRING_REPLAY_SLAB");
    const auto* wall_value = std::getenv("YSM_SPRING_REPLAY_WALL");
    const float env_floor = boat                                                    ? kBoatSeat
                            : prone || slab_value != nullptr || wall_value != nullptr ? 0.0f
                                                                                      : NAN;
    std::vector<gfx::renderer::PhysicsFrame::Box> env_boxes;
    const auto add_box = [&](const Vec3& low, const Vec3& high) {
        gfx::renderer::PhysicsFrame::Box box;
        for (int axis = 0; axis < 3; ++axis) {
            box.center[axis] = 0.5f * (low[axis] + high[axis]);
            box.axes[axis] = {};
            box.axes[axis][axis] = 0.5f * (high[axis] - low[axis]);
        }
        env_boxes.push_back(box);
    };
    // The lowest point of the posed body proxy's surface, over the capsules on the named bones (none: all).
    const auto proxy_lowest = [&](const SpringHarness& side, std::initializer_list<std::string_view> only) {
        const auto poses = side.PoseView().bone_poses;
        auto lowest = INFINITY;
        for (const auto& capsule : springs.body) {
            const auto& name = model.bones[original_of(capsule.bone)].name;
            if (only.size() != 0 && std::find(only.begin(), only.end(), name) == only.end()) {
                continue;
            }
            lowest = std::min({lowest, Transform(poses[capsule.bone].pose, capsule.head)[1] - capsule.radius,
                               Transform(poses[capsule.bone].pose, capsule.tail)[1] - capsule.tail_radius});
        }
        return lowest;
    };
    const auto pose_prone = [&](SpringHarness& side, float share, float drop) {
        if (all_body < model.bones.size()) {
            side.Attribute(all_body).rotation[0] = -1.5707963f * share;
            side.Attribute(all_body).position[1] = -drop * share;
        }
    };
    float prone_drop = 0.0f;
    if (prone) {
        SpringHarness probe_prone(model);
        pose_prone(probe_prone, 1.0f, 0.0f);
        ASSERT_TRUE(probe_prone.Step(nullptr));
        prone_drop = 16.0f * proxy_lowest(probe_prone, {});
        std::printf("prone: AllBody pitched 90 degrees, lowered %.2f pixels onto the ground\n", prone_drop);
    }
    float slab_drop = 0.0f;
    if (slab_value != nullptr && sit != 0.0f && left_knee < model.bones.size() && right_knee < model.bones.size()) {
        const auto top = std::strtof(slab_value, nullptr);
        SpringHarness probe_slab(model);
        probe_slab.Attribute(left_leg).rotation[0] = sit;
        probe_slab.Attribute(right_leg).rotation[0] = sit;
        probe_slab.Attribute(left_knee).rotation[0] = -sit;
        probe_slab.Attribute(right_knee).rotation[0] = -sit;
        ASSERT_TRUE(probe_slab.Step(nullptr));
        slab_drop = 16.0f * (proxy_lowest(probe_slab, {"LeftLeg", "RightLeg"}) - top);
        const auto& pivot = model.bones[left_knee].pivot;
        const auto knee = probe_slab.Posed(left_knee, {pivot[0] / 16.0f, pivot[1] / 16.0f, pivot[2] / 16.0f});
        add_box({-1.0f, top - 0.5f, knee[2] + 0.05f}, {1.0f, top, knee[2] + 1.55f});
        std::printf("slab: top %.2f, front edge %.3f behind the knees, AllBody lowered %.2f pixels\n", top, 0.05f,
                    slab_drop);
    }
    if (wall_value != nullptr) {
        const auto front = std::strtof(wall_value, nullptr);
        add_box({-2.0f, 0.0f, front}, {2.0f, 3.0f, front + 1.0f});
        std::printf("wall: behind the body from z %.3f\n", front);
    }
    // YSM_SPRING_REPLAY_LOOK (degrees, up positive): in any script (walk, seated, standing) the head looks up (down
    // when negative): from kLookAt the Head bone pitches to the angle over kLookRamp and holds it.
    // YSM_SPRING_REPLAY_NOD (degrees): from kLookAt the head looks up and down by that much, kNodHz times a second
    // (a quick look up / look down). YSM_SPRING_REPLAY_MAIN_ONLY: only the main-rate run.
    constexpr float kLookAt = 0.5f;
    constexpr float kLookRamp = 0.25f;
    constexpr float kNodHz = 1.2f;
    constexpr float kRadians = 3.14159265f / 180.0f;
    const auto* look_value = std::getenv("YSM_SPRING_REPLAY_LOOK");
    const float look = look_value != nullptr ? std::strtof(look_value, nullptr) * kRadians : 0.0f;
    const auto* nod_value = std::getenv("YSM_SPRING_REPLAY_NOD");
    const float nod = nod_value != nullptr ? std::strtof(nod_value, nullptr) * kRadians : 0.0f;
    const bool main_only = std::getenv("YSM_SPRING_REPLAY_MAIN_ONLY") != nullptr;
    const auto look_bone = bone_named("Head");
    const auto pitch_at = [&](float at) {
        if (at < kLookAt) {
            return 0.0f;
        }
        if (nod != 0.0f) {
            return nod * std::sin(6.2831853f * kNodHz * (at - kLookAt));
        }
        const auto ramp = std::min((at - kLookAt) / kLookRamp, 1.0f);
        return look * ramp * ramp * (3.0f - 2.0f * ramp);
    };
    if (look_bone < model.bones.size() && (look != 0.0f || nod != 0.0f)) {
        std::printf("head look: %.0f degrees%s\n", (nod != 0.0f ? nod : look) / kRadians,
                    nod != 0.0f ? " up and down (nod)" : "");
    }
    struct Run {
        float rate;
        bool hitch;
    };
    // YSM_SPRING_REPLAY_RATE: the frame rate of the run in 60 fps's place (the pose dump's), e.g. 144: how the drawn
    // tails move between integration steps.
    const auto* rate_value = std::getenv("YSM_SPRING_REPLAY_RATE");
    const float main_rate = rate_value != nullptr ? std::strtof(rate_value, nullptr) : 60.0f;
    for (const auto run : {Run{30.0f, false}, Run{main_rate, false}, Run{120.0f, false},
                           Run{60.0f, true}}) {
        if (main_only && (run.rate != main_rate || run.hitch)) {
            continue;
        }
        SpringHarness harness(model);
        SpringHarness animated(model);
        animated.SpringsOff();
        gfx::renderer::SpringStats stats;
        stats.switch_steps = 12;
        harness.SetSpringStats(&stats);
        const auto steps = script(run.rate, run.hitch);
        // YSM_SPRING_REPLAY_POSES: the 60 fps run's bone poses for offline mesh
        // metrics (skinning the dump's mesh). Header: uint32 bone count, then
        // each baked bone's original index (uint32); per step: its end time
        // (float) and per baked bone the simulated, then the animated pose
        // (2 x 16 floats, column-major).
        std::FILE* pose_dump = nullptr;
        if (const auto* pose_path = std::getenv("YSM_SPRING_REPLAY_POSES");
            pose_path != nullptr && run.rate == main_rate && !run.hitch) {
            pose_dump = std::fopen(pose_path, "wb");
            ASSERT_NE(pose_dump, nullptr) << pose_path;
            const auto count = static_cast<uint32_t>(sorted.size());
            std::fwrite(&count, sizeof(count), 1, pose_dump);
            for (const auto original : sorted) {
                const uint32_t index = original;
                std::fwrite(&index, sizeof(index), 1, pose_dump);
            }
        }
        std::vector<double> extract_ms;
        std::vector<double> island_ms;
        std::vector<double> setup_ms;
        std::vector<Vec3> previous(joints.size());
        size_t crossing_frames = 0;
        size_t deep_frames = 0;
        size_t crossing_pairs = 0;
        std::vector<uint32_t> pair_frames(pairs.size(), 0);
        float deepest = 0.0f;
        // Links (lateral links in the cloth island): the largest stretch over
        // the run and the mean of each frame's largest, shares of rest.
        float link_stretch = 0.0f;
        double link_stretch_sum = 0.0;
        float stop_residual = 0.0f;
        float landing_residual = 0.0f;
        float peak = 0.0f;
        float stop_settled = -1.0f;
        float landing_settled = -1.0f;
        // The same over every joint's tail, and the fastest one at each
        // window's end.
        std::vector<Vec3> all_previous(joints.size());
        float all_stop_settled = -1.0f;
        float all_landing_settled = -1.0f;
        float all_stop_residual = 0.0f;
        float all_landing_residual = 0.0f;
        uint32_t all_stop_joint = 0;
        uint32_t all_landing_joint = 0;
        size_t back_frames = 0;
        size_t back_in_front = 0;
        size_t back_deep = 0;
        float back_deepest = 0.0f;
        // The same for their animated tails (where the springs pull them),
        // and the joint whose tail got farthest in front.
        size_t back_target_frames = 0;
        size_t back_target_deep = 0;
        float back_target_deepest = 0.0f;
        size_t back_worst = SIZE_MAX;
        // Per back joint (back's order): frames its tail was in front, and
        // the deepest.
        std::vector<uint32_t> back_joint_frames(back.size(), 0);
        std::vector<float> back_joint_deepest(back.size(), 0.0f);
        // How far their tails get from their animated place: the largest, the
        // mean, and the mean along the back during the run before the turn.
        float back_peak = 0.0f;
        double back_moved = 0.0;
        double back_trailing = 0.0;
        size_t back_trailing_frames = 0;
        // Body proxy: per part, frames with a tail deeper than its animated
        // tail by more than kDeep, and the deepest; strands between the legs,
        // hair over the head and in front of the face (frames, joint-frames).
        std::array<size_t, 3> body_frames{};
        std::array<float, 3> body_deepest{};
        size_t between_frames = 0;
        // Inside a thigh: frames with a bone deeper than at rest by more than
        // kInside and by more than kDeep, joint-frames beyond kInside, the
        // deepest.
        constexpr float kInside = 0.002f;
        size_t inside_frames = 0;
        size_t inside_deep_frames = 0;
        size_t inside_joint_frames = 0;
        float inside_deepest = 0.0f;
        size_t between_joint_frames = 0;
        size_t over_frames = 0;
        size_t over_joint_frames = 0;
        float over_highest = 0.0f;
        size_t face_frames = 0;
        size_t face_joint_frames = 0;
        float time = 0.0f;
        auto hash = 0xCBF29CE484222325ULL;
        constexpr float kSettled = 0.1f;
        constexpr float kDeep = 0.01f;
        // Boat seat (YSM_SPRING_REPLAY_BOAT): how far below (negative) or above the seat the springs' bones
        // (kSegmentPoints points along each, to its tail) and tails reach from 1.5 s on (seated), and the joint; per
        // joint at the end.
        float boat_lowest = INFINITY;
        float boat_lowest_tail = INFINITY;
        size_t boat_lowest_joint = 0;
        std::vector<float> boat_end(joints.size(), INFINITY);
        // Every scene with an environment: how deep the springs' bones reach below the floor (as the native lowers
        // it) and into the blocks from 1.5 s on, and which joint; per joint at the end.
        float env_floor_deepest = 0.0f;
        float env_box_deepest = 0.0f;
        size_t env_floor_joint = 0;
        size_t env_box_joint = 0;
        float env_effective = env_floor;
        std::vector<float> env_end(joints.size(), 0.0f);
        for (size_t i = 0; i < steps.size(); ++i) {
            const auto& step = steps[i];
            auto frame = Frame(step.seconds);
            glm_rotate_make(frame.motion, -step.turn, vec3{0.0f, 1.0f, 0.0f});
            vec3 shift{0.0f, -step.up, step.forward};
            glm_translate(frame.motion, shift);
            if (sit != 0.0f || boat || prone) {
                glm_mat4_identity(frame.motion);
            }
            if (seat_floor && std::isfinite(env_floor) && time >= 0.5f) {
                frame.floor = true;
                frame.floor_height = env_floor;
                frame.box_count = static_cast<uint32_t>(env_boxes.size());
                std::copy(env_boxes.begin(), env_boxes.end(), frame.boxes.begin());
            }
            const auto share = std::clamp((time - 0.5f) / 0.3f, 0.0f, 1.0f);
            for (auto* side : {&harness, &animated}) {
                if (boat) {
                    pose_boat(*side, share, boat_drop);
                } else if (prone) {
                    pose_prone(*side, share, prone_drop);
                } else if (left_leg < model.bones.size() && right_leg < model.bones.size()) {
                    const auto seated = sit * share;
                    side->Attribute(left_leg).rotation[0] = sit != 0.0f ? seated : step.swing;
                    side->Attribute(right_leg).rotation[0] = sit != 0.0f ? seated : -step.swing;
                    if (sit != 0.0f && left_knee < model.bones.size() && right_knee < model.bones.size()) {
                        side->Attribute(left_knee).rotation[0] = -seated;
                        side->Attribute(right_knee).rotation[0] = -seated;
                    }
                }
                if (slab_drop != 0.0f && all_body < model.bones.size()) {
                    side->Attribute(all_body).position[1] = -slab_drop * share;
                }
                if (look_bone < model.bones.size() && (look != 0.0f || nod != 0.0f)) {
                    side->Attribute(look_bone).rotation[0] = pitch_at(time);
                }
            }
            stats.island_seconds = 0.0;
            stats.island_setup_seconds = 0.0;
            const auto start = std::chrono::steady_clock::now();
            ASSERT_TRUE(harness.Step(&frame));
            extract_ms.push_back(
                std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - start)
                    .count());
            island_ms.push_back(stats.island_seconds * 1000.0);
            setup_ms.push_back(stats.island_setup_seconds * 1000.0);
            ASSERT_TRUE(animated.Step(&frame));
            hash = harness.PoseHash(hash);
            time += step.seconds;
            const auto poses = harness.PoseView().bone_poses;
            const auto animated_poses = animated.PoseView().bone_poses;
            if (pose_dump != nullptr) {
                std::fwrite(&time, sizeof(time), 1, pose_dump);
                for (size_t bone = 0; bone < sorted.size(); ++bone) {
                    std::fwrite(&poses[bone].pose[0][0], sizeof(float), 16, pose_dump);
                    std::fwrite(&animated_poses[bone].pose[0][0], sizeof(float), 16, pose_dump);
                }
            }
            if (std::isfinite(env_floor)) {
                env_effective = env_floor;
                for (const auto& capsule : springs.body) {
                    env_effective = std::min({env_effective, Transform(poses[capsule.bone].pose, capsule.head)[1],
                                              Transform(poses[capsule.bone].pose, capsule.tail)[1]});
                }
                for (size_t index = 0; index < joints.size(); ++index) {
                    const auto& joint = joints[index];
                    const auto& pivot = bones[joint.bone].pivot;
                    const auto head =
                        Transform(poses[joint.bone].pose, {pivot[0] / 16.0f, pivot[1] / 16.0f, pivot[2] / 16.0f});
                    const auto tail = Transform(poses[joint.bone].pose, joint.tail);
                    auto below = 0.0f;
                    auto inside = 0.0f;
                    for (int k = 1; k <= kSegmentPoints; ++k) {
                        const auto t = static_cast<float>(k) / static_cast<float>(kSegmentPoints);
                        const Vec3 point{head[0] + (tail[0] - head[0]) * t, head[1] + (tail[1] - head[1]) * t,
                                         head[2] + (tail[2] - head[2]) * t};
                        below = std::max(below, env_effective - point[1]);
                        for (const auto& box : env_boxes) {
                            auto depth = INFINITY;
                            for (int axis = 0; axis < 3; ++axis) {
                                depth = std::min(depth, box.axes[axis][axis] -
                                                            std::abs(point[axis] - box.center[axis]));
                            }
                            inside = std::max(inside, depth);
                        }
                    }
                    if (time >= 1.5f && below > env_floor_deepest) {
                        env_floor_deepest = below;
                        env_floor_joint = index;
                    }
                    if (time >= 1.5f && inside > env_box_deepest) {
                        env_box_deepest = inside;
                        env_box_joint = index;
                    }
                    env_end[index] = std::max(below, inside);
                }
            }
            if (boat) {
                for (size_t index = 0; index < joints.size(); ++index) {
                    const auto& joint = joints[index];
                    const auto& pivot = bones[joint.bone].pivot;
                    const auto head =
                        Transform(poses[joint.bone].pose, {pivot[0] / 16.0f, pivot[1] / 16.0f, pivot[2] / 16.0f});
                    const auto tail = Transform(poses[joint.bone].pose, joint.tail);
                    auto lowest = tail[1];
                    for (int k = 1; k < kSegmentPoints; ++k) {
                        lowest = std::min(lowest, head[1] + (tail[1] - head[1]) * static_cast<float>(k) /
                                                                static_cast<float>(kSegmentPoints));
                    }
                    if (time >= 1.5f) {
                        if (lowest - kBoatSeat < boat_lowest) {
                            boat_lowest = lowest - kBoatSeat;
                            boat_lowest_joint = index;
                        }
                        boat_lowest_tail = std::min(boat_lowest_tail, tail[1] - kBoatSeat);
                    }
                    boat_end[index] = lowest - kBoatSeat;
                }
            }
            if (!springs.links.empty()) {
                const auto tail_of = [&](uint32_t joint) {
                    return Transform(poses[joints[joint].bone].pose, joints[joint].tail);
                };
                float frame_stretch = 0.0f;
                for (const auto& link : springs.links) {
                    if (!(link.rest > 0.0f)) {
                        continue;
                    }
                    const auto a = tail_of(link.a);
                    auto b = tail_of(link.b);
                    if (link.c != UINT32_MAX) {
                        const auto c = tail_of(link.c);
                        for (int axis = 0; axis < 3; ++axis) {
                            b[axis] += (c[axis] - b[axis]) * link.share;
                        }
                    }
                    frame_stretch = std::max(
                        frame_stretch,
                        std::hypot(a[0] - b[0], a[1] - b[1], a[2] - b[2]) / link.rest - 1.0f);
                }
                link_stretch = std::max(link_stretch, frame_stretch);
                link_stretch_sum += frame_stretch;
            }
            if (!back.empty()) {
                const auto upper = baked_of[upper_bone];
                const auto& pivot = bones[upper].pivot;
                const Vec3 rest{pivot[0] / 16.0f, pivot[1] / 16.0f, pivot[2] / 16.0f};
                const auto origin = Transform(poses[upper].pose, rest);
                const auto behind = Transform(poses[upper].pose, {rest[0], rest[1], rest[2] + 1.0f});
                const Vec3 normal{behind[0] - origin[0], behind[1] - origin[1],
                                  behind[2] - origin[2]};
                const auto length = std::hypot(normal[0], normal[1], normal[2]);
                size_t in_front = 0;
                size_t target_in_front = 0;
                double trailing = 0.0;
                for (size_t at = 0; at < back.size(); ++at) {
                    const auto index = back[at];
                    const auto tail = Transform(poses[joints[index].bone].pose, joints[index].tail);
                    const auto depth = ((origin[0] - tail[0]) * normal[0] +
                                        (origin[1] - tail[1]) * normal[1] +
                                        (origin[2] - tail[2]) * normal[2]) /
                                       length;
                    if (depth > 0.0f) {
                        ++in_front;
                        back_deep += depth > kDeep ? 1 : 0;
                        if (depth > back_deepest) {
                            back_deepest = depth;
                            back_worst = index;
                        }
                        ++back_joint_frames[at];
                        back_joint_deepest[at] = std::max(back_joint_deepest[at], depth);
                    }
                    const auto rest_tail =
                        Transform(animated_poses[joints[index].bone].pose, joints[index].tail);
                    const auto target_depth = ((origin[0] - rest_tail[0]) * normal[0] +
                                               (origin[1] - rest_tail[1]) * normal[1] +
                                               (origin[2] - rest_tail[2]) * normal[2]) /
                                              length;
                    if (target_depth > 0.0f) {
                        ++target_in_front;
                        back_target_deep += target_depth > kDeep ? 1 : 0;
                        back_target_deepest = std::max(back_target_deepest, target_depth);
                    }
                    const Vec3 moved{tail[0] - rest_tail[0], tail[1] - rest_tail[1],
                                     tail[2] - rest_tail[2]};
                    const auto distance = std::hypot(moved[0], moved[1], moved[2]);
                    back_peak = std::max(back_peak, distance);
                    back_moved += distance;
                    trailing += (moved[0] * normal[0] + moved[1] * normal[1] + moved[2] * normal[2]) /
                                length;
                }
                back_frames += in_front != 0 ? 1 : 0;
                back_in_front += in_front;
                back_target_frames += target_in_front != 0 ? 1 : 0;
                if (time > 4.0f && time <= 5.0f) {
                    back_trailing += trailing / back.size();
                    ++back_trailing_frames;
                }
            }
            {
                const auto posed = [&](uint32_t bone) -> const mat4& { return poses[bone].pose; };
                const auto animated_posed = [&](uint32_t bone) -> const mat4& {
                    return animated_poses[bone].pose;
                };
                std::array<float, 3> excess{};
                for (size_t index = 0; index < joints.size(); ++index) {
                    const auto& joint = joints[index];
                    const auto tail = Transform(poses[joint.bone].pose, joint.tail);
                    const auto rest = Transform(animated_poses[joint.bone].pose, joint.tail);
                    for (size_t c = 0; c < springs.body.size(); ++c) {
                        const auto& capsule = springs.body[c];
                        if (capsule_part[c] < 0 ||
                            (capsule.bone >= joint.bone && capsule.bone < bones[joint.bone].subtree_end)) {
                            continue;
                        }
                        const auto depth =
                            capsule_depth(capsule, poses[capsule.bone].pose, tail) -
                            std::max(capsule_depth(capsule, animated_poses[capsule.bone].pose, rest), 0.0f);
                        excess[capsule_part[c]] = std::max(excess[capsule_part[c]], depth);
                    }
                }
                for (int part = 0; part < 3; ++part) {
                    body_frames[part] += excess[part] > kDeep ? 1 : 0;
                    body_deepest[part] = std::max(body_deepest[part], excess[part]);
                }
                size_t between = 0;
                for (const auto index : strands) {
                    between += between_legs(posed, Transform(poses[joints[index].bone].pose,
                                                             joints[index].tail))
                                   ? 1
                                   : 0;
                }
                between_frames += between != 0 ? 1 : 0;
                between_joint_frames += between;
                float inside = 0.0f;
                for (const auto& check : thigh_checks) {
                    const auto excess =
                        thigh_depth(posed, check.joint, check.capsule) - std::max(check.rest, 0.0f);
                    inside_joint_frames += excess > kInside ? 1 : 0;
                    inside = std::max(inside, excess);
                }
                inside_frames += inside > kInside ? 1 : 0;
                inside_deep_frames += inside > kDeep ? 1 : 0;
                inside_deepest = std::max(inside_deepest, inside);
                if (!hair.empty()) {
                    Vec3 centre, up, forward, side, rest_centre, rest_up, rest_forward, rest_side;
                    head_frame(posed, centre, up, forward, side);
                    head_frame(animated_posed, rest_centre, rest_up, rest_forward, rest_side);
                    const auto radius = springs.body[head_capsule].radius;
                    size_t over = 0;
                    size_t face = 0;
                    for (const auto index : hair) {
                        const auto tail = Transform(poses[joints[index].bone].pose, joints[index].tail);
                        const auto rest =
                            Transform(animated_poses[joints[index].bone].pose, joints[index].tail);
                        const Vec3 offset{tail[0] - centre[0], tail[1] - centre[1], tail[2] - centre[2]};
                        const Vec3 rest_offset{rest[0] - rest_centre[0], rest[1] - rest_centre[1],
                                               rest[2] - rest_centre[2]};
                        if (dot(rest_offset, rest_up) < 0.0f && dot(offset, up) > radius) {
                            ++over;
                            over_highest = std::max(over_highest, dot(offset, up) - radius);
                        }
                        if (in_face_box(offset, up, forward, side, radius) &&
                            !in_face_box(rest_offset, rest_up, rest_forward, rest_side, radius)) {
                            ++face;
                        }
                    }
                    over_frames += over != 0 ? 1 : 0;
                    over_joint_frames += over;
                    face_frames += face != 0 ? 1 : 0;
                    face_joint_frames += face;
                }
            }
            std::vector<Vec3> heads(joints.size());
            std::vector<Vec3> tails(joints.size());
            float fastest = 0.0f;
            for (const auto index : tagged) {
                const auto& joint = joints[index];
                const auto& pivot = bones[joint.bone].pivot;
                heads[index] = Transform(poses[joint.bone].pose,
                                         {pivot[0] / 16.0f, pivot[1] / 16.0f, pivot[2] / 16.0f});
                tails[index] = Transform(poses[joint.bone].pose, joint.tail);
                const auto rest = Transform(animated_poses[joint.bone].pose, joint.tail);
                peak = std::max(peak, std::hypot(tails[index][0] - rest[0],
                                                 tails[index][1] - rest[1],
                                                 tails[index][2] - rest[2]));
                if (i > 0) {
                    fastest = std::max(fastest, std::hypot(tails[index][0] - previous[index][0],
                                                           tails[index][1] - previous[index][1],
                                                           tails[index][2] - previous[index][2]) /
                                                    step.seconds);
                }
                previous[index] = tails[index];
            }
            bool crossing = false;
            bool deep = false;
            for (size_t k = 0; k < pairs.size(); ++k) {
                const auto& pair = pairs[k];
                const auto distance = SegmentDistance(heads[pair.a], tails[pair.a],
                                                      heads[pair.b], tails[pair.b]);
                if (distance < pair.distance - 1e-4f) {
                    crossing = true;
                    deep = deep || pair.distance - distance > kDeep;
                    deepest = std::max(deepest, pair.distance - distance);
                    ++crossing_pairs;
                    ++pair_frames[k];
                }
            }
            crossing_frames += crossing ? 1 : 0;
            deep_frames += deep ? 1 : 0;
            if (time > 7.15f && time <= 7.25f) {
                stop_residual = std::max(stop_residual, fastest);
            }
            if (time > kEnd - 0.1f) {
                landing_residual = std::max(landing_residual, fastest);
            }
            // Settled: the fastest tail stays slow from then until the next event.
            const auto settle = [&](float event, float until, float& settled) {
                if (time <= event || time > until) {
                    return;
                }
                if (fastest >= kSettled) {
                    settled = -1.0f;
                } else if (settled < 0.0f) {
                    settled = time - event;
                }
            };
            settle(kStop, 7.25f, stop_settled);
            settle(kLanding, kEnd, landing_settled);
            float all_fastest = 0.0f;
            uint32_t all_which = 0;
            for (uint32_t index = 0; index < joints.size(); ++index) {
                const auto tail = Transform(poses[joints[index].bone].pose, joints[index].tail);
                const auto speed = std::hypot(tail[0] - all_previous[index][0],
                                              tail[1] - all_previous[index][1],
                                              tail[2] - all_previous[index][2]) /
                                   step.seconds;
                if (i > 0 && speed > all_fastest) {
                    all_fastest = speed;
                    all_which = index;
                }
                all_previous[index] = tail;
            }
            if (time > 7.15f && time <= 7.25f && all_fastest > all_stop_residual) {
                all_stop_residual = all_fastest;
                all_stop_joint = all_which;
            }
            if (time > kEnd - 0.1f && all_fastest > all_landing_residual) {
                all_landing_residual = all_fastest;
                all_landing_joint = all_which;
            }
            const auto settle_all = [&](float event, float until, float& settled) {
                if (time <= event || time > until) {
                    return;
                }
                if (all_fastest >= kSettled) {
                    settled = -1.0f;
                } else if (settled < 0.0f) {
                    settled = time - event;
                }
            };
            settle_all(kStop, 7.25f, all_stop_settled);
            settle_all(kLanding, kEnd, all_landing_settled);
        }
        if (pose_dump != nullptr) {
            std::fclose(pose_dump);
        }
        uint32_t switches = 0;
        uint32_t flips = 0;
        uint32_t contact_steps = 0;
        float max_push = 0.0f;
        float max_speed = 0.0f;
        for (const auto index : tagged) {
            const auto& joint = stats.joints[index];
            switches += joint.switches;
            flips += joint.flips;
            contact_steps += joint.contact_steps;
            max_push = std::max(max_push, joint.max_push);
            max_speed = std::max(max_speed, joint.max_speed);
        }
        const auto percentile = [](std::vector<double> values, double share) {
            std::sort(values.begin(), values.end());
            return values[std::min(values.size() - 1,
                                   static_cast<size_t>(share * values.size()))];
        };
        std::printf(
            "%5.0f fps%s: crossing frames %.1f%% (%zu/%zu; deeper than 1 cm %.1f%%), %.1f "
            "crossing pairs per frame, deepest %.2f cm; switches %u, normal flips %u, contact "
            "steps %u, max push %.2f cm, max speed %.2f blocks/s; settled %.2f s after the stop "
            "(fastest tail at its end %.3f blocks/s), %.2f s after the landing (%.3f); peak "
            "displacement %.2f cm; extraction P50 %.3f ms P95 %.3f ms; island P50 %.3f ms P95 "
            "%.3f ms; pose hash %016llx\n",
            run.rate, run.hitch ? " + 100 ms hitch" : "",
            100.0 * crossing_frames / steps.size(), crossing_frames, steps.size(),
            100.0 * deep_frames / steps.size(),
            static_cast<double>(crossing_pairs) / steps.size(), 100.0f * deepest, switches,
            flips, contact_steps, 100.0f * max_push, max_speed, stop_settled, stop_residual,
            landing_settled, landing_residual, 100.0f * peak, percentile(extract_ms, 0.5),
            percentile(extract_ms, 0.95), percentile(island_ms, 0.5),
            percentile(island_ms, 0.95), static_cast<unsigned long long>(hash));
        if (boat) {
            // The posed legs above the seat, the floor the springs met (the seat, lowered to the body proxy's
            // lowest axis point as the native lowers it), and how far below the seat the springs reached.
            const auto above_seat = [&](size_t bone) {
                if (bone >= model.bones.size()) {
                    return NAN;
                }
                const auto& pivot = model.bones[bone].pivot;
                return harness.Posed(bone, {pivot[0] / 16.0f, pivot[1] / 16.0f, pivot[2] / 16.0f})[1] - kBoatSeat;
            };
            const auto final_poses = harness.PoseView().bone_poses;
            auto body_lowest = INFINITY;
            for (const auto& capsule : springs.body) {
                body_lowest = std::min({body_lowest, Transform(final_poses[capsule.bone].pose, capsule.head)[1],
                                        Transform(final_poses[capsule.bone].pose, capsule.tail)[1]});
            }
            size_t below = 0;
            std::vector<size_t> by_height(joints.size());
            std::iota(by_height.begin(), by_height.end(), size_t{0});
            std::sort(by_height.begin(), by_height.end(),
                      [&](size_t a, size_t b) { return boat_end[a] < boat_end[b]; });
            for (const auto height : boat_end) {
                below += height < 0.0f ? 1 : 0;
            }
            std::printf("  boat seat: hips %+.3f, knees %+.3f, ankles %+.3f above the seat; floor %s at %+.3f; "
                        "springs' lowest bone point from 1.5 s %+.3f (%s), lowest tail %+.3f; at the end %zu of "
                        "%zu joints below the seat, lowest %+.3f\n",
                        above_seat(left_leg), above_seat(left_knee), above_seat(bone_named("LeftFoot")),
                        seat_floor ? "on" : "off", std::min(kBoatSeat, body_lowest) - kBoatSeat, boat_lowest,
                        model.bones[original_of(joints[boat_lowest_joint].bone)].name.c_str(), boat_lowest_tail,
                        below, joints.size(), boat_end.empty() ? 0.0f : boat_end[by_height[0]]);
            for (size_t k = 0; k < std::min<size_t>(6, by_height.size()); ++k) {
                std::printf("    %s %+.3f\n", model.bones[original_of(joints[by_height[k]].bone)].name.c_str(),
                            boat_end[by_height[k]]);
            }
        }
        if (std::isfinite(env_floor)) {
            size_t deep = 0;
            float deepest_end = 0.0f;
            for (const auto depth : env_end) {
                deep += depth > 0.001f ? 1 : 0;
                deepest_end = std::max(deepest_end, depth);
            }
            std::printf("  environment (%s): floor %+.3f (lowered to the body %+.3f), %zu blocks; from 1.5 s deepest "
                        "below the floor %.3f (%s), into the blocks %.3f (%s); at the end %zu of %zu joints deeper "
                        "than 1 mm, deepest %.3f\n",
                        seat_floor ? "passed" : "not passed", env_floor, env_effective, env_boxes.size(),
                        env_floor_deepest, model.bones[original_of(joints[env_floor_joint].bone)].name.c_str(),
                        env_box_deepest, model.bones[original_of(joints[env_box_joint].bone)].name.c_str(), deep,
                        joints.size(), deepest_end);
        }
        // The same statistics over every joint by name (hair, veil, head
        // flowers), not only the hip rule's: upper hair and veil included.
        struct NameGroup {
            const char* label;
            size_t joints = 0;
            uint32_t switches = 0;
            uint32_t flips = 0;
            uint32_t contact_steps = 0;
            float max_push = 0.0f;
            float max_speed = 0.0f;
        };
        std::array<NameGroup, 4> name_groups{
            {{"hair"}, {"veil (头纱/頭紗)"}, {"头花"}, {"all"}}};
        for (size_t index = 0; index < joints.size(); ++index) {
            const auto& name = model.bones[original_of(joints[index].bone)].name;
            std::string lower = name;
            for (auto& c : lower) {
                c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
            }
            const std::array<bool, 4> member{
                lower.find("hair") != std::string::npos,
                name.find("头纱") != std::string::npos || name.find("頭紗") != std::string::npos,
                name.find("头花") != std::string::npos, true};
            const auto& joint = stats.joints[index];
            for (size_t k = 0; k < name_groups.size(); ++k) {
                if (!member[k]) {
                    continue;
                }
                auto& group = name_groups[k];
                ++group.joints;
                group.switches += joint.switches;
                group.flips += joint.flips;
                group.contact_steps += joint.contact_steps;
                group.max_push = std::max(group.max_push, joint.max_push);
                group.max_speed = std::max(group.max_speed, joint.max_speed);
            }
        }
        for (size_t k = 0; k < name_groups.size(); ++k) {
            const auto& group = name_groups[k];
            std::printf("%s%s %zu joints: %u switches, %u flips, %u contact steps, max push %.2f "
                        "cm, max speed %.2f blocks/s%s",
                        k == 0 ? "  " : "", group.label, group.joints, group.switches,
                        group.flips, group.contact_steps, 100.0f * group.max_push,
                        group.max_speed, k + 1 < name_groups.size() ? "; " : "\n");
        }
        std::printf("  every joint: settled %.2f s after the stop (fastest tail at its end %.3f "
                    "blocks/s, %s), %.2f s after the landing (%.3f, %s)\n",
                    all_stop_settled, all_stop_residual,
                    model.bones[original_of(joints[all_stop_joint].bone)].name.c_str(),
                    all_landing_settled, all_landing_residual,
                    model.bones[original_of(joints[all_landing_joint].bone)].name.c_str());
        const auto share = [&](size_t frames) { return 100.0 * frames / steps.size(); };
        std::printf("  body proxy, a tail deeper than its animated one by more than 1 cm: legs %.1f%% of "
                    "frames (deepest %.2f cm), torso %.1f%% (%.2f cm), head %.1f%% (%.2f cm); %zu "
                    "strands below the hips between the legs in %.1f%% of frames (%zu joint-frames); "
                    "%zu head joints over the head in %.1f%% of frames (%zu joint-frames, %.2f cm "
                    "above it), in front of the face in %.1f%% (%zu joint-frames)\n",
                    share(body_frames[kLegs]), 100.0f * body_deepest[kLegs], share(body_frames[kTorso]),
                    100.0f * body_deepest[kTorso], share(body_frames[kHead]),
                    100.0f * body_deepest[kHead], strands.size(), share(between_frames),
                    between_joint_frames, hair.size(), share(over_frames), over_joint_frames,
                    100.0f * over_highest, share(face_frames), face_joint_frames);
        std::printf("  inside a thigh, %zu bones below the hips by a thigh capsule, deeper than at rest: by "
                    "more than 2 mm in %.1f%% of frames, by more than 1 cm in %.1f%% (%zu joint-frames), "
                    "deepest %.2f cm\n",
                    thigh_checks.size(), share(inside_frames), share(inside_deep_frames),
                    inside_joint_frames, 100.0f * inside_deepest);
        if (!back.empty()) {
            NameGroup group{"back chains"};
            for (const auto index : back) {
                const auto& joint = stats.joints[index];
                group.switches += joint.switches;
                group.flips += joint.flips;
                group.contact_steps += joint.contact_steps;
                group.max_push = std::max(group.max_push, joint.max_push);
                group.max_speed = std::max(group.max_speed, joint.max_speed);
            }
            std::printf("  %s %zu joints: a tail in front of the torso frontal plane in %zu frames "
                        "(%.1f%%), %zu joint-frames (%.2f%%; deeper than 1 cm %zu), deepest %.2f "
                        "cm; tails off their animated place by up to %.2f cm, %.2f cm on average, "
                        "trailing %.2f cm in the run; %u switches, %u flips, %u contact steps, max "
                        "push %.2f cm, max speed %.2f blocks/s\n",
                        group.label, back.size(), back_frames, 100.0 * back_frames / steps.size(),
                        back_in_front, 100.0 * back_in_front / (back.size() * steps.size()), back_deep,
                        100.0f * back_deepest, 100.0f * back_peak,
                        100.0 * back_moved / (back.size() * steps.size()),
                        back_trailing_frames == 0 ? 0.0 : 100.0 * back_trailing / back_trailing_frames,
                        group.switches, group.flips, group.contact_steps, 100.0f * group.max_push,
                        group.max_speed);
            std::printf("  %s animated (the springs' target): a tail in front of the torso frontal plane in %zu "
                        "frames (%.1f%%), deeper than 1 cm %zu joint-frames, deepest %.2f cm; farthest in front: "
                        "%s\n",
                        group.label, back_target_frames, 100.0 * back_target_frames / steps.size(),
                        back_target_deep, 100.0f * back_target_deepest,
                        back_worst < joints.size()
                            ? model.bones[original_of(joints[back_worst].bone)].name.c_str()
                            : "-");
        }
        if (!springs.links.empty()) {
            std::printf("  lateral links: %zu, max stretch %.1f%% (each frame's largest %.1f%% on "
                        "average)\n",
                        springs.links.size(), 100.0f * link_stretch,
                        100.0 * link_stretch_sum / steps.size());
        }
        if (stats.island_candidates != 0) {
            const auto per_extraction = [&](double seconds) {
                return 1000.0 * seconds / static_cast<double>(steps.size());
            };
            std::printf("        island: setup P50 %.3f ms per extraction, %.1f segment pairs "
                        "and %.1f colliders near each other per step, %.1f contacts per "
                        "substep; mean ms per extraction: constraints %.3f, colliders %.3f, "
                        "pairs %.3f, velocity %.3f\n",
                        percentile(setup_ms, 0.5),
                        static_cast<double>(stats.island_candidates) / stats.steps,
                        static_cast<double>(stats.island_colliders) / stats.steps,
                        static_cast<double>(stats.island_contacts) / (4.0 * stats.steps),
                        per_extraction(stats.island_phase_seconds[0]),
                        per_extraction(stats.island_phase_seconds[1]),
                        per_extraction(stats.island_phase_seconds[2]),
                        per_extraction(stats.island_phase_seconds[3]));
            std::printf("        island residual: deepest %.2f cm in a capsule after a step's "
                        "projections, %.3f tails deeper than 1 mm per step\n",
                        100.0f * stats.island_residual,
                        static_cast<double>(stats.island_residual_tails) / stats.steps);
        }
        if (run.rate == 60.0f && !run.hitch) {
            // The pairs that crossed in most frames.
            std::vector<size_t> by_frames(pairs.size());
            for (size_t k = 0; k < pairs.size(); ++k) {
                by_frames[k] = k;
            }
            std::sort(by_frames.begin(), by_frames.end(),
                      [&](size_t a, size_t b) { return pair_frames[a] > pair_frames[b]; });
            for (size_t k = 0; k < std::min<size_t>(6, by_frames.size()); ++k) {
                const auto& pair = pairs[by_frames[k]];
                if (pair_frames[by_frames[k]] == 0) {
                    break;
                }
                std::printf("  crossing %s / %s (may come %.2f cm close): %u frames\n",
                            model.bones[original_of(joints[pair.a].bone)].name.c_str(),
                            model.bones[original_of(joints[pair.b].bone)].name.c_str(),
                            100.0f * pair.distance, pair_frames[by_frames[k]]);
            }
            // The joints whose contacts switched most, and what they touched.
            const auto touched = [&](uint32_t code) -> std::string {
                if (code == gfx::renderer::SpringStats::kNone) {
                    return "-";
                }
                if ((code & gfx::renderer::SpringStats::kIsland) != 0) {
                    return "segment " +
                           model.bones[original_of(
                                           joints[code & ~gfx::renderer::SpringStats::kIsland].bone)]
                               .name;
                }
                if ((code & gfx::renderer::SpringStats::kBackstop) != 0) {
                    return "backstop " +
                           std::to_string(code & ~gfx::renderer::SpringStats::kBackstop);
                }
                if (code == gfx::renderer::SpringStats::kFloor) {
                    return "floor";
                }
                if ((code & ~0xFFFu) == gfx::renderer::SpringStats::kBox) {
                    return "block " + std::to_string(code & 0xFFFu);
                }
                if (code >= springs.colliders.size()) {
                    return "?";
                }
                const auto& collider = springs.colliders[code];
                return (collider.type == gfx::bake::SpringColliderType::kPlane ? "plane on "
                                                                               : "collider on ") +
                       model.bones[original_of(collider.bone)].name;
            };
            auto pushed = tagged;
            std::sort(pushed.begin(), pushed.end(), [&](size_t a, size_t b) {
                return stats.joints[a].max_push > stats.joints[b].max_push;
            });
            for (size_t k = 0; k < std::min<size_t>(4, pushed.size()); ++k) {
                const auto& joint = stats.joints[pushed[k]];
                std::printf("  %s: pushed up to %.2f cm in a step, up to %.2f blocks/s; latest "
                            "contact: %s\n",
                            model.bones[original_of(joints[pushed[k]].bone)].name.c_str(),
                            100.0f * joint.max_push, joint.max_speed,
                            touched(joint.last_collider).c_str());
            }
            auto order = tagged;
            std::sort(order.begin(), order.end(), [&](size_t a, size_t b) {
                return stats.joints[a].switches > stats.joints[b].switches;
            });
            for (size_t k = 0; k < std::min<size_t>(8, order.size()); ++k) {
                const auto& joint = stats.joints[order[k]];
                if (joint.switches == 0) {
                    break;
                }
                const auto what = touched(joint.switch_collider);
                std::printf("  %s: %u switches, %u flips, %u contact steps; latest switch: %s\n",
                            model.bones[original_of(joints[order[k]].bone)].name.c_str(),
                            joint.switches, joint.flips, joint.contact_steps, what.c_str());
            }
            // The same for the back chains, with what they touched last.
            auto back_order = back;
            std::sort(back_order.begin(), back_order.end(), [&](size_t a, size_t b) {
                return stats.joints[a].switches > stats.joints[b].switches;
            });
            for (size_t k = 0; k < std::min<size_t>(4, back_order.size()); ++k) {
                const auto& joint = stats.joints[back_order[k]];
                if (joint.switches == 0) {
                    break;
                }
                std::printf("  back %s: %u switches, %u flips, %u contact steps; latest switch: %s, "
                            "latest contact: %s\n",
                            model.bones[original_of(joints[back_order[k]].bone)].name.c_str(),
                            joint.switches, joint.flips, joint.contact_steps,
                            touched(joint.switch_collider).c_str(),
                            touched(joint.last_collider).c_str());
            }
            if (back_worst < joints.size()) {
                const auto& joint = stats.joints[back_worst];
                std::printf("  back farthest in front %s: %u switches, %u flips, %u contact steps, max push "
                            "%.2f cm; latest switch: %s, latest contact: %s\n",
                            model.bones[original_of(joints[back_worst].bone)].name.c_str(), joint.switches,
                            joint.flips, joint.contact_steps, 100.0f * joint.max_push,
                            touched(joint.switch_collider).c_str(), touched(joint.last_collider).c_str());
            }
            // The back joints in front in most frames, what their chains
            // collide with (o capsule, p plane, i inside), and their latest contact.
            std::vector<size_t> by_front(back.size());
            std::iota(by_front.begin(), by_front.end(), size_t{0});
            std::sort(by_front.begin(), by_front.end(), [&](size_t a, size_t b) {
                return back_joint_frames[a] > back_joint_frames[b];
            });
            for (size_t k = 0; k < std::min<size_t>(6, by_front.size()); ++k) {
                const auto at = by_front[k];
                if (back_joint_frames[at] == 0) {
                    break;
                }
                const auto index = back[at];
                const auto& joint = joints[index];
                std::string kinds;
                for (auto ref = springs.chain_offsets[joint.chain];
                     ref < springs.chain_offsets[joint.chain + 1]; ++ref) {
                    const auto& collider = springs.colliders[springs.chain_colliders[ref]];
                    kinds += collider.type == gfx::bake::SpringColliderType::kPlane    ? 'p'
                             : collider.type == gfx::bake::SpringColliderType::kInside ? 'i'
                                                                                      : 'o';
                }
                std::printf("  back in front %s: %u frames, deepest %.2f cm; backstop %u, colliders %s, "
                            "cloth group %u, team %u; latest contact: %s\n",
                            model.bones[original_of(joint.bone)].name.c_str(), back_joint_frames[at],
                            100.0f * back_joint_deepest[at], joint.backstop, kinds.c_str(), joint.cloth_group,
                            joint.team, touched(stats.joints[index].last_collider).c_str());
            }
            // The fastest tails at the end of the stop and of the landing windows.
            for (const auto index : {all_stop_joint, all_landing_joint}) {
                const auto& joint = stats.joints[index];
                std::printf("  slowest to settle %s: %u switches, %u flips, %u contact steps; latest "
                            "switch: %s, latest contact: %s\n",
                            model.bones[original_of(joints[index].bone)].name.c_str(), joint.switches,
                            joint.flips, joint.contact_steps, touched(joint.switch_collider).c_str(),
                            touched(joint.last_collider).c_str());
            }
        }
    }
}

// The user's reference for a hem's deflection after a sudden stop
// (cloth_stop_response.csv of 布料动作曲线参考_鸣潮_终末地_20261125), every
// 0.1 s from the stop, normalized to 1 there: exp(-sigma t) cos(omega t), a
// swing at 1.15 Hz with damping ratio 0.41 (wuwa_light, sigma 3.261) or 0.33
// (endfield_heavy, sigma 2.542), omega 7.226.
constexpr std::array<float, 25> kWuwaStop{
    1.0f,       0.541387f,  0.065288f,  -0.211323f, -0.262825f, -0.174499f, -0.052034f,
    0.034557f,  0.064523f,  0.051862f,  0.022545f,  -0.002605f, -0.014565f, -0.014413f,
    -0.008019f, -0.001175f, 0.002905f,  0.003758f,  0.002555f,  0.000809f,  -0.000455f,
    -0.000914f, -0.000753f, -0.000339f, 2.5e-05f};
constexpr std::array<float, 25> kEndfieldStop{
    1.0f,       0.581717f,  0.075377f,  -0.262156f, -0.350333f, -0.249926f, -0.080078f,
    0.057144f,  0.114642f,  0.099012f,  0.046247f,  -0.005742f, -0.034494f, -0.036678f,
    -0.021927f, -0.003452f, 0.009171f,  0.012746f,  0.009314f,  0.00317f,   -0.001913f,
    -0.004132f, -0.003657f, -0.00177f,  0.000141f};

// A hem's normalized deflection after the stop (sampled every dt from it):
// the first swing past rest as a share of the deflection at the stop; the
// swing's frequency from its zero crossings; its damping ratio from the
// first two extremes past the stop (half a swing apart), or without a second
// one from the first swing as a released swing's overshoot (no swing past
// rest: 1); when it last leaves the 5% band (negative: still outside at the
// end); the RMS against both reference curves over the samples recorded.
struct StopResponse {
    float first = 0.0f;
    float frequency = 0.0f;
    float damping = 1.0f;
    float settle = 0.0f;
    float rms_wuwa = 0.0f;
    float rms_endfield = 0.0f;
};

StopResponse AnalyzeStop(const std::vector<float>& n, float dt) {
    constexpr float kPi = 3.14159265f;
    StopResponse out;
    std::vector<float> crossings;
    for (size_t i = 1; i < n.size(); ++i) {
        if ((n[i - 1] > 0.0f) != (n[i] > 0.0f)) {
            crossings.push_back(dt * (static_cast<float>(i - 1) + n[i - 1] / (n[i - 1] - n[i])));
        }
    }
    const auto end = dt * static_cast<float>(n.size());
    // The value farthest from rest in [from, to).
    const auto extreme = [&](float from, float to) {
        float best = 0.0f;
        for (size_t i = 0; i < n.size(); ++i) {
            const auto t = dt * static_cast<float>(i);
            if (t >= from && t < to && std::abs(n[i]) > std::abs(best)) {
                best = n[i];
            }
        }
        return best;
    };
    const auto ratio = [&](float decrement) {
        return decrement / std::sqrt(kPi * kPi + decrement * decrement);
    };
    if (!crossings.empty()) {
        const auto first = extreme(crossings[0], crossings.size() > 1 ? crossings[1] : end);
        out.first = std::max(0.0f, -first);
        if (crossings.size() > 1) {
            const auto second = extreme(crossings[1], crossings.size() > 2 ? crossings[2] : end);
            out.frequency = crossings.size() > 2 ? 1.0f / (crossings[2] - crossings[0])
                                                 : 0.5f / (crossings[1] - crossings[0]);
            if (first < 0.0f && second > 0.0f) {
                out.damping = ratio(std::max(0.0f, std::log(-first / second)));
            }
        } else if (out.first > 0.0f) {
            out.damping = ratio(-std::log(std::min(out.first, 1.0f)));
        }
    }
    out.settle = 0.0f;
    for (size_t i = n.size(); i-- > 0;) {
        if (std::abs(n[i]) > 0.05f) {
            out.settle = i + 1 == n.size()
                             ? -1.0f
                             : dt * (static_cast<float>(i) + (std::abs(n[i]) - 0.05f) /
                                                                 (std::abs(n[i]) - std::abs(n[i + 1])));
            break;
        }
    }
    const auto rms = [&](const std::array<float, 25>& curve) {
        double sum = 0.0;
        size_t count = 0;
        for (size_t k = 0; k < curve.size(); ++k) {
            const auto at = 0.1f * static_cast<float>(k) / dt;
            const auto i = static_cast<size_t>(at);
            if (i >= n.size()) {
                break;
            }
            const auto value =
                i + 1 < n.size() ? n[i] + (n[i + 1] - n[i]) * (at - static_cast<float>(i)) : n[i];
            sum += (value - curve[k]) * (value - curve[k]);
            ++count;
        }
        return count == 0 ? 0.0f : static_cast<float>(std::sqrt(sum / count));
    };
    out.rms_wuwa = rms(kWuwaStop);
    out.rms_endfield = rms(kEndfieldStop);
    return out;
}

// Hem dynamics of an imported model's cloth (YSM_SPRING_REPLAY_MODEL, as
// ReplayImportedModel) against the user's reference (kWuwaStop and
// kEndfieldStop; run cycles of 0.64 s and 0.80 s whose coat, ribbon and hair
// tails lag the body by 39-63 ms and 66-99 ms). Strands: the spring joints
// below a top joint hung from the torso (AntiClip's body segments: not the
// head or a limb; not an animal tail_*) whose lowest rest tail is below
// AllBody; the hem is the deepest joint's tail. At 60 fps the body idles,
// sprints 5.6 blocks/s along -Z for 3 s and stops dead: per strand the hem's
// offset along Z from where it hung at idle (positive trails), normalized to
// its value at the stop, gives AnalyzeStop's measures; the trailing angle is
// the chord's (top joint head to hem) angle from its idle one over the
// sprint's last 0.5 s. Then per reference cycle the body sprints with a
// lateral sway of 4 cm at the cycle and a 5 cm bounce at twice it, legs
// swinging at the cycle: the lag is how far the fundamental of the hem's
// lateral motion (in the world) trails the sway's. Medians over the strands
// that trail at least 1 cm at the stop.
TEST(SpringPhysicsTest, ReplayClothResponse) {
    const auto* path = std::getenv("YSM_SPRING_REPLAY_MODEL");
    if (path == nullptr) {
        GTEST_SKIP() << "YSM_SPRING_REPLAY_MODEL not set";
    }
    InitCpuInfo();
    model_proto::GeoModel model;
    ASSERT_TRUE(ReadReplayModel(path, model)) << path;
    SpringHarness probe(model);
    ASSERT_NE(probe.Baked(), nullptr);
    const auto& baked = *probe.Baked();
    const auto& joints = baked.Springs().joints;
    const auto& bones = baked.Bones().list;
    const auto& sorted = baked.Bones().sorted_bone_indices;
    const auto name_of = [&](uint32_t bone) -> const std::string& {
        return model.bones[sorted[bone]].name;
    };
    float hips = NAN;
    for (uint32_t bone = 0; bone < bones.size(); ++bone) {
        if (name_of(bone) == "AllBody") {
            hips = bones[bone].pivot[1] / 16.0f;
        }
    }
    ASSERT_TRUE(std::isfinite(hips)) << "no AllBody bone";
    std::vector<uint32_t> joint_of(bones.size(), UINT32_MAX);
    for (uint32_t index = 0; index < joints.size(); ++index) {
        joint_of[joints[index].bone] = index;
    }
    // Per joint, its strand's top joint and how many joints lie above it
    // (joints ascend by bone, parents first).
    std::vector<uint32_t> top(joints.size());
    std::vector<uint32_t> depth(joints.size(), 0);
    for (uint32_t index = 0; index < joints.size(); ++index) {
        top[index] = index;
        for (auto bone = bones[joints[index].bone].parent_index; bone < bones.size();
             bone = bones[bone].parent_index) {
            if (joint_of[bone] != UINT32_MAX) {
                top[index] = top[joint_of[bone]];
                depth[index] = depth[joint_of[bone]] + 1;
                break;
            }
        }
    }
    const auto torso = [&](uint32_t bone) {
        constexpr std::array<std::string_view, 6> kTorso{"AllBody", "MAllBody", "DownBody",
                                                          "UpBody",  "UpperBody", "Arm"};
        constexpr std::array<std::string_view, 15> kOther{
            "Head",      "MHead",        "AllHead",       "LeftArm",      "RightArm",
            "LeftForeArm", "RightForeArm", "LeftHand",    "RightHand",    "LeftLeg",
            "RightLeg",  "LeftLowerLeg", "RightLowerLeg", "LeftFoot",     "RightFoot"};
        for (auto at = bones[bone].parent_index; at < bones.size(); at = bones[at].parent_index) {
            const std::string_view name = name_of(at);
            if (std::ranges::find(kTorso, name) != kTorso.end()) {
                return true;
            }
            if (std::ranges::find(kOther, name) != kOther.end()) {
                return false;
            }
        }
        return false;
    };
    struct Strand {
        uint32_t top;
        uint32_t hem;
        float lowest;
    };
    std::vector<Strand> strands;
    std::vector<int32_t> slot(joints.size(), -1);
    for (uint32_t index = 0; index < joints.size(); ++index) {
        std::string name = name_of(joints[index].bone);
        for (auto& c : name) {
            c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
        }
        if (top[index] == index && torso(joints[index].bone) && name.rfind("tail_", 0) != 0) {
            slot[index] = static_cast<int32_t>(strands.size());
            strands.push_back({index, index, joints[index].tail[1]});
        }
    }
    for (uint32_t index = 0; index < joints.size(); ++index) {
        if (slot[top[index]] < 0) {
            continue;
        }
        auto& strand = strands[slot[top[index]]];
        strand.lowest = std::min(strand.lowest, joints[index].tail[1]);
        if (depth[index] > depth[strand.hem] ||
            (depth[index] == depth[strand.hem] &&
             joints[index].tail[1] < joints[strand.hem].tail[1])) {
            strand.hem = index;
        }
    }
    std::erase_if(strands, [&](const Strand& strand) { return !(strand.lowest < hips); });
    ASSERT_FALSE(strands.empty()) << "no strand hangs below the hips";
    const auto hem_of = [&](const SpringHarness& harness, const Strand& strand) {
        const auto& joint = joints[strand.hem];
        return Transform(harness.PoseView().bone_poses[joint.bone].pose, joint.tail);
    };
    const auto head_of = [&](const SpringHarness& harness, const Strand& strand) {
        const auto& joint = joints[strand.top];
        const auto& pivot = bones[joint.bone].pivot;
        return Transform(harness.PoseView().bone_poses[joint.bone].pose,
                         {pivot[0] / 16.0f, pivot[1] / 16.0f, pivot[2] / 16.0f});
    };
    const auto median = [](std::vector<float> values) {
        if (values.empty()) {
            return NAN;
        }
        std::sort(values.begin(), values.end());
        return values[values.size() / 2];
    };
    const auto add = [](const Vec3& a, const Vec3& b) {
        return Vec3{a[0] + b[0], a[1] + b[1], a[2] + b[2]};
    };
    const auto dot = [](const Vec3& a, const Vec3& b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    };
    std::size_t left_leg = model.bones.size();
    std::size_t right_leg = model.bones.size();
    for (size_t index = 0; index < model.bones.size(); ++index) {
        left_leg = model.bones[index].name == "LeftLeg" ? index : left_leg;
        right_leg = model.bones[index].name == "RightLeg" ? index : right_leg;
    }
    // The analysis of the reference itself (exp(-sigma t) cos(omega t) every
    // 1/60 s), as a check of the measures.
    for (const auto& [name, sigma] :
         {std::pair{"wuwa_light", 3.261f}, std::pair{"endfield_heavy", 2.542f}}) {
        std::vector<float> reference;
        for (int i = 0; i <= 144; ++i) {
            const auto t = static_cast<float>(i) / 60.0f;
            reference.push_back(std::exp(-sigma * t) * std::cos(7.226f * t));
        }
        const auto response = AnalyzeStop(reference, 1.0f / 60.0f);
        std::printf("reference %s: first swing past rest %.2f, %.2f Hz, damping ratio %.2f, "
                    "settles within 5%% after %.2f s, RMS vs wuwa_light %.3f, vs endfield_heavy "
                    "%.3f\n",
                    name, response.first, response.frequency, response.damping, response.settle,
                    response.rms_wuwa, response.rms_endfield);
    }
    std::printf("cloth response %s: %zu strands hung from the torso below the hips\n", path,
                strands.size());
    const auto* csv = std::getenv("YSM_CLOTH_RESPONSE_CSV");
    struct Run {
        int rate;
        bool hitch;
    };
    for (const auto run : {Run{30, false}, Run{60, false}, Run{120, false}, Run{60, true}}) {
        const auto rate = run.rate;
        const auto step = 1.0f / static_cast<float>(rate);
        // Frames: idle 1.5 s (its last 0.25 s give the hanging pose), the
        // sprint 3 s (its last 0.5 s measured; with a hitch its frame at 1 s
        // takes 100 ms), then 2.4 s after the stop.
        const int idle_frames = rate * 3 / 2;
        const int rest_frames = rate / 4;
        const int trail_frames = rate / 2;
        const int after_frames = rate * 12 / 5;
        const int hitch_frame = run.hitch ? idle_frames + rate : -1;
        const int stop_frame = idle_frames + (run.hitch ? 3 * rate - rate / 10 + 1 : 3 * rate);
        SpringHarness harness(model);
        std::vector<Vec3> rest(strands.size(), Vec3{});
        std::vector<Vec3> rest_chord(strands.size(), Vec3{});
        std::vector<float> trail_angle(strands.size(), 0.0f);
        std::vector<float> trail_offset(strands.size(), 0.0f);
        std::vector<std::vector<float>> offsets(strands.size());
        // After the stop: every joint's tail, the latest time one moved 0.1
        // blocks/s or faster, and the fastest in the last frame.
        std::vector<Vec3> previous(joints.size());
        float moving_until = 0.0f;
        float residual = 0.0f;
        uint32_t residual_joint = 0;
        float time = 0.0f;
        for (int i = 0; i < stop_frame + after_frames; ++i) {
            const auto seconds = i == hitch_frame ? 0.1f : step;
            const bool sprinting = i >= idle_frames && i < stop_frame;
            const auto ramp = std::min(
                (time + 0.5f * seconds - static_cast<float>(idle_frames) * step) / 0.15f, 1.0f);
            auto frame = Frame(seconds);
            vec3 shift{0.0f, 0.0f, sprinting ? 5.6f * ramp * seconds : 0.0f};
            glm_translate_make(frame.motion, shift);
            ASSERT_TRUE(harness.Step(&frame));
            time += seconds;
            const bool resting = i >= idle_frames - rest_frames && i < idle_frames;
            const bool trailing = i >= stop_frame - trail_frames && i < stop_frame;
            for (size_t s = 0; s < strands.size(); ++s) {
                const auto hem = hem_of(harness, strands[s]);
                const auto head = head_of(harness, strands[s]);
                const Vec3 chord{hem[0] - head[0], hem[1] - head[1], hem[2] - head[2]};
                if (resting) {
                    rest[s] = add(rest[s], hem);
                    rest_chord[s] = add(rest_chord[s], chord);
                }
                if (i + 1 == idle_frames) {
                    const auto share = 1.0f / static_cast<float>(rest_frames);
                    rest[s] = {rest[s][0] * share, rest[s][1] * share, rest[s][2] * share};
                    rest_chord[s] = {rest_chord[s][0] * share, rest_chord[s][1] * share,
                                     rest_chord[s][2] * share};
                }
                if (trailing) {
                    const auto cosine =
                        dot(chord, rest_chord[s]) /
                        std::sqrt(dot(chord, chord) * dot(rest_chord[s], rest_chord[s]));
                    trail_angle[s] += std::acos(std::clamp(cosine, -1.0f, 1.0f)) * 57.29578f;
                    trail_offset[s] += hem[2] - rest[s][2];
                }
                if (i + 1 >= stop_frame) {
                    offsets[s].push_back(hem[2] - rest[s][2]);
                }
            }
            if (i + 1 >= stop_frame) {
                const auto poses = harness.PoseView().bone_poses;
                float fastest = 0.0f;
                uint32_t which = 0;
                for (uint32_t index = 0; index < joints.size(); ++index) {
                    const auto tail = Transform(poses[joints[index].bone].pose, joints[index].tail);
                    const auto speed = std::hypot(tail[0] - previous[index][0],
                                                  tail[1] - previous[index][1],
                                                  tail[2] - previous[index][2]) /
                                       seconds;
                    if (i + 1 > stop_frame && speed > fastest) {
                        fastest = speed;
                        which = index;
                    }
                    previous[index] = tail;
                }
                if (fastest >= 0.1f) {
                    moving_until = static_cast<float>(i + 1 - stop_frame) * step;
                }
                residual = fastest;
                residual_joint = which;
            }
        }
        std::vector<float> angles;
        std::vector<float> trails;
        std::vector<float> at_stop;
        std::vector<StopResponse> responses;
        std::vector<std::vector<float>> curves;
        std::vector<int> response_of(strands.size(), -1);
        size_t unsettled = 0;
        for (size_t s = 0; s < strands.size(); ++s) {
            angles.push_back(trail_angle[s] / static_cast<float>(trail_frames));
            trails.push_back(100.0f * trail_offset[s] / static_cast<float>(trail_frames));
            const auto start = offsets[s].front();
            at_stop.push_back(100.0f * start);
            if (std::abs(start) < 0.01f) {
                continue;
            }
            auto curve = offsets[s];
            for (auto& value : curve) {
                value /= start;
            }
            response_of[s] = static_cast<int>(responses.size());
            responses.push_back(AnalyzeStop(curve, step));
            unsettled += responses.back().settle < 0.0f ? 1 : 0;
            curves.push_back(std::move(curve));
        }
        ASSERT_FALSE(responses.empty()) << "no hem trails 1 cm at the stop";
        const auto measure = [&](float StopResponse::*field) {
            std::vector<float> values;
            for (const auto& response : responses) {
                values.push_back(response.*field);
            }
            return median(values);
        };

        // The run cycles: how far the hem's lateral swing lags the body's
        // sway (with a hitch: 100 ms in the second warm-up cycle).
        std::vector<std::vector<float>> strand_lags;
        for (const auto cycle : {0.64f, 0.80f}) {
            constexpr float kSway = 0.04f;
            constexpr float kBounce = 0.05f;
            constexpr int kWarmCycles = 4;
            constexpr int kCycles = 6;
            const auto omega = 6.2831853f / cycle;
            const auto sway = [&](float t) { return kSway * std::sin(omega * t); };
            const auto bounce = [&](float t) { return kBounce * std::sin(2.0f * omega * t); };
            SpringHarness runner(model);
            std::vector<float> rest_x(strands.size(), 0.0f);
            std::vector<std::array<double, 2>> hem_phase(strands.size(), {0.0, 0.0});
            std::array<double, 2> body_phase{0.0, 0.0};
            const auto lag_hitch = run.hitch ? idle_frames + static_cast<int>(1.5f * cycle * rate) : -1;
            float run_time = -static_cast<float>(idle_frames) * step;
            for (int i = 0; run_time < (kWarmCycles + kCycles) * cycle - 0.5f * step; ++i) {
                // The run's time at the frame's start and end.
                const auto seconds = i == lag_hitch ? 0.1f : step;
                const auto from = run_time;
                const auto to = from + seconds;
                run_time = to;
                auto frame = Frame(seconds);
                if (i >= idle_frames) {
                    vec3 shift{-(sway(to) - sway(from)), -(bounce(to) - bounce(from)),
                               5.6f * seconds};
                    glm_translate_make(frame.motion, shift);
                    if (left_leg < model.bones.size() && right_leg < model.bones.size()) {
                        runner.Attribute(left_leg).rotation[0] = 0.7f * std::sin(omega * to);
                        runner.Attribute(right_leg).rotation[0] = -0.7f * std::sin(omega * to);
                    }
                }
                ASSERT_TRUE(runner.Step(&frame));
                const bool idle = i >= idle_frames - rest_frames && i < idle_frames;
                const bool measured = from >= kWarmCycles * cycle - 0.5f * step;
                if (measured) {
                    body_phase[0] += sway(to) * std::cos(omega * to);
                    body_phase[1] += sway(to) * std::sin(omega * to);
                }
                for (size_t s = 0; s < strands.size(); ++s) {
                    const auto x = hem_of(runner, strands[s])[0];
                    if (idle) {
                        rest_x[s] += x / static_cast<float>(rest_frames);
                    }
                    if (measured) {
                        // In the world: the body's sway plus the hem's
                        // offset from where it hung at idle.
                        const auto world = sway(to) + x - rest_x[s];
                        hem_phase[s][0] += world * std::cos(omega * to);
                        hem_phase[s][1] += world * std::sin(omega * to);
                    }
                }
            }
            const auto body = std::atan2(body_phase[0], body_phase[1]);
            std::vector<float> lags;
            for (size_t s = 0; s < strands.size(); ++s) {
                auto lag = body - std::atan2(hem_phase[s][0], hem_phase[s][1]);
                lag = std::remainder(lag, 6.2831853);
                lags.push_back(static_cast<float>(1000.0 * lag / omega));
            }
            strand_lags.push_back(std::move(lags));
        }
        std::printf("  %3d fps%s: trailing %.1f deg (hem %.1f cm back, %.1f cm at the stop); "
                    "stop: first swing past rest %.2f, %.2f Hz, damping ratio %.2f, within 5%% "
                    "after %.2f s (%zu of %zu not within %.1f s), RMS vs wuwa_light %.3f, vs "
                    "endfield_heavy %.3f; tails under 0.1 blocks/s from %.2f s after the stop "
                    "(fastest %.3f blocks/s at the end, %s); lag %.0f ms at the 0.64 s cycle "
                    "(reference 39-63 ms), %.0f ms at the 0.80 s cycle (66-99 ms); medians\n",
                    rate, run.hitch ? " + 100 ms hitch" : "", median(angles), median(trails),
                    median(at_stop), measure(&StopResponse::first),
                    measure(&StopResponse::frequency), measure(&StopResponse::damping),
                    measure(&StopResponse::settle), unsettled, responses.size(),
                    static_cast<float>(after_frames) * step, measure(&StopResponse::rms_wuwa),
                    measure(&StopResponse::rms_endfield), moving_until, residual,
                    name_of(joints[residual_joint].bone).c_str(), median(strand_lags[0]),
                    median(strand_lags[1]));
        std::printf("        stop curve, median every 0.1 s:");
        for (int i = 0; i <= after_frames; i += rate / 10) {
            std::vector<float> values;
            for (const auto& curve : curves) {
                values.push_back(curve[i]);
            }
            std::printf(" %.2f", median(values));
        }
        std::printf("\n");
        // Per strand at 60 fps (YSM_CLOTH_RESPONSE_CSV=<file>): its top and
        // hem bones, the hem's idle place, the sprint, the stop's measures and
        // curve, the lags.
        if (csv == nullptr || rate != 60 || run.hitch) {
            continue;
        }
        FILE* file = std::fopen(csv, "w");
        ASSERT_NE(file, nullptr) << csv;
        std::fprintf(file, "top,hem,x,y,z,trail_deg,stop_cm,first,hz,zeta,settle,rms_wuwa,"
                           "rms_endfield,lag_064_ms,lag_080_ms,curve\n");
        for (size_t s = 0; s < strands.size(); ++s) {
            const auto response =
                response_of[s] >= 0 ? responses[response_of[s]] : StopResponse{};
            std::fprintf(file, "%s,%s,%.4f,%.4f,%.4f,%.2f,%.2f,%.3f,%.3f,%.3f,%.3f,%.4f,%.4f,%.1f,%.1f,",
                         name_of(joints[strands[s].top].bone).c_str(),
                         name_of(joints[strands[s].hem].bone).c_str(), rest[s][0], rest[s][1],
                         rest[s][2], angles[s], at_stop[s], response.first, response.frequency,
                         response.damping, response.settle, response.rms_wuwa,
                         response.rms_endfield, strand_lags[0][s], strand_lags[1][s]);
            for (int i = 0; response_of[s] >= 0 && i <= after_frames; i += rate / 10) {
                std::fprintf(file, " %.3f", curves[response_of[s]][i]);
            }
            std::fprintf(file, "\n");
        }
        std::fclose(file);
    }
}

// Crowd tier and spring LOD switches of an imported model (YSM_SPRING_REPLAY_MODEL, as ReplayImportedModel): the
// pop a switch draws against the motion around it. YSM_SPRING_REPLAY_TIERS lists the switches, "seconds:tier,...",
// each applied before the first extraction that starts at or after its time, as SpringTierRuntime / MeshLodRuntime
// apply them: island (the cloth island, 120 steps per second), mid (the default springs at
// YSM_SPRING_REPLAY_MID_RATE steps per second, default 30), off (springs off), hold (every chain held, the mesh
// LOD's stage 3) and full (no chain held). The body idles for a second, walks (ReplayClothMetrics' walk: 4.3
// blocks/s, legs swinging) until YSM_SPRING_REPLAY_WALK_END (default 3 s) and then stands until
// YSM_SPRING_REPLAY_END (default 8 s), at YSM_SPRING_REPLAY_RATE fps (default 60); a reference harness plays the
// same with the first switch's tier throughout. Per switch it prints, over the frames from the switch to kWindow
// after it, the largest one-frame move of a joint's drawn tail and the largest change of a tail's one-frame move
// from the frame before (a pop shows in both), against the reference's over the same frames, and how far the tails
// are from the reference's at the window's end; and the reference's largest and 99th percentile over the run.
// YSM_SPRING_REPLAY_TRACE=<file>: per frame, the same numbers as CSV.
TEST(SpringPhysicsTest, ReplayTierSwitch) {
    const auto* path = std::getenv("YSM_SPRING_REPLAY_MODEL");
    const auto* schedule = std::getenv("YSM_SPRING_REPLAY_TIERS");
    if (path == nullptr || schedule == nullptr) {
        GTEST_SKIP() << "YSM_SPRING_REPLAY_MODEL or YSM_SPRING_REPLAY_TIERS not set";
    }
    InitCpuInfo();
    model_proto::GeoModel model;
    ASSERT_TRUE(ReadReplayModel(path, model)) << path;
    const auto number = [](const char* name, float fallback) {
        const auto* value = std::getenv(name);
        return value != nullptr ? std::strtof(value, nullptr) : fallback;
    };
    const auto rate = number("YSM_SPRING_REPLAY_RATE", 60.0f);
    const auto mid_rate = number("YSM_SPRING_REPLAY_MID_RATE", 30.0f);
    const auto end = number("YSM_SPRING_REPLAY_END", 8.0f);
    const auto walk_end = number("YSM_SPRING_REPLAY_WALK_END", 3.0f);
    constexpr float kWindow = 0.5f;
    enum Tier { kIsland, kMid, kOff, kUnseen, kHold, kFull, kStage0, kStage1, kStage2, kStage3 };
    constexpr std::array<const char*, 10> kTierNames{"island", "mid",  "off", "unseen", "hold",
                                                     "full",   "s0",   "s1",  "s2",     "s3"};
    struct Change {
        float at;
        Tier tier;
    };
    std::vector<Change> changes;
    for (std::string_view rest = schedule; !rest.empty();) {
        const auto comma = rest.find(',');
        const auto item = rest.substr(0, comma);
        rest = comma == std::string_view::npos ? std::string_view{} : rest.substr(comma + 1);
        const auto colon = item.find(':');
        ASSERT_NE(colon, std::string_view::npos) << item;
        const auto name = item.substr(colon + 1);
        const auto found = std::find_if(kTierNames.begin(), kTierNames.end(),
                                        [&](const char* tier) { return name == tier; });
        ASSERT_NE(found, kTierNames.end()) << item;
        changes.push_back({std::strtof(std::string(item.substr(0, colon)).c_str(), nullptr),
                           static_cast<Tier>(found - kTierNames.begin())});
    }
    SpringHarness harness(model);
    SpringHarness reference(model);
    ASSERT_NE(harness.Baked(), nullptr);
    const auto& baked = *harness.Baked();
    const auto& joints = baked.Springs().joints;
    const auto& sorted = baked.Bones().sorted_bone_indices;
    ASSERT_FALSE(joints.empty());
    uint32_t chains = 0;
    for (const auto& joint : joints) {
        chains = std::max(chains, joint.chain + 1);
    }
    // The mesh LOD's spring stages (MeshLodRuntime STAGE_HOLDS): per chain class (0 primary, 1 secondary, 2
    // accessory, YSM_SPRING_REPLAY_CHAIN_CLASSES: a file with the sidecar's comma separated classes), whether it holds.
    std::vector<uint8_t> classes;
    if (const auto* classes_path = std::getenv("YSM_SPRING_REPLAY_CHAIN_CLASSES"); classes_path != nullptr) {
        FILE* file = std::fopen(classes_path, "r");
        ASSERT_NE(file, nullptr) << classes_path;
        for (int value; std::fscanf(file, "%d,", &value) == 1;) {
            classes.push_back(static_cast<uint8_t>(std::clamp(value, 0, 2)));
        }
        std::fclose(file);
    }
    constexpr std::array<std::array<bool, 3>, 4> kStageHolds{
        {{false, false, false}, {false, false, true}, {false, true, true}, {true, true, true}}};
    const auto apply = [&](SpringHarness& side, Tier tier) {
        switch (tier) {
            case kIsland:
                side.SetSpringTier(true, 120.0f);
                break;
            case kMid:
                side.SetSpringTier(false, mid_rate);
                break;
            case kOff:
            case kUnseen:
                side.SetSpringTier(false, 0.0f);
                break;
            case kHold:
                side.SetSpringModes(std::vector<uint8_t>(chains, 1));
                break;
            case kFull:
                side.SetSpringModes(std::vector<uint8_t>(chains, 0));
                break;
            case kStage0:
            case kStage1:
            case kStage2:
            case kStage3: {
                std::vector<uint8_t> modes(classes.size());
                for (size_t chain = 0; chain < classes.size(); ++chain) {
                    modes[chain] = kStageHolds[tier - kStage0][classes[chain]] ? 1 : 0;
                }
                side.SetSpringModes(modes);
                break;
            }
        }
    };
    size_t next_change = 0;
    Tier reference_tier = kIsland;
    if (!changes.empty() && changes.front().at <= 0.0f) {
        reference_tier = changes.front().tier;
        apply(harness, reference_tier);
        apply(reference, reference_tier);
        next_change = 1;
    }
    const auto bone_named = [&](std::string_view name) {
        for (size_t index = 0; index < model.bones.size(); ++index) {
            if (model.bones[index].name == name) {
                return index;
            }
        }
        return model.bones.size();
    };
    const auto left_leg = bone_named("LeftLeg");
    const auto right_leg = bone_named("RightLeg");
    const auto name_of = [&](size_t index) { return model.bones[sorted[joints[index].bone]].name; };
    const auto tails = [&](const SpringHarness& side, std::vector<Vec3>& out) {
        const auto poses = side.PoseView().bone_poses;
        out.resize(joints.size());
        for (size_t index = 0; index < joints.size(); ++index) {
            out[index] = Transform(poses[joints[index].bone].pose, joints[index].tail);
        }
    };
    const auto distance = [](const Vec3& a, const Vec3& b) {
        return std::hypot(a[0] - b[0], a[1] - b[1], a[2] - b[2]);
    };
    // A frame's largest tail move and change of move, and their joints.
    struct Motion {
        float move = 0.0f;
        float change = 0.0f;
        size_t move_joint = 0;
        size_t change_joint = 0;
    };
    const auto motion_of = [&](const std::vector<Vec3>& now, const std::vector<Vec3>& before,
                               const std::vector<Vec3>& earlier) {
        Motion motion;
        for (size_t index = 0; index < now.size(); ++index) {
            const auto move = distance(now[index], before[index]);
            const Vec3 change{now[index][0] - 2.0f * before[index][0] + earlier[index][0],
                              now[index][1] - 2.0f * before[index][1] + earlier[index][1],
                              now[index][2] - 2.0f * before[index][2] + earlier[index][2]};
            const auto changed = std::hypot(change[0], change[1], change[2]);
            if (move > motion.move) {
                motion.move = move;
                motion.move_joint = index;
            }
            if (changed > motion.change) {
                motion.change = changed;
                motion.change_joint = index;
            }
        }
        return motion;
    };
    struct Window {
        float at;
        Tier from;
        Tier to;
        Motion switched;
        Motion reference;
        float move_at = 0.0f;
        float deviation = -1.0f;
        size_t deviation_joint = 0;
    };
    std::vector<Window> windows;
    std::FILE* trace = nullptr;
    if (const auto* trace_path = std::getenv("YSM_SPRING_REPLAY_TRACE"); trace_path != nullptr) {
        trace = std::fopen(trace_path, "w");
        ASSERT_NE(trace, nullptr) << trace_path;
        std::fprintf(trace, "time,tier,move_mm,change_mm,move_joint,reference_move_mm,reference_change_mm,"
                            "deviation_mm\n");
    }
    // YSM_SPRING_REPLAY_JOINT_TRACE=<file>:<bone name>: per frame that joint's drawn tail, switched and reference.
    std::FILE* joint_trace = nullptr;
    size_t traced_joint = joints.size();
    if (const auto* spec = std::getenv("YSM_SPRING_REPLAY_JOINT_TRACE"); spec != nullptr) {
        const std::string_view value = spec;
        const auto colon = value.find(':');
        ASSERT_NE(colon, std::string_view::npos) << value;
        for (size_t index = 0; index < joints.size(); ++index) {
            if (name_of(index) == value.substr(colon + 1)) {
                traced_joint = index;
            }
        }
        ASSERT_LT(traced_joint, joints.size()) << value;
        joint_trace = std::fopen(std::string(value.substr(0, colon)).c_str(), "w");
        ASSERT_NE(joint_trace, nullptr) << value;
        std::fprintf(joint_trace, "time,tier,x,y,z,reference_x,reference_y,reference_z\n");
    }
    std::array<std::vector<Vec3>, 3> now_tails;
    std::array<std::vector<Vec3>, 3> reference_tails;
    std::vector<float> reference_moves;
    std::vector<float> reference_changes;
    Tier tier = reference_tier;
    float time = 0.0f;
    // Per tier, the switched harness's extraction time and frames.
    std::array<double, kTierNames.size()> tier_ms{};
    std::array<int, kTierNames.size()> tier_frames{};
    // YSM_SPRING_REPLAY_INTERVAL (frames, default 1): the switched harness extracts every that many frames (a host
    // animation LOD, endfield_npr's animLod), each extraction over the frames' time and motion; it is sampled at its
    // extractions only.
    const int interval = std::max(1, static_cast<int>(number("YSM_SPRING_REPLAY_INTERVAL", 1.0f)));
    auto pending = Frame(0.0f);
    // Steady jitter of the switched harness at its samples: walking (1.5 s to the walk's end) and standing
    // (YSM_SPRING_REPLAY_STAND_FROM, default the last 2 s, at least 3 s after the walk): per joint the rms of the
    // tail's speed and of its second difference between samples.
    const auto stand_from = number("YSM_SPRING_REPLAY_STAND_FROM", std::max(walk_end + 3.0f, end - 2.0f));
    struct Steady {
        std::vector<double> speed;
        std::vector<double> second;
        int samples = 0;
    };
    std::array<Steady, 2> steady;
    for (auto& window : steady) {
        window.speed.assign(joints.size(), 0.0);
        window.second.assign(joints.size(), 0.0);
    }
    std::array<std::vector<Vec3>, 3> sampled;
    float sampled_at = 0.0f;
    int samples = 0;
    for (int frame_index = 0; time < end - 1e-4f; ++frame_index) {
        const auto seconds = 1.0f / rate;
        const auto start = time;
        while (next_change < changes.size() && changes[next_change].at <= start + 1e-4f) {
            windows.push_back({start, tier, changes[next_change].tier, {}, {}});
            tier = changes[next_change].tier;
            apply(harness, tier);
            ++next_change;
        }
        const auto middle = start + 0.5f * seconds;
        const bool walking = middle >= 1.0f && middle < walk_end;
        auto frame = Frame(seconds);
        vec3 shift{0.0f, 0.0f, walking ? 4.3f * seconds : 0.0f};
        glm_translate_make(frame.motion, shift);
        // Not drawn (the host steps an unseen character's springs by no time or motion).
        if (tier != kUnseen) {
            pending.delta_seconds += seconds;
            glm_mat4_mul(frame.motion, pending.motion, pending.motion);
        }
        const bool extracts = (frame_index + 1) % interval == 0;
        const auto swing = walking ? 0.45f * std::sin(6.2831853f * 1.8f * middle) : 0.0f;
        for (auto* side : {&harness, &reference}) {
            if (left_leg < model.bones.size() && right_leg < model.bones.size()) {
                side->Attribute(left_leg).rotation[0] = swing;
                side->Attribute(right_leg).rotation[0] = -swing;
            }
            if (side == &harness && !extracts) {
                continue;
            }
            const auto clock = std::chrono::steady_clock::now();
            ASSERT_TRUE(side->Step(side == &harness ? &pending : &frame));
            if (side == &harness) {
                tier_ms[tier] +=
                    std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - clock).count();
                ++tier_frames[tier];
                pending = Frame(0.0f);
            }
        }
        time += seconds;
        if (extracts) {
            std::rotate(sampled.rbegin(), sampled.rbegin() + 1, sampled.rend());
            tails(harness, sampled[0]);
            const auto window = middle >= 1.5f && middle < walk_end ? 0 : middle >= stand_from ? 1 : -1;
            if (samples >= 2 && window >= 0) {
                auto& into = steady[window];
                const auto span = time - sampled_at;
                for (size_t index = 0; index < joints.size(); ++index) {
                    const auto speed = distance(sampled[0][index], sampled[1][index]) / span;
                    const Vec3 second{sampled[0][index][0] - 2.0f * sampled[1][index][0] + sampled[2][index][0],
                                      sampled[0][index][1] - 2.0f * sampled[1][index][1] + sampled[2][index][1],
                                      sampled[0][index][2] - 2.0f * sampled[1][index][2] + sampled[2][index][2]};
                    into.speed[index] += speed * speed;
                    into.second[index] += second[0] * second[0] + second[1] * second[1] + second[2] * second[2];
                }
                ++into.samples;
            }
            sampled_at = time;
            ++samples;
        }
        if (samples == 0) {
            continue;  // the switched harness has not extracted yet
        }
        std::rotate(now_tails.rbegin(), now_tails.rbegin() + 1, now_tails.rend());
        std::rotate(reference_tails.rbegin(), reference_tails.rbegin() + 1, reference_tails.rend());
        now_tails[0] = sampled[0];
        tails(reference, reference_tails[0]);
        if (joint_trace != nullptr) {
            const auto& at = now_tails[0][traced_joint];
            const auto& reference_at = reference_tails[0][traced_joint];
            std::fprintf(joint_trace, "%.4f,%s,%.5f,%.5f,%.5f,%.5f,%.5f,%.5f\n", time, kTierNames[tier], at[0], at[1],
                         at[2], reference_at[0], reference_at[1], reference_at[2]);
        }
        if (now_tails[2].empty()) {
            continue;
        }
        const auto motion = motion_of(now_tails[0], now_tails[1], now_tails[2]);
        const auto reference_motion = motion_of(reference_tails[0], reference_tails[1], reference_tails[2]);
        reference_moves.push_back(reference_motion.move);
        reference_changes.push_back(reference_motion.change);
        float deviation = 0.0f;
        size_t deviation_joint = 0;
        for (size_t index = 0; index < joints.size(); ++index) {
            const auto apart = distance(now_tails[0][index], reference_tails[0][index]);
            if (apart > deviation) {
                deviation = apart;
                deviation_joint = index;
            }
        }
        for (auto& window : windows) {
            if (start < window.at - 1e-4f || start >= window.at + kWindow - 1e-4f) {
                if (window.deviation < 0.0f && start >= window.at + kWindow - 1e-4f) {
                    window.deviation = deviation;
                    window.deviation_joint = deviation_joint;
                }
                continue;
            }
            if (motion.move > window.switched.move) {
                window.switched.move = motion.move;
                window.switched.move_joint = motion.move_joint;
                window.move_at = start - window.at;
            }
            if (motion.change > window.switched.change) {
                window.switched.change = motion.change;
                window.switched.change_joint = motion.change_joint;
            }
            window.reference.move = std::max(window.reference.move, reference_motion.move);
            window.reference.change = std::max(window.reference.change, reference_motion.change);
        }
        if (trace != nullptr) {
            std::fprintf(trace, "%.4f,%s,%.3f,%.3f,%s,%.3f,%.3f,%.3f\n", time, kTierNames[tier],
                         motion.move * 1000.0f, motion.change * 1000.0f, name_of(motion.move_joint).c_str(),
                         reference_motion.move * 1000.0f, reference_motion.change * 1000.0f,
                         deviation * 1000.0f);
        }
    }
    if (trace != nullptr) {
        std::fclose(trace);
    }
    if (joint_trace != nullptr) {
        std::fclose(joint_trace);
    }
    const auto top = [](std::vector<float> values, float share) {
        std::sort(values.begin(), values.end());
        return values.empty() ? 0.0f
                              : values[std::min(values.size() - 1, static_cast<size_t>(share * values.size()))];
    };
    std::printf("tier switches %s: %zu joints, %.0f fps, mid %.0f steps/s; reference %s throughout: one-frame tail "
                "move max %.1f mm (p99 %.1f), change of move max %.1f mm (p99 %.1f)\n",
                path, joints.size(), rate, mid_rate, kTierNames[reference_tier], top(reference_moves, 1.0f) * 1000.0f,
                top(reference_moves, 0.99f) * 1000.0f, top(reference_changes, 1.0f) * 1000.0f,
                top(reference_changes, 0.99f) * 1000.0f);
    for (const auto& window : windows) {
        std::printf("  %.2f s %s -> %s: move %.1f mm (%s, +%.0f ms; reference %.1f), change %.1f mm (%s; reference "
                    "%.1f); %.1f s on %.1f mm from the reference (%s)\n",
                    window.at, kTierNames[window.from], kTierNames[window.to], window.switched.move * 1000.0f,
                    name_of(window.switched.move_joint).c_str(), window.move_at * 1000.0f,
                    window.reference.move * 1000.0f, window.switched.change * 1000.0f,
                    name_of(window.switched.change_joint).c_str(), window.reference.change * 1000.0f, kWindow,
                    std::max(window.deviation, 0.0f) * 1000.0f, name_of(window.deviation_joint).c_str());
    }
    std::printf("  extraction ms per tier:");
    for (size_t index = 0; index < kTierNames.size(); ++index) {
        if (tier_frames[index] > 0) {
            std::printf(" %s %.3f", kTierNames[index], tier_ms[index] / tier_frames[index]);
        }
    }
    std::printf("\n");
    constexpr std::array<const char*, 2> kSteadyNames{"walk", "stand"};
    for (size_t window = 0; window < steady.size(); ++window) {
        const auto& from = steady[window];
        if (from.samples == 0) {
            continue;
        }
        double worst_speed = 0.0;
        double worst_second = 0.0;
        double mean_second = 0.0;
        size_t speed_joint = 0;
        size_t second_joint = 0;
        int restless = 0;
        int severe = 0;
        for (size_t index = 0; index < joints.size(); ++index) {
            const auto speed = std::sqrt(from.speed[index] / from.samples);
            const auto second = std::sqrt(from.second[index] / from.samples) * 1000.0;
            restless += speed > 0.02 ? 1 : 0;
            severe += speed >= 0.5 ? 1 : 0;
            mean_second += second / static_cast<double>(joints.size());
            if (speed > worst_speed) {
                worst_speed = speed;
                speed_joint = index;
            }
            if (second > worst_second) {
                worst_second = second;
                second_joint = index;
            }
        }
        std::printf("  steady %s (%s at the end, every %d frames, %d samples): rms speed worst %.3f m/s (%s), %d "
                    "restless (> 0.02), %d severe (>= 0.5); rms second difference worst %.2f mm (%s), mean %.3f mm\n",
                    kSteadyNames[window], kTierNames[tier], interval, from.samples, worst_speed,
                    name_of(speed_joint).c_str(), restless, severe, worst_second, name_of(second_joint).c_str(),
                    mean_second);
    }
}
}  // namespace
}  // namespace ysm::test
