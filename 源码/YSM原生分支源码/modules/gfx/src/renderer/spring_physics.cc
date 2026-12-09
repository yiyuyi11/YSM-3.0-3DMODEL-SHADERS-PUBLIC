// Spring math never fuses a multiply and an add: the SIMD lanes
// (spring_lanes.inc, AVX2 among them) repeat the scalar steps bit for bit.
#pragma STDC FP_CONTRACT OFF

#include <algorithm>
#include <array>
#include <cfloat>
#include <chrono>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <map>
#include <numeric>
#include <span>
#include <utility>
#include <vector>

#include <cglm/mat3.h>
#include <cglm/mat4.h>

#include "gfx/renderer/model_state.h"

// Spring bones follow the VRM SpringBone model: each joint keeps its tail's
// current and previous position, integrates inertia, stiffness toward the
// animated direction and gravity, keeps the bone length and its angle limit,
// keeps the tail and the bone out of the chain's colliders on the side the
// animation puts them (or inside inside-colliders, or in front of planes),
// then rotates the joint's subtree about its pivot so the bone points at the
// tail. Joints run in baked order, so a parent's rotation is in place before
// its children step. A chain with a center bone keeps its tails in that
// bone's space: the center's motion carries them instead of swinging them.
// Inertia limits (anti-clip, after MagicaCloth's world rotation / movement
// speed limits): the model's turn and travel beyond a speed, and a damping
// share of the rest, carry every tail with the model instead of leaving it
// behind in the world, so a snap turn does not fling cloth through the body.
// A joint's body carry gives its tail that share of every change in the
// body's velocity (a start, a stop, a turn, a jump, a landing) at once and
// leaves only the rest to its inertia, so cloth tuned to swing slowly stops
// with the body and swings back from where it trailed, instead of flying on
// past its rest with the run's momentum. Unlike the damping share above,
// which carries all travel alike and so also weakens the wind that trails a
// running tail, steady travel stays inertial; the carry takes its share of
// the motion the inertia limits leave (the shares multiply).
// Colliders on simulated bones stay at their animated pose, as Magica Cloth 2
// reads them after the animator (kFixAnimatedColliders; without it they are
// posed as the previous fixed step left their bones), and a joint never
// collides with the colliders its own swing carries. A joint with a backstop
// (anti-clip, after MagicaCloth's) keeps its tail at most an allowance closer
// to a body proxy capsule's axis than the animated pose puts it, so a swing
// can follow the body but not sink into it. A joint with a leg sync
// (anti-clip, after Kawaii Physics' sync bone) has its animated tail moved
// out by a share of how far a leg would carry its rest tail into it. Linked
// chains (anti-clip, after Kawaii Physics' bone constraints: neighbouring hem
// chains) step level by level: the level's joints integrate and collide,
// links between their tails limit stretch firmly and compression loosely and
// keep points along them out of the chains' colliders, the tails collide
// again, the links pull them back into their limits with the bone lengths
// restored last, and only then do the bones turn; linked joints are drawn at
// their latest step.
// The cloth island (opt-in: joints with a cloth group, every joint below them
// and their links) is one XPBD system (Macklin et al.: XPBD; Small Steps)
// instead: its tails are particles hanging from pinned heads (the posed bones
// above the island), stepped together after the other joints in
// kIslandSubsteps substeps of one constraint pass each: drag relative to the
// body's drift and gravity predict, then the bone lengths, bending toward the
// animated angle, the joint stiffness as an attraction toward the animated
// direction (the bones above turned as the island swings them), a tether to
// the chain's length, angle limits, links, the colliders and backstops, and
// contacts between the segment pairs the model bakes (cloth_pairs; a pair
// whose chains' bounds, own bounds and bones at the step's start are out of
// reach skips the step). Two segments of one layer (or without layers) are
// pushed apart by their inverse masses at once instead of one joint after
// the other; of two layers only the higher one's segment moves, out along the
// lower one's outward direction as its bone carries it, so neither flips
// sides nor pushes the other back. Contacts then drop the normal velocity
// relative to the surface they touched and keep kContactFriction of the
// slide less per fixed step; a contact the latest step touched holds within
// kIslandContactBand (friction, no approach, no push). The tails then turn
// the bones like any other joint's, are drawn at their latest step, and
// restart from the animated pose with the other joints. A model with Magica
// cloth damping (BakedSprings::cloth_damping) steps its cloth pieces as
// Magica Cloth 2 does instead (see kDistanceVelocityShare and below).
// Every state of a model shares the model's step plans (SpringPlan: the
// bones a step reads, the island's particles, pairs and links, the linked
// chains' levels), built once per model and solver form, ahead of the first
// extraction where the host prepares them (PrepareSprings). Crowd tiers
// (SetSpringTier) turn a state's island off, so its joints step as the
// default springs with the links the island replaced
// (BakedSprings::default_form), coarsen the default springs' fixed step, or
// hold every chain; the tails carry over at their speed and the drawn tails
// blend from where the old form drew them.
// The island keeps its particles field by field (SpringIsland: x[], y[], z[]
// per vector) and steps its substep phases kLanes particles, links or segment
// pairs at a time (spring_lanes.inc: SSE4.1 four wide, AVX2 eight, the base
// instruction set four): the plan batches them so that no two items of a
// batch touch one particle and each comes after the items before it that
// touch its particles, and the lanes repeat the scalar operations in their
// order, so the island steps bit for bit as one by one.
namespace ysm::gfx::renderer {
namespace {
constexpr float kModelUnit = 1.0f / 16.0f;
// Longer gaps (hitches, paused games) integrate as this many seconds.
constexpr float kMaxStepSeconds = 0.1f;
// Springs integrate in steps of this length whatever the extraction rate. The
// tail velocity is the last step's displacement, which assumes equal steps;
// hosts extract unevenly (a shader pack's shadow pass extracts a second time a
// few milliseconds after the main pass), and uneven steps make the tails
// overshoot and fall back on alternate frames. Draws between steps
// interpolate the last two steps. The cloth island instead divides each
// extraction's time into equal steps near this length (StepSprings), its
// velocity kept per second and its constraints' stiffness per second alike.
constexpr float kFixedStepSeconds = 1.0f / 120.0f;
// Time constant of the body velocity estimate unless the model sets one
// (SpringBones body_velocity_seconds). A frame's body motion arrives with one
// of its extractions and the others see none; smoothing over several
// extractions keeps the estimate steady. It also lags: after a stop or a
// landing the drag (see kAirDrag) keeps carrying the tails on with the old
// velocity for about this long, which flings them past their rest.
constexpr float kBodyVelocitySeconds = 0.1f;
// Drag is defined per frame at this rate and rescaled to the actual step.
constexpr float kDragReferenceHz = 60.0f;
// VRM SpringBone damps tail velocity relative to the world, which makes any
// steady movement push the tails back like a strong wind; Minecraft moves at
// sprint speed for long stretches. Drag acts on velocity relative to the
// body's translation instead, keeping this fraction as air drag unless the
// joint sets its own (air_drag). Rotation stays world-relative, so turning
// still swings.
constexpr float kAirDrag = 0.15f;
// A tail pushed out of one collider can land inside another (hair on a
// shoulder and a backpack), and turning a bone out of one collider can move
// its tail into another; passes repeat until none overlaps, up to this many.
constexpr int kCollisionPasses = 3;
// Share of the sliding motion a contact removes. Contacts also drop the
// motion along the contact normal, so a tail lying on a moving body part
// (hair on the back, a skirt on the thighs) slides with it instead of
// carrying the push-out into the next step.
constexpr float kContactFriction = 0.4f;
// Cap the speed inherited from the previous pose of a moving contact.
constexpr float kMaxContactSurfaceSpeed = 1.2f;
constexpr float kEpsilon = 1e-6f;
// Bone contacts this close to the joint's head are left to the tail test:
// turning about the head barely moves them.
constexpr float kMinBoneContactShare = 1e-3f;
// Link passes per level (anti-clip links) before the tails collide again:
// limits, then points along links.
constexpr int kLinkIterations = 2;
// Limit passes per level after that collision, each ending at the bone
// lengths: the links have the last word, so contacts and colliders that
// differ between neighbouring chains cannot pull the hem apart; the push-out
// keeps the cloth itself out of the body.
constexpr int kLinkFinalPasses = 4;
// Share of a link's correction a tail in contact with a collider takes
// relative to a free one, so the free neighbour follows the held tail
// instead of dragging it back into the collider.
constexpr float kLinkContactWeight = 0.25f;
// Cloth island: substeps per step, one constraint pass each. The island's
// steps divide each extraction's time evenly into steps near
// kFixedStepSeconds (StepSprings).
constexpr int kIslandSubsteps = 4;
// A particle stays within its chain's length, and this share more, of the
// chain's pinned head.
constexpr float kIslandTetherSlack = 0.02f;
// Bending compliance as a share of the pose attraction's.
constexpr float kIslandBendShare = 1.0f;
// The cloth group of cloth proper (SpringJoint::cloth_group: 1 headwear, 2
// cloth): its laterally linked strands make the cloth pieces.
constexpr uint32_t kClothGroupCloth = 2;
// Lateral links between island strands (Magica Cloth's horizontal distance
// edges, DistanceConstraint.cs): each substep of a kFixedStepSeconds step
// closes this share of their error toward the rest length (SubstepShare at
// other steps), a quarter of the vertical stiffness, and none stays
// longer than its rest length and this share more. Compliant rather than near
// rigid: closed skirt rings with stiffer links (a half, a tenth) held the hems
// stiff and kept them oscillating at rest.
constexpr float kIslandLinkStiffness = 0.25f;
constexpr float kIslandLinkStretchCap = 0.28f;
// humanoid.json "cloth_softness" (BakedSprings::cloth_softness, 0..1) moves
// the lateral links' stiffness toward kIslandSoftLinkStiffness
// (geometrically) and their cap toward kIslandSoftLinkStretchCap (linearly):
// looser cloth that swings further, qipaos and long skirts.
constexpr float kIslandSoftLinkStiffness = 0.1f;
constexpr float kIslandSoftLinkStretchCap = 0.6f;
// A front piece's tail (rest outward toward the front) stays no more than
// kFrontBackstopAllowance behind its animated place along its outward
// direction (Magica Cloth's MotionConstraint backstop): each substep of a
// kFixedStepSeconds step pulls kFrontBackstopStiffness of the excess back
// (SubstepShare at other steps). The backstop eases off as a leg
// capsule comes within kFrontBackstopEase of the animated tail (deep squats,
// crossing steps), so it never wedges the cloth between the legs, and while
// the tail lies between two capsules (between the thighs: the unit offsets
// from their axes, at the step's start, have a dot product below
// kFrontBackstopGap, fully off at right angles or beyond): cloth may enter
// the gap between the legs.
constexpr float kFrontBackstopAllowance = 0.02f;
constexpr float kFrontBackstopStiffness = 0.3f;
constexpr float kFrontBackstopEase = 0.03f;
constexpr float kFrontBackstopGap = 0.5f;
// With Magica cloth damping, cloth pieces (SpringIslandParticle::piece) solve
// as Magica Cloth 2 does; independent tails, headwear and hair, and every
// particle of a model without it, keep the plain XPBD step. Magica
// Cloth's velocity attenuation (SystemDefine.cs, MotionConstraint.cs
// defaults): the share of a correction that also moves the velocity
// reference, so it does not turn into velocity. Distance along a strand (bone
// lengths, bending), tether, angle limit, motion (the backstops). Corrections
// between strands (lateral links, cloth pairs) and collisions move only the
// position, so their speed is taken away; the stiffness toward the animated
// direction stays a spring (no share): it is the island's restoring force.
constexpr float kDistanceVelocityShare = 0.3f;
constexpr float kTetherVelocityShare = 0.7f;
constexpr float kLimitVelocityShare = 0.9f;
constexpr float kBackstopVelocityShare = 0.95f;
// Magica Cloth's contact friction (ColliderCollisionConstraint.cs,
// SimulationManagerNormal.cs, defaults), per step of its 90 Hz simulation: a
// contact's friction is 1 and fades to kFrictionFade of itself each step after
// it ends. Sliding slower than kStaticFrictionSpeed (model units per second)
// over the surface, a tail's stick builds by kStickBuild a step; faster, it
// drops by the excess over kStickSlideSpeed, at least kStickDrop a step; out
// of contact by kStickDrop a step. The stick takes that share of the step's
// slide back. Dynamic friction slows a tail by kDynamicFriction f a step,
// moving into the surface fully, along it by 3/4, away from it not at all.
// Magica's particle speed limit holds a tail to kParticleSpeedLimit relative to
// the body (model space): the run's travel, which its air drag share trails,
// and the body carry move the tail with the body and stay exempt.
constexpr float kFrictionStepRate = 90.0f;
constexpr float kFrictionFade = 0.6f;
constexpr float kStaticFrictionSpeed = 0.05f;
constexpr float kStickBuild = 0.04f;
constexpr float kStickDrop = 0.05f;
constexpr float kStickSlideSpeed = 0.2f;
constexpr float kDynamicFriction = 0.05f;
constexpr float kParticleSpeedLimit = 4.0f;
// A tail left deeper than this in a capsule after a step's projections counts
// as a residual penetration (model units).
constexpr float kResidualDepth = 0.001f;
// How far beyond its step's predicted motion a particle may get, model units:
// colliders and segments farther away skip its substeps.
constexpr float kIslandMargin = 0.02f;
// A contact near a pinned head moves its segment's free end as if it were at
// least this squared share of the way along: the pin cannot lever the tail
// away (a contact moves the tail at most twice its depth; one nearer the pin
// takes several substeps).
constexpr float kIslandMinLever = 0.25f;
// A contact holds while its tail (or segment) stays within this much (model
// units) of the surface: it keeps the tail from approaching and its friction,
// without a push, so cloth resting on a moving leg does not touch, free and
// touch again.
constexpr float kIslandContactBand = 0.0025f;
// A cloth island collider or backstop pushes a tail (or its bone) out on its
// own side of the capsule while it lies at least this share of their reach
// from the axis, so cloth between the thighs or through a slit stays there;
// only a deeper one (a swing or the animation carried it across) goes out on
// the side the animated pose has it.
constexpr float kIslandOwnSide = 0.5f;
// A cloth island collider or backstop moves a tail (or its bone) across its
// capsule, out on the animated side, at most this much per second (model
// units): what a fast swing or the animation carried into a leg eases back
// out over a few frames instead of snapping through it.
constexpr float kIslandEaseSpeed = 1.5f;
// Seated: a collider whose bone the animation has turned far out of the frame
// a joint hangs in (a thigh raised to sit, the hip flexed past about 60
// degrees) leaves the joint's standing rules behind. Those place the cloth by
// its animated pose (the side a contact or backstop pushes a tail out on, the
// backstop's clearance, the swing limits), and the animated pose of a skirt
// hangs straight down through a horizontal thigh: the rules flung the hem
// under the thigh and back every step, and held the hem's sides up at their
// standing clearance. Over the turn between the two bones' animated poses
// from acos kSeatCosineFrom (50 degrees) to acos kSeatCosineTo (70) the joint
// goes from standing to seated (SeatShare 0 to 1): such a collider and the
// backstop push out on the tail's own side (SeatedOwnSide), across a capsule
// at most kIslandEaseSpeed (SeatedEase), the backstop keeps only the
// capsule's surface, and the swing limits let go, so the skirt rests on the
// thigh. A seated island tail's velocity reference also takes
// kSeatLinkVelocityShare of the lateral links' corrections (by how seated it
// is): draped over the thighs, the links and the contacts took turns and
// their corrections kept the cloth moving. Walking and running never turn a
// thigh that far: they step bit for bit as before.
constexpr float kSeatCosineFrom = 0.64278761f;
constexpr float kSeatCosineTo = 0.34202014f;
constexpr float kSeatLinkVelocityShare = 0.9f;
// Seated floor (PhysicsFrame::floor): a joint (island particle) whose head
// lies more than kFloorHeadSlack below the floor at a step's start (model
// units) keeps no tail above it: its chain is rooted lower (a body sunk into
// the seat, a shoe's ribbon below the ankles) and hangs as without the floor.
// Within it, the tail of the joint above resting on the floor, the bone lies
// on it too. A tail rests its hit radius above the floor, at most
// kFloorClearance: cloth lies flat on a floor, while the particle radii of
// Magica Cloth 2 teams (8 to 15 cm on Endfield's coats) are sized for the
// thighs' capsules and held the coats out at the hips.
constexpr float kFloorHeadSlack = 0.02f;
constexpr float kFloorClearance = 0.02f;
// Crowd tiers (ModelState::SetSpringTier): the lowest integration rate a
// tier may ask for, fixed steps per second (kMaxStepSeconds caps a frame's
// time at one such step), and how long the drawn tails take to blend from the
// old form to the new after a change (0.2 s: Feys standing, island -> default
// springs 27.7 mm in a frame, default springs -> island 51.7; 0.5 s: 17.3 and
// 25.9).
constexpr float kMinTierRate = 10.0f;
constexpr float kTierBlendSeconds = 0.5f;
// Cloth jitter fixes (cloth-jitter-plan.md; environment YSM_SPRING_FIX, a bit
// set read once, overrides kDefaultFixes; 0 steps as before them). F1, the island's
// chain stiffness: kFixCurrentTurn takes the attraction's target and the
// angle limit's frame from the parent bone's direction after its own
// corrections this substep instead of its direction at the substep's start;
// kFixHeadReaction moves the bone's head by the attraction's reaction (its
// inverse mass), kFixBendReaction moves the head and the head of the bone
// above as the bend between the two bones does (no net force or torque);
// kFixOneWayStrands keeps the bone length and bending of a strand without
// lateral links from moving the bones above it, kFixOneWayCloth that of every
// island bone. F2, link edges against
// capsules: kFixEdgeDrape leaves a link whose ends both rest on the capsule
// to their own contacts and lets any other link's chord sink by its sagitta;
// kFixEdgeCarry moves the velocity reference with the push. kFixOffsetHead: a
// joint whose head is not its parent particle's tail hangs from where the
// parent's turn carries its head (a pinned head moved every substep) instead
// of from that tail.
constexpr uint32_t kFixCurrentTurn = 1u << 0;
constexpr uint32_t kFixHeadReaction = 1u << 1;
constexpr uint32_t kFixBendReaction = 1u << 2;
constexpr uint32_t kFixOneWayStrands = 1u << 3;
constexpr uint32_t kFixEdgeDrape = 1u << 4;
constexpr uint32_t kFixEdgeCarry = 1u << 5;
constexpr uint32_t kFixOneWayCloth = 1u << 6;
constexpr uint32_t kFixOffsetHead = 1u << 7;
// kFixOffsetCurrent: the offset head follows the parent's corrections within
// the substep (Chain), not only its turn at the substep's start.
constexpr uint32_t kFixOffsetCurrent = 1u << 8;
// Diagnosis only: no link edges at all.
constexpr uint32_t kFixNoEdges = 1u << 9;
// kFixOffsetStrands: offset heads only for particles no lateral link ends at
// (ribbons, bows, hair; a linked cloth column keeps hanging from the tail).
constexpr uint32_t kFixOffsetStrands = 1u << 10;
// kFixEdgeContact: a link edge's push registers a contact of the edge, so
// the velocity pass stops its approach (no bounce).
constexpr uint32_t kFixEdgeContact = 1u << 11;
// kFixEdgeMoving: link edges only against capsules that moved more than
// kEdgeStillMotion (model units) since the previous step.
constexpr uint32_t kFixEdgeMoving = 1u << 12;
constexpr float kEdgeStillMotion = 0.0025f;
// kFixPivots: Magica Cloth 2's bone pivots as particles (SpringIslandParticle
// pivot) where a bone's pivot lies more than kPivotGap (model units) from the
// tail of the joint above. Outside a team a pivot turns with the bone it sits
// on (SpringIslandParticle::frame): with its own swing as the frame of the
// branch below, 3.1蕾米埃尔-泳装's wings (feathers branching off 2-4 cm
// pivots) never settled once a walk had shaken them (standing 22.6 m/s).
constexpr uint32_t kFixPivots = 1u << 13;
constexpr float kPivotGap = 0.001f;
// kFixMagicaContacts: Magica Cloth 2's collision (ColliderCollisionConstraint):
// cloth pieces collide by their edges (bones and lateral links, Edge mode),
// other strands by their points (Point mode); a particle's pushes are
// averaged over its colliders and edges and scaled by how much their normals
// agree; no hold band, no contact velocity stop; the friction is continuous
// (1 at the surface, 0 a particle radius away).
constexpr uint32_t kFixMagicaContacts = 1u << 14;
// kFixMagicaEdges: linked strands (cloth) meet capsules with their bones and
// lateral links only (Magica Cloth 2 Edge mode) instead of the island's tail,
// bone and link-edge contacts.
constexpr uint32_t kFixMagicaEdges = 1u << 15;
// kFixMagicaAngle: Magica Cloth 2's angle restoration and limit
// (AngleConstraint) instead of the chain's attraction, bend and limit: each
// bone turns toward its animated (base pose) vector, not the direction its
// parent's simulated turn carries, about a point between its ends that moves
// from 0.1 to 0.5 of the bone over kMagicaAngleIterations passes; both ends
// move; kMagicaRestorationVelocityShare / kMagicaLimitVelocityShare of the
// moves stay out of the velocity; limits turn the bone about 0.4 of it.
constexpr uint32_t kFixMagicaAngle = 1u << 16;
constexpr int kMagicaAngleIterations = 3;
constexpr float kMagicaRestorationVelocityShare = 0.8f;
constexpr float kMagicaLimitVelocityShare = 0.9f;
constexpr float kMagicaLimitCenter = 0.4f;
// kFixAnimatedColliders: colliders on simulated bones are read at their
// animated pose (Magica Cloth 2 reads them after the animator), not where the
// previous step's simulation left them.
constexpr uint32_t kFixAnimatedColliders = 1u << 17;
// kFixPairStartNormals: a same-layer cloth pair pushes apart along the
// separation of its segments at the substep's start (each keeps its own
// side), not toward the side the animated pose has.
constexpr uint32_t kFixPairStartNormals = 1u << 18;
// kFixRestAllowance: a joint's contacts with an outside collider allow its
// rest overlap (a negative particle radius per joint and collider, see
// ColliderReach): cloth the bind pose already holds inside a collider (a
// skirt lying on a thigh fitted to the skin, a hit radius larger than the
// rest clearance) stays as deep as at rest instead of being pushed out at
// rest, so colliders can keep their full size for every other joint.
constexpr uint32_t kFixRestAllowance = 1u << 19;
// kFixRenderReach: a joint's particle radius against an outside collider
// covers the rendered surface it drives (Magica Cloth 2 BoneCloth's particle
// radius, measured instead of authored): the 95th percentile of how far the
// rest vertices its bone carries reach from the bone toward the collider, at
// most kRenderReachLimit; with the rest allowance (implied), so the rest pose
// is unchanged and the drawn cloth, not only the bone, stays out of a leg.
constexpr uint32_t kFixRenderReach = 1u << 20;
constexpr float kRenderReachLimit = 0.2f;
// A vertex the joint carries: its owner (the nearest joint at or above a
// bone) holds at least this share of its weight.
constexpr float kRenderReachWeight = 0.4f;
constexpr float kRenderReachPercentile = 0.95f;
// Only the outer part of a bone (from this share of the way to its tail)
// counts toward its rest overlap: a contact near the head is the parent's
// (or the pinned root's, often held inside a hip capsule by design).
constexpr float kAllowanceBoneFrom = 0.5f;
// kFixOffsetHead: a head this far (model units) from the parent particle's
// animated tail is offset.
constexpr float kOffsetHeadGap = 0.001f;
// kFixEdgeDrape: a link wraps a capsule (both ends on it, kept out by their
// own contacts) while the ends subtend at most acos of this at its axis;
// wider, the capsule stands between the strands and the link keeps it out.
// The chord's sagitta is allowed in full up to kEdgeSagittaCosine and fades
// out by a right angle.
constexpr float kEdgeWrapCosine = -0.5f;
constexpr float kEdgeSagittaCosine = 0.5f;
// kFixKeepSide: a joint the head carries (SpringPlan::keep_side: the look
// bone's subtree, models with a head look) goes back out of a collider or its
// backstop on the side its tail was on at the step's start, never through to
// the far side because the animated pose lies there: looking up or nodding
// put the animated tail of back hair in front of the neck and the chest, and
// a push toward it took the hair through the body (3.1蕾米埃尔-白's backstops).
constexpr uint32_t kFixKeepSide = 1u << 21;

// The fixes the springs step with unless YSM_SPRING_FIX says otherwise
// (cloth-jitter-plan.md; legclip NOTES.md: 93-model jitter replays and the
// rendered-surface leg replays): Magica Cloth 2's pivot particles
// (kFixPivots, RC0: joints off their parent particle's tail), point contacts
// without the hold band, pushes averaged (kFixMagicaContacts), colliders on
// simulated bones at their animated pose (kFixAnimatedColliders: one-way, no
// cycles between chains), cloth pairs pushed apart along their separation
// at the substep's start (kFixPairStartNormals) and head-carried joints
// keeping their side (kFixKeepSide). Left out: kFixMagicaEdges
// (ring skirts' drawn hems sink into the legs far more often: OTs14 walking
// 0 -> 39 % of frames deeper than at rest by 5 mm), kFixMagicaAngle (rest
// shapes sag 8 cm on median, island strands trail a run three times as far)
// and kFixRestAllowance / kFixRenderReach (more leg clipping on ring skirts).
constexpr uint32_t kDefaultFixes =
    kFixPivots | kFixMagicaContacts | kFixAnimatedColliders | kFixPairStartNormals | kFixKeepSide;

uint32_t SpringFixes() {
    static const uint32_t fixes = [] {
        const auto* value = std::getenv("YSM_SPRING_FIX");
        return value != nullptr ? static_cast<uint32_t>(std::strtoul(value, nullptr, 0))
                                : kDefaultFixes;
    }();
    return fixes;
}

using Vec3 = std::array<float, 3>;

Vec3 Add(const Vec3& a, const Vec3& b) {
    return {a[0] + b[0], a[1] + b[1], a[2] + b[2]};
}

Vec3 Sub(const Vec3& a, const Vec3& b) {
    return {a[0] - b[0], a[1] - b[1], a[2] - b[2]};
}

Vec3 Scale(const Vec3& a, float s) { return {a[0] * s, a[1] * s, a[2] * s}; }

float Dot(const Vec3& a, const Vec3& b) {
    return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
}

Vec3 Cross(const Vec3& a, const Vec3& b) {
    return {a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2],
            a[0] * b[1] - a[1] * b[0]};
}

float Length(const Vec3& a) { return std::sqrt(Dot(a, a)); }

Vec3 MovingContactStep(const Vec3& predicted_step, const Vec3& surface_step,
                       const Vec3& normal, float step_seconds) {
    const auto max_step = kMaxContactSurfaceSpeed * step_seconds;
    const auto speed = Length(surface_step);
    const auto limited = speed > max_step ? Scale(surface_step, max_step / speed) : surface_step;
    const auto surface_normal = Dot(limited, normal);
    const auto relative = Sub(predicted_step, limited);
    const auto relative_tangent = Sub(relative, Scale(normal, Dot(relative, normal)));
    const auto surface_tangent = Sub(limited, Scale(normal, surface_normal));
    return Add(Add(Scale(relative_tangent, 1.0f - kContactFriction), surface_tangent),
               Scale(normal, std::max(0.0f, surface_normal)));
}

// A cloth island constraint that closes share of its error per substep of a
// kFixedStepSeconds step, at a substep of the given length: the share the
// same XPBD compliance gives there, so its stiffness does not change with
// the step.
float SubstepShare(float share, float substep) {
    const auto ratio = kFixedStepSeconds / kIslandSubsteps / substep;
    return share / (share + (1.0f - share) * (ratio * ratio));
}

Vec3 Normalize(const Vec3& a, const Vec3& fallback) {
    const auto length = Length(a);
    return length > kEpsilon ? Scale(a, 1.0f / length) : fallback;
}

bool IsFinite(const Vec3& a) {
    return std::isfinite(a[0]) && std::isfinite(a[1]) && std::isfinite(a[2]);
}

// The blocks of a step (PhysicsFrame::boxes) field by field, as the lanes
// read them: per block its center, unit axes (axis a's x, y, z at
// unit[a * 3 + 0..2]) and half lengths, and the box around its corners in
// model space widened by kFloorClearance and the contact band (min xyz, max
// xyz), for the near tests. Degenerate or non-finite boxes are left out.
struct EnvironmentBlocks {
    static constexpr size_t kMax = PhysicsFrame::kMaxBoxes;
    uint32_t count = 0;
    std::array<std::array<float, kMax>, 3> center{};
    std::array<std::array<float, kMax>, 9> unit{};
    std::array<std::array<float, kMax>, 3> half{};
    std::array<std::array<float, kMax>, 6> extent{};

    explicit EnvironmentBlocks(const PhysicsFrame& frame) {
        for (uint32_t box = 0; box < std::min<size_t>(frame.box_count, kMax); ++box) {
            const auto& source = frame.boxes[box];
            std::array<float, 3> halves{};
            bool valid = IsFinite({source.center[0], source.center[1], source.center[2]});
            for (int axis = 0; axis < 3 && valid; ++axis) {
                const Vec3 half_axis{source.axes[axis][0], source.axes[axis][1], source.axes[axis][2]};
                halves[axis] = Length(half_axis);
                valid = IsFinite(half_axis) && halves[axis] > kEpsilon;
            }
            if (!valid) {
                continue;
            }
            const auto at = count++;
            for (int c = 0; c < 3; ++c) {
                center[c][at] = source.center[c];
                auto reach = kFloorClearance + kIslandContactBand;
                for (int axis = 0; axis < 3; ++axis) {
                    unit[axis * 3 + c][at] = source.axes[axis][c] / halves[axis];
                    reach += std::abs(source.axes[axis][c]);
                }
                extent[c][at] = source.center[c] - reach;
                extent[c + 3][at] = source.center[c] + reach;
            }
            for (int axis = 0; axis < 3; ++axis) {
                half[axis][at] = halves[axis];
            }
        }
    }

    // Whether a point lies within block b's widened extent.
    bool Near(uint32_t b, const Vec3& point) const {
        return point[0] >= extent[0][b] && point[0] <= extent[3][b] && point[1] >= extent[1][b] &&
               point[1] <= extent[4][b] && point[2] >= extent[2][b] && point[2] <= extent[5][b];
    }

