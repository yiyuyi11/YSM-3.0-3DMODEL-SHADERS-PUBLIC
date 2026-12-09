"""Minimal Unity YAML AnimationClip reader for legacy curves (position/euler/scale/float/rotation)."""
import re
def parse(text):
    lines = text.split('\n')
    out = {'name': None, 'curves': [], 'stop': None, 'start': None, 'loop': None}
    m = re.search(r'm_Name: (.*)', text); out['name'] = m.group(1).strip() if m else None
    m = re.search(r'm_StopTime: ([-\d.eE]+)', text); out['stop'] = float(m.group(1)) if m else None
    m = re.search(r'm_LoopTime: (\d)', text); out['loop'] = int(m.group(1)) if m else None
    sec = None; cur = None; key = None
    num = r'([-+\d.eE∞Infa]+)'
    def val(s):
        s = s.strip()
        if s in ('∞', 'Infinity'): return float('inf')
        if s in ('-∞', '-Infinity'): return float('-inf')
        return float(s)
    for ln in lines:
        s = ln.strip()
        m = re.match(r'^  (m_\w+Curves):', ln)
        if m:
            sec = m.group(1); continue
        if re.match(r'^  m_\w+:', ln) and not re.match(r'^  m_\w+Curves:', ln):
            sec = None
        if sec is None: continue
        if s.startswith('- curve:'):
            cur = {'sec': sec, 'keys': [], 'path': None, 'attribute': None}
            out['curves'].append(cur); key = None; continue
        if cur is None: continue
        if s.startswith('- serializedVersion: 3'):
            key = {}; cur['keys'].append(key); continue
        m = re.match(r'(time|value|inSlope|outSlope|inWeight|outWeight): (.*)', s)
        if m and key is not None:
            k, v = m.group(1), m.group(2)
            if v.startswith('{'):
                d = dict(re.findall(r'(\w): ([^,}]+)', v))
                key[k] = tuple(val(d[a]) for a in ('x','y','z','w') if a in d)
            else:
                key[k] = val(v)
            continue
        m = re.match(r'path: (.*)', s)
        if m: cur['path'] = m.group(1).strip(); continue
        m = re.match(r'attribute: (.*)', s)
        if m: cur['attribute'] = m.group(1).strip(); continue
    return out
