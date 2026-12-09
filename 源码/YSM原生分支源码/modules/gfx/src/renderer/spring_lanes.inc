// The cloth island's phases kLanes items (particles, links, segment pairs) at
// a time: included by spring_physics.cc once per instruction set, inside a
// namespace that defines kLanes (and, through #pragma clang attribute, the
// target). Every lane operation repeats its scalar namesake in
// spring_physics.cc operation by operation, the same IEEE single operations
// in the same order (the file keeps FP_CONTRACT off), so a lane computes bit
// for bit what the scalar code computes. Lanes only test where something
// rare has to change (a contact, a push); the scalar code changes it.

typedef float F __attribute__((vector_size(kLanes * sizeof(float))));
typedef int32_t M __attribute__((vector_size(kLanes * sizeof(float))));

struct V3 {
    F x;
    F y;
    F z;
};

// Column-major like mat3: m[column][row].
struct Mat {
    F m[3][3];
};

struct Shares {
    F p;
    F q;
};

inline F Splat(float value) {
    F result;
    for (int lane = 0; lane < kLanes; ++lane) {
        result[lane] = value;
    }
    return result;
}

inline V3 Splat3(float x, float y, float z) { return {Splat(x), Splat(y), Splat(z)}; }

inline F Select(M mask, F a, F b) { return mask ? a : b; }

inline V3 Select(M mask, const V3& a, const V3& b) {
    return {Select(mask, a.x, b.x), Select(mask, a.y, b.y), Select(mask, a.z, b.z)};
}

inline bool Any(M mask) { return __builtin_reduce_or(mask) != 0; }

inline bool Lane(M mask, int lane) { return mask[lane] != 0; }

// std::min, std::max, std::clamp.
inline F Min(F a, F b) { return Select(b < a, b, a); }

inline F Max(F a, F b) { return Select(a < b, b, a); }

inline F Clamp(F value, F low, F high) {
    return Select(value < low, low, Select(high < value, high, value));
}

inline F Sqrt(F value) { return __builtin_elementwise_sqrt(value); }

// std::abs: the sign bit cleared.
inline F Abs(F value) { return (F)((M)value & 0x7FFFFFFF); }

inline V3 Add(const V3& a, const V3& b) { return {a.x + b.x, a.y + b.y, a.z + b.z}; }

inline V3 Sub(const V3& a, const V3& b) { return {a.x - b.x, a.y - b.y, a.z - b.z}; }

inline V3 Scale(const V3& a, F s) { return {a.x * s, a.y * s, a.z * s}; }

inline F Dot(const V3& a, const V3& b) { return a.x * b.x + a.y * b.y + a.z * b.z; }

inline V3 Cross(const V3& a, const V3& b) {
    return {a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x};
}

inline F Length(const V3& a) { return Sqrt(Dot(a, a)); }

inline V3 Normalize(const V3& a, const V3& fallback) {
    const auto length = Length(a);
    return Select(length > Splat(kEpsilon), Scale(a, Splat(1.0f) / length), fallback);
}

inline V3 Lerp(const V3& a, const V3& b, F share) { return Add(a, Scale(Sub(b, a), share)); }

inline V3 ClosestOnSegment(const V3& point, const V3& a, const V3& b) {
    const auto ab = Sub(b, a);
    const auto squared = Dot(ab, ab);
    const auto t = Clamp(Dot(Sub(point, a), ab) / squared, Splat(0.0f), Splat(1.0f));
    return Select(squared <= Splat(kEpsilon * kEpsilon), a, Add(a, Scale(ab, t)));
}

inline F ShareOnSegment(const V3& point, const V3& a, const V3& b) {
    const auto ab = Sub(b, a);
    const auto squared = Dot(ab, ab);
    return Select(squared <= Splat(kEpsilon * kEpsilon), Splat(0.0f),
                  Clamp(Dot(Sub(point, a), ab) / squared, Splat(0.0f), Splat(1.0f)));
}

inline Shares ClosestBetweenSegments(const V3& p0, const V3& p1, const V3& q0, const V3& q1) {
    const auto zero = Splat(0.0f);
    const auto one = Splat(1.0f);
    const auto degenerate = Splat(kEpsilon * kEpsilon);
    const auto dp = Sub(p1, p0);
    const auto dq = Sub(q1, q0);
    const auto r = Sub(p0, q0);
    const auto pp = Dot(dp, dp);
    const auto qq = Dot(dq, dq);
    const auto qr = Dot(dq, r);
    const M p_point = pp <= degenerate;
    const M q_point = qq <= degenerate;
    const auto pr = Dot(dp, r);
    const auto pq = Dot(dp, dq);
    const auto denominator = pp * qq - pq * pq;
    // Parallel segments: any point of the overlap will do; start at p0.
    auto s = Select(denominator > Splat(kEpsilon) * pp * qq,
                    Clamp((pq * qr - pr * qq) / denominator, zero, one), zero);
    auto t = (pq * s + qr) / qq;
    const M below = t < zero;
    const M above = ~below & (t > one);
    s = Select(below, Clamp(-pr / pp, zero, one), Select(above, Clamp((pq - pr) / pp, zero, one), s));
    t = Select(below, zero, Select(above, one, t));
    return {Select(p_point, zero, Select(q_point, Clamp(-pr / pp, zero, one), s)),
            Select(p_point, Select(q_point, zero, Clamp(qr / qq, zero, one)),
                   Select(q_point, zero, t))};
}

inline V3 PushNormal(const V3& offset, const V3& animated_offset, const V3& fallback) {
    const auto length = Length(offset);
    const auto direct = Scale(offset, Splat(1.0f) / length);
    const M long_enough = length > Splat(kEpsilon);
    const auto inner = Select(long_enough, direct, fallback);
    const auto animated_length = Length(animated_offset);
    const auto outer =
        Select(animated_length > Splat(kEpsilon),
               Scale(animated_offset, Splat(1.0f) / animated_length), inner);
    return Select(long_enough & (Dot(offset, animated_offset) >= Splat(0.0f)), direct, outer);
}

inline V3 IslandPushNormal(const V3& offset, const V3& animated_offset, const V3& fallback, F reach,
                           F own_side) {
    const auto length = Length(offset);
    const M own = (length >= own_side * reach) & (length > Splat(kEpsilon));
    return Select(own, Scale(offset, Splat(1.0f) / length),
                  PushNormal(offset, animated_offset, fallback));
}

inline V3 Rotate(const Mat& m, const V3& v) {
    return {m.m[0][0] * v.x + m.m[1][0] * v.y + m.m[2][0] * v.z,
            m.m[0][1] * v.x + m.m[1][1] * v.y + m.m[2][1] * v.z,
            m.m[0][2] * v.x + m.m[1][2] * v.y + m.m[2][2] * v.z};
}

