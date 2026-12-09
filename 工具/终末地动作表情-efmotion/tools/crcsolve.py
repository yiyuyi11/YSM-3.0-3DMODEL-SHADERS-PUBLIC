import zlib, collections
def affine(n):
    """f(c) = crc32(bytes of length n, c): returns columns of the linear part for zero bytes (A depends only on n)."""
    z = bytes(n)
    b0 = zlib.crc32(z, 0)
    cols = [zlib.crc32(z, 1 << i) ^ b0 for i in range(32)]
    return cols
def inv_matrix(cols):
    # rows representation: solve A c = y; build augmented Gaussian elimination once -> inverse
    # A as list of 32 column ints; build matrix M[r][c] bit
    import copy
    M = [[(cols[c] >> r) & 1 for c in range(32)] + [1 if r == k else 0 for k in range(32)] for r in range(32)]
    for c in range(32):
        p = next(r for r in range(c, 32) if M[r][c])
        M[c], M[p] = M[p], M[c]
        for r in range(32):
            if r != c and M[r][c]:
                M[r] = [x ^ y for x, y in zip(M[r], M[c])]
    inv_cols = []
    # inverse matrix rows r: M[r][32:]; we want function y -> c
    rows = [sum(bit << k for k, bit in enumerate(M[r][32:])) for r in range(32)]
    return rows
def solve(rows, y):
    c = 0
    for r in range(32):
        if bin(rows[r] & y).count('1') & 1:
            c |= 1 << r
    return c
_cache = {}
def prefix_crc(H, name):
    n = len(name)
    if n not in _cache:
        _cache[n] = inv_matrix(affine(n))
    b = zlib.crc32(name.encode(), 0)
    return solve(_cache[n], H ^ b)
