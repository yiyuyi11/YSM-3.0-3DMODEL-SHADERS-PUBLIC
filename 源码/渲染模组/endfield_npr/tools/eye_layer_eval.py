#!/usr/bin/env python3
"""Offline before/after evidence for the eyes of imported models (eyeFilter: npr_character.fsh eyeImported/eyeLayer/
eyeTriangle, npr_eyebrow.glsl nprEyeTexel, npr_sheer.glsl nprDitherAlpha), on Mesa llvmpipe like tools/shade_eval.py
scene d (EGL surfaceless; no Minecraft, no Java): the programs of a git revision (--rev, default f406e64 = 0.8.56, at its
defaults: IrisFilter.w 2) against the working tree (at its defaults: w 3, eyeFilter with eyeGlowLayers).

Input: model folders as the import reads them (a PMX, its textures, endfield_npr.json beside it). YSM's TextureAtlas is
rebuilt for the used materials (one region per texture, colour factor and repeat; shelf packing shrunk by 0.85 until it
fits 4096; 2 clamped texels of padding; box resampling; every PMX material BLEND, its alpha dithered with the 4 x 4
Bayer pattern in region coordinates), uploaded as YSM does (4 generated mip levels, NEAREST_MIPMAP_LINEAR). One eye is
drawn in the mesh's order: the package's iris material (--iris for a package that names none), then the eye's other
materials YSM classes EYE by name (HumanoidImport EYE_NAME; layers such as Girls' Frontline 2's Eyes+; --layers names
them for such a package: YSM classes 3.1蕾米埃尔's 目 / 目光 by their eye bones), view-facing, over an opaque eye-white
background, with the body program's blending. The class map is SpecularAtlas's for those parts (half resolution from a
2048 atlas, EYE on the texels whose centre lies in an eye triangle and under its corners, the rest by colour), uploaded
with YSM's mips; --region-classes gives 0.8.55's evidence map (EYE over the parts' whole regions). Inputs as
NprRenderer sets them for the model's package (FaceFlags: the iris rectangle = the iris material's region, the
package's iris matcap with mipmaps; no iris params) and for the same model without a package (generic: no iris
rectangle, no matcap); a package without an iris draws as the generic one.

Per iris size (4 to 64 px across), 16 frames panned 1/8 px per frame (shade_eval scene d): flicker = mean
|L(t) - L(t-1)| of the displayed luminance over the iris's pixels (p95), rms error against a reference (the working
tree on the atlas without the dither, i.e. the layers' own alpha, 8 x 8 supersampled and box-filtered), mean
luminance, specks (pixels of the crop more than 0.25 brighter than the reference, per frame). Variants: the revision
unblended (its body pass ran with GL blending off in game whenever Minecraft's BlendMode cache skipped the enable,
before 0.8.57: the eye layers drawn opaque), the layers hidden (the iris alone), eyeGlowLayers off (w 2), eyeFilter 1
(colour only, the dither kept), and checks: eyeFilter off = the revision bit for bit, with and without the package.
Then an Endfield package (Pelica's iris as shade_eval scene d draws it) at the working tree's defaults against the
revision with eyeFilter off, bit for bit (--no-pelica skips it).

  python3 tools/eye_layer_eval.py MODEL_DIR [MODEL_DIR ...] [--rev f406e64] [--out DIR] [--sizes 4,8,16,32,64]
      [--iris 目 --layers 目光,目光2,目光3] [--region-classes]
Writes <out>/eyes_<folder>.png (per size: before, before unblended, after, reference frames 0/5/10/15 with the
package, then without), <out>/eyes_<folder>_closeup.png (iris 200 px: before | before unblended | after | reference)
and <out>/numbers.txt; exit status 1 on a failed check.
"""
import argparse
import ctypes
import glob
import json
import math
import os
import re
import struct
import sys

import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import distance_grade_eval as dge  # noqa: E402
import shade_eval as se  # noqa: E402  (sets dge.W/H at import; set again below, before the renderer exists)

dge.W, dge.H = 1024, 1024
W, H = dge.W, dge.H
GL_TEXTURE_2D = 0x0DE1
SCLERA = (0.93, 0.90, 0.88)
# HumanoidImport.EYE_NAME: material names YSM classes EYE
EYE_NAME = re.compile(r'(?i)瞳|眼球|白目|ハイライト|eye(?!brow|lash|lid|line)|iris|pupil')
# TextureAtlas
DITHER = np.array([0, 8, 2, 10, 12, 4, 14, 6, 3, 11, 1, 9, 15, 7, 13, 5]).reshape(4, 4)
MAX_SIZE, PADDING, OVERSHOOT, TILED_AREA = 4096, 2, 0.01, 4
MMD_TO_BLOCKS = 0.08
# IrisFilter.w of the working tree at its defaults: eyeFilter with eyeGlowLayers (NprRenderer.eyeFilterLevel)
W_AFTER = 3.0