// Rotation about a unit axis (Rodrigues), column-major.
inline Mat AxisAngle(const V3& axis, F cosine, F sine) {
    const auto t = Splat(1.0f) - cosine;
    const auto x = axis.x;
    const auto y = axis.y;
    const auto z = axis.z;
    Mat out;
    out.m[0][0] = t * x * x + cosine;
    out.m[0][1] = t * x * y + sine * z;
    out.m[0][2] = t * x * z - sine * y;
    out.m[1][0] = t * x * y - sine * z;
    out.m[1][1] = t * y * y + cosine;
    out.m[1][2] = t * y * z + sine * x;
    out.m[2][0] = t * x * z + sine * y;
    out.m[2][1] = t * y * z - sine * x;
    out.m[2][2] = t * z * z + cosine;
    return out;
}

// Shortest rotation taking unit vector from onto unit vector to.
inline Mat RotationBetween(const V3& from, const V3& to) {
    const auto cosine = Clamp(Dot(from, to), Splat(-1.0f), Splat(1.0f));
    const auto axis = Cross(from, to);
    const auto sine = Length(axis);
    const M turning = sine > Splat(kEpsilon);
    // Opposite: half turn about any axis perpendicular to from.
    const auto helper = Select(Abs(from.x) < Splat(0.9f), Splat3(1.0f, 0.0f, 0.0f),
                               Splat3(0.0f, 1.0f, 0.0f));
    const auto rotation =
        AxisAngle(Select(turning, Scale(axis, Splat(1.0f) / sine),
                         Normalize(Cross(from, helper), helper)),
                  Select(turning, cosine, Splat(-1.0f)), Select(turning, sine, Splat(0.0f)));
    const M still = ~turning & (cosine > Splat(0.0f));
    Mat out;
    for (int column = 0; column < 3; ++column) {
        for (int row = 0; row < 3; ++row) {
            out.m[column][row] =
                Select(still, Splat(column == row ? 1.0f : 0.0f), rotation.m[column][row]);
        }
    }
    return out;
}

// glm_mat3_mul(a, b): on x86 cglm's SSE2 product, whose last element adds
// a zero product to its third term.
inline Mat Multiply(const Mat& a, const Mat& b) {
    Mat out;
    for (int column = 0; column < 3; ++column) {
        for (int row = 0; row < 3; ++row) {
            const auto third = a.m[2][row] * b.m[column][2];
#if defined(__SSE2__) || defined(_M_X64)
            const bool padded = column == 2 && row == 2;
#else
            const bool padded = false;
#endif
            out.m[column][row] = a.m[0][row] * b.m[column][0] + a.m[1][row] * b.m[column][1] +
                                 (padded ? third + Splat(0.0f) * Splat(0.0f) : third);
        }
    }
    return out;
}

// A lane per item: particles (slots), links, candidates.
using Slots = std::array<uint32_t, kLanes>;

// A batch's lanes: n items (the rest repeat the first).
struct LaneItems {
    int n = 0;
    Slots item{};
};

inline LaneItems Take(std::span<const uint32_t> items, uint32_t first, uint32_t end) {
    LaneItems lanes;
    lanes.n = static_cast<int>(std::min<uint32_t>(end - first, kLanes));
    for (int lane = 0; lane < kLanes; ++lane) {
        lanes.item[lane] = items[first + (lane < lanes.n ? lane : 0)];
    }
    return lanes;
}

inline M Within(int n) {
    M mask;
    for (int lane = 0; lane < kLanes; ++lane) {
        mask[lane] = lane < n ? -1 : 0;
    }
    return mask;
}

inline F Gather(const float* field, const Slots& slots) {
    F result;
    for (int lane = 0; lane < kLanes; ++lane) {
        result[lane] = field[slots[lane]];
    }
    return result;
}

inline V3 Gather3(const IslandFields& f, uint32_t field, const Slots& slots) {
    return {Gather(f.Field(field), slots), Gather(f.Field(field + 1), slots),
            Gather(f.Field(field + 2), slots)};
}

inline M Flags(const IslandFields& f, const Slots& slots, uint32_t flag) {
    M mask;
    for (int lane = 0; lane < kLanes; ++lane) {
        mask[lane] = (f.flags[slots[lane]] & flag) != 0 ? -1 : 0;
    }
    return mask;
}

inline void Scatter(float* field, const Slots& slots, M mask, F value) {
    for (int lane = 0; lane < kLanes; ++lane) {
        if (mask[lane] != 0) {
            field[slots[lane]] = value[lane];
        }
    }
}

inline void Scatter3(const IslandFields& f, uint32_t field, const Slots& slots, M mask,
                     const V3& value) {
    Scatter(f.Field(field), slots, mask, value.x);
    Scatter(f.Field(field + 1), slots, mask, value.y);
    Scatter(f.Field(field + 2), slots, mask, value.z);
}

inline F Load(const float* values) {
    F result;
    std::memcpy(&result, values, sizeof(F));
    return result;
}

inline V3 Load3(const IslandFields& f, uint32_t field, uint32_t first) {
    return {Load(f.Field(field) + first), Load(f.Field(field + 1) + first),
            Load(f.Field(field + 2) + first)};
}

inline void Store(float* values, F value) { std::memcpy(values, &value, sizeof(F)); }

inline void Store3(const IslandFields& f, uint32_t field, uint32_t first, const V3& value) {
    Store(f.Field(field) + first, value.x);
    Store(f.Field(field + 1) + first, value.y);
    Store(f.Field(field + 2) + first, value.z);
}

inline Vec3 Of(const V3& value, int lane) { return {value.x[lane], value.y[lane], value.z[lane]}; }

struct Lanes {
    static constexpr int kWidth = kLanes;

    // Predict: drag relative to the body's drift, gravity, inertia; the
    // substep's start and velocity reference.
    static void Predict(const IslandFields& f, uint32_t count, float substep) {
        const auto h = Splat(substep);
        for (uint32_t first = 0; first < count; first += kLanes) {
            M live;
            for (int lane = 0; lane < kLanes; ++lane) {
                live[lane] = (f.flags[first + lane] & kLive) != 0 ? -1 : 0;
            }
            const M movable = live & (Load(f.Field(kInverseMass) + first) != Splat(0.0f));
            const auto x = Load3(f, kX, first);
            Store3(f, kStart, first, Select(live, x, Load3(f, kStart, first)));
            Store3(f, kVelocityFrom, first, Select(live, x, Load3(f, kVelocityFrom, first)));
            Store3(f, kFrictionSum, first,
                   Select(live, Splat3(0.0f, 0.0f, 0.0f), Load3(f, kFrictionSum, first)));
            const auto drift = Load3(f, kDrift, first);
            const auto velocity = Load3(f, kVelocity, first);
            auto moved = Sub(Scale(Add(velocity, drift), Load(f.Field(kKeep) + first)), drift);
            moved = Add(moved, Scale(Load3(f, kGravity, first), h));
            Store3(f, kVelocity, first, Select(movable, moved, velocity));
            Store3(f, kX, first, Select(movable, Add(x, Scale(moved, h)), x));
        }
    }

