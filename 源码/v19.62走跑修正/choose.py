from fleet import *
def score(base,test):
 scores=[];before=[]
 for mode in ['walk','run']:
  for key,orig in base[mode].items():
   if not orig:continue
   v=test[mode][key]
   if not v or v['hits']>orig['hits'] or v['peak']>orig['peak']+.11 or v['mean']>orig['mean']+.12:return None
   scores.append((v['hits'],v['peak'],v['mean']));before.append((orig['hits'],orig['peak'],orig['mean']))
 if not scores or not any(a[0]<b[0] or a[1]<b[1]-.5 or a[2]<b[2]-.25 for a,b in zip(scores,before)):return None
 return sum(a[0] for a in scores),sum(a[2] for a in scores),sum(a[1] for a in scores)
def choose(i):
 path=work/f'{i:02}-base.json'
 if not path.exists():return 'pending',None
 b=read(path)
 if 'walk' not in b:return 'unmeasured',None
 opts=[]
 for f in work.glob(f'{i:02}-*.json'):
  t=read(f)
  if 'walk' not in t:continue
  sc=score(b,t)
  if sc is not None:opts.append((sc,f.stem.split('-',1)[1],t))
 if not opts:return 'base',b
 _,label,t=min(opts,key=lambda x:x[0]);return label,t
if __name__=='__main__':
 for i in target():
  k,r=choose(i)
  if r:
   print(i,rows[i]['model'],k,[(mode,z,w['hits'],w['peak']) for mode in ['walk','run'] for z,w in r[mode].items() if w and (z=='garment' or not r[mode]['garment'])])
