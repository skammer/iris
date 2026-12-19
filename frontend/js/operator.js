export const esc = v => String(v ?? "").replace(/[&<>"']/g,c=>({"&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;","'":"&#39;"}[c]));
export const button = (label,cmd,value="",active=false) =>
  `<button type="button" data-op="${cmd}" data-value="${esc(value)}" class="${active?"chosen":""}">${esc(label)}</button>`;
export const tabs = (names,current) => names.map(n=>button(n,"view",n,current===n)).join("");
export async function post(url,body,auth={}) {
  const res=await fetch("/ui/"+url,{method:"POST",headers:{"Content-Type":"application/json","X-Iris-UI":"1",...auth},body:JSON.stringify(body)});
  const data=await res.json();
  if(!res.ok) throw Object.assign(Error(data.error||res.statusText),{status:res.status});
  return data;
}
const time = t => t ? esc(new Date(t).toLocaleString()) : "—";
const chat = (id,name) => `<a href="/chat/${encodeURIComponent(id)}">${esc(name)}</a>`;
const tag = t => `<span class="op-tag">${esc(t)}</span>`;
const empty = text => `<p class="op-muted">${esc(text)}</p>`;
const meta = t => `<small>${esc(t)}</small>`;
const row = (key,title,body) => `<details data-row="${esc(key)}"><summary>${title}</summary>${body}</details>`;
function message(m) {
  const u=m.usage, seconds=u?.["duration-ms"]/1000;
  const stats=u?`${u["prompt-tokens"]??"—"} in · ${u["completion-tokens"]??"—"} out · ${u["cached-tokens"]??"—"} cached · TTFT ${u["ttft-ms"]??u["first-token-ms"]??"—"} ms · ${seconds||"—"} s · ${seconds&&u["completion-tokens"]?(u["completion-tokens"]/seconds).toFixed(1):"—"} t/s`:"";
  return row("m"+m.id,`${tag(m.role)} @${esc(m.handle||"root")} ${meta(time(m.created_at))} ${esc(m.tools.join(", "))} ${m.excluded_from_context?tag("excluded"):""}<div class="op-cut">${esc(m.content)}</div>`,
    `${meta(stats)}<pre>${esc(m.content)}</pre>${chat(m.session_id,"Full transcript")}`);
}
function discussion(p) {
  return `<article>${tag(p.kind)} <b>@${esc(p.sender)} → @${esc(p.recipient)}</b> ${p.thread?button("#"+p.thread,"thread",p.thread):""} ${meta(time(p.created))}<pre>${esc(p.body)}</pre></article>`;
}
function contextEdit(edit, status) {
  if (!edit) return {};
  if (edit.status==="stale") return {badge:tag("Edit skipped"),body:empty("Context changed after the agent read it.")};
  const saved=edit["saved-tokens"];
  const delta=saved===0?"same size":`~${Math.abs(saved)} tokens ${saved>0?"saved":"added"}`;
  const accepted=status==="completed";
  const badge=tag(accepted?`Context edit · ${delta}`:status==="failed"?"Edit rolled back":status==="fallback"?"Edit retried":"Edit pending");
  const order=edit.order.map(id=>id===null?"note":`#${id}`).join(" → ")||"empty";
  const removed=edit.removed.map(b=>`#${b.ref} ${b.tools.join(" + ")||b.role} (~${b.tokens})`).join(", ")||"none";
  const body=`<section class="op-edit">
    <b>${accepted?"Working context":"Proposed context"} · revision ${esc(edit.revision)}</b>
    ${meta(`Edited blocks ~${edit["tokens-before"]} → ~${edit["tokens-after"]} tokens`)}
    <div>Removed · ${esc(removed)}</div><div>New order · ${esc(order)}</div>
  </section>`;
  return {badge,body};
}
function call(c) {
  const f=c.contract, pack=f.packing, o=c.outcome, u=o?.usage;
  const edit=contextEdit(f.edit,o?.status);
  const stats=o?[o.status,o.stop,(u?.["prompt-tokens"]??"—")+" in",(u?.["completion-tokens"]??"—")+" out",
    (u?.["cached-tokens"]??"—")+" cached",o["duration-ms"]+" ms","TTFT "+(o["ttft-ms"]??"—")+" ms",
    u?.["completion-tokens"]&&o["duration-ms"]?(1000*u["completion-tokens"]/o["duration-ms"]).toFixed(1)+" t/s":null
  ].filter(Boolean).join(" · "):"Attempt metrics unavailable";
  return row("c"+c.id,`${tag(c.phase)} @${esc(c.handle||"root")} · ${esc(f.provider)} / ${esc(f.model)} · step ${c.step} ${meta(time(c.recorded_at))} ${edit.badge??""}`,
    `${edit.body??""}<p>${esc(stats)}</p><p>Request ${esc(c.request_id)} · ${esc(c.status)} ${esc(c.stop||c.error)}</p>
     <p>Prompt ${esc(f["prompt-revision"])}</p>
     ${pack?meta(`Packed ${pack["tokens-before"]??"—"} → ${pack["tokens-after"]??"—"} tokens · output limit ${pack["max-output-tokens"]??"—"}`):""}
     ${f.decisions?.length?meta(f.decisions.join(" · ")):""}
     ${f.composition?.map(s=>`<div class="op-line" title="${esc(s.revision)}">${tag(s.role)} ${esc(s.scope)} ${esc(s.source||"message")} <small>~${s.tokens} tokens</small></div>`).join("")??empty("Composition unavailable for this invocation.")}
     <p>Offered tools · ${esc(f.tools.map(t=>t.name).join(", ")||"none")}</p>
     <details><summary>Invocation contract</summary><pre>${esc(JSON.stringify(f,null,2))}</pre></details>`);
}
const initialTeam=new URLSearchParams(location.search).get("team");
class Board extends HTMLElement {
  connectedCallback(){
    this.classList.add("op");
    this.inspector=this.localName==="iris-inspector";
    this.root=this.inspector?this.dataset.parent||this.dataset.session:this.root||initialTeam;
    this.view=this.inspector?"Conversation":"Live";
    this.innerHTML=`<div class="op-line op-nav"></div><div role="status"></div><div class="op-actions"></div><div class="op-feed"></div>`;
    this.onclick=e=>{
      const b=e.target.closest("[data-op]");
      if(b) this.act(b.dataset.op,b.dataset.value);
    };
    this.onchange=e=>{
      if(e.target.name==="team"){this.root=e.target.value;this.view="Live";this.data=null;this.start();}
    };
    this.onsubmit=e=>{e.preventDefault();this.submit(e.target)};
    this.start();
  }
  disconnectedCallback(){this.source?.close();clearTimeout(this.timer);this.seq++}
  get nav(){return this.querySelector(".op-nav")}
  get actions(){return this.querySelector(".op-actions")}
  get feed(){return this.querySelector(".op-feed")}
  status(t){this.querySelector("[role=status]").textContent=t}
  start(){
    this.source?.close();clearTimeout(this.timer);this.timer=null;this.source=null;
    this.filters={};this.pages=[];this.actions.innerHTML="";this.feed.innerHTML="";
    this.classList.toggle("expanded",this.view!=="Conversation");
    this.navigation();
    if(this.view!=="Conversation") this.load();
  }
  navigation(){
    const choices=this.inspector?["Conversation","Activity","Context"]:["Live","Discussions","Tasks"];
    const teams=this.data?.teams||[];
    this.nav.innerHTML=tabs(choices,this.view)+(this.inspector?
      `${this.dataset.parent?chat(this.root,"↑ Parent"):""} <a href="/agents?team=${encodeURIComponent(this.root)}">Team ↗</a>`:
      `<select name="team" aria-label="Team">${this.root&&!teams.some(t=>t.root===this.root)?`<option value="${esc(this.root)}">Current chat</option>`:""}${teams.map(t=>`<option value="${esc(t.root)}" ${t.root===this.root?"selected":""}>${esc(t.title||t.root)}</option>`).join("")}</select>${button("Refresh","refresh")}`);
  }
  async load(command={}){
    this.pending=true;
    const seq=this.seq=(this.seq||0)+1;
    try{
      const data=await post("inspect",{session:this.root,focus:this.view==="Context"?this.dataset.session:undefined,activity:this.inspector,history:this.view==="Live",...this.filters,...command});
      if(!this.isConnected||seq!==this.seq||this.view==="Conversation")return;
      this.data=data;this.root=data.root;
      this.status("");
      if(!this.root){this.feed.innerHTML=empty("No teams yet. Open a chat and select Team ↗ to spawn an agent.");return}
      if(!this.source||this.source.readyState===2){
        this.navigation();
        const source=this.source=new EventSource("/ui/board-live?session_id="+encodeURIComponent(this.root));
        source.onmessage=e=>{
          if(e.data==="ready"||this.filters.before||this.busy||this.timer||this.pending)return;
          this.timer=setTimeout(()=>{this.timer=null;if(!document.hidden)this.load()},300);
        };
        source.onerror=()=>this.status("Reconnecting…");
      }
      this.render();
      return true;
    }catch(e){this.status(e.message)}
    finally{if(seq===this.seq)this.pending=false}
  }
  act(op,v){
    if(this.busy)return;
    if(op==="view"){this.view=v;this.start()}
    if(op==="refresh")this.load();
    if(op==="thread"||op==="sender"){
      this.view=this.inspector?"Activity":"Discussions";
      this.filters={[op]:op==="thread"?Number(v):v};this.pages=[];this.actions.innerHTML="";this.navigation();this.load();
    }
    if(op==="older"){this.pages.push(this.filters.before);this.filters.before=this.data.posts.at(-1).id;this.load()}
    if(op==="newer"){this.filters.before=this.pages.pop();this.load()}
    if(op==="reset"){this.filters={};this.pages=[];this.actions.innerHTML="";this.load()}
    if(op==="compose"){
      const [type,agent,id]=v.split("/");
      const task=this.data.tasks.find(t=>t.id===Number(id));
      this.actions.innerHTML=`<form class="op-line"><input type="hidden" name="type" value="${esc(type)}">
        <b>${esc(type)}</b><input required name="agent" placeholder="agent" aria-label="Agent" maxlength="31" value="${esc(agent)}">
        ${type==="Message"?`<select name="kind" aria-label="Kind"><option>question</option><option>info</option><option>answer</option><option>progress</option><option>blocked</option></select><input name="thread" type="number" placeholder="Task #" aria-label="Thread">`:
        `<input name="needs" placeholder="Needs 1,2" aria-label="Prerequisites" value="${esc(task?.needs)}">`}
        <textarea required maxlength="6000" name="body" placeholder="${type==="Message"?"Questions wake agents":"Task description"}">${esc(task?.task)}</textarea>
        <button>Send</button>${button("Dismiss","dismiss")}</form>`;
      this.actions.querySelector(agent?"textarea":"input[name=agent]").focus();
    }
    if(op==="dismiss")this.actions.innerHTML="";
    if(["stop_agent","cancel-team","cancel"].includes(op)&&confirm(`${op} ${v}? Pending work will be cancelled.`))
      this.load(op==="cancel"?{action:"task",input:{action:"cancel",id:Number(v)}}:{action:op,input:{agent:v}});
  }
  async submit(form){
    if(this.busy)return;
    const {type,agent,kind,thread,body,needs,sender,since}=Object.fromEntries(new FormData(form));
    if(!type){
      this.filters={sender:sender||undefined,kind:kind||undefined,thread:Number(thread)||undefined,since:since?new Date(since).toISOString():undefined};
      this.pages=[];return this.load();
    }
    this.busy=true;
    const ok=await this.load(type==="Message"?{action:"send_message",input:{to:agent,kind,text:body,thread:Number(thread)||undefined}}:
      {action:type==="Spawn"?"spawn_agent":"task",input:{agent,task:body,needs:needs.trim()?needs.split(",").map(Number):[],action:type==="Spawn"?undefined:"create"}});
    if(ok)form.remove();
    this.busy=false;
  }
  render(){
    const {members,limits,tasks,posts,edges,messages,calls}=this.data;
    let html="";
    if(this.view==="Live"){
      const sum=k=>members.reduce((n,m)=>n+m[k],0);
      html=`<div class="op-line">${button("+ Spawn","compose","Spawn/")}${members.length?button("Cancel team","cancel-team"):""} ${meta(`${sum("turns")}/${limits["max-turns"]} turns · ${sum("tokens")}/${limits["max-tokens"]} tokens`)}</div>`;
      html+=members.map(m=>row(m.sid,`${tag(m.state)} <b>${m.handle==="root"?"":"↳ "}@${esc(m.handle)}</b> ${meta(`${m.unread} unread · ${m.turns} turns · ${m.tokens} tokens`)} ${m.task?"#"+m.task:""} ${m.step?"step "+m.step+"/"+limits["max-steps"]:""}`,
        `<div class="op-line">${chat(m.sid,"Transcript ↗")} ${m.handle!=="root"&&m.state!=="stopped"?button("Message / wake","compose","Message/"+m.handle)+button("Assign","compose","Assign/"+m.handle)+button("Stop","stop_agent",m.handle):""}
        ${m.until_ms?meta("Lease until "+time(m.until_ms)):m.state==="waiting"?meta("Waiting until "+time(m.deadline)):""}</div>
        ${posts.filter(p=>p.id>m.cursor&&[m.handle,"all"].includes(p.recipient)&&p.sender!==m.handle).map(discussion).join("")}
        ${messages.filter(x=>x.session_id===m.sid).slice(0,5).map(message).join("")}`)).join("");
      if(edges.length)html+=`<h3>Message flow</h3>${edges.map(e=>`<div class="op-line">${button("@"+e.sender,"sender",e.sender)} ── ${e.n} → ${button("@"+e.recipient,"sender",e.recipient)}</div>`).join("")}`;
    }else if(this.view==="Tasks"){
      html=tasks.map(t=>`<article>${button("#"+t.id,"thread",t.id)} @${esc(t.owner)} ${tag(t.state)} ${t.needs?meta("Needs "+t.needs):""}<pre>${esc(t.task)}</pre><pre>${esc(t.result)}</pre>${["ready","claimed","blocked","waiting"].includes(t.state)?button("Cancel","cancel",t.id):button("Retry / reassign","compose","Retry/"+t.owner+"/"+t.id)}</article>`).join("");
    }else if(this.view==="Discussions"){
      if(!this.actions.firstChild)this.actions.innerHTML=`<form class="op-line">${["sender","kind","thread"].map(n=>`<input name="${n}" aria-label="${n}" placeholder="${n}" value="${esc(this.filters[n])}">`).join("")}<input type="datetime-local" name="since" aria-label="Since"><button>Filter</button>${button("Clear","reset")}</form>`;
      html=posts.map(discussion).join("")+`<div class="op-line">${this.pages.length?button("Newer","newer"):""}${posts.length===100?button("Older","older"):""}</div>`;
      if(!posts.length)html+=empty("No matching posts.");
    }else if(this.view==="Activity"){
      html=this.filters.thread?button("All activity","reset")+posts.map(discussion).join(""):
        [...posts.map(p=>[p.created,discussion(p)]),...messages.map(m=>[m.created_at,message(m)]),...calls.map(c=>[c.recorded_at,call(c)])].sort((a,b)=>Date.parse(b[0])-Date.parse(a[0])).map(x=>x[1]).join("");
    }else html=calls.filter(c=>c.session_id===this.dataset.session).map(call).join("");
    const opened=new Set([...this.feed.querySelectorAll("details[open]")].map(el=>el.dataset.row));
    const top=this.feed.scrollTop;
    this.feed.innerHTML=html||empty(this.view==="Context"?"No recorded model calls in this session.":"Nothing here yet.");
    this.feed.querySelectorAll("[data-row]").forEach(el=>{el.open=opened.has(el.dataset.row)});
    this.feed.scrollTop=top;
  }
}
customElements.define("iris-agents",Board);
customElements.define("iris-inspector",class extends Board{});