    // How far the island has turned each bone from its posed direction at
    // the substep's start, and what that carries: the target and posed
    // directions and the limit space as the bone above turns them, and an
    // offset head (kFixOffsetHead). A pivot particle with a frame is a point
    // of the bone it sits on, no bone: that bone's turn carries its target,
    // and the branch below it turns as that bone does, whatever the pivot's
    // own swing. Depth batches: the bone above (and a pivot's frame) has
    // turned.
    template <typename Particles, typename Batches>
    static void Turn(const IslandFields& f, const Particles& particles, const Batches& depths) {
        for (size_t batch = 0; batch + 1 < depths.offsets.size(); ++batch) {
            for (auto first = depths.offsets[batch]; first < depths.offsets[batch + 1];
                 first += kLanes) {
                const auto lanes = Take(depths.items, first, depths.offsets[batch + 1]);
                const auto& slots = lanes.item;
                const M live = Within(lanes.n) & Flags(f, slots, kLive);
                const M pinned = Flags(f, slots, kPinnedHead);
                const M offset = Flags(f, slots, kOffsetHead);
                const M fixed_head = pinned & ~offset;
                // The turn that carries the particle: its frame's for a
                // pivot particle, else the bone above's.
                Slots parents;
                Slots frames;
                M framed;
                for (int lane = 0; lane < kLanes; ++lane) {
                    const auto& particle = particles[slots[lane]];
                    parents[lane] = fixed_head[lane] != 0 || particle.parent == UINT32_MAX
                                        ? slots[lane]
                                        : particle.parent;
                    framed[lane] = particle.frame != UINT32_MAX ? -1 : 0;
                    frames[lane] = framed[lane] != 0 ? particle.frame : parents[lane];
                }
                const M identity = fixed_head & ~framed;
                Mat above;
                for (int column = 0; column < 3; ++column) {
                    for (int row = 0; row < 3; ++row) {
                        above.m[column][row] =
                            Select(identity, Splat(column == row ? 1.0f : 0.0f),
                                   Gather(f.Field(kTurn + column * 3 + row), frames));
                    }
                }
                const auto from = Rotate(above, Gather3(f, kPosed, slots));
                auto head =
                    Select(pinned, Gather3(f, kHead, slots), Gather3(f, kStart, parents));
                if (Any(live & offset)) {
                    // Where the parent bone, turned from its head's place at
                    // the substep's start, carries the offset head.
                    const M parent_pinned = Flags(f, parents, kPinnedHead);
                    Slots grandparents;
                    for (int lane = 0; lane < kLanes; ++lane) {
                        const auto above_parent = particles[parents[lane]].parent;
                        grandparents[lane] = parent_pinned[lane] != 0 || above_parent == UINT32_MAX
                                                 ? parents[lane]
                                                 : above_parent;
                    }
                    const auto carried = Add(
                        Select(parent_pinned, Gather3(f, kHead, parents),
                               Gather3(f, kStart, grandparents)),
                        Rotate(above, Gather3(f, kHeadOffset, slots)));
                    Scatter3(f, kHead, slots, live & offset, carried);
                    head = Select(offset, carried, head);
                }
                const auto swing = RotationBetween(
                    from, Normalize(Sub(Gather3(f, kStart, slots), head), from));
                const auto turn = Multiply(swing, above);
                for (int column = 0; column < 3; ++column) {
                    for (int row = 0; row < 3; ++row) {
                        Scatter(f.Field(kTurn + column * 3 + row), slots, live,
                                Select(framed, above.m[column][row], turn.m[column][row]));
                    }
                }
                Scatter3(f, kPosedTurned, slots, live, from);
                Scatter3(f, kAim, slots, live, Rotate(above, Gather3(f, kDirection, slots)));
                const M limited = live & Flags(f, slots, kLimited);
                if (Any(limited)) {
                    Scatter3(f, kLimitXTurned, slots, limited,
                             Rotate(above, Gather3(f, kLimitX, slots)));
                    Scatter3(f, kLimitYTurned, slots, limited,
                             Rotate(above, Gather3(f, kLimitY, slots)));
                    Scatter3(f, kLimitZTurned, slots, limited,
                             Rotate(above, Gather3(f, kLimitZ, slots)));
                }
            }
        }
    }

    // Moves b from a to rest apart, each by its inverse mass, where it
    // applies (pull in spring_physics.cc).
    static void Pull(M where, V3& a, F a_weight, V3& b, F b_weight, F rest, F compliance,
                     F substep_squared) {
        const auto delta = Sub(b, a);
        const auto length = Length(delta);
        const auto weight = a_weight + b_weight + compliance / substep_squared;
        const M applies = where & (length > Splat(kEpsilon)) & (weight > Splat(0.0f));
        const auto move = Scale(delta, (rest - length) / (weight * length));
        a = Select(applies, Sub(a, Scale(move, a_weight)), a);
        b = Select(applies, Add(b, Scale(move, b_weight)), b);
    }

