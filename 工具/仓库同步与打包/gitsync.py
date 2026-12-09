#!/usr/bin/env python3
"""Syncs the private GitHub repo's main to a full package, from the build_pkg.py spec's local inputs (no package copy).

gitsync.py <spec.json> <base listing.tsv> [--push]

Three-way: base = the package main was last synced to (its listing: TSV with size in column 1, CRC32 hex in column 3
and the name in the last column, as build_pkg.py writes it), new = base + the spec's changes. Only the entries the
spec writes (mods, add, git archives) whose content differs from the base package's entry are written; every other
path keeps the repo's blob, so the repo's own curation stays (jar name, removed notes, LF-normalized scripts). Base
entries the spec drops and does not write again are deleted. Paths only the repo has are never touched.

Repo conventions: PATH_MAP (the YSM jar's name in the repo) stored in Git LFS (uploaded via the LFS batch API and
read back by sha256 before the commit), EXCLUDE (files the repo removed on purpose), TEXT_RENAMES on README.md and
文档/*.md, README_NOTE, text files CRLF -> LF as the repo's `* text=auto eol=lf`.
Git: blob-less bare clone, GIT_NO_LAZY_FETCH=1 (old blobs are never downloaded), hash-object -w for the new blobs,
read-tree / update-index / write-tree --missing-ok, commit-tree (author pelica), push --no-thin.
Without --push it prints the plan and the size of the blobs it would write, and writes nothing.
Run it under ~/ysm/bin/heavy.sh (HEAVY_MEM=1500M).
"""
import hashlib
import io
import json
import os
import shutil
import subprocess
import sys
import tarfile
import urllib.request
import zlib

URL = "git@github-ustb:USTB-SkyCode/YSM-3.0-3DMODEL-SHADERS.git"
LFS_REPO = "USTB-SkyCode/YSM-3.0-3DMODEL-SHADERS.git"
BRANCH = "main"
REPO = os.environ.get("GITSYNC_DIR", "/tmp/gitsync/repo.git")
MESSAGE = os.environ.get("GITSYNC_MESSAGE", "")
JAR = "YSM-3.0-3DMODEL-1.20.1-Forge.jar"
PATH_MAP = {"mods/ysm-3.0-dev-forge+mc1.20.1-pelica-motion.jar": "mods/" + JAR}
LFS = {"mods/" + JAR}
EXCLUDE = {"文档/Unity枪械动作资源调研.md"}
TEXT_RENAMES = ((b"ysm-3.0-dev-forge+mc1.20.1-pelica-motion.jar", JAR.encode()),
                (b"ysm-3.0-dev-forge+mc1.20.1.jar", JAR.encode()),
                (b"YSM-3.0-3D-1.20.1-Forge-47.4.29.jar", JAR.encode()))
README_NOTE = ("仓库里的 YSM jar（`mods/%s`）存在 Git LFS 里：克隆后执行 `git lfs pull` 取得完整 jar。" % JAR).encode()
BINARY = (".png", ".jpg", ".jpeg", ".gif", ".jar", ".vrm", ".glb", ".bin", ".gz", ".class", ".zip", ".mesh", ".pyc",
          ".pmx", ".pmd", ".tga", ".bmp", ".dds", ".ogg", ".pb", ".ysmpack", ".so", ".dll")
ENV = dict(os.environ, GIT_NO_LAZY_FETCH="1", GIT_AUTHOR_NAME="pelica", GIT_AUTHOR_EMAIL="pelica@local",
           GIT_COMMITTER_NAME="pelica", GIT_COMMITTER_EMAIL="pelica@local")
LFS_JSON = {"Accept": "application/vnd.git-lfs+json", "Content-Type": "application/vnd.git-lfs+json"}


def git(*args, data=None, env=ENV):
    return subprocess.run(["git", *args], cwd=REPO, input=data, capture_output=True, check=True, env=env).stdout


