"""Bundle only workshop files. Run after normal Gradle build and the acceptance clients."""
from pathlib import Path
from base64 import b64encode
from zipfile import ZipFile, ZIP_DEFLATED
import shutil
import hashlib

release=Path('release')
shots=release/'screenshots'
release.mkdir(exist_ok=True)
shots.mkdir(exist_ok=True)
title='Create: Winter Workshop'
gallery=[
('puller113','Тянучка','Ягодная полоска закручивается между крюками.'),
('finished','Последний оборот','Готовая трость ждёт выгрузки.'),
('presents','Мастерская подарков','Три цвета коробок, мешок, стеклянный шар, колокольчик, звезда и трость.'),
('wrapping','Перед упаковкой','Трость в открытой коробке. Рядом две коробки уже перевязаны.'),
('hearth','Горячий шоколад','Пустая и полная кружки у чугунной печки.'),
('globe','Зимняя витрина','Венок и веточка над фонарём и снежным шаром.'),
('theatre','Фонарь-театр','Силуэты домов на вращающемся барабане.'),
('village','Снежный шар','Домик и заснеженные ели под стеклом.'),
('supplies','Материалы','Пустая и полная формы, карамель, заготовка, обёртка и лента.'),
('panorama','Две гирлянды','Тёплые и цветные лампочки вдоль еловых ветвей.'),
('airship','Груз в полёте','Испытательное судно с левититом и двумя пропеллерами над заснеженным лесом.'),
('airship-cargo','На палубе','В красной коробке лежит именной топор с износом 75.'),
('ship','Первый стенд Sable','Крепление трости и колокольчика на платформе с левититом.'),
('ponder','Ponder','Русская сцена о приводе тянучки.'),
('puller94','Укладка карамели','Начало складывания ленты.')
]
for slug,number in [('airship',121),('airship-cargo',150),('ponder',258)]:
    shutil.copyfile(f'bench/flight/screenshots/test-{number}.png',shots/f'{slug}.png')
for slug,_,_ in gallery:
    path=Path(f'build/studio/screenshots/{slug}.png')
    if path.exists(): shutil.copyfile(path,shots/path.name)
page='''<!doctype html><html lang="ru"><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>Create: Winter Workshop · Игровые кадры</title>
<style>
*{box-sizing:border-box}body{margin:0 auto;background:#f6efdb;color:#18392e;max-width:1260px;padding:4vw;font:17px/1.45 system-ui,sans-serif}
header{border-top:5px solid #9a302e;padding:1.6em 0}h1{font:700 clamp(32px,5vw,62px)/1.1 Georgia,serif;margin:12px 0}
small{font-weight:bold;letter-spacing:.085em;color:#9a302e}main{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(310px,100%),1fr));gap:34px 22px}
figure{margin:0}img{width:100%;height:auto;display:block}b{font:700 23px/1.2 Georgia,serif;display:block;margin:12px 0 4px}figcaption{font-size:15px}
</style><header><small>ИГРОВЫЕ КАДРЫ &nbsp; / &nbsp; JAVA 1.21.1</small><h1>Create: Winter Workshop</h1>NeoForge 21.1.268 · Create 6.0.10 · Sable 2.0.7 · Aeronautics 1.3.3</header><main>'''
for slug,label,caption in gallery:
    data=b64encode((shots/(slug+'.png')).read_bytes()).decode('ascii')
    page+=f'<figure><img alt="{label}" src="data:image/png;base64,{data}"><figcaption><b>{label}</b>{caption}</figcaption></figure>'
(release/'gallery.html').write_text(page+'</main></html>')
jar=Path('build/libs/winter-workshop-1.0.0.jar')
with ZipFile(jar) as built:
    assert not any(x.endswith(('/Visit.class','/Pair.class','/WorkshopBench.class','/Flight.class')) for x in built.namelist())
    assert built.testzip() is None
for path in [jar,Path('README.md'),Path('PROGRESS.md'),Path('SPEC.md'),Path('build/acceptance.log')]:
    shutil.copy2(path,release/path.name)
with ZipFile(release/'winter-workshop-1.0.0-sources.zip','w',ZIP_DEFLATED) as z:
    for group in ['src','parts','studio','bench/src','tools','gradle','bench/build.gradle','bench/settings.gradle','build.gradle','settings.gradle','gradlew','gradlew.bat','gradle.properties','README.md','SPEC.md','PROGRESS.md']:
        p=Path(group)
        for f in (sorted(p.rglob('*')) if p.is_dir() else [p]):
            if f.is_file() and '__pycache__' not in f.parts:z.write(f,'winter-workshop/'+str(f))
with ZipFile(release/'screenshots.zip','w',ZIP_DEFLATED) as z:
    for slug,_,_ in gallery:z.write(shots/(slug+'.png'),slug+'.png')
(release/'SHA256SUMS').write_text(''.join(hashlib.sha256(f.read_bytes()).hexdigest()+'  '+f.name+'\n' for f in sorted(release.iterdir()) if f.suffix in ['.jar','.zip']))
