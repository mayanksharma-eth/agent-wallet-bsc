'use strict';
// References stay in the fragment and are removed before any network request.
const reference = new URLSearchParams(location.hash.slice(1)).get('session');
if (location.hash) history.replaceState(null, '', location.pathname);
const $ = id => document.getElementById(id);
const track = name => {
  if (navigator.doNotTrack === '1' || navigator.globalPrivacyControl) return;
  window.dispatchEvent(new CustomEvent('mandate:analytics', { detail: { name } }));
  if (collectEvents && ['developer_mode_opened', 'sdk_example_copied'].includes(name)) fetch('/v1/analytics/events', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ event: name }), credentials: 'omit', keepalive: true }).catch(() => {});
};
let credential, session, policy, constraints;
let collectEvents = false;
let fundingEnabled = false, fundingUsed = false, fundingReady = false;
let walletAddress, currentIntent, lastDecision;
let executionKey;
let walletProvider, disposableProvider;
let inputsLocked = false, capabilities;
let orderButtonSnapshot;
const orderUI = MandateOrderUI.create({ api, context: () => ({session,policy,walletAddress,walletProvider}), lockFinancial: locked => {
  if(locked)orderButtonSnapshot=['simulate','sign','execute'].map(id=>[id,$(id).disabled]);
  lockInputs(locked);
  if(locked)for(const [id] of orderButtonSnapshot)$(id).disabled=true;
  else if(orderButtonSnapshot){for(const [id,disabled] of orderButtonSnapshot)$(id).disabled=disabled;orderButtonSnapshot=undefined;}
} });
async function api(path, body, idempotencyKey) {
  const response = await fetch('/v1' + path, { method: body === undefined ? 'GET' : 'POST',
    headers: { ...(body === undefined ? {} : { 'Content-Type': 'application/json' }), ...(body !== undefined && (path.startsWith('/intents') || path.startsWith('/orders') || path === '/sandbox/funding') ? { 'Idempotency-Key': idempotencyKey || crypto.randomUUID() } : {}), ...(credential ? { Authorization: 'Bearer ' + credential } : {}) },
    body: body === undefined ? undefined : JSON.stringify(body), signal: AbortSignal.timeout(path.startsWith('/orders') || path === '/sandbox/funding' || path === '/intents' || path.endsWith('/simulate') || path.endsWith('/execute') ? 180000 : 15000), redirect: 'error', credentials: 'omit', cache: 'no-store' });
  const value = await response.json();
  if (!response.ok) throw new Error(value.error?.message || 'The backend is unavailable. Create a fresh sandbox session.');
  return value;
}
function overCap(value) {
  const [whole, fraction = ''] = String(value).split('.');
  return (BigInt(whole) + 1n).toString() + (fraction ? '.' + fraction : '');
}
function selectedIntent() { return { action: $('action').value, tokenIn: $('tokenIn').value, tokenOut: $('tokenOut').value, amount: $('amount').value, slippageBps: Number($('slippage').value) }; }
function invalidate() { lastDecision = undefined; currentIntent = undefined; $('simulate').disabled = true; $('sign').disabled = true; $('execute').disabled = true; $('executionStatus').disabled = true; }
function lockInputs(locked) {
  inputsLocked=locked;
  for (const field of $('evaluation').querySelectorAll('input,select,button')) field.disabled = locked;
  $('connectWallet').disabled = locked;
  $('createDisposableWallet').disabled = locked;
  $('fundWallet').disabled = locked || !walletAddress || !fundingEnabled || fundingUsed;
  $('fundingStatus').disabled = locked || !walletAddress || !fundingEnabled;
  $('fundedExample').disabled = locked || !walletAddress || !fundingReady;
  orderUI.setBusy(locked);
}
async function evaluate() {
  invalidate(); lockInputs(true);
  const button = $('evaluation').querySelector('button'); button.disabled = true;
  try {
    const intent = selectedIntent();
    const path = '/policies/' + encodeURIComponent(policy.id) + '/evaluate';
    const decision = await api(path, { intent });
    lastDecision = decision; $('simulate').disabled = !walletAddress || !decision.allowed;
    $('decision').textContent = decision.allowed ? 'Allowed by this policy preflight. A wallet signature and execution checks are still required.' : 'Request rejected by your policy.';
    $('reasons').replaceChildren(...decision.reasons.map(reason => { const li = document.createElement('li'); li.textContent = reason; return li; }));
    $('exchange').textContent = 'POST /v1' + path + '\nAuthorization: Bearer <session credential omitted>\n\n' + JSON.stringify({ intent }, null, 2) + '\n\n' + JSON.stringify(decision, null, 2);
    $('example').textContent = 'import { Mandate } from "mandate-fund-sdk";\n\nconst mandate = new Mandate({\n  environment: "sandbox",\n  apiKey: process.env.MANDATE_API_KEY,\n  baseUrl: ' + JSON.stringify(location.origin) + '\n});\nconst policy = await mandate.policies.create(' + JSON.stringify(policy.configuration, null, 2) + ');\n' + (constraints && Object.values(constraints).some(value => value !== null && (Array.isArray(value) || typeof value !== 'object' || Object.keys(value).length)) ? 'await mandate.policies.updateConstraints(policy.id, policy.version, ' + JSON.stringify(constraints, null, 2) + ');\n' : '') + 'const decision = await mandate.policies.evaluate({\n  policyId: policy.id,\n  intent: ' + JSON.stringify(intent, null, 2) + '\n});\nconsole.log(decision);';
    track('policy_evaluated'); if (!decision.allowed) track('first_policy_rejection');
  } catch (error) { $('decision').textContent = error.message; }
  finally { button.disabled = false; lockInputs(false); }
}
async function initialize() {
  try {
    if (reference) {
      const claim = await api('/sandbox/sessions/claim', { reference });
      credential = claim.token; session = claim.session;
      sessionStorage.setItem('mandate-sandbox', JSON.stringify({ credential, session }));
    } else {
      const saved = JSON.parse(sessionStorage.getItem('mandate-sandbox') || 'null');
      if (!saved) throw new Error('Open a sandbox link from the landing-page playground to load your own policy.');
      credential = saved.credential; session = saved.session;
    }
    if (session.expiresAt * 1000 <= Date.now()) { sessionStorage.removeItem('mandate-sandbox'); throw new Error('This session expired. Create a new one from the playground.'); }
    policy = await api('/policies/' + encodeURIComponent(session.policyId));
    capabilities = await api('/capabilities');
    collectEvents = capabilities.analyticsEnabled === true;
    fundingEnabled = capabilities.supported.includes('session_wallet_funding');
    $('fundingMessage').textContent = fundingEnabled ? 'One funding admission per session and wallet on this fork. The ownership signature grants no trading authority.' : 'Disposable funding is disabled on this backend. Bring your own fork balances.';
    constraints = (await api('/policies/' + encodeURIComponent(policy.id) + '/constraints')).constraints;
    orderUI.configure(capabilities);
    $('configuration').textContent = JSON.stringify({ configuration: policy.configuration, constraints }, null, 2);
    $('expires').textContent = 'Expires at ' + new Date(session.expiresAt * 1000).toLocaleTimeString();
    $('rpcUrl').textContent = location.origin + '/rpc';
    for (const id of ['tokenIn', 'tokenOut']) {
      $(id).replaceChildren(...(id === 'tokenIn' ? ['BNB', ...Object.keys(capabilities.tokens)] : Object.keys(capabilities.tokens)).map(token => { const option = document.createElement('option'); option.value = token; option.textContent = token; return option; }));
    }
    $('tokenIn').value = Object.keys(policy.configuration.perTradeCap).find(token => token !== 'BNB') || 'WBNB';
    $('tokenOut').value = 'USDT';
    $('amount').value = overCap(policy.configuration.perTradeCap[$('tokenIn').value] || '0');
    $('slippage').value = policy.configuration.maxSlippageBps;
    $('status').textContent = 'Your isolated policy is loaded. Testing an over-limit agent request…';
    $('workspace').hidden = false;
    await evaluate(); $('status').textContent = 'Backend policy engine connected.';
  } catch (error) { $('status').textContent = error.message; }
}
$('evaluation').addEventListener('submit', event => { event.preventDefault(); evaluate(); });
$('developerMode').addEventListener('change', event => { $('developer').hidden = !event.target.checked; if (event.target.checked) track('developer_mode_opened'); });
$('copy').addEventListener('click', async () => { try { await navigator.clipboard.writeText($('example').textContent); $('copyStatus').textContent = 'Copied'; track('sdk_example_copied'); } catch { $('copyStatus').textContent = 'Select the example to copy it manually.'; } });
function approveDisposableSignature(payload) {
  const dialog = $('signatureReview');
  if (dialog.open) throw new Error('Another signature review is pending.');
  $('signatureReviewDetails').textContent = JSON.stringify(payload, null, 2);
  return new Promise(resolve => {
    function finish(approved) {
      $('approveDisposableSignature').removeEventListener('click', yes);
      $('declineDisposableSignature').removeEventListener('click', no);
      dialog.removeEventListener('cancel', cancel); dialog.close();
      $('signatureReviewDetails').textContent = ''; resolve(approved);
    }
    function yes(event) { if (event.isTrusted) finish(true); }
    function no() { finish(false); }
    function cancel(event) { event.preventDefault(); finish(false); }
    $('approveDisposableSignature').addEventListener('click', yes);
    $('declineDisposableSignature').addEventListener('click', no);
    dialog.addEventListener('cancel', cancel); dialog.showModal();
  });
}
$('createDisposableWallet').addEventListener('click', async () => {
  $('createDisposableWallet').disabled = true;
  try {
    if(inputsLocked)throw new Error('Wait for the current wallet operation to finish.');
    if (!disposableProvider) disposableProvider = MandateSandboxWallet.createDisposableWallet({ origin: location.origin, approve: approveDisposableSignature, orderSettlement: capabilities.orders?.enabled ? capabilities.orders.settlement : undefined });
    await disposableProvider.request({ method: 'eth_chainId' });
    walletProvider = disposableProvider; walletAddress = disposableProvider.address; fundingReady = false;
    $('createDisposableWallet').textContent = 'Use disposable browser wallet';
    $('walletStatus').textContent = 'Disposable test wallet: ' + walletAddress + '. Its key is held in this page only and is lost on reload.';
    orderUI.walletChanged();
    await evaluate();
    if (fundingEnabled) showFunding(await api('/sandbox/funding'));
  } catch (error) { $('walletStatus').textContent = error.message; }
  finally { $('createDisposableWallet').disabled = false; }
});
$('connectWallet').addEventListener('click', async () => {
  try {
    if(inputsLocked)throw new Error('Wait for the current wallet operation to finish.');
    walletProvider = window.ethereum;
    if (!walletProvider) throw new Error('An EIP-1193 wallet is required. You can still inspect policy decisions and use the SDK.');
    const chain = await walletProvider.request({ method: 'eth_chainId' });
    if (String(chain).toLowerCase() !== '0x7a69') throw new Error('Select the private sandbox network, chain 31337, in your wallet first. RPC: ' + location.origin + '/rpc');
    const accounts = await walletProvider.request({ method: 'eth_requestAccounts' });
    if (!Array.isArray(accounts) || !/^0x[0-9a-fA-F]{40}$/.test(accounts[0])) throw new Error('No wallet address was provided.');
    const changedWallet = walletAddress !== accounts[0];
    walletAddress = accounts[0];
    if (changedWallet) { fundingReady = false; await evaluate(); }
    if (fundingEnabled) showFunding(await api('/sandbox/funding'));
    $('fundWallet').disabled = !fundingEnabled || fundingUsed; $('fundingStatus').disabled = !fundingEnabled;
    $('walletStatus').textContent = 'External wallet: ' + walletAddress + '. Only this wallet can sign its intents.';
    orderUI.walletChanged();
    $('simulate').disabled = !lastDecision?.allowed;
  } catch (error) { $('walletStatus').textContent = error.message; }
});
function showFunding(value) {
  fundingReady = value.status === 'FUNDED' && value.wallet?.toLowerCase() === walletAddress?.toLowerCase();
  $('fundedExample').disabled = !fundingReady;
  fundingUsed = value.status !== 'NOT_REQUESTED';
  $('fundingMessage').textContent = value.status === 'FUNDED'
    ? 'Disposable funds delivered to ' + value.wallet + ': ' + value.wrappedAmount + ' WBNB plus BNB for the fork. Choose an amount within your policy, evaluate, then simulate.'
    : value.status === 'RESET' ? 'The fork reset after funding. Create a new session from the policy playground to request fresh disposable funds.'
    : 'Funding status: ' + value.status + '. Inspect wallet balances before any further request.';
  $('fundWallet').disabled = fundingUsed || !fundingEnabled || !walletAddress;
}
$('fundedExample').addEventListener('click', async () => {
  try {
  const raw = value => { const [whole, fraction = ''] = value.split('.'); return BigInt(whole + fraction.padEnd(18, '0')); };
  const sample = (cap, ceiling) => cap && raw(cap) > 0n ? raw(cap) < raw(ceiling) ? cap : ceiling : undefined;
  const ledger = await api('/policies/' + encodeURIComponent(policy.id) + '/spending');
  const amount = (token, ceiling) => {
    let result = sample(policy.configuration.perTradeCap[token], ceiling);
    if (!result) return undefined;
    if (Object.keys(constraints?.dailyTokenCap || {}).length) {
      const cap = constraints.dailyTokenCap[token]; if (!cap) return undefined;
      const remaining = raw(cap) - BigInt(ledger.held[token] || '0') - BigInt(ledger.committed[token] || '0');
      if (remaining <= 0n) return undefined;
      if (remaining < raw(result)) result = (remaining / 10n ** 18n).toString() + '.' + (remaining % 10n ** 18n).toString().padStart(18, '0');
    }
    return result;
  };
  const outputs = constraints?.allowedOutputTokens;
  const protocols = constraints?.allowedProtocols;
  const swap = (!outputs || outputs.includes('USDT')) && (!protocols || protocols.some(name => name !== 'WBNB.deposit')) ? amount('WBNB', '0.01') : undefined;
  const wrap = (!outputs || outputs.includes('WBNB')) && (!protocols || protocols.includes('WBNB.deposit')) ? amount('BNB', '0.01') : undefined;
  if (!fundingReady || (!swap && !wrap)) { $('fundingMessage').textContent = 'Your policy does not allow a funded input asset. Create a new session with a positive BNB or WBNB cap.'; return; }
  $('action').value = swap ? 'swap' : 'wrap'; $('tokenIn').value = swap ? 'WBNB' : 'BNB'; $('tokenOut').value = swap ? 'USDT' : 'WBNB';
  $('amount').value = swap || wrap; $('slippage').value = swap ? policy.configuration.maxSlippageBps : 0;
  await evaluate();
  } catch (error) { $('fundingMessage').textContent = error.message; }
});
$('fundingStatus').addEventListener('click', async () => {
  try { showFunding(await api('/sandbox/funding')); }
  catch (error) { $('fundingMessage').textContent = error.message; }
});
$('fundWallet').addEventListener('click', async () => {
  lockInputs(true); $('fundWallet').disabled = true;
  try {
    if (!walletAddress || !fundingEnabled || fundingUsed) throw new Error('Connect an eligible wallet on the fork first.');
    if (String(await walletProvider.request({ method: 'eth_chainId' })).toLowerCase() !== '0x7a69') throw new Error('Select chain 31337 before requesting test funds.');
    const challenge = await api('/sandbox/funding/challenge', { wallet: walletAddress });
    const message = '0x' + Array.from(new TextEncoder().encode(challenge.message), byte => byte.toString(16).padStart(2, '0')).join('');
    const signature = await walletProvider.request({ method: 'personal_sign', params: [message, walletAddress] });
    $('fundingMessage').textContent = 'Funding the private fork from a separate disposable test account…';
    fundingUsed = true;
    showFunding(await api('/sandbox/funding', { challengeId: challenge.id, signature }));
  } catch (error) {
    $('fundingMessage').textContent = error.message + ' Retrieve funding status before making another request.';
  } finally { lockInputs(false); }
});
$('simulate').addEventListener('click', async () => {
  lockInputs(true); $('simulate').disabled = true; $('sign').disabled = true; $('execute').disabled = true;
  try {
    if (!walletAddress || !lastDecision?.allowed) throw new Error('Connect your wallet and evaluate a permitted request first.');
    currentIntent = await api('/intents', { policyId: policy.id, wallet: walletAddress, intent: selectedIntent() });
    executionKey = crypto.randomUUID(); $('executionStatus').disabled = false;
    const simulation = await api('/intents/' + encodeURIComponent(currentIntent.id) + '/simulate', {});
    $('transactionPreview').hidden = false;
    $('transactionPreview').textContent = JSON.stringify({ wallet: walletAddress, chainId: 31337, policyId: policy.id, policyVersion: policy.version, draft: currentIntent.draft, simulation }, null, 2);
    $('executionMessage').textContent = simulation.received !== null && simulation.reasons.length === 0 ? 'Simulation passed. Review the amounts, minimum output, route and deadline before signing.' : 'Simulation rejected: ' + simulation.reasons.join('; ');
    $('sign').disabled = simulation.received === null || simulation.reasons.length !== 0;
  } catch (error) { $('executionMessage').textContent = error.message; }
  finally { lockInputs(false); }
});
$('sign').addEventListener('click', async () => {
  lockInputs(true); $('sign').disabled = true;
  try {
    if (!currentIntent || !walletProvider) throw new Error('Create and simulate an intent first.');
    if (String(await walletProvider.request({ method: 'eth_chainId' })).toLowerCase() !== '0x7a69') throw new Error('Select chain 31337 before signing.');
    const authorization = await api('/intents/' + encodeURIComponent(currentIntent.id) + '/authorize', {});
    $('transactionPreview').textContent = JSON.stringify({ wallet: authorization.wallet, typedData: authorization.typedData }, null, 2);
    const signature = await walletProvider.request({ method: 'eth_signTypedData_v4', params: [authorization.wallet, JSON.stringify(authorization.typedData)] });
    await api('/intents/' + encodeURIComponent(currentIntent.id) + '/authorize', { signature });
    $('executionMessage').textContent = 'Wallet authorization accepted. Execute once to submit this exact intent on the fork.';
    $('execute').disabled = false;
  } catch (error) { $('executionMessage').textContent = error.message; $('sign').disabled = !currentIntent; }
  finally { lockInputs(false); }
});
$('execute').addEventListener('click', async () => {
  lockInputs(true); $('execute').disabled = true; $('sign').disabled = true;
  try {
    if (!currentIntent) throw new Error('No authorized intent.');
    const result = await api('/intents/' + encodeURIComponent(currentIntent.id) + '/execute', {}, executionKey);
    $('receipt').textContent = JSON.stringify(result, null, 2);
    if (!['UNKNOWN', 'EXECUTING'].includes(result.status)) lockInputs(false);
    $('executionMessage').textContent = ['UNKNOWN', 'EXECUTING'].includes(result.status) ? 'Settlement is unknown. Retrieve status and inspect the chain; do not resubmit.' : 'Fork execution status: ' + result.status + '. Inspect the application record and transaction hashes below.';
  } catch (error) { $('executionMessage').textContent = error.message + ' The execution outcome may be unknown. Retrieve status; do not resubmit.'; }
});
$('executionStatus').addEventListener('click', async () => {
  try { if (currentIntent) { const result = await api('/intents/' + encodeURIComponent(currentIntent.id)); $('receipt').textContent = JSON.stringify(result, null, 2); if (['FILLED', 'PARTIAL', 'BLOCKED'].includes(result.status)) lockInputs(false); } }
  catch (error) { $('executionMessage').textContent = error.message; }
});
$('loadSpending').addEventListener('click', async () => {
  try { $('spending').hidden = false; $('spending').textContent = JSON.stringify(await api('/policies/' + encodeURIComponent(policy.id) + '/spending'), null, 2); }
  catch (error) { $('spending').textContent = error.message; }
});
$('loadHistory').addEventListener('click', async () => {
  try { $('history').hidden = false; $('history').textContent = JSON.stringify(await api('/executions?limit=20'), null, 2); }
  catch (error) { $('executionMessage').textContent = error.message; }
});
for (const id of ['action', 'tokenIn', 'tokenOut', 'amount', 'slippage']) $(id).addEventListener('input', invalidate);
$('action').addEventListener('change', () => {
  if ($('action').value === 'wrap') { $('tokenIn').value = 'BNB'; $('tokenOut').value = 'WBNB'; $('slippage').value = 0; }
  else { $('tokenIn').value = 'WBNB'; $('tokenOut').value = 'USDT'; }
});
initialize();
