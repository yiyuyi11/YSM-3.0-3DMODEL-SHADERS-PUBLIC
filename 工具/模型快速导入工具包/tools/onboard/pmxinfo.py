#!/usr/bin/env python3
"""pmxinfo.py <model.pmx>: what an onboarding check needs to know about a PMX 2.0/2.1 model, as JSON.

Counts; MMD standard bones and face morphs present; materials with their textures, alpha and UV range; textures
that are missing (resolved as YSM resolves them: backslashes, case-insensitive per segment, files only); rigid
bodies and joints (YSM turns them into spring chains)."""
import json
import os
import struct
import sys

import numpy as np

STANDARD = ["センター", "上半身", "下半身", "首", "頭", "左肩", "左腕", "左ひじ", "左手首", "右肩", "右腕", "右ひじ",
            "右手首", "左足", "左ひざ", "左足首", "右足", "右ひざ", "右足首"]
FACE = ["まばたき", "ウィンク", "ウィンク右", "あ", "い", "う", "え", "お", "笑い", "怒り", "困る"]


class Reader:
    def __init__(self, data):
        self.d, self.p = data, 0

    def take(self, fmt):
        value = struct.unpack_from(fmt, self.d, self.p)
        self.p += struct.calcsize(fmt)
        return value if len(value) > 1 else value[0]

    def skip(self, n):
        self.p += n

    def text(self, enc):
        n = self.take("<i")
        raw = self.d[self.p:self.p + n]
        self.p += n
        return raw.decode("utf-16-le" if enc == 0 else "utf-8", "replace")

    def index(self, size):
        return self.take({1: "<b", 2: "<h", 4: "<i"}[size])


def resolve(base, relative):
    """A file beside the model as YSM finds it, or None."""
    current = base
    for segment in relative.replace("\\", "/").split("/"):
        if segment in ("", "."):
            continue
        if segment == "..":
            current = os.path.dirname(current)
            continue
        exact = os.path.join(current, segment)
        if os.path.exists(exact):
            current = exact
            continue
        if not os.path.isdir(current):
            return None
        match = [f for f in os.listdir(current) if f.lower() == segment.lower()]
        if not match:
            return None
        current = os.path.join(current, match[0])
    return current if os.path.isfile(current) else None


def read(path, with_materials=False):
    r = Reader(open(path, "rb").read())
    if r.take("<4s") != b"PMX ":
        raise ValueError("not a PMX file")
    version = r.take("<f")
    globals_ = list(r.take("<%dB" % r.take("<B")))
    enc, extra_uv, vsize, tsize, msize, bsize, morph_size, rsize = globals_[:8]
    name = r.text(enc)
    r.text(enc)
    r.text(enc)
    r.text(enc)
    count = r.take("<i")
    uvs = np.zeros((count, 2), np.float32)
    for v in range(count):
        r.skip(24)
        uvs[v] = r.take("<2f")
        r.skip(16 * extra_uv)
        kind = r.take("<B")
        r.skip({0: bsize, 1: 2 * bsize + 4, 2: 4 * bsize + 16, 3: 2 * bsize + 40, 4: 4 * bsize + 16}[kind] + 4)
    index_count = r.take("<i")
    fmt = {1: "B", 2: "H", 4: "i"}[vsize]
    faces = np.frombuffer(r.d, dtype=np.dtype("<" + fmt), count=index_count, offset=r.p).astype(np.int64)
    r.skip(index_count * vsize)
    textures = [r.text(enc) for _ in range(r.take("<i"))]
    materials, first = [], 0
    for _ in range(r.take("<i")):
        material_name = r.text(enc)
        r.text(enc)
        diffuse = r.take("<4f")
        r.skip(28)
        r.take("<B")
        r.skip(20)
        texture = r.index(tsize)
        r.index(tsize)
        r.skip(1)
        if r.take("<B") == 0:
            r.index(tsize)
        else:
            r.skip(1)
        r.text(enc)
        indices = r.take("<i")
        used = faces[first:first + indices]
        first += indices
        uv = uvs[np.unique(used)] if len(used) else np.zeros((1, 2), np.float32)
        materials.append({"name": material_name, "faces": indices // 3, "alpha": round(diffuse[3], 3),
                          "texture": textures[texture] if 0 <= texture < len(textures) else None,
                          "uv": [round(float(uv[:, 0].min()), 3), round(float(uv[:, 0].max()), 3),
                                 round(float(uv[:, 1].min()), 3), round(float(uv[:, 1].max()), 3)]})
    bones = []
    for _ in range(r.take("<i")):
        bones.append(r.text(enc))
        r.text(enc)
        r.skip(12)
        r.index(bsize)
        r.skip(4)
        flags = r.take("<H")
        r.skip(bsize if flags & 0x1 else 12)
        if flags & 0x300:
            r.skip(bsize + 4)
        if flags & 0x400:
            r.skip(12)
        if flags & 0x800:
            r.skip(24)
        if flags & 0x2000:
            r.skip(4)
        if flags & 0x20:
            r.skip(bsize + 8)
            for _ in range(r.take("<i")):
                r.skip(bsize)
                if r.take("<B"):
                    r.skip(24)
    morphs = []
    for _ in range(r.take("<i")):
        morphs.append(r.text(enc))
        r.text(enc)
        r.skip(1)
        kind = r.take("<B")
        size = {0: morph_size + 4, 1: vsize + 12, 2: bsize + 28, 3: vsize + 16, 4: vsize + 16, 5: vsize + 16,
                6: vsize + 16, 7: vsize + 16, 8: msize + 1 + 112, 9: morph_size + 4, 10: rsize + 1 + 24}[kind]
        r.skip(r.take("<i") * size)
    for _ in range(r.take("<i")):
        r.text(enc)
        r.text(enc)
        r.skip(1)
        for _ in range(r.take("<i")):
            r.skip(1)
            r.skip(bsize if r.d[r.p - 1] == 0 else morph_size)
    bodies = r.take("<i")
    for _ in range(bodies):
        r.text(enc)
        r.text(enc)
        r.skip(bsize + 1 + 2 + 1 + 36 + 21)
    joints = r.take("<i")
    base = os.path.dirname(os.path.abspath(path))
    used = [m for m in materials if m["faces"]]
    result = {
        "name": name, "version": round(version, 1), "vertices": count, "faces": index_count // 3, "bones": len(bones),
        "missing_standard_bones": [b for b in STANDARD if b not in bones],
        "face_morphs": [m for m in FACE if m in morphs], "morphs": len(morphs),
        "materials": len(materials), "rigid_bodies": bodies, "joints": joints,
        "missing_textures": sorted({m["texture"] for m in used if m["texture"] and resolve(base, m["texture"]) is None}),
        "translucent_materials": [m["name"] for m in used if m["alpha"] < 0.999],
        "tiled_uv_materials": [m["name"] for m in used if min(m["uv"][0], m["uv"][2]) < -0.01 or max(m["uv"][1], m["uv"][3]) > 1.01],
        "material_names": [m["name"] for m in materials],
    }
    if with_materials:
        result["material_table"] = materials
    return result


if __name__ == "__main__":
    print(json.dumps(read(sys.argv[1], with_materials="--materials" in sys.argv), ensure_ascii=False))
