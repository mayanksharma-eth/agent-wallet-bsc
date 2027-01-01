import assert from 'node:assert/strict';
import {writeFileSync} from 'node:fs';
import {Wallet} from 'ethers';
import {Client} from '@modelcontextprotocol/sdk/client/index.js';
import {StreamableHTTPClientTransport} from '@modelcontextprotocol/sdk/client/streamableHttp.js';

const base=new URL(process.env.MANDATE_TEST_BASE_URL??'http://127.0.0.1:18083');
const secondary=new URL(process.env.MANDATE_TEST_SECONDARY_URL??base.origin);
for(const url of [base,secondary])assert.ok(url.origin==='https://demo.mandate.fund'||url.protocol==='http:'&&['127.0.0.1','localhost'].includes(url.hostname));
let phase='startup';
async function api(path,body,token,key=crypto.randomUUID(),origin=base.origin){
  const response=await fetch(origin+path,{method:body===undefined?'GET':'POST',headers:{...(token?{Authorization:'Bearer '+token}:{}),...(body===undefined?{}:{'Content-Type':'application/json','Idempotency-Key':key})},body:body===undefined?undefined:JSON.stringify(body),signal:AbortSignal.timeout(30000)});
  assert.equal(response.status,200,'Expected HTTP success for '+path);return response.json();
}
async function guest(policy){const handoff=await api('/v1/sandbox/sessions',{policy});return api('/v1/sandbox/sessions/claim',{reference:new URLSearchParams(new URL(handoff.redirectUrl).hash.slice(1)).get('session')});}
async function connect(token){
  const client=new Client({name:'Mandate official-client interoperability test',version:'1.0.0'},{capabilities:{}});
  const transport=new StreamableHTTPClientTransport(new URL('/v1/mcp',base),{requestInit:{headers:{Authorization:'Bearer '+token}},reconnectionOptions:{maxRetries:0,initialReconnectionDelay:100,maxReconnectionDelay:100,reconnectionDelayGrowFactor:1}});
  client.onerror=()=>{};await client.connect(transport);return client;
}
const value=result=>JSON.parse(result.content.find(c=>c.type==='text').text);
async function main(){
  const caps=await api('/v1/capabilities');assert.equal(caps.mcp.enabled,true);
  const policy={maxSlippageBps:100,perTradeCap:{BNB:'0.001',WBNB:'0.001'},routing:caps.routing};
  const own=await guest(policy),foreign=await guest(policy),client=await connect(own.token);
  phase='official-client-negotiation';const tools=await client.listTools();
  assert.ok(tools.tools.some(t=>t.name==='mandate_get_safe_intent'));assert.ok(!tools.tools.some(t=>/sign_intent|fund|key|impersonate/.test(t.name)));
  const ownPolicy=await client.callTool({name:'mandate_get_policy',arguments:{id:own.session.policyId}});assert.equal(value(ownPolicy).id,own.session.policyId);
  const denied=await client.callTool({name:'mandate_get_policy',arguments:{id:foreign.session.policyId}});assert.equal(denied.isError,true);assert.equal(value(denied).error.code,'NOT_FOUND');
  const decision=await client.callTool({name:'mandate_evaluate',arguments:{policyId:own.session.policyId,intent:{action:'wrap',tokenIn:'BNB',tokenOut:'WBNB',amount:'0.002',slippageBps:0}}});assert.equal(value(decision).allowed,false);
  phase='shared-rest-idempotency';
  const body={policyId:own.session.policyId,wallet:Wallet.createRandom().address,intent:{action:'wrap',tokenIn:'BNB',tokenOut:'WBNB',amount:'0.001',slippageBps:0}},key=crypto.randomUUID();
  const draft=value(await client.callTool({name:'mandate_create_intent',arguments:{...body,idempotencyKey:key}}));assert.equal(draft.status,'DRAFT');
  const replay=await api('/v1/intents',body,own.token,key,secondary.origin);assert.equal(replay.id,draft.id);
  const unsigned=await client.callTool({name:'mandate_execute',arguments:{id:draft.id,idempotencyKey:crypto.randomUUID()}});assert.equal(unsigned.isError,true);
  await client.close();
  phase='scope-filter-and-origin';const owner=Wallet.createRandom(),challenge=await api('/v1/auth/challenge',{wallet:owner.address});
  const login=await api('/v1/auth/verify',{challengeId:challenge.id,signature:await owner.signMessage(challenge.message)});
  const keyResult=await api('/v1/keys',{name:'MCP interoperability read key',scopes:['mcp:use','policies:read'],expiresInDays:1},login.token);
  const reader=await connect(keyResult.token),listed=await reader.listTools();assert.deepEqual(listed.tools.map(t=>t.name).sort(),['mandate_capabilities','mandate_get_constraints','mandate_get_policy','mandate_get_spending']);
  const scoped=await reader.callTool({name:'mandate_execute',arguments:{id:draft.id,idempotencyKey:crypto.randomUUID()}});assert.equal(scoped.isError,true);assert.equal(value(scoped).error.code,'SCOPE_REQUIRED');await reader.close();
  const badOrigin=await fetch(new URL('/v1/mcp',base),{method:'POST',headers:{Authorization:'Bearer '+keyResult.token,Origin:'https://untrusted.invalid','Content-Type':'application/json',Accept:'application/json, text/event-stream'},body:JSON.stringify({jsonrpc:'2.0',id:1,method:'initialize',params:{protocolVersion:'2025-06-18',capabilities:{},clientInfo:{name:'test',version:'1'}}})});assert.equal(badOrigin.status,403);
  const legacy=await fetch(new URL('/sse',base),{headers:{Authorization:'Bearer '+keyResult.token}});assert.equal(legacy.status,401);
  await api('/v1/keys/'+keyResult.key.id+'/revoke',{},login.token);await api('/v1/auth/logout',{},login.token);
  phase='cross-process-shared-rate-limit';await new Promise(r=>setTimeout(r,61000));
  const statuses=[];for(let i=0;i<32;i++){
    const response=await fetch((i%2?secondary:base).origin+'/v1/policies/'+own.session.policyId,{headers:{Authorization:'Bearer '+own.token}});statuses.push(response.status);await response.arrayBuffer();
  }
  assert.equal(statuses.filter(s=>s===200).length,30);assert.equal(statuses.filter(s=>s===429).length,2);
  const report={testedAt:new Date().toISOString(),baseUrl:base.origin,secondaryUrl:secondary.origin,clientPackage:'@modelcontextprotocol/sdk@1.32.3',protocolVersion:'2025-06-18',checks:['official StreamableHTTPClientTransport initialization and tools','Safe tools available only on enabled backend','cross-tenant resource refusal','policy rejection','identical mutation keys shared across REST/MCP and app processes','unsigned financial execution refused','scope-filtered tools and direct-call scope enforcement','explicit Origin allowlist','shared legacy demo MCP unavailable to tenant credentials','credential revocation and logout',base.origin!==secondary.origin?'combined 30/minute guest address quota across two app processes':'30/minute guest address quota on the public application'],tools:tools.tools.map(t=>t.name),sharedRate:{accepted:30,rejected:2}};
  if(process.env.MANDATE_MCP_REPORT)writeFileSync(process.env.MANDATE_MCP_REPORT,JSON.stringify(report,null,2)+'\n',{mode:0o600});console.log('Official MCP client interoperability, tenant/scope isolation, REST idempotency and shared quota passed.');
}
main().catch(()=>{console.error('Tenant MCP integration failed during '+phase+'. Inspect sanitized backend responses.');process.exitCode=1;});
