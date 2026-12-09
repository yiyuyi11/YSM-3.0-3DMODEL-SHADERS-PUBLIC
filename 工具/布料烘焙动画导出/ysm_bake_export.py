# -*- coding: utf-8 -*-
"""YSM cloth bake export for Blender 3.6 / 4.x (single file: install as an add-on, or run with --python).

Bakes the motion of cloth bones (skirts, coats, ribbons, hair...) from a Blender action into a YSM animation overlay
in merge mode ("ysm_overlay_mode": "merge"): YSM keeps its own clip (body motion, length, loop, timeline) and only
takes the bone channels of the baked bones. In game the spring physics (and the XPBD cloth island) pulls each spring
bone toward its animated direction, so the bake becomes the pose the cloth is pulled toward; physics stays on top.

Two layers:
* the maths core (no bpy, plain Python): YSM / Bedrock conventions, Blender-to-YSM alignment, keyframe conversion,
  loop seams, keyframe reduction, overlay JSON, a small Molang evaluator for the reference-motion import;
* a thin bpy layer: samples the evaluated pose of the armature, writes the overlay; imports a YSM clip's body motion
  onto the armature as a reference action to simulate the cloth against.

Conventions (RigExport, ysmrig-format.md): scene space = YSM's internal model space, pixels, +Y up, the model faces -Z,
its left side at -X. World_b = World_parent * T(pivot + d) * Rz(e.z) Ry(e.y) Rx(e.x) * T(-pivot), with e = scene rest
rotation + the Bedrock rotation keyframe in radians with X and Y negated, d = the Bedrock position keyframe in pixels
with X negated. The bind pose ("zero") is every bone at rotation 0: for bones outside the arms it is the source
model's rest pose (axis change and uniform scale only); the arms are re-posed (fitted separately here).

The bone data comes from ClothBakeDump (<model>.dump.json), which records what the game builds for the model.
"""

import json
import math
import os
import re
import sys

bl_info = {
    "name": "YSM cloth bake export",
    "author": "YSM pelica fork",
    "version": (1, 0, 0),
    "blender": (3, 6, 0),
    "location": "3D View > Sidebar > YSM; File > Export > YSM cloth bake",
    "description": "Bake cloth bones into a YSM merge-mode animation overlay (animations/main.animation.json)",
    "category": "Import-Export",
}

MODE_KEY = "ysm_overlay_mode"
TICKS_PER_SECOND = 20.0
KINDS = ("skirt", "cloth", "sleeve", "headwear", "hair", "breast")
DEFAULT_KINDS = ("skirt", "cloth", "sleeve", "headwear")


# ------------------------------------------------------------------------------------------------------------- maths
def mat3_mul(a, b):
    return [[sum(a[i][k] * b[k][j] for k in range(3)) for j in range(3)] for i in range(3)]


def mat3_vec(m, v):
    return [m[i][0] * v[0] + m[i][1] * v[1] + m[i][2] * v[2] for i in range(3)]


def mat3_t(m):
    return [[m[j][i] for j in range(3)] for i in range(3)]


def mat4(r=None, t=(0.0, 0.0, 0.0)):
    r = r or [[1.0, 0.0, 0.0], [0.0, 1.0, 0.0], [0.0, 0.0, 1.0]]
    return [[r[0][0], r[0][1], r[0][2], t[0]], [r[1][0], r[1][1], r[1][2], t[1]],
            [r[2][0], r[2][1], r[2][2], t[2]], [0.0, 0.0, 0.0, 1.0]]


def mat4_mul(*ms):
    out = ms[0]
    for b in ms[1:]:
        out = [[sum(out[i][k] * b[k][j] for k in range(4)) for j in range(4)] for i in range(4)]
    return out


def mat4_point(m, p):
    return [m[i][0] * p[0] + m[i][1] * p[1] + m[i][2] * p[2] + m[i][3] for i in range(3)]


def mat4_linear(m):
    return [row[:3] for row in m[:3]]


def mat4_inverse(m):
    """Inverse of an affine 4x4 (linear part inverted by cofactors)."""
    a = mat4_linear(m)
    det = (a[0][0] * (a[1][1] * a[2][2] - a[1][2] * a[2][1]) - a[0][1] * (a[1][0] * a[2][2] - a[1][2] * a[2][0])
           + a[0][2] * (a[1][0] * a[2][1] - a[1][1] * a[2][0]))
    if abs(det) < 1e-300:
        raise ValueError("singular matrix")
    inv = [[(a[(j + 1) % 3][(i + 1) % 3] * a[(j + 2) % 3][(i + 2) % 3]
             - a[(j + 1) % 3][(i + 2) % 3] * a[(j + 2) % 3][(i + 1) % 3]) / det for j in range(3)] for i in range(3)]
    t = mat3_vec(inv, [m[0][3], m[1][3], m[2][3]])
    return mat4(inv, (-t[0], -t[1], -t[2]))


def translation(p):
    return mat4(None, p)


def rot_x(a):
    c, s = math.cos(a), math.sin(a)
    return [[1.0, 0.0, 0.0], [0.0, c, -s], [0.0, s, c]]


def rot_y(a):
    c, s = math.cos(a), math.sin(a)
    return [[c, 0.0, s], [0.0, 1.0, 0.0], [-s, 0.0, c]]


def rot_z(a):
    c, s = math.cos(a), math.sin(a)
    return [[c, -s, 0.0], [s, c, 0.0], [0.0, 0.0, 1.0]]


def euler_zyx_matrix(e):
    """Rz(e.z) Ry(e.y) Rx(e.x): YSM's RotateZYX (native pose stack) and JOML getEulerAnglesZYX's inverse."""
    return mat3_mul(rot_z(e[2]), mat3_mul(rot_y(e[1]), rot_x(e[0])))


def matrix_euler_zyx(m):
    """JOML Matrix3f.getEulerAnglesZYX of a column-vector rotation: (x, y, z) with m = Rz Ry Rx."""
    return [math.atan2(m[2][1], m[2][2]), math.asin(max(-1.0, min(1.0, -m[2][0]))), math.atan2(m[1][0], m[0][0])]


def _wrap_near(angle, reference):
    return angle + 2.0 * math.pi * round((reference - angle) / (2.0 * math.pi))


def euler_near(m, previous=None):
    """The ZYX Euler angles of m closest to previous (both solutions, every angle unwrapped by whole turns)."""
    x, y, z = matrix_euler_zyx(m)
    if previous is None:
        return [x, y, z]
    candidates = ([x, y, z], [x + math.pi, math.pi - y, z + math.pi])
    best, best_distance = None, None
    for c in candidates:
        c = [_wrap_near(c[i], previous[i]) for i in range(3)]
        distance = sum((c[i] - previous[i]) ** 2 for i in range(3))
        if best is None or distance < best_distance:
            best, best_distance = c, distance
    return best


