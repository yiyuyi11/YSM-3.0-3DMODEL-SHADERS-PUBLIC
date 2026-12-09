#!/usr/bin/env python3
"""make_sclera.py <model folder> [--model FILE] [--iris MATERIAL] [--face MATERIAL]

The eye-white layers of a PMX model, for the endfield_npr package's "sclera" list (endfield_npr 0.8.22+). The renderer
shades those texels as it shades Endfield's eye whites (face class; eyeShadow keeps 30 % of the ramp, self-shadow and
AO; scleraBrightness), where the generic eye path gave them the full ramp, self-shadow and AO, so eye whites under
the bangs and lids went grey.

A model's eye white is not one material by name: Wuthering Waves 心 shows "Eye_+", a copy of the "Face_Eyewhite"
mesh drawn over it, and 莉莉 names hers "bai". So the layer is found by sight: the eye region is rastered from the
front (nearest opaque texel; hair left out), and an eye white is a layer that is neither the iris nor the face
material and
- shows over at least SHARE of the iris's own area, nearly all of it beside the irises (the eye openings), not in
  front of them (lashes, lid lines and the eye-shadow cards are; accessories lie outside the openings),
- is light and nearly neutral there (median brightest channel >= LIGHT, median spread <= NEUTRAL; on six of the
  models the lashes and eye-shadow cards measured 0.39-0.67 bright or 0.13-0.18 spread, the eye whites 0.82-0.94 and
  0.00-0.07).
Each of its UV islands becomes one entry {"material": name, "uv": [u, v, width, height]} (the importer turns it into
an atlas rectangle). The renderer treats every texel inside as eye white, so a rectangle must not take in texels the
iris or the face draw with (a few edge texels allowed), nor another layer's unless they look like eye white too
(莉莉's "hi" dots sample her eye-white swatch). Islands whose joint rectangle passes the same test share it.

An eye white painted into the face texture (RX Vepley: the face material shows around the irises) has no layer of its
own and gets no entry: it is shaded with the face.
"""
import argparse
import json
import os
import re
import sys

import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import make_face_sdf  # noqa: E402
import pmxinfo  # noqa: E402

HAIR = re.compile(r"(?i)髪|发|髮|hair|ヘア|bang|fringe|ahoge|アホ毛|kami")
MAX_RECTS = 6  # the renderer's ScleraRect0..5
LIGHT = 0.75  # median brightest channel of the layer's visible texels (sRGB)
NEUTRAL = 0.1  # median brightest minus darkest channel
SHARE = 0.15  # its visible pixels against the iris's
BESIDE = 0.8  # share of its visible pixels in the eye openings
FRONT = 0.05  # how far it may lie in front of the iris (median depth), in iris heights
EDGE = 0.002  # share of a rectangle the iris and face may touch (polygon edges)
SIZE = 1024  # texture raster for the rectangle tests


def texture_rgba(folder, relative, cache):
    """The material texture as float RGBA (0..1), or None."""
    from PIL import Image
    path = pmxinfo.resolve(folder, relative) if relative else None
    if path not in cache:
        cache[path] = np.asarray(Image.open(path).convert("RGBA"), np.float32) / 255 if path else None
    return path, cache[path]


