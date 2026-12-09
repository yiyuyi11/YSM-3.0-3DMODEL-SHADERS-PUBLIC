"""stages.py <collapsed.txt> [interval ms] [--threads] [--top STAGE N]: async-profiler collapsed stacks (threads option)
-> time per pipeline stage (leaf-first: the deepest frame matching a stage rule names the stage), per thread group."""
import re
import sys
from collections import defaultdict

P = r'com/elfmcys/ysm/format/parser/'
RULES = [
    ('refdata load (<clinit>)', r'parser/[A-Za-z$]+\.<clinit>'),
    ('molang compile', r'com/elfmcys/ysm/expression/'),
    ('anim build (proto)', P + r'(AnimationBuilder|AnimationControllerBuilder|pojo/)'),
    ('anim overlay parse/merge', P + r'AnimationOverlay\.'),
    ('rules: key jumps', P + r'RuleKeyJumps\.'),
    ('rules: stage', P + r'MotionRulesStage'),
    ('rules: swing', P + r'MotionRulesSwing'),
    ('rules: other', P + r'(MotionRules|RuleRig)[.$]'),
    ('motion defaults (json/hash)', P + r'ImportMotionDefaults\.'),
    ('gen: humanmega arms', P + r'HumanMegaArms'),
    ('gen: held items', P + r'HeldItems'),
    ('gen: guns (tac/tacz/prone)', P + r'(TacReference|TaczRetarget|ProneReload|ProneGunStyle)'),
    ('gen: loco', P + r'(EndfieldLocomotion|LocoTransitions)'),
    ('gen: humanoid motion', P + r'HumanoidMotion'),
    ('gen: swings/ranged/face', P + r'(ToolSwings|RangedUse|FaceLayer)'),
    ('springs/physics/anticlip', P + r'(MmdPhysics|SpringTune|ClothColliders|HipClothContacts|AntiClip|SwingLimits|SkirtLinks|BackKeep|ClothIsland|ClothPieces|GarmentSurface)'),
    ('skeleton mapping', P + r'(HumanoidMapping|MmdHumanoid|MmdCleanup|PosedSkeleton)'),
    ('import parse (vrm/pmx/glb)', P + r'(VrmReader|PmxReader|PmdReader|XpsReader|GlbDocument|HumanoidSource|MaterialOpacity)'),
    ('phong refinement', P + r'PhongRefinement'),
    ('npr package', P + r'EndfieldNprPackage'),
    ('mesh lod', P + r'(MeshLod|MeshSimplifier)'),
    ('bc7 encode', r'(format/schema/file/Bc7TextureChunk|natives/image/Bc7|[Bb]c7)'),
    ('specular atlas', P + r'SpecularAtlas'),
    ('atlas build/encode', P + r'(TextureAtlas|HumanoidTexture)'),
    ('lossless image encode', r'(RawImageCompressor|natives/image/ImageEncoder|WebP|webp|Webp)'),
    ('container write (zstd)', r'(ModelFileWriter|[Zz]std|ZSTD)'),
    ('proto serialize/build', r'(ProtoUtil|com/elfmcys/ysm/proto/|quickbuf)'),
    ('humanoid: emitMesh', P + r'HumanoidImport\$Layout\.(emitMesh|smoothFaces|emitOutlines|classifySurfaces|featureMaterials|restVertex|outputPosition|facesNormals)'),
    ('humanoid: emitAnimations', P + r'HumanoidImport\$Layout\.(emitAnimations|earlierFingers|closeStance|emitSkeleton)'),
    ('humanoid: stringify/json', P + r'HumanoidImport\.(stringifyMixedVectors)|HumanoidImport\$Layout\.animationFile'),
    ('humanoid: other', P + r'HumanoidImport'),
    ('assembler: other', P + r'(RawModelAssembler|ModelInfoBuilder|RawModelSource)'),
    ('file read/hash', r'com/elfmcys/ysm/(format/vfs|util|model/storage|natives/Blake3)'),
    ('harness/other', r'LoadTimeProfile'),
]
IDLE = re.compile(r'(pthread_cond_(timed)?wait|epoll_wait|futex|Unsafe\.park|LockSupport\.park|Object\.wait|'
                  r'Thread\.sleep|nanosleep|sem_wait|__lll_lock_wait|\bpoll\b|SafepointSynchronize::block)')