    // Along each chain the bone's length and bending, the stiffness toward
    // the animated direction as the bones above now turn it, the tether, the
    // angle limit (limit(slot, head, x) returns x limited); each correction's
    // velocity share stays out of a cloth piece's velocity. fixes: the
    // kFix* bits under measurement (spring_physics.cc).
    template <typename Particles, typename Batches, typename Limit>
    static void Chain(const IslandFields& f, const Particles& particles, const Batches& chains,
                      float substep_squared, uint32_t fixes, const Limit& limit) {
        const auto squared = Splat(substep_squared);
        const bool current = (fixes & kFixCurrentTurn) != 0;
        const bool head_reaction = (fixes & kFixHeadReaction) != 0;
        const bool bend_reaction = (fixes & kFixBendReaction) != 0;
        const bool one_way = (fixes & (kFixOneWayStrands | kFixOneWayCloth)) != 0;
        for (size_t batch = 0; batch + 1 < chains.offsets.size(); ++batch) {
            for (auto first = chains.offsets[batch]; first < chains.offsets[batch + 1];
                 first += kLanes) {
                const auto lanes = Take(chains.items, first, chains.offsets[batch + 1]);
                const auto& slots = lanes.item;
                const auto weight = Gather(f.Field(kInverseMass), slots);
                const M active = Within(lanes.n) & Flags(f, slots, kLive) & (weight != Splat(0.0f));
                if (!Any(active)) {
                    continue;
                }
                const M pinned = Flags(f, slots, kPinnedHead);
                Slots parents;
                M piece;
                M parent_piece;
                for (int lane = 0; lane < kLanes; ++lane) {
                    const auto& particle = particles[slots[lane]];
                    parents[lane] =
                        pinned[lane] != 0 || particle.parent == UINT32_MAX ? slots[lane]
                                                                          : particle.parent;
                    piece[lane] = particle.piece ? -1 : 0;
                    parent_piece[lane] = particles[parents[lane]].piece ? -1 : 0;
                }
                const M parent_pinned = Flags(f, parents, kPinnedHead);
                Slots grandparents;
                Slots anchors;
                for (int lane = 0; lane < kLanes; ++lane) {
                    const auto above = particles[parents[lane]].parent;
                    grandparents[lane] =
                        parent_pinned[lane] != 0 || above == UINT32_MAX ? parents[lane] : above;
                    anchors[lane] = f.Word(kAnchor, slots[lane]);
                }
                auto head = Select(pinned, Gather3(f, kHead, slots), Gather3(f, kX, parents));
                // kFixOffsetCurrent: an offset head where the parent bone
                // carries it after the parent's own corrections this substep
                // (Turn placed it as the substep started).
                const M offset = (fixes & kFixOffsetCurrent) != 0 ? active & Flags(f, slots, kOffsetHead)
                                                                   : M{};
                if (Any(offset)) {
                    Slots owner;
                    Slots owner_above;
                    for (int lane = 0; lane < kLanes; ++lane) {
                        const auto parent = particles[slots[lane]].parent;
                        owner[lane] = offset[lane] != 0 ? parent : slots[lane];
                    }
                    const M owner_pinned = Flags(f, owner, kPinnedHead);
                    for (int lane = 0; lane < kLanes; ++lane) {
                        const auto above = particles[owner[lane]].parent;
                        owner_above[lane] =
                            owner_pinned[lane] != 0 || above == UINT32_MAX ? owner[lane] : above;
                    }
                    Mat owner_turn;
                    for (int column = 0; column < 3; ++column) {
                        for (int row = 0; row < 3; ++row) {
                            owner_turn.m[column][row] =
                                Gather(f.Field(kTurn + column * 3 + row), owner);
                        }
                    }
                    const auto owner_head = Select(owner_pinned, Gather3(f, kHead, owner),
                                                   Gather3(f, kX, owner_above));
                    const auto was = Rotate(owner_turn, Gather3(f, kPosed, owner));
                    const auto now = Normalize(Sub(Gather3(f, kX, owner), owner_head), was);
                    const auto carried = Add(
                        owner_head,
                        Rotate(RotationBetween(was, now),
                               Rotate(owner_turn, Gather3(f, kHeadOffset, slots))));
                    head = Select(offset, carried, head);
                }
                auto head_weight =
                    Select(pinned, Splat(0.0f), Gather(f.Field(kInverseMass), parents));
                // kFixOneWayStrands: a strand without lateral links moves
                // no bone above it.
                const M strand = (fixes & kFixOneWayCloth) != 0 ? ~M{}
                                 : one_way                      ? ~Flags(f, slots, kLinked)
                                                                : M{};
                if (one_way) {
                    head_weight = Select(strand, Splat(0.0f), head_weight);
                }
                auto x = Gather3(f, kX, slots);
                auto from = Gather3(f, kVelocityFrom, slots);
                auto parent_from = Gather3(f, kVelocityFrom, parents);
                const auto length = Gather(f.Field(kLength), slots);
                const auto attract = Gather(f.Field(kAttract), slots);
                // The bone's length (length_of).
                const auto head_before = head;
                const auto before = x;
                Pull(active, head, head_weight, x, weight, length, Splat(0.0f), squared);
                from = Select(active & piece,
                              Add(from, Scale(Sub(x, before), Splat(kDistanceVelocityShare))),
                              from);
                parent_from = Select(
                    active & ~pinned & parent_piece,
                    Add(parent_from, Scale(Sub(head, head_before), Splat(kDistanceVelocityShare))),
                    parent_from);
                // Bending toward the animated angle.
                // kFixMagicaAngle: Magica Cloth 2's angle restoration and
                // limit replace the bend, the attraction and the limit here.
                const M classic = (fixes & kFixMagicaAngle) != 0 ? M{} : ~M{};
                const M bend = active & ~pinned & (attract >= Splat(0.0f)) & classic;
                auto above = Select(parent_pinned, Gather3(f, kHead, parents),
                                    Gather3(f, kX, grandparents));
                auto above_weight =
                    Select(parent_pinned, Splat(0.0f), Gather(f.Field(kInverseMass), grandparents));
                if (one_way) {
                    above_weight = Select(strand, Splat(0.0f), above_weight);
                }
                Pull(bend, above, above_weight, x, weight, Gather(f.Field(kBendRest), slots),
                     attract * Splat(kIslandBendShare), squared);
                // The stiffness as an attraction toward the animated
                // direction.
                const M attracted = active & (attract >= Splat(0.0f)) & classic;
                auto aim = Gather3(f, kAim, slots);
                // kFixCurrentTurn: the parent bone's turn since the
                // substep's start (Turn) carries the target and the limit
                // frame on.
                Mat since{};
                const M turned = current ? active & ~pinned : M{};
                const auto parent_now = Normalize(Sub(head, above), aim);
                if (current) {
                    const auto parent_start = Normalize(
                        Sub(Gather3(f, kStart, parents),
                            Select(parent_pinned, Gather3(f, kHead, parents),
                                   Gather3(f, kStart, grandparents))),
                        parent_now);
                    since = RotationBetween(parent_start, parent_now);
                    aim = Select(turned, Rotate(since, aim), aim);
                }
                const auto target = Add(head, Scale(aim, length));
                if (bend_reaction) {
                    // The bend between this bone and the one above: the
                    // tail toward the target, the head and the head above
                    // turning the bone above back by the same torque.
                    const auto error = Sub(target, x);
                    const auto lever =
                        Select(bend, length / Gather(f.Field(kLength), parents), Splat(0.0f));
                    const auto across =
                        Sub(error, Scale(parent_now, Dot(error, parent_now)));
                    const auto head_lever = Splat(1.0f) + lever;
                    const auto total = weight + head_weight * head_lever * head_lever +
                                       above_weight * lever * lever + attract / squared;
                    const auto step = Scale(error, Splat(1.0f) / total);
                    const auto step_across = Scale(across, lever / total);
                    x = Select(attracted, Add(x, Scale(step, weight)), x);
                    head = Select(attracted, Sub(head, Scale(Add(step, step_across), head_weight)),
                                  head);
                    above = Select(attracted, Add(above, Scale(step_across, above_weight)), above);
                } else if (head_reaction) {
                    // The tail toward the target, the head away from it.
                    const auto error = Sub(target, x);
                    const auto total = weight + head_weight + attract / squared;
                    x = Select(attracted, Add(x, Scale(error, weight / total)), x);
                    head = Select(attracted, Sub(head, Scale(error, head_weight / total)), head);
                } else {
                    x = Select(attracted,
                               Add(x, Scale(Sub(target, x),
                                            weight / (weight + attract / squared))),
                               x);
                }
                // The tether to the chain's length.
                const auto anchor = Gather3(f, kHead, anchors);
                const auto reach = Sub(x, anchor);
                const auto distance = Length(reach);
                const auto longest =
                    Gather(f.Field(kArc), slots) * Splat(1.0f + kIslandTetherSlack);
                const M tethered = active & (distance > longest);
                const auto held = Add(anchor, Scale(reach, longest / distance));
                from = Select(tethered & piece,
                              Add(from, Scale(Sub(held, x), Splat(kTetherVelocityShare))), from);
                x = Select(tethered, held, x);
                // The angle limit.
                const M limited = active & Flags(f, slots, kLimited) & classic;
                if (current && Any(limited & turned)) {
                    const M carried = limited & turned;
                    for (const auto field : {kLimitXTurned, kLimitYTurned, kLimitZTurned, kPosedTurned}) {
                        Scatter3(f, field, slots, carried, Rotate(since, Gather3(f, field, slots)));
                    }
                }
                for (int lane = 0; lane < kLanes && Any(limited); ++lane) {
                    if (limited[lane] == 0) {
                        continue;
                    }
                    const auto was = Of(x, lane);
                    const auto now = limit(slots[lane], Of(head, lane), was);
                    x.x[lane] = now[0];
                    x.y[lane] = now[1];
                    x.z[lane] = now[2];
                    if (piece[lane] != 0) {
                        // carry: the reference plus the move's share.
                        from.x[lane] = from.x[lane] + (now[0] - was[0]) * kLimitVelocityShare;
                        from.y[lane] = from.y[lane] + (now[1] - was[1]) * kLimitVelocityShare;
                        from.z[lane] = from.z[lane] + (now[2] - was[2]) * kLimitVelocityShare;
                    }
                }
                Scatter3(f, kX, slots, active, x);
                Scatter3(f, kVelocityFrom, slots, active, from);
                Scatter3(f, kHead, slots, active & pinned, head);
                Scatter3(f, kX, parents, active & ~pinned, head);
                Scatter3(f, kVelocityFrom, parents, active & ~pinned, parent_from);
                Scatter3(f, kHead, parents, bend & parent_pinned, above);
                Scatter3(f, kX, grandparents, bend & ~parent_pinned, above);
            }
        }
    }

