#!/usr/bin/env python3
"""make_face_sdf.py <model folder> [--model FILE] [--face MATERIAL] [--preview PNG]

Bakes an Arknights: Endfield style face SDF set for a PMX model, so endfield_npr shades its face with a clean, drawn
looking light/shadow split instead of the generic head sphere: the threshold map (face.sdf) and its mask
(face.sdfMask), both in the face material's texture space, written to <folder>/npr/face_sdf.png and
npr/face_sdf_mask.png. make_npr.py calls face_block() and puts the result into the render package's "face" block.

How (the shadow-threshold-map method of the anime face shaders, without hand painting):
1. bake normals: the face material's vertex normals, welded and Laplacian-smoothed (keeps the nose bridge and the
   cheek bones, drops the triangle-scale noise), half and half with the normals of an ellipsoid around the head (no
   broken shadow islands);
2. masks: the light goes round the head's horizontal plane from the front (0 deg) by the character's right to the
   back (180 deg) in ANGLES steps; per step a black/white mask of the lit texels in UV space, despeckled, and the lit
   area only shrinks as the light goes back;
3. threshold: between consecutive masks every texel that goes dark gets the angle at which it does by signed
   distance interpolation (d_lit / (d_lit + d_next), nagakagachi's SDF based transition blending, the method of
   akasaki1211/sdf_shadow_threshold_map), and that angle becomes the SDF value from which npr_character.fsh calls it
   lit (its inFace response: halfLight = cos/2, smoothstep window, lit where the face RD ramp's alpha passes 0.5);
4. encoding as Endfield's _SDFLightmap: value v = (R + G) / 2 with R = 2v - 1, G = 2v (clamped), drawn for light from
   the character's right; the shader mirrors U for the left, so the face UV must be mirror symmetric (checked);
5. mask (_SDFMask cm_M): g = 0 where the face looks forward (SDF), rising to 1 toward the ears, the jaw's underside
   and the texture's other parts (the mesh's own light); r the skin edge tint, low in the middle of the face; b the
   rim-off select, like g but wider.
"""
import argparse
import math
import os
import re
import struct
import sys

import numpy as np

ANGLES = 17
SIZE = 1024
MASK_SIZE = 256
# npr_character.fsh: the face RD ramp's alpha (lit amount) passes 0.5 at this rampU (donor ramp_faceRD)
RAMP_EDGE = 0.514
FACE_NAME = re.compile(r"(?i)face|顔|脸|颜|kao")
NOT_SKIN = re.compile(r"(?i)eye|brow|lash|mouth|teeth|tooth|tongue|line|white|cheek|blush|emo|tear|shadow|hi\b|\+|"
                      r"目|眉|睫|口|歯|舌|頬")


def read_pmx(path):
    """Positions, normals, UVs, triangles, materials (name, texture, first triangle, count) and bones of a PMX."""
    d = open(path, "rb").read()
    if d[:4] != b"PMX ":
        raise ValueError("not a PMX file")
    n = d[8]
    g = d[9:9 + n]
    p = 9 + n
    enc = "utf-16-le" if g[0] == 0 else "utf-8"
    add_uv, vsz, tsz, bsz = g[1], g[2], g[3], g[5]
    bfmt = {1: "<b", 2: "<h", 4: "<i"}[bsz]
    tfmt = {1: "<b", 2: "<h", 4: "<i"}[tsz]

    def text():
        nonlocal p
        length = struct.unpack_from("<i", d, p)[0]
        p += 4
        s = d[p:p + length].decode(enc, "replace")
        p += length
        return s

    def i32():
        nonlocal p
        v = struct.unpack_from("<i", d, p)[0]
        p += 4
        return v

    def index(size, fmt):
        nonlocal p
        v = struct.unpack_from(fmt, d, p)[0]
        p += size
        return v

    for _ in range(4):
        text()
    nv = i32()
    pos = np.empty((nv, 3), np.float32)
    nrm = np.empty((nv, 3), np.float32)
    uv = np.empty((nv, 2), np.float32)
    for i in range(nv):
        values = struct.unpack_from("<8f", d, p)
        pos[i], nrm[i], uv[i] = values[0:3], values[3:6], values[6:8]
        p += 32 + 16 * add_uv
        weight = d[p]
        p += 1
        p += {0: bsz, 1: 2 * bsz + 4, 2: 4 * bsz + 16, 3: 2 * bsz + 4 + 36, 4: 4 * bsz + 16}[weight] + 4
    nf = i32()
    faces = np.frombuffer(d, {1: np.uint8, 2: np.uint16, 4: np.int32}[vsz], nf, p).astype(np.int64).reshape(-1, 3)
    p += nf * vsz
    textures = [text() for _ in range(i32())]
    materials = []
    first = 0
    for _ in range(i32()):
        name = text()
        text()
        p += 16 + 12 + 4 + 12 + 1 + 16 + 4
        texture = index(tsz, tfmt)
        index(tsz, tfmt)
        p += 1
        toon = d[p]
        p += 1
        if toon == 1:
            p += 1
        else:
            index(tsz, tfmt)
        text()
        count = i32() // 3
        materials.append({"name": name, "texture": textures[texture] if 0 <= texture < len(textures) else None,
                          "first": first, "count": count})
        first += count
    bones = {}
    for _ in range(i32()):
        name = text()
        text()
        position = np.array(struct.unpack_from("<3f", d, p), np.float32)
        p += 12
        index(bsz, bfmt)
        p += 4
        flags = struct.unpack_from("<H", d, p)[0]
        p += 2
        p += bsz if flags & 1 else 12
        if flags & 0x300:
            p += bsz + 4
        if flags & 0x400:
            p += 12
        if flags & 0x800:
            p += 24
        if flags & 0x2000:
            p += 4
        if flags & 0x20:
            p += bsz + 8
            for _ in range(i32()):
                p += bsz
                limited = d[p]
                p += 1
                if limited:
                    p += 24
        bones.setdefault(name, position)
    return {"pos": pos, "uv": uv, "faces": faces, "materials": materials, "bones": bones}


