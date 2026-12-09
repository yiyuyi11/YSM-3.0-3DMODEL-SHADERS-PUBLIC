#!/usr/bin/env python3
"""Builds a full package from the previous one on R2 and streams it back to R2 (no local copy).

build_pkg.py spec.json
spec: {
  "base": "r2:cloude/<old>.zip", "base_size": N, "out": "r2:cloude/<new>.zip",
  "date": [2026, 12, 2, 0, 0, 0],                                 # timestamp of the entries written from local files
  "mods": {"mods/<name>.jar": "/local/path.jar", ...},          # replaces mods/ entries of the same kind
  "drop_prefixes": ["mods/ysm-3.0", ...],                         # base entries left out
  "add": {"<zip path>": "/local/file", ...},                      # extra or replacing files (docs, README.md, ...)
  "git": {"<zip dir>/": ["<repo>", "<rev>"], ...},                # git archive snapshots replacing that dir
  "humanoid": {"set": {...}, "folders": null | [names]}           # keys set in ysm/models/*/humanoid.json (null removes)
}
Prints the streamed size and md5 and writes the new zip's listing (size, compressed size, CRC, method, offset, flags,
name) to listings/<zip name>.tsv beside this script: gitsync.py's base listing for the next repo sync.
"""
import hashlib
import io
import json
import os
import subprocess
import sys
import tarfile
import zipfile

STORED = (".png", ".jpg", ".jpeg", ".zip", ".jar", ".ogg", ".gz", ".tga", ".bmp", ".dds", ".pb", ".ysmpack")


class Range(io.RawIOBase):
    def __init__(self, remote, size):
        self.remote, self.size, self.pos = remote, size, 0

    def readable(self):
        return True

    def seekable(self):
        return True

    def tell(self):
        return self.pos

    def seek(self, off, whence=0):
        self.pos = off if whence == 0 else self.pos + off if whence == 1 else self.size + off
        return self.pos

    def readinto(self, b):
        n = min(len(b), self.size - self.pos)
        if n <= 0:
            return 0
        d = subprocess.run(["rclone", "cat", "--offset", str(self.pos), "--count", str(n), self.remote],
                           capture_output=True, check=True).stdout
        b[:len(d)] = d
        self.pos += len(d)
        return len(d)


class Sink(io.RawIOBase):
    """Unseekable writer into `rclone rcat`, counting and hashing the bytes."""

    def __init__(self, proc):
        self.proc, self.n, self.md5 = proc, 0, hashlib.md5()

    def writable(self):
        return True

    def write(self, b):
        self.proc.stdin.write(b)
        self.md5.update(b)
        self.n += len(b)
        return len(b)


def compress_of(name):
    return zipfile.ZIP_STORED if name.lower().endswith(STORED) else zipfile.ZIP_DEFLATED


def put(out, name, data, date):
    info = zipfile.ZipInfo(name, date_time=date)
    info.compress_type = compress_of(name)
    info.external_attr = 0o644 << 16
    out.writestr(info, data)


def main():
    spec = json.load(open(sys.argv[1], encoding="utf-8"))
    date = tuple(spec.get("date", (2026, 11, 30, 0, 0, 0)))
    base = zipfile.ZipFile(io.BufferedReader(Range(spec["base"], spec["base_size"]), 1 << 25))
    proc = subprocess.Popen(["rclone", "rcat", spec["out"]], stdin=subprocess.PIPE)
    sink = Sink(proc)
    out = zipfile.ZipFile(sink, "w", allowZip64=True)
    drop = tuple(spec.get("drop_prefixes", [])) + tuple(spec.get("git", {}).keys())
    added = set(spec.get("add", {})) | set(spec.get("mods", {}))
    hum = spec.get("humanoid")
    patched = 0
    for info in base.infolist():
        name = info.filename
        if name.endswith("/") or name.startswith(drop) or name in added:
            continue
        data = base.read(info)
        parts = name.split("/")
        if hum and len(parts) == 4 and parts[0] == "ysm" and parts[1] == "models" and parts[3] == "humanoid.json" \
                and (hum.get("folders") is None or parts[2] in hum["folders"]):
            obj = json.loads(data)
            for k, v in hum["set"].items():
                if v is None:
                    obj.pop(k, None)
                else:
                    obj[k] = v
            data = (json.dumps(obj, ensure_ascii=False, indent=2) + "\n").encode("utf-8")
            patched += 1
        put(out, name, data, info.date_time)
    for name, path in list(spec.get("mods", {}).items()) + list(spec.get("add", {}).items()):
        put(out, name, open(path, "rb").read(), date)
    for prefix, (repo, rev) in spec.get("git", {}).items():
        tar = subprocess.run(["git", "-C", repo, "archive", "--format=tar", rev], capture_output=True,
                             check=True).stdout
        with tarfile.open(fileobj=io.BytesIO(tar)) as t:
            for m in t.getmembers():
                if m.isfile():
                    put(out, prefix + m.name, t.extractfile(m).read(), date)
    out.close()
    proc.stdin.close()
    if proc.wait() != 0:
        raise SystemExit("rclone rcat failed")
    listing = os.path.join(os.path.dirname(os.path.abspath(__file__)), "listings",
                           os.path.basename(spec["out"]) + ".tsv")
    os.makedirs(os.path.dirname(listing), exist_ok=True)
    with open(listing, "w", encoding="utf-8") as f:
        for i in out.infolist():
            f.write(f"{i.file_size}\t{i.compress_size}\t{i.CRC:08x}\t{i.compress_type}\t{i.header_offset}\t"
                    f"{i.flag_bits}\t{i.filename}\n")
    print(json.dumps({"bytes": sink.n, "md5": sink.md5.hexdigest(), "entries": len(out.infolist()),
                      "humanoid_patched": patched, "listing": listing}, ensure_ascii=False))


if __name__ == "__main__":
    main()
