import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { writeFileSync } from 'node:fs';
import { Mandate } from '../sdk/dist/index.js';
assert.equal(process.env.MANDATE_POLICY_TEST, '1', 'Explicit fork test opt-in required');
const url = new URL(process.env.MANDATE_TEST_BASE_URL ?? 'http://127.0.0.1:18081');
assert.ok((url.protocol === 'http:' && ['localhost', '127.0.0.1'].includes(url.hostname)) || url.origin === 'https://demo.mandate.fund');
assert.equal(url.pathname, '/'); assert.equal(url.username + url.password + url.search + url.hash, '');
const baseUrl = url.origin, run = promisify(execFile);
async function cast(args) {
  try { return (await run('cast', args, { timeout: 30000, env: { ...process.env, FOUNDRY_DISABLE_NIGHTLY_WARNING: '1' } })).stdout.trim(); }
  catch { throw new Error('Ephemeral test wallet command failed'); }
}
async function rpc(method, params = []) {
  const res = await fetch(baseUrl + '/rpc', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ jsonrpc: '2.0', id: 1, method, params }), signal: AbortSignal.timeout(65000) });
  const value = await res.json(); assert.equal(value.error, undefined); return value.result;
}
async function main() {
  const publicClient = new Mandate({ environment: 'sandbox', baseUrl, timeoutMs: 180000 });
  assert.equal(await rpc('eth_chainId'), '0x7a69');
  const caps = await publicClient.capabilities(); assert.ok(caps.supported.includes('daily_token_limits'));
  const key = '0x' + randomBytes(32).toString('hex'), wallet = await cast(['wallet', 'address', '--private-key', key]);
  const handoff = await publicClient.sandbox.createSession({ maxSlippageBps: 100, perTradeCap: { BNB: '0.01', WBNB: '0.01' }, routing: caps.routing }, {
    constraints: { dailyTokenCap: { BNB: '0.015', WBNB: '0.005' }, allowedOutputTokens: ['WBNB', 'USDT'], allowedProtocols: ['WBNB.deposit', 'PancakeSwap V2'] },
  });
  const claimed = await publicClient.sandbox.claim(new URLSearchParams(new URL(handoff.redirectUrl).hash.slice(1)).get('session'));
  const client = new Mandate({ environment: 'sandbox', baseUrl, apiKey: claimed.token, timeoutMs: 180000 }), policyId = claimed.session.policyId;
  const configuration = await client.policies.get(policyId); assert.equal(configuration.version, 1);
  const constraints = await client.policies.constraints(policyId); assert.equal(constraints.constraints.dailyTokenCap.BNB, '0.015');
  await assert.rejects(client.policies.updateConstraints(policyId, 1, {}), e => e.status === 403);
  const proof = await client.sandbox.fundingChallenge(wallet);
  const funding = await client.sandbox.fund(proof.id, await cast(['wallet', 'sign', '--private-key', key, proof.message])); assert.equal(funding.status, 'FUNDED');
  async function authorize(intent) {
    const row = await client.intents.create({ policyId, wallet, intent });
    assert.deepEqual((await client.intents.simulate(row.id)).reasons, []);
    const prepared = await client.intents.prepareAuthorization(row.id);
    const signature = await cast(['wallet', 'sign', '--data', JSON.stringify(prepared.typedData), '--private-key', key]);
    await client.intents.submitAuthorization(row.id, signature); return row;
  }
  const wrap = { action: 'wrap', tokenIn: 'BNB', tokenOut: 'WBNB', amount: '0.01', slippageBps: 0 };
  const a = await authorize(wrap), b = await authorize(wrap);
  const options = { idempotencyKey: 'daily-wrap-' + a.id };
  const filled = await client.intents.execute(a.id, options); assert.equal(filled.status, 'FILLED');
  assert.deepEqual(await client.intents.execute(a.id, options), filled);
  const before = await rpc('eth_getTransactionCount', [wallet, 'latest']);
  await assert.rejects(client.intents.execute(b.id), e => e.status === 409 && e.code === 'DAILY_LIMIT');
  assert.equal(await rpc('eth_getTransactionCount', [wallet, 'latest']), before, 'Rejected admission must not send');
  assert.equal((await client.intents.get(b.id)).status, 'AUTHORIZED');
  const decision = await client.policies.evaluate({ policyId, intent: wrap }); assert.equal(decision.allowed, false);
  assert.ok(decision.reasons.some(r => r.includes('Daily token budget')));
  const swap = await authorize({ action: 'swap', tokenIn: 'WBNB', tokenOut: 'USDT', amount: '0.005', slippageBps: 100 });
  assert.ok(swap.draft.route.includes('PancakeSwap V2')); assert.ok(!swap.draft.route.includes('Uniswap'));
  const swapped = await client.intents.execute(swap.id); assert.equal(swapped.status, 'FILLED');
  const receipt = await client.executions.receipt(swap.id); assert.equal(receipt.execution.chainEvidence.completeness, 'complete');
  const router = '0x10ed43c718714eb63d5aa57b78b54704e256024e';
  const executions = receipt.execution.chainEvidence.transactions.filter(t => t.operation === 'execution');
  assert.ok(executions.length > 0); assert.ok(executions.every(t => t.to.toLowerCase() === router));
  const ledger = await client.policies.spending(policyId);
  assert.deepEqual(ledger.held, {}); assert.deepEqual(ledger.committed, { BNB: '10000000000000000', WBNB: '5000000000000000' });
  assert.equal((await client.policies.evaluate({ policyId, intent: { action: 'swap', tokenIn: 'WBNB', tokenOut: 'USDT', amount: '0.001' } })).allowed, false);
  const report = { testedAt: new Date().toISOString(), baseUrl, wallet, policyId, checks: ['policy-locked constraints', 'real separate-account funding', 'two authorized drafts compete for one daily budget', 'rejected execution sends nothing', 'idempotent success counted once', 'actual allowlisted DEX execution', 'exact conservative spending totals'], ledger, executions: [filled, swapped].map(r => ({ id: r.id, status: r.status, route: r.execution.trade.route, transactionHashes: r.execution.chainEvidence.transactions.map(t => t.transactionHash) })) };
  if (process.env.MANDATE_POLICY_REPORT) writeFileSync(process.env.MANDATE_POLICY_REPORT, JSON.stringify(report, null, 2) + '\n', { mode: 0o600 });
  // Optional private credentials for the operator's controlled app-restart read verification.
  if (process.env.MANDATE_POLICY_RESTART_STATE) writeFileSync(process.env.MANDATE_POLICY_RESTART_STATE, JSON.stringify({ baseUrl, token: claimed.token, policyId, ledger }), { mode: 0o600 });
  console.log('Daily policy admission, exact accounting and actual route-restricted fork settlement passed.');
}
main().catch(e => { console.error('Policy integration failed: ' + e.message); process.exitCode = 1; });