    // Whether block b's widened extent overlaps bounds (min xyz, max xyz).
    bool Overlaps(uint32_t b, const std::array<float, 6>& bounds) const {
        return extent[0][b] <= bounds[3] && extent[3][b] >= bounds[0] && extent[1][b] <= bounds[4] &&
               extent[4][b] >= bounds[1] && extent[2][b] <= bounds[5] && extent[5][b] >= bounds[2];
    }
};

// A point's way out of block b widened by clearance: the nearest of the faces
// whose outside the head (the bone's other end) or the point's place at the
// step's start (where it came in) is on, as a unit normal and the distance
// along it. False when the point is outside, or neither is outside the block
// (a chain rooted in a block hangs as without it). The lanes' Blocks repeats
// it operation by operation.
bool BoxPushOut(const EnvironmentBlocks& blocks, uint32_t b, const Vec3& head, const Vec3& from,
                const Vec3& point, float clearance, Vec3& normal, float& depth) {
    const Vec3 center{blocks.center[0][b], blocks.center[1][b], blocks.center[2][b]};
    auto best = INFINITY;
    for (int axis = 0; axis < 3; ++axis) {
        const Vec3 unit{blocks.unit[axis * 3][b], blocks.unit[axis * 3 + 1][b], blocks.unit[axis * 3 + 2][b]};
        const auto half = blocks.half[axis][b];
        const auto along = Dot(Sub(point, center), unit);
        const auto reach = half + clearance;
        if (!(std::abs(along) < reach)) {
            return false;
        }
        for (const auto* outside : {&head, &from}) {
            const auto beyond = Dot(Sub(*outside, center), unit);
            if (std::abs(beyond) > half) {
                const auto side = beyond > 0.0f ? 1.0f : -1.0f;
                const auto move = std::abs(side * reach - along);
                if (move < best) {
                    best = move;
                    normal = Scale(unit, side);
                }
            }
        }
    }
    depth = best;
    return std::isfinite(best);
}

// Magica Cloth 2 BoneCloth (cloth_damping kMagicaCloth): the constraint rate
// its stiffnesses are tuned at (SystemDefine.DefaultSimulationFrequency; a
// faster rate scales them by 90 / rate, TimeManager.SimulationPower), the
// inverse mass of a fixed corner in a bending pair and the steepest rest
// bend a pair keeps (TriangleBendingMaxAngle).
constexpr float kMagicaFrequency = 90.0f;
constexpr float kMagicaFixedInverseMass = 0.01f;
constexpr float kMagicaBendMaxAngle = 120.0f * 3.14159265f / 180.0f;
// Magica Cloth 2 teams (SpringJoint::team): the step they integrate at (one
// pass a step, the default 90 Hz), the friction mass of the angle constraint
// (FrictionMass), the tether's stretch limit and the width over which its
// stiffness eases in (SystemDefine TetherStretchLimit, TetherStiffnessWidth).
constexpr float kMagicaStepSeconds = 1.0f / kMagicaFrequency;
constexpr float kMagicaFrictionMass = 3.0f;
constexpr float kMagicaTetherStretch = 0.03f;
constexpr float kMagicaTetherWidth = 0.3f;
// At most this many steps a frame (TimeManager maxSimulationCountPerFrame).
constexpr int kMagicaMaxSteps = 3;

// MathUtility.CalcInverseMass(friction, depth): heavier with contact friction
// (FrictionMass 3) and toward the root (DepthMass 5, quadratic).
float MagicaInverseMass(float friction, float depth) {
    const auto shallow = 1.0f - depth;
    return 1.0f / (1.0f + friction * 3.0f + shallow * shallow * 5.0f);
}

// Magica Cloth 2 directional dihedral angle (TriangleBendingConstraint.cs
// InitDihedralAngle): corners 0 and 1 far, 2-3 the shared edge; the angle
// between the two triangles' normals, signed by the side it folds to. False
// for a degenerate pair.
bool SignedDihedral(const std::array<Vec3, 4>& p, float& angle) {
    const auto e = Sub(p[3], p[2]);
    const auto n1 = Cross(Sub(p[2], p[0]), Sub(p[3], p[0]));
    const auto n2 = Cross(Sub(p[3], p[1]), Sub(p[2], p[1]));
    if (Dot(n1, n1) <= kEpsilon * kEpsilon || Dot(n2, n2) <= kEpsilon * kEpsilon ||
        Dot(e, e) <= kEpsilon * kEpsilon) {
        return false;
    }
    const auto u1 = Normalize(n1, Vec3{});
    const auto u2 = Normalize(n2, Vec3{});
    angle = std::acos(std::clamp(Dot(u1, u2), -1.0f, 1.0f));
    if (Dot(Cross(u1, u2), e) < 0.0f) {
        angle = -angle;
    }
    return true;
}

// Magica Cloth 2 CalcDihedralAngle (DirectionDihedralAngle): the position
// corrections that close stiffness of the pair's departure from rest_angle
// (signed, see SignedDihedral), weighted by inverse mass. False when the
// pair is degenerate.
bool DihedralCorrection(const std::array<Vec3, 4>& p, const std::array<float, 4>& mass,
                        float rest_angle, float stiffness, std::array<Vec3, 4>& move) {
    const auto e = Sub(p[3], p[2]);
    const auto length = Length(e);
    if (length < 1e-8f) {
        return false;
    }
    auto n1 = Cross(Sub(p[2], p[0]), Sub(p[3], p[0]));
    auto n2 = Cross(Sub(p[3], p[1]), Sub(p[2], p[1]));
    const auto n1_squared = Dot(n1, n1);
    const auto n2_squared = Dot(n2, n2);
    if (n1_squared == 0.0f || n2_squared == 0.0f) {
        return false;
    }
    n1 = Scale(n1, 1.0f / n1_squared);
    n2 = Scale(n2, 1.0f / n2_squared);
    const auto inverse = 1.0f / length;
    const std::array<Vec3, 4> d{
        Scale(n1, length),
        Scale(n2, length),
        Add(Scale(n1, Dot(Sub(p[0], p[3]), e) * inverse),
            Scale(n2, Dot(Sub(p[1], p[3]), e) * inverse)),
        Add(Scale(n1, Dot(Sub(p[2], p[0]), e) * inverse),
            Scale(n2, Dot(Sub(p[2], p[1]), e) * inverse)),
    };
    const auto u1 = Normalize(n1, Vec3{});
    const auto u2 = Normalize(n2, Vec3{});
    auto phi = std::acos(std::clamp(Dot(u1, u2), -1.0f, 1.0f));
    if (Dot(Cross(u1, u2), e) < 0.0f) {
        phi = -phi;
    }
    float lambda = 0.0f;
    for (int i = 0; i < 4; ++i) {
        lambda += mass[i] * Dot(d[i], d[i]);
    }
    if (!(lambda > 0.0f)) {
        return false;
    }
    lambda = (rest_angle - phi) / lambda * stiffness;
    for (int i = 0; i < 4; ++i) {
        move[i] = Scale(d[i], -mass[i] * lambda);
    }
    return true;
}

Vec3 TransformPoint(const mat4 m, const Vec3& p) {
    return {m[0][0] * p[0] + m[1][0] * p[1] + m[2][0] * p[2] + m[3][0],
            m[0][1] * p[0] + m[1][1] * p[1] + m[2][1] * p[2] + m[3][1],
            m[0][2] * p[0] + m[1][2] * p[1] + m[2][2] * p[2] + m[3][2]};
}

Vec3 Rotate(const mat3 m, const Vec3& v) {
    return {m[0][0] * v[0] + m[1][0] * v[1] + m[2][0] * v[2],
            m[0][1] * v[0] + m[1][1] * v[1] + m[2][1] * v[2],
            m[0][2] * v[0] + m[1][2] * v[1] + m[2][2] * v[2]};
}

// Rotation about a unit axis (Rodrigues), column-major.
void AxisAngle(const Vec3& axis, float cosine, float sine, mat3 out) {
    const auto t = 1.0f - cosine;
    const auto [x, y, z] = axis;
    out[0][0] = t * x * x + cosine;
    out[0][1] = t * x * y + sine * z;
    out[0][2] = t * x * z - sine * y;
    out[1][0] = t * x * y - sine * z;
    out[1][1] = t * y * y + cosine;
    out[1][2] = t * y * z + sine * x;
    out[2][0] = t * x * z + sine * y;
    out[2][1] = t * y * z - sine * x;
    out[2][2] = t * z * z + cosine;
}

// Shortest rotation taking unit vector from onto unit vector to.
void RotationBetween(const Vec3& from, const Vec3& to, mat3 out) {
    const auto cosine = std::clamp(Dot(from, to), -1.0f, 1.0f);
    const auto axis = Cross(from, to);
    const auto sine = Length(axis);
    if (sine > kEpsilon) {
        AxisAngle(Scale(axis, 1.0f / sine), cosine, sine, out);
    } else if (cosine > 0.0f) {
        glm_mat3_identity(out);
    } else {
        // Opposite: half turn about any axis perpendicular to from.
        const Vec3 helper = std::abs(from[0]) < 0.9f ? Vec3{1.0f, 0.0f, 0.0f}
                                                     : Vec3{0.0f, 1.0f, 0.0f};
        AxisAngle(Normalize(Cross(from, helper), helper), -1.0f, 0.0f, out);
    }
}

Vec3 ClosestOnSegment(const Vec3& point, const Vec3& a, const Vec3& b) {
    const auto ab = Sub(b, a);
    const auto squared = Dot(ab, ab);
    if (squared <= kEpsilon * kEpsilon) {
        return a;
    }
    const auto t = std::clamp(Dot(Sub(point, a), ab) / squared, 0.0f, 1.0f);
    return Add(a, Scale(ab, t));
}

// The share along [a, b] of the point closest to point (0 for a degenerate
// segment).
float ShareOnSegment(const Vec3& point, const Vec3& a, const Vec3& b) {
    const auto ab = Sub(b, a);
    const auto squared = Dot(ab, ab);
    if (squared <= kEpsilon * kEpsilon) {
        return 0.0f;
    }
    return std::clamp(Dot(Sub(point, a), ab) / squared, 0.0f, 1.0f);
}

Vec3 Lerp(const Vec3& a, const Vec3& b, float share) {
    return Add(a, Scale(Sub(b, a), share));
}

// Shares along [p0, p1] and [q0, q1] of their closest points.
struct SegmentShares {
    float p;
    float q;
};

SegmentShares ClosestBetweenSegments(const Vec3& p0, const Vec3& p1,
                                     const Vec3& q0, const Vec3& q1) {
    const auto dp = Sub(p1, p0);
    const auto dq = Sub(q1, q0);
    const auto r = Sub(p0, q0);
    const auto pp = Dot(dp, dp);
    const auto qq = Dot(dq, dq);
    const auto qr = Dot(dq, r);
    constexpr auto kDegenerate = kEpsilon * kEpsilon;
    if (pp <= kDegenerate) {
        return {0.0f, qq <= kDegenerate ? 0.0f : std::clamp(qr / qq, 0.0f, 1.0f)};
    }
    const auto pr = Dot(dp, r);
    if (qq <= kDegenerate) {
        return {std::clamp(-pr / pp, 0.0f, 1.0f), 0.0f};
    }
    const auto pq = Dot(dp, dq);
    const auto denominator = pp * qq - pq * pq;
    // Parallel segments: any point of the overlap will do; start at p0.
    auto s = denominator > kEpsilon * pp * qq
                 ? std::clamp((pq * qr - pr * qq) / denominator, 0.0f, 1.0f)
                 : 0.0f;
    auto t = (pq * s + qr) / qq;
    if (t < 0.0f) {
        t = 0.0f;
        s = std::clamp(-pr / pp, 0.0f, 1.0f);
    } else if (t > 1.0f) {
        t = 1.0f;
        s = std::clamp((pq - pr) / pp, 0.0f, 1.0f);
    }
    return {s, t};
}

// Push-out direction for a point overlapping a collider, offset from its
// closest point on the collider's axis. The animated pose's offset from the
// axis decides the side: a tail or bone that crossed the collider (a fast
// swing, a teleport) goes back out on the side the animation puts it instead
// of staying trapped on the far side.
Vec3 PushNormal(const Vec3& offset, const Vec3& animated_offset,
                const Vec3& fallback) {
    const auto length = Length(offset);
    if (length > kEpsilon && Dot(offset, animated_offset) >= 0.0f) {
        return Scale(offset, 1.0f / length);
    }
    return Normalize(animated_offset, Normalize(offset, fallback));
}

// The cloth island's push-out (kIslandOwnSide): straight out from the axis
// for a point at least that share of reach (the capsule's radius and the
// point's) from it, else PushNormal's direction; across: out on the animated
// side, through the capsule.
struct IslandPush {
    Vec3 normal;
    bool across;
};

IslandPush IslandPushOut(const Vec3& offset, const Vec3& animated_offset, const Vec3& fallback,
                         float reach, float own_side) {
    const auto length = Length(offset);
    if (length > kEpsilon &&
        (length >= own_side * reach || Dot(offset, animated_offset) >= 0.0f)) {
        return {Scale(offset, 1.0f / length), false};
    }
    return {Normalize(animated_offset, Normalize(offset, fallback)), true};
}

// How seated a joint is against a collider (see kSeatCosineFrom), 0 to 1: the
// turn between the joint's and the collider's bone poses (both animated, so
// the turn is the animation's, e.g. the hip's flexion; a sit animation that
// lays the skirt on the thighs turns both alike and stays standing). The
// cosine of the relative turn from the trace of the product of the poses'
// unit basis columns.
float SeatShare(const mat4 joint_pose, const mat4 collider_pose) {
    float trace = 0.0f;
    for (int column = 0; column < 3; ++column) {
        const Vec3 a{joint_pose[column][0], joint_pose[column][1], joint_pose[column][2]};
        const Vec3 b{collider_pose[column][0], collider_pose[column][1], collider_pose[column][2]};
        const auto lengths = Length(a) * Length(b);
        if (!(lengths > kEpsilon)) {
            return 0.0f;
        }
        trace += Dot(a, b) / lengths;
    }
    const auto cosine = 0.5f * (trace - 1.0f);
    return std::clamp((kSeatCosineFrom - cosine) / (kSeatCosineFrom - kSeatCosineTo), 0.0f,
                      1.0f);
}

// The push-out's own-side share (IslandPushOut) against a collider seat of
// the way seated: the standing share, down to 0 (always the tail's own side)
// when seated; standing shields (an infinite share) close in from infinity.
float SeatedOwnSide(float own_side, float seat) {
    return seat > 0.0f ? std::min(own_side, 1.0f / seat - 1.0f) : own_side;
}

// How far a push may move a tail across a capsule per substep against a
// collider seat of the way seated: the standing limit, down to eased (a
// substep at kIslandEaseSpeed) when seated.
float SeatedEase(float ease, float eased, float seat) {
    return seat > 0.0f ? std::min(ease, eased / seat) : ease;
}

// A pose a share of the way from one animated pose to the next. The bone's
// pivot travels in a straight line and each basis column turns and scales
// between its two ends, so an intermediate pose neither shrinks nor swings
// about the model origin the way a plain matrix blend does.
void BlendPose(const mat4 from, const mat4 to, const Vec3& pivot, float share,
               mat4 out) {
    for (int column = 0; column < 3; ++column) {
        Vec3 blended;
        float from_squared = 0.0f;
        float to_squared = 0.0f;
        for (int row = 0; row < 3; ++row) {
            const auto a = from[column][row];
            const auto b = to[column][row];
            blended[row] = a + (b - a) * share;
            from_squared += a * a;
            to_squared += b * b;
        }
        const auto from_length = std::sqrt(from_squared);
        const auto target =
            from_length + (std::sqrt(to_squared) - from_length) * share;
        const auto length = Length(blended);
        const auto scale = length > kEpsilon ? target / length : 1.0f;
        for (int row = 0; row < 3; ++row) {
            out[column][row] = blended[row] * scale;
        }
        out[column][3] = 0.0f;
    }
    const auto start = TransformPoint(from, pivot);
    const auto head =
        Add(start, Scale(Sub(TransformPoint(to, pivot), start), share));
    for (int row = 0; row < 3; ++row) {
        out[3][row] = head[row] - (out[0][row] * pivot[0] +
                                   out[1][row] * pivot[1] +
                                   out[2][row] * pivot[2]);
    }
    out[3][3] = 1.0f;
}

// v turned by the unit quaternion q (xyzw).
Vec3 QuatRotate(const std::array<float, 4>& q, const Vec3& v) {
    const Vec3 axis{q[0], q[1], q[2]};
    const auto t = Scale(Cross(axis, v), 2.0f);
    return Add(Add(v, Scale(t, q[3])), Cross(axis, t));
}

// The share of an extraction's model motion the tails are left behind by
// (anti-clip inertia limits, after MagicaCloth's world rotation and movement
// speed limits): the turn beyond turn_limit * seconds and the travel beyond
// move_limit * seconds, then damping of what remains, are taken out of it,
// so that much of the motion carries the tails with the model, as if body
// and cloth had moved together. The model origin (the root) is the pivot.
// Motion that is not rigid (a scale change) is kept whole. world_keep
// (Magica Cloth 2 teams: their world inertia) first scales the motion, so
// the limits apply to what the world inertia leaves, as Magica's do.
void LimitMotion(const mat4 motion, float seconds, float turn_limit,
                 float move_limit, float damping, mat4 out, float world_keep = 1.0f) {
    std::memcpy(out, motion, sizeof(mat4));
    if (turn_limit <= 0.0f && move_limit <= 0.0f && damping <= 0.0f && world_keep >= 1.0f) {
        return;
    }
    for (int column = 0; column < 3; ++column) {
        const Vec3 basis{motion[column][0], motion[column][1], motion[column][2]};
        if (std::abs(Dot(basis, basis) - 1.0f) > 1e-3f) {
            return;
        }
    }
    const auto keep = 1.0f - damping;
    // The turn as a unit quaternion xyzw (Shepperd's method, stable near a
    // half turn), then its angle in [0, pi] about a unit axis.
    const auto at = [&](int row, int column) { return motion[column][row]; };
    const auto trace = at(0, 0) + at(1, 1) + at(2, 2);
    std::array<float, 4> q;
    if (trace > 0.0f) {
        const auto s = std::sqrt(trace + 1.0f) * 2.0f;
        q = {(at(2, 1) - at(1, 2)) / s, (at(0, 2) - at(2, 0)) / s,
             (at(1, 0) - at(0, 1)) / s, 0.25f * s};
    } else if (at(0, 0) > at(1, 1) && at(0, 0) > at(2, 2)) {
        const auto s = std::sqrt(1.0f + at(0, 0) - at(1, 1) - at(2, 2)) * 2.0f;
        q = {0.25f * s, (at(0, 1) + at(1, 0)) / s, (at(0, 2) + at(2, 0)) / s,
             (at(2, 1) - at(1, 2)) / s};
    } else if (at(1, 1) > at(2, 2)) {
        const auto s = std::sqrt(1.0f + at(1, 1) - at(0, 0) - at(2, 2)) * 2.0f;
        q = {(at(0, 1) + at(1, 0)) / s, 0.25f * s, (at(1, 2) + at(2, 1)) / s,
             (at(0, 2) - at(2, 0)) / s};
    } else {
        const auto s = std::sqrt(1.0f + at(2, 2) - at(0, 0) - at(1, 1)) * 2.0f;
        q = {(at(0, 2) + at(2, 0)) / s, (at(1, 2) + at(2, 1)) / s, 0.25f * s,
             (at(1, 0) - at(0, 1)) / s};
    }
    const Vec3 vector{q[0], q[1], q[2]};
    const auto half_sine = Length(vector);
    const auto angle = 2.0f * std::atan2(half_sine, std::abs(q[3]));
    auto turned = angle * world_keep;
    if (turn_limit > 0.0f) {
        turned = std::min(turned, turn_limit * seconds);
    }
    turned *= keep;
    if (turned < angle && half_sine > kEpsilon) {
        const auto axis = Scale(vector, (q[3] < 0.0f ? -1.0f : 1.0f) / half_sine);
        mat3 rotation;
        AxisAngle(axis, std::cos(turned), std::sin(turned), rotation);
        for (int column = 0; column < 3; ++column) {
            for (int row = 0; row < 3; ++row) {
                out[column][row] = rotation[column][row];
            }
        }
    }
    const Vec3 travel{motion[3][0], motion[3][1], motion[3][2]};
    const auto distance = Length(travel);
    auto moved = distance * world_keep;
    if (move_limit > 0.0f) {
        moved = std::min(moved, move_limit * seconds);
    }
    moved *= keep;
    if (moved < distance) {
        const auto share = distance > kEpsilon ? moved / distance : 0.0f;
        for (int row = 0; row < 3; ++row) {
            out[3][row] = motion[3][row] * share;
        }
    }
}

// A unit direction in limit space moved into the limit's range, as the
// VRMC_springBone_limit reference implementations do (singular directions
// resolved as the extension requires).
Vec3 LimitDirection(bake::SpringLimit type, float angle, float yaw,
                    const Vec3& direction) {
    constexpr float kPi = 3.14159265358979f;
    auto [x, y, z] = direction;
    switch (type) {
        case bake::SpringLimit::kCone: {
            const auto cosine = std::cos(std::clamp(angle, 0.0f, kPi));
            if (y < cosine) {
                const auto sine = std::sqrt(std::max(1.0f - cosine * cosine, 0.0f));
                const auto across = std::hypot(x, z);
                if (across <= kEpsilon) {
                    return {0.0f, cosine, sine};
                }
                return {x * sine / across, cosine, z * sine / across};
            }
            return direction;
        }
        case bake::SpringLimit::kHinge: {
            const auto projected = std::hypot(y, z);
            if (projected <= kEpsilon) {
                return {0.0f, 1.0f, 0.0f};
            }
            y /= projected;
            z /= projected;
            const auto cosine = std::cos(std::clamp(angle, 0.0f, kPi));
            if (y < cosine) {
                const auto sine = std::sqrt(std::max(1.0f - cosine * cosine, 0.0f));
                return {0.0f, cosine, z < 0.0f ? -sine : sine};
            }
            return {0.0f, y, z};
        }
        case bake::SpringLimit::kSpherical: {
            const auto pitch_limit = std::clamp(angle, 0.0f, kPi);
            const auto yaw_limit = std::clamp(yaw, 0.0f, 0.5f * kPi);
            float pitch;
            if (std::hypot(x, z) <= kEpsilon && y < 0.0f) {
                pitch = kPi;
            } else if (std::hypot(y, z) <= kEpsilon) {
                pitch = 0.0f;
            } else {
                pitch = std::atan2(z, y);
            }
            auto turn = std::asin(std::clamp(x, -1.0f, 1.0f));
            pitch = std::clamp(pitch, -pitch_limit, pitch_limit);
            turn = std::clamp(turn, -yaw_limit, yaw_limit);
            return {std::sin(turn), std::cos(turn) * std::cos(pitch),
                    std::cos(turn) * std::sin(pitch)};
        }
        case bake::SpringLimit::kNone:
            break;
    }
    return direction;
}

uint64_t HashBytes(uint64_t hash, const void* data, size_t size) {
    const auto* bytes = static_cast<const unsigned char*>(data);
    for (size_t i = 0; i < size; ++i) {
        hash = (hash ^ bytes[i]) * 0x100000001B3ULL;  // FNV-1a
    }
    return hash;
}

template <typename T>
uint64_t HashVector(uint64_t hash, const std::vector<T>& values) {
    static_assert(std::is_trivially_copyable_v<T>);
    const uint64_t size = values.size();
    hash = HashBytes(hash, &size, sizeof(size));
    return HashBytes(hash, values.data(), values.size() * sizeof(T));
}

// Spring LOD (ModelState::SetSpringModes): per chain whether it holds. A
// chain holds only when every chain of its piece asks to: the chains it hangs
// from or that hang from it, and those a link ties to it (chains past modes
// are simulated). A held chain under a simulated one rides that chain's swing
// (the draw carries it in its bones' frames) while the steps hold it still,
// so the two throw each other further every step (Feys, holding her
// accessory chains: the skirt off by 0.8 m, 38 m/s standing); a held strand
// linked to a simulated one tears the piece. Returns whether every joint's
// chain holds.
bool ResolveSpringHolds(const bake::BakedModel& model, std::span<const uint8_t> modes,
                        std::vector<uint8_t>& held) {
    const auto& springs = model.Springs();
    const auto& joints = springs.joints;
    const auto& bones = model.Bones().list;
    const auto chains = static_cast<uint32_t>(springs.chain_offsets.empty() ? 0 : springs.chain_offsets.size() - 1);
    held.assign(chains, 0);
    std::vector<uint32_t> piece(chains);
    std::iota(piece.begin(), piece.end(), 0u);
    const auto find = [&](uint32_t chain) {
        while (piece[chain] != chain) {
            piece[chain] = piece[piece[chain]];
            chain = piece[chain];
        }
        return chain;
    };
    const auto join = [&](uint32_t a, uint32_t b) {
        if (a < chains && b < chains) {
            piece[find(a)] = find(b);
        }
    };
    std::vector<uint32_t> joint_of_bone(bones.size(), UINT32_MAX);
    for (uint32_t index = 0; index < joints.size(); ++index) {
        if (joints[index].bone < bones.size()) {
            joint_of_bone[joints[index].bone] = index;
        }
    }
    for (const auto& joint : joints) {
        // The nearest joint above: another chain's where this one branches
        // off it.
        if (joint.bone >= bones.size()) {
            continue;
        }
        for (auto bone = bones[joint.bone].parent_index; bone < bones.size(); bone = bones[bone].parent_index) {
            if (joint_of_bone[bone] != UINT32_MAX) {
                join(joint.chain, joints[joint_of_bone[bone]].chain);
                break;
            }
        }
    }
    const auto chain_of = [&](uint32_t joint) { return joint < joints.size() ? joints[joint].chain : UINT32_MAX; };
    for (const auto& link : springs.links) {
        join(chain_of(link.a), chain_of(link.b));
        join(chain_of(link.a), chain_of(link.c));
    }
    std::vector<uint8_t> piece_held(chains, 1);
    for (uint32_t chain = 0; chain < chains; ++chain) {
        if (chain >= modes.size() || modes[chain] == 0) {
            piece_held[find(chain)] = 0;
        }
    }
    for (uint32_t chain = 0; chain < chains; ++chain) {
        held[chain] = piece_held[find(chain)];
    }
    return !joints.empty() && std::ranges::all_of(joints, [&](const bake::SpringJoint& joint) {
        return joint.chain < chains && held[joint.chain] != 0;
    });
}

// The spring table and the bone tree it runs on. Two baked models with the
// same fingerprint (the mesh LOD levels of one geometry differ only in their
// triangles) can swap under a ModelState without restarting its springs.
uint64_t SpringFingerprint(const bake::BakedModel& model) {
    const auto& springs = model.Springs();
    auto hash = 0xCBF29CE484222325ULL;
    hash = HashVector(hash, springs.joints);
    hash = HashVector(hash, springs.colliders);
    hash = HashVector(hash, springs.chain_offsets);
    hash = HashVector(hash, springs.chain_colliders);
    hash = HashVector(hash, springs.chain_centers);
    hash = HashVector(hash, springs.body);
    hash = HashVector(hash, springs.links);
    hash = HashVector(hash, springs.cloth_pairs);
    hash = HashVector(hash, springs.teams);
    hash = HashBytes(hash, &springs.link_stretch, sizeof(springs.link_stretch));
    hash = HashBytes(hash, &springs.link_compression,
                     sizeof(springs.link_compression));
    hash = HashBytes(hash, &springs.link_points, sizeof(springs.link_points));
    hash = HashBytes(hash, &springs.look_bone, sizeof(springs.look_bone));
    hash = HashBytes(hash, &springs.look_neck, sizeof(springs.look_neck));
    const auto& bones = model.Bones().list;
    const uint64_t bone_count = bones.size();
    hash = HashBytes(hash, &bone_count, sizeof(bone_count));
    for (const auto& bone : bones) {
        hash = HashBytes(hash, bone.pivot.data(), sizeof(bone.pivot));
        hash = HashBytes(hash, &bone.subtree_end, sizeof(bone.subtree_end));
    }
    return hash;
}

// One joint's fixed step into stats (SetSpringStats): whether something
// pushed its tail out, along which normal, what, how far, and its speed.
void RecordSpringStep(SpringStats& stats, size_t index, bool touched,
                      const Vec3& normal, uint32_t collider, float push,
                      float speed) {
    auto& joint = stats.joints[index];
    joint.max_push = std::max(joint.max_push, push);
    joint.max_speed = std::max(joint.max_speed, speed);
    if (!touched) {
        joint.touching = false;
        return;
    }
    ++joint.contact_steps;
    if (joint.touching) {
        if (Dot(normal, joint.last_normal) < 0.0f) {
            ++joint.flips;
        }
    } else if (joint.last_contact != 0 &&
               stats.steps + 1 - joint.last_contact <= stats.switch_steps) {
        ++joint.switches;
        joint.switch_collider = collider;
    }
    joint.touching = true;
    joint.last_contact = stats.steps + 1;
    joint.last_collider = collider;
    joint.last_normal = normal;
}

// Charges the time between switches to the part switched from
// (SetSpringProfile); without a profile it only remembers the part.
class ProfileClock {
   public:
    using Part = SpringProfile::Part;

    explicit ProfileClock(SpringProfile* profile) : profile_(profile) {
        if (profile_ != nullptr) {
            last_ = std::chrono::steady_clock::now();
        }
    }
    ProfileClock(const ProfileClock&) = delete;
    ProfileClock& operator=(const ProfileClock&) = delete;
    ~ProfileClock() { Switch(part_); }

    // Makes part current; returns the part it was.
    Part Switch(Part part) {
        const auto previous = part_;
        if (profile_ != nullptr) {
            const auto now = std::chrono::steady_clock::now();
            profile_->seconds[previous] += std::chrono::duration<double>(now - last_).count();
            last_ = now;
        }
        part_ = part;
        return previous;
    }

   private:
    SpringProfile* profile_;
    Part part_ = SpringProfile::kPrepare;
    std::chrono::steady_clock::time_point last_{};
};

// The widest SIMD lanes (AVX2's eight floats): island fields round their
// particle count up to whole lanes of it.
constexpr uint32_t kLaneAlign = 8;

// A cloth island particle's state, field by field (ModelState::SpringIsland:
// value f of particle s at values[f * stride + s]); a vector's axes are three
// consecutive fields, a mat3's nine (column-major).
// A fixed step: position, the substep's start and its contacts' start,
// velocity (model units per second), animated head, posed and target
// directions, gravity acceleration, the drift drag discounts, limit space, the
// turn the island has given the bone, backstop capsule, contact normals summed,
// the cloth layer's outward direction as the bone's pose carries it, the
// animated tail (the base pose).
constexpr uint32_t kX = 0;
constexpr uint32_t kStart = 3;
constexpr uint32_t kBeforeContacts = 6;
constexpr uint32_t kVelocity = 9;
constexpr uint32_t kHead = 12;
constexpr uint32_t kPosed = 15;
constexpr uint32_t kDirection = 18;
constexpr uint32_t kGravity = 21;
constexpr uint32_t kDrift = 24;
constexpr uint32_t kLimitX = 27;
constexpr uint32_t kLimitY = 30;
constexpr uint32_t kLimitZ = 33;
constexpr uint32_t kTurn = 36;
constexpr uint32_t kBackstopHead = 45;
constexpr uint32_t kBackstopTail = 48;
constexpr uint32_t kContactNormal = 51;
constexpr uint32_t kOutward = 54;
constexpr uint32_t kBase = 57;
// A substep: where the velocity is measured from (Magica Cloth's
// velocityPos): the start, moved by each correction's share that must not
// turn into velocity; the contact normals summed; the target and posed
// directions and the limit space as the bone above now turns them.
constexpr uint32_t kVelocityFrom = 60;
constexpr uint32_t kFrictionSum = 63;
constexpr uint32_t kAim = 66;
constexpr uint32_t kPosedTurned = 69;
constexpr uint32_t kLimitXTurned = 72;
constexpr uint32_t kLimitYTurned = 75;
constexpr uint32_t kLimitZTurned = 78;
// Across substeps and fixed steps (cleared on reset): the contact friction's
// normal and the surface's velocity there.
constexpr uint32_t kFrictionNormal = 81;
constexpr uint32_t kSurfaceVelocity = 84;
// A fixed step: for a front piece's tail how much of its inner backstop holds
// (0 while a leg reaches into its base pose: deep squats, crossing steps), the
// bone's length, the chain's length from the pinned head to this tail, the
// distance to the head of the bone above as animated, the pose attraction
// compliance (negative: none), the inverse mass, the backstop allowance, the
// largest push-out of a substep's contacts, how far beyond its bone's start
// its head or tail may get (the predicted motion and kIslandMargin); the
// velocity kept per substep after drag (for SpringIsland::substep); fixed:
// the joint's hit radius.
constexpr uint32_t kFront = 87;
constexpr uint32_t kLength = 88;
constexpr uint32_t kArc = 89;
constexpr uint32_t kBendRest = 90;
constexpr uint32_t kAttract = 91;
constexpr uint32_t kInverseMass = 92;
constexpr uint32_t kBackstopAllowance = 93;
constexpr uint32_t kPush = 94;
constexpr uint32_t kReach = 95;
constexpr uint32_t kKeep = 96;
constexpr uint32_t kHit = 97;
// Across substeps and fixed steps (cleared on reset): the contact's friction
// (1 in contact, fading after it ends), the stick of its static friction.
constexpr uint32_t kFriction = 98;
constexpr uint32_t kStick = 99;
// A fixed step: the backstop capsule's radius at its head and its tail.
constexpr uint32_t kBackstopRadius = 100;
constexpr uint32_t kBackstopTailRadius = 101;
// A fixed step: how seated the joint is (SeatShare) against the most seated
// collider near it (its swing limit lets go by that much) and against its
// backstop capsule. A substep: the tail before the lateral links.
constexpr uint32_t kSeat = 102;
constexpr uint32_t kBackstopSeat = 103;
constexpr uint32_t kLinkBefore = 104;
// A fixed step (kFixOffsetHead): an offset head's place relative to its parent
// bone's head, both as animated.
constexpr uint32_t kHeadOffset = 107;
// A substep (kFixMagicaContacts): the collision pushes summed over the edges
// ending at a particle (Magica Cloth 2 SumEdgeConstraint), their normals and
// count, the nearest surface's velocity and the largest friction.
constexpr uint32_t kEdgeSum = 110;
constexpr uint32_t kEdgeNormal = 113;
constexpr uint32_t kEdgeSurface = 116;
constexpr uint32_t kEdgeCount = 119;
constexpr uint32_t kEdgeFriction = 120;
constexpr uint32_t kValueCount = 121;

// A cloth island particle's words (SpringIsland::words), as its values: this
// step the particle whose head pins the chain (the root, or the first below a
// hidden one), the colliders near it (SpringIsland::near), the latest collider
// it touched (SpringStats code); across fixed steps the colliders and
// backstop it touched at the latest step (within kIslandContactBand of them
// the contact holds).
constexpr uint32_t kAnchor = 0;
constexpr uint32_t kNearFirst = 1;
constexpr uint32_t kNearCount = 2;
constexpr uint32_t kContactCollider = 3;
constexpr uint32_t kKept = 4;
// kFixOffsetStrands: the lateral links ending at the particle, this step.
constexpr uint32_t kLinkEnds = kKept + 4;
// The blocks (PhysicsFrame::boxes) within the particle's reach this step,
// bit by box.
constexpr uint32_t kBoxMask = kLinkEnds + 1;
constexpr uint32_t kWordCount = kBoxMask + 1;

// A cloth island particle's flags this step (SpringIsland::flags): whether it
// stepped, its head is pinned, it is held (HOLD), limited, has a backstop that
// held at the latest step or touched something.
constexpr uint32_t kLive = 1u << 0;
constexpr uint32_t kPinnedHead = 1u << 1;
constexpr uint32_t kHeld = 1u << 2;
constexpr uint32_t kLimited = 1u << 3;
constexpr uint32_t kBackstop = 1u << 4;
constexpr uint32_t kBackstopActive = 1u << 5;
constexpr uint32_t kTouched = 1u << 6;
// kFixOneWayStrands: the particle is an end of a lateral link.
constexpr uint32_t kLinked = 1u << 7;
// kFixOffsetHead: the pinned head is offset (moves with the parent's turn).
constexpr uint32_t kOffsetHead = 1u << 8;

// The cloth island's particles field by field.
struct IslandFields {
    std::span<float> values;
    std::span<uint32_t> words;
    std::span<uint32_t> flags;
    uint32_t stride;

