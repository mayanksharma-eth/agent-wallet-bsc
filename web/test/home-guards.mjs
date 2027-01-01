import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {readFile} from 'node:fs/promises';
import {writeFileSync} from 'node:fs';
import {chromium} from 'playwright';
const root=new URL('../../src/main/resources/static/',import.meta.url);
const server=createServer(async(request,response)=>{
  const file=new URL(request.url,'http://localhost').pathname.slice(1)||'index.html';
  if(!/^[A-Za-z0-9_.-]+$/.test(file)){response.writeHead(404).end();return;}
  try{const content=await readFile(new URL(file,root));response.writeHead(200,{'Content-Type':file.endsWith('.js')?'text/javascript':file.endsWith('.css')?'text/css':'text/html','Cache-Control':'no-store'}).end(content);}catch{response.writeHead(404).end();}
});
await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));const base='http://127.0.0.1:'+server.address().port;
const caps={environment:'sandbox',chainId:31337,supported:['isolated_policy_sessions'],tokens:{WBNB:{},USDT:{}},executionProviders:['PancakeSwap V2','Uniswap V2'],routing:'competition',orders:{enabled:true},safe:{enabled:true},mcp:{enabled:true},reconciliation:{enabled:true},usdValuation:{configured:true}};
let browser;const checks=[];
try{
  const executable=process.env.MANDATE_CHROME_PATH??(process.platform==='darwin'?'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome':undefined);
  browser=await chromium.launch({headless:true,...(executable?{executablePath:executable}:{})});
  const context=await browser.newContext(),page=await context.newPage();let creates=0,body,mode='failure';
  await page.route('**/v1/capabilities',route=>route.fulfill({status:200,contentType:'application/json',body:JSON.stringify(caps)}));
  await page.route('**/v1/sandbox/sessions',async route=>{
    creates++;body=route.request().postDataJSON();await new Promise(resolve=>setTimeout(resolve,150));
    if(mode==='failure')await route.fulfill({status:503,contentType:'application/json',body:JSON.stringify({error:{message:'Controlled temporary unavailability'}})});
    else await route.fulfill({status:200,contentType:'application/json',body:JSON.stringify({mode:'policy_locked',redirectUrl:'https://untrusted.invalid/sandbox.html#session='+'a'.repeat(64)})});
  });
  await page.goto(base);await page.waitForFunction(()=>!document.getElementById('startPolicySession').disabled);
  assert.equal(creates,0);checks.push('Opening the new root creates no session or financial operation automatically');
  for(const width of [320,390,768,1280,1440]){
    await page.setViewportSize({width,height:900});assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),'Homepage overflow '+width);
    assert.equal(await page.getByRole('link',{name:'Shared trading demo',exact:true}).isVisible(),true);
  }
  checks.push('Primary setup and shared-demo navigation remain visible at 320/390/768/1280/1440px');
  await page.locator('#startPolicySession').click();assert.equal(await page.locator('#startPolicySession').isDisabled(),true);
  await page.locator('#homeError').waitFor({state:'visible'});assert.match(await page.locator('#homeError').textContent(),/No request was automatically retried/);
  await page.waitForTimeout(250);assert.equal(creates,1);assert.equal(body.policy.perTradeCap.WBNB,'0.01');assert.deepEqual(body.constraints.allowedProtocols,['PancakeSwap V2','WBNB.deposit']);
  checks.push('One explicit session creation per attempt; failures are surfaced without automatic retries');
  mode='redirect';await page.locator('#startPolicySession').click();await page.waitForFunction(()=>document.getElementById('homeError')?.textContent.includes('unexpected session destination'));assert.equal(new URL(page.url()).origin,base);
  checks.push('Cross-origin handoff destinations are refused');
  await page.evaluate(()=>sessionStorage.setItem('mandate-sandbox',JSON.stringify({credential:'fixture-not-real-credential',session:{expiresAt:Math.floor(Date.now()/1000)+3600}})));
  await page.reload();await page.waitForFunction(()=>!document.getElementById('resumeSession').hidden);assert.equal(await page.locator('#resumeSession').getAttribute('href'),'/sandbox.html');
  checks.push('Existing valid session is resumed only through an explicit link');
  await page.route('**/v1/capabilities',route=>route.fulfill({status:200,contentType:'application/json',body:JSON.stringify({...caps,chainId:56})}));
  await page.reload();await page.waitForFunction(()=>document.getElementById('homeError')?.hidden===false);assert.equal(await page.locator('#startPolicySession').isDisabled(),true);
  checks.push('Wrong-chain backend cannot enable session creation');
  const result={testedAt:new Date().toISOString(),fixture:'Static source with intercepted API responses; no financial requests',checks};
  if(process.env.MANDATE_HOME_GUARD_REPORT)writeFileSync(process.env.MANDATE_HOME_GUARD_REPORT,JSON.stringify(result,null,2)+'\n');
  console.log('Homepage layout, visible entry links, explicit creation, no-retry, redirect and resume guards passed.');
}finally{await browser?.close();await new Promise(resolve=>server.close(resolve));}
