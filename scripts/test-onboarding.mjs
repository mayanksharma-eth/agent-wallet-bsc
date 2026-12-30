import assert from 'node:assert/strict';
import { performance } from 'node:perf_hooks';
import { Mandate } from '../sdk/dist/index.js';

const landing = new URL(process.env.MANDATE_LANDING_URL ?? 'http://127.0.0.1:13000');
const backend = new URL(process.env.MANDATE_TEST_BASE_URL ?? 'http://127.0.0.1:18080');
for (const url of [landing, backend]) assert.ok(['127.0.0.1', 'localhost'].includes(url.hostname), 'integration script is local-sandbox only');
const start = performance.now();
const response = await fetch(landing.origin + '/api/sandbox/sessions', {
  method: 'POST', headers: { 'Content-Type': 'application/json', Origin: landing.origin },
  body: JSON.stringify({ policy: { maxSlippageBps: 30, perTradeCap: { WBNB: '0.5' } } }), signal: AbortSignal.timeout(15000),
});
assert.equal(response.status, 200);
const handoff = await response.json();
const redirect = new URL(handoff.redirectUrl);
assert.equal(redirect.origin, backend.origin);
assert.equal(redirect.pathname, '/sandbox.html'); assert.equal(redirect.search, '');
const reference = new URLSearchParams(redirect.hash.slice(1)).get('session');
assert.match(reference, /^[a-f0-9]{64}$/);
const pageResponse = await fetch(backend.origin + redirect.pathname, { signal: AbortSignal.timeout(10000) });
assert.equal(pageResponse.headers.get('X-Frame-Options'), 'DENY');
const page = await pageResponse.text();
assert.match(page, /sandbox.js/); assert.match(page, /Developer mode/);
const anonymous = new Mandate({ environment: 'sandbox', baseUrl: backend.origin });
const claimed = await anonymous.sandbox.claim(reference);
const guest = new Mandate({ environment: 'sandbox', baseUrl: backend.origin, apiKey: claimed.token });
const policy = await guest.policies.get(claimed.session.policyId);
assert.equal(policy.configuration.perTradeCap.WBNB, '0.5');
const rejected = await guest.policies.evaluate({ policyId: policy.id, intent: { action: 'swap', tokenIn: 'WBNB', tokenOut: 'USDT', amount: '1', slippageBps: 30 } });
assert.equal(rejected.allowed, false); assert.match(rejected.reasons.join(' '), /per-trade cap/);
const elapsed = performance.now() - start;
assert.ok(elapsed < 30000, 'first meaningful policy decision must take less than 30 seconds');
const permitted = await guest.policies.evaluate({ policyId: policy.id, intent: { action: 'swap', tokenIn: 'WBNB', tokenOut: 'USDT', amount: '0.1', slippageBps: 30 } });
assert.equal(permitted.allowed, true); assert.equal(permitted.walletAuthorizationRequired, true);
await assert.rejects(guest.policies.create({ maxSlippageBps: 30, perTradeCap: { WBNB: '10' } }), error => error.status === 403);
await assert.rejects(anonymous.sandbox.claim(reference), error => error.status === 410);
const docs = await (await fetch(landing.origin + '/docs/api', { signal: AbortSignal.timeout(10000) })).text();
assert.match(docs, /\/v1\/intents/); assert.doesNotMatch(docs, /maxTradeUSD/);
console.log(`Onboarding HTTP integration passed: landing → isolated session → backend rejection in ${Math.round(elapsed)} ms; permitted preflight, guest restrictions, one-time handoff and generated portal verified.`);
