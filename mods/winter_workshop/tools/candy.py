"""Generate block models, hand-painted sprite grids and processing recipes for Candyworks."""
from pathlib import Path
import json, zlib, struct
root = Path(__file__).resolve().parents[1]
mod = 'winter_workshop'
base = root/'src/main/resources'
assets = base/'assets'/mod
data = base/'data'/mod
parts = root/'parts/candy'
def save(path, content):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(content, ensure_ascii=False, indent=2)+'\n')

def png(name, grid, colours):
    def pack(n): return struct.pack('>I', n)
    def chunk(key, x): return pack(len(x))+key+x+pack(zlib.crc32(key+x))
    col = {k:bytes.fromhex(v+'ff') for k,v in colours.items()}
    col['.']=bytes(4)
    assert len(grid)==16 and all(len(row)==16 for row in grid), (name,grid)
    pixels = b''.join(b'\0'+b''.join(col[c] for c in row) for row in grid)
    file=assets/'textures'/(name+'.png')
    file.parent.mkdir(parents=True, exist_ok=True)
    file.write_bytes(b'\x89PNG\r\n\x1a\n'+chunk(b'IHDR',pack(16)*2+b'\x08\x06\0\0\0')+
                     chunk(b'IDAT',zlib.compress(pixels,9))+chunk(b'IEND',b''))

def item(name, grid):
    metal = dict(K='382129', D='6e3728', G='bc6545', S='e39061', W='ffd6a2') if name.endswith('_mold') else {}
    png('item/'+name, grid, palette | metal)
    save(assets/f'models/item/{name}.json',{'parent':'minecraft:item/generated','textures':{'layer0':f'{mod}:item/{name}'}})
palette = dict(k='38252b', d='632e23', c='97421c', a='ce631b', o='f39028', h='ffca50', f='ffeca4',
               K='342f39', D='534957', G='877b7d', S='c2bbb3', W='fff8dd',
               r='772333',R='bb2937',P='f05246',L='ffb88b',t='c59770', e='eed7a5')
mold=[
'................',
'................',
'.......KKK......',
'.....KKWWSKK....',
'...KKWSGGSSSKK..',
'.KKWSDKKKDGSWSK.',
'KWSGDKGGGGDKGSK.',
'KSGDKSSGSGDKSWK.',
'KGWGDKGGDKSWGDK.',
'KDSWSGDKSWGGDK..',
'.KKGSWSSGGDKK...',
'...KKGSGDKK.....',
'.....KKKK.......',
'................',
'................',
'................']
item('candy_mold',mold)
mold[5:10]=['.KKWSDdddcGSWSK.',
            'KWSGdhffhhacGSK.',
            'KSGdfooooahcSWK.',
            'KGWGdhhoacSWGDK.',
            'KDSWSGdcSWGGDK..']
item('filled_candy_mold',mold)
item('caramel',[
'................',
'................',
'..........kk....',
'........kkhhk...',
'......kkhoffok..',
'....kkhoffhoack.',
'...khffhhoaack..',
'..khfhooaaack...',
'.kffhoooacck....',
'.khohaaacck.....',
'..kaaaackk......',
'...kcckk........',
'....kk..........',
'................',
'................',
'................'])
item('striped_blank',[
'................',
'................',
'.........rrrr...',
'.......rrPLPRr..',
'.....rrPPLPPRrk.',
'....rWrrPPRRrk..',
'...rWWWerrrrk...',
'..kWWWeeetk.....',
'.kWWWeeetk......',
'.kWWWeetk.......',
'.keeeetk........',
'..ktttk.........',
'...kkk..........',
'................',
'................',
'................'])
png('block/caramel_syrup',[
'ooaaaaccccoooaoo',
'haaaccaaaoohhooo',
'aaaaoooohhooaaaa',
'aaohhooooaaaaaca',
'aooooaaccccaacaa',
'aooaacccaacaaaaa',
'ohhaaaaoooaooooo',
'ooooohhoooohhooo',
'aaaoooaaaooooaaa',
'ccaaaacaaaaaaccc',
'aaaaacaaaohhoaaa',
'aaaooooohhoooaaa',
'ooohhoooooaaaaoo',
'oooooaaaccaacaaa',
'aaaaccccaacaaaaa',
'aaacccaaoooooaaa'],palette)
# Each band covers four texels of height. Faces sample a continuous strip along the board.
bands = {
    'wood':('432b27 633a2c 865338 a86c40 d09053', ['1221222212212221','3443334333334333','2323233232223322','1211111211122111']),
    'brass':('643417 976028 cc8c40 efbc5f ffe99a',['3344433334434333','2333333332333333','2221222222212222','1111011111110111']),
    'iron':('322e38 4a454b 6d6866 928d86 b5afa0',['3322333332333323','2222222222222222','1112111111111211','0100010000100001']),
    'enamel':('501d2a 762633 982e36 c4413d e87853',['3433334433333433','3323333333233333','2222222222222222','1111111111111111']),
    'steel':('554a47 847973 aca692 d5d0ba fff6d9',['4443334443333443','3333333333333333','2222222222222222','1111111111111111']),
    'cream':('b77f63 d9b48c f7dcad fff3d8 fffbe6',['4444444444444444','3333333333333333','3333333333333333','2222222222222222']),
    'berry':('741934 9a1f30 cc3035 ec4841 ff8a65',['3333343333333433','3333333333333333','2222222222222222','1111111111111111']),
    'copper':('603328 964632 c36943 ec925d ffb576',['3433333333433333','3333233333332333','2222222222222222','1111111111111111'])}