    // Where a field's values start (the lanes load from it).
    float* Field(uint32_t field) const { return values.data() + size_t{field} * stride; }
    float& At(uint32_t field, uint32_t slot) const { return values[size_t{field} * stride + slot]; }
    Vec3 Get(uint32_t field, uint32_t slot) const {
        return {At(field, slot), At(field + 1, slot), At(field + 2, slot)};
    }
    void Set(uint32_t field, uint32_t slot, const Vec3& value) const {
        At(field, slot) = value[0];
        At(field + 1, slot) = value[1];
        At(field + 2, slot) = value[2];
    }
    uint32_t& Word(uint32_t field, uint32_t slot) const {
        return words[size_t{field} * stride + slot];
    }
    bool Has(uint32_t slot, uint32_t flag) const { return (flags[slot] & flag) != 0; }
    void Load(uint32_t field, uint32_t slot, mat3 out) const {
        for (int column = 0; column < 3; ++column) {
            for (int row = 0; row < 3; ++row) {
                out[column][row] = At(field + column * 3 + row, slot);
            }
        }
    }
    void Store(uint32_t field, uint32_t slot, const mat3 value) const {
        for (int column = 0; column < 3; ++column) {
            for (int row = 0; row < 3; ++row) {
                At(field + column * 3 + row, slot) = value[column][row];
            }
        }
    }
};

// A vector field of one particle: a particle's position, or a pinned
// particle's own head.
struct Spot {
    uint32_t field;
    uint32_t slot;
};

// Lane batches (ModelState::SpringLaneBatches) of items one by one: an item
// reads and writes particles (visit(item, read, write) calls read(p) and
// write(p) for each); it goes into the first batch after those of the items
// before it that write a particle it reads or writes, or read one it writes.
template <typename Batches, typename Visit>
void BuildLaneBatches(uint32_t items, uint32_t particles, Visit&& visit, Batches& out,
                      std::vector<uint32_t>& scratch) {
    // Per particle 1 + the latest batch writing it and 1 + the latest reading
    // it; per item its batch; per batch the next free place of its items.
    scratch.assign(size_t{particles} * 2 + size_t{items} * 2 + 1, 0);
    auto* const written = scratch.data();
    auto* const read = written + particles;
    auto* const batch_of = read + particles;
    auto* const cursor = batch_of + items;
    uint32_t batches = 0;
    for (uint32_t item = 0; item < items; ++item) {
        uint32_t batch = 0;
        visit(
            item, [&](uint32_t p) { batch = std::max(batch, written[p]); },
            [&](uint32_t p) { batch = std::max({batch, written[p], read[p]}); });
        visit(
            item, [&](uint32_t p) { read[p] = std::max(read[p], batch + 1); },
            [&](uint32_t p) { written[p] = batch + 1; });
        batch_of[item] = batch;
        batches = std::max(batches, batch + 1);
    }
    out.offsets.assign(batches + 1, 0);
    for (uint32_t item = 0; item < items; ++item) {
        ++out.offsets[batch_of[item] + 1];
    }
    for (uint32_t batch = 0; batch < batches; ++batch) {
        out.offsets[batch + 1] += out.offsets[batch];
    }
    out.items.resize(items);
    std::copy(out.offsets.begin(), out.offsets.end() - 1, cursor);
    for (uint32_t item = 0; item < items; ++item) {
        out.items[cursor[batch_of[item]]++] = item;
    }
}
// The cloth island's lanes per instruction set (spring_lanes.inc): four
// floats wide with the base instruction set (SSE2, NEON), SSE4.1, eight wide
// with AVX2 (AVX-512 machines too).
namespace lanes_generic {
constexpr int kLanes = 4;
#include "spring_lanes.inc"
}  // namespace lanes_generic
#if defined(YSM_X64)
namespace lanes_sse41 {
#pragma clang attribute push(__attribute__((target("sse4.1"))), apply_to = function)
constexpr int kLanes = 4;
#include "spring_lanes.inc"
#pragma clang attribute pop
}  // namespace lanes_sse41
namespace lanes_avx2 {
#pragma clang attribute push(__attribute__((target("avx2"))), apply_to = function)
constexpr int kLanes = 8;
#include "spring_lanes.inc"
#pragma clang attribute pop
}  // namespace lanes_avx2
#endif

// Calls body.template operator()<Lanes>() with the widest lanes the CPU
// runs (simd::kSupported).
template <typename Body>
void WithLanes(Body&& body) {
#if defined(YSM_X64)
    if (simd::kSupported == simd::Type::AVX2 || simd::kSupported == simd::Type::AVX512) {
        body.template operator()<lanes_avx2::Lanes>();
        return;
    }
    if (simd::kSupported == simd::Type::SSE41) {
        body.template operator()<lanes_sse41::Lanes>();
        return;
    }
#endif
    body.template operator()<lanes_generic::Lanes>();
}

// kFixRestAllowance / kFixRenderReach: how much farther than its hit radius
// a joint keeps from an outside collider's surface (less: negative), from
// the bind pose. Its particle radius r is the hit radius or, with the render
// reach, the rendered surface its bone carries toward the collider; its rest
// overlap with the collider (its tail, the outer part of its bone and the
// given chords, its lateral links) is allowed, so it touches the collider at
// rest where the bind pose holds it inside: extra = r - hit - overlap.
class ColliderReach {
   public:
    ColliderReach(const bake::BakedModel& model, bool render) : joints_(model.Springs().joints) {
        if (!render) {
            return;
        }
        const auto& bones = model.Bones().list;
        // The joint that turns each bone: the nearest at or above it
        // (baked order puts parents first).
        std::vector<uint32_t> owner(bones.size(), UINT32_MAX);
        for (uint32_t index = 0; index < joints_.size(); ++index) {
            owner[joints_[index].bone] = index;
        }
        for (uint32_t bone = 0; bone < bones.size(); ++bone) {
            const auto parent = bones[bone].parent_index;
            if (owner[bone] == UINT32_MAX && parent < bone) {
                owner[bone] = owner[parent];
            }
        }
        // The rest vertices each joint carries (owner of most of their
        // weight), joint by joint.
        std::vector<std::pair<uint32_t, Vec3>> carried;
        model.VisitCubes([&](const auto& cubes) {
            for (const auto& block : cubes.mesh.blocks) {
                for (size_t lane = 0; lane < block.vertex_count; ++lane) {
                    std::array<uint32_t, 4> who{};
                    std::array<float, 4> weight{};
                    size_t owners = 0;
                    float total = 0.0f;
                    for (size_t k = 0; k < block.joint_count; ++k) {
                        const auto w = block.weight[k][lane];
                        total += w;
                        const auto bone = block.joint[k];
                        const auto joint = bone < bones.size() ? owner[bone] : UINT32_MAX;
                        if (joint == UINT32_MAX || !(w > 0.0f)) {
                            continue;
                        }
                        size_t slot = 0;
                        while (slot < owners && who[slot] != joint) {
                            ++slot;
                        }
                        if (slot == owners) {
                            who[owners++] = joint;
                        }
                        weight[slot] += w;
                    }
                    size_t best = 0;
                    for (size_t slot = 1; slot < owners; ++slot) {
                        best = weight[slot] > weight[best] ? slot : best;
                    }
                    if (owners != 0 && weight[best] >= kRenderReachWeight * total) {
                        carried.emplace_back(who[best], Vec3{block.pos[0][lane], block.pos[1][lane],
                                                             block.pos[2][lane]});
                    }
                }
            }
        });
        first_.assign(joints_.size() + 1, 0);
        for (const auto& entry : carried) {
            ++first_[entry.first + 1];
        }
        std::partial_sum(first_.begin(), first_.end(), first_.begin());
        points_.resize(carried.size());
        auto next = first_;
        for (const auto& entry : carried) {
            points_[next[entry.first]++] = entry.second;
        }
    }

    // The joint's extra reach against the collider for its bone from head to
    // tail (carried: its rendered surface counts) and its chords.
    float Extra(uint32_t joint, const bake::SpringCollider& collider, const Vec3& head,
                const Vec3& tail, bool carried, std::span<const std::array<Vec3, 2>> chords) {
        if (collider.type != bake::SpringColliderType::kOutside) {
            return 0.0f;
        }
        const Vec3 a{collider.head[0], collider.head[1], collider.head[2]};
        const Vec3 b{collider.tail[0], collider.tail[1], collider.tail[2]};
        const auto hit = joints_[joint].hit_radius;
        auto radius = hit;
        if (carried && !first_.empty() && first_[joint] < first_[joint + 1]) {
            const auto shares = ClosestBetweenSegments(head, tail, a, b);
            const auto toward = Sub(Lerp(a, b, shares.q), Lerp(head, tail, shares.p));
            const auto length = Length(toward);
            if (length > kEpsilon) {
                const auto unit = Scale(toward, 1.0f / length);
                scratch_.clear();
                for (auto k = first_[joint]; k < first_[joint + 1]; ++k) {
                    const auto& point = points_[k];
                    scratch_.push_back(Dot(Sub(point, ClosestOnSegment(point, head, tail)), unit));
                }
                const auto rank = static_cast<size_t>(kRenderReachPercentile *
                                                      static_cast<float>(scratch_.size() - 1));
                std::nth_element(scratch_.begin(), scratch_.begin() + static_cast<std::ptrdiff_t>(rank),
                                 scratch_.end());
                radius = std::max(hit, std::min(scratch_[rank], kRenderReachLimit));
            }
        }
        const auto apart = [&](const Vec3& p0, const Vec3& p1) {
            const auto shares = ClosestBetweenSegments(p0, p1, a, b);
            return Length(Sub(Lerp(p0, p1, shares.p), Lerp(a, b, shares.q)));
        };
        auto distance = apart(Lerp(head, tail, kAllowanceBoneFrom), tail);
        for (const auto& chord : chords) {
            distance = std::min(distance, apart(chord[0], chord[1]));
        }
        return radius - hit - std::max(collider.radius + radius - distance, 0.0f);
    }

   private:
    const std::vector<bake::SpringJoint>& joints_;
    // Per joint, the rest vertices it carries: points_[first_[j], first_[j + 1]).
    std::vector<uint32_t> first_;
    std::vector<Vec3> points_;
    std::vector<float> scratch_;
};
}  // namespace

PhysicsFrame PhysicsFrame::Unpack(std::span<const float> packed) {
    PhysicsFrame frame;
    frame.delta_seconds = packed[0];
    frame.reset = packed[1] != 0.0f;
    frame.gravity = {packed[2], packed[3], packed[4]};
    std::memcpy(&frame.motion[0][0], packed.data() + 5, sizeof(float) * 16);
    if (packed.size() >= kFloorFloatCount) {
        frame.floor = packed[21] != 0.0f;
        frame.floor_height = packed[22];
    }
    if (packed.size() >= kEnvironmentFloatCount) {
        const auto count = packed[23];
        frame.box_count =
            count >= 1.0f ? static_cast<uint32_t>(std::min(count, static_cast<float>(kMaxBoxes))) : 0u;
        for (uint32_t index = 0; index < frame.box_count; ++index) {
            const auto* box = packed.data() + 24 + size_t{index} * 12;
            auto& out = frame.boxes[index];
            out.center = {box[0], box[1], box[2]};
            for (int axis = 0; axis < 3; ++axis) {
                out.axes[axis] = {box[3 + axis * 3], box[4 + axis * 3], box[5 + axis * 3]};
            }
        }
    }
    return frame;
}

std::shared_ptr<const ModelState::SpringPlan> ModelState::BuildSpringPlan(
    const bake::BakedModel& model, bool island_form) {
    const auto& springs = model.Springs();
    const auto& joints = springs.joints;
    const auto& bones = model.Bones().list;
    const auto& colliders = springs.colliders;
    auto plan = std::make_shared<SpringPlan>();
    plan->fingerprint = SpringFingerprint(model);
    // The links this form keeps (BakedSprings::default_form).
    const auto kept = [&](const bake::SpringLink& link) {
        return link.solver == bake::SpringLinkSolver::kBoth ||
               link.solver == (island_form ? bake::SpringLinkSolver::kIsland
                                           : bake::SpringLinkSolver::kDefault);
    };
    // Bones a fixed step reads: joint pivots and limit frames, collider
    // bones, centers, backstop and sync capsules. aim() also writes the
    // joints' other descendants, but nothing reads those before the final
    // restore.
    std::vector<uint8_t> read(bones.size(), 0);
    for (const auto& joint : joints) {
        read[joint.bone] = 1;
    }
    for (const auto& collider : colliders) {
        read[collider.bone] = 1;
    }
    for (const auto center : springs.chain_centers) {
        if (center != 0) {
            read[center - 1] = 1;
        }
    }
    for (const auto& joint : joints) {
        if (joint.backstop != 0) {
            read[springs.body[joint.backstop - 1].bone] = 1;
        }
        if (joint.sync != 0) {
            read[springs.body[joint.sync - 1].bone] = 1;
        }
    }
    for (uint32_t bone = 0; bone < read.size(); ++bone) {
        if (read[bone] != 0) {
            plan->read_bones.push_back(bone);
        }
    }
    // Colliders a simulated bone carries move with the simulation.
    plan->moving.assign(colliders.size(), 0);
    for (const auto& joint : joints) {
        for (size_t index = 0; index < colliders.size(); ++index) {
            if (colliders[index].bone >= joint.bone &&
                colliders[index].bone < bones[joint.bone].subtree_end) {
                plan->moving[index] = 1;
            }
        }
    }
    // Cloth island: the joints with a cloth group or a Magica Cloth 2 team,
    // every joint below them and their link partners, as particles in joint
    // order.
    if (island_form && std::ranges::any_of(joints, [](const bake::SpringJoint& joint) {
            return joint.cloth_group != 0 || joint.team != 0;
        })) {
        plan->island = true;
        constexpr auto kPinned = SpringIslandParticle::kPinned;
        std::vector<uint32_t> joint_of(bones.size(), UINT32_MAX);
        for (uint32_t index = 0; index < joints.size(); ++index) {
            joint_of[joints[index].bone] = index;
        }
        // The nearest joint at or above a bone.
        const auto owner = [&](uint32_t bone) {
            for (; bone < bones.size(); bone = bones[bone].parent_index) {
                if (joint_of[bone] != UINT32_MAX) {
                    return joint_of[bone];
                }
            }
            return UINT32_MAX;
        };
        auto& member = plan->member;
        member.assign(joints.size(), 0);
        for (uint32_t index = 0; index < joints.size(); ++index) {
            member[index] = joints[index].cloth_group != 0 || joints[index].team != 0 ? 1 : 0;
        }
        for (bool grown = true; grown;) {
            grown = false;
            // Joints ascend by bone: one pass takes whole subtrees.
            for (uint32_t index = 0; index < joints.size(); ++index) {
                const auto above = owner(bones[joints[index].bone].parent_index);
                if (member[index] == 0 && above != UINT32_MAX && member[above] != 0) {
                    member[index] = 1;
                    grown = true;
                }
            }
            for (const auto& link : springs.links) {
                if (!kept(link)) {
                    continue;
                }
                const bool any = member[link.a] != 0 || member[link.b] != 0 ||
                                 (link.c != UINT32_MAX && member[link.c] != 0);
                const bool all = member[link.a] != 0 && member[link.b] != 0 &&
                                 (link.c == UINT32_MAX || member[link.c] != 0);
                if (any && !all) {
                    member[link.a] = member[link.b] = 1;
                    if (link.c != UINT32_MAX) {
                        member[link.c] = 1;
                    }
                    grown = true;
                }
            }
        }
        auto& particles = plan->particles;
        std::vector<uint32_t> slot_of(joints.size(), kPinned);
        // The particle at each island joint's pivot: the tail particle above
        // it, its own pivot particle, or kPinned (the posed bones).
        std::vector<uint32_t> pivot_slot(joints.size(), kPinned);
        // Magica Cloth 2 teams always simulate their pivots.
        const bool pivots = (SpringFixes() & kFixPivots) != 0 || !springs.teams.empty();
        uint32_t chains = 0;
        for (uint32_t index = 0; index < joints.size(); ++index) {
            if (member[index] == 0) {
                continue;
            }
            const auto above = owner(bones[joints[index].bone].parent_index);
            auto parent = above != UINT32_MAX && member[above] != 0 ? slot_of[above] : kPinned;
            // Magica Cloth 2 BoneCloth simulates every bone's pivot: a bone
            // whose pivot is not the tail of the joint above (a branch off
            // the side of that bone, overlapping bones, a tail averaging two
            // children) hangs from that joint's pivot through a pivot
            // particle of its own instead.
            if (pivots && parent != kPinned) {
                const auto point = [&](uint32_t bone) {
                    const auto& pivot = bones[bone].pivot;
                    return Vec3{pivot[0] * kModelUnit, pivot[1] * kModelUnit,
                                pivot[2] * kModelUnit};
                };
                const auto head = point(joints[index].bone);
                const auto& tail = joints[above].tail;
                if (Length(Sub(head, Vec3{tail[0], tail[1], tail[2]})) > kPivotGap) {
                    if (Length(Sub(head, point(joints[above].bone))) <= kPivotGap) {
                        // At the pivot of the joint above (a twin bone):
                        // it hangs from what that joint hangs from.
                        parent = pivot_slot[above];
                    } else {
                        const auto slot = static_cast<uint32_t>(particles.size());
                        auto& particle = particles.emplace_back();
                        particle.joint = index;
                        particle.pivot = above;
                        particle.parent = pivot_slot[above];
                        // The island's attraction turns a branch as the bone
                        // it sits on turns (a team's angle constraint takes
                        // Magica's frames, those of its edges).
                        particle.frame = joints[index].team == 0 ? slot_of[above] : kPinned;
                        particle.team = joints[index].team;
                        particle.chain = particle.parent == kPinned
                                             ? chains++
                                             : particles[particle.parent].chain;
                        parent = slot;
                    }
                }
            }
            pivot_slot[index] = parent;
            const auto slot = static_cast<uint32_t>(particles.size());
            slot_of[index] = slot;
            auto& particle = particles.emplace_back();
            particle.joint = index;
            particle.parent = parent;
            particle.team = joints[index].team;
            particle.chain =
                particle.parent == kPinned ? chains++ : particles[particle.parent].chain;
        }
        plan->chains = chains;
        // Colliders an island joint carries move with the island: its
        // segments touch as the baked cloth pairs list instead. Each particle
        // may touch the others its joint's chain names, but for those its own
        // swing carries.
        plan->carried.assign(colliders.size(), 0);
        for (size_t index = 0; index < colliders.size(); ++index) {
            const auto carrier = owner(colliders[index].bone);
            if (carrier != UINT32_MAX && member[carrier] != 0) {
                plan->carried[index] = 1;
            }
        }
        // Whether a joint the island leaves to the default springs turns a
        // bone the island reads (its joints' bones and capsules) or carries a
        // collider: an island step between the default springs' steps poses
        // their bones first.
        for (uint32_t index = 0; index < joints.size() && !plan->island_follows; ++index) {
            if (member[index] != 0) {
                continue;
            }
            const auto first = joints[index].bone;
            const auto end = bones[first].subtree_end;
            const auto turns = [&](uint32_t bone) { return bone >= first && bone < end; };
            plan->island_follows = std::ranges::any_of(colliders, [&](const bake::SpringCollider& c) {
                return turns(c.bone);
            });
            for (uint32_t other = 0; other < joints.size() && !plan->island_follows; ++other) {
                const auto& joint = joints[other];
                plan->island_follows =
                    member[other] != 0 &&
                    (turns(joint.bone) ||
                     (joint.backstop != 0 && turns(springs.body[joint.backstop - 1].bone)) ||
                     (joint.sync != 0 && turns(springs.body[joint.sync - 1].bone)));
            }
        }
        std::vector<uint8_t> listed(colliders.size(), 0);
        for (auto& particle : particles) {
            const auto& joint = joints[particle.joint];
            const auto subtree_end = bones[joint.bone].subtree_end;
            particle.refs_first = static_cast<uint32_t>(plan->collider_refs.size());
            for (auto ref = springs.chain_offsets[joint.chain];
                 ref < springs.chain_offsets[joint.chain + 1]; ++ref) {
                const auto collider = springs.chain_colliders[ref];
                const auto bone = colliders[collider].bone;
                if (plan->carried[collider] != 0 ||
                    (bone >= joint.bone && bone < subtree_end)) {
                    continue;
                }
                listed[collider] = 1;
                plan->collider_refs.push_back(collider);
            }
            particle.refs_count =
                static_cast<uint32_t>(plan->collider_refs.size()) - particle.refs_first;
        }
        for (uint32_t collider = 0; collider < colliders.size(); ++collider) {
            if (listed[collider] != 0) {
                plan->colliders.push_back(collider);
            }
        }
        // Of two segments with different layers, the higher one's stays
        // outside. The pairs go by their chains, then in slot order, whatever
        // the list's.
        auto& pairs = plan->pairs;
        for (const auto& pair : springs.cloth_pairs) {
            if (member[pair.a] == 0 || member[pair.b] == 0) {
                continue;
            }
            const auto a = slot_of[pair.a];
            const auto b = slot_of[pair.b];
            const auto a_layer = joints[pair.a].cloth_layer;
            const auto b_layer = joints[pair.b].cloth_layer;
            const int32_t order = a_layer == 0 || b_layer == 0 || a_layer == b_layer ? 0
                                  : a_layer > b_layer                            ? 1
                                                                                 : -1;
            pairs.push_back(a < b ? SpringIslandPair{a, b, pair.distance, order}
                                  : SpringIslandPair{b, a, pair.distance, -order});
        }
        const auto chain_pair = [&](const SpringIslandPair& pair) {
            const auto a = particles[pair.a].chain;
            const auto b = particles[pair.b].chain;
            return std::pair{std::min(a, b), std::max(a, b)};
        };
        std::ranges::sort(pairs, [&](const SpringIslandPair& x, const SpringIslandPair& y) {
            const auto x_chains = chain_pair(x);
            const auto y_chains = chain_pair(y);
            return x_chains != y_chains ? x_chains < y_chains
                   : x.a != y.a         ? x.a < y.a
                                        : x.b < y.b;
        });
        auto& groups = plan->groups;
        for (uint32_t k = 0; k < pairs.size(); ++k) {
            const auto chains_of = chain_pair(pairs[k]);
            if (groups.empty() ||
                std::pair{groups.back().a_chain, groups.back().b_chain} != chains_of) {
                groups.push_back({chains_of.first, chains_of.second, k, k, 0.0f});
            }
            auto& group = groups.back();
            group.end = k + 1;
            group.distance = std::max(group.distance, pairs[k].distance);
        }
        for (const auto& link : springs.links) {
            if (kept(link) && member[link.a] != 0) {
                plan->links.push_back(
                    {slot_of[link.a], slot_of[link.b],
                     link.c == UINT32_MAX ? UINT32_MAX : slot_of[link.c], link.share,
                     link.rest});
            }
        }
        // Whether the links close a ring of strands: a cycle among the chains
        // they join.
        {
            std::vector<uint32_t> root(chains);
            std::iota(root.begin(), root.end(), 0u);
            const auto find = [&](uint32_t chain) {
                while (root[chain] != chain) {
                    chain = root[chain] = root[root[chain]];
                }
                return chain;
            };
            std::vector<std::pair<uint32_t, uint32_t>> joined;
            for (const auto& link : plan->links) {
                for (const auto other : {link.b, link.c}) {
                    const auto a = particles[link.a].chain;
                    if (other != kPinned && particles[other].chain != a) {
                        joined.emplace_back(std::min(a, particles[other].chain),
                                            std::max(a, particles[other].chain));
                    }
                }
            }
            std::ranges::sort(joined);
            joined.erase(std::unique(joined.begin(), joined.end()), joined.end());
            for (const auto& [a, b] : joined) {
                const auto x = find(a);
                const auto y = find(b);
                if (x == y) {
                    plan->island_rings = true;
                    break;
                }
                root[x] = y;
            }
        }
        // Cloth pieces, with Magica cloth damping only: the linked strands of
        // cloth proper (the group the joint, or the nearest grouped joint
        // above it, has).
        if (springs.cloth_damping != bake::SpringClothDamping::kNone) {
            const auto group_of = [&](uint32_t slot) {
                for (; slot != kPinned; slot = particles[slot].parent) {
                    const auto group = joints[particles[slot].joint].cloth_group;
                    if (group != 0) {
                        return group;
                    }
                }
                return uint32_t{0};
            };
            for (const auto& link : plan->links) {
                for (const auto slot : {link.a, link.b, link.c}) {
                    if (slot != kPinned) {
                        particles[slot].piece = group_of(slot) == kClothGroupCloth;
                    }
                }
            }
        }
        // Magica Cloth 2 BoneCloth: each particle's depth along its chain,
        // and the triangle bending pairs of the pieces' panels. A lateral
        // link a-b between two particles whose heads are particles closes a
        // quad (parent(a), a, b, parent(b)), split along a-parent(b); every
        // edge two triangles share makes a pair (their far corners, then the
        // edge).
        if (springs.cloth_damping == bake::SpringClothDamping::kMagicaCloth) {
            plan->island_magica = true;
            std::vector<uint32_t> level(particles.size(), 1);
            std::vector<uint32_t> deepest(plan->chains, 1);
            for (uint32_t slot = 0; slot < particles.size(); ++slot) {
                const auto parent = particles[slot].parent;
                level[slot] = parent == kPinned ? 1 : level[parent] + 1;
                deepest[particles[slot].chain] =
                    std::max(deepest[particles[slot].chain], level[slot]);
            }
            for (uint32_t slot = 0; slot < particles.size(); ++slot) {
                particles[slot].depth = static_cast<float>(level[slot]) /
                                        static_cast<float>(deepest[particles[slot].chain]);
            }
        }
        // Magica Cloth 2 teams: every team particle takes Magica's velocity
        // shares, friction and speed limit (as a cloth piece does) and its
        // team's depth (a pivot particle the joint above's).
        for (auto& particle : particles) {
            if (particle.team == 0) {
                continue;
            }
            plan->island_teams = true;
            particle.piece = true;
            particle.depth = joints[particle.pivot != kPinned ? particle.pivot : particle.joint].depth;
        }
        if (springs.cloth_damping == bake::SpringClothDamping::kMagicaCloth) {
            std::vector<std::array<uint32_t, 3>> triangles;
            for (const auto& link : plan->links) {
                if (link.c != kPinned || !particles[link.a].piece || !particles[link.b].piece) {
                    continue;
                }
                const auto pa = particles[link.a].parent;
                const auto pb = particles[link.b].parent;
                if (pa == kPinned || pb == kPinned || pa == pb) {
                    continue;
                }
                triangles.push_back({pa, link.a, pb});
                triangles.push_back({link.a, link.b, pb});
            }
            std::map<std::pair<uint32_t, uint32_t>, std::vector<uint32_t>> edge_triangles;
            for (uint32_t t = 0; t < triangles.size(); ++t) {
                const auto& tri = triangles[t];
                for (int e = 0; e < 3; ++e) {
                    const auto u = tri[e];
                    const auto v = tri[(e + 1) % 3];
                    edge_triangles[{std::min(u, v), std::max(u, v)}].push_back(t);
                }
            }
            const auto far_corner = [&](uint32_t t, uint32_t u, uint32_t v) {
                for (const auto p : triangles[t]) {
                    if (p != u && p != v) {
                        return p;
                    }
                }
                return kPinned;
            };
            for (const auto& [edge, list] : edge_triangles) {
                for (size_t i = 0; i + 1 < list.size(); ++i) {
                    for (size_t j = i + 1; j < list.size(); ++j) {
                        const auto p0 = far_corner(list[i], edge.first, edge.second);
                        const auto p1 = far_corner(list[j], edge.first, edge.second);
                        if (p0 != kPinned && p1 != kPinned && p0 != p1) {
                            plan->island_bends.push_back({p0, p1, edge.first, edge.second});
                        }
                    }
                }
            }
        }
        // Lane batches (see the top of the file): a bone turns after the one
        // above (a pivot particle after the bone it sits on); a particle's
        // chain constraints move it, its parent and the bone above that and
        // read the heads above (the tether's anchor); its collider contacts
        // move it and its parent; a link moves its three.
        const auto count = static_cast<uint32_t>(particles.size());
        std::vector<uint32_t> scratch;
        BuildLaneBatches(
            count, count,
            [&](uint32_t slot, auto&& reads, auto&& writes) {
                if (particles[slot].parent != kPinned) {
                    reads(particles[slot].parent);
                }
                if (particles[slot].frame != kPinned) {
                    reads(particles[slot].frame);
                }
                writes(slot);
            },
            plan->island_depths, scratch);
        BuildLaneBatches(
            count, count,
            [&](uint32_t slot, auto&& reads, auto&& writes) {
                writes(slot);
                for (auto above = particles[slot].parent, level = 0u; above != kPinned;
                     above = particles[above].parent, ++level) {
                    if (level < 2) {
                        writes(above);
                    } else {
                        reads(above);
                    }
                }
            },
            plan->island_chains, scratch);
        BuildLaneBatches(
            count, count,
            [&](uint32_t slot, auto&& reads, auto&& writes) {
                writes(slot);
                if (particles[slot].parent != kPinned) {
                    writes(particles[slot].parent);
                }
            },
            plan->island_colliders, scratch);
        BuildLaneBatches(
            static_cast<uint32_t>(plan->links.size()), count,
            [&](uint32_t index, auto&& reads, auto&& writes) {
                const auto& link = plan->links[index];
                writes(link.a);
                writes(link.b);
                if (link.c != kPinned) {
                    writes(link.c);
                }
            },
            plan->island_links, scratch);
    }
    const auto in_island = [&](uint32_t index) {
        return !plan->member.empty() && plan->member[index] != 0;
    };
    // Links: a joint's level is the number of joints of its chain above it.
    // Linked chains step level by level at their first joint, so none may
    // hang below a joint of another chain; links join joints of one level.
    plan->linked.assign(joints.size(), 0);
    if (std::ranges::any_of(springs.links, kept)) {
        const auto chain_count = springs.chain_centers.size();
        std::vector<uint8_t> chain_linked(chain_count, 0);
        for (const auto& link : springs.links) {
            if (!kept(link) || in_island(link.a)) {
                continue;  // the island steps its links
            }
            chain_linked[joints[link.a].chain] = 1;
            chain_linked[joints[link.b].chain] = 1;
        }
        std::vector<uint32_t> joint_of(bones.size(), UINT32_MAX);
        for (uint32_t index = 0; index < joints.size(); ++index) {
            joint_of[joints[index].bone] = index;
        }
        std::vector<uint32_t> level(joints.size(), 0);
        uint32_t levels = 0;
        bool usable = true;
        for (uint32_t index = 0; index < joints.size(); ++index) {
            const auto chain = joints[index].chain;
            for (auto bone = bones[joints[index].bone].parent_index; bone < bones.size();
                 bone = bones[bone].parent_index) {
                const auto above = joint_of[bone];
                if (above == UINT32_MAX) {
                    continue;
                }
                if (joints[above].chain == chain) {
                    level[index] = level[above] + 1;
                } else if (chain_linked[chain] != 0) {
                    usable = false;
                }
                break;
            }
            if (chain_linked[chain] != 0) {
                levels = std::max(levels, level[index] + 1);
            }
        }
        if (usable) {
            plan->link_first = joints.size();
            plan->link_level_offsets.push_back(0);
            plan->link_link_offsets.push_back(0);
            for (uint32_t current = 0; current < levels; ++current) {
                for (uint32_t index = 0; index < joints.size(); ++index) {
                    if (chain_linked[joints[index].chain] != 0 && level[index] == current &&
                        !in_island(index)) {
                        plan->link_order.push_back(index);
                        plan->linked[index] = 1;
                        plan->link_first = std::min<size_t>(plan->link_first, index);
                    }
                }
                plan->link_level_offsets.push_back(
                    static_cast<uint32_t>(plan->link_order.size()));
                for (uint32_t link = 0; link < springs.links.size(); ++link) {
                    const auto& value = springs.links[link];
                    if (kept(value) && level[value.a] == current &&
                        level[value.b] == current && !in_island(value.a)) {
                        plan->link_links.push_back(link);
                    }
                }
                plan->link_link_offsets.push_back(
                    static_cast<uint32_t>(plan->link_links.size()));
            }
        }
    }
    // kFixRestAllowance / kFixRenderReach: the joints' extra reach against
    // the outside colliders they may touch (ColliderReach), in the bind pose.
    if ((SpringFixes() & (kFixRestAllowance | kFixRenderReach)) != 0) {
        ColliderReach reach(model, (SpringFixes() & kFixRenderReach) != 0);
        const auto pivot_of = [&](uint32_t bone) {
            const auto& pivot = bones[bone].pivot;
            return Vec3{pivot[0] * kModelUnit, pivot[1] * kModelUnit, pivot[2] * kModelUnit};
        };
        const auto tail_of = [&](uint32_t joint) {
            const auto& tail = joints[joint].tail;
            return Vec3{tail[0], tail[1], tail[2]};
        };
        plan->chain_extra_first.assign(joints.size() + 1, 0);
        for (uint32_t index = 0; index < joints.size(); ++index) {
            const auto& joint = joints[index];
            plan->chain_extra_first[index] = static_cast<uint32_t>(plan->chain_extra.size());
            for (auto ref = springs.chain_offsets[joint.chain];
                 ref < springs.chain_offsets[joint.chain + 1]; ++ref) {
                plan->chain_extra.push_back(reach.Extra(index, colliders[springs.chain_colliders[ref]],
                                                        pivot_of(joint.bone), tail_of(index), true, {}));
            }
        }
        plan->chain_extra_first[joints.size()] = static_cast<uint32_t>(plan->chain_extra.size());
        // Island particles: a tail particle's bone and the lateral links it
        // starts; a pivot particle's bone from the pivot above to its own.
        constexpr auto kPinned = SpringIslandParticle::kPinned;
        const auto& particles = plan->particles;
        const auto rest_of = [&](uint32_t slot) {
            const auto& particle = particles[slot];
            return particle.pivot != kPinned ? pivot_of(joints[particle.joint].bone)
                                             : tail_of(particle.joint);
        };
        std::vector<std::array<Vec3, 2>> chords;
        plan->collider_extra.resize(plan->collider_refs.size(), 0.0f);
        for (uint32_t slot = 0; slot < particles.size(); ++slot) {
            const auto& particle = particles[slot];
            const bool pivot = particle.pivot != kPinned;
            const auto head =
                pivot_of(joints[pivot ? particle.pivot : particle.joint].bone);
            chords.clear();
            for (const auto& link : plan->links) {
                if (link.a == slot) {
                    const auto b = rest_of(link.b);
                    chords.push_back({rest_of(slot), link.c == kPinned
                                                         ? b
                                                         : Lerp(b, rest_of(link.c), link.share)});
                }
            }
            for (auto ref = particle.refs_first; ref < particle.refs_first + particle.refs_count;
                 ++ref) {
                plan->collider_extra[ref] = reach.Extra(
                    particle.joint, colliders[plan->collider_refs[ref]], head, rest_of(slot), !pivot,
                    chords);
            }
        }
    }
    // Head look: the look shares of the look bone's subtree, bone by bone
    // (baked order puts parents first): a joint's own, else its parent's; the
    // joints there keep their side of colliders and backstops.
    if (springs.look_bone != 0 && springs.look_bone <= bones.size() &&
        std::ranges::any_of(joints, [](const bake::SpringJoint& joint) { return joint.look_share > 0.0f; })) {
        const auto look = springs.look_bone - 1;
        const auto end = bones[look].subtree_end;
        plan->look_shares.assign(bones.size(), 0.0f);
        plan->look_carried.assign(bones.size(), 0);
        plan->keep_side.assign(joints.size(), 0);
        plan->look_first = end;
        plan->look_end = end;
        size_t next_joint = static_cast<size_t>(
            std::ranges::lower_bound(joints, look, {}, &bake::SpringJoint::bone) - joints.begin());
        for (auto bone = look; bone < end; ++bone) {
            const auto parent = bones[bone].parent_index;
            const bool inside = bone != look && parent < bones.size();
            auto share = inside ? plan->look_shares[parent] : 0.0f;
            bool carried = inside && plan->look_carried[parent] != 0;
            if (next_joint < joints.size() && joints[next_joint].bone == bone) {
                share = joints[next_joint].look_share;
                carried = carried || share > 0.0f;
                plan->keep_side[next_joint] = 1;
                ++next_joint;
            }
            plan->look_shares[bone] = share;
            plan->look_carried[bone] = carried ? 1 : 0;
            if (carried) {
                plan->look_first = std::min(plan->look_first, bone);
            }
        }
    }
    return plan;
}

