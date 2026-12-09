#!/usr/bin/env python3
"""Compares cloth_batch results: old (v19.59 settings), new (v19.60), and extra runs' "new" (other jars).

cloth_compare.py <base results.jsonl> [<label>=<results.jsonl> ...]
Score per config: walk + sit share of frames > 1 cm inside a thigh, plus 10 x their deepest (cm), plus flips / 10.
"""
import json
import sys


def load(path):
    rows = {}
    for line in open(path, encoding="utf-8"):
        r = json.loads(line)
        rows[r["model"]] = r
    return rows


def score(res):
    if not res or "error" in res or not res.get("walk") or not res.get("sit"):
        return None
    w, s = res["walk"], res["sit"]
    return (w["thigh1cm"] or 0) + (s["thigh1cm"] or 0) + 10 * ((w["thighDeep"] or 0) + (s["thighDeep"] or 0)) \
        + (w["flips"] or 0) / 10


base = load(sys.argv[1])
extra = [(a.split("=", 1)[0], load(a.split("=", 1)[1])) for a in sys.argv[2:]]
labels = ["old", "new"] + [l for l, _ in extra]
counts = {l: 0 for l in labels}
print("model | " + " | ".join(f"{l} walk%/deep sit%/deep flips" for l in labels) + " | best")
for name in sorted(base):
    configs = {"old": base[name].get("old"), "new": base[name].get("new")}
    for label, rows in extra:
        configs[label] = rows.get(name, {}).get("new")
    scores = {l: score(c) for l, c in configs.items()}
    valid = {l: s for l, s in scores.items() if s is not None}
    best = min(valid, key=valid.get) if valid else "-"
    if valid and max(valid.values()) - min(valid.values()) < 2:
        best = "same"
    counts[best] = counts.get(best, 0) + 1
    cells = []
    for l in labels:
        c = configs.get(l)
        if not c or "walk" not in c or not c["walk"] or not c["sit"]:
            cells.append("-")
            continue
        w, s = c["walk"], c["sit"]
        cells.append(f"{w['thigh1cm']}/{w['thighDeep']} {s['thigh1cm']}/{s['thighDeep']} {w['flips']}")
    print(f"{name} | " + " | ".join(cells) + f" | {best}")
print("best counts:", counts)
