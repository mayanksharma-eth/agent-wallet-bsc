import assert from 'node:assert/strict';
import { readFileSync, writeFileSync } from 'node:fs';
import { runInNewContext } from 'node:vm';
import { Mandate, createPrivyAdapter } from '../../sdk/dist/index.js';

assert.equal(process.env.MANDATE_BROWSER_WALLET_TEST, '1', 'Explicit disposable-fork test opt-in required');
const origin = new URL(process.env.MANDATE_TEST_BASE_URL ?? 'http://127.0.0.1:18081').origin;
assert.ok(['http://127.0.0.1:18081', 'https://demo.mandate.fund'].includes(origin));
const context = { crypto: globalThis.crypto, TextEncoder, TextDecoder, URL, AbortSignal, fetch, setTimeout, clearTimeout };
context.window = context; context.self = context;
async function main() {
runInNewContext(readFileSync(new URL('../../src/main/resources/static/disposable-wallet.bundle.js', import.meta.url), 'utf8'), context);
let approvals = 0;
const wallet = context.MandateSandboxWallet.createDisposableWallet({ origin, approve: async payload => {
  assert.equal(payload.chainId, 31337); approvals++; return true; // Own disposable test key; never a user's wallet.
} });
assert.equal(await wallet.request({ method: 'eth_chainId' }), '0x7a69');
const adapter=process.env.MANDATE_USE_PROVIDER_ADAPTER==='1'?await createPrivyAdapter({getEthereumProvider:async()=>wallet},{origin}):undefined;
if(adapter) assert.equal(await adapter.getAddress(),wallet.address);
const anonymous = new Mandate({ environment: 'sandbox', baseUrl: origin, timeoutMs: 180000 });
const caps = await anonymous.capabilities();
const handoff = await anonymous.sandbox.createSession({ maxSlippageBps: 100, perTradeCap: { WBNB: '0.01', BNB: '0.02' }, routing: caps.routing });
const claim = await anonymous.sandbox.claim(new URLSearchParams(new URL(handoff.redirectUrl).hash.slice(1)).get('session'));
const guest = new Mandate({ environment: 'sandbox', baseUrl: origin, apiKey: claim.token, timeoutMs: 180000 });
const challenge = await guest.sandbox.fundingChallenge(wallet.address);
const message = '0x' + Array.from(new TextEncoder().encode(challenge.message), b => b.toString(16).padStart(2, '0')).join('');
const signature = adapter ? await adapter.signOwnership(challenge,'funding') : await wallet.request({ method: 'personal_sign', params: [message, wallet.address] });
const funding = await guest.sandbox.fund(challenge.id, signature); assert.equal(funding.status, 'FUNDED');
const intent = await guest.intents.create({ policyId: claim.session.policyId, wallet: wallet.address,
  intent: { action: 'swap', tokenIn: 'WBNB', tokenOut: 'USDT', amount: '0.01', slippageBps: 100 } });
assert.deepEqual((await guest.intents.simulate(intent.id)).reasons, []);
const authorization = await guest.intents.prepareAuthorization(intent.id);
const signed = adapter ? await adapter.signAuthorization(authorization.typedData) : await wallet.request({ method: 'eth_signTypedData_v4', params: [wallet.address, JSON.stringify(authorization.typedData)] });
await guest.intents.submitAuthorization(intent.id, signed);
const result = await guest.intents.execute(intent.id); assert.equal(result.status, 'FILLED');
const receipt = await guest.executions.receipt(intent.id); assert.ok(Number(receipt.execution.trade.realizedOut) > 0);
assert.equal(approvals, 2);
const report = { testedAt: new Date().toISOString(), origin, signingImplementation: 'actual self-hosted browser bundle executed in a browser-like JS context; no DOM/UI claim', wallet: wallet.address,
  providerAdapter:adapter?'supplied Privy-compatible EIP-1193 provider; no hosted Privy provisioning':'direct disposable provider', explicitTestApprovals: approvals, funding: funding.status, execution: result.status, actualOutput: receipt.execution.trade.realizedOut,
  gasUsed: receipt.execution.chainEvidence.gasUsed, transactions: receipt.execution.chainEvidence.transactions.map(t => t.transactionHash) };
wallet.destroy();
if (process.env.MANDATE_BROWSER_WALLET_REPORT) writeFileSync(process.env.MANDATE_BROWSER_WALLET_REPORT, JSON.stringify(report, null, 2) + '\n', { mode: 0o600 });
console.log(JSON.stringify(report, null, 2));
}
main().catch(error => { console.error('Compiled browser-wallet integration failed: ' + error.message); process.exitCode = 1; });
