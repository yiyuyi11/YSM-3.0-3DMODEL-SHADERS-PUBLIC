import json, sys, numpy as np
sys.path.insert(0, '/tmp/efl/tools')
from fk import Model

DEFAULT = json.load(open('/home/user/ysm/ysm-merge-hm/src/main/resources/assets/ysm/builtin/default/animations/main.animation.json'))['animations']

def static_value(ch):
    """first key of a channel (number list, dict of times, Molang strings -> 0 eval of constants)."""
    if ch is None:
        return None
    if isinstance(ch, dict):
        k = sorted(ch.keys(), key=float)[0]
        v = ch[k]
        if isinstance(v, dict):
            v = v.get('post', v.get('pre'))
        ch = v
    if isinstance(ch, (int, float)):
        return [float(ch)] * 3
    out = []
    for x in ch:
        try:
            out.append(float(x))
        except (TypeError, ValueError):
            out.append(float('nan'))
    return out

def pose_of(clip):
    pose = {}
    for b, chans in clip.get('bones', {}).items():
        r = static_value(chans.get('rotation')) if isinstance(chans, dict) else None
        p = static_value(chans.get('position')) if isinstance(chans, dict) else None
        pose[b] = (r, p)
    return pose

def merge(base, over):
    out = json.loads(json.dumps(base))
    for b, ch in over.get('bones', {}).items():
        t = out.setdefault('bones', {}).setdefault(b, {})
        for k in ('rotation', 'position', 'scale'):
            if k in ch:
                t[k] = ch[k]
    return out

def seat(model_dir, clip, label):
    m = Model(model_dir)
    mats = m.world(pose_of(clip))
    v = m.skin(mats)
    names = [b['name'] for b in m.bones]
    # body (pelvis + thighs) vertices: strongest joint is a hip/thigh/trunk bone
    strong = m.j[np.arange(len(m.j)), np.argmax(m.w, 1)]
    def under(i, roots):
        n = names[i]
        while n is not None:
            if n in roots:
                return True
            n = m.bones[m.index[n]]['parent']
        return False
    chain = set()
    for leg in ('LeftLeg', 'RightLeg'):
        n = leg
        while n is not None and n not in ('AllBody', 'MAllBody', 'Root'):
            chain.add(n)
            n = m.bones[m.index[n]]['parent']
    body_bones = np.array([n in chain for n in names])
    sel = body_bones[strong]
    low_body = v[sel, 1].min() if sel.any() else float('nan')
    low_all = v[:, 1].min()
    hip = mats[m.index['LeftLeg']] @ np.array(list(m.bones[m.index['LeftLeg']]['pivot']) + [1.0])
    print(f"{label:28s} bpp {m.bpp:.5f}  hip {hip[1]*m.bpp:6.3f}  butt(lowest pelvis/thigh vtx) {low_body*m.bpp:6.3f}  lowest {low_all*m.bpp:6.3f} blocks; float vs 0.6: {low_body*m.bpp-0.6:+.3f}")

if __name__ == '__main__':
    for name, probe, rules in [('avywen', 'p-avywen', 'r-avywen'), ('liu', 'p-liu', 'r-liu')]:
        gen = json.load(open(f'/tmp/efl/{probe}/main.json'))['animations']
        rl = json.load(open(f'/tmp/efl/{rules}/rules.json'))['animations']
        m = Model(f'/tmp/efl/{probe}')
        top = m.pos[:, 1].max() * m.bpp
        print(f'== {name}: mesh top {top:.3f} blocks')
        seat(f'/tmp/efl/{probe}', {'bones': {}}, 'rest')
        seat(f'/tmp/efl/{probe}', DEFAULT['boat'], 'default boat (fallback)')
        seat(f'/tmp/efl/{probe}', DEFAULT['ride'], 'default ride (fallback)')
        seat(f'/tmp/efl/{probe}', DEFAULT['sit'], 'default sit')
        seat(f'/tmp/efl/{probe}', gen['sit'], 'generated sit')
        for k in ['stage:seat_low_loop', 'stage:seat_medium_loop', 'stage:seat_high_loop']:
            if k in rl:
                c = rl[k]
                seat(f'/tmp/efl/{probe}', c, k + ' (rule)')
