"""cextract.py <file.mxc> <chunk> <out>: the stored payload of one chunk (zstd ones decompressed by the zstd CLI)."""
import subprocess, sys
sys.argv, args = sys.argv[:2], sys.argv[1:]
import importlib.util
spec = importlib.util.spec_from_file_location('ct', '/tmp/lt/ctable.py')
src = open('/tmp/lt/ctable.py').read().replace('\nmain()\n', '\n')
ns = {}
exec(compile(src, 'ctable', 'exec'), ns)
rows, data = ns['table'](args[0])
# end of the chunk table: re-walk to find it
end = data.index(b'\0', 10) + 1 + 64
import struct
props, chunks, prop_size, table_size = struct.unpack_from('<HHII', data, end - 12)
pos = end + prop_size + table_size + 34
for r in rows[1:]:
    magic = b'RIFF' if r[1] == 'WEBP' else b'\x28\xb5\x2f\xfd' if r[1] == 'zstd' else None
    while data[pos] == 0 and (magic is None or data[pos:pos + 4] != magic):
        pos += 1
    if r[0] == args[1]:
        payload = data[pos:pos + r[2]]
        if r[1] == 'zstd':
            payload = subprocess.run(['zstd', '-d', '-c'], input=payload, capture_output=True, check=True).stdout
        open(args[2], 'wb').write(payload)
        print(r[0], len(payload))
        break
    pos += r[2]
