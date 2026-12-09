#!/usr/bin/env python3
"""onboard.py: public MMD/VRM model archives -> checked, ready-to-use YSM model folders (and zips on R2).

    onboard.py [--r2 NAME ...] [--archive FILE ...] [--dir FOLDER ...] [--list FILE]
               [--all-models] [--name NAME] [--out DIR] [--zip] [--upload PREFIX] [--keep] [--no-npr]

Per input (an R2 object, a local archive, or an extracted folder), one at a time so the disk holds one model:
  1. fetch and extract (7-Zip 23+ for RAR5; ZIP names as GBK);
  2. find the model files; by default the largest PMX/PMD/VRM/XPS, every one with --all-models (multi-form packs);
  3. inspect the PMX (pmxinfo.py): standard bones, face morphs, physics, materials, missing textures, tiled UVs;
  4. stage <out>/<name>/: the model at the folder root with the files beside it (other model files dropped),
     humanoid.json {"cloth_colliders": true}, and an endfield_npr.json render package (make_npr.py) unless --no-npr;
  5. test-import the staged folder with the YSM jar's own importer (GenCheck: actions, Molang compile, springs, NPR
     package) and render an untextured posed thumbnail (LocoDump + thumb.py);
  6. --zip packs <out>/<name>.zip; --upload PREFIX also copies it to r2:cloude/<PREFIX><name>.zip and checks it
     (only a model that passed every check is uploaded).
Reports: <out>/<name>.report.json, <out>/<name>.thumb.png, <out>/summary.md (one row per model).
--verify-r2 PREFIX re-checks converted zips already on R2 (r2:cloude/<PREFIX>*.zip) against the current $YSM_JAR with
step 5's model-system load only: <out>/<name>.verify.json and <out>/verify.md.
Run setup.sh first. Environment: see env.sh.
"""
import argparse
import glob
import json
import os
import re
import shutil
import subprocess
import sys
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import pmxinfo  # noqa: E402

MODEL_EXT = (".pmx", ".pmd", ".vrm", ".xps", ".mesh")
OTHER_MODELS = MODEL_EXT + (".fbx", ".glb", ".blend", ".obj")


def bash(command, timeout=1800):
    p = subprocess.run(["bash", "-c", ". '%s/env.sh'; %s" % (HERE, command)], capture_output=True, text=True,
                       timeout=timeout, errors="replace")
    return p.returncode, p.stdout + p.stderr


def java(main, *args):
    """A probe class from the toolkit build against $YSM_JAR, through the memory gate (env.sh's gate). Runs in
    $ONBOARD_BUILD: the game's logger writes logs/ into the working directory. Paths must be absolute."""
    quoted = " ".join("'%s'" % a.replace("'", "'\\''") for a in args)
    return bash('cd "$ONBOARD_BUILD" && gate java -Xmx2g -cp "$ONBOARD_BUILD:$YSM_JAR:$CP" '
                'com.elfmcys.ysm.format.parser.%s %s 2>&1 | grep -v "Simd type\\|Loading native\\|Native runtime\\|mesh LOD"'
                % (main, quoted))


def slug(text):
    text = re.sub(r"_by_.*$", "", os.path.splitext(os.path.basename(text))[0])
    text = re.sub(r"[【】\[\]（）()《》<>:\"/\\|?*]+", " ", text).strip()
    return re.sub(r"\s+", "_", text) or "model"


def extract(archive, target):
    code, log = bash('"$SEVENZ" x -y %s -o"%s" "%s"' % ("-mcp=936" if archive.lower().endswith(".zip") else "",
                                                       target, archive))
    if code:
        raise RuntimeError("extract failed: " + log[-400:])


