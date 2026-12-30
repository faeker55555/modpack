"""Rebuild the workshop's ceramic, iron and glass models with integral texel UVs."""
from pathlib import Path
import json, struct, zlib
root=Path('src/main/resources')
mod='winter_workshop'
A=root/'assets'/mod
D=root/'data'/mod
def save(p,data):
    p.parent.mkdir(parents=True,exist_ok=True)
    p.write_text(json.dumps(data,ensure_ascii=False,indent=2)+'\n')
def png(name,rows):
    # Pad the atlas to a multiple of 16 without interpolating the painted pixels.
    if len(rows[0])==8:
        rows=[[c for color in row for c in (color,color)] for row in rows]
    if len(rows) in (8,24):
        rows=[row for row in rows for _ in range(2)]
    p=A/'textures/block'/('cozy_'+name+'.png')
    p.parent.mkdir(parents=True,exist_ok=True)
    def chunk(k,data):
        return struct.pack('>I',len(data))+k+data+struct.pack('>I',zlib.crc32(k+data))
    data=b''.join(b'\0'+b''.join(bytes.fromhex(c+('ff' if len(c)==6 else '')) for c in row) for row in rows)
    p.write_bytes(b'\x89PNG\r\n\x1a\n'+chunk(b'IHDR',struct.pack('>2I5B',len(rows[0]),len(rows),8,6,0,0,0))+chunk(b'IDAT',zlib.compress(data))+chunk(b'IEND',b''))
def art(name,rows,pal):
    png(name,[[pal[c] for c in row] for row in rows])
# Deliberate highlights on rolled edges. No noise.
for name,colors in {
    'iron':'23222a 373640 44464d 595b60 838283',
    'tin':'51494b 786c65 958879 b5a78d e8dabc',
    'brass':'7c4629 ad6a2d cf8b39 e9ae55 ffd987',
    'copper':'61342d 8c4632 ad5735 cc7748 fda975',
    'red':'631f28 942e30 b23a37 d04a40 ec7452',
    'cream':'b69978 dac4a1 ecd9b6 fff0cd fffff4',
    'fir':'112b28 1e4036 2c5e47 468469 8eb89a',
    'snow':'7793a9 98b5c3 bed5dc e4f2ee fffff4',
    'oak':'382426 563328 703d29 8c5434 b67743',
    'glass':'00000000 00000000 00000000 abdfed a6ced7',
    'glow':'ca6b2b e38c2d fcb849 ffd769 ffeea1'
}.items():
    pal=colors.split()
    rows=[]
    for y in range(16):
        row=[]
        for x in range(16):
            val=2
            if y%8==0: val=3
            if y%8==7: val=1
            if (x+y*2)%16 in (6,7) and y in (1,5,10,14): val=3
            if name=='oak': val=[2,2,1,2,3,2,2,1][(y+(1 if x in (4,5,6) else 0))%8]
            if name=='glass':
                val=4 if y==0 and x in [0,1,2,9,10] else 3 if (x,y) in [(1,3),(1,4),(2,2),(10,6),(11,5)] else 0
            row.append(pal[val])
        rows.append(row)
    png(name,rows)
# Thin blue blown glass with a broken glint along the left edge.
png('crystal',[[('f2ffffcb' if (x,y) in ((2,2),(2,3),(3,1),(12,6)) else
                 'b3e4fa50' if x in (0,15) or y==0 else 'bee9f417') for x in range(16)] for y in range(16)])
art('tile',['rrrrrrrr','rrrrrrrr','rrrrrrrr','rrrrrrrr','rrrrrrrr','rrrrrrrr','rrrrrrrr','rrrrrrrr','rrrrrrrr','rrrrrrrr','wwwwwwww','drrwwrrd','drwwwwrd','drrwwrrd','dwwrrwwd','dddddddd'],{'r':'b32d34','d':'82232b','w':'ffebbc'})
art('cocoa',['78888777','87667788','87665568','76565667','76656668','87666568','88766678','78888887'],dict(zip('5678','48231f 653528 824b33 b27349'.split())))
# A coal bed and two flame frames
rows=[]
for k in range(3):
    flames=[(1,3,2,4,1,2,1,3),(1,2,3,2,1,4,2,1),(2,1,4,2,2,3,1,2)][k]
    for y in range(8):
        rows.append(['28191c' if y<3 else ['47201d','ac3519','ef6519','ffa427','ffda63','fff5ad'][max(0,flames[x]-7+y+1)] for x in range(8)])
