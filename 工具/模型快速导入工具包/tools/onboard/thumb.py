#!/usr/bin/env python3
"""thumb.py <dump dir> <out.png> <label>: an imported model posed offline (LocoDump output): idle from the front and
the side and a quarter into walk from the front and the side, untextured (skeleton, skinning, retargeting), then idle
from both sides with the converted atlas (missing or misplaced textures, wrong alpha) when the dump has uv.bin and
atlas.rgba."""
import json
import os
import sys

import numpy as np
from PIL import Image, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "loco"))
sys.path.insert(0, os.path.join(HERE, "..", "fpbench"))
import metrics as loco  # noqa: E402
from fpb import molang, raster  # noqa: E402


def value(v, env):
    if isinstance(v, list):
        return np.array([molang.evaluate(x, env) for x in (v if len(v) == 3 else v * 3)][:3], float)
    if isinstance(v, dict):
        return value(v.get("post", v.get("pre", v.get("vector"))), env)
    return np.array([molang.evaluate(v, env)] * 3, float)


def channel(ch, t, env):
    if isinstance(ch, list) or not isinstance(ch, dict) or "vector" in ch:
        return value(ch if not isinstance(ch, dict) else ch["vector"], env)
    keys = sorted(ch, key=float)
    times = [float(k) for k in keys]
    if t <= times[0]:
        return value(ch[keys[0]], env)
    if t >= times[-1]:
        return value(ch[keys[-1]], env)
    i = max(j for j, x in enumerate(times) if x <= t)
    b = ch[keys[i + 1]]
    s = (t - times[i]) / (times[i + 1] - times[i])
    return value(ch[keys[i]], env) * (1 - s) + value(b.get("pre", b.get("post")) if isinstance(b, dict) else b, env) * s


def pose(m, clip, t):
    env = {"ysm.head_pitch": 0.0, "ysm.head_yaw": 0.0, "math.abs": abs}
    rot, pos = m.rest.copy(), np.zeros_like(m.rest)
    for bone, chans in (clip or {}).get("bones", {}).items():
        i = m.index.get(bone)
        if i is None:
            continue
        if "rotation" in chans:
            k = channel(chans["rotation"], t, env)
            rot[i] = m.rest[i] + np.radians([-k[0], -k[1], k[2]])
        if "position" in chans:
            pos[i] = channel(chans["position"], t, env)
    w = np.zeros((len(m.names), 4, 4))
    for i in m.order:
        r = loco.rot_zyx(rot[i][None])[0]
        p = m.pivot[i]
        local = np.eye(4)
        local[:3, :3] = r
        local[:3, 3] = p + pos[i] * np.array([-1.0, 1, 1]) - r @ p
        w[i] = local if m.parent[i] < 0 else w[m.parent[i]] @ local
    return w


def render(m, w, view, center, half, size, texture=None):
    width, height = size
    scale = height / (2 * half)
    mats = np.einsum("vk,vkij->vij", m.weights, w[m.joints])
    p = np.einsum("vij,vj->vi", mats[:, :3, :3], m.positions) + mats[:, :3, 3]
    tris = p[m.triangles]
    d = (tris - center) * m.bpp
    fwd, up, lat = -d[..., 2], d[..., 1], d[..., 0]
    if view == "side":
        xy, iw = np.stack([fwd * scale + width / 2, height / 2 - up * scale], -1), 1.0 / (100.0 - lat)
    elif view == "face":  # the default camera looks at her back; this one looks at her face
        xy, iw = np.stack([lat * scale + width / 2, height / 2 - up * scale], -1), 1.0 / (100.0 - fwd)
    else:
        xy, iw = np.stack([-lat * scale + width / 2, height / 2 - up * scale], -1), 1.0 / (100.0 + fwd)
    frame = raster.Frame(width, height, (34, 36, 42))
    light = np.array([0.3, 0.8, 0.5]) / np.linalg.norm([0.3, 0.8, 0.5])
    n = np.cross(tris[:, 1] - tris[:, 0], tris[:, 2] - tris[:, 0])
    n /= np.maximum(np.linalg.norm(n, axis=1, keepdims=True), 1e-9)
    shade = np.repeat((0.45 + 0.55 * np.abs(n @ light))[:, None], 3, 1)
    if texture is not None:
        uv, atlas = texture
        textures = raster.Textures()
        index = textures.add(atlas)
        shade = np.repeat((0.75 + 0.25 * np.abs(n @ light))[:, None], 3, 1)
        raster.draw(frame, textures, xy, iw, uv[m.triangles], shade, np.full(len(tris), index), cutoff=0.5)
    else:
        raster.draw(frame, raster.Textures(), xy, iw, np.zeros(tris.shape[:2] + (2,)), shade, np.full(len(tris), -1),
                    np.tile([(0.86, 0.80, 0.76)], (len(tris), 1)))
    return Image.fromarray(frame.color)


def texture(dump):
    """(per-vertex uv, RGBA atlas) from LocoDump's uv.bin and atlas.rgba, or None."""
    uv_path, atlas_path = os.path.join(dump, "uv.bin"), os.path.join(dump, "atlas.rgba")
    if not (os.path.exists(uv_path) and os.path.exists(atlas_path)):
        return None
    uv = np.fromfile(uv_path, "<f4").reshape(-1, 2)
    raw = np.fromfile(atlas_path, np.uint8)
    width, height = np.frombuffer(raw[:8].tobytes(), "<i4")
    return uv, raw[8:].reshape(height, width, 4)


def main():
    dump, out, label = sys.argv[1], sys.argv[2], sys.argv[3]
    m = loco.Model(dump)
    clips = json.load(open(os.path.join(dump, "main.json"), encoding="utf-8"))["animations"]
    shots = [("idle", "front", 0.0, False), ("idle", "side", 0.0, False)]
    if "walk" in clips:
        length = float(clips["walk"].get("animation_length", 1.0))
        shots += [("walk", "front", length * 0.25, False), ("walk", "side", length * 0.25, False)]
    tex = texture(dump)
    if tex is not None:
        shots += [("idle", "face", 0.0, True), ("idle", "rear", 0.0, True)]
    size = (260, 360)
    sheet = Image.new("RGB", (size[0] * len(shots), size[1] + 20))
    for k, (clip, view, t, textured) in enumerate(shots):
        w = pose(m, clips.get(clip), t)
        i = m.index.get("UpBody", 0)
        center = w[i][:3, :3] @ m.pivot[i] + w[i][:3, 3]
        center[1] *= 0.8
        im = render(m, w, view, center, 1.25, size, tex if textured else None)
        ImageDraw.Draw(im).text((4, 4), "%s %s%s" % (clip, view, " textured" if textured else ""),
                                fill=(230, 230, 230))
        sheet.paste(im, (size[0] * k, 20))
    ImageDraw.Draw(sheet).text((4, 4), label, fill=(230, 230, 230))
    sheet.save(out)


if __name__ == "__main__":
    main()