    // Lateral links: a toward the point between b and c, by the inverse
    // masses and the point's shares, keeping keep of their error toward the
    // rest length (kIslandLinkStiffness closed per substep of a fixed step)
    // and at most kIslandLinkStretchCap over it. A link whose particles
    // repeat steps alone (one(link)).
    template <typename LinkList, typename Batches, typename One>
    static void Links(const IslandFields& f, const LinkList& links, const Batches& batches,
                      float keep, float cap, const One& one) {
        for (size_t batch = 0; batch + 1 < batches.offsets.size(); ++batch) {
            for (auto first = batches.offsets[batch]; first < batches.offsets[batch + 1];
                 first += kLanes) {
                const auto lanes = Take(batches.items, first, batches.offsets[batch + 1]);
                Slots a;
                Slots b;
                Slots c;
                M has_c;
                M plain = Within(lanes.n);
                F share;
                F rest;
                for (int lane = 0; lane < kLanes; ++lane) {
                    const auto& link = links[lanes.item[lane]];
                    a[lane] = link.a;
                    b[lane] = link.b;
                    has_c[lane] = link.c != UINT32_MAX ? -1 : 0;
                    c[lane] = link.c != UINT32_MAX ? link.c : link.b;
                    share[lane] = link.share;
                    rest[lane] = link.rest;
                    if (lane < lanes.n &&
                        (link.a == link.b || link.a == c[lane] || (has_c[lane] != 0 && link.b == link.c))) {
                        plain[lane] = 0;
                        one(lanes.item[lane]);
                    }
                }
                const M live = plain & Flags(f, a, kLive) & Flags(f, b, kLive) &
                               (~has_c | Flags(f, c, kLive));
                const auto b_share = Select(has_c, Splat(1.0f) - share, Splat(1.0f));
                const auto c_share = Select(has_c, share, Splat(0.0f));
                const auto a_x = Gather3(f, kX, a);
                const auto b_x = Gather3(f, kX, b);
                const auto c_x = Gather3(f, kX, c);
                const auto point = Select(has_c, Lerp(b_x, c_x, share), b_x);
                const auto delta = Sub(point, a_x);
                const auto length = Length(delta);
                const auto a_mass = Gather(f.Field(kInverseMass), a);
                const auto b_mass = Gather(f.Field(kInverseMass), b);
                const auto c_mass = Gather(f.Field(kInverseMass), c);
                const auto weight = a_mass + b_mass * b_share * b_share +
                                    Select(has_c, c_mass * c_share * c_share, Splat(0.0f));
                const M applies = live & (length > Splat(kEpsilon)) & (weight > Splat(0.0f));
                if (!Any(applies)) {
                    continue;
                }
                const auto target =
                    Min(rest + (length - rest) * Splat(keep),
                        rest * Splat(1.0f + cap));
                const auto move = Scale(delta, (length - target) / (weight * length));
                Scatter3(f, kX, a, applies, Add(a_x, Scale(move, a_mass)));
                Scatter3(f, kX, b, applies, Sub(b_x, Scale(move, b_mass * b_share)));
                Scatter3(f, kX, c, applies & has_c, Sub(c_x, Scale(move, c_mass * c_share)));
            }
        }
    }

