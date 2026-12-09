import base64,sys,pathlib
d=pathlib.Path(__file__).parent
img={k:'data:image/png;base64,'+base64.b64encode((d/'assets'/f).read_bytes()).decode() for k,f in [('claude','claude@2x.png'),('codex','codex@2x_dark.png'),('pi','pi@2x_dark.png')]}
for n in sys.argv[1:]:
    s=(d/f'src-{n}.html').read_text()
    s=s.replace('{{CSS}}',(d/'backdrop.css').read_text()).replace('{{BACKDROP}}',(d/'backdrop.html').read_text()).replace('{{DATA}}',(d/'data.js').read_text()+'\nconst IMG='+repr(img).replace("'",'"')+';')
    (d/'design-demos'/f'dir-{n}.html').write_text(s)
    print('built',n)
