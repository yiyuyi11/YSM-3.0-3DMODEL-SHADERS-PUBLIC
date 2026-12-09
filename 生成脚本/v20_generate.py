"""V20 full-package generator.

Authoritative source for V20 = the 93 model animation overlays currently installed
in the client.  The V19.63 full package remains the cloth/game baseline; this
script replaces only the model animation overlays and adds a V20 build record.

Usage:
  python v20_generate.py            # extract + build + verify
  python v20_generate.py --extract  # extract only
"""
import argparse, hashlib, json, os, shutil, sys, time, zipfile
from pathlib import Path

BASE = Path(r"E:\YSM-v19.63-full\终末地角色-YSM完整交付v19.63-全量含93个模型-20261130.zip")
CLIENT = Path(r"D:\USTBL\.minecraft\versions\测试")
OUT_DIR = Path(r"D:\GD656MAPEDDIT\output\v20-full")
VERSION = "v20.0"
ARCHIVE = f"终末地角色-YSM完整交付{VERSION}-全量含93个模型-20261201.zip"
STAMP = "20261201"
REQUIRED = [
    "swing:sword", "swing:axe", "swing:pickaxe", "swing:shovel", "parallel6",
    "stage:sword_1", "stage:sword_2", "stage:sword_4",
    "stage:held_air_up", "stage:held_air_fall",
    "stage:plain_jump_body", "stage:plain_jump_arms",
    "stage:jump_arms", "stage:fall_arms", "climb", "climbing",
]
JUMP_FALL = ["stage:plain_jump_body", "stage:plain_jump_arms", "stage:jump_arms", "stage:fall_arms"]

def md5_file(p):
    h = hashlib.md5()
    with open(p, "rb") as f:
        for b in iter(lambda: f.read(1024 * 1024), b""):
            h.update(b)
    return h.hexdigest()

def sha256_file(p):
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for b in iter(lambda: f.read(8 * 1024 * 1024), b""):
            h.update(b)
    return h.hexdigest()

