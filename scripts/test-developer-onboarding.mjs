import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { writeFileSync } from 'node:fs';
import { Mandate } from '../sdk/dist/index.js';

assert.equal(process.env.MANDATE_ONBOARDING_TEST, '1', 'Explicit fork onboarding test opt-in required');
const url = new URL(process.env.MANDATE_TEST_BASE_URL ?? 'http://127.0.0.1:18081');
assert.ok((['localhost', '127.0.0.1'].includes(url.hostname) && url.protocol === 'http:') || url.origin === 'https://demo.mandate.fund');
assert.equal(url.pathname, '/'); assert.equal(url.username + url.password + url.search + url.hash, '');
const baseUrl = url.origin, run = promisify(execFile);
async function cast(args) {
  try { return (await run('cast', args, { timeout: 30000, env: { ...process.env, FOUNDRY_DISABLE_NIGHTLY_WARNING: '1' } })).stdout.trim(); }
  catch { throw new Error('Ephemeral test wallet command failed'); }
}
async function rpc(method, params = []) {
  const response = await fetch(baseUrl + '/rpc', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ jsonrpc: '2.0', id: 1, method, params }), signal: AbortSignal.timeout(65000) });
  const value = await response.json(); assert.equal(value.error, undefined); return value.result;
}
async function main() {
  assert.equal(await rpc('eth_chainId'), '0x7a69');
  const client = new Mandate({ environment: 'sandbox', baseUrl, timeoutMs: 180000 });
  const capabilities = await client.capabilities(); assert.ok(capabilities.supported.includes('session_wallet_funding'));
  const key = '0x' + randomBytes(32).toString('hex');
  const wallet = await cast(['wallet', 'address', '--private-key', key]);
  const proof = await client.auth.challenge(wallet);
  const signed = await cast(['wallet', 'sign', '--private-key', key, proof.message]);
  const login = await client.auth.verify(proof.id, signed);
  await assert.rejects(client.auth.verify(proof.id, signed), e => e.status === 410);
  const account = new Mandate({ environment: 'sandbox', baseUrl, apiKey: login.token, timeoutMs: 180000 });
  const application = await account.keys.create({ name: 'Fork onboarding verification', scopes: ['policies:read', 'policies:write', 'policies:evaluate'], expiresInDays: 1 }, { idempotencyKey: 'create-one-key-' + proof.id });
  const listed = await account.keys.list(); assert.ok(listed.items.some(k => k.id === application.key.id));
  assert.ok(!JSON.stringify(listed).includes(application.token));
  const agent = new Mandate({ environment: 'sandbox', baseUrl, apiKey: application.token, timeoutMs: 180000 });
  const policy = await agent.policies.create({ maxSlippageBps: 100, perTradeCap: { WBNB: '0.02' }, routing: capabilities.routing });
  assert.equal((await agent.policies.evaluate({ policyId: policy.id, intent: { action: 'swap', tokenIn: 'WBNB', tokenOut: 'USDT', amount: '1', slippageBps: 100 } })).allowed, false);
  await assert.rejects(agent.keys.list(), e => e.status === 403);
  await account.keys.revoke(application.key.id);
  await assert.rejects(agent.policies.get(policy.id), e => e.status === 401);
  await account.auth.logout(); await assert.rejects(account.keys.list(), e => e.status === 401);
  console.log('Wallet sign-in, one-use proof, scoped app key, actual policy rejection, revocation and sign-out: passed.');

  const handoff = await client.sandbox.createSession({ maxSlippageBps: 100, perTradeCap: { BNB: '0.02', WBNB: '0.01' }, routing: capabilities.routing });
  const reference = new URLSearchParams(new URL(handoff.redirectUrl).hash.slice(1)).get('session');
  const claim = await client.sandbox.claim(reference);
  const guest = new Mandate({ environment: 'sandbox', baseUrl, apiKey: claim.token, timeoutMs: 180000 });
  assert.equal((await guest.sandbox.fundingStatus()).status, 'NOT_REQUESTED');
  const fundingProof = await guest.sandbox.fundingChallenge(wallet);
  const fundingSignature = await cast(['wallet', 'sign', '--private-key', key, fundingProof.message]);
  const options = { idempotencyKey: 'funding-once-' + fundingProof.id };
  const funding = await guest.sandbox.fund(fundingProof.id, fundingSignature, options);
  assert.equal(funding.status, 'FUNDED'); assert.equal(funding.wrappedAmount, '0.02');
  assert.ok(BigInt(await rpc('eth_getBalance', [wallet, 'latest'])) >= 10n ** 17n);
  assert.equal(await rpc('eth_getTransactionCount', [wallet, 'latest']), '0x0', 'Funding must not transact from the visitor wallet');
  for (const hash of funding.transactionHashes) {
    const receipt = await rpc('eth_getTransactionReceipt', [hash]);
    assert.equal(receipt.status, '0x1'); assert.notEqual(receipt.from.toLowerCase(), wallet.toLowerCase());
  }
  assert.deepEqual(await guest.sandbox.fund(fundingProof.id, fundingSignature, options), funding);
  assert.equal((await guest.sandbox.fundingStatus()).status, 'FUNDED');
  const duplicate = await guest.sandbox.fundingChallenge(wallet);
  const duplicateSignature = await cast(['wallet', 'sign', '--private-key', key, duplicate.message]);
  await assert.rejects(guest.sandbox.fund(duplicate.id, duplicateSignature), e => e.status === 409);
  console.log('Separate-account native/WBNB funding, actual receipts, idempotent replay and second admission refusal: passed.');

  const executions = [];
  for (const intent of [
    { action: 'wrap', tokenIn: 'BNB', tokenOut: 'WBNB', amount: '0.01', slippageBps: 0 },
    { action: 'swap', tokenIn: 'WBNB', tokenOut: 'USDT', amount: '0.01', slippageBps: 100 },
  ]) {
    const created = await guest.intents.create({ policyId: claim.session.policyId, wallet, intent });
    const simulation = await guest.intents.simulate(created.id); assert.deepEqual(simulation.reasons, []);
    const authorization = await guest.intents.prepareAuthorization(created.id);
    const signature = await cast(['wallet', 'sign', '--data', JSON.stringify(authorization.typedData), '--private-key', key]);
    await guest.intents.submitAuthorization(created.id, signature);
    const options = { idempotencyKey: 'onboarding-execution-' + created.id };
    const result = await guest.intents.execute(created.id, options); assert.equal(result.status, 'FILLED');
    const receipt = await guest.executions.receipt(created.id); assert.ok(Number(receipt.execution.trade.realizedOut) > 0);
    const evidence = receipt.execution.chainEvidence; assert.equal(evidence.completeness, 'complete');
    let gas = 0n;
    for (const observed of evidence.transactions) {
      const mined = await rpc('eth_getTransactionReceipt', [observed.transactionHash]);
      assert.equal(mined.status, '0x1'); assert.equal(mined.from.toLowerCase(), wallet.toLowerCase());
      assert.equal(mined.blockHash, observed.blockHash); assert.equal(BigInt(mined.gasUsed).toString(), observed.gasUsed); gas += BigInt(mined.gasUsed);
    }
    assert.equal(evidence.gasUsed, gas.toString());
    assert.deepEqual(await guest.intents.execute(created.id, options), result);
    await assert.rejects(guest.intents.execute(created.id), e => e.status === 409);
    executions.push({ action: intent.action, id: created.id, status: result.status, actualOutput: receipt.execution.trade.realizedOut, gasUsed: evidence.gasUsed, transactionHashes: evidence.transactions.map(t => t.transactionHash) });
    console.log('Funded external-wallet ' + intent.action + ': simulated, explicitly signed, settled once and verified.');
  }
  const report = { testedAt: new Date().toISOString(), baseUrl, wallet, credentials: 'scoped, hashed at rest, revoked after check', funding, executions };
  if (process.env.MANDATE_ONBOARDING_REPORT) writeFileSync(process.env.MANDATE_ONBOARDING_REPORT, JSON.stringify(report, null, 2) + '\n', { mode: 0o600 });
  console.log('Complete funded developer onboarding passed; no privileged client RPC mutation was used.');
}
main().catch(error => { console.error('Developer onboarding verification failed: ' + error.message); process.exitCode = 1; });