std::shared_ptr<const ModelState::SpringPlan> ModelState::SpringPlanOf(
    const bake::BakedModel& model, bool island) {
    // Slot 1, the default form, only for a model whose island it can turn
    // off; every other model has the one plan.
    const auto& springs = model.Springs();
    const bool default_form =
        !island && springs.default_form &&
        std::ranges::any_of(springs.joints,
                            [](const bake::SpringJoint& joint) { return joint.cloth_group != 0; });
    return model.Derived<SpringPlan>(default_form ? 1 : 0, [&] {
        return BuildSpringPlan(model, !default_form);
    });
}

void ModelState::PrepareSprings(const bake::BakedModel& model) {
    if (model.Springs().joints.empty()) {
        return;
    }
    SpringPlanOf(model, true);
    SpringPlanOf(model, false);
}

void ModelState::SetSpringTier(bool island, float rate) {
    spring_off_ = !(rate > 0.0f);
    // Off holds every chain in the form and at the rate it had: turned on
    // again it goes on from there.
    if (!spring_off_) {
        spring_island_on_ = island;
        spring_step_ = 1.0f / std::clamp(rate, kMinTierRate, 1.0f / kFixedStepSeconds);
    }
}

// Head look (BakedSprings::look_bone): looking up turns the head about its
// pivot, and a strand that hangs below the pivot (back hair down the neck and
// the back) turns with it as animated: its lower end swings forward through the
// neck and the chest, and the springs' target there pulls the hair in front of
// the body. Each joint keeps its look_share of the head's look up (its pitch
// against the neck, look_neck) out of its animated pose: its bone turns back
// about its pivot by its share less the share of the bones above it (those
// below come along), so a strand hangs from the head near the pivot and from
// the neck lower down, as hair resting on the neck and the back does. The
// springs read these animated poses for everything (targets, limits, the
// animated side of contacts and backstops), so every solver form follows
// alike. No look up: the poses as animated, bit for bit.
void ModelState::CompensateLook(const SpringPlan& plan) {
    if (plan.look_shares.empty() || plan.look_first >= plan.look_end) {
        return;
    }
    const auto& bones = baked_model_->Bones().list;
    const auto& springs = baked_model_->Springs();
    const auto look = springs.look_bone - 1;
    const auto neck = springs.look_neck != 0 ? springs.look_neck - 1 : bones[look].parent_index;
    if (neck >= bones.size() || bone_visited_[look] == 0 || bone_visited_[neck] == 0) {
        return;
    }
    // The turn that takes the head's posed frame back to the neck's, from
    // their unit basis columns: back = neck * head^T, as axis and angle.
    mat3 head;
    mat3 carrier;
    glm_mat4_pick3(bone_poses_[look].pose, head);
    glm_mat4_pick3(bone_poses_[neck].pose, carrier);
    for (int column = 0; column < 3; ++column) {
        const auto head_column = Normalize({head[column][0], head[column][1], head[column][2]}, {});
        const auto neck_column =
            Normalize({carrier[column][0], carrier[column][1], carrier[column][2]}, {});
        for (int row = 0; row < 3; ++row) {
            head[column][row] = head_column[row];
            carrier[column][row] = neck_column[row];
        }
    }
    mat3 head_inverse;
    glm_mat3_transpose_to(head, head_inverse);
    mat3 back;
    glm_mat3_mul(carrier, head_inverse, back);
    const Vec3 skew{back[1][2] - back[2][1], back[2][0] - back[0][2], back[0][1] - back[1][0]};
    const auto sine2 = Length(skew);
    if (!(sine2 > kEpsilon) || !IsFinite(skew)) {
        return;
    }
    const auto turn_angle =
        std::atan2(0.5f * sine2, std::clamp(0.5f * (back[0][0] + back[1][1] + back[2][2] - 1.0f), -1.0f, 1.0f));
    // Only the look up: the turn back's part about the neck's side axis
    // (its rotation vector's X in the neck's frame, negative when the head
    // looked up; the model faces -Z). Looking down swings back hair away from
    // the body, and a turn back from there led strands rooted high on the
    // skull forward into the neck (3.1蕾米埃尔-白 at 45 degrees down: 3.8 ->
    // 17.5 cm in front); turning aside or tilting is left as animated too.
    const Vec3 side{carrier[0][0], carrier[0][1], carrier[0][2]};
    const auto pitch = Dot(Scale(skew, turn_angle / sine2), side);
    if (!(pitch < -kEpsilon)) {
        return;
    }
    const auto axis = Scale(side, -1.0f);
    const auto angle = -pitch;
    // Per bone its turn as the joints at and above it leave it: rotation R
    // and translation t (x -> R x + t), each joint adding the turn about its
    // pivot (where the bones above put it) by its share less theirs.
    auto& deltas = spring_look_deltas_;
    deltas.resize(bones.size());
    const SpringLookDelta none{.rotation = {1.0f, 0.0f, 0.0f, 0.0f, 1.0f, 0.0f, 0.0f, 0.0f, 1.0f}};
    for (auto bone = plan.look_first; bone < plan.look_end; ++bone) {
        if (plan.look_carried[bone] == 0) {
            continue;
        }
        const auto parent = bones[bone].parent_index;
        auto delta = parent < bones.size() && plan.look_carried[parent] != 0 ? deltas[parent] : none;
        mat3 rotation;
        std::memcpy(rotation, delta.rotation.data(), sizeof(mat3));
        const auto share = plan.look_shares[bone];
        auto& pose = bone_poses_[bone];
        if (share != delta.share) {
            const auto& pivot = bones[bone].pivot;
            const auto posed = TransformPoint(
                pose.pose, {pivot[0] * kModelUnit, pivot[1] * kModelUnit, pivot[2] * kModelUnit});
            const auto at = Add(Rotate(rotation, posed),
                                {delta.translation[0], delta.translation[1], delta.translation[2]});
            const auto turn = (share - delta.share) * angle;
            mat3 step;
            AxisAngle(axis, std::cos(turn), std::sin(turn), step);
            mat3 turned;
            glm_mat3_mul(step, rotation, turned);
            glm_mat3_copy(turned, rotation);
            const auto moved = Add(Rotate(step, Sub({delta.translation[0], delta.translation[1],
                                                     delta.translation[2]},
                                                    at)),
                                   at);
            std::memcpy(delta.rotation.data(), rotation, sizeof(mat3));
            delta.translation = {moved[0], moved[1], moved[2]};
            delta.share = share;
        }
        deltas[bone] = delta;
        if (bone_visited_[bone] == 0) {
            continue;
        }
        mat4 turn = GLM_MAT4_IDENTITY_INIT;
        for (int column = 0; column < 3; ++column) {
            for (int row = 0; row < 3; ++row) {
                turn[column][row] = rotation[column][row];
            }
        }
        turn[3][0] = delta.translation[0];
        turn[3][1] = delta.translation[1];
        turn[3][2] = delta.translation[2];
        mat4 posed;
        glm_mat4_mul(turn, pose.pose, posed);
        glm_mat4_copy(posed, pose.pose);
        mat3 normal;
        glm_mat3_mul(rotation, pose.normal, normal);
        glm_mat3_copy(normal, pose.normal);
    }
}

