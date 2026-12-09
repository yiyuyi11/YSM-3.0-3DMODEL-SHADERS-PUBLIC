from pathlib import Path
import json,zipfile,hashlib,subprocess,sys
p=Path.cwd();out=p/'auto-motion';classes=out/'classes';classes.mkdir(exist_ok=True)
java=Path('C:/Program Files/Java/jdk-21/bin')
args=(p/'replaycompile.args').read_text().splitlines()
cp=args[args.index('-cp')+1].strip('"').replace('/base.jar','/original-runtime.jar')
cp=';'.join(str(x) for x in Path('D:/USTBL/.minecraft/libraries/org/ow2/asm').rglob('*9.8.jar'))+';'+str(p/'original-runtime.jar')+';'+cp
def invoke(tool,params):
 arg=out/'build.args';arg.write_text('\n'.join('"'+str(x).replace(chr(92),'/')+'"' for x in params),encoding='utf8')
 subprocess.run([java/(tool+'.exe'),'@'+str(arg)],check=True)
for name in ('ImportMotionDefaults','DefaultHook'):
 invoke('javac',['--release','17','-proc:none','-encoding','UTF-8','-cp',cp,'-d',classes,out/(name+'.java')])
invoke('java',['-cp',str(classes)+';'+cp,'DefaultHook'])
q=p.parent/'v19.62-work/walk-run-qa';sys.path.insert(0,str(q));from wire import fields
import struct
names={r['model']:i for i,r in enumerate(json.loads((q.parent/'skin-refit/final/verified.json').read_bytes()))}
prof=[];stock={};seen=set()
keys='AllBody UpBody AllHead Head LeftArm RightArm LeftForeArm RightForeArm LeftHand RightHand LeftLeg RightLeg LeftLowerLeg RightLowerLeg LeftFoot RightFoot'.split()
source=next(p.glob('*空手起跳躯干联动修正包*.zip'))
with zipfile.ZipFile(out/'ysm-import-motion-defaults.jar','w',zipfile.ZIP_DEFLATED,compresslevel=4) as jar,zipfile.ZipFile(p/'original-runtime.jar') as base,zipfile.ZipFile(source) as ref:
 for info in base.infolist():
  f=classes/info.filename
  data=f.read_bytes() if f.is_file() else base.read(info)
  if info.filename.endswith('.class'):data=data.replace(b'pelica.80',b'pelica.m1')
  jar.writestr(info,data)
 for f in classes.rglob('ImportMotionDefaults*.class'):jar.write(f,f.relative_to(classes).as_posix())
 common=json.loads(ref.read("ysm/models/pelica/animations/main.animation.json"))["animations"]
 jar.writestr("ysm_motion_defaults/common.json",json.dumps(common,ensure_ascii=False,separators=(",",":")))
 for n in sorted(ref.namelist()):
  if not n.endswith('/animations/main.animation.json'):continue
  model=n.split('/')[-3];geom=fields((q/f'{names[model]:02}.pb').read_bytes());rig={}
  for item in geom[1]:
   b=fields(item);j=b[1][0].decode()
   if j in keys:rig[j]=[*struct.unpack('<3f',b[3][0]),*struct.unpack('<3f',b[4][0]),b.get(2,[b''])[0].decode()]
  raw=json.loads(ref.read(n));assert raw['ysm_overlay_mode']=='merge'
  clips=raw['animations']
  delta={k:v for k,v in clips.items() if common.get(k)!=v}
  profile=dict(id=model,rig=rig,boneCount=len(geom[1]),omit=sorted(common.keys()-clips.keys()),data=f'profile-{len(prof)}.json')
  jar.writestr('ysm_motion_defaults/'+profile['data'],json.dumps(delta,ensure_ascii=False,separators=(',',':')))
  prof.append(profile)
  f=p/'work'/model/'main.animation.json'
  if f.exists():
   b=f.read_bytes()
   stockName='stock-'+hashlib.sha256(b).hexdigest()+'.json'
   if stockName not in seen:
    jar.writestr('ysm_motion_defaults/'+stockName,b);seen.add(stockName)
   profile['stockFile']=stockName
   for data in (b,b.replace(b'\r\n',b'\n'),b.decode('utf-8-sig').encode()):stock[hashlib.sha256(data).hexdigest()]=1
 assert len(prof)==93
 jar.writestr('ysm_motion_defaults/index.json',json.dumps(dict(stock=stock,profiles=prof),ensure_ascii=False,separators=(',',':')))
print('profiles',len(prof),'distinct clips',len(seen),'stock hashes',len(stock))

