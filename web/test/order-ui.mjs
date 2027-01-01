import assert from 'node:assert/strict';
import {mkdirSync,writeFileSync} from 'node:fs';
import {chromium} from 'playwright';

assert.equal(process.env.MANDATE_ORDER_UI_TEST,'1','Explicit private-fork financial browser test opt-in required');
const base=new URL(process.env.MANDATE_TEST_BASE_URL??'http://127.0.0.1:18085');
assert.ok(base.origin==='https://demo.mandate.fund'||base.protocol==='http:'&&['localhost','127.0.0.1'].includes(base.hostname));
const output=process.env.MANDATE_ORDER_UI_REPORT_DIR??'/tmp/mandate-order-ui-local';mkdirSync(output,{recursive:true});
const browser=await chromium.launch({headless:true,executablePath:process.env.MANDATE_CHROME_PATH??'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'});
const checks=[],errors=[],records=[];let phase='startup';
const pause=ms=>new Promise(resolve=>setTimeout(resolve,ms));
const raw=value=>{const [whole,fraction='']=value.split('.');return BigInt(whole+fraction.padEnd(18,'0'));};
const decimal=n=>(n/10n**18n).toString()+'.'+(n%10n**18n).toString().padStart(18,'0');
async function main(){
  const context=await browser.newContext({viewport:{width:1440,height:1000},reducedMotion:'reduce'}),page=await context.newPage();page.on('pageerror',error=>errors.push(error.message));
  async function publicApi(path,body){const response=await context.request.fetch(base.origin+path,{method:body===undefined?'GET':'POST',...(body===undefined?{}:{data:body}),timeout:180000});assert.equal(response.status(),200);return response.json();}
  const chain=await publicApi('/rpc',{jsonrpc:'2.0',id:1,method:'eth_chainId',params:[]});assert.equal(chain.result,'0x7a69');
  const caps=await publicApi('/v1/capabilities');assert.equal(caps.orders.enabled,true);
  const session=await publicApi('/v1/sandbox/sessions',{policy:{maxSlippageBps:100,perTradeCap:{WBNB:'0.01',USDT:'10',BNB:'0.01'},routing:caps.routing},constraints:{dailyTokenCap:{WBNB:'0.01',USDT:'10',BNB:'0.01'},maxTradeUSD:'10',dailyLimitUSD:'20',allowedOutputTokens:['WBNB','USDT'],allowedProtocols:['WBNB.deposit','PancakeSwap V2']}});
  await page.goto(session.redirectUrl);await page.waitForFunction(()=>document.getElementById('status')?.textContent==='Backend policy engine connected.',null,{timeout:45000});
  assert.equal(new URL(page.url()).hash,'');assert.equal(await page.locator('#orderImmediate').isChecked(),false);assert.equal(await page.locator('#createOrder').isDisabled(),true);
  await page.locator('#createDisposableWallet').click();await page.waitForFunction(()=>document.getElementById('walletStatus')?.textContent.includes('Disposable test wallet:'));
  const wallet=(await page.locator('#walletStatus').textContent()).match(/0x[0-9a-fA-F]{40}/)[0];
  await page.locator('#fundWallet').click();await page.locator('#signatureReview').waitFor({state:'visible'});await page.locator('#approveDisposableSignature').click();
  await page.waitForFunction(()=>document.getElementById('fundingMessage')?.textContent.startsWith('Disposable funds delivered'),null,{timeout:180000});
  checks.push('Policy-locked guest import, default immediate-trigger refusal and trusted disposable-wallet funding');
  async function waitReady(){await page.waitForFunction(()=>!document.getElementById('orderFields').disabled,null,{timeout:5000});}
  async function row(){return JSON.parse(await page.locator('#orderReceipt').textContent());}
  async function draft(type,triggerMode='percent',trigger='5',input='WBNB',out='USDT',amount='0.001',price='WBNB',direction=type==='LIMIT'?'rises':'drops',immediate=false){
    await waitReady();await page.locator('#orderType').selectOption(type);await page.locator('#orderTokenIn').selectOption(input);await page.locator('#orderTokenOut').selectOption(out);await page.locator('#orderPriceToken').selectOption(price);await page.locator('#orderDirection').selectOption(direction);
    await page.locator('#orderAmount').fill(amount);await page.locator('#orderTriggerMode').selectOption(triggerMode);await page.locator('#orderTrigger').fill(trigger);await page.locator('#orderSlippage').fill(triggerMode==='price'?'0':'100');await page.locator('#orderImmediate').setChecked(immediate);
    await page.locator('#createOrder').click();await page.waitForFunction(()=>document.getElementById('orderMessage')?.textContent.startsWith('Unsigned draft created'),null,{timeout:180000});const value=await row();assert.equal(value.status,'DRAFT');assert.equal(value.order.orderType,type);return value;
  }
  async function sign(decline=false){
    await page.locator('#signOrder').click();await page.locator('#signatureReview').waitFor({state:'visible'});assert.match(await page.locator('#signatureReviewDetails').textContent(),/PermitWitnessTransferFrom/);
    if(decline){await page.locator('#declineDisposableSignature').click();await page.waitForFunction(()=>document.getElementById('orderMessage')?.textContent.includes('Signature declined'));assert.equal((await row()).order.status,'DRAFT');assert.equal(await page.locator('#activateOrder').isDisabled(),true);return;}
    await page.locator('#approveDisposableSignature').click();await page.waitForFunction(()=>document.getElementById('orderMessage')?.textContent.startsWith('External wallet authorization accepted'),null,{timeout:30000});assert.equal((await row()).status,'AUTHORIZED');
  }
  async function activate(fault=false){
    await page.locator('#activateOrder').click();await page.locator('#orderActivationReview').waitFor({state:'visible'});await page.locator('#declineOrderActivation').click();await page.waitForFunction(()=>document.getElementById('orderMessage')?.textContent.startsWith('Activation declined'));assert.equal((await row()).status,'AUTHORIZED');
    const id=(await row()).id;
    if(fault)await page.route('**/v1/orders/'+id+'/activate',async route=>{const response=await route.fetch({timeout:180000});assert.equal(response.status(),200);await route.abort('failed');},{times:1});
    await page.locator('#activateOrder').click();await page.locator('#orderActivationReview').waitFor({state:'visible'});await page.locator('#confirmOrderActivation').click();
    if(fault){await page.waitForFunction(()=>document.getElementById('orderMessage')?.textContent.includes('No action was automatically retried'),null,{timeout:180000});assert.equal(await page.locator('#activateOrder').isDisabled(),true);await page.locator('#refreshOrder').click();}
    await page.waitForFunction(()=>{try{return ['OPEN','FILLED'].includes(JSON.parse(document.getElementById('orderReceipt').textContent).status);}catch{return false;}},null,{timeout:180000});
    assert.equal(await page.locator('#activateOrder').isDisabled(),true);
  }
  async function cancel(decline=false){
    await page.locator('#cancelOrder').click();await page.locator('#signatureReview').waitFor({state:'visible'});assert.match(await page.locator('#signatureReviewDetails').textContent(),/CancelOrder/);
    if(decline){await page.locator('#declineDisposableSignature').click();await page.waitForFunction(()=>document.getElementById('orderMessage')?.textContent.includes('Signature declined'));await cancel();return;}
    await page.locator('#approveDisposableSignature').click();await page.waitForFunction(()=>document.getElementById('orderMessage')?.textContent.startsWith('Cancellation result: CANCELLED'),null,{timeout:180000});const value=await row();assert.equal(value.spendingAdmission.state,'RELEASED');records.push(value);
  }
  // Keep a clean shared guest-address quota window before each financial scenario.
  await pause(61000);phase='limit-order-and-lost-activation-response';await draft('LIMIT');await sign(true);await sign();await activate(true);await cancel(true);
  console.log('Real LIMIT order, explicit review refusals and lost-response recovery passed.');
  checks.push('Real LIMIT Permit2 witness and declined signature/activation/cancellation reviews');checks.push('Lost successful activation response is inspected without duplicate submission; real cancellation releases the hold');
  await pause(61000);phase='stop-loss-order';await draft('STOP_LOSS');await sign();await activate();await cancel();checks.push('Real STOP_LOSS witness, once-only activation and separate owner-signed cancellation');
  console.log('Real STOP_LOSS activation and owner-signed cancellation passed.');
  await pause(61000);phase='marketable-full-fill';
  const oracleResult=await publicApi('/v1/capabilities');assert.equal(oracleResult.orders.settlement.toLowerCase(),caps.orders.settlement.toLowerCase());
  const observations=await page.evaluate(async()=>{const saved=JSON.parse(sessionStorage.getItem('mandate-sandbox'));const response=await fetch('/v1/orders/oracles',{headers:{Authorization:'Bearer '+saved.credential}});if(!response.ok)throw new Error('Oracle request failed');return response.json();});
  const pool=observations.oracles.filter(o=>o.available&&[o.symbolIn,o.symbolOut].includes('WBNB')&&[o.symbolIn,o.symbolOut].includes('USDT')).sort((a,b)=>BigInt(a.liquidityRaw)>BigInt(b.liquidityRaw)?-1:1)[0];assert.ok(pool);
  const twap=pool.symbolIn==='WBNB'?BigInt(pool.prices.LIMIT.priceRaw):10n**36n/BigInt(pool.prices.LIMIT.priceRaw),quote=await publicApi('/api/quote?tokenIn=WBNB&tokenOut=USDT&amount=0.001'),spot=raw(quote.routes['PancakeSwap V2'])*10n**18n/raw('0.001');
  if(spot*997n/1000n<twap*999n/1000n)await draft('LIMIT','price',decimal(spot*997n/1000n),'WBNB','USDT','0.001','WBNB','rises',true);
  else{
    await page.locator('#action').selectOption('swap');await page.locator('#tokenIn').selectOption('WBNB');await page.locator('#tokenOut').selectOption('USDT');await page.locator('#amount').fill('0.003');await page.locator('#evaluation button').click();await page.waitForFunction(()=>document.getElementById('decision')?.textContent.startsWith('Allowed by'));
    await page.locator('#simulate').click();await page.waitForFunction(()=>document.getElementById('executionMessage')?.textContent.startsWith('Simulation passed'),null,{timeout:180000});await page.locator('#sign').click();await page.locator('#signatureReview').waitFor({state:'visible'});await page.locator('#approveDisposableSignature').click();await page.waitForFunction(()=>!document.getElementById('execute').disabled);await page.locator('#execute').click();await page.waitForFunction(()=>document.getElementById('executionMessage')?.textContent.includes('Fork execution status: FILLED'),null,{timeout:180000});
    const buy=await publicApi('/api/quote?tokenIn=USDT&tokenOut=WBNB&amount=0.4'),rate=raw(buy.routes['PancakeSwap V2'])*10n**18n/raw('0.4');await draft('LIMIT','price',decimal(10n**36n/(rate*997n/1000n)),'USDT','WBNB','0.4','WBNB','drops',true);
  }
  await sign();await activate();
  for(let i=0;i<12&&(await row()).status!=='FILLED';i++){await pause(5000);await page.locator('#refreshOrder').click();await page.waitForFunction(()=>!document.getElementById('refreshOrder').disabled);}
  const filled=await row();assert.equal(filled.status,'FILLED');assert.equal(filled.spendingAdmission.state,'COMMITTED');assert.ok(filled.transactionHash);records.push(filled);checks.push('Explicit marketable-trigger consent and actual existing-contract solver full fill with committed budget and RPC evidence');
  const observed=await publicApi('/rpc',{jsonrpc:'2.0',id:1,method:'eth_getTransactionReceipt',params:[filled.transactionHash]});assert.equal(observed.result.status,'0x1');assert.equal(observed.result.to.toLowerCase(),caps.orders.settlement.toLowerCase());
  await page.locator('#reconcileOrder').click();await page.waitForFunction(()=>document.getElementById('orderMessage')?.textContent.startsWith('Read-only reconciliation:'));await page.locator('#loadSpending').click();await page.waitForFunction(()=>document.getElementById('spending')?.textContent.includes('committed'));const ledger=JSON.parse(await page.locator('#spending').textContent());assert.deepEqual(ledger.held,{});
  const journal=await page.evaluate(()=>{const entry=Object.entries(sessionStorage).find(([key])=>key.startsWith('mandate-order-operations:'));return JSON.parse(entry[1]);});assert.ok(Object.keys(journal).length>=5);assert.ok(Object.values(journal).every(v=>/^[0-9a-f-]{36}$/.test(v)));checks.push('Operation journal stores only stable keys, never signatures or wallet keys');
  await page.screenshot({path:output+'/orders-desktop.png',fullPage:true});
  await page.setViewportSize({width:390,height:844});assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1));await page.locator('#tenantOrders').screenshot({path:output+'/orders-mobile.png'});checks.push('Order terms, status and controls fit a 390px phone viewport');
  await page.reload();await page.waitForFunction(()=>document.getElementById('status')?.textContent==='Backend policy engine connected.');assert.equal(await page.locator('#createOrder').isDisabled(),true);await page.locator('#loadOrders').click();await page.waitForFunction(()=>document.getElementById('orderMessage')?.textContent.startsWith('Loaded this tenant'));assert.equal(await page.locator('#activateOrder').isDisabled(),true);checks.push('Reload preserves session history and operation fences while dropping the disposable wallet key');
  assert.deepEqual(errors,[]);const report={testedAt:new Date().toISOString(),baseUrl:base.origin,browser:await browser.version(),wallet,settlement:caps.orders.settlement,ledger,checks,orders:records,pageErrors:errors,screenshots:['orders-desktop.png','orders-mobile.png']};writeFileSync(output+'/report.json',JSON.stringify(report,null,2)+'\n',{mode:0o600});await context.close();console.log('Real order UI LIMIT/STOP_LOSS cancellation, controlled lost response, actual solver fill, receipt review and mobile/reload checks passed.');
}
try{await main();}catch(error){console.error('Order browser integration failed during '+phase+': '+error.message);process.exitCode=1;}finally{await browser.close();}
