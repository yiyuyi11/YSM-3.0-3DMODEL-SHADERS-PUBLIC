import json, sys, collections, numpy as np
sys.path.insert(0, '/tmp/efl/tools')
from fk import Model
from seat import pose_of, DEFAULT

def sets(m):
    kids = collections.defaultdict(list)
    for b in m.bones:
        if b['parent']: kids[b['parent']].append(b['name'])
    def sub(n):
        out = [n]
        for c in kids[n]: out += sub(c)
        return out
    thigh = set()
    for s in ('Left', 'Right'):
        thigh |= set(sub(s + 'Leg')) - set(sub(s + 'LowerLeg'))
    chain = set()
    for leg in ('LeftLeg', 'RightLeg'):
        n = m.bones[m.index[leg]]['parent']
        while n is not None and n not in ('AllBody', 'MAllBody', 'Root'):
            chain.add(n); n = m.bones[m.index[n]]['parent']
    cloth = {n for n in sub('DownBody') if n.startswith(('Skirt', 'skirt'))}
    return (thigh | chain) - cloth

def contact(m, clip, band=None):
    names = [b['name'] for b in m.bones]
    keep = sets(m)
    strong = m.j[np.arange(len(m.j)), np.argmax(m.w, 1)]
    sel = np.array([names[i] in keep for i in strong])
    if band is not None:
        hipY = (m.bones[m.index['LeftLeg']]['pivot'][1] + m.bones[m.index['RightLeg']]['pivot'][1]) / 2
        th = np.linalg.norm(np.array(m.bones[m.index['LeftLeg']]['pivot']) - np.array(m.bones[m.index['LeftLowerLeg']]['pivot']))
        y = m.pos[:, 1]
        sel &= (y >= hipY - band[0] * th) & (y <= hipY + band[1] * th)
    v = m.skin(m.world(pose_of(clip)))
    return v[sel, 1].min() * m.bpp

if __name__ == '__main__':
    rules = {'p-avywen': 'r-avywen', 'p-liu': 'r-liu'}
    for probe in sys.argv[1:]:
        m = Model(f'/tmp/efl/{probe}')
        gen = json.load(open(f'/tmp/efl/{probe}/main.json'))['animations']
        rl = json.load(open(f'/tmp/efl/{rules[probe]}/rules.json'))['animations'] if probe in rules else {}
        print('==', probe)
        for label, clip in [('default boat', DEFAULT['boat']), ('default ride*', DEFAULT['ride']), ('default ride_pig', DEFAULT['ride_pig']),
                            ('generated sit', gen['sit'])] + [(k, rl[k]) for k in ('stage:seat_low_loop', 'stage:seat_medium_loop', 'stage:seat_high_loop') if k in rl]:
            # strip Molang (ride) by replacing strings with 0
            c = json.loads(json.dumps(clip))
            for b, ch in c.get('bones', {}).items():
                for k in ('rotation', 'position'):
                    if k in ch and isinstance(ch[k], list):
                        ch[k] = [x if isinstance(x, (int, float)) else (10 if b == 'UpBody' and k == 'rotation' and i == 0 else -10 if b == 'Head' and i == 0 else 0) for i, x in enumerate(ch[k])]
            a = contact(m, c); b = contact(m, c, (0.45, 0.2)); cc = contact(m, c, (0.3, 0.2))
            print(f'  {label:24s} all {a:6.3f}  band45 {b:6.3f}  band30 {cc:6.3f}   (float vs 0.6: {b-0.6:+.3f})')
