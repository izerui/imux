import base64,sys,pathlib
d=pathlib.Path(__file__).parent
def b64(f,mime='image/png'): return f'data:{mime};base64,'+base64.b64encode((d/'assets'/f).read_bytes()).decode()
img={'claude':b64('claude@2x.png'),'codex':b64('codex@2x_dark.png'),'pi':b64('pi@2x_dark.png'),
     'pair':b64('pair_dark.svg','image/svg+xml'),'review':b64('review_dark.svg','image/svg+xml'),'phone':b64('phone_dark.svg','image/svg+xml')}
common='''
const Q=new URLSearchParams(location.search);
let author=Q.get('au')||localStorage.getItem('ro-au')||'claude';
let reviewer=Q.get('rv')||localStorage.getItem('ro-rv')||'codex';
let many=(Q.get('n')||localStorage.getItem('ro-n')||'3')!=='1';
let keep=Q.get('k')==='1';
let text=Q.get('t')||'';
function enabled(){return many?ORDER:[reviewer]}
function setRv(a){reviewer=a;localStorage.setItem('ro-rv',a);go()}
function chrome(){
 const sw=document.getElementById('switch');
 sw.innerHTML='被审查的会话 '+ORDER.map(a=>`<button class="${a==author?'on':''}" style="--c:${AGENT[a].color}" onclick="author='${a}';localStorage.setItem('ro-au',author);go()"><img src="${IMG[a]}">${AGENT[a].name}</button>`).join('');
 const s2=document.getElementById('sw2');
 s2.innerHTML='已启用的智能体 '+[['3','3 个'],['1','只有 1 个']].map(([k,t])=>`<button class="${(k==='3')==many?'on':''}" onclick="many=${k==='3'};localStorage.setItem('ro-n','${k}');go()">${t}</button>`).join('')+` <span style="margin-left:10px">勾选结对</span> <button class="${keep?'on':''}" onclick="keep=!keep;go()">${keep?'已勾':'未勾'}</button>`;
 document.getElementById('tabicon').src=IMG[author];
 document.getElementById('strip').innerHTML=`<b class="pill on"><img src="${IMG.pair}"></b><b class="pill"><img src="${IMG.phone}"></b><b class="pill"><svg viewBox="0 0 16 16" width="16" height="16"><circle cx="8" cy="8" r="6.5" fill="none" stroke="#CED0D6"/><path d="M8 7v4.5M8 4.6v.4" stroke="#CED0D6" stroke-linecap="round" stroke-width="1.3"/></svg></b>`;
}
function macbar(t){return `<div class="mac"><span class="tl"><i style="background:#FF5F57"></i><i style="background:#FEBC2E"></i><i style="background:#28C840"></i></span><b>${t}</b></div>`}
'''
for n in sys.argv[1:]:
    s=(d/f'src-{n}.html').read_text()
    s=s.replace('{{CSS}}',(d/'style.css').read_text()).replace('{{BACKDROP}}',(d/'backdrop.html').read_text()).replace('{{DATA}}',(d/'data.js').read_text()+'\nconst IMG='+repr(img).replace("'",'"')+';'+common)
    (d/'design-demos'/f'dir-{n}.html').write_text(s)
    print('built',n)
