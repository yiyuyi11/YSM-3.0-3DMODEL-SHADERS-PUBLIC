from test import *
import struct
def variant(model):
    path=next(model.glob('*.vrm'));b=path.read_bytes();n,kind=struct.unpack_from('<II',b,12)
    doc=json.loads(b[20:20+n]);hum=doc['extensions']['VRMC_vrm']['humanoid']['humanBones']
    idx=hum['rightLowerArm']['node'];t=doc['nodes'][idx]['translation']
    doc['nodes'][idx]['translation']=[a*1.12 for a in t]
    data=json.dumps(doc,ensure_ascii=False,separators=(',',':')).encode()
    data+=b' '*((-len(data))%4);out=struct.pack('<4sIIII',b'glTF',2,len(b)-n+len(data),len(data),kind)
    path.write_bytes(out+data+b[n+20:])
if __name__=='__main__':
 old=(p/'stage-gen.args').read_text()
 for i,name in [('0','pelica'),('1','_刘莳皮肤')]:
  with tempfile.TemporaryDirectory(dir=o) as t:
   folder=Path(t)/'import-test';shutil.copytree(p/'stage-probes'/i,folder)
   dest=folder/'animations/main.animation.json'
   shutil.copyfile(Path('D:/USTBL/.minecraft/versions/测试/ysm/models')/name/'animations/main.animation.json',dest)
   args.write_text(old);reference=probe(folder,'shipped'+i)
   dest.unlink();args.write_text(old.replace('/original-runtime.jar','/auto-motion/ysm-import-motion-defaults.jar'))
   actual=probe(folder,'new'+i)
   diff=[k for k in reference.keys()|actual.keys() if reference.get(k)!=actual.get(k)]
   print(name,'all clip hashes',len(reference),'different',diff[:20],flush=True);assert not diff
   if i=='0':
    variant(folder)
    m=folder/'main.animation.json';doc=json.loads(m.read_bytes());custom={'loop':True,'animation_length':0.75,'bones':{'RightHand':{'rotation':[7,11,13]}}}
    doc['animations']['stage:plain_jump_arms']=custom;m.write_text(json.dumps(doc,ensure_ascii=False),encoding='utf8')
    generated=probe(folder,'novel')
    args.write_text(old);before=probe(folder,'novel-original')
    key='stage:plain_jump_arms'
    assert before[key]==generated[key] and 'stage:plain_jump_body' in generated and 'stage:plain_jump_body' not in before
    print('new arm proportion, custom animation preservation and missing defaults: passed',flush=True)