    // Out of the colliders (tail and bone), the backstop and the front
    // backstop off a cloth piece: lanes find the near colliders a tail
    // touches (or holds) and the backstops that push; entry(slot, k, aimed)
    // and backstop(slot, aimed) step those as the scalar code does; the front
    // backstop is the lanes'. Batches: a particle after its parent.
    template <typename Particles, typename Batches, typename NearList, typename Entry,
              typename Backstop>
    static void Collide(const IslandFields& f, const Particles& particles, const Batches& batches,
                        NearList& near, float sweep_from, float sweep_to, float front_share,
                        float front_ease, bool rings, bool strand_colliders, bool piece_colliders,
                        const Entry& entry, const Backstop& backstop) {
        const auto from_share = Splat(sweep_from);
        const auto own_side = Splat(rings ? kIslandOwnSide : INFINITY);
        const auto to_share = Splat(sweep_to);
        const auto band = Splat(kIslandContactBand);
        for (size_t batch = 0; batch + 1 < batches.offsets.size(); ++batch) {
            for (auto first = batches.offsets[batch]; first < batches.offsets[batch + 1];
                 first += kLanes) {
                const auto lanes = Take(batches.items, first, batches.offsets[batch + 1]);
                const auto& slots = lanes.item;
                const auto weight = Gather(f.Field(kInverseMass), slots);
                const M active = Within(lanes.n) & Flags(f, slots, kLive) & (weight != Splat(0.0f));
                if (!Any(active)) {
                    continue;
                }
                const M pinned = Flags(f, slots, kPinnedHead);
                Slots parents;
                Slots near_first;
                Slots near_count;
                uint32_t rounds = 0;
                M piece;
                for (int lane = 0; lane < kLanes; ++lane) {
                    const auto& particle = particles[slots[lane]];
                    parents[lane] =
                        pinned[lane] != 0 || particle.parent == UINT32_MAX ? slots[lane]
                                                                          : particle.parent;
                    near_first[lane] = f.Word(kNearFirst, slots[lane]);
                    // Linked strands (kLinked, kFixMagicaEdges) meet capsules
                    // with their edges elsewhere.
                    near_count[lane] = active[lane] != 0 && ((f.flags[slots[lane]] & kLinked) != 0
                                                                 ? piece_colliders
                                                                 : strand_colliders)
                                           ? f.Word(kNearCount, slots[lane])
                                           : 0;
                    rounds = std::max(rounds, near_count[lane]);
                    piece[lane] = particle.piece ? -1 : 0;
                }
                const auto hit = Gather(f.Field(kHit), slots);
                const auto direction = Gather3(f, kDirection, slots);
                const auto head_at = [&] {
                    return Select(pinned, Gather3(f, kHead, slots), Gather3(f, kX, parents));
                };
                const auto aimed = Add(head_at(), Scale(Gather3(f, kAim, slots),
                                                        Gather(f.Field(kLength), slots)));
                for (uint32_t k = 0; k < rounds; ++k) {
                    M present;
                    M outside;
                    M plane;
                    M held;
                    F radius;
                    V3 c_head;
                    V3 c_tail;
                    V3 old_head;
                    V3 old_tail;
                    for (int lane = 0; lane < kLanes; ++lane) {
                        present[lane] = k < near_count[lane] ? -1 : 0;
                        // A lane past its own colliders reads the first of
                        // the list (rounds > 0: there is one).
                        const auto& collider =
                            near[present[lane] != 0 ? near_first[lane] + k : 0];
                        outside[lane] = collider.type == bake::SpringColliderType::kOutside ? -1 : 0;
                        plane[lane] = collider.type == bake::SpringColliderType::kPlane ? -1 : 0;
                        held[lane] = collider.active ? -1 : 0;
                        radius[lane] = collider.radius;
                        c_head.x[lane] = collider.head[0];
                        c_head.y[lane] = collider.head[1];
                        c_head.z[lane] = collider.head[2];
                        c_tail.x[lane] = collider.tail[0];
                        c_tail.y[lane] = collider.tail[1];
                        c_tail.z[lane] = collider.tail[2];
                        old_head.x[lane] = collider.old_head[0];
                        old_head.y[lane] = collider.old_head[1];
                        old_head.z[lane] = collider.old_head[2];
                        old_tail.x[lane] = collider.old_tail[0];
                        old_tail.y[lane] = collider.old_tail[1];
                        old_tail.z[lane] = collider.old_tail[2];
                    }
                    const auto x = Gather3(f, kX, slots);
                    const auto head = head_at();
                    // A plane, an inside capsule: pushed at all.
                    const auto plane_normal = Normalize(Sub(c_tail, c_head), direction);
                    const M plane_push = plane & (hit - Dot(Sub(x, c_head), plane_normal) > Splat(0.0f));
                    const auto room = Max(radius - hit, Splat(0.0f));
                    const M inside_push =
                        ~outside & ~plane &
                        (Length(Sub(x, ClosestOnSegment(x, c_head, c_tail))) > room);
                    // An outside capsule swept over the substep: the tail
                    // pushed or held, else the bone.
                    const auto reach = radius + hit;
                    const auto a0 = Lerp(old_head, c_head, from_share);
                    const auto a1 = Lerp(old_tail, c_tail, from_share);
                    const auto b0 = Lerp(old_head, c_head, to_share);
                    const auto b1 = Lerp(old_tail, c_tail, to_share);
                    const auto t = ShareOnSegment(x, a0, a1);
                    const auto normal = IslandPushNormal(
                        Sub(x, Lerp(a0, a1, t)), Sub(aimed, ClosestOnSegment(aimed, a0, a1)),
                        direction, reach, own_side);
                    const auto gap = Dot(Sub(x, Lerp(b0, b1, t)), normal) - reach;
                    const M tail = (gap < Splat(0.0f)) | (held & (gap < band));
                    const M head_outside =
                        ~(Length(Sub(head, ClosestOnSegment(head, b0, b1))) < reach);
                    const auto bone = ClosestBetweenSegments(head, x, a0, a1);
                    const M inner = ~((bone.p <= Splat(kMinBoneContactShare)) | (bone.p >= Splat(1.0f)));
                    const auto on_bone = Lerp(head, x, bone.p);
                    const auto on_old = Lerp(a0, a1, bone.q);
                    const auto rest = ClosestBetweenSegments(head, aimed, a0, a1);
                    const auto bone_normal = IslandPushNormal(
                        Sub(on_bone, on_old), Sub(Lerp(head, aimed, rest.p), Lerp(a0, a1, rest.q)),
                        direction, reach, own_side);
                    const auto on_new = Lerp(b0, b1, bone.q);
                    const M in_reach = ~(Dot(Sub(on_bone, on_old), bone_normal) -
                                             Dot(Sub(on_new, on_old), bone_normal) >
                                         reach + hit);
                    const auto depth = reach - Dot(Sub(on_bone, on_new), bone_normal);
                    const M bone_touch = head_outside & inner & in_reach &
                                         ((depth > Splat(0.0f)) | (held & (depth > -band)));
                    const M work =
                        present & (plane_push | inside_push | (outside & (tail | bone_touch)));
                    for (int lane = 0; lane < kLanes; ++lane) {
                        if (present[lane] == 0) {
                            continue;
                        }
                        if (work[lane] != 0) {
                            entry(slots[lane], near_first[lane] + k, Of(aimed, lane));
                        } else if (outside[lane] != 0) {
                            near[near_first[lane] + k].active = false;
                        }
                    }
                }
                // The backstop: no closer to its capsule's axis than the
                // animated tail less the allowance, nor than its surface.
                const M backstopped = active & Flags(f, slots, kBackstop);
                if (Any(backstopped)) {
                    const auto x = Gather3(f, kX, slots);
                    const auto capsule_head = Gather3(f, kBackstopHead, slots);
                    const auto capsule_tail = Gather3(f, kBackstopTail, slots);
                    const auto side = Sub(aimed, ClosestOnSegment(aimed, capsule_head, capsule_tail));
                    const auto radius = Gather(f.Field(kBackstopRadius), slots);
                    const auto surface =
                        rings ? radius + (Gather(f.Field(kBackstopTailRadius), slots) - radius) *
                                             ShareOnSegment(x, capsule_head, capsule_tail) +
                                    hit
                              : Splat(INFINITY);
                    const auto minimum =
                        Min(Length(side) - Gather(f.Field(kBackstopAllowance), slots), surface);
                    const auto distance =
                        Length(Sub(x, ClosestOnSegment(x, capsule_head, capsule_tail)));
                    const M held = Flags(f, slots, kBackstopActive);
                    const M positive = minimum > Splat(0.0f);
                    const M work = backstopped & positive &
                                   ((distance < minimum) | (held & (distance < minimum + band)));
                    for (int lane = 0; lane < kLanes; ++lane) {
                        if (work[lane] != 0) {
                            backstop(slots[lane], Of(aimed, lane));
                        } else if (backstopped[lane] != 0) {
                            f.flags[slots[lane]] &= ~kBackstopActive;
                        }
                    }
                }
                // Off a cloth piece, the front backstop holds along with the
                // colliders (hold_front).
                const auto front = Gather(f.Field(kFront), slots);
                const M fronted = active & ~piece & (front > Splat(0.0f));
                if (Any(fronted)) {
                    const auto x = Gather3(f, kX, slots);
                    const auto outward = Gather3(f, kOutward, slots);
                    const auto behind = Splat(-kFrontBackstopAllowance) -
                                        Dot(Sub(x, Gather3(f, kBase, slots)), outward);
                    const M pulled = fronted & (behind > Splat(0.0f));
                    Scatter3(f, kX, slots, pulled,
                             Add(x, Scale(outward, Min(behind * Splat(front_share) * front,
                                                       Splat(front_ease)))));
                }
            }
        }
    }

