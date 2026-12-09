from poses import *
from functools import lru_cache
from collections import defaultdict
import re, shutil, traceback
from concurrent.futures import ThreadPoolExecutor, as_completed
java='C:/Program Files/Java/jdk-21/bin/java.exe'
env=dict(os.environ,YSM_NATIVE_PATH=str(o/'ysm.dll'))
work=q/'measurements';work.mkdir(exist_ok=True)
def read(p):return json.loads(p.read_bytes())
def proto(pb):
 f=fields(pb.read_bytes());bones=[fields(v) for v in f[1]]
 return [b[1][0].decode() for b in bones],np.array([floats(b[3][0])/16 for b in bones]),fields(f[5][0])
garment=re.compile('skirt|スカート|裙|裾|下摆|飘带|裙摆|dress|ribbon|qunbai|yibai|piaodai|ヒラ|cloak|coattail|coat.tail|cape|mantle|sash',re.I)
excluded=re.compile('hair|braid|髪|头发|前髪|后发|ear|bust|breast|butt|thigh|sleeve|尻|胸|腕|头饰|眼|ツイン|アーム|手指|finger',re.I)
def source(i):
 folder=root/'ysm/models'/rows[i]['model']
 return folder,next(x for x in folder.iterdir() if x.suffix.lower() in ('.vrm','.pmx','.pmd'))
@lru_cache(maxsize=12)
def ref(i):
 names,piv,s=proto(o/f'{i:02}.pb')
 _,_,_,old,caps,_,_,_,mask=model(i)
 cfg=read(source(i)[0]/'humanoid.json'); groups=defaultdict(list)
 explicit=cfg.get('cloth_collider_chains',[])
 for j in map(fields,s[1]):groups[number(j,8)].append((names[number(j,1)],floats(j[2][0]),number(j,17)))
 use=[];added=[];hip=piv[names.index('DownBody'),1]
 thigh=abs(piv[names.index('LeftLeg'),1]-piv[names.index('LeftLowerLeg'),1])
 for joints in groups.values():
  rootname=joints[0][0]
  if any(excluded.search(n) for n,t,k in joints):continue
  selected=any(garment.search(n) or n in explicit for n,t,k in joints)
  if not selected or min(t[1] for n,t,k in joints)>hip+.5*thigh:continue
  use.extend((names.index(n),t) for n,t,k in joints)
  if not any(n in explicit for n,t,k in joints):added.append(rootname)
 if not caps:
  for c in map(fields,s[2]):
   n=number(c,1)
   if names[n] in ('LeftLeg','RightLeg') and number(c,5)==0:
    r=float(floats(c[4][0])[0]);caps.append((n,floats(c[2][0]),floats(c[3][0]),r,r))
 if not use and not old: return names,piv,[],caps,old,mask,added
 return names,piv,use,caps,old,mask,added
def metrics(m,idxs,js,caps,piv,mask=None):
 if not js or not caps:return None
 relevant=[n for n,_ in js]+[c[0] for c in caps]
 if not np.isfinite(m[:,relevant]).all():raise ValueError('nonfinite')
 best=np.full(len(m),-np.inf);worst=None;mx=-np.inf
 for start in range(0,len(js),36):
  part=js[start:start+36];d=depth(m,part,caps,piv)-depth(np.tile(np.eye(4),(1,len(piv),1,1)),part,caps,piv).clip(0)
  if mask is not None:d=np.where(mask[start:start+36],d,-np.inf)
  ix=np.unravel_index(d.argmax(),d.shape)
  if d[ix]>mx:mx=d[ix];worst=idxs[part[ix[1]][0]]
  best=np.maximum(best,d.max(axis=(1,2)))
 mm=best.clip(0)*1000
 return dict(hits=int((mm>10).sum()),peak=round(float(mm.max()),2),mean=round(float(mm.mean()),2),worst=worst)
def call(cmd):
 r=subprocess.run(cmd,env=env,stdout=subprocess.PIPE,stderr=subprocess.STDOUT,timeout=135)
 if r.returncode:raise RuntimeError(r.stdout.decode('utf8','replace')[-700:])
