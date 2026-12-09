"""jit.py <model.pb> <poses (file or FIFO)> <mode walk|sit> <out.json>: per-joint jitter of a ReplayClothMetrics pose
dump (YSM_SPRING_REPLAY_POSES). Tails in model space (the replay keeps the model still; body travel only reaches the
springs), so a tail that moves while the animation is still is the solver's own motion.

Windows (frame end times, the test's script): walk 1.25-3.0 s, run 3.75-5.0 s, after the stop R1 = 6.75-7.25 s (1.0-1.5 s
after it), after the landing R2 = 8.85-9.35 s; seated (mode sit): S1 = 4.35-5.35 s, S2 = 8.35-9.35 s.
Per joint and window: rms / max tail speed (m/s), the path over the net displacement (osc: 1 = drifting one way, >> 1
= back and forth), rms second difference (mm, frame-to-frame direction reversals), peak extent around the mean (mm).
Walk/run: rms of the > 8 Hz part of the tail's offset from its animated place (mm), on an even time grid.
"""
import json
import re
import struct
import sys

import numpy as np

sys.path.insert(0, "/home/user/ysm/handoff/hemfix")
import pbread  # noqa: E402

BREAST = re.compile(r'^(?:[左右](?:胸|乳)(?:[上下先中])?[0-9]*|(?:おっぱい|オッパイ|乳)(?:[左右lr])?[0-9]*'
                    r'|(?:j_sec_)?(?:[lr][_. -]?)?(?:breast|bust|boob)(?:[_. -]?[lr])?(?:[_. -]?[0-9]+)?'
                    r'|(?:[lr]_)?breast(?:_base)?(?:_[lr])?(?:_[a-z])?(?:_[0-9]+)?_jnt(?:_ctrl)?'
                    r'|(?:bone[0-9]+_)?chest_[lr]|bone_chest[0-9]*_[lr])$', re.I)


def load_model(path):
    buf = memoryview(open(path, 'rb').read())
    bones, springs = [], None
    for field, wire, value in pbread.fields(buf):
        if field == 1:
            g = pbread.group(value)
            bones.append({'name': bytes(g[1][0][1]).decode('utf-8') if 1 in g else '',
                          'parent': bytes(g[2][0][1]).decode('utf-8') if 2 in g else None,
                          'pivot': pbread.floats(g.get(3, []))})
        elif field == 5:
            g = pbread.group(value)
            joints = []
            for w, v in g.get(1, []):
                j = pbread.group(v)
                joints.append({'bone': pbread.scalar_int(j, 1), 'tail': pbread.floats(j.get(2, [])),
                               'hit': pbread.scalar_float(j, 3), 'stiffness': pbread.scalar_float(j, 4),
                               'drag': pbread.scalar_float(j, 5), 'gravity': pbread.scalar_float(j, 6),
                               'chain': pbread.scalar_int(j, 8), 'limit': pbread.scalar_int(j, 9),
                               'backstop': pbread.scalar_int(j, 13), 'sync': pbread.scalar_int(j, 15),
                               'group': pbread.scalar_int(j, 17)})
            colliders = []
            for w, v in g.get(2, []):
                c = pbread.group(v)
                colliders.append({'bone': pbread.scalar_int(c, 1), 'radius': pbread.scalar_float(c, 4),
                                  'type': pbread.scalar_int(c, 5)})
            links = [pbread.group(v) for w, v in g.get(8, [])]
            chains = []
            for w, v in g.get(3, []):
                c = pbread.group(v)
                chains.append([int(x) for x in pbread.ints(c.get(1, []))])
            springs = {'joints': joints, 'colliders': colliders, 'links': len(links), 'chains': chains,
                       'link_ends': [(pbread.scalar_int(l, 1), pbread.scalar_int(l, 2)) for l in links]}
    return bones, springs


