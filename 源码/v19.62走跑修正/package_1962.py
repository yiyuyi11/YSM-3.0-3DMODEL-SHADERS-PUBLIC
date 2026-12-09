from separate import *
from html import escape
from zipfile import ZipFile, ZIP_DEFLATED

stage = p.parent.parent/'output'/'v19.62-walk-run'
dist = stage/'package'
binary = dist/'payload'
jar = o/'installed.jar'
hook = 'com/elfmcys/ysm/format/parser/HumanoidImport.class'
implementation = 'com/elfmcys/ysm/format/parser/GarmentSurface.class'
assets = 'ysm/garment_surface/'


def peak(values):
    return max((part['peak'] for motion in values.values() for part in motion.values()
                if isinstance(part,dict)),default=-1)


def candidate_map():
    choices={}
    for i in target():
        for directory in (surf,refine,alt):
            record=directory/f'{i:02}.json'
            if not record.is_file():
                continue
            d=read(record)
            if not d.get('profile') or peak(d['after'])>10 or d['label'].startswith('anchor'):
                continue
            binary_file=directory/(f'{i:02}.pb' if d.get('revision') else d['profile']+'.pb')
            if binary_file.is_file() and (i not in choices or peak(d['after'])<peak(choices[i][0]['after'])):
                choices[i]=(d,binary_file)
    for i in (29,31):
        candidates=[(read(path),path.with_suffix('.pb')) for path in (q/'guard4').glob(f'{i}-*.json')
                    if path.with_suffix('.pb').is_file()]
        if not candidates:
            k=f'{i}-forward-1.46-shift'
            d=read(q/'guard3'/f'{k}.json')
            candidates=[(d,q/'guard3'/f'{k}.pb')]
        lowest_peak=min(peak(d['after']) for d,path in candidates)
        d,path=min((item for item in candidates if peak(item[0]['after'])<=lowest_peak+.25),
                   key=lambda item:grade(item[0]['after']))
        original=fields((o/f'{i:02}.pb').read_bytes())
        d.update(profile=sha(original[5][0]),mesh=sha(original[4][0]),label='base')
        choices[i]=(d,path)
    return choices


def verify(i,selection):
    d,spring=selection
    folder,asset=source(i)
    current=folder/'humanoid.json'
    original=current.read_bytes()
    cfg=json.loads(original)
    label=d['label']
    if label!='base':
        cfg.update(read(work/f'{i:02}-{label}.json')['changes'])
    # The catalog fingerprints the referenced file bytes. Whitespace refreshes
    # the compiled model without asking older importers to accept a new key.
    output=json.dumps(cfg,ensure_ascii=False,indent=2).encode()+b'\n \n'
    if output==original:
        output+=b'\n'
    with tempfile.TemporaryDirectory(dir=q) as tmp:
        td=Path(tmp)
        pb=importpb(i,label,td)
        source_fields=fields(pb.read_bytes())
        assert (sha(source_fields[5][0]),sha(source_fields[4][0]))==(d['profile'],d['mesh'])
        patched=td/'patched.pb'
        new=spring.read_bytes()
        patched.write_bytes(b''.join(field(5,new) if k==5 else raw for k,raw in pieces(pb.read_bytes())))
        before=measure(i,o/f'{i:02}.pb',td,full=True)
        after=measure(i,patched,td,full=True)
    ok=safe(before,after) and (i in (29,31) or peak(after)<=10)
    print(i,rows[i]['model'],peak(before),peak(after),ok,flush=True)
    return i,{'model':rows[i]['model'],'label':label,'before':before,'after':after,'selected':ok},(
        current.relative_to(root).as_posix(), original,output,d['profile'],d['mesh'],new)


