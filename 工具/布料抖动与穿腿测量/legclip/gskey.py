"""gskey.py <profiles dir> <dump>...: GarmentSurface keys as GarmentSurface.java computes them (springs without fields
4-7, 12; mesh fields 1, 4-6, raw encoded bytes in message order) for every profile and every given full GenGeoDump;
prints which profile belongs to which dump, validity checks, and the new index lines / renames (--apply: rename the
profile files in the profiles dir and rewrite its index.tsv; profiles without a model move to stale/)."""
import hashlib
import os
import shutil
import sys




def varint(buf, pos):
    result = shift = 0
    while True:
        b = buf[pos]
        pos += 1
        result |= (b & 0x7F) << shift
        if b < 0x80:
            return result, pos
        shift += 7


def raw_fields(buf):
    pos, end = 0, len(buf)
    while pos < end:
        start = pos
        key, pos = varint(buf, pos)
        wire = key & 7
        if wire == 0:
            _, pos = varint(buf, pos)
        elif wire == 1:
            pos += 8
        elif wire == 2:
            n, pos = varint(buf, pos)
            vstart = pos
            pos += n
            yield key >> 3, buf[start:pos], buf[vstart:pos]
            continue
        elif wire == 5:
            pos += 4
        else:
            raise ValueError(wire)
        yield key >> 3, buf[start:pos], None


def digest(buf, keep):
    md = hashlib.sha256()
    for field, raw, _ in raw_fields(buf):
        if keep(field):
            md.update(raw)
    return md.hexdigest()


def springs_key(springs):
    return digest(springs, lambda f: f not in (4, 5, 6, 7, 12))


def mesh_key(mesh):
    return digest(mesh, lambda f: f in (1, 4, 5, 6))


def message(buf, number):
    for field, _, value in raw_fields(buf):
        if field == number:
            return value
    return None


def floats_count(springs, number):
    n = 0
    for field, _, value in raw_fields(springs):
        if field == number:
            n += len(value) // 4 if value is not None else 1
    return n


def main():
    root = sys.argv[1]
    apply = "--apply" in sys.argv
    dumps = [a for a in sys.argv[2:] if a != "--apply"]
    profiles = {}
    for name in sorted(os.listdir(root)):
        if name.endswith(".pb"):
            data = open(os.path.join(root, name), "rb").read()
            profiles[name] = (springs_key(data), data)
    lines, renames = [], {}
    for path in dumps:
        buf = open(path, "rb").read()
        springs, mesh = message(buf, 5), message(buf, 4)
        sk, mk = springs_key(springs), mesh_key(mesh)
        vertices = len(message(mesh, 1)) // 12
        for name, (psk, data) in profiles.items():
            if psk != sk:
                continue
            push = floats_count(data, 5)
            body = sum(1 for f, _, _ in raw_fields(data) if f == 4)
            ok = push == vertices and body <= 32
            print(f"{os.path.basename(path)}: {name[:12]}.. push {push} vertices {vertices} body {body} "
                  f"{'OK' if ok else 'INVALID'} -> {sk[:12]}_{mk[:12]}")
            if ok:
                lines.append(f"{sk}\t{mk}")
                renames[name] = f"{sk}_{mk}.pb"
    stale = [n for n in profiles if n not in renames]
    print("stale (no current model):", [n[:12] for n in stale])
    if apply:
        os.makedirs(os.path.join(root, "stale"), exist_ok=True)
        for old, new in renames.items():
            os.rename(os.path.join(root, old), os.path.join(root, new))
        for n in stale:
            shutil.move(os.path.join(root, n), os.path.join(root, "stale", n))
        if os.path.exists(os.path.join(root, "index.tsv")):
            shutil.move(os.path.join(root, "index.tsv"), os.path.join(root, "stale", "index.tsv.v19.62"))
        open(os.path.join(root, "index.tsv"), "w").write("".join(l + "\n" for l in sorted(lines)))
        print("wrote", len(lines), "index lines")


if __name__ == "__main__":
    main()
