import { Wallet, getBytes } from 'ethers';

const intentFields = [
  ['tokenIn', 'address'], ['tokenOut', 'address'], ['amountIn', 'uint256'], ['minAmountOut', 'uint256'],
  ['nonce', 'uint256'], ['deadline', 'uint256'], ['allowPartialFill', 'bool'],
];

/** A new, disposable test key held only in this closure. No import/export or transaction-send methods. */
export function createDisposableWallet({ origin, fetch: transport = globalThis.fetch, approve }) {
  const site = new URL(origin);
  if ((site.protocol !== 'https:' && !(site.protocol === 'http:' && ['localhost', '127.0.0.1'].includes(site.hostname)))
      || site.username || site.password || site.pathname !== '/' || site.search || site.hash)
    throw new Error('The disposable wallet needs the first-party HTTPS sandbox origin.');
  if (typeof approve !== 'function') throw new Error('Explicit user approval is required for every signature.');
  let wallet = Wallet.createRandom();
  const address = wallet.address;
  async function assertFork() {
    const response = await transport(site.origin + '/rpc', {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, credentials: 'omit', redirect: 'error', cache: 'no-store',
      body: JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'eth_chainId', params: [] }), signal: AbortSignal.timeout(10000),
    });
    const value = await response.json();
    if (!response.ok || value.error || String(value.result).toLowerCase() !== '0x7a69') throw new Error('The disposable wallet only signs for the private fork, chain 31337.');
    return '0x7a69';
  }
  function owns(value) { return typeof value === 'string' && value.toLowerCase() === address.toLowerCase(); }
  async function approval(payload) {
    if (await approve({ wallet: address, chainId: 31337, ...payload }) !== true) throw new Error('Signature declined.');
    if (!wallet) throw new Error('This disposable wallet was cleared.');
    await assertFork();
  }
  return Object.freeze({
    address,
    destroy() { wallet = undefined; },
    async request({ method, params = [] }) {
      if (!wallet) throw new Error('This disposable wallet was cleared. Create a new session.');
      if (method === 'eth_accounts' || method === 'eth_requestAccounts') return [address];
      if (method === 'eth_chainId') return assertFork();
      if (method === 'personal_sign') {
        if (!owns(params[1]) || typeof params[0] !== 'string' || !/^0x([a-f0-9]{2})+$/i.test(params[0])) throw new Error('Invalid ownership request.');
        const bytes = getBytes(params[0]);
        if (bytes.length > 4096) throw new Error('Ownership message is too large.');
        const message = new TextDecoder('utf-8', { fatal: true }).decode(bytes);
        if (!message.startsWith(site.host + ' wants you to sign in with your Ethereum account:\n' + address + '\n')
            || !message.includes('\nURI: ' + site.origin + '\nVersion: 1\nChain ID: 31337\n')
            || !message.includes('\n- urn:mandate:purpose:funding\n')
            || !message.includes('This does not authorize a transaction or wallet spending.'))
          throw new Error('Only this sandbox\'s disposable funding proof may be signed.');
        await assertFork(); await approval({ method, message });
        return wallet.signMessage(bytes);
      }
      if (method === 'eth_signTypedData_v4') {
        if (!owns(params[0]) || typeof params[1] !== 'string' || params[1].length > 16384) throw new Error('Invalid intent signature request.');
        const data = JSON.parse(params[1]), domain = data.domain;
        if (!domain || domain.name !== 'AgentWallet' || domain.version !== '1' || Number(domain.chainId) !== 31337
            || Object.keys(domain).some(k => !['name', 'version', 'chainId'].includes(k)) || data.primaryType !== 'SwapIntent'
            || JSON.stringify(data.types?.SwapIntent?.map(f => [f.name, f.type])) !== JSON.stringify(intentFields)
            || !data.message || Number(data.message.deadline) * 1000 <= Date.now())
          throw new Error('Only an unexpired Mandate fork swap/wrap intent may be signed.');
        const types = { ...data.types }; delete types.EIP712Domain;
        if (Object.keys(types).length !== 1) throw new Error('Unexpected authorization types.');
        await assertFork(); await approval({ method, typedData: data });
        return wallet.signTypedData(domain, types, data.message);
      }
      throw new Error('This disposable wallet does not support ' + method + '. Use the policy-bound sandbox API.');
    },
  });
}
