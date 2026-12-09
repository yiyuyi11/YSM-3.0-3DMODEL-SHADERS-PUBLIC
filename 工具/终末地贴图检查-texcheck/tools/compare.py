#!/usr/bin/env python3
"""compare.py <model.vrm> <dump dir> <out.json>: stages 2 and 3 of the texture pipeline against the source, per material.

Reads TexDump's dump (atlas.rgba, atlas_bc7_L*.rgba, regions.json, npr.zip, maps/): for every material region
- atlas vs the VRM base image as TextureAtlas bakes it (box resample of the tiles, factor, OPAQUE alpha 255 / MASK
  cutoff / BLEND 4x4 dither): RGB PSNR, alpha agreement;
- the converter's BC7 copy vs the atlas: level 0 RGB PSNR / max error / alpha flips, levels 1-4 vs 2x2 rounded-mean mips;
for every ENDFIELD_npr material map of an aligned kind
- the composited layer rect (RGBA8) vs the map image resampled to the rect (channels per kind);
- the layer's BC7 copy vs the RGBA8 layer (level 0 and mips) inside the rect;
- the package rect vs the material's atlas region.
"""
import io
import json
import os
import sys
import zipfile

import numpy as np
from PIL import Image

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from vrmcheck import decode, image_bytes, load_glb, resize  # noqa: E402

Image.MAX_IMAGE_PIXELS = None
DITHER = np.array([0, 8, 2, 10, 12, 4, 14, 6, 3, 11, 1, 9, 15, 7, 13, 5]).reshape(4, 4)
PHYSICAL = {"prop": 0, "emission": 1, "normal": 2, "splitNormal": 3, "outlineMask": 4, "browMask": 4, "baseAlpha": 4}


def read_rgba(path):
    raw = np.fromfile(path, np.uint8)
    w, h = np.frombuffer(raw[:8].tobytes(), "<i4")
    return raw[8:].reshape(h, w, 4)


def psnr(a, b):
    mse = np.mean((a.astype(np.float64) - b.astype(np.float64)) ** 2)
    return 99.0 if mse == 0 else float(10 * np.log10(255.0 ** 2 / mse))


