"""SeatGun2: seat contact of an imported humanoid in the FINAL (real-import) seated clips, independent FK.

seatfk.py <probe import dir> [clip ...]
  Reads final.json (SeatGunProbe import: the clip channels the importer finally wrote) + model.json/mesh.bin.
  Pose = each channel's value at t (Molang programs -> 0, as the seat rule does), linear between keys.
  Reports in blocks above the rider's feet (entity position): the seat region's lowest point (pelvis and
  upper thighs: vertices whose strongest bone is AllBody / a thigh / a thigh twist, cloth and the tail left out,
  between 0.4 thigh below and 0.25 thigh above the hip joints at rest), the hip joints, and the lowest body point.
"""
import json, sys, math
import numpy as np
sys.path.insert(0, '/tmp/sg2/tools')
from fk import Model

CLOTH = ('skirt', 'Skirt', 'cloth', 'Bone_Chain', 'tail_', 'piaodai', 'Prop_', 'hair', 'Hair', 'ear_', 'ribbon',
         'coat', 'Coat', 'belt_', 'chain')


def value(keys, t):
    """Channel value at t (seconds) from SeatGunProbe keys (ticks), linear; programs -> 0."""
    def vec(k):
        v = k.get('post', k['pre'])
        v = [0.0 if isinstance(x, str) else float(x) for x in v]
        return v * 3 if len(v) == 1 else v
    tick = t * 20.0
    if tick <= keys[0]['t'] or len(keys) == 1:
        return vec(keys[0])
    for a, b in zip(keys, keys[1:]):
        if a['t'] <= tick <= b['t']:
            f = (tick - a['t']) / max(b['t'] - a['t'], 1e-9)
            va, vb = vec(a), [0.0 if isinstance(x, str) else float(x) for x in b['pre']]
            vb = vb * 3 if len(vb) == 1 else vb
            return [x + (y - x) * f for x, y in zip(va, vb)]
    return vec(keys[-1])


def pose(clip, t):
    out = {}
    for bone, chans in clip['bones'].items():
        r = value(chans['rotation']['keys'], t) if 'rotation' in chans else None
        p = value(chans['position']['keys'], t) if 'position' in chans else None
        out[bone] = (r, p)
    return out


def seat_set(m):
    names = [b['name'] for b in m.bones]
    parent = {b['name']: b['parent'] for b in m.bones}

    def chain(n):
        while n is not None:
            yield n
            n = parent[n]

    def in_seat(n):
        if any(c in n for c in CLOTH):
            return False
        for c in chain(n):
            if any(x in c for x in CLOTH):
                return False
            if c in ('UpBody', 'UpperBody', 'LeftLowerLeg', 'RightLowerLeg'):
                return False
            if c == 'AllBody':
                return True
        return False

    def body(n):
        return not any(any(x in c for x in CLOTH) for c in chain(n))

    strong = m.j[np.arange(len(m.j)), np.argmax(m.w, 1)]
    seat_bone = np.array([in_seat(n) for n in names])[strong]
    body_bone = np.array([body(n) for n in names])[strong]
    ll, rl, lk = (np.array(m.bones[m.index[n]]['pivot']) for n in ('LeftLeg', 'RightLeg', 'LeftLowerLeg'))
    hips = (ll[1] + rl[1]) / 2
    thigh = np.linalg.norm(ll - lk)
    y = m.pos[:, 1]
    band = (y >= hips - 0.4 * thigh) & (y <= hips + 0.25 * thigh)
    return seat_bone & band, body_bone


def measure(m, clip, samples=24):
    seat, body = seat_set(m)
    length = clip['length'] if clip['length'] < 1e6 else 0.0
    lows, hipsy, bodys = [], [], []
    for s in range(samples if length > 0 else 1):
        t = length * s / samples
        mats = m.world(pose(clip, t))
        v = m.skin(mats)
        lows.append(v[seat, 1].min())
        bodys.append(v[body, 1].min())
        h = [(mats[m.index[n]] @ np.array(list(m.bones[m.index[n]]['pivot']) + [1.0]))[1] for n in ('LeftLeg', 'RightLeg')]
        hipsy.append(sum(h) / 2)
    return min(lows) * m.bpp, min(hipsy) * m.bpp, min(bodys) * m.bpp


if __name__ == '__main__':
    d = sys.argv[1]
    final = json.load(open(f'{d}/final.json'))
    m = Model(d)
    clips = sys.argv[2:] or ['boat', 'ride', 'ride_pig', 'stage:seat_low_loop', 'stage:seat_medium_loop',
                             'stage:seat_high_loop', 'sit']
    for c in clips:
        if c not in final:
            print(f'{c:24s} missing')
            continue
        seat, hip, low = measure(m, final[c])
        print(f'{c:24s} seat {seat:6.3f}  hips {hip:6.3f}  lowest body {low:6.3f} blocks above the feet;'
              f' seat - 0.6 = {seat - 0.6:+.3f}')