    // The blocks (EnvironmentBlocks) near the island (near: a bit per block):
    // lanes find the particles inside a block they reach (kBoxMask) widened by
    // their clearance (the hit radius, at most kFloorClearance) and the
    // nearest face whose outside their head or their place at the substep's
    // start is on (spring_physics.cc BoxPushOut); push(slot, block, normal,
    // depth) moves them as the scalar code does, block by block. Batches: a
    // particle after its parent.
    template <typename Particles, typename Batches, typename Push>
    static void Blocks(const IslandFields& f, const Particles& particles, const Batches& batches,
                       const EnvironmentBlocks& blocks, uint32_t near, const Push& push) {
        const auto cap = Splat(kFloorClearance);
        const auto none = Splat(INFINITY);
        for (size_t batch = 0; batch + 1 < batches.offsets.size(); ++batch) {
            for (auto first = batches.offsets[batch]; first < batches.offsets[batch + 1];
                 first += kLanes) {
                const auto lanes = Take(batches.items, first, batches.offsets[batch + 1]);
                const auto& slots = lanes.item;
                const auto weight = Gather(f.Field(kInverseMass), slots);
                const M active = Within(lanes.n) & Flags(f, slots, kLive) & (weight != Splat(0.0f));
                Slots masks;
                uint32_t any = 0;
                for (int lane = 0; lane < kLanes; ++lane) {
                    masks[lane] = active[lane] != 0 ? f.Word(kBoxMask, slots[lane]) & near : 0u;
                    any |= masks[lane];
                }
                if (any == 0) {
                    continue;
                }
                const M pinned = Flags(f, slots, kPinnedHead);
                Slots parents;
                for (int lane = 0; lane < kLanes; ++lane) {
                    const auto& particle = particles[slots[lane]];
                    parents[lane] =
                        pinned[lane] != 0 || particle.parent == UINT32_MAX ? slots[lane] : particle.parent;
                }
                const auto clearance = Min(Gather(f.Field(kHit), slots), cap);
                const auto head = Select(pinned, Gather3(f, kHead, slots), Gather3(f, kX, parents));
                const auto from = Gather3(f, kStart, slots);
                for (uint32_t block = 0; block < blocks.count; ++block) {
                    if ((any >> block & 1u) == 0) {
                        continue;
                    }
                    M inside;
                    for (int lane = 0; lane < kLanes; ++lane) {
                        inside[lane] = (masks[lane] >> block & 1u) != 0 ? -1 : 0;
                    }
                    const auto x = Gather3(f, kX, slots);
                    const auto center = Splat3(blocks.center[0][block], blocks.center[1][block],
                                               blocks.center[2][block]);
                    auto best = none;
                    auto normal = Splat3(0.0f, 0.0f, 0.0f);
                    for (int axis = 0; axis < 3; ++axis) {
                        const auto unit = Splat3(blocks.unit[axis * 3][block], blocks.unit[axis * 3 + 1][block],
                                                 blocks.unit[axis * 3 + 2][block]);
                        const auto half = Splat(blocks.half[axis][block]);
                        const auto along = Dot(Sub(x, center), unit);
                        const auto reach = half + clearance;
                        inside = inside & (Abs(along) < reach);
                        for (const auto& outside : {head, from}) {
                            const auto beyond = Dot(Sub(outside, center), unit);
                            const auto side = Select(beyond > Splat(0.0f), Splat(1.0f), Splat(-1.0f));
                            const auto move = Abs(side * reach - along);
                            const M better = (Abs(beyond) > half) & (move < best);
                            best = Select(better, move, best);
                            normal = Select(better, Scale(unit, side), normal);
                        }
                    }
                    const M work = inside & (best < none);
                    for (int lane = 0; lane < kLanes; ++lane) {
                        if (work[lane] != 0) {
                            push(slots[lane], block, Of(normal, lane), best[lane]);
                        }
                    }
                }
            }
        }
    }