def box(src, sw, sh, w, h, across=1, down=1):
    """TextureAtlas.texels' box resample: src (th, tw, 4) repeated across x down, to (h, w, 4) (int means)."""
    th, tw = src.shape[:2]
    out = np.empty((h, w, 4), np.int64)
    ys = [(int(y * sh // h), max(int(y * sh // h) + 1, int((y + 1) * sh // h))) for y in range(h)]
    xs = [(int(x * sw // w), max(int(x * sw // w) + 1, int((x + 1) * sw // w))) for x in range(w)]
    if across == 1 and down == 1 and sw % w == 0 and sh % h == 0:
        fy, fx = sh // h, sw // w
        return src.reshape(h, fy, w, fx, 4).astype(np.int64).sum(axis=(1, 3)) // (fx * fy)
    # general: integral image over the tiled source
    tiled = np.tile(src, (down, across, 1)).astype(np.int64)
    ii = np.zeros((tiled.shape[0] + 1, tiled.shape[1] + 1, 4), np.int64)
    ii[1:, 1:] = tiled.cumsum(0).cumsum(1)
    y0 = np.array([a for a, _ in ys]); y1 = np.array([b for _, b in ys])
    x0 = np.array([a for a, _ in xs]); x1 = np.array([b for _, b in xs])
    s = ii[y1][:, x1] - ii[y0][:, x1] - ii[y1][:, x0] + ii[y0][:, x0]
    n = ((y1 - y0)[:, None] * (x1 - x0)[None, :])[..., None]
    out[:] = s // n
    return out


def bake(src, region, tiling, alpha_mode, cutoff, factor):
    w, h = region[2], region[3]
    across, down = (tiling[2], tiling[3]) if tiling else (1, 1)
    th, tw = src.shape[:2]
    if across * down > 1:
        pass
    avg = box(src, tw * across, th * down, w, h, across, down)
    rgb = np.round(avg[..., :3] * np.clip(factor[:3], 0, 1)).astype(np.int64)
    alpha = avg[..., 3] * np.clip(factor[3], 0, 1)
    if alpha_mode == 0:
        a = np.full((h, w), 255)
    elif alpha_mode == 1:
        a = np.where(alpha >= cutoff * 255, 255, 0)
    else:
        yy, xx = np.mgrid[0:h, 0:w]
        a = np.where(alpha >= (DITHER[yy & 3, xx & 3] + 0.5) * 255 / 16, 255, 0)
    return np.dstack([rgb, a]).astype(np.uint8)


def mips(img, levels):
    out = [img.astype(np.int64)]
    for _ in range(levels):
        a = out[-1]
        h, w = a.shape[0] // 2, a.shape[1] // 2
        out.append((a[:2 * h:2, :2 * w:2] + a[1::2, :2 * w:2] + a[:2 * h:2, 1::2] + a[1::2, 1::2] + 2) // 4)
    return out


def region_slice(r, scale=1.0, pad=0):
    x, y, w, h = r
    x0, y0 = int(np.floor(x * scale)) + pad, int(np.floor(y * scale)) + pad
    x1, y1 = int(np.ceil((x + w) * scale)) - pad, int(np.ceil((y + h) * scale)) - pad
    return slice(y0, max(y0 + 1, y1)), slice(x0, max(x0 + 1, x1))


def main():
    vrm, dump, out = sys.argv[1:4]
    doc, binary = load_glb(vrm)
    regions = json.load(open(os.path.join(dump, "regions.json")))
    atlas = read_rgba(os.path.join(dump, "atlas.rgba"))
    bc7 = [read_rgba(os.path.join(dump, f"atlas_bc7_L{i}.rgba")) for i in range(5)
           if os.path.exists(os.path.join(dump, f"atlas_bc7_L{i}.rgba"))]
    ref_mips = mips(atlas, len(bc7) - 1) if bc7 else []
    report = {"atlas": list(atlas.shape[1::-1]), "bc7_levels": len(bc7), "materials": [], "maps": [], "issues": []}
    issue = report["issues"].append
    cache = {}

    def src(i):
        if i not in cache:
            cache[i], _ = decode(image_bytes(doc, binary, i))
        return cache[i]

    seen = set()
    for r in regions:
        if r["region"] is None:
            continue
        row = {"name": r["name"], "region": r["region"], "image": r["image"], "tiling": r["tiling"]}
        key = tuple(r["region"])
        sl = region_slice(r["region"])
        got = atlas[sl]
        if r["image"] >= 0:
            want = bake(src(r["image"]), r["region"], r["tiling"], r["alpha"], r["cutoff"], r["factor"])
            row["atlas_psnr"] = round(psnr(got[..., :3], want[..., :3]), 2)
            row["atlas_alpha_diff"] = round(float(np.mean(got[..., 3] != want[..., 3])), 5)
            if row["atlas_psnr"] < 40 or row["atlas_alpha_diff"] > 0.01:
                issue(f"{r['name']}: atlas region differs from its baked base image (PSNR {row['atlas_psnr']}, "
                      f"alpha {row['atlas_alpha_diff']:.3%})")
        if bc7 and key not in seen:
            levels = []
            for lv, (b, m) in enumerate(zip(bc7, ref_mips)):
                s = region_slice(r["region"], 1 / 2 ** lv, pad=1 if lv else 0)
                bb, mm = b[s].astype(np.int64), m[s]
                e = np.abs(bb[..., :3] - mm[..., :3])
                levels.append({"psnr": round(psnr(bb[..., :3], mm[..., :3]), 2), "max": int(e.max(initial=0)),
                               "p999": int(np.percentile(e.max(axis=2), 99.9)) if e.size else 0,
                               "alpha_flips": round(float(np.mean((bb[..., 3] >= 128) != (mm[..., 3] >= 128))), 5)})
            row["bc7"] = levels
            l0 = levels[0]
            if l0["psnr"] < 34 or l0["alpha_flips"] > 0:
                issue(f"{r['name']}: atlas BC7 level 0 PSNR {l0['psnr']} max {l0['max']} alpha flips "
                      f"{l0['alpha_flips']:.3%}")
            for lv, l in enumerate(levels[1:], 1):
                if l["psnr"] < 30:
                    issue(f"{r['name']}: atlas BC7 level {lv} PSNR {l['psnr']} (vs 2x2 mean mip)")
        seen.add(key)
        report["materials"].append(row)

    # NPR maps
    mpath = os.path.join(dump, "maps", "maps.json")
    if os.path.exists(mpath):
        maps = json.load(open(mpath))
        zf = zipfile.ZipFile(os.path.join(dump, "npr.zip"))
        lw, lh = maps["width"], maps["height"]
        fx, fy = lw / maps["atlas"][0], lh / maps["atlas"][1]
        layers, layers_bc7 = {}, {}
        for l in range(maps["layers"]):
            layers[l] = read_rgba(os.path.join(dump, "maps", f"layer{l}.rgba"))
            layers_bc7[l] = [read_rgba(os.path.join(dump, "maps", f"layer{l}_bc7_L{i}.rgba")) for i in range(5)
                             if os.path.exists(os.path.join(dump, "maps", f"layer{l}_bc7_L{i}.rgba"))]
        layer_mips = {l: mips(a, 4) for l, a in layers.items()}
        reg_by_name = {}
        for r in regions:
            if r["region"] is not None and r["name"] not in reg_by_name:
                reg_by_name[r["name"]] = r
        painted = {}
        for m in maps["materials"]:
            r = reg_by_name.get(m["name"])
            if r is not None and r["tiling"] is None and [float(v) for v in r["region"]] != m["rect"]:
                issue(f"{m['name']}: package rect {m['rect']} != atlas region {r['region']}")
            for kind, ref in m["maps"].items():
                if kind not in PHYSICAL:
                    continue
                layer = maps["layerOf"].get(kind, -1)
                row = {"material": m["name"], "kind": kind, "file": ref["file"], "layer": layer}
                rect = m["rect"]
                rkey = (kind, tuple(rect))
                if rkey in painted:
                    row["painted_by"] = painted[rkey]
                    report["maps"].append(row)
                    continue
                painted[rkey] = m["name"]
                if layer < 0:
                    issue(f"{m['name']}: map {kind} has no layer")
                    continue
                img = np.asarray(Image.open(io.BytesIO(zf.read(ref["file"]))).convert("RGBA"))
                s = region_slice(rect, fx, pad=1)
                h = s[0].stop - s[0].start
                w = s[1].stop - s[1].start
                if h <= 0 or w <= 0:
                    continue
                # sample the map at the texel centres of the rect's layer texels (uv = (t + 0.5) / f - rect)
                ys = ((np.arange(s[0].start, s[0].stop) + 0.5) / fy - rect[1]) / rect[3]
                xs = ((np.arange(s[1].start, s[1].stop) + 0.5) / fx - rect[0]) / rect[2]
                identity = ref["scale"] == [1.0, 1.0] and ref["offset"] == [0.0, 0.0]
                if identity:
                    small = resize(img, max(1, int(round(rect[2] * fx))), max(1, int(round(rect[3] * fy))))
                    sy = np.clip((ys * small.shape[0]).astype(int), 0, small.shape[0] - 1)
                    sx = np.clip((xs * small.shape[1]).astype(int), 0, small.shape[1] - 1)
                    want = small[sy][:, sx].astype(np.int64)
                else:
                    tu = xs * ref["scale"][0] + ref["offset"][0]
                    tv = (1 - ys) * ref["scale"][1] + ref["offset"][1]
                    px = np.minimum(img.shape[1] - 1, ((tu - np.floor(tu)) * img.shape[1]).astype(int))
                    py = np.minimum(img.shape[0] - 1, ((1 - (tv - np.floor(tv))) * img.shape[0]).astype(int))
                    want = img[py][:, px].astype(np.int64)
                got = layers[layer][s].astype(np.int64)
                if kind == "outlineMask":
                    chans, g, wv = [0, 1], got[..., [0, 1]], want[..., [0, 1]]
                elif kind == "browMask":
                    g, wv = got[..., [2]], want[..., [0]]
                elif kind == "baseAlpha":
                    g, wv = got[..., [3]], want[..., [0]]
                elif kind == "emission":
                    g, wv = (got[..., 3:4] > 0).astype(np.int64) * 255, (want[..., :3].max(axis=2, keepdims=True)
                                                                         > 2).astype(np.int64) * 255
                elif kind == "prop" and m["name"].startswith("hair"):
                    g, wv = got[..., [0, 2]], want[..., [0, 2]]
                else:
                    g, wv = got, want
                row["layer_psnr"] = round(psnr(g, wv), 2)
                if row["layer_psnr"] < 30 and kind != "emission":
                    issue(f"{m['name']}: {kind} layer rect vs its map: PSNR {row['layer_psnr']}")
                if kind == "emission":
                    agree = float(np.mean(g == wv))
                    row["emission_agree"] = round(agree, 4)
                    if agree < 0.97:
                        issue(f"{m['name']}: emission layer coverage agrees on only {agree:.1%} of the rect")
                # BC7 vs RGBA8 inside the rect
                levels = []
                for lv, b in enumerate(layers_bc7.get(layer, [])):
                    sl = region_slice(rect, fx / 2 ** lv, pad=1)
                    bb = b[sl].astype(np.int64)
                    mm = layer_mips[layer][lv][sl]
                    chan = {"outlineMask": [0, 1], "browMask": [2], "baseAlpha": [3]}.get(kind, [0, 1, 2, 3])
                    e = np.abs(bb[..., chan] - mm[..., chan])
                    levels.append({"psnr": round(psnr(bb[..., chan], mm[..., chan]), 2),
                                   "max": int(e.max(initial=0))})
                row["bc7"] = levels
                if levels and levels[0]["psnr"] < 32:
                    issue(f"{m['name']}: {kind} BC7 layer level 0 PSNR {levels[0]['psnr']} max {levels[0]['max']}")
                for lv, l in enumerate(levels[1:], 1):
                    if l["psnr"] < 30:
                        issue(f"{m['name']}: {kind} BC7 layer level {lv} PSNR {l['psnr']}")
                report["maps"].append(row)
    json.dump(report, open(out, "w"), indent=1)
    print(f"{dump}: {len(report['materials'])} regions, {len(report['maps'])} maps, {len(report['issues'])} issues")
    for s in report["issues"]:
        print("  -", s)


if __name__ == "__main__":
    main()