def guess_face(materials):
    """The face skin material: named face (顔, 脸 ...), not one of the face's parts; the largest such."""
    candidates = [m for m in materials if m["count"] > 0 and m["texture"] and FACE_NAME.search(m["name"])
                  and not NOT_SKIN.search(m["name"])]
    return max(candidates, key=lambda m: m["count"]) if candidates else None


def smoothstep(lo, hi, x):
    t = np.clip((x - lo) / max(hi - lo, 1e-9), 0.0, 1.0)
    return t * t * (3.0 - 2.0 * t)


def threshold_for_angle(theta):
    """The SDF value from which npr_character.fsh lights a face texel when the light is theta degrees from the face's
    front toward its side (halfLight = cos/2; response = smoothstep(lo, hi, v) + max(halfLight, 0); lit where the
    response reaches RAMP_EDGE)."""
    half = 0.5 * math.cos(math.radians(theta))
    t = min(max(0.5 - half, 0.001), 0.999)
    lo, hi = max(2.0 * t - 1.0, 0.0), min(2.0 * t, 1.0)
    need = RAMP_EDGE - max(half, 0.0)
    if need <= 0.0:
        return 0.0
    if need >= 1.0:
        return 1.0
    return lo + (hi - lo) * (0.5 - math.sin(math.asin(1.0 - 2.0 * need) / 3.0))


