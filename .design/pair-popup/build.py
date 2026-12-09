import base64,sys,pathlib
d=pathlib.Path(__file__).parent
def b64(f,mime='image/png'): return f'data:{mime};base64,'+base64.b64encode((d/'assets'/f).read_bytes()).decode()
img={'claude':b64('claude@2x.png'),'codex':b64('codex@2x_dark.png'),'pi':b64('pi@2x_dark.png'),
     'pair':b64('pair_dark.svg','image/svg+xml'),'review':b64('review_dark.svg','image/svg+xml'),'phone':b64('phone_dark.svg','image/svg+xml')}
common='''
const Q=new URLSearchParams(location.search);
let author=Q.get('au')||'claude', partner=Q.get('p')||'codex', state=Q.get('s')||'idle', sel=Q.get('sel')||partner;
let keep=Q.get('k')==='1', text=Q.get('t')||'', last=Q.get('last')||'passed';
function others(){return ORDER}
function setSel(a){sel=a;go()}
const LAST={passed:'上一轮 14:32 · 没有新的反馈',feedback:'上一轮 14:32 · 提了意见，已交给 {a} 处理'};
function lastLine(){return LAST[last].replace('{a}',AGENT[author].name)}
function chrome(){
 const sw=document.getElementById('switch');
 sw.innerHTML='被审查的会话 '+ORDER.map(a=>`<button class="${a==author?'on':''}" style="--c:${AGENT[a].color}" onclick="author='${a}';go()"><img src="${IMG[a]}">${AGENT[a].name}</button>`).join('');
 const s2=document.getElementById('sw2');
 s2.innerHTML='状态 '+STATES.map(([k,t])=>`<button class="${k==state?'on':''}" onclick="state='${k}';sel=partner;go()">${t}</button>`).join('');
 document.getElementById('tabicon').src=IMG[author];
 const P=AGENT[partner].name;
 const pill=state=='idle'?`<b class="pill on"><img src="${IMG.pair}"></b>`:state=='paired'?`<b class="pill on ok"><img src="${IMG.pair}">${P}</b>`:state=='running'?`<b class="pill on info"><img src="${IMG.pair}">审查中 18s</b>`:`<b class="pill on info"><img src="${IMG.pair}">已预约</b>`;
 document.getElementById('strip').innerHTML=pill+`<b class="pill"><img src="${IMG.phone}"></b><b class="pill"><svg viewBox="0 0 16 16" width="16" height="16"><circle cx="8" cy="8" r="6.5" fill="none" stroke="#CED0D6"/><path d="M8 7v4.5M8 4.6v.4" stroke="#CED0D6" stroke-linecap="round" stroke-width="1.3"/></svg></b>`;
}

function hdr(){const S=AGENT[sel],P=AGENT[partner];
 if(state=='idle') return {g:S.g,icon:IMG[sel],t:`让 ${S.name} 看你的改动`,sub:'审查一次只看这一轮，开启结对后每轮都看',c:''};
 if(state=='paired') return {g:P.g,icon:IMG[partner],t:`结对中 · ${P.name}`,sub:`你每改完一轮，${P.name} 自动审查`,c:'ok'};
 if(state=='running') return {g:P.g,icon:IMG[partner],t:`${P.name} 正在审查第 2 轮`,sub:'已完成 3 项 · 读取 PhoneMenuPanel.kt · 18 秒',c:'info'};
 return {g:P.g,icon:IMG[partner],t:`已预约 ${P.name} 审查`,sub:'这一轮结束后开始，审完自动解除',c:'info'};}
function header(){const h=hdr();return `<div class="hd" style="--g:${h.g}"><div class="band"></div><div class="tile"><img src="${h.icon}"></div><b>${h.t}</b><div class="sub ${h.c}">${h.sub}</div></div>`}
function lastRow(){return (state=='idle'||state=='paired')&&last!=='none'?`<div class="last"><span class="dot ${last=='passed'?'ok':'warn'}"></span>${lastLine()}</div>`:''}
'''
for n in sys.argv[1:]:
    s=(d/f'src-{n}.html').read_text()
    s=s.replace('{{CSS}}',(d/'style.css').read_text()).replace('{{BACKDROP}}',(d/'backdrop.html').read_text()).replace('{{DATA}}',(d/'data.js').read_text()+'\nconst IMG='+repr(img).replace("'",'"')+';'+common)
    (d/'design-demos'/f'dir-{n}.html').write_text(s)
    print('built',n)
