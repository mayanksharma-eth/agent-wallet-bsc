import assert from 'node:assert/strict';
import {mkdirSync,writeFileSync} from 'node:fs';
import {chromium} from 'playwright';
assert.equal(process.env.MANDATE_HOME_LIVE_TEST,'1','Explicit live session-creation test opt-in required');
const base=new URL(process.env.MANDATE_TEST_BASE_URL??'http://127.0.0.1:18087');
assert.ok(base.origin==='https://demo.mandate.fund'||base.protocol==='http:'&&['localhost','127.0.0.1'].includes(base.hostname));
const output=process.env.MANDATE_HOME_REPORT_DIR??'/tmp/mandate-home-local';mkdirSync(output,{recursive:true});
const browser=await chromium.launch({headless:true,executablePath:process.env.MANDATE_CHROME_PATH??'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'});
const checks=[],errors=[],policies=[];
try{
  for(const width of [1440,390]){
    const context=await browser.newContext({viewport:{width,height:950},colorScheme:width===390?'dark':'light'}),page=await context.newPage();
    await context.addInitScript(()=>{window.__walletRequests=[];window.ethereum={request:async({method})=>{window.__walletRequests.push(method);throw new Error('No wallet action is authorized in this navigation test');}};});
    page.on('pageerror',error=>errors.push(error.message));
    await page.goto(base.origin+'/');await page.waitForFunction(()=>document.getElementById('homeStatus')?.textContent.startsWith('Sandbox API connected'),null,{timeout:30000});
    assert.match(await page.title(),/Policy & order sandbox/);assert.equal(await page.getByRole('link',{name:'Shared trading demo',exact:true}).isVisible(),true);
    assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1));await page.screenshot({path:output+'/home-'+width+'.png',fullPage:true});
    await page.locator('#homeWbnbCap').fill('0.007');await page.locator('#homeBnbCap').fill('0.003');await page.locator('#homeUsdtCap').fill('12');await page.locator('#homeSlippage').fill('55');
    await page.locator('.home-advanced summary').click();await page.locator('#homeDailyWbnb').fill('0.02');await page.locator('#homeDailyBnb').fill('0.01');await page.locator('#homeDailyUsdt').fill('20');
    await page.locator('#startPolicySession').click();await page.waitForURL(base.origin+'/sandbox.html*',{timeout:30000});await page.waitForFunction(()=>document.getElementById('status')?.textContent==='Backend policy engine connected.',null,{timeout:45000});
    assert.equal(new URL(page.url()).hash,'');const policy=JSON.parse(await page.locator('#configuration').textContent());assert.equal(String(policy.configuration.perTradeCap.WBNB),'0.007');assert.equal(policy.configuration.maxSlippageBps,55);assert.equal(policy.constraints.dailyTokenCap.WBNB,'0.02');assert.deepEqual(policy.constraints.allowedProtocols,['PancakeSwap V2','WBNB.deposit']);
    assert.equal(await page.locator('#tenantOrders').isVisible(),true);assert.equal(await page.locator('#createOrder').isDisabled(),true);assert.deepEqual(await page.evaluate(()=>window.__walletRequests),[]);
    assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1));
    const stored=await page.evaluate(()=>{const v=JSON.parse(sessionStorage.getItem('mandate-sandbox'));return {policyId:v.session.policyId,expiresAt:v.session.expiresAt};});policies.push(stored);
    checks.push(width+'px '+(width===390?'dark':'light')+' homepage creates the exact locked policy and opens session order controls without wallet requests');
    const headers=await context.request.get(base.origin+'/');assert.equal(headers.headers()['x-frame-options'],'DENY');assert.ok(headers.headers()['content-security-policy'].includes("frame-ancestors 'none'"));assert.equal(headers.headers()['cache-control'],'no-store');
    await page.goto(base.origin+'/');await page.waitForFunction(()=>!document.getElementById('resumeSession').hidden);await page.locator('#resumeSession').click();await page.waitForFunction(()=>document.getElementById('status')?.textContent==='Backend policy engine connected.');checks.push(width+'px existing policy session resumes through the homepage');
    const legacy=await context.request.get(base.origin+'/trading.html');assert.equal(legacy.status(),200);assert.ok((await legacy.text()).includes('Ask the agent. Watch the wallet'));checks.push(width+'px shared trading demo remains served separately');
    await context.close();
  }
  assert.deepEqual(errors,[]);
  writeFileSync(output+'/report.json',JSON.stringify({testedAt:new Date().toISOString(),baseUrl:base.origin,checks,policies,pageErrors:errors,scope:'Real session creation and navigation only; no wallet connection, signature, funding or transaction was requested.'},null,2)+'\n',{mode:0o600});
  console.log('Real desktop/mobile homepage → exact policy session → order UI, resume, security headers and preserved shared-demo checks passed.');
}catch(error){console.error('Homepage integration failed: '+String(error.message).replace(/#session=[a-f0-9]{64}/g,'#session=<omitted>'));process.exitCode=1;}finally{await browser.close();}
