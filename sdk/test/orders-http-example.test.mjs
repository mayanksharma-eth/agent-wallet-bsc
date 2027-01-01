import {test} from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import ts from 'typescript';

const source=readFileSync(new URL('../examples/orders-http.ts',import.meta.url),'utf8');
const compiled=ts.transpileModule(source,{compilerOptions:{target:ts.ScriptTarget.ES2022,module:ts.ModuleKind.ESNext}}).outputText+'\n//# sourceURL=orders-http-example.js\n';
const moduleUrl='data:text/javascript;base64,'+Buffer.from(compiled).toString('base64');
const {orderHttp}=await import(moduleUrl);
test('HTTP order companion requires a journaled key and sends it unchanged without retry',async()=>{
  const seen=[];
  const client=orderHttp({baseUrl:'https://demo.mandate.fund',apiKey:'unit-test-only-credential',fetch:async(url,init)=>{seen.push({url,init});throw new TypeError('Controlled lost response');}});
  await assert.rejects(client.activate('7','bad'),/persisted operation key/);assert.equal(seen.length,0);
  await assert.rejects(client.activate('7','durable-order-activation-key'),/Controlled lost response/);assert.equal(seen.length,1);
  assert.equal(seen[0].url,'https://demo.mandate.fund/v1/orders/7/activate');assert.equal(seen[0].init.headers['Idempotency-Key'],'durable-order-activation-key');assert.equal(seen[0].init.redirect,'error');
  assert.throws(()=>client.get('../keys'),/numeric order ID/);assert.equal(seen.length,1);
});
test('companion redacts raw provider bodies and keeps cancellation proof and key on the exact route',async()=>{
  let observed;
  const client=orderHttp({baseUrl:'https://demo.mandate.fund',fetch:async(url,init)=>{observed={url,init};return Response.json({error:{code:'SETTLEMENT_UNKNOWN',requestId:'public-request-id',debug:'sensitive raw provider body'}},{status:502});}});
  await assert.rejects(client.submitCancellation('7','challenge-id','unit-test-signature','durable-cancellation-key'),error=>{assert.match(error.message,/SETTLEMENT_UNKNOWN/);assert.match(error.message,/public-request-id/);assert.ok(!error.message.includes('sensitive'));return true;});
  assert.equal(observed.url,'https://demo.mandate.fund/v1/orders/7/cancel');assert.deepEqual(JSON.parse(observed.init.body),{challengeId:'challenge-id',signature:'unit-test-signature'});
});
test('runnable order example with no credential performs capability reads only',async()=>{
  const oldFetch=globalThis.fetch,oldLog=console.log,oldFlag=process.env.MANDATE_ORDERS_EXAMPLE_READ,oldKey=process.env.MANDATE_API_KEY;const methods=[];
  try{
    process.env.MANDATE_ORDERS_EXAMPLE_READ='1';delete process.env.MANDATE_API_KEY;console.log=()=>{};
    globalThis.fetch=async(_url,init)=>{methods.push(init.method);return Response.json({chainId:31337,orders:{enabled:true,settlement:'0x'+'c'.repeat(40)}});};
    await import(moduleUrl+'#read-only-check');assert.deepEqual(methods,['GET']);
  }finally{globalThis.fetch=oldFetch;console.log=oldLog;if(oldFlag===undefined)delete process.env.MANDATE_ORDERS_EXAMPLE_READ;else process.env.MANDATE_ORDERS_EXAMPLE_READ=oldFlag;if(oldKey===undefined)delete process.env.MANDATE_API_KEY;else process.env.MANDATE_API_KEY=oldKey;}
});
