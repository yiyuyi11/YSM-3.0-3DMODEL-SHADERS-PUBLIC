#!/usr/bin/env python3
"""tools/loco: bakes the Molang key values of a generated main animation set into numbers for LocoSim (whose stub
evaluation reads numbers only): every expression evaluated with nothing held and no flags set (fpbench's evaluator:
unknown names are 0), which is the empty-handed standing pose the harness scenarios show.

Usage: numeric.py <main.json> <out.json>
"""
import json
import os
import sys

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "fpbench"))
from fpb import molang  # noqa: E402


def bake(value, failed):
    if isinstance(value, str):
        try:
            return float(value)
        except ValueError:
            try:
                return molang.evaluate(value, {})
            except Exception:  # noqa: BLE001 - an expression this evaluator does not cover reads as 0
                failed.append(value)
                return 0.0
    if isinstance(value, list):
        return [bake(v, failed) for v in value]
    if isinstance(value, dict):
        return {k: bake(v, failed) for k, v in value.items()}
    return value


def main():
    data = json.load(open(sys.argv[1]))
    failed = []
    for clip in data["animations"].values():
        if "bones" in clip:
            clip["bones"] = bake(clip["bones"], failed)
    json.dump(data, open(sys.argv[2], "w"))
    print(f"{sys.argv[2]}: {len(failed)} expressions not evaluated" + (f" (e.g. {failed[0][:80]})" if failed else ""))


if __name__ == "__main__":
    main()
