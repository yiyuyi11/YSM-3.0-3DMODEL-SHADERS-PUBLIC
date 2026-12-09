from separate import *
from itertools import product

def collision_patch(i,pb,td,order,extent,shape):
    f,names,piv,sp,xyz,ids,groups,caps=model_data(i,pb)
    surface = td/'surface.pb'
    generate(i,pb,surface)
    prepared=fields(surface.read_bytes())
    spring=fields(prepared[5][0])
    if i==29:
        ids=groups['裙摆']
    x=xyz[ids]
    nv=len(xyz)
    share=floats(spring[5][0]).copy()
    allow=floats(spring[6][0]).copy()
    margin=floats(spring[12][0]).copy()
    mask=unpack(spring[7][0]).astype('uint32')
    old_count=len(sp[4]); added=len(caps)
    assert len(spring[4])==old_count+added
    extra=[]
    if order=='reverse': order_ids=list(reversed(range(added)))
    elif order=='alternate':order_ids=[j*4+k for k in range(4) for j in range(2)][::-1]
    else:order_ids=list(range(added))
    for k in order_ids:
        n,a,b,r,_=caps[k]
        a=a.copy();b=b.copy()
        if shape=='shift':
            a[0]*=.81;b[0]*=.81;r*=1.04
        if shape=='trunk':
            if k%4==0: a[1]+=.085;b[1]+=.02
            if k%4==1: a[0]*=.8;b[0]*=.8
        if shape=='inset':r-=.008
        if shape=='outset':r+=.012
        if isinstance(shape, tuple):
            sx, radius, upper, dz = shape
            a[0] *= sx
            b[0] *= sx
            r *= radius
            a[2] += dz
            b[2] += dz
            if k % 4 == 0:
                a[1] += upper
                b[1] += upper * .25
        extra.append((n,a,b,r,r))
    allow[ids]=np.maximum.reduce([r-distances(x,a,b) for n,a,b,r,_ in caps+extra]).clip(0)+.00004
    mask[ids]=np.uint32(((1<<(added*2))-1)<<old_count)
    share[ids]=np.clip((extent-x[:,1])/.08,0,1)
    if i==29 and extent>1.55:
        share[ids]=np.minimum(share[ids],np.clip((1.63-x[:,1])/.08,0,1))
    margin[ids]=.003
    packed=b''.join(field(4,vi(8)+vi(n)+field(2,a.astype('<f4').tobytes())+field(3,b.astype('<f4').tobytes())+
                           bytes([37])+struct.pack('<f',r)+bytes([45])+struct.pack('<f',rr)) for n,a,b,r,rr in extra)
    patch=b''.join(raw for k,raw in pieces(prepared[5][0]) if k not in (5,6,7,12))+packed+field(5,share.tobytes())+field(6,allow.tobytes())+field(7,b''.join(vi(int(v)) for v in mask))+field(12,margin.tobytes())
    out=td/'replay.pb'
    out.write_bytes(b''.join(field(5,patch) if k==5 else raw for k,raw in pieces(pb.read_bytes())))
    return out,patch

def trial(i,order,extent,shape,full=False):
    dest=q/('guard4' if full else 'guard3');dest.mkdir(exist_ok=True)
    tag=f'{i}-{order}-{extent}-{shape}'
    out=dest/f'{tag}.json'
    if out.exists():return
    with tempfile.TemporaryDirectory(dir=q) as t:
        td=Path(t);pb=o/f'{i:02}.pb'
        p,b=collision_patch(i,pb,td,order,extent,shape)
        v=measure(i,p,td,full=full)
        before=measure(i,pb,td,full=True) if full else read(surf/f'{i:02}.json')['before']
        verified=safe(before,v)
        pk=max(t['peak'] for m in v.values() for t in m.values() if isinstance(t,dict))
        print(tag, pk, grade(v), verified,flush=True)
        if verified:
            (dest/f'{tag}.pb').write_bytes(b)
        out.write_text(json.dumps({'before':before,'after':v,'safe':verified},ensure_ascii=False),'utf8')

if __name__=='__main__':
    tests=list(product((29,31),('forward','reverse','alternate'),(1.46,1.60),('same','shift','trunk','outset')))
    with ThreadPoolExecutor(5) as pool:list(pool.map(lambda p:trial(*p),tests))
