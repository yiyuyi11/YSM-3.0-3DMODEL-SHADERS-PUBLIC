import sys,os,json,math
import numpy as np
sys.path.insert(0,os.path.expanduser("~/ysm/handoff/gunpose/tools"))
import gunsheet as G, gunsim
from PIL import Image, ImageDraw
tac=G.tac; sd=tac.soldierdata; raster=tac.raster if hasattr(tac,"raster") else None
import importlib; sheets=sys.modules[tac.render.__module__]; raster=sheets.raster
from fpb import tacz_gun as T
gun=T.Gun(os.environ.get("GUN","tacz:m4a1"),packs=[G.JAR]); state,_,touched=gun.pose("static_idle",0.0,sway=False)
tris0=gun.triangles(gun.matrices(state),touched)[0]
ref=sd.tacz_chain(gun)
def render_persp(model,w,gun_tris,eye,cam,size=(300,360),fov=70.0):
    joints,weights=model.joints,model.weights
    mats=np.einsum("vk,vkij->vij",weights,w[joints])
    p=np.einsum("vij,vj->vi",mats[:,:3,:3],model.positions)+mats[:,:3,3]
    b=model.bpp; W,H=size
    f=cam-eye; f=-f/np.linalg.norm(f)   # camera forward (toward the eye)
    up0=np.array([0,1.0,0]); r=np.cross(f,up0); r/=np.linalg.norm(r); u=np.cross(r,f)
    k=(H/2)/math.tan(math.radians(fov/2))
    def project(pts):
        q=pts*b-cam
        x,y,z=q@r,q@u,q@f
        z=np.maximum(z,1e-3)
        return np.stack([W/2+k*x/z,H/2-k*y/z],-1),1.0/z
    frame=raster.Frame(W,H,(34,36,42))
    light=np.array([0.3,0.8,0.5])/np.linalg.norm([0.3,0.8,0.5])
    for tris,color in ((p[model.triangles],(0.86,0.80,0.76)),(gun_tris,(0.20,0.22,0.27))):
        n=np.cross(tris[:,1]-tris[:,0],tris[:,2]-tris[:,0]); n/=np.maximum(np.linalg.norm(n,axis=1,keepdims=True),1e-9)
        shade=np.repeat((0.45+0.55*np.abs(n@light))[:,None],3,1)
        xy,iw=project(tris)
        raster.draw(frame,raster.Textures(),xy,iw,np.zeros(tris.shape[:2]+(2,)),shade,np.full(len(tris),-1),np.tile([color],(len(tris),1)))
    return Image.fromarray(frame.color)
def pose(D,clips,phase,fields,head_pitch,cls="rifle"):
    w=gunsim.GunWorld(clips,D+"/model.json","m14",cls); w.sim.env["ysm.head_pitch"]=float(head_pitch)
    fr=w.run([(phase,1.5,fields)]); return fr[-1][2]
def gun_world(model,wm):
    pts=(np.einsum("ij,nkj->nki",ref[:3,:3],tris0)+ref[:3,3])*16*tac.ITEM_SCALE
    L=tac.locator(model,wm); return np.einsum("ij,nkj->nki",L[:3,:3],pts)+L[:3,3]
