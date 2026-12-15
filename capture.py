import subprocess as sp, time, re, pathlib, xml.etree.ElementTree as ET
p=pathlib.Path('shots'); p.mkdir(exist_ok=True)
def adb(*a): return sp.check_output(['adb',*a])
def shell(*a): return adb('shell',*map(str,a)).decode().strip()
def screen(label):
    time.sleep(1.2)
    (p/(label+'.png')).write_bytes(adb('exec-out','screencap','-p'))
    shell('uiautomator','dump','/sdcard/view.xml')
    tree=adb('exec-out','cat','/sdcard/view.xml')
    (p/(label+'.xml')).write_bytes(tree)
    global nodes
    nodes=list(ET.fromstring(tree).iter('node'))
    print(label, [n.get('text')[:50] for n in nodes if n.get('text')][:24],flush=True)
def tap(name):
    for n in nodes:
        if name in (n.get('text'),n.get('content-desc')):
            x,y,r,b=map(int,re.findall(r'\d+',n.get('bounds')))
            shell('input','tap',(x+r)//2,(y+b)//2)
            return True
    print('Missing', name,flush=True)
    return False
def start():
    shell('am','start','-W','-n','np.com.nepalikeyboard/.settings.SettingsActivity')
    time.sleep(2)
def back(): shell('input','keyevent','4')
try:
    print(adb('install','-r',str(next(pathlib.Path('dist').rglob('*.apk')))))
    shell('wm','size','1080x2280');shell('wm','density','480')
    start(); screen('setup')
    if tap('Typing practice'):
        screen('practice');back();time.sleep(.6)
    ime='np.com.nepalikeyboard/.ime.NepaliImeService'
    print(shell('ime','enable',ime)); print(shell('ime','set',ime))
    time.sleep(1);screen('active')
    if tap('Try your keyboard'):
        time.sleep(1.5);screen('keyboard')
        shell('input','tap',970,1474);time.sleep(.5);screen('toolbar-more')
        back();time.sleep(.5);screen('keyboard-after-more')
        if not tap('Try your keyboard'):
            start()
            tap('Try your keyboard')
        time.sleep(.6);screen('keyboard-restored')
        shell('input','tap',790,1474);time.sleep(.7);screen('layout-controls')
    for name in ['Style','Words','Settings']:
        if tap(name):screen(name.lower())
    if tap('Typing'):
        screen('preferences');back();time.sleep(.6);screen('settings2')
    shell('cmd','uimode','night','yes'); shell('settings','put','system','font_scale','1.3')
    time.sleep(2);start();screen('large-dark')
    if tap('Style'): screen('large-style')
    shell('wm','size','1600x2000');shell('wm','density','320'); time.sleep(2);start();screen('tablet')
    if tap('Home'):screen('tablet-home')
finally:
    (p/'crash.txt').write_bytes(adb('logcat','-d','-b','crash'))