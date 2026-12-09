from surface import *
refine=q/'refine';refine.mkdir(exist_ok=True)
def build(i,pb,td,mode):
 f,ns,piv,sp,xyz,ids,regions,caps=model_data(i,pb);nv=len(xyz);count=len(sp[4])
 if not len(ids) or not caps or count+len(caps)>32:return None
 def arr(k):
  return floats(sp[k][0]).copy() if sp[k] else np.zeros(nv,'<f4')
 share,allow,margin=arr(5),arr(6),arr(12)
 mask=unpack(sp[7][0]).astype(np.uint32) if sp[7] else np.zeros(nv,'uint32')
 slots=caps.copy()
 if count+2*len(caps)<=32:
  slots+=caps[::-1] if mode!='shell' else [(n,a,b,r*.72,r*.72) for n,a,b,r,_ in caps]
 shape=b''; existing=[]
 for raw in sp[4]:
  c=fields(raw);existing.append((floats(c[2][0]),floats(c[3][0]),float(floats(c[4][0])[0]),float(floats(c[5][0])[0]) if c[5] else float(floats(c[4][0])[0])))
 for n,a,b,r,_ in slots:
  body=vi(8)+vi(n)+field(2,a.astype('<f4').tobytes())+field(3,b.astype('<f4').tobytes())+bytes([37])+struct.pack('<f',r)+bytes([45])+struct.pack('<f',r)
  shape+=field(4,body)
 rest=np.stack([r-distances(xyz[ids],a,b) for n,a,b,r,_ in slots])
 if mode=='shell' and len(slots)==2*len(caps):
  full=rest[:len(caps)]<=.002
  include=np.concatenate([full,~full])
 else:include=np.ones(rest.shape,bool)
 depth0=np.where(include,rest,0).max(0).clip(0)
 # Existing masked proxies may be tapered. Keep their exact bind-pose clearance separately.
 x=xyz[ids]; orig=mask[ids].copy()
 for k,(a,b,r,r2) in enumerate(existing):
  active=(orig & np.uint32(1<<k))!=0
  u=b-a;t=((x-a)@u/max(float(u@u),1e-12)).clip(0,1)
  olddepth=r+(r2-r)*t-distances(x,a,b)
  # Let the fitted lower-body capsules take over from redundant limb capsules only.
  bone=ns[number(fields(sp[4][k]),1)]
  if bone in ('LeftLeg','RightLeg','LeftLowerLeg','RightLowerLeg') and mode!='double':
   if bone in ('LeftLeg','RightLeg'):orig&=~np.uint32(1<<k);continue
  depth0=np.maximum(depth0,np.where(active,olddepth,0))
 bits=orig
 for k,use in enumerate(include):bits=bits | (use.astype('uint32')<<np.uint32(count+k))
 mask[ids]=bits;allow[ids]=depth0+.00005;share[ids]=.72 if mode=='soft' else 1; margin[ids]=.002
 old=f[5][0];new=b''.join(raw for k,raw in pieces(old) if k not in (5,6,7,12))+shape+field(5,share.tobytes())+field(6,allow.tobytes())+field(7,b''.join(vi(int(n)) for n in mask))+field(12,margin.tobytes())
 out=td/'refine.pb';out.write_bytes(b''.join(field(5,new) if k==5 else b for k,b in pieces(pb.read_bytes())))
 return out,new,sha(old),sha(f[4][0])
def grade(r):
 vals=[v for mode in r.values() for v in mode.values() if isinstance(v,dict)]
 return (sum(v['fraction'] for v in vals),sum(v['peak'] for v in vals))
def task(i):
 record=read(surf/f'{i:02}.json');base=record['before']
 if not base or not any(v['peak']>10 for m in record['after'].values() for v in m.values() if isinstance(v,dict)):return
 out=refine/f'{i:02}.json'
 if out.exists():return
 winner=record.copy();tests={}
 with tempfile.TemporaryDirectory(dir=q) as folder:
  td=Path(folder);label=record['label'];pb=importpb(i,label,td)
  for mode in ('double','shell','soft'):
   res=build(i,pb,td,mode)
   if not res:break
   path,new,hash0,hashm=res;v=measure(i,path,td);tests[mode]=v
   if safe(base,v) and grade(v)<grade(winner['after']) and max(w['peak'] for m in v.values() for w in m.values() if isinstance(w,dict))<=max(w['peak'] for m in winner['after'].values() for w in m.values() if isinstance(w,dict))+1:
    winner.update(after=v,profile=hash0,mesh=hashm,revision=mode)
    (refine/f'{i:02}.pb').write_bytes(new)
   if all(w['peak']<=10 for m in winner['after'].values() for w in m.values() if isinstance(w,dict)):break
 winner['refine_tests']=tests;out.write_text(json.dumps(winner,ensure_ascii=False),'utf8')
def job(i):
 try:task(i)
 except Exception:(refine/f'{i:02}.err').write_text(traceback.format_exc(),'utf8')
if __name__=='__main__':
 with ThreadPoolExecutor(3) as pool:list(pool.map(job,sorted(target(),key=lambda i:i not in [29,31,19,25])))
