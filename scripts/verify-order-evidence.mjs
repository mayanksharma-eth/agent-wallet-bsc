import assert from 'node:assert/strict';
import {readFileSync,writeFileSync} from 'node:fs';
import {execFile} from 'node:child_process';
import {promisify} from 'node:util';

// Read-only, independent RPC verification of the integration's saved observations.
const file=process.argv[2];assert.ok(file,'Provide an order integration report');
const report=JSON.parse(readFileSync(file,'utf8')),url=new URL(report.baseUrl);
assert.ok(url.origin==='https://demo.mandate.fund'||(url.protocol==='http:'&&['127.0.0.1','localhost'].includes(url.hostname)));
assert.equal(url.pathname,'/');assert.equal(url.username+url.password+url.search+url.hash,'');
async function rpc(method,params=[]){
  const response=await fetch(url.origin+'/rpc',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({jsonrpc:'2.0',id:1,method,params}),signal:AbortSignal.timeout(30000)});
  assert.equal(response.ok,true);const value=await response.json();assert.equal(value.error,undefined);return value.result;
}
const run=promisify(execFile);
async function cast(args){return(await run('cast',args,{env:{...process.env,FOUNDRY_DISABLE_NIGHTLY_WARNING:'1'},timeout:30000})).stdout.trim();}
const nonceSelector=await cast(['sig','nonceBitmap(address,uint256)']);
const invalidateSelector=await cast(['sig','invalidateUnorderedNonces(uint256,uint256)']);
const filledTopic=await cast(['keccak','Filled(address,uint256,address,uint256,uint256)']);
const word=value=>BigInt(value).toString(16).padStart(64,'0');
assert.equal(await rpc('eth_chainId'),'0x7a69');
const response=await fetch(url.origin+'/v1/capabilities');assert.equal(response.ok,true);
const capabilities=await response.json();assert.equal(capabilities.orders.settlement.toLowerCase(),report.settlement.toLowerCase());
const permit2=capabilities.orders.permit2,receipts=[];
for(const order of report.orders){
  const receipt=await rpc('eth_getTransactionReceipt',[order.transactionHash]);
  assert.ok(receipt,'A fork reset may have removed historical evidence; do not resubmit financial operations');
  assert.equal(receipt.status,'0x1');
  assert.equal(receipt.blockHash,order.chainEvidence[order.status==='FILLED'?'fill':'cancellation'].transactions.find(tx=>tx.transactionHash===order.transactionHash).blockHash);
  const nonce=BigInt(order.order.nonce),position=nonce>>8n,mask=1n<<(nonce&255n);
  const bitmap=await rpc('eth_call',[{to:permit2,data:nonceSelector+word(order.order.signer)+word(position)},'latest']);
  assert.equal(BigInt(bitmap)&mask,mask,'The signed order nonce must be consumed');
  if(order.status==='CANCELLED'){
    assert.equal(order.spendingAdmission.state,'RELEASED');
    assert.equal(receipt.to.toLowerCase(),permit2.toLowerCase());
    assert.equal(receipt.from.toLowerCase(),order.order.signer.toLowerCase());
    const tx=await rpc('eth_getTransactionByHash',[order.transactionHash]);
    assert.equal(tx.input.toLowerCase(),(invalidateSelector+word(position)+word(mask)).toLowerCase());
  }else{
    assert.equal(order.status,'FILLED');assert.equal(order.spendingAdmission.state,'COMMITTED');
    assert.equal(receipt.to.toLowerCase(),report.settlement.toLowerCase());
    const log=receipt.logs.find(log=>log.address.toLowerCase()===report.settlement.toLowerCase()&&log.topics[0]===filledTopic&&BigInt(log.topics[1])===BigInt(order.order.signer)&&BigInt(log.topics[2])===nonce);
    assert.ok(log,'Exact signer and nonce must match the settlement event');
    assert.equal(BigInt('0x'+log.data.slice(2,66)),BigInt(order.order.amountIn));
    assert.ok(BigInt('0x'+log.data.slice(66))>=BigInt(order.order.minAmountOut));
  }
  receipts.push({orderId:order.id,transactionHash:order.transactionHash,blockHash:receipt.blockHash,status:receipt.status,nonceConsumed:true});
}
for(const token of new Set(report.orders.map(order=>order.order.tokenIn))){
  const allowance=await rpc('eth_call',[{to:token,data:'0xdd62ed3e'+word(report.wallet)+word(permit2)},'latest']);
  assert.equal(BigInt(allowance),0n,'Completed test orders must leave no Permit2 allowance');
}
report.independentRpcVerification={verifiedAt:new Date().toISOString(),chainId:31337,receipts,remainingPermit2Allowance:'0'};
report.checks.push('independently matched receipts, cancellation calldata, consumed nonces, exact fill event and zero remaining Permit2 allowance');
writeFileSync(file,JSON.stringify(report,null,2)+'\n',{mode:0o600});
console.log('Independent order RPC receipts, signed-term events, nonce consumption and allowance cleanup passed.');