for name,(colors, rows) in bands.items():
    png('block/candy_'+name,rows*4,dict(zip('01234',colors.split())))
png('block/candy_panel',[
'0000000000000000',
'0123212332321210',
'0212322311321320',
'0122333222121230',
'0112212213323120',
'0122112322112210',
'0000000000000000',
'0111111111111110',
'0123212332321210',
'0212322311321320',
'0122333222121230',
'0112212213323120',
'0122112322112210',
'0112211112222210',
'0000000000000000',
'0000000000000000'],dict(zip('0123',bands['wood'][0].split())))

# Texture coordinates follow the box dimensions in model pixels.
def box(x,y,z,X,Y,Z,mat, panel=False):
    faces={}
    for side in ['up','down','north','south','east','west']:
        u,v=(X-x,Z-z) if side in ['up','down'] else ((X-x if side in ['north','south'] else Z-z),Y-y)
        tex,uv=mat,[0,0,u,v]
        if panel and side in ('north','south'):
            tex,uv='panel',[1,7,15,14]
        faces[side]={'texture':'#'+tex,'uv':uv}
    return {'from':[x,y,z],'to':[X,Y,Z],'faces':faces}
def model(name, boxes, parent='minecraft:block/block', particle='brass', **extra):
    materials={face['texture'][1:] for b in boxes for face in b['faces'].values()} | {particle}
    textures={k:f'{mod}:block/candy_{k}' for k in sorted(materials)}
    save(assets/f'models/{name}.json',dict(parent=parent,textures={**textures,'particle':'#'+particle},elements=boxes,**extra))

b=box
frame=[b(1,1,1,15,8,15,'wood',True),b(0,1.1,0,16,2,16,'iron'),b(0,2,0,16,2.7,16,'brass'),
       b(0,7,0,16,8,16,'brass'),b(0,8,0,16,9,16,'enamel'),b(1,9,1,15,9.5,15,'steel'),
       b(1,9.5,6.5,15,9.7,9.5,'iron')]
for x in [0,13]:
    for z in [0,13]:
        frame += [b(x,0,z,x+3,1.1,z+3,'iron'),b(x+.5,2.7,z+.5,x+2.5,7,z+2.5,'enamel'),
                  b(x+.4,3,z+.4,x+2.6,4,z+2.6,'copper'),b(x+.4,6,z+.4,x+2.6,6.9,z+2.6,'copper')]
for x in [.2,14.7]:
    frame += [b(x,4,4,x+1.1,10.6,12,'iron'),b(x+.1,4.7,4.7,x+1,11.3,11.3,'brass')]
for z in [5.5,9.5]:
    frame += [b(1,9.5,z,15,10, z+1,'brass')]
for z in [.55,14.55]:
    frame += [b(4.5,3,z,11.5,6.8,z+.9,'brass'),b(5,3.55,z-.05,11,6.3,z+.95,'iron')]
    for x in [3,12]:
        frame += [b(x,4.35,z+.1,x+1,5.35,z+.8,'copper')]
    for x in range(5,11):
        # A barber-pole enamel sign inset into the brass maker's plate.
        for row in [0,1]:
            frame += [b(x,4+row,z-.1,x+1,5+row,z+1,'cream' if (x+row)%3 else 'berry')]
# Mirroring about the worktop centre swaps the two hooks. Their tips face inwards.
hook=[b(6.5,9.72,6.6,9.5,10.5,9.4,'copper'), b(7,10.5,7,9,11.5,9,'brass'),
      b(7.5,11.5,7.5,8.5,14.8,8.5,'steel'), b(7.5,14.8,7.5,8.5,15.8,10.5,'steel'),
      b(7.5,13.7,9.5,8.5,14.8,10.5,'steel'), b(7.4,13.3,9.4,8.6,13.95,10.6,'brass')]
