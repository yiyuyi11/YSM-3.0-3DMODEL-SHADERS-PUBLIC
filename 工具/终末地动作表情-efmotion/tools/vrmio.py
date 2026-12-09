import json, struct, numpy as np
from scipy.spatial.transform import Rotation as R
def load_vrm(p):
    d = open(p, 'rb').read()
    l = struct.unpack('<I', d[12:16])[0]
    j = json.loads(d[20:20 + l])
    nodes = j['nodes']
    parent = {}
    for i, n in enumerate(nodes):
        for c in n.get('children', []): parent[c] = i
    out = {}
    for i, n in enumerate(nodes):
        out[n.get('name', '')] = dict(index=i, parent=nodes[parent[i]]['name'] if i in parent else None,
            t=np.array(n.get('translation', [0, 0, 0]), float), q=np.array(n.get('rotation', [0, 0, 0, 1]), float),
            s=np.array(n.get('scale', [1, 1, 1]), float))
    return out
def unity_euler_to_quat(e):
    """Unity Quaternion.Euler(x, y, z) (degrees): rotate z, then x, then y (q = qy * qx * qz)."""
    return R.from_euler('ZXY', [e[2], e[0], e[1]], degrees=True)  # intrinsic? check
