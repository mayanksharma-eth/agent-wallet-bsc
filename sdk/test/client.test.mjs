import { test } from 'node:test';
import assert from 'node:assert/strict';
import { Mandate, MandateError } from '../dist/index.js';

const configuration = { maxSlippageBps: 30, perTradeCap: { WBNB: '1.000000000000000001' } };
const policy = { id: 'policy-1', version: 1, revoked: false, configuration };
const json = (value, status = 200, headers = {}) => new Response(JSON.stringify(value), { status, headers: { 'Content-Type': 'application/json', ...headers } });
const error = status => json({ error: { code: 'SERVICE_UNAVAILABLE', message: 'Unavailable', requestId: 'req-1' } }, status);

test('exact decimal strings, scoped auth and idempotency follow the actual contract', async () => {
  const calls = [];
  const mandate = new Mandate({ environment: 'sandbox', apiKey: 'secret', baseUrl: 'http://localhost:8080', fetch: async (url, options) => { calls.push([url, options]); return json(policy); } });
  const result = await mandate.policies.create(configuration, { idempotencyKey: 'example-key' });
  assert.equal(result.configuration.perTradeCap.WBNB, configuration.perTradeCap.WBNB);
  assert.equal(calls[0][0], 'http://localhost:8080/v1/policies');
  assert.equal(calls[0][1].headers.Authorization, 'Bearer secret');
  assert.equal(calls[0][1].headers['Idempotency-Key'], 'example-key');
  assert.deepEqual(JSON.parse(calls[0][1].body), configuration);
  assert.equal(calls[0][1].redirect, 'error');
  assert.equal(calls[0][1].credentials, 'omit');
});

test('unsupported financial controls and unsafe numeric amounts fail before transport', () => {
  let calls = 0;
  const mandate = new Mandate({ environment: 'sandbox', fetch: async () => { calls++; return json(policy); } });
  assert.throws(() => mandate.policies.create({ ...configuration, dailyLimitUSD: 100 }), /Unsupported policy field/);
  assert.throws(() => mandate.policies.create({ ...configuration, perTradeCap: { WBNB: 1 } }), /decimal string/);
  assert.throws(() => mandate.policies.evaluate({ policyId: 'p', intent: { action: 'swap', tokenIn: 'WBNB', tokenOut: 'USDT', amount: '0' } }), /positive/);
  assert.throws(() => mandate.intents.get('../other-tenant'), /resource ID/);
  assert.equal(calls, 0);
});

test('mutations never retry even when a retry budget is configured', async () => {
  let calls = 0;
  const mandate = new Mandate({ environment: 'sandbox', maxReadRetries: 2, fetch: async () => { calls++; return error(503); } });
  await assert.rejects(mandate.intents.execute('12345'), e => e instanceof MandateError && e.status === 503 && e.requestId === 'req-1');
  assert.equal(calls, 1);
});

test('GET retries are explicit and bounded; long Retry-After is returned to caller', async () => {
  let calls = 0;
  const mandate = new Mandate({ environment: 'sandbox', maxReadRetries: 1, fetch: async () => ++calls === 1 ? error(503) : json(policy) });
  assert.equal((await mandate.policies.get('policy-1')).id, 'policy-1');
  assert.equal(calls, 2);
  let limitedCalls = 0;
  const limited = new Mandate({ environment: 'sandbox', maxReadRetries: 2, fetch: async () => { limitedCalls++; return json({ error: { code: 'RATE_LIMITED', message: 'Wait' } }, 429, { 'Retry-After': '60' }); } });
  await assert.rejects(limited.policies.get('policy-1'), e => e.retryAfterSeconds === 60);
  assert.equal(limitedCalls, 1);
});

test('timeouts preserve an unknown mutation outcome without retrying', async () => {
  let calls = 0;
  const mandate = new Mandate({ environment: 'sandbox', timeoutMs: 10, maxReadRetries: 2, fetch: async (_url, options) => {
    calls++;
    return new Promise((_resolve, reject) => options.signal.addEventListener('abort', () => reject(new Error('aborted'))));
  } });
  await assert.rejects(mandate.intents.execute('12345'), e => e.code === 'TIMEOUT' && /retrieve resource status/i.test(e.message));
  assert.equal(calls, 1);
});

test('malformed server responses fail runtime validation', async () => {
  const mandate = new Mandate({ environment: 'sandbox', fetch: async () => json({ ...policy, configuration: { ...configuration, perTradeCap: { WBNB: 0.1 } } }) });
  await assert.rejects(mandate.policies.get('policy-1'), e => e.code === 'INVALID_RESPONSE');
  const wrongChain = new Mandate({ environment: 'sandbox', fetch: async () => json({ id: 'i', wallet: 'w', status: 'DRAFT', typedData: { domain: { name: 'AgentWallet', version: '1', chainId: 56 }, types: {}, message: {} } }) });
  await assert.rejects(wrongChain.intents.prepareAuthorization('12345'), /authorization domain/);
});

test('unsafe origins and unsupported environments are rejected', () => {
  for (const baseUrl of ['http://demo.mandate.fund', 'https://user:password@example.com', 'https://example.com/path', 'https://example.com?token=secret']) {
    assert.throws(() => new Mandate({ environment: 'sandbox', baseUrl }), /baseUrl/);
  }
  assert.throws(() => new Mandate({ environment: 'production' }), /sandbox/);
});

