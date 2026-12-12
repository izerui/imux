const P=new URLSearchParams(location.search);
const AG=['claude','codex','pi'];let cur=P.get('a')||'claude';
let ST={lv:P.get('lv')||'high',term:P.get('term')!=='0',fail:P.get('fail')==='1',sent:false,q:P.get('q')||''};
const LV={low:38,high:86};
const N=n=>n.toLocaleString('en-US');
function S(){const s={...SESS[cur]};s.pct=LV[ST.lv];s.last=Math.round(s.window*s.pct/100);s.hot=s.pct>=80;s.ok=ST.term;
 s.mcp=MCP(s);s.skills=SKILLS;s.other=OTHER;s.st=STATUS[cur];s.mcpTools=s.mcp.reduce((a,m)=>a+m.total,0);
 const sum=l=>l.reduce((a,t)=>[a[0]+t[t.length-2],a[1]+t[t.length-1]],[0,0]);s.sum={mcp:sum(s.mcp.flatMap(m=>m.tools)),skills:sum(SKILLS),other:sum(OTHER)};
 if(s.noSub){for(const k in s.sum)s.sum[k]=[s.sum[k][0]+s.sum[k][1],0]}return s}
const pctText=s=>`${s.est?'≈ ':''}${s.pct}%`;
const hit=(...a)=>!ST.q||a.join(' ').toLowerCase().includes(ST.q.toLowerCase());
const hl=t=>ST.q&&t?String(t).replace(new RegExp('('+ST.q.replace(/[.*+?^${}()|[\]\\]/g,'\\$&')+')','ig'),'<mark>$1</mark>'):t;
const ICON=`<svg class="ico" viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"><path d="M2.5 13.5l4-4M6.5 13V9.5H3M13.5 2.5l-4 4M9.5 3v3.5H13"/></svg>`;
const CHECK=`<svg class="ico" viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round"><path d="M3 8.5l3 3 7-7"/></svg>`;
const SVG={
 folder:`<svg class="ico" viewBox="0 0 16 16" fill="none" stroke="currentColor"><path d="M1.5 4.5v8a1 1 0 0 0 1 1h11a1 1 0 0 0 1-1v-6a1 1 0 0 0-1-1H8L6.5 3h-4a1 1 0 0 0-1 1.5z"/></svg>`,
 branch:`<svg class="ico" viewBox="0 0 16 16" fill="none" stroke="currentColor"><circle cx="4.5" cy="3.5" r="1.5"/><circle cx="4.5" cy="12.5" r="1.5"/><circle cx="11.5" cy="5.5" r="1.5"/><path d="M4.5 5v6M11.5 7c0 3-7 2-7 4"/></svg>`,
 chip:`<svg class="ico" viewBox="0 0 16 16" fill="none" stroke="currentColor"><rect x="4" y="4" width="8" height="8" rx="1.5"/><path d="M6 1.5V4M10 1.5V4M6 12v2.5M10 12v2.5M1.5 6H4M1.5 10H4M12 6h2.5M12 10h2.5"/></svg>`,
 close:`<svg class="ico" viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.4" stroke-linecap="round"><path d="M4 4l8 8M12 4l-8 8"/></svg>`,
 refresh:`<svg class="ico" viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.4" stroke-linecap="round"><path d="M13 8a5 5 0 1 1-1.6-3.7M13 2.5v3h-3"/></svg>`,
 search:`<svg class="ico" viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.4"><circle cx="7" cy="7" r="4.5"/><path d="M10.5 10.5l3 3" stroke-linecap="round"/></svg>`,
 chev:`<svg class="chev" viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"><path d="M6 4l4 4-4 4"/></svg>`,
 down:`<svg class="ico" viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"><path d="M4 6l4 4 4-4"/></svg>`,
 warn:`<svg class="ico" viewBox="0 0 16 16"><path d="M8 1.8l6.6 11.7H1.4z" fill="#E0A33E"/><path d="M8 6v4M8 11.6v.4" stroke="#1E1F22" stroke-width="1.4" stroke-linecap="round"/></svg>`,
};
const STIMG=()=>[IMG.pair,IMG.review,IMG.phone];
// 状态切换条
function states(){let b=document.getElementById('states');if(!b){b=document.createElement('div');b.id='states';document.body.appendChild(b)}
 const g=(k,o)=>`<span class="grp">${o.map(([v,t])=>`<button class="${ST[k]===v?'on':''}" onclick='ST.${k}=${JSON.stringify(v)};reset()'>${t}</button>`).join('')}</span>`;
 b.innerHTML='演示 '+g('lv',[['low','占比 38%'],['high','86%']])+g('term',[[true,'终端运行'],[false,'终端已退出']])+g('fail',[[false,'发送成功'],[true,'发送失败']])+`<button class="again" onclick="reset()">重置</button>`+
 ' <span class="grp">'+AG.map(a=>`<button class="${a==cur?'on':''}" onclick="cur='${a}';reset()"><img src="${IMG[a]}">${SESS[a].name}</button>`).join('')+'</span>';
 const t=document.getElementById('tabicon');if(t)t.src=IMG[cur]}
let footMsg='';
function reset(){ST.sent=false;footMsg='';const p=document.getElementById('pop');p.classList.remove('gone');const c=document.querySelector('.code');if(c.dataset.orig)c.innerHTML=c.dataset.orig;render()}
// 压缩：成功 → 按钮「已发送」→ 弹窗关闭、终端出现 /compact；失败 → 底栏说明，弹窗不关
function compact(){const s=S();if(!s.ok||ST.sent)return;
 if(ST.fail){footMsg='没有发出：终端未在运行或尚未就绪，请稍后再试';render();return}
 ST.sent=true;render();setTimeout(()=>{document.getElementById('pop').classList.add('gone');const c=document.querySelector('.code');c.dataset.orig=c.dataset.orig||c.innerHTML;c.innerHTML=c.dataset.orig.replace('&gt; _','&gt; /compact\n\n<span class="cli">'+SESS[cur].name+' 在终端里显示压缩过程</span>\n\n&gt; _')},520)}
if(P.get('send')==='1')setTimeout(compact,80);
