from pathlib import Path
import json, struct, re
r=Path('D:/USTBL/.minecraft/versions/测试/ysm/models')
def materials(p):
 if p.suffix.lower()=='.vrm':
  with p.open('rb') as f:
   f.seek(12);n,t=struct.unpack('<II',f.read(8));j=json.loads(f.read(n))
  return [(m.get('name',''),'') for m in j['materials']]
 b=p.read_bytes(); idx=8; h=b[idx+1:idx+1+b[idx]]; idx+=1+b[idx]; enc=('utf-16le','utf8')[h[0]]
 def integer():
  nonlocal idx
  v=struct.unpack_from('<i',b,idx)[0];idx+=4;return v
 def string():
  nonlocal idx
  n=integer();v=b[idx:idx+n].decode(enc);idx+=n;return v
 for _ in range(4):string()
 for _ in range(integer()):
  idx+=32+16*h[1];kind=b[idx];idx+=1+(h[5],2*h[5]+4,4*h[5]+16,2*h[5]+40,4*h[5]+16)[kind]+4
 count=integer();idx+=count*h[2]
 textures=[string() for _ in range(integer())];res=[]
 for _ in range(integer()):
  name=string();string();idx+=65
  ti=int.from_bytes(b[idx:idx+h[3]],'little',signed=True);idx+=2*h[3]+1
  shared=b[idx];idx+=1+(1 if shared else h[3]);string();integer()
  res.append((name,textures[ti] if ti>=0 else ''))
 return res
if __name__=='__main__':
 rows={}
 for d in sorted(r.iterdir()):
  files=[p for p in d.iterdir() if p.suffix.lower() in ('.pmx','.vrm')] if d.is_dir() else []
  if len(files)==1:rows[d.name]=materials(files[0])
  else:print('unexpected',d,files)
 Path(__file__).with_name('materials.json').write_text(json.dumps(rows,ensure_ascii=False),encoding='utf8')
 for name,ms in rows.items():
  print(name,','.join(a for a,b in ms)[:155])
