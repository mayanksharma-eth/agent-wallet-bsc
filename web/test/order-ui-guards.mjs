// Browser-only fault fixtures. All API calls are intercepted; no financial request reaches a backend.
import assert from 'node:assert/strict';
import {chromium} from 'playwright';
import {writeFileSync} from 'node:fs';
import {readFile} from 'node:fs/promises';
import {createServer} from 'node:http';
let server;
if(!process.env.MANDATE_TEST_BASE_URL){
  const root=new URL('../../src/main/resources/static/',import.meta.url);
  server=createServer(async(request,response)=>{
    const name=new URL(request.url,'http://localhost').pathname.slice(1)||'sandbox.html';
    if(!/^[A-Za-z0-9_.-]+$/.test(name)){response.writeHead(404).end();return;}
    try{const data=await readFile(new URL(name,root));response.writeHead(200,{'Content-Type':name.endsWith('.js')?'text/javascript':name.endsWith('.css')?'text/css':'text/html','Cache-Control':'no-store'}).end(data);}catch{response.writeHead(404).end();}
  });
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
}
const base=new URL(process.env.MANDATE_TEST_BASE_URL??'http://127.0.0.1:'+server.address().port);
assert.ok(base.protocol==='http:'&&['localhost','127.0.0.1'].includes(base.hostname),'Guard fixtures run on a loopback review app only');
let browser;
const wallet='0x'+'a'.repeat(40),settlement='0x'+'c'.repeat(40),wbnb='0x'+'b'.repeat(40),usdt='0x'+'d'.repeat(40);let activationRequests=0;
const record={id:'7',policyId:'ui-policy',policyVersion:1,status:'AUTHORIZED',chainId:31337,settlement,order:{signer:wallet,tokenIn:wbnb,tokenOut:usdt,amountIn:'1000',minAmountOut:'1',nonce:'123',deadline:Math.floor(Date.now()/1000)+1800,orderType:'LIMIT',oracle:'0x'+'e'.repeat(40),triggerPrice:'500',direction:'ABOVE'}};
async function fixture(enabled=true,chain='0x7a69'){
  const context=await browser.newContext(),page=await context.newPage();
  await context.addInitScript(({wallet,chain})=>{
    if(!sessionStorage.getItem('mandate-sandbox'))sessionStorage.setItem('mandate-sandbox',JSON.stringify({credential:'ui-fixture-not-a-real-credential',session:{id:'ui-fixture',policyId:'ui-policy',expiresAt:Math.floor(Date.now()/1000)+3600}}));
    window.ethereum={request:async({method})=>{if(method==='eth_chainId')return chain;if(method==='eth_accounts'||method==='eth_requestAccounts')return[wallet];throw new Error('A guard fixture must never sign or send');}};
  },{wallet,chain});
  await page.route('**/v1/**',async route=>{
    const request=route.request(),path=new URL(request.url()).pathname;let result;
    if(path==='/v1/capabilities')result={analyticsEnabled:false,supported:[],tokens:{WBNB:{address:wbnb,decimals:18},USDT:{address:usdt,decimals:18}},orders:{enabled,settlement},reconciliation:{enabled:true}};
    else if(path==='/v1/policies/ui-policy')result={id:'ui-policy',version:1,configuration:{maxSlippageBps:100,perTradeCap:{WBNB:'1'},routing:'best'}};
    else if(path.endsWith('/constraints'))result={constraints:{}};
    else if(path.endsWith('/evaluate'))result={allowed:false,reasons:['Controlled preflight refusal']};
    else if(path==='/v1/orders')result={items:[record]};
    else if(path==='/v1/orders/7')result=record;
    else if(path==='/v1/orders/7/activate'){activationRequests++;await route.abort('failed');return;}
    else throw new Error('Unexpected fixture request: '+path);
    await route.fulfill({status:200,contentType:'application/json',body:JSON.stringify(result)});
  });
  await page.goto(base.origin+'/sandbox.html');await page.waitForFunction(()=>document.getElementById('status')?.textContent==='Backend policy engine connected.');return{context,page};
}
try{
  const executable=process.env.MANDATE_CHROME_PATH??(process.platform==='darwin'?'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome':undefined);
  browser=await chromium.launch({headless:true,...(executable?{executablePath:executable}:{})});
  const {context,page}=await fixture();await page.locator('#connectWallet').click();await page.waitForFunction(()=>document.getElementById('walletStatus')?.textContent.startsWith('External wallet:'));
  await page.locator('#loadOrders').click();await page.waitForFunction(()=>!document.getElementById('activateOrder').disabled);await page.locator('#activateOrder').click();await page.locator('#confirmOrderActivation').click();await page.waitForFunction(()=>document.getElementById('orderMessage')?.textContent.includes('No action was automatically retried'));
  assert.equal(activationRequests,1);assert.equal(await page.locator('#activateOrder').isDisabled(),true);
  await page.reload();await page.waitForFunction(()=>document.getElementById('status')?.textContent==='Backend policy engine connected.');await page.locator('#connectWallet').click();await page.waitForFunction(()=>document.getElementById('walletStatus')?.textContent.startsWith('External wallet:'));await page.locator('#loadOrders').click();await page.waitForFunction(()=>document.getElementById('orderMessage')?.textContent.startsWith('Loaded this tenant'));
  assert.equal(await page.locator('#activateOrder').isDisabled(),true);assert.equal(activationRequests,1);
  for(const width of [320,390,768,1440]){await page.setViewportSize({width,height:900});assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),'Connected order UI overflow at '+width);}
  await context.close();
  const disabled=await fixture(false);assert.equal(await disabled.page.locator('#createOrder').isDisabled(),true);assert.equal(await disabled.page.locator('#loadOrders').isDisabled(),true);assert.equal(await disabled.page.locator('#evaluation button').isDisabled(),false);await disabled.context.close();
  const wrong=await fixture(true,'0x38');await wrong.page.locator('#connectWallet').click();await wrong.page.waitForFunction(()=>document.getElementById('walletStatus')?.textContent.includes('Select the private sandbox network'));assert.equal(await wrong.page.locator('#createOrder').isDisabled(),true);await wrong.context.close();
  const report={testedAt:new Date().toISOString(),baseUrl:base.origin,fixture:'All v1 requests intercepted; no financial request reached a backend',checks:['lost activation response is never retried','same wallet and AUTHORIZED server state remain fenced after reload','disabled feature leaves existing policy controls usable','wrong network cannot enable order creation','connected wallet and long order records fit 320/390/768/1440px'],activationRequests};
  if(process.env.MANDATE_ORDER_UI_GUARD_REPORT)writeFileSync(process.env.MANDATE_ORDER_UI_GUARD_REPORT,JSON.stringify(report,null,2)+'\n');console.log('Order UI controlled-fault reload fence, disabled feature and wrong-network guards passed.');
}finally{await browser?.close();if(server)await new Promise(resolve=>server.close(resolve));}