png('fire',rows)
save(A/'textures/block/cozy_fire.png.mcmeta',{'animation':{'frametime':4,'interpolate':True}})
# Panoramas of an engine and a village on the illuminated drum
for name,rows in {
'rail':['.....*......*...','..*....##.......','......#.....*...','.###.#......###.','.#.#.##.....#.#.','#######.###.####','.#..#...#.#..#..','################'],
'hamlet':['.*......*.....*.','....#......#....','...###...#.##...','.#.###..#####.#.','######..#.#.####','.###.#..#####.#.','..#..#..#####.#.','################']
}.items():
    pal={'#':'472929','*':'fffad3'}
    png(name,[[pal.get(c,['ce6a30','eb963d','ffc45e','ffdc83','ffdf92','ffcc6b','ef9633','d1722b'][i]) for c in r] for i,r in enumerate(rows)])
elements=[]
def box(tex,x,y,z,X,Y,Z,uv=None,rot=None):
    f={}
    for d,w,h in [('north',X-x,Y-y),('south',X-x,Y-y),('east',Z-z,Y-y),('west',Z-z,Y-y),('up',X-x,Z-z),('down',X-x,Z-z)]:
        f[d]={'texture':'#'+tex,'uv':uv or [0,0,max(1,round(w)),max(1,round(h))]}
    b={'from':[x,y,z],'to':[X,Y,Z],'faces':f}
    if rot: b['rotation']={'origin':[8,8,8],'axis':'y','angle':rot}
    elements.append(b)
def rim(t,r,y,Y,corner=1):
    a=8-r;b=8+r
    box(t,a+corner,y,a,b-corner,Y,b)
    for x in (a,b-corner):box(t,x,y,a+corner,x+corner,Y,b-corner)
def model(id,particle,item=False):
    keys={f['texture'][1:] for e in elements for f in e['faces'].values()}|{particle}
    textures={k:f'{mod}:block/cozy_{k}' for k in sorted(keys)}
    data={'parent':'minecraft:block/block','render_type':'minecraft:translucent' if id in ('snow_globe','lantern_theatre') else 'minecraft:cutout','textures':dict(textures,particle='#'+particle),'elements':elements}
    save(A/('models/item' if item else 'models/block')/(id+'.json'),data)
def block(id,variants,axis=False):
    states={}
    for key,sub in variants.items():
        for i,d in enumerate(['north','east','south','west'] if axis else ['']):
            states[','.join(filter(bool,[key,'facing='+d if d else '']))]={'model':mod+':block/'+sub,'y':90*i}
    save(A/'blockstates'/(id+'.json'),{'variants':states})
    save(D/'loot_table/blocks'/(id+'.json'),{'type':'minecraft:block','pools':[{'rolls':1,'entries':[{'type':'minecraft:item','name':mod+':'+id}],'conditions':[{'condition':'minecraft:survives_explosion'}]}]})
def item(id,parent,small=False):
    data={'parent':mod+':block/'+parent}
    if small:
        data['display']={'gui':{'rotation':[25,210,0],'translation':[0,6,0],'scale':[1.55]*3},
            'ground':{'translation':[0,4,0],'scale':[.8]*3}}
        for d in ('right','left'):
            data['display']['firstperson_'+d+'hand']={'rotation':[0,30,0],'translation':[1,6,0],'scale':[1]*3}
            data['display']['thirdperson_'+d+'hand']={'rotation':[70,20,0],'translation':[0,5,2],'scale':[.8]*3}
    save(A/'models/item'/(id+'.json'),data)
