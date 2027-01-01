import { test } from 'node:test';
import assert from 'node:assert/strict';
import { Mandate } from '../dist/index.js';

const wallet = '0x' + 'a'.repeat(40), signature = '0x' + 'b'.repeat(130);
const challenge = { id: 'challenge-1', wallet, message: 'Explicit ownership proof, no spending authority.', expiresAt: 1900000000 };
const key = { id: 'key-1', name: 'Read-only agent', scopes: ['policies:read'], kind: 'application', createdAt: 1800000000, expiresAt: 1800086400, revoked: false };
test('wallet sign-in and scoped key creation use distinct explicit client credentials', async () => {
  const publicCalls = [];
  const anonymous = new Mandate({ environment: 'sandbox', fetch: async (url, options) => {
    publicCalls.push({ url, options });
    return Response.json(url.endsWith('/challenge') ? challenge : { token: 'management-token', wallet, expiresAt: challenge.expiresAt, scopes: ['keys:manage'] });
  } });
  assert.deepEqual(await anonymous.auth.challenge(wallet), challenge);
  const login = await anonymous.auth.verify(challenge.id, signature);
  assert.equal(publicCalls[1].options.headers.Authorization, undefined);
  assert.deepEqual(JSON.parse(publicCalls[1].options.body), { challengeId: challenge.id, signature });
  const account = new Mandate({ environment: 'sandbox', apiKey: login.token, fetch: async (url, options) => {
    assert.equal(url, 'https://demo.mandate.fund/v1/keys');
    assert.equal(options.headers.Authorization, 'Bearer management-token');
    assert.equal(options.headers['Idempotency-Key'], 'one-time-key-secret');
    return Response.json({ token: 'application-token', key });
  } });
  const created = await account.keys.create({ name: key.name, scopes: ['policies:read'], expiresInDays: 1 }, { idempotencyKey: 'one-time-key-secret' });
  assert.deepEqual(created, { token: 'application-token', key });
});
test('invalid key permissions, expiry, names and ownership signatures fail before transport', () => {
  let calls = 0;
  const client = new Mandate({ environment: 'sandbox', fetch: async () => { calls++; throw new Error('must not send'); } });
  for (const scopes of [['keys:manage'], ['policies:read', 'policies:read'], []])
    assert.throws(() => client.keys.create({ name: 'app', scopes, expiresInDays: 1 }));
  assert.throws(() => client.keys.create({ name: 'app', scopes: ['policies:read'], expiresInDays: 91 }));
  assert.throws(() => client.keys.create({ name: 'app\nsecret', scopes: ['policies:read'], expiresInDays: 1 }));
  assert.throws(() => client.auth.challenge('not-an-address'));
  assert.throws(() => client.auth.verify(challenge.id, '0x'));
  assert.equal(calls, 0);
});
test('funding status distinguishes no admission, uncertainty and mined disposable transfers', async () => {
  for (const status of ['NOT_REQUESTED', 'PENDING', 'UNKNOWN', 'RESET']) {
    const client = new Mandate({ environment: 'sandbox', fetch: async () => Response.json({ status, chainId: 31337 }) });
    assert.equal((await client.sandbox.fundingStatus()).status, status);
  }
  const funded = { status: 'FUNDED', chainId: 31337, wallet, nativeBalance: '0.1', wrappedAmount: '0.02', transactionHashes: ['0x' + 'c'.repeat(64)] };
  const client = new Mandate({ environment: 'sandbox', fetch: async (url, options) => {
    assert.equal(url, 'https://demo.mandate.fund/v1/sandbox/funding');
    assert.equal(options.headers['Idempotency-Key'], 'fund-this-session'); return Response.json(funded);
  } });
  assert.deepEqual(await client.sandbox.fund(challenge.id, signature, { idempotencyKey: 'fund-this-session' }), funded);
  const wrongChain = new Mandate({ environment: 'sandbox', fetch: async () => Response.json({ ...funded, chainId: 56 }) });
  await assert.rejects(wrongChain.sandbox.fundingStatus(), e => e.code === 'INVALID_RESPONSE');
});
test('one-time key creation and uncertain funding are never retried automatically', async () => {
  let calls = 0;
  const client = new Mandate({ environment: 'sandbox', maxReadRetries: 2, fetch: async () => {
    calls++; return Response.json({ error: { code: 'FUNDING_UNKNOWN', message: 'Inspect status, do not retry.' } }, { status: 502 });
  } });
  await assert.rejects(client.sandbox.fund(challenge.id, signature), e => e.status === 502);
  assert.equal(calls, 1);
  await assert.rejects(client.keys.create({ name: 'app', scopes: ['policies:read'], expiresInDays: 1 }), e => e.status === 502);
  assert.equal(calls, 2);
});
