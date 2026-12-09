import base64,sys,pathlib
d=pathlib.Path(__file__).parent
def b64(f,mime='image/png'): return f'data:{mime};base64,'+base64.b64encode((d/'assets'/f).read_bytes()).decode()
img={'claude':b64('claude@2x.png'),'codex':b64('codex@2x_dark.png'),'pi':b64('pi@2x_dark.png'),
     'pair':b64('pair_dark.svg','image/svg+xml'),'talk':b64('talk_dark.svg','image/svg+xml'),'phone':b64('phone_dark.svg','image/svg+xml')}
for n in sys.argv[1:]:
    s=(d/f'src-{n}.html').read_text()
    s=s.replace('{{CSS}}',(d/'style.css').read_text()).replace('{{BACKDROP}}',(d/'backdrop.html').read_text()).replace('{{DATA}}',(d/'data.js').read_text()+'\nconst IMG='+repr(img).replace("'",'"')+';\n'+(d/'common.js').read_text())
    (d/'design-demos'/f'dir-{n}.html').write_text(s)
    print('built',n)
