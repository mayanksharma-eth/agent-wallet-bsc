import { test } from 'node:test';
import assert from 'node:assert/strict';
import { Mandate } from '../dist/index.js';
const limits = { dailyTokenCap: { BNB: '0.025' }, allowedOutputTokens: ['WBNB'], allowedProtocols: ['WBNB.deposit'] };
test('constraint updates use policy concurrency without changing the legacy configuration contract', async () => {
  const calls = [];
  const client = new Mandate({ environment: 'sandbox', apiKey: 'test-only', fetch: async (url, options) => {
    calls.push({ url, options });
    return Response.json({ policyId: 'policy-1', policyVersion: 2, constraints: limits });
  } });
  assert.deepEqual(await client.policies.updateConstraints('policy-1', 1, limits, { idempotencyKey: 'new-policy-limits' }), { policyId: 'policy-1', policyVersion: 2, constraints: limits });
  assert.equal(calls[0].options.method, 'PATCH');
  assert.equal(calls[0].url, 'https://demo.mandate.fund/v1/policies/policy-1/constraints');
  assert.deepEqual(JSON.parse(calls[0].options.body), { version: 1, constraints: limits });
  assert.equal(calls[0].options.headers['Idempotency-Key'], 'new-policy-limits');
  await client.policies.constraints('policy-1'); assert.equal(calls[1].options.method, 'GET');
});
test('invalid daily budgets and ambiguous allowlists fail before transport', () => {
  let sent = 0;
  const client = new Mandate({ environment: 'sandbox', fetch: async () => { sent++; throw new Error(); } });
  for (const input of [{ autoApproveUSD: '10' }, { dailyTokenCap: { BNB: 1 } }, { dailyTokenCap: { BNB: '-1' } }, { allowedProtocols: ['dex', 'dex'] }, { allowedOutputTokens: 'WBNB' }])
    assert.throws(() => client.policies.updateConstraints('policy-1', 1, input));
  assert.throws(() => client.policies.updateConstraints('policy-1', 0, {}));
  assert.equal(sent, 0);
});
test('spending preserves large exact amounts and distinguishes held from committed admissions', async () => {
  const value = { policyId: 'policy-1', utcDay: '2027-01-01', accounting: 'authorized_input_maximum', units: 'raw_token_units', held: { BNB: '1000000000000000001' }, committed: {}, unresolvedHoldsCarryForward: true };
  const client = new Mandate({ environment: 'sandbox', fetch: async () => Response.json(value) });
  assert.deepEqual(await client.policies.spending('policy-1'), value);
  const bad = new Mandate({ environment: 'sandbox', fetch: async () => Response.json({ ...value, held: { BNB: 1000000000000000001 } }) });
  await assert.rejects(bad.policies.spending('policy-1'), e => e.code === 'INVALID_RESPONSE');
});
test('session creation carries immutable constraints, including deny-all allowlists', async () => {
  const client = new Mandate({ environment: 'sandbox', fetch: async (url, options) => {
    const body = JSON.parse(options.body);
    assert.deepEqual(body.constraints, { dailyTokenCap: {}, allowedProtocols: [], allowedOutputTokens: null });
    return Response.json({ session: { id: 'session-1', policyId: 'policy-1', expiresAt: 1900000000 }, redirectUrl: 'https://demo.mandate.fund/sandbox.html#session=' + 'a'.repeat(64), referenceExpiresIn: 300, mode: 'policy_locked' });
  } });
  await client.sandbox.createSession({ maxSlippageBps: 50, perTradeCap: { BNB: '0.1' } }, { constraints: { allowedProtocols: [] } });
});

test('USD budgets stay exact and unvalued historical admissions remain explicit', async () => {
  const limits = { dailyTokenCap: {}, allowedOutputTokens: null, allowedProtocols: null, maxTradeUSD: '12.123456', dailyLimitUSD: '20' };
  const client = new Mandate({ environment: 'sandbox', fetch: async (_url, options) => {
    assert.deepEqual(JSON.parse(options.body).constraints, limits);
    return Response.json({ policyId: 'policy-1', policyVersion: 2, constraints: limits });
  } });
  assert.equal((await client.policies.updateConstraints('policy-1', 1, limits)).constraints.maxTradeUSD, '12.123456');
  assert.throws(() => client.policies.updateConstraints('policy-1', 1, { dailyLimitUSD: 20 }));
  assert.throws(() => client.policies.updateConstraints('policy-1', 1, { maxTradeUSD: '1.1234567' }));
  const ledger = { policyId: 'policy-1', utcDay: '2027-01-01', accounting: 'authorized_input_maximum', units: 'raw_token_units', held: {}, committed: {}, unresolvedHoldsCarryForward: true, usd: { units: 'micro_usd', held: '10000001', committed: '0', unvaluedAdmissions: 1 } };
  const read = new Mandate({ environment: 'sandbox', fetch: async () => Response.json(ledger) });
  assert.deepEqual(await read.policies.spending('policy-1'), ledger);
});
