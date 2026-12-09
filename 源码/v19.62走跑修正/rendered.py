from fleet import *
from scipy.spatial import cKDTree
def unpack(b):
 out=[];value=shift=0
 for c in b:
  value|=(c&127)<<shift
  if c&128:shift+=7
  else:out.append(value);value=shift=0
 return np.asarray(out)
def measure(i,label):
 folder,asset=source(i);diff,anc=variant(i,label);cfg=read(folder/'humanoid.json')
 with tempfile.TemporaryDirectory(dir=q) as tmp:
  td=Path(tmp);pb=o/f'{i:02}.pb'
  if label!='base':
   if anc:
    sys.path.insert(0,str(o/'causes/release'));from install import changed
    f=td/asset.name;f.write_bytes(changed(asset.read_bytes(),{'kind':'anchors','chains':anc}));asset=f
    shutil.copyfile(folder/'main.animation.json',td/'main.animation.json')
   conf=td/'humanoid.json';conf.write_text(json.dumps(dict(cfg,**diff),ensure_ascii=False),'utf8');pb=td/'model.pb'
   rr=subprocess.run([java,'@'+str(o/'java.args'),str(asset),str(pb),str(td/'anim.json')],env=dict(env,REFIT_CONFIG=str(conf)),capture_output=True,timeout=120);rr.check_returncode()
  names,piv,s=proto(pb);mesh=fields(fields(pb.read_bytes())[4][0])
  xyz=floats(mesh[1][0]).reshape(-1,3);w=floats(mesh[5][0]).reshape(-1,4);j=unpack(mesh[4][0]).reshape(-1,4)
  dominant=j[np.arange(len(w)),w.argmax(1)];nb=len(names);nv=len(w)
  groups={key:np.flatnonzero(np.array([bool(re.search(pattern,n,re.I)) for n in names])[dominant]) for key,pattern in [('ribbon','clothes_ribbon'),('skirt','^qunbai'),('coat','^yibai')]}
  caps=ref(i)[3]
  out={}
  def distances(x,a,b):
   v=x-a;u=b-a
   return np.linalg.norm(v-np.clip(np.sum(v*u,axis=-1)/np.maximum(np.sum(u*u,axis=-1),1e-12),0,1)[...,None]*u,axis=-1)
  for mode in ['walk','run']:
   poses=td/'poses';poses.write_bytes(make(i,mode,pb));res=td/'verts'
   r=subprocess.run([str(exe),'--gtest_filter=AntiClipTest.Replay'],env=dict(env,YSM_ANTICLIP_POSES=str(poses),YSM_ANTICLIP_OUT=str(res),YSM_ANTICLIP_MODEL=str(pb)),capture_output=True,timeout=180)
   if r.returncode or b'[  PASSED  ] 1 test' not in r.stdout:raise ValueError('renderer failed')
   arr=np.memmap(res,mode='r',dtype='<f4',shape=(65,nb*16+nv*3+2));m=arr[:,:nb*16].reshape(65,nb,4,4).transpose(0,1,3,2).copy()
   verts=arr[:,nb*16:nb*16+nv*3].reshape(65,nv,3)
   stats={}
   for key,ids in groups.items():
    positions=verts[:,ids,:].copy(); visible=np.isfinite(positions).all(2);eligible=visible.all(0);positions=positions[:,eligible];ids=ids[eligible]
    assert len(ids)>0
    deepest=np.zeros((65,len(ids)),'f')
    for n,a,b,r,_ in caps:
     bone=names.index(ref(i)[0][n]);tr=m[:,bone,:3];ca=(tr@np.r_[a,1])[:,None];cb=(tr@np.r_[b,1])[:,None]
     baseline=np.maximum(r-distances(xyz[ids],a,b),0)
     dep=(r-distances(positions,ca,cb)-baseline)*1000
     np.maximum(deepest,dep,out=deepest)
    stats[key]=dict(vertices=len(ids),peak=round(float(deepest.max()),2),frames=int((deepest.max(1)>10).sum()),fraction=round(float((deepest>10).mean()),6))
   out[mode]=stats
   del verts,arr
  (q/f'pelica-mesh-{label}.json').write_text(json.dumps(out),'utf8');print(label,out,flush=True)
if __name__=='__main__':
 for label in sys.argv[1:]:measure(29,label)
