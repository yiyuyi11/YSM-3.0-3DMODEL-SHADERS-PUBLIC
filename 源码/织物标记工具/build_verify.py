from pathlib import Path
from ctypes import *
import re, sys, zipfile, hashlib
base=Path(__file__).resolve().parent
original=base/'endfield_npr-0.8.44.jar'
names=('npr_lights.glsl','npr_character.fsh')
out=base/'endfield_npr-0.8.44-local-material-test.jar'
with zipfile.ZipFile(original) as src, zipfile.ZipFile(out,'w') as dst:
    for entry in src.infolist():
        name=Path(entry.filename).name
        data=src.read(entry)
        if name in names:
            replacement=(base/name).read_bytes()
            assert replacement != data and b'woven' in replacement
            data=replacement
        dst.writestr(entry,data)
with zipfile.ZipFile(out) as z, zipfile.ZipFile(original) as ref:
    assert not z.testzip()
    changes=[n for n in z.namelist() if z.read(n)!=ref.read(n)]
    assert sorted(Path(n).name for n in changes)==sorted(names)
    def source(stage):
        seen=set()
        def expand(m):
            name=m.group(1).decode().split(':')[-1]
            if name in seen:return b''
            seen.add(name)
            return unpack(z.read(next(n for n in z.namelist() if n.endswith('/include/'+name))))
        def unpack(b):
            return re.sub(rb'(?m)^\s*#moj_import <([^>]+)>',expand,b)
        return unpack(z.read(next(n for n in z.namelist() if n.endswith('/npr_character.'+stage))))
    shaders=[source('vsh'),source('fsh')]
glfw=CDLL(str(next(Path('D:/USTBL/.minecraft/versions').glob('测试/natives*/glfw.dll'))))
assert glfw.glfwInit(), 'GLFW initialization failed'
glfw.glfwWindowHint(0x20004,0)
glfw.glfwCreateWindow.restype=c_void_p
window=glfw.glfwCreateWindow(16,16,b'validate',None,None)
assert window
glfw.glfwMakeContextCurrent(c_void_p(window))
glfw.glfwGetProcAddress.restype=c_void_p
def gl(name,ret,*args):
    addr=glfw.glfwGetProcAddress(name.encode())
    assert addr,name
    return WINFUNCTYPE(ret,*args)(addr)
u=c_uint
i=c_int
program=gl('glCreateProgram',u)()
def verify(obj,kind,flag):
    status=i()
    gl('glGet'+kind+'iv',None,u,u,POINTER(i))(obj,flag,byref(status))
    if not status.value:
        log=create_string_buffer(32768)
        gl('glGet'+kind+'InfoLog',None,u,i,POINTER(i),c_char_p)(obj,len(log),None,log)
        raise RuntimeError(log.value.decode(errors='replace'))
for typ,data in zip((0x8B31,0x8B30),shaders):
    shader=gl('glCreateShader',u,u)(typ)
    gl('glShaderSource',None,u,i,POINTER(c_char_p),POINTER(i))(shader,1,byref(c_char_p(data)),None)
    gl('glCompileShader',None,u)(shader)
    verify(shader,'Shader',0x8B81)
    gl('glAttachShader',None,u,u)(program,shader)
gl('glLinkProgram',None,u)(program)
verify(program,'Program',0x8B82)
print('GL compile/link OK', gl('glGetString',c_char_p,u)(0x1F01),hashlib.sha256(out.read_bytes()).hexdigest())
glfw.glfwTerminate()
