from pathlib import Path
from collections import defaultdict
import re,json,struct
from materials import r
import numpy as np
from PIL import Image
def select_vertices(p):
 b=p.read_bytes(); idx=9+b[8]; h=b[9:idx]; enc=('utf-16le','utf8')[h[0]]
 def integer():
  nonlocal idx
  v=struct.unpack_from('<i',b,idx)[0];idx+=4;return v
 def string():
  nonlocal idx
  n=integer();v=b[idx:idx+n].decode(enc);idx+=n;return v
 for _ in range(4):string()
 num=integer(); bones=np.zeros((num,4),dtype='i4'); weights=np.zeros((num,4),dtype='f4')
 for i in range(num):
  idx+=32+16*h[1];k=b[idx];idx+=1;c=(1,2,4,2,4)[k]
  bones[i,:c]=np.frombuffer(b,dtype='<i'+str(h[5]),count=c,offset=idx);idx+=c*h[5]
  if c==1:weights[i,0]=1
  elif c==2:
   w=struct.unpack_from('<f',b,idx)[0];weights[i,:2]=(w,1-w);idx+=4+(36 if k==3 else 0)
  else:weights[i]=np.frombuffer(b,dtype='<f4',count=4,offset=idx);idx+=16
  idx+=4
 n=integer();idx+=h[2]*n
 for _ in range(integer()):string()
 for _ in range(integer()):
  string();string();idx+=65+h[3]*2+1;sh=b[idx];idx+=1+(1 if sh else h[3]);string();integer()
 pattern=re.compile('裙|裾|スカート|skirt|apron|围裙|披风|cloak|cape|袖|sleeve|围巾|scarf|衣摆|后摆|前摆|ドレス|dress|スカト',re.I)
 names=[]
 for _ in range(integer()):
  local,english=string(),string();idx+=12+h[5]+4;flags=struct.unpack_from('<H',b,idx)[0];idx+=2
  idx+=h[5] if flags&1 else 12
  if flags&0x300:idx+=h[5]+4
  if flags&0x400:idx+=12
  if flags&0x800:idx+=24
  if flags&0x2000:idx+=4
  if flags&0x20:
   idx+=h[5]+8
   for j in range(integer()):
    idx+=h[5];limited=b[idx];idx+=1+24*limited
  names.append(bool(pattern.search(local+' '+english) and not re.search('饰|チェーン|metal|金属|纽扣',local+' '+english,re.I)))
 mask=np.array(names+[False])[bones]
 ok=np.sum(weights*mask,axis=1)>=0.60
 transitions=np.flatnonzero(np.diff(np.r_[False,ok,False])).reshape(-1,2)
 return transitions.tolist(),int(ok.sum())
if __name__=='__main__':
 rows=json.loads(Path('selection.json').read_text('utf8'))
 out={}
 for name,sel in rows.items():
  if sel:continue
  f=next((r/name).glob('*.pmx'))
  ranges,n=select_vertices(f);print(name,n)
  if n:out[name]=ranges
 Path('ranges.json').write_text(json.dumps(out,ensure_ascii=False),encoding='utf8')