COMPILED = [(name, re.compile(rx)) for name, rx in RULES]


def stage(frames):
    for frame in reversed(frames):
        for name, rx in COMPILED:
            if rx.search(frame):
                return name
    return 'jvm/startup/other'


def group(thread):
    t = thread.lower()
    if t.startswith('[main'):
        return 'main'
    if 'bc7' in t or 'catalog' in t or 'ysm' in t:
        return 'ysm-pool:' + re.sub(r'[- ]?\d+ tid=\d+\]$|\s*tid=\d+\]$', '', thread.strip('['))
    if 'compiler' in t:
        return 'jit'
    if 'gc' in t or 'g1' in t:
        return 'gc'
    return 'other:' + re.sub(r'\s*tid=\d+\]$', '', thread.strip('['))


def main():
    path = sys.argv[1]
    interval = float(sys.argv[2]) if len(sys.argv) > 2 else 5.0
    table = defaultdict(lambda: defaultdict(int))
    totals = defaultdict(int)
    top = None
    if '--top' in sys.argv:
        i = sys.argv.index('--top')
        top = (sys.argv[i + 1], int(sys.argv[i + 2]))
    leaves = defaultdict(int)
    children = defaultdict(int)
    anchor = None
    if '--children' in sys.argv:
        anchor = sys.argv[sys.argv.index('--children') + 1]
    for line in open(path, encoding='utf-8', errors='replace'):
        line = line.rstrip('\n')
        if not line:
            continue
        stack, _, count = line.rpartition(' ')
        count = int(count)
        frames = stack.split(';')
        g = group(frames[0])
        s = stage(frames[1:])
        if g.startswith('other:') and s == 'jvm/startup/other':
            continue  # idle or unrelated threads (wall mode samples every thread)
        if g != 'main' and IDLE.search(frames[-1]):
            continue  # a pool or JVM thread waiting for work
        table[g][s] += count
        totals[g] += count
        if top and s == top[0] and g == 'main':
            # deepest YSM frames for this stage
            ysm = [f for f in frames if 'elfmcys' in f]
            key = ';'.join(x.split('/')[-1] for x in ysm[-4:]) + ' | ' + frames[-1].split('/')[-1]
            leaves[key] += count
        if anchor and g == 'main':
            # inclusive time per direct callee of the anchor frame (its outermost occurrence)
            for i, f in enumerate(frames):
                if f.endswith(anchor):
                    child = frames[i + 1] if i + 1 < len(frames) else '(self)'
                    children[child.split('/')[-1]] += count
                    break
    groups = sorted(totals, key=lambda g: -totals[g])
    for g in groups:
        if totals[g] * interval < 200:
            continue
        print(f'== {g}: {totals[g] * interval / 1000:.2f} s')
        for s, c in sorted(table[g].items(), key=lambda kv: -kv[1]):
            if c * interval >= 20:
                print(f'   {c * interval / 1000:7.2f} s  {s}')
    if top:
        print(f'-- top stacks of {top[0]} (main)')
        for k, c in sorted(leaves.items(), key=lambda kv: -kv[1])[:top[1]]:
            print(f'   {c * interval / 1000:7.2f} s  {k}')
    if anchor:
        print(f'-- callees of {anchor} (main, inclusive)')
        for k, c in sorted(children.items(), key=lambda kv: -kv[1])[:30]:
            print(f'   {c * interval / 1000:7.2f} s  {k}')


main()