model('block/candy_puller',frame)
model('block/candy_hook',hook)
shaft=b(0,6,6,16,10,10,'steel')
def shift(boxes, x=0,y=0,z=0):
    return [dict(u, **{k:[round(a+d,3) for a,d in zip(u[k],(x,y,z))] for k in ('from','to')}) for u in boxes]
def flip(boxes):
    return [dict(u,**{'from':[16-u['to'][0],u['from'][1],16-u['to'][2]],'to':[16-u['from'][0],u['to'][1],16-u['from'][2]]}) for u in boxes]
model('item/candy_puller',frame+[shaft]+shift(hook,-4)+shift(flip(hook),4)+[
    b(i,11.6,7.05,i+1,13.2,8.95,'berry' if i%3==0 else 'cream') for i in range(5,11)])
def state(name, variants):
    save(assets/f'blockstates/{name}.json',{'variants':{k:{'model':f'{mod}:block/{n}','y':a} for k,(n,a) in variants.items()}})
state('candy_puller',{'axis=x':('candy_puller',0),'axis=z':('candy_puller',90)})
# Hooked candy cane, from the striped foot to the crook.
cane=[]
for i in range(5):
    cane += [b(5,i*2,7,7,i*2+2,9,['berry','cream'][i%2])]
cane += [b(6,10,7,10,11,9,'cream'),b(7,9,7,9,10,9,'cream'),b(9,8,7,11,10,9,'berry'),b(9,7,7,11,8,9,'cream')]
loop=[b(7.5,11,7.5,8.5,13,8.5,'brass')]
model('block/candy_cane',cane,particle='berry')
model('block/candy_cane_hanging',shift(cane+loop,y=3),particle='berry')
model('block/candy_cane_wall',shift(cane,y=2,z=6.5)+[b(7.5,12,15.5,8.5,13,16,'brass')],particle='berry')
state('candy_cane',{'facing='+f:('candy_cane_wall',r) for f,r in zip(('north','east','south','west'),(0,90,180,270))} |
      {'facing=down':('candy_cane_hanging',0),'facing=up':('candy_cane',0)})
model('item/candy_cane',shift(cane,y=2.5),particle='berry', display={
    'gui':{'rotation':[16,-24,-26],'translation':[0,0,0],'scale':[1.22]*3},
    'thirdperson_righthand':{'rotation':[0,90,0],'translation':[1,3,1],'scale':[.8]*3},
    'firstperson_righthand':{'rotation':[0,70,0],'translation':[1,2,0],'scale':[.8]*3}})
for name in ['candy_puller','candy_cane']:
    save(data/f'loot_table/blocks/{name}.json',{'type':'minecraft:block','pools':[{'rolls':1,'entries':[{'type':'minecraft:item','name':f'{mod}:{name}'}],'conditions':[{'condition':'minecraft:survives_explosion'}]}]})
save(parts/'tags/minecraft/block/mineable/pickaxe.json', {'values':[mod+':candy_puller']})

def key(name): return name if ':' in name else mod+':'+name
def recipe(name,content):
    save(data/f'recipe/{name}.json',content)
def craft(name,pattern,ingredients,count=1):
    recipe(name,{'type':'minecraft:crafting_shaped','pattern':pattern,
                 'key':{letter:{'item':key(ingredient)} for letter,ingredient in ingredients.items()},
                 'result':{'id':key(name),'count':count}})
def process(kind,name,inputs,outputs,**options):
    recipe(kind+'/'+name,{'type':'create:'+kind,'ingredients':[{'item':key(inp)} if isinstance(inp,str) else
                   {'type':'neoforge:single','amount':inp[0],'fluid':key(inp[1])} for inp in inputs],
                   'results':[{'id':key(out)} if isinstance(out,str) else {'amount':out[0],'id':key(out[1])} for out in outputs],**options})
craft('candy_mold',['I I',' I '],{'I':'create:copper_sheet'},4)
craft('candy_puller',['I I','BCB',' S '],{'I':'create:iron_sheet','B':'create:brass_sheet',
                                    'C':'create:andesite_casing','S':'create:shaft'})
process('mixing','caramel_syrup',['minecraft:sugar','minecraft:sugar',(250,'minecraft:water')],
        [(250,'caramel_syrup')],heat_requirement='heated')
process('filling','filled_candy_mold',['candy_mold',(125,'caramel_syrup')],['filled_candy_mold'])
process('pressing','caramel',['filled_candy_mold'],['caramel','candy_mold'])
process('deploying','striped_blank',['caramel','minecraft:sweet_berries'],['striped_blank'])

