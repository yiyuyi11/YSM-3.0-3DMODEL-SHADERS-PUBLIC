"""Prototype of the island's per-substep chain step (Predict, Turn, Chain: length, bend, attraction, tether) for one
chain hanging from a pinned head in a still pose; variants: base, oneway, head (2-point reaction), current."""
import sys
import numpy as np

def rot_between(a, b):
    c = np.clip(a @ b, -1, 1)
    ax = np.cross(a, b)
    s = np.linalg.norm(ax)
    if s <= 1e-6:
        return np.eye(3)
    k = ax / s
    K = np.array([[0, -k[2], k[1]], [k[2], 0, -k[0]], [-k[1], k[0], 0]])
    return np.eye(3) + s * K + (1 - c) * K @ K

def norm(v, fb):
    l = np.linalg.norm(v)
    return v / l if l > 1e-6 else fb

def pull(a, aw, b, bw, rest, comp, h2):
    d = b - a
    l = np.linalg.norm(d)
    w = aw + bw + comp / h2
    if l <= 1e-6 or w <= 0:
        return a, b
    m = d * (rest - l) / (w * l)
    return a - m * aw, b + m * bw

def run(H, pts, stiff, drag, grav, variant, seconds=10.0, fps=120, kick=0.0):
    N = len(pts) - 1
    P = np.array(pts, float)
    d0 = np.array([norm(P[i + 1] - P[i], None) for i in range(N)])
    L = np.array([np.linalg.norm(P[i + 1] - P[i]) for i in range(N)])
    attract = (1 / 120) * L / stiff
    bend = np.array([0.0] + [np.linalg.norm(d0[i - 1] * L[i - 1] + d0[i] * L[i]) for i in range(1, N)])
    arc = np.cumsum(L)
    g = np.array([0, -1.0, 0]) * grav * 120
    x = P[1:].copy()
    x[-1] += np.array([kick, 0, 0])
    v = np.zeros((N, 3))
    dt = 1 / fps
    steps = int(seconds * fps)
    h = dt / 4
    h2 = h * h
    keep = (1 - drag) ** (h * 60)
    speeds = []
    oneway = 'oneway' in variant
    for step in range(steps):
        prev = x.copy()
        for sub in range(4):
            start = x.copy()
            vfrom = x.copy()
            v = keep * v + g * h
            x = x + v * h
            turn = []
            aim = []
            for i in range(N):
                above = turn[i - 1] if i > 0 else np.eye(3)
                frm = above @ d0[i]
                hs = H if i == 0 else start[i - 1]
                sw = rot_between(frm, norm(start[i] - hs, frm))
                turn.append(sw @ above)
                aim.append(above @ d0[i])
            for i in range(N):
                head = H.copy() if i == 0 else x[i - 1].copy()
                hw = 0.0 if i == 0 or oneway else 1.0
                xi = x[i].copy()
                head, xi = pull(head, hw, xi, 1.0, L[i], 0.0, h2)
                if i > 0:
                    above = H.copy() if i == 1 else x[i - 2].copy()
                    aw = 0.0 if i == 1 or oneway else 1.0
                    above, xi = pull(above, aw, xi, 1.0, bend[i], attract[i], h2)
                else:
                    above = None
                a = aim[i]
                if 'current' in variant and i > 0:
                    ps_from = H if i == 1 else start[i - 2]
                    was = norm(start[i - 1] - ps_from, a)
                    now = norm(head - (H if i == 1 else above), was)
                    a = rot_between(was, now) @ a
                target = head + a * L[i]
                if 'head' in variant and i > 0:
                    e = target - xi
                    tot = 1 + hw + attract[i] / h2
                    xi = xi + e / tot
                    head = head - e * hw / tot
                else:
                    xi = xi + (target - xi) / (1 + attract[i] / h2)
                r = xi - H
                dist = np.linalg.norm(r)
                if dist > arc[i] * 1.02:
                    xi = H + r * arc[i] * 1.02 / dist
                x[i] = xi
                if i > 0:
                    x[i - 1] = head
                if i > 1:
                    x[i - 2] = above
            v = (x - vfrom) / h
        for i in range(N):
            head = H if i == 0 else x[i - 1]
            x[i] = head + norm(x[i] - head, d0[i]) * L[i]
        speeds.append(np.linalg.norm(x - prev, axis=1) / dt)
    speeds = np.array(speeds)
    last = speeds[-fps:]
    return np.sqrt((last ** 2).mean(0)), x

if __name__ == '__main__':
    H = np.array([-0.115, 1.495, -0.14])
    pts = [H, [-0.148, 1.314, -0.134], [-0.192, 1.135, -0.126], [-0.24, 0.941, -0.117], [-0.283, 0.767, -0.110]]
    for variant in ('base', 'oneway', 'head', 'current', 'current+head'):
        vr, x = run(H, pts, 2.114, 0.7, 0.396, variant, kick=0.02)
        print(variant, np.round(vr, 4), np.round(x[-1], 3))
