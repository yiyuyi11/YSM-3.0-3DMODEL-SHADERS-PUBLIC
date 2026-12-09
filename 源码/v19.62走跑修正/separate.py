from refine import *
alt=q/'separate';alt.mkdir(exist_ok=True)
def result(i):
 p=refine/f'{i:02}.json'
 return read(p if p.exists() else surf/f'{i:02}.json')
def layer(i,pb,t,softness):
 f,ns,piv,sp,xyz,ids,regions,caps=model_data(i,pb);nv=len(xyz);count=len(sp[4])
 if not len(ids) or not caps or count+len(caps)>32:return None
 def arr(k):return floats(sp[k][0]).copy() if sp[k] else np.zeros(nv,'<f4')
 share,allow,margin=arr(5),arr(6),arr(12)
 mask=unpack(sp[7][0]).astype('uint32') if sp[7] else np.zeros(nv,'uint32')
 oldbits=mask[ids].copy()
 layers=[]; x=xyz[ids]
 for k,raw in enumerate(sp[4]):
  c=fields(raw);a,b=[floats(c[j][0]) for j in (2,3)];r=float(floats(c[4][0])[0]);r2=float(floats(c[5][0])[0]) if c[5] else r
  u=b-a;t0=((x-a)@u/max(float(u@u),1e-12)).clip(0,1)
  dep=r+(r2-r)*t0-distances(x,a,b)
  layers.append((number(c,1),a,b,r,r2,dep))
 rest=np.maximum.reduce([r-distances(x,a,b) for n,a,b,r,rr in caps]).clip(0)
 actual=oldbits.copy();newshapes=[]
 # Give frequently buried body shapes a second, inset copy for deeply embedded vertices.
 # Vertices that never touched that shape retain its original mask. All thresholds are in metres.
 for step in (.012,.03,.06,.09):
  if count+len(caps)+len(newshapes)>=32:break
  if step==.012:copies=defaultdict(list)
  choices=[]
  for k,(n,a,b,r,r2,dep) in enumerate(layers):
   if min(r,r2)<=step+.001:continue
   need=((oldbits & np.uint32(1<<k))!=0)&(dep>rest+step*.65)
   if np.any(need):choices.append((int(need.sum()),k,need))
  for _,k,need in sorted(choices,key=lambda x:-x[0]):
   if count+len(caps)+len(newshapes)>=32:break
   n,a,b,r,r2,dep=layers[k];slot=count+len(newshapes)
   newshapes.append((n,a,b,r-step,r2-step));copies[k].append((slot,step))
 for k,li in copies.items():
  active=(oldbits & np.uint32(1<<k))!=0
  d=layers[k][-1]
  for slot,step in li:
   use=active & (d>=rest+step)
   actual[use]&=~np.uint32(1<<k)
   for other,inset in li:
    if inset<step:actual[use]&=~np.uint32(1<<other)
   actual[use]|=np.uint32(1<<slot)
 depth=rest.copy()
 for k,layer0 in enumerate(layers):
  depth=np.maximum(depth,np.where((actual & np.uint32(1<<k))!=0,layer0[-1],0))
  for slot,inset in copies.get(k,[]):
   depth=np.maximum(depth,np.where((actual & np.uint32(1<<slot))!=0,layer0[-1]-inset,0))
 offset=count+len(newshapes);actual|=np.uint32(((1<<len(caps))-1)<<offset)
 allnew=newshapes+caps
 if count+len(allnew)+len(caps)<=32:
  actual|=np.uint32(((1<<len(caps))-1)<<(count+len(allnew)));allnew+=caps[::-1]
 shape=b''
 for n,a,b,r,r2 in allnew:
  shape+=field(4,vi(8)+vi(n)+field(2,a.astype('<f4').tobytes())+field(3,b.astype('<f4').tobytes())+bytes([37])+struct.pack('<f',r)+bytes([45])+struct.pack('<f',r2))
 mask[ids]=actual;allow[ids]=depth+.00004;share[ids]=softness;margin[ids]=.002
 old=f[5][0];new=b''.join(raw for k,raw in pieces(old) if k not in (5,6,7,12))+shape+field(5,share.tobytes())+field(6,allow.tobytes())+field(7,b''.join(vi(int(n)) for n in mask))+field(12,margin.tobytes())
 out=t/'separate.pb';out.write_bytes(b''.join(field(5,new) if k==5 else raw for k,raw in pieces(pb.read_bytes())))
 return out,new,sha(old),sha(f[4][0])
def run_alt(i):
 r=result(i);start=r['after']
 if not start or max((w['peak'] for v in start.values() for w in v.values() if isinstance(w,dict)),default=0)<=10:return
 winner=r.copy();tests={}
 labels=[r['label']]
 if i==31:labels+=['anchor','anchorbind','classic','bind']
 if i==29:labels+=['bind','anchorbind']
 with tempfile.TemporaryDirectory(dir=q) as tmp:
  td=Path(tmp)
  for label in dict.fromkeys(labels):
   if label!='base' and 'walk' not in read(work/f'{i:02}-{label}.json'):continue
   pb=importpb(i,label,td)
   for strength in ([1,.72] if i in [29,31] else [1]):
    p,new,old,mesh=layer(i,pb,td,strength);v=measure(i,p,td);tests[label+str(strength)]=v
    def peak(s):return max(w['peak'] for m in s.values() for w in m.values() if isinstance(w,dict))
    if safe(r['before'],v) and grade(v)<grade(winner['after']) and peak(v)<=peak(winner['after'])+1:
     winner.update(label=label,profile=old,mesh=mesh,after=v,revision='separate');(alt/f'{i:02}.pb').write_bytes(new)
  winner['separate_tests']=tests;(alt/f'{i:02}.json').write_text(json.dumps(winner,ensure_ascii=False),'utf8')
def go(i):
 try:run_alt(i)
 except Exception:(alt/f'{i:02}.err').write_text(traceback.format_exc(),'utf8')
if __name__=='__main__':
 with ThreadPoolExecutor(3) as pool:list(pool.map(go,sorted(target(),key=lambda i:i not in [29,31,25])))
