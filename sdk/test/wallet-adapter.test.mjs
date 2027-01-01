import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createEip1193Adapter, createPrivyAdapter } from '../dist/index.js';
const wallet='0x'+'a'.repeat(40),other='0x'+'b'.repeat(40),signature='0x'+'c'.repeat(130);
const fields=[['tokenIn','address'],['tokenOut','address'],['amountIn','uint256'],['minAmountOut','uint256'],['nonce','uint256'],['deadline','uint256'],['allowPartialFill','bool']];
const payload=()=>({domain:{name:'AgentWallet',version:'1',chainId:31337},primaryType:'SwapIntent',types:{SwapIntent:fields.map(([name,type])=>({name,type}))},message:{tokenIn:wallet,tokenOut:other,amountIn:'1',minAmountOut:'1',nonce:'1',deadline:Math.floor(Date.now()/1000)+240,allowPartialFill:false}});
function provider() {
  const state={chain:'0x7a69',account:wallet,calls:[],changeAfterSign:false,accountAfterSign:false};
  return {state,async request(args) {
    state.calls.push(args);
    if(args.method==='eth_chainId') return state.chain;
    if(['eth_accounts','eth_requestAccounts'].includes(args.method)) return [state.account];
    if(['personal_sign','eth_signTypedData_v4'].includes(args.method)) {if(state.changeAfterSign)state.chain='0x38';if(state.accountAfterSign)state.account=other;return signature;}
    throw new Error('Unexpected provider method');
  }};
}
function challenge() {
  const now=Math.floor(Date.now()/1000),expiresAt=now+240,id='challenge-123';
  return {id,wallet,expiresAt,message:'demo.mandate.fund wants you to sign in with your Ethereum account:\n'+wallet+'\n\nSign in to the Mandate developer sandbox. This does not authorize a transaction or wallet spending.\n\nURI: https://demo.mandate.fund\nVersion: 1\nChain ID: 31337\nNonce: '+'a'.repeat(32)+'\nIssued At: '+new Date(now*1000).toISOString()+'\nExpiration Time: '+new Date(expiresAt*1000).toISOString()+'\nRequest ID: '+id+'\nResources:\n- urn:mandate:purpose:login\n- urn:mandate:subject:'+'b'.repeat(64)};
}
test('provider adapter binds an account and snapshots the exact validated private-fork intent',async()=>{
  const p=provider(),adapter=createEip1193Adapter(p);assert.equal(await adapter.getAddress(),wallet);
  const data=payload(),promise=adapter.signAuthorization(data);data.message.amountIn='999';assert.equal(await promise,signature);
  const call=p.state.calls.find(c=>c.method==='eth_signTypedData_v4');assert.equal(call.params[0],wallet);assert.equal(JSON.parse(call.params[1]).message.amountIn,'1');
  assert.ok(p.state.calls.every(c=>['eth_chainId','eth_requestAccounts','eth_accounts','eth_signTypedData_v4'].includes(c.method)));
});
test('foreign domains, schemas, expiry and invalid quantities are refused before provider interaction',async()=>{
  const p=provider(),adapter=createEip1193Adapter(p);
  for(const mutate of [x=>x.domain.chainId=56,x=>x.domain.verifyingContract=wallet,x=>x.types.SwapIntent.reverse(),x=>x.message.recipient=wallet,x=>x.message.deadline=1,x=>x.message.amountIn='0',x=>x.message.nonce=(2n**256n).toString()]) {const data=payload();mutate(data);await assert.rejects(adapter.signAuthorization(data));}
  assert.equal(p.state.calls.length,0);
});
test('network and account changes never return the produced signature or switch chains',async()=>{
  const p=provider();p.state.chain='0x38';await assert.rejects(createEip1193Adapter(p).getAddress(),e=>e.code==='CHAIN_MISMATCH');
  const changed=provider();changed.state.changeAfterSign=true;await assert.rejects(createEip1193Adapter(changed).signAuthorization(payload()),e=>e.code==='CHAIN_MISMATCH');
  const switched=provider();switched.state.accountAfterSign=true;await assert.rejects(createEip1193Adapter(switched).signAuthorization(payload()),e=>e.code==='WALLET_CHANGED');
  assert.ok([...p.state.calls,...changed.state.calls,...switched.state.calls].every(c=>c.method!=='wallet_switchEthereumChain'));
});
test('ownership proofs must match the configured origin, purpose, account and expiry',async()=>{
  const p=provider(),adapter=createEip1193Adapter(p,{origin:'https://demo.mandate.fund'});
  const proof=challenge();assert.equal(await adapter.signOwnership(proof,'login'),signature);
  const call=p.state.calls.find(c=>c.method==='personal_sign');assert.equal(call.params[1],wallet);assert.equal(new TextDecoder().decode(Uint8Array.from(call.params[0].slice(2).match(/../g),h=>parseInt(h,16))),proof.message);
  for(const mutate of [x=>x.message=x.message.replace('URI: https://demo.mandate.fund','URI: https://evil.example'),x=>x.message=x.message.replace('purpose:login','purpose:funding'),x=>x.expiresAt=1,x=>x.wallet=other]) {const data=challenge();mutate(data);await assert.rejects(adapter.signOwnership(data,'login'));}
  const unsigned=provider();await assert.rejects(createEip1193Adapter(unsigned).signOwnership(challenge(),'login'));assert.equal(unsigned.state.calls.length,0);
});
test('user rejection is surfaced without leaking arbitrary provider error details',async()=>{
  const p={async request(){throw Object.assign(new Error('private provider detail'),{code:4001});}};
  await assert.rejects(createEip1193Adapter(p).getAddress(),e=>e.code==='WALLET_REQUEST_FAILED'&&!e.message.includes('private provider detail'));
});
test('Privy adapter uses the supplied existing provider and makes no account or network request until called',async()=>{
  const p=provider();let acquired=0;const adapter=await createPrivyAdapter({async getEthereumProvider(){acquired++;return p;}},{origin:'https://demo.mandate.fund'});
  assert.equal(acquired,1);assert.equal(p.state.calls.length,0);assert.equal(await adapter.getAddress(),wallet);
});
