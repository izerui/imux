import base64,sys,pathlib
d=pathlib.Path(__file__).parent
def b64(f,mime='image/png'): return f'data:{mime};base64,'+base64.b64encode((d/'assets'/f).read_bytes()).decode()
img={'claude':b64('claude@2x.png'),'codex':b64('codex@2x_dark.png'),'pi':b64('pi@2x_dark.png'),
     'pair':b64('pair_dark.svg','image/svg+xml'),'review':b64('review_dark.svg','image/svg+xml'),'phone':b64('phone_dark.svg','image/svg+xml')}
back=(d/'backdrop.html').read_text().replace('PAIR',img['pair']).replace('REVIEW',img['review']).replace('PHONE',img['phone'])
common='''
const AG=['claude','codex','pi'];let cur=new URLSearchParams(location.search).get('a')||localStorage.getItem('si-agent')||'claude';
function switcher(){const s=document.getElementById('switch');s.innerHTML='切换智能体看配色 '+AG.map(a=>`<button class="${a==cur?'on':''}" style="--c:${SESS[a].color}" onclick="cur='${a}';localStorage.setItem('si-agent',cur);go()"><img src="${IMG[a]}">${SESS[a].name}</button>`).join('');document.getElementById('tabicon').src=IMG[cur];}
'''
for n in sys.argv[1:]:
    s=(d/f'src-{n}.html').read_text()
    s=s.replace('{{CSS}}',(d/'style.css').read_text()).replace('{{BACKDROP}}',back).replace('{{DATA}}',(d/'data.js').read_text()+'\nconst IMG='+repr(img).replace("'",'"')+';'+common)
    (d/'design-demos'/f'dir-{n}.html').write_text(s)
    print('built',n)