void ModelState::StepSprings(const PhysicsFrame& frame) {
    const auto& springs = baked_model_->Springs();
    const auto& joints = springs.joints;
    if (joints.empty()) {
        spring_tails_.clear();
        spring_plan_ = nullptr;
        spring_plan_model_ = nullptr;
        spring_previous_poses_.clear();
        spring_centers_.clear();
        spring_collider_ends_.clear();
        return;
    }
    const auto& bones = baked_model_->Bones().list;
    const auto& colliders = springs.colliders;
    // Contact statistics, when a replay asks for them.
    auto* const stats = spring_stats_;
    if (stats != nullptr && stats->joints.size() != joints.size()) {
        stats->joints.assign(joints.size(), SpringStats::Joint{});
    }
    // Part timers, when a profile asks for them.
    ProfileClock clock(spring_profile_);
    auto limits_part = SpringProfile::kLimits;

    auto dt = frame.delta_seconds;
    const bool motion_finite = std::all_of(
        &frame.motion[0][0], &frame.motion[0][0] + 16,
        [](float value) { return std::isfinite(value); });
    // The model's shared plan for the form the tier wants. Another baked
    // model with the same springs and bones (a mesh LOD level) or the other
    // form of the same continues the springs; anything else restarts them. A
    // form change starts over the island's and the links' own state and
    // blends the drawn tails.
    bool same_springs = true;
    if (spring_plan_ == nullptr || spring_plan_model_ != baked_model_.get() ||
        spring_plan_island_ != spring_island_on_) {
        auto plan = SpringPlanOf(*baked_model_, spring_island_on_);
        same_springs = spring_plan_ != nullptr && plan->fingerprint == spring_plan_->fingerprint;
        const bool switched = same_springs && plan->island != spring_plan_->island;
        if (!same_springs || switched) {
            auto& island = spring_island_;
            // The plan's particles at their defaults, field by field.
            static_assert(kLinkEnds == kKept + SpringIslandParticle::kKeptContacts);
            const auto count = static_cast<uint32_t>(plan->particles.size());
            island.count = count;
            island.stride = (count + kLaneAlign - 1) / kLaneAlign * kLaneAlign;
            island.substep = 0.0f;
            island.values.assign(size_t{kValueCount} * island.stride, 0.0f);
            island.words.assign(size_t{kWordCount} * island.stride, 0u);
            island.flags.assign(island.stride, 0u);
            const IslandFields fields{island.values, island.words, island.flags, island.stride};
            for (uint32_t slot = 0; slot < count; ++slot) {
                const auto& particle = plan->particles[slot];
                fields.At(kHit, slot) = joints[particle.joint].hit_radius;
                fields.At(kAttract, slot) = -1.0f;
                fields.At(kInverseMass, slot) = 1.0f;
                const mat3 identity = GLM_MAT3_IDENTITY_INIT;
                fields.Store(kTurn, slot, identity);
                fields.Word(kContactCollider, slot) = SpringStats::kNone;
                for (uint32_t k = 0; k < SpringIslandParticle::kKeptContacts; ++k) {
                    fields.Word(kKept + k, slot) = SpringStats::kNone;
                }
            }
            island.active.assign(plan->pairs.size(), 0);
            island.chain_bounds.resize(plan->chains);
            if (plan->island) {
                island.ends_old.resize(colliders.size());
                island.ends_seen.assign(colliders.size(), 0);
            } else {
                island.ends_old.clear();
                island.ends_seen.clear();
            }
            spring_link_states_.assign(plan->link_order.empty() ? 0 : joints.size(),
                                       SpringLinkState{});
            spring_blend_start_ = spring_blend_start_ || switched;
        }
        spring_plan_ = std::move(plan);
        spring_plan_model_ = baked_model_.get();
        spring_plan_island_ = spring_island_on_;
        spring_holds_dirty_ = true;
    }
    const auto& plan = *spring_plan_;
    bool reset = frame.reset || !same_springs ||
                 spring_tails_.size() != joints.size() || !motion_finite ||
                 !std::isfinite(dt) || dt < 0.0f;
    dt = reset ? 0.0f : std::min(dt, kMaxStepSeconds);
    // Spring LOD: the chains that hold (whole pieces), and whether nothing
    // steps: every live joint was held at the latest extraction and every
    // chain still holds (springs off, or every chain held). Going on from
    // there, the drawn tails blend from where they were held.
    if (spring_holds_dirty_) {
        spring_all_held_ = ResolveSpringHolds(*baked_model_, spring_chain_modes_, spring_chain_held_);
        spring_holds_dirty_ = false;
    }
    const bool frozen = !reset && spring_frozen_ && (spring_off_ || spring_all_held_);
    if (!reset && spring_frozen_ && !frozen) {
        spring_blend_start_ = true;
    }
    // The tier's step (the island runs at the full rate). A new step keeps
    // each tail's speed: its previous position moves to one new step behind.
    const float step_seconds = plan.island ? kFixedStepSeconds : spring_step_;
    if (step_seconds != spring_stepped_) {
        if (!reset) {
            const auto scale = step_seconds / spring_stepped_;
            for (auto& tail : spring_tails_) {
                tail.previous = Sub(tail.current, Scale(Sub(tail.current, tail.previous), scale));
            }
            spring_blend_start_ = true;
        }
        spring_stepped_ = step_seconds;
    }
    auto& velocity_estimate = spring_body_velocity_;
    auto& velocity_change = spring_body_velocity_change_;
    auto& island_velocity_change = spring_island_velocity_change_;
    if (reset) {
        spring_tails_.assign(joints.size(), SpringTail{});
        spring_accumulator_ = 0.0f;
        velocity_estimate = {};
        velocity_change = {};
        island_velocity_change = {};
        spring_centers_.assign(springs.chain_centers.size(), SpringCenter{});
        spring_collider_ends_.assign(colliders.size(), SpringColliderEnds{});
        for (size_t index = 0; index < colliders.size(); ++index) {
            spring_collider_ends_[index].moving = plan.moving[index] != 0;
        }
        // The island's held contacts start over too.
        auto& island = spring_island_;
        const IslandFields fields{island.values, island.words, island.flags, island.stride};
        for (uint32_t slot = 0; slot < island.count; ++slot) {
            for (uint32_t k = 0; k < SpringIslandParticle::kKeptContacts; ++k) {
                fields.Word(kKept + k, slot) = SpringStats::kNone;
            }
            fields.At(kFriction, slot) = 0.0f;
            fields.At(kStick, slot) = 0.0f;
            fields.Set(kFrictionNormal, slot, {});
            fields.Set(kSurfaceVelocity, slot, {});
        }
        std::ranges::fill(spring_island_.active, uint8_t{0});
        std::ranges::fill(spring_island_.ends_seen, uint8_t{0});
        spring_blend_start_ = false;
        spring_blend_left_ = 0.0f;
    } else {
        // The motion the springs feel: beyond the inertia limits the model
        // carries its tails (and everything below that stands for the body
        // a step ago) instead of leaving them behind in the world.
        mat4 motion;
        LimitMotion(frame.motion, dt, springs.inertia_turn_limit,
                    springs.inertia_move_limit, springs.inertia_damping, motion);
        // Magica Cloth 2 teams (InertiaConstraint): the share of the motion a
        // team's world inertia keeps, within its speed limits, and of that the
        // share its local inertia keeps, less depth_inertia (1 - depth^2). A
        // frame longer than kMagicaMaxSteps steps carries the share of its
        // motion those steps do not simulate (TeamManager skipCount).
        const auto simulated = std::min(dt, kMagicaMaxSteps * kMagicaStepSeconds);
        const auto unskipped = dt > 0.0f ? simulated / dt : 1.0f;
        const auto team_motion = [&](const bake::SpringJoint& joint, mat4 out) {
            const auto& team = springs.teams[joint.team - 1];
            const auto keep = team.local_inertia *
                              (1.0f - team.depth_inertia * (1.0f - joint.depth * joint.depth));
            LimitMotion(frame.motion, dt, team.turn_limit, team.move_limit, 1.0f - keep, out,
                        team.world_inertia * unskipped);
        };
        mat4 joint_motion;
        for (size_t index = 0; index < spring_tails_.size(); ++index) {
            auto& tail = spring_tails_[index];
            const vec4* moved = motion;
            if (joints[index].team != 0) {
                team_motion(joints[index], joint_motion);
                moved = joint_motion;
            }
            tail.current = TransformPoint(moved, tail.current);
            tail.previous = TransformPoint(moved, tail.previous);
        }
        // Pivot particles keep their state in the island: they move as their
        // joint's tail does (a team's by its inertia). Left where the body was
        // (before, all but a team's), a pivot met its bone a frame's travel
        // away: walking, 7 cm a frame at 60 fps (3.1蕾米埃尔-泳装's wings
        // flailed 10-25 cm a frame).
        if (spring_island_.count == plan.particles.size()) {
            auto& island = spring_island_;
            const IslandFields fields{island.values, island.words, island.flags, island.stride};
            for (uint32_t slot = 0; slot < island.count; ++slot) {
                const auto& particle = plan.particles[slot];
                if (particle.pivot == SpringIslandParticle::kPinned) {
                    continue;
                }
                const vec4* moved = motion;
                if (particle.team != 0) {
                    team_motion(joints[particle.joint], joint_motion);
                    moved = joint_motion;
                }
                fields.Set(kX, slot, TransformPoint(moved, fields.Get(kX, slot)));
                mat3 turn;
                for (int column = 0; column < 3; ++column) {
                    for (int row = 0; row < 3; ++row) {
                        turn[column][row] = moved[column][row];
                    }
                }
                fields.Set(kVelocity, slot, Rotate(turn, fields.Get(kVelocity, slot)));
            }
        }
        for (auto& ends : spring_island_.ends_old) {
            const auto head = TransformPoint(motion, {ends[0], ends[1], ends[2]});
            const auto tail = TransformPoint(motion, {ends[3], ends[4], ends[5]});
            ends = {head[0], head[1], head[2], tail[0], tail[1], tail[2]};
        }
        // The previous extraction's animated poses, moved into this model
        // space the same way: where the body was then, seen from now.
        for (auto& previous : spring_previous_poses_) {
            mat4 moved;
            glm_mat4_mul(motion, previous.pose, moved);
            glm_mat4_copy(moved, previous.pose);
        }
        for (auto& center : spring_centers_) {
            if (center.valid) {
                mat4 moved;
                glm_mat4_mul(motion, center.pose, moved);
                glm_mat4_copy(moved, center.pose);
            }
        }
        for (auto& ends : spring_collider_ends_) {
            if (ends.valid) {
                const auto next_head = TransformPoint(motion, Add(ends.head, ends.head_step));
                const auto next_tail = TransformPoint(motion, Add(ends.tail, ends.tail_step));
                ends.head = TransformPoint(motion, ends.head);
                ends.tail = TransformPoint(motion, ends.tail);
                ends.head_step = Sub(next_head, ends.head);
                ends.tail_step = Sub(next_tail, ends.tail);
            }
        }
        mat3 turn;
        for (int column = 0; column < 3; ++column) {
            for (int row = 0; row < 3; ++row) {
                turn[column][row] = motion[column][row];
            }
        }
        velocity_estimate = Rotate(turn, velocity_estimate);
        velocity_change = Rotate(turn, velocity_change);
        island_velocity_change = Rotate(turn, island_velocity_change);
        const auto turned_estimate = velocity_estimate;
        if (dt > 0.0f) {
            // The motion's translation is how far world-fixed points moved in
            // model space: the body's own displacement, negated.
            const auto seconds = springs.body_velocity_seconds > 0.0f
                                     ? springs.body_velocity_seconds
                                     : kBodyVelocitySeconds;
            const auto weight = std::min(dt / seconds, 1.0f);
            for (int axis = 0; axis < 3; ++axis) {
                velocity_estimate[axis] +=
                    (motion[3][axis] / dt - velocity_estimate[axis]) * weight;
            }
        }
        velocity_change =
            Add(velocity_change, Sub(velocity_estimate, turned_estimate));
        island_velocity_change =
            Add(island_velocity_change, Sub(velocity_estimate, turned_estimate));
    }
    if (!IsFinite(velocity_estimate) || !IsFinite(velocity_change) ||
        !IsFinite(island_velocity_change)) {
        velocity_estimate = {};
        velocity_change = {};
        island_velocity_change = {};
    }
    // World-fixed points drift this far per step; drag acts on velocity
    // relative to that drift, except for the air drag share.
    const auto carry =
        Scale(velocity_estimate, step_seconds * (1.0f - kAirDrag));
    // The share of the body's velocity change a joint carries reaches its
    // tail in the next fixed step (the change is in world-fixed points'
    // velocity: the body's, negated).
    Vec3 step_change{};

    // Joint gravity directions are authored with world down at -Y; turn them
    // with the host's current down.
    const Vec3 rest_down{0.0f, -1.0f, 0.0f};
    const auto down = Normalize(
        frame.gravity[0] == 0.0f && frame.gravity[1] == 0.0f &&
                frame.gravity[2] == 0.0f
            ? rest_down
            : Vec3{frame.gravity[0], frame.gravity[1], frame.gravity[2]},
        rest_down);
    mat3 gravity_rotation;
    RotationBetween(rest_down, IsFinite(down) ? down : rest_down,
                    gravity_rotation);
    // Magica Cloth 2 teams: how upright the model stands against the host's
    // down (TeamManager gravityDot: 1 upright, 0 upside down); their gravity
    // falls off while upright, their angle restoration while upside down.
    const auto gravity_dot = std::clamp(
        Dot(rest_down, IsFinite(down) ? down : rest_down) * 0.5f + 0.5f, 0.0f, 1.0f);
    // The environment. Floor (PhysicsFrame::floor): a one-way plane against
    // the host's down at a rider's seat or the ground under the feet, lowered
    // to the lowest point of the body proxy's axes (the ankles of legs that
    // hang below a seat: a mount, a chair; a body with its feet on a boat's
    // floor leaves it at the seat), so it holds up only what hangs below the
    // body. A joint (island particle) whose head hangs above it keeps its tail
    // above it as a plane collider would, by its hit radius up to
    // kFloorClearance. Blocks (PhysicsFrame::boxes): a tail goes out of one
    // through the nearest face whose outside its head is on, its hit radius up
    // to kFloorClearance beyond it (BoxPushOut).
    const auto up = Scale(IsFinite(down) ? down : rest_down, -1.0f);
    auto floor_height = frame.floor_height;
    if (frame.floor) {
        for (const auto& capsule : springs.body) {
            if (bone_visited_[capsule.bone] != 0) {
                const auto& pose = bone_poses_[capsule.bone].pose;
                floor_height = std::min({floor_height, Dot(TransformPoint(pose, capsule.head), up),
                                         Dot(TransformPoint(pose, capsule.tail), up)});
            }
        }
    }
    const bool floor_on = frame.floor && std::isfinite(floor_height);
    const auto floor_point = Scale(up, floor_height);
    const auto floored = [&](const Vec3& head) {
        return floor_on && Dot(head, up) > floor_height - kFloorHeadSlack;
    };
    const EnvironmentBlocks blocks(frame);

    struct Animated {
        Vec3 head;
        Vec3 direction;
        float length;
    };
    // The joint's head and bone direction in the current poses, which hold
    // the rotations of the joints before it.
    const auto animate = [&](const auto& joint, Animated& out) {
        const auto& pose = bone_poses_[joint.bone].pose;
        const auto& pivot = bones[joint.bone].pivot;
        out.head = TransformPoint(pose, {pivot[0] * kModelUnit,
                                         pivot[1] * kModelUnit,
                                         pivot[2] * kModelUnit});
        const auto offset = Sub(TransformPoint(pose, joint.tail), out.head);
        out.length = Length(offset);
        if (!(out.length > kEpsilon) || !IsFinite(out.head)) {
            return false;
        }
        out.direction = Scale(offset, 1.0f / out.length);
        return true;
    };
    // Rotates the joint's subtree about its head so the bone points at target.
    const auto aim = [&](const auto& joint, const Animated& animated,
                         const Vec3& target) {
        mat3 rotation;
        RotationBetween(
            animated.direction,
            Normalize(Sub(target, animated.head), animated.direction),
            rotation);
        // delta = translate(head) * rotation * translate(-head)
        mat4 delta = GLM_MAT4_IDENTITY_INIT;
        for (int column = 0; column < 3; ++column) {
            for (int row = 0; row < 3; ++row) {
                delta[column][row] = rotation[column][row];
            }
        }
        const auto moved_head = Rotate(rotation, animated.head);
        delta[3][0] = animated.head[0] - moved_head[0];
        delta[3][1] = animated.head[1] - moved_head[1];
        delta[3][2] = animated.head[2] - moved_head[2];
        for (auto bone = joint.bone; bone < bones[joint.bone].subtree_end;
             ++bone) {
            if (bone_visited_[bone] == 0) {
                continue;
            }
            auto& target_pose = bone_poses_[bone];
            mat4 posed;
            glm_mat4_mul(delta, target_pose.pose, posed);
            glm_mat4_copy(posed, target_pose.pose);
            mat3 normal;
            glm_mat3_mul(rotation, target_pose.normal, normal);
            glm_mat3_copy(normal, target_pose.normal);
        }
    };
    // Prepares the joint for this pass; false skips it.
    const auto begin = [&](size_t index, Animated& animated) {
        const auto& joint = joints[index];
        auto& tail = spring_tails_[index];
        if (bone_visited_[joint.bone] == 0 || !animate(joint, animated)) {
            tail.live = false;
            return false;
        }
        if (!tail.live) {
            tail.current = tail.previous =
                Add(animated.head, Scale(animated.direction, animated.length));
            tail.stepped = tail.stepped_before = tail.current;
            tail.live = true;
        }
        return true;
    };
    // A collider's ends now: as the previous fixed step left them for
    // colliders on simulated bones, else carried by their bone's pose.
    const bool animated_colliders = (SpringFixes() & kFixAnimatedColliders) != 0;
    const auto collider_ends = [&](size_t index, Vec3& head, Vec3& tail) {
        const auto& ends = spring_collider_ends_[index];
        if (ends.moving && ends.valid && !animated_colliders) {
            head = ends.head;
            tail = ends.tail;
            return;
        }
        // kFixAnimatedColliders: a collider on a simulated bone where the
        // animation puts it.
        const auto& collider = colliders[index];
        const auto& pose = (animated_colliders && ends.moving ? spring_animated_poses_
                                                              : bone_poses_)[collider.bone]
                               .pose;
        head = TransformPoint(pose, collider.head);
        tail = TransformPoint(pose, collider.tail);
    };
    // The limit space as the bone's current pose turns it, and how far the
    // limit lets go (seated, SeatShare).
    struct LimitFrame {
        bool limited = false;
        Vec3 x{1.0f, 0.0f, 0.0f};
        Vec3 y{0.0f, 1.0f, 0.0f};
        Vec3 z{0.0f, 0.0f, 1.0f};
        float seat = 0.0f;
    };
    const auto limit_frame = [&](const bake::SpringJoint& joint,
                                 const Animated& animated) {
        LimitFrame frame;
        frame.limited = joint.limit != bake::SpringLimit::kNone;
        if (frame.limited) {
            mat3 basis;
            glm_mat4_pick3(bone_poses_[joint.bone].pose, basis);
            frame.y = Normalize(
                Rotate(basis, QuatRotate(joint.limit_rotation, frame.y)),
                animated.direction);
            frame.z = Normalize(
                Cross(Rotate(basis, QuatRotate(joint.limit_rotation, frame.x)),
                      frame.y),
                frame.z);
            frame.x = Cross(frame.y, frame.z);
        }
        return frame;
    };
    // How seated a default-form joint is against the colliders of its chain
    // that reach into its swing (SeatShare): its swing limit lets go by that
    // much.
    const auto limit_seat = [&](const bake::SpringJoint& joint, const Animated& animated) {
        const auto& joint_pose = spring_animated_poses_[joint.bone].pose;
        const auto subtree_end = bones[joint.bone].subtree_end;
        auto seat = 0.0f;
        for (auto ref = springs.chain_offsets[joint.chain];
             ref < springs.chain_offsets[joint.chain + 1] && seat < 1.0f; ++ref) {
            const auto collider_index = springs.chain_colliders[ref];
            const auto& collider = colliders[collider_index];
            if (collider.type != bake::SpringColliderType::kOutside ||
                bone_visited_[collider.bone] == 0 ||
                (collider.bone >= joint.bone && collider.bone < subtree_end)) {
                continue;
            }
            Vec3 axis_head;
            Vec3 axis_tail;
            collider_ends(collider_index, axis_head, axis_tail);
            if (Length(Sub(animated.head, ClosestOnSegment(animated.head, axis_head, axis_tail))) <
                collider.radius + joint.hit_radius + animated.length) {
                seat = std::max(seat, SeatShare(joint_pose,
                                                spring_animated_poses_[collider.bone].pose));
            }
        }
        return seat;
    };
    // Back at the bone's length about its head, inside its limit (all the
    // way out of it seated).
    const auto constrain = [&](const bake::SpringJoint& joint,
                               const Animated& animated,
                               const LimitFrame& frame, const Vec3& point) {
        const auto from = clock.Switch(limits_part);
        auto direction =
            Normalize(Sub(point, animated.head), animated.direction);
        if (frame.limited && frame.seat < 1.0f) {
            const auto local = LimitDirection(
                joint.limit, joint.limit_angle, joint.limit_yaw,
                {Dot(direction, frame.x), Dot(direction, frame.y),
                 Dot(direction, frame.z)});
            const auto limited = Add(Add(Scale(frame.x, local[0]),
                                         Scale(frame.y, local[1])),
                                     Scale(frame.z, local[2]));
            direction = frame.seat > 0.0f
                            ? Normalize(Lerp(limited, direction, frame.seat), limited)
                            : limited;
        }
        const auto result = Add(animated.head, Scale(direction, animated.length));
        clock.Switch(from);
        return result;
    };
    // The tail's next position from inertia, stiffness and gravity, at the
    // bone's length.
    const auto predict = [&](size_t index, const Animated& animated,
                             const LimitFrame& frame) {
        const auto& joint = joints[index];
        const auto& tail = spring_tails_[index];
        const auto keep =
            std::pow(1.0f - joint.drag, step_seconds * kDragReferenceHz);
        const auto gravity = Rotate(gravity_rotation, joint.gravity_dir);
        // Velocity relative to the moving body decays; the body's share is
        // carried along undamped. A chain in its center's space has no body
        // drift to discount: the center carries its tails.
        const auto centered = spring_centers_[joint.chain].active;
        const auto drift =
            centered ? Vec3{}
            : joint.air_drag > 0.0f
                ? Scale(velocity_estimate,
                        step_seconds * (1.0f - joint.air_drag))
                : carry;
        auto moved = Sub(tail.current, tail.previous);
        if (joint.body_carry > 0.0f && !centered) {
            moved = Sub(moved, Scale(step_change,
                                     joint.body_carry * step_seconds));
        }
        const auto velocity = Sub(Scale(Add(moved, drift), keep), drift);
        return constrain(
            joint, animated, frame,
            Add(Add(tail.current, velocity),
                Add(Scale(animated.direction,
                          joint.stiffness * step_seconds),
                    Scale(gravity, joint.gravity_power * step_seconds))));
    };
    // The directions colliders pushed a tail along in a step, and the latest
    // collider that did (contact statistics).
    struct Contact {
        Vec3 normal{};
        bool touched = false;
        Vec3 surface_motion{};
        unsigned moving_contacts = 0;
        uint32_t collider = SpringStats::kNone;
    };
    // Keeps next and the bone to it out of the chain's colliders and the
    // joint's backstop, on the side the animated tail is (on its own side
    // against a seated collider, SeatShare; on the side the tail was on at
    // the step's start for a joint the head carries, kFixKeepSide), and next
    // above the seated floor, in up to kCollisionPasses passes, each ending
    // back at the bone's length.
    const bool keep_sides = !plan.keep_side.empty() && (SpringFixes() & kFixKeepSide) != 0;
    const auto collide = [&](size_t index, const Animated& animated,
                             const LimitFrame& frame, Vec3& next,
                             Contact& contact) {
        const auto& joint = joints[index];
        const auto first = springs.chain_offsets[joint.chain];
        const auto last = springs.chain_offsets[joint.chain + 1];
        const auto subtree_end = bones[joint.bone].subtree_end;
        const auto animated_tail =
            Add(animated.head, Scale(animated.direction, animated.length));
        // The tail whose side of a capsule a push goes out on.
        const auto side_tail =
            keep_sides && plan.keep_side[index] != 0 ? spring_tails_[index].current : animated_tail;
        const auto& joint_pose = spring_animated_poses_[joint.bone].pose;
        const bool on_floor = floored(animated.head);
        // A push moved the tail along normal; limited joints go back into
        // their range right away.
        const auto pushed_along = [&](const Vec3& normal, uint32_t collider) {
            contact.normal = Add(contact.normal, normal);
            contact.touched = true;
            contact.collider = collider;
            if (frame.limited) {
                next = constrain(joint, animated, frame, next);
            }
        };
        const auto moved_with_capsule = [&](size_t collider_index, float fraction) {
            const auto& ends = spring_collider_ends_[collider_index];
            if (ends.moving && ends.valid) {
                contact.surface_motion = Add(contact.surface_motion,
                                             Lerp(ends.head_step, ends.tail_step, fraction));
                ++contact.moving_contacts;
            }
        };
        for (int pass = 0; pass < kCollisionPasses; ++pass) {
            bool pushed = false;
            for (auto ref = first; ref < last; ++ref) {
                const auto collider_index = springs.chain_colliders[ref];
                const auto& collider = colliders[collider_index];
                // Colliders this joint's own swing carries turn with it.
                if (bone_visited_[collider.bone] == 0 ||
                    (collider.bone >= joint.bone && collider.bone < subtree_end)) {
                    continue;
                }
                Vec3 axis_head;
                Vec3 axis_tail;
                collider_ends(collider_index, axis_head, axis_tail);
                // The standing side's share of reach (SeatedOwnSide), once a
                // push asks for it.
                auto own_side = -1.0f;
                const auto seated_own_side = [&] {
                    if (own_side < 0.0f) {
                        own_side = SeatedOwnSide(
                            INFINITY,
                            SeatShare(joint_pose, spring_animated_poses_[collider.bone].pose));
                    }
                    return own_side;
                };
                if (collider.type == bake::SpringColliderType::kPlane) {
                    const auto normal =
                        Normalize(Sub(axis_tail, axis_head), animated.direction);
                    const auto depth =
                        joint.hit_radius - Dot(Sub(next, axis_head), normal);
                    if (depth > 0.0f) {
                        next = Add(next, Scale(normal, depth));
                        pushed = true;
                        pushed_along(normal, collider_index);
                    }
                    continue;
                }
                if (collider.type == bake::SpringColliderType::kInside) {
                    const auto closest =
                        ClosestOnSegment(next, axis_head, axis_tail);
                    const auto offset = Sub(next, closest);
                    const auto room =
                        std::max(collider.radius - joint.hit_radius, 0.0f);
                    if (Length(offset) > room) {
                        const auto outward = Normalize(offset, animated.direction);
                        next = Add(closest, Scale(outward, room));
                        pushed = true;
                        pushed_along(Scale(outward, -1.0f), collider_index);
                    }
                    continue;
                }
                auto reach = collider.radius + joint.hit_radius;
                if (!plan.chain_extra.empty()) {
                    reach += plan.chain_extra[plan.chain_extra_first[index] + (ref - first)];
                }
                // Neither the tail nor the bone can touch a capsule whose
                // bounding sphere is out of reach of the bone's.
                if (Length(Sub(Scale(Add(axis_head, axis_tail), 0.5f),
                               Scale(Add(animated.head, next), 0.5f))) >
                    0.5f * (Length(Sub(axis_tail, axis_head)) +
                            Length(Sub(next, animated.head))) +
                        reach) {
                    continue;
                }
                const auto closest = ClosestOnSegment(next, axis_head, axis_tail);
                const auto offset = Sub(next, closest);
                if (Length(offset) < reach) {
                    const auto normal =
                        IslandPushOut(offset,
                                      Sub(side_tail, ClosestOnSegment(side_tail, axis_head, axis_tail)),
                                      animated.direction, reach, seated_own_side())
                            .normal;
                    next = Add(closest, Scale(normal, reach));
                    pushed = true;
                    pushed_along(normal, collider_index);
                    const auto axis = Sub(axis_tail, axis_head);
                    const auto axis_squared = Dot(axis, axis);
                    const auto fraction = axis_squared > 0.0f
                        ? std::clamp(Dot(Sub(closest, axis_head), axis) / axis_squared, 0.0f, 1.0f)
                        : 0.0f;
                    moved_with_capsule(collider_index, fraction);
                }
                // The bone between head and tail. Turning about the head can
                // only clear it when the head itself is outside.
                if (Length(Sub(animated.head,
                               ClosestOnSegment(animated.head, axis_head,
                                                axis_tail))) < reach) {
                    continue;
                }
                const auto bone = ClosestBetweenSegments(animated.head, next,
                                                         axis_head, axis_tail);
                if (bone.p <= kMinBoneContactShare || bone.p >= 1.0f) {
                    continue;
                }
                const auto on_axis = Lerp(axis_head, axis_tail, bone.q);
                const auto bone_offset =
                    Sub(Lerp(animated.head, next, bone.p), on_axis);
                if (Length(bone_offset) >= reach) {
                    continue;
                }
                const auto rest = ClosestBetweenSegments(
                    animated.head, side_tail, axis_head, axis_tail);
                const auto normal =
                    IslandPushOut(bone_offset,
                                  Sub(Lerp(animated.head, side_tail, rest.p),
                                      Lerp(axis_head, axis_tail, rest.q)),
                                  animated.direction, reach, seated_own_side())
                        .normal;
                // Turn the bone about its head through the contact point
                // moved out to the surface.
                const auto cleared = Add(on_axis, Scale(normal, reach));
                next = Add(animated.head,
                           Scale(Normalize(Sub(cleared, animated.head),
                                           animated.direction),
                                 Length(Sub(next, animated.head))));
                pushed = true;
                pushed_along(normal, collider_index);
                moved_with_capsule(collider_index, bone.q);
            }
            // Backstop: no closer to the body capsule's axis than the
            // animated tail less the allowance, pushed out on the animated
            // side; seated (SeatShare) no closer than the capsule's surface,
            // pushed out on the tail's own side. A capsule this joint's own
            // swing carries is skipped.
            if (joint.backstop != 0) {
                const auto& capsule = springs.body[joint.backstop - 1];
                if (bone_visited_[capsule.bone] != 0 &&
                    !(capsule.bone >= joint.bone && capsule.bone < subtree_end)) {
                    const auto& pose = bone_poses_[capsule.bone].pose;
                    const auto axis_head = TransformPoint(pose, capsule.head);
                    const auto axis_tail = TransformPoint(pose, capsule.tail);
                    const auto animated_offset = Sub(
                        animated_tail,
                        ClosestOnSegment(animated_tail, axis_head, axis_tail));
                    auto minimum =
                        Length(animated_offset) - joint.backstop_allowance;
                    const auto closest =
                        ClosestOnSegment(next, axis_head, axis_tail);
                    const auto offset = Sub(next, closest);
                    if (minimum > 0.0f && Length(offset) < minimum) {
                        const auto seat =
                            SeatShare(joint_pose, spring_animated_poses_[capsule.bone].pose);
                        const auto surface =
                            capsule.radius + (capsule.tail_radius - capsule.radius) *
                                                 ShareOnSegment(next, axis_head, axis_tail) +
                            joint.hit_radius;
                        if (seat > 0.0f) {
                            minimum += (std::min(minimum, surface) - minimum) * seat;
                        }
                        if (Length(offset) < minimum) {
                            const auto normal =
                                IslandPushOut(offset,
                                              Sub(side_tail, ClosestOnSegment(side_tail, axis_head,
                                                                              axis_tail)),
                                              animated.direction, surface, SeatedOwnSide(INFINITY, seat))
                                    .normal;
                            next = Add(closest, Scale(normal, minimum));
                            pushed = true;
                            pushed_along(normal, SpringStats::kBackstop | (joint.backstop - 1));
                        }
                    }
                }
            }
            // The floor: back above it along up, as a plane collider; the
            // blocks: out through a face the head is outside of.
            const auto clearance = std::min(joint.hit_radius, kFloorClearance);
            if (on_floor) {
                const auto depth = floor_height + clearance - Dot(next, up);
                if (depth > 0.0f) {
                    next = Add(next, Scale(up, depth));
                    pushed = true;
                    pushed_along(up, SpringStats::kFloor);
                }
            }
            for (uint32_t block = 0; block < blocks.count; ++block) {
                Vec3 normal{};
                float depth = 0.0f;
                if (blocks.Near(block, next) &&
                    BoxPushOut(blocks, block, animated.head, spring_tails_[index].current, next, clearance, normal,
                               depth)) {
                    next = Add(next, Scale(normal, depth));
                    pushed = true;
                    pushed_along(normal, SpringStats::kBox | block);
                }
            }
            next = constrain(joint, animated, frame, next);
            if (!pushed) {
                break;
            }
        }
    };
    // Makes next the tail. After a contact the next step's velocity (next -
    // previous) keeps only the slide along the surface, slowed by friction.
    const auto commit = [&](size_t index, const Animated& animated, const Vec3& next,
                            const Vec3& predicted_step, const Contact& contact) {
        auto& tail = spring_tails_[index];
        if (stats != nullptr) {
            RecordSpringStep(*stats, index, contact.touched,
                             Normalize(contact.normal, animated.direction),
                             contact.collider,
                             Length(Sub(next, Add(tail.current, predicted_step))),
                             Length(Sub(next, tail.current)) / step_seconds);
        }
        auto previous = tail.current;
        if (contact.touched) {
            const auto normal = Normalize(contact.normal, animated.direction);
            auto slide = Sub(next, tail.current);
            if (contact.moving_contacts != 0) {
                const auto surface = Scale(contact.surface_motion, 1.0f / contact.moving_contacts);
                // Keep positional push-out out of next step's velocity. Follow a
                // moving contact along its normal, but never pull a tail along a
                // surface that is receding. Limit inheritance from fast snaps.
                slide = MovingContactStep(predicted_step, surface, normal, step_seconds);
            } else {
                slide = Scale(Sub(slide, Scale(normal, Dot(slide, normal))), 1.0f - kContactFriction);
            }
            previous = Sub(next, slide);
        }
        tail.previous = previous;
        tail.current = next;
        return IsFinite(tail.current) && IsFinite(tail.previous);
    };
    const auto integrate = [&](size_t index, const Animated& animated) {
        auto frame = limit_frame(joints[index], animated);
        if (frame.limited) {
            frame.seat = limit_seat(joints[index], animated);
        }
        clock.Switch(SpringProfile::kIntegrate);
        auto next = predict(index, animated, frame);
        const auto predicted_step = Sub(next, spring_tails_[index].current);
        Contact contact;
        clock.Switch(SpringProfile::kCollide);
        collide(index, animated, frame, next, contact);
        clock.Switch(SpringProfile::kWriteBack);
        return commit(index, animated, next, predicted_step, contact);
    };
    // Leg sync: the animated tail moves out by sync_share of how far the
    // sync capsule's bone would carry the rest tail beyond it, away from the
    // capsule's axis. Only the direction changes; the bone keeps its length.
    const auto sync = [&](const bake::SpringJoint& joint, Animated& animated) {
        if (joint.sync == 0) {
            return;
        }
        const auto& capsule = springs.body[joint.sync - 1];
        if (bone_visited_[capsule.bone] == 0) {
            return;
        }
        const auto& pose = bone_poses_[capsule.bone].pose;
        const auto carried = TransformPoint(pose, joint.tail);
        const auto outward = Normalize(
            Sub(carried,
                ClosestOnSegment(carried, TransformPoint(pose, capsule.head),
                                 TransformPoint(pose, capsule.tail))),
            Vec3{});
        const auto animated_tail =
            Add(animated.head, Scale(animated.direction, animated.length));
        const auto beyond = Dot(Sub(carried, animated_tail), outward);
        if (!(beyond > 0.0f)) {
            return;
        }
        animated.direction = Normalize(
            Sub(Add(animated_tail, Scale(outward, beyond * joint.sync_share)),
                animated.head),
            animated.direction);
    };

    spring_accumulator_ += dt;
    auto steps = static_cast<int>(spring_accumulator_ / step_seconds);
    spring_accumulator_ =
        std::max(spring_accumulator_ - steps * step_seconds, 0.0f);
    if (frozen) {
        // Every chain held: nothing integrates, and what the steps carry from
        // one to the next starts over when they go on, as after a reset but
        // for the tails: the island's own particles (team pivots) from the
        // animated pose, its colliders' and the moving colliders' sweeps and
        // the chain centers from where they then are, and no body velocity
        // change (the held tails rode with the body). Kept, the sweeps from
        // where the colliders were when a walking hold began threw Feys's
        // decorations 0.4 m on the first step.
        steps = 0;
        spring_accumulator_ = 0.0f;
        for (auto& flag : spring_island_.flags) {
            flag &= ~kLive;
        }
        std::ranges::fill(spring_island_.ends_seen, uint8_t{0});
        for (auto& center : spring_centers_) {
            center.valid = false;
        }
        for (auto& ends : spring_collider_ends_) {
            ends.valid = false;
        }
        velocity_change = {};
        island_velocity_change = {};
    }
    // Every fixed step sees the animated poses the share of the way from the
    // previous extraction to this one at which it falls. Posing all of them
    // at this extraction's poses would move the colliders, the joints'
    // pivots and the body's travel by a whole frame at once: at low frame
    // rates a raised knee then lands beyond a skirt's tails and pushes them
    // out on the far side, and the travel throws every tail back by the
    // frame's distance before the bone length is restored.
    // The head look's turn back is part of the animated pose the steps read.
    CompensateLook(plan);
    spring_animated_poses_.assign(bone_poses_.begin(), bone_poses_.end());
    // Spring LOD: the joint's chain holds (SetSpringModes, whole pieces), or
    // the springs are off.
    const auto held = [&](size_t index) {
        const auto chain = joints[index].chain;
        return spring_off_ || (chain < spring_chain_held_.size() && spring_chain_held_[chain] != 0);
    };
    // Linked chains step level by level (see the top of the file). False
    // when a tail is no longer finite.
    const auto step_linked = [&]() {
        auto& states = spring_link_states_;
        // Pulls a link's tails back to rest * (1 + link_stretch) or pushes
        // them apart to rest * (1 - link_compression); a tail in contact
        // takes kLinkContactWeight of a free one's share.
        const auto limit = [&](const bake::SpringLink& link) {
            auto& a = states[link.a];
            auto& b = states[link.b];
            if (!a.live || !b.live) {
                return;
            }
            const auto delta = Sub(b.next, a.next);
            const auto length = Length(delta);
            const auto longest = link.rest * (1.0f + springs.link_stretch);
            const auto shortest = link.rest * (1.0f - springs.link_compression);
            float target;
            if (length > longest) {
                target = longest;
            } else if (length < shortest && length > kEpsilon) {
                target = shortest;
            } else {
                return;
            }
            const auto weight_a = a.contact ? kLinkContactWeight : 1.0f;
            const auto weight_b = b.contact ? kLinkContactWeight : 1.0f;
            const auto correction = Scale(
                delta, (length - target) / (length * (weight_a + weight_b)));
            a.next = Add(a.next, Scale(correction, weight_a));
            b.next = Sub(b.next, Scale(correction, weight_b));
            a.moved = true;
            b.moved = true;
        };
        // Keeps link_points points evenly along a link out of both chains'
        // outside colliders (with the hit radius blended along the link) but
        // for the link's allowance (their rest depth): the ends move by their
        // lever shares so the point lands there, on the side the animated
        // link is.
        const auto keep_out = [&](const bake::SpringLink& link) {
            auto& a = states[link.a];
            auto& b = states[link.b];
            if (!a.live || !b.live) {
                return;
            }
            const auto& joint_a = joints[link.a];
            const auto& joint_b = joints[link.b];
            const auto animated_a = Add(a.head, Scale(a.direction, a.length));
            const auto animated_b = Add(b.head, Scale(b.direction, b.length));
            const auto carried = [&](uint32_t bone) {
                return (bone >= joint_a.bone &&
                        bone < bones[joint_a.bone].subtree_end) ||
                       (bone >= joint_b.bone &&
                        bone < bones[joint_b.bone].subtree_end);
            };
            const auto a_first =
                springs.chain_colliders.begin() +
                springs.chain_offsets[joint_a.chain];
            const auto a_last = springs.chain_colliders.begin() +
                                springs.chain_offsets[joint_a.chain + 1];
            for (int side = 0; side < 2; ++side) {
                const auto chain = side == 0 ? joint_a.chain : joint_b.chain;
                if (side == 1 && chain == joint_a.chain) {
                    break;
                }
                for (auto ref = springs.chain_offsets[chain];
                     ref < springs.chain_offsets[chain + 1]; ++ref) {
                    const auto collider_index = springs.chain_colliders[ref];
                    if (side == 1 &&
                        std::find(a_first, a_last, collider_index) != a_last) {
                        continue;  // tested with a's chain
                    }
                    const auto& collider = colliders[collider_index];
                    if (collider.type != bake::SpringColliderType::kOutside ||
                        bone_visited_[collider.bone] == 0 ||
                        carried(collider.bone)) {
                        continue;
                    }
                    Vec3 axis_head;
                    Vec3 axis_tail;
                    collider_ends(collider_index, axis_head, axis_tail);
                    for (uint32_t point = 1; point <= springs.link_points;
                         ++point) {
                        const auto t = static_cast<float>(point) /
                                       static_cast<float>(springs.link_points + 1);
                        const auto on_link = Lerp(a.next, b.next, t);
                        const auto offset = Sub(
                            on_link,
                            ClosestOnSegment(on_link, axis_head, axis_tail));
                        const auto reach =
                            collider.radius + joint_a.hit_radius +
                            (joint_b.hit_radius - joint_a.hit_radius) * t -
                            link.allowance;
                        const auto distance = Length(offset);
                        if (distance >= reach) {
                            continue;
                        }
                        const auto animated_point = Lerp(animated_a, animated_b, t);
                        const auto normal = PushNormal(
                            offset,
                            Sub(animated_point,
                                ClosestOnSegment(animated_point, axis_head,
                                                 axis_tail)),
                            a.direction);
                        const auto move = (reach - distance) /
                                          ((1.0f - t) * (1.0f - t) + t * t);
                        a.next = Add(a.next, Scale(normal, move * (1.0f - t)));
                        b.next = Add(b.next, Scale(normal, move * t));
                        a.contact_normal = Add(a.contact_normal, normal);
                        b.contact_normal = Add(b.contact_normal, normal);
                        a.contact = true;
                        b.contact = true;
                        a.moved = true;
                        b.moved = true;
                    }
                }
            }
        };
        for (size_t level = 0; level + 1 < plan.link_level_offsets.size();
             ++level) {
            const auto first_joint = plan.link_level_offsets[level];
            const auto last_joint = plan.link_level_offsets[level + 1];
            for (auto k = first_joint; k < last_joint; ++k) {
                const auto index = plan.link_order[k];
                auto& state = states[index];
                state.live = false;
                state.moved = false;
                if (spring_tails_[index].holding && held(index)) {
                    continue;  // HOLD: placed once per extraction, below
                }
                clock.Switch(SpringProfile::kAnimate);
                Animated animated;
                if (!begin(index, animated)) {
                    continue;
                }
                state.posed = animated.direction;
                sync(joints[index], animated);
                auto frame = limit_frame(joints[index], animated);
                if (frame.limited) {
                    frame.seat = limit_seat(joints[index], animated);
                }
                clock.Switch(SpringProfile::kIntegrate);
                auto next = predict(index, animated, frame);
                state.predicted_step = Sub(next, spring_tails_[index].current);
                Contact contact;
                clock.Switch(SpringProfile::kCollide);
                collide(index, animated, frame, next, contact);
                state.head = animated.head;
                state.direction = animated.direction;
                state.length = animated.length;
                state.limited = frame.limited;
                state.limit_x = frame.x;
                state.limit_y = frame.y;
                state.limit_z = frame.z;
                state.seat = frame.seat;
                state.next = next;
                state.contact_normal = contact.normal;
                state.contact_motion = contact.surface_motion;
                state.moving_contacts = contact.moving_contacts;
                state.contact = contact.touched;
                state.live = true;
            }
            clock.Switch(SpringProfile::kLinks);
            const auto first_link = plan.link_link_offsets[level];
            const auto last_link = plan.link_link_offsets[level + 1];
            // Moved tails back at their bone lengths (and in their limits);
            // with collide also out of their colliders again.
            const auto settle = [&](bool with_collision) {
                for (auto k = first_joint; k < last_joint; ++k) {
                    const auto index = plan.link_order[k];
                    auto& state = states[index];
                    if (!state.live || !state.moved) {
                        continue;
                    }
                    const Animated animated{state.head, state.direction,
                                            state.length};
                    const LimitFrame frame{state.limited, state.limit_x,
                                           state.limit_y, state.limit_z, state.seat};
                    state.next =
                        constrain(joints[index], animated, frame, state.next);
                    if (with_collision) {
                        Contact contact{state.contact_normal, state.contact,
                                        state.contact_motion, state.moving_contacts};
                        clock.Switch(SpringProfile::kCollide);
                        collide(index, animated, frame, state.next, contact);
                        clock.Switch(SpringProfile::kLinks);
                        state.contact_normal = contact.normal;
                        state.contact_motion = contact.surface_motion;
                        state.moving_contacts = contact.moving_contacts;
                        state.contact = contact.touched;
                    }
                    state.moved = false;
                }
            };
            for (int iteration = 0; iteration < kLinkIterations; ++iteration) {
                for (auto k = first_link; k < last_link; ++k) {
                    limit(springs.links[plan.link_links[k]]);
                }
                if (springs.link_points != 0) {
                    for (auto k = first_link; k < last_link; ++k) {
                        keep_out(springs.links[plan.link_links[k]]);
                    }
                }
            }
            settle(true);
            for (int pass = 0; pass < kLinkFinalPasses; ++pass) {
                for (auto k = first_link; k < last_link; ++k) {
                    limit(springs.links[plan.link_links[k]]);
                }
                settle(false);
            }
            clock.Switch(SpringProfile::kWriteBack);
            for (auto k = first_joint; k < last_joint; ++k) {
                const auto index = plan.link_order[k];
                const auto& state = states[index];
                if (!state.live) {
                    continue;
                }
                const Animated animated{state.head, state.direction,
                                        state.length};
                if (!commit(index, animated, state.next, state.predicted_step,
                            Contact{state.contact_normal, state.contact,
                                    state.contact_motion, state.moving_contacts})) {
                    return false;
                }
                aim(joints[index], Animated{state.head, state.posed, state.length},
                    spring_tails_[index].current);
            }
        }
        return true;
    };
    // A tail is no longer finite: restart from the animated pose next step.
    const auto restart = [&]() {
        std::copy(spring_animated_poses_.begin(), spring_animated_poses_.end(),
                  bone_poses_.begin());
        spring_tails_.clear();
        spring_previous_poses_.clear();
    };
    // The cloth island's step of the given length (see the top of the file).
    // False when a tail is no longer finite.
    const auto step_island = [&](float step) {
        constexpr auto kPinned = SpringIslandParticle::kPinned;
        constexpr auto kKeptContacts = SpringIslandParticle::kKeptContacts;
        // Magica Cloth 2 teams step once per (90 Hz) step, as Magica does.
        const int substeps = plan.island_teams ? 1 : kIslandSubsteps;
        const float substep_seconds = step / static_cast<float>(substeps);
        const float substep_squared = substep_seconds * substep_seconds;
        constexpr float band = kIslandContactBand;
        auto& island = spring_island_;
        clock.Switch(SpringProfile::kIslandSetup);
        limits_part = SpringProfile::kIslandLimits;
        const auto& fixed = plan.particles;
        const auto count = island.count;
        const IslandFields f{island.values, island.words, island.flags, island.stride};
        // The velocity a substep keeps after drag, for a new substep length.
        if (island.substep != substep_seconds) {
            for (uint32_t slot = 0; slot < count; ++slot) {
                f.At(kKeep, slot) = std::pow(1.0f - joints[fixed[slot].joint].drag,
                                             substep_seconds * kDragReferenceHz);
            }
            island.substep = substep_seconds;
        }
        // kContactFriction of the slide of cloth over cloth per fixed step;
        // Magica Cloth's friction steps (at its 90 Hz) per substep, and how
        // much of a contact's friction one substep keeps.
        const auto friction =
            1.0f - std::pow(1.0f - kContactFriction, substep_seconds / kFixedStepSeconds);
        const float friction_steps = substep_seconds * kFrictionStepRate;
        const auto friction_kept = std::pow(kFrictionFade, friction_steps);
        // What a lateral link keeps of its error per substep, the share of
        // its excess a front piece's backstop pulls back, and how far a
        // collider or backstop moves a tail across its capsule
        // (kIslandEaseSpeed).
        const auto softness = springs.cloth_softness;
        const auto link_keep =
            1.0f - SubstepShare(kIslandLinkStiffness *
                                    std::pow(kIslandSoftLinkStiffness / kIslandLinkStiffness,
                                             softness),
                                substep_seconds);
        const auto link_cap =
            kIslandLinkStretchCap + (kIslandSoftLinkStretchCap - kIslandLinkStretchCap) * softness;
        const auto front_share = SubstepShare(kFrontBackstopStiffness, substep_seconds);
        // Rings only (SpringPlan::island_rings): open pieces keep the shields.
        const auto rings = plan.island_rings;
        const auto own_side = rings ? kIslandOwnSide : INFINITY;
        const auto eased = kIslandEaseSpeed * substep_seconds;
        const auto ease = rings ? eased : INFINITY;
        const auto drift = Scale(velocity_estimate, 1.0f - kAirDrag);
        // Magica Cloth 2 teams: Magica's angle restoration and limit, and its
        // point contacts.
        const auto fixes = SpringFixes() |
                           (plan.island_teams ? kFixMagicaAngle | kFixMagicaContacts : 0u);
        const auto setup_start = stats != nullptr ? std::chrono::steady_clock::now()
                                                  : std::chrono::steady_clock::time_point{};
        // The time since the previous call into a substep phase (statistics).
        auto phase_start = setup_start;
        const auto phase = [&](size_t index) {
            if (stats == nullptr) {
                return;
            }
            const auto now = std::chrono::steady_clock::now();
            if (index < stats->island_phase_seconds.size()) {
                stats->island_phase_seconds[index] +=
                    std::chrono::duration<double>(now - phase_start).count();
            }
            phase_start = now;
        };
        const mat3 identity = GLM_MAT3_IDENTITY_INIT;
        const auto live = [&](uint32_t slot) { return f.Has(slot, kLive); };
        const auto pinned = [&](uint32_t slot) { return f.Has(slot, kPinnedHead); };
        // The point a particle's bone hangs from, and its inverse mass.
        const auto head_of = [&](uint32_t slot) {
            return pinned(slot) ? Spot{kHead, slot} : Spot{kX, fixed[slot].parent};
        };
        const auto head_mass = [&](uint32_t slot) {
            return pinned(slot) ? 0.0f : f.At(kInverseMass, fixed[slot].parent);
        };
        const auto head_slot = [&](uint32_t slot) {
            return pinned(slot) ? kPinned : fixed[slot].parent;
        };
        const auto mass_of = [&](uint32_t slot) {
            return slot == kPinned ? 0.0f : f.At(kInverseMass, slot);
        };
        const auto velocity_of = [&](uint32_t slot) {
            return slot == kPinned ? Vec3{} : f.Get(kVelocity, slot);
        };
        const auto get = [&](Spot spot) { return f.Get(spot.field, spot.slot); };
        const auto put = [&](Spot spot, const Vec3& value) { f.Set(spot.field, spot.slot, value); };
        // Moves b from a to rest apart, each by its inverse mass (XPBD, one
        // pass: no multiplier carried over).
        const auto pull = [substep_squared](Vec3& a, float a_weight, Vec3& b, float b_weight,
                                            float rest, float compliance) {
            const auto delta = Sub(b, a);
            const auto length = Length(delta);
            const auto weight = a_weight + b_weight + compliance / substep_squared;
            if (!(length > kEpsilon) || !(weight > 0.0f)) {
                return;
            }
            const auto move = Scale(delta, (rest - length) / (weight * length));
            a = Sub(a, Scale(move, a_weight));
            b = Add(b, Scale(move, b_weight));
        };
        // A push (or a held contact) for the contact statistics.
        const auto mark = [&](uint32_t slot, const Vec3& normal, uint32_t collider) {
            if (slot == kPinned) {
                return;
            }
            f.flags[slot] |= kTouched;
            f.Set(kContactNormal, slot, Add(f.Get(kContactNormal, slot), normal));
            f.Word(kContactCollider, slot) = collider;
        };
        // A cloth piece's correction: its share that must not turn into
        // velocity moves the velocity reference along with it.
        const auto carry = [&](uint32_t slot, const Vec3& before, float share) {
            if (fixed[slot].piece) {
                f.Set(kVelocityFrom, slot,
                      Add(f.Get(kVelocityFrom, slot), Scale(Sub(f.Get(kX, slot), before), share)));
            }
        };
        // A front piece's inner backstop (Magica Cloth's MotionConstraint
        // backstop, softened): no farther than the allowance behind the base
        // pose along the outward direction its bone carries, pulled back at
        // most ease a substep.
        const auto hold_front = [&](uint32_t slot) {
            const auto x = f.Get(kX, slot);
            const auto outward = f.Get(kOutward, slot);
            const auto behind = -kFrontBackstopAllowance - Dot(Sub(x, f.Get(kBase, slot)), outward);
            if (behind > 0.0f) {
                f.Set(kX, slot,
                      Add(x, Scale(outward,
                                   std::min(behind * front_share * f.At(kFront, slot), ease))));
                carry(slot, x, kBackstopVelocityShare);
            }
        };
        // A collider's contact with a cloth piece: full friction, its normal
        // summed for the substep, the surface's velocity there.
        const auto rub = [&](uint32_t slot, const Vec3& normal, const Vec3& surface) {
            if (slot == kPinned || !fixed[slot].piece) {
                return;
            }
            f.At(kFriction, slot) = 1.0f;
            f.Set(kFrictionSum, slot, Add(f.Get(kFrictionSum, slot), normal));
            f.Set(kSurfaceVelocity, slot, surface);
        };
        // A collider's surface velocity at a share along its axis, no faster
        // than kMaxContactSurfaceSpeed.
        const auto surface_of = [](const SpringIslandCollider& near, float fraction) {
            if (!near.moving) {
                return Vec3{};
            }
            const auto velocity = Lerp(near.head_velocity, near.tail_velocity, fraction);
            const auto speed = Length(velocity);
            return speed > kMaxContactSurfaceSpeed
                       ? Scale(velocity, kMaxContactSurfaceSpeed / speed)
                       : velocity;
        };
        // A collider pushed the segment (a0, a1) out at share s along normal,
        // or holds it there (resting: within the contact band).
        const auto touch = [&](uint32_t a0, uint32_t a1, float s,
                               const Vec3& normal, const Vec3& surface,
                               uint32_t collider, bool resting) {
            island.contacts.push_back({.a0 = a0,
                                       .a1 = a1,
                                       .b0 = kPinned,
                                       .b1 = kPinned,
                                       .s = s,
                                       .t = 1.0f,
                                       .normal = normal,
                                       .surface = surface,
                                       .pair = false,
                                       .one_sided = false,
                                       .resting = resting});
            island.contact_keys.push_back(a1);
            mark(a1, normal, collider);
            if ((collider & SpringStats::kBackstop) == 0) {
                rub(a1, normal, surface);
                if (s < 1.0f) {
                    rub(a0, normal, surface);
                }
            }
        };
        // Puts the contacts from first on into their one by one order: by
        // key (the particle or candidate that found them), those of one key
        // as they were found.
        const auto reorder = [&](size_t first) {
            auto& order = island.contact_order;
            order.clear();
            for (auto index = first; index < island.contacts.size(); ++index) {
                order.push_back(uint64_t{island.contact_keys[index]} << 32 | index);
            }
            std::sort(order.begin(), order.end());
            island.contact_scratch.assign(
                island.contacts.begin() + static_cast<std::ptrdiff_t>(first), island.contacts.end());
            for (size_t index = 0; index < order.size(); ++index) {
                island.contacts[first + index] =
                    island.contact_scratch[(order[index] & 0xFFFFFFFFu) - first];
            }
        };
        // The tail where the animation would put it as the bones above now
        // turn it: the side contacts push toward, the backstop's measure.
        const auto reference = [&](uint32_t slot) {
            return Add(get(head_of(slot)), Scale(f.Get(kAim, slot), f.At(kLength, slot)));
        };
        // Whether the tail touched a collider (SpringStats code) at the
        // latest step.
        const auto kept = [&](uint32_t slot, uint32_t code) {
            for (uint32_t k = 0; k < kKeptContacts; ++k) {
                if (f.Word(kKept + k, slot) == code) {
                    return true;
                }
            }
            return false;
        };

        // Collider ends once per step; animated frames, forces, the step's
        // start, colliders in reach.
        island.ends.resize(colliders.size());
        for (const auto collider : plan.colliders) {
            Vec3 head;
            Vec3 tail;
            collider_ends(collider, head, tail);
            island.ends[collider] = {head[0], head[1], head[2], tail[0], tail[1], tail[2]};
        }
        island.near.clear();
        bool seated = false;
        island.bounds.resize(count);
        for (auto& bound : island.chain_bounds) {
            bound = {FLT_MAX, FLT_MAX, FLT_MAX, -FLT_MAX, -FLT_MAX, -FLT_MAX};
        }
        // kFixOffsetStrands: how many lateral links end at each particle.
        if ((fixes & kFixOffsetStrands) != 0) {
            std::fill_n(f.words.data() + size_t{kLinkEnds} * island.stride, island.stride, 0u);
            for (const auto& link : plan.links) {
                for (const auto slot : {link.a, link.b, link.c}) {
                    if (slot != kPinned) {
                        ++f.Word(kLinkEnds, slot);
                    }
                }
            }
        }
        for (uint32_t slot = 0; slot < count; ++slot) {
            const auto& particle = fixed[slot];
            const bool was_live = f.Has(slot, kLive);
            f.flags[slot] &= ~kLive;
            const auto index = particle.joint;
            const auto& joint = joints[index];
            auto& tail = spring_tails_[index];
            const bool fresh = !tail.live;
            Animated animated;
            // A pivot particle (kFixPivots): the bone from the pivot of the
            // joint above to this joint's pivot, both as animated.
            const bool pivot = particle.pivot != kPinned;
            Animated above;
            if (!begin(index, animated) || (pivot && !animate(joints[particle.pivot], above))) {
                for (uint32_t k = 0; k < kKeptContacts; ++k) {
                    f.Word(kKept + k, slot) = SpringStats::kNone;
                }
                f.At(kFriction, slot) = 0.0f;
                f.At(kStick, slot) = 0.0f;
                continue;
            }
            if (pivot) {
                const auto offset = Sub(animated.head, above.head);
                animated = {above.head, Normalize(offset, animated.direction), Length(offset)};
            }
            const bool held_tail = tail.holding && held(index);
            const auto parent = particle.parent;
            // kFixOffsetHead: a bone that does not hang from its parent
            // particle's tail (it branches off the side of the bone above)
            // hangs from where that bone carries its head, a pinned head the
            // parent's turn moves every substep (Turn).
            const bool offset_head =
                (fixes & kFixOffsetHead) != 0 && parent != kPinned && live(parent) &&
                ((fixes & kFixOffsetStrands) == 0 || f.Word(kLinkEnds, slot) == 0) &&
                Length(Sub(animated.head, Add(f.Get(kHead, parent), Scale(f.Get(kPosed, parent),
                                                                          f.At(kLength, parent))))) >
                    kOffsetHeadGap;
            const bool pinned_head = parent == kPinned || !live(parent) || offset_head;
            f.Word(kAnchor, slot) = pinned_head ? slot : f.Word(kAnchor, parent);
            if (offset_head) {
                f.Set(kHeadOffset, slot, Sub(animated.head, f.Get(kHead, parent)));
            }
            auto target = animated;
            if (!pivot) {
                sync(joint, target);
            }
            f.Set(kHead, slot, animated.head);
            f.Set(kPosed, slot, animated.direction);
            f.Set(kDirection, slot, target.direction);
            f.At(kLength, slot) = animated.length;
            auto frame = limit_frame(joint, animated);
            frame.limited = frame.limited && !pivot;
            f.Set(kLimitX, slot, frame.x);
            f.Set(kLimitY, slot, frame.y);
            f.Set(kLimitZ, slot, frame.z);
            // A team particle keeps Magica's tether instead (below).
            f.At(kArc, slot) = particle.team != 0 ? INFINITY
                               : (pinned_head ? 0.0f : f.At(kArc, parent)) + animated.length;
            // The stiffness's pull toward the animated direction per second
            // as a compliance: the same restoring acceleration at any angle.
            f.At(kAttract, slot) = joint.stiffness > 0.0f
                                       ? kFixedStepSeconds * animated.length / joint.stiffness
                                       : -1.0f;
            f.At(kBendRest, slot) =
                pinned_head ? 0.0f
                            : Length(Add(Scale(f.Get(kPosed, parent), f.At(kLength, parent)),
                                         Scale(animated.direction, animated.length)));
            // A team's gravity is an acceleration, its falloff (Magica's
            // gravityRatio) taking all but 1 - falloff away while upright.
            const auto gravity =
                particle.team == 0
                    ? Scale(Rotate(gravity_rotation, joint.gravity_dir),
                            joint.gravity_power / kFixedStepSeconds)
                    : Scale(Rotate(gravity_rotation, joint.gravity_dir),
                            joint.gravity_power *
                                (1.0f - springs.teams[particle.team - 1].gravity_falloff *
                                            gravity_dot));
            f.Set(kGravity, slot, gravity);
            const auto centered = spring_centers_[joint.chain].active;
            f.Set(kDrift, slot,
                  centered ? Vec3{}
                  : joint.air_drag > 0.0f ? Scale(velocity_estimate, 1.0f - joint.air_drag)
                                          : drift);
            // A team particle weighs as Magica's distance constraint has it
            // (MathUtility.CalcInverseMass: friction and depth).
            f.At(kInverseMass, slot) =
                held_tail ? 0.0f
                : particle.team != 0 ? MagicaInverseMass(f.At(kFriction, slot), particle.depth)
                                     : 1.0f;
            // A pivot particle continues from where the island left it (held,
            // its bones carry it at the animated pivot); the joint's tail
            // carries its own state.
            const bool continued = pivot && was_live && !fresh && !held_tail;
            const auto x = !pivot     ? tail.current
                           : continued ? f.Get(kX, slot)
                                       : Add(animated.head, Scale(animated.direction, animated.length));
            f.Set(kX, slot, x);
            f.Set(kStart, slot, x);
            auto velocity = held_tail   ? Vec3{}
                            : !pivot    ? Scale(Sub(tail.current, tail.previous),
                                                1.0f / kFixedStepSeconds)
                            : continued ? f.Get(kVelocity, slot)
                                        : Vec3{};
            if (joint.body_carry > 0.0f && !centered && !held_tail) {
                velocity = Sub(velocity, Scale(step_change, joint.body_carry));
            }
            f.Set(kVelocity, slot, velocity);
            f.Store(kTurn, slot, identity);
            f.At(kPush, slot) = 0.0f;
            f.Word(kContactCollider, slot) = SpringStats::kNone;
            f.Set(kContactNormal, slot, {});
            // The cloth layer's outward direction as the bone's pose carries
            // it.
            if (joint.cloth_layer != 0) {
                mat3 basis;
                glm_mat4_pick3(bone_poses_[joint.bone].pose, basis);
                f.Set(kOutward, slot, Normalize(Rotate(basis, joint.cloth_outward), Vec3{}));
            }
            // The animated tail (the base pose), and whether the tail is a
            // front piece's (rest outward toward the front, -Z): its inner
            // backstop (eased below).
            const auto base = Add(animated.head, Scale(target.direction, animated.length));
            f.Set(kBase, slot, base);
            auto front = !pivot && joint.cloth_layer != 0 && joint.cloth_outward[2] < -0.5f ? 1.0f : 0.0f;
            const auto subtree_end = bones[joint.bone].subtree_end;
            const auto& joint_pose = spring_animated_poses_[joint.bone].pose;
            bool backstop = false;
            f.At(kBackstopSeat, slot) = 0.0f;
            if (joint.backstop != 0 && !pivot) {
                const auto& capsule = springs.body[joint.backstop - 1];
                if (bone_visited_[capsule.bone] != 0 &&
                    !(capsule.bone >= joint.bone && capsule.bone < subtree_end)) {
                    const auto& pose = bone_poses_[capsule.bone].pose;
                    f.Set(kBackstopHead, slot, TransformPoint(pose, capsule.head));
                    f.Set(kBackstopTail, slot, TransformPoint(pose, capsule.tail));
                    f.At(kBackstopAllowance, slot) = joint.backstop_allowance;
                    f.At(kBackstopRadius, slot) = capsule.radius;
                    f.At(kBackstopTailRadius, slot) = capsule.tail_radius;
                    f.At(kBackstopSeat, slot) =
                        SeatShare(joint_pose, spring_animated_poses_[capsule.bone].pose);
                    backstop = true;
                }
            }
            const bool backstop_active =
                band > 0.0f && backstop &&
                kept(slot, SpringStats::kBackstop | (joint.backstop - 1));
            f.flags[slot] = kLive | (held_tail ? kHeld : 0u) | (pinned_head ? kPinnedHead : 0u) |
                            (offset_head ? kOffsetHead : 0u) | (frame.limited ? kLimited : 0u) |
                            (backstop ? kBackstop : 0u) | (backstop_active ? kBackstopActive : 0u);
            // Where the bone may get to this step, and how far that is (an
            // offset head about where the parent's swing carries it now).
            auto carried = animated.head;
            if (offset_head) {
                const auto parent_head =
                    pinned(parent) ? f.Get(kHead, parent) : f.Get(kX, fixed[parent].parent);
                mat3 swing;
                RotationBetween(f.Get(kPosed, parent),
                                Normalize(Sub(f.Get(kX, parent), parent_head), f.Get(kPosed, parent)),
                                swing);
                carried = Add(parent_head, Rotate(swing, f.Get(kHeadOffset, slot)));
            }
            const auto head = offset_head ? carried : pinned_head ? animated.head : f.Get(kX, parent);
            const auto head_next =
                offset_head  ? Add(carried, Scale(f.Get(kVelocity, parent), step))
                : pinned_head ? animated.head
                              : Add(f.Get(kX, parent),
                                    Scale(f.Get(kVelocity, parent), step));
            const auto tail_next = Add(x, Scale(velocity, step));
            const auto slack = kIslandMargin + Length(gravity) * step * step;
            f.At(kReach, slot) = slack + std::max(Length(Sub(head_next, head)),
                                                  Length(Sub(tail_next, x)));
            auto& bound = island.bounds[slot];
            auto& chain_bound = island.chain_bounds[particle.chain];
            for (int axis = 0; axis < 3; ++axis) {
                bound[axis] = std::min({head[axis], head_next[axis], x[axis], tail_next[axis]}) -
                              slack;
                bound[axis + 3] =
                    std::max({head[axis], head_next[axis], x[axis], tail_next[axis]}) + slack;
                chain_bound[axis] = std::min(chain_bound[axis], bound[axis]);
                chain_bound[axis + 3] = std::max(chain_bound[axis + 3], bound[axis + 3]);
            }
            // The colliders in reach of those the particle may touch, and how
            // seated the joint is against the most seated of them; then the
            // seated floor, a plane collider, under a head that hangs above it.
            const auto near_first = static_cast<uint32_t>(island.near.size());
            auto seat = 0.0f;
            for (auto ref = particle.refs_first; ref < particle.refs_first + particle.refs_count;
                 ++ref) {
                const auto collider_index = plan.collider_refs[ref];
                const auto& collider = colliders[collider_index];
                if (bone_visited_[collider.bone] == 0) {
                    continue;
                }
                SpringIslandCollider near;
                const auto& ends = island.ends[collider_index];
                near.head = {ends[0], ends[1], ends[2]};
                near.tail = {ends[3], ends[4], ends[5]};
                // Where the previous step left the collider: substeps sweep
                // it from there (Magica Cloth's ColliderManager old pose).
                const auto& old_ends = island.ends_seen[collider_index] != 0
                                           ? island.ends_old[collider_index]
                                           : ends;
                near.old_head = {old_ends[0], old_ends[1], old_ends[2]};
                near.old_tail = {old_ends[3], old_ends[4], old_ends[5]};
                // kFixRestAllowance / kFixRenderReach: the capsule as thick as
                // this particle meets it (ColliderReach).
                auto radius = collider.radius;
                // A tapered capsule (Magica's separate radii): tail_radius at tail.
                auto tail_radius = collider.tail_radius > 0.0f ? collider.tail_radius : radius;
                if (!plan.collider_extra.empty() &&
                    collider.type == bake::SpringColliderType::kOutside) {
                    radius = std::max(radius + plan.collider_extra[ref], 0.0f);
                    tail_radius = std::max(tail_radius + plan.collider_extra[ref], 0.0f);
                }
                if (collider.type == bake::SpringColliderType::kOutside) {
                    const auto reach = std::max(radius, tail_radius) + joint.hit_radius + band;
                    bool apart = false;
                    for (int axis = 0; axis < 3 && !apart; ++axis) {
                        apart = std::min({near.head[axis], near.tail[axis], near.old_head[axis],
                                          near.old_tail[axis]}) -
                                        reach >
                                    bound[axis + 3] ||
                                std::max({near.head[axis], near.tail[axis], near.old_head[axis],
                                          near.old_tail[axis]}) +
                                        reach <
                                    bound[axis];
                    }
                    if (apart) {
                        continue;
                    }
                }
                near.radius = radius;
                near.tail_radius = tail_radius;
                near.index = collider_index;
                near.type = collider.type;
                near.seat = collider.type == bake::SpringColliderType::kOutside
                                ? SeatShare(joint_pose, spring_animated_poses_[collider.bone].pose)
                                : 0.0f;
                seat = std::max(seat, near.seat);
                const auto& motion = spring_collider_ends_[collider_index];
                near.moving = motion.moving && motion.valid && !animated_colliders;
                if (near.moving) {
                    near.head_velocity = Scale(motion.head_step, 1.0f / step);
                    near.tail_velocity = Scale(motion.tail_step, 1.0f / step);
                }
                near.active = band > 0.0f && kept(slot, collider_index);
                island.near.push_back(near);
            }
            // The floor where the particle's step reaches it: its clearance
            // above the floor and the friction band of a particle radius over
            // that (Magica point contacts), as a plane collider in its reach
            // would have it.
            auto lowest = 0.0f;
            for (int axis = 0; axis < 3; ++axis) {
                lowest += std::min(bound[axis] * up[axis], bound[axis + 3] * up[axis]);
            }
            if (floored(head) &&
                lowest < floor_height + kFloorClearance + joint.hit_radius + kIslandMargin + band) {
                SpringIslandCollider plane;
                // Lowered by what the clearance takes off the hit radius the
                // plane collision keeps.
                plane.head = Add(floor_point,
                                 Scale(up, std::min(joint.hit_radius, kFloorClearance) - joint.hit_radius));
                plane.tail = Add(plane.head, up);
                plane.old_head = plane.head;
                plane.old_tail = plane.tail;
                plane.index = SpringStats::kFloor;
                plane.type = bake::SpringColliderType::kPlane;
                island.near.push_back(plane);
            }
            f.At(kSeat, slot) = seat;
            seated = seated || seat > 0.0f;
            const auto near_end = static_cast<uint32_t>(island.near.size());
            f.Word(kNearFirst, slot) = near_first;
            f.Word(kNearCount, slot) = near_end - near_first;
            // A leg reaching into the base pose (deep squats, crossing steps)
            // eases the front backstop off, and so does the tail lying
            // between two capsules (between the thighs).
            for (auto k = near_first; front > 0.0f && k < near_end; ++k) {
                const auto& near = island.near[k];
                if (near.type != bake::SpringColliderType::kOutside) {
                    continue;
                }
                const auto clearance =
                    Length(Sub(base, ClosestOnSegment(base, near.head, near.tail))) -
                    (near.radius + joint.hit_radius);
                front = std::min(front, std::clamp(clearance / kFrontBackstopEase, 0.0f, 1.0f));
                for (auto other = k + 1; rings && front > 0.0f && other < near_end; ++other) {
                    const auto& next = island.near[other];
                    if (next.type != bake::SpringColliderType::kOutside) {
                        continue;
                    }
                    const auto apart =
                        Dot(Normalize(Sub(x, ClosestOnSegment(x, near.head, near.tail)), Vec3{}),
                            Normalize(Sub(x, ClosestOnSegment(x, next.head, next.tail)), Vec3{}));
                    front = std::min(front, std::clamp(apart / kFrontBackstopGap, 0.0f, 1.0f));
                }
            }
            f.At(kFront, slot) = front;
        }
        // The blocks near the island (its chains' bounds this step; none, the
        // substeps skip the blocks), and per particle those its own bounds
        // reach (kBoxMask).
        uint32_t near_blocks = 0;
        for (uint32_t block = 0; block < blocks.count; ++block) {
            for (const auto& bound : island.chain_bounds) {
                if (blocks.Overlaps(block, bound)) {
                    near_blocks |= 1u << block;
                    break;
                }
            }
        }
        for (uint32_t slot = 0; near_blocks != 0 && slot < count; ++slot) {
            uint32_t mask = 0;
            for (uint32_t block = 0; block < blocks.count; ++block) {
                if ((near_blocks >> block & 1u) != 0 && blocks.Overlaps(block, island.bounds[slot])) {
                    mask |= 1u << block;
                }
            }
            f.Word(kBoxMask, slot) = mask;
        }
        // kFixOneWayStrands: the ends of lateral links (cloth pieces) keep
        // moving the bones above them.
        if ((fixes & (kFixOneWayStrands | kFixMagicaEdges)) != 0) {
            for (const auto& link : plan.links) {
                for (const auto slot : {link.a, link.b, link.c}) {
                    if (slot != kPinned) {
                        f.flags[slot] |= kLinked;
                    }
                }
            }
        }

        // The pairs of chains whose bounds overlap this step whose own bounds
        // overlap and whose bones are in reach of each other at its start;
        // the others let go.
        island.candidates.clear();
        for (const auto& group : plan.groups) {
            const auto& a_chain = island.chain_bounds[group.a_chain];
            const auto& b_chain = island.chain_bounds[group.b_chain];
            const auto group_reach = group.distance + band;
            if (b_chain[0] - group_reach > a_chain[3] || b_chain[3] + group_reach < a_chain[0] ||
                b_chain[1] - group_reach > a_chain[4] || b_chain[4] + group_reach < a_chain[1] ||
                b_chain[2] - group_reach > a_chain[5] || b_chain[5] + group_reach < a_chain[2]) {
                std::fill(island.active.begin() + group.first,
                          island.active.begin() + group.end, uint8_t{0});
                continue;
            }
            for (auto k = group.first; k < group.end; ++k) {
                const auto& pair = plan.pairs[k];
                const auto& a = island.bounds[pair.a];
                const auto& b = island.bounds[pair.b];
                const auto reach = pair.distance + band;
                if (!live(pair.a) || !live(pair.b) || b[0] - reach > a[3] ||
                    b[3] + reach < a[0] || b[1] - reach > a[4] || b[4] + reach < a[1] ||
                    b[2] - reach > a[5] || b[5] + reach < a[2]) {
                    island.active[k] = 0;
                    continue;
                }
                const auto a_head = get(head_of(pair.a));
                const auto b_head = get(head_of(pair.b));
                const auto a_x = f.Get(kX, pair.a);
                const auto b_x = f.Get(kX, pair.b);
                const auto shares = ClosestBetweenSegments(a_head, a_x, b_head, b_x);
                if (Length(Sub(Lerp(a_head, a_x, shares.p), Lerp(b_head, b_x, shares.q))) >
                    reach + f.At(kReach, pair.a) + f.At(kReach, pair.b)) {
                    island.active[k] = 0;
                    continue;
                }
                island.candidates.push_back(k);
            }
        }
        if (stats != nullptr) {
            stats->island_candidates += island.candidates.size();
            stats->island_colliders += island.near.size();
            phase_start = std::chrono::steady_clock::now();
            stats->island_setup_seconds +=
                std::chrono::duration<double>(phase_start - setup_start).count();
        }
        // The candidates' lane batches this step: a pair moves both its
        // particles and the bones above them.
        BuildLaneBatches(
            static_cast<uint32_t>(island.candidates.size()), count,
            [&](uint32_t position, auto&&, auto&& writes) {
                const auto& pair = plan.pairs[island.candidates[position]];
                for (const auto slot : {pair.a, pair.b}) {
                    writes(slot);
                    if (!pinned(slot)) {
                        writes(fixed[slot].parent);
                    }
                }
            },
            island.candidate_batches, island.batch_scratch);

        // Magica Cloth 2 BoneCloth masses (MathUtility.CalcInverseMass): a
        // cloth piece's particle weighs 1 + 3 x its contact friction + 5 x
        // (1 - its depth)^2 in the lateral links and the bending, so the
        // panel's root rows give way least there. The chain, pose and contact
        // constraints keep unit masses: with Magica's masses there the heavy
        // root rows sank into the thighs (刘莳: walking, thigh depth > 1 cm
        // in 11% -> 55% of frames; seated 0% -> 99%).
        if (plan.island_magica) {
            island.cloth_mass.resize(count);
            for (uint32_t slot = 0; slot < count; ++slot) {
                const auto mass = f.At(kInverseMass, slot);
                island.cloth_mass[slot] =
                    mass > 0.0f && fixed[slot].piece
                        ? MagicaInverseMass(f.At(kFriction, slot), fixed[slot].depth)
                        : mass;
            }
        }
        const auto link_mass = [&](uint32_t slot) {
            return plan.island_magica ? island.cloth_mass[slot] : f.At(kInverseMass, slot);
        };
        // Magica Cloth 2 triangle bending (TriangleBendingConstraint.cs,
        // DirectionDihedralAngle): per substep its stiffness times the
        // simulation power of the substep rate against Magica's 90 Hz, the
        // rest angle the animated panel's (signed), pairs whose rest bends
        // past 120 degrees left out; corrections averaged per particle.
        const auto bend_gain =
            plan.island_magica
                ? std::clamp(springs.cloth_bend *
                                 std::min(1.0f, kMagicaFrequency * substep_seconds),
                             0.0f, 1.0f)
                : 0.0f;
        auto& bend_sums = island.bend_sums;
        bend_sums.resize(bend_gain > 0.0f && !plan.island_bends.empty() ? count : 0);
        const auto solve_bending = [&]() {
            if (bend_sums.empty()) {
                return;
            }
            std::ranges::fill(bend_sums, std::array<float, 4>{});
            for (const auto& bend : plan.island_bends) {
                if (!live(bend[0]) || !live(bend[1]) || !live(bend[2]) || !live(bend[3])) {
                    continue;
                }
                std::array<Vec3, 4> p;
                std::array<Vec3, 4> rest;
                std::array<float, 4> mass;
                for (int i = 0; i < 4; ++i) {
                    p[i] = f.Get(kX, bend[i]);
                    rest[i] = f.Get(kBase, bend[i]);
                    mass[i] = std::max(link_mass(bend[i]), kMagicaFixedInverseMass);
                }
                float rest_angle = 0.0f;
                if (!SignedDihedral(rest, rest_angle) ||
                    std::abs(rest_angle) >= kMagicaBendMaxAngle) {
                    continue;
                }
                std::array<Vec3, 4> move;
                if (!DihedralCorrection(p, mass, rest_angle, bend_gain, move)) {
                    continue;
                }
                for (int i = 0; i < 4; ++i) {
                    auto& sum = bend_sums[bend[i]];
                    sum[0] += move[i][0];
                    sum[1] += move[i][1];
                    sum[2] += move[i][2];
                    sum[3] += 1.0f;
                }
            }
            for (uint32_t slot = 0; slot < count; ++slot) {
                const auto& sum = bend_sums[slot];
                if (sum[3] > 0.0f && f.At(kInverseMass, slot) > 0.0f) {
                    f.Set(kX, slot,
                          Add(f.Get(kX, slot),
                              Scale(Vec3{sum[0], sum[1], sum[2]}, 1.0f / sum[3])));
                }
            }
        };
        for (int substep = 0; substep < substeps; ++substep) {
            // The colliders sweep from their pose at the previous step to
            // this one's over the substeps.
            const auto sweep_from = static_cast<float>(substep) / static_cast<float>(substeps);
            const auto sweep_to = static_cast<float>(substep + 1) / static_cast<float>(substeps);
            clock.Switch(SpringProfile::kIslandIntegrate);
            // Predict: drag relative to the body's drift, gravity, inertia.
            // Then how far the island has turned each bone from its posed
            // direction at the substep's start (aim() turns a joint's subtree
            // with it), and what that carries: the target and posed
            // directions and the limit space as the bone above turns them.
            WithLanes([&]<typename L>() {
                L::Predict(f, count, substep_seconds);
                L::Turn(f, fixed, plan.island_depths);
            });
            island.contacts.clear();
            island.contact_keys.clear();
            // Magica Cloth's constraint order (SimulationManagerNormal.cs):
            // along each chain the bone's length and bending (distance), the
            // stiffness toward the animated direction as the bones above now
            // turn it (angle restoration), the tether, the angle limit; each
            // correction's velocity share stays out of the velocity.
            const auto length_of = [&](uint32_t slot) {
                const auto head_spot = head_of(slot);
                auto head = get(head_spot);
                const auto head_before = head;
                auto x = f.Get(kX, slot);
                const auto before = x;
                pull(head, (fixes & kFixOneWayCloth) != 0 ? 0.0f : head_mass(slot), x,
                     f.At(kInverseMass, slot), f.At(kLength, slot), 0.0f);
                put(head_spot, head);
                f.Set(kX, slot, x);
                carry(slot, before, kDistanceVelocityShare);
                if (!pinned(slot)) {
                    carry(fixed[slot].parent, head_before, kDistanceVelocityShare);
                }
            };
            const auto limit = [&](uint32_t slot, const Vec3& head, const Vec3& x) {
                const LimitFrame frame{true, f.Get(kLimitXTurned, slot), f.Get(kLimitYTurned, slot),
                                       f.Get(kLimitZTurned, slot), f.At(kSeat, slot)};
                return constrain(joints[fixed[slot].joint],
                                 Animated{head, f.Get(kPosedTurned, slot), f.At(kLength, slot)},
                                 frame, x);
            };
            clock.Switch(SpringProfile::kIslandChain);
            WithLanes([&]<typename L>() {
                L::Chain(f, fixed, plan.island_chains, substep_squared, fixes, limit);
            });
            // A team particle's tether (Magica TetherConstraint): its straight
            // distance to its chain's pinned root stays between 1 -
            // tether_compression and 1 + kMagicaTetherStretch times the base
            // pose's, eased in over kMagicaTetherWidth of that ratio, the
            // move's kTetherVelocityShare kept out of the velocity.
            for (uint32_t slot = 0; plan.island_teams && slot < count; ++slot) {
                if (fixed[slot].team == 0 || !live(slot) || f.At(kInverseMass, slot) == 0.0f) {
                    continue;
                }
                const auto root = f.Get(kHead, f.Word(kAnchor, slot));
                const auto x = f.Get(kX, slot);
                const auto toward = Sub(root, x);
                const auto distance = Length(toward);
                const auto base = Length(Sub(f.Get(kBase, slot), root));
                if (!(distance > kEpsilon) || !(base > kEpsilon)) {
                    continue;
                }
                const auto ratio = distance / base;
                const auto shortest =
                    1.0f - springs.teams[fixed[slot].team - 1].tether_compression;
                const auto longest = 1.0f + kMagicaTetherStretch;
                float excess = 0.0f;
                if (ratio < shortest) {
                    excess = (distance - shortest * base) *
                             std::min((shortest - ratio) / kMagicaTetherWidth, 1.0f);
                } else if (ratio > longest) {
                    excess = (distance - longest * base) *
                             std::min((ratio - longest) / kMagicaTetherWidth, 1.0f);
                } else {
                    continue;
                }
                const auto move = Scale(toward, excess / distance);
                f.Set(kX, slot, Add(x, move));
                f.Set(kVelocityFrom, slot,
                      Add(f.Get(kVelocityFrom, slot), Scale(move, kTetherVelocityShare)));
            }
            // kFixMagicaAngle: Magica Cloth 2's AngleConstraint over every
            // chain, parents first, kMagicaAngleIterations times: the limit
            // turns the bone about kMagicaLimitCenter of it, the restoration
            // turns it toward its animated vector by the attraction's share
            // of the substep (split over the passes) about a point moving
            // from 0.1 to 0.5 of it; both ends move by their inverse masses
            // and the velocity reference takes the moves' share.
            if ((fixes & kFixMagicaAngle) != 0) {
                const auto turn_bone = [&](uint32_t slot, Vec3& head, Vec3& x, const Vec3& turned,
                                           float center, float share, float head_weight,
                                           float weight) {
                    const auto bone = Sub(x, head);
                    const auto pivot = Add(head, Scale(bone, center));
                    const auto head_move = Scale(Sub(Sub(pivot, Scale(turned, center)), head), head_weight);
                    const auto move = Scale(Sub(Add(pivot, Scale(turned, 1.0f - center)), x), weight);
                    head = Add(head, head_move);
                    x = Add(x, move);
                    f.Set(kVelocityFrom, slot, Add(f.Get(kVelocityFrom, slot), Scale(move, share)));
                    if (!pinned(slot)) {
                        const auto parent = fixed[slot].parent;
                        f.Set(kVelocityFrom, parent,
                              Add(f.Get(kVelocityFrom, parent), Scale(head_move, share)));
                    }
                };
                // Magica Cloth 2 teams: friction masses (CalcInverseMass), the
                // restoration per 90 Hz step at the substep's simulation power
                // (TimeManager: (90 / rate)^1.8) and their gravity falloff, in
                // every pass; the limit by the team's stiffness.
                const auto power = std::pow(kMagicaFrequency * substep_seconds, 1.8f);
                const auto friction_mass = [&](uint32_t slot) {
                    return 1.0f / (1.0f + kMagicaFrictionMass * f.At(kFriction, slot));
                };
                for (int pass = 0; pass < kMagicaAngleIterations; ++pass) {
                    const auto center =
                        0.1f + 0.4f * static_cast<float>(pass) / (kMagicaAngleIterations - 1);
                    for (uint32_t slot = 0; slot < count; ++slot) {
                        if (!live(slot) || f.At(kInverseMass, slot) == 0.0f) {
                            continue;
                        }
                        const auto head_spot = head_of(slot);
                        auto head = get(head_spot);
                        auto x = f.Get(kX, slot);
                        const auto team_index = fixed[slot].team;
                        const auto* team =
                            team_index != 0 ? &springs.teams[team_index - 1] : nullptr;
                        const auto head_weight =
                            team == nullptr ? head_mass(slot)
                            : head_mass(slot) > 0.0f ? friction_mass(fixed[slot].parent)
                                                     : 0.0f;
                        const auto weight =
                            team == nullptr ? f.At(kInverseMass, slot) : friction_mass(slot);
                        if (f.Has(slot, kLimited) && Length(Sub(x, head)) > kEpsilon) {
                            const auto limited = limit(slot, head, x);
                            auto turned = Sub(limited, head);
                            if (team != nullptr && team->limit_stiffness < 1.0f) {
                                // Magica: back by the stiffness's share of the excess.
                                const auto bone = Sub(x, head);
                                const auto from = Normalize(bone, turned);
                                const auto axis = Cross(from, Normalize(turned, from));
                                const auto sine = Length(axis);
                                const auto angle =
                                    std::atan2(sine, Dot(from, Normalize(turned, from))) *
                                    team->limit_stiffness;
                                turned = bone;
                                if (sine > kEpsilon) {
                                    mat3 rotation;
                                    AxisAngle(Scale(axis, 1.0f / sine), std::cos(angle),
                                              std::sin(angle), rotation);
                                    turned = Rotate(rotation, bone);
                                }
                            }
                            turn_bone(slot, head, x, turned, kMagicaLimitCenter,
                                      kMagicaLimitVelocityShare, head_weight, weight);
                        }
                        const auto attract = team != nullptr
                                                 ? joints[fixed[slot].joint].restoration
                                                 : f.At(kAttract, slot);
                        const auto bone = Sub(x, head);
                        const auto length = Length(bone);
                        if (attract >= 0.0f && length > kEpsilon) {
                            const auto from = Scale(bone, 1.0f / length);
                            const auto to = f.Get(kDirection, slot);
                            const auto cosine = std::clamp(Dot(from, to), -1.0f, 1.0f);
                            const auto axis = Cross(from, to);
                            const auto sine = Length(axis);
                            if (sine > kEpsilon) {
                                const auto share =
                                    team != nullptr
                                        ? std::min(attract * power, 1.0f) *
                                              (1.0f - team->restoration_falloff *
                                                          (1.0f - gravity_dot))
                                        : 1.0f / (1.0f + attract / substep_squared) /
                                              kMagicaAngleIterations;
                                const auto angle = std::atan2(sine, cosine) * share;
                                mat3 rotation;
                                AxisAngle(Scale(axis, 1.0f / sine), std::cos(angle), std::sin(angle),
                                          rotation);
                                turn_bone(slot, head, x, Rotate(rotation, bone), center,
                                          team != nullptr ? team->restoration_attenuation
                                                          : kMagicaRestorationVelocityShare,
                                          head_weight, weight);
                            }
                        }
                        put(head_spot, head);
                        f.Set(kX, slot, x);
                    }
                }
            }
            // Lateral links: a toward the point between b and c, by the
            // inverse masses and the point's shares, kIslandLinkStiffness of
            // the way to the rest length and at most kIslandLinkStretchCap
            // over it; a link whose particles repeat on its own.
            const auto link_one = [&](uint32_t index) {
                const auto& link = plan.links[index];
                const bool has_c = link.c != kPinned;
                if (!live(link.a) || !live(link.b) || (has_c && !live(link.c))) {
                    return;
                }
                const auto b_share = has_c ? 1.0f - link.share : 1.0f;
                const auto c_share = has_c ? link.share : 0.0f;
                const auto b_x = f.Get(kX, link.b);
                const auto point = has_c ? Lerp(b_x, f.Get(kX, link.c), link.share) : b_x;
                const auto delta = Sub(point, f.Get(kX, link.a));
                const auto length = Length(delta);
                const auto a_mass = link_mass(link.a);
                const auto b_mass = link_mass(link.b);
                const auto weight =
                    a_mass + b_mass * b_share * b_share +
                    (has_c ? link_mass(link.c) * c_share * c_share : 0.0f);
                if (!(length > kEpsilon) || !(weight > 0.0f)) {
                    return;
                }
                const auto target =
                    std::min(link.rest + (length - link.rest) * link_keep,
                             link.rest * (1.0f + link_cap));
                const auto move = Scale(delta, (length - target) / (weight * length));
                f.Set(kX, link.a, Add(f.Get(kX, link.a), Scale(move, a_mass)));
                f.Set(kX, link.b, Sub(f.Get(kX, link.b), Scale(move, b_mass * b_share)));
                if (has_c) {
                    f.Set(kX, link.c,
                          Sub(f.Get(kX, link.c), Scale(move, link_mass(link.c) * c_share)));
                }
            };
            // Seated, the links' corrections move the velocity reference
            // along (kSeatLinkVelocityShare).
            const bool damp_links = seated;
            const auto solve_links = [&]() {
                clock.Switch(SpringProfile::kIslandLinks);
                if (damp_links) {
                    std::copy_n(f.Field(kX), size_t{3} * island.stride, f.Field(kLinkBefore));
                }
                WithLanes([&]<typename L>() {
                    L::Links(f, plan.links, plan.island_links, link_keep, link_cap, link_one);
                });
                for (uint32_t slot = 0; damp_links && slot < count; ++slot) {
                    const auto seat = f.At(kSeat, slot);
                    if (live(slot) && seat > 0.0f) {
                        f.Set(kVelocityFrom, slot,
                              Add(f.Get(kVelocityFrom, slot),
                                  Scale(Sub(f.Get(kX, slot), f.Get(kLinkBefore, slot)),
                                        kSeatLinkVelocityShare * seat)));
                    }
                }
            };
            solve_links();
            solve_bending();
            phase(0);
            clock.Switch(SpringProfile::kIslandCollide);
            // Out of the colliders (tail and bone) and the backstop, on the
            // side the animated pose has the tail as the bones above now turn
            // it, as collide() keeps a joint; a contact the tail touched holds
            // within the contact band. The lanes find the colliders that
            // touch; a touch steps here.
            std::copy_n(f.Field(kX), size_t{3} * island.stride, f.Field(kBeforeContacts));
            const auto collide_entry = [&](uint32_t slot, uint32_t k, const Vec3& aimed) {
                const auto& joint = joints[fixed[slot].joint];
                const auto head_spot = head_of(slot);
                auto head = get(head_spot);
                auto x = f.Get(kX, slot);
                const auto head_weight = head_mass(slot);
                const auto weight = f.At(kInverseMass, slot);
                const auto direction = f.Get(kDirection, slot);
                auto& near = island.near[k];
                [&] {
                    if (near.type == bake::SpringColliderType::kPlane) {
                        const auto normal = Normalize(Sub(near.tail, near.head), direction);
                        const auto depth = joint.hit_radius - Dot(Sub(x, near.head), normal);
                        if (depth > 0.0f) {
                            x = Add(x, Scale(normal, depth));
                            touch(kPinned, slot, 1.0f, normal, Vec3{}, near.index, false);
                        }
                        return;
                    }
                    if (near.type == bake::SpringColliderType::kInside) {
                        const auto closest = ClosestOnSegment(x, near.head, near.tail);
                        const auto offset = Sub(x, closest);
                        const auto room = std::max(near.radius - joint.hit_radius, 0.0f);
                        if (Length(offset) > room) {
                            const auto outward = Normalize(offset, direction);
                            x = Add(closest, Scale(outward, room));
                            touch(kPinned, slot, 1.0f, Scale(outward, -1.0f), Vec3{}, near.index,
                                  false);
                        }
                        return;
                    }
                    const auto reach = near.radius + joint.hit_radius;
                    // Seated against this collider (SeatShare): out on the
                    // tail's own side, across at most kIslandEaseSpeed.
                    const auto near_own_side = SeatedOwnSide(own_side, near.seat);
                    const auto near_ease = SeatedEase(ease, eased, near.seat);
                    // The capsule's axis at the substep's start (a0-a1) and
                    // end (b0-b1), swept from where the previous step left it
                    // (Magica Cloth's ColliderManager old/new work data).
                    const auto a0 = Lerp(near.old_head, near.head, sweep_from);
                    const auto a1 = Lerp(near.old_tail, near.tail, sweep_from);
                    const auto b0 = Lerp(near.old_head, near.head, sweep_to);
                    const auto b1 = Lerp(near.old_tail, near.tail, sweep_to);
                    const auto surface = [&](float fraction) { return surface_of(near, fraction); };
                    const bool held_contact = near.active;
                    near.active = false;
                    // The tail (ColliderCollisionConstraint point mode): out
                    // from the old axis (IslandPushOut) onto the plane the new
                    // axis puts reach away, across the capsule at most ease.
                    {
                        const auto t = ShareOnSegment(x, a0, a1);
                        const auto push = IslandPushOut(
                            Sub(x, Lerp(a0, a1, t)), Sub(aimed, ClosestOnSegment(aimed, a0, a1)),
                            direction, reach, near_own_side);
                        const auto normal = push.normal;
                        const auto gap = Dot(Sub(x, Lerp(b0, b1, t)), normal) - reach;
                        if (gap < 0.0f) {
                            x = Add(x,
                                    Scale(normal, push.across ? std::min(-gap, near_ease) : -gap));
                            touch(kPinned, slot, 1.0f, normal, surface(t), near.index, false);
                            near.active = true;
                        } else if (held_contact && gap < band) {
                            touch(kPinned, slot, 1.0f, normal, surface(t), near.index, true);
                            near.active = true;
                        }
                    }
                    // The bone (edge mode): its closest point to the old axis,
                    // out from it (IslandPushOut), its gap predicted from the
                    // axis' sweep and measured against the new axis; head and
                    // tail move by their shares and inverse masses. Equal-radius
                    // capsules need no tapered second pass. A bone whose head
                    // the capsule already reaches is left to the tail's
                    // contact: the imported capsules often hold a strand's
                    // root, and levering the tail out through it flings it.
                    if (Length(Sub(head, ClosestOnSegment(head, b0, b1))) < reach) {
                        return;
                    }
                    const auto bone = ClosestBetweenSegments(head, x, a0, a1);
                    if (bone.p <= kMinBoneContactShare || bone.p >= 1.0f) {
                        return;
                    }
                    const auto on_bone = Lerp(head, x, bone.p);
                    const auto on_old = Lerp(a0, a1, bone.q);
                    const auto rest = ClosestBetweenSegments(head, aimed, a0, a1);
                    const auto push = IslandPushOut(
                        Sub(on_bone, on_old),
                        Sub(Lerp(head, aimed, rest.p), Lerp(a0, a1, rest.q)), direction, reach,
                        near_own_side);
                    const auto normal = push.normal;
                    const auto on_new = Lerp(b0, b1, bone.q);
                    if (Dot(Sub(on_bone, on_old), normal) - Dot(Sub(on_new, on_old), normal) >
                        reach + joint.hit_radius) {
                        return;  // the predicted gap is out of reach
                    }
                    auto depth = reach - Dot(Sub(on_bone, on_new), normal);
                    if (!(depth > 0.0f)) {
                        if (held_contact && !near.active && depth > -band) {
                            touch(head_slot(slot), slot, bone.p, normal, surface(bone.q),
                                  near.index, true);
                            near.active = true;
                        }
                        return;
                    }
                    // Across the capsule at most ease.
                    const bool eased_depth = push.across && depth > near_ease;
                    if (eased_depth) {
                        depth = near_ease;
                    }
                    near.active = true;
                    if (head_weight == 0.0f) {
                        // A pinned head: turn the bone about it through the
                        // contact point moved out to the surface, the tail
                        // along its arc.
                        const auto cleared = eased_depth ? Add(on_bone, Scale(normal, depth))
                                                         : Add(on_new, Scale(normal, reach));
                        const auto moved = Add(
                            head, Scale(Normalize(Sub(cleared, head), direction),
                                        Length(Sub(x, head))));
                        const auto along = Normalize(Sub(moved, x), normal);
                        x = moved;
                        touch(kPinned, slot, 1.0f, along, surface(bone.q), near.index, false);
                        return;
                    }
                    const auto share = bone.p;
                    const auto lambda =
                        depth / std::max(head_weight * (1.0f - share) * (1.0f - share) +
                                             weight * share * share,
                                         kIslandMinLever);
                    head = Add(head, Scale(normal, head_weight * (1.0f - share) * lambda));
                    x = Add(x, Scale(normal, weight * share * lambda));
                    touch(head_slot(slot), slot, share, normal, surface(bone.q), near.index,
                          false);
                }();
                put(head_spot, head);
                f.Set(kX, slot, x);
            };
            // The backstop: no closer to the capsule's axis than the animated
            // tail less the allowance, nor than the capsule's surface (it
            // keeps the tail out of the body, not off it; open pieces only
            // seated); out on its own side while shallow (IslandPushOut),
            // across the capsule at most ease a substep. A joint the head
            // carries goes out on the side it was on at the step's start
            // (kFixKeepSide).
            const auto collide_backstop = [&](uint32_t slot, const Vec3& aimed) {
                const auto& joint = joints[fixed[slot].joint];
                const auto x = f.Get(kX, slot);
                const auto direction = f.Get(kDirection, slot);
                const auto backstop_head = f.Get(kBackstopHead, slot);
                const auto backstop_tail = f.Get(kBackstopTail, slot);
                const auto side = Sub(aimed, ClosestOnSegment(aimed, backstop_head, backstop_tail));
                const auto started = f.Get(kStart, slot);
                const auto push_side = keep_sides && plan.keep_side[fixed[slot].joint] != 0
                                           ? Sub(started, ClosestOnSegment(started, backstop_head, backstop_tail))
                                           : side;
                const auto radius = f.At(kBackstopRadius, slot);
                const auto seat = f.At(kBackstopSeat, slot);
                const auto capsule_surface =
                    rings || seat > 0.0f
                        ? radius + (f.At(kBackstopTailRadius, slot) - radius) *
                                       ShareOnSegment(x, backstop_head, backstop_tail) +
                              joint.hit_radius
                        : INFINITY;
                const auto surface = rings ? capsule_surface : INFINITY;
                auto minimum = std::min(Length(side) - f.At(kBackstopAllowance, slot), surface);
                const auto push_reach = seat > 0.0f ? capsule_surface : surface;
                const auto backstop_own_side = SeatedOwnSide(own_side, seat);
                const auto backstop_ease = SeatedEase(ease, eased, seat);
                if (seat > 0.0f) {
                    minimum += (std::min(minimum, capsule_surface) - minimum) * seat;
                }
                const auto closest = ClosestOnSegment(x, backstop_head, backstop_tail);
                const auto offset = Sub(x, closest);
                const auto distance = Length(offset);
                const auto code = SpringStats::kBackstop | (joint.backstop - 1);
                const bool held_contact = f.Has(slot, kBackstopActive);
                f.flags[slot] &= ~kBackstopActive;
                if (minimum > 0.0f && distance < minimum) {
                    const auto push =
                        IslandPushOut(offset, push_side, direction, push_reach, backstop_own_side);
                    const auto target = Add(closest, Scale(push.normal, minimum));
                    // Across the capsule at most ease a substep.
                    const auto move = Sub(target, x);
                    const auto length = Length(move);
                    f.Set(kX, slot,
                          push.across && length > backstop_ease
                              ? Add(x, Scale(move, backstop_ease / length))
                              : target);
                    carry(slot, x, kBackstopVelocityShare);
                    touch(kPinned, slot, 1.0f, push.normal, Vec3{}, code, false);
                    f.flags[slot] |= kBackstopActive;
                } else if (held_contact && minimum > 0.0f && distance < minimum + band) {
                    touch(kPinned, slot, 1.0f,
                          IslandPushOut(offset, push_side, direction, push_reach, backstop_own_side)
                              .normal,
                          Vec3{}, code, true);
                    f.flags[slot] |= kBackstopActive;
                }
            };
            // Lateral links against the capsules near their first tail (edge
            // mode): a link between two tails outside a capsule still keeps
            // out of it; its ends move by their shares and inverse masses.
            const auto link_edge = [&](uint32_t index, uint32_t k) {
                if ((fixes & kFixNoEdges) != 0) {
                    return;
                }
                const auto& link = plan.links[index];
                const auto& near = island.near[k];
                // kFixEdgeMoving: a capsule the animation holds still this
                // step cannot walk into the cloth between two strands; the
                // tails' own contacts keep the cloth off it.
                if ((fixes & kFixEdgeMoving) != 0 &&
                    std::max(Length(Sub(near.head, near.old_head)),
                             Length(Sub(near.tail, near.old_tail))) < kEdgeStillMotion) {
                    return;
                }
                const bool has_c = link.c != kPinned;
                const auto b_share = has_c ? 1.0f - link.share : 1.0f;
                const auto c_share = has_c ? link.share : 0.0f;
                const auto hit = f.At(kHit, link.a);
                const auto a_x = f.Get(kX, link.a);
                const auto b_x = f.Get(kX, link.b);
                const auto end = has_c ? Lerp(b_x, f.Get(kX, link.c), link.share) : b_x;
                const auto a0 = Lerp(near.old_head, near.head, sweep_from);
                const auto a1 = Lerp(near.old_tail, near.tail, sweep_from);
                const auto shares = ClosestBetweenSegments(a_x, end, a0, a1);
                if (shares.p <= 0.0f || shares.p >= 1.0f) {
                    return;  // an end: the tails' own contacts
                }
                const auto on_edge = Lerp(a_x, end, shares.p);
                const auto on_old = Lerp(a0, a1, shares.q);
                const auto apart = Sub(on_edge, on_old);
                const auto length = Length(apart);
                if (!(length > 1e-9f)) {
                    return;
                }
                const auto normal = Scale(apart, 1.0f / length);
                const auto on_new = Lerp(Lerp(near.old_head, near.head, sweep_to),
                                         Lerp(near.old_tail, near.tail, sweep_to), shares.q);
                const auto reach = near.radius + hit;
                if (length - Dot(Sub(on_new, on_old), normal) > reach + hit) {
                    return;
                }
                const auto depth = reach - Dot(Sub(on_edge, on_new), normal);
                const auto g0 = 1.0f - shares.p;
                const auto g1 = shares.p * b_share;
                const auto g2 = shares.p * c_share;
                const auto a_mass = f.At(kInverseMass, link.a);
                const auto b_mass = f.At(kInverseMass, link.b);
                const auto c_mass = has_c ? f.At(kInverseMass, link.c) : 0.0f;
                const auto total =
                    a_mass * g0 * g0 + b_mass * g1 * g1 + (has_c ? c_mass * g2 * g2 : 0.0f);
                if (!(depth > 0.0f) || !(total > 0.0f)) {
                    return;
                }
                auto push = depth;
                if ((fixes & kFixEdgeDrape) != 0) {
                    // The link's ends against the capsule's axis at the
                    // substep's end: both resting on it (within the band)
                    // short of a wrap, their own contacts hold the cloth;
                    // else the chord sinks by its sagitta, and by the deeper
                    // end's depth, before the link pushes.
                    const auto b0 = Lerp(near.old_head, near.head, sweep_to);
                    const auto b1 = Lerp(near.old_tail, near.tail, sweep_to);
                    const auto a_offset = Sub(a_x, ClosestOnSegment(a_x, b0, b1));
                    const auto end_offset = Sub(end, ClosestOnSegment(end, b0, b1));
                    const auto a_depth = reach - Length(a_offset);
                    const auto end_depth = reach - Length(end_offset);
                    const auto cosine =
                        Dot(Normalize(a_offset, normal), Normalize(end_offset, normal));
                    if (a_depth > -band && end_depth > -band && cosine > kEdgeWrapCosine) {
                        return;
                    }
                    const auto sagitta =
                        reach * (1.0f - std::sqrt(std::max(0.0f, 0.5f + 0.5f * cosine))) *
                        std::clamp(cosine / kEdgeSagittaCosine, 0.0f, 1.0f);
                    push = depth - std::max({a_depth, end_depth, 0.0f}) - sagitta;
                    if (!(push > 0.0f)) {
                        return;
                    }
                }
                const auto lambda = push / std::max(total, kIslandMinLever);
                const auto a_move = Scale(normal, a_mass * g0 * lambda);
                const auto b_move = Scale(normal, b_mass * g1 * lambda);
                f.Set(kX, link.a, Add(f.Get(kX, link.a), a_move));
                f.Set(kX, link.b, Add(f.Get(kX, link.b), b_move));
                if (has_c) {
                    f.Set(kX, link.c, Add(f.Get(kX, link.c), Scale(normal, c_mass * g2 * lambda)));
                }
                if ((fixes & kFixEdgeCarry) != 0) {
                    // The push moves the velocity reference along: it does
                    // not turn into velocity.
                    f.Set(kVelocityFrom, link.a, Add(f.Get(kVelocityFrom, link.a), a_move));
                    f.Set(kVelocityFrom, link.b, Add(f.Get(kVelocityFrom, link.b), b_move));
                    if (has_c) {
                        f.Set(kVelocityFrom, link.c,
                              Add(f.Get(kVelocityFrom, link.c),
                                  Scale(normal, c_mass * g2 * lambda)));
                    }
                }
                const auto moving = surface_of(near, shares.q);
                rub(link.a, normal, moving);
                rub(link.b, normal, moving);
                if (has_c) {
                    rub(link.c, normal, moving);
                }
                mark(link.a, normal, near.index);
                if ((fixes & kFixEdgeContact) != 0) {
                    // A contact of the edge (its point between a and the
                    // nearer of b and c): the velocity pass stops it
                    // approaching the capsule, so the push does not bounce.
                    island.contacts.push_back(
                        {.a0 = link.a,
                         .a1 = has_c && link.share > 0.5f ? link.c : link.b,
                         .b0 = kPinned,
                         .b1 = kPinned,
                         .s = shares.p,
                         .t = 1.0f,
                         .normal = normal,
                         .surface = moving,
                         .pair = false,
                         .one_sided = false,
                         .resting = false});
                    island.contact_keys.push_back(link.a);
                }
            };
            // kFixMagicaContacts / kFixMagicaEdges: Magica Cloth 2's
            // collision against the near colliders, from where the substep's
            // constraints left each particle (SolverPointConstraint for
            // strands, SolverEdgeConstraint + SumEdgeConstraint for linked
            // strands' bones and lateral links).
            const bool magica_contacts = (fixes & kFixMagicaContacts) != 0;
            const bool edge_mode = (fixes & kFixMagicaEdges) != 0;
            const auto magica_collide = [&]() {
                for (uint32_t slot = 0; slot < count; ++slot) {
                    f.Set(kEdgeSum, slot, {});
                    f.Set(kEdgeNormal, slot, {});
                    f.Set(kEdgeSurface, slot, {});
                    f.At(kEdgeCount, slot) = 0.0f;
                    f.At(kEdgeFriction, slot) = 0.0f;
                }
                // A capsule's old and new axis this substep.
                const auto axes = [&](const SpringIslandCollider& near, Vec3& a0, Vec3& a1, Vec3& b0,
                                      Vec3& b1) {
                    a0 = Lerp(near.old_head, near.head, sweep_from);
                    a1 = Lerp(near.old_tail, near.tail, sweep_from);
                    b0 = Lerp(near.old_head, near.head, sweep_to);
                    b1 = Lerp(near.old_tail, near.tail, sweep_to);
                };
                // Records a contact's friction (within a particle radius of
                // the surface) on a particle.
                const auto rubbed = [&](uint32_t slot, float friction, const Vec3& normal,
                                        const Vec3& surface) {
                    if (slot == kPinned || !live(slot) || f.At(kInverseMass, slot) == 0.0f) {
                        return;
                    }
                    if (friction > f.At(kEdgeFriction, slot)) {
                        f.At(kEdgeFriction, slot) = friction;
                        f.Set(kEdgeSurface, slot, surface);
                    }
                    f.Set(kEdgeNormal, slot, Add(f.Get(kEdgeNormal, slot), normal));
                };
                const auto pushed = [&](uint32_t slot, const Vec3& move) {
                    if (slot == kPinned || !live(slot) || f.At(kInverseMass, slot) == 0.0f) {
                        return;
                    }
                    f.Set(kEdgeSum, slot, Add(f.Get(kEdgeSum, slot), move));
                    f.At(kEdgeCount, slot) += 1.0f;
                };
                // Point mode: a strand's particle out of each collider from
                // the same position, the pushes averaged.
                for (uint32_t slot = 0; slot < count; ++slot) {
                    if (!live(slot) || f.At(kInverseMass, slot) == 0.0f) {
                        continue;
                    }
                    // Linked strands in edge mode keep only the colliders
                    // their edges do not meet (planes, inside capsules).
                    const bool edges = edge_mode && f.Has(slot, kLinked);
                    if (!edges && !magica_contacts) {
                        continue;
                    }
                    const auto x = f.Get(kX, slot);
                    const auto radius = std::max(f.At(kHit, slot), 1e-4f);
                    const auto direction = f.Get(kDirection, slot);
                    Vec3 add{};
                    Vec3 add_normal{};
                    int added = 0;
                    Vec3 normals{};
                    float nearest = INFINITY;
                    Vec3 surface{};
                    const auto near_first = f.Word(kNearFirst, slot);
                    for (auto k = near_first; k < near_first + f.Word(kNearCount, slot); ++k) {
                        const auto& near = island.near[k];
                        // Cloth pieces meet capsules with their edges.
                        if (edges && near.type == bake::SpringColliderType::kOutside) {
                            continue;
                        }
                        Vec3 normal;
                        float distance;
                        Vec3 moved = x;
                        float share = 0.0f;
                        if (near.type == bake::SpringColliderType::kPlane) {
                            normal = Normalize(Sub(near.tail, near.head), direction);
                            distance = Dot(Sub(x, near.head), normal) - radius;
                        } else if (near.type == bake::SpringColliderType::kInside) {
                            const auto closest = ClosestOnSegment(x, near.head, near.tail);
                            const auto offset = Sub(x, closest);
                            normal = Scale(Normalize(offset, direction), -1.0f);
                            distance = std::max(near.radius - radius, 0.0f) - Length(offset);
                        } else {
                            Vec3 a0, a1, b0, b1;
                            axes(near, a0, a1, b0, b1);
                            share = ShareOnSegment(x, a0, a1);
                            normal = Normalize(Sub(x, Lerp(a0, a1, share)), direction);
                            // A tapered capsule's radius where the particle meets it.
                            const auto capsule =
                                near.radius + (near.tail_radius - near.radius) * share;
                            distance = Dot(Sub(x, Add(Lerp(b0, b1, share),
                                                      Scale(normal, capsule + radius))),
                                           normal);
                        }
                        if (distance <= 0.0f) {
                            moved = Sub(x, Scale(normal, distance));
                            add = Add(add, Sub(moved, x));
                            add_normal = Add(add_normal, normal);
                            ++added;
                            mark(slot, normal, near.index);
                        }
                        if (distance <= radius) {
                            normals = Add(normals, normal);
                            if (distance < nearest) {
                                nearest = distance;
                                surface = surface_of(near, share);
                            }
                        }
                    }
                    if (added > 0) {
                        const auto agree = Length(Scale(add_normal, 1.0f / static_cast<float>(added)));
                        if (agree > kEpsilon) {
                            f.Set(kX, slot,
                                  Add(x, Scale(add, std::min(agree, 1.0f) / static_cast<float>(added))));
                        }
                    }
                    if (nearest <= radius && Dot(normals, normals) > 1e-6f) {
                        rubbed(slot, 1.0f - std::clamp(nearest / radius, 0.0f, 1.0f),
                               Normalize(normals, Vec3{}), surface);
                    }
                }
                // Edge mode: a cloth piece's bones and lateral links out of
                // the capsules near their first particle, each edge's push
                // split onto its ends by their shares, averaged per edge over
                // the capsules and per particle over its edges.
                const auto edge = [&](uint32_t owner, const Vec3& e0, const Vec3& e1, float r0,
                                      float r1, Vec3& move0, Vec3& move1, float& friction,
                                      Vec3& normals, Vec3& surface) {
                    Vec3 add0{};
                    Vec3 add1{};
                    Vec3 add_normal{};
                    int added = 0;
                    float nearest = INFINITY;
                    const auto range = 0.5f * (r0 + r1);
                    const auto near_first = f.Word(kNearFirst, owner);
                    for (auto k = near_first; k < near_first + f.Word(kNearCount, owner); ++k) {
                        const auto& near = island.near[k];
                        if (near.type != bake::SpringColliderType::kOutside) {
                            continue;
                        }
                        Vec3 a0, a1, b0, b1;
                        axes(near, a0, a1, b0, b1);
                        const auto shares = ClosestBetweenSegments(e0, e1, a0, a1);
                        const auto on_edge = Lerp(e0, e1, shares.p);
                        const auto apart = Sub(on_edge, Lerp(a0, a1, shares.q));
                        const auto length = Length(apart);
                        if (!(length > 1e-9f)) {
                            continue;
                        }
                        const auto normal = Scale(apart, 1.0f / length);
                        const auto swept = Lerp(Sub(b0, a0), Sub(b1, a1), shares.q);
                        const auto thickness = r0 + (r1 - r0) * shares.p + near.radius;
                        if (length - Dot(normal, swept) > thickness + range) {
                            continue;
                        }
                        const auto gap = Dot(normal, Sub(on_edge, Lerp(b0, b1, shares.q))) - thickness;
                        if (gap < 0.0f) {
                            const auto b_0 = 1.0f - shares.p;
                            const auto b_1 = shares.p;
                            const auto scale = -gap / (b_0 * b_0 + b_1 * b_1);
                            add0 = Add(add0, Scale(normal, b_0 * scale));
                            add1 = Add(add1, Scale(normal, b_1 * scale));
                            add_normal = Add(add_normal, normal);
                            ++added;
                        }
                        if (gap <= range) {
                            normals = Add(normals, normal);
                            if (gap < nearest) {
                                nearest = gap;
                                surface = surface_of(near, shares.q);
                            }
                        }
                    }
                    move0 = {};
                    move1 = {};
                    if (added > 0) {
                        const auto agree = Length(Scale(add_normal, 1.0f / static_cast<float>(added)));
                        if (agree > kEpsilon) {
                            const auto t = std::min(agree, 1.0f) / static_cast<float>(added);
                            move0 = Scale(add0, t);
                            move1 = Scale(add1, t);
                        }
                    }
                    friction = nearest <= range && range > 0.0f
                                   ? 1.0f - std::clamp(nearest / range, 0.0f, 1.0f)
                                   : -1.0f;
                    return added > 0;
                };
                for (uint32_t slot = 0; slot < count && edge_mode; ++slot) {
                    if (!live(slot) || !f.Has(slot, kLinked)) {
                        continue;
                    }
                    const auto head_slot_of = head_slot(slot);
                    const auto e0 = get(head_of(slot));
                    const auto r1 = f.At(kHit, slot);
                    const auto r0 = head_slot_of == kPinned ? r1 : f.At(kHit, head_slot_of);
                    Vec3 move0, move1, normals{}, surface{};
                    float friction;
                    if (edge(slot, e0, f.Get(kX, slot), r0, r1, move0, move1, friction, normals,
                             surface)) {
                        pushed(head_slot_of, move0);
                        pushed(slot, move1);
                    }
                    if (friction >= 0.0f && Dot(normals, normals) > 1e-6f) {
                        const auto normal = Normalize(normals, Vec3{});
                        rubbed(head_slot_of, friction, normal, surface);
                        rubbed(slot, friction, normal, surface);
                    }
                }
                for (const auto& link : plan.links) {
                    const bool has_c = link.c != kPinned;
                    if (!edge_mode || !live(link.a) || !live(link.b) || (has_c && !live(link.c))) {
                        continue;
                    }
                    const auto end = has_c ? Lerp(f.Get(kX, link.b), f.Get(kX, link.c), link.share)
                                           : f.Get(kX, link.b);
                    Vec3 move0, move1, normals{}, surface{};
                    float friction;
                    if (edge(link.a, f.Get(kX, link.a), end, f.At(kHit, link.a), f.At(kHit, link.b),
                             move0, move1, friction, normals, surface)) {
                        pushed(link.a, move0);
                        pushed(link.b, has_c ? Scale(move1, 1.0f - link.share) : move1);
                        if (has_c) {
                            pushed(link.c, Scale(move1, link.share));
                        }
                    }
                    if (friction >= 0.0f && Dot(normals, normals) > 1e-6f) {
                        const auto normal = Normalize(normals, Vec3{});
                        rubbed(link.a, friction, normal, surface);
                        rubbed(link.b, friction, normal, surface);
                        if (has_c) {
                            rubbed(link.c, friction, normal, surface);
                        }
                    }
                }
                // The averages, and the friction for the velocity pass.
                for (uint32_t slot = 0; slot < count; ++slot) {
                    const auto edges = f.At(kEdgeCount, slot);
                    if (edges > 0.0f) {
                        const auto move = Scale(f.Get(kEdgeSum, slot), 1.0f / edges);
                        f.Set(kX, slot, Add(f.Get(kX, slot), move));
                        mark(slot, Normalize(move, Vec3{}), SpringStats::kNone);
                    }
                    const auto friction = f.At(kEdgeFriction, slot);
                    const auto normal = f.Get(kEdgeNormal, slot);
                    if (friction > 0.0f && Dot(normal, normal) > 1e-6f) {
                        f.At(kFriction, slot) = std::max(f.At(kFriction, slot), friction);
                        f.Set(kFrictionSum, slot,
                              Add(f.Get(kFrictionSum, slot), Normalize(normal, Vec3{})));
                        f.Set(kSurfaceVelocity, slot, f.Get(kEdgeSurface, slot));
                    }
                }
            };
            WithLanes([&]<typename L>() {
                L::Collide(f, fixed, plan.island_colliders, island.near, sweep_from, sweep_to,
                           front_share, ease, rings, !magica_contacts,
                           !magica_contacts && !edge_mode, collide_entry, collide_backstop);
                if (!edge_mode) {
                    L::LinkEdges(f, plan.links, plan.island_links, island.near, sweep_from,
                                 sweep_to, link_edge);
                }
            });
            if (magica_contacts || edge_mode) {
                magica_collide();
            }
            // The blocks near the island (near_blocks), each particle out of
            // those it reaches (kBoxMask) through the nearest face its head or
            // its place at the substep's start is outside of: the lanes test,
            // a push here moves the particle and makes a contact as a
            // collider's.
            if (near_blocks != 0) {
                const auto push_block = [&](uint32_t slot, uint32_t block, const Vec3& normal,
                                            float depth) {
                    f.Set(kX, slot, Add(f.Get(kX, slot), Scale(normal, depth)));
                    touch(kPinned, slot, 1.0f, normal, Vec3{}, SpringStats::kBox | block, false);
                };
                WithLanes([&]<typename L>() {
                    L::Blocks(f, fixed, plan.island_colliders, blocks, near_blocks, push_block);
                });
            }
            reorder(0);
            // A cloth piece's distance constraint again after the collisions
            // (Magica Cloth: it undoes their disturbance and prevents
            // flipping), then its motion: the front backstop.
            solve_links();
            clock.Switch(SpringProfile::kIslandChain);
            for (uint32_t slot = 0; slot < count; ++slot) {
                if (live(slot) && f.At(kInverseMass, slot) > 0.0f && fixed[slot].piece) {
                    length_of(slot);
                }
            }
            clock.Switch(SpringProfile::kIslandCollide);
            for (uint32_t slot = 0; slot < count; ++slot) {
                if (live(slot) && f.At(kInverseMass, slot) > 0.0f && fixed[slot].piece &&
                    f.At(kFront, slot) > 0.0f) {
                    hold_front(slot);
                }
            }
            phase(1);
            clock.Switch(SpringProfile::kIslandContacts);
            // Contacts between segments, toward the side the animated pose has
            // them on: both pushed apart at once by their inverse masses, or
            // of two layers the higher one's alone, out along the lower one's
            // outward direction. A contact holds within the pair band. The
            // lanes find the pairs within reach; a contact steps here.
            const auto pair_contact = [&](uint32_t position) {
                const auto k = island.candidates[position];
                const auto& pair = plan.pairs[k];
                const auto a_spot = head_of(pair.a);
                const auto b_spot = head_of(pair.b);
                const auto a_head = get(a_spot);
                const auto b_head = get(b_spot);
                const auto a_x = f.Get(kX, pair.a);
                const auto b_x = f.Get(kX, pair.b);
                const auto shares = ClosestBetweenSegments(a_head, a_x, b_head, b_x);
                const auto offset = Sub(Lerp(a_head, a_x, shares.p), Lerp(b_head, b_x, shares.q));
                const auto distance = Length(offset);
                const bool held_contact = island.active[k] != 0;
                island.active[k] = 0;
                if (distance >= pair.distance &&
                    !(held_contact && distance < pair.distance + band)) {
                    return;
                }
                if (pair.order != 0) {
                    const bool a_outer = pair.order > 0;
                    const auto outer_slot = a_outer ? pair.a : pair.b;
                    const auto inner_slot = a_outer ? pair.b : pair.a;
                    const auto outer_spot = a_outer ? a_spot : b_spot;
                    const auto s = a_outer ? shares.p : shares.q;
                    const auto t = a_outer ? shares.q : shares.p;
                    // The outer point's offset from the inner one along and
                    // across the inner outward direction: out to where the
                    // across part leaves the pair's distance (at most twice
                    // that from within it).
                    const auto normal = f.Get(kOutward, inner_slot);
                    const auto apart = a_outer ? offset : Scale(offset, -1.0f);
                    const auto along = Dot(apart, normal);
                    const auto across = Sub(apart, Scale(normal, along));
                    const auto room = pair.distance * pair.distance - Dot(across, across);
                    const auto depth = room > 0.0f ? std::sqrt(room) - along : 0.0f;
                    const auto o0 = head_mass(outer_slot);
                    const auto o1 = f.At(kInverseMass, outer_slot);
                    const auto total = o0 * (1.0f - s) * (1.0f - s) + o1 * s * s;
                    if (!(total > 0.0f)) {
                        return;
                    }
                    const bool resting = !(depth > 0.0f);
                    if (!resting) {
                        const auto lambda = depth / std::max(total, kIslandMinLever);
                        put(outer_spot,
                            Add(get(outer_spot), Scale(normal, o0 * (1.0f - s) * lambda)));
                        f.Set(kX, outer_slot,
                              Add(f.Get(kX, outer_slot), Scale(normal, o1 * s * lambda)));
                    }
                    island.contacts.push_back({.a0 = head_slot(outer_slot),
                                               .a1 = outer_slot,
                                               .b0 = head_slot(inner_slot),
                                               .b1 = inner_slot,
                                               .s = s,
                                               .t = t,
                                               .normal = normal,
                                               .surface = {},
                                               .pair = true,
                                               .one_sided = true,
                                               .resting = resting});
                    island.contact_keys.push_back(position);
                    mark(outer_slot, normal, SpringStats::kIsland | fixed[inner_slot].joint);
                    island.active[k] = 1;
                    return;
                }
                const auto a_aimed = reference(pair.a);
                const auto b_aimed = reference(pair.b);
                const bool resting = distance >= pair.distance;
                if (resting && !(distance > kEpsilon)) {
                    return;
                }
                // kFixPairStartNormals: apart along the segments' separation
                // at the substep's start, each keeping its own side.
                Vec3 start_normal{};
                bool started = false;
                if ((fixes & kFixPairStartNormals) != 0) {
                    const auto start_head = [&](uint32_t slot) {
                        return pinned(slot) ? f.Get(kHead, slot) : f.Get(kStart, fixed[slot].parent);
                    };
                    const auto a_start_head = start_head(pair.a);
                    const auto b_start_head = start_head(pair.b);
                    const auto a_start = f.Get(kStart, pair.a);
                    const auto b_start = f.Get(kStart, pair.b);
                    const auto start = ClosestBetweenSegments(a_start_head, a_start, b_start_head, b_start);
                    const auto apart = Sub(Lerp(a_start_head, a_start, start.p),
                                           Lerp(b_start_head, b_start, start.q));
                    const auto length = Length(apart);
                    if (length > kEpsilon) {
                        start_normal = Scale(apart, 1.0f / length);
                        started = true;
                    }
                }
                const auto normal =
                    started   ? start_normal
                    : resting ? Scale(offset, 1.0f / distance)
                              : PushNormal(offset,
                                           Sub(Lerp(a_head, a_aimed, shares.p),
                                               Lerp(b_head, b_aimed, shares.q)),
                                           Normalize(Sub(a_aimed, b_aimed), Vec3{0.0f, 0.0f, 1.0f}));
                const auto depth = pair.distance - Dot(offset, normal);
                const auto s = shares.p;
                const auto t = shares.q;
                const auto a0 = head_mass(pair.a);
                const auto a1 = f.At(kInverseMass, pair.a);
                const auto b0 = head_mass(pair.b);
                const auto b1 = f.At(kInverseMass, pair.b);
                const auto total = a0 * (1.0f - s) * (1.0f - s) + a1 * s * s +
                                   b0 * (1.0f - t) * (1.0f - t) + b1 * t * t;
                if (!(total > 0.0f) || (!resting && !(depth > 0.0f))) {
                    return;
                }
                if (!resting) {
                    const auto lambda = depth / std::max(total, kIslandMinLever);
                    put(a_spot, Add(get(a_spot), Scale(normal, a0 * (1.0f - s) * lambda)));
                    f.Set(kX, pair.a, Add(f.Get(kX, pair.a), Scale(normal, a1 * s * lambda)));
                    put(b_spot, Sub(get(b_spot), Scale(normal, b0 * (1.0f - t) * lambda)));
                    f.Set(kX, pair.b, Sub(f.Get(kX, pair.b), Scale(normal, b1 * t * lambda)));
                }
                island.contacts.push_back({.a0 = head_slot(pair.a),
                                           .a1 = pair.a,
                                           .b0 = head_slot(pair.b),
                                           .b1 = pair.b,
                                           .s = s,
                                           .t = t,
                                           .normal = normal,
                                           .surface = {},
                                           .pair = true,
                                           .one_sided = false,
                                           .resting = resting});
                island.contact_keys.push_back(position);
                mark(pair.a, normal, SpringStats::kIsland | fixed[pair.b].joint);
                mark(pair.b, Scale(normal, -1.0f), SpringStats::kIsland | fixed[pair.a].joint);
                island.active[k] = 1;
            };
            const auto pair_contacts = island.contacts.size();
            WithLanes([&]<typename L>() {
                L::Pairs(f, plan.pairs, fixed, island.candidates, island.active,
                         island.candidate_batches, pair_contact);
            });
            reorder(pair_contacts);
            if (stats != nullptr) {
                stats->island_contacts += island.contacts.size();
            }
            phase(2);
            clock.Switch(SpringProfile::kIslandVelocity);
            // Magica Cloth's post step (SimulationManagerNormal.cs): static
            // friction takes the stick's share of the slide over the surface
            // back from the position and its velocity reference alike; the
            // velocity is measured from the reference; dynamic friction slows
            // it relative to the surface; the contact's friction fades; a
            // cloth piece's speed limit relative to the body.
            for (uint32_t slot = 0; slot < count; ++slot) {
                if (!live(slot) || f.At(kInverseMass, slot) == 0.0f) {
                    continue;
                }
                auto x = f.Get(kX, slot);
                f.At(kPush, slot) =
                    std::max(f.At(kPush, slot), Length(Sub(x, f.Get(kBeforeContacts, slot))));
                const auto friction_sum = f.Get(kFrictionSum, slot);
                if (Dot(friction_sum, friction_sum) > 1e-8f) {
                    f.Set(kFrictionNormal, slot, Normalize(friction_sum, Vec3{}));
                }
                const auto normal = f.Get(kFrictionNormal, slot);
                const auto contact_friction = f.At(kFriction, slot);
                const bool contact = contact_friction > 1e-8f && Dot(normal, normal) > 1e-8f;
                const auto surface_velocity = f.Get(kSurfaceVelocity, slot);
                auto velocity_from = f.Get(kVelocityFrom, slot);
                auto stick = f.At(kStick, slot);
                // A Magica Cloth 2 team's own friction (static and dynamic)
                // and particle speed limit (0: none).
                const auto* team =
                    fixed[slot].team != 0 ? &springs.teams[fixed[slot].team - 1] : nullptr;
                const auto static_speed = team != nullptr ? team->friction : kStaticFrictionSpeed;
                const auto dynamic_friction = team != nullptr ? team->friction : kDynamicFriction;
                const auto speed_limit =
                    team != nullptr ? team->particle_speed_limit : kParticleSpeedLimit;
                if (contact) {
                    const auto slid = Sub(Sub(x, f.Get(kStart, slot)),
                                          Scale(surface_velocity, substep_seconds));
                    const auto along = Sub(slid, Scale(normal, Dot(slid, normal)));
                    const auto speed = Length(along) / substep_seconds;
                    stick = speed < static_speed
                                ? std::min(1.0f, stick + kStickBuild * friction_steps)
                                : std::max(0.0f, stick - std::max((speed - static_speed) /
                                                                      kStickSlideSpeed,
                                                                  kStickDrop) *
                                                             friction_steps);
                    const auto back = Scale(along, stick);
                    x = Sub(x, back);
                    velocity_from = Sub(velocity_from, back);
                } else {
                    stick = std::max(0.0f, stick - kStickDrop * friction_steps);
                }
                auto velocity = Scale(Sub(x, velocity_from), 1.0f / substep_seconds);
                if (contact) {
                    const auto relative = Sub(velocity, surface_velocity);
                    const auto speed = Length(relative);
                    if (speed > kEpsilon) {
                        const auto toward = 0.5f + 0.5f * Dot(normal, relative) / speed;
                        const auto kept_speed = std::pow(
                            1.0f - (1.0f - toward * toward) *
                                       std::min(contact_friction * dynamic_friction, 1.0f),
                            friction_steps);
                        velocity = Add(surface_velocity, Scale(relative, kept_speed));
                    }
                }
                f.At(kFriction, slot) = contact_friction * friction_kept;
                if (fixed[slot].piece && speed_limit > 0.0f) {
                    const auto body = spring_centers_[joints[fixed[slot].joint].chain].active
                                          ? Vec3{}
                                          : velocity_estimate;
                    const auto moving = Add(velocity, body);
                    const auto speed = Length(moving);
                    if (speed > speed_limit) {
                        velocity = Sub(Scale(moving, speed_limit / speed), body);
                    }
                }
                f.Set(kX, slot, x);
                f.Set(kVelocityFrom, slot, velocity_from);
                f.At(kStick, slot) = stick;
                f.Set(kVelocity, slot, velocity);
            }
            // Contacts keep no normal velocity relative to what they touched
            // (a receding collider is not followed; a held contact only stops
            // approaching) and lose friction of their slide, but for a cloth
            // piece's tail on a collider (Magica Cloth's friction instead): a
            // push-out never turns into a bounce.
            for (const auto& contact : island.contacts) {
                const auto s = contact.s;
                const auto t = contact.t;
                const bool both = contact.pair && !contact.one_sided;
                const auto a0 = mass_of(contact.a0);
                const auto a1 = mass_of(contact.a1);
                const auto b0 = both ? mass_of(contact.b0) : 0.0f;
                const auto b1 = both ? mass_of(contact.b1) : 0.0f;
                const auto total = a0 * (1.0f - s) * (1.0f - s) + a1 * s * s +
                                   b0 * (1.0f - t) * (1.0f - t) + b1 * t * t;
                if (!(total > 0.0f)) {
                    continue;
                }
                const auto other =
                    contact.pair ? Add(Scale(velocity_of(contact.b0), 1.0f - t),
                                       Scale(velocity_of(contact.b1), t))
                                 : contact.surface;
                const auto relative =
                    Sub(Add(Scale(velocity_of(contact.a0), 1.0f - s),
                            Scale(velocity_of(contact.a1), s)),
                        other);
                const auto normal_speed = Dot(relative, contact.normal);
                const auto slide = Sub(relative, Scale(contact.normal, normal_speed));
                const auto kept_speed =
                    contact.resting ? std::max(normal_speed, 0.0f)
                    : both          ? 0.0f
                                    : std::max(0.0f, -Dot(other, contact.normal));
                const auto stop = Scale(contact.normal, kept_speed - normal_speed);
                const auto lever = 1.0f / std::max(total, kIslandMinLever);
                const auto rubbed = Scale(Sub(stop, Scale(slide, friction)), lever);
                const auto held_stop = Scale(stop, lever);
                const auto impulse = [&](uint32_t slot) -> const Vec3& {
                    return !contact.pair && fixed[slot].piece ? held_stop : rubbed;
                };
                if (contact.a0 != kPinned) {
                    f.Set(kVelocity, contact.a0,
                          Add(f.Get(kVelocity, contact.a0),
                              Scale(impulse(contact.a0), a0 * (1.0f - s))));
                }
                f.Set(kVelocity, contact.a1,
                      Add(f.Get(kVelocity, contact.a1), Scale(impulse(contact.a1), a1 * s)));
                if (both) {
                    if (contact.b0 != kPinned) {
                        f.Set(kVelocity, contact.b0,
                              Sub(f.Get(kVelocity, contact.b0), Scale(rubbed, b0 * (1.0f - t))));
                    }
                    f.Set(kVelocity, contact.b1,
                          Sub(f.Get(kVelocity, contact.b1), Scale(rubbed, b1 * t)));
                }
            }
            phase(3);
        }
        clock.Switch(SpringProfile::kIslandWriteBack);
        // What the final projections left inside a capsule's pose at this
        // step; the colliders' poses for the next step's sweep.
        if (stats != nullptr) {
            for (uint32_t slot = 0; slot < count; ++slot) {
                if (!live(slot) || f.At(kInverseMass, slot) == 0.0f) {
                    continue;
                }
                const auto hit = f.At(kHit, slot);
                const auto x = f.Get(kX, slot);
                auto deepest = 0.0f;
                const auto near_first = f.Word(kNearFirst, slot);
                for (auto k = near_first; k < near_first + f.Word(kNearCount, slot); ++k) {
                    const auto& near = island.near[k];
                    if (near.type == bake::SpringColliderType::kOutside) {
                        deepest = std::max(
                            deepest,
                            near.radius + hit -
                                Length(Sub(x, ClosestOnSegment(x, near.head, near.tail))));
                    }
                }
                stats->island_residual = std::max(stats->island_residual, deepest);
                if (deepest > kResidualDepth) {
                    ++stats->island_residual_tails;
                }
            }
        }
        for (const auto collider : plan.colliders) {
            island.ends_old[collider] = island.ends[collider];
            island.ends_seen[collider] = 1;
        }

        // The tails turn the bones, parents first, each at its bone's length
        // from where the bone above left its head; the contacts the tail
        // touched hold into the next step.
        for (uint32_t slot = 0; slot < count; ++slot) {
            if (!live(slot)) {
                continue;
            }
            for (uint32_t k = 0; k < kKeptContacts; ++k) {
                f.Word(kKept + k, slot) = SpringStats::kNone;
            }
            uint32_t kept_count = 0;
            const auto near_first = f.Word(kNearFirst, slot);
            for (auto k = near_first;
                 k < near_first + f.Word(kNearCount, slot) && kept_count < kKeptContacts; ++k) {
                if (island.near[k].active) {
                    f.Word(kKept + kept_count++, slot) = island.near[k].index;
                }
            }
            if (f.Has(slot, kBackstopActive) && kept_count < kKeptContacts) {
                f.Word(kKept + kept_count, slot) =
                    SpringStats::kBackstop | (joints[fixed[slot].joint].backstop - 1);
            }
            if (f.Has(slot, kHeld)) {
                continue;  // HOLD: placed once per extraction
            }
            const auto index = fixed[slot].joint;
            auto& tail = spring_tails_[index];
            Animated animated;
            if (!animate(joints[index], animated)) {
                continue;
            }
            if (fixed[slot].pivot != kPinned) {
                // A pivot particle (Magica Cloth 2 writes positions): the
                // joint's bones move so its pivot is the particle, before its
                // tail particle turns it.
                const auto pivot = f.Get(kX, slot);
                if (!IsFinite(pivot)) {
                    return false;
                }
                const auto moved = Sub(pivot, animated.head);
                for (auto bone = joints[index].bone; bone < bones[joints[index].bone].subtree_end;
                     ++bone) {
                    if (bone_visited_[bone] == 0) {
                        continue;
                    }
                    auto& pose = bone_poses_[bone].pose;
                    pose[3][0] += moved[0];
                    pose[3][1] += moved[1];
                    pose[3][2] += moved[2];
                }
                continue;
            }
            const auto next = Add(
                animated.head,
                Scale(Normalize(Sub(f.Get(kX, slot), animated.head), animated.direction),
                      animated.length));
            if (stats != nullptr) {
                RecordSpringStep(*stats, index, f.Has(slot, kTouched),
                                 Normalize(f.Get(kContactNormal, slot), animated.direction),
                                 f.Word(kContactCollider, slot), f.At(kPush, slot),
                                 Length(Sub(next, tail.current)) / step);
            }
            tail.previous = Sub(next, Scale(f.Get(kVelocity, slot), kFixedStepSeconds));
            tail.current = next;
            if (!IsFinite(tail.current) || !IsFinite(tail.previous)) {
                return false;
            }
            aim(joints[index], animated, next);
            f.Set(kX, slot, next);
        }
        return true;
    };
    const bool linking = !plan.link_order.empty();
    const bool islanding = spring_island_.count != 0;
    // The island integrates each extraction's own time, with no remainder
    // carried, in as many equal steps as its time holds fixed steps
    // (rounded, at least one; kMaxStepSeconds caps a hitch's): drawn at its
    // latest step, it shows the body where the extraction does. With carried
    // remainders, 65-70 fps took one or two fixed steps per extraction and
    // the hems fell back a step's body travel on every one-step frame. Magica
    // Cloth 2 teams step at Magica's 90 Hz, at most kMagicaMaxSteps a frame:
    // a longer frame's rest is dropped (its motion carried, see team_motion).
    const auto island_seconds = plan.island_teams ? kMagicaStepSeconds : kFixedStepSeconds;
    const auto due_steps =
        islanding && !frozen && dt > 0.0f
            ? std::max(1, static_cast<int>(std::lround(dt / island_seconds)))
            : 0;
    const auto island_steps = plan.island_teams ? std::min(due_steps, kMagicaMaxSteps) : due_steps;
    const auto island_step = island_steps == 0          ? 0.0f
                             : island_steps < due_steps ? kMagicaStepSeconds
                                                        : dt / static_cast<float>(island_steps);
    // The default springs' steps fall at shares (k + 1) / steps and the
    // island's at (k + 1) / island_steps of the way from the previous
    // extraction to this one: one pass per share, both forms where theirs
    // coincide.
    const auto passes = steps > 0 && island_steps > 0
                            ? steps + island_steps - std::gcd(steps, island_steps)
                            : steps + island_steps;
    const bool blend = !reset && passes > 1 &&
                       spring_previous_poses_.size() == bone_poses_.size() &&
                       spring_previous_visited_.size() == bone_visited_.size();
    // Only the bones a step reads are blended and restored (the rest is
    // restored once after the steps): the same result for a fraction of the
    // bones (Pelica: 69 of 294).
    int stepped = 0;
    int island_stepped = 0;
    for (int pass = 0; pass < passes; ++pass) {
        const auto next = int64_t{stepped + 1} * island_steps;
        const auto island_next = int64_t{island_stepped + 1} * steps;
        const bool default_due =
            stepped < steps && (island_stepped == island_steps || next <= island_next);
        const bool island_due =
            island_stepped < island_steps && (stepped == steps || island_next <= next);
        clock.Switch(SpringProfile::kPrepare);
        if (blend) {
            const auto share =
                default_due ? static_cast<float>(stepped + 1) / static_cast<float>(steps)
                            : static_cast<float>(island_stepped + 1) /
                                  static_cast<float>(island_steps);
            for (const auto bone : plan.read_bones) {
                bone_poses_[bone] = spring_animated_poses_[bone];
                if (bone_visited_[bone] == 0 ||
                    spring_previous_visited_[bone] == 0) {
                    continue;
                }
                const auto& pivot = bones[bone].pivot;
                BlendPose(spring_previous_poses_[bone].pose,
                          spring_animated_poses_[bone].pose,
                          {pivot[0] * kModelUnit, pivot[1] * kModelUnit,
                           pivot[2] * kModelUnit},
                          share, bone_poses_[bone].pose);
            }
        } else if (pass > 0) {
            for (const auto bone : plan.read_bones) {
                bone_poses_[bone] = spring_animated_poses_[bone];
            }
        }
        // Chains with a center: the center bone's motion over this step
        // carries their tails, so only motion relative to it swings them.
        for (size_t chain = 0; chain < spring_centers_.size(); ++chain) {
            auto& center = spring_centers_[chain];
            center.moved = false;
            center.active = false;
            const auto center_bone = springs.chain_centers[chain];
            if (center_bone == 0) {
                continue;
            }
            auto& now = bone_poses_[center_bone - 1].pose;
            if (bone_visited_[center_bone - 1] == 0) {
                center.valid = false;
                continue;
            }
            if (center.valid) {
                mat4 inverse;
                glm_mat4_inv(center.pose, inverse);
                glm_mat4_mul(now, inverse, center.delta);
                center.moved = true;
            }
            glm_mat4_copy(now, center.pose);
            center.valid = center.active = true;
        }
        for (size_t index = 0; index < joints.size(); ++index) {
            auto& center = spring_centers_[joints[index].chain];
            auto& tail = spring_tails_[index];
            if (center.moved && tail.live) {
                tail.current = TransformPoint(center.delta, tail.current);
                tail.previous = TransformPoint(center.delta, tail.previous);
            }
        }
        if (default_due) {
            step_change = stepped == 0 ? velocity_change : Vec3{};
        }
        for (size_t index = 0; default_due && index < joints.size(); ++index) {
            if (islanding && plan.member[index] != 0) {
                continue;  // stepped with the island, below
            }
            if (linking && plan.linked[index] != 0) {
                if (index == plan.link_first && !step_linked()) {
                    restart();
                    return;
                }
                continue;
            }
            if (spring_tails_[index].holding && held(index)) {
                continue;  // HOLD: placed once per extraction, below
            }
            clock.Switch(SpringProfile::kAnimate);
            Animated animated;
            if (!begin(index, animated)) {
                continue;
            }
            auto target = animated;
            sync(joints[index], target);
            if (!integrate(index, target)) {
                restart();
                return;
            }
            aim(joints[index], animated, spring_tails_[index].current);
        }
        if (!default_due && island_due && plan.island_follows) {
            // An island step between the default springs' steps: their bones
            // as their latest steps left them.
            clock.Switch(SpringProfile::kAnimate);
            for (size_t index = 0; index < joints.size(); ++index) {
                Animated animated;
                if (plan.member[index] == 0 &&
                    !(spring_tails_[index].holding && held(index)) && begin(index, animated)) {
                    aim(joints[index], animated, spring_tails_[index].current);
                }
            }
        }
        if (island_due) {
            step_change = island_stepped == 0 ? island_velocity_change : Vec3{};
            const auto start = stats != nullptr ? std::chrono::steady_clock::now()
                                                : std::chrono::steady_clock::time_point{};
            const bool finite = step_island(island_step);
            limits_part = SpringProfile::kLimits;
            if (stats != nullptr) {
                stats->island_seconds += std::chrono::duration<double>(
                                             std::chrono::steady_clock::now() - start)
                                             .count();
            }
            if (!finite) {
                restart();
                return;
            }
        }
        // Colliders on simulated bones as this step left them, for the next.
        clock.Switch(SpringProfile::kWriteBack);
        for (size_t index = 0; index < colliders.size(); ++index) {
            auto& ends = spring_collider_ends_[index];
            if (!ends.moving) {
                continue;
            }
            const auto& collider = colliders[index];
            const auto previously_valid = ends.valid;
            ends.valid = bone_visited_[collider.bone] != 0;
            if (ends.valid) {
                const auto& pose = bone_poses_[collider.bone].pose;
                const auto head = TransformPoint(pose, collider.head);
                const auto tail = TransformPoint(pose, collider.tail);
                ends.head_step = previously_valid ? Sub(head, ends.head) : Vec3{};
                ends.tail_step = previously_valid ? Sub(tail, ends.tail) : Vec3{};
                ends.head = head;
                ends.tail = tail;
            }
        }
        if (stats != nullptr) {
            ++stats->steps;
        }
        if (spring_profile_ != nullptr) {
            ++spring_profile_->steps;
        }
        // The tails this step moved, as it left them (see SpringTail::stepped).
        for (size_t index = 0; index < joints.size(); ++index) {
            auto& tail = spring_tails_[index];
            const bool member = islanding && plan.member[index] != 0;
            if (tail.live && !(tail.holding && held(index)) && (member ? island_due : default_due)) {
                tail.stepped_before = tail.stepped;
                tail.stepped = tail.current;
            }
        }
        stepped += default_due ? 1 : 0;
        island_stepped += island_due ? 1 : 0;
    }
    clock.Switch(SpringProfile::kPrepare);
    if (steps > 0) {
        velocity_change = {};
    }
    if (island_steps > 0 || !islanding) {
        island_velocity_change = {};
    }
    if (passes > 0) {
        std::copy(spring_animated_poses_.begin(), spring_animated_poses_.end(),
                  bone_poses_.begin());
    }

    // Draw between the last two steps, by the share of a step not yet
    // integrated. Linked and island joints draw their latest step: it holds
    // the links and contacts and was taken against the current pose, while
    // previous is only a velocity reference and the step before lags the
    // body. A step coarser than the full rate (a crowd tier's) draws every
    // tail between its last two steps each as it stood in the body's frame
    // then (SpringTail::stepped): moved with the world, a 30 Hz tier showed
    // the tails a whole step behind a walking body, and linked tails at their
    // latest step fell back by the body's travel on each frame without a step
    // and caught up on the next (Feys walking at 60 fps, mean rms second
    // difference of the tails 19.2 mm, now 1.0; the island 2.7).
    const auto alpha =
        std::clamp(spring_accumulator_ / step_seconds, 0.0f, 1.0f);
    const bool coarse = step_seconds > kFixedStepSeconds;
    // A held tail goes on at the body's speed (world-fixed points drift this
    // far per step): left at rest in the world, a walking body would leave it
    // behind on its first free step.
    const auto held_drift = Scale(velocity_estimate, step_seconds);
    // Tier blend (SetSpringTier, and going on after every chain held): the
    // drawn tails go from where the previous extraction drew them, carried by
    // their joints' bones like held tails, to where the new form puts them,
    // over kTierBlendSeconds.
    const bool capture = spring_blend_start_;
    spring_blend_start_ = false;
    if (capture) {
        spring_blend_left_ = kTierBlendSeconds;
    }
    const bool blending = spring_blend_left_ > 0.0f;
    float blend_share = 1.0f;
    if (blending) {
        const auto t = 1.0f - spring_blend_left_ / kTierBlendSeconds;
        blend_share = t * t * (3.0f - 2.0f * t);
        spring_blend_left_ = std::max(spring_blend_left_ - dt, 0.0f);
    }
    clock.Switch(SpringProfile::kDraw);
    bool all_holding = true;
    for (size_t index = 0; index < joints.size(); ++index) {
        Animated animated;
        auto& tail = spring_tails_[index];
        if (!begin(index, animated)) {
            tail.holding = false;
            tail.drawn_valid = false;
            continue;
        }
        auto target = coarse ? Lerp(tail.stepped_before, tail.stepped, alpha)
                      : (linking && plan.linked[index] != 0) ||
                              (islanding && plan.member[index] != 0)
                          ? tail.current
                          : Add(tail.previous,
                                Scale(Sub(tail.current, tail.previous), alpha));
        // The joint bone's frame as the bones above it leave it, which blends
        // and holds keep tails in.
        auto& pose = bone_poses_[joints[index].bone].pose;
        if (blending) {
            if (capture) {
                tail.blending = tail.drawn_valid;
                tail.blend = tail.drawn;
            }
            if (tail.blending) {
                target = Lerp(TransformPoint(pose, tail.blend), target, blend_share);
            }
        }
        if (tail.holding && held(index)) {
            target = TransformPoint(pose, tail.held);
            tail.current = tail.stepped = tail.stepped_before = target;
            tail.previous = Add(target, held_drift);
            tail.drawn = tail.held;
        } else {
            mat4 frame_pose;
            mat4 inverse;
            glm_mat4_copy(pose, frame_pose);
            glm_mat4_inv(frame_pose, inverse);
            tail.drawn = TransformPoint(inverse, target);
            // HOLD keeps the tail in the joint's animated frame: entered at
            // the drawn position, so neither entering nor leaving moves it;
            // leaving starts the integration where it was held, at the
            // body's speed.
            tail.holding = held(index);
            if (tail.holding) {
                tail.held = tail.drawn;
                tail.current = tail.stepped = tail.stepped_before = target;
                tail.previous = Add(target, held_drift);
            }
        }
        all_holding = all_holding && tail.holding;
        aim(joints[index], animated, target);
        tail.drawn_valid = true;
    }
    spring_frozen_ = all_holding;
    // This extraction's animated poses start the next one's blend.
    std::swap(spring_previous_poses_, spring_animated_poses_);
    spring_previous_visited_.assign(bone_visited_.begin(), bone_visited_.end());
}
}  // namespace ysm::gfx::renderer