# ---------------------------------------------------------------- PMX 2.0/2.1
def read_pmx(path):
    d = open(path, 'rb').read()
    p = 0

    def take(fmt):
        nonlocal p
        v = struct.unpack_from(fmt, d, p)
        p += struct.calcsize(fmt)
        return v if len(v) > 1 else v[0]

    assert take('<4s') == b'PMX '
    take('<f')
    g = take('<%dB' % take('<B'))
    enc = 'utf-16-le' if g[0] == 0 else 'utf-8'
    extra_uv, vsize, tsize, msize, bsize = g[1], g[2], g[3], g[4], g[5]
    idx = {1: 'b', 2: 'h', 4: 'i'}

    def text():
        nonlocal p
        k = take('<i')
        s = d[p:p + k].decode(enc, 'replace')
        p += k
        return s

    for _ in range(4):
        text()
    nv = take('<i')
    pos, nrm, uv = np.zeros((nv, 3)), np.zeros((nv, 3)), np.zeros((nv, 2))
    bone = {0: 1, 1: 2, 2: 4, 3: 2, 4: 4}
    for v in range(nv):
        x = struct.unpack_from('<8f', d, p)
        p += 32 + 16 * extra_uv
        pos[v], nrm[v], uv[v] = x[0:3], x[3:6], x[6:8]
        kind = take('<B')
        p += bone[kind] * bsize + {0: 0, 1: 4, 2: 16, 3: 4 + 36, 4: 16}[kind] + 4  # bones, weights (SDEF c/r0/r1), edge
    ni = take('<i')
    faces = np.frombuffer(d, dtype='<' + {1: 'u1', 2: 'u2', 4: 'u4'}[vsize], count=ni, offset=p).astype(np.int64)
    p += ni * vsize
    textures = [text() for _ in range(take('<i'))]
    materials = []
    first = 0
    for _ in range(take('<i')):
        name = text()
        text()
        diffuse = take('<4f')
        p += 16 + 12 + 1 + 16 + 4  # specular, ambient, flags, edge colour and size
        tex = take('<' + idx[tsize])
        take('<' + idx[tsize])
        take('<B')
        shared = take('<B')
        take('<B' if shared else '<' + idx[tsize])
        text()
        count = take('<i') // 3
        materials.append(dict(name=name, diffuse=diffuse, tex=tex, first=first, count=count))
        first += count
    return dict(pos=pos, nrm=nrm, uv=uv, faces=faces.reshape(-1, 3), textures=textures, materials=materials)


def resolve(folder, relative):
    """A texture path as YSM resolves it: backslashes, each segment case-insensitive; None when missing."""
    cur = folder
    for seg in [s for s in relative.replace('\\', '/').split('/') if s]:
        if not os.path.isdir(cur):
            return None
        hit = [n for n in os.listdir(cur) if n.lower() == seg.lower()]
        if not hit:
            return None
        cur = os.path.join(cur, hit[0])
    return cur if os.path.isfile(cur) else None


# ---------------------------------------------------------------- TextureAtlas
def build_atlas(folder, pmx, regions_wanted):
    """YSM's atlas layout for the used materials; texels (dithered and not) of the regions of `regions_wanted`
    (material indices). Returns atlas size, material -> region (x, y, w, h), and both RGBA8 atlases."""
    mats, faces = pmx['materials'], pmx['faces']
    used = [i for i, m in enumerate(mats) if m['count'] > 0]
    entries, key_of = {}, {}
    for i in used:
        m = mats[i]
        tri = faces[m['first']:m['first'] + m['count']]
        uv = pmx['uv'][tri.ravel()]
        lo, hi = uv.min(0), uv.max(0)
        u0, v0 = math.floor(lo[0] + OVERSHOOT), math.floor(lo[1] + OVERSHOOT)
        across = max(1, math.ceil(hi[0] - OVERSHOOT) - u0)
        down = max(1, math.ceil(hi[1] - OVERSHOOT) - v0)
        if across * down > 64:
            across, down, u0, v0 = 1, 1, 0, 0
        path = resolve(folder, pmx['textures'][m['tex']]) if 0 <= m['tex'] < len(pmx['textures']) else None
        size = Image.open(path).size if path else (4, 4)
        # one texture object per PMX texture index (PmxReader); a missing texture shares the null identity
        key = (m['tex'] if path else None, *m['diffuse'], across, down)
        if key not in entries:
            tw, th = size
            if across * down == 1:
                sw, sh = tw, th
            else:
                s = min(1.0, min(math.sqrt(TILED_AREA / (across * down)), MAX_SIZE / max(tw * across, th * down)))
                sw, sh = max(1, round(tw * across * s)), max(1, round(th * down * s))
            entries[key] = dict(path=path, tw=size[0], th=size[1], across=across, down=down, sw=sw, sh=sh,
                                factor=key[1:5], tile=(u0, v0))
        key_of[i] = key
    order = list(entries.values())
    scale = 1.0
    for _ in range(64):
        for e in order:
            e['w'], e['h'] = max(1, int(math.floor(e['sw'] * scale + 0.5))), max(1, int(math.floor(e['sh'] * scale + 0.5)))
        srt = sorted(order, key=lambda e: -e['h'])
        area = sum((e['w'] + 2 * PADDING) * (e['h'] + 2 * PADDING) for e in srt)
        widest = max(e['w'] + 2 * PADDING for e in srt)
        width = 1 << max(0, math.ceil(math.log2(max(widest, math.ceil(math.sqrt(area * 1.1))))))
        if width <= MAX_SIZE:
            x = y = shelf = 0
            for e in srt:
                w, h = e['w'] + 2 * PADDING, e['h'] + 2 * PADDING
                if x + w > width:
                    x, y, shelf = 0, y + shelf, 0
                e['x'], e['y'] = x + PADDING, y + PADDING
                x += w
                shelf = max(shelf, h)
            height = 1 << max(0, math.ceil(math.log2(y + shelf)))
            if height <= MAX_SIZE:
                break
        scale *= 0.85
    else:
        raise SystemExit('textures do not fit a %d atlas' % MAX_SIZE)
    dith = np.zeros((height, width, 4), np.uint8)
    true = np.zeros((height, width, 4), np.uint8)
    done = set()
    for i in regions_wanted:
        e = entries[key_of[i]]
        if id(e) in done:
            continue
        done.add(id(e))
        for target, dither in ((dith, True), (true, False)):
            texels = region_texels(e, dither)
            ys = np.arange(-PADDING, e['h'] + PADDING)
            xs = np.arange(-PADDING, e['w'] + PADDING)
            wrap = e['across'] * e['down'] > 1
            sy = np.mod(ys, e['h']) if wrap else np.clip(ys, 0, e['h'] - 1)
            sx = np.mod(xs, e['w']) if wrap else np.clip(xs, 0, e['w'] - 1)
            target[e['y'] - PADDING:e['y'] + e['h'] + PADDING, e['x'] - PADDING:e['x'] + e['w'] + PADDING] = \
                texels[sy][:, sx]
    regions = {i: (entries[key_of[i]]['x'], entries[key_of[i]]['y'], entries[key_of[i]]['w'], entries[key_of[i]]['h'])
               for i in used}
    return (width, height), scale, regions, dith, true