def collect():
    models_root = CLIENT / "ysm" / "models"
    overlays = []
    manifest = {}
    if not models_root.is_dir():
        raise SystemExit(f"missing client models: {models_root}")
    for mdir in sorted(models_root.iterdir()):
        if not mdir.is_dir():
            continue
        adir = mdir / "animations"
        if not adir.is_dir():
            continue
        files = sorted(adir.glob("*.json"))
        if not files:
            continue
        main = adir / "main.animation.json"
        if not main.exists():
            continue
        data = json.loads(main.read_text("utf8"))
        anims = data.get("animations", {})
        missing = [k for k in REQUIRED if k not in anims]
        if missing:
            raise SystemExit(f"{mdir.name}: missing clips {missing}")
        for f in files:
            rel = f.relative_to(CLIENT).as_posix()
            overlays.append((f, rel))
        jump_hashes = {}
        for clip in JUMP_FALL:
            raw = json.dumps(anims[clip], ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()
            jump_hashes[clip] = hashlib.md5(raw).hexdigest()
        manifest[mdir.name] = {
            "actions": len(anims),
            "bytes": main.stat().st_size,
            "md5": md5_file(main),
            "required_missing": missing,
            "jump_fall_hashes": jump_hashes,
        }
    if len(manifest) != 93:
        raise SystemExit(f"expected 93 models with overlays, got {len(manifest)}")
    return overlays, manifest

def add_file(z, src, arc):
    info = zipfile.ZipInfo(arc)
    info.compress_type = zipfile.ZIP_DEFLATED
    info.external_attr = 0o644 << 16
    with open(src, "rb") as fi, z.open(info, "w") as fo:
        shutil.copyfileobj(fi, fo, 8 * 1024 * 1024)

def build(overlays, manifest):
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    out = OUT_DIR / ARCHIVE
    if out.exists():
        out.unlink()
    replace = {rel for _, rel in overlays}
    # The client's current YSM jar is authoritative for V20 runtime.
    client_jar = CLIENT / "mods" / "ysm-3.0-dev-forge+mc1.20.1-pelica-motion.jar"
    jar_rel = "mods/ysm-3.0-dev-forge+mc1.20.1-pelica-motion.jar"
    replace.add(jar_rel)
    count = 0
    start = time.time()
    with zipfile.ZipFile(BASE) as src, zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED,
                                                       allowZip64=True, compresslevel=3) as dst:
        for info in src.infolist():
            n = info.filename
            if n in replace:
                continue
            if n.endswith("/"):
                dst.writestr(info, b"")
            else:
                with src.open(info) as fi, dst.open(info, "w") as fo:
                    shutil.copyfileobj(fi, fo, 8 * 1024 * 1024)
            count += 1
            if count % 500 == 0:
                print(f"copy {count} base entries {time.time()-start:.0f}s", flush=True)
        for p, rel in overlays:
            add_file(dst, p, rel)
        add_file(dst, client_jar, jar_rel)
        # Build metadata + generator source.
        meta = {
            "version": VERSION,
            "built": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
            "base": str(BASE),
            "client": str(CLIENT),
            "models": len(manifest),
            "overlays": len(overlays),
            "jar_md5": md5_file(client_jar),
            "required_clips": REQUIRED,
            "jump_fall_clips": JUMP_FALL,
            "jump_fall_verified_models": len(manifest),
            "action_manifest": manifest,
        }
        for name, text in [
            ("V20-构建信息.json", json.dumps(meta, ensure_ascii=False, indent=2)),
            ("V20-README.md", V20_README),
        ]:
            info = zipfile.ZipInfo(name); info.compress_type = zipfile.ZIP_DEFLATED
            dst.writestr(info, text.encode("utf8"))
        add_file(dst, Path(__file__), "生成脚本/v20_generate.py")
    print("built", out, out.stat().st_size, "entries", end=" ", flush=True)
    with zipfile.ZipFile(out) as z:
        bad = z.testzip()
        n = len(z.namelist())
    if bad:
        raise SystemExit(f"zip CRC failure: {bad}")
    print(n, "crc=ok", flush=True)
    sha = sha256_file(out); md5 = md5_file(out)
    (OUT_DIR / (ARCHIVE + ".sha256")).write_text(f"{sha}  {ARCHIVE}\n", encoding="utf8")
    receipt = {
        "archive": ARCHIVE, "version": VERSION, "bytes": out.stat().st_size,
        "sha256": sha, "md5": md5, "entries": n, "models": len(manifest),
        "overlays": len(overlays), "jar_md5": md5_file(client_jar),
    }
    (OUT_DIR / "package-receipt.json").write_text(json.dumps(receipt, ensure_ascii=False, indent=2), encoding="utf8")
    print(json.dumps(receipt, ensure_ascii=False, indent=2), flush=True)
    return receipt

V20_README = """# YSM v20.0 全量包

本包以 v19.63 为布料/游戏基线，模型动作来自当前客户端中 93 个模型的 `animations/main.animation.json` 叠加动作。

- 93 个模型全部包含四段挥剑、工具挥击、匍匐/攀爬、持物腾空和空手起跳相关片段；
- 93 个模型的空手起跳、腾空、下落片段与当前客户端中 Claude 修复版逐片段 JSON 一致，清单中 `jump_fall_hashes` 可复核；
- 模型网格、贴图、物理、NPR 资源沿用 v19.63 基线；
- YSM jar 使用当前客户端的 `ysm-3.0-dev-forge+mc1.20.1-pelica-motion.jar`；
- `V20-构建信息.json` 记录每个模型的动作数量和 MD5；
- `生成脚本/v20_generate.py` 可从当前客户端重新提取动作并重建本包。

注意：v20.0 的动作内容是当前客户端动作的自动化归档/再生成，不改变 v19.63 的模型资产。
"""

if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--extract", action="store_true")
    args = ap.parse_args()
    overlays, manifest = collect()
    print(f"collected {len(overlays)} animation files for {len(manifest)} models", flush=True)
    (OUT_DIR / "action-manifest.json").parent.mkdir(parents=True, exist_ok=True)
    (OUT_DIR / "action-manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf8")
    if not args.extract:
        build(overlays, manifest)