names={
    'block.candy_puller':('Mechanical Candy Puller','Механическая тянучка'),
    'block.candy_cane':('Candy Cane','Леденец-трость'),
    'item.candy_mold':('Copper Candy Mold','Медная форма для карамели'),
    'item.filled_candy_mold':('Filled Candy Mold','Форма с карамелью'),
    'item.caramel':('Soft Caramel','Мягкая карамель'),
    'item.striped_blank':('Berry Caramel Blank','Ягодная заготовка для трости'),
    'fluid.caramel_syrup':('Caramel Syrup','Карамельный сироп')}
for index,lang in enumerate(('en_us','ru_ru')):
    strings={kind+'.'+mod+'.'+name:title[index] for (kind,name),title in [(key.split('.',1),val) for key,val in names.items()]}
    save(parts/(lang+'.json'),strings)

# A small, original vanilla structure template used exclusively by the Ponder scene.
def ponder():
    import gzip
    def i(n): return struct.pack('>i',n)
    def string(s):
        encoded=s.encode()
        return struct.pack('>H',len(encoded))+encoded
    def tag(t,key,payload): return bytes([t])+string(key)+payload
    def compound(tags): return b''.join(tags)+b'\0'
    def array(t,key,entries): return tag(9,key,bytes([t])+i(len(entries))+b''.join(entries))
    def xyz(key,pos): return array(3,key,[i(x) for x in pos])
    def state(name,**properties):
        tags=[tag(8,'Name',string(name))]
        if properties: tags.append(tag(10,'Properties',compound([tag(8,k,string(v)) for k,v in properties.items()])))
        return compound(tags)
    def block(pos,n,be=None):
        tags=[xyz('pos',pos),tag(3,'state',i(n))]
        if be: tags.append(tag(10,'nbt',compound([tag(8,'id',string(be))])))
        return compound(tags)
    palette=[state('minecraft:snow_block'),state('minecraft:white_concrete'),
             state(key('candy_puller'),axis='x'),state('create:hand_crank',facing='west',waterlogged='false'),
             state('minecraft:spruce_leaves',persistent='true',distance='1',waterlogged='false'),
             state(key('candy_cane'),facing='down')]
    blocks=[block((x,0,z),(x+z)%2) for x in range(5) for z in range(5)]
    blocks+=[block((2,1,2),2,key('candy_puller')),block((1,1,2),3,'create:hand_crank'),
             block((3,2,1),4),block((3,1,1),5)]
    structure=tag(10,'',compound([xyz('size',(5,3,5)),array(0,'entities',[]),array(10,'blocks',blocks),
                array(10,'palette',palette),tag(3,'DataVersion',i(3955))]))
    dest=assets/'ponder/candy_puller.nbt'
    dest.parent.mkdir(parents=True,exist_ok=True)
    dest.write_bytes(gzip.compress(structure,mtime=0))
ponder()

# Keep English Ponder display names identical to the defaults registered in the scene.
import re
scene = (root/'src/main/java/dev/winter/candy/CandyPonder.java').read_text()
english = re.findall(r'"([^"]+)"',scene.split('STEPS = {')[1].split('};')[0])
russian = ['Как вытянуть полосатую трость',
    'Под прессом извлеките карамель из формы с сиропом. Добавьте сладкие ягоды с помощью автономного активатора.',
    'Вложите одну заготовку вручную или подайте её через шлюз.',
    'Поверните вал на четыре оборота в любую сторону. Хватит обычной рукоятки.',
    'Крюки замирают при остановке вала. Продолжайте вращение, чтобы согнуть трость.',
    'Заберите трость пустой рукой или выведите её через второй шлюз.',
    'Леденец можно съесть или подвесить под листвой.']
assert len(english)==len(russian)
for lang,lines in [('en_us',english),('ru_ru',russian)]:
    path=parts/(lang+'.json')
    strings=json.loads(path.read_text())
    for i,line in enumerate(lines):
        strings[mod+'.ponder.candy_puller.'+('header' if not i else 'text_'+str(i))]=line
    save(path,strings)
save(parts/'tags/create/block/brittle.json',{'values':[key('candy_cane')]})
for lang,text in [('ru_ru','4 оборота вала'),('en_us','4 shaft revolutions')]:
    path=parts/(lang+'.json')
    save(path,json.loads(path.read_text())|{'jei.winter_workshop.turns':text})

for lang,text in [('ru_ru','Нужна заготовка без имени и дополнительных данных'),('en_us','Use a blank without a custom name or added components')]:
    path=parts/(lang+'.json')
    strings=json.loads(path.read_text())
    strings['hint.winter_workshop.plain_blank']=text
    save(path,strings)