def region_texels(e, dither):
    """TextureAtlas.texels + rgba: the texture over the region's tiles box-resampled, factor applied, BLEND alpha
    dithered (dither) or kept (the reference)."""
    w, h = e['w'], e['h']
    if e['path'] is None:
        src = np.full((4, 4, 4), 255, np.int64)
    else:
        src = np.asarray(Image.open(e['path']).convert('RGBA'), np.int64)
    th, tw = src.shape[:2]
    big = np.tile(src, (e['down'], e['across'], 1))
    sh, sw = th * e['down'], tw * e['across']
    y0 = (np.arange(h) * sh) // h
    y1 = np.maximum(y0 + 1, ((np.arange(h) + 1) * sh) // h)
    x0 = (np.arange(w) * sw) // w
    x1 = np.maximum(x0 + 1, ((np.arange(w) + 1) * sw) // w)
    integral = np.zeros((sh + 1, sw + 1, 4), np.int64)
    integral[1:, 1:] = big.cumsum(0).cumsum(1)
    s = (integral[y1][:, x1] - integral[y0][:, x1] - integral[y1][:, x0] + integral[y0][:, x0])
    n = ((y1 - y0)[:, None] * (x1 - x0)[None, :])[..., None]
    avg = s // n
    f = np.clip(np.array(e['factor'], np.float64), 0.0, 1.0)
    out = np.zeros((h, w, 4), np.uint8)
    out[..., :3] = np.floor(avg[..., :3] * f[:3] + 0.5).astype(np.int64)
    alpha = avg[..., 3] * f[3]
    if dither:
        thr = (DITHER[np.arange(h)[:, None] & 3, np.arange(w)[None, :] & 3] + 0.5) * 255.0 / 16.0
        out[..., 3] = np.where(alpha >= thr, 255, 0)
    else:
        out[..., 3] = np.clip(np.floor(alpha + 0.5), 0, 255)
    return out


# ---------------------------------------------------------------- SpecularAtlas (the class map)
EYE_TEXEL, SKIN_TEXEL, CLOTH_TEXEL = (181, 7, 5, 255), (55, 7, 151, 255), (51, 11, 11, 255)


def skin_tone(rgb):
    """SpecularAtlas.isSkinTone over an (..., 3) uint8 array."""
    c = rgb.astype(np.float64) / 255.0
    mx, mn = c.max(-1), c.min(-1)
    sat = (mx - mn) / np.maximum(mx, 1e-9)
    hue = 60.0 * (c[..., 1] - c[..., 2]) / np.maximum(mx - mn, 1e-9)
    return (mx >= 0.55) & (mx == c[..., 0]) & (sat >= 0.06) & (sat <= 0.5) & (hue >= 0.0) & (hue <= 45.0)


def class_map(atlas_rgba, size, eye_uv):
    """SpecularAtlas.texels for the drawn eye parts (eye_uv: their triangles' atlas uvs, (n, 3, 2)): half resolution
    from a 2048 atlas; each triangle marks EYE on the texels whose centre lies inside it and on the texel under each
    corner (SpecularAtlas.fill); every other texel takes the rule of unclassified texels (skin tone: skin, else cloth)
    from the atlas colour. RGBA8."""
    aw, ah = size
    shift = 1 if aw >= 2048 and ah >= 2048 else 0
    w, h = aw >> shift, ah >> shift
    eye = np.zeros((h, w), bool)
    for a, b, c in eye_uv * np.array([w, h]):
        for x, y in (a, b, c):
            eye[min(max(int(y), 0), h - 1), min(max(int(x), 0), w - 1)] = True
        area = (b[0] - a[0]) * (c[1] - a[1]) - (b[1] - a[1]) * (c[0] - a[0])
        if abs(area) < 1e-6:
            continue
        x0, x1 = max(int(math.floor(min(a[0], b[0], c[0]))), 0), min(int(math.ceil(max(a[0], b[0], c[0]))), w - 1)
        y0, y1 = max(int(math.floor(min(a[1], b[1], c[1]))), 0), min(int(math.ceil(max(a[1], b[1], c[1]))), h - 1)
        if x1 < x0 or y1 < y0:
            continue
        s = math.copysign(1.0, area)
        px = np.arange(x0, x1 + 1)[None, :] + 0.5
        py = np.arange(y0, y1 + 1)[:, None] + 0.5
        w0 = ((b[0] - px) * (c[1] - py) - (b[1] - py) * (c[0] - px)) * s
        w1 = ((c[0] - px) * (a[1] - py) - (c[1] - py) * (a[0] - px)) * s
        w2 = ((a[0] - px) * (b[1] - py) - (a[1] - py) * (b[0] - px)) * s
        eye[y0:y1 + 1, x0:x1 + 1] |= (w0 >= 0) & (w1 >= 0) & (w2 >= 0)
    out = np.empty((h, w, 4), np.uint8)
    out[...] = CLOTH_TEXEL
    out[skin_tone(atlas_rgba[::1 << shift, ::1 << shift][:h, :w, :3])] = SKIN_TEXEL
    out[eye] = EYE_TEXEL
    return out


def atlas_uvs(pmx, parts, regions, atlas_size):
    """The parts' triangles in atlas uv, (n, 3, 2), as vertices() maps them."""
    aw, ah = atlas_size
    out = []
    for i, t in parts:
        x, y, w, h = regions[i]
        uv = np.clip(pmx['uv'][t], 0.0, 1.0)
        out.append(np.stack([(x + uv[..., 0] * w) / aw, (y + uv[..., 1] * h) / ah], axis=-1))
    return np.concatenate(out)


# ---------------------------------------------------------------- GL
class Gl(se.Gl):
    def __init__(self):
        super().__init__()
        fn = self.gl.fn
        self.blend_func = fn('glBlendFunc', None, ctypes.c_uint, ctypes.c_uint)

    def atlas8(self, rgba8, levels=4, unit=0):
        """Sampler0 (or the class map's Sampler3) as YSM uploads a model texture: RGBA8, generated mips 1..levels,
        NEAREST_MIPMAP_LINEAR."""
        t = self.tex_unit(unit)
        self.active_texture(0x84C0 + unit)
        self.bind_texture(GL_TEXTURE_2D, t)
        h, w = rgba8.shape[:2]
        data = np.ascontiguousarray(rgba8)
        self.tex_image(GL_TEXTURE_2D, 0, 0x8058, w, h, 0, 0x1908, 0x1401, data.ctypes.data)
        self.tex_param(GL_TEXTURE_2D, 0x813D, levels)
        self.gen_mip(GL_TEXTURE_2D)
        self.tex_param(GL_TEXTURE_2D, 0x2801, 0x2702)
        self.tex_param(GL_TEXTURE_2D, 0x2800, 0x2600)
        self.tex_param(GL_TEXTURE_2D, 0x2802, 0x2901)
        self.tex_param(GL_TEXTURE_2D, 0x2803, 0x2901)
        self.active_texture(0x84C0)

    def blended(self, prog, verts, uni, read_rect, clear, viewport=(0, 0, W, H), blend=True):
        """The body program's blend (npr_character.json: srcalpha, 1 - srcalpha) over an opaque clear colour; the
        pixels of read_rect (x, y from the bottom, w, h), top row first. blend=False: GL blending off, as the body pass
        often ran in game before 0.8.57 (Minecraft's BlendMode cache, NprRenderer.setGroup)."""
        self.viewport(*viewport)
        self.clear_color(*clear, 1.0)
        self.clear(0x4100)
        if blend:
            self.enable(0x0BE2)
            self.blend_func(0x0302, 0x0303)
        self.draw(prog, verts, uni, False)
        self.disable(0x0BE2)
        out = self.read(read_rect)
        self.viewport(0, 0, W, H)
        return out

    def coverage(self, prog, verts, uni):
        """Opacity > 0.99 per pixel of the whole target, over a transparent clear, without blending."""
        self.clear_color(0, 0, 0, 0)
        self.clear(0x4100)
        self.draw(prog, verts, uni, False)
        return self.read((0, 0, W, H))[..., 3] > 0.99


# ---------------------------------------------------------------- model
def load_model(folder, iris_name=None, layer_names=None):
    """The PMX, its package and the eye's materials: the iris (the package's iris material, else iris_name) and the
    layers drawn over it (layer_names, else the materials YSM classes EYE by name). A package that names no iris (a PMX
    whose eyes YSM classes by their bones, such as 3.1蕾米埃尔's 目 / 目光) needs both."""
    pmx_path = sorted(glob.glob(os.path.join(folder, '*.pmx')) + glob.glob(os.path.join(folder, '*.PMX')))[0]
    pkg = json.load(open(os.path.join(folder, 'endfield_npr.json'), encoding='utf-8'))
    pmx = read_pmx(pmx_path)
    names = [m['name'] for m in pmx['materials']]
    iris = names.index(iris_name or pkg['iris']['material'])
    sclera = {s['material'] for s in pkg.get('sclera', [])}
    if layer_names:
        layers = sorted(names.index(n) for n in layer_names)
    else:
        layers = [i for i, m in enumerate(pmx['materials']) if i != iris and m['count'] > 0
                  and EYE_NAME.search(m['name']) and m['name'] not in sclera and m['diffuse'][3] > 0]
    return pmx_path, pkg, pmx, iris, layers


def eye_triangles(pmx, iris, layers):
    """One eye (the one at +x in the PMX: her left): the iris material's triangles there, then each layer's that lie
    over that iris, in material order (the draw order of YSM's mesh)."""
    faces, pos = pmx['faces'], pmx['pos']
    mats = pmx['materials']

    def tris(i):
        t = faces[mats[i]['first']:mats[i]['first'] + mats[i]['count']]
        return t[pos[t].mean(1)[:, 0] > 0]

    it = tris(iris)
    lo, hi = pos[it.ravel()].min(0), pos[it.ravel()].max(0)
    pad = 0.2 * (hi - lo)
    out = [(iris, it)]
    for i in layers:
        t = tris(i)
        c = pos[t].mean(1)
        t = t[np.all((c >= lo - pad) & (c <= hi + pad), axis=1)]
        if len(t):
            out.append((i, t))
    return out, lo, hi


def vertices(pmx, parts, regions, atlas_size, centre, dist):
    """npr_character.vsh rows: view-space position (the model turned to face the camera), colour, atlas uv, overlay,
    lightmap, normal."""
    aw, ah = atlas_size
    rows = []
    for i, t in parts:
        x, y, w, h = regions[i]
        for v in t.ravel():
            p = (pmx['pos'][v] - centre) * MMD_TO_BLOCKS
            n = pmx['nrm'][v]
            u, vv = pmx['uv'][v]
            au = (x + min(max(u, 0.0), 1.0) * w) / aw
            av = (y + min(max(vv, 0.0), 1.0) * h) / ah
            n = np.array([-n[0], n[1], -n[2]])
            n /= max(np.linalg.norm(n), 1e-9)
            rows.append([-p[0], p[1], -p[2] - dist, 1, 1, 1, 1, au, av, 0, 10, 0, 240, *n, 0])
    return np.array(rows, dtype=np.float32)


def pelica(r, progs, proj, cond, sizes, log, checks):
    """An Endfield package is unchanged: Pelica's iris as tools/shade_eval.py scene d draws it (iris_01, its matcap and
    Eye params, the 384-texel region in a 1024 atlas, the class map's eye code there), the working tree at its defaults
    (eyeFilter on with eyeGlowLayers, w 3) against the revision with eyeFilter off (w 0: 0.8.54's iris). In game her
    iris and brows are package materials (propMat >= 0), which the eyeFilter paths leave out; here no material table is
    bound, so the iris counts as imported, and since 0.8.57 the package's iris rectangle stays opaque (irisRectTexel):
    with eyeFilter on it is drawn as with it off. (0.8.55-0.8.56 drew it at its dither's alpha: up to 0.0013 apart.)"""
    iris = se.pelica_iris()
    rgba, cls = se.build_atlas(iris['rgb'])
    r.atlas(rgba)
    r.texture(3, se.ATLAS, se.ATLAS, cls)
    r.matcap(iris['matcap'], True)
    P, UV, I = iris['P'], iris['UV'], iris['I']
    log()
    log('== pelica (models-v14 pelica.vrm iris_01, tools/shade_eval.py scene d): 16 frames panned 1/8 px per frame')
    for px in sizes:
        dist = iris['width'] * proj[1, 1] * 0.5 * H / px
        centre_view = np.array([0.0, 0.0, -dist])
        rows = []
        for t in I:
            for v in t:
                p = P[v] - iris['centre'] + centre_view
                au = se.IRIS_RECT[0] + UV[v][0] * se.IRIS_RECT[2]
                av = se.IRIS_RECT[1] + UV[v][1] * se.IRIS_RECT[3]
                rows.append([*p, 1, 1, 1, 1, au, av, 0, 10, 0, 240, 0, 0, 1, 0])
        verts = np.array(rows, dtype=np.float32)
        se.draw_records(r, centre_view, cond['exposure'])

        def uni(f, w_):
            pr = proj.copy()
            pr[0, 2] -= 2.0 * (f / 8.0) / W
            pr[1, 2] -= 2.0 * (f / 16.0) / H
            return se.frame_uniforms(cond, pr, {
                'FaceFlags': (0, 0, 1, 1), 'IrisRect': se.IRIS_RECT, 'IrisParams': iris['params'],
                'IrisHighlight': iris['highlight'], 'IrisScatter': iris['scatter'],
                'HighlightVec': (0, 0, 0, iris['matcap_scale']), 'MatcapColor': iris['matcap_color'],
                'EyeSparkle': (1.5, 0.5, 1.0, 1.1), 'EyeHighlight': (0.4, 1.0), 'EyeGlow': 0.05,
                'InvProjMat': np.linalg.inv(pr), 'IrisFilter': (1.0, 0.0, 4.0, w_)})

        cov = np.ones((H, W), bool)
        for f in range(16):
            cov &= r.coverage(progs['before'], verts, uni(f, 0.0))
        ys, xs = np.nonzero(cov)
        y0, y1, x0, x1 = ys.min() - 3, ys.max() + 4, xs.min() - 3, xs.max() + 4
        sub = cov[y0:y1, x0:x1]
        seqs = {label: [r.blended(progs[label], verts, uni(f, w_), (x0, H - y1, x1 - x0, y1 - y0), SCLERA)
                        for f in range(16)] for label, w_ in (('before', 0.0), ('after', W_AFTER))}
        stats = []
        for label in ('before', 'after'):
            L = np.stack([se.lum(img) for img in seqs[label]])
            fl = np.abs(np.diff(L, axis=0))[:, sub]
            stats.append('%s flicker %.4f (p95 %.4f), mean luminance %.3f' % (label, fl.mean(), np.percentile(fl, 95),
                                                                             L[:, sub].mean()))
        diff = max(float(np.abs(p - q).max()) for p, q in zip(seqs['before'], seqs['after']))
        checks.append(('pelica', px, 'after', 'before', diff))
        log('  pelica   iris %2d px (%.2f blocks): %s; max difference %.6f' % (px, dist, '; '.join(stats), diff))


# ---------------------------------------------------------------- run
def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('folders', nargs='+')
    ap.add_argument('--rev', default='f406e64')
    ap.add_argument('--out', default='/tmp/eye_layer_eval')
    ap.add_argument('--sizes', default='4,8,16,32,64')
    ap.add_argument('--no-pelica', action='store_true', help='skip the Endfield check (Pelica, shade_eval scene d)')
    ap.add_argument('--iris', help='iris material of a model whose package names none (3.1蕾米埃尔: 目)')
    ap.add_argument('--layers', help='its layers, comma separated (3.1蕾米埃尔: 目光,目光2,目光3)')
    ap.add_argument('--region-classes', action='store_true',
                    help="0.8.55's evidence: the class map EYE over the parts' whole regions (else as YSM rasterizes it)")
    args = ap.parse_args()
    os.makedirs(args.out, exist_ok=True)
    sizes = [int(s) for s in args.sizes.split(',')]
    r = Gl()
    progs = {}
    for label, read in (('before', dge.reader(args.rev)), ('after', dge.reader(None))):
        progs[label] = r.program(label, dge.inline('core/npr_character.vsh', read),
                                 dge.inline('core/npr_character.fsh', read))
    r.texture(4, 256, 8, dge.ramp_atlas(), linear=True)
    proj = dge.perspective(dge.FOV, W / H)
    cond = dge.condition('noon', 6000, 0, 0, 15, 0)
    r.texture(2, 16, 16, np.concatenate([cond['lm'], np.ones((16, 16, 1))], axis=2))
    lines = []
    checks = []

    def log(s=''):
        print(s, flush=True)
        lines.append(s)

    log('eye layer eval: before = %s, after = working tree; %dx%d, FOV %g, noon' % (args.rev, W, H, dge.FOV))
    for folder in args.folders:
        folder = os.path.abspath(folder)
        tag = os.path.basename(folder.rstrip('/'))
        pkg_iris = 'iris' in json.load(open(os.path.join(folder, 'endfield_npr.json'), encoding='utf-8'))
        pmx_path, pkg, pmx, iris, layers = load_model(folder, None if pkg_iris else args.iris,
                                                      None if pkg_iris or not args.layers else args.layers.split(','))
        mats = pmx['materials']
        parts, lo, hi = eye_triangles(pmx, iris, layers)
        wanted = [i for i, _ in parts]
        size, scale, regions, dith, true = build_atlas(folder, pmx, wanted)
        aw, ah = size
        log()
        log('== %s (%s): atlas %dx%d at scale %.4f; iris %s region %dx%d; layers %s' % (
            tag, os.path.basename(pmx_path), aw, ah, scale, mats[iris]['name'], regions[iris][2], regions[iris][3],
            ', '.join('%s region %dx%d (%d triangles)' % (mats[i]['name'], regions[i][2], regions[i][3], len(t))
                      for i, t in parts[1:]) or 'none'))
        for i, _ in parts[1:]:
            x, y, w, h = regions[i]
            a = true[y:y + h, x:x + w, 3] / 255.0
            log('   %s: alpha 0.1-0.9 (dithered to a screen door) on %.1f%% of its texels, >= 0.9 on %.1f%%' % (
                mats[i]['name'], 100 * ((a >= 0.1) & (a < 0.9)).mean(), 100 * (a >= 0.9).mean()))
        if args.region_classes:
            cls = np.zeros((ah // 4, aw // 4, 4))
            cls[..., 3] = 1.0
            for i in wanted:
                x, y, w, h = regions[i]
                cls[(y - PADDING) // 4:(y + h + PADDING + 3) // 4, (x - PADDING) // 4:(x + w + PADDING + 3) // 4] = \
                    (0.8, 0.8, 5 / 255.0, 1.0)
            r.texture(3, aw // 4, ah // 4, cls)
        else:
            cmap = class_map(dith, size, atlas_uvs(pmx, parts, regions, size))
            r.atlas8(cmap, unit=3)
            log('   class map %dx%d as YSM rasterizes it (eye parts EYE, the rest by colour), mips as YSM uploads it' % (
                cmap.shape[1], cmap.shape[0]))
        x, y, w, h = regions[iris]
        iris_rect = (x / aw, y / ah, w / aw, h / ah)
        centre = pmx['pos'][parts[0][1].ravel()].mean(0)
        width = (hi[0] - lo[0]) * MMD_TO_BLOCKS
        generic = {'FaceFlags': (0, 0, 0, 0), 'IrisRect': (0, 0, 0, 0), 'IrisParams': (0, 0, 1, 0),
                   'HighlightVec': (0, 0, 0, 1), 'MatcapColor': (1, 1, 1, 1)}
        if pkg_iris:
            matcap = np.asarray(Image.open(os.path.join(folder, pkg['iris']['matcap']['png'])).convert('RGBA'),
                                np.float64) / 255
            packaged = {'FaceFlags': (0, 0, 1, 1), 'IrisRect': iris_rect, 'IrisParams': (0, 0, 1, 0),
                        'HighlightVec': (0, 0, 0, pkg['iris'].get('matcapNormalScale', 1.0)),
                        'MatcapColor': pkg['iris'].get('matcapColor', (1, 1, 1, 1))}
            # the revision at its defaults (IrisFilter.w 2: eyeFilter on since 0.8.55; older revisions ignore w), also
            # unblended as its body pass often ran in game (before 0.8.57: Minecraft's BlendMode cache), and with
            # eyeFilter off for the check; the working tree at its defaults (w 3) and with eyeGlowLayers off (w 2)
            variants = [('before', 'before', packaged, 2, True, True),
                        ('before, unblended (in game)', 'before', packaged, 2, True, False),
                        ('before, layers hidden', 'before', packaged, 2, False, True),
                        ('before, eyeFilter off', 'before', packaged, 0, True, True),
                        ('after', 'after', packaged, W_AFTER, True, True),
                        ('after, eyeGlowLayers off', 'after', packaged, 2, True, True),
                        ('after, eyeFilter 1 (colour only)', 'after', packaged, 1, True, True),
                        ('after, eyeFilter off', 'after', packaged, 0, True, True)]
        else:  # the package names no iris: no iris rectangle or matcap, as without a package
            matcap = np.ones((4, 4, 4))
            packaged = generic
            variants = []
        variants += [('before, no package', 'before', generic, 2, True, True),
                     ('before, no package, unblended (in game)', 'before', generic, 2, True, False),
                     ('before, no package, eyeFilter off', 'before', generic, 0, True, True),
                     ('after, no package', 'after', generic, W_AFTER, True, True),
                     ('after, no package, eyeFilter off', 'after', generic, 0, True, True)]
        panels = []
        for px in sizes:
            dist = width * proj[1, 1] * 0.5 * H / px
            verts_all = vertices(pmx, parts, regions, size, centre, dist)
            verts_iris = vertices(pmx, parts[:1], regions, size, centre, dist)
            se.draw_records(r, np.array([0.0, 0.0, -dist]), cond['exposure'])

            def jittered(f):
                pr = proj.copy()
                pr[0, 2] -= 2.0 * (f / 8.0) / W
                pr[1, 2] -= 2.0 * (f / 16.0) / H
                return pr

            def uni(extra, w_, pr):
                u = se.frame_uniforms(cond, pr, dict(extra, EyeSparkle=(1.5, 0.5, 1.0, 1.1), EyeHighlight=(0.4, 1.0),
                                                     EyeGlow=0.05, HasClassMap=1.0, SheerPass=-1.0,
                                                     IrisFilter=(1.0, 0.0, 4.0, float(w_))))
                u['InvProjMat'] = np.linalg.inv(pr)
                return u

            # the iris's pixels in every frame (its own coverage over a transparent clear)
            r.atlas8(dith)
            r.matcap(matcap, True)
            cov = np.ones((H, W), bool)
            for f in range(16):
                cov &= r.coverage(progs['before'], verts_iris, uni(packaged, 0, jittered(f)))
            ys, xs = np.nonzero(cov)
            y0, x0 = max(ys.min() - 3, 0), max(xs.min() - 3, 0)
            side = max(ys.max() + 4 - y0, xs.max() + 4 - x0)
            y1, x1 = y0 + side, x0 + side
            sub = cov[y0:y1, x0:x1]
            rect = (x0, H - y1, side, side)  # glReadPixels rows from the bottom

            frames = {}
            for name, label, extra, w_, with_layers, blend in variants:
                seq = []
                for f in range(16):
                    seq.append(r.blended(progs[label], verts_all if with_layers else verts_iris,
                                         uni(extra, w_, jittered(f)), rect, SCLERA, blend=blend))
                frames[name] = seq
            # reference: the working tree on the atlas without the dither (the layers' own alpha), the crop's
            # projection scaled onto an 8S x 8S viewport, box-filtered back
            cx = (0.5 * (x0 + x1)) / W * 2 - 1
            cy = (H - 0.5 * (y0 + y1)) / H * 2 - 1
            zoom = np.eye(4)
            zoom[0, 0], zoom[0, 3] = W / side, -cx * W / side
            zoom[1, 1], zoom[1, 3] = H / side, -cy * H / side
            r.atlas8(true)
            refs = {}
            for name, extra in ((('reference', packaged),) if pkg_iris else ()) + (('reference, no package', generic),):
                seq = []
                for f in range(16):
                    big = r.blended(progs['after'], verts_all, uni(extra, W_AFTER, zoom @ jittered(f)),
                                    (0, 0, side * 8, side * 8), SCLERA, viewport=(0, 0, side * 8, side * 8))
                    seq.append(big.reshape(side, 8, side, 8, 4).mean(axis=(1, 3)))
                refs[name] = seq
            r.atlas8(dith)
            Lref = {k: np.stack([se.lum(img) for img in v]) for k, v in refs.items()}
            for k, L in Lref.items():
                fr = np.abs(np.diff(L, axis=0))[:, sub]
                log('  %-8s iris %2d px (%.2f blocks) %-34s flicker %.4f (p95 %.4f), mean luminance %.3f' % (
                    tag, px, dist, k + ' (8x8)', fr.mean(), np.percentile(fr, 95), L[:, sub].mean()))
            for name, _, extra, _, _, _ in variants:
                L = np.stack([se.lum(img) for img in frames[name]])
                fl = np.abs(np.diff(L, axis=0))[:, sub]
                ref = Lref['reference' if pkg_iris and extra is packaged else 'reference, no package']
                err = np.sqrt(((L - ref) ** 2)[:, sub].mean())
                # specks: pixels of the crop more than 0.25 brighter than the reference (opaque texels of a layer)
                specks = ((L - ref) > 0.25).sum() / len(L)
                log('  %-8s iris %2d px (%.2f blocks) %-34s flicker %.4f (p95 %.4f), error vs reference %.4f rms, '
                    'mean luminance %.3f, specks %.1f px' % (tag, px, dist, name, fl.mean(), np.percentile(fl, 95), err,
                                                             L[:, sub].mean(), specks))
            for a, b in (('after, eyeFilter off', 'before, eyeFilter off'),
                         ('after, no package, eyeFilter off', 'before, no package, eyeFilter off')):
                if a in frames:
                    diff = max(float(np.abs(p - q).max()) for p, q in zip(frames[a], frames[b]))
                    checks.append((tag, px, a, b, diff))
            if pkg_iris:
                for name in ('before', 'before, unblended (in game)', 'after'):
                    panels.append((px, name, [frames[name][f][..., :3] for f in (0, 5, 10, 15)]))
                panels.append((px, 'reference', [refs['reference'][f][..., :3] for f in (0, 5, 10, 15)]))
            for name in ('before, no package', 'before, no package, unblended (in game)', 'after, no package'):
                panels.append((px, name, [frames[name][f][..., :3] for f in (0, 5, 10, 15)]))
            if not pkg_iris:
                panels.append((px, 'reference', [refs['reference, no package'][f][..., :3] for f in (0, 5, 10, 15)]))
        # close-up (iris 200 px, YSM's level 0: magnified): the screen door itself; before (blended, and unblended as in
        # game), after, and the working tree on the atlas without the dither (the layers' own alpha), side by side
        dist = width * proj[1, 1] * 0.5 * H / 200
        verts_all = vertices(pmx, parts, regions, size, centre, dist)
        se.draw_records(r, np.array([0.0, 0.0, -dist]), cond['exposure'])
        shots = []
        for label, atlas, w_, blend in (('before', dith, 2.0, True), ('before', dith, 2.0, False),
                                        ('after', dith, W_AFTER, True), ('after', true, W_AFTER, True)):
            r.atlas8(atlas)
            u = se.frame_uniforms(cond, proj, dict(packaged, EyeSparkle=(1.5, 0.5, 1.0, 1.1), EyeHighlight=(0.4, 1.0),
                                                   EyeGlow=0.05, HasClassMap=1.0, SheerPass=-1.0,
                                                   IrisFilter=(1.0, 0.0, 4.0, w_)))
            shots.append(r.blended(progs[label], verts_all, u, (W // 2 - 130, H // 2 - 130, 260, 260), SCLERA,
                                   blend=blend)[..., :3])
            shots.append(np.ones((260, 6, 3)))
        Image.fromarray(np.clip(np.round(np.concatenate(shots[:-1], axis=1) * 255), 0, 255).astype(np.uint8)).save(
            os.path.join(args.out, 'eyes_%s_closeup.png' % tag))
        log('  eyes_%s_closeup.png: iris 200 px across (%.2f blocks): before | before unblended (in game) | after | '
            'after on the atlas without the dither (the layers\' own alpha)' % (tag, dist))
        out_rows = []
        for px, name, row in panels:
            s = max(1, 128 // px)
            big = [np.repeat(np.repeat(p, s, axis=0), s, axis=1) for p in row]
            hh = max(b.shape[0] for b in big)
            line = []
            for b in big:
                q = np.ones((hh, b.shape[1], 3))
                q[:b.shape[0]] = b
                line.extend([q, np.ones((hh, 4, 3))])
            out_rows.append(np.concatenate(line[:-1], axis=1))
        width_px = max(rw.shape[1] for rw in out_rows)
        sheet = []
        for rw in out_rows:
            q = np.ones((rw.shape[0], width_px, 3))
            q[:, :rw.shape[1]] = rw
            sheet.extend([q, np.ones((4, width_px, 3))])
        Image.fromarray(np.clip(np.round(np.concatenate(sheet[:-1]) * 255), 0, 255).astype(np.uint8)).save(
            os.path.join(args.out, 'eyes_%s.png' % tag))
        log('  eyes_%s.png: per size (%s px) rows before, after, reference (8x8), before and after without the '
            'package; frames 0, 5, 10, 15, nearest-upscaled' % (tag, args.sizes))
    if not args.no_pelica:
        pelica(r, progs, proj, cond, [s for s in sizes if s <= 32], log, checks)
    log()
    worst = max(c[4] for c in checks) if checks else 0.0
    log('checks: eyeFilter off vs %s with eyeFilter off (every model, with and without the package) and Pelica at the '
        'defaults vs %s with eyeFilter off, every size and frame: max difference %.6f%s' % (args.rev, args.rev, worst,
                                                                            '' if worst == 0.0 else '  FAILED'))
    with open(os.path.join(args.out, 'numbers.txt'), 'w') as f:
        f.write('\n'.join(lines) + '\n')
    sys.exit(0 if worst == 0.0 else 1)


if __name__ == '__main__':
    main()