def variant(i,label):
 folder,asset=source(i);cfg=read(folder/'humanoid.json');ns,piv,js,caps,old,mask,added=ref(i)
 if label=='base':return {},{}
 if label in ('classic','body','magica'):return {'cloth_solver':{'classic':'verlet','body':'xpbd_body','magica':'magica'}[label]},{}
 if label in ('bind','bindclassic','bindbody'):
  prior=cfg.get('cloth_collider_chains',[])
  # Preserve auto-detected chains when promoting the selection to an explicit list.
  log=p/'skin-refit/final'/f'{i:02}.log'
  text=log.read_text('utf8',errors='replace') if log.exists() else ''
  match=re.search(r'\d+ skirt chains \[([^\]]*)\]',text)
  if not prior and not match:return {},{}
  if not prior:prior=[v.strip() for v in match[1].split(',') if v.strip()]
  new=list(dict.fromkeys(prior+added))
  if not new:return {},{}
  diff={'cloth_collider_chains':new,'anti_clip_hem_colliders':False,'cloth_colliders':True}
  if label!='bind':diff['cloth_solver']='verlet' if label=='bindclassic' else 'xpbd_body'
  return diff,{}
 if label.startswith('anchor'):
  path=q/'anchors'/f'{i:02}.json'
  if not path.exists():return {},{}
  diff=variant(i,'bind')[0] if label=='anchorbind' else {}
  if label=='anchorbody':diff={'cloth_solver':'xpbd_body'}
  return diff,read(path)
 raise ValueError(label)
def trial(i,label):
 dest=work/f'{i:02}-{label}.json'
 if dest.exists():return
 names,piv,js,caps,old,mask,added=ref(i);folder,asset=source(i);orig=o/f'{i:02}.pb'
 if not (js or old) or not caps:
  dest.write_text(json.dumps({'unmeasured':True,'bones':len(js),'original':len(old),'caps':len(caps)}));return
 with tempfile.TemporaryDirectory(dir=q) as tmp:
  t=Path(tmp);pb=orig;diff,anchors=variant(i,label);cfg=read(folder/'humanoid.json')
  if label!='base':
   if all(cfg.get(k)==v for k,v in diff.items()) and not anchors:
    dest.write_text('{"unchanged":true}');return
   if anchors:
    sys.path.insert(0,str(o/'causes/release'));from install import changed
    new=t/asset.name;new.write_bytes(changed(asset.read_bytes(),{'kind':'anchors','chains':anchors}))
    asset=new
    for filename in ('main.animation.json','ysm.json'):
     f=folder/filename
     if f.exists():shutil.copyfile(f,t/filename)
   conf=t/'humanoid.json';conf.write_text(json.dumps(dict(cfg,**diff),ensure_ascii=False),'utf8');pb=t/'model.pb'
   r=subprocess.run([java,'@'+str(o/'java.args'),str(asset),str(pb),str(t/'anim.json')],env=dict(env,REFIT_CONFIG=str(conf)),capture_output=True,timeout=150)
   if r.returncode:raise ValueError((r.stderr+r.stdout).decode('utf8','replace')[-600:])
   if sha(pb.read_bytes())==sha(orig.read_bytes()):
    dest.write_text('{"unchanged":true}');return
  nn,pp,ss=proto(pb);ix=[nn.index(n) for n in names];assert np.allclose(pp[ix],piv)
  # Check the selected variant retained every monitored joint and original tail.
  bybone={nn[number(j,1)]:floats(j[2][0]) for j in map(fields,ss[1])}
  for n,tail in js+old:assert names[n] in bybone and np.allclose(tail,bybone[names[n]],atol=1e-5)
  args=[java,'@'+str(q/'play.args'),str(pb)]
  for mode in ['walk','run']:
   f=t/mode;f.write_bytes(make(i,mode,pb));args.extend([str(f),str(t/(mode+'.out'))])
  call(args);result={'changes':diff,'anchors':anchors,'bones':len(js),'original':len(old),'caps':len(caps)}
  for mode in ['walk','run']:
   m=np.fromfile(t/(mode+'.out'),'<f4').reshape(65,len(nn),4,4).transpose(0,1,3,2)[:,ix]
   if np.ptp(m[:,names.index('LeftLeg'),1,2])<.05:raise ValueError('legs stationary')
   result[mode]=dict(garment=metrics(m,names,js,caps,piv),previous=metrics(m,names,old,caps,piv,mask))
  dest.write_text(json.dumps(result,ensure_ascii=False),'utf8')
def target():
 return [i for i in range(len(rows)) if any('hits' not in (v:=read(o/f'{i:02}-{mode}.active.json')) or v['hits'] for mode in ['walk','run'])]
def main():
 jobs=[(i,k) for i in target() for k in sys.argv[1:]]
 with ThreadPoolExecutor(4) as pool:
  results={pool.submit(trial,i,k):(i,k) for i,k in jobs}
  for fut in as_completed(results):
   i,k=results[fut]
   try:fut.result()
   except Exception: (work/f'{i:02}-{k}.err').write_text(traceback.format_exc(),'utf8')
if __name__=='__main__':main()
