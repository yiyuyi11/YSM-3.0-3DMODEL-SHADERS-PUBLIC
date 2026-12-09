"""modeldata.py <file.mxc> <out.modeldata.bin>: the container's player data blob (the largest zstd blob), decompressed."""
import subprocess, sys
src = open('/tmp/lt/ctable.py').read().replace('\nmain()\n', '\n')
ns = {}
exec(compile(src, 'ctable', 'exec'), ns)
rows, _ = ns['table'](sys.argv[1])
best = max((r for r in rows if r[0].startswith('blob-') and r[1] == 'zstd'), key=lambda r: r[3])
subprocess.run(['python3', '/tmp/lt/cextract.py', sys.argv[1], best[0], sys.argv[2]], check=True)
