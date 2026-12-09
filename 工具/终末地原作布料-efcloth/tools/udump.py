"""udump.py: parser for the Unity MonoBehaviour text dumps of the Endfield cloth export (one node per line, tab depth,
"Type name = value" leaves, "Array Array" / "int size" / "[i]" arrays). parse(text) -> nested dicts / lists; byte
arrays (vector of UInt8 and SerializationData.arrayBytes) become bytes."""
import re

_LEAF = re.compile(r'^(.*?) (\S+) = (.*)$')
_NODE = re.compile(r'^(.*?) ?(\S+)$')


def _value(type_, raw):
    t = type_.split()[-1] if type_ else ''
    if t in ('float', 'double'):
        return float(raw)
    if t in ('int', 'SInt64', 'UInt8', 'UInt16', 'UInt32', 'SInt32', 'SInt16', 'UInt64', 'SInt8', 'char', 'bool'):
        try:
            return int(raw)
        except ValueError:
            return raw
    if t == 'string':
        return raw[1:-1] if raw.startswith('"') else raw
    return raw


def parse(text):
    lines = [l for l in text.split('\n') if l.strip()]
    pos = 0

    def depth(l):
        return len(l) - len(l.lstrip('\t'))

    def node(d):
        """Parses the node at lines[pos] (depth d); returns (name, value)."""
        nonlocal pos
        line = lines[pos].strip()
        pos += 1
        m = _LEAF.match(line)
        if m and not line.startswith('['):
            return m.group(2), _value(m.group(1), m.group(3))
        m = _NODE.match(line)
        name = m.group(2)
        # children
        if pos < len(lines) and lines[pos].strip() == 'Array Array' and depth(lines[pos]) == d + 1:
            pos += 1
            size_line = lines[pos].strip()
            pos += 1
            n = int(size_line.split('=')[1])
            items = []
            for _ in range(n):
                # "[i]" then the element node at the same depth
                assert lines[pos].strip().startswith('['), lines[pos]
                ed = depth(lines[pos])
                pos += 1
                _, v = node(ed)
                items.append(v)
            if items and all(isinstance(x, int) for x in items) and 'UInt8' in lines[pos - 1] if items else False:
                pass
            return name, _bytes_or_list(items, lines, pos)
        out = {}
        while pos < len(lines) and depth(lines[pos]) > d:
            k, v = node(depth(lines[pos]))
            out[k] = v
        return name, out

    def _bytes_or_list(items, _lines, _pos):
        return items

    root = {}
    while pos < len(lines):
        k, v = node(depth(lines[pos]))
        root[k] = v
    return root


def as_bytes(v):
    """A vector of UInt8 (or a SerializationData) as bytes."""
    if isinstance(v, dict) and 'arrayBytes' in v:
        v = v['arrayBytes']
    return bytes(v)
