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
def touch(x,y): shell('input','tap',x,y)
try:
    print(adb('install','-r',str(next(pathlib.Path('dist').rglob('*.apk')))))
    shell('wm','size','1080x2280');shell('wm','density','480')
    start(); screen('setup')
    if tap('Typing practice'):
        screen('practice')
        assert tap('Turn off'),'Missing transliteration off control'
        time.sleep(.5)
        for x,y in [(760,1920),(105,1790),(870,1920),(105,1790),(215,1790),(480,1620),(270,1620)]: touch(x,y)
        screen('practice-transliteration-off')
        assert any(n.get('text','').strip().lower()=='namaste|' for n in nodes),'Off mode did not preserve typed Latin text'
        assert any(n.get('text','').strip()=='नमस्ते' for n in nodes),'Nepali suggestion missing while transliteration is off'
        assert tap('नमस्ते'),'Could not select Nepali suggestion in off mode'
        screen('practice-suggestion-accepted')
        assert any(n.get('text','').strip()=='नमस्ते|' for n in nodes),'Selecting the Nepali suggestion did not replace the Latin text'
        assert tap('Turn on'),'Missing transliteration on control'
        assert tap('Clear'),'Could not clear practice text'
        screen('practice-transliteration-on')
        back();time.sleep(.6)
    ime='np.com.nepalikeyboard/.ime.NepaliImeService'
    print(shell('ime','enable',ime)); print(shell('ime','set',ime))
    time.sleep(1);screen('active')
    def check_ime():
        assert shell('pidof','np.com.nepalikeyboard')==pid,'App process changed'
        assert 'mInputShown=true' in shell('dumpsys','input_method'),'Keyboard hidden'
    assert tap('Try your keyboard')
    time.sleep(1.5); screen('keyboard')
    pid=shell('pidof','np.com.nepalikeyboard');check_ime()
    touch(950,1474);screen('toolbar-more')
    touch(810,1750);screen('left')
    touch(960,1952);screen('right')
    touch(120,1790);screen('full')
    touch(750,1474);screen('layout-controls')
    touch(78,1620);screen('restored')
    for x,y in [(760,1920),(105,1790),(870,1920),(105,1790),(215,1790),(480,1620),(270,1620)]: touch(x,y)
    screen('typing')
    touch(580,2070);screen('committed')
    committed=any(n.get('text','').strip()=='नमस्ते' for n in nodes if n.get('class')=='android.widget.EditText')
    touch(300,2070);time.sleep(.7);screen('traditional-nepali-layout')
    shell('cmd','uimode','night','yes'); shell('settings','put','system','font_scale','1.3')
    time.sleep(2);screen('large-keyboard')
    if 'mInputShown=true' not in shell('dumpsys','input_method'):
        assert tap('Try your keyboard');screen('large-reopened')
    check_ime()
    back();screen('large-dark')
    if tap('Style'):screen('large-style')
    if tap('Home'):screen('large-home')
    assert tap('Try your keyboard');time.sleep(1.5);check_ime()
    shell('wm','size','1600x2000');shell('wm','density','320');time.sleep(2);screen('tablet-keyboard')
    if 'mInputShown=true' not in shell('dumpsys','input_method'):
        assert tap('Try your keyboard');screen('tablet-reopened')
    check_ime()
    back();screen('tablet-home')
    for name in ['Style','Words','Settings']:
        if tap(name):screen('tablet-'+name.lower())
    if tap('Typing'):screen('preferences')
    assert committed,'Expected a Nepali commit from on-screen key taps'
finally:
    log=adb('logcat','-d','-b','crash')
    (p/'crash.txt').write_bytes(log)
    assert b'Process: np.com.nepalikeyboard' not in log,log.decode()