def bake_normals(model, triangles, forward, iterations=20, ellipsoid_share=0.5, log=print):
    """Per vertex of the face: smoothed mesh normal and head ellipsoid normal, mixed. The mesh normals come from the
    triangles' winding, turned outward as a whole when most of the face's area winds into the head (a face modelled
    inside out: 蓝色星原 阿比's, whose normals point into the head too and which MMD draws double-sided); unturned,
    the bake mixed inward normals with outward ellipsoid normals and the SDF came out as noise."""
    used = np.unique(triangles)
    points = model["pos"][used]
    _, weld = np.unique(np.round(points / 1e-4).astype(np.int64), axis=0, return_inverse=True)
    weld = weld.ravel()
    local = np.full(len(model["pos"]), -1, np.int64)
    local[used] = np.arange(len(used))
    welded = weld[local[triangles]]
    lo, hi = points.min(0), points.max(0)
    radii = (hi - lo) / 2.0
    center = (lo + hi) / 2.0 - forward * radii[0] * 0.9
    radii = np.array([radii[0], radii[1], radii[0]]) * 1.05
    a, b, c = (points[local[triangles[:, k]]] for k in range(3))
    face_normals = np.cross(b - a, c - a)
    outward = ((a + b + c) / 3.0 - center) / radii ** 2
    outward /= np.maximum(np.linalg.norm(outward, axis=1, keepdims=True), 1e-12)
    if np.einsum("ij,ij->", face_normals, outward) < 0.0:  # area-weighted: |cross| is twice the area
        log("face SDF: the face winds into the head (modelled inside out); baking with its triangles turned outward")
        face_normals = -face_normals
    normals = np.zeros((weld.max() + 1, 3))
    for k in range(3):
        np.add.at(normals, welded[:, k], face_normals)
    normals /= np.maximum(np.linalg.norm(normals, axis=1, keepdims=True), 1e-12)
    edges = np.concatenate([welded[:, [0, 1]], welded[:, [1, 2]], welded[:, [2, 0]]])
    edges = np.concatenate([edges, edges[:, ::-1]])
    for _ in range(iterations):
        acc = np.zeros_like(normals)
        np.add.at(acc, edges[:, 0], normals[edges[:, 1]])
        normals = 0.5 * normals + 0.5 * acc / np.maximum(np.linalg.norm(acc, axis=1, keepdims=True), 1e-12)
        normals /= np.maximum(np.linalg.norm(normals, axis=1, keepdims=True), 1e-12)
    ellipsoid = (points - center) / radii ** 2
    ellipsoid /= np.maximum(np.linalg.norm(ellipsoid, axis=1, keepdims=True), 1e-12)
    mixed = normals[weld] * (1.0 - ellipsoid_share) + ellipsoid * ellipsoid_share
    out = np.zeros((len(model["pos"]), 3), np.float32)
    out[used] = mixed / np.maximum(np.linalg.norm(mixed, axis=1, keepdims=True), 1e-12)
    return out


def raster(model, triangles, normals, size):
    """The bake normal per texel of the face material's texture (UV v down, as the texture's rows)."""
    image = np.zeros((size, size, 3), np.float32)
    covered = np.zeros((size, size), bool)
    uv = model["uv"] * size - 0.5
    for t in triangles:
        corners = uv[t]
        x0, y0 = np.maximum(np.floor(corners.min(0)).astype(int), 0)
        x1, y1 = np.minimum(np.ceil(corners.max(0)).astype(int), size - 1)
        if x1 < x0 or y1 < y0:
            continue
        ys, xs = np.mgrid[y0:y1 + 1, x0:x1 + 1]
        (ax, ay), (bx, by), (cx, cy) = corners
        den = (by - cy) * (ax - cx) + (cx - bx) * (ay - cy)
        if abs(den) < 1e-12:
            continue
        w0 = ((by - cy) * (xs - cx) + (cx - bx) * (ys - cy)) / den
        w1 = ((cy - ay) * (xs - cx) + (ax - cx) * (ys - cy)) / den
        w2 = 1.0 - w0 - w1
        inside = (w0 >= -1e-4) & (w1 >= -1e-4) & (w2 >= -1e-4)
        if inside.any():
            n = w0[..., None] * normals[t[0]] + w1[..., None] * normals[t[1]] + w2[..., None] * normals[t[2]]
            image[ys[inside], xs[inside]] = n[inside]
            covered[ys[inside], xs[inside]] = True
    image /= np.maximum(np.linalg.norm(image, axis=2, keepdims=True), 1e-12)
    return image, covered


def threshold_map(normal_image, covered, forward, right):
    from scipy import ndimage
    thetas = np.linspace(0.0, 180.0, ANGLES)
    masks = []
    previous = covered
    inner = ndimage.binary_erosion(covered, iterations=2)
    for theta in thetas:
        light = math.cos(math.radians(theta)) * forward + math.sin(math.radians(theta)) * right
        lit = (normal_image @ light > 0.0) & covered
        # despeckle inside the face; the UV island's own border keeps its pixels
        lit = ndimage.binary_closing(ndimage.binary_opening(lit) | (lit & ~inner)) & covered
        lit &= previous
        masks.append(lit)
        previous = lit
    angle = np.zeros(covered.shape, np.float32)
    angle[masks[-1]] = 180.0
    for k in range(ANGLES - 1):
        region = masks[k] & ~masks[k + 1]
        if region.any():
            d_lit = ndimage.distance_transform_edt(masks[k])
            d_next = ndimage.distance_transform_edt(~masks[k + 1])
            share = d_lit / np.maximum(d_lit + d_next, 1e-6)
            angle[region] = thetas[k] + (thetas[k + 1] - thetas[k]) * share[region]
    table = np.linspace(0.0, 180.0, 721)
    values = np.array([threshold_for_angle(t) for t in table])
    return np.interp(angle, table, values).astype(np.float32)


