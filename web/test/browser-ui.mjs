import assert from 'node:assert/strict';
import { chromium } from 'playwright';
import { mkdirSync, writeFileSync } from 'node:fs';
assert.equal(process.env.MANDATE_BROWSER_UI_TEST, '1', 'Explicit real fork browser-test opt-in required');
const landing = new URL(process.env.MANDATE_LANDING_URL ?? 'http://127.0.0.1:13001');
const backend = new URL(process.env.MANDATE_TEST_BASE_URL ?? 'http://127.0.0.1:18081');
for (const url of [landing,backend]) assert.ok((url.protocol==='http:' && ['localhost','127.0.0.1'].includes(url.hostname)) || ['https://www.mandate.fund','https://demo.mandate.fund'].includes(url.origin));
const out=process.env.MANDATE_BROWSER_REPORT_DIR ?? '/tmp/mandate-browser-ui';mkdirSync(out,{recursive:true});
const browser=await chromium.launch({headless:true,executablePath:process.env.MANDATE_CHROME_PATH ?? '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'});
const errors=[],checks=[];
async function overflow(page,label) { assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1),label+' has horizontal overflow');checks.push(label+' fits viewport'); }
async function rpc(context,method,params=[]) {const res=await context.request.post(backend.origin+'/rpc',{data:{jsonrpc:'2.0',id:1,method,params}});const v=await res.json();assert.equal(v.error,undefined);return v.result;}
async function importPolicy(page) {
  await page.goto(landing.origin+'/#policy-playground');
  await page.getByLabel('Maximum trade amount',{exact:true}).fill('0.01');
  await page.getByLabel('Maximum wrap amount',{exact:true}).fill('0.01');
  await page.getByText('Enable daily token budgets',{exact:true}).click();
  await page.getByLabel('Daily WBNB budget',{exact:true}).fill('0.005');
  await page.getByLabel('Daily BNB budget',{exact:true}).fill('0.015');
  await page.getByText('Enable USD input budgets',{exact:true}).click();
  await page.getByLabel('Maximum trade USD',{exact:true}).fill('10');
  await page.getByLabel('Daily USD budget',{exact:true}).fill('20');
  await page.getByLabel('Permitted output tokens',{exact:true}).selectOption('WBNB,USDT');
  await page.getByLabel('Permitted swap provider',{exact:true}).selectOption('PancakeSwap V2');
  await page.locator('.playground').screenshot({path:out+'/playground-'+page.viewportSize().width+'.png'});
  await overflow(page,'Landing '+page.viewportSize().width);
  await page.getByRole('button',{name:'Test this policy in the sandbox'}).click();
  await page.waitForURL(backend.origin+'/sandbox.html*',{timeout:30000});
  await page.waitForFunction(()=>document.getElementById('status')?.textContent==='Backend policy engine connected.',null,{timeout:45000});
  assert.equal(new URL(page.url()).hash,'');
  assert.match(await page.locator('#configuration').textContent(),/dailyTokenCap/);
  assert.match(await page.locator('#decision').textContent(),/rejected/i);
  await overflow(page,'Sandbox '+page.viewportSize().width);
}
try {
  const desktop=await browser.newContext({viewport:{width:1440,height:1000},reducedMotion:'reduce'});
  const page=await desktop.newPage();page.on('pageerror',e=>errors.push(e.message));
  await importPolicy(page);checks.push('landing controls become locked backend constraints and reject over-limit request');
  await page.locator('#createDisposableWallet').click();
  await page.waitForFunction(()=>document.getElementById('walletStatus')?.textContent.includes('Disposable test wallet:'));
  const wallet=(await page.locator('#walletStatus').textContent()).match(/0x[0-9a-fA-F]{40}/)[0];
  await page.locator('#fundWallet').click();await page.locator('#signatureReview').waitFor({state:'visible'});
  assert.match(await page.locator('#signatureReviewDetails').textContent(),/purpose:funding/);
  await page.locator('#declineDisposableSignature').click();
  await page.waitForFunction(()=>!document.getElementById('fundWallet').disabled);
  assert.equal(await rpc(desktop,'eth_getTransactionCount',[wallet,'latest']),'0x0');checks.push('declining a real funding dialog signs/sends nothing');
  await page.locator('#fundWallet').click();await page.locator('#signatureReview').waitFor({state:'visible'});await page.locator('#approveDisposableSignature').click();
  await page.waitForFunction(()=>document.getElementById('fundingMessage')?.textContent.startsWith('Disposable funds delivered'),null,{timeout:180000});
  checks.push('trusted browser click approves separate-account test funding');
  await page.locator('#fundedExample').click();await page.waitForFunction(()=>document.getElementById('decision')?.textContent.startsWith('Allowed by'));
  assert.equal(await page.locator('#amount').inputValue(),'0.005000000000000000');
  await page.locator('#simulate').click();await page.waitForFunction(()=>document.getElementById('executionMessage')?.textContent.startsWith('Simulation passed'),null,{timeout:180000});
  await page.locator('#sign').click();await page.locator('#signatureReview').waitFor({state:'visible'});
  assert.match(await page.locator('#signatureReviewDetails').textContent(),/SwapIntent/);
  await page.locator('#approveDisposableSignature').click();await page.waitForFunction(()=>!document.getElementById('execute').disabled);
  await page.locator('#execute').click();await page.waitForFunction(()=>document.getElementById('executionMessage')?.textContent.includes('Fork execution status: FILLED'),null,{timeout:180000});
  const receipt=JSON.parse(await page.locator('#receipt').textContent());assert.equal(receipt.status,'FILLED');assert.match(receipt.execution.trade.route,/PancakeSwap V2/);
  assert.equal(receipt.execution.chainEvidence.completeness,'complete');assert.equal(receipt.spendingAdmission.valuation.sourceChainId,56);checks.push('USD controls persisted and actual execution recorded BSC oracle evidence');checks.push('actual DOM simulation, EIP-712 review and allowlisted swap settled');
  await page.locator('#loadSpending').click();await page.waitForFunction(()=>document.getElementById('spending')?.textContent.includes('5000000000000000'));
  checks.push('DOM ledger shows the committed daily input');
  await overflow(page,'Settled desktop sandbox');await page.screenshot({path:out+'/sandbox-desktop.png',fullPage:true});
  await desktop.close();
  const mobile=await browser.newContext({viewport:{width:390,height:844},isMobile:true,deviceScaleFactor:1,hasTouch:true,reducedMotion:'reduce'});
  const phone=await mobile.newPage();phone.on('pageerror',e=>errors.push(e.message));await importPolicy(phone);
  await phone.screenshot({path:out+'/sandbox-mobile.png',fullPage:true});checks.push('mobile import, locked constraints and rejection flow');await mobile.close();
  assert.deepEqual(errors,[]);
  const report={testedAt:new Date().toISOString(),landing:landing.origin,backend:backend.origin,browser:await browser.version(),checks,execution:{id:receipt.id,status:receipt.status,wallet,transactionHashes:receipt.execution.chainEvidence.transactions.map(t=>t.transactionHash)},pageErrors:errors,screenshots:['playground-1440.png','playground-390.png','sandbox-desktop.png','sandbox-mobile.png']};
  writeFileSync(out+'/report.json',JSON.stringify(report,null,2)+'\n',{mode:0o600});console.log('Desktop/mobile DOM checks, cancellation, real trusted signature dialogs and actual fork settlement passed.');
} catch(e) {console.error('Browser UI verification failed: '+e.message);process.exitCode=1;} finally {await browser.close();}
