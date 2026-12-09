#!/usr/bin/env python3
"""Offline before/after evidence for the shadow combination and the iris filter of npr_character.fsh (0.8.54), on Mesa
llvmpipe (EGL surfaceless; no Minecraft, no Java): the shipped programs of a git revision (--rev, default 7e32b80 =
the 0.8.52/0.8.53 shaders) against the working tree, with the inputs NprRenderer sets for a FULL character.

Scenes (a test figure in view space as tools/distance_grade_eval.py, built of ellipsoids: head with a hair cap and
bangs, neck, jacket, arms hanging beside it, trousers; procedural ramps, no package):
  a  shader pack at noon, the key light from her right-front (so her arms and bangs shade her), her self-shadow map
     along it; the pack's sun shadow map (YSM draws her into it: packShadowCast) and SSAO depth (her prepass, the
     ground, the occluders): her own body only (sun from behind, high), a wall 0.3 blocks beside her with the sun low
     behind it, a leaf roof 2.6 blocks up over her. Numbers from debugView 5: her pixels the pack map shades, her own-
     body AO, and the self-shadow's contrast (self-shadowed / self-lit luminance) in the shade and in the sun.
  b  cave (sky light 0, block light 12) and a clear night under open sky, the same key, the AO depth with the ground
     and a wall behind her: what the self-shadow (Y at strength 1e-6 against 1) and the AO change.
  c  self-shadow acne: the camera-follow key at 4 and 9 blocks (maps of 512 and 256 texels): lit pixels (N.L > 0.15
     and Y = 1 on a 4x finer map) whose Y < 0.98.
  d  Pelica's iris (iris_01 texture, matcap and Eye-material params from models-v14/pelica/pelica.vrm; the disc and
     catchlight polygons of its mesh) in an atlas sampled as YSM uploads it (5 levels, NEAREST_MIPMAP_LINEAR, the
     384-texel region of a 512 texture packed at ~0.75), the matcap without mips before and with them after, 4 to 32 px
     across, panned 1/8 px per frame for 16 frames: flicker = mean |L(t) - L(t-1)| of the displayed luminance over the
     iris pixels, and the rms error against the same frames rendered 8 x 8 finer and box-filtered (a supersampled
     reference); variants attribute it (parallax, catchlight terms, matcap, iris params, irisFilter off).

  python3 tools/shade_eval.py [--rev 7e32b80] [--out ~/ysm/handoff/NprShade-evidence] [--only a,b,c,d]
Writes <out>/shade_<scene>.png and <out>/numbers.txt.
"""
import argparse
import ctypes
import json
import math
import os
import struct
import sys
from io import BytesIO

import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import distance_grade_eval as dge  # noqa: E402

dge.W, dge.H = 1280, 720  # Renderer and uniforms read these module globals
W, H = dge.W, dge.H
LUM = dge.LUM
GL_TEXTURE_2D, GL_FRAMEBUFFER, GL_RGBA, GL_FLOAT, GL_RED = 0x0DE1, 0x8D40, 0x1908, 0x1406, 0x1903
VRM = os.path.expanduser('~/ysm/efdata/models-v14/pelica/pelica.vrm')

# atlas: 1024^2, 64^2 colour blocks per material, the iris region at (512, 512) 384^2; class map blue per material
ATLAS = 1024
MATERIALS = [('skin', (0.98, 0.87, 0.80), 150), ('hair', (0.62, 0.47, 0.44), 125), ('jacket', (0.88, 0.88, 0.92), 10),
             ('trousers', (0.20, 0.22, 0.32), 10), ('wall', (0.5, 0.5, 0.5), 10)]
SKIN, HAIR, JACKET, TROUSERS, WALL = range(5)
IRIS_AT, IRIS_SIZE = 512, 384
IRIS_RECT = (IRIS_AT / ATLAS, IRIS_AT / ATLAS, IRIS_SIZE / ATLAS, IRIS_SIZE / ATLAS)