def fill_outside(values, covered):
    """Texels outside the face's UV island take their nearest covered texel's value (no bleeding at the border)."""
    from scipy import ndimage
    _, (iy, ix) = ndimage.distance_transform_edt(~covered, return_indices=True)
    return values[iy, ix]


def face_block(folder, pmx_path, out_dir, face_name=None, log=print):
    """Bakes the face SDF set into out_dir and returns the render package's "face" block, or None with the reason
    logged (no face material, no head bones, an asymmetric face UV)."""
    from PIL import Image
    model = read_pmx(pmx_path)
    face = next((m for m in model["materials"] if m["name"] == face_name), None) if face_name else \
        guess_face(model["materials"])
    if face is None:
        log("face SDF: no face material")
        return None
    triangles = model["faces"][face["first"]:face["first"] + face["count"]]
    uv = model["uv"][np.unique(triangles)]
    if uv.min() < -0.01 or uv.max() > 1.01:
        log("face SDF: %s has UVs outside 0..1" % face["name"])
        return None
    bones = model["bones"]
    # MMD: the model faces -Z with +Y up; its right is -X (checked against the eye bones when present)
    forward = np.array([0.0, 0.0, -1.0])
    right = np.array([-1.0, 0.0, 0.0])
    if "右目" in bones and "左目" in bones and bones["右目"][0] > bones["左目"][0]:
        right = -right
    normals = bake_normals(model, triangles, forward, log=log)
    normal_image, covered = raster(model, triangles, normals, SIZE)
    mirrored = covered[:, ::-1]
    symmetry = (covered & mirrored).sum() / max(covered.sum(), 1)
    if symmetry < 0.95:
        log("face SDF: %s's UV is not mirror symmetric (%.0f%%); the shader mirrors it for the other side"
            % (face["name"], 100 * symmetry))
        return None
    value = fill_outside(threshold_map(normal_image, covered, forward, right), covered)
    rgba = np.zeros((SIZE, SIZE, 4), np.uint8)
    rgba[..., 0] = np.round(np.clip(2.0 * value - 1.0, 0.0, 1.0) * 255)
    rgba[..., 1] = np.round(np.clip(2.0 * value, 0.0, 1.0) * 255)
    rgba[..., 3] = 255
    os.makedirs(out_dir, exist_ok=True)
    Image.fromarray(rgba).save(os.path.join(out_dir, "face_sdf.png"), optimize=True)
    # the mask from how far each texel looks forward; other parts of the texture: the mesh's own light
    front = np.where(covered, normal_image @ forward, -1.0)
    small = Image.fromarray(((front + 1.0) * 127.5).astype(np.uint8)).resize((MASK_SIZE, MASK_SIZE), Image.BILINEAR)
    front = np.asarray(small).astype(np.float32) / 127.5 - 1.0
    mask = np.zeros((MASK_SIZE, MASK_SIZE, 4), np.uint8)
    mask[..., 0] = np.round((0.35 + 0.65 * (1.0 - smoothstep(0.3, 0.8, front))) * 255)
    mask[..., 1] = np.round((1.0 - smoothstep(0.1, 0.4, front)) * 255)
    mask[..., 2] = np.round((1.0 - smoothstep(0.0, 0.5, front)) * 255)
    mask[..., 3] = 255
    Image.fromarray(mask).save(os.path.join(out_dir, "face_sdf_mask.png"), optimize=True)
    rel = os.path.relpath(out_dir, folder).replace(os.sep, "/")
    log("face SDF: %s, %d triangles, UV %.0f%% mirror symmetric" % (face["name"], len(triangles), 100 * symmetry))
    return {"material": face["name"], "sdf": {"png": rel + "/face_sdf.png"},
            "sdfMask": {"png": rel + "/face_sdf_mask.png"}}


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("folder")
    parser.add_argument("--model", help="model file in the folder (default: the largest .pmx)")
    parser.add_argument("--face", help="face skin material name (default: guessed)")
    args = parser.parse_args()
    model = args.model or max((f for f in os.listdir(args.folder) if f.lower().endswith(".pmx")),
                              key=lambda f: os.path.getsize(os.path.join(args.folder, f)), default=None)
    if model is None:
        raise SystemExit("no .pmx in %s" % args.folder)
    block = face_block(args.folder, os.path.join(args.folder, model), os.path.join(args.folder, "npr"), args.face)
    print(block)


if __name__ == "__main__":
    main()
