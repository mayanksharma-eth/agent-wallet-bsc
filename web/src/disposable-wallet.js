import { Wallet, getBytes } from 'ethers';

const intentFields = [
  ['tokenIn', 'address'], ['tokenOut', 'address'], ['amountIn', 'uint256'], ['minAmountOut', 'uint256'],
  ['nonce', 'uint256'], ['deadline', 'uint256'], ['allowPartialFill', 'bool'],
];
const permit2 = '0x000000000022d473030f116ddee9f6b43ac78ba3';
const orderTypes = {
  TokenPermissions: [['token','address'],['amount','uint256']],
  Order: [['orderType','uint8'],['tokenOut','address'],['minAmountOut','uint256'],['oracle','address'],['triggerPrice','uint256'],['direction','uint8']],
  PermitWitnessTransferFrom: [['permitted','TokenPermissions'],['spender','address'],['nonce','uint256'],['deadline','uint256'],['witness','Order']],
};
const cancelTypes = { CancelOrder: [['wallet','address'],['orderId','uint256'],['orderNonce','uint256'],['requestNonce','bytes32'],['deadline','uint256']] };
const addressValue = value => typeof value === 'string' && /^0x[0-9a-fA-F]{40}$/.test(value) && !/^0x0{40}$/.test(value);
function uint(value, positive = false) {
  if (!(typeof value === 'string' && /^(0|[1-9][0-9]{0,77})$/.test(value)) && !(typeof value === 'number' && Number.isSafeInteger(value) && value >= 0)) return false;
  const n = BigInt(value); return n < 2n ** 256n && (positive ? n > 0n : n >= 0n);
}
function exactFields(value, names) { return value && typeof value === 'object' && !Array.isArray(value) && Object.keys(value).length === names.length && names.every(name => Object.hasOwn(value,name)); }
/** Exact fork-only order schemas, bound to the configured settlement and named wallet. No generic Permit2 signatures. */
export function assertOrderTypedData(data, { wallet, settlement }) {
  const fail = () => { throw new Error('Only an unexpired exact Mandate fork order or cancellation for this settlement may be signed.'); };
  if (!addressValue(wallet) || !addressValue(settlement) || !data || !data.domain || Number(data.domain.chainId) !== 31337) fail();
  const cancellation = data.primaryType === 'CancelOrder';
  const expected = cancellation ? cancelTypes : orderTypes;
  const domain = data.domain, message = data.message;
  if (!exactFields(domain,cancellation ? ['name','version','chainId','verifyingContract'] : ['name','chainId','verifyingContract'])
      || domain.name !== (cancellation ? 'MandateOrderCancellation' : 'Permit2') || cancellation && domain.version !== '1'
      || typeof domain.verifyingContract !== 'string' || domain.verifyingContract.toLowerCase() !== (cancellation ? settlement.toLowerCase() : permit2)
      || !cancellation && data.primaryType !== 'PermitWitnessTransferFrom') fail();
  const types = { ...data.types }; delete types.EIP712Domain;
  if (!exactFields(types,Object.keys(expected)) || Object.entries(expected).some(([name,fields]) => JSON.stringify(types[name]?.map(f=>[f.name,f.type])) !== JSON.stringify(fields))) fail();
  if (!message || !uint(message.deadline,true) || BigInt(message.deadline) <= BigInt(Math.floor(Date.now()/1000))) fail();
  if (cancellation) {
    if (!exactFields(message,['wallet','orderId','orderNonce','requestNonce','deadline']) || typeof message.wallet !== 'string' || message.wallet.toLowerCase() !== wallet.toLowerCase()
        || !uint(message.orderId,true) || !uint(message.orderNonce) || typeof message.requestNonce !== 'string' || !/^0x[0-9a-fA-F]{64}$/.test(message.requestNonce)
        || BigInt(message.deadline) > BigInt(Math.floor(Date.now()/1000)+600)) fail();
  } else {
    const p=message.permitted,w=message.witness;
    if (!exactFields(message,['permitted','spender','nonce','deadline','witness']) || typeof message.spender !== 'string' || message.spender.toLowerCase() !== settlement.toLowerCase()
        || !uint(message.nonce) || BigInt(message.deadline) > BigInt(Math.floor(Date.now()/1000)+2592000)
        || !exactFields(p,['token','amount']) || !addressValue(p.token) || !uint(p.amount,true)
        || !exactFields(w,['orderType','tokenOut','minAmountOut','oracle','triggerPrice','direction']) || !addressValue(w.tokenOut) || !addressValue(w.oracle)
        || p.token.toLowerCase() === w.tokenOut.toLowerCase() || !uint(w.minAmountOut,true) || !uint(w.triggerPrice,true)
        || ![0,1].includes(w.orderType) || ![0,1].includes(w.direction)) fail();
  }
  return types;
}

/** A new, disposable test key held only in this closure. No import/export or transaction-send methods. */
export function createDisposableWallet({ origin, fetch: transport = globalThis.fetch, approve, orderSettlement }) {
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
        if (data.primaryType === 'PermitWitnessTransferFrom' || data.primaryType === 'CancelOrder') {
          const types = assertOrderTypedData(data,{wallet:address,settlement:orderSettlement});
          await assertFork(); await approval({ method, typedData: data });
          // The owner can leave the review open; re-check the signed deadline after approval.
          assertOrderTypedData(data,{wallet:address,settlement:orderSettlement});
          return wallet.signTypedData(domain,types,data.message);
        }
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
