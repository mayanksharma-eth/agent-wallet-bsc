import assert from 'node:assert/strict';
import { readFileSync, writeFileSync } from 'node:fs';
import { Mandate } from '../sdk/dist/index.js';

// Two-phase integration check: restart the local backend between prepare and verify.
const [phase, stateFile] = process.argv.slice(2);
assert.ok(['prepare', 'verify'].includes(phase) && stateFile, 'Usage: node scripts/test-draft-restart.mjs prepare|verify <private-state-file>');
function localOrigin(value) {
  const url = new URL(value);
  assert.ok(['localhost', '127.0.0.1'].includes(url.hostname), 'This check is local-sandbox only');
  assert.equal(url.username, ''); assert.equal(url.password, '');
  return url.origin;
}
if (phase === 'prepare') {
  const baseUrl = localOrigin(process.env.MANDATE_TEST_BASE_URL ?? 'http://127.0.0.1:18080');
  const anonymous = new Mandate({ environment: 'sandbox', baseUrl });
  const capabilities = await anonymous.capabilities();
  assert.equal(capabilities.chainId, 31337);
  const handoff = await anonymous.sandbox.createSession({ maxSlippageBps: 30, perTradeCap: { BNB: '0.1' }, routing: capabilities.routing });
  const claim = await anonymous.sandbox.claim(new URLSearchParams(new URL(handoff.redirectUrl).hash.slice(1)).get('session'));
  const guest = new Mandate({ environment: 'sandbox', baseUrl, apiKey: claim.token });
  const intent = await guest.intents.create({ policyId: claim.session.policyId, wallet: '0x70997970C51812dc3A010C7d01b50e0d17dc79C8',
    intent: { action: 'wrap', tokenIn: 'BNB', tokenOut: 'WBNB', amount: '0.01', slippageBps: 0 } });
  const before = await guest.intents.simulate(intent.id, { idempotencyKey: 'before-restart-' + intent.id });
  assert.deepEqual(before.reasons, []);
  writeFileSync(stateFile, JSON.stringify({ baseUrl, token: claim.token, intent, before }), { mode: 0o600, flag: 'wx' });
  console.log('Prepared persisted draft. Restart only the local backend, then run verify within five minutes. No signature or execution was requested.');
} else {
  const saved = JSON.parse(readFileSync(stateFile, 'utf8'));
  const guest = new Mandate({ environment: 'sandbox', baseUrl: localOrigin(saved.baseUrl), apiKey: saved.token });
  const current = await guest.intents.get(saved.intent.id);
  assert.deepEqual(current.draft, saved.intent.draft);
  assert.equal(current.status, 'DRAFT');
  // A distinct key forces a new simulation rather than replaying the old cached response.
  const after = await guest.intents.simulate(current.id, { idempotencyKey: 'after-restart-' + crypto.randomUUID() });
  assert.deepEqual(after.reasons, []);
  assert.equal(after.received, saved.before.received);
  assert.equal((await guest.intents.get(current.id)).status, 'DRAFT');
  console.log('Backend restart integration passed: original nonce and signed terms preserved, fresh simulation succeeds, and no signature or transaction was submitted.');
}
