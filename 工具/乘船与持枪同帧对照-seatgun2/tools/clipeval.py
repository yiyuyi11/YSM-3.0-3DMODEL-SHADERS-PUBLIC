"""SeatGun2: Bedrock clip channels (JSON with Molang) evaluated at a time, for the FK in fk.py.

channel(ch, t, env) -> [x, y, z] floats or None. env: Molang names -> values (ysm.head_pitch ...); unknown names 0.
Linear between keys (catmullrom keys taken linearly: enough for the near-constant holds compared here).
"""
import sys
sys.path.insert(0, '/home/user/ysm/tools/v20fix')
import molang

_cache = {}


def _num(x, ctx):
    if isinstance(x, (int, float)):
        return float(x)
    if isinstance(x, str):
        fn = _cache.get(x)
        if fn is None:
            fn = _cache[x] = molang.compile_expr(x)
        return float(fn(ctx))
    raise TypeError(x)


def _vec(v, ctx):
    if isinstance(v, dict):
        v = v.get('post', v.get('pre', v.get('vector')))
    if isinstance(v, (int, float, str)):
        v = [v, v, v]
    return [_num(x, ctx) for x in v]


def _pre(v, ctx):
    if isinstance(v, dict):
        v = v.get('pre', v.get('post', v.get('vector')))
    return _vec(v, ctx)


def channel(ch, t, env):
    if ch is None:
        return None
    ctx = molang.Ctx({}, env)
    if isinstance(ch, dict) and not any(k in ch for k in ('pre', 'post', 'vector')):
        keys = sorted(ch.items(), key=lambda kv: float(kv[0]))
        if t <= float(keys[0][0]):
            return _pre(keys[0][1], ctx)
        for (ta, va), (tb, vb) in zip(keys, keys[1:]):
            ta, tb = float(ta), float(tb)
            if ta <= t <= tb:
                a, b = _vec(va, ctx), _pre(vb, ctx)
                f = (t - ta) / max(tb - ta, 1e-9)
                return [x + (y - x) * f for x, y in zip(a, b)]
        return _vec(keys[-1][1], ctx)
    return _vec(ch, ctx)


def pose(clip, t, env):
    out = {}
    for bone, chans in clip.get('bones', {}).items():
        if not isinstance(chans, dict):
            continue
        out[bone] = (channel(chans.get('rotation'), t, env), channel(chans.get('position'), t, env))
    return out


def merge(base, over):
    """AnimationOverlay merge: over's channels replace base's bone by bone, channel by channel."""
    import copy
    out = copy.deepcopy(base)
    bones = out.setdefault('bones', {})
    for b, ch in over.get('bones', {}).items():
        t = bones.setdefault(b, {})
        for k in ('rotation', 'position', 'scale'):
            if k in ch:
                t[k] = ch[k]
    return out
