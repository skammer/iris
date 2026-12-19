import {post,esc,button,tabs} from "./operator.js";

const sessionKey="iris.settings.session";
function remembered(){
  try{return localStorage.getItem(sessionKey)}catch{return null}
}

function diff(a,b){
  const before=a.split("\n"),after=b.split("\n");
  let first=0;
  while(first<before.length&&before[first]===after[first])first++;
  while(before.length>first&&after.length>first&&before.at(-1)===after.at(-1)){before.pop();after.pop()}
  return [before,after].map((lines,i)=>lines.slice(first).map(l=>`<div class="change-${i}">${i?"+":"−"} ${esc(l)}</div>`).join("")).join("")||"No changes";
}
class Settings extends HTMLElement {
  connectedCallback(){
    if(this.ready)return;
    this.ready=true;
    this.classList.add("op");
    this.onclick=e=>{
      const b=e.target.closest("[data-op]");
      if(b)this.run(b.dataset.op,b.dataset.value);
    };
    this.onsubmit=e=>{e.preventDefault();this.run("unlock",e.target.elements.key.value)};
    this.oninput=e=>{
      if(e.target.name==="search"){
        for(const label of this.querySelectorAll(".op-field"))label.hidden=!label.textContent.toLowerCase().includes(e.target.value.toLowerCase());
      }else if(e.target.matches("textarea")){this.text=e.target.value;this.stats()}
    };
    window.addEventListener("storage",e=>{
      if(this.auth?.["X-Iris-Session"]&&(e.key===sessionKey||e.key===null)&&!remembered())this.lock();
    });
    const token=remembered();
    this.lock();
    if(token)this.run("restore",token);
    else this.api("access").catch(()=>{});
  }
  lock(){
    this.auth=this.doc=this.index=this.text=null;
    this.innerHTML=`<form class="op-lock"><h2>Settings</h2><p>Unlock files and runtime controls with IRIS_ADMIN_KEY or admin.key in the Iris config directory.</p>
      <input type="password" name="key" aria-label="Admin key" required autocomplete="off"><button>Unlock</button>
      <label><input type="checkbox" name="remember" checked>Remember on this device until locked</label><div role="status"></div></form>`;
  }
  forget(){
    const token=this.auth?.["X-Iris-Session"];
    this.lock();
    if(token&&remembered()===token)localStorage.removeItem(sessionKey);
  }
  async api(action,body={}){
    const auth=this.auth;
    const result=await post("settings",{action,...body},auth);
    if(auth!==this.auth)throw Error("Settings locked");
    return result;
  }
  get main(){return this.querySelector(".op-main")}
  get panel(){return this.querySelector(".op-editor")}
  status(v){this.querySelector("[role=status]").textContent=v}
  stats(){
    const n=this.querySelector(".op-stats");
    if(n)n.textContent=`${this.text===this.doc.text?"":"Unsaved · "}~${Math.ceil(new TextEncoder().encode(this.text).length/4)} tokens`;
  }
  async list(){
    this.index=await this.api("list");
    this.innerHTML=`<div class="op-line">${button("Effective config","effective")}${button("Owner prompt","prompt")}${button("Soft reload","reload","soft")}${button("Full reload","reload","full")}${button("Lock","lock")}</div>
      <div role="status"></div><div class="op-layout"><aside class="op-files"></aside><section class="op-main"></section></div>`;
    let group="";
    this.querySelector(".op-files").innerHTML=this.index.files.map(({id,exists})=>{
      const [scope,...parts]=id.split("/");
      const title=scope!==group?`<h3>${esc(scope)}</h3>`:"";
      group=scope;
      return title+button(parts.join("/")+(exists?"":" +"),"read",id,id===this.doc?.id);
    }).join("");
  }
  async run(op,v){
    if(this.busy)return;
    this.busy=true;
    let storageFailed=false;
    try{
      this.status("");
      if(this.panel&&this.mode==="Form"&&!["discard","lock"].includes(op)){
        const changes=[...this.panel.querySelectorAll("[data-path]")].filter(el=>el.defaultValue!==el.value).map(el=>({path:el.dataset.path,value:el.value}));
        if(changes.length)this.text=(await this.api("form",{id:this.doc.id,text:this.text,changes})).text;
      }
      if(["lock","read","effective","prompt","discard","version","default"].includes(op)&&this.doc&&this.text!==this.doc.text&&!confirm("Discard unsaved edits?"))return;
      switch(op){
        case "lock":{
          const auth=this.auth;
          this.forget();
          if(auth?.["X-Iris-Session"])await post("settings",{action:"lock"},auth);
          return;
        }
        case "restore":
        case "unlock":{
          this.auth=op==="restore"?{"X-Iris-Session":v}:{"X-Iris-Admin":v.trim()};
          if(op==="unlock"&&this.querySelector("[name=remember]").checked){
            const {token}=await this.api("remember");
            this.auth={"X-Iris-Session":token};
            try{localStorage.setItem(sessionKey,token)}
            catch{
              storageFailed=true;
              await this.api("lock");
              this.auth={"X-Iris-Admin":v.trim()};
            }
          }
          await this.list();v="Global/SOUL.md";break;
        }
        case "read":break;
        case "reload":{
          if(!confirm(`Apply all saved settings using ${v} reload? Active services may be interrupted.`))return;
          const result=await this.api("reload",{mode:v});
          return this.status(`${v} · ${result.status}`);
        }
        case "prompt":
        case "effective":{
          this.doc=null;
          await this.list();
          this.main.innerHTML=op==="prompt"?`<h2>Owner instructions on disk</h2><p>Policy and private workspace excerpts. Tools, history and per-turn context vary.</p><pre>${esc(this.index.prompt)}</pre>`:
            `<h2>Effective config on disk</h2><p>Defaults → includes and overrides → environment. Later overrides win.</p>${this.index.sources.map(s=>`<p>${esc(s.path)} · ${esc(s.keys.join(", "))}</p>`).join("")}<h3>Agent limits</h3><pre>${esc(JSON.stringify(this.index.limits,null,2))}</pre><pre>${esc(this.index.effective)}</pre>`;
          return;
        }
        case "version":this.text=(await this.api("read",{id:this.doc.id,version:v})).draft;return await this.show("Diff");
        case "default":this.text=this.doc.default;return await this.show("Diff");
        case "view":return await this.show(v);
        case "discard":v=this.doc.id;break;
        case "validate":
        case "save":{
          const body={id:this.doc.id,revision:this.doc.revision,text:this.text};
          const result=await this.api(op,body);
          if(op==="validate")return this.status("Valid · no changes written");
          this.doc=result;this.text=result.text;
          await this.list();
          await this.show("Source");
          return this.status(this.edn?"Saved · soft reload for chat and providers, full reload for storage, queue capacity and HTTP binding.":"Saved · workspace read on next turn. Soft reload refreshes policy.");
        }
      }
      const doc=await this.api("read",{id:v});
      this.doc=doc;this.text=doc.text;
      for(const b of this.querySelectorAll(".op-files button"))b.classList.toggle("chosen",b.dataset.value===v);
      await this.show("Source");
      if(storageFailed)this.status("Browser storage unavailable. Unlocked for this page only.");
    }catch(e){
      if(e.status===403)this.forget();
      this.status(op==="lock"?"Locked locally. Could not confirm server revocation.":e.message);
    }
    finally{this.busy=false}
  }
  get edn(){return this.doc.id.endsWith(".edn")}
  async show(mode){
    const d=this.doc;
    let body;
    if(mode==="Source")body=`<textarea aria-label="File source" spellcheck="false"></textarea>`;
    if(mode==="Diff")body=`<pre>${diff(d.text,this.text)}</pre>`;
    if(mode==="Preview")body=`<div class="markdown">${(await this.api("preview",{text:this.text})).html}</div>`;
    if(mode==="History")body=d.versions.map(v=>button("Restore draft · "+new Date(Number(v.split("-")[0])).toLocaleString(),"version",v)).join("")||"No backups yet.";
    if(mode==="Form"){
      const {fields}=await this.api("form",{id:this.doc.id,text:this.text});
      body=`<input type="search" name="search" aria-label="Filter paths" placeholder="Filter paths…"><p>EDN values · inherited fields create overrides only when changed. Later files or environment may take precedence.</p>`+
        fields.map(f=>`<label class="op-field"><span>${esc(f.path)} ${f.inherited?"<small>inherited</small>":""}</span><input data-path="${esc(f.path)}" value="${esc(f.value)}"></label>`).join("");
    }
    this.mode=mode;
    this.main.innerHTML=`<div class="op-line"><b>${esc(d.id)}</b> <small>${this.index.active.includes(d.id)?"In policy":d.id.startsWith("Workspace/")?"Owner workspace":d.exists?"On disk":"New override"}</small><small class="op-stats"></small></div>
      <div class="op-line">${tabs(["Source",this.edn?"Form":"Preview","Diff","History"],mode)}
      ${d.default!=null?button("Defaults","default"):""}${button("Revert","discard")}${button("Validate","validate")}${button("Save","save")}</div>
      ${this.edn?"<small>Normalized EDN · saving rewrites formatting and removes comments. Protected fields stay on the server.</small>":""}
      <section class="op-editor">${body}</section>`;
    if(mode==="Source")this.panel.querySelector("textarea").value=this.text;
    this.stats();
  }
}
customElements.define("iris-settings",Settings);
