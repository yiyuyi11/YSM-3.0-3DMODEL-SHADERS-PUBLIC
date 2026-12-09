from choose import *
from rendered import unpack
import hashlib
surf=q/'surface';surf.mkdir(exist_ok=True)
def vi(n):
 b=bytearray()
 while n>=128:b.append((n&127)|128);n>>=7
 b.append(n);return bytes(b)
def pieces(data):
 i=0
 def readvar():
  nonlocal i
  n=s=0
  while True:
   b=data[i];i+=1;n|=(b&127)<<s
   if b<128:return n
   s+=7
 while i<len(data):
  start=i;key=readvar();wire=key&7
  if wire==0: readvar()
  elif wire==2:
   size=readvar();i+=size
  elif wire in (1,5):i+=8 if wire==1 else 4
  else:raise ValueError(wire)
  yield key>>3,data[start:i]
def field(k,b):return vi(k*8+2)+vi(len(b))+b
def distances(x,a,b):
 v=x-a;u=b-a
 return np.linalg.norm(v-np.clip(np.einsum('...i,...i->...',v,u)/np.maximum(np.einsum('...i,...i->...',u,u),1e-12),0,1)[...,None]*u,axis=-1)
def model_data(i,pb):
 f=fields(pb.read_bytes());mesh=fields(f[4][0]);ns,piv,sp=proto(pb)
 xyz=floats(mesh[1][0]).reshape(-1,3);w=floats(mesh[5][0]).reshape(-1,4);j=unpack(mesh[4][0]).reshape(-1,4)
 dom=j[np.arange(len(w)),w.argmax(1)]
 names,rp,js,caps,old,mask,_=ref(i)
 # Start from physically assessed clothing joints. Include weighted skirt base bones on the same garment.
 jointnames={names[n] for n,t in js+old if not excluded.search(names[n]) and (garment.search(names[n]) or n in {j[0] for j in js})}
 jointset=np.array([n in jointnames or (not excluded.search(n) and bool(garment.search(n))) for n in ns])
 hip=piv[ns.index('DownBody'),1]; thigh=abs(piv[ns.index('LeftLeg'),1]-piv[ns.index('LeftLowerLeg'),1])
 ids=np.flatnonzero(jointset[dom] & (xyz[:,1]<hip+thigh*.85))
 extra={12:r'^clothes_(?:jacket|ribbon)',15:r'^Cloth_',20:r'^(?:clothes_base|shawl_base)',51:r'^Shirt_',84:r'旗袍'}
 if i in extra:
  garment_mask=np.array([bool(re.search(extra[i],n,re.I)) for n in ns])
  ids=np.union1d(ids,np.flatnonzero(garment_mask[dom]))
 regions={}
 if i==29:
  for key,pattern in [('飘带','clothes_ribbon'),('裙摆','^qunbai'),('衣摆','^yibai')]:
   regions[key]=ids[np.array([bool(re.search(pattern,n,re.I)) for n in ns])[dom[ids]]]
 else:regions['衣料']=ids
 return f,ns,piv,sp,xyz,ids,regions,[(ns.index(names[n]),a,b,r,r) for n,a,b,r,_ in caps]
