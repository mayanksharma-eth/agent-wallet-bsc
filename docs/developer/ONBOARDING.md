# Developer sign-in and funded fork onboarding

Application authentication and financial authorization remain separate. The
developer API verifies expiring EOA ownership messages to manage app credentials;
every swap/wrap still requires its own policy-bound EIP-712 signature.

## Developer accounts and scoped keys

Open `/developer.html`, select chain 31337 in an external EOA wallet, connect and
review the ownership message. The message names the first-party origin, chain,
purpose, random nonce, issue/expiry times and challenge ID. It expires in five
minutes, is bound to its purpose/subject, and can be consumed once.

`POST /v1/auth/challenge {wallet}` returns the message.
`POST /v1/auth/verify {challengeId,signature}` verifies `personal_sign` and returns
a one-hour management credential. No transaction is sent for sign-in. The
credential has `keys:manage`; generated application keys cannot receive that
scope. Current ownership proofs are for EOAs, not Safe/ERC-1271 wallets.

- `GET /v1/keys?offset=0&limit=20`: own key metadata, never secrets; paginated.
- `POST /v1/keys {name,scopes,expiresInDays}`: create a key with chosen application
  scopes and 1–90 day expiry. At most 20 active app keys per tenant in this
  single-process deployment. Requires an idempotency key.
- `POST /v1/keys/{id}/revoke {}`: immediate revocation for subsequent requests;
  cannot affect another tenant's key or undo already-admitted financial work.
- `POST /v1/auth/logout {}`: revoke the current management sign-in.

Key creation returns its `mnd_sbx_` secret once. Only its digest is persisted;
the response is deliberately never cached in the generic idempotency table.
Repeating a key-creation admission returns 409. If the response was lost, list
and revoke that key before creating another. Save a new secret in your own
secret manager; the page does not retain app secrets in browser storage.

For the policy-creation quickstart choose policies:write/read/evaluate. Give an
agent only the scopes it needs. A read-only key cannot modify policies or manage
credentials; no key can replace a financial signature. Existing operator-defined
`MANDATE_API_KEYS` credentials continue to work without rotation.

## Disposable funds

The guest sandbox can use a disposable browser wallet or an external EOA. A
browser-wallet key is generated locally using the pinned ethers library, lives
in page memory, and is lost on reload. It is not sent to the server, imported
from another wallet, exported, or used to submit direct transactions. The UI
requires a real click in a review dialog for each ownership or financial
signature; the provider refuses other chains, arbitrary messages and direct
sends. Do not send real assets to a disposable address.

Funding is configured by `MANDATE_SANDBOX_FUNDING_ENABLED`. The public Compose
setup enables it; the standalone backend defaults to disabled. Capabilities
advertise whether it is enabled. Funding requires:

1. An unexpired policy-locked guest credential with `sandbox:fund`.
2. `POST /v1/sandbox/funding/challenge {wallet}` and the named external EOA's
   signature over this funding-only message.
3. `POST /v1/sandbox/funding {challengeId,signature}` with an idempotency key.

The server checks the actual RPC chain is 31337, verifies fork metadata and
wrapped-token deployment, then durably reserves one admission per guest session
and wallet/fork before sending anything. The shared demo and solver addresses
are excluded. A separate disposable faucet account tops the receiver up to
0.1 test BNB and transfers 0.02 WBNB. Existing receiver balances are never
overwritten. Successful receipts and an observed WBNB balance increase are
required before reporting FUNDED. No visitor-wallet transaction is used for
funding; the caller's ownership proof grants no trading authority.

`GET /v1/sandbox/funding` returns NOT_REQUESTED, PENDING, FUNDED, UNKNOWN or RESET.
An uncertain send remains reserved and is never automatically retried. PENDING
admissions older than ten minutes become UNKNOWN. If the keeper resets the fork,
status becomes RESET; create a fresh session before requesting new test funds.
An idempotent replay returns the original historical funding response, so query
current status/balances after a reset or ambiguous result.

After funding, choose “Evaluate a funded example,” simulate, review and sign the
intent, then execute once and inspect the record. These are disposable fork
assets with no economic value; no mainnet grant or transaction is requested.

## Validation and availability

`scripts/test-developer-onboarding.mjs` uses a fresh local test key for EOA sign-in,
app-key creation/use/revocation, funding, signed wrap/swap and RPC receipt/gas
checks. `web/test/live-onboarding.mjs` tests the actual compiled browser bundle
in a browser-like JS context against the backend; it is not a DOM/mobile test.
Both are explicitly opted in and accept only the local review sandbox or the
known public demo origin. Neither mutates privileged client RPC methods.

Source SDK 0.2 adds `auth`, `keys`, and funding methods; its registry release must
be verified separately. The published SDK 0.1 remains available and can use
provisioned application keys with its existing policy/intent methods.

Management credentials expire after one hour and their expired records are
removed after another hour. Expired ownership challenges are removed after an
hour. Guest credentials expire after an hour. Funding/nonce/execution journals
persist independently so expiry cannot reopen an admitted operation. Additional
operator retention and multi-process controls remain in the roadmap.
