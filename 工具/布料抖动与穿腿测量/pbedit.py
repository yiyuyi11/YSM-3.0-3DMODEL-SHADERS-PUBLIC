"""pbedit.py <in.pb> <out.pb> <edit> [...]: wire-level edits of a GenGeoDump GeoModel's springs (field numbers from
geo_model.proto.h YLT_REFL order), for knock-out replays without a native build. Edits (joint/collider selectors are
bone-name regexes, matched with re.search):
  nocoll:<joint re>[:<collider bone re>]   drop colliders (all, or those on matching bones) from the chains of matching
                                           joints (a chain shared with other joints loses them for those too)
  set:<joint re>:<field>:<float>           a float field of matching joints (stiffness 4, drag 5, gravity_power 6,
                                           hit_radius 3, backstop_allowance 14, air_drag 20, body_carry 21)
  iset:<joint re>:<field>:<int>            an integer field of matching joints (limit 9, cloth_layer 18)
  group:<joint re>:<n>                     cloth_group n (0 takes the joint out of the island unless above is in)
  nolinks / nopairs                        drop every lateral link / cloth pair
  damping:<n>                              cloth_damping
Prints what changed."""
import re
import struct
import sys

sys.path.insert(0, "/home/user/ysm/handoff/hemfix")
import pbread  # noqa: E402


def varint(n):
    out = bytearray()
    while True:
        b = n & 0x7F
        n >>= 7
        if n:
            out.append(b | 0x80)
        else:
            out.append(b)
            return bytes(out)


def encode(fields):
    out = bytearray()
    for field, wire, value in fields:
        out += varint(field << 3 | wire)
        if wire == 0:
            out += varint(value)
        elif wire == 2:
            out += varint(len(value)) + bytes(value)
        else:
            out += bytes(value)
    return bytes(out)


def get_name(bone_msg):
    for f, w, v in pbread.fields(bone_msg):
        if f == 1:
            return bytes(v).decode('utf-8')
    return ''


def main():
    src, dst, *edits = sys.argv[1:]
    top = pbread.fields(memoryview(open(src, 'rb').read()))
    names = [get_name(v) for f, w, v in top if f == 1]
    out_top = []
    for f, w, v in top:
        if f != 5:
            out_top.append((f, w, v))
            continue
        sp = pbread.fields(v)
        joints = [pbread.fields(x) for ff, ww, x in sp if ff == 1]
        colliders = [pbread.fields(x) for ff, ww, x in sp if ff == 2]
        chains = [pbread.fields(x) for ff, ww, x in sp if ff == 3]
        joint_bone = [next((val for a, b, val in j if a == 1), 0) for j in joints]
        joint_chain = [next((val for a, b, val in j if a == 8), 0) for j in joints]
        coll_bone = [next((val for a, b, val in c if a == 1), 0) for c in colliders]
        drop_fields = set()
        for edit in edits:
            parts = edit.split(':')
            kind = parts[0]
            if kind in ('nolinks', 'nopairs'):
                drop_fields.add(8 if kind == 'nolinks' else 17)
                print(kind)
                continue
            if kind == 'damping':
                sp = [x for x in sp if x[0] != 18] + [(18, 0, int(parts[1]))]
                print('cloth_damping', parts[1])
                continue
            jre = re.compile(parts[1])
            hit = [i for i, b in enumerate(joint_bone) if jre.search(names[b])]
            if kind == 'nocoll':
                cre = re.compile(parts[2]) if len(parts) > 2 else None
                for ch in sorted(set(joint_chain[i] for i in hit)):
                    msg = chains[ch]
                    ids = [int(x) for x in pbread.ints([(w2, v2) for a, w2, v2 in msg if a == 1])]
                    keep = [c for c in ids if cre is not None and not cre.search(names[coll_bone[c]])]
                    print('chain', ch, 'colliders', len(ids), '->', len(keep), 'dropped',
                          sorted(set(names[coll_bone[c]] for c in ids if c not in keep)))
                    rest = [x for x in msg if x[0] != 1]
                    chains[ch] = ([(1, 2, b''.join(varint(c) for c in keep))] if keep else []) + rest
            elif kind == 'nobackstop':
                for i in hit:
                    joints[i] = [x for x in joints[i] if x[0] not in (13, 14)]
                print('nobackstop', len(hit), 'joints')
            elif kind == 'group':
                for i in hit:
                    joints[i] = [x for x in joints[i] if x[0] != 17] + [(17, 0, int(parts[2]))]
                print('group', parts[2], len(hit), 'joints')
            elif kind == 'set':
                field = int(parts[2])
                for i in hit:
                    joints[i] = [x for x in joints[i] if x[0] != field] + [(field, 5, struct.pack('<f', float(parts[3])))]
                print('set field', field, '=', parts[3], len(hit), 'joints')
            elif kind == 'iset':
                field = int(parts[2])
                for i in hit:
                    joints[i] = [x for x in joints[i] if x[0] != field] + [(field, 0, int(parts[3]))]
                print('iset field', field, '=', parts[3], len(hit), 'joints')
            else:
                raise SystemExit('unknown edit ' + edit)
        new_sp = []
        ji = ci = hi = 0
        for ff, ww, x in sp:
            if ff in drop_fields:
                continue
            if ff == 1:
                new_sp.append((1, 2, encode(sorted(joints[ji], key=lambda t: t[0]))))
                ji += 1
            elif ff == 3:
                new_sp.append((3, 2, encode(chains[hi])))
                hi += 1
            else:
                new_sp.append((ff, ww, x))
        new_sp.sort(key=lambda t: t[0])
        out_top.append((5, 2, encode(new_sp)))
    open(dst, 'wb').write(encode(out_top))


if __name__ == '__main__':
    main()