    // Lateral links against the capsules near their first tail (edge mode):
    // lanes find the edges a capsule pushes; edge(link, k) pushes them as
    // the scalar code does. Batches: the links' own.
    template <typename LinkList, typename Batches, typename NearList, typename Edge>
    static void LinkEdges(const IslandFields& f, const LinkList& links, const Batches& batches,
                          const NearList& near, float sweep_from, float sweep_to,
                          const Edge& edge) {
        const auto from_share = Splat(sweep_from);
        const auto to_share = Splat(sweep_to);
        for (size_t batch = 0; batch + 1 < batches.offsets.size(); ++batch) {
            for (auto first = batches.offsets[batch]; first < batches.offsets[batch + 1];
                 first += kLanes) {
                const auto lanes = Take(batches.items, first, batches.offsets[batch + 1]);
                Slots a;
                Slots b;
                Slots c;
                M has_c;
                F share;
                for (int lane = 0; lane < kLanes; ++lane) {
                    const auto& link = links[lanes.item[lane]];
                    a[lane] = link.a;
                    b[lane] = link.b;
                    has_c[lane] = link.c != UINT32_MAX ? -1 : 0;
                    c[lane] = link.c != UINT32_MAX ? link.c : link.b;
                    share[lane] = link.share;
                }
                const M live = Within(lanes.n) & Flags(f, a, kLive) & Flags(f, b, kLive) &
                               (~has_c | Flags(f, c, kLive));
                if (!Any(live)) {
                    continue;
                }
                Slots near_first;
                Slots near_count;
                uint32_t rounds = 0;
                for (int lane = 0; lane < kLanes; ++lane) {
                    near_first[lane] = f.Word(kNearFirst, a[lane]);
                    near_count[lane] = live[lane] != 0 ? f.Word(kNearCount, a[lane]) : 0;
                    rounds = std::max(rounds, near_count[lane]);
                }
                const auto b_share = Select(has_c, Splat(1.0f) - share, Splat(1.0f));
                const auto c_share = Select(has_c, share, Splat(0.0f));
                const auto hit = Gather(f.Field(kHit), a);
                const auto a_mass = Gather(f.Field(kInverseMass), a);
                const auto b_mass = Gather(f.Field(kInverseMass), b);
                const auto c_mass = Gather(f.Field(kInverseMass), c);
                for (uint32_t k = 0; k < rounds; ++k) {
                    M present;
                    F radius;
                    V3 c_head;
                    V3 c_tail;
                    V3 old_head;
                    V3 old_tail;
                    for (int lane = 0; lane < kLanes; ++lane) {
                        const auto& collider =
                            near[k < near_count[lane] ? near_first[lane] + k : 0];
                        present[lane] = k < near_count[lane] &&
                                                collider.type == bake::SpringColliderType::kOutside
                                            ? -1
                                            : 0;
                        radius[lane] = collider.radius;
                        c_head.x[lane] = collider.head[0];
                        c_head.y[lane] = collider.head[1];
                        c_head.z[lane] = collider.head[2];
                        c_tail.x[lane] = collider.tail[0];
                        c_tail.y[lane] = collider.tail[1];
                        c_tail.z[lane] = collider.tail[2];
                        old_head.x[lane] = collider.old_head[0];
                        old_head.y[lane] = collider.old_head[1];
                        old_head.z[lane] = collider.old_head[2];
                        old_tail.x[lane] = collider.old_tail[0];
                        old_tail.y[lane] = collider.old_tail[1];
                        old_tail.z[lane] = collider.old_tail[2];
                    }
                    if (!Any(present)) {
                        continue;
                    }
                    const auto a_x = Gather3(f, kX, a);
                    const auto b_x = Gather3(f, kX, b);
                    const auto end = Select(has_c, Lerp(b_x, Gather3(f, kX, c), share), b_x);
                    const auto a0 = Lerp(old_head, c_head, from_share);
                    const auto a1 = Lerp(old_tail, c_tail, from_share);
                    const auto shares = ClosestBetweenSegments(a_x, end, a0, a1);
                    const M inner = ~((shares.p <= Splat(0.0f)) | (shares.p >= Splat(1.0f)));
                    const auto on_edge = Lerp(a_x, end, shares.p);
                    const auto on_old = Lerp(a0, a1, shares.q);
                    const auto apart = Sub(on_edge, on_old);
                    const auto length = Length(apart);
                    const M apart_enough = length > Splat(1e-9f);
                    const auto normal = Scale(apart, Splat(1.0f) / length);
                    const auto on_new = Lerp(Lerp(old_head, c_head, to_share),
                                             Lerp(old_tail, c_tail, to_share), shares.q);
                    const auto reach = radius + hit;
                    const M in_reach =
                        ~(length - Dot(Sub(on_new, on_old), normal) > reach + hit);
                    const auto depth = reach - Dot(Sub(on_edge, on_new), normal);
                    const auto g0 = Splat(1.0f) - shares.p;
                    const auto g1 = shares.p * b_share;
                    const auto g2 = shares.p * c_share;
                    const auto total = a_mass * g0 * g0 + b_mass * g1 * g1 +
                                       Select(has_c, c_mass * g2 * g2, Splat(0.0f));
                    const M work = present & inner & apart_enough & in_reach &
                                   (depth > Splat(0.0f)) & (total > Splat(0.0f));
                    for (int lane = 0; lane < kLanes; ++lane) {
                        if (work[lane] != 0) {
                            edge(lanes.item[lane], near_first[lane] + k);
                        }
                    }
                }
            }
        }
    }

    // Contacts between segments: lanes find the pairs within reach (or
    // holding); pair(position) steps those as the scalar code does, the
    // others let go. Batches: per step over the candidates.
    template <typename PairList, typename Particles, typename Batches, typename Pair>
    static void Pairs(const IslandFields& f, const PairList& pairs, const Particles& particles,
                      std::span<const uint32_t> candidates, std::span<uint8_t> active,
                      const Batches& batches,
                      const Pair& pair) {
        const auto band = Splat(kIslandContactBand);
        for (size_t batch = 0; batch + 1 < batches.offsets.size(); ++batch) {
            for (auto first = batches.offsets[batch]; first < batches.offsets[batch + 1];
                 first += kLanes) {
                const auto lanes = Take(batches.items, first, batches.offsets[batch + 1]);
                Slots a;
                Slots b;
                Slots a_above;
                Slots b_above;
                F distance;
                M held;
                for (int lane = 0; lane < kLanes; ++lane) {
                    const auto k = candidates[lanes.item[lane]];
                    a[lane] = pairs[k].a;
                    b[lane] = pairs[k].b;
                    distance[lane] = pairs[k].distance;
                    held[lane] = active[k] != 0 ? -1 : 0;
                    a_above[lane] = particles[a[lane]].parent;
                    b_above[lane] = particles[b[lane]].parent;
                }
                const M a_pinned = Flags(f, a, kPinnedHead);
                const M b_pinned = Flags(f, b, kPinnedHead);
                for (int lane = 0; lane < kLanes; ++lane) {
                    if (a_pinned[lane] != 0 || a_above[lane] == UINT32_MAX) {
                        a_above[lane] = a[lane];
                    }
                    if (b_pinned[lane] != 0 || b_above[lane] == UINT32_MAX) {
                        b_above[lane] = b[lane];
                    }
                }
                const auto a_head = Select(a_pinned, Gather3(f, kHead, a), Gather3(f, kX, a_above));
                const auto b_head = Select(b_pinned, Gather3(f, kHead, b), Gather3(f, kX, b_above));
                const auto a_x = Gather3(f, kX, a);
                const auto b_x = Gather3(f, kX, b);
                const auto shares = ClosestBetweenSegments(a_head, a_x, b_head, b_x);
                const auto apart = Length(Sub(Lerp(a_head, a_x, shares.p), Lerp(b_head, b_x, shares.q)));
                const M work = Within(lanes.n) & (~(apart >= distance) | (held & (apart < distance + band)));
                for (int lane = 0; lane < lanes.n; ++lane) {
                    if (work[lane] != 0) {
                        pair(lanes.item[lane]);
                    } else {
                        active[candidates[lanes.item[lane]]] = 0;
                    }
                }
            }
        }
    }
};
