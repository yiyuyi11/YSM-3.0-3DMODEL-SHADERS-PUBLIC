#!/usr/bin/env python3
"""GunPose harness (private): a model's final main set as JSON, rebuilt and checked against the real import.

    python3 finalset.py <probe dir> <model folder> <out final.json>

<probe dir> = probe.sh output (main.json = generated set, rules/rules.json, clips.tsv / bones.tsv of the real import).
The set YSM plays = base (a static set: the shipped main.animation.json with the import chain's replacements from the
generated set; a generated set: main.json), then the rule clips (ImportMotionDefaults: file mode merge, a rule clip
missing from the base gets the generated clip first, bones outside the rig dropped, an author-changed clip skipped),
then the model's overlay (animations/main.animation.json; superseded slow_back forms dropped by name when the rules
have them). Each clip's base is chosen per clip between the shipped and the generated form by compiling both
candidates (MotionProbe json) and comparing every bone proto with the real import; the report lists clips that match
neither (and bones). Writes {"animations": {...}} plus <out>.report.json.
"""
import copy
import json
import os
import subprocess
import sys
import tempfile

MODE = "ysm_overlay_mode"
GP = "/tmp/gp"
JAVA = os.path.expanduser("~/ysm/jdk/jdk-21.0.13.1+2/bin/java")


def merge(base, overlay_file, missing_from=None):
    out = dict(base)
    file_mode = overlay_file.get(MODE, "replace")
    for name, clip in overlay_file["animations"].items():
        mode = clip.get(MODE, file_mode)
        clean = {k: v for k, v in clip.items() if k != MODE}
        if mode == "replace":
            out[name] = clean
            continue
        if name not in out:
            if missing_from is not None and name in missing_from:
                out[name] = copy.deepcopy(missing_from[name])
            else:
                continue
        merged = copy.deepcopy(out[name])
        bones = merged.setdefault("bones", {})
        for bone, chans in clean.get("bones", {}).items():
            if not isinstance(chans, dict) or not any(c in chans for c in ("rotation", "position", "scale")):
                continue
            target = bones.setdefault(bone, {})
            for ch in ("rotation", "position", "scale"):
                if ch in chans:
                    target[ch] = chans[ch]
        out[name] = merged
    return out


def compile_set(clips, cp):
    with tempfile.TemporaryDirectory(dir=GP) as tmp:
        path = os.path.join(tmp, "set.json")
        json.dump({"format_version": "1.8.0", "animations": clips}, open(path, "w"), ensure_ascii=False)
        env = dict(os.environ)
        env.setdefault("YSM_NATIVE_PATH",
                       os.path.expanduser("~/ysm/native-merge/build/linux-x64-release/modules/lib-jni/libysm.so"))
        subprocess.run([os.path.expanduser("~/ysm/bin/heavy.sh"), JAVA, "-Xmx1500m", "-cp", cp,
                        "com.elfmcys.ysm.format.parser.MotionProbe", "json", path, os.path.join(tmp, "out")],
                       check=True, capture_output=True, env=dict(env, HEAVY_MEM="2000M"))
        return bones_tsv(os.path.join(tmp, "out", "bones.tsv"))


def bones_tsv(path, set_name="main"):
    out = {}
    for line in open(path, encoding="utf8"):
        s, clip, bone, h = line.rstrip("\n").split("\t")
        if s == set_name:
            out.setdefault(clip, {})[bone] = h
    return out


def main():
    probe, folder, out_path = sys.argv[1:4]
    cp = f"{GP}/probe:" + open(f"{GP}/cp14.txt").read().strip()
    generated = json.load(open(os.path.join(probe, "main.json")))["animations"]
    rules = json.load(open(os.path.join(probe, "rules", "rules.json")))
    ysm = os.path.join(folder, "ysm.json")
    shipped = None
    if os.path.exists(ysm):
        anim = json.load(open(ysm))["files"]["player"]["animation"].get("main")
        if anim and anim.endswith(".json"):
            shipped = json.load(open(os.path.join(folder, anim)))["animations"]
    overlay_path = os.path.join(folder, "animations", "main.animation.json")
    overlay = json.load(open(overlay_path)) if os.path.exists(overlay_path) else None
    if overlay is not None:
        # withoutSuperseded drops the overlay clips the defaults supersede or repaired: as the import log lists them
        log = open(os.path.join(probe, "probe.log"), encoding="utf8", errors="replace").read()
        for line in log.splitlines():
            if "overlay clips superseded by repaired defaults [" in line:
                for name in line.split("[", 2)[-1].rstrip("]").split(", "):
                    overlay["animations"].pop(name.strip(), None)
    real = bones_tsv(os.path.join(probe, "bones.tsv"))

    def build(base):
        s = merge(base, rules, missing_from=generated)
        return merge(s, overlay) if overlay is not None else s

    candidates = {}
    if shipped is not None:
        a = dict(shipped)
        for n, c in generated.items():
            a.setdefault(n, c)
        candidates["shipped"] = build(a)
    b = dict(generated)
    if shipped is not None:
        for n, c in shipped.items():
            b.setdefault(n, c)
    candidates["generated"] = build(b)
    compiled = {k: compile_set(v, cp) for k, v in candidates.items()}
    final, report = {}, {"base": {}, "unmatched": {}}
    for clip, bones in real.items():
        chosen = None
        for k in candidates:
            if compiled[k].get(clip) == bones:
                chosen = k
                break
        if chosen is None:
            # per bone: the candidate whose bone proto matches
            k0 = "shipped" if "shipped" in candidates else "generated"
            merged = copy.deepcopy(candidates[k0].get(clip, {"bones": {}}))
            bad = []
            for bone, h in bones.items():
                hit = [k for k in candidates if compiled[k].get(clip, {}).get(bone) == h]
                if hit:
                    merged.setdefault("bones", {})[bone] = copy.deepcopy(candidates[hit[0]][clip]["bones"][bone])
                else:
                    bad.append(bone)
            extra = [b for b in merged.get("bones", {}) if b not in bones]
            for b in extra:
                merged["bones"].pop(b)
            report["unmatched"][clip] = bad
            final[clip] = merged
            chosen = "mixed"
        else:
            final[clip] = candidates[chosen][clip]
        report["base"][clip] = chosen
    json.dump({"format_version": "1.8.0", "animations": final}, open(out_path, "w"), ensure_ascii=False)
    counts = {}
    for v in report["base"].values():
        counts[v] = counts.get(v, 0) + 1
    report["counts"] = counts
    json.dump(report, open(out_path + ".report.json", "w"), indent=1, ensure_ascii=False)
    print(out_path, counts, "unmatched bones in", {k: v for k, v in report["unmatched"].items() if v})


if __name__ == "__main__":
    main()
