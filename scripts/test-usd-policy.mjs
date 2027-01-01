import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { writeFileSync } from 'node:fs';
import { Mandate } from '../sdk/dist/index.js';
assert.equal(process.env.MANDATE_USD_TEST, '1', 'Explicit fork USD test opt-in required');
const url = new URL(process.env.MANDATE_TEST_BASE_URL ?? 'http://127.0.0.1:18081');
assert.ok((url.protocol === 'http:' && ['127.0.0.1', 'localhost'].includes(url.hostname)) || url.origin === 'https://demo.mandate.fund');
assert.equal(url.pathname, '/'); assert.equal(url.username + url.password + url.search + url.hash, '');
const baseUrl = url.origin, run = promisify(execFile), priceRpc = 'https://bsc-dataseed.bnbchain.org';
async function cast(args) {try {return (await run('cast', args, {timeout: 30000, env: {...process.env, FOUNDRY_DISABLE_NIGHTLY_WARNING: '1'}})).stdout.trim();} catch {throw new Error('Ephemeral test wallet command failed');}}
async function rpc(origin, method, params = []) {
  // This independent price observer is deliberately read-only; financial execution stays in the fork API.
  assert.ok(['eth_chainId', 'eth_call', 'eth_getBlockByNumber', 'eth_getTransactionCount'].includes(method));
  const res = await fetch(origin, { method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify({jsonrpc: '2.0', id: 1, method, params}), signal: AbortSignal.timeout(20000) });
  const v = await res.json(); assert.equal(v.error, undefined); return v.result;
}
async function main() {
  assert.equal(await rpc(priceRpc, 'eth_chainId'), '0x38');
  assert.equal(await rpc(baseUrl + '/rpc', 'eth_chainId'), '0x7a69');
  const feed='0x0567F2323251f0Aab15c8dFb1967E4e8A7D42aeE';
  const round=await rpc(priceRpc, 'eth_call', [{to: feed, data: '0xfeaf968c'}, 'latest']);
  const answer=BigInt('0x'+round.slice(66,130));assert.ok(answer>0n);
  // About $0.40, leaving a useful margin below the $0.50 trade / $0.60 daily limits.
  const raw=400000n*10n**20n/answer, amount=(raw/10n**18n).toString()+'.'+(raw%10n**18n).toString().padStart(18,'0');
  const client = new Mandate({environment:'sandbox',baseUrl,timeoutMs:180000});
  const capabilities=await client.capabilities();assert.ok(capabilities.supported.includes('usd_limits'));assert.ok(capabilities.usdValuation.tokens.includes('BNB'));
  const handoff=await client.sandbox.createSession({maxSlippageBps:100,perTradeCap:{BNB:'0.01',BUSD:'1'}},{constraints:{maxTradeUSD:'0.5',dailyLimitUSD:'0.6',allowedProtocols:['WBNB.deposit']}});
  const claim=await client.sandbox.claim(new URLSearchParams(new URL(handoff.redirectUrl).hash.slice(1)).get('session'));
  const guest=new Mandate({environment:'sandbox',baseUrl,apiKey:claim.token,timeoutMs:180000}),policyId=claim.session.policyId;
  const noPrice=await guest.policies.evaluate({policyId,intent:{action:'swap',tokenIn:'BUSD',tokenOut:'WBNB',amount:'0.1',slippageBps:100}});
  assert.equal(noPrice.allowed,false);assert.ok(noPrice.reasons.some(r=>r.toLowerCase().includes('usd')));
  const key='0x'+randomBytes(32).toString('hex'),wallet=await cast(['wallet','address','--private-key',key]);
  const proof=await guest.sandbox.fundingChallenge(wallet);assert.equal((await guest.sandbox.fund(proof.id,await cast(['wallet','sign','--private-key',key,proof.message]))).status,'FUNDED');
  async function authorize() {
    const created=await guest.intents.create({policyId,wallet,intent:{action:'wrap',tokenIn:'BNB',tokenOut:'WBNB',amount,slippageBps:0}});
    assert.deepEqual((await guest.intents.simulate(created.id)).reasons,[]);
    const prepared=await guest.intents.prepareAuthorization(created.id);assert.equal(prepared.typedData.domain.chainId,31337);
    await guest.intents.submitAuthorization(created.id,await cast(['wallet','sign','--data',JSON.stringify(prepared.typedData),'--private-key',key]));return created;
  }
  const a=await authorize(),b=await authorize();const result=await guest.intents.execute(a.id);assert.equal(result.status,'FILLED');
  const admission=result.spendingAdmission;assert.equal(admission.state,'COMMITTED');assert.equal(admission.valuation.sourceChainId,56);
  assert.equal(admission.valuation.price.feed.toLowerCase(),feed.toLowerCase());assert.ok(BigInt(admission.usdMicro)>300000n && BigInt(admission.usdMicro)<500000n);
  const block=await rpc(priceRpc,'eth_getBlockByNumber',['0x'+BigInt(admission.valuation.price.blockNumber).toString(16),false]);
  assert.equal(block.hash,admission.valuation.price.blockHash);
  const at=await rpc(priceRpc,'eth_call',[{to:feed,data:'0xfeaf968c'},'0x'+BigInt(admission.valuation.price.blockNumber).toString(16)]);
  assert.equal(BigInt('0x'+at.slice(66,130)).toString(),admission.valuation.price.answer);
  const nonce=await rpc(baseUrl+'/rpc','eth_getTransactionCount',[wallet,'latest']);
  await assert.rejects(guest.intents.execute(b.id),e=>e.status===409);
  assert.equal(await rpc(baseUrl+'/rpc','eth_getTransactionCount',[wallet,'latest']),nonce);
  const ledger=await guest.policies.spending(policyId);assert.equal(ledger.usd.committed,admission.usdMicro);assert.equal(ledger.usd.held,'0');assert.equal(ledger.usd.unvaluedAdmissions,0);
  const report={testedAt:new Date().toISOString(),baseUrl,wallet,policyId,checks:['fresh read-only BSC oracle valuation','uncovered token fails closed','private-fork-only EIP-712 authorization','actual funded wrap settlement','independently matched oracle block/answer','second USD admission rejected without sending','exact conservative micro-USD ledger'],amount,admission,ledger,transactionHashes:result.execution.chainEvidence.transactions.map(t=>t.transactionHash)};
  if(process.env.MANDATE_USD_REPORT) writeFileSync(process.env.MANDATE_USD_REPORT,JSON.stringify(report,null,2)+'\n',{mode:0o600});
  console.log('Fresh USD oracle evidence, real fork settlement and daily USD rejection passed.');
}
main().catch(e=>{console.error('USD integration failed: '+e.message);process.exitCode=1;});
