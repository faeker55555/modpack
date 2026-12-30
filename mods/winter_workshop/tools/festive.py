"""Generate Winter Workshop parcels, ornaments and recipes with only Python's standard library."""
from pathlib import Path
import json, struct, zlib, copy

N = 'winter_workshop:'
base = Path(__file__).resolve().parents[1]
resources = base / 'src/main/resources'
assets = resources / 'assets/winter_workshop'
data = resources / 'data/winter_workshop'
parts = base / 'parts/festive'


def write(file, value):
    path = Path(str(file) + '.json')
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n')


def png(file, pixels):
    def chunk(name, body):
        return struct.pack('>I',len(body)) + name + body + struct.pack('>I', zlib.crc32(name + body))
    def rgba(s):
        return bytes.fromhex(s + 'ff' if s else '00000000')
    path = assets / ('textures/' + file + '.png')
    path.parent.mkdir(parents=True, exist_ok=True)
    image = b''.join(b'\0' + b''.join(map(rgba, row)) for row in pixels)
    path.write_bytes(b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', struct.pack('>IIBBBBB', 16,16,8,6,0,0,0))
                     + chunk(b'IDAT', zlib.compress(image,9)) + chunk(b'IEND', b''))


palettes = {
    'cranberry':'4e202e 7f2234 aa2d3e c64443 e75f50 ff9a67',
    'pine':'153234 22453e 316448 417f54 639b60 99b872',
    'juniper':'0e3332 184137 275c49 377458 4e9266 80ad74',
    'navy':'1e283e 233a54 305775 3d718e 5096a6 87c1c6',
    'brass':'553129 93542c ca8133 e9ad4b ffda7e fff2ac',
    'gold':'7b3724 b45726 d98d34 f3b73c ffd768 fff7b5',
    'ruby':'48192a 751932 9f2031 d43435 f04a42 ff8c69',
    'cream':'74442d ad6b43 d79352 eaba75 f4d591 fff3c4',
    'ribbon':'50192a 7a2130 ad2634 d1433e eb654f ffab73',
    'bark':'2d2026 53302b 714033 965633 af7651 cd9b6c'
}
for key, value in palettes.items():
    palettes[key] = value.split()


def material(name, pal, paint):
    png('block/f_' + name, [[palettes[pal][paint(x,y)] for x in range(16)] for y in range(16)])


def paper(x,y):
    a,b = (x+3)%6, (y+3)%6
    if a==2 and b==2: return 5
    if (a==2 and b in (1,3)) or (b==2 and a in (1,3)): return 4
    if a==5 and b==5: return 2
    return 3


def leaf(x,y):
    u = (x+y)%5
    return (3,2,4,3,2)[u] if x%4 else (2,1,3,3,2)[u]


def silk(x,y):
    return 4 if x%4 == 0 else (3 if (x+y)%6 else 2)