def mat_uv(m):
    return ((64 * (m % 8) + 32) / ATLAS, (64 * (m // 8) + 32) / ATLAS)


# ---------------------------------------------------------------- geometry
def ellipsoid(center, radii, mat, keep=None, n_lon=48, n_lat=24):
    """Triangles (3 positions, 3 normals, material) of an ellipsoid, outward winding; keep(u) filters by the unit-sphere
    direction of the triangle centre."""
    c, r = np.array(center, float), np.array(radii, float)
    tris = []
    for i in range(n_lat):
        t0, t1 = math.pi * i / n_lat, math.pi * (i + 1) / n_lat
        for j in range(n_lon):
            p0, p1 = 2 * math.pi * j / n_lon, 2 * math.pi * (j + 1) / n_lon
            quad = [(t0, p0), (t1, p0), (t1, p1), (t0, p1)]
            for a, b, d in ((0, 1, 2), (0, 2, 3)):
                us = [np.array([math.sin(t) * math.sin(p), math.cos(t), math.sin(t) * math.cos(p)])
                      for t, p in (quad[a], quad[b], quad[d])]
                pos = [c + r * u for u in us]
                if np.linalg.norm(np.cross(pos[1] - pos[0], pos[2] - pos[0])) < 1e-12:
                    continue
                uc = sum(us) / 3.0
                if keep is not None and not keep(uc):
                    continue
                nrm = [u / r / np.linalg.norm(u / r) for u in us]
                if np.dot(np.cross(pos[1] - pos[0], pos[2] - pos[0]), sum(pos) / 3.0 - c) < 0:
                    pos[1], pos[2], nrm[1], nrm[2] = pos[2], pos[1], nrm[2], nrm[1]
                tris.append((pos, nrm, mat))
    return tris


def box(lo, hi, mat):
    lo, hi = np.array(lo, float), np.array(hi, float)
    tris = []
    for axis in range(3):
        for side in (0, 1):
            n = np.zeros(3)
            n[axis] = 1.0 if side else -1.0
            a, b = [k for k in range(3) if k != axis]
            corners = []
            for ua, ub in ((0, 0), (1, 0), (1, 1), (0, 1)):
                p = np.where([True] * 3, lo, lo).copy()
                p[axis] = hi[axis] if side else lo[axis]
                p[a] = hi[a] if ua else lo[a]
                p[b] = hi[b] if ub else lo[b]
                corners.append(p)
            for i0, i1, i2 in ((0, 1, 2), (0, 2, 3)):
                pos = [corners[i0], corners[i1], corners[i2]]
                if np.dot(np.cross(pos[1] - pos[0], pos[2] - pos[0]), n) < 0:
                    pos[1], pos[2] = pos[2], pos[1]
                tris.append((pos, [n, n, n], mat))
    return tris


def figure(feet):
    """The test figure standing at `feet` (view space), facing the camera (+z)."""
    f = np.array(feet, float)
    head_c = f + (0, 1.60, 0)
    parts = []
    parts += ellipsoid(head_c, (0.105, 0.125, 0.11), SKIN)
    # hair: a cap over the top and back, bangs down to the brows in front (they shade the forehead along the key)
    parts += ellipsoid(head_c + (0, 0.015, -0.004), (0.122, 0.14, 0.128), HAIR,
                       keep=lambda u: u[1] > 0.32 or u[2] < -0.25 or (u[2] > 0 and u[1] > 0.1 and abs(u[0]) < 0.8))
    parts += ellipsoid(f + (0, 1.44, 0), (0.045, 0.08, 0.045), SKIN)
    parts += ellipsoid(f + (0, 1.13, 0), (0.19, 0.30, 0.12), JACKET)
    for s in (-1, 1):
        parts += ellipsoid(f + (s * 0.245, 1.12, 0.02), (0.05, 0.31, 0.05), SKIN)
        parts += ellipsoid(f + (s * 0.09, 0.45, 0), (0.075, 0.45, 0.075), TROUSERS)
    return parts


def rows(tris, sky, block, cls_of=None):
    """Vertex rows (n, 17) as npr_character.vsh reads them."""
    out = []
    for pos, nrm, mat in tris:
        u, v = mat_uv(mat)
        for p, n in zip(pos, nrm):
            out.append([*p, 1, 1, 1, 1, u, v, 0, 10, block * 16, sky * 16, *n, 0])
    return np.array(out, dtype=np.float32)


def look_at(eye, target, up=(0.0, 1.0, 0.0)):
    eye, target, up = (np.array(x, float) for x in (eye, target, up))
    z = eye - target
    z /= np.linalg.norm(z)
    x = np.cross(up, z)
    if np.linalg.norm(x) < 1e-6:
        x = np.cross((1.0, 0.0, 0.0), z)
    x /= np.linalg.norm(x)
    y = np.cross(z, x)
    m = np.eye(4)
    m[0, :3], m[1, :3], m[2, :3] = x, y, z
    m[:3, 3] = -m[:3, :3] @ eye
    return m


def ortho(r, near, far):
    m = np.eye(4)
    m[0, 0] = m[1, 1] = 1.0 / r
    m[2, 2] = -2.0 / (far - near)
    m[2, 3] = -(far + near) / (far - near)
    return m


# ---------------------------------------------------------------- GL
DEPTH_VSH = """#version 150
in vec3 Position;
in vec2 UV0;
uniform mat4 MVP;
out vec2 uv;
void main() { gl_Position = MVP * vec4(Position, 1.0); uv = UV0; }
"""
DEPTH_FSH = """#version 150
uniform sampler2D ClassMap;
uniform float SkipEye;
in vec2 uv;
out vec4 caster;
void main() {
    float b = texture(ClassMap, uv).b * 255.0;
    if (SkipEye > 0.5 && abs(b - 5.0) < 2.5) discard;
    caster = vec4(gl_FragCoord.z + (b >= 155.0 ? 2.0 : 0.0));
}
"""


class Gl(dge.Renderer):
    def __init__(self):
        super().__init__()
        u, i, f = ctypes.c_uint, ctypes.c_int, ctypes.c_float
        fn = self.gl.fn
        self.gen_fbo = fn('glGenFramebuffers', None, i, ctypes.POINTER(u))
        self.bind_fbo = fn('glBindFramebuffer', None, u, u)
        self.fbo_tex = fn('glFramebufferTexture2D', None, u, u, u, u, i)
        self.gen_rb = fn('glGenRenderbuffers', None, i, ctypes.POINTER(u))
        self.bind_rb = fn('glBindRenderbuffer', None, u, u)
        self.rb_storage = fn('glRenderbufferStorage', None, u, u, i, i)
        self.fbo_rb = fn('glFramebufferRenderbuffer', None, u, u, u, u)
        self.gen_mip = fn('glGenerateMipmap', None, u)
        self.scissor = fn('glScissor', None, i, i, i, i)
        self.bind_attrib = fn('glBindAttribLocation', None, u, u, ctypes.c_char_p)
        self.tex_sub = fn('glTexSubImage2D', None, u, i, i, i, i, i, u, u, ctypes.c_void_p)
        self.u1f_ = fn('glUniform1f', None, i, f)
        self.main_fbo = ctypes.c_int()
        fn('glGetIntegerv', None, u, ctypes.POINTER(i))(0x8CA6, ctypes.byref(self.main_fbo))  # FRAMEBUFFER_BINDING
        self.targets = {}
        prog = self.create_program()
        for kind, src in ((0x8B31, DEPTH_VSH), (0x8B30, DEPTH_FSH)):
            sh = self.create_shader(kind)
            s = ctypes.c_char_p(src.encode())
            self.shader_source(sh, 1, ctypes.byref(s), None)
            self.compile(sh)
            self.attach(prog, sh)
        self.bind_attrib(prog, 0, b'Position')
        self.bind_attrib(prog, 2, b'UV0')
        self.link(prog)
        ok = i()
        self.program_iv(prog, 0x8B82, ctypes.byref(ok))
        if not ok.value:
            raise RuntimeError('depth program')
        self.depth_prog = prog

    def tex_unit(self, unit):
        u = ctypes.c_uint
        if unit not in self.textures:
            t = u()
            self.gen_textures(1, ctypes.byref(t))
            self.textures[unit] = t.value
        return self.textures[unit]

    def atlas(self, rgba, levels=4):
        """Sampler0 as YSM uploads a model texture: RGBA8 with generated mips 1..levels, NEAREST_MIPMAP_LINEAR."""
        t = self.tex_unit(0)
        self.active_texture(0x84C0)
        self.bind_texture(GL_TEXTURE_2D, t)
        data = np.ascontiguousarray(np.clip(np.round(rgba * 255.0), 0, 255).astype(np.uint8))
        h, w = rgba.shape[:2]
        self.tex_image(GL_TEXTURE_2D, 0, 0x8058, w, h, 0, GL_RGBA, 0x1401, data.ctypes.data)
        self.tex_param(GL_TEXTURE_2D, 0x813D, levels)  # MAX_LEVEL
        self.gen_mip(GL_TEXTURE_2D)
        self.tex_param(GL_TEXTURE_2D, 0x2801, 0x2702)  # MIN NEAREST_MIPMAP_LINEAR
        self.tex_param(GL_TEXTURE_2D, 0x2800, 0x2600)  # MAG NEAREST
        self.tex_param(GL_TEXTURE_2D, 0x2802, 0x2901)  # repeat
        self.tex_param(GL_TEXTURE_2D, 0x2803, 0x2901)

    def matcap(self, rgba, mips):
        """Sampler9 as the package uploads the iris matcap: LINEAR, and from 0.8.54 with mipmaps (trilinear)."""
        t = self.tex_unit(9)
        self.active_texture(0x84C0 + 9)
        self.bind_texture(GL_TEXTURE_2D, t)
        data = np.ascontiguousarray(np.clip(np.round(rgba * 255.0), 0, 255).astype(np.uint8))
        h, w = rgba.shape[:2]
        self.tex_image(GL_TEXTURE_2D, 0, 0x8058, w, h, 0, GL_RGBA, 0x1401, data.ctypes.data)
        self.tex_param(GL_TEXTURE_2D, 0x813D, int(math.log2(max(w, h))) if mips else 0)  # MAX_LEVEL
        if mips:
            self.gen_mip(GL_TEXTURE_2D)
        self.tex_param(GL_TEXTURE_2D, 0x2801, 0x2703 if mips else 0x2601)  # LINEAR_MIPMAP_LINEAR / LINEAR
        self.tex_param(GL_TEXTURE_2D, 0x2800, 0x2601)
        self.tex_param(GL_TEXTURE_2D, 0x2802, 0x812F)
        self.tex_param(GL_TEXTURE_2D, 0x2803, 0x812F)
        self.active_texture(0x84C0)

    def target(self, unit, w, h, linear):
        """An R32F texture on `unit` with a framebuffer (+ depth) to render casters into."""
        key = (unit, w, h)
        if key in self.targets:
            return self.targets[key]
        u = ctypes.c_uint
        t = self.tex_unit(unit)
        self.active_texture(0x84C0 + unit)
        self.bind_texture(GL_TEXTURE_2D, t)
        self.tex_image(GL_TEXTURE_2D, 0, 0x822E, w, h, 0, GL_RED, GL_FLOAT, None)  # R32F
        filt = 0x2601 if linear else 0x2600
        self.tex_param(GL_TEXTURE_2D, 0x2801, filt)
        self.tex_param(GL_TEXTURE_2D, 0x2800, filt)
        self.tex_param(GL_TEXTURE_2D, 0x2802, 0x812F)
        self.tex_param(GL_TEXTURE_2D, 0x2803, 0x812F)
        self.active_texture(0x84C0)
        fbo, rb = u(), u()
        self.gen_fbo(1, ctypes.byref(fbo))
        self.gen_rb(1, ctypes.byref(rb))
        self.bind_rb(0x8D41, rb)
        self.rb_storage(0x8D41, 0x8CAC, w, h)  # DEPTH_COMPONENT32F
        self.bind_fbo(GL_FRAMEBUFFER, fbo)
        self.fbo_tex(GL_FRAMEBUFFER, 0x8CE0, GL_TEXTURE_2D, t, 0)
        self.fbo_rb(GL_FRAMEBUFFER, 0x8D00, 0x8D41, rb)
        self.bind_fbo(GL_FRAMEBUFFER, self.main_fbo.value)
        self.targets[key] = fbo.value
        return fbo.value

    def casters(self, unit, w, h, linear, verts, mvp, viewport, skip_eye):
        fbo = self.target(unit, w, h, linear)
        self.bind_fbo(GL_FRAMEBUFFER, fbo)
        self.viewport(0, 0, w, h)
        self.clear_color(1, 1, 1, 1)
        self.clear(0x4100)
        self.viewport(*viewport)
        self.use(self.depth_prog)
        self.umat4(self.uloc(self.depth_prog, b'MVP'), 1, 0, np.ascontiguousarray(mvp.T, np.float32).ctypes.data)
        self.u1i(self.uloc(self.depth_prog, b'ClassMap'), 3)
        self.u1f_(self.uloc(self.depth_prog, b'SkipEye'), 1.0 if skip_eye else 0.0)
        self.bind_buffer(0x8892, self.vbo)
        self.buffer_data(0x8892, verts.nbytes, verts.ctypes.data, 0x88E4)
        for loc, size, off in ((0, 3, 0), (2, 2, 7)):
            self.enable_attrib(loc)
            self.attrib_ptr(loc, size, 0x1406, 0, 68, ctypes.c_void_p(off * 4))
        self.enable(0x0B71)
        self.depth_func(0x0201)  # LESS
        self.depth_mask(1)
        self.disable(0x0B44)
        self.draw_arrays(0x0004, 0, len(verts))
        self.bind_fbo(GL_FRAMEBUFFER, self.main_fbo.value)
        self.viewport(0, 0, W, H)
        err = self.get_error()
        if err:
            raise RuntimeError('GL error 0x%x (casters)' % err)


# ---------------------------------------------------------------- inputs
def build_atlas(iris_rgb=None):
    rgba = np.zeros((ATLAS, ATLAS, 4))
    cls = np.zeros((ATLAS, ATLAS, 4))
    rgba[..., 3] = 1.0
    cls[..., 3] = 1.0
    for m, (_, c, code) in enumerate(MATERIALS):
        x, y = 64 * (m % 8), 64 * (m // 8)
        rgba[y:y + 64, x:x + 64, :3] = c
        cls[y:y + 64, x:x + 64] = (0.8, 0.8, code / 255.0, 1.0)
    if iris_rgb is not None:
        rgba[IRIS_AT:IRIS_AT + IRIS_SIZE, IRIS_AT:IRIS_AT + IRIS_SIZE, :3] = iris_rgb
        cls[IRIS_AT:IRIS_AT + IRIS_SIZE, IRIS_AT:IRIS_AT + IRIS_SIZE] = (0.8, 0.8, 5 / 255.0, 1.0)
    return rgba, cls


def self_shadow(r, verts, light, size_frac, want=1536, margin=0.02):
    """SelfShadow.render: light frame, box fit, the corner of `want`^2 at 2 texels per pixel of her height."""
    az = np.asarray(light, float) / np.linalg.norm(light)
    ax = np.cross((0.0, 1.0, 0.0), az)
    ax /= np.linalg.norm(ax)
    ay = np.cross(az, ax)
    ay /= np.linalg.norm(ay)
    p = verts[:, :3].astype(np.float64)
    bx, by, bz = p @ ax, p @ ay, p @ az
    cx, hx = 0.5 * (bx.min() + bx.max()), 0.5 * (bx.max() - bx.min()) + margin
    cy, hy = 0.5 * (by.min() + by.max()), 0.5 * (by.max() - by.min()) + margin
    near = bz.max() + margin
    rng = near - bz.min() + margin
    caster = np.eye(4)
    caster[0] = (*(ax / hx), -cx / hx)
    caster[1] = (*(ay / hy), -cy / hy)
    caster[2] = (*(-2 * az / rng), 2 * near / rng - 1)
    used = min(want, max(256, (int(math.ceil(size_frac * H * 2.0)) + 63) & ~63))
    k = used / want
    s = np.diag([k, k, 1.0, 1.0])
    t = np.eye(4)
    t[:3, 3] = 0.5
    half = np.diag([0.5, 0.5, 0.5, 1.0])
    receiver = s @ t @ half @ caster
    r.casters(13, want, want, False, verts, caster, (0, 0, used, used), True)
    texel = 2.0 * max(hx, hy) / used
    return receiver, k, texel, used


def frame_uniforms(cond, proj, extra):
    u = dge.uniforms(cond, proj, 0, False, dict(dge.GRADE, strength=0.0))
    u.update({'LightDirView': dge.key_view(), 'ShadowDistort': (1.0, math.e, 0.0, 1.0), 'ViewToPlayer': np.eye(3),
              'SceneShadow2': (0.85, 0, 0, 0), 'Globals2': (1, 1, 0, 0),
              'ShadowCombine': (1.0, 0.15, 0.0, 1.0), 'IrisFilter': (1.0, 0.0, 4.0, 0.0)})
    u.update(extra)
    return u


def legacy(u):
    """The A/B keys off (singleShadow, shadowFilter, aoSelfOcclusion true, irisFilter): 0.8.53's shading."""
    fit = tuple(u.get('SelfShadowFit', (1.0, 0.0, 0.0, 0.0)))
    return dict(u, ShadowCombine=(0.0, 0.15, 0.0, 0.0), SelfShadowFit=(fit[0], fit[1], 0.0, 0.0),
                IrisFilter=(0.0, 0.0, 4.0, 0.0))


def same(a, b):
    """Largest colour/opacity difference of two renders (0 = bit-identical)."""
    return float(np.abs(a - b).max())


def draw_records(r, head, exposure):
    draw = np.zeros(128 * 32, dtype=np.float32)
    draw[0:16] = np.eye(4, dtype=np.float32).flatten()
    draw[16:32] = (-1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, *head, exposure)
    rain = np.zeros(128 * 20, dtype=np.float32)
    rain[12:16] = (0, -10, 0, -1000.0)
    rain[0:4] = (1, 0, 0, -1)
    for buf, data, binding in ((r.ubo_draw, draw, 13), (r.ubo_rain, rain, 14)):
        r.bind_buffer(0x8A11, buf)
        r.buffer_data(0x8A11, data.nbytes, data.ctypes.data, 0x88E4)
        r.bind_base(0x8A11, binding, buf)


def render(r, prog, verts, uni, clear=(0, 0, 0, 0)):
    r.clear_color(*clear)
    r.clear(0x4100)
    r.draw(prog, verts, uni, False)
    return r.read((0, 0, W, H))


def lum(img):
    return img[..., :3] @ LUM


def over(img, bg):
    a = img[..., 3:4]
    return img[..., :3] * a + np.asarray(bg) * (1 - a)


def crop_box(mask, pad=6):
    ys, xs = np.nonzero(mask)
    return max(ys.min() - pad, 0), min(ys.max() + pad + 1, H), max(xs.min() - pad, 0), min(xs.max() + pad + 1, W)


def save_sheet(path, panels, labels=None, scale=1):
    """Panels side by side (same height), optional nearest upscale."""
    hmax = max(p.shape[0] for p in panels)
    cols = []
    for p in panels:
        q = np.zeros((hmax, p.shape[1], 3))
        q[:p.shape[0]] = p
        cols.append(q)
        cols.append(np.ones((hmax, 4, 3)))
    sheet = np.concatenate(cols[:-1], axis=1)
    if scale > 1:
        sheet = np.repeat(np.repeat(sheet, scale, axis=0), scale, axis=1)
    Image.fromarray(np.clip(np.round(sheet * 255), 0, 255).astype(np.uint8)).save(path)


# ---------------------------------------------------------------- VRM (scene d)
def load_vrm():
    with open(VRM, 'rb') as f:
        f.read(12)
        clen, _ = struct.unpack('<II', f.read(8))
        js = json.loads(f.read(clen))
        blen, _ = struct.unpack('<II', f.read(8))
        b = f.read(blen)
    return js, b


def vrm_image(js, b, idx):
    bv = js['bufferViews'][js['images'][idx]['bufferView']]
    o = bv.get('byteOffset', 0)
    return Image.open(BytesIO(b[o:o + bv['byteLength']]))


def vrm_accessor(js, b, idx):
    a = js['accessors'][idx]
    bv = js['bufferViews'][a['bufferView']]
    comp = {5126: np.float32, 5125: np.uint32, 5123: np.uint16, 5121: np.uint8}[a['componentType']]
    n = {'SCALAR': 1, 'VEC2': 2, 'VEC3': 3, 'VEC4': 4}[a['type']]
    o = bv.get('byteOffset', 0) + a.get('byteOffset', 0)
    stride = bv.get('byteStride')
    size = np.dtype(comp).itemsize * n
    if stride and stride != size:
        raw = np.frombuffer(b, np.uint8, a['count'] * stride, o).reshape(a['count'], stride)[:, :size]
        return np.frombuffer(raw.tobytes(), comp).reshape(a['count'], n).astype(np.float64)
    return np.frombuffer(b, comp, a['count'] * n, o).reshape(a['count'], n).astype(np.float64)


def pelica_iris():
    js, b = load_vrm()
    e = js['extensions']['ENDFIELD_npr']
    name = e['iris']['material']
    names = [m['name'] for m in js['materials']]
    mat = js['materials'][names.index(name)]
    tex = js['textures'][mat['pbrMetallicRoughness']['baseColorTexture']['index']]['source']
    img = vrm_image(js, b, tex).convert('RGB').resize((IRIS_SIZE, IRIS_SIZE), Image.BOX)
    p = e['materials'][name]['params']
    matcap = np.asarray(vrm_image(js, b, e['iris']['matcap']['image']).convert('RGBA'), np.float64) / 255
    tris = []
    for mesh in js['meshes']:
        for prim in mesh['primitives']:
            if prim.get('material') is not None and names[prim['material']] == name:
                P = vrm_accessor(js, b, prim['attributes']['POSITION'])
                UV = vrm_accessor(js, b, prim['attributes']['TEXCOORD_0'])
                I = vrm_accessor(js, b, prim['indices']).astype(np.int64).reshape(-1, 3)
                tris.append((P, UV, I))
    P, UV, I = tris[0]
    r2 = ((UV - 0.5) ** 2).sum(1)
    eye = np.array([t for t in I if P[t, 0].mean() > 0])  # the eye at +x (her left)
    disc = (r2 < 0.27) & (P[:, 0] > 0)
    centre = P[disc].mean(0)
    width = P[disc, 0].max() - P[disc, 0].min()
    return dict(rgb=np.asarray(img, np.float64) / 255, matcap=matcap, P=P, UV=UV, I=eye, centre=centre, width=width,
                params=(p.get('_ParallaxScale', 0.0), min(max(p.get('_EyeHighLight', 0.0), 0.0), 1.0),
                        p['_BaseColor'][3], 1.0),
                highlight=p['_EyeHighLightColor'][:3], scatter=p['_EyeScatteringColor'][:3],
                matcap_color=e['iris']['matcapColor'], matcap_scale=e['iris'].get('matcapNormalScale', 1.0))


# ---------------------------------------------------------------- scenes
def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--rev', default='7e32b80')
    ap.add_argument('--out', default=os.path.expanduser('~/ysm/handoff/NprShade-evidence'))
    ap.add_argument('--only', default='a,b,c,d')
    args = ap.parse_args()
    os.makedirs(args.out, exist_ok=True)
    only = set(args.only.split(','))
    r = Gl()
    progs = {}
    for label, read in (('before', dge.reader(args.rev)), ('after', dge.reader(None))):
        progs[label] = r.program(label, dge.inline('core/npr_character.vsh', read),
                                 dge.inline('core/npr_character.fsh', read))
    r.texture(4, 256, 8, dge.ramp_atlas(), linear=True)
    proj = dge.perspective(dge.FOV, W / H)
    lines = []

    def log(s=''):
        print(s, flush=True)
        lines.append(s)

    log('shade eval: before = %s, after = working tree; %dx%d, FOV %g' % (args.rev, W, H, dge.FOV))
    rgba, cls = build_atlas()
    r.atlas(rgba)
    r.texture(3, ATLAS, ATLAS, cls)

    def lightmap(cond):
        lm = np.concatenate([cond['lm'], np.ones((16, 16, 1))], axis=2)
        r.texture(2, 16, 16, lm)

    def figure_setup(dist, cond, sky, block, extra_world=()):
        feet = np.array([0.0, -dge.EYE, -dist])
        verts = rows(figure(feet), sky, block)
        flat = [t for part in extra_world for t in part]
        world = rows(flat, sky, block) if flat else np.zeros((0, 17), np.float32)
        head = feet + (0, 1.60, 0)
        draw_records(r, head, cond['exposure'])
        lightmap(cond)
        clip = proj @ np.append(head + (0, 0.25, 0), 1.0)
        top = clip[1] / clip[3]
        clip = proj @ np.append(feet, 1.0)
        size = 0.5 * (top - clip[1] / clip[3])  # her projected height, fraction of the screen
        return feet, verts, world, size

    def pack_map(verts, world, sun, centre, res=2048, radius=4.0):
        mv = look_at(centre + sun * 40.0, centre)
        pr = ortho(radius, 1.0, 81.0)
        allv = np.concatenate([verts, world]) if len(world) else verts
        r.casters(10, res, res, True, allv, pr @ mv, (0, 0, res, res), False)
        return mv, pr

    def scene_depth(verts, world):
        allv = np.concatenate([verts, world]) if len(world) else verts
        r.casters(14, W, H, False, allv, proj, (0, 0, W, H), False)

    # the key light of scenes a and b: from her right-front, above (her arms and bangs then shade her visibly); the
    # camera-follow key (characterLight 1) lights her almost from the camera and shows few self-shadows
    side_key = np.array([-0.8, 0.45, 0.4]) / np.linalg.norm([-0.8, 0.45, 0.4])

    def contrast(img, dbg_y, sel):
        """Luminance of her self-shadowed (Y < 0.3) over her self-lit (Y > 0.95) pixels within sel; None if too few."""
        y = lum(img)
        a, b = sel & (dbg_y > 0.95), sel & (dbg_y < 0.3)
        return (y[b].mean() / y[a].mean(), a.sum(), b.sum()) if a.sum() > 20 and b.sum() > 20 else None

    # ---- a: shader pack --------------------------------------------------------------------------------------------
    if 'a' in only:
        cond = dge.condition('noon', 6000, 0, 0, 15, 0)
        log()
        log('== a: shader pack at noon; key %s (her right-front, above); her self-shadow map along it' % (
            np.round(side_key, 2)))
        dist = 3.2
        ground = box((-6, -dge.EYE - 0.2, -dist - 6), (6, -dge.EYE, -dist + 6), WALL)
        # a wall 0.3 blocks from her left arm, the sun low behind it; a leaf roof 2.6 blocks up over all of her
        wall = box((0.6, -dge.EYE - 0.5, -dist - 2.0), (0.9, -dge.EYE + 3.0, -dist + 2.0), WALL)
        roof = box((-3, -dge.EYE + 2.6, -dist - 3), (3, -dge.EYE + 2.8, -dist + 3), WALL)
        variants = [('own body only', np.array([0.3, 0.9, -0.3]), [ground]),
                    ('wall at 0.3 block', np.array([0.85, 0.5, 0.15]), [ground, wall]),
                    ('leaf roof shade', np.array([0.2, 0.95, 0.25]), [ground, roof])]
        panels = []
        for variant, sun, extra in variants:
            sun = sun / np.linalg.norm(sun)
            feet, verts, world, size = figure_setup(dist, cond, 15, 0, extra)
            receiver, k, texel, used = self_shadow(r, verts, side_key, size)
            mv, pr = pack_map(verts, world, sun, feet + (0, 1.0, 0))
            scene_depth(verts, world)
            base = frame_uniforms(cond, proj, {
                'LightDirView': side_key, 'SceneShadow': (0.5, 1.0, 80.0, 1.5), 'ShadowMV': mv, 'ShadowProj': pr,
                'SelfShadowMat': receiver, 'SelfShadowParams': (1.0, 0.006, 0.004, 1.0),
                'SelfShadowFit': (k, texel, 1.0, 0.0), 'AoParams': (1.0, 2.0, 0.0, 0.0)})
            imgs = {}
            for label in ('before', 'after'):
                imgs[label] = render(r, progs[label], verts, base)
                imgs[label + ' dbg'] = render(r, progs[label], verts, dict(base, DebugView=5.0))
            mask = imgs['before'][..., 3] > 0.5
            y0, y1, x0, x1 = crop_box(mask)
            log('  %s (sun %s):' % (variant, np.round(sun, 2)))
            for label in ('before', 'after'):
                dbg = imgs[label + ' dbg'][mask]
                y = lum(imgs[label][mask])
                line = '    %-6s pack map X < 0.99 on %5.1f%% of her px, < 0.6 on %5.1f%%; Y < 0.5 on %4.1f%%; AO < 0.9 ' \
                       'on %5.1f%%; luminance mean %.3f, spread (std) %.3f' % (
                           label, 100 * (dbg[:, 2] < 0.99).mean(), 100 * (dbg[:, 2] < 0.6).mean(),
                           100 * (dbg[:, 0] < 0.5).mean(), 100 * (dbg[:, 1] < 0.9).mean(), y.mean(), y.std())
                # the self-shadow's contrast where the pack's map shades her (X < 0.6, after's map) and in the sun
                xmap = imgs['after dbg'][mask][:, 2]
                for region, sel in (('in the shade', xmap < 0.6), ('in the sun', xmap > 0.99)):
                    c = contrast(imgs[label][mask], imgs['after dbg'][mask][:, 0], sel)
                    if c:
                        line += '; Y contrast %s %.2f' % (region, c[0])
                log(line)
            log('    after with the A/B keys off vs before: max difference %.6f' % same(
                render(r, progs['after'], verts, legacy(base)), imgs['before']))
            sky = np.array([0.55, 0.7, 0.95])
            for label in ('before', 'after'):
                panels.append(over(imgs[label], sky)[y0:y1, x0:x1])
                dbg = imgs[label + ' dbg'][..., :3].copy()
                dbg[~mask] = 0.15
                panels.append(dbg[y0:y1, x0:x1])
        save_sheet(os.path.join(args.out, 'shade_a_pack.png'), panels)
        log('  shade_a_pack.png: per variant (own body only | wall at 0.3 block | leaf roof shade): before, before '
            'debugView 5 (r self-shadow Y, g AO, b pack map X), after, after debugView 5')
        log('  (Y contrast = luminance of her self-shadowed / self-lit pixels; 1 = the self-shadow does not show)')

    # ---- b: cave and night -----------------------------------------------------------------------------------------
    if 'b' in only:
        log()
        log('== b: cave (sky 0, block 12) and clear night (open sky), key %s: what the self-shadow and her own AO '
            'add' % np.round(side_key, 2))
        dist = 3.2
        panels = []
        for name, day_time, sky, block in (('cave', 6000, 0, 12), ('night', 18000, 15, 0)):
            cond = dge.condition(name, day_time, 0, 0, sky, block)
            ground = box((-6, -dge.EYE - 0.2, -dist - 6), (6, -dge.EYE, -dist + 6), WALL)
            back = box((-6, -dge.EYE - 0.2, -dist - 1.2), (6, -dge.EYE + 4, -dist - 0.9), WALL)
            feet, verts, world, size = figure_setup(dist, cond, sky, block, [ground, back])
            receiver, k, texel, used = self_shadow(r, verts, side_key, size)
            scene_depth(verts, world)
            base = frame_uniforms(cond, proj, {
                'LightDirView': side_key, 'SelfShadowMat': receiver, 'SelfShadowParams': (1.0, 0.006, 0.004, 1.0),
                'SelfShadowFit': (k, texel, 1.0, 0.0), 'AoParams': (1.0, 2.0, 0.0, 0.0)})
            imgs = {}
            for label in ('before', 'after'):
                imgs[label] = render(r, progs[label], verts, base)
                # Y at strength 1e-6: the map stays bound (the after's own-body AO test reads it), Y is 1
                imgs[label + ' noY'] = render(r, progs[label], verts,
                                              dict(base, SelfShadowParams=(1e-6, 0.006, 0.004, 1.0)))
                imgs[label + ' noAO'] = render(r, progs[label], verts, dict(base, AoParams=(0, 2, 0, 0)))
                imgs[label + ' dbg'] = render(r, progs[label], verts, dict(base, DebugView=5.0))
            mask = imgs['before'][..., 3] > 0.5
            y0, y1, x0, x1 = crop_box(mask)
            for label in ('before', 'after'):
                y = lum(imgs[label][mask])
                dy = np.abs(y - lum(imgs[label + ' noY'][mask]))
                da = np.abs(y - lum(imgs[label + ' noAO'][mask]))
                c = contrast(imgs[label][mask], imgs['after dbg'][mask][:, 0], np.ones(mask.sum(), bool))
                log('  %-5s %-6s mean luminance %.3f; the self-shadow changes %5.1f%% of her px by > 0.01 (mean |d| '
                    '%.4f, max %.3f)%s; AO changes %5.1f%% by > 0.01 (mean |d| %.4f)' % (
                        name, label, y.mean(), 100 * (dy > 0.01).mean(), dy.mean(), dy.max(),
                        ', Y contrast %.2f' % c[0] if c else '', 100 * (da > 0.01).mean(), da.mean()))
            bg = np.array([0.05, 0.045, 0.04]) if name == 'cave' else np.array([0.02, 0.03, 0.06])
            for label in ('before', 'after'):
                p = over(imgs[label], bg)[y0:y1, x0:x1]
                gain = 1.0 if name == 'cave' else 2.5  # the night is dark: x2.5 for both before and after
                panels.append(np.clip(p * gain, 0, 1))
        save_sheet(os.path.join(args.out, 'shade_b_cave_night.png'), panels)
        log('  shade_b_cave_night.png: cave before, cave after, night before, night after (night display x2.5)')

    # ---- c: self-shadow acne and edges ------------------------------------------------------------------------------
    if 'c' in only:
        log()
        log('== c: self-shadow under the bangs and arms (noon, no pack): acne on lit surfaces, edges')
        cond = dge.condition('noon', 6000, 0, 0, 15, 0)
        panels = []
        for dist in (4.0, 9.0):
            feet, verts, world, size = figure_setup(dist, cond, 15, 0)
            receiver, k, texel, used = self_shadow(r, verts, dge.key_view(), size)
            base = frame_uniforms(cond, proj, {
                'SelfShadowMat': receiver, 'SelfShadowParams': (1.0, 0.006, 0.004, 1.0),
                'SelfShadowFit': (k, texel, 1.0, 0.0)})
            imgs = {label: render(r, progs[label], verts, dict(base, DebugView=5.0)) for label in ('before', 'after')}
            nl = {label: render(r, progs[label], verts, dict(base, DebugView=2.0)) for label in ('before', 'after')}
            mask = imgs['before'][..., 3] > 0.5
            # lit texels with no occluder toward the light: the open-light reference (strength 1, a map that holds only
            # the receiving part) is not available here; use N.L > 0.15 on the jacket front, arms' outer sides, legs:
            # pixels whose Y differs between a 4x finer map and this one are acne (finer map: same fit, 4x texels)
            fine = self_shadow(r, verts, dge.key_view(), min(size * 4, 3.0))
            ref = render(r, progs['after'], verts, dict(base, DebugView=5.0, SelfShadowMat=fine[0],
                                                       SelfShadowFit=(fine[1], fine[2], 1.0, 0.0)))
            self_shadow(r, verts, dge.key_view(), size)  # back to this distance's map
            y0, y1, x0, x1 = crop_box(mask)
            for label in ('before', 'after'):
                y = imgs[label][mask][:, 0]
                lit = (nl[label][mask][:, 0] * 2 - 1 > 0.15) & (ref[mask][:, 0] > 0.99)
                log('  %4.1f blocks, map %4d texels (%.1f mm): %-6s lit px with Y < 0.98: %5.2f%% of %d; Y mean on '
                    'them %.3f; px in self-shadow (Y < 0.5) %5.1f%%' % (
                        dist, used, texel * 1000, label, 100 * (y[lit] < 0.98).mean(), lit.sum(), y[lit].mean(),
                        100 * (y < 0.5).mean()))
            for label in ('before', 'after'):
                d = imgs[label][..., :3].copy()
                d[~mask] = 0.15
                panels.append(d[y0:y1, x0:x1])
        save_sheet(os.path.join(args.out, 'shade_c_selfshadow.png'), panels, scale=1)
        log('  shade_c_selfshadow.png: debugView 5 (r = Y) at 4 blocks before, after; 9 blocks before, after')

    # ---- d: iris ----------------------------------------------------------------------------------------------------
    if 'd' in only:
        log()
        iris = pelica_iris()
        log('== d: Pelica iris_01 (disc %.1f mm across; params parallax %.3f, highlight %.2f; atlas region %d texels '
            'of the 512 source), 16 frames panned 1/8 px per frame' % (
                iris['width'] * 1000, iris['params'][0], iris['params'][1], IRIS_SIZE))
        rgba, cls = build_atlas(iris['rgb'])
        r.atlas(rgba)
        r.texture(3, ATLAS, ATLAS, cls)
        log('  matcap %dx%d' % (iris['matcap'].shape[1], iris['matcap'].shape[0]))
        cond = dge.condition('noon', 6000, 0, 0, 15, 0)
        lightmap(cond)
        P, UV, I = iris['P'], iris['UV'], iris['I']
        sclera = np.array([0.93, 0.90, 0.88])
        panels = []
        for px in (4, 8, 16, 32):
            p11 = proj[1, 1]
            dist = iris['width'] * p11 * 0.5 * H / px
            centre_view = np.array([0.0, 0.0, -dist])
            vtx = []
            for t in I:
                for v in t:
                    p = P[v] - iris['centre'] + centre_view
                    u, w = UV[v]
                    au = IRIS_RECT[0] + u * IRIS_RECT[2]
                    av = IRIS_RECT[1] + w * IRIS_RECT[3]
                    vtx.append([*p, 1, 1, 1, 1, au, av, 0, 10, 0, 240, 0, 0, 1, 0])
            verts = np.array(vtx, dtype=np.float32)
            draw_records(r, centre_view, cond['exposure'])
            base = frame_uniforms(cond, proj, {
                'FaceFlags': (0, 0, 1, 1), 'IrisRect': IRIS_RECT, 'IrisParams': iris['params'],
                'IrisHighlight': iris['highlight'], 'IrisScatter': iris['scatter'],
                'HighlightVec': (0, 0, 0, iris['matcap_scale']), 'MatcapColor': iris['matcap_color'],
                'EyeSparkle': (1.5, 0.5, 1.0, 1.1), 'EyeHighlight': (0.4, 1.0), 'EyeGlow': 0.05})
            variants = [('before', 'before', {}), ('before, parallax off', 'before',
                                                   {'IrisParams': (0.0, *iris['params'][1:])}),
                        ('after', 'after', {}), ('after, catchlight terms off', 'after',
                                                 {'EyeSparkle': (0.0, 0.0, 1.0, 1.1), 'EyeHighlight': (0.0, 1.0)}),
                        ('after, matcap off', 'after', {'FaceFlags': (0, 0, 0, 1)}),
                        ('after, no iris params', 'after', {'IrisParams': (0.0, 0.0, 1.0, 0.0)}),
                        ('after, irisFilter off', 'after', {'IrisFilter': (0.0, 0.0, 4.0, 0.0)})]
            frames = {}

            def jittered(f):
                pr = proj.copy()
                pr[0, 2] -= 2.0 * (f / 8.0) / W
                pr[1, 2] -= 2.0 * (f / 16.0) / H
                return pr

            for name, label, extra in variants:
                r.matcap(iris['matcap'], label == 'after')
                seq = []
                for f in range(16):
                    pr = jittered(f)
                    seq.append(render(r, progs[label], verts, dict(base, ProjMat=pr, InvProjMat=np.linalg.inv(pr),
                                                                   **extra)))
                frames[name] = seq
            cov = np.ones((H, W), bool)
            for img in frames['before']:
                cov &= img[..., 3] > 0.99
            # reference: the same frames rendered 8 x 8 times finer (the crop's projection scaled onto an 8S x 8S
            # viewport) and box-filtered back: the iris as a supersampled renderer shows it
            y0, y1, x0, x1 = crop_box(cov, pad=3)
            side = max(y1 - y0, x1 - x0)
            y1, x1 = y0 + side, x0 + side
            cx = (0.5 * (x0 + x1)) / W * 2 - 1
            cy = (H - 0.5 * (y0 + y1)) / H * 2 - 1
            zoom = np.eye(4)
            zoom[0, 0], zoom[0, 3] = W / side, -cx * W / side
            zoom[1, 1], zoom[1, 3] = H / side, -cy * H / side
            ref = []
            r.matcap(iris['matcap'], True)
            for f in range(16):
                pr = zoom @ jittered(f)
                r.viewport(0, 0, side * 8, side * 8)
                r.clear_color(0, 0, 0, 0)
                r.clear(0x4100)
                r.draw(progs['after'], verts, dict(base, ProjMat=pr, InvProjMat=np.linalg.inv(pr)), False)
                big = r.read((0, 0, side * 8, side * 8))
                r.viewport(0, 0, W, H)
                ref.append(big.reshape(side, 8, side, 8, 4).mean(axis=(1, 3)))
            sub = cov[y0:y1, x0:x1]
            Lref = np.stack([lum(over(img, sclera)) for img in ref])
            fr = np.abs(np.diff(Lref, axis=0))[:, sub]
            log('  iris %2d px (%.2f blocks) %-28s flicker %.4f (p95 %.4f), mean luminance %.3f' % (
                px, dist, 'reference (8x8 supersampled)', fr.mean(), np.percentile(fr, 95), Lref[:, sub].mean()))
            for name, _, _ in variants:
                seq = frames[name]
                L = np.stack([lum(over(img, sclera)) for img in seq])[:, y0:y1, x0:x1]
                flick = np.abs(np.diff(L, axis=0))[:, sub]
                err = np.sqrt(((L - Lref) ** 2)[:, sub].mean())
                log('  iris %2d px (%.2f blocks) %-28s flicker %.4f (p95 %.4f), error vs reference %.4f rms, mean '
                    'luminance %.3f' % (px, dist, name, flick.mean(), np.percentile(flick, 95), err, L[:, sub].mean()))
            for name in ('before', 'after'):
                row = [over(frames[name][f], sclera)[y0:y1, x0:x1] for f in (0, 5, 10, 15)]
                panels.append((px, name, row))
            panels.append((px, 'reference', [over(ref[f], sclera) for f in (0, 5, 10, 15)]))
        # sheet: per size, before frames 0/5/10/15 then after frames, upscaled to ~96 px per eye
        out_rows = []
        for px, name, row in panels:
            s = max(1, 96 // px)
            big = [np.repeat(np.repeat(p, s, axis=0), s, axis=1) for p in row]
            hh = max(b.shape[0] for b in big)
            line = []
            for b in big:
                q = np.ones((hh, b.shape[1], 3))
                q[:b.shape[0]] = b
                line.extend([q, np.ones((hh, 4, 3))])
            out_rows.append(np.concatenate(line[:-1], axis=1))
        width = max(rw.shape[1] for rw in out_rows)
        sheet = []
        for rw in out_rows:
            q = np.ones((rw.shape[0], width, 3))
            q[:, :rw.shape[1]] = rw
            sheet.extend([q, np.ones((4, width, 3))])
        Image.fromarray(np.clip(np.round(np.concatenate(sheet[:-1]) * 255), 0, 255).astype(np.uint8)).save(
            os.path.join(args.out, 'shade_d_iris.png'))
        log('  shade_d_iris.png: per iris size (4, 8, 16, 32 px; rows before, after, 8x8 supersampled reference) frames 0, 5, 10, 15 of the '
            'pan, nearest-upscaled')
    with open(os.path.join(args.out, 'numbers.txt'), 'w') as f:
        f.write('\n'.join(lines) + '\n')


if __name__ == '__main__':
    main()
