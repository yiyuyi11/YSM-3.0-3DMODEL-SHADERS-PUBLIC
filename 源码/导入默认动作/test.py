import tempfile,subprocess,shutil,os,json
from pathlib import Path
p=Path.cwd();o=p/'auto-motion'
runtime=o/'ysm-import-motion-defaults.jar';args=o/'probe.args'
args.write_text((p/'stage-gen.args').read_text().replace(str(p.as_posix())+'/original-runtime.jar',runtime.as_posix()))
def probe(root,idx):
 log=o/(idx+'.log');report=o/(idx+'.tsv')
 with log.open('wb') as dst:
  result=subprocess.run(['C:/Program Files/Java/jdk-21/bin/java.exe','@'+str(args),report,root],stdout=dst,stderr=dst,env=dict(os.environ,YSM_NATIVE_PATH=str(p/'ysm.dll')))
 if result.returncode:
  print(log.read_text(encoding='utf8',errors='replace')[-4000:]);raise SystemExit(result.returncode)
 print([s for s in log.read_text(encoding='utf8',errors='replace').splitlines() if 'motion defaults:' in s],flush=True)
 return {s.split('\t')[1]:s.split('\t')[-1] for s in Path(str(report)+'.clips').read_text(encoding='utf8').splitlines()}
if __name__=='__main__':
 for i in ('0','1'):
  with tempfile.TemporaryDirectory(dir=o) as td:
   model=Path(td)/'NewCharacter'
   shutil.copytree(p/'stage-probes'/i,model,ignore=shutil.ignore_patterns('animations'))
   generated=probe(model,'plain'+i)
   name='pelica' if i=='0' else '_刘莳皮肤'
   original=Path('D:/USTBL/.minecraft/versions/测试/ysm/models')/name/'animations/main.animation.json'
   dest=model/'animations/main.animation.json';dest.parent.mkdir();shutil.copyfile(original,dest)
   with_overlay=probe(model,'overlay'+i)
   clips=json.loads(original.read_bytes())['animations']
   stages=[k for k in clips if k.startswith('stage:')]
   diffs=[k for k in stages if generated.get(k)!=with_overlay.get(k) or k not in generated]
   print('stage matches',len(stages)-len(diffs),'/',len(stages),'diffs',diffs,flush=True)
   assert not diffs