def enamel(x,y):
    return (3,4,3,2,3,4,4,3,3,2,3,4,3,3,2,2)[(x+y//4)%16]


for p in ('cranberry','navy','pine'):
    material(p,p,paper)
for p in ('gold','cream','ribbon'):
    material(p,p,silk)
for p in ('brass','ruby','bark'):
    material(p,p,enamel)
material('fir','juniper',leaf)
material('needles','pine',leaf)
material('weave','cranberry',lambda x,y: 2 if (x+2*y)%5==1 else 3)
material('hem','cream',lambda x,y: 3 if (x+y)%3==0 else 4)
material('dark','bark',lambda x,y: 1 if y%3 else 2)
material('shadow','cranberry',lambda x,y: 1 if x%4 else 2)
material('leafshade','juniper',lambda x,y: 1+x%2)
material('metalshade','brass',lambda x,y: 1 if x%4 else 2)
material('glint','cream',lambda x,y: 5)
material('light','brass',lambda x,y: 5 if x%4==1 else 4)
png('block/filament', [['ffffff' if x<12 and y>2 else 'e8e8e8' for x in range(16)] for y in range(16)])

# Explicit UV extents preserve the material's grid on all six faces.
def box(parts, a,b,mat,rot=None):
    x,y,z = a
    X,Y,Z = b
    uv = {'up':[x,z,X,Z],'down':[x,z,X,Z],'west':[z,16-Y,Z,16-y],
          'east':[z,16-Y,Z,16-y],'north':[x,16-Y,X,16-y],'south':[x,16-Y,X,16-y]}
    part = {'from':list(a),'to':list(b),'faces':{}}
    for side, rect in uv.items():
        name = mat if isinstance(mat,str) else mat.get(side,mat['all'])
        part['faces'][side] = {'texture':'#'+name,'uv':[max(0,min(i,16)) for i in rect]}
    if rot:
        axis, angle, origin = rot
        part['rotation'] = {'axis':axis, 'angle':angle, 'origin':list(origin)}
    parts.append(part)


def shifted(model, delta):
    result = copy.deepcopy(model)
    for part in result:
        for key in ('from','to'):
            part[key] = [round(a+b,3) for a,b in zip(part[key],delta)]
        if 'rotation' in part:
            part['rotation']['origin'] = [round(a+b,3) for a,b in zip(part['rotation']['origin'],delta)]
    return result


def model(name, boxes, inv=False, scale=1, pitch=18, yaw=150):
    names = sorted({f['texture'][1:] for part in boxes for f in part['faces'].values()})
    tex = {n:N+'block/f_'+n for n in names}
    tex['particle'] = tex[boxes[0]['faces']['north']['texture'][1:]]
    obj = {'parent':'minecraft:block/block','textures':tex,'elements':boxes}
    if inv:
        obj['display'] = {'gui':{'rotation':[pitch,yaw,0],'scale':[scale]*3},
                          'ground':{'translation':[0,2,0],'scale':[.42*scale]*3},
                          'firstperson_righthand':{'rotation':[0,35,0],'scale':[.56*scale]*3},
                          'firstperson_lefthand':{'rotation':[0,35,0],'scale':[.56*scale]*3},
                          'thirdperson_righthand':{'rotation':[20,30,0],'translation':[0,2,0],'scale':[.39*scale]*3},
                          'thirdperson_lefthand':{'rotation':[20,30,0],'translation':[0,2,0],'scale':[.39*scale]*3}}
    write(assets/('models/' + ('item/' if inv else 'block/') + name), obj)


def loot(name, gift=False):
    entry = {'type':'minecraft:item','name':N+name}
    if gift:
        entry['functions'] = [{'function':'minecraft:copy_components','source':'block_entity',
                               'include':['minecraft:container','minecraft:custom_name']}]
    write(data/('loot_table/blocks/'+name), {'type':'minecraft:block','pools':[{'rolls':1,'entries':[entry]}]})


def bow(parts,y,z,mat,center,dx=0):
    # Raised ribbon loops retain open space between the upper and lower folds.
    for sign in (-1,1):
        cx = 8+dx
        def loop(lo,hi,base,top):
            x1,x2 = sorted([cx+sign*lo,cx+sign*hi])
            box(parts, (x1,y+base,z-1),(x2,y+top,z+1),mat,('z',sign*22.5,(cx,y+1,z)))
        loop(.7,4,.2,.9)
        loop(.5,4,1.8,2.5)
        loop(3.3,4,.9,1.8)
    box(parts,(6.8+dx,y,z-1.3),(9.2+dx,y+2.35,z+1.3),center)


def gift(name, paper, band):
    p = []
    box(p,(2.5,0,2.5),(13.5,1,13.5),'dark')
    box(p,(2.5,1,2.5),(13.5,8,13.5),paper)
    box(p,(2.4,7.5,2.4),(13.6,8,13.6),'dark')
    box(p,(7,.2,2.35),(9,8,13.65),band)
    box(p,(2.35,.2,7),(13.65,8,9),band)
    # Parchment tag with brass eyelet, facing north and south.
    for z in [2.28,13.58]:
        box(p,(4,4,z),(6,7,z+.14),'hem',('z',-22.5,(5,7,8)))
        box(p,(4.65,6,z-.04),(5.4,6.7,z+.18),'metalshade')
    for sealed in (False,True):
        body = copy.deepcopy(p)
        if sealed:
            box(body,(2,8,2),(14,8.35,14),'metalshade')
            box(body,(2,8.35,2),(14,10,14),paper)
            box(body,(7,8,1.9),(9,10.15,14.1),band)
            box(body,(1.9,8,7),(14.1,10.2,9),band)
            bow(body,10.15,8,band,'brass')
            model(name,shifted(body,(0,1.4,0)),True,.9,23,145)
        else:
            box(body,(2.4,8,2.4),(13.6,8.2,13.6),'dark')
            for z in [2.3,12.7]:
                box(body,(2.3,8.2,z),(13.7,9.2,z+1),paper)
            for x in [2.3,12.7]:
                box(body,(x,8.2,3.3),(x+1,9.2,12.7),paper)
        model(name if sealed else name+'_open',body)
    gift_state(name)


def gift_state(name):
    write(assets/('blockstates/'+name),{'variants':{'sealed=false':{'model':N+'block/'+name+'_open'},
                                                   'sealed=true':{'model':N+'block/'+name}}})
    loot(name,True)


gift('red_gift','cranberry','gold')
gift('blue_gift','navy','cream')
gift('green_gift','pine','ribbon')


def sack():
    p = []
    for x,y,z,X,Y,Z,m in [(3,0,3,13,1,13,'shadow'),(2,1,3,14,8,13,'weave'),
                          (3,1,2,13,8,14,'weave'),(3,8,3,13,10,13,'weave'),
                          (4,10,4,12,11,12,'weave'),(5,11,5,11,12,11,'gold'),
                          (4,12,4,12,13,12,'shadow')]:
        box(p,(x,y,z),(X,Y,Z),m)
    for z in [1.87,13.93]:
        for x,y in [(8,6),(7,5),(8,5),(9,5),(8,4),(8,3),(6,5),(10,5),(8,7)]:
            box(p,(x-.5,y-.5,z),(x+.5,y+.5,z+.2),'hem')
    for x in (2.91,12.06):
        box(p,(x,1,1.92),(x+1,8,14.08),'shadow')
    for sealed in (True,False):
        body = copy.deepcopy(p)
        for z in [3.5,11.5]:
            box(body,(3.5,13,z),(12.5,14.5,z+1),'hem')
        for x in [3.5,11.5]:
            box(body,(x,13,4.5),(x+1,14.5,11.5),'hem')
        if sealed:
            box(body,(4.5,13,4.5),(11.5,14,11.5),'weave')
            bow(body,10.5,3.85,'gold','brass')
            model('gift_sack',shifted(body,(0,.6,0)),True,.92,20,161)
        model('gift_sack' if sealed else 'gift_sack_open',body)
    gift_state('gift_sack')


sack()

def ornament(name, p, depth, scale, dy=0, hook=0):
    # Wall variants are vertical, while the top loop and wall bracket meet the branch.
    model(name, shifted(p,(0,dy,0)), True, scale, 14, 158)
    wall = shifted(p,(0,0,8-depth))
    floor = shifted(p,(0,-min(e['from'][1] for e in p),0))
    ceil = shifted(p,(0,16-max(e['to'][1] for e in p),0)) if not hook else shifted(p,(0,3,0))
    if hook:
        box(wall,(7.55,11.8,16-depth),(8.45,12.65,16),'brass')
        box(wall,(7,11,15),(9,13,16),'metalshade')
        box(ceil,(7.6,hook+3,7.6),(8.4,16,8.4),'gold')
        box(ceil,(7,15.4,7),(9,16,9),'metalshade')
    else:
        box(ceil,(7.5,13,7.5),(8.5,16,8.5),'bark')
    model(name,wall)
    model(name+'_down',ceil)
    model(name+'_up',floor)
    variants = {'facing='+face:{'model':N+'block/'+name,'y':i*90}
                for i,face in enumerate(['north','east','south','west'])}
    for face in ['down','up']:
        variants['facing='+face] = {'model':N+'block/'+name+'_'+face}
    write(assets/('blockstates/'+name),{'variants':variants})
    loot(name)


def bauble():
    p = []
    box(p,(6,4,6),(10,10,10),'ruby')
    box(p,(5,5,6),(11,9,10),'ruby')
    box(p,(6,5,5),(10,9,11),'ruby')
    box(p,(5,6,5),(11,8,11),'ruby')
    box(p,(5.85,10,6.6),(10.15,10.6,9.4),'metalshade')
    box(p,(6.6,10.6,6.6),(9.4,11.4,9.4),'brass')
    box(p,(7.55,11.4,7.55),(8.45,12.6,8.45),'gold')
    for z in [4.9,10.96]:
        box(p,(6.15,7.9,z),(7.15,8.85,z+.14),'glint')
        box(p,(7.15,7.4,z),(7.7,7.9,z+.14),'hem')
        box(p,(6,5.3,z),(10,6,z+.14),'shadow')
    for x in [4.9,10.96]:
        box(p,(x,7.9,6.15),(x+.14,8.85,7.15),'glint')
        box(p,(x,5.3,6),(x+.14,6,10),'shadow')
    ornament('glass_bauble',p,3.55,1.66,0,12.6)


def bell():
    p = []
    for r,y,top,m in [(1,3.6,5.4,'dark'),(3.65,5,5.8,'brass'),
                      (3.3,5.8,6.2,'metalshade'),(2.85,6.2,7,'light'),
                      (2.4,7,9.65,'brass'),(1.95,9.65,10.3,'light'),(1.3,10.3,10.9,'brass')]:
        cut = min(.8,r*.32)
        box(p,(8-r+cut,y,8-r),(8+r-cut,top,8+r),m)
        box(p,(8-r,y+.015,8-r+cut),(8+r,top-.015,8+r-cut),m)
    for x in (6.9,8.5):
        box(p,(x,10.9,7.5),(x+.6,12.6,8.5),'metalshade')
    box(p,(7.5,12,7.5),(8.5,12.6,8.5),'gold')
    ornament('brass_bell',p,3.9,1.55,0,12.6)


def star():
    p = []
    for i,r in enumerate([.5,1.5,3.5,2.5,4.5,2.5,3.5,1.5,.5]):
        y = 11.5-i
        box(p,(8-r,y,7.5),(8+r,y+1,8.5),'gold')
    box(p,(6.5,6.5,7.25),(9.5,9.5,8.75),'light',('z',45,(8,8,8)))
    box(p,(7,7,7),(9,9,9),'cream')
    box(p,(7.5,7.5,6.8),(8.5,8.5,9.2),'glint')
    ornament('paper_star',p,2.2,1.44,0,12.5)


def greenery():
    p = []
    for x,y,r in [(8,13,2),(11,12,2),(13,9.5,2),(13,6.5,2),(11,4,2),
                  (8,3,2),(5,4,2),(3,6.5,2),(3,9.5,2),(5,12,2)]:
        box(p,(x-r,y-r,7.5),(x+r,y+r,9),'leafshade')
    for i,(x,y) in enumerate([(7,13),(10,13),(12,11),(13,8),(12,5),
                              (10,3),(7,3),(4,5),(3,8),(4,11)]):
        z = 6.35 + (i%2)*.15
        box(p,(x-1.6,y-1.6,z),(x+1.6,y+1.6,8.25),'fir' if i%2 else 'needles',
            ('z',22.5 if i%2 else -22.5,(x,y,8)))
    for x,y,m in [(5,11,'ruby'),(4,10,'ribbon'),(11,10,'light'),(12,7,'ruby'),
                  (11,6,'ribbon'),(4,6,'brass'),(8,13,'ruby'),(9,12,'ribbon')]:
        box(p,(x-.6,y-.6,5.6),(x+.6,y+.6,6.9),m)
    bow(p,2,5.9,'ribbon','brass')
    ornament('wreath',p,1.2,1.03)
    q = []
    box(q,(7.5,4,7.4),(8.5,12,8.5),'bark')
    for i in range(3):
        y = 5+i*2
        for sign in (-1,1):
            box(q,(7, y, 7-i*.1),(9, y+5-i*.45, 8.8),'fir' if i%2 else 'needles',
                ('z',sign*45,(8,y,8)))
    for x,y in [(6.5,7.5),(8.5,7),(7.5,8.5)]:
        box(q,(x-.65,y-.65,5.9),(x+.65,y+.65,7.4),'ruby')
    box(q,(6.9,4.5,7),(9.1,5.5,9),'gold')
    ornament('spruce_sprig',q,1.1,1.36)


def switch():
    p = []
    box(p,(6,6,14.4),(10,10,16),'metalshade')
    box(p,(6.35,6.35,13.8),(9.65,9.65,14.4),'brass')
    box(p,(7,7,13),(9,9,13.8),'dark')
    box(p,(7.5,7,12.6),(8.5,8,13),'ruby')
    model('garland_switch',p)
    variants = {'facing='+face:{'model':N+'block/garland_switch','y':i*90}
                for i,face in enumerate(['north','east','south','west'])}
    for face,rot in [('up',270),('down',90)]:
        variants['facing='+face] = {'model':N+'block/garland_switch','x':rot}
    for name in ['festive_garland','warm_garland']:
        write(assets/('blockstates/'+name),{'variants':variants})
        loot(name)


bauble()
bell()
star()
greenery()
switch()

def icon(name, rows):
    colors = dict(zip('oacnrgwbyhl', ['311e26','713133','a93a3a','d44b42','f5865e','c87d35',
                                     'ffdda2','458065','ffbb55','fff7cf','759798']))
    assert len(rows)==16 and all(len(row)==16 for row in rows), (name,[(r,len(r)) for r in rows])
    png('item/'+name, [[colors.get(c) for c in row] for row in rows])
    write(assets/('models/item/'+name),{'parent':'minecraft:item/generated','textures':{'layer0':N+'item/'+name}})


icon('wrapping_paper',[
    '................',
    '.........oooo...',
    '.......oorrnno..',
    '.....oorrnnncco.',
    '...oorrnnwnccao.',
    '.oorrnnnwwwcaao.',
    'ornnrwnnnwccao..',
    'onnnwwwccccao...',
    'occcnwcccaao....',
    '.oacccccaoooo...',
    '..oacaaoowhwo...',
    '...ooaowhwgwo...',
    '....oowhwggwo...',
    '.....oggwhwo....',
    '......ooooo.....',
    '................'])
icon('ribbon',[
    '................',
    '......oooo......',
    '....oogwwgoo....',
    '...ogwhhhwwgo...',
    '...owwgoagwgo...',
    '...ocgwggwgco...',
    '...onncggccao...',
    '...ocrnnnncco...',
    '...onnccccnno...',
    '...ocnrnnccao...',
    '...ogccccnrao...',
    '..ogwggaaagwoo..',
    '.onnoogwwgoonno.',
    'oano..oooo.onno.',
    'ooo.........oao.',
    '.............oo.'])
for name,colored in [('warm_garland',False),('festive_garland',True)]:
    rows = [
        '................',
        '...........ooo..',
        '..........ogwgo.',
        '...oooo..oogygo.',
        '..obbbbooboooo..',
        '.oboooooboogo...',
        '.oooggoobooyo...',
        '.ogowyooboooo...',
        '.oyoooboobbbbo..',
        '.ooo..ogooboobo.',
        '......owooboogo.',
        '......oyoogoowo.',
        '......oooowooyo.',
        '.........oyoooo.',
        '.........ooo....',
        '................']
    if colored:
        rows[6] = '.oooggoobooro...'
        rows[7] = '.ogolbooboooo...'
        rows[11] = '......owoobooro.'
        rows[12] = '......oroogoono.'
        rows[13] = '......ooooloooo.'
        rows[14] = '.........obo....'
    icon(name,rows)

labels = {
    'wrapping_paper':('Festive Wrapping Paper','Праздничная бумага'),
    'ribbon':('Spool of Ribbon','Катушка ленты'),
    'red_gift':('Cranberry Gift Box','Клюквенная коробка'),
    'green_gift':('Pine Gift Box','Еловая коробка'),
    'blue_gift':('Midnight Gift Box','Полуночная коробка'),
    'gift_sack':('Gift Sack','Мешок для подарков'),
    'glass_bauble':('Ruby Glass Bauble','Рубиновый ёлочный шар'),
    'brass_bell':('Brass Jingle Bell','Латунный колокольчик'),
    'paper_star':('Folded Paper Star','Бумажная звезда'),
    'wreath':('Holiday Wreath','Новогодний венок'),
    'spruce_sprig':('Spruce Sprig','Еловая веточка'),
    'warm_garland':('Warm String Lights','Тёплая гирлянда'),
    'festive_garland':('Multicolored String Lights','Разноцветная гирлянда')
}
hints = {
    'open':('Place and right-click with an empty hand to unwrap','Поставьте и нажмите ПКМ пустой рукой'),
    'start':('Click two supports 2–12 blocks apart','Нажмите ПКМ по двум опорам на расстоянии 2–12 блоков'),
    'close':('Right-click with an empty hand to tie the ribbon','ПКМ пустой рукой — завязать ленту'),
    'unavailable':('Use an empty hand, or try a different item','Нужна пустая рука или другой подарок'),
    'pack':('Insert a gift. Use renamed paper for a tag.','Положите подарок. Бирка — переименованная бумага.'),
    'cancel':('Hook released','Крепление снято'),
    'invalid':('Find a clear span of 2–12 blocks. Sneak-click to cancel.','Нужен просвет 2–12 блоков. Shift + ПКМ — сбросить.'),
    'next':('Choose the switch position. Sneak-click to cancel.','Выберите место выключателя. Shift + ПКМ — сбросить.'),
    'switch':('Right-click the switch to toggle the lights','ПКМ по выключателю — переключить свет')
}
for idx, lang in enumerate(['en_us','ru_ru']):
    names = {('item' if k in ['wrapping_paper','ribbon'] else 'block')+'.winter_workshop.'+k:v[idx]
             for k,v in labels.items()}
    names.update({'hint.winter_workshop.'+k:v[idx] for k,v in hints.items()})
    write(parts/lang,names)

write(parts/'tags/create/block/brittle',{'values':[N+name for name in
      ['wreath','glass_bauble','brass_bell','paper_star','spruce_sprig']]})
write(parts/'tags/create/block/non_movable',{'values':[N+'warm_garland',N+'festive_garland']})
write(parts/'tags/minecraft/block/mineable/axe',{'values':[N+name for name in
      ['red_gift','green_gift','blue_gift','gift_sack','wreath','spruce_sprig']]})


def ingredient(name):
    if name.startswith('#'): return {'tag':name[1:]}
    return {'item':name if ':' in name else 'minecraft:'+name}


def recipe(name,n,*ingredients):
    write(data/('recipe/'+name), {'type':'minecraft:crafting_shapeless','ingredients':list(map(ingredient,ingredients)),
                                  'result':{'id':N+name,'count':n}})


def deploy(name,n,first,second):
    write(data/('recipe/deploying/'+name),{'type':'create:deploying','ingredients':[ingredient(first),ingredient(second)],
                                           'results':[{'id':N+name,'count':n}]})


paper, ribbon = N+'wrapping_paper',N+'ribbon'
recipe('wrapping_paper',4,'paper','paper','paper','paper','red_dye','yellow_dye')
recipe('ribbon',4,'string','string','string','red_dye','stick')
for c in ['red','green','blue']:
    recipe(c+'_gift',1,'create:cardboard',paper,ribbon,c+'_dye')
recipe('gift_sack',1,'red_wool','red_wool','white_wool',ribbon)
recipe('paper_star',3,paper,'gold_nugget')
recipe('glass_bauble',3,'red_stained_glass','create:brass_nugget','string')
recipe('brass_bell',3,'create:brass_sheet','iron_nugget','string')
recipe('spruce_sprig',4,'spruce_leaves','sweet_berries','string')
recipe('wreath',1,*([N+'spruce_sprig']*4),ribbon)
recipe('warm_garland',2,'create:copper_sheet','string','string','glowstone_dust','glass_pane','gold_nugget')
recipe('festive_garland',1,N+'warm_garland','red_dye','blue_dye')
deploy('ribbon',6,'red_wool','stick')
deploy('glass_bauble',4,'red_stained_glass','create:brass_nugget')
deploy('paper_star',4,paper,'gold_nugget')
