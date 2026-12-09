"""ctable.py <a.mxc> [b.mxc]: chunk table of a YSM container (type, encoding, stored size, decode size, logical BLAKE3);
with two files, the chunks whose logical hash or stored bytes differ."""
import hashlib
import struct
import sys


def table(path):
    data = open(path, 'rb').read()
    assert data[:10] == b'\xef\xbb\xbfYSGP2\n\n', path
    end = data.index(b'\0', 10)
    p = end + 1
    hsize, major, minor, patch = struct.unpack_from('<HBHH', data, p)
    p += 7 + 13 + 32
    props, chunks, prop_size, table_size = struct.unpack_from('<HHII', data, p)
    p += 12
    p += prop_size
    out = []
    for _ in range(chunks):
        n = data[p]; ctype = data[p + 1:p + 1 + n].decode(); p += 1 + n
        n = data[p]; enc = data[p + 1:p + 1 + n].decode(); p += 1 + n
        size, dsize, flags, align = struct.unpack_from('<IIIB', data, p); p += 13
        h = data[p:p + 32].hex(); p += 32
        out.append([ctype, enc, size, dsize, flags, align, h])
    # payloads follow the table: verification payload then chunks, each aligned (alignment unknown here: locate by
    # scanning is not needed for logical comparisons)
    return out, data


def main():
    a, da = table(sys.argv[1])
    if len(sys.argv) == 2:
        for c in a:
            print(f'{c[0]:28s} {c[1]:8s} {c[2]:10d} {c[3]:10d} {c[6][:16]}')
        return
    b, db = table(sys.argv[2])
    names = {c[0]: c for c in b}
    for c in a:
        d = names.get(c[0])
        if d is None:
            print('only in a:', c[0]); continue
        if c[6] != d[6] or c[2] != d[2] or c[1] != d[1]:
            print(f'DIFF {c[0]:24s} a: {c[1]} {c[2]} {c[3]} {c[6][:16]}  b: {d[1]} {d[2]} {d[3]} {d[6][:16]}')
    for c in b:
        if c[0] not in {x[0] for x in a}:
            print('only in b:', c[0])
    print('chunks', len(a), len(b))


main()
