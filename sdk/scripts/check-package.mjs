import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, readFileSync, writeFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const scratch = mkdtempSync(join(tmpdir(), 'mandate-sdk-package-'));
const run = (command, args, cwd = root) => execFileSync(command, args, {
  cwd, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'], timeout: 120000,
});
try {
  const packed = JSON.parse(run('npm', ['pack', '--json', '--pack-destination', scratch]));
  assert.equal(packed.length, 1);
  const manifest = JSON.parse(readFileSync(join(root, 'package.json'), 'utf8'));
  const artifact = packed[0];
  assert.equal(artifact.name, manifest.name); assert.equal(artifact.version, manifest.version);
  const files = artifact.files.map(file => file.path).sort();
  assert.deepEqual(files, ['LICENSE', 'README.md', 'dist/index.d.ts', 'dist/index.js', 'package.json']);
  assert.match(readFileSync(join(root, 'LICENSE'), 'utf8'), /^MIT License/);
  assert.match(artifact.integrity, /^sha512-/);
  writeFileSync(join(scratch, 'package.json'), JSON.stringify({ name: 'mandate-sdk-consumer-check', private: true, type: 'module' }));
  run('npm', ['install', '--ignore-scripts', '--no-audit', '--no-fund', join(scratch, artifact.filename)], scratch);
  const installed = JSON.parse(readFileSync(join(scratch, 'node_modules', ...manifest.name.split('/'), 'package.json'), 'utf8'));
  assert.equal(installed.private, undefined); assert.equal(installed.license, 'MIT');
  assert.equal(installed.publishConfig.access, 'public'); assert.equal(installed.types, './dist/index.d.ts');
  assert.deepEqual(installed.dependencies ?? {}, {});
  writeFileSync(join(scratch, 'consumer.ts'), `
import { Mandate, MandateError, createEip1193Adapter, createPrivyAdapter, type Eip1193Provider, type ProviderWalletAdapter, type PolicyConfiguration, type PolicyConstraints, type PolicySpending, type WalletAdapter } from '${manifest.name}';
declare const supplied: Eip1193Provider;
const providerAdapter: ProviderWalletAdapter = createEip1193Adapter(supplied, {origin: 'https://demo.mandate.fund'});
const privyAdapter: Promise<ProviderWalletAdapter> = createPrivyAdapter({getEthereumProvider: async () => supplied});
void providerAdapter; void privyAdapter;
const configuration: PolicyConfiguration = { maxSlippageBps: 30, perTradeCap: { WBNB: '1' } };
const client = new Mandate({ environment: 'sandbox' });
void client.policies.create(configuration);
const constraints: PolicyConstraints = { maxTradeUSD: "10.000001", dailyLimitUSD: "20", dailyTokenCap: { WBNB: "1" }, allowedProtocols: ["PancakeSwap V2"] };
void client.policies.updateConstraints("policy-1", 1, constraints);
const spending: Promise<PolicySpending> = client.policies.spending("policy-1"); void spending;
const acceptsAdapter = (adapter: WalletAdapter) => adapter.getAddress();
void acceptsAdapter; void MandateError;
// @ts-expect-error mainnet execution is unavailable
new Mandate({ environment: 'mainnet' });
// @ts-expect-error monetary caps must remain exact decimal strings
const invalid: PolicyConfiguration = { maxSlippageBps: 30, perTradeCap: { WBNB: 1 } };
void invalid;
`);
  run(process.execPath, [join(root, 'node_modules/typescript/bin/tsc'), '--noEmit', '--strict', '--module', 'NodeNext', '--target', 'ES2022', '--lib', 'ES2022,DOM', 'consumer.ts'], scratch);
  writeFileSync(join(scratch, 'consumer.mjs'), `
import assert from 'node:assert/strict';
import { Mandate, MandateError, createEip1193Adapter, createPrivyAdapter } from '${manifest.name}';
assert.equal(typeof MandateError, 'function');
const address = '0x' + 'a'.repeat(40);
const provider = { async request({method}) {
  if (method === 'eth_chainId') return '0x7a69';
  if (['eth_accounts', 'eth_requestAccounts'].includes(method)) return [address];
  throw new Error('Unexpected wallet operation');
}};
assert.equal(await createEip1193Adapter(provider).getAddress(), address);
assert.equal(await (await createPrivyAdapter({getEthereumProvider: async () => provider})).getAddress(), address);
await assert.rejects(createEip1193Adapter({async request() {return '0x38';}}).getAddress(), error => error.code === 'CHAIN_MISMATCH');
let calls = 0;
const client = new Mandate({ environment: 'sandbox', fetch: async (url, options) => {
  calls++;
  assert.equal(url, 'https://demo.mandate.fund/v1/policies/policy-1/evaluate');
  assert.equal(options.method, 'POST'); assert.equal(options.headers.Authorization, undefined);
  return Response.json({ policyId: 'policy-1', policyVersion: 1, allowed: false,
    reasons: ['amount exceeds cap'], stage: 'preflight', enforcement: 'application',
    marketQuoteChecked: false, walletAuthorizationRequired: true });
} });
assert.equal((await client.policies.evaluate({ policyId: 'policy-1', intent: {
  action: 'swap', tokenIn: 'WBNB', tokenOut: 'USDT', amount: '2', slippageBps: 30
} })).allowed, false);
assert.equal(calls, 1);
if (process.env.MANDATE_PACK_TEST_LIVE === '1') {
  const anonymous = new Mandate({ environment: 'sandbox' });
  const capabilities = await anonymous.capabilities(); assert.equal(capabilities.chainId, 31337);
  const handoff = await anonymous.sandbox.createSession({ maxSlippageBps: 30, perTradeCap: { WBNB: '1' }, routing: capabilities.routing });
  const reference = new URLSearchParams(new URL(handoff.redirectUrl).hash.slice(1)).get('session');
  const claim = await anonymous.sandbox.claim(reference);
  const guest = new Mandate({ environment: 'sandbox', apiKey: claim.token });
  const decision = await guest.policies.evaluate({ policyId: claim.session.policyId, intent: {
    action: 'swap', tokenIn: 'WBNB', tokenOut: 'USDT', amount: '2', slippageBps: 30
  } });
  assert.equal(decision.allowed, false); assert.ok(decision.reasons.length);
  console.log('Installed tarball → deployed public sandbox → actual policy rejection: passed.');
}
`);
  process.stdout.write(run(process.execPath, ['consumer.mjs'], scratch));
  console.log(JSON.stringify({ package: artifact.name, version: artifact.version, files, size: artifact.size, integrity: artifact.integrity, checks: ['tarball contents', 'MIT license', 'isolated installation', 'ESM import', 'public TypeScript declarations', 'client request'] }, null, 2));
} catch (error) {
  console.error('SDK package verification failed.');
  if (error.stdout) process.stderr.write(String(error.stdout));
  if (error.stderr) process.stderr.write(String(error.stderr));
  throw error;
} finally {
  rmSync(scratch, { recursive: true, force: true });
}
