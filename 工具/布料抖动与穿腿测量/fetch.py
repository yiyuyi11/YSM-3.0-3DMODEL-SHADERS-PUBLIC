"""fetch.py <folder> <dest dir>: the folder's model file (.pmx/.vrm/.pmd) and humanoid.json from the v20.1 full package
on R2, by byte range (one rclone cat per header and per member; never through the ~/r2 mount: its cache fills the
disk). Prints the model path."""
import os
import struct
import subprocess
import sys
import zlib

REMOTE = "r2:cloude/终末地角色-YSM完整交付v20.1-规则生成+织物-全量含93个模型-20261202.zip"
LISTING = os.path.expanduser("~/ysm/tools/pkg/listings/终末地角色-YSM完整交付v20.1-规则生成+织物-全量含93个模型-20261202.zip.tsv")


def cat(offset, count):
    return subprocess.run(["rclone", "cat", REMOTE, "--offset", str(offset), "--count", str(count)],
                          capture_output=True, check=True).stdout


def member(row):
    size, csize, _crc, method, offset, _flags, name = row
    head = cat(int(offset), 30 + 4096)
    assert head[:4] == b"PK\x03\x04", name
    n, e = struct.unpack("<HH", head[26:30])
    data = cat(int(offset) + 30 + n + e, int(csize))
    if method == "8":
        data = zlib.decompressobj(-15).decompress(data)
    assert len(data) == int(size), (name, len(data), size)
    return data


def rows(folder):
    out = []
    for line in open(LISTING, encoding="utf-8"):
        row = line.rstrip("\n").split("\t")
        p = row[6].split("/")
        if len(p) == 4 and p[0] == "ysm" and p[1] == "models" and p[2] == folder:
            out.append(row)
    return out


def fetch(folder, dest):
    os.makedirs(dest, exist_ok=True)
    model = None
    for row in rows(folder):
        base = row[6].split("/")[3]
        if base == "humanoid.json" or base.lower().endswith((".pmx", ".vrm", ".pmd")):
            path = os.path.join(dest, base)
            with open(path, "wb") as f:
                f.write(member(row))
            if base != "humanoid.json":
                model = path
    return model


if __name__ == "__main__":
    print(fetch(sys.argv[1], sys.argv[2]))
