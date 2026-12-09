from pathlib import Path
import sys
q=Path(__file__).resolve().parent
sys.path.insert(0,str(q.parent/'walk-run-qa'))
from active_replay import *
q=Path(__file__).resolve().parent
def make(i,mode,pb):
 f=fields(pb.read_bytes());bones=[fields(b) for b in f[1]];names=[b[1][0].decode() for b in bones];rest=np.array([floats(b[4][0]) for b in bones]);folder=root/'ysm/models'/rows[i]['model'];N=195;hz=65;nb=len(names)
 path=folder/'main.animation.json';clip=json.loads((path if path.exists() else o/f'{i:02}.anim.json').read_bytes())['animations'][mode];times=np.arange(N)/hz%float(clip['animation_length'])
 stream=np.zeros((N,22+nb*9),'<f4');stream[:,1]=1/hz;stream[0,2]=1;stream[:,4]=-1
 mat=np.tile(np.eye(4,dtype='f'),(N,1,1));mat[:,3,2]=(4.3 if mode=='walk' else 5.6)/hz;stream[:,6:22]=mat.reshape(N,16);stream[65::2,0]=1
 values=stream[:,22:].reshape(N,nb,9);values[:,:,:3]=rest;values[:,:,6:]=1
 for name,channels in clip['bones'].items():
  if name not in names:raise ValueError(name)
  j=names.index(name)
  for ch,track in channels.items():
   keys=sorted((float(t),v) for t,v in track.items());t=np.array([k for k,_ in keys]);v=np.array([[unarmed(x) for x in a] for k,a in keys])
   s=np.stack([np.interp(times,t,v[:,a]) for a in range(3)],axis=1)
   if ch=='rotation':values[:,j,:3]+=np.deg2rad(s)*[-1,-1,1]
   elif ch=='position':values[:,j,3:6]=s
   elif ch=='scale':values[:,j,6:]=s
   else:raise ValueError(ch)
 assert all(np.ptp(values[:,names.index(leg),0])>.1 for leg in ['LeftLeg','RightLeg'])
 return struct.pack('<3i',0x53504341,nb,N)+stream.tobytes()
if __name__=='__main__':
 (q/'pilot.poses').write_bytes(make(29,'walk',o/'29.pb'))
