#pragma once
#include <optional>
#include <ylt/struct_pb.hpp>

namespace ysm::proto::asset::model::data {

struct CubeLegacy : public iguana::base_impl<CubeLegacy>  {
	CubeLegacy() = default;
	CubeLegacy(uint32_t a, std::vector<float> b, std::vector<uint32_t> c, std::vector<float> d, std::vector<uint32_t> e, std::vector<float> f) : faceCount(a), pos(std::move(b)), pos_indices(std::move(c)), uv(std::move(d)), uv_indices(std::move(e)), normal(std::move(f)) {}
	uint32_t faceCount = 0;
	std::vector<float>pos;
	std::vector<uint32_t>pos_indices;
	std::vector<float>uv;
	std::vector<uint32_t>uv_indices;
	std::vector<float>normal;
};
YLT_REFL(CubeLegacy, faceCount, pos, pos_indices, uv, uv_indices, normal);

struct Cubes : public iguana::base_impl<Cubes>  {
	Cubes() = default;
	Cubes(std::vector<CubeLegacy>a) : cubes_legacy(std::move(a)) {}
	std::vector<CubeLegacy>cubes_legacy;
};
YLT_REFL(Cubes, cubes_legacy);

struct Bone : public iguana::base_impl<Bone>  {
	Bone() = default;
	Bone(std::string a, std::optional<std::string> b, std::vector<float> c, std::vector<float> d, std::optional<bool> e, std::optional<uint32_t> f) : name(std::move(a)), parent(std::move(b)), pivot(std::move(c)), rotate(std::move(d)), debug(e), cubeCount(f) {}
	std::string name;
	std::optional<std::string> parent;
	std::vector<float>pivot;
	std::vector<float>rotate;
	std::optional<bool> debug;
	std::optional<uint32_t> cubeCount;
};
YLT_REFL(Bone, name, parent, pivot, rotate, debug, cubeCount);

struct GeoProperties : public iguana::base_impl<GeoProperties>  {
	GeoProperties() = default;
	GeoProperties(float a, float b) : texture_height(a), texture_width(b) {}
	float texture_height = 0;
	float texture_width = 0;
};
YLT_REFL(GeoProperties, texture_height, texture_width);

// Sparse rest-position offsets weighted by a driver bone's animation.
struct MorphTarget : public iguana::base_impl<MorphTarget>  {
	MorphTarget() = default;
	MorphTarget(uint32_t a, uint32_t b, std::vector<uint32_t> c, std::vector<float> d) : bone(a), driver(b), vertices(std::move(c)), deltas(std::move(d)) {}
	uint32_t bone = 0;
	uint32_t driver = 0;
	std::vector<uint32_t>vertices;
	std::vector<float>deltas;
};
YLT_REFL(MorphTarget, bone, driver, vertices, deltas);

struct SkinnedMesh : public iguana::base_impl<SkinnedMesh>  {
	SkinnedMesh() = default;
	SkinnedMesh(std::vector<float> a, std::vector<float> b, std::vector<float> c, std::vector<uint32_t> d, std::vector<float> e, std::vector<uint32_t> f, std::vector<MorphTarget> g, std::vector<uint32_t> h) : positions(std::move(a)), normals(std::move(b)), uvs(std::move(c)), joints(std::move(d)), weights(std::move(e)), triangles(std::move(f)), morphs(std::move(g)), outline_triangles(std::move(h)) {}
	std::vector<float>positions;
	std::vector<float>normals;
	std::vector<float>uvs;
	std::vector<uint32_t>joints;
	std::vector<float>weights;
	std::vector<uint32_t>triangles;
	std::vector<MorphTarget>morphs;
	// Inverted-hull outline triangles drawn with back-face culling in their own pass.
	std::vector<uint32_t>outline_triangles;
};
YLT_REFL(SkinnedMesh, positions, normals, uvs, joints, weights, triangles, morphs, outline_triangles);

// Spring bone physics. Points are in the zero-rotation model space in model
// units, like SkinnedMesh positions.
struct SpringJoint : public iguana::base_impl<SpringJoint>  {
	SpringJoint() = default;
	SpringJoint(uint32_t a, std::vector<float> b, float c, float d, float e, float f, std::vector<float> g, uint32_t h) : bone(a), tail(std::move(b)), hit_radius(c), stiffness(d), drag(e), gravity_power(f), gravity_dir(std::move(g)), chain(h) {}
	uint32_t bone = 0;
	std::vector<float>tail;
	float hit_radius = 0;
	float stiffness = 0;
	float drag = 0;
	float gravity_power = 0;
	std::vector<float>gravity_dir;
	uint32_t chain = 0;
	// Angle limit (VRMC_springBone_limit): 0 none, 1 cone, 2 hinge, 3 spherical.
	uint32_t limit = 0;
	// Limit space in the zero-rotation model space, quaternion xyzw.
	std::vector<float>limit_rotation;
	float limit_angle = 0;
	float limit_yaw = 0;
	// Anti-clip backstop: SpringBones.body index + 1 (0 none) and how much closer
	// to its axis than the animated pose the tail may come, model units.
	uint32_t backstop = 0;
	float backstop_allowance = 0;
	// Anti-clip leg sync: SpringBones.body index + 1 (0 none) whose bone carries
	// the rest tail; the animated tail moves out by sync_share of the outward part.
	uint32_t sync = 0;
	float sync_share = 0;
	// Cloth island: 1 headwear, 2 cloth; 0 steps the joint on its own. Joints
	// with a group, every joint below them and their links solve together.
	uint32_t cloth_group = 0;
	// Cloth island layer (0 none) and the rest outward direction (xyz, unit,
	// away from the body's axis) the joint's bone carries: a segment of a
	// higher layer stays outside one of a lower layer along that direction.
	uint32_t cloth_layer = 0;
	std::vector<float>cloth_outward;
	// Share of the drag that acts on the tail's velocity relative to the air
	// instead of the body's drift, [0, 1]; 0: the native 0.15. How far a run's
	// wind trails the tail.
	float air_drag = 0;
	// Share of the body's velocity changes (a start, a stop, a turn, a jump or
	// a landing) the tail takes on at once instead of through its inertia,
	// [0, 1]; 0: none, the tail keeps its velocity in the world. Unlike the
	// model's inertia damping (SpringBones.inertia_damping), which carries a
	// share of all travel and turning and so also weakens the run's wind,
	// steady travel stays inertial and trails as before. It takes its share of
	// the motion the inertia limits leave: the two shares multiply.
	float body_carry = 0;
	// Magica Cloth 2 team (SpringBones.teams index + 1, 0 none): the joint is a
	// cloth island particle stepped as that team's BoneCloth (Line). Its
	// gravity_power is then an acceleration (model units per second squared),
	// hit_radius the particle radius, drag the team's damping per 1/60 s.
	uint32_t team = 0;
	// The team's angle restoration per 90 Hz step at the joint's depth
	// (Magica's stiffness curve value x 0.2), [0, 1].
	float restoration = 0;
	// Magica Cloth 2 vertex depth of the joint's tail particle, [0, 1].
	float depth = 0;
	// Head look (SpringBones.look_bone): the share of the look bone's look up
	// (its pitch against look_neck) that the joint's bone does not take in its
	// animated pose, [0, 1]: 0 carried by the head as animated, 1 as if the head
	// had not looked up (the bones below a joint take its share until their own).
	float look_share = 0;
};
YLT_REFL(SpringJoint, bone, tail, hit_radius, stiffness, drag, gravity_power, gravity_dir, chain, limit, limit_rotation, limit_angle, limit_yaw, backstop, backstop_allowance, sync, sync_share, cloth_group, cloth_layer, cloth_outward, air_drag, body_carry, team, restoration, depth, look_share);

struct SpringCollider : public iguana::base_impl<SpringCollider>  {
	SpringCollider() = default;
	SpringCollider(uint32_t a, std::vector<float> b, std::vector<float> c, float d, uint32_t e = 0) : bone(a), head(std::move(b)), tail(std::move(c)), radius(d), type(e) {}
	uint32_t bone = 0;
	std::vector<float>head;
	std::vector<float>tail;
	float radius = 0;
	// 0 keeps tails out, 1 keeps them inside, 2 plane through head, normal toward tail.
	uint32_t type = 0;
	// Radius at tail (a tapered capsule, linear along the axis); 0: radius.
	float tail_radius = 0;
};
YLT_REFL(SpringCollider, bone, head, tail, radius, type, tail_radius);

struct SpringChain : public iguana::base_impl<SpringChain>  {
	SpringChain() = default;
	SpringChain(std::vector<uint32_t> a, uint32_t b = 0) : colliders(std::move(a)), center(b) {}
	std::vector<uint32_t>colliders;
	// GeoModel.bones index + 1 of the bone whose space carries the chain's inertia; 0 for world.
	uint32_t center = 0;
};
YLT_REFL(SpringChain, colliders, center);

// Anti-clip body proxy capsule carried by a bone; radius at head, tail_radius
// at tail, linear in between.
struct BodyCapsule : public iguana::base_impl<BodyCapsule>  {
	BodyCapsule() = default;
	BodyCapsule(uint32_t a, std::vector<float> b, std::vector<float> c, float d, float e) : bone(a), head(std::move(b)), tail(std::move(c)), radius(d), tail_radius(e) {}
	uint32_t bone = 0;
	std::vector<float>head;
	std::vector<float>tail;
	float radius = 0;
	float tail_radius = 0;
};
YLT_REFL(BodyCapsule, bone, head, tail, radius, tail_radius);

// Anti-clip distance limit between two joints' tails (GeoModel.bones indices
// of the joints' bones), rest distance in model units, and how deep points
// along it may come into a collider before they are pushed out.
struct SpringLink : public iguana::base_impl<SpringLink>  {
	SpringLink() = default;
	SpringLink(uint32_t a_, uint32_t b_, float c_, float d = 0) : a(a_), b(b_), rest(c_), allowance(d) {}
	uint32_t a = 0;
	uint32_t b = 0;
	float rest = 0;
	float allowance = 0;
	// Cloth island lateral link to a point between two joints' tails:
	// GeoModel.bones index + 1 of the joint after b (0: b's tail alone) and
	// how far toward its tail the point lies.
	uint32_t c = 0;
	float share = 0;
	// Which solver form keeps the link (SpringBones.default_form): 0 both, 1
	// the cloth island's only (its lateral links), 2 the default springs'
	// only (the links the island replaced).
	uint32_t solver = 0;
};
YLT_REFL(SpringLink, a, b, rest, allowance, c, share, solver);

// Cloth island segment pair that may touch (GeoModel.bones indices of the two
// joints' bones) and how close their bones may come, model units.
struct SpringClothPair : public iguana::base_impl<SpringClothPair>  {
	SpringClothPair() = default;
	SpringClothPair(uint32_t a_, uint32_t b_, float c) : a(a_), b(b_), distance(c) {}
	uint32_t a = 0;
	uint32_t b = 0;
	float distance = 0;
};
YLT_REFL(SpringClothPair, a, b, distance);

// A Magica Cloth 2 team's parameters (SpringJoint.team): the original setup of
// an Endfield character's cloth component.
struct SpringClothTeam : public iguana::base_impl<SpringClothTeam>  {
	SpringClothTeam() = default;
	// Gravity reduction while upright (gravityFalloff) and the angle
	// restoration's (its gravityFalloff), [0, 1].
	float gravity_falloff = 0;
	float restoration_falloff = 0;
	// Share of the angle restoration's moves kept out of the velocity.
	float restoration_attenuation = 0;
	// Angle limit stiffness: how much of the excess one pass takes back.
	float limit_stiffness = 0;
	// Tether: how far (share) a particle may come closer to its root than its
	// base pose has it.
	float tether_compression = 0;
	// Collider friction (static and dynamic), [0, 1].
	float friction = 0;
	// Particle speed limit, model units per second; 0 none.
	float particle_speed_limit = 0;
	// Inertia: the share of the model's motion the particles keep in the world
	// (world inertia), its speed limits beyond which they move with the model
	// (radians / model units per second, 0 none), and the share of the rest
	// a step keeps (local inertia, less depth_inertia (1 - depth^2) of it).
	float world_inertia = 0;
	float turn_limit = 0;
	float move_limit = 0;
	float local_inertia = 0;
	float depth_inertia = 0;
};
YLT_REFL(SpringClothTeam, gravity_falloff, restoration_falloff, restoration_attenuation, limit_stiffness, tether_compression, friction, particle_speed_limit, world_inertia, turn_limit, move_limit, local_inertia, depth_inertia);

struct SpringBones : public iguana::base_impl<SpringBones>  {
	SpringBones() = default;
	SpringBones(std::vector<SpringJoint> a, std::vector<SpringCollider> b, std::vector<SpringChain> c) : joints(std::move(a)), colliders(std::move(b)), chains(std::move(c)) {}
	std::vector<SpringJoint>joints;
	std::vector<SpringCollider>colliders;
	std::vector<SpringChain>chains;
	// Anti-clip body proxy (at most 64 capsules).
	std::vector<BodyCapsule>body;
	// Post-skinning push-out per SkinnedMesh vertex; all empty for none.
	std::vector<float>push_share;
	std::vector<float>push_allowance;
	// Bit c: tested against body[c] (uint64 on the wire; uint32 masks decode
	// the same).
	std::vector<uint64_t>push_capsules;
	// Anti-clip links between joints' tails and their limits: stretch and
	// compression shares of the rest distance, points per link kept out of the
	// chains' colliders.
	std::vector<SpringLink>links;
	float link_stretch = 0;
	float link_compression = 0;
	uint32_t link_points = 0;
	// Soft push-out start per SkinnedMesh vertex, model units; empty for none.
	std::vector<float>push_margin;
	// Inertia limits (anti-clip): per second, the model's turn beyond
	// inertia_turn_limit radians and its travel beyond inertia_move_limit
	// model units, and inertia_damping of the rest, carry the spring tails
	// with the model instead of leaving them behind. 0: no limit, full inertia.
	float inertia_turn_limit = 0;
	float inertia_move_limit = 0;
	float inertia_damping = 0;
	// Time constant (seconds) of the body velocity the springs' drag follows;
	// 0: the original 0.1 s.
	float body_velocity_seconds = 0;
	// Cloth island contacts: the segment pairs that may ever touch.
	std::vector<SpringClothPair>cloth_pairs;
	// Cloth island damping: 0 the plain XPBD step; 1 Magica Cloth 2's
	// velocity attenuation, contact friction and particle speed limit for the
	// cloth pieces (strands lateral links join, headwear aside); 2 that plus
	// Magica Cloth 2 BoneCloth's masses by depth and triangle bending.
	uint32_t cloth_damping = 0;
	// Whether the cloth island's joints may also run as the default springs
	// (links tagged by SpringLink.solver), for characters beyond the crowd
	// tier that keeps the island.
	bool default_form = false;
	// Cloth island softness (humanoid.json "cloth_softness", 0..1): looser
	// lateral links toward 1.
	float cloth_softness = 0;
	// Magica Cloth 2 triangle bending stiffness (0..1, cloth_damping 2).
	float cloth_bend = 0;
	// Magica Cloth 2 teams (SpringJoint.team): a model with teams steps its
	// cloth island as Magica Cloth 2 does, at its 90 Hz, one pass a step.
	std::vector<SpringClothTeam>teams;
	// GeoModel.bones index + 1 of the bone that takes the view's turn (the
	// head), 0 none: joints with a look_share keep that share of its look up
	// against look_neck out of their animated pose; the joints below it keep
	// their side of colliders and backstops.
	uint32_t look_bone = 0;
	// GeoModel.bones index + 1 of the bone the head turns against (the neck);
	// 0: the head's parent.
	uint32_t look_neck = 0;
};
YLT_REFL(SpringBones, joints, colliders, chains, body, push_share, push_allowance, push_capsules, links, link_stretch, link_compression, link_points, push_margin, inertia_turn_limit, inertia_move_limit, inertia_damping, body_velocity_seconds, cloth_pairs, cloth_damping, default_form, cloth_softness, cloth_bend, teams, look_bone, look_neck);

struct GeoModel : public iguana::base_impl<GeoModel>  {
	GeoModel() = default;
	GeoModel(std::vector<Bone>a, GeoProperties b, Cubes c, std::optional<SkinnedMesh> d, std::optional<SpringBones> e) : bones(std::move(a)), properties(b), cubes(std::move(c)), mesh(std::move(d)), springs(std::move(e)) {}
	std::vector<Bone>bones;
	GeoProperties properties;
	Cubes cubes;
	std::optional<SkinnedMesh> mesh;
	std::optional<SpringBones> springs;
};
YLT_REFL(GeoModel, bones, properties, cubes, mesh, springs);

}
