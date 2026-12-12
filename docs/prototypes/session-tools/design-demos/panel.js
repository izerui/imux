const $=s=>document.querySelector(s),mode=location.search.slice(1)||'a';
document.body.className=mode;
const icon=name=>`<svg aria-hidden="true" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">${icons[name].map(([tag,attrs])=>`<${tag} ${Object.entries(attrs).map(([k,v])=>`${k}="${v}"`).join(' ')}/>`).join('')}</svg>`;
$('#branch').innerHTML=icon('git-branch')+'main';
$('#status').innerHTML=[['users','结对未开启'],['clipboard-check','没有预约审查'],['smartphone','手机未绑定']].map(([k,v])=>`<span title="${v}">${icon(k)}</span>`).join('');
$('#lookup').insertAdjacentHTML('afterbegin',icon('search'));
for(const [id,k] of [['close','x'],['compact','minimize-2'],['refresh','refresh-cw']])$('#'+id).innerHTML=icon(k);
const sample={find_references:[11,4],call_hierarchy:[6,3],file_outline:[7,1],type_hierarchy:[2,0],report_progress:[8,0],read_file:[9,2],build_project:[2,1],lint_files:[4,0],send_file:[1,0]};
const tools=services.flatMap(s=>s.tools.map(t=>({...t,source:s.label,group:0,icon:s.icon,full:`mcp__${s.id}__${t.name}`,calls:sample[t.name]||[0,0]})));
const skills=[
 ['huashu-design','界面设计','制作可交互的界面原型，比较不同设计方向。',3,0],
 ['agent-browser','浏览器操作','操作网页、填写表单、截图并验证交互。',2,1],
 ['systematic-debugging','系统排错','复现问题，沿数据来源定位原因，验证修复。',1,1],
 ['test-driven-development','测试驱动开发','先用失败的测试复现问题，再实现修复。',1,0],
 ['design-patterns','设计模式','分析模块职责和扩展方式，辅助代码重构。',0,0],
 ['verification-before-completion','交付前验证','运行检查，核对测试结果与交付范围。',0,0]
].map(([name,title,desc,m,s])=>({name,title,desc,source:'技能',group:1,icon:'book-open',full:`~/.agents/skills/${name}/SKILL.md`,calls:[m,s]}));
const others=[['Bash','执行命令','在终端运行命令并读取输出。',12,3],['Read','读取文件','查看本地文件的内容。',6,2],['Edit','编辑文件','在文件中替换指定片段。',4,0],['Write','写入文件','创建文件或写入完整内容。',0,0]].map(([name,title,desc,m,s])=>({name,title,desc,source:'内置工具',group:2,icon:'square-terminal',full:name,calls:[m,s]}));
const sets=[tools,skills,others],labels=['MCP','技能','其他工具'],all=sets.flat();
let tab=mode==='b'?1:-1,full=true,selected=tools.find(t=>t.name==='find_references'),fold=new Set([2]),expanded=new Set(),searchFold=new Set(),show=new Set(),saved=0;
const total=rows=>rows.reduce(([m,s],t)=>[m+t.calls[0],s+t.calls[1]],[0,0]);
const score=t=>t.calls[0]+t.calls[1];
const count=([m,s],known=full)=>known?`<span class="number" title="主对话 ${m} 次，子代理 ${s} 次"><b class="primary">${m} 次</b><b class="secondary">${s} 次</b></span>`:'<small>未统计</small>';
const chevron=open=>icon(open?'chevron-down':'chevron-right');
function item(t){
 const rank=mode==='c',id=all.indexOf(t),open=show.has(id);
 return `<button class="item ${t.group===0&&!rank?'child':''}" data-item="${id}" aria-pressed="${rank?selected===t:open}">
 <span class="grow"><strong>${rank?icon(t.icon):''}${t.title}</strong>
 ${rank?`<small>${t.source} · ${t.name}</small>`:`<p>${t.desc}</p><code>${open?t.full:t.name}</code>`}</span>${count(t.calls)}</button>`;
}
function render(){
 const q=$('input').value.trim().toLowerCase(),main=$('main'),detail=$('#detail');
 const filtered=sets.map(rows=>rows.filter(t=>[t.name,t.desc,t.source,t.full,t.title].join(' ').toLowerCase().includes(q)));
 const state=q?searchFold:fold;
 $('nav').innerHTML=mode==='a'?'':[-1,0,1,2].map(i=>`<button class="${tab===i?'on':''}" data-tab="${i}">${labels[i]||'全部'}<small>${i<0?filtered.flat().length:filtered[i].length}</small></button>`).join('');
 $('#legend').innerHTML=`<span>${q?'匹配 '+filtered.flat().length+' 项':mode==='c'&&full?'按调用次数排序':'本会话调用次数'}</span><b class="key primary">主对话</b><b class="key secondary">子代理</b>`;
 detail.hidden=true;
 let html='';
 if(mode==='c'){
   const rows=tab===-1?filtered.flat():filtered[tab];
   if(full)rows.sort((a,b)=>score(b)-score(a));
   if(!rows.includes(selected))selected=rows[0];
   html=rows.map(item).join('');
   if(selected){
     const t=selected;
     detail.hidden=false;
     detail.innerHTML=`<div class="line"><strong>${t.title}</strong><small>${t.source}</small><span class="end">${count(t.calls)}</span><button aria-label="复制" title="复制名称或路径">${icon('copy')}</button></div><p>${t.desc}</p><code>${t.full}</code>`;
     detail.querySelector('button').onclick=async function(){
       try{await navigator.clipboard.writeText(t.full);this.innerHTML=icon('check')}
       catch{const r=document.createRange();r.selectNodeContents(detail.querySelector('code'));getSelection().removeAllRanges();getSelection().addRange(r)}
     };
   }
 }else filtered.forEach((rows,i)=>{
   if(!rows.length||(tab!==-1&&tab!==i))return;
   const open=!state.has(i),n=i?`${rows.length} 项`:`${new Set(rows.map(t=>t.i)).size} 个服务，${rows.length} 个工具`;
   if(tab===-1)html+=`<button class="group" data-group="${i}" aria-expanded="${open}">${chevron(open)}${labels[i]}<small>${n}</small><span class="end">${count(total(rows),full||(i===0&&!q))}</span></button>`;
   if(!open&&tab===-1)return;
   if(i){html+=rows.map(item).join('');return}
   const max=Math.max(1,...services.map(s=>total(tools.filter(t=>t.i===s.i)).reduce((a,b)=>a+b)));
   for(const s of services){
     const subset=rows.filter(t=>t.i===s.i);
     if(!subset.length)continue;
     const visible=q?!searchFold.has(10+s.i):expanded.has(s.i);
     const [m,a]=total(subset);
     html+=`<button class="service" data-server="${s.i}" aria-expanded="${visible}">${chevron(visible)}${icon(s.icon)}<span class="grow"><b>${s.label}</b><code>${s.id}</code>
       <span class="bar">${full||subset.length===s.tools.length?`<i style="width:${100*m/max}%"></i><i style="width:${100*a/max}%"></i>`:''}</span></span><small>${subset.length} 项</small>${count([m,a],full||subset.length===s.tools.length)}</button>`;
     if(visible)html+=subset.map(item).join('');
   }
 });
 main.innerHTML=html||'<p class="empty">没有匹配的工具或技能</p>';
}
function toggle(set,n){if(set.has(n))set.delete(n);else set.add(n)}
document.addEventListener('click',e=>{
 const btn=e.target.closest('button[data-tab],button[data-group],button[data-item],button[data-server]');
 if(!btn)return;
 const d=btn.dataset,q=$('input').value.trim();
 if(d.tab!=null){tab=+d.tab;$('main').scrollTop=0}
 if(d.group!=null)toggle(q?searchFold:fold,+d.group);
 if(d.server!=null)toggle(q?searchFold:expanded,(q?10:0)+Number(d.server));
 if(d.item!=null){selected=all[+d.item];toggle(show,+d.item)}
 render();
 const k=Object.keys(d)[0];$(`[data-${k}="${d[k]}"]`)?.focus({preventScroll:true});
});
$('input').oninput=()=>{searchFold.clear();if($('input').value.trim()){if(tab!==-1)saved=tab;tab=-1}else tab=saved;render();$('main').scrollTop=0};
saved=tab;
$('#stats').onclick=()=>{full=!full;$('#stats').textContent=full?'完整统计':'仅服务统计';render()};
$('#refresh').onclick=()=>{$('#time').textContent='更新于 '+new Date().toLocaleTimeString('zh-CN',{hour12:false});render()};
$('#close').onclick=()=>{document.body.classList.add('closed');document.body.insertAdjacentHTML('beforeend','<button id="reopen">重新打开会话信息</button>');$('#reopen').onclick=()=>{document.body.classList.remove('closed');$('#reopen').remove()}};
$('#refresh').click();