def generate(i,pb,out):
 f,ns,piv,sp,xyz,ids,regions,caps=model_data(i,pb)
 if not len(ids) or not caps or len(sp[4])+len(caps)>32:return None
 existing=sp[4];shape=b''
 for n,a,b,r,_ in caps:
  body=vi(8)+vi(n)+field(2,a.astype('<f4').tobytes())+field(3,b.astype('<f4').tobytes())+bytes([37])+struct.pack('<f',r)+bytes([45])+struct.pack('<f',r)
  shape+=field(4,body)
 nv=len(xyz);share=floats(sp[5][0]).copy() if sp[5] else np.zeros(nv,'<f4');allow=floats(sp[6][0]).copy() if sp[6] else np.zeros(nv,'<f4')
 mask=unpack(sp[7][0]).astype(np.uint32) if sp[7] else np.zeros(nv,'uint32');margin=floats(sp[12][0]).copy() if sp[12] else np.zeros(nv,'<f4')
 assert all(len(x)==nv for x in [share,allow,mask,margin])
 rest=np.maximum.reduce([r-distances(xyz[ids],a,b) for n,a,b,r,_ in caps]).clip(0)
 # Preserve original per-vertex clearance, so this new layer cannot move the bind pose.
 allow[ids]=np.maximum(allow[ids],rest);share[ids]=1; margin[ids]=np.maximum(.002,margin[ids].clip(0,.004))
 mask[ids]|=np.uint32(((1<<len(caps))-1)<<len(existing))
 data=f[5][0];updated=b''.join(raw for k,raw in pieces(data) if k not in (5,6,7,12))+shape+field(5,share.tobytes())+field(6,allow.tobytes())+field(7,b''.join(vi(int(n)) for n in mask))+field(12,margin.tobytes())
 new=b''.join(field(5,updated) if k==5 else raw for k,raw in pieces(pb.read_bytes()));out.write_bytes(new)
 return hashlib.sha256(data).hexdigest(),hashlib.sha256(f[4][0]).hexdigest(),updated
def importpb(i,label,td):
 orig=o/f'{i:02}.pb'
 if label=='base':return orig
 folder,asset=source(i);change=read(work/f'{i:02}-{label}.json');diff=change['changes'];anc=change['anchors'];cfg=read(folder/'humanoid.json')
 if anc:
  sys.path.insert(0,str(o/'causes/release'));from install import changed
  dest=td/asset.name;dest.write_bytes(changed(asset.read_bytes(),{'kind':'anchors','chains':anc}));asset=dest
  for fname in ('main.animation.json','ysm.json'):
   if (folder/fname).exists():shutil.copyfile(folder/fname,td/fname)
 conf=td/'humanoid.json';conf.write_text(json.dumps(dict(cfg,**diff),ensure_ascii=False),'utf8')
 pb=td/'candidate.pb'
 r=subprocess.run([java,'@'+str(o/'java.args'),str(asset),str(pb),str(td/'anim')],env=dict(env,REFIT_CONFIG=str(conf)),capture_output=True,timeout=180)
 if r.returncode:raise ValueError(r.stderr.decode('utf8','replace')[:900])
 return pb
def measure(i,pb,td,reference=None,full=False):
 f,ns,piv,sp,xyz,ids,regions,caps=model_data(i,pb if reference is None else reference);nb=len(ns);nv=len(xyz)
 if not len(ids) or not caps:return {}
 rng=np.random.default_rng(876);tri=unpack(fields(f[4][0])[6][0]).reshape(-1,3)
 keep=np.zeros(nv,bool);keep[ids]=True;tri=tri[np.all(keep[tri],1)]
 edges=tri[:,[0,1]];lens=np.linalg.norm(xyz[edges[:,0]]-xyz[edges[:,1]],axis=1);edges=edges[(lens>.004)&(lens<.12)]
 if len(edges)>1800:edges=edges[rng.choice(len(edges),1800,replace=False)]
 lens=np.linalg.norm(xyz[edges[:,0]]-xyz[edges[:,1]],axis=1)
 sample={k:(np.sort(rng.choice(v,3500,replace=False)) if not full and len(v)>3500 and i!=29 else v) for k,v in regions.items() if len(v)}
 results={}
 for mode in ['walk','run']:
  poses=td/'motion';poses.write_bytes(make(i,mode,pb));dst=td/'render.out'
  r=subprocess.run([str(exe),'--gtest_filter=AntiClipTest.Replay'],env=dict(env,YSM_ANTICLIP_POSES=str(poses),YSM_ANTICLIP_OUT=str(dst),YSM_ANTICLIP_MODEL=str(pb)),capture_output=True,timeout=180)
  if r.returncode or b'[  PASSED  ] 1 test' not in r.stdout:raise ValueError(r.stdout.decode('utf8','replace')[-400:])
  arr=np.memmap(dst,mode='r',dtype='<f4',shape=(65,nb*16+nv*3+2));m=arr[:,:nb*16].reshape(65,nb,4,4).transpose(0,1,3,2).copy()
  vs=arr[:,nb*16:nb*16+nv*3].reshape(65,nv,3);stats={}
  if len(edges):
   ratio=np.linalg.norm(vs[:,edges[:,0]]-vs[:,edges[:,1]],axis=2)/lens
   valid=ratio[np.isfinite(ratio)]
   if len(valid):stats['edge99']=round(float(np.quantile(valid,.99)),3)
  for k,sample_id in sample.items():
   x=vs[:,sample_id].copy();vis=np.isfinite(x).all(2).all(0);sids=sample_id[vis];x=x[:,vis]
   if not len(sids):continue
   worst=np.zeros((65,len(sids)),'f')
   for n,a,b,r,_ in caps:
    tr=m[:,n,:3];ca=(tr@np.r_[a,1])[:,None];cb=(tr@np.r_[b,1])[:,None]
    d=r-distances(x,ca,cb)-(r-distances(xyz[sids],a,b)).clip(0)
    np.maximum(worst,d*1000,out=worst)
   stats[k]=dict(vertices=len(sids),total=len(regions[k]),peak=round(float(worst.max()),2),frames=int((worst.max(1)>10).sum()),fraction=round(float((worst>10).mean()),7))
  results[mode]=stats
  del vs,arr;dst.unlink()
 return results
def safe(b,a):
 if not b or set(b)!=set(a):return False
 better=False
 for mode in b:
  if set(b[mode])!=set(a[mode]):return False
  if a[mode].get('edge99',0)>max(1.45,b[mode].get('edge99',0)+.20):return False
  for k,v in b[mode].items():
   if k=='edge99':continue
   w=a[mode][k]
   if v['vertices']!=w['vertices'] or w['peak']>v['peak']+1.0 or w['frames']>v['frames']+1 or w['fraction']>v['fraction']+.0001:return False
   better |= w['fraction']<v['fraction']-.0001 or w['peak']<v['peak']-.75 or w['frames']<v['frames']-1
 return bool(better)
def run(i):
 dst=surf/f'{i:02}.json'
 if dst.exists():return
 with tempfile.TemporaryDirectory(dir=q) as td:
  td=Path(td);orig=o/f'{i:02}.pb';label,bones=choose(i);label='base' if label in ('pending','unmeasured') else label
  base=measure(i,orig,td);res={'model':rows[i]['model'],'before':base,'label':'base','after':base,'tests':{}}
  if base and any(isinstance(v,dict) for k in base for v in base[k].values()):
   for k in dict.fromkeys([label,'base']):
    pb=importpb(i,k,td);patch=td/'surface.pb';g=generate(i,pb,patch)
    if not g:continue
    v=measure(i,patch,td);res['tests'][k+'+surface']=v
    if safe(base,v):
     old,mesh,new=g;res.update(label=k,after=v,profile=old,mesh=mesh);(surf/f'{old}.pb').write_bytes(new);break
    if k!='base':
     v=measure(i,pb,td);res['tests'][k]=v
     if safe(base,v):res.update(label=k,after=v);break
  dst.write_text(json.dumps(res,ensure_ascii=False),'utf8')
def wrap(i):
 try:run(i)
 except Exception:(surf/f'{i:02}.err').write_text(traceback.format_exc(),'utf8')
if __name__=='__main__':
 ids=list(map(int,sys.argv[1:])) or sorted(target(),key=lambda x:(x not in [29,31,4,19,28,87],x))
 with ThreadPoolExecutor(4) as pool:list(pool.map(wrap,ids))