def front_raster(model, materials, textures, box, step):
    """The eye region seen from the front (MMD models face -Z): per pixel the nearest layer whose texel is opaque
    (alpha >= 0.5), as its material index (-1: none) and texel colour."""
    x0, x1, y0, y1 = box
    width, height = int(np.ceil((x1 - x0) / step)), int(np.ceil((y1 - y0) / step))
    depth = np.full((height, width), np.inf, np.float32)
    owner = np.full((height, width), -1, np.int32)
    colour = np.zeros((height, width, 3), np.float32)
    for index in materials:
        material = model["materials"][index]
        texture = textures[index]
        triangles = model["faces"][material["first"]:material["first"] + material["count"]]
        sx = (model["pos"][triangles][..., 0] - x0) / step
        sy = (y1 - model["pos"][triangles][..., 1]) / step
        sz = model["pos"][triangles][..., 2]
        uv = model["uv"][triangles]
        inside = (sx.max(1) >= 0) & (sx.min(1) < width) & (sy.max(1) >= 0) & (sy.min(1) < height)
        for t in np.nonzero(inside)[0]:
            xs, ys = sx[t], sy[t]
            bx0, bx1 = max(int(np.floor(xs.min())), 0), min(int(np.ceil(xs.max())), width - 1)
            by0, by1 = max(int(np.floor(ys.min())), 0), min(int(np.ceil(ys.max())), height - 1)
            if bx0 > bx1 or by0 > by1:
                continue
            gx, gy = np.meshgrid(np.arange(bx0, bx1 + 1) + 0.5, np.arange(by0, by1 + 1) + 0.5)
            den = (ys[1] - ys[2]) * (xs[0] - xs[2]) + (xs[2] - xs[1]) * (ys[0] - ys[2])
            if abs(den) < 1e-12:
                continue
            l0 = ((ys[1] - ys[2]) * (gx - xs[2]) + (xs[2] - xs[1]) * (gy - ys[2])) / den
            l1 = ((ys[2] - ys[0]) * (gx - xs[2]) + (xs[0] - xs[2]) * (gy - ys[2])) / den
            l2 = 1 - l0 - l1
            covered = (l0 >= 0) & (l1 >= 0) & (l2 >= 0)
            if not covered.any():
                continue
            z = l0 * sz[t, 0] + l1 * sz[t, 1] + l2 * sz[t, 2]
            if texture is None:
                texel = np.ones(z.shape + (4,), np.float32)
            else:
                th, tw = texture.shape[:2]
                u = l0 * uv[t, 0, 0] + l1 * uv[t, 1, 0] + l2 * uv[t, 2, 0]
                v = l0 * uv[t, 0, 1] + l1 * uv[t, 1, 1] + l2 * uv[t, 2, 1]
                texel = texture[(np.mod(v, 1) * th).astype(int).clip(0, th - 1),
                                (np.mod(u, 1) * tw).astype(int).clip(0, tw - 1)]
            region = np.s_[by0:by1 + 1, bx0:bx1 + 1]
            nearer = covered & (texel[..., 3] >= 0.5) & (z < depth[region] - 1e-5)
            depth[region][nearer] = z[nearer]
            owner[region][nearer] = index
            colour[region][nearer] = texel[..., :3][nearer]
    return owner, colour


def uv_islands(triangles):
    """Triangle index lists of the edge- or vertex-connected pieces of a triangle list."""
    parent = {}

    def find(a):
        while parent.setdefault(a, a) != a:
            parent[a] = parent[parent[a]]
            a = parent[a]
        return a

    for a, b, c in triangles:
        root = find(a)
        parent[find(b)] = root
        parent[find(c)] = root
    groups = {}
    for t, tri in enumerate(triangles):
        groups.setdefault(find(tri[0]), []).append(t)
    return list(groups.values())


def coverage(model, triangles, size):
    """The texels (size x size) a triangle list's UVs cover."""
    from PIL import Image, ImageDraw
    image = Image.new("L", (size, size), 0)
    draw = ImageDraw.Draw(image)
    points = model["uv"] * size
    for tri in triangles:
        draw.polygon([tuple(points[k]) for k in tri], fill=255, outline=255)
    return np.asarray(image) > 0


def eye_white_like(texels):
    """Whether RGB texels (n x 3, 0..1) look like eye white (the layer test's colour rule)."""
    return len(texels) == 0 or (np.median(texels.max(1)) >= LIGHT
                                and np.median(texels.max(1) - texels.min(1)) <= NEUTRAL)


