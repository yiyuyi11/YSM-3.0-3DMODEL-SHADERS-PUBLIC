# LoadTime harness (model first-load profiling)

Scripts for profiling a model's first conversion offline (no Minecraft) and endfield_npr's per-material map build.
`/tmp` is wiped on reboot: `./setup.sh` rebuilds the scratch in `/tmp/lt` from this folder (scripts, classpath,
`ysm_motion_defaults` from the r16 jar, a copy of native-merge's libysm.so, async-profiler 3.0, the four models).

## Conversion (YSM, ~/ysm/ysm-merge-hm)
- `jc.sh`: compiles the worktree's Java files changed since `BASE` (default e64d6a09, the commit `build/classes` was
  compiled from; check with `stat build/classes/java/main`) into `/tmp/lt/cls`, over `build/classes`.
- `prof.sh <tag> <none|cpu|wall> <class dir|-> <models...>`: one JVM under heavy.sh, the catalog's cold path
  (`ModelParser.compile` over the folder's `Directory`, `src/.../LoadTimeProfile.java`); prints wall, process CPU, GC
  and the container's SHA-256 (byte-identity check; `LTP_KEEP=1` keeps `/tmp/lt/run/out/<model>.mxc`, `REPEAT=n` for
  warm rounds). `cpu` uses async-profiler `ctimer` (perf events are off here), `wall` samples every thread.
- `stages.py <collapsed.txt> 5 [--children Class.method] [--top STAGE N]`: time per pipeline stage (leaf-first rules)
  per thread group, or the inclusive time of one frame's callees (e.g. `--children HumanoidImport.build`).
- `ctable.py a.mxc [b.mxc]`: chunk table / chunks that differ; `cextract.py file.mxc blob-N out`: one chunk
  decompressed; `modeldata.py file.mxc out.modeldata.bin`: the player data blob (for endfield_npr's tools).
- `src2/.../MolangStats.java`: Molang compiles of one conversion (calls vs distinct sources).
- Models: pelica and 小刻 from `~/ysm/refs/v20/pkg`, chen and 莉莉 fetched by `fetchall.py` (whole folder from the
  v20.1 package on R2, byte ranges).

## endfield_npr (~/ysm/npr/work-up)
- `npr-jc.sh [npr root]` (`OUT=` class dir): compiles the mod and CacheCheck against the YSM worktree classes.
- `npr-check.sh [--test] /abs/model.modeldata.bin...` (`NPRCLS=` class dir): CacheCheck, map build / miss / hit
  timings for RGBA8 and BC7, with LWJGL 3.3.1 natives from the gradle cache.

## Results (2026-12-05, this VM, cold JVM; containers byte-identical throughout)
| model | before | round 1 | round 2 |
|---|---|---|---|
| pelica VRM | 32.6 s | 19.7 s | 19.1 s |
| chen VRM | 35.5 s | 22.6 s | 20.6 s |
| 小刻 PMX 5 MB | 36.0 s | 22.6 s | 21.0 s |
| 莉莉 PMX 21 MB | 37.5 s | 24.7 s | 23.0 s |

Round 1 (ysm-merge-hm 1a9d4d3a): ConversionStages (texture encodes, BC7, mesh LOD, rule clips, classic held items,
gun draw solves in parallel), memoized Molang (pelica 353k compiles, 52k distinct), deterministic npr package ZIP.
Round 2 (7ffde285): held-item solves in parallel, animation JSON parsed once. Pending native (ClothFix):
`native-zstd-mt.patch` (Java side afa116e6): player data zstd 16 on 4 threads, CLI estimate 4.5 -> 1.8 s, same size.
endfield_npr 3e18df6: first load uploads the map layers as RGBA8 at once (pelica 679 -> 194 ms until upload), BC7
encoded behind and swapped in.
