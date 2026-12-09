import json,re,sys,hashlib,zipfile
from pathlib import Path
root=Path('D:/USTBL/.minecraft/versions/测试/ysm/models')
data=json.loads(Path('materials.json').read_text('utf8'))
accept=re.compile(r'cloth|skirt|dress|gown|jacket|shirt|weave|fabric|trouser|pants|sleeve|scarf|ribbon|cape|hoodie|coat|uniform|sweater|lace|apron|kimono|innerwear|underwear|suit|泳装|帆布|衬|衫|袍|裙|袖|衣|围巾|围兜|斗篷|披风|披肩|面纱|缎带|后摆|前摆|内摆|外摆|纱|裤|リボン|スカート|マント|ワンピース',re.I)
deny=re.compile(r'gold|metal|iron|pearl|deco|belt|buckle|shoe|boot|leather|latex|leather|glass|jewel|gem|armor|armour|chain|badge|nail|eye|hair|skin|sock|stocking|button|zipper|plastic|accessor|fur|bracelet|brace|necklace|earring|shoelace|bangle|weapon|crystal|strap|glove|bandage|ring|spike|handle|hide|shadow|outline|skin|肌|皮革|皮带|金|银|银色|铁|铜|钢|钻|靴|鞋|袜|手套|珠|水晶|饰|扣|链|甲|拉链|描边|翅膀|眼|头发|皮肤|隐藏|隐形|武器|发带|臂环|爪|毛绒|毛领',re.I)
rows={};before={}
for name,materials in data.items():
 if 'pelica' in name.casefold() or '佩丽卡' in name:continue
 selected=sorted({m for m,t in materials if accept.search(m) and not deny.search(m)})
 rows[name]=selected
 if not selected:print('unresolved',name,','.join(m for m,t in materials if not deny.search(m))[-450:])
 if not selected:continue
 src=root/name/'humanoid.json'
 raw=src.read_bytes() if src.exists() else b'{}'
 cfg=json.loads(raw.decode('utf-8-sig'))
 cfg['woven_materials']=selected
 out=Path('payload')/name/'humanoid.json';out.parent.mkdir(exist_ok=True,parents=True)
 out.write_text(json.dumps(cfg,ensure_ascii=False,indent=2)+'\n',encoding='utf8')
 before[name]=hashlib.sha256(raw).hexdigest() if src.exists() else None
Path('selection.json').write_text(json.dumps(rows,ensure_ascii=False,indent=2),encoding='utf8')
Path('before.json').write_text(json.dumps(before,ensure_ascii=False),encoding='utf8')
print('marked',len(before),'of',len(rows),'entries',sum(map(len,rows.values())))