def conflicts(rect, hard, soft, texels):
    """Whether a rectangle (u0, v0, u1, v1) takes in texels other layers draw with: the iris's or the face's (hard)
    beyond a few edge texels, or other layers' (soft) that do not look like eye white."""
    x0, x1 = max(int(np.floor(rect[0] * SIZE)), 0), min(int(np.ceil(rect[2] * SIZE)), SIZE)
    y0, y1 = max(int(np.floor(rect[1] * SIZE)), 0), min(int(np.ceil(rect[3] * SIZE)), SIZE)
    window = np.s_[y0:y1, x0:x1]
    area = max((x1 - x0) * (y1 - y0), 1)
    if hard[window].sum() > EDGE * area:
        return True
    shared = soft[window]
    return shared.sum() > EDGE * area and not eye_white_like(texels[window][shared])


def sclera_block(folder, pmx_path, iris_name, face_name=None, log=print):
    """The render package's "sclera" list for the model, or None with the reason logged."""
    model = make_face_sdf.read_pmx(pmx_path)
    table = pmxinfo.read(pmx_path, with_materials=True)["material_table"]
    names = [m["name"] for m in model["materials"]]
    if iris_name not in names:
        log("sclera: no iris material")
        return None
    face = next((m for m in model["materials"] if m["name"] == face_name), None) if face_name else \
        make_face_sdf.guess_face(model["materials"])
    iris = names.index(iris_name)
    first, count = model["materials"][iris]["first"], model["materials"][iris]["count"]
    points = model["pos"][np.unique(model["faces"][first:first + count])]
    middle = 0.5 * (points[:, 0].min() + points[:, 0].max())
    eyes = [points[points[:, 0] < middle], points[points[:, 0] >= middle]]
    eye_width = max(np.ptp(e[:, 0]) if len(e) else 0.0 for e in eyes)
    eye_height = np.ptp(points[:, 1])
    if eye_width <= 0 or eye_height <= 0:
        log("sclera: degenerate iris")
        return None
    box = (points[:, 0].min() - eye_width, points[:, 0].max() + eye_width,
           points[:, 1].min() - 0.5 * eye_height, points[:, 1].max() + 0.5 * eye_height)
    step = eye_height / 80
    layers, textures, paths, cache = [], {}, {}, {}
    for index, (material, row) in enumerate(zip(model["materials"], table)):
        if material["count"] == 0 or row["alpha"] <= 0 or HAIR.search(material["name"]):
            continue
        triangles = model["faces"][material["first"]:material["first"] + material["count"]]
        p = model["pos"][triangles.reshape(-1)]
        if not np.any((p[:, 0] > box[0]) & (p[:, 0] < box[1]) & (p[:, 1] > box[2]) & (p[:, 1] < box[3])):
            continue
        layers.append(index)
        paths[index], textures[index] = texture_rgba(folder, material["texture"], cache)
    owner, colour = front_raster(model, layers, textures, box, step)
    iris_pixels = max(int((owner == iris).sum()), 1)
    rows, columns = np.mgrid[0:owner.shape[0], 0:owner.shape[1]]
    x, y = box[0] + (columns + 0.5) * step, box[3] - (rows + 0.5) * step
    openings = np.zeros(owner.shape, bool)
    for eye in eyes:
        openings |= (x > eye[:, 0].min() - 0.8 * eye_width) & (x < eye[:, 0].max() + 0.8 * eye_width) & \
            (y > eye[:, 1].min() - 0.2 * eye_height) & (y < eye[:, 1].max() + 0.2 * eye_height)
    iris_depth = np.median(points[:, 2])
    entries = []
    for index in layers:
        material = model["materials"][index]
        seen = owner == index
        if index == iris or (face is not None and material["name"] == face["name"]) or \
                seen.sum() < SHARE * iris_pixels or paths[index] is None or openings[seen].mean() < BESIDE:
            continue
        triangles = model["faces"][material["first"]:material["first"] + material["count"]]
        p = model["pos"][np.unique(triangles)]
        p = p[(p[:, 0] > box[0]) & (p[:, 0] < box[1]) & (p[:, 1] > box[2]) & (p[:, 1] < box[3])]
        # MMD models face -Z: a smaller z is nearer the viewer
        if np.median(p[:, 2]) < iris_depth - FRONT * eye_height or not eye_white_like(colour[seen]):
            continue
        hard = np.zeros((SIZE, SIZE), bool)
        soft = np.zeros((SIZE, SIZE), bool)
        for other, row in enumerate(table):
            o = model["materials"][other]
            if other != index and o["count"] and row["alpha"] > 0 and \
                    pmxinfo.resolve(folder, o["texture"] or "") == paths[index]:
                drawn = coverage(model, model["faces"][o["first"]:o["first"] + o["count"]], SIZE)
                if other == iris or (face is not None and o["name"] == face["name"]):
                    hard |= drawn
                else:
                    soft |= drawn
        texture = textures[index]
        texels = texture[((np.arange(SIZE) + 0.5) * texture.shape[0] / SIZE).astype(int)][
            :, ((np.arange(SIZE) + 0.5) * texture.shape[1] / SIZE).astype(int), :3]
        rects = []
        for island in uv_islands(triangles):
            uv = model["uv"][np.unique(triangles[island])]
            if uv.min() < -0.001 or uv.max() > 1.001:
                log("sclera: %s has UVs outside 0..1" % material["name"])
                rects = []
                break
            rects.append((uv[:, 0].min(), uv[:, 1].min(), uv[:, 0].max(), uv[:, 1].max()))
        clear = [r for r in rects if not conflicts(r, hard, soft, texels)]
        if len(clear) < len(rects):
            log("sclera: %s: %d of %d UV islands take in texels of other layers, left out"
                % (material["name"], len(rects) - len(clear), len(rects)))
        merged = True
        while merged:
            merged = False
            for i in range(len(clear)):
                for j in range(i + 1, len(clear)):
                    a, b = clear[i], clear[j]
                    union = (min(a[0], b[0]), min(a[1], b[1]), max(a[2], b[2]), max(a[3], b[3]))
                    if not conflicts(union, hard, soft, texels):
                        clear[i] = union
                        del clear[j]
                        merged = True
                        break
                if merged:
                    break
        for u0, v0, u1, v1 in clear:
            entries.append({"material": material["name"],
                            "uv": [round(float(u0), 5), round(float(v0), 5), round(float(u1 - u0), 5),
                                   round(float(v1 - v0), 5)]})
        log("sclera: %s, %d%% of the iris area, colour %s, %d rectangle(s)"
            % (material["name"], 100 * seen.sum() / iris_pixels,
               np.round(np.median(colour[seen], 0) * 255).astype(int).tolist(), len(clear)))
    if not entries:
        log("sclera: no eye-white layer found")
        return None
    if len(entries) > MAX_RECTS:
        log("sclera: %d rectangles, the renderer takes the %d largest" % (len(entries), MAX_RECTS))
        entries = sorted(entries, key=lambda e: -e["uv"][2] * e["uv"][3])[:MAX_RECTS]
    return entries


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("folder")
    parser.add_argument("--model", help="model file in the folder (default: the largest .pmx)")
    parser.add_argument("--iris", help="iris material (default: make_npr.py's guess)")
    parser.add_argument("--face", help="face skin material (default: make_face_sdf.py's guess)")
    args = parser.parse_args()
    model = args.model or max((f for f in os.listdir(args.folder) if f.lower().endswith(".pmx")),
                              key=lambda f: os.path.getsize(os.path.join(args.folder, f)))
    path = os.path.join(args.folder, model)
    iris = args.iris
    if iris is None:
        import make_npr
        iris = make_npr.guess_iris(pmxinfo.read(path, with_materials=True)["material_table"])
    print(json.dumps(sclera_block(args.folder, path, iris, args.face), ensure_ascii=False))


if __name__ == "__main__":
    main()
