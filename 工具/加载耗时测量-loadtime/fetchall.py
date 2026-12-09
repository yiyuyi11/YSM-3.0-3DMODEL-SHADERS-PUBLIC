"""fetchall.py <folder> <dest dir>: every member of ysm/models/<folder>/ of the v20.1 package on R2 (byte ranges)."""
import os, struct, subprocess, sys, zlib
sys.path.insert(0, os.path.expanduser("~/ysm/handoff/clothjitter"))
import fetch

def main(folder, dest):
    n = 0
    for line in open(fetch.LISTING, encoding="utf-8"):
        row = line.rstrip("\n").split("\t")
        p = row[6].split("/")
        if len(p) >= 4 and p[0] == "ysm" and p[1] == "models" and p[2] == folder and not row[6].endswith("/"):
            path = os.path.join(dest, *p[3:])
            os.makedirs(os.path.dirname(path), exist_ok=True)
            with open(path, "wb") as f:
                f.write(fetch.member(row))
            n += 1
    print(n, "files")

main(sys.argv[1], sys.argv[2])
