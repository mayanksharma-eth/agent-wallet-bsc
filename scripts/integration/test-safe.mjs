import assert from 'node:assert/strict';
import {readFileSync,writeFileSync,unlinkSync} from 'node:fs';
import {resolve,dirname} from 'node:path';
import {fileURLToPath} from 'node:url';
import {ContractFactory,Contract,JsonRpcProvider,Wallet,NonceManager,ZeroAddress,hashMessage,concat,Interface} from 'ethers';

assert.equal(process.env.MANDATE_SAFE_TEST,'1','Explicit private-fork financial test opt-in required');
const root=resolve(dirname(fileURLToPath(import.meta.url)),'../..');
const base=new URL(process.env.MANDATE_TEST_BASE_URL??'http://127.0.0.1:18083');
const alternate=new URL(process.env.MANDATE_TEST_SECONDARY_URL??base.origin);
for(const url of [base,alternate])assert.ok(url.origin==='https://demo.mandate.fund'||(url.protocol==='http:'&&['127.0.0.1','localhost'].includes(url.hostname)));
const rpcUrl=new URL(process.env.MANDATE_PRIVATE_RPC??'http://127.0.0.1:18551');
assert.equal(rpcUrl.protocol,'http:');assert.ok(['127.0.0.1','localhost'].includes(rpcUrl.hostname));
const provider=new JsonRpcProvider(rpcUrl.origin),owners=[Wallet.createRandom(),Wallet.createRandom()].sort((a,b)=>BigInt(a.address)<BigInt(b.address)?-1:1);
const deployer=new NonceManager(Wallet.createRandom().connect(provider));
let phase='startup',approvalCount=0;
class ApiError extends Error{constructor(status,body){super(body.error?.message??'API request failed');this.status=status;this.code=body.error?.code;}}
async function api(path,body,token,key=crypto.randomUUID(),origin=base.origin){
  const options={method:body===undefined?'GET':'POST',headers:{...(token?{Authorization:'Bearer '+token}:{}),...(body===undefined?{}:{'Content-Type':'application/json','Idempotency-Key':key})},body:body===undefined?undefined:JSON.stringify(body),signal:AbortSignal.timeout(180000)};
  let response=await fetch(origin+path,options);
  if(response.status===429){await new Promise(r=>setTimeout(r,61000));response=await fetch(origin+path,{...options,signal:AbortSignal.timeout(180000)});}
  const value=await response.json();if(!response.ok)throw new ApiError(response.status,value);return value;
}
async function session(policy,constraints){const handoff=await api('/v1/sandbox/sessions',{policy,...(constraints?{constraints}:{})});return api('/v1/sandbox/sessions/claim',{reference:new URLSearchParams(new URL(handoff.redirectUrl).hash.slice(1)).get('session')});}
function artifact(relative){return JSON.parse(readFileSync(resolve(root,'contracts/node_modules/@safe-global/safe-contracts/build/artifacts/contracts',relative),'utf8'));}
async function deploy(relative,args=[]){const item=artifact(relative),factory=new ContractFactory(item.abi,item.bytecode,deployer);const contract=await factory.deploy(...args);await contract.waitForDeployment();return contract;}
async function signSafe(typedData){
  assert.equal(typedData.domain.chainId,31337);const types={...typedData.types};delete types.EIP712Domain;
  const signatures=[];for(const owner of owners){approvalCount++;signatures.push(await owner.signTypedData(typedData.domain,types,typedData.message));}return concat(signatures);
}
async function ownership(safe,challenge){
  assert.equal(challenge.wallet.toLowerCase(),safe.toLowerCase());assert.ok(challenge.message.includes('Chain ID: 31337'));
  return signSafe({domain:{chainId:31337,verifyingContract:safe},types:{SafeMessage:[{name:'message',type:'bytes'}]},message:{message:hashMessage(challenge.message)}});
}
async function main(){
  assert.equal((await provider.getNetwork()).chainId,31337n);assert.ok((await provider.send('anvil_metadata',[])).forkedNetwork);
  await provider.send('anvil_setBalance',[await deployer.getAddress(),'0x2c68af0bb140000']);
  phase='real-safe-deployment';
  const singleton=await deploy('Safe.sol/Safe.json'),handler=await deploy('handler/CompatibilityFallbackHandler.sol/CompatibilityFallbackHandler.json');
  const proxy=await deploy('proxies/SafeProxy.sol/SafeProxy.json',[await singleton.getAddress()]);const safe=await proxy.getAddress();
  const contract=new Contract(safe,artifact('Safe.sol/Safe.json').abi,deployer);
  await(await contract.setup(owners.map(o=>o.address),2,ZeroAddress,'0x',await handler.getAddress(),ZeroAddress,0,ZeroAddress)).wait();
  assert.equal(await contract.getThreshold(),2n);const ethereumNonce=await provider.getTransactionCount(safe,'latest');
  const caps=await api('/v1/capabilities');assert.equal(caps.safe.enabled,true);assert.equal(caps.safe.authorization,'safe_owner_signatures');
  const policy={maxSlippageBps:100,perTradeCap:{BNB:'0.005',WBNB:'0.005'},routing:caps.routing};
  const claim=await session(policy,{dailyTokenCap:{BNB:'0.005',WBNB:'0.005'},maxTradeUSD:'10',dailyLimitUSD:'20',allowedOutputTokens:['WBNB','USDT'],allowedProtocols:['WBNB.deposit','PancakeSwap V2']});
  const token=claim.token,policyId=claim.session.policyId;
  const privateState=process.env.MANDATE_SAFE_PRIVATE_STATE;
  if(privateState)writeFileSync(privateState,JSON.stringify({baseUrl:base.origin,safe,ownerKeys:owners.map(o=>o.privateKey),token,policyId}),{mode:0o600});
  phase='erc1271-funding';
  const proof=await api('/v1/sandbox/funding/challenge',{wallet:safe},token);const proofSignature=await ownership(safe,proof);
  assert.equal((await api('/v1/sandbox/funding',{challengeId:proof.id,signature:proofSignature},token)).status,'FUNDED');
  console.log('Real 2-of-2 Safe ERC-1271 ownership proof and isolated fork funding passed.');
  const foreign=await session(policy);const records=[];
  async function create(intent){return api('/v1/safe/intents',{policyId,wallet:safe,intent},token);}
  async function authorize(row,testInsufficient=false){
    const prepared=await api('/v1/safe/intents/'+row.id+'/authorize',{},token);assert.equal(prepared.typedData.primaryType,'SafeTx');assert.equal(prepared.typedData.domain.verifyingContract.toLowerCase(),safe.toLowerCase());
    const signatures=await signSafe(prepared.typedData);
    if(testInsufficient)await assert.rejects(api('/v1/safe/intents/'+row.id+'/authorize',{signature:signatures.slice(0,132)},token),e=>e.status===403);
    await api('/v1/safe/intents/'+row.id+'/authorize',{signature:signatures},token);
    return signatures;
  }
  async function settled(id){
    let row=await api('/v1/safe/intents/'+id,undefined,token);
    if(row.status!=='FILLED'){await provider.send('evm_mine',[]);row=await api('/v1/safe/intents/'+id+'/reconcile',{},token);}
    assert.equal(row.status,'FILLED');assert.equal(row.spendingAdmission.state,'COMMITTED');
    const observed=row.execution.chainEvidence.transactions.find(tx=>tx.to?.toLowerCase()===safe.toLowerCase()&&tx.status==='success');assert.ok(observed);
    const receipt=await provider.getTransactionReceipt(observed.transactionHash);assert.equal(receipt.status,1);assert.equal(receipt.to.toLowerCase(),safe.toLowerCase());assert.notEqual(receipt.from.toLowerCase(),safe.toLowerCase());
    const safeInterface=new Interface(artifact('Safe.sol/Safe.json').abi);assert.ok(receipt.logs.some(log=>{try{const parsed=safeInterface.parseLog(log);return parsed?.name==='ExecutionSuccess'&&parsed.args.txHash.toLowerCase()===row.safeTxHash.toLowerCase();}catch{return false;}}));
    assert.ok(!JSON.stringify(row).includes('cancel_signature'));records.push(row);return row;
  }
  // Leave the shared per-address guest window before testing financial admission from two app processes.
  await new Promise(r=>setTimeout(r,61000));phase='owner-authorized-wrap-and-cross-process-admission';
  const wrap=await create({action:'wrap',tokenIn:'BNB',tokenOut:'WBNB',amount:'0.001',slippageBps:0});await authorize(wrap,true);
  await assert.rejects(api('/v1/safe/intents/'+wrap.id,undefined,foreign.token),e=>e.status===404);
  const firstKey=crypto.randomUUID(),secondKey=crypto.randomUUID();
  const racing=await Promise.allSettled([api('/v1/safe/intents/'+wrap.id+'/execute',{},token,firstKey),api('/v1/safe/intents/'+wrap.id+'/execute',{},token,secondKey,alternate.origin)]);
  assert.equal(racing.filter(r=>r.status==='fulfilled').length,1);assert.ok(racing.some(r=>r.status==='rejected'&&r.reason.status===409));
  await settled(wrap.id);
  const safeNonceAfterWrap=await contract.nonce();assert.equal(safeNonceAfterWrap,1n);
  await assert.rejects(api('/v1/intents/'+wrap.id+'/execute',{},token),e=>e.status===409);
  phase='atomic-safe-swap';
  const swap=await create({action:'swap',tokenIn:'WBNB',tokenOut:'USDT',amount:'0.001',slippageBps:100});await authorize(swap);await api('/v1/safe/intents/'+swap.id+'/execute',{},token);await settled(swap.id);
  assert.equal(await contract.nonce(),2n);
  const wbnb=new Contract(caps.tokens.WBNB.address,['function allowance(address,address) view returns(uint256)'],provider);
  for(const router of records[1].calls.filter(c=>c.purpose==='Swap to the Safe with the signed minimum and deadline').map(c=>c.to))assert.equal(await wbnb.allowance(safe,router),0n);
  console.log('Real Safe.execTransaction wrap/swap, threshold checks, zero remaining allowance and concurrent execution admission passed.');
  await new Promise(r=>setTimeout(r,61000));phase='permanent-owner-authorized-revocation';
  const cancelled=await create({action:'wrap',tokenIn:'BNB',tokenOut:'WBNB',amount:'0.001',slippageBps:0});await authorize(cancelled);
  const preparation=await api('/v1/safe/intents/'+cancelled.id+'/cancel',{},token);assert.equal(preparation.typedData.message.operation,0);assert.equal(preparation.typedData.message.value,'0');
  const cancelSignature=await signSafe(preparation.typedData),cancelKey=crypto.randomUUID();
  let cancellation=await api('/v1/safe/intents/'+cancelled.id+'/cancel',{signature:cancelSignature},token,cancelKey);
  if(cancellation.status!=='CANCELLED'){await provider.send('evm_mine',[]);cancellation=await api('/v1/safe/intents/'+cancelled.id+'/reconcile',{},token);}
  assert.equal(cancellation.status,'CANCELLED');assert.equal(await contract.nonce(),3n);records.push(cancellation);
  await assert.rejects(api('/v1/safe/intents/'+cancelled.id+'/execute',{},token),e=>e.status===409);
  const internalNonce=await contract.nonce();await api('/v1/safe/intents/'+cancelled.id+'/cancel',{signature:cancelSignature},token,cancelKey);assert.equal(await contract.nonce(),internalNonce);
  assert.equal(await provider.getTransactionCount(safe,'latest'),ethereumNonce,'The Safe contract account must never be impersonated as a transaction sender');
  phase='safe-management-signin';
  const loginChallenge=await api('/v1/auth/challenge',{wallet:safe});const login=await api('/v1/auth/verify',{challengeId:loginChallenge.id,signature:await ownership(safe,loginChallenge)});assert.equal(login.wallet.toLowerCase(),safe.toLowerCase());
  const key=await api('/v1/keys',{name:'Safe integration read key',scopes:['safe:read','mcp:use'],expiresInDays:1},login.token);
  assert.deepEqual((await api('/v1/safe/intents',undefined,key.token)).items,[],'Safe management tenant must not inherit the guest tenant records');
  await api('/v1/keys/'+key.key.id+'/revoke',{},login.token);await assert.rejects(api('/v1/safe/intents',undefined,key.token),e=>e.status===401);
  await api('/v1/auth/logout',{},login.token);
  const ledger=await api('/v1/policies/'+policyId+'/spending',undefined,token);assert.deepEqual(ledger.held,{});assert.equal(ledger.committed.BNB,'1000000000000000');assert.equal(ledger.committed.WBNB,'1000000000000000');
  const report={testedAt:new Date().toISOString(),baseUrl:base.origin,secondaryUrl:alternate.origin,safe,safeVersion:'1.4.1',owners:owners.map(o=>o.address),threshold:2,explicitSoftwareTestApprovals:approvalCount,ethereumAccountNonceUnchanged:true,safeInternalNonce:(await contract.nonce()).toString(),checks:['real pinned Safe proxy/singleton and compatibility handler','real threshold-2 ERC-1271 ownership and funding','one owner signature refused','actual Safe.execTransaction full native wrap and token swap',base.origin!==alternate.origin?'two application JVMs admit exactly one execution':'concurrent requests to the public application admit exactly one execution','legacy intent execution path refused for Safe records','atomic checkpoint exact input/minimum output and zero allowance','owner-authorized permanent operation revocation','idempotent cancellation replay sends nothing','Safe EVM account nonce unchanged; no contract impersonation','Safe management sign-in, scoped key isolation, revocation and logout','conservative shared token/USD ledger'],records,ledger};
  if(process.env.MANDATE_SAFE_REPORT)writeFileSync(process.env.MANDATE_SAFE_REPORT,JSON.stringify(report,null,2)+'\n',{mode:0o600});
  if(privateState)unlinkSync(privateState);console.log('Safe owner-authorized cancellation, management access and final shared ledger passed.');
}
main().catch(error=>{console.error(JSON.stringify({phase,error:error instanceof ApiError?error.message:error.shortMessage??'Provider or assertion failure',code:error.code,status:error.status}));process.exitCode=1;});