def quat_from_matrix(m):
    """Unit quaternion (w, x, y, z) of a rotation matrix (Shepperd)."""
    trace = m[0][0] + m[1][1] + m[2][2]
    if trace > 0:
        s = math.sqrt(trace + 1.0) * 2
        q = [0.25 * s, (m[2][1] - m[1][2]) / s, (m[0][2] - m[2][0]) / s, (m[1][0] - m[0][1]) / s]
    elif m[0][0] > m[1][1] and m[0][0] > m[2][2]:
        s = math.sqrt(1.0 + m[0][0] - m[1][1] - m[2][2]) * 2
        q = [(m[2][1] - m[1][2]) / s, 0.25 * s, (m[0][1] + m[1][0]) / s, (m[0][2] + m[2][0]) / s]
    elif m[1][1] > m[2][2]:
        s = math.sqrt(1.0 + m[1][1] - m[0][0] - m[2][2]) * 2
        q = [(m[0][2] - m[2][0]) / s, (m[0][1] + m[1][0]) / s, 0.25 * s, (m[1][2] + m[2][1]) / s]
    else:
        s = math.sqrt(1.0 + m[2][2] - m[0][0] - m[1][1]) * 2
        q = [(m[1][0] - m[0][1]) / s, (m[0][2] + m[2][0]) / s, (m[1][2] + m[2][1]) / s, 0.25 * s]
    n = math.sqrt(sum(c * c for c in q))
    return [c / n for c in q]


def quat_matrix(q):
    w, x, y, z = q
    return [[1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w)],
            [2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w)],
            [2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)]]


def rotation_angle_degrees(m):
    """Angle of a rotation matrix, degrees."""
    c = max(-1.0, min(1.0, (m[0][0] + m[1][1] + m[2][2] - 1.0) / 2.0))
    return math.degrees(math.acos(c))


def orthonormalize(m):
    """Nearest rotation of a near-rotation 3x3 (drops scale and shear) through its quaternion."""
    return quat_matrix(quat_from_matrix(m))


def _jacobi_eigen(a):
    """Eigenvalues and eigenvectors (columns) of a symmetric matrix, cyclic Jacobi."""
    n = len(a)
    a = [row[:] for row in a]
    v = [[1.0 if i == j else 0.0 for j in range(n)] for i in range(n)]
    for _ in range(100):
        off = sum(a[i][j] ** 2 for i in range(n) for j in range(n) if i != j)
        if off < 1e-30:
            break
        for p in range(n - 1):
            for q in range(p + 1, n):
                if abs(a[p][q]) < 1e-300:
                    continue
                theta = (a[q][q] - a[p][p]) / (2 * a[p][q])
                t = (1.0 if theta >= 0 else -1.0) / (abs(theta) + math.sqrt(theta * theta + 1))
                c = 1 / math.sqrt(t * t + 1)
                s = t * c
                for k in range(n):
                    akp, akq = a[k][p], a[k][q]
                    a[k][p], a[k][q] = c * akp - s * akq, s * akp + c * akq
                for k in range(n):
                    apk, aqk = a[p][k], a[q][k]
                    a[p][k], a[q][k] = c * apk - s * aqk, s * apk + c * aqk
                for k in range(n):
                    vkp, vkq = v[k][p], v[k][q]
                    v[k][p], v[k][q] = c * vkp - s * vkq, s * vkp + c * vkq
    return [a[i][i] for i in range(n)], v


class Similarity(object):
    """y = s * R x + t: Blender armature space to YSM scene pixels (R proper rotation)."""

    def __init__(self, s, r, t):
        self.s, self.r, self.t = float(s), [list(row) for row in r], list(t)

    def matrix(self):
        return mat4([[self.s * c for c in row] for row in self.r], self.t)

    def apply(self, p):
        q = mat3_vec(self.r, p)
        return [self.s * q[i] + self.t[i] for i in range(3)]

    def conjugate(self, m):
        """C m C^-1 for an affine m in Blender space: the same motion in YSM scene space."""
        return mat4_mul(self.matrix(), m, mat4_inverse(self.matrix()))

    def unconjugate(self, m):
        """C^-1 m C: a YSM scene motion in Blender space."""
        return mat4_mul(mat4_inverse(self.matrix()), m, self.matrix())

    def axes(self):
        """Which YSM axis each Blender axis lands on, e.g. ['-X', '+Z', '+Y'] (nearest)."""
        out = []
        for j in range(3):
            column = [self.r[i][j] for i in range(3)]
            i = max(range(3), key=lambda k: abs(column[k]))
            out.append(("+" if column[i] > 0 else "-") + "XYZ"[i])
        return out


def fit_similarity(src, dst, scale=None):
    """Least-squares y = s R x + t over point pairs (Horn's quaternion method); scale fixed when given."""
    n = len(src)
    if n < 3:
        raise ValueError("need at least 3 matched points, got %d" % n)
    ca = [sum(p[i] for p in src) / n for i in range(3)]
    cb = [sum(p[i] for p in dst) / n for i in range(3)]
    a = [[p[i] - ca[i] for i in range(3)] for p in src]
    b = [[p[i] - cb[i] for i in range(3)] for p in dst]
    s_ = [[sum(a[k][i] * b[k][j] for k in range(n)) for j in range(3)] for i in range(3)]
    sxx, sxy, sxz = s_[0]
    syx, syy, syz = s_[1]
    szx, szy, szz = s_[2]
    nmat = [[sxx + syy + szz, syz - szy, szx - sxz, sxy - syx],
            [syz - szy, sxx - syy - szz, sxy + syx, szx + sxz],
            [szx - sxz, sxy + syx, -sxx + syy - szz, syz + szy],
            [sxy - syx, szx + sxz, syz + szy, -sxx - syy + szz]]
    values, vectors = _jacobi_eigen(nmat)
    top = max(range(4), key=lambda i: values[i])
    q = [vectors[k][top] for k in range(4)]
    r = quat_matrix(q)
    if scale is None:
        num = sum(sum(b[k][i] * mat3_vec(r, a[k])[i] for i in range(3)) for k in range(n))
        den = sum(sum(c * c for c in a[k]) for k in range(n))
        scale = num / den
    rc = mat3_vec(r, ca)
    t = [cb[i] - scale * rc[i] for i in range(3)]
    return Similarity(scale, r, t)


# ------------------------------------------------------------------------------------------------- YSM conventions
def key_to_euler(rest, key_degrees):
    """Scene Euler angles (radians) of a bone: rest + the Bedrock keyframe with X and Y negated."""
    return [rest[0] - math.radians(key_degrees[0]), rest[1] - math.radians(key_degrees[1]),
            rest[2] + math.radians(key_degrees[2])]


def euler_to_key(rest, euler):
    """Bedrock rotation keyframe (degrees) for scene Euler angles: (e - rest) with X and Y negated."""
    return [-math.degrees(euler[0] - rest[0]), -math.degrees(euler[1] - rest[1]), math.degrees(euler[2] - rest[2])]


