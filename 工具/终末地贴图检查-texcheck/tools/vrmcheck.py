#!/usr/bin/env python3
"""vrmcheck.py <model.vrm> <out.json> [--ref <original user vrm>] [--role NAME]

Per-material texture audit of an Endfield VRM (stage 1 of the texture pipeline):
- every glTF material: base image (name, size, PNG colour type / bit depth), alpha mode / cutoff / factor, triangles,
  uv bounds and the share of uv outside 0..1, the atlas key YSM's TextureAtlas groups it by (image, factor, alpha,
  tiles), and what its triangles actually sample (uv rasterised over the image): mean colour, share of texels under the
  cutoff (MASK) / transparent, black / white share;
- ENDFIELD_npr.materials maps: image size, channel means under the material's uv, structure-inside-uv alignment score
  (map gradient energy inside the uv cover of all materials sharing the base image / the cover's area share);
- materials sharing one atlas region (same TextureAtlas key) whose maps differ (only the first one's maps get painted);
- base images against a reference VRM (the user's original export) by name: identical / changed pixels (PSNR).
"""
import argparse
import hashlib
import io
import json
import struct
import sys
import zlib

import numpy as np
from PIL import Image, ImageDraw

Image.MAX_IMAGE_PIXELS = None
COMP = {5120: np.int8, 5121: np.uint8, 5122: np.int16, 5123: np.uint16, 5125: np.uint32, 5126: np.float32}
NCOMP = {"SCALAR": 1, "VEC2": 2, "VEC3": 3, "VEC4": 4, "MAT4": 16}
ALIGNED = ["prop", "emission", "normal", "splitNormal", "outlineMask", "browMask", "baseAlpha", "emotion"]


def load_glb(path):
    b = open(path, "rb").read()
    magic, _, length = struct.unpack("<4sII", b[:12])
    assert magic == b"glTF", path
    at, doc, binary = 12, None, None
    while at < length:
        size, kind = struct.unpack("<I4s", b[at:at + 8])
        chunk = b[at + 8:at + 8 + size]
        if kind == b"JSON":
            doc = json.loads(chunk)
        elif kind == b"BIN\x00" and binary is None:
            binary = chunk
        at += 8 + size
    return doc, binary


def accessor(doc, binary, index):
    a = doc["accessors"][index]
    bv = doc["bufferViews"][a["bufferView"]]
    dt = np.dtype(COMP[a["componentType"]])
    n = NCOMP[a["type"]]
    off = bv.get("byteOffset", 0) + a.get("byteOffset", 0)
    stride = bv.get("byteStride", 0) or dt.itemsize * n
    count = a["count"]
    raw = np.frombuffer(binary, dtype=np.uint8, count=stride * (count - 1) + dt.itemsize * n, offset=off)
    out = np.lib.stride_tricks.as_strided(raw, shape=(count, n * dt.itemsize), strides=(stride, 1)).copy()
    out = out.view(dt).reshape(count, n)
    if a.get("normalized") and dt != np.float32:
        out = out.astype(np.float32) / np.iinfo(dt).max
    return out


def image_bytes(doc, binary, index):
    im = doc["images"][index]
    bv = doc["bufferViews"][im["bufferView"]]
    off = bv.get("byteOffset", 0)
    return binary[off:off + bv["byteLength"]]


def png_header(data):
    if data[:8] != b"\x89PNG\r\n\x1a\n":
        return None
    w, h, depth, ctype = struct.unpack(">IIBB", data[16:26])
    return {"w": w, "h": h, "depth": depth, "ctype": ctype}


def decode(data):
    im = Image.open(io.BytesIO(data))
    im.load()
    mode = im.mode
    return np.asarray(im.convert("RGBA")), mode


def uv_mask(uvs, tris, w, h):
    """Rasterised uv cover (bool h x w) of the triangles, uv wrapped per triangle into its tile, v down (glTF)."""
    img = Image.new("L", (w, h), 0)
    d = ImageDraw.Draw(img)
    t = uvs[tris]  # (n, 3, 2)
    shift = np.floor(t.mean(axis=1))  # tile of each triangle
    t = t - shift[:, None, :]
    px = t * np.array([w, h])
    for tri in px:
        pts = [tuple(p) for p in tri]
        d.polygon(pts, fill=255)
        # parts beyond the tile edge wrap (sampler REPEAT)
        if tri.min() < 0 or tri[:, 0].max() > w or tri[:, 1].max() > h:
            for dx in (-w, 0, w):
                for dy in (-h, 0, h):
                    if dx or dy:
                        d.polygon([(x + dx, y + dy) for x, y in pts], fill=255)
    return np.asarray(img) > 0


