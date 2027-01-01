'use strict';
(() => {
  const $ = id => document.getElementById(id);
  const storageKey = 'mandate-developer-login';
  const scopes = ['policies:read', 'policies:write', 'policies:evaluate', 'intents:read', 'intents:write', 'intents:simulate', 'intents:authorize', 'intents:execute', 'executions:read', 'executions:reconcile', 'orders:read', 'orders:write', 'orders:authorize', 'orders:execute', 'orders:cancel', 'safe:read', 'safe:write', 'safe:authorize', 'safe:execute', 'safe:cancel', 'mcp:use'];
  let login;
  try { login = JSON.parse(sessionStorage.getItem(storageKey) || 'null'); } catch { sessionStorage.removeItem(storageKey); }
  if (login && login.expiresAt * 1000 <= Date.now()) { login = undefined; sessionStorage.removeItem(storageKey); }
  async function api(path, body) {
    const response = await fetch('/v1' + path, {
      method: body === undefined ? 'GET' : 'POST',
      headers: { ...(body === undefined ? {} : { 'Content-Type': 'application/json', 'Idempotency-Key': crypto.randomUUID() }), ...(login ? { Authorization: 'Bearer ' + login.token } : {}) },
      body: body === undefined ? undefined : JSON.stringify(body), signal: AbortSignal.timeout(15000),
      credentials: 'omit', redirect: 'error', cache: 'no-store',
    });
    const value = await response.json();
    if (!response.ok) throw new Error(value.error?.message || 'The developer account service is unavailable.');
    return value;
  }
  function hideSecret() { $('newKey').textContent = ''; $('newKey').hidden = true; $('hideKey').hidden = true; }
  async function listKeys(offset = 0) {
    const value = await api('/keys?offset=' + offset + '&limit=20');
    if (offset === 0) $('keyList').replaceChildren();
    const oldMore = $('keyList').querySelector('[data-more]'); if (oldMore) oldMore.remove();
    $('keyList').append(...value.items.map(key => {
      const row = document.createElement('article');
      const summary = document.createElement('p');
      summary.textContent = key.name + ' · ' + key.scopes.join(', ') + ' · expires ' + new Date(key.expiresAt * 1000).toLocaleString() + (key.revoked ? ' · REVOKED' : '');
      row.append(summary);
      if (!key.revoked) {
        const revoke = document.createElement('button'); revoke.type = 'button'; revoke.textContent = 'Revoke key';
        revoke.addEventListener('click', async () => {
          revoke.disabled = true;
          try { await api('/keys/' + encodeURIComponent(key.id) + '/revoke', {}); hideSecret(); await listKeys(); }
          catch (error) { $('accountStatus').textContent = error.message; revoke.disabled = false; }
        }); row.append(revoke);
      }
      return row;
    }));
    if (value.hasMore) {
      const more = document.createElement('button'); more.type = 'button'; more.dataset.more = 'true'; more.textContent = 'Load more keys';
      more.addEventListener('click', () => { more.disabled = true; listKeys(offset + value.limit).catch(error => { $('accountStatus').textContent = error.message; more.disabled = false; }); });
      $('keyList').append(more);
    }
  }
  async function display() {
    $('keyWorkspace').hidden = !login; $('developerLogout').hidden = !login; $('developerLogin').hidden = Boolean(login);
    if (login) { $('accountStatus').textContent = 'Signed in as ' + login.wallet + ' until ' + new Date(login.expiresAt * 1000).toLocaleTimeString() + '.'; await listKeys(); }
  }
  $('keyScopes').replaceChildren(...scopes.map(scope => {
    const label = document.createElement('label'), checkbox = document.createElement('input');
    checkbox.type = 'checkbox'; checkbox.value = scope; checkbox.checked = ['policies:read', 'policies:evaluate', 'executions:read'].includes(scope);
    label.append(checkbox, document.createTextNode(' ' + scope)); return label;
  }));
  $('developerLogin').addEventListener('click', async () => {
    $('developerLogin').disabled = true;
    try {
      if (!window.ethereum) throw new Error('Connect an EIP-1193 wallet to sign in. The SDK and public policy playground remain available.');
      if (String(await window.ethereum.request({ method: 'eth_chainId' })).toLowerCase() !== '0x7a69') throw new Error('Select the private fork, chain 31337, before signing in.');
      const accounts = await window.ethereum.request({ method: 'eth_requestAccounts' });
      if (!Array.isArray(accounts) || !/^0x[0-9a-fA-F]{40}$/.test(accounts[0])) throw new Error('No wallet address was provided.');
      const challenge = await api('/auth/challenge', { wallet: accounts[0] });
      const message = '0x' + Array.from(new TextEncoder().encode(challenge.message), byte => byte.toString(16).padStart(2, '0')).join('');
      const signature = await window.ethereum.request({ method: 'personal_sign', params: [message, accounts[0]] });
      login = await api('/auth/verify', { challengeId: challenge.id, signature });
      sessionStorage.setItem(storageKey, JSON.stringify(login)); await display();
    } catch (error) { $('accountStatus').textContent = error.message; }
    finally { $('developerLogin').disabled = false; }
  });
  $('developerLogout').addEventListener('click', async () => {
    let uncertain = false;
    try { await api('/auth/logout', {}); } catch { uncertain = true; }
    login = undefined; sessionStorage.removeItem(storageKey); hideSecret(); $('keyList').replaceChildren(); await display();
    $('accountStatus').textContent = uncertain ? 'Local sign-in cleared. Server sign-out could not be confirmed; the management session expires after one hour.' : 'Signed out.';
  });
  $('keyForm').addEventListener('submit', async event => {
    event.preventDefault(); hideSecret(); const button = $('keyForm').querySelector('button'); button.disabled = true;
    try {
      const selected = Array.from($('keyScopes').querySelectorAll('input:checked'), input => input.value);
      if (!selected.length) throw new Error('Choose at least one scope.');
      const value = await api('/keys', { name: $('keyName').value, scopes: selected, expiresInDays: Number($('keyDays').value) });
      $('newKey').textContent = value.token; $('newKey').hidden = false; $('hideKey').hidden = false;
      $('accountStatus').textContent = 'Key created. Copy it once; it cannot be retrieved later.'; await listKeys();
    } catch (error) { $('accountStatus').textContent = error.message; }
    finally { button.disabled = false; }
  });
  $('hideKey').addEventListener('click', hideSecret);
  display().catch(error => { $('accountStatus').textContent = error.message; });
})();
