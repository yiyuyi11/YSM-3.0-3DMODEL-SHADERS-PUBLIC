from pathlib import Path
import zipfile,json,hashlib
d=Path('auto-motion/ysm-import-motion-defaults.jar')
with zipfile.ZipFile(d) as jar,zipfile.ZipFile(next(Path.cwd().glob('*空手起跳躯干联动修正包*.zip'))) as src:
 assert jar.testzip() is None
 def load(f):return json.loads(jar.read('ysm_motion_defaults/'+f))
 common=load('common.json')
 profiles=load('index.json')['profiles']
 for p in profiles:
  a=dict(common)
  for k in p['omit']:del a[k]
  a.update(load(p['data']))
  assert a==json.loads(src.read('ysm/models/'+p['id']+'/animations/main.animation.json'))['animations']
 print('reconstructed profiles verified:',len(profiles),'jar MD5:',hashlib.md5(d.read_bytes()).hexdigest())
