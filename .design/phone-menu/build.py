import base64,sys,pathlib
d=pathlib.Path(__file__).parent
def b64(f,mime='image/png'): return f'data:{mime};base64,'+base64.b64encode((d/'assets'/f).read_bytes()).decode()
img={'claude':b64('claude@2x.png'),'codex':b64('codex@2x_dark.png'),'pi':b64('pi@2x_dark.png'),
     'pair':b64('pair_dark.svg','image/svg+xml'),'review':b64('review_dark.svg','image/svg+xml'),'phone':b64('phone_dark.svg','image/svg+xml')}
common='''
const Q=new URLSearchParams(location.search);
let agent=Q.get('a')||localStorage.getItem('pm-agent')||'claude', state=Q.get('s')||localStorage.getItem('pm-state')||'online';
const STATES=[['online','已连接'],['connecting','连接中'],['problem','连接异常'],['unbound','未连接']];
function chrome(){
 const sw=document.getElementById('switch');
 sw.innerHTML='智能体配色 '+['claude','codex','pi'].map(a=>`<button class="${a==agent?'on':''}" style="--c:${AGENT[a].color}" onclick="agent='${a}';localStorage.setItem('pm-agent',agent);go()"><img src="${IMG[a]}">${AGENT[a].name}</button>`).join('');
 const s2=document.getElementById('sw2');
 s2.innerHTML='连接情况 '+STATES.map(([k,t])=>`<button class="${k==state?'on':''}" onclick="state='${k}';localStorage.setItem('pm-state',state);go()">${t}</button>`).join('');
 document.getElementById('tabicon').src=IMG[agent];
 const pill=state=='online'?`<b class="pill on ok"><img src="${IMG.phone}">${CUR.ch} · ${CUR.name}</b>`:state=='connecting'?`<b class="pill on info"><img src="${IMG.phone}">连接中</b>`:state=='problem'?`<b class="pill on warn"><img src="${IMG.phone}">连接异常</b>`:`<b class="pill on"><img src="${IMG.phone}"></b>`;
 document.getElementById('strip').innerHTML=`<b class="pill"><img src="${IMG.pair}"></b><b class="pill"><img src="${IMG.review}"></b>${pill}<b class="pill"><svg viewBox="0 0 16 16" width="16" height="16"><circle cx="8" cy="8" r="6.5" fill="none" stroke="#CED0D6"/><path d="M8 7v4.5M8 4.6v.4" stroke="#CED0D6" stroke-linecap="round" stroke-width="1.3"/></svg></b>`;
}
const bound=()=>state!=='unbound';
'''
for n in sys.argv[1:]:
    s=(d/f'src-{n}.html').read_text()
    s=s.replace('{{CSS}}',(d/'style.css').read_text()).replace('{{BACKDROP}}',(d/'backdrop.html').read_text()).replace('{{DATA}}',(d/'data.js').read_text()+'\nconst IMG='+repr(img).replace("'",'"')+';'+common)
    (d/'design-demos'/f'dir-{n}.html').write_text(s)
    print('built',n)
