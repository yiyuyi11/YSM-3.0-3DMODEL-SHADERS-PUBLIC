import sys,os,json,math,re,copy
sys.path.insert(0,"/tmp/gp")
from persp import *
def gexpr(a,b):
    h="ysm.head_pitch"
    return (f"(math.clamp({h},-{a},{a})+({h}<0?-1:1)*(math.clamp(math.abs({h}),{a},{b})-{a})"
            f"*(1-(math.clamp(math.abs({h}),{a},{b})-{a})/{2*(b-a)}))")
def limit(clips,a,b,names=("tac:hold:","tac:melee:")):
    out=copy.deepcopy(clips); g=gexpr(a,b)
    for n,c in out.items():
        if not n.startswith(names): continue
        arm=c.get("bones",{}).get("Arm")
        if not arm or "ysm.head_pitch" not in json.dumps(arm): continue
        def sub(v):
            if isinstance(v,str): return v.replace("ysm.head_pitch",g)
            if isinstance(v,list): return [sub(x) for x in v]
            if isinstance(v,dict): return {k:sub(x) for k,x in v.items()}
            return v
        arm["rotation"]=sub(arm["rotation"])
    return out