def stage(model, root_dir, out, name, npr):
    """<out>/<name>/: the model's folder with this model alone at its root, plus humanoid.json and the NPR package."""
    target = os.path.join(out, name)
    shutil.rmtree(target, ignore_errors=True)
    source = os.path.dirname(model)
    # Hard links: the staged folder costs no disk beyond what it adds (the disk here is nearly full).
    shutil.copytree(source, target, copy_function=os.link,
                    ignore=lambda d, names: [n for n in names if os.path.join(d, n) != model
                                             and n.lower().endswith(OTHER_MODELS)])
    humanoid = os.path.join(target, "humanoid.json")
    if not os.path.exists(humanoid):
        with open(humanoid, "w", encoding="utf-8") as handle:
            json.dump({"cloth_colliders": True}, handle)
    if npr and model.lower().endswith(".pmx"):
        code, log = bash('python3 "%s/make_npr.py" "%s" --model "%s"' % (HERE, target, os.path.basename(model)))
        if code:
            raise RuntimeError("make_npr: " + log[-400:])
        # the last JSON line: make_npr's face SDF note goes to stderr, which bash() appends after stdout
        return target, json.loads([line for line in log.strip().splitlines() if line.startswith("{")][-1])
    return target, None


def test(target, model_file, report, thumb):
    code, log = java("GenCheck", os.path.join(target, model_file))
    lines = [line for line in log.splitlines() if line.strip() and not line.startswith("  clips")]
    report["import_log"] = lines[-12:]
    report["import_ok"] = code == 0 and any("Molang strings" in line for line in lines)
    for line in lines:
        m = re.search(r"(\d+) Molang strings, (\d+) compile failures", line)
        if m:
            report["molang"], report["molang_failures"] = int(m.group(1)), int(m.group(2))
        m = re.search(r"springs (\d+) chains, (\d+) joints, (\d+) colliders", line)
        if m:
            report["springs"] = [int(x) for x in m.groups()]
        if "NPR package" in line or "no NPR package" in line:
            report["npr_package"] = line.split(": ", 1)[1]
        m = re.search(r"(\d+) clips parsed", line)
        if m and "clips" not in report:
            report["clips"] = int(m.group(1))
    dump = target + ".dump"
    code, log = java("LocoDump", os.path.join(target, model_file), dump)
    if os.path.exists(os.path.join(dump, "main.json")):
        code, log = bash('python3 "%s/thumb.py" "%s" "%s" "%s"' % (HERE, dump, thumb, report["name"]))
        report["thumb"] = os.path.basename(thumb) if code == 0 else log[-300:]
    shutil.rmtree(dump, ignore_errors=True)
    system_check(target, report)


GAME = "1.20.1\u5b50\u5f39\u547c\u5578PVP\u5305by \u55b5\u7684\u51fb\u4e2d\u53cb\u519b"


def system_check(target, report):
    """Loads the folder the way the game does: YSM's model system (catalog scan, raw source capture, conversion,
    cache) through StartupProbe, with the folder hard-linked into a scratch game's ysm/models. GenCheck reads files
    more leniently, so only this catches source-layer failures (a v19.11 jar failed whole models whose texture paths
    differ in letter case from the files)."""
    scratch = target + ".game"
    shutil.rmtree(scratch, ignore_errors=True)
    models = os.path.join(scratch, GAME, "ysm", "models")
    os.makedirs(models)
    shutil.copytree(target, os.path.join(models, "m"), copy_function=os.link)
    # The probe peaks near 2.7 GB resident with -Xmx2g (a 112k-face PMX with 21 material maps); the gate's default
    # 3000M limit left too little room.
    code, log = bash('cd "%s" && HEAVY_MEM=3600M gate java -Xmx2g -Djava.awt.headless=true '
                     '-cp "$ONBOARD_BUILD:$YSM_JAR:$CP" StartupProbe "$YSM_NATIVE_PATH" "$YSM_JAR" "%s" "%s" m 2>&1'
                     % (scratch, scratch, os.path.dirname(target)))
    rounds = re.findall(r"round (\d+): (\w+), (\d+) models, (\d+) errors", log)
    # Loaded = listed among the local models after round 1, and both rounds (round 2 reuses round 1's conversion)
    # finished with no error: an error line names the model too, so the location alone proves nothing, and a probe
    # killed mid-run (memory gate, native crash) prints no round line at all.
    listed = re.search(r"round 1: local models \[(.*?)\]", log)
    loaded = bool(listed and "local:m" in listed.group(1).split(", ") and len(rounds) == 2
                  and all(r[3] == "0" for r in rounds))
    cache = os.path.join(scratch, GAME, "ysm", "cache", "f", "c")
    npr = any(b"endfield_npr" in open(f, "rb").read()
              for f in glob.glob(cache + "/**/*", recursive=True) if os.path.isfile(f))
    errors = [line.strip() for line in log.splitlines() if "Model source failed" in line or "Exception" in line][:3]
    if len(rounds) < 2:
        errors.append("probe stopped after %d round(s), exit %d: %s" % (len(rounds), code, log.strip()[-300:]))
    report["system"] = {"loaded": loaded, "rounds": rounds, "npr_in_converted": npr, "errors": errors}
    shutil.rmtree(scratch, ignore_errors=True)