def package_entries(spec):
    """(name, bytes) of every entry build_pkg.py writes from local files, in its order."""
    for name, path in list(spec.get("mods", {}).items()) + list(spec.get("add", {}).items()):
        with open(path, "rb") as f:
            yield name, f.read()
    for prefix, (repo, rev) in spec.get("git", {}).items():
        tar = subprocess.run(["git", "-C", repo, "archive", "--format=tar", rev], capture_output=True,
                             check=True).stdout
        with tarfile.open(fileobj=io.BytesIO(tar)) as t:
            for m in t.getmembers():
                if m.isfile():
                    yield prefix + m.name, t.extractfile(m).read()


def listing(path):
    out = {}
    with open(path, encoding="utf-8") as f:
        for line in f:
            cols = line.rstrip("\n").split("\t")
            out[cols[-1]] = (int(cols[0]), cols[2].lower())
    return out


def repo_form(path, data):
    """The bytes the repo stores for a package file at its repo path."""
    if path == "README.md" or (path.startswith("文档/") and path.endswith(".md")):
        for old, new in TEXT_RENAMES:
            data = data.replace(old, new)
    if path == "README.md" and README_NOTE not in data:
        lines = data.split(b"\n")
        at = next(i for i, line in enumerate(lines) if line.strip() and not line.startswith(b"#"))
        lines[at + 1:at + 1] = [b"", README_NOTE]
        data = b"\n".join(lines)
    if not path.lower().endswith(BINARY) and b"\0" not in data[:8000]:
        data = data.replace(b"\r\n", b"\n")
    return data


def lfs_batch(operation, oid, size):
    auth = json.loads(subprocess.run(["ssh", "github-ustb", "git-lfs-authenticate", LFS_REPO, operation],
                                     capture_output=True, check=True).stdout)
    body = json.dumps({"operation": operation, "transfers": ["basic"], "hash_algo": "sha256",
                       "objects": [{"oid": oid, "size": size}]}).encode()
    request = urllib.request.Request(auth["href"].rstrip("/") + "/objects/batch", data=body, method="POST",
                                     headers={**auth.get("header", {}), **LFS_JSON})
    with urllib.request.urlopen(request, timeout=120) as r:
        obj = json.loads(r.read())["objects"][0]
    if "error" in obj:
        raise SystemExit(f"LFS {operation} {oid}: {obj['error']}")
    return obj


def lfs_pointer(data):
    """Uploads data to the repo's LFS store unless it is there, reads it back (sha256, size), returns the pointer."""
    oid, size = hashlib.sha256(data).hexdigest(), len(data)
    actions = lfs_batch("upload", oid, size).get("actions", {})
    if "upload" in actions:
        a = actions["upload"]
        urllib.request.urlopen(urllib.request.Request(
            a["href"], data=data, method="PUT",
            headers={**a.get("header", {}), "Content-Type": "application/octet-stream"}), timeout=3600).read()
        if "verify" in actions:
            v = actions["verify"]
            urllib.request.urlopen(urllib.request.Request(
                v["href"], data=json.dumps({"oid": oid, "size": size}).encode(), method="POST",
                headers={**v.get("header", {}), **LFS_JSON}), timeout=120).read()
    a = lfs_batch("download", oid, size)["actions"]["download"]
    digest, n = hashlib.sha256(), 0
    with urllib.request.urlopen(urllib.request.Request(a["href"], headers=a.get("header", {})), timeout=3600) as r:
        while chunk := r.read(1 << 20):
            digest.update(chunk)
            n += len(chunk)
    if digest.hexdigest() != oid or n != size:
        raise SystemExit(f"LFS read-back of {oid} gave {digest.hexdigest()} / {n} B")
    print(f"LFS {oid} {size} B: {'uploaded' if 'upload' in actions else 'already stored'}, read back OK")
    return f"version https://git-lfs.github.com/spec/v1\noid sha256:{oid}\nsize {size}\n".encode()


def blob_sha(data):
    return hashlib.sha1(b"blob %d\0" % len(data) + data).hexdigest()


