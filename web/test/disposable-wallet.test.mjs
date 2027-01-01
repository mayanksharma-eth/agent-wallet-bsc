import { test } from 'node:test';
import assert from 'node:assert/strict';
import { verifyMessage, verifyTypedData, hexlify, toUtf8Bytes } from 'ethers';
import { createDisposableWallet, assertOrderTypedData } from '../src/disposable-wallet.js';
const origin = 'https://demo.mandate.fund';
const transport = chain => async (url, init) => {
  assert.equal(url, origin + '/rpc'); assert.equal(init.credentials, 'omit');
  assert.equal(JSON.parse(init.body).method, 'eth_chainId');
  return Response.json({ jsonrpc: '2.0', id: 1, result: chain });
};
function provider(approve = async () => true, chain = '0x7a69') { return createDisposableWallet({ origin, fetch: transport(chain), approve }); }
function message(wallet, purpose = 'funding') {
  return 'demo.mandate.fund wants you to sign in with your Ethereum account:\n' + wallet + '\n\nRequest test funds. This does not authorize a transaction or wallet spending.\n\nURI: ' + origin + '\nVersion: 1\nChain ID: 31337\nNonce: 12345678\nResources:\n- urn:mandate:purpose:' + purpose + '\n- urn:mandate:subject:session';
}
function authorization() {
  return { primaryType: 'SwapIntent', domain: { name: 'AgentWallet', version: '1', chainId: 31337 }, types: { SwapIntent: [
    { name: 'tokenIn', type: 'address' }, { name: 'tokenOut', type: 'address' }, { name: 'amountIn', type: 'uint256' },
    { name: 'minAmountOut', type: 'uint256' }, { name: 'nonce', type: 'uint256' }, { name: 'deadline', type: 'uint256' }, { name: 'allowPartialFill', type: 'bool' },
  ] }, message: { tokenIn: '0x' + 'a'.repeat(40), tokenOut: '0x' + 'b'.repeat(40), amountIn: '1000', minAmountOut: '1', nonce: '1', deadline: Math.floor(Date.now() / 1000) + 300, allowPartialFill: false } };
}
test('fresh test wallets expose no private key, require approval and refuse direct sends', async () => {
  assert.throws(() => createDisposableWallet({ origin }), /approval/);
  const wallet = provider(); assert.match(wallet.address, /^0x[0-9a-fA-F]{40}$/);
  assert.equal(wallet.privateKey, undefined); assert.equal(wallet.mnemonic, undefined);
  assert.deepEqual(await wallet.request({ method: 'eth_accounts' }), [wallet.address]);
  for (const method of ['eth_sendTransaction', 'eth_sendRawTransaction', 'eth_sign', 'wallet_addEthereumChain'])
    await assert.rejects(wallet.request({ method }), /does not support/);
  wallet.destroy(); await assert.rejects(wallet.request({ method: 'eth_accounts' }), /cleared/);
});
test('explicitly approved funding proofs verify to the disposable address', async () => {
  let approvals = 0; const wallet = provider(async payload => { approvals++; assert.equal(payload.chainId, 31337); return true; });
  const text = message(wallet.address);
  const signature = await wallet.request({ method: 'personal_sign', params: [hexlify(toUtf8Bytes(text)), wallet.address] });
  assert.equal(verifyMessage(text, signature), wallet.address); assert.equal(approvals, 1);
});
test('declined approval, foreign domains and administrative sign-ins never produce a signature', async () => {
  const wallet = provider(async () => false);
  await assert.rejects(wallet.request({ method: 'personal_sign', params: [hexlify(toUtf8Bytes(message(wallet.address))), wallet.address] }), /declined/);
  for (const text of [message(wallet.address, 'login'), message(wallet.address).replace('https://demo.mandate.fund', 'https://evil.example')])
    await assert.rejects(wallet.request({ method: 'personal_sign', params: [hexlify(toUtf8Bytes(text)), wallet.address] }), /Only this sandbox/);
});
test('mainnet RPC or mainnet typed domains cannot be signed', async () => {
  const wallet = provider(async () => true, '0x38');
  await assert.rejects(wallet.request({ method: 'eth_chainId' }), /only signs for the private fork/);
  const local = provider(), data = authorization(); data.domain.chainId = 56;
  await assert.rejects(local.request({ method: 'eth_signTypedData_v4', params: [local.address, JSON.stringify(data)] }), /Only an unexpired/);
});
test('approved typed intents verify and altered domains/types/deadlines are refused', async () => {
  const wallet = provider(), data = authorization();
  const signature = await wallet.request({ method: 'eth_signTypedData_v4', params: [wallet.address, JSON.stringify(data)] });
  assert.equal(verifyTypedData(data.domain, data.types, data.message, signature), wallet.address);
  for (const change of [d => { d.domain.name = 'Permit2'; }, d => { d.message.deadline = 1; }, d => { d.types.SwapIntent[0].type = 'bytes32'; }, d => { d.domain.verifyingContract = '0x' + 'a'.repeat(40); }]) {
    const invalid = structuredClone(data); change(invalid);
    await assert.rejects(wallet.request({ method: 'eth_signTypedData_v4', params: [wallet.address, JSON.stringify(invalid)] }), /Only an unexpired/);
  }
});
const settlement='0x'+'c'.repeat(40),permit2='0x000000000022D473030F116dDEE9F6B43aC78BA3';
function orderData() {
  const fields=entries=>entries.map(([name,type])=>({name,type}));
  return {primaryType:'PermitWitnessTransferFrom',domain:{name:'Permit2',chainId:31337,verifyingContract:permit2},types:{
    TokenPermissions:fields([['token','address'],['amount','uint256']]),Order:fields([['orderType','uint8'],['tokenOut','address'],['minAmountOut','uint256'],['oracle','address'],['triggerPrice','uint256'],['direction','uint8']]),
    PermitWitnessTransferFrom:fields([['permitted','TokenPermissions'],['spender','address'],['nonce','uint256'],['deadline','uint256'],['witness','Order']]),
  },message:{permitted:{token:'0x'+'a'.repeat(40),amount:'1000'},spender:settlement,nonce:'123',deadline:Math.floor(Date.now()/1000)+300,witness:{orderType:0,tokenOut:'0x'+'b'.repeat(40),minAmountOut:'1',oracle:'0x'+'d'.repeat(40),triggerPrice:'500',direction:0}}};
}
test('exact fork Permit2 witness orders require configured settlement and explicit approval', async()=>{
  let approvals=0;const wallet=createDisposableWallet({origin,fetch:transport('0x7a69'),orderSettlement:settlement,approve:async payload=>{approvals++;assert.equal(payload.typedData.primaryType,'PermitWitnessTransferFrom');return true;}}),data=orderData();
  const signature=await wallet.request({method:'eth_signTypedData_v4',params:[wallet.address,JSON.stringify(data)]});assert.equal(verifyTypedData(data.domain,data.types,data.message,signature),wallet.address);assert.equal(approvals,1);
  const limited=provider();await assert.rejects(limited.request({method:'eth_signTypedData_v4',params:[limited.address,JSON.stringify(data)]}),/exact Mandate fork order/);
});
test('arbitrary Permit2 permits, altered witness schemas, wrong chains and oversized terms are refused before approval', async()=>{
  let approvals=0;const wallet=createDisposableWallet({origin,fetch:transport('0x7a69'),orderSettlement:settlement,approve:async()=>{approvals++;return true;}});
  for(const change of [d=>{d.domain.chainId=56;},d=>{d.domain.verifyingContract=settlement;},d=>{d.message.spender='0x'+'e'.repeat(40);},d=>{d.primaryType='PermitTransferFrom';},d=>{d.types.Order[0].type='uint256';},d=>{d.types.Unrelated=[];},d=>{d.message.deadline=1;},d=>{d.message.permitted.amount=(2n**256n).toString();},d=>{d.message.witness.direction=2;},d=>{d.message.witness.receiver=wallet.address;}]){
    const data=orderData();change(data);await assert.rejects(wallet.request({method:'eth_signTypedData_v4',params:[wallet.address,JSON.stringify(data)]}));
  }
  assert.equal(approvals,0);
});
function cancelData(wallet){return {primaryType:'CancelOrder',domain:{name:'MandateOrderCancellation',version:'1',chainId:31337,verifyingContract:settlement},types:{CancelOrder:[['wallet','address'],['orderId','uint256'],['orderNonce','uint256'],['requestNonce','bytes32'],['deadline','uint256']].map(([name,type])=>({name,type}))},message:{wallet,orderId:'7',orderNonce:'123',requestNonce:'0x'+'f'.repeat(64),deadline:Math.floor(Date.now()/1000)+300}};}
test('order cancellation is bound to this wallet and configured settlement',async()=>{
  const wallet=createDisposableWallet({origin,fetch:transport('0x7a69'),orderSettlement:settlement,approve:async()=>true}),data=cancelData(wallet.address);
  const signature=await wallet.request({method:'eth_signTypedData_v4',params:[wallet.address,JSON.stringify(data)]});assert.equal(verifyTypedData(data.domain,data.types,data.message,signature),wallet.address);
  for(const change of [d=>{d.message.wallet='0x'+'e'.repeat(40);},d=>{d.domain.verifyingContract=permit2;},d=>{d.message.deadline=Math.floor(Date.now()/1000)+86400;},d=>{d.message.requestNonce='0x00';}]){const invalid=structuredClone(data);change(invalid);assert.throws(()=>assertOrderTypedData(invalid,{wallet:wallet.address,settlement}));}
});
test('declining an order and letting its deadline expire during review never produce a signature',async()=>{
  const declined=createDisposableWallet({origin,fetch:transport('0x7a69'),orderSettlement:settlement,approve:async()=>false});await assert.rejects(declined.request({method:'eth_signTypedData_v4',params:[declined.address,JSON.stringify(orderData())]}),/declined/);
  const originalNow=Date.now;let now=originalNow();
  try{Date.now=()=>now;const wallet=createDisposableWallet({origin,fetch:transport('0x7a69'),orderSettlement:settlement,approve:async()=>{now+=3600000;return true;}});await assert.rejects(wallet.request({method:'eth_signTypedData_v4',params:[wallet.address,JSON.stringify(orderData())]}),/unexpired/);}finally{Date.now=originalNow;}
});