def write_package():
    dist.mkdir(parents=True,exist_ok=True)
    report={}
    patches={}
    files=[]
    with ThreadPoolExecutor(4) as pool:
        for i,result,inputs in pool.map(lambda x:verify(*x),candidate_map().items()):
            report[i]=result
            if not result['selected']:
                continue
            rel,original,changed,spring_key,mesh_key,encoded=inputs
            dst=binary/rel;dst.parent.mkdir(parents=True,exist_ok=True);dst.write_bytes(changed)
            files.append(dict(path=rel,old=sha(original),new=sha(changed)))
            key=(spring_key,mesh_key)
            if key in patches and patches[key]!=encoded:
                raise ValueError('Two different patches for one source profile')
            patches[key]=encoded
    jar_rel='mods/'+next((p/'source').glob('*/mods/*.jar')).name
    target_jar=binary/jar_rel
    target_jar.parent.mkdir(parents=True,exist_ok=True)
    with ZipFile(jar) as source_jar, ZipFile(target_jar,'w',compression=ZIP_DEFLATED,compresslevel=6) as output:
        assert source_jar.read(hook)==(q/'import.orig').read_bytes()
        for entry in source_jar.infolist():
            output.writestr(entry,(q/'import.fixed').read_bytes() if entry.filename==hook else source_jar.read(entry))
        output.writestr(implementation,(q/'classes'/implementation).read_bytes())
        output.writestr(assets+'index.tsv',''.join(f'{a}\t{b}\n' for a,b in sorted(patches)))
        for (a,b),encoded in patches.items():
            output.writestr(assets+f'{a}_{b}.pb',encoded)
    files.insert(0,dict(path=jar_rel,old=sha(jar.read_bytes()),new=sha(target_jar.read_bytes())))
    (dist/'manifest.json').write_text(json.dumps(dict(files=files),ensure_ascii=False,indent=2),'utf8')
    (stage/'replay.json').write_text(json.dumps(report,ensure_ascii=False,indent=2),'utf8')
    (dist/'复测.json').write_bytes((stage/'replay.json').read_bytes())
    for name,mode in [('安装.cmd','install'),('校验客户端.cmd','check'),('还原.cmd','undo')]:
        cmd=f'@echo off\nsetlocal\ncd /d "%~dp0"\nwhere py >nul 2>&1\nif errorlevel 1 (\n  python install.py {mode} %*\n) else (\n  py -3 install.py {mode} %*\n)\npause\n'
        (dist/name).write_bytes(cmd.replace('\n','\r\n').encode('ascii'))
    shutil.copyfile(q/'install_1962.py',dist/'install.py')
    page=['<!doctype html><meta charset=utf-8><title>YSM v19.62 走跑复测</title><style>body{font:16px system-ui;max-width:1060px;margin:35px auto;padding:0 20px}table{border-collapse:collapse;width:100%}td,th{text-align:left;border-bottom:1px solid #ddd;padding:8px}small{color:#454e5d}</style><h1>YSM v19.62 走跑穿模修正</h1><p>先关闭测试客户端。使用 Python 3.11 或更新版本运行校验、安装和还原脚本。默认目标是 D:\\USTBL\\.minecraft\\versions\\测试，也可传入 --root 指定同版本实例。</p><p>深度表示相对绑定姿势、进入腿部碰撞代理的最大额外距离。每种动作抽取 65 帧，逐顶点检查所识别衣料区域。10 毫米为本次复测阈值，游戏画面仍需复核。</p><table><tr><th>模型</th><th>走路峰值，毫米</th><th>跑步峰值，毫米</th><th>本包结果</th></tr>']
    for i,r in sorted(report.items()):
        row=[escape(r['model'])]
        for mode in ('walk','run'):
            aa={mode:r['before'][mode]};bb={mode:r['after'][mode]}
            row.append(f'{peak(aa):.2f} → {peak(bb):.2f}')
        row.append('部分修正' if r['selected'] and peak(r['after'])>10 else '通过' if r['selected'] else '待复核')
        page.append('<tr>'+''.join(f'<td>{c}</td>' for c in row)+'</tr>')
    page.append('</table>')
    (dist/'安装说明和复测.html').write_text(''.join(page),'utf8')
    with ZipFile(stage/'YSM-v19.62-walk-run-fix.zip','w',ZIP_DEFLATED,compresslevel=6) as z:
        paths=[dist/x for x in ('安装说明和复测.html','校验客户端.cmd','安装.cmd','还原.cmd','install.py','manifest.json','复测.json')]
        paths.extend(binary/x['path'] for x in files)
        for path in paths:z.write(path,path.relative_to(dist).as_posix())

if __name__=='__main__':
    write_package()
