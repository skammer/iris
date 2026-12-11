const baseUrl='http://127.0.0.1:'+(process.env.IRIS_UI_PORT || '17331');
// Uses the isolated dev/ui_review.clj fixture. Removes only sessions seeded here.
const {openBrowser}=require('./browser.cjs');
const {execFileSync}=require('node:child_process');
const assert=require('node:assert/strict');
const repl=code=>execFileSync(process.execPath,[require.resolve('./nrepl-eval.cjs'),process.env.IRIS_UI_NREPL_PORT || '17332',code],{encoding:'utf8'});
(async()=>{
 const b=await openBrowser();
 try {
  repl(`(assert (= (str (or (System/getenv "IRIS_UI_REVIEW_DIR") "target/ui-review") "/review.db") (:path review-store)))
        (def review-page-sessions (mapv (fn [n] (agent.persistence.sqlite/create-session! review-store (str "Page review " n) {:metadata {:project-id (format "review-project-%03d" n)}})) (range 120)))`);
  const p=await b.newPage({viewport:{width:390,height:844}});const errors=[];
  p.on('pageerror',e=>errors.push(e.message));
  await p.goto(baseUrl+'/chat');
  await p.locator('.chat-sessions-toggle').click();
  await p.locator('.session-link').first().waitFor();
  assert.equal(await p.locator('.session-link').count(),50);
  await p.getByRole('button',{name:'Next sessions'}).click();
  await p.waitForFunction(()=>document.querySelector('.session-pagination')?.textContent.includes('51–100'));
  assert.equal(await p.locator('.session-link').count(),51);
  const firstOnPage = p.locator('.session-link').nth(1);
  const firstRoute = await firstOnPage.getAttribute('data-route');
  await firstOnPage.click();
  await p.waitForFunction(route=>document.getElementById('router-state')?.dataset.routePath===route,firstRoute);
  assert.equal(await p.locator('.session-link').count(),50);
  await p.waitForFunction(()=>document.querySelector('.chat-sessions-toggle')?.getAttribute('aria-expanded')==='false');
  await p.locator('.chat-sessions-toggle').click();
  const nextOnPage = p.locator('.session-link').nth(2);
  const nextRoute = await nextOnPage.getAttribute('data-route');
  const compactSwitch = p.waitForResponse(r=>r.url().includes('/ui/session-detail?')&&r.url().includes('sidebar=keep'));
  await nextOnPage.click();
  const compactResponse = await compactSwitch;
  assert.doesNotMatch(await compactResponse.text(),/id="sessions-panel"/);
  await p.waitForFunction(route=>document.querySelector('.session-link[aria-current=page]')?.dataset.route===route,nextRoute);
  await p.locator('.chat-sessions-toggle').click();
  assert.match(await p.locator('.session-pagination').textContent(),/51–100/);
  await p.evaluate(()=>document.activeElement?.blur());
  await p.waitForResponse(r=>r.url().includes('/ui/sessions?')&&r.url().includes('offset=50')&&r.url().includes(`session_id=${nextRoute.split('/').pop()}`),{timeout:20000});
  assert.match(await p.locator('.session-pagination').textContent(),/51–100/);
  await p.screenshot({path:'target/ui-review/session-pages-390.png'});
  await p.setViewportSize({width:320,height:568});
  assert.ok(await p.locator('.session-list').evaluate(e=>e.clientHeight>=2*e.firstElementChild.offsetHeight+6));
  await p.screenshot({path:'target/ui-review/session-pages-320.png'});
  await p.setViewportSize({width:390,height:844});
  await p.locator('.new-session-project summary').click();
  const project=p.locator('#create-session-form input[name=project_id]');
  await project.fill('review-project-119');
  await p.waitForFunction(()=>document.querySelector('#session-project-ids option')?.value==='review-project-119');
  assert.equal(await p.locator('#session-project-ids option').count(),1);
  assert.equal(await project.inputValue(),'review-project-119');
  await p.locator('.chat-sessions-toggle').click();
  await p.locator('#chat-form textarea').fill('Draft survives title change');
  const sid=await p.locator('#session-detail-panel').getAttribute('data-session-id');
  repl(`(agent.persistence.sqlite.common/with-connection review-store #(agent.persistence.sqlite.common/execute! % ["update sessions set title = ? where id = ?" "Renamed while browsing" "${sid}"]))
        ((:event-sink (:system review)) {:event-type :session.title.updated :entity-type :session :entity-id "${sid}" :payload {}})`);
  await p.waitForFunction(()=>document.querySelector('#chat-session-title')?.textContent==='Renamed while browsing');
  assert.equal(await p.locator('#chat-form textarea').inputValue(),'Draft survives title change');
  assert.match(await p.locator('.session-pagination').textContent(),/51–100/);
  assert.deepEqual(errors,[]);
  console.log('50-row pages; in-page switch without sidebar replacement; selected row; 15s refresh; project autocomplete; title update preserves draft and page: passed.');
 } finally {
  repl(`(when (bound? #'review-page-sessions) (doseq [session review-page-sessions] (agent.persistence.sqlite.common/with-connection review-store #(agent.persistence.sqlite.common/execute! % ["delete from sessions where id = ?" (:id session)]))))`);
  await b.close();
 }
})();
