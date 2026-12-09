"""Minimal YSM FK + linear skinning (test harness): model.json + mesh.bin from MotionProbe.
Bone local = T(pivot + pos) * Rzyx(rest + anim) * T(-pivot); anim rotation keys (deg) -> (-x, -y, z) rad;
position keys (px) -> (-x, y, z). Units: px (positions in mesh.bin are px/16)."""
import json, math, struct
import numpy as np

def rzyx(e):
    x, y, z = e
    cx, sx, cy, sy, cz, sz = math.cos(x), math.sin(x), math.cos(y), math.sin(y), math.cos(z), math.sin(z)
    Rx = np.array([[1,0,0],[0,cx,-sx],[0,sx,cx]]); Ry = np.array([[cy,0,sy],[0,1,0],[-sy,0,cy]])
    Rz = np.array([[cz,-sz,0],[sz,cz,0],[0,0,1]])
    return Rz @ Ry @ Rx

class Model:
    def __init__(self, d):
        m = json.load(open(f'{d}/model.json'))
        self.bpp = m['blocks_per_pixel']
        self.bones = m['bones']
        self.index = {b['name']: i for i, b in enumerate(self.bones)}
        c = m['counts']
        raw = open(f'{d}/mesh.bin', 'rb').read()
        off = 0
        def take(n, fmt):
            nonlocal off
            a = np.frombuffer(raw, dtype=fmt, count=n, offset=off); off += 4 * n; return a
        self.pos = take(c['positions'], '<f4').reshape(-1, 3) * 16.0
        self.nrm = take(c['normals'], '<f4')
        self.w = take(c['weights'], '<f4').reshape(-1, 4)
        self.j = take(c['joints'], '<i4').reshape(-1, 4)
        self.tri = take(c['triangles'], '<i4')

    def world(self, pose):
        """pose: name -> (rot_deg_xyz or None, pos_px_xyz or None). Returns list of 4x4 world matrices."""
        mats = [None] * len(self.bones)
        def get(i):
            if mats[i] is not None:
                return mats[i]
            b = self.bones[i]
            piv = np.array(b['pivot'], float)
            e = np.array(b['rotate'], float)
            t = np.zeros(3)
            r, p = pose.get(b['name'], (None, None))
            if r is not None:
                e = e + np.radians([-r[0], -r[1], r[2]])
            if p is not None:
                t = np.array([-p[0], p[1], p[2]], float)
            L = np.eye(4); R = rzyx(e)
            L[:3, :3] = R; L[:3, 3] = piv + t - R @ piv
            M = L if b['parent'] is None else get(self.index[b['parent']]) @ L
            mats[i] = M
            return M
        for i in range(len(self.bones)):
            get(i)
        return mats

    def skin(self, mats):
        M = np.stack(mats)  # B x 4 x 4
        P = np.concatenate([self.pos, np.ones((len(self.pos), 1))], 1)
        out = np.zeros((len(self.pos), 3))
        for k in range(4):
            Mk = M[self.j[:, k]]  # V x 4 x 4
            out += self.w[:, k:k+1] * np.einsum('vij,vj->vi', Mk, P)[:, :3]
        return out
