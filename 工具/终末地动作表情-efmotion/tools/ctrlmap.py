"""Clip path hash -> controller name for Endfield face clips: hash = crc32(prefix_g + name), one prefix per group,
the groups found by a greedy cover of a full controller clip (prefix CRC states, not strings)."""
import sys, json, collections
sys.path.insert(0, '/tmp/efm')
from crcsolve import prefix_crc
import zlib

def families(names, hashes, min_size=2):
    fam = collections.defaultdict(list)
    for h in hashes:
        for n in names:
            fam[prefix_crc(h, n)].append((h, n))
    unexpl, used, chosen = set(hashes), set(), []
    while unexpl:
        best = None
        for f, lst in fam.items():
            good = [(h, n) for h, n in lst if h in unexpl and n not in used]
            if best is None or len(good) > len(best[1]):
                best = (f, good)
        f, good = best
        if len(good) < min_size:
            break
        chosen.append(f)
        for h, n in good:
            unexpl.discard(h); used.add(n)
    return chosen

def mapping(names, prefixes):
    """hash -> name for every name under every family prefix (crc32 continuation)."""
    out = {}
    for p in prefixes:
        for n in names:
            out[zlib.crc32(n.encode(), p)] = n
    return out
