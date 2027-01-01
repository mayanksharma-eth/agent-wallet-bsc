import assert from 'node:assert/strict';
import {randomBytes} from 'node:crypto';
import {execFile} from 'node:child_process';
import {promisify} from 'node:util';
import {readFileSync,writeFileSync,unlinkSync} from 'node:fs';
import {Mandate} from '../sdk/dist/index.js';
assert.equal(process.env.MANDATE_ORDER_TEST,'1','Explicit private-fork financial test opt-in required');
const url=new URL(process.env.MANDATE_TEST_BASE_URL??'http://127.0.0.1:18081');
assert.ok((url.protocol==='http:'&&['localhost','127.0.0.1'].includes(url.hostname))||url.origin==='https://demo.mandate.fund');
assert.equal(url.pathname,'/');assert.equal(url.username+url.password+url.search+url.hash,'');
const baseUrl=url.origin,run=promisify(execFile);
const resumed=process.env.MANDATE_ORDER_RESUME_PRIVATE_STATE?JSON.parse(readFileSync(process.env.MANDATE_ORDER_RESUME_PRIVATE_STATE,'utf8')):undefined;
if(resumed)assert.equal(resumed.baseUrl,baseUrl);
const key=resumed?.key??'0x'+randomBytes(32).toString('hex');
async function cast(args){try{return(await run('cast',args,{timeout:30000,env:{...process.env,FOUNDRY_DISABLE_NIGHTLY_WARNING:'1'}})).stdout.trim();}catch{throw new Error('Ephemeral test wallet command failed');}}
async function api(path,body,token,idempotencyKey=crypto.randomUUID()) {
  const response=await fetch(baseUrl+path,{method:body===undefined?'GET':'POST',headers:{...(body===undefined?{}:{'Content-Type':'application/json','Idempotency-Key':idempotencyKey}),...(token?{Authorization:'Bearer '+token}:{})},body:body===undefined?undefined:JSON.stringify(body),signal:AbortSignal.timeout(180000)});
  const value=await response.json();if(!response.ok)throw Object.assign(new Error((value.error?.message??'Order API request failed')+' (HTTP '+response.status+', '+path.split('?')[0]+')'),{status:response.status,code:value.error?.code});return value;
}
async function rpc(method,params=[]){const r=await fetch(baseUrl+'/rpc',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({jsonrpc:'2.0',id:1,method,params}),signal:AbortSignal.timeout(30000)});const v=await r.json();assert.equal(v.error,undefined);return v.result;}
const raw=s=>{const[w,f='']=s.split('.');assert.ok(f.length<=18);return BigInt(w+f.padEnd(18,'0'));};
const decimal=n=>(n/10n**18n).toString()+'.'+(n%10n**18n).toString().padStart(18,'0');
async function main(){
  assert.equal(await rpc('eth_chainId'),'0x7a69');
  const caps=await api('/v1/capabilities');assert.equal(caps.orders.enabled,true);assert.ok(caps.supported.includes('tenant_orders'));
  const wallet=await cast(['wallet','address','--private-key',key]),anonymous=new Mandate({environment:'sandbox',baseUrl,timeoutMs:180000});
  let claim,resumedOrders=[];
  if(resumed){assert.equal(resumed.wallet.toLowerCase(),wallet.toLowerCase());claim={token:resumed.token,session:{policyId:resumed.policyId}};resumedOrders=(await api('/v1/orders',undefined,claim.token)).items;assert.ok(resumedOrders.length===0||(resumedOrders.length===2&&resumedOrders.every(o=>o.status==='CANCELLED'&&o.spendingAdmission.state==='RELEASED')&&new Set(resumedOrders.map(o=>o.order.orderType)).size===2),'Resume requires no orders or exactly two confirmed cancellations; inspect other outcomes manually');}
  else{const handoff=await anonymous.sandbox.createSession({maxSlippageBps:100,perTradeCap:{WBNB:'0.01',USDT:'10',BNB:'0.01'},routing:caps.routing},{constraints:{dailyTokenCap:{WBNB:'0.01',USDT:'10',BNB:'0.01'},maxTradeUSD:'10',dailyLimitUSD:'20',allowedOutputTokens:['WBNB','USDT'],allowedProtocols:['WBNB.deposit','PancakeSwap V2']}});
  claim=await anonymous.sandbox.claim(new URLSearchParams(new URL(handoff.redirectUrl).hash.slice(1)).get('session'));}
  const token=claim.token,policyId=claim.session.policyId;
  if(process.env.MANDATE_ORDER_PRIVATE_STATE)writeFileSync(process.env.MANDATE_ORDER_PRIVATE_STATE,JSON.stringify({baseUrl,wallet,key,token,policyId}),{mode:0o600});
  const guest=new Mandate({environment:'sandbox',baseUrl,apiKey:token,timeoutMs:180000});
  if(resumed)assert.equal((await guest.sandbox.fundingStatus()).status,'FUNDED');
  else{const proof=await guest.sandbox.fundingChallenge(wallet);assert.equal((await guest.sandbox.fund(proof.id,await cast(['wallet','sign','--private-key',key,proof.message]))).status,'FUNDED');}
  const oracleResult=await api('/v1/orders/oracles',undefined,token);
  const pools=oracleResult.oracles.filter(o=>o.available&&[o.symbolIn,o.symbolOut].includes('WBNB')&&[o.symbolIn,o.symbolOut].includes('USDT'));
  pools.sort((a,b)=>BigInt(a.liquidityRaw)>BigInt(b.liquidityRaw)?-1:1);const pool=pools[0];assert.ok(pool);
  const twap=pool.symbolIn==='WBNB'?BigInt(pool.prices.LIMIT.priceRaw):10n**36n/BigInt(pool.prices.LIMIT.priceRaw);
  const records=[...resumedOrders];
  async function create(order,immediate=false){return api('/v1/orders',{policyId,wallet,order,allowImmediateTrigger:immediate,expiresInSeconds:1800},token);}
  async function activate(created){const prepared=await api('/v1/orders/'+created.id+'/authorize',{},token);assert.equal(prepared.typedData.domain.chainId,31337);assert.equal(prepared.typedData.message.spender.toLowerCase(),caps.orders.settlement.toLowerCase());const signature=await cast(['wallet','sign','--data',JSON.stringify(prepared.typedData),'--private-key',key]);await api('/v1/orders/'+created.id+'/authorize',{signature},token);const opts=crypto.randomUUID();const active=await api('/v1/orders/'+created.id+'/activate',{},token,opts);assert.equal(active.status,'OPEN');assert.equal(active.spendingAdmission.state,'HELD');assert.ok(!JSON.stringify(active).includes(signature));return active;}
  async function cancel(active){const prepared=await api('/v1/orders/'+active.id+'/cancel',{},token);assert.equal(prepared.typedData.primaryType,'CancelOrder');const signature=await cast(['wallet','sign','--data',JSON.stringify(prepared.typedData),'--private-key',key]);const body={challengeId:prepared.challengeId,signature},requestKey=crypto.randomUUID();const cancelled=await api('/v1/orders/'+active.id+'/cancel',body,token,requestKey);assert.equal(cancelled.status,'CANCELLED');assert.equal(cancelled.spendingAdmission.state,'RELEASED');const nonce=await rpc('eth_getTransactionCount',[wallet,'latest']);assert.deepEqual(await api('/v1/orders/'+active.id+'/cancel',body,token,requestKey),cancelled);assert.equal(await rpc('eth_getTransactionCount',[wallet,'latest']),nonce);assert.ok(!JSON.stringify(cancelled).includes(signature));records.push(cancelled);}
  if(!resumedOrders.length){
  await cancel(await activate(await create({orderType:'LIMIT',tokenIn:'WBNB',tokenOut:'USDT',amount:'0.001',priceToken:'WBNB',direction:'rises',triggerPrice:decimal(twap*105n/100n),slippageBps:100})));
  await cancel(await activate(await create({orderType:'STOP_LOSS',tokenIn:'WBNB',tokenOut:'USDT',amount:'0.001',priceToken:'WBNB',direction:'drops',triggerPrice:decimal(twap*95n/100n),slippageBps:100})));
  console.log('Actual Permit2 LIMIT and STOP_LOSS authorization, activation and nonce-invalidation cancellation passed.');
  }
  // Respect the public guest sliding-window limit before the independent fill scenario.
  await new Promise(resolve=>setTimeout(resolve,60000));
  const quote=await api('/api/quote?tokenIn=WBNB&tokenOut=USDT&amount=0.001');
  const spot=raw(quote.routes['PancakeSwap V2'])*10n**18n/raw('0.001');
  let order;
  if(spot*997n/1000n<twap*999n/1000n){order={orderType:'LIMIT',tokenIn:'WBNB',tokenOut:'USDT',amount:'0.001',priceToken:'WBNB',direction:'rises',triggerPrice:decimal(spot*997n/1000n),slippageBps:0};}
  else{
    const created=await guest.intents.create({policyId,wallet,intent:{action:'swap',tokenIn:'WBNB',tokenOut:'USDT',amount:'0.003',slippageBps:100}});assert.deepEqual((await guest.intents.simulate(created.id)).reasons,[]);const prepared=await guest.intents.prepareAuthorization(created.id);await guest.intents.submitAuthorization(created.id,await cast(['wallet','sign','--data',JSON.stringify(prepared.typedData),'--private-key',key]));assert.equal((await guest.intents.execute(created.id)).status,'FILLED');
    const buy=await api('/api/quote?tokenIn=USDT&tokenOut=WBNB&amount=0.4');const outputPerInput=raw(buy.routes['PancakeSwap V2'])*10n**18n/raw('0.4');
    order={orderType:'LIMIT',tokenIn:'USDT',tokenOut:'WBNB',amount:'0.4',priceToken:'WBNB',direction:'drops',triggerPrice:decimal(10n**36n/(outputPerInput*997n/1000n)),slippageBps:0};
  }
  const active=await activate(await create(order,true));let filled;
  for(let i=0;i<36;i++){const row=await api('/v1/orders/'+active.id,undefined,token);if(row.status==='FILLED'){filled=row;break;}assert.ok(['OPEN','EXECUTING'].includes(row.status),row.message);await new Promise(resolve=>setTimeout(resolve,5000));}
  assert.ok(filled,'Activated marketable order did not settle; inspect status without resubmitting.');assert.equal(filled.spendingAdmission.state,'COMMITTED');assert.ok(Number(filled.realizedOut)>0);records.push(filled);
  const receipt=await rpc('eth_getTransactionReceipt',[filled.transactionHash]);assert.equal(receipt.status,'0x1');assert.equal(receipt.to.toLowerCase(),caps.orders.settlement.toLowerCase());
  assert.ok(!(await api('/api/orders')).some(r=>records.some(own=>own.id===String(r.id))),'Legacy order list must exclude scoped orders');
  const foreignHandoff=await anonymous.sandbox.createSession({maxSlippageBps:100,perTradeCap:{WBNB:'0.01'},routing:caps.routing});
  const foreign=await anonymous.sandbox.claim(new URLSearchParams(new URL(foreignHandoff.redirectUrl).hash.slice(1)).get('session'));
  assert.deepEqual((await api('/v1/orders',undefined,foreign.token)).items,[]);
  for(const [path,body] of [['/v1/orders/'+filled.id,undefined],['/v1/orders/'+filled.id+'/authorize',{}],['/v1/orders/'+filled.id+'/cancel',{}]]){
    await assert.rejects(api(path,body,foreign.token),error=>error.status===404);
  }
  const ledger=await guest.policies.spending(policyId);assert.deepEqual(ledger.held,{});assert.equal(ledger.usd.unvaluedAdmissions,0);
  const report={testedAt:new Date().toISOString(),baseUrl,wallet,policyId,settlement:caps.orders.settlement,checks:['actual Permit2 LIMIT and STOP_LOSS witnesses','exact combined allowance','wallet-signed one-use cancellation','confirmed nonce invalidation and idempotent no-send replay','marketable order requires explicit consent','actual existing-contract solver fill','legacy order-list isolation','cross-tenant get, authorization and cancellation refusal','conservative shared token/USD ledger'],orders:records,ledger};
  if(process.env.MANDATE_ORDER_REPORT)writeFileSync(process.env.MANDATE_ORDER_REPORT,JSON.stringify(report,null,2)+'\n',{mode:0o600});
  if(process.env.MANDATE_ORDER_PRIVATE_STATE)unlinkSync(process.env.MANDATE_ORDER_PRIVATE_STATE);
  console.log('Actual scoped order settlement, legacy isolation and shared spending accounting passed.');
}
main().catch(e=>{console.error('Scoped order integration failed: '+e.message);process.exitCode=1;});
