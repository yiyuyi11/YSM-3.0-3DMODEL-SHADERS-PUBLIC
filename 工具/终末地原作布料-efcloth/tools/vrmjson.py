"""vrmjson.py: the glTF JSON of a package model's VRM (nodes etc.), read from the start of its zip member on R2 by byte
range (only the compressed bytes the JSON chunk needs), or from a local file. Cached in ~/ysm/handoff/efcloth/vrmjson/
(node names and translations only)."""
import json
import os
import struct
import subprocess
import sys
import zlib

sys.path.insert(0, "/tmp/cj")
CACHE = os.path.expanduser("~/ysm/handoff/efcloth/vrmjson")


def _glb_json(read):
    """read(n) -> the first n bytes of the GLB (or fewer at the end)."""
    head = read(20)
    magic, _version, _length = struct.unpack("<III", head[:12])
    assert magic == 0x46546C67, "not a GLB"
    clen, ctype = struct.unpack("<II", head[12:20])
    assert ctype == 0x4E4F534A
    return json.loads(read(20 + clen)[20:20 + clen])


def nodes(folder):
    """{name: [x, y, z] world rest position (meters, glTF)} and {name: parent name} of a package model's VRM."""
    os.makedirs(CACHE, exist_ok=True)
    cache = os.path.join(CACHE, folder + ".json")
    if os.path.exists(cache):
        data = json.load(open(cache, encoding="utf-8"))
        return data["pos"], data["parent"]
    local = os.path.expanduser(f"~/ysm/refs/v20/pkg/ysm/models/{folder}")
    doc = None
    if os.path.isdir(local):
        for f in os.listdir(local):
            if f.lower().endswith(".vrm"):
                blob = open(os.path.join(local, f), "rb").read()
                doc = _glb_json(lambda n: blob[:n])
    if doc is None:
        from fetch import rows, cat
        row = [r for r in rows(folder) if r[6].lower().endswith(".vrm")][0]
        size, csize, _crc, method, offset, _flags, name = row
        hdr = cat(int(offset), 30 + 4096)
        n, e = struct.unpack("<HH", hdr[26:30])
        start = int(offset) + 30 + n + e
        if method == "0":
            doc = _glb_json(lambda k: cat(start, k))
        else:
            got = b""
            out = b""
            d = zlib.decompressobj(-15)
            chunk = 1 << 20
            pos = 0
            need = 20
            while True:
                while len(out) < need and pos < int(csize):
                    part = cat(start + pos, min(chunk, int(csize) - pos))
                    pos += len(part)
                    out += d.decompress(part)
                if len(out) >= 20 and need == 20:
                    clen = struct.unpack("<I", out[12:16])[0]
                    need = 20 + clen
                    continue
                break
            doc = _glb_json(lambda k: out[:k])
    names = [nd.get("name", f"node{i}") for i, nd in enumerate(doc["nodes"])]
    parent = {}
    for i, nd in enumerate(doc["nodes"]):
        for c in nd.get("children", []):
            parent[c] = i
        assert "rotation" not in nd or all(abs(x) < 1e-6 for x in nd["rotation"][:3]), (folder, names[i], "rotated node")
        assert "scale" not in nd or all(abs(x - 1) < 1e-6 for x in nd["scale"]), (folder, names[i], "scaled node")
    pos = {}
    for i in range(len(names)):
        t = [0.0, 0.0, 0.0]
        j = i
        while j is not None:
            tr = doc["nodes"][j].get("translation", [0, 0, 0])
            t = [t[k] + tr[k] for k in range(3)]
            j = parent.get(j)
        pos[names[i]] = t
    par = {names[i]: names[parent[i]] for i in parent}
    json.dump({"pos": pos, "parent": par}, open(cache, "w", encoding="utf-8"), ensure_ascii=False)
    return pos, par


if __name__ == "__main__":
    for f in sys.argv[1:]:
        p, q = nodes(f)
        print(f, len(p))