for id in ['mug','hot_chocolate']:
    elements.clear()
    rim('cream',3,0,1)
    for z in [4.5,10.5]: box('tile',5,1,z,11,6,z+1,[2,11,14,16])
    for x in [4.5,10.5]: box('red',x,1,5.5,x+1,6,10.5)
    for z in [4.4,10.4]:box('cream',5,6,z,11,7,z+1.2)
    for x in [4.4,10.4]:box('cream',x,6,5.6,x+1.2,7,10.4)
    for y in [1.5,5]:box('red',11.5,y,7,13.5,y+1,9)
    box('red',13.5,2,7,14.5,5.5,9)
    if id=='hot_chocolate':
        box('cocoa',5.5,5.8,5.5,10.5,6.35,10.5,[0,0,16,16])
        box('cream',6,6.35,7,7.5,7.25,8.5)
        box('cream',8.5,6.35,8.5,10,7,10)
    model(id,'red');block(id,{'':id},True);item(id,id,True)
for lit in [True,False]:
    elements.clear()
    for x in [2,12]:
        for z in [2,12]:
            box('iron',x,0,z,x+2,4,z+2)
            box('brass',x,0,z,x+2,1,z+2)
    rim('iron',7,2,3)
    box('iron',2,3,2,14,13,14)
    for x in [2,13]:
        for z in [2,13]:
            box('tin',x-.15,3,z-.15,x+1.15,13,z+1.15)
    for y in [3,11.8]:box('brass',3,y,1.3,13,y+1,2)
    box('tin',3,4,1.4,13,11.8,2)
    box('fire' if lit else 'iron',4,5,1.1,12,11,1.4,[0,4,16,16])
    for x in (5,7.75,10.5):box('iron',x,5,.8,x+.5,11,1.1)
    box('brass',12,7,.4,14,9,1.4)
    rim('iron',7.4,13,14)
    rim('copper',4.5,14,14.5)
    rim('iron',3.5,14.5,15)
    box('iron',6,14,11,10,16,15)
    box('tin',5.8,15.2,10.8,10.2,16,15.2)
    model('stove_on' if lit else 'stove_off','iron')
block('cast_iron_stove',{'lit=true':'stove_on','lit=false':'stove_off'},True)
item('cast_iron_stove','stove_on')
elements.clear()
rim('iron',7,0,1,2);rim('brass',6,1,2,2);rim('fir',5,2,3)
rim('brass',6,3,4,2);rim('brass',6,12,13,2);rim('fir',7,13,14,2)
rim('copper',5,14,15);rim('brass',2,15,16)
for x in [2,13]:
    for z in [2,13]:box('brass',x,3,z,x+1,13,z+1)
box('crystal',2.2,4,2.2,13.8,12,13.8,[0,0,16,16])
for y in [4.1,11.4]:
    for k in (2,13.4):
        box('tin',3,y,k,13,y+.5,k+.6)
        box('tin',k,y,3,k+.6,y+.5,13)
for x in [2,13]:
    for z in [2,13]:
        for y in (4,11):box('copper',x-.15,y,z-.15,x+1.15,y+1,z+1.15)

model('lantern_theatre','fir');block('lantern_theatre',{'':'lantern_theatre'})
shell=elements.copy();elements.clear()
for x in [4.1,11.7]:box('hamlet',x,4,4.1,x+.2,12,11.9,[0,0,16,16])
for z in [4,11.8]:box('rail',4,4,z,12,12,z+.2,[0,0,16,16])
model('silhouettes','brass')
elements.extend(shell);model('lantern_theatre','fir',True)
elements.clear()
rim('oak',6,0,1,2);rim('red',5.5,1,3,1.5);rim('brass',6,3,3.8,2);rim('snow',5,3.8,4.25,1)
box('brass',6,1,2,10,3,2.6)
for y,Y,r in [(4.25,5,5.5),(5,7,6.5),(7,12,7),(12,14,6),(14,15,4.5),(15,15.5,3)]:
    a,b=8-r,8+r
    for z in [a,b-.05]:box('crystal',a+1.5,y,z,b-1.5,Y,z+.05,[0,0,16,16])
    for x in [a,b-.05]:box('crystal',x,y,a+1.5,x+.05,Y,b-1.5,[0,0,16,16])
    # Small corner facets round off the stepped profile.
    for x in (a+.75,b-.75):
        for z in (a+.75,b-.75):
            box('crystal',x-1.06,y,z-.03,x+1.06,Y,z+.03,[5,6,9,10])
            elements[-1]['rotation']={'origin':[x,8,z],'axis':'y','angle':45 if (x-8)*(z-8)>0 else -45}
