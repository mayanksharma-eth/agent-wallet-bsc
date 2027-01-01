import assert from 'node:assert/strict';
import {readFileSync,writeFileSync} from 'node:fs';
import {execFile} from 'node:child_process';
import {promisify} from 'node:util';
import {Wallet,JsonRpcProvider} from 'ethers';

assert.equal(process.env.MANDATE_RECONCILIATION_TEST,'1','Explicit local financial recovery test opt-in required');
const state=JSON.parse(readFileSync(process.env.MANDATE_LOCAL_REVIEW_STATE??'/tmp/mandate-remaining-services.json','utf8'));
const base=new URL(state.api),rpcUrl=new URL(state.rpc);
for(const url of [base,rpcUrl])assert.ok(url.protocol==='http:'&&url.hostname==='127.0.0.1','SQL fault fixtures are local review only');
assert.ok(state.folder.startsWith('/tmp/mandate-remaining-'));const run=promisify(execFile),provider=new JsonRpcProvider(rpcUrl.origin),owner=Wallet.createRandom();
let phase='startup';
async function api(path,body,token,key=crypto.randomUUID()){
  const response=await fetch(base.origin+path,{method:body===undefined?'GET':'POST',headers:{...(token?{Authorization:'Bearer '+token}:{}),...(body===undefined?{}:{'Content-Type':'application/json','Idempotency-Key':key})},body:body===undefined?undefined:JSON.stringify(body),signal:AbortSignal.timeout(90000)});
  assert.equal(response.status,200,'Recovery test request failed: '+path);return response.json();
}
async function sql(statement){
  const result=await run('java',['-cp',state.folder+'/h2.jar','org.h2.tools.Shell','-url','jdbc:h2:tcp://127.0.0.1:19525/'+state.folder+'/db;DB_CLOSE_DELAY=-1','-user','sa','-password','','-sql',statement]);assert.ok(!result.stdout.includes('Error:'));
}
async function main(){
  assert.equal((await provider.getNetwork()).chainId,31337n);assert.ok((await provider.send('anvil_metadata',[])).forkedNetwork);
  const caps=await api('/v1/capabilities');assert.equal(caps.reconciliation.enabled,true);
  const handoff=await api('/v1/sandbox/sessions',{policy:{maxSlippageBps:100,perTradeCap:{BNB:'0.002'},routing:caps.routing},constraints:{dailyTokenCap:{BNB:'0.002'},allowedOutputTokens:['WBNB'],allowedProtocols:['WBNB.deposit']}});
  const claim=await api('/v1/sandbox/sessions/claim',{reference:new URLSearchParams(new URL(handoff.redirectUrl).hash.slice(1)).get('session')}),token=claim.token,policyId=claim.session.policyId;
  const challenge=await api('/v1/sandbox/funding/challenge',{wallet:owner.address},token);assert.equal((await api('/v1/sandbox/funding',{challengeId:challenge.id,signature:await owner.signMessage(challenge.message)},token)).status,'FUNDED');
  phase='real-eoa-full-fill';const draft=await api('/v1/intents',{policyId,wallet:owner.address,intent:{action:'wrap',tokenIn:'BNB',tokenOut:'WBNB',amount:'0.001',slippageBps:0}},token);
  const prepared=await api('/v1/intents/'+draft.id+'/authorize',{},token),types={...prepared.typedData.types};delete types.EIP712Domain;
  await api('/v1/intents/'+draft.id+'/authorize',{signature:await owner.signTypedData(prepared.typedData.domain,types,prepared.typedData.message)},token);
  const filled=await api('/v1/intents/'+draft.id+'/execute',{},token);assert.equal(filled.status,'FILLED');assert.equal(filled.spendingAdmission.state,'COMMITTED');assert.match(draft.id,/^[0-9]+$/);
  const before=await provider.send('eth_getTransactionCount',[owner.address,'latest']);
  phase='lost-terminal-commit-fixture';
  await sql("UPDATE developer_intents SET status='UNKNOWN',completed_at=0 WHERE id='"+draft.id+"'; UPDATE developer_spending SET state='HELD' WHERE intent_id='"+draft.id+"'");
  const key=crypto.randomUUID(),result=await api('/v1/executions/'+draft.id+'/reconcile',{},token,key);assert.equal(result.status,'FILLED');assert.equal(result.transactionSubmission,false);
  assert.deepEqual(await api('/v1/executions/'+draft.id+'/reconcile',{},token,key),result);assert.equal(await provider.send('eth_getTransactionCount',[owner.address,'latest']),before);
  const receipt=await api('/v1/executions/'+draft.id+'/receipt',undefined,token);assert.equal(receipt.spendingAdmission.state,'COMMITTED');
  const ledger=await api('/v1/policies/'+policyId+'/spending',undefined,token);assert.deepEqual(ledger.held,{});assert.equal(ledger.committed.BNB,'1000000000000000');
  const report={testedAt:new Date().toISOString(),environment:'isolated shared-H2 private BSC fork',fixture:'After real EOA wrap settlement, terminal SQL state was set UNKNOWN and reservation HELD while retaining the durable full-fill trade, terms and journal.',resourceId:draft.id,reconciliation:result.reconciliation,status:result.status,reservation:'COMMITTED',reconciliationAndReplaySentNoTransaction:true,ledger};
  if(process.env.MANDATE_RECONCILIATION_REPORT)writeFileSync(process.env.MANDATE_RECONCILIATION_REPORT,JSON.stringify(report,null,2)+'\n',{mode:0o600});console.log('Real EOA full-fill receipt recovered from UNKNOWN/HELD without resubmission or duplicate spending.');
}
main().catch(()=>{console.error('Local receipt reconciliation failed during '+phase+'. Inspect sanitized backend responses.');process.exitCode=1;});
