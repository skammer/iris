const {openBrowser}=require('./browser.cjs');
const assert=require('node:assert/strict');
const base='http://127.0.0.1:'+process.env.IRIS_UI_PORT;
(async()=>{
  const browser=await openBrowser();
  const page=await browser.newPage({viewport:{width:390,height:844},hasTouch:true});
  page.setDefaultTimeout(7500);
  const errors=[];
  page.on('pageerror',e=>errors.push(e.message));
  try{
    await page.goto(base+'/chat');
    const form=page.locator('#chat-form'),input=form.locator('textarea'),send=form.locator('[type=submit]');
    const files=form.locator('[type=file]');
    await input.waitFor();
    let posts=0,refreshes=0;
    page.on('request',r=>{
      if(r.url().endsWith('/ui/chat'))posts++;
      if(r.url().includes('/ui/sessions?'))refreshes++;
    });
    await send.click();
    await form.getByRole('alert').waitFor();
    assert.equal(posts,0);
    await input.fill('Keep this draft');
    await files.setInputFiles(['first.png','second.png'].map(name=>({name,mimeType:'image/png',buffer:Buffer.from('fixture')})));
    await page.getByRole('button',{name:'Remove first.png'}).click();
    assert.deepEqual(await files.evaluate(el=>Array.from(el.files,f=>f.name)),['second.png']);
    let release;
    const gate=new Promise(resolve=>{release=resolve});
    await page.route('**/ui/chat',async route=>{
      await gate;
      await route.fulfill({status:429,json:{}});
    },{times:1});
    await send.click();
    await page.waitForFunction(()=>document.querySelector('#chat-form [type=submit]').disabled);
    await input.press('Enter');
    release();
    await form.getByText(/429/).waitFor();
    assert.equal(posts,1);
    assert.equal(await input.inputValue(),'Keep this draft');
    assert.equal(await files.evaluate(el=>el.files.length),1);
    await page.screenshot({path:'target/ui-review/chat-failed-390.png'});
    await page.reload();
    await input.waitFor();
    assert.equal(await input.inputValue(),'Keep this draft');
    const oldURL=page.url(),sid=await form.locator('[name=session_id]').inputValue();
    await page.route('**/ui/route?*',r=>r.fulfill({status:503,json:{}}),{times:1});
    await page.locator('#shell-tab-cron').click();
    await page.locator('#connection-notice').waitFor();
    assert.equal(page.url(),oldURL);
    await page.route('**/ui/session-detail?*',r=>r.fulfill({status:503,json:{}}),{times:1});
    await page.locator('.chat-sessions-toggle').click();
    const response=page.waitForResponse(r=>r.url().includes('/ui/session-detail?'));
    await page.locator('.session-kind-tab').last().click();
    assert.equal((await response).status(),503);
    await page.locator('#connection-notice').waitFor();
    assert.equal(page.url(),oldURL);
    assert.equal(await form.locator('[name=session_id]').inputValue(),sid);
    await page.locator('.chat-sessions-toggle').click();
    await page.waitForTimeout(300);
    const previous=refreshes;
    await page.waitForTimeout(15500);
    assert.equal(refreshes,previous,'hidden session list must not poll');
    await page.locator('#shell-tab-logs').click();
    await page.waitForURL(base+'/logs');
    await page.waitForFunction(()=>{
      const r=document.querySelector('#shell-tab-logs').getBoundingClientRect();
      return r.left>=0 && r.right<=innerWidth;
    });
    assert.deepEqual(errors,[]);
    console.log('Empty, busy, 429, file removal, 503 navigation, hidden polling and active tab passed.');
  }catch(e){console.error(errors);await page.screenshot({path:'target/ui-review/recovery-failed.png'});throw e;}
  finally{await browser.close();}
})().catch(e=>{console.error(e);process.exitCode=1;});