box('crystal',5,15.5,5,11,15.55,11,[0,0,16,16])
model('snow_globe','oak');block('snow_globe',{'':'snow_globe'})
shell=elements.copy();elements.clear()
box('red',5,4.25,6,9,7.75,10)
box('oak',6.5,4.25,5.9,7.5,6.5,6)
for x in [5.3,7.8]:box('glow',x,5.75,5.85,x+.9,6.9,6)
for z in (6.4,8.4):box('glow',8.95,5.75,z,9.1,6.9,z+1)
for i in range(3):
    box('oak',4.3+i,7.75+i,5.5,9.7-i,8.75+i,10.5)
    for x in [4.25+i,8.55-i]:box('snow',x,8.75+i,5.5,x+1.2,9.2+i,10.5)
box('snow',6,10.75,5.5,8,11.25,10.5)
box('copper',7.6,9,8.5,8.6,11.6,9.5)
for x,z,n in [(10.5,9,3),(10.5,6.5,2),(5,10.5,2)]:
    box('oak',x-.5,4.25,z-.5,x+.5,6,z+.5)
    for i in range(n):
        r=1.55-i*.42
        box('fir',x-r,5+i*2,z-r,x+r,6.6+i*2,z+r)
        box('snow',x-r,6.6+i*2,z-r,x+r,7+i*2,z+r)
    box('brass',x-.35,5+n*2,z-.35,x+.35,6+n*2,z+.35)
model('village','snow');elements.extend(shell);model('snow_globe','oak',True)
elements.clear();box('snow',7.81,7.81,7.81,8.19,8.19,8.19);model('flake','snow')
def craft(id,pattern,**ingredients):
    save(D/'recipe'/(id+'.json'),{'type':'minecraft:crafting_shaped','pattern':pattern,'key':{k:{'item':v} for k,v in ingredients.items()},'result':{'id':mod+':'+id}})
craft('mug',['BBD',' B '],B='minecraft:brick',D='minecraft:red_dye')
craft('cast_iron_stove',[' I ','ICI','B B'],I='create:iron_sheet',B='minecraft:iron_nugget',C='minecraft:campfire')
craft('lantern_theatre',[' B ','GLG',' S '],B='create:brass_sheet',G='minecraft:glass_pane',L='minecraft:lantern',S='create:shaft')
craft('snow_globe',[' G ','GTG','PSP'],G='minecraft:glass_pane',T='minecraft:spruce_sapling',P='minecraft:spruce_slab',S='minecraft:snowball')
save(D/'recipe/filling/hot_chocolate.json',{'type':'create:filling','ingredients':[{'item':mod+':mug'},{'type':'neoforge:single','amount':250,'fluid':'create:chocolate'}],'results':[{'id':mod+':hot_chocolate'}]})
for lang,names in [('en_us',['Holly Mug','Hot Chocolate','Cast Iron Stove','Lantern Theatre','Clockwork Snow Globe']),('ru_ru',['Праздничная кружка','Горячий шоколад','Чугунная печка','Фонарь-театр','Заводной снежный шар'])]:
    values={'block.'+mod+'.'+i:v for i,v in zip(['mug','hot_chocolate','cast_iron_stove','lantern_theatre','snow_globe'],names)}
    values['tab.winter_workshop']='Create: Winter Workshop' if lang=='en_us' else 'Create: Зимняя мастерская'
    save(Path('parts/cozy')/(lang+'.json'),values)
save(Path('parts/cozy/tags/minecraft/block/mineable/pickaxe.json'),{'values':[mod+':'+i for i in ['mug','hot_chocolate','cast_iron_stove','snow_globe','lantern_theatre']]})