def read_poses(path, bones_needed):
    with open(path, 'rb') as f:
        count = struct.unpack('<I', f.read(4))[0]
        order = np.frombuffer(f.read(4 * count), '<u4').astype(np.int64)
        position = np.full(order.max() + 1 if count else 0, -1, np.int64)
        position[order] = np.arange(count)
        cols = position[bones_needed]
        per = (1 + count * 32) * 4
        times, mats = [], []
        while True:
            raw = f.read(per)
            if len(raw) < per:
                break
            a = np.frombuffer(raw, '<f4')
            times.append(a[0])
            m = a[1:].reshape(count, 2, 4, 4)[cols]  # [joint, sim/anim, column, row]
            mats.append(m[:, :, :, :3].copy())  # columns 0..3, rows 0..2
    return np.array(times, 'f8'), np.array(mats, 'f4')  # mats [s, j, w, column, row]


def main():
    pb, poses, mode, out = sys.argv[1:5]
    bones, springs = load_model(pb)
    names = [b['name'] for b in bones]
    index = {n: i for i, n in enumerate(names)}
    parent = np.array([index.get(b['parent'], -1) if b['parent'] else -1 for b in bones])
    pivot = np.array([b['pivot'] if len(b['pivot']) == 3 else [0, 0, 0] for b in bones], 'f8') / 16
    joints = springs['joints']
    nj = len(joints)
    jbone = np.array([j['bone'] for j in joints], np.int64)
    jtail = np.array([j['tail'] for j in joints], 'f8')
    joint_of_bone = -np.ones(len(bones), np.int64)
    joint_of_bone[jbone] = np.arange(nj)
    top = np.arange(nj)
    for j in range(nj):
        b = parent[jbone[j]]
        while b >= 0:
            if joint_of_bone[b] >= 0:
                top[j] = joint_of_bone[b]
            b = parent[b]

    def under(b, root):
        while b >= 0:
            if b == root:
                return True
            b = parent[b]
        return False

    hips_y = pivot[index['AllBody'], 1] if 'AllBody' in index else 0.9
    head_roots = [index[n] for n in ('AllHead', 'Head') if n in index]
    arm_roots = [index[n] for n in ('LeftArm', 'RightArm') if n in index]
    lowest = {}
    for j in range(nj):
        lowest[top[j]] = min(lowest.get(top[j], 9.0), jtail[j, 1])
    kind = []
    for j in range(nj):
        root_parent = parent[jbone[top[j]]]
        n = names[jbone[j]]
        if BREAST.match(n) or BREAST.match(names[jbone[top[j]]]):
            kind.append('breast')
        elif any(under(root_parent, r) for r in head_roots):
            kind.append('hair')
        elif any(under(root_parent, r) for r in arm_roots):
            kind.append('arm')
        elif lowest[top[j]] < hips_y:
            kind.append('skirt')
        else:
            kind.append('other')
    island = np.array([False] * nj)
    for j in range(nj):  # island: grouped joint or below one
        k = j
        while True:
            if joints[k]['group'] != 0:
                island[j] = True
                break
            b = parent[jbone[k]]
            while b >= 0 and joint_of_bone[b] < 0:
                b = parent[b]
            if b < 0:
                break
            k = joint_of_bone[b]
    times, mats = read_poses(poses, jbone)
    s = len(times)
    hom = np.concatenate([jtail, np.ones((nj, 1))], 1)
    # P[s, j, w, row] = sum_c mats[s, j, w, c, row] * hom[j, c]
    P = np.einsum('sjwcr,jc->sjwr', mats.astype('f8'), hom)
    sim, anim = P[:, :, 0], P[:, :, 1]
    dt = np.diff(times, prepend=0.0)
    res = {'model': pb, 'mode': mode, 'steps': int(s), 'joints': nj, 'island_joints': int(island.sum()),
           'links': springs['links']}
    if mode == 'sit':
        windows = {'S1': (4.35, 5.35), 'S2': (8.35, 9.35)}
    else:
        windows = {'R1': (6.75, 7.25), 'R2': (8.85, 9.35), 'I0': (0.6, 1.0)}
    per_joint = {}
    for wname, (a, b) in windows.items():
        sel = np.nonzero((times > a) & (times <= b))[0]
        sel = sel[sel > 0]
        if len(sel) < 4:
            continue
        step = sim[sel] - sim[sel - 1]
        speed = np.linalg.norm(step, axis=2) / dt[sel][:, None]
        path = np.linalg.norm(step, axis=2).sum(0)
        net = np.linalg.norm(sim[sel[-1]] - sim[sel[0] - 1], axis=1)
        second = np.linalg.norm(sim[sel[1:]] - 2 * sim[sel[1:] - 1] + sim[sel[1:] - 2], axis=2)
        mean = sim[sel].mean(0)
        extent = np.linalg.norm(sim[sel] - mean[None], axis=2).max(0)
        # animated motion in the window (legs sitting etc.): subtract nothing; the replay holds still there.
        per_joint[wname] = {
            'vrms': np.sqrt((speed ** 2).mean(0)), 'vmax': speed.max(0),
            'osc': path / (net + 1e-4), 'dd': np.sqrt((second ** 2).mean(0)) * 1000, 'ext': extent * 1000,
        }
        if wname in ('R2', 'S2'):
            # the rest shape (mean tail per joint, 0.1 mm): runs of one model compare their look at rest
            res.setdefault('rest', {})[wname] = np.round(mean * 10000).astype(int).tolist()
    motion = {'walk': (1.25, 3.0), 'run': (3.75, 5.0)} if mode != 'sit' else {}
    for wname, (a, b) in motion.items():
        sel = (times > a) & (times <= b)
        tw = times[sel]
        o = (sim - anim)[sel]
        grid = np.linspace(tw[0], tw[-1], len(tw))
        k = np.clip(np.searchsorted(tw, grid) - 1, 0, len(tw) - 2)
        u = ((grid - tw[k]) / (tw[k + 1] - tw[k]))[:, None, None]
        x = o[k] * (1 - u) + o[k + 1] * u
        x = x - x.mean(0)
        f = np.fft.rfftfreq(x.shape[0], float(grid[1] - grid[0]))
        X = np.fft.rfft(x, axis=0)
        X[f <= 8] = 0
        hi = np.fft.irfft(X, n=x.shape[0], axis=0)
        per_joint[wname] = {'hf': np.sqrt((hi ** 2).sum(2).mean(0)) * 1000}
    chain_name = [names[jbone[top[j]]] for j in range(nj)]
    jname = [names[jbone[j]] for j in range(nj)]
    summary = {}
    for wname, d in per_joint.items():
        key = 'hf' if 'hf' in d else 'vrms'
        order = np.argsort(-d[key])
        top_list = []
        seen = set()
        for j in order:
            if chain_name[j] in seen:
                continue
            seen.add(chain_name[j])
            entry = {'joint': jname[j], 'chain': chain_name[j], 'kind': kind[j], 'island': bool(island[j])}
            for m, v in d.items():
                entry[m] = round(float(v[j]), 4)
            top_list.append(entry)
            if len(top_list) == 6:
                break
        cls = {}
        for c in ('hair', 'skirt', 'other', 'breast', 'arm'):
            mask = np.array([kk == c for kk in kind])
            if mask.any():
                vals = d[key][mask]
                cls[c] = {'n': int(mask.sum()), 'p95': round(float(np.percentile(vals, 95)), 4),
                          'max': round(float(vals.max()), 4)}
                if key == 'vrms':
                    cls[c]['n_gt_0.02'] = int((vals > 0.02).sum())
                    cls[c]['n_gt_0.1'] = int((vals > 0.1).sum())
        summary[wname] = {'top': top_list, 'class': cls}
    res['windows'] = summary
    # JIT_JOINTS (bone-name regex): those joints' metrics in every window; JIT_TRACE (regex): their simulated and
    # animated tails per frame into <out>.npz.
    import os
    watch = os.environ.get('JIT_JOINTS')
    if watch:
        wre = re.compile(watch)
        sel = [j for j in range(nj) if wre.search(jname[j])]
        res['watch'] = {jname[j]: {w: {m: round(float(v[j]), 4) for m, v in d.items()} for w, d in per_joint.items()}
                        for j in sel}
    trace = os.environ.get('JIT_TRACE')
    if trace:
        tre = re.compile(trace)
        sel = [j for j in range(nj) if tre.search(jname[j])]
        np.savez_compressed(out + '.npz', times=times, sim=sim[:, sel], anim=anim[:, sel],
                            names=np.array([jname[j] for j in sel]))
    json.dump(res, open(out, 'w'), ensure_ascii=False)


if __name__ == '__main__':
    main()
