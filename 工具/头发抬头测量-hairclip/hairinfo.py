"""inspect.py <pb> [--all]: head-carried spring chains of a (stripped) dump: per chain its root bone, joints, rest
extent below the Head pivot, behind/in front of the torso axis, mean stiffness / gravity / drag / hit radius, island
group / team, the colliders it names (bone, type, radius) and the backstop capsules (bone) its joints use."""
import sys

import numpy as np

sys.path.insert(0, "/home/user/ysm/handoff/hemfix")
import pbread  # noqa: E402


def load(path):
    buf = memoryview(open(path, "rb").read())
    bones, sp = [], None
    for field, wire, value in pbread.fields(buf):
        if field == 1:
            g = pbread.group(value)
            bones.append({"name": bytes(g[1][0][1]).decode("utf-8") if 1 in g else "",
                          "parent": bytes(g[2][0][1]).decode("utf-8") if 2 in g else None,
                          "pivot": pbread.floats(g.get(3, []))})
        elif field == 5:
            g = pbread.group(value)
            joints = []
            for w, v in g.get(1, []):
                j = pbread.group(v)
                joints.append({"bone": pbread.scalar_int(j, 1), "tail": pbread.floats(j.get(2, [])),
                               "hit": pbread.scalar_float(j, 3), "stiffness": pbread.scalar_float(j, 4),
                               "drag": pbread.scalar_float(j, 5), "gravity": pbread.scalar_float(j, 6),
                               "chain": pbread.scalar_int(j, 8), "limit": pbread.scalar_int(j, 9),
                               "backstop": pbread.scalar_int(j, 13), "allow": pbread.scalar_float(j, 14),
                               "group": pbread.scalar_int(j, 17), "team": pbread.scalar_int(j, 22),
                               "carry": pbread.scalar_float(j, 21)})
            colliders = []
            for w, v in g.get(2, []):
                c = pbread.group(v)
                colliders.append({"bone": pbread.scalar_int(c, 1), "head": pbread.floats(c.get(2, [])),
                                  "tail": pbread.floats(c.get(3, [])), "radius": pbread.scalar_float(c, 4),
                                  "type": pbread.scalar_int(c, 5)})
            chains = []
            for w, v in g.get(3, []):
                c = pbread.group(v)
                chains.append([int(x) for x in pbread.ints(c.get(1, []))])
            body = []
            for w, v in g.get(4, []):
                c = pbread.group(v)
                body.append({"bone": pbread.scalar_int(c, 1), "head": pbread.floats(c.get(2, [])),
                             "tail": pbread.floats(c.get(3, [])), "radius": pbread.scalar_float(c, 4),
                             "tail_radius": pbread.scalar_float(c, 5)})
            sp = {"joints": joints, "colliders": colliders, "chains": chains, "body": body,
                  "turn_limit": pbread.scalar_float(g, 13), "damping": pbread.scalar_int(g, 18)}
    return bones, sp


def main():
    bones, sp = load(sys.argv[1])
    names = [b["name"] for b in bones]
    index = {n: i for i, n in enumerate(names)}
    parent = [index.get(b["parent"], -1) if b["parent"] else -1 for b in bones]
    pivot = np.array([b["pivot"] if len(b["pivot"]) == 3 else [0, 0, 0] for b in bones], "f8") / 16

    def under(b, root):
        while b >= 0:
            if b == root:
                return True
            b = parent[b]
        return False

    head = index.get("Head")
    upper = index.get("UpBody")
    shoulder_y = pivot[index["LeftArm"], 1] if "LeftArm" in index else 0
    axis_z = pivot[upper, 2] if upper is not None else 0
    print(f"Head pivot {pivot[head]}, UpBody pivot {pivot[upper] if upper is not None else '-'}, shoulder y "
          f"{shoulder_y:.3f}; body capsules {len(sp['body'])}, colliders {len(sp['colliders'])}, turn limit "
          f"{sp['turn_limit']:.2f}, cloth damping {sp['damping']}")
    for k, c in enumerate(sp["body"]):
        print(f"  body {k}: {names[c['bone']]} r {c['radius']:.3f}/{c['tail_radius']:.3f} {np.round(c['head'], 3)} -> "
              f"{np.round(c['tail'], 3)}")
    joints = sp["joints"]
    by_chain = {}
    for i, j in enumerate(joints):
        by_chain.setdefault(j["chain"], []).append(i)
    for chain, members in sorted(by_chain.items()):
        root = members[0]
        if head is None or not under(joints[root]["bone"], head):
            continue
        tails = np.array([joints[i]["tail"] for i in members])
        low = tails[:, 1].min()
        below = pivot[head, 1] - low
        behind = tails[:, 2].max() - axis_z
        back = (tails[:, 1] < shoulder_y) & (tails[:, 2] - axis_z > 0.05)
        if not back.any() and "--all" not in sys.argv:
            continue
        cols = sp["chains"][chain] if chain < len(sp["chains"]) else []
        desc = ", ".join(f"{names[sp['colliders'][c]['bone']]}:{'oip'[sp['colliders'][c]['type']]}"
                         f"{sp['colliders'][c]['radius']:.3f}" for c in cols)
        stops = sorted({names[sp['body'][joints[i]['backstop'] - 1]['bone']] for i in members if joints[i]['backstop']})
        st = np.mean([joints[i]["stiffness"] for i in members])
        gr = np.mean([joints[i]["gravity"] for i in members])
        dr = np.mean([joints[i]["drag"] for i in members])
        hit = np.mean([joints[i]["hit"] for i in members])
        grp = {joints[i]["group"] for i in members}
        team = {joints[i]["team"] for i in members}
        print(f"chain {chain} {names[joints[root]['bone']]} ({len(members)} j, {int(back.sum())} back): {below:.2f} below "
              f"the head pivot, {behind:+.2f} behind; stiffness {st:.2f} gravity {gr:.2f} drag {dr:.2f} hit {hit:.3f}; "
              f"group {sorted(grp)} team {sorted(team)}; colliders [{desc}]; backstops {stops}")


if __name__ == "__main__":
    main()
