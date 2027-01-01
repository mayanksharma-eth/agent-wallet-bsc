import { test } from 'node:test';
import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { randomBytes } from 'node:crypto';
import { Mandate } from '../dist/index.js';

const run = promisify(execFile);
async function cast(args) {
  try { return (await run('cast', args, { env: { ...process.env, FOUNDRY_DISABLE_NIGHTLY_WARNING: '1' } })).stdout.trim(); }
  catch { throw new Error('Ephemeral fork test wallet command failed'); }
}
const enabled = Boolean(process.env.MANDATE_FORK_RPC_URL && process.env.MANDATE_TEST_BASE_URL);

test('real fork: SDK draft, simulate, external EIP-712 signature, wrap and swap settle once', { skip: !enabled, timeout: 240000 }, async () => {
  const rpcUrl = new URL(process.env.MANDATE_FORK_RPC_URL);
  const apiUrl = new URL(process.env.MANDATE_TEST_BASE_URL);
  assert.ok(['127.0.0.1', 'localhost'].includes(rpcUrl.hostname), 'test may only mutate a private local fork');
  assert.ok(['127.0.0.1', 'localhost'].includes(apiUrl.hostname), 'test may only call a local sandbox');
  async function rpc(method, params = []) {
    const response = await fetch(rpcUrl, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ jsonrpc: '2.0', id: 1, method, params }) });
    const value = await response.json(); assert.equal(value.error, undefined); return value.result;
  }
  assert.equal(await rpc('eth_chainId'), '0x7a69');
  // Fresh client-owned account, separate from the server demo and solver keys.
  const TEST_KEY = '0x' + randomBytes(32).toString('hex');
  const WALLET = await cast(['wallet', 'address', '--private-key', TEST_KEY]);
  await rpc('anvil_setBalance', [WALLET, '0xde0b6b3a7640000']);
  const anonymous = new Mandate({ environment: 'sandbox', baseUrl: apiUrl.origin, timeoutMs: 180000 });
  const capabilities = await anonymous.capabilities();
  const handoff = await anonymous.sandbox.createSession({ maxSlippageBps: 100, perTradeCap: { BNB: '1', WBNB: '0.1' }, routing: capabilities.routing });
  const claimed = await anonymous.sandbox.claim(new URLSearchParams(new URL(handoff.redirectUrl).hash.slice(1)).get('session'));
  const mandate = new Mandate({ environment: 'sandbox', baseUrl: apiUrl.origin, apiKey: claimed.token, timeoutMs: 180000 });
  const policy = await mandate.policies.get(claimed.session.policyId);
  for (const intent of [
    { action: 'wrap', tokenIn: 'BNB', tokenOut: 'WBNB', amount: '0.02', slippageBps: 0 },
    { action: 'swap', tokenIn: 'WBNB', tokenOut: 'USDT', amount: '0.01', slippageBps: 100 },
  ]) {
    const created = await mandate.intents.create({ policyId: policy.id, wallet: WALLET, intent });
    const simulation = await mandate.intents.simulate(created.id);
    assert.deepEqual(simulation.reasons, []); assert.notEqual(simulation.received, null);
    const prepared = await mandate.intents.prepareAuthorization(created.id);
    const signature = await cast(['wallet', 'sign', '--data', JSON.stringify(prepared.typedData), '--private-key', TEST_KEY]);
    await mandate.intents.submitAuthorization(created.id, signature);
    const options = { idempotencyKey: 'fork-execute-' + created.id };
    const result = await mandate.intents.execute(created.id, options);
    assert.equal(result.status, 'FILLED');
    const receipt = await mandate.executions.receipt(created.id);
    assert.equal(receipt.execution.recordType, 'application');
    assert.ok(Number(receipt.execution.trade.realizedOut) > 0);
    const captured = receipt.execution.chainEvidence;
    assert.equal(captured.source, 'rpc');
    assert.equal(captured.completeness, 'complete');
    assert.equal(captured.coverage, 'observed_transactions');
    let gas = 0n;
    for (const observed of captured.transactions) {
      const transaction = await rpc('eth_getTransactionReceipt', [observed.transactionHash]);
      assert.equal(transaction.from.toLowerCase(), WALLET.toLowerCase());
      assert.equal(transaction.blockHash, observed.blockHash);
      assert.equal(BigInt(transaction.gasUsed).toString(), observed.gasUsed);
      gas += BigInt(transaction.gasUsed);
    }
    assert.equal(captured.gasUsed, gas.toString());
    if (intent.action === 'swap') assert.ok(captured.transactions.some(t => t.operation === 'approval'));
    for (const hash of receipt.execution.trade.txHash.split(',')) assert.ok(captured.transactions.some(t => t.transactionHash === hash));
    for (const hash of receipt.execution.trade.txHash.split(',')) {
      const evidence = await rpc('eth_getTransactionReceipt', [hash]); assert.equal(evidence.status, '0x1');
    }
    const replay = await mandate.intents.execute(created.id, options);
    assert.deepEqual(replay, result);
    await assert.rejects(mandate.intents.execute(created.id), e => e.status === 409);
  }
});