def main():
    spec = json.load(open(sys.argv[1], encoding="utf-8"))
    base = listing(sys.argv[2])
    push = "--push" in sys.argv[3:]
    if not os.path.isdir(REPO):
        os.makedirs(os.path.dirname(REPO), exist_ok=True)
        subprocess.run(["git", "clone", "--bare", "--filter=blob:none", URL, REPO], check=True, env=ENV)
    else:
        git("fetch", "--filter=blob:none", "origin", f"+refs/heads/{BRANCH}:refs/heads/{BRANCH}")
    parent = git("rev-parse", BRANCH).decode().strip()
    tree = {}
    for item in git("ls-tree", "-r", "-z", BRANCH).split(b"\0"):
        if item:
            meta, path = item.split(b"\t", 1)
            tree[path.decode()] = meta.split()[2].decode()

    drop = tuple(spec.get("drop_prefixes", [])) + tuple(spec.get("git", {}).keys())
    written, updates, blobs, unchanged = set(), {}, {}, 0
    for name, data in package_entries(spec):
        assert name not in written, "duplicate entry " + name
        written.add(name)
        if base.get(name) == (len(data), "%08x" % zlib.crc32(data)):
            unchanged += 1  # same as the base package: the repo's blob (and its curation) stays
            continue
        path = PATH_MAP.get(name, name)
        if path in EXCLUDE:
            continue
        data = repo_form(path, data)
        if path in LFS:
            data = lfs_pointer(data) if push else b"(lfs pointer)"
        sha = blob_sha(data)
        if tree.get(path) != sha:
            updates[path] = sha
            blobs[sha] = data
    deletions = sorted(p for p in (PATH_MAP.get(n, n) for n in base if n.startswith(drop) and n not in written)
                       if p in tree and p not in updates)
    size = sum(map(len, blobs.values()))
    added = sum(p not in tree for p in updates)
    print(json.dumps({"parent": parent, "package_entries_written": len(written), "same_as_base": unchanged,
                      "added": added, "modified": len(updates) - added, "deleted": len(deletions),
                      "new_blob_bytes": size}, ensure_ascii=False))
    for p in sorted(updates):
        print(("A " if p not in tree else "M ") + p)
    for p in deletions:
        print("D " + p)
    if not push:
        return
    free = shutil.disk_usage(REPO).free
    if size > free - (64 << 20):
        raise SystemExit(f"{size} B of new blobs do not fit in {free} B free")
    for sha, data in blobs.items():
        assert git("hash-object", "-w", "--stdin", data=data).decode().strip() == sha
    index = os.path.join(REPO, "gitsync.index")
    env = dict(ENV, GIT_INDEX_FILE=index)
    git("read-tree", BRANCH, env=env)
    info = b"".join(b"100644 %s\t%s\0" % (sha.encode(), p.encode()) for p, sha in sorted(updates.items()))
    info += b"".join(b"0 %s\t%s\0" % (b"0" * 40, p.encode()) for p in deletions)
    git("update-index", "-z", "--index-info", data=info, env=env)
    new_tree = git("write-tree", "--missing-ok", env=env).decode().strip()
    os.remove(index)
    commit = git("commit-tree", new_tree, "-p", parent, "-m", MESSAGE or "Sync full package").decode().strip()
    remote = git("ls-remote", "origin", f"refs/heads/{BRANCH}").decode().split()[0]
    if remote != parent:
        raise SystemExit(f"remote {BRANCH} moved to {remote} (expected {parent}); nothing pushed")
    git("update-ref", f"refs/heads/{BRANCH}", commit, parent)
    git("push", "--no-thin", "origin", f"{commit}:refs/heads/{BRANCH}")
    files = len([x for x in git("ls-tree", "-r", "-z", "--name-only", commit).split(b"\0") if x])
    print(json.dumps({"commit": commit, "tree": new_tree, "files": files}))


if __name__ == "__main__":
    main()