def issues(info):
    out = []
    if info.get("missing_standard_bones"):
        out.append("缺标准骨 %s（要在 humanoid.json 写骨映射）" % info["missing_standard_bones"])
    if len(info.get("face_morphs", [])) < 6:
        out.append("标准表情少（%d/11），眨眼口型可能缺" % len(info.get("face_morphs", [])))
    if not info.get("rigid_bodies"):
        out.append("没有刚体，头发裙摆不会动")
    if info.get("missing_textures"):
        out.append("缺贴图 %s（该材质只显示纯色）" % info["missing_textures"])
    if info.get("tiled_uv_materials"):
        out.append("UV 超出 0～1：%s（平铺贴图在图集里会错位）" % info["tiled_uv_materials"])
    shadow = [m for m in info.get("translucent_materials", []) if re.search(r"(?i)shadow|影|blush|頬|チーク", m)]
    if shadow:
        out.append("半透明叠加片 %s（可能挡住眼睛或脸，进游戏看一眼）" % shadow)
    return out


def run(inputs, args):
    os.makedirs(args.out, exist_ok=True)
    work = os.path.join(args.out, ".work")
    rows = []
    for kind, value in inputs:
        shutil.rmtree(work, ignore_errors=True)
        os.makedirs(work)
        try:
            if kind == "r2":
                archive = os.path.join(work, "archive" + os.path.splitext(value)[1])
                code, log = bash('rclone copyto "r2:cloude/%s" "%s"' % (value, archive))
                if code:
                    raise RuntimeError("download failed: " + log[-300:])
                extract(archive, os.path.join(work, "x"))
                os.remove(archive)
                root = os.path.join(work, "x")
            elif kind == "archive":
                extract(value, os.path.join(work, "x"))
                root = os.path.join(work, "x")
            else:
                root = value
            files = [f for f in glob.glob(root + "/**/*", recursive=True) if os.path.isfile(f)]
            models = sorted((f for f in files if f.lower().endswith(MODEL_EXT)), key=os.path.getsize, reverse=True)
            if not models:
                raise RuntimeError("no PMX/PMD/VRM/XPS model in the archive")
            chosen = models if args.all_models else models[:1]
            base = args.name or slug(value)
            for model in chosen:
                name = base if len(chosen) == 1 else "%s-%s" % (base, slug(model))
                report = {"name": name, "input": value, "model": os.path.relpath(model, root),
                          "other_models": [os.path.relpath(m, root) for m in models if m != model]}
                if model.lower().endswith(".pmx"):
                    report["pmx"] = pmxinfo.read(model)
                    report["issues"] = issues(report["pmx"])
                notes = [f for f in files if f.lower().endswith((".txt", ".md", ".png", ".jpg"))
                         and re.search(r"readme|read me|说明|規約|规约|使用", os.path.basename(f), re.I)]
                report["license_files"] = [os.path.relpath(f, root) for f in notes]
                target, npr = stage(model, root, args.out, name, not args.no_npr)
                report["npr"] = npr
                test(target, os.path.basename(model), report, os.path.join(args.out, name + ".thumb.png"))
                if args.zip or args.upload:
                    zpath = os.path.join(args.out, name + ".zip")
                    with zipfile.ZipFile(zpath, "w", zipfile.ZIP_DEFLATED) as z:
                        for f in sorted(glob.glob(target + "/**/*", recursive=True)):
                            if os.path.isfile(f):
                                z.write(f, os.path.join(name, os.path.relpath(f, target)))
                    report["zip"] = os.path.basename(zpath)
                    report["zip_mb"] = round(os.path.getsize(zpath) / 1e6, 1)
                    passed = report.get("import_ok") and report.get("molang_failures") == 0 \
                        and report.get("system", {}).get("loaded")
                    if args.upload and not passed:
                        report["uploaded"] = None
                        report["upload_skipped"] = "failed a check; the zip stays local"
                    if args.upload and passed:
                        remote = "r2:cloude/%s%s.zip" % (args.upload, name)
                        code, log = bash('rclone copyto "%s" "%s" && rclone md5sum --download "%s" && md5sum "%s"'
                                         % (zpath, remote, remote, zpath))
                        sums = re.findall(r"^([0-9a-f]{32})", log, re.M)
                        report["uploaded"] = remote if code == 0 and len(sums) == 2 and sums[0] == sums[1] else None
                        report["md5"] = sums[0] if sums else None
                        if report["uploaded"]:
                            os.remove(zpath)
                if not args.keep:
                    shutil.rmtree(target, ignore_errors=True)
                # archive names 7-Zip could not decode come through as surrogate escapes: keep them readable
                with open(os.path.join(args.out, name + ".report.json"), "w", encoding="utf-8",
                          errors="backslashreplace") as handle:
                    json.dump(report, handle, ensure_ascii=False, indent=1)
                rows.append(report)
                print("%s: import %s, npr %s, springs %s, issues %d%s" % (
                    name, "ok" if report.get("import_ok") else "FAILED", (report.get("npr_package") or "-")[:40],
                    report.get("springs"), len(report.get("issues", [])),
                    ", uploaded " + report["uploaded"] if report.get("uploaded") else ""), flush=True)
        except Exception as error:  # noqa: BLE001
            print("%s: ERROR %s" % (value, error), flush=True)
            rows.append({"name": slug(value), "input": value, "error": str(error)})
        finally:
            shutil.rmtree(work, ignore_errors=True)
    path = os.path.join(args.out, "summary.md")
    with open(path, "a", encoding="utf-8") as handle:
        if os.path.getsize(path) == 0:
            handle.write("| 模型 | 导入器 | 游戏加载 | 面数 | 表情 | 弹簧（链/关节/碰撞体） | 虹膜材质 | 问题 | 上传 |\n"
                         "|---|---|---|---|---|---|---|---|---|\n")
        for r in rows:
            p, s = r.get("pmx", {}), r.get("system", {})
            game = "-" if not s else ("通过" + ("，带渲染包" if s.get("npr_in_converted") else "") if s.get("loaded")
                                      else "失败：" + "；".join(s.get("errors", []))[:120])
            handle.write("| %s | %s | %s | %s | %s/11 | %s | %s | %s | %s |\n" % (
                r["name"], "成功" if r.get("import_ok") else ("失败：" + r.get("error", "见报告")), game,
                p.get("faces", "-"), len(p.get("face_morphs", [])), r.get("springs", "-"),
                (r.get("npr") or {}).get("iris", "-"), "；".join(r.get("issues", [])) or "无",
                r.get("uploaded") or r.get("zip") or "-"))


