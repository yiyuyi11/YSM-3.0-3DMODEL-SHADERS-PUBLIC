"""Seat contact (lowest pelvis/upper-thigh vertex, independent Python FK) of the fixed rule clips vs before."""
import json, sys
sys.path.insert(0, '/tmp/efl/tools')
from fk import Model
from seat import DEFAULT
from seat2 import contact

def numeric(clip):
    c = json.loads(json.dumps(clip))
    def z(o):
        if isinstance(o, dict):
            for k, v in o.items():
                if isinstance(v, str): o[k] = 0
                else: z(v)
        elif isinstance(o, list):
            for i, v in enumerate(o):
                if isinstance(v, str): o[i] = 0
                else: z(v)
    z(c.get('bones', {}))
    return c

def lowest(m, clip):
    length = clip.get('animation_length', 0) or 0
    if not length:
        return contact(m, numeric(clip), (0.4, 0.25))
    # sample loop times by taking key 0 values only (contact() uses first keys); good enough for near-static loops
    return contact(m, numeric(clip), (0.4, 0.25))

rows = []
for n in sys.argv[1:]:
    m = Model(f'/tmp/efl/fp-{n}')
    before = json.load(open(f'/tmp/efl/fr-{n}/rules_v20.json'))['animations']
    after = json.load(open(f'/tmp/efl/fr-{n}/rules.json'))['animations']
    out = {}
    for k, b4 in [('boat', DEFAULT['boat']), ('ride', DEFAULT['ride']), ('ride_pig', DEFAULT['ride_pig']),
                  ('stage:seat_low_loop', before.get('stage:seat_low_loop')),
                  ('stage:seat_medium_loop', before.get('stage:seat_medium_loop')),
                  ('stage:seat_high_loop', before.get('stage:seat_high_loop'))]:
        if b4 is None or k not in after:
            continue
        out[k] = (lowest(m, b4) - 0.6, lowest(m, after[k]) - 0.6)
    print(n, ' '.join(f'{k.replace("stage:seat_","seat_").replace("_loop","")}: {a:+.3f}->{b:+.3f}' for k, (a, b) in out.items()))
