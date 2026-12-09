const Q=new URLSearchParams(location.search);
let agent=Q.get('a')||'codex';
let stage=Q.get('s')||'asking';
let tab=+(Q.get('t')||0);
const esc=s=>s.replace(/&/g,'&amp;').replace(/</g,'&lt;');
function chrome(){
 document.getElementById('switch').innerHTML='阶段 '+STAGES.map(([k,t])=>`<button class="${k==stage?'on':''}" style="--c:#548AF7" onclick="stage='${k}';go()">${t}</button>`).join('');
 document.getElementById('sw2').innerHTML='和谁聊 '+ORDER.map(a=>`<button class="${a==agent?'on':''}" onclick="agent='${a}';go()"><img src="${IMG[a]}" style="width:14px;height:14px;vertical-align:-2px;margin-right:5px">${AGENT[a].name}</button>`).join('');
 document.getElementById('tabicon').src=IMG.claude;
 document.getElementById('strip').innerHTML=`<b class="pill"><img src="${IMG.pair}"></b><b class="pill ok on" style="background:rgba(95,184,101,.14);border:1px solid rgba(95,184,101,.45)"><img src="${IMG.talk}" style="filter:hue-rotate(0)">讨论中</b><b class="pill"><img src="${IMG.phone}"></b>`;
}
function macbar(t){return `<div class="mac"><span class="tl"><i style="background:#FF5F57"></i><i style="background:#FEBC2E"></i><i style="background:#28C840"></i></span><b>${t}</b></div>`}
function go(){chrome();document.getElementById('win').innerHTML=win();document.getElementById('win').style.setProperty('--c',AGENT[agent].color);document.getElementById('win').style.setProperty('--ink',AGENT[agent].ink);document.getElementById('win').style.setProperty('--g',AGENT[agent].g)}