def resize_mask(mask, w, h):
    if mask.shape == (h, w):
        return mask
    return np.asarray(Image.fromarray(mask.astype(np.uint8) * 255).resize((w, h), Image.BILINEAR)) > 64

def resize(rgba, w, h):
    """Box resize per channel: PIL premultiplies RGBA by alpha when resampling, which blackens maps whose alpha is
    data (gloss, smoothness), not opacity."""
    return np.dstack([np.asarray(Image.fromarray(np.ascontiguousarray(rgba[..., c])).resize((w, h), Image.BOX))
                      for c in range(rgba.shape[2])])



def structure(rgba):
    """Gradient energy per texel (rgb + a), for 'where is detail'."""
    f = rgba.astype(np.float32)
    gx = np.abs(np.diff(f, axis=1, append=f[:, -1:])).sum(axis=2)
    gy = np.abs(np.diff(f, axis=0, append=f[-1:])).sum(axis=2)
    return gx + gy


def alignment(rgba, cover):
    """Share of the map's gradient energy inside the uv cover divided by the cover's area share (1 = no relation)."""
    e = structure(rgba)
    total = e.sum()
    if total <= 0 or cover.mean() <= 0:
        return None
    return float((e[cover].sum() / total) / cover.mean())


def psnr(a, b):
    mse = np.mean((a.astype(np.float32) - b.astype(np.float32)) ** 2)
    return 99.0 if mse == 0 else float(10 * np.log10(255.0 ** 2 / mse))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("vrm")
    ap.add_argument("out")
    ap.add_argument("--ref")
    ap.add_argument("--role", default="")
    args = ap.parse_args()
    doc, binary = load_glb(args.vrm)
    report = {"file": args.vrm, "role": args.role, "materials": [], "images": {}, "issues": []}
    issue = report["issues"].append

    # triangles per material (all meshes/primitives)
    per_mat = {}
    for mi, mesh in enumerate(doc.get("meshes", [])):
        for p in mesh["primitives"]:
            m = p.get("material", -1)
            if "TEXCOORD_0" not in p["attributes"]:
                issue(f"mesh {mesh.get('name')} primitive without TEXCOORD_0 (material {m})")
                continue
            uv = accessor(doc, binary, p["attributes"]["TEXCOORD_0"]).astype(np.float64)
            idx = accessor(doc, binary, p["indices"]).reshape(-1, 3).astype(np.int64) if "indices" in p else \
                np.arange(len(uv)).reshape(-1, 3)
            if "TEXCOORD_1" in p["attributes"]:
                issue(f"mesh {mesh.get('name')} has TEXCOORD_1 (ignored by YSM)")
            per_mat.setdefault(m, []).append((uv, idx, mesh.get("name")))

    images = {}

    def img(i):
        if i not in images:
            data = image_bytes(doc, binary, i)
            arr, mode = decode(data)
            hdr = png_header(data)
            images[i] = arr
            name = doc["images"][i].get("name", "")
            info = {"name": name, "bytes": len(data), "w": arr.shape[1], "h": arr.shape[0], "mode": mode,
                    "png": hdr, "md5": hashlib.md5(arr.tobytes()).hexdigest()[:12],
                    "mean": [round(float(x), 1) for x in arr.reshape(-1, 4).mean(axis=0)],
                    "alpha_min": int(arr[..., 3].min()), "alpha_max": int(arr[..., 3].max())}
            if hdr and (hdr["depth"] != 8 or hdr["ctype"] not in (2, 6)):
                info["unusual_png"] = True
            report["images"][str(i)] = info
        return images[i]

    textures = doc.get("textures", [])
    npr = doc.get("extensions", {}).get("ENDFIELD_npr", {})
    nmats = npr.get("materials", {})
    covers = {}  # base image -> union cover at a working size
    mat_rows = []
    for gi, m in enumerate(doc.get("materials", [])):
        if gi not in per_mat:
            continue
        pbr = m.get("pbrMetallicRoughness", {})
        tex = pbr.get("baseColorTexture")
        image = textures[tex["index"]].get("source") if tex else None
        if tex and tex.get("texCoord", 0) != 0:
            issue(f"{m.get('name')}: baseColorTexture texCoord {tex.get('texCoord')}")
        if tex and "extensions" in tex:
            issue(f"{m.get('name')}: baseColorTexture extensions {list(tex['extensions'])} (YSM ignores them)")
        factor = pbr.get("baseColorFactor", [1, 1, 1, 1])
        mode = m.get("alphaMode", "OPAQUE")
        cutoff = m.get("alphaCutoff", 0.5)
        uvs = np.concatenate([u for u, _, _ in per_mat[gi]])
        offs = np.cumsum([0] + [len(u) for u, _, _ in per_mat[gi]])[:-1]
        tris = np.concatenate([t + o for (_, t, _), o in zip(per_mat[gi], offs)])
        used = np.unique(tris)
        uu = uvs[used]
        lo, hi = uu.min(axis=0), uu.max(axis=0)
        outside = float(np.mean((uu < -0.01) | (uu > 1.01)))
        # YSM's TextureAtlas tiling (OVERSHOOT 0.01)
        u0, v0 = np.floor(lo + 0.01)
        across = max(1.0, np.ceil(hi[0] - 0.01) - u0)
        down = max(1.0, np.ceil(hi[1] - 0.01) - v0)
        tiling = [int(u0), int(v0), int(across), int(down)]
        row = {"index": gi, "name": m.get("name"), "image": image, "alpha": mode, "cutoff": cutoff,
               "factor": [round(x, 4) for x in factor], "doubleSided": m.get("doubleSided", False),
               "triangles": int(len(tris)), "uv_min": [round(float(x), 4) for x in lo],
               "uv_max": [round(float(x), 4) for x in hi], "uv_outside": round(outside, 4), "tiling": tiling,
               "meshes": sorted({n for _, _, n in per_mat[gi]})}
        if tiling != [0, 0, 1, 1]:
            row["repeats"] = True
        if image is not None:
            a = img(image)
            h, w = a.shape[:2]
            s = min(1.0, 1024 / max(w, h))
            cw, ch = max(1, int(w * s)), max(1, int(h * s))
            cover = uv_mask(uvs, tris, cw, ch)
            small = resize(a, cw, ch) if s < 1 else a
            covers.setdefault(image, np.zeros_like(cover))
            covers[image] |= cover
            sel = small[cover]
            row["cover"] = round(float(cover.mean()), 4)
            if len(sel):
                row["mean_rgba"] = [round(float(x), 1) for x in sel.mean(axis=0)]
                row["black"] = round(float(np.mean(sel[:, :3].max(axis=1) < 10)), 4)
                row["white"] = round(float(np.mean(sel[:, :3].min(axis=1) > 245)), 4)
                if mode == "MASK":
                    row["under_cutoff"] = round(float(np.mean(sel[:, 3] * factor[3] < cutoff * 255)), 4)
                elif mode == "BLEND":
                    row["alpha_mean"] = round(float(sel[:, 3].mean() * factor[3]), 1)
                    row["transparent"] = round(float(np.mean(sel[:, 3] * factor[3] < 128)), 4)
                else:
                    row["alpha_lt128_ignored"] = round(float(np.mean(sel[:, 3] < 128)), 4)
            row["_cover"] = cover
        mat_rows.append(row)

    # alignment of base images and maps against the union cover of their base image
    for row in mat_rows:
        cover = covers.get(row["image"]) if row["image"] is not None else None
        if cover is not None:
            row["base_align"] = alignment(resize(img(row["image"]), cover.shape[1], cover.shape[0]), cover)
        entry = nmats.get(row["name"])
        row["npr"] = None
        if entry is None:
            continue
        maps = {}
        for kind, ref in (entry.get("maps") or {}).items():
            if "image" not in ref:
                continue
            a = img(ref["image"])
            info = {"image": ref["image"], "name": doc["images"][ref["image"]].get("name", ""),
                    "size": [a.shape[1], a.shape[0]]}
            if "scale" in ref or "offset" in ref:
                info["scale"] = ref.get("scale")
                info["offset"] = ref.get("offset")
            if cover is not None and kind in ALIGNED and "scale" not in ref and "offset" not in ref:
                c = resize_mask(cover, a.shape[1], a.shape[0]) if max(a.shape[:2]) <= 1024 else None
                if c is None:
                    s = 1024 / max(a.shape[:2])
                    small = resize(a, int(a.shape[1] * s), int(a.shape[0] * s))
                    c = resize_mask(cover, small.shape[1], small.shape[0])
                else:
                    small = a
                own = resize_mask(row["_cover"], small.shape[1], small.shape[0])
                sel = small[own]
                if len(sel):
                    info["mean_under_uv"] = [round(float(x), 1) for x in sel.mean(axis=0)]
                al = alignment(small, c)
                info["align"] = None if al is None else round(al, 3)
                if (al is not None and al < 1.05 and c.mean() < 0.7 and np.ptp(small.reshape(-1, 4), axis=0).max() > 0
                        and structure(small).mean() > 0.5):
                    issue(f"{row['name']}: map {kind} ({info['name']}) structure not inside the uv cover "
                          f"(align {al:.2f}, cover {c.mean():.2f})")
            maps[kind] = info
        row["npr"] = {"source": entry.get("source"), "maps": maps, "params": len(entry.get("params", {}))}

    # materials sharing one atlas region (TextureAtlas.Key: image, factor, alpha, cutoff, tiles; face_01 alone)
    groups = {}
    for row in mat_rows:
        ident = ("face", row["index"]) if row["name"] == "face_01" else row["image"]
        key = (ident, tuple(row["factor"]), row["alpha"], row["cutoff"] if row["alpha"] == "MASK" else 0.5,
               row["tiling"][2], row["tiling"][3])
        groups.setdefault(key, []).append(row)
    report["regions"] = []
    for key, rows in groups.items():
        names = [r["name"] for r in rows]
        report["regions"].append(names)
        if len(rows) > 1:
            def sig(r):
                maps = (r["npr"] or {}).get("maps", {})
                return {k: (v["image"], tuple(v.get("scale") or ()), tuple(v.get("offset") or ())) for k, v in
                        maps.items() if k in ALIGNED}
            first = sig(rows[0])
            for r in rows[1:]:
                other = sig(r)
                if other != first:
                    diff = sorted(set(first.items()) ^ set(other.items()))
                    issue(f"region shared by {rows[0]['name']} and {r['name']}: aligned maps differ {diff} "
                          f"(the compositor paints the first material's)")

    for row in mat_rows:
        row.pop("_cover", None)
        if row.get("alpha") == "MASK" and row.get("under_cutoff", 0) > 0.5 and "shadow" not in (row["name"] or ""):
            issue(f"{row['name']}: MASK and {row['under_cutoff']:.0%} of its uv cover is under the cutoff "
                  f"{row['cutoff']}")
        if row.get("black", 0) > 0.6:
            issue(f"{row['name']}: {row['black']:.0%} of its uv cover is black")
        if row.get("uv_outside", 0) > 0.001:
            issue(f"{row['name']}: {row['uv_outside']:.1%} of uv outside 0..1 (tiling {row['tiling']})")
        if row.get("base_align") is not None and row["base_align"] < 1.0 and row.get("cover", 1) < 0.6:
            issue(f"{row['name']}: base image detail not inside its uv cover (align {row['base_align']:.2f})")
    report["materials"] = mat_rows

    # used-material list vs ENDFIELD_npr.materials
    used_names = {r["name"] for r in mat_rows}
    for name in nmats:
        if name not in used_names:
            issue(f"ENDFIELD_npr.materials names {name}, not a used material")
    for r in mat_rows:
        if r["name"] not in nmats and not r["name"].startswith(("eyeshadow", "hairshadow")):
            issue(f"used material {r['name']} has no ENDFIELD_npr.materials entry")

    # base images against the reference export
    if args.ref:
        rdoc, rbin = load_glb(args.ref)
        rnames = {im.get("name"): i for i, im in enumerate(rdoc.get("images", []))}
        cmp = {}
        for row in mat_rows:
            i = row["image"]
            if i is None or str(i) in cmp:
                continue
            name = doc["images"][i].get("name")
            if name not in rnames:
                cmp[str(i)] = {"name": name, "ref": "missing"}
                continue
            ra, _ = decode(image_bytes(rdoc, rbin, rnames[name]))
            a = img(i)
            if ra.shape != a.shape:
                cmp[str(i)] = {"name": name, "ref": "size", "ref_size": [ra.shape[1], ra.shape[0]]}
            else:
                cmp[str(i)] = {"name": name, "ref": "same" if np.array_equal(ra, a) else "changed",
                               "psnr_rgb": round(psnr(ra[..., :3], a[..., :3]), 2),
                               "psnr_a": round(psnr(ra[..., 3], a[..., 3]), 2)}
        # material -> image name in the reference
        rmat = {}
        for m in rdoc.get("materials", []):
            t = m.get("pbrMetallicRoughness", {}).get("baseColorTexture")
            rmat[m.get("name")] = (rdoc["images"][rdoc["textures"][t["index"]]["source"]].get("name") if t else None,
                                   m.get("alphaMode", "OPAQUE"), m.get("alphaCutoff", 0.5))
        for row in mat_rows:
            ref = rmat.get(row["name"])
            mine = (doc["images"][row["image"]].get("name") if row["image"] is not None else None, row["alpha"],
                    row["cutoff"])
            if ref is None:
                cmp.setdefault("materials", {})[row["name"]] = "not in reference"
            elif ref != mine:
                cmp.setdefault("materials", {})[row["name"]] = {"ref": ref, "now": mine}
        report["reference"] = cmp

    json.dump(report, open(args.out, "w"), indent=1, default=lambda o: o.item() if hasattr(o, "item") else str(o))
    print(f"{args.role or args.vrm}: {len(mat_rows)} used materials, {len(report['images'])} images decoded, "
          f"{len(report['issues'])} issues")
    for s in report["issues"]:
        print("  -", s)


if __name__ == "__main__":
    main()