def local_matrix(pivot, euler, position_key=(0.0, 0.0, 0.0)):
    """Native ApplyLocalState: T(pivot + (-pos.x, pos.y, pos.z)) * Rz Ry Rx(euler) * T(-pivot), scene pixels."""
    d = [-position_key[0], position_key[1], position_key[2]]
    r = euler_zyx_matrix(euler)
    return mat4_mul(translation([pivot[i] + d[i] for i in range(3)]), mat4(r), translation([-c for c in pivot]))


class Bone(object):
    def __init__(self, data):
        self.name = data["name"]
        self.parent = data.get("parent")
        self.pivot = [float(c) for c in data["pivot"]]
        self.rest = [float(c) for c in data["rotation"]]


class Rig(object):
    """The YSM skeleton and springs of one model, from ClothBakeDump's <model>.dump.json."""

    def __init__(self, dump):
        self.dump = dump
        self.bones = {}
        for data in dump["bones"]:
            bone = Bone(data)
            self.bones[bone.name] = bone
        # Parents before children (the importer appends inserted parents such as MAllBody after their children).
        self.order, placed = [], set()
        for data in dump["bones"]:
            chain, name = [], data["name"]
            while name is not None and name not in placed:
                chain.append(name)
                name = self.bones[name].parent
            for name in reversed(chain):
                placed.add(name)
                self.order.append(name)
        self.joints = {j["bone"]: j for j in dump.get("springs", {}).get("joints", [])}
        self.clips = {}
        for clip_set, clips in dump.get("clips", {}).items():
            self.clips[clip_set] = {c["name"]: c for c in clips}
        self.humanoid_source = dump.get("humanoidSource", {})
        self._groups = {}

    @classmethod
    def load(cls, path):
        with open(path, "r", encoding="utf-8") as f:
            return cls(json.load(f))

    def ancestors(self, name):
        out = []
        parent = self.bones[name].parent
        while parent is not None:
            out.append(parent)
            parent = self.bones[parent].parent
        return out

    def group(self, name):
        """'LeftArm' / 'RightArm' for the bones the importer re-posed with an arm, else 'body'."""
        if name not in self._groups:
            chain = [name] + self.ancestors(name)
            self._groups[name] = "LeftArm" if "LeftArm" in chain else "RightArm" if "RightArm" in chain else "body"
        return self._groups[name]

    def strand_kind(self, name):
        """YSM's class of the strand the spring joint hangs in (that of its top joint): one strand, one class."""
        joint = self.joints[name]
        top = self.joints.get(joint.get("strandTop", name), joint)
        return top["kind"]

    def spring_bones(self, kinds=DEFAULT_KINDS):
        """Spring joints of the strands whose class is in kinds, parents first."""
        return [n for n in self.order if n in self.joints and self.strand_kind(n) in kinds]

    def worlds(self, keys):
        """World matrices (scene pixels) of every bone for keys {bone: (rotation_key_deg, position_key_px)}."""
        out = {}
        for name in self.order:
            bone = self.bones[name]
            rotation_key, position_key = keys.get(name, (None, None))
            euler = key_to_euler(bone.rest, rotation_key) if rotation_key is not None else bone.rest
            local = local_matrix(bone.pivot, euler, position_key if position_key is not None else (0.0, 0.0, 0.0))
            out[name] = local if bone.parent is None else mat4_mul(out[bone.parent], local)
        return out


# --------------------------------------------------------------------------------- Blender <-> YSM bone conversion
class Alignment(object):
    """Per bone group (body, LeftArm, RightArm) the similarity from Blender armature space to YSM's bind pose."""

    def __init__(self, groups, residuals, matched):
        self.groups, self.residuals, self.matched = groups, residuals, matched

    def of(self, rig, name):
        group = rig.group(name)
        if group not in self.groups:
            raise KeyError("bone %s: group %s has no fitted alignment (too few matched bones)" % (name, group))
        return self.groups[group]