def verify(prefix, args):
    """Downloads each r2:cloude/<prefix>*.zip (entries <name>/...) and loads it through the model system again."""
    os.makedirs(args.out, exist_ok=True)
    code, log = bash('rclone lsf r2:cloude --include "%s*.zip"' % prefix)
    objects = sorted(line for line in log.splitlines() if line.startswith(prefix) and line.endswith(".zip"))
    if code or not objects:
        raise SystemExit("no r2:cloude/%s*.zip: %s" % (prefix, log[-300:]))
    work = os.path.join(args.out, ".work")
    rows = []
    for obj in objects:
        name = obj[len(prefix):-len(".zip")]
        report = {"name": name, "input": obj}
        shutil.rmtree(work, ignore_errors=True)
        os.makedirs(work)
        try:
            archive = os.path.join(work, "a.zip")
            code, log = bash('rclone copyto "r2:cloude/%s" "%s"' % (obj, archive))
            if code:
                raise RuntimeError("download failed: " + log[-300:])
            with zipfile.ZipFile(archive) as z:
                z.extractall(os.path.join(work, "x"))
            os.remove(archive)
            system_check(os.path.join(work, "x", name), report)
        except Exception as error:  # noqa: BLE001
            report["error"] = str(error)
        finally:
            shutil.rmtree(work, ignore_errors=True)
        with open(os.path.join(args.out, name + ".verify.json"), "w", encoding="utf-8") as handle:
            json.dump(report, handle, ensure_ascii=False, indent=1)
        s = report.get("system", {})
        print("%s: %s" % (name, report.get("error") or ("loaded, npr %s" % s.get("npr_in_converted") if s.get("loaded")
                                                        else "FAILED %s" % s.get("errors"))), flush=True)
        rows.append(report)
    with open(os.path.join(args.out, "verify.md"), "w", encoding="utf-8") as handle:
        handle.write("| 模型 | 游戏加载（各轮错误数） | 渲染包 |\n|---|---|---|\n")
        for r in rows:
            s = r.get("system", {})
            handle.write("| %s | %s | %s |\n" % (
                r["name"], r.get("error") or (("通过" if s.get("loaded") else "失败：" + "；".join(s.get("errors", []))[:120])
                                              + " (%s)" % ", ".join(x[3] for x in s.get("rounds", []))),
                "有" if s.get("npr_in_converted") else "无"))


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--r2", nargs="*", default=[], help="object names in r2:cloude/")
    parser.add_argument("--archive", nargs="*", default=[], help="local .zip/.rar/.7z files")
    parser.add_argument("--dir", nargs="*", default=[], help="already extracted folders")
    parser.add_argument("--list", help="file with one R2 object name per line")
    parser.add_argument("--all-models", action="store_true", help="stage every model file of a pack")
    parser.add_argument("--name", help="folder name for a single input")
    parser.add_argument("--out", default=os.path.join(os.getcwd(), "onboard-out"))
    parser.add_argument("--zip", action="store_true")
    parser.add_argument("--upload", metavar="PREFIX", help="upload <PREFIX><name>.zip to r2:cloude/")
    parser.add_argument("--keep", action="store_true", help="keep the staged folders")
    parser.add_argument("--no-npr", action="store_true", help="no endfield_npr.json")
    parser.add_argument("--verify-r2", metavar="PREFIX", help="re-check r2:cloude/<PREFIX>*.zip with the current jar")
    args = parser.parse_args()
    args.out = os.path.abspath(args.out)
    if not os.path.exists(os.path.join(HERE, "build", "jar.md5")):
        parser.error("run setup.sh first")
    if args.verify_r2:
        verify(args.verify_r2, args)
        return
    inputs = [("r2", n) for n in args.r2] + [("archive", a) for a in args.archive] + [("dir", d) for d in args.dir]
    if args.list:
        inputs += [("r2", line.strip()) for line in open(args.list, encoding="utf-8") if line.strip()]
    if not inputs:
        parser.error("nothing to do")
    run(inputs, args)


if __name__ == "__main__":
    main()
