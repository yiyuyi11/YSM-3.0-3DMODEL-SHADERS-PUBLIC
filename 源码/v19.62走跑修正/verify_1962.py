from separate import *
from zipfile import ZipFile

stage=p.parent.parent/'output'/'v19.62-walk-run'
package=stage/'package'
verify_dir=stage/'validation'
jar=next((package/'payload/mods').glob('*.jar'))
manifest=read(package/'manifest.json')
report=read(stage/'replay.json')
table={str(x['model']):int(i) for i,x in report.items() if x['selected']}
fixture=verify_dir/'client'
original_jar=o/'installed.jar'
launch=(o/'java.args').read_text('utf8').replace(original_jar.as_posix(),jar.as_posix())
assert jar.as_posix() in launch
arguments=verify_dir/'geo.args'
verify_dir.mkdir(exist_ok=True)
arguments.write_text(launch,'utf8')
jar_rel=Path(manifest['files'][0]['path'])
orig_index={}
native_key='META-INF/native/ysm.dll'

def digest(path):
    with path.open('rb') as handle:
        return hashlib.file_digest(handle,'sha256').hexdigest()

with ZipFile(jar) as patched, ZipFile(original_jar) as original:
    assert patched.testzip() is None
    assert patched.read(native_key)==original.read(native_key)
    for a,b in [line.split('\t') for line in patched.read('ysm/garment_surface/index.tsv').decode().splitlines()]:
        orig_index[a,b]=sha(patched.read(f'ysm/garment_surface/{a}_{b}.pb'))
assert len(orig_index)==len(table)
zip_path=stage/'YSM-v19.62-walk-run-fix.zip'
with ZipFile(zip_path) as z:
    assert z.testzip() is None
    assert z.read(jar_rel.as_posix().join(('payload/','')))==jar.read_bytes()

for item in manifest['files']:
    rel=Path(item['path'])
    dst=fixture/rel;dst.parent.mkdir(exist_ok=True,parents=True)
    shutil.copyfile(root/rel,dst)
    assert digest(dst)==item['old']
inst=package/'install.py'
for action in ('check','install','install','undo','undo','install'):
    subprocess.run([sys.executable,str(inst),action,'--root',str(fixture)],check=True)
    for item in manifest['files']:
        state='old' if action in ('check','undo') else 'new'
        assert digest(fixture/item['path'])==item[state]

def invoke(item):
    rel=Path(item['path']);name=rel.parent.name;i=table[name]
    folder,asset=source(i)
    config=fixture/rel
    assert config.exists()
    pb=verify_dir/f'{i:02}-import.pb'
    animation=verify_dir/f'{i:02}-import.anim'
    run=subprocess.run([java,'@'+str(arguments),str(asset),str(pb),str(animation)],
                       env=dict(env,REFIT_CONFIG=str(config)),capture_output=True,timeout=180)
    (verify_dir/f'{i:02}-import.log').write_bytes(run.stdout+run.stderr)
    if run.returncode:
        raise RuntimeError((run.stdout+run.stderr).decode('utf8','replace')[-1300:])
    f=fields(pb.read_bytes());m=sha(f[4][0]);s=sha(f[5][0])
    assert any(e==m and h==s for (_d,e),h in orig_index.items()),(name,m,s)
    print(name,'JAR import verified',flush=True)
    return i,pb

with ThreadPoolExecutor(4) as pool:
    results=list(pool.map(invoke,manifest['files'][1:]))
for i,pb in results:
    original=o/f'{i:02}.pb'
    with tempfile.TemporaryDirectory(dir=verify_dir) as temp:
        after=measure(i,pb,Path(temp),full=True)
        assert after==report[str(i)]['after'],(i,after,report[str(i)]['after'])
print('verified native replay from',len(results),'JAR-imported models',flush=True)
