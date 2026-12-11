const baseUrl='http://127.0.0.1:'+(process.env.IRIS_STREAM_PORT || '17431');
const {openBrowser}=require('./browser.cjs');
const {execFileSync}=require('node:child_process');
const assert=require('node:assert/strict');
const port=process.env.IRIS_STREAM_NREPL_PORT || '17432';
const repl=code=>execFileSync(process.execPath,[require.resolve('./nrepl-eval.cjs'),port,code],{encoding:'utf8'});
(async()=>{
 const browser=await openBrowser();
 const errors=[];
 try {
  assert.match(repl(`(count @(get-in post-review [:system :ui-state :session-streams]))`), /=> 0/);
  const sender=await browser.newPage(), observer=await browser.newPage();
  for(const p of [sender,observer]) {
   p.on('pageerror',e=>errors.push(e.message));
   await p.goto(baseUrl+'/chat');
   await p.locator('#session-messages-panel').waitFor();
   await p.evaluate(()=>{
    window.streamSamples=[];
    new MutationObserver(()=>{
     const text=document.querySelector('#streaming-message .message-content')?.textContent.trimEnd();
     if(text && text!==window.streamSamples.at(-1)?.text) window.streamSamples.push({time:performance.now(),text});
    }).observe(document.querySelector('#session-messages-panel'),{subtree:true,childList:true,characterData:true});
   });
  }
  repl(`(require 'agent.ui :reload) (def stream-review-original agent.ui/session-messages-fragment)
        (def stream-review-full (atom 0))
        (alter-var-root #'agent.ui/session-messages-fragment (constantly (fn [system sid & [opts]] (swap! stream-review-full inc) (stream-review-original system sid (or opts {})))))`);
  const response=sender.waitForResponse(r=>r.url().endsWith('/ui/chat')&&r.request().method()==='POST');
  await sender.locator('#chat-form textarea').fill('Stream the numbered words');
  const started=Date.now();
  await sender.locator('#chat-form button[type=submit]').click();
  await Promise.all([sender,observer].map(p=>p.waitForFunction(()=>window.streamSamples.length>=2)));
  const draft=sender.locator('#chat-form textarea');
  assert.equal(await draft.inputValue(),'');
  await draft.fill('Next draft');
  await draft.press('Enter');
  const reply=await response;
  const body=await reply.text();
  const finished=Date.now();
  await sender.waitForFunction(()=>!document.querySelector('#chat-form button[type=submit]').disabled);
  assert.equal(await draft.inputValue(),'Next draft','Enter cannot send during generation');
  await observer.waitForFunction(()=>document.querySelector('#streaming-message')?.hidden===true);
  for(const p of [sender,observer]) {
   const samples=await p.evaluate(()=>window.streamSamples);
   assert.ok(samples.length>=2 && samples.length<65,`partial count ${samples.length}`);
   for(let i=1;i<samples.length;i++) assert.ok(samples[i].text.startsWith(samples[i-1].text),'stream regressed');
   assert.ok(samples.at(-1).text.includes('word'));
   assert.equal(await p.locator('#streaming-message').evaluate(e=>e.hidden),true);
   await p.locator('#chat-stop').waitFor({state:'hidden'});
   console.log(JSON.stringify({client:p===sender?'sender':'observer',partialUpdates:samples.length}));
  }
  assert.equal((body.match(/id="session-messages-panel"/g)||[]).length,1);
  assert.ok((body.match(/HISTORY_SENTINEL/g)||[]).length<=60);
  assert.ok(body.includes('word119'));
  assert.ok(body.includes('datastar-iris-accepted'));
  const partials=body.split(/\r?\n\r?\n/).filter(f=>f.includes('datastar-iris-delta'));
  assert.equal((partials.join('').match(/word[0-9]+ /g)||[]).length,120);
  console.log('Incremental frames:',partials.length,'bytes:',Buffer.byteLength(partials.join('')));
  assert.deepEqual(errors,[]);
  console.log(JSON.stringify({elapsedMs:finished-started,postBytes:Buffer.byteLength(body),fullPatches:1}));
  assert.match(repl(`@stream-review-full`), /=> 3/);
  assert.match(repl(`@(get-in post-review [:system :ui-state :chat-posts])`), /=> \{\}/);
  repl('(reset! stream-chunks 480)');
  const longReply=sender.waitForResponse(r=>r.url().endsWith('/ui/chat')&&r.request().method()==='POST');
  await draft.press('Enter');
  const longBody=await (await longReply).text();
  const updates=longBody.split(/\r?\n\r?\n/).filter(f=>f.includes('datastar-iris-delta')).join('');
  assert.equal((updates.match(/word[0-9]+ /g)||[]).length,480);
  assert.equal((longBody.match(/id="session-messages-panel"/g)||[]).length,1);
  assert.ok(Buffer.byteLength(updates)<32000);
  console.log('480 words, delta bytes',Buffer.byteLength(updates),'total',Buffer.byteLength(longBody));
  await sender.getByText('Next draft',{exact:true}).waitFor();
  assert.equal(await draft.inputValue(),'');
  repl('(reset! stream-chunks 120)');
  const origin=await sender.locator('#chat-form [name=session_id]').inputValue();
  const created=await sender.request.post(baseUrl+'/v1/sessions',{data:{title:'Second'}});
  const sid=(await created.json()).id;
  await sender.goto(baseUrl+'/chat/'+origin);
  const late=sender.waitForResponse(r=>r.request().method()==='POST'&&r.url().endsWith('/ui/chat'));
  await draft.fill('Old chat request');
  await draft.press('Enter');
  await sender.waitForFunction(()=>document.querySelector('#streaming-message')?.textContent.includes('word'));
  await sender.locator('.session-link[data-route="/chat/'+sid+'"]').click();
  await sender.waitForURL(baseUrl+'/chat/'+sid);
  await draft.fill('My new draft');
  await (await late).finished();
  await sender.waitForFunction(()=>!document.querySelector('#chat-form [type=submit]').disabled);
  assert.equal(await draft.inputValue(),'My new draft');
  assert.doesNotMatch(await sender.locator('chat-stream').innerText(),/word\d+|Old chat request/);
  assert.equal(await sender.locator('#chat-form .chat-error').isVisible(),false);
  console.log('Late stream did not overwrite the next session');
  const file=sender.locator('#chat-form [type=file]');
  await file.setInputFiles({name:'second.png',mimeType:'image/png',buffer:Buffer.from('fixture')});
  await sender.locator('.session-link[data-route="/chat/'+origin+'"]').click();
  await sender.waitForURL(baseUrl+'/chat/'+origin);
  assert.equal(await file.evaluate(e=>e.files.length),0,'file must not follow the user to another recipient');
  assert.equal(await draft.inputValue(),'');
  await sender.locator('.session-link[data-route="/chat/'+sid+'"]').click();
  await sender.waitForURL(baseUrl+'/chat/'+sid);
  assert.equal(await draft.inputValue(),'My new draft');
  assert.deepEqual(errors,[]);
  await browser.close();
  for(let n=0;n<30;n++) {
   if(repl(`(count @(get-in post-review [:system :ui-state :session-streams]))`).includes('=> 0')) break;
   await new Promise(resolve=>setTimeout(resolve,100));
  }
  assert.match(repl(`(count @(get-in post-review [:system :ui-state :session-streams]))`), /=> 0/);
  console.log('Both SSE subscriptions released');
 } finally {
  repl('(reset! stream-chunks 120)');
  repl(`(when (bound? #'stream-review-original) (alter-var-root #'agent.ui/session-messages-fragment (constantly stream-review-original)))`);
  await browser.close();
 }
})();