test('live SDK-to-backend policy lifecycle', { skip: !process.env.MANDATE_TEST_BASE_URL }, async () => {
  const mandate = new Mandate({ environment: 'sandbox', baseUrl: process.env.MANDATE_TEST_BASE_URL, apiKey: process.env.MANDATE_TEST_API_KEY });
  const capabilities = await mandate.capabilities();
  assert.equal(capabilities.chainId, 31337);
  const created = await mandate.policies.create({ maxSlippageBps: 30, perTradeCap: { WBNB: '1' }, routing: capabilities.routing });
  const decision = await mandate.policies.evaluate({ policyId: created.id, intent: { action: 'swap', tokenIn: 'WBNB', tokenOut: 'USDT', amount: '2', slippageBps: 30 } });
  assert.equal(decision.allowed, false);
  const handoff = await mandate.sandbox.createSession({ maxSlippageBps: 30, perTradeCap: { WBNB: '1' }, routing: capabilities.routing });
  const claim = await mandate.sandbox.claim(new URLSearchParams(new URL(handoff.redirectUrl).hash.slice(1)).get('session'));
  const guest = new Mandate({ environment: 'sandbox', baseUrl: process.env.MANDATE_TEST_BASE_URL, apiKey: claim.token });
  assert.equal((await guest.policies.get(claim.session.policyId)).configuration.perTradeCap.WBNB, '1');
  await assert.rejects(mandate.policies.get(claim.session.policyId), e => e.status === 404);
  assert.equal((await mandate.policies.revoke(created.id, created.version)).revoked, true);
});

test('transfer rejection examples are evaluable without exposing a transfer execution method', async () => {
  let calls = 0;
  const mandate = new Mandate({ environment: 'sandbox', fetch: async (_url, options) => {
    calls++;
    assert.equal(JSON.parse(options.body).intent.action, 'transfer');
    return json({ policyId: 'p', policyVersion: 1, allowed: false, reasons: ['External transfers are unavailable.'], stage: 'preflight', enforcement: 'application', marketQuoteChecked: false, walletAuthorizationRequired: true });
  } });
  const request = { action: 'transfer', tokenIn: 'WBNB', tokenOut: 'USDT', amount: '1' };
  assert.equal((await mandate.policies.evaluate({ policyId: 'p', intent: request })).allowed, false);
  assert.throws(() => mandate.intents.create({ policyId: 'p', wallet: '0x' + 'a'.repeat(40), intent: request }), /Invalid intent/);
  assert.equal(calls, 1);
});

const evidenceWallet = '0x' + 'a'.repeat(40);
const evidenceToken = '0x' + 'b'.repeat(40);
function evidenceResource(chainEvidence) {
  return { id: '1', policyId: 'policy-1', policyVersion: 1, status: 'FILLED', wallet: evidenceWallet,
    draft: { id: '1', tokenIn: 'BNB', tokenOut: 'WBNB', amountIn: '1', minOut: '1 WBNB', quotedOut: '1 WBNB',
      route: 'WBNB.deposit', slippage: '0%', partial: false, deadline: 1800000000, domain: 'AgentWallet v1', wallet: evidenceWallet,
      intent: { tokenIn: evidenceWallet, tokenOut: evidenceToken, amountIn: '1', minAmountOut: '1', nonce: '1', deadline: 1800000000, allowPartialFill: false } },
    execution: { recordType: 'application', chainId: 31337, settlementStatus: 'FILLED', ...(chainEvidence === undefined ? {} : { chainEvidence }) } };
}
function completeEvidence() {
  const transaction = { transactionHash: '0x' + 'a'.repeat(64), from: evidenceWallet, to: evidenceToken, operation: 'execution', status: 'success',
    blockHash: '0x' + 'b'.repeat(64), blockNumber: '9007199254740997', gasUsed: '9007199254740993' };
  return { source: 'rpc', chainId: 31337, observedAt: '2026-12-29T00:00:00Z', coverage: 'observed_transactions', completeness: 'complete',
    gasUsed: '9007199254740993', transactions: [transaction] };
}
test('receipt evidence preserves exact gas quantities and older application records remain readable', async () => {
  const evidence = completeEvidence();
  const mandate = new Mandate({ environment: 'sandbox', fetch: async () => json(evidenceResource(evidence)) });
  const receipt = await mandate.executions.receipt('1');
  assert.equal(receipt.execution.chainEvidence.gasUsed, '9007199254740993');
  assert.equal(receipt.execution.chainEvidence.transactions[0].blockNumber, '9007199254740997');
  const older = new Mandate({ environment: 'sandbox', fetch: async () => json(evidenceResource()) });
  assert.equal((await older.executions.receipt('1')).execution.chainEvidence, undefined);
});
test('pending receipt evidence is explicit and never fabricates a gas total', async () => {
  const evidence = completeEvidence();
  evidence.completeness = 'partial'; evidence.gasUsed = null;
  Object.assign(evidence.transactions[0], { status: 'pending_or_unavailable', blockHash: null, blockNumber: null, gasUsed: null });
  const mandate = new Mandate({ environment: 'sandbox', fetch: async () => json(evidenceResource(evidence)) });
  const receipt = await mandate.executions.receipt('1');
  assert.equal(receipt.execution.chainEvidence.completeness, 'partial');
  assert.equal(receipt.execution.chainEvidence.gasUsed, null);
});
test('malformed, duplicate and incorrectly totaled RPC evidence fails runtime validation', async () => {
  const cases = [
    e => { e.gasUsed = 21000; },
    e => { e.gasUsed = '21000'; },
    e => { e.source = 'cryptographic_proof'; },
    e => { e.transactions.push({ ...e.transactions[0] }); },
    e => { e.transactions[0].blockHash = null; },
    e => { e.completeness = 'unavailable'; },
  ];
  for (const mutate of cases) {
    const evidence = completeEvidence(); mutate(evidence);
    const mandate = new Mandate({ environment: 'sandbox', fetch: async () => json(evidenceResource(evidence)) });
    await assert.rejects(mandate.executions.receipt('1'), error => error.code === 'INVALID_RESPONSE');
  }
});
