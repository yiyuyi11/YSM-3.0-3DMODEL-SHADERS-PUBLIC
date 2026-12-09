import json, hashlib
def canon(v, out):
    if isinstance(v, dict):
        out.append('{')
        for i, k in enumerate(sorted(v)):
            if i: out.append(',')
            out.append(json.dumps(k, ensure_ascii=False).replace('\\/', '/') if False else '"' + k.replace('\\','\\\\').replace('"','\\"') + '"')
            out.append(':'); canon(v[k], out)
        out.append('}')
    elif isinstance(v, list):
        out.append('[')
        for i, x in enumerate(v):
            if i: out.append(',')
            canon(x, out)
        out.append(']')
    elif v is None: out.append('null')
    elif isinstance(v, bool): out.append('true' if v else 'false')
    elif isinstance(v, (int, float)): out.append('%.6f' % v)
    else:
        s = ''.join(('\\' + c) if c in '"\\' else ('\\u%04x' % ord(c) if ord(c) < 0x20 else c) for c in v)
        out.append('"' + s + '"')
def h(v):
    out = []; canon(v, out)
    return hashlib.sha256(''.join(out).encode('utf-8')).hexdigest()
