import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { writeFileSync } from 'node:fs';
import { Mandate } from '../sdk/dist/index.js';

// Explicit opt-in. The public API is fixed; privileged RPC must be an SSH-forwarded
// loopback endpoint. Only a newly generated address receives disposable fork funds.
assert.equal(process.env.MANDATE_LIVE_SANDBOX_TEST, '1', 'Explicit live sandbox test opt-in required');
const api = 'https://demo.mandate.fund';
const landing = 'https://www.mandate.fund';
const rpcUrl = new URL(process.env.MANDATE_FORK_RPC_URL);
assert.ok(['127.0.0.1', 'localhost'].includes(rpcUrl.hostname));
assert.equal(rpcUrl.protocol, 'http:');
assert.equal(rpcUrl.username + rpcUrl.password, '');
const run = promisify(execFile);
async function cast(args) {
  try {
    return (await run('cast', args, { env: { ...process.env, FOUNDRY_DISABLE_NIGHTLY_WARNING: '1' }, timeout: 30000 })).stdout.trim();
  } catch {
    // Child-process errors include argv; never propagate an ephemeral wallet key.
    throw new Error('Fork test wallet command failed');
  }
}
async function jsonFetch(url, options = {}) {
  const response = await fetch(url, { ...options, signal: AbortSignal.timeout(180000) });
  return { response, body: await response.json() };
}
async function rpc(method, params = [], url = rpcUrl) {
  const { body } = await jsonFetch(url, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ jsonrpc: '2.0', id: 1, method, params }) });
  assert.equal(body.error, undefined, 'Private fork RPC failed');
  return body.result;
}
const checks = [];
const report = { testedAt: new Date().toISOString(), api, landing, checks, executions: [] };
async function main() {
  assert.equal(await rpc('eth_chainId'), '0x7a69', 'Refusing to fund/sign outside chain 31337');
  assert.equal(await rpc('eth_chainId', [], api + '/rpc'), '0x7a69');
  const deniedRpc = await jsonFetch(api + '/rpc', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ jsonrpc: '2.0', id: 2, method: 'eth_sendRawTransaction', params: ['0x'] }) });
  assert.equal(deniedRpc.body.error.code, -32601);
  checks.push('Public RPC reads chain 31337 and rejects transaction submission');
  const anonymous = new Mandate({ environment: 'sandbox', baseUrl: api, timeoutMs: 180000 });
  const capabilities = await anonymous.capabilities();
  assert.equal(capabilities.chainId, 31337);
  const unauthorized = await fetch(api + '/v1/policies/unknown');
  assert.equal(unauthorized.status, 401);
  for (const origin of [api, landing]) {
    const response = await fetch(api + '/v1/health', { headers: { Origin: origin } });
    assert.equal(response.status, 200); assert.equal(response.headers.get('access-control-allow-origin'), origin);
  }
  assert.equal((await fetch(api + '/v1/health', { headers: { Origin: 'https://evil.example' } })).status, 403);
  const page = await fetch(api + '/sandbox.html');
  assert.equal(page.status, 200); assert.equal(page.headers.get('x-frame-options'), 'DENY');
  assert.match(page.headers.get('content-security-policy'), /frame-ancestors 'none'/);
  const openapi = await jsonFetch(api + '/v1/openapi.json');
  assert.equal(openapi.response.status, 200); assert.ok(openapi.body.paths['/v1/intents/{id}/execute']);
  checks.push('Public health, capabilities, API authentication, exact CORS, sandbox CSP and OpenAPI');

  const config = { maxSlippageBps: 100, perTradeCap: { BNB: '0.05', WBNB: '0.01' }, routing: capabilities.routing };
  const start = performance.now();
  const onboarding = await jsonFetch(landing + '/api/sandbox/sessions', { method: 'POST', headers: { 'Content-Type': 'application/json', Origin: landing }, body: JSON.stringify({ policy: config }) });
  assert.equal(onboarding.response.status, 200, 'Public landing onboarding failed');
  assert.equal(onboarding.body.mode, 'policy_locked');
  const redirect = new URL(onboarding.body.redirectUrl);
  assert.equal(redirect.origin, api); assert.equal(redirect.pathname, '/sandbox.html'); assert.equal(redirect.search, '');
  const reference = new URLSearchParams(redirect.hash.slice(1)).get('session');
  assert.match(reference, /^[a-f0-9]{64}$/);
  const claim = await anonymous.sandbox.claim(reference);
  await assert.rejects(anonymous.sandbox.claim(reference), e => [401, 404, 409, 410].includes(e.status));
  const guest = new Mandate({ environment: 'sandbox', baseUrl: api, apiKey: claim.token, timeoutMs: 180000 });
  const policy = await guest.policies.get(claim.session.policyId);
  assert.equal(policy.configuration.perTradeCap.WBNB, '0.01');
  const rejected = await guest.policies.evaluate({ policyId: policy.id, intent: { action: 'swap', tokenIn: 'WBNB', tokenOut: 'USDT', amount: '0.02', slippageBps: 100 } });
  assert.equal(rejected.allowed, false); assert.ok(rejected.reasons.length);
  report.firstDecisionMs = Math.round(performance.now() - start);
  const permitted = await guest.policies.evaluate({ policyId: policy.id, intent: { action: 'wrap', tokenIn: 'BNB', tokenOut: 'WBNB', amount: '0.02', slippageBps: 0 } });
  assert.equal(permitted.allowed, true);
  await assert.rejects(guest.policies.update(policy.id, policy.version, config), e => e.status === 403);
  checks.push('Public landing → one-use session → real rejection and permitted preflight; locked guest policy');

  const privateKey = '0x' + randomBytes(32).toString('hex');
  const wallet = await cast(['wallet', 'address', '--private-key', privateKey]);
  assert.match(wallet, /^0x[0-9a-fA-F]{40}$/);
  await rpc('anvil_setBalance', [wallet, '0x16345785d8a0000']); // 0.1 disposable fork BNB
  for (const intent of [
    { action: 'wrap', tokenIn: 'BNB', tokenOut: 'WBNB', amount: '0.02', slippageBps: 0 },
    { action: 'swap', tokenIn: 'WBNB', tokenOut: 'USDT', amount: '0.01', slippageBps: 100 },
  ]) {
    const created = await guest.intents.create({ policyId: policy.id, wallet, intent });
    const simulation = await guest.intents.simulate(created.id);
    assert.deepEqual(simulation.reasons, []); assert.ok(Number(simulation.received) > 0);
    const prepared = await guest.intents.prepareAuthorization(created.id);
    assert.equal(prepared.typedData.domain.chainId, 31337);
    const signature = await cast(['wallet', 'sign', '--data', JSON.stringify(prepared.typedData), '--private-key', privateKey]);
    await guest.intents.submitAuthorization(created.id, signature);
    const options = { idempotencyKey: 'deployed-test-' + created.id };
    const execution = await guest.intents.execute(created.id, options);
    assert.equal(execution.status, 'FILLED');
    const receipt = await guest.executions.receipt(created.id);
    assert.ok(Number(receipt.execution.trade.realizedOut) > 0);
    const evidence = receipt.execution.chainEvidence;
    assert.equal(evidence.source, 'rpc'); assert.equal(evidence.completeness, 'complete');
    let gas = 0n;
    for (const observed of evidence.transactions) {
      const mined = await rpc('eth_getTransactionReceipt', [observed.transactionHash]);
      assert.equal(mined.from.toLowerCase(), wallet.toLowerCase());
      assert.equal(mined.status, '0x1'); assert.equal(mined.blockHash, observed.blockHash);
      assert.equal(BigInt(mined.gasUsed).toString(), observed.gasUsed); gas += BigInt(mined.gasUsed);
    }
    assert.equal(evidence.gasUsed, gas.toString());
    if (intent.action === 'swap') assert.ok(evidence.transactions.some(t => t.operation === 'approval'));
    assert.deepEqual(await guest.intents.execute(created.id, options), execution);
    await assert.rejects(guest.intents.execute(created.id), e => e.status === 409);
    report.executions.push({ id: created.id, action: intent.action, status: execution.status, actualOutput: receipt.execution.trade.realizedOut, gasUsed: evidence.gasUsed, transactions: evidence.transactions.map(t => ({ hash: t.transactionHash, operation: t.operation, status: t.status })) });
    console.log('Deployed fork ' + intent.action + ': FILLED; mined receipts/gas, idempotency and duplicate-execution rejection verified.');
  }
  const second = await anonymous.sandbox.createSession(config);
  const otherClaim = await anonymous.sandbox.claim(new URLSearchParams(new URL(second.redirectUrl).hash.slice(1)).get('session'));
  const other = new Mandate({ environment: 'sandbox', baseUrl: api, apiKey: otherClaim.token });
  await assert.rejects(other.policies.get(policy.id), e => e.status === 404);
  await assert.rejects(other.intents.get(report.executions[0].id), e => e.status === 404);
  checks.push('External-wallet wrap and WBNB→USDT swap: simulation, EIP-712 signing, settlement, RPC gas evidence and replay protection');
  checks.push('Separate session cannot read another policy or execution intent');
  if (process.env.MANDATE_LIVE_TEST_REPORT) writeFileSync(process.env.MANDATE_LIVE_TEST_REPORT, JSON.stringify(report, null, 2) + '\n', { mode: 0o600 });
  console.log(JSON.stringify({ passed: checks.length, firstDecisionMs: report.firstDecisionMs, executions: report.executions.length }));
}
main().catch(error => {
  // Do not print API payloads, signatures, guest tokens or process arguments.
  console.error('Live sandbox verification failed: ' + String(error.message));
  process.exitCode = 1;
});
