const {openBrowser}=require('./browser.cjs');
const assert=require('node:assert/strict');
const base='http://127.0.0.1:'+process.env.IRIS_UI_PORT;
(async()=>{
  const browser=await openBrowser();
  const page=await browser.newPage({viewport:{width:1280,height:640}});
  page.setDefaultTimeout(7500);
  const errors=[],routes=[];
  page.on('pageerror',e=>errors.push(e.message));
  page.on('request',r=>{
    const url=new URL(r.url());
    if(url.pathname==='/ui/route') routes.push(url.searchParams.get('tab'));
  });
  const tab=name=>page.locator('#shell-tab-'+name);
  const select=async name=>{
    await tab(name).click();
    await page.locator('#workspace-content[aria-labelledby=shell-tab-'+name+']').waitFor();
    assert.equal(await tab(name).getAttribute('aria-selected'),'true');
    assert.equal(await page.locator('#shell-nav [tabindex="0"]').count(),1);
    assert.equal(await page.locator('#workspace-content').count(),1);
    assert.equal(new URL(page.url()).pathname.split('/')[1],name);
  };
  try {
    await page.goto(base+'/chat');
    const draft=page.locator('#chat-form textarea');
    await draft.fill('Draft kept');
    const image=page.locator('img.message-media__image').first();
    await image.scrollIntoViewIfNeeded();
    assert.equal(await image.evaluate(async el=>{await el.decode();return el.naturalWidth}),1);
    assert.match(await image.getAttribute('src'),/^\/ui\/chat\/image\?/);
    await select('logs');
    await select('cron');
    await page.locator('.cron-tabs').getByText('New job').click();
    const prompt=page.locator('#cron-create-form textarea');
    await prompt.fill('New job draft');
    let release;
    const gate=new Promise(resolve=>{release=resolve});
    await page.route('**/ui/logs?*',async r=>{
      await gate;
      await r.fulfill({status:503,json:{}});
    },{times:1});
    const pending=page.waitForRequest('**/ui/logs?*');
    await select('logs');
    await pending;
    assert.ok(await page.locator('#logs-panel').isVisible());
    release();
    await page.locator('#connection-notice').waitFor();
    await select('cron');
    assert.equal(await prompt.inputValue(),'New job draft');
    const live=page.waitForRequest('**/ui/session/live?*');
    await select('chat');
    await live;
    assert.equal(await draft.inputValue(),'Draft kept');
    assert.deepEqual(routes,['logs','cron']);
    const refreshed=page.waitForResponse('**/ui/logs?*');
    await select('logs');
    assert.equal((await refreshed).status(),200);
    await page.locator('.log-record__summary').first().click();
    await page.locator('.log-record[open] pre').first().waitFor();
    await select('chat');
    await select('logs');
    assert.ok(await page.locator('.log-record[open] pre').first().isVisible());
    const cold=page.waitForRequest('**/ui/route?tab=tools*');
    await page.route('**/ui/route?tab=tools*',async r=>{
      await new Promise(resolve=>setTimeout(resolve,300));
      await r.continue();
    },{times:1});
    await tab('tools').click();
    await cold;
    await select('cron');
    await page.waitForTimeout(450);
    assert.equal(await prompt.inputValue(),'New job draft');
    assert.deepEqual(errors,[]);
    console.log('Cached tabs, image, live reconnect, drafts, errors and cancellation passed');
  } finally {await browser.close()}
})().catch(error=>{console.error(error);process.exitCode=1});
