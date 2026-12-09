"""pbinfo.py <model.pb>: bones (pivots in blocks), body capsules (bone, ends, radii), spring chains (root joint bone,
root pivot height, lowest rest tail), as a quick look at a GenGeoDump."""
import struct, sys
import numpy as np
sys.path.insert(0, "/home/user/ysm/handoff/hemfix")
import pbread

def load(path):
    buf = memoryview(open(path, 'rb').read())
    bones, springs = [], None
    for field, wire, value in pbread.fields(buf):
        if field == 1:
            g = pbread.group(value)
            bones.append({'name': bytes(g[1][0][1]).decode('utf-8') if 1 in g else '',
                          'parent': bytes(g[2][0][1]).decode('utf-8') if 2 in g else None,
                          'pivot': pbread.floats(g.get(3, [])) / 16.0,
                          'rotate': pbread.floats(g.get(4, []))})
        elif field == 5:
            springs = value
    joints, body, chains = [], [], []
    if springs is not None:
        for field, wire, value in pbread.fields(springs):
            if field == 1:
                g = pbread.group(value)
                joints.append({'bone': g[1][0][1] if 1 in g else 0, 'tail': pbread.floats(g.get(2, [])),
                               'hit': struct.unpack('<f', bytes(g[3][0][1]))[0] if 3 in g else 0.0,
                               'chain': g[8][0][1] if 8 in g else 0})
            elif field == 4:
                g = pbread.group(value)
                body.append({'bone': g[1][0][1] if 1 in g else 0, 'head': pbread.floats(g.get(2, [])),
                             'tail': pbread.floats(g.get(3, [])),
                             'r0': struct.unpack('<f', bytes(g[4][0][1]))[0] if 4 in g else 0.0,
                             'r1': struct.unpack('<f', bytes(g[5][0][1]))[0] if 5 in g else 0.0})
    return bones, joints, body

if __name__ == "__main__":
    bones, joints, body = load(sys.argv[1])
    names = [b['name'] for b in bones]
    for n in ("Root", "AllBody", "DownBody", "UpBody", "LeftLeg", "LeftLowerLeg", "LeftFoot", "LeftHand", "Head"):
        if n in names:
            b = bones[names.index(n)]
            print(f"{n:14s} pivot {np.round(b['pivot'], 3)} parent {b['parent']}")
    print("body capsules:")
    for c in body:
        print(f"  {names[c['bone']]:14s} head {np.round(c['head'], 3)} tail {np.round(c['tail'], 3)} r {c['r0']:.3f}/{c['r1']:.3f}")
    first = {}
    lowest = {}
    for j in joints:
        first.setdefault(j['chain'], j)
        lowest[j['chain']] = min(lowest.get(j['chain'], 9), j['tail'][1])
    print(f"{len(joints)} joints, {len(first)} chains; chains by lowest rest tail:")
    for c, j in sorted(first.items(), key=lambda kv: lowest[kv[0]])[:12]:
        b = bones[j['bone']]
        print(f"  chain {c:3d} root {b['name'][:30]:30s} root pivot y {b['pivot'][1]:.3f} lowest tail y {lowest[c]:.3f}")
