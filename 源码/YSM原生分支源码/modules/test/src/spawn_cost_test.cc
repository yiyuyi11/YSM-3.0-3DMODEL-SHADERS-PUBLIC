#include <algorithm>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <functional>
#include <memory>
#include <string>
#include <string_view>
#include <vector>

#include <cglm/affine.h>
#include <gtest/gtest.h>

#include "buffer.h"
#include "cpu.h"
#include "gfx/bake/baked_model.h"
#include "gfx/renderer/model_state.h"

namespace ysm::test {
namespace {
constexpr simd::Tag<simd::Type::kNone> kGenericTag;
constexpr float kFrame = 1.0f / 60.0f;

double Ms(std::chrono::steady_clock::time_point start) {
    return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - start).count();
}

std::string ReadFile(const std::string& path) {
    std::string bytes;
    FILE* file = std::fopen(path.c_str(), "rb");
    if (file == nullptr) {
        return bytes;
    }
    char buffer[1 << 16];
    size_t read;
    while ((read = std::fread(buffer, 1, sizeof(buffer), file)) > 0) {
        bytes.append(buffer, read);
    }
    std::fclose(file);
    return bytes;
}

// Entity i's frame f: running in a circle for two seconds, standing for two,
// phase-shifted per entity so the crowd does not move in lockstep.
gfx::renderer::PhysicsFrame CrowdFrame(int entity, int frame, bool reset) {
    gfx::renderer::PhysicsFrame physics;
    physics.delta_seconds = reset ? 0.0f : kFrame;
    physics.reset = reset;
    const auto running = ((frame + entity * 17) / 120) % 2 == 0;
    mat4 turn;
    glm_rotate_make(turn, running ? 0.05f : 0.0f, vec3{0.0f, 1.0f, 0.0f});
    vec3 shift{0.0f, 0.0f, running ? 5.6f * kFrame : 0.0f};
    glm_translate(turn, shift);
    glm_mat4_copy(turn, physics.motion);
    return physics;
}

double Percentile(std::vector<double> values, double share) {
    if (values.empty()) {
        return 0.0;
    }
    std::ranges::sort(values);
    return values[std::min(values.size() - 1, static_cast<size_t>(share * values.size()))];
}

// How a scenario sets entity i's crowd tier before its first extraction;
// null leaves every entity at the default (the island, full rate).
using TierOf = std::function<void(int entity, gfx::renderer::ModelState& state)>;

// passes 2: every entity is extracted a second time a few milliseconds after
// its first extraction, as a shader pack's shadow pass did before it reused
// the main pass's pose. With YSM_SPAWN_PROFILE set, also prints the steady
// frames' spring parts (SpringProfile), milliseconds per frame.
void RunCrowd(const char* name, const std::shared_ptr<gfx::bake::BakedModel>& baked,
              const std::vector<gfx::renderer::BoneAttribute>& attributes, int count,
              const TierOf& tier, int passes = 1) {
    constexpr int kFrames = 600;
    std::vector<std::unique_ptr<gfx::renderer::ModelState>> states;
    std::vector<double> frame_ms;
    double spawn_ms = 0.0;
    double first_max = 0.0;
    const bool profiling = std::getenv("YSM_SPAWN_PROFILE") != nullptr;
    gfx::renderer::SpringProfile profile;
    for (int frame = 0; frame < kFrames; ++frame) {
        if (frame == 60) {
            profile = {};
        }
        double total = 0.0;
        for (int entity = 0; entity < count; ++entity) {
            const bool spawn = frame == 0;
            const auto start = std::chrono::steady_clock::now();
            if (spawn) {
                states.push_back(std::make_unique<gfx::renderer::ModelState>());
                if (tier) {
                    tier(entity, *states.back());
                }
                if (profiling) {
                    states.back()->SetSpringProfile(&profile);
                }
            }
            const auto physics = CrowdFrame(entity, frame, spawn);
            auto extracted =
                states[entity]->Extract(kGenericTag, baked, attributes, attributes.size(), &physics);
            ASSERT_TRUE(extracted.ok()) << extracted.status();
            if (passes == 2 && !spawn) {
                gfx::renderer::PhysicsFrame shadow;
                shadow.delta_seconds = 0.002f;
                auto again = states[entity]->Extract(kGenericTag, baked, attributes, attributes.size(), &shadow);
                ASSERT_TRUE(again.ok()) << again.status();
            }
            const auto ms = Ms(start);
            total += ms;
            if (spawn) {
                first_max = std::max(first_max, ms);
            }
        }
        if (frame == 0) {
            spawn_ms = total;
        } else if (frame >= 60) {
            frame_ms.push_back(total);
        }
    }
    double mean = 0.0;
    for (const auto ms : frame_ms) {
        mean += ms;
    }
    mean /= static_cast<double>(frame_ms.size());
    std::printf("  %-26s %2d entities: spawn frame %.2f ms (slowest entity %.2f ms); steady %.2f ms per frame "
                "(P95 %.2f, max %.2f)\n",
                name, count, spawn_ms, first_max, mean, Percentile(frame_ms, 0.95),
                Percentile(frame_ms, 1.0));
    if (profiling) {
        double sum = 0.0;
        for (const auto seconds : profile.seconds) {
            sum += seconds;
        }
        const auto frames = static_cast<double>(frame_ms.size());
        std::printf("    springs %.3f ms per frame:", sum * 1000.0 / frames);
        for (size_t part = 0; part < profile.seconds.size(); ++part) {
            if (profile.seconds[part] > 0.0) {
                std::printf(" %s %.3f (%.1f%%)", gfx::renderer::SpringProfile::kNames[part],
                            profile.seconds[part] * 1000.0 / frames,
                            100.0 * profile.seconds[part] / sum);
            }
        }
        std::printf("\n");
    }
}

// Crowd cost of imported models (YSM_SPAWN_MODELS: comma separated GeoModel
// protobufs written by tools/ysmgen GenGeoDump): the native bake and the
// spring plans once, then 1, 10 and 20 entities of the model appearing in one
// frame and running for ten seconds at 60 fps, every entity extracted with
// its spring physics on one thread (the client spreads entities over its
// workers; these are the CPU milliseconds a frame costs). Reports the spawn
// frame (every entity's first extraction) and the steady frames after the
// first second, with every entity on the default tier (the island at the
// full rate, as before the crowd tiers) and with the tiers the client's
// defaults give a crowd close by: the nearest two keep the island, the rest
// run the default springs at 30 Hz, or (far) at 10 Hz, or held.
TEST(SpawnCostTest, Crowd) {
    const auto* list = std::getenv("YSM_SPAWN_MODELS");
    if (list == nullptr) {
        GTEST_SKIP() << "YSM_SPAWN_MODELS not set";
    }
    InitCpuInfo();
    std::string_view rest(list);
    while (!rest.empty()) {
        const auto comma = rest.find(',');
        const std::string path(rest.substr(0, comma));
        rest = comma == std::string_view::npos ? std::string_view{} : rest.substr(comma + 1);
        const auto protobuf = ReadFile(path);
        ASSERT_FALSE(protobuf.empty()) << path;
        std::array<gfx::bake::Pixel, 4> pixels{};
        gfx::bake::Texture texture(pixels.data(), 2, 2);
        const auto bake_start = std::chrono::steady_clock::now();
        auto baked_or = gfx::bake::BakeModel(StrBuf(protobuf), texture, {.origin_ver = 29});
        const auto bake_ms = Ms(bake_start);
        ASSERT_TRUE(baked_or.ok()) << baked_or.status();
        std::shared_ptr<gfx::bake::BakedModel> baked(std::move(*baked_or));
        const auto plan_start = std::chrono::steady_clock::now();
        gfx::renderer::ModelState::PrepareSprings(*baked);
        const auto plan_ms = Ms(plan_start);
        const auto& springs = baked->Springs();
        size_t grouped = 0;
        for (const auto& joint : springs.joints) {
            grouped += joint.cloth_group != 0 ? 1 : 0;
        }
        std::printf("spawn %s: %zu bones, %zu joints (%zu with a cloth group), %zu colliders, %zu links, %zu cloth "
                    "pairs, default form %s; native bake %.1f ms, spring plans %.2f ms\n",
                    path.c_str(), baked->Bones().list.size(), springs.joints.size(), grouped,
                    springs.colliders.size(), springs.links.size(), springs.cloth_pairs.size(),
                    springs.default_form ? "yes" : "no", bake_ms, plan_ms);
        std::vector<gfx::renderer::BoneAttribute> attributes(baked->Bones().list.size());
        for (auto& attribute : attributes) {
            attribute.scale[0] = attribute.scale[1] = attribute.scale[2] = 1.0f;
        }
        const auto tiers = [](float rest_rate) {
            return [rest_rate](int entity, gfx::renderer::ModelState& state) {
                if (entity >= 2) {
                    state.SetSpringTier(false, rest_rate);
                }
            };
        };
        if (std::getenv("YSM_SPAWN_SHADOW") != nullptr) {
            // a shader pack's frame: main and shadow pass, before and after
            for (const int count : {10, 35}) {
                RunCrowd("main+shadow, all island", baked, attributes, count, nullptr, 2);
                RunCrowd("main+shadow reused, tiers", baked, attributes, count, tiers(30.0f), 1);
            }
            continue;
        }
        for (const int count : {1, 10, 20}) {
            RunCrowd("all island (before)", baked, attributes, count, nullptr);
            if (count > 2) {
                RunCrowd("near 2 + mid 30 Hz", baked, attributes, count, tiers(30.0f));
                RunCrowd("near 2 + far 10 Hz", baked, attributes, count, tiers(10.0f));
                RunCrowd("near 2 + far springs off", baked, attributes, count, tiers(0.0f));
            }
        }
    }
}
}  // namespace
}  // namespace ysm::test
