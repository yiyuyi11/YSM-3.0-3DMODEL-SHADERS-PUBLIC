#!/usr/bin/env python3
"""pmxstrip.py IN.pmx OUT.pmx MATERIAL [MATERIAL ...]: removes embedded props (weapons) from a PMX 2.0/2.1 model.

The named materials keep their records (material morphs stay valid) but lose their faces; vertices used only by those
faces are dropped (faces, vertex and UV morphs remapped); the rigid bodies of the bones weighted only by the dropped
vertices (and of those bones' unweighted descendants) are dropped, with every joint touching them (joint and impulse
morph indices remapped). Bones stay (no bone index changes). Prints a JSON summary."""
import json
import struct
import sys

import numpy as np


class R:
    def __init__(self, d):
        self.d, self.p = d, 0

    def take(self, fmt):
        v = struct.unpack_from(fmt, self.d, self.p)
        self.p += struct.calcsize(fmt)
        return v if len(v) > 1 else v[0]

    def skip(self, n):
        self.p += n

    def text(self):
        n = self.take('<i')
        self.p += n


def idx_fmt(size, unsigned=False):
    return {1: 'B' if unsigned else 'b', 2: 'H' if unsigned else 'h', 4: 'i'}[size]


def strip(src, dst, names, set_alpha=None):
    d = open(src, 'rb').read()
    r = R(d)
    assert r.take('<4s') == b'PMX '
    version = r.take('<f')
    n = r.take('<B')
    g = list(r.take('<%dB' % n))
    enc, extra_uv, vsize, tsize, msize, bsize, morph_size, rsize = g[:8]
    vf, bf, mf, rf, tf, mof = (idx_fmt(vsize, True), idx_fmt(bsize), idx_fmt(msize), idx_fmt(rsize), idx_fmt(tsize),
                               idx_fmt(morph_size))
    for _ in range(4):
        r.text()
    head_end = r.p
    # vertices
    nv = r.take('<i')
    vspan = np.zeros((nv, 2), np.int64)
    vbones = []
    for v in range(nv):
        s = r.p
        r.skip(32 + 16 * extra_uv)
        kind = r.take('<B')
        if kind == 0:
            bones = [(r.take('<' + bf), 1.0)]
        elif kind == 1:
            b0, b1 = r.take('<2' + bf)
            w = r.take('<f')
            bones = [(b0, w), (b1, 1 - w)]
        elif kind in (2, 4):
            bs = r.take('<4' + bf)
            ws = r.take('<4f')
            bones = list(zip(bs, ws))
        elif kind == 3:
            b0, b1 = r.take('<2' + bf)
            w = r.take('<f')
            r.skip(36)
            bones = [(b0, w), (b1, 1 - w)]
        else:
            raise ValueError('weight type %d' % kind)
        r.skip(4)
        vspan[v] = (s, r.p)
        vbones.append([b for b, w in bones if w > 0 and b >= 0])
    verts_end = r.p
    nidx = r.take('<i')
    faces = np.frombuffer(d, dtype=np.dtype('<' + vf), count=nidx, offset=r.p).astype(np.int64)
    r.skip(nidx * vsize)
    tex_start = r.p
    for _ in range(r.take('<i')):
        r.text()
    mat_start = r.p
    nm = r.take('<i')
    mats = []
    for _ in range(nm):
        s = r.p
        ns = r.p
        r.text()
        name = d[ns + 4:r.p].decode('utf-16-le' if enc == 0 else 'utf-8', 'replace')
        r.text()
        alpha_at = r.p + 12
        r.skip(16 + 12 + 4 + 12 + 1 + 16 + 4)
        r.skip(2 * tsize + 1)
        if r.take('<B') == 0:
            r.skip(tsize)
        else:
            r.skip(1)
        r.text()
        cpos = r.p
        count = r.take('<i')
        mats.append({'name': name, 'span': (s, r.p), 'count_at': cpos, 'count': count, 'alpha_at': alpha_at})
    mats_end = r.p
    # a name strips every material of that name; "#N" strips material N only (duplicate names)
    names = set(names)
    set_alpha = dict(set_alpha or {})
    known = {m['name'] for m in mats} | {'#%d' % i for i in range(nm)}
    unknown = (names | set(set_alpha)) - known
    if unknown:
        raise SystemExit('no such material %s' % sorted(unknown))
    for i, m in enumerate(mats):
        m['drop'] = m['name'] in names or '#%d' % i in names
    keep_face = np.ones(nidx, bool)
    first = 0
    for m in mats:
        if m['drop']:
            keep_face[first:first + m['count']] = False
        first += m['count']
    used_kept = np.zeros(nv, bool)
    used_kept[faces[keep_face]] = True
    used_drop = np.zeros(nv, bool)
    used_drop[faces[~keep_face]] = True
    drop_v = used_drop & ~used_kept
    remap = np.cumsum(~drop_v) - 1
    # bones
    bones_start = r.p
    nb = r.take('<i')
    parents, bone_names = [], []
    for _ in range(nb):
        ns = r.p
        r.text()
        bone_names.append(d[ns + 4:r.p].decode('utf-16-le' if enc == 0 else 'utf-8', 'replace'))
        r.text()
        r.skip(12)
        parents.append(r.take('<' + bf))
        r.skip(4)
        flags = r.take('<H')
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
            for _ in range(r.take('<i')):
                r.skip(bsize)
                if r.take('<B'):
                    r.skip(24)
    bones_end = r.p
    kept_w, drop_w = set(), set()
    for v in range(nv):
        (drop_w if drop_v[v] else kept_w).update(vbones[v])
    gone = drop_w - kept_w
    children = {}
    for i, p in enumerate(parents):
        children.setdefault(p, []).append(i)
    stack = list(gone)
    while stack:
        b = stack.pop()
        for c in children.get(b, []):
            if c not in gone and c not in kept_w:
                gone.add(c)
                stack.append(c)
    # morphs
    morph_start = r.p
    out_morphs = bytearray()
    nmo = r.take('<i')
    out_morphs += struct.pack('<i', nmo)
    vm_dropped = 0
    impulse_at = []
    # stripped materials lose their records too (no empty duplicates for name lookups); material morphs remapped
    mat_map, kept_m = {}, 0
    for i, m in enumerate(mats):
        if not m['drop']:
            mat_map[i] = kept_m
            kept_m += 1
    mm_dropped = 0
    for _ in range(nmo):
        s = r.p
        r.text()
        r.text()
        r.skip(1)
        kind = r.take('<B')
        cnt_at = r.p
        cnt = r.take('<i')
        head = d[s:cnt_at]
        if kind in (1, 3, 4, 5, 6, 7):
            size = vsize + (12 if kind == 1 else 16)
            body = bytearray()
            kept = 0
            for _ in range(cnt):
                v = struct.unpack_from('<' + vf, d, r.p)[0]
                if v < nv and not drop_v[v]:
                    body += struct.pack('<' + vf, int(remap[v])) + d[r.p + vsize:r.p + size]
                    kept += 1
                else:
                    vm_dropped += 1
                r.skip(size)
            out_morphs += head + struct.pack('<i', kept) + body
            continue
        if kind == 8:
            size = msize + 1 + 112
            body = bytearray()
            kept = 0
            for _ in range(cnt):
                mi = struct.unpack_from('<' + mf, d, r.p)[0]
                if mi < 0 or mi in mat_map:
                    body += struct.pack('<' + mf, mat_map.get(mi, -1) if mi >= 0 else -1) + d[r.p + msize:r.p + size]
                    kept += 1
                else:
                    mm_dropped += 1
                r.skip(size)
            out_morphs += head + struct.pack('<i', kept) + body
            continue
        size = {0: morph_size + 4, 2: bsize + 28, 9: morph_size + 4, 10: rsize + 1 + 24}[kind]
        if kind == 10:
            impulse_at.append((len(out_morphs) + len(head) + 4, cnt))
        r.skip(cnt * size)
        out_morphs += d[s:r.p]
    morph_end = r.p
    # display frames
    for _ in range(r.take('<i')):
        r.text()
        r.text()
        r.skip(1)
        for _ in range(r.take('<i')):
            k = r.take('<B')
            r.skip(bsize if k == 0 else morph_size)
    frames_end = r.p
    nr = r.take('<i')
    bodies = []
    for _ in range(nr):
        s = r.p
        r.text()
        r.text()
        bone = r.take('<' + bf)
        r.skip(1 + 2 + 1 + 36 + 21)
        bodies.append((s, r.p, bone))
    nj = r.take('<i')
    joints = []
    for _ in range(nj):
        s = r.p
        r.text()
        r.text()
        r.skip(1)
        at = r.p
        a, b = r.take('<2' + rf)
        r.skip(96)
        joints.append((s, at, r.p, a, b))
    tail = d[r.p:]
    if version > 2.05 and len(tail) >= 4 and struct.unpack_from('<i', tail)[0] > 0:
        raise SystemExit('soft bodies present: not supported')
    drop_rb = {i for i, (_, _, bone) in enumerate(bodies) if bone in gone}
    rb_map = {}
    for i in range(nr):
        if i not in drop_rb:
            rb_map[i] = len(rb_map)
    out = bytearray(d[:head_end])
    keep_v = np.flatnonzero(~drop_v)
    out += struct.pack('<i', len(keep_v))
    for v in keep_v:
        s, e = vspan[v]
        out += d[s:e]
    new_faces = remap[faces[keep_face]]
    out += struct.pack('<i', len(new_faces))
    out += new_faces.astype(np.dtype('<' + vf)).tobytes()
    out += d[tex_start:mat_start]
    out += struct.pack('<i', kept_m)
    for m in mats:
        if m['drop']:
            continue
        s, e = m['span']
        rec = bytearray(d[s:e])
        if m['name'] in set_alpha:
            struct.pack_into('<f', rec, m['alpha_at'] - s, float(set_alpha[m['name']]))
        out += rec
    out += d[bones_start:bones_end]
    # impulse morphs (2.1) point at rigid bodies: remap, dropping none (a dropped body maps to -1)
    out_morphs = bytearray(out_morphs)
    for at, cnt in impulse_at:
        p = at
        for _ in range(cnt):
            old = struct.unpack_from('<' + rf, out_morphs, p)[0]
            struct.pack_into('<' + rf, out_morphs, p, rb_map.get(old, -1))
            p += rsize + 1 + 24
    out += out_morphs
    out += d[morph_end:frames_end]
    out += struct.pack('<i', len(rb_map))
    for i, (s, e, _) in enumerate(bodies):
        if i not in drop_rb:
            out += d[s:e]
    kept_j = [(s, at, e, a, b) for (s, at, e, a, b) in joints if a not in drop_rb and b not in drop_rb]
    out += struct.pack('<i', len(kept_j))
    for s, at, e, a, b in kept_j:
        rec = bytearray(d[s:e])
        struct.pack_into('<2' + rf, rec, at - s, rb_map.get(a, -1) if a >= 0 else -1, rb_map.get(b, -1) if b >= 0 else -1)
        out += rec
    out += tail
    open(dst, 'wb').write(out)
    return {'materials': sorted(names), 'faces_dropped': int((~keep_face).sum() // 3),
            'vertices_dropped': int(drop_v.sum()), 'morph_offsets_dropped': vm_dropped,
            'material_morph_offsets_dropped': mm_dropped, 'materials_left': kept_m,
            'bones_unweighted': sorted(bone_names[b] for b in gone)[:40], 'bones_unweighted_count': len(gone),
            'rigid_bodies_dropped': len(drop_rb), 'joints_dropped': nj - len(kept_j), 'alpha_set': set_alpha}


if __name__ == '__main__':
    print(json.dumps(strip(sys.argv[1], sys.argv[2], sys.argv[3:]), ensure_ascii=False))
