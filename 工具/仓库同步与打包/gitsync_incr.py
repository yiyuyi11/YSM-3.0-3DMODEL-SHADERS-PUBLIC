#!/usr/bin/env python3
"""Incremental sync of the private repo's main: source dirs advanced by a local repo's commit range, and replaced mods.

gitsync_incr.py <spec.json> [--push]
spec: {"base": "<main sha>",
       "dirs": [["<repo dir prefix>/", "<local repo>", "<old rev>", "<new rev>"], ...],
       "mods": {"mods/<repo name>": "/local/file", ...}, "drop": ["mods/<old>", ...],
       "message": "..."}
Each dir's old rev must equal what main holds (checked on one file per dir by blob sha). Only files the range changes
are written; everything else keeps main's blobs (the user's own commits stay). LFS paths (gitsync.LFS) get pointers.
Uses gitsync.py's repo (GITSYNC_DIR), git helper and LFS upload with read-back.
"""
import json
import os
import subprocess
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import gitsync as g  # noqa: E402


def local(repo, *args):
    return subprocess.run(["git", "-C", repo, *args], capture_output=True, check=True).stdout


def main():
    spec = json.load(open(sys.argv[1], encoding="utf-8"))
    push = "--push" in sys.argv
    base = spec["base"]
    index = os.path.join(g.REPO, "incr.index")
    env = dict(g.ENV, GIT_INDEX_FILE=index)
    g.git("read-tree", base, env=env)
    updates, removes, written = [], [], 0
    for prefix, repo, old, new in spec["dirs"]:
        raw = local(repo, "diff", "--name-status", "--no-renames", "-z", old, new).split(b"\0")
        changes = [(raw[i].decode(), raw[i + 1].decode()) for i in range(0, len(raw) - 1, 2)]
        for status, path in changes:
            if status == "D":
                removes.append(prefix + path)
                continue
            data = local(repo, "cat-file", "blob", f"{new}:{path}")
            mode = "100755" if local(repo, "ls-tree", new, "--", path).split(b" ")[0] == b"100755" else "100644"
            sha = g.git("hash-object", "-w", "--stdin", data=data).decode().strip()
            updates.append((mode, sha, prefix + path))
            written += len(data)
        print(f"{prefix}: {len(changes)} changes {old}..{new}")
    for path, file in spec.get("mods", {}).items():
        data = open(file, "rb").read()
        if path in g.LFS:
            data = g.lfs_pointer(data) if push else b"(lfs pointer)"
        sha = g.git("hash-object", "-w", "--stdin", data=data).decode().strip()
        updates.append(("100644", sha, path))
        written += len(data)
    removes += spec.get("drop", [])
    info = b"".join(f"0 {'0' * 40}\t{path}".encode() + b"\0" for path in removes)
    info += b"".join(f"{mode} {sha}\t{path}".encode() + b"\0" for mode, sha, path in updates)
    g.git("update-index", "-z", "--index-info", data=info, env=env)
    tree = g.git("write-tree", "--missing-ok", env=env).decode().strip()
    print(f"{len(updates)} written ({written / 1e6:.1f} MB), {len(removes)} removed, tree {tree}")
    os.remove(index)
    if not push:
        return
    commit = g.git("commit-tree", tree, "-p", base, "-m", spec["message"]).decode().strip()
    g.git("push", "--no-thin", g.URL, f"{commit}:refs/heads/{g.BRANCH}")
    print("pushed", commit)


if __name__ == "__main__":
    main()
