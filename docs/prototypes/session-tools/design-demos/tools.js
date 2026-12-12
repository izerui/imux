const mode=document.body.className;
const icon=name=>`<svg aria-hidden="true" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">${icons[name].map(([tag,attrs])=>`<${tag} ${Object.entries(attrs).map(([k,v])=>`${k}="${v}"`).join(' ')}/>`).join('')}</svg>`;
document.body.insertAdjacentHTML('beforeend',`<header>MCP 工具目录<small></small></header>
<label>${icon('search')}<input type="search" placeholder="搜索工具、用途或服务" aria-label="搜索工具、用途或服务"></label><main></main>`);
const input=document.querySelector('input'),main=document.querySelector('main');
let active=2,chosen='find_references',matches=[],opened=new Set([0]),filtered=new Set();
function row(t){
  return `<article><div class="line"><b>${t.title}</b>${mode==='tree'?`<code>${t.name}</code>`:''}</div>
    <p>${t.desc}</p>${mode==='split'?`<code>${t.name}</code>`:''}</article>`;
}
function detail(tool){
  chosen=tool.name;
  document.querySelectorAll('.result').forEach(el=>el.setAttribute('aria-pressed',el.dataset.name===chosen));
  const full=`mcp__${services[tool.i].id}__${tool.name}`;
  const footer=document.querySelector('footer')||document.body.appendChild(document.createElement('footer'));
  footer.innerHTML=`<div><b>${tool.title}</b><p>${tool.desc}</p><code>${full}</code></div>
    <button title="复制完整工具名" aria-label="复制完整工具名">${icon('copy')}</button>`;
  footer.querySelector('button').onclick=async function(){
    try{await navigator.clipboard.writeText(full);this.innerHTML=icon('check');setTimeout(()=>this.innerHTML=icon('copy'),1300)}
    catch{const range=document.createRange();range.selectNodeContents(footer.querySelector('code'));getSelection().removeAllRanges();getSelection().addRange(range)}
  };
}
function draw(){
  const q=input.value.trim().toLowerCase();
  const groups=services.map(s=>({...s,tools:s.tools.filter(t=>`${s.label} mcp__${s.id}__${t.name} ${t.title} ${t.desc}`.toLowerCase().includes(q))})).filter(s=>s.tools.length);
  matches=groups.flatMap(s=>s.tools);
  document.querySelector('header small').textContent=`${groups.length} 个服务　${matches.length} 个工具`;
  if(!groups.length){main.innerHTML='<p class="empty">没有匹配的工具</p>';document.querySelector('footer')?.remove();return}
  if(mode==='tree'){
    const expanded=q?filtered:opened;
    main.innerHTML=groups.map(s=>`<button class="group" data-i="${s.i}" aria-expanded="${expanded.has(s.i)}">
      ${icon(expanded.has(s.i)?'chevron-down':'chevron-right')}${icon(s.icon)}<b>${s.label}</b><code>${s.id}</code><em>${s.tools.length} 项</em></button>
      ${expanded.has(s.i)?`<div class="branch">${s.tools.map(row).join('')}</div>`:''}`).join('');
    main.querySelectorAll('button').forEach(el=>el.onclick=()=>{
      const i=+el.dataset.i;expanded.has(i)?expanded.delete(i):expanded.add(i);draw();
      main.querySelector(`[data-i="${i}"]`).focus({preventScroll:true});
    });
  }else if(mode==='split'){
    const current=groups.find(s=>s.i===active)||groups[0];
    main.innerHTML=`<aside>${groups.map(s=>`<button data-i="${s.i}" aria-pressed="${s===current}">${icon(s.icon)}<span>${s.label}<code>${s.id}</code></span></button>`).join('')}</aside>
      <div class="right"><div class="title"><strong>${current.label}</strong><small>${current.tools.length} 个工具</small></div>${current.tools.map(row).join('')}</div>`;
    main.querySelectorAll('button').forEach(el=>el.onclick=()=>{active=+el.dataset.i;draw();main.querySelector('[aria-pressed=true]').focus()});
  }else{
    matches.sort((a,b)=>[2,0,1,3].indexOf(a.i)-[2,0,1,3].indexOf(b.i));
    main.innerHTML=matches.map(t=>`<button class="result" data-i="${t.i}" data-name="${t.name}">${icon(services[t.i].icon)}<span>${t.title}<code>${t.name}</code></span><small>${services[t.i].label}</small></button>`).join('');
    main.querySelectorAll('button').forEach((el,i)=>el.onclick=()=>detail(matches[i]));
    detail(matches.find(t=>t.name===chosen)||matches[0]);
  }
}
input.oninput=()=>{filtered=new Set(services.map(s=>s.i));draw();main.scrollTop=0};
document.onkeydown=e=>{
  if(e.key==='Escape'){input.value='';input.oninput();input.focus()}
  if(mode!=='search'||!matches.length||!['ArrowUp','ArrowDown'].includes(e.key))return;
  e.preventDefault();
  const n=matches.findIndex(t=>t.name===chosen)+(e.key==='ArrowDown'?1:-1);
  detail(matches[(n+matches.length)%matches.length]);
  main.querySelector('[aria-pressed=true]').scrollIntoView({block:'nearest'});
};
draw();
