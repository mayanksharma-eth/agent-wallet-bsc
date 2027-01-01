import { test } from 'node:test';
import assert from 'node:assert/strict';
import { verifyMessage, verifyTypedData, hexlify, toUtf8Bytes } from 'ethers';
import { createDisposableWallet } from '../src/disposable-wallet.js';
const origin = 'https://demo.mandate.fund';
const transport = chain => async (url, init) => {
  assert.equal(url, origin + '/rpc'); assert.equal(init.credentials, 'omit');
  assert.equal(JSON.parse(init.body).method, 'eth_chainId');
  return Response.json({ jsonrpc: '2.0', id: 1, result: chain });
};
function provider(approve = async () => true, chain = '0x7a69') { return createDisposableWallet({ origin, fetch: transport(chain), approve }); }
function message(wallet, purpose = 'funding') {
  return 'demo.mandate.fund wants you to sign in with your Ethereum account:\n' + wallet + '\n\nRequest test funds. This does not authorize a transaction or wallet spending.\n\nURI: ' + origin + '\nVersion: 1\nChain ID: 31337\nNonce: 12345678\nResources:\n- urn:mandate:purpose:' + purpose + '\n- urn:mandate:subject:session';
}
function authorization() {
  return { primaryType: 'SwapIntent', domain: { name: 'AgentWallet', version: '1', chainId: 31337 }, types: { SwapIntent: [
    { name: 'tokenIn', type: 'address' }, { name: 'tokenOut', type: 'address' }, { name: 'amountIn', type: 'uint256' },
    { name: 'minAmountOut', type: 'uint256' }, { name: 'nonce', type: 'uint256' }, { name: 'deadline', type: 'uint256' }, { name: 'allowPartialFill', type: 'bool' },
  ] }, message: { tokenIn: '0x' + 'a'.repeat(40), tokenOut: '0x' + 'b'.repeat(40), amountIn: '1000', minAmountOut: '1', nonce: '1', deadline: Math.floor(Date.now() / 1000) + 300, allowPartialFill: false } };
}
test('fresh test wallets expose no private key, require approval and refuse direct sends', async () => {
  assert.throws(() => createDisposableWallet({ origin }), /approval/);
  const wallet = provider(); assert.match(wallet.address, /^0x[0-9a-fA-F]{40}$/);
  assert.equal(wallet.privateKey, undefined); assert.equal(wallet.mnemonic, undefined);
  assert.deepEqual(await wallet.request({ method: 'eth_accounts' }), [wallet.address]);
  for (const method of ['eth_sendTransaction', 'eth_sendRawTransaction', 'eth_sign', 'wallet_addEthereumChain'])
    await assert.rejects(wallet.request({ method }), /does not support/);
  wallet.destroy(); await assert.rejects(wallet.request({ method: 'eth_accounts' }), /cleared/);
});
test('explicitly approved funding proofs verify to the disposable address', async () => {
  let approvals = 0; const wallet = provider(async payload => { approvals++; assert.equal(payload.chainId, 31337); return true; });
  const text = message(wallet.address);
  const signature = await wallet.request({ method: 'personal_sign', params: [hexlify(toUtf8Bytes(text)), wallet.address] });
  assert.equal(verifyMessage(text, signature), wallet.address); assert.equal(approvals, 1);
});
test('declined approval, foreign domains and administrative sign-ins never produce a signature', async () => {
  const wallet = provider(async () => false);
  await assert.rejects(wallet.request({ method: 'personal_sign', params: [hexlify(toUtf8Bytes(message(wallet.address))), wallet.address] }), /declined/);
  for (const text of [message(wallet.address, 'login'), message(wallet.address).replace('https://demo.mandate.fund', 'https://evil.example')])
    await assert.rejects(wallet.request({ method: 'personal_sign', params: [hexlify(toUtf8Bytes(text)), wallet.address] }), /Only this sandbox/);
});
test('mainnet RPC or mainnet typed domains cannot be signed', async () => {
  const wallet = provider(async () => true, '0x38');
  await assert.rejects(wallet.request({ method: 'eth_chainId' }), /only signs for the private fork/);
  const local = provider(), data = authorization(); data.domain.chainId = 56;
  await assert.rejects(local.request({ method: 'eth_signTypedData_v4', params: [local.address, JSON.stringify(data)] }), /Only an unexpired/);
});
test('approved typed intents verify and altered domains/types/deadlines are refused', async () => {
  const wallet = provider(), data = authorization();
  const signature = await wallet.request({ method: 'eth_signTypedData_v4', params: [wallet.address, JSON.stringify(data)] });
  assert.equal(verifyTypedData(data.domain, data.types, data.message, signature), wallet.address);
  for (const change of [d => { d.domain.name = 'Permit2'; }, d => { d.message.deadline = 1; }, d => { d.types.SwapIntent[0].type = 'bytes32'; }, d => { d.domain.verifyingContract = '0x' + 'a'.repeat(40); }]) {
    const invalid = structuredClone(data); change(invalid);
    await assert.rejects(wallet.request({ method: 'eth_signTypedData_v4', params: [wallet.address, JSON.stringify(invalid)] }), /Only an unexpired/);
  }
});
