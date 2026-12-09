#!/usr/bin/env python3
"""uvview.py <model.vrm> <material> <out.png> [size]: the material's base image and every ENDFIELD_npr map of it, each
with the material's uv triangles drawn over it (wrapped into 0..1), side by side; for checking what a material samples."""
import sys

import numpy as np
from PIL import Image, ImageDraw

sys.path.insert(0, __import__("os").path.dirname(__file__))
from vrmcheck import accessor, decode, image_bytes, load_glb  # noqa: E402


def main():
    path, name, out = sys.argv[1:4]
    size = int(sys.argv[4]) if len(sys.argv) > 4 else 512
    doc, binary = load_glb(path)
    gi = next(i for i, m in enumerate(doc["materials"]) if m.get("name") == name)
    m = doc["materials"][gi]
    panels = []
    tex = m.get("pbrMetallicRoughness", {}).get("baseColorTexture")
    if tex:
        panels.append(("base", doc["textures"][tex["index"]]["source"]))
    entry = doc.get("extensions", {}).get("ENDFIELD_npr", {}).get("materials", {}).get(name, {})
    for kind, ref in (entry.get("maps") or {}).items():
        if "image" in ref:
            panels.append((kind, ref["image"]))
    tris = []
    for mesh in doc["meshes"]:
        for p in mesh["primitives"]:
            if p.get("material") == gi:
                uv = accessor(doc, binary, p["attributes"]["TEXCOORD_0"]).astype(np.float64)
                idx = accessor(doc, binary, p["indices"]).reshape(-1, 3)
                tris.append(uv[idx])
    tris = np.concatenate(tris)
    tris = tris - np.floor(tris.mean(axis=1))[:, None, :]
    sheet = Image.new("RGB", (size * len(panels), size + 16), (40, 40, 40))
    for k, (kind, image) in enumerate(panels):
        a, _ = decode(image_bytes(doc, binary, image))
        rgb = Image.fromarray(a).convert("RGBA")
        # alpha shown over a checker
        bg = Image.new("RGBA", rgb.size, (90, 90, 90, 255))
        im = Image.alpha_composite(bg, rgb) if kind == "base" else Image.fromarray(a[..., :3])
        im = im.convert("RGB").resize((size, size), Image.BILINEAR)
        d = ImageDraw.Draw(im)
        for t in tris[:: max(1, len(tris) // 6000)]:
            p = [(float(u) * size, float(v) * size) for u, v in t]
            d.line(p + [p[0]], fill=(255, 0, 255), width=1)
        sheet.paste(im, (k * size, 16))
        ImageDraw.Draw(sheet).text((k * size + 4, 2), f"{kind} #{image} {a.shape[1]}x{a.shape[0]}",
                                   fill=(255, 255, 255))
    sheet.save(out)
    print(out)


if __name__ == "__main__":
    main()