def fit_alignment(rig, heads, outlier_px=0.25):
    """Fits Blender rest heads {ysm bone name: armature-space point} to the YSM bind pivots, per group: the body by
    a similarity (scale, rotation, offset), each arm group by a rigid fit at the body's scale. Matches farther than
    outlier_px (or 5x the median) after the first fit are dropped and the fit repeated."""
    by_group = {}
    for name, head in heads.items():
        if name in rig.bones:
            by_group.setdefault(rig.group(name), []).append(name)
    if len(by_group.get("body", [])) < 3:
        raise ValueError("fewer than 3 bones match by name between the armature and the YSM dump")
    groups, residuals, matched = {}, {}, {}

    def fit(names, scale):
        sim = fit_similarity([heads[n] for n in names], [rig.bones[n].pivot for n in names], scale)
        res = {n: math.sqrt(sum((a - b) ** 2 for a, b in zip(sim.apply(heads[n]), rig.bones[n].pivot)))
               for n in names}
        return sim, res

    for group in ["body"] + sorted(g for g in by_group if g != "body"):
        names = by_group.get(group, [])
        scale = None if group == "body" else groups["body"].s
        if len(names) < 3:
            continue
        sim, res = fit(names, scale)
        median = sorted(res.values())[len(res) // 2]
        keep = [n for n in names if res[n] <= max(outlier_px, 5 * median)]
        if 3 <= len(keep) < len(names):
            sim, _ = fit(keep, scale)
        groups[group] = sim
        matched[group] = keep
        for n in names:
            residuals[n] = math.sqrt(sum((a - b) ** 2 for a, b in zip(sim.apply(heads[n]), rig.bones[n].pivot)))
    return Alignment(groups, residuals, matched)


def ysm_key_from_blender(local, sim, bone, previous=None):
    """The Bedrock keyframe of a YSM bone from its Blender local motion.

    local: D_anchor^-1 * D_bone in Blender armature space, D = pose matrix * rest matrix^-1 (the deformation the
    skin applies), anchor = the Blender bone standing for the YSM parent. YSM: World_parent^-1 * World_bone =
    T(p + d) R(e) T(-p) is the same motion in scene space, conjugated by the alignment (Blender rest = YSM bind).
    Returns (rotation key degrees, position key pixels, euler radians)."""
    h = sim.conjugate(local)
    r = orthonormalize(mat4_linear(h))
    euler = euler_near(r, previous)
    moved = mat4_point(h, bone.pivot)
    d = [moved[i] - bone.pivot[i] for i in range(3)]
    return euler_to_key(bone.rest, euler), [-d[0], d[1], d[2]], euler


def blender_local_from_ysm(sim, bone, rotation_key, position_key=(0.0, 0.0, 0.0)):
    """Inverse of ysm_key_from_blender: the Blender local motion (D_anchor^-1 D_bone) of a YSM keyframe."""
    return sim.unconjugate(local_matrix(bone.pivot, key_to_euler(bone.rest, rotation_key), position_key))


def pose_basis(rest_bone, local):
    """Blender matrix_basis of a bone whose deformation relative to its Blender parent's is local (the bone inherits
    rotation and scale): P_b = P_parent M_parent^-1 M_b B gives B = M_b^-1 * local * M_b, M = bone.matrix_local."""
    return mat4_mul(mat4_inverse(rest_bone), local, rest_bone)


# ---------------------------------------------------------------------------------------------- clips and overlay
def sample_times(seconds, rate):
    """0 .. seconds inclusive in steps of 1/rate (the last step shortened to land on seconds)."""
    count = max(1, int(math.ceil(seconds * rate - 1e-9)))
    return [min(seconds, i / float(rate)) for i in range(count)] + [seconds]


def fix_loop_seam(times, values):
    """Spreads the end-to-start mismatch of each component linearly over the clip so the last sample equals the
    first (values already unwrapped). Returns (values, largest mismatch)."""
    if len(values) < 2:
        return values, 0.0
    span = times[-1] - times[0]
    gaps = [values[-1][i] - values[0][i] for i in range(len(values[0]))]
    out = [[v[i] - gaps[i] * (t - times[0]) / span for i in range(len(v))] for t, v in zip(times, values)]
    return out, max(abs(g) for g in gaps)


def reduce_keys(times, values, tolerance):
    """Indices of the samples kept: first, last and every one linear interpolation between kept neighbours cannot
    reproduce within tolerance (per component)."""
    n = len(times)
    if n <= 2:
        return list(range(n))
    kept = [0]
    start = 0
    end = 2
    while end < n:
        ok = True
        for k in range(start + 1, end):
            f = (times[k] - times[start]) / (times[end] - times[start])
            for i in range(len(values[k])):
                if abs(values[start][i] + f * (values[end][i] - values[start][i]) - values[k][i]) > tolerance:
                    ok = False
                    break
            if not ok:
                break
        if ok:
            end += 1
        else:
            kept.append(end - 1)
            start = end - 1
            end = start + 2
    kept.append(n - 1)
    return kept


def time_key(t):
    text = ("%.4f" % t).rstrip("0")
    return text + "0" if text.endswith(".") else text


def channel(times, values, tolerance, digits=4):
    """Bedrock channel {time: [x, y, z]} with the keyframes reduce_keys keeps (one key when constant)."""
    kept = reduce_keys(times, values, tolerance)
    if all(abs(values[i][c] - values[0][c]) <= tolerance for i in kept for c in range(len(values[0]))):
        kept = [0]
    return {time_key(times[i]): [round(c, digits) + 0.0 for c in values[i]] for i in kept}


def merge_overlay(existing, clips):
    """The overlay JSON with the baked clips in: a new clip goes in merge mode (clip-level key); a merge clip already
    there gets the baked bones' channels in place of its own; a replace clip already there (the user's own full clip)
    gets them put into its bones. Other clips stay as they are."""
    root = json.loads(json.dumps(existing)) if existing else {"format_version": "1.8.0", "animations": {}}
    animations = root.setdefault("animations", {})
    file_merge = root.get(MODE_KEY) == "merge"
    notes = []
    for name, clip in clips.items():
        present = animations.get(name)
        if not isinstance(present, dict):
            new = dict(clip)
            new[MODE_KEY] = "merge"
            animations[name] = new
            continue
        clip_merge = present.get(MODE_KEY, "merge" if file_merge else "replace") == "merge"
        if not clip_merge:
            notes.append("%s: put the cloth channels into the overlay's own full clip (replace mode)" % name)
        bones = present.setdefault("bones", {})
        for bone, channels in clip.get("bones", {}).items():
            target = bones.setdefault(bone, {})
            for key in ("rotation", "position", "scale"):
                if key in channels:
                    target[key] = channels[key]
                elif clip_merge:
                    target.pop(key, None)
        if clip_merge:
            for key in ("loop", "animation_length"):
                if key in clip:
                    present[key] = clip[key]
    return root, notes


# ------------------------------------------------------------------------------------------------------ the bake
class BakeOptions(object):
    def __init__(self, rate=None, rotation_tolerance=0.05, position_tolerance=0.01, positions=False, seam="spread",
                 max_residual_px=0.5, strand_tops=False):
        self.rate = rate                              # samples per second; None: the Blender scene's frame rate
        self.rotation_tolerance = rotation_tolerance  # degrees a dropped keyframe may be off
        self.position_tolerance = position_tolerance  # pixels
        self.positions = positions                    # also bake position keys (cloth bones normally only turn)
        self.seam = seam                              # loop clips: "spread" the end mismatch, or "none"
        self.max_residual_px = max_residual_px        # warn when a bone's rest head misses its YSM pivot by more
        # Also bake each strand's top joint (the bone sewn to the waist or collar). Off by default: the top joints
        # carry the waistband vertices, and a simulator's turn of them (Magica Cloth fixes the root row, Blender
        # cloth lets it slide) folds the waistband over when the game plays it (刘莳: 0.4% -> 38% of the back waist
        # edges reversed, up to 42.5 mm); the game's own pose of the top joints keeps the waistband on the body.
        self.strand_tops = strand_tops


def bake_clip(rig, sim_of, anchors, frames, times, loop, options):
    """Bedrock bones of one clip from sampled Blender deformations.

    frames: per sample {name: D} (4x4 Blender deformations) holding every baked bone and every anchor; anchors:
    {ysm bone: anchor name in frames, or None for the armature root}. Returns (bones json, report)."""
    bones, report = {}, {}
    for name, anchor in anchors.items():
        bone = rig.bones[name]
        sim = sim_of(name)
        rotations, positions, previous = [], [], None
        for frame in frames:
            d_bone = frame[name]
            local = d_bone if anchor is None else mat4_mul(mat4_inverse(frame[anchor]), d_bone)
            rotation, position, previous = ysm_key_from_blender(local, sim, bone, previous)
            rotations.append(rotation)
            positions.append(position)
        seam = 0.0
        if loop and options.seam == "spread" and len(times) > 1:
            rotations, seam = fix_loop_seam(times, rotations)
            positions, _ = fix_loop_seam(times, positions)
        out = {"rotation": channel(times, rotations, options.rotation_tolerance)}
        moved = max(abs(c) for p in positions for c in p)
        if options.positions:
            out["position"] = channel(times, positions, options.position_tolerance)
        bones[name] = out
        report[name] = {"seam_deg": seam, "max_translation_px": moved, "keys": len(out["rotation"])}
    return bones, report


def clip_json(bones, seconds, loop):
    clip = {}
    if loop is not None:
        clip["loop"] = {"loop": True, "hold_on_last_frame": "hold_on_last_frame"}.get(loop, False)
    if seconds is not None:
        clip["animation_length"] = round(seconds, 4)
    clip["bones"] = bones
    return clip


def write_overlay(path, clips):
    """Merges the baked clips into the overlay file at path (created when missing); returns the notes."""
    existing = None
    if os.path.exists(path):
        with open(path, "r", encoding="utf-8") as f:
            existing = json.load(f)
    root, notes = merge_overlay(existing, clips)
    directory = os.path.dirname(os.path.abspath(path))
    if not os.path.isdir(directory):
        os.makedirs(directory)
    temporary = path + ".part"
    with open(temporary, "w", encoding="utf-8") as f:
        json.dump(root, f, ensure_ascii=False, indent=1)
    os.replace(temporary, path)
    return notes


# ---------------------------------------------------------------------------- Molang subset and clip evaluation
_TOKEN = re.compile(r"\s*(?:(\d+\.\d*|\.\d+|\d+)|('[^']*')|([A-Za-z_][A-Za-z_0-9.]*)|(\|\||&&|==|!=|<=|>=|\?\?|[-+*/!<>?:(),]))")


class MolangError(ValueError):
    pass


class Molang(object):
    """Evaluates the Molang YSM's generated clips use (numbers, variables and queries, ?:, ||, &&, !, comparisons,
    + - * /, math.*); every query or variable not in values is 0 (the empty-handed, standing branch)."""

    FUNCTIONS = {
        "math.sin": lambda a: math.sin(math.radians(a)), "math.cos": lambda a: math.cos(math.radians(a)),
        "math.abs": abs, "math.sqrt": math.sqrt, "math.floor": math.floor, "math.ceil": math.ceil,
        "math.round": round, "math.trunc": math.trunc, "math.min": min, "math.max": max,
        "math.clamp": lambda v, lo, hi: max(lo, min(hi, v)), "math.lerp": lambda a, b, t: a + (b - a) * t,
        "math.mod": math.fmod, "math.pow": math.pow, "math.exp": math.exp, "math.ln": math.log,
        "math.atan2": lambda y, x: math.degrees(math.atan2(y, x)), "math.asin": lambda a: math.degrees(math.asin(a)),
        "math.acos": lambda a: math.degrees(math.acos(a)), "math.atan": lambda a: math.degrees(math.atan(a)),
    }
    CONSTANTS = {"math.pi": math.pi, "true": 1.0, "false": 0.0}

    def __init__(self, values=None):
        self.values = dict(values or {})

    def evaluate(self, text):
        self.tokens = []
        position = 0
        text = text.strip().rstrip(";")
        while position < len(text):
            match = _TOKEN.match(text, position)
            if not match or match.end() == position:
                raise MolangError("cannot read Molang at %r" % text[position:position + 20])
            self.tokens.append(match.groups())
            position = match.end()
        self.at = 0
        value = self._ternary()
        if self.at != len(self.tokens):
            raise MolangError("unexpected %r in %r" % (self._peek(), text))
        return float(value)

    def _peek(self):
        if self.at >= len(self.tokens):
            return None
        number, string, name, op = self.tokens[self.at]
        return op or name or number or string

    def _take(self, expected=None):
        token = self._peek()
        if expected is not None and token != expected:
            raise MolangError("expected %r, got %r" % (expected, token))
        self.at += 1
        return self.tokens[self.at - 1]

    def _ternary(self):
        condition = self._or()
        if self._peek() == "?":
            self._take("?")
            a = self._ternary()
            self._take(":")
            b = self._ternary()
            return a if condition != 0 else b
        if self._peek() == "??":
            self._take("??")
            b = self._ternary()
            return condition if condition != 0 else b
        return condition

    def _or(self):
        value = self._and()
        while self._peek() == "||":
            self._take()
            right = self._and()
            value = 1.0 if (value != 0 or right != 0) else 0.0
        return value

    def _and(self):
        value = self._compare()
        while self._peek() == "&&":
            self._take()
            right = self._compare()
            value = 1.0 if (value != 0 and right != 0) else 0.0
        return value

    def _compare(self):
        value = self._sum()
        while self._peek() in ("==", "!=", "<", ">", "<=", ">="):
            op = self._take()[3]
            right = self._sum()
            value = 1.0 if {"==": value == right, "!=": value != right, "<": value < right, ">": value > right,
                            "<=": value <= right, ">=": value >= right}[op] else 0.0
        return value

    def _sum(self):
        value = self._product()
        while self._peek() in ("+", "-"):
            op = self._take()[3]
            right = self._product()
            value = value + right if op == "+" else value - right
        return value

    def _product(self):
        value = self._unary()
        while self._peek() in ("*", "/"):
            op = self._take()[3]
            right = self._unary()
            value = value * right if op == "*" else (value / right if right != 0 else 0.0)
        return value

    def _unary(self):
        token = self._peek()
        if token == "-":
            self._take()
            return -self._unary()
        if token == "+":
            self._take()
            return self._unary()
        if token == "!":
            self._take()
            return 1.0 if self._unary() == 0 else 0.0
        return self._atom()

    def _atom(self):
        number, string, name, op = self._take()
        if number is not None:
            return float(number)
        if string is not None:
            return 0.0
        if op == "(":
            value = self._ternary()
            self._take(")")
            return value
        if name is not None:
            lower = name.lower()
            if self._peek() == "(":
                self._take("(")
                args = []
                while self._peek() != ")":
                    args.append(self._ternary())
                    if self._peek() == ",":
                        self._take(",")
                self._take(")")
                if lower in self.FUNCTIONS:
                    return float(self.FUNCTIONS[lower](*args))
                return float(self.values.get(lower, 0.0))
            if lower in self.CONSTANTS:
                return self.CONSTANTS[lower]
            return float(self.values.get(lower, 0.0))
        raise MolangError("unexpected %r" % op)


def _vector(value, molang):
    if isinstance(value, (int, float)):
        return [float(value)] * 3
    if isinstance(value, str):
        v = molang.evaluate(value)
        return [v, v, v]
    return [float(c) if isinstance(c, (int, float)) else molang.evaluate(c) for c in value]


def channel_value(data, t, molang):
    """A Bedrock bone channel at time t (seconds): constant vector, or keyframes {time: vector | {pre, post,
    lerp_mode}} with linear (default), catmullrom or step interpolation, as YSM plays them."""
    if not isinstance(data, dict):
        return _vector(data, molang)
    keys = []
    for time, value in data.items():
        if isinstance(value, dict):
            pre = value.get("pre", value.get("vector", value.get("post")))
            post = value.get("post", value.get("vector", value.get("pre")))
            mode = value.get("lerp_mode", "linear")
        else:
            pre = post = value
            mode = "linear"
        keys.append((float(time), pre, post, mode))
    keys.sort(key=lambda k: k[0])
    if t <= keys[0][0]:
        return _vector(keys[0][1], molang)
    if t >= keys[-1][0]:
        return _vector(keys[-1][2], molang)
    for i in range(len(keys) - 1):
        t0, t1 = keys[i][0], keys[i + 1][0]
        if t0 <= t < t1:
            a = _vector(keys[i][2], molang)
            b = _vector(keys[i + 1][1], molang)
            f = (t - t0) / (t1 - t0) if t1 > t0 else 0.0
            if keys[i][3] == "step":
                return a
            if keys[i][3] == "catmullrom" or keys[i + 1][3] == "catmullrom":
                p0 = _vector(keys[i - 1][2], molang) if i > 0 else a
                p3 = _vector(keys[i + 2][1], molang) if i + 2 < len(keys) else b
                return [0.5 * (2 * a[c] + (-p0[c] + b[c]) * f + (2 * p0[c] - 5 * a[c] + 4 * b[c] - p3[c]) * f * f
                               + (-p0[c] + 3 * a[c] - 3 * b[c] + p3[c]) * f * f * f) for c in range(3)]
            return [a[c] + (b[c] - a[c]) * f for c in range(3)]
    return _vector(keys[-1][2], molang)


def clip_keys(clip, t, molang):
    """{bone: (rotation key deg or None, position key px or None)} of a Bedrock clip at time t."""
    out = {}
    for bone, channels in clip.get("bones", {}).items():
        rotation = channel_value(channels["rotation"], t, molang) if "rotation" in channels else None
        position = channel_value(channels["position"], t, molang) if "position" in channels else None
        out[bone] = (rotation, position)
    return out


def blender_deformations(rig, alignment, keys, mapping):
    """Deformations (Blender armature space) of the Blender bones mapped to YSM bones, for YSM keyframes: D =
    C_body^-1 * World_ysm * C_group (YSM's bind pose of the group = C_group(Blender rest))."""
    worlds = rig.worlds(keys)
    body = alignment.groups["body"]
    out = {}
    for ysm_name, blender_name in mapping.items():
        if ysm_name not in worlds:
            continue
        sim = alignment.of(rig, ysm_name)
        out[blender_name] = mat4_mul(mat4_inverse(body.matrix()), worlds[ysm_name], sim.matrix())
    return out


def reference_bases(rig, alignment, keys, body, rest, parents, order):
    """Blender matrix_basis of every keyed bone so the armature takes YSM's pose for keys.

    body: {ysm bone: blender bone} of the bones to key; rest: {blender bone: matrix_local}; parents: {blender bone:
    parent or None}; order: parents before children. A bone not keyed keeps its rest basis (it follows its parent)."""
    deformations = blender_deformations(rig, alignment, keys, body)
    current, bases = {}, {}
    for name in order:
        parent = parents[name]
        parent_d = (current.get(parent) if parent else None) or mat4()
        d = deformations.get(name)
        if d is None:
            current[name] = parent_d
            continue
        current[name] = d
        bases[name] = pose_basis(rest[name], mat4_mul(mat4_inverse(parent_d), d))
    return bases


# --------------------------------------------------------------------------------------------------- bpy layer
try:
    import bpy  # noqa: E402
    from bpy.props import BoolProperty, EnumProperty, FloatProperty, IntProperty, StringProperty  # noqa: E402
except ImportError:
    bpy = None


def _rows(matrix):
    return [[float(matrix[i][j]) for j in range(4)] for i in range(4)]


def blender_bone_index(armature):
    """{name: bone name} for every bone by its name and, for mmd_tools rigs, by its original PMX name (name_j),
    so mmd_tools' L/R renaming ("腕.L") still finds the YSM name ("左腕")."""
    index = {}
    for pose_bone in armature.pose.bones:
        index.setdefault(pose_bone.name, pose_bone.name)
    for pose_bone in armature.pose.bones:
        mmd = getattr(pose_bone, "mmd_bone", None)
        name_j = getattr(mmd, "name_j", "") if mmd is not None else ""
        if name_j:
            index.setdefault(name_j, pose_bone.name)
    return index


def resolve_bones(rig, armature, names, overrides):
    """{ysm name: blender bone name} for the YSM names found in the armature (overrides first)."""
    index = blender_bone_index(armature)
    out = {}
    for name in names:
        target = overrides.get(name) or index.get(name)
        if target is None and name in rig.humanoid_source:
            target = index.get(rig.humanoid_source[name])
        if target is not None and target in armature.pose.bones:
            out[name] = target
    return out


def anchor_of(rig, armature, ysm_name, blender_name, found):
    """The Blender bone standing for the YSM parent: the YSM parent's own Blender bone when it has one, else the
    Blender parent of the bone (a chain root under a humanoid bone YSM renamed, e.g. DownBody = 下半身)."""
    parent = rig.bones[ysm_name].parent
    if parent in found:
        return found[parent]
    blender_parent = armature.data.bones[blender_name].parent
    return blender_parent.name if blender_parent is not None else None


def _scene_rate(scene):
    return scene.render.fps / scene.render.fps_base


def bake_to_overlay(context, armature, dump_path, out_path, mappings, kinds=DEFAULT_KINDS, selected_only=False,
                    options=None, overrides=None, report=print):
    """Bakes each (action name, clip name) of mappings into the overlay at out_path. Returns a summary dict."""
    options = options or BakeOptions()
    overrides = overrides or {}
    rig = Rig.load(dump_path)
    scene = context.scene
    candidates = rig.spring_bones(kinds)
    if not options.strand_tops:
        candidates = [n for n in candidates if rig.joints[n].get("strandTop", n) != n]
    if selected_only:
        selected = {b.name for b in armature.data.bones if b.select}
        candidates = [n for n in candidates if resolve_bones(rig, armature, [n], overrides).get(n) in selected]
    found_all = resolve_bones(rig, armature, rig.order, overrides)
    baked = [n for n in candidates if n in found_all]
    missing = [n for n in candidates if n not in found_all]
    if not baked:
        raise RuntimeError("no YSM cloth bone of kinds %s found in armature %s" % (", ".join(kinds), armature.name))
    heads = {}
    for name, blender_name in found_all.items():
        heads[name] = list(armature.data.bones[blender_name].head_local)
    alignment = fit_alignment(rig, heads)
    worst = sorted(((alignment.residuals.get(n, 0.0), n) for n in baked), reverse=True)[:5]
    anchors = {n: anchor_of(rig, armature, n, found_all[n], found_all) for n in baked}
    rest = {b.name: _rows(b.matrix_local) for b in armature.data.bones}
    rate = options.rate or _scene_rate(scene)
    fps = _scene_rate(scene)
    animation_data = armature.animation_data or armature.animation_data_create()
    original_action, original_frame = animation_data.action, scene.frame_current
    clips, reports = {}, {}
    try:
        for action_name, clip_name, start_frame in mappings:
            action = bpy.data.actions.get(action_name)
            if action is None:
                raise RuntimeError("no action named %s" % action_name)
            info = rig.clips.get("main", {}).get(clip_name)
            if info is None:
                report("WARNING: clip %s is not in the model's main set: YSM leaves a merge clip of that name out"
                       % clip_name)
            start, end = action.frame_range
            if start_frame is not None:
                start = start_frame
            seconds = info.get("seconds") if info else None
            loop = info.get("loop") if info else None
            if seconds is None:
                seconds = (end - start) / fps
            times = sample_times(seconds, rate)
            animation_data.action = action
            frames = []
            needed = set(found_all[n] for n in baked) | set(a for a in anchors.values() if a)
            for t in times:
                f = start + t * fps
                scene.frame_set(int(math.floor(f)), subframe=f - math.floor(f))
                pose = {}
                for blender_name in needed:
                    pose[blender_name] = mat4_mul(_rows(armature.pose.bones[blender_name].matrix),
                                                  mat4_inverse(rest[blender_name]))
                frame = {n: pose[found_all[n]] for n in baked}
                for n, a in anchors.items():
                    if a is not None:
                        frame[a] = pose[a]
                frames.append(frame)
            bones, clip_report = bake_clip(rig, lambda n: alignment.of(rig, n), anchors, frames, times,
                                           loop == "loop", options)
            clips[clip_name] = clip_json(bones, info.get("seconds") if info else None, loop)
            reports[clip_name] = clip_report
    finally:
        animation_data.action = original_action
        scene.frame_set(original_frame)
    notes = write_overlay(out_path, clips)
    summary = {"overlay": out_path, "clips": sorted(clips), "bones": len(baked), "missing": missing,
               "axes": alignment.groups["body"].axes(), "scale": alignment.groups["body"].s,
               "worst_residual_px": worst, "notes": notes, "report": reports}
    for residual, name in worst:
        if residual > options.max_residual_px:
            report("WARNING: %s: rest head %.2f px from its YSM pivot (rest pose differs; check the bone mapping)"
                   % (name, residual))
    for clip_name, clip_report in reports.items():
        seam = max((r["seam_deg"] for r in clip_report.values()), default=0.0)
        if seam > 2.0:
            report("NOTE: %s: the action does not loop (end-to-start gap up to %.1f deg, spread over the clip)"
                   % (clip_name, seam))
    return summary


def _topological(armature):
    order = []
    stack = [b for b in armature.data.bones if b.parent is None][::-1]
    while stack:
        bone = stack.pop()
        order.append(bone.name)
        stack.extend(list(bone.children)[::-1])
    return order


def import_reference(context, armature, dump_path, animation_path, clip_name, action_name=None, rate=None,
                     cycles=None, values=None, mute_constraints=True, overrides=None, report=print):
    """Puts a YSM clip's body motion (e.g. the generated walk) on the armature as a new action from frame 1, to
    simulate the cloth against the motion the game plays: every bone YSM has (spring bones aside) gets keys that
    reproduce YSM's pose, with its own constraints muted (MMD IK and additional rotations would move it again) and
    every IK constraint muted. A looping clip is laid down cycles times (default 3) so the simulation settles; bake
    and export the last cycle (action=clip@<frame> with the frame reported). Molang branches take values (default 0:
    empty-handed, standing). Returns (action, start frame of the last cycle)."""
    overrides = overrides or {}
    rig = Rig.load(dump_path)
    with open(animation_path, "r", encoding="utf-8") as f:
        clip = json.load(f)["animations"][clip_name]
    found = resolve_bones(rig, armature, rig.order, overrides)
    heads = {n: list(armature.data.bones[b].head_local) for n, b in found.items()}
    alignment = fit_alignment(rig, heads)
    body = {n: b for n, b in found.items() if n not in rig.joints}
    molang = Molang(values)
    fps = _scene_rate(context.scene)
    rate = rate or fps
    info = rig.clips.get("main", {}).get(clip_name, {})
    seconds = info.get("seconds") or clip.get("animation_length") or 1.0
    loop = info.get("loop", "loop" if clip.get("loop") is True else None) == "loop"
    cycles = cycles or (3 if loop else 1)
    keyed = set(body.values())
    if mute_constraints:
        for pose_bone in armature.pose.bones:
            for constraint in pose_bone.constraints:
                if constraint.type == "IK" or pose_bone.name in keyed:
                    constraint.mute = True
    action = bpy.data.actions.new(action_name or ("ysm_" + clip_name.replace(":", "_")))
    animation_data = armature.animation_data or armature.animation_data_create()
    animation_data.action = action
    rest = {b.name: _rows(b.matrix_local) for b in armature.data.bones}
    parents = {b.name: (b.parent.name if b.parent else None) for b in armature.data.bones}
    muted = "constraints muted" if mute_constraints else "constraints kept"
    order = _topological(armature)
    previous_quaternion = {}
    times = sample_times(seconds, rate)
    for cycle in range(cycles):
        for t in times[1:] if cycle else times:
            bases = reference_bases(rig, alignment, clip_keys(clip, t, molang), body, rest, parents, order)
            for name, basis in bases.items():
                pose_bone = armature.pose.bones[name]
                pose_bone.rotation_mode = "QUATERNION"
                q = quat_from_matrix(orthonormalize(mat4_linear(basis)))
                last = previous_quaternion.get(name)
                if last is not None and sum(a * b for a, b in zip(q, last)) < 0:
                    q = [-c for c in q]
                previous_quaternion[name] = q
                pose_bone.rotation_quaternion = q
                pose_bone.location = [basis[0][3], basis[1][3], basis[2][3]]
                frame = 1 + (cycle * seconds + t) * fps
                pose_bone.keyframe_insert("rotation_quaternion", frame=frame, group=name)
                pose_bone.keyframe_insert("location", frame=frame, group=name)
    last_start = 1 + (cycles - 1) * seconds * fps
    report("imported %s as action %s: %d bones keyed, %d cycle(s), last cycle from frame %.2f, %s" % (
        clip_name, action.name, len(keyed), cycles, last_start, muted))
    return action, last_start


def _parse_mappings(text):
    """'action=clip' or 'action=clip@frame' (the clip's start frame in the action), separated by ; , or newlines."""
    out = []
    for part in re.split(r"[;,\n]", text or ""):
        if part.strip():
            match = re.match(r"^\s*(.+?)\s*=\s*([^@]+?)\s*(?:@\s*([-0-9.]+))?\s*$", part)
            if not match:
                raise ValueError("mapping %r is not action=clip or action=clip@frame" % part.strip())
            out.append((match.group(1), match.group(2), float(match.group(3)) if match.group(3) else None))
    return out


if bpy is not None:
    class YSM_PG_settings(bpy.types.PropertyGroup):
        dump: StringProperty(name="Dump", subtype="FILE_PATH", description="<model>.dump.json from ClothBakeDump")
        overlay: StringProperty(name="Overlay", subtype="FILE_PATH",
                                description="<model folder>/animations/main.animation.json (merged into if present)")
        mappings: StringProperty(name="Action=clip", description="e.g. walk_cloth=walk; run_cloth=run")
        kinds: EnumProperty(name="Kinds", options={"ENUM_FLAG"}, default=set(DEFAULT_KINDS),
                            items=[(k, k, "") for k in KINDS])
        selected_only: BoolProperty(name="Selected bones only", default=False)
        positions: BoolProperty(name="Position keys", default=False)
        rate: FloatProperty(name="Samples/s (0 = scene fps)", default=0.0, min=0.0)
        tolerance: FloatProperty(name="Key tolerance (deg)", default=0.05, min=0.0)
        reference_animation: StringProperty(name="YSM clips JSON", subtype="FILE_PATH",
                                            description="<model>.main.animation.json from ClothBakeDump")
        reference_clip: StringProperty(name="Clip", default="walk")
        reference_cycles: IntProperty(name="Cycles (0 = 3 for loops)", default=0, min=0)

    class YSM_OT_bake_export(bpy.types.Operator):
        """Bake the cloth bones of the mapped actions into a YSM merge overlay"""
        bl_idname = "ysm.cloth_bake_export"
        bl_label = "YSM: export cloth bake"
        bl_options = {"REGISTER"}

        def execute(self, context):
            settings = context.scene.ysm_bake
            armature = context.object
            if armature is None or armature.type != "ARMATURE":
                self.report({"ERROR"}, "select the armature")
                return {"CANCELLED"}
            options = BakeOptions(rate=settings.rate or None, rotation_tolerance=settings.tolerance,
                                  positions=settings.positions)
            try:
                summary = bake_to_overlay(context, armature, bpy.path.abspath(settings.dump),
                                          bpy.path.abspath(settings.overlay), _parse_mappings(settings.mappings),
                                          tuple(settings.kinds), settings.selected_only, options,
                                          report=lambda m: self.report({"WARNING"}, m))
            except Exception as error:  # shown in the UI
                self.report({"ERROR"}, str(error))
                return {"CANCELLED"}
            self.report({"INFO"}, "wrote %s: %d clips, %d bones (axes %s, scale %.3f)" % (
                summary["overlay"], len(summary["clips"]), summary["bones"], summary["axes"], summary["scale"]))
            return {"FINISHED"}

    class YSM_OT_import_reference(bpy.types.Operator):
        """Put a YSM clip's body motion on the armature as a new action (IK and the keyed bones' constraints muted)"""
        bl_idname = "ysm.import_reference"
        bl_label = "YSM: import reference body motion"
        bl_options = {"REGISTER", "UNDO"}

        def execute(self, context):
            settings = context.scene.ysm_bake
            armature = context.object
            if armature is None or armature.type != "ARMATURE":
                self.report({"ERROR"}, "select the armature")
                return {"CANCELLED"}
            try:
                action, last_start = import_reference(
                    context, armature, bpy.path.abspath(settings.dump), bpy.path.abspath(settings.reference_animation),
                    settings.reference_clip, cycles=settings.reference_cycles or None,
                    report=lambda m: self.report({"INFO"}, m))
            except Exception as error:
                self.report({"ERROR"}, str(error))
                return {"CANCELLED"}
            self.report({"INFO"}, "%s: bake the cloth, then export with <baked action>=%s@%g" % (
                action.name, settings.reference_clip, last_start))
            return {"FINISHED"}

    class YSM_PT_panel(bpy.types.Panel):
        bl_label = "YSM cloth bake"
        bl_space_type = "VIEW_3D"
        bl_region_type = "UI"
        bl_category = "YSM"

        def draw(self, context):
            settings = context.scene.ysm_bake
            layout = self.layout
            layout.prop(settings, "dump")
            box = layout.box()
            box.label(text="Reference body motion")
            box.prop(settings, "reference_animation")
            box.prop(settings, "reference_clip")
            box.prop(settings, "reference_cycles")
            box.operator(YSM_OT_import_reference.bl_idname)
            box = layout.box()
            box.label(text="Export")
            box.prop(settings, "overlay")
            box.prop(settings, "mappings")
            box.prop(settings, "kinds")
            box.prop(settings, "selected_only")
            box.prop(settings, "positions")
            box.prop(settings, "rate")
            box.prop(settings, "tolerance")
            box.operator(YSM_OT_bake_export.bl_idname)

    def _menu(self, context):
        self.layout.operator(YSM_OT_bake_export.bl_idname, text="YSM cloth bake (.animation.json)")

    _CLASSES = (YSM_PG_settings, YSM_OT_bake_export, YSM_OT_import_reference, YSM_PT_panel)

    def register():
        for cls in _CLASSES:
            bpy.utils.register_class(cls)
        bpy.types.Scene.ysm_bake = bpy.props.PointerProperty(type=YSM_PG_settings)
        bpy.types.TOPBAR_MT_file_export.append(_menu)

    def unregister():
        bpy.types.TOPBAR_MT_file_export.remove(_menu)
        del bpy.types.Scene.ysm_bake
        for cls in reversed(_CLASSES):
            bpy.utils.unregister_class(cls)


def _cli(argv):
    """blender -b scene.blend --python ysm_bake_export.py -- --dump X.dump.json --out .../main.animation.json
    --map walk_cloth=walk --map run_cloth=run [--armature NAME] [--kinds skirt,cloth] [--rate 20] [--positions]"""
    import argparse
    parser = argparse.ArgumentParser(prog="ysm_bake_export.py")
    parser.add_argument("--dump", required=True)
    parser.add_argument("--out", required=True)
    parser.add_argument("--map", action="append", default=[], help="action=clip (repeatable)")
    parser.add_argument("--armature")
    parser.add_argument("--kinds", default=",".join(DEFAULT_KINDS))
    parser.add_argument("--rate", type=float)
    parser.add_argument("--tolerance", type=float, default=0.05)
    parser.add_argument("--positions", action="store_true")
    parser.add_argument("--strand-tops", action="store_true",
                        help="also bake each strand's top joint (folds waistbands over; off by default)")
    parser.add_argument("--names", help="JSON file {ysm bone: blender bone} for bones named differently")
    args = parser.parse_args(argv)
    armature = bpy.data.objects[args.armature] if args.armature else next(
        o for o in bpy.data.objects if o.type == "ARMATURE")
    overrides = {}
    if args.names:
        with open(args.names, "r", encoding="utf-8") as f:
            overrides = json.load(f)
    summary = bake_to_overlay(bpy.context, armature, args.dump, args.out, _parse_mappings(";".join(args.map)),
                              tuple(k.strip() for k in args.kinds.split(",") if k.strip()), False,
                              BakeOptions(rate=args.rate, rotation_tolerance=args.tolerance,
                                          positions=args.positions, strand_tops=args.strand_tops), overrides)
    print(json.dumps({k: v for k, v in summary.items() if k != "report"}, ensure_ascii=False, indent=1))


if __name__ == "__main__" and bpy is not None:
    if "--" in sys.argv:
        _cli(sys.argv[sys.argv.index("--") + 1:])
    else:
        register()
