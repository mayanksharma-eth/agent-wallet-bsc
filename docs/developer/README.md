# Mandate developer infrastructure

This release adds fork-only API adapters, the published `mandate-fund-sdk` TypeScript SDK and
isolated policy onboarding to the existing Java backend. The public fork sandbox
and connected landing were deployed and verified on 2026-12-30; see
[LIVE_DEPLOYMENT.md](LIVE_DEPLOYMENT.md). The canonical API is [OpenAPI](../../src/main/resources/static/developer-openapi.json),
also served at `/v1/openapi.json`. Run `python3 scripts/generate-openapi.py` to
regenerate it. The capability audit and dependency plan are in [IMPLEMENTATION.md](IMPLEMENTATION.md).

## Developer sign-in and disposable funding

See [ONBOARDING.md](ONBOARDING.md) for EOA ownership sign-in, scoped app-key
creation/revocation and funded sandbox wallets. New guest funding is isolated
from the shared demo wallet, and every financial intent still requires its own
signature. The optional disposable browser key stays in page memory and is lost
on reload. SDK 0.3 is published as `mandate-fund-sdk`; Safe/order lifecycles currently use HTTP or MCP.

## Five-minute quickstart

1. Start the existing BSC-fork backend as described in the root README. The chain
   must be 31337. The RPC stays private. Do not connect this backend to mainnet.
2. Use `/developer.html` to sign in with an external EOA and create an application
   key with policies:read/write/evaluate for this example. Alternatively the
   operator can configure a credential digest, tenant and scopes using `MANDATE_API_KEYS`:

   ```json
   [{"tokenHash":"<64 lowercase hex SHA-256 of your application credential>","tenant":"my_application","scopes":["policies:read","policies:write","policies:evaluate","intents:read","intents:write","intents:simulate","intents:authorize","intents:execute","executions:read"]}]
   ```

   Use an established secret manager or `node:crypto.randomBytes(32)` to create a
   credential. Hash the credential as UTF-8; send the original only in the Bearer
   header. Keep configuration server-side. Wallet ownership sign-in and scoped key management are described above.
   Operator credentials continue to work without rotation. Missing or expired
   credentials always fail closed.
3. Install the SDK: `npm install mandate-fund-sdk`. Version 0.1.0 is published
   on [npm](https://www.npmjs.com/package/mandate-fund-sdk); its registry integrity
   and a clean consumer installation were verified against the deployed API.
   For source development, use `cd sdk && npm ci && npm test`.
4. Run the SDK example in [sdk/README.md](../../sdk/README.md). It creates a policy
   and rejects a 2 WBNB request against a 1 WBNB cap. No wallet is needed.
5. For execution, bring an already-connected external wallet and use
   [agent.ts](../../sdk/examples/agent.ts). Fund only its address on your private
   local fork using your existing local test tools. The API does not fund wallets,
   mirror mainnet portfolios or sign on your behalf.

Equivalent actual HTTP requests (replace IDs with prior response values):

```sh
curl "$MANDATE_BASE_URL/v1/capabilities"
curl -X POST "$MANDATE_BASE_URL/v1/policies" \
  -H "Authorization: Bearer $MANDATE_API_KEY" \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: policy-example-001' \
  -d '{"maxSlippageBps":30,"perTradeCap":{"WBNB":"1"}}'
curl -X POST "$MANDATE_BASE_URL/v1/policies/POLICY_ID/evaluate" \
  -H "Authorization: Bearer $MANDATE_API_KEY" -H 'Content-Type: application/json' \
  -d '{"intent":{"action":"swap","tokenIn":"WBNB","tokenOut":"USDT","amount":"2","slippageBps":30}}'
```

## Authentication, isolation and CORS

Each credential has a tenant and exact scopes. Resources are selected by tenant
and ID, not just IDs or wallet addresses. Missing credentials return 401; a
missing scope returns 403; a foreign resource returns 404. Two credentials with
the same tenant intentionally share resources. Application access and financial
wallet authorization are separate. Never embed a developer credential in the
landing page, a public example, analytics or a URL.

`MANDATE_ALLOWED_ORIGINS` is a comma-separated list of exact browser origins.
Same-origin requests are allowed. Wildcards/null origins are refused. Cookies
are not used for API authentication. The existing unversioned demo and MCP
routes retain their shared-fork behavior; they are not the tenant API. Developer
trade attempts are excluded from the legacy public trade-history query.
Raw chain data remains public blockchain evidence.

The initial rate limits are per-process sliding windows: 20 public requests per
minute/address, 120 authenticated requests/minute/tenant, plus 30 guest
requests/minute/address across sessions. The trusted reverse proxy must strip untrusted forwarded headers and be the
only public ingress. The current public deployment uses the existing Cloudflare
tunnel with a loopback-only application port. For multiple server
replicas, use a shared edge limiter and a database designed for multi-process
operation before scaling; the current H2 deployment is one application process.
Requests are bounded to 64 KiB. SDK timeouts default to 65 seconds; upstream RPC
calls have 60-second read/call timeouts. A client timeout does not cancel a
transaction already sent. A multi-route operation can outlast one RPC timeout.

## Sandbox onboarding

Landing `POST /api/sandbox/sessions` proxies only the public backend session
endpoint. `MANDATE_API_BASE_URL` defaults to `https://demo.mandate.fund`; override it for a local backend;
set `MANDATE_SANDBOX_ORIGIN` when using a local sandbox. On the backend configure
`MANDATE_SANDBOX_URL` (default `https://demo.mandate.fund`).

The backend validates the policy with the existing PolicyEngine, persists it
under a unique sandbox tenant, and returns a random 256-bit reference. The
reference is stored hashed, expires in five minutes and can be redeemed once.
The URL fragment is removed before the page makes requests. Redemption issues a
separate one-hour policy-locked credential; its hash alone is stored server-side.
The browser keeps the credential in tab-scoped sessionStorage. Expired sandbox
policy/session records are deleted every minute. Active sessions are capped at
10,000 per process/database, in addition to rate limits.

The first backend rejection needs no RPC or model call. The page shows actual
JSON and a copyable equivalent SDK call. Guests can connect an external wallet
on chain 31337, create an intent against the locked session policy, simulate,
explicitly sign the EIP-712 payload, execute once, and inspect status/receipt and
session history. Guests cannot create/change/revoke policies or access the shared
wallet. API credentials do not replace the external signature. No private keys,
wallet grants or sensitive signed payloads travel through the link. Losing the
reference response requires a fresh session; the link is not recovered from logs.
The separate trading demo does not inherit this isolated session's policy.
A disposable browser wallet can be created locally, or an external EOA can be
connected. When enabled, ownership-proven guest funding supplies test assets
from a separate faucet account. A BNB wrapping cap
can be configured separately from its WBNB swap cap. Select chain 31337 manually
using the backend's read-only `/rpc` URL before connecting. The UI locks submission
after an unknown settlement and never asks for a mainnet transaction or approval.
Guest execution records retain their nonce binding after session expiry; the
expired guest credential cannot retrieve them.

## Policy model

`maxSlippageBps` is an integer from 0 to 10000. `perTradeCap` maps allowlisted sold
tokens to non-negative decimal token-unit strings (precision bounded by token
decimals and uint256). Zero blocks positive spending; an absent token cannot be
sold. Output tokens and routers follow server configuration. `routing` is
optional and must match the actual server routing; policies do not select an
unimplemented independent execution provider. `BNB` is supported only as a wrap
into WBNB, via action `wrap`.

Read-only evaluation returns a **preflight**, not a simulation, quote, authorization
or guarantee of execution. It checks token membership, amount and proposed
slippage using the same policy checks; the server's baseline policy also applies
during intent creation/execution. There is no threshold auto-approval,
transfer execution or arbitrary recipient support. Unknown request fields are
rejected rather than silently ignored.

PATCH takes `{version, configuration}` and replaces the configuration using
optimistic concurrency. Revocation takes `{version}`. Both increment the version;
any pending intent referencing an earlier version becomes unusable. Revocation
prevents new admission; it does not undo a transaction already admitted/sent.
Revoked policies cannot be reactivated. Application-side policy records are not
signed on-chain permissions.

## Intent lifecycle and wallet authorization

`POST /v1/intents` requires policy ID, a non-shared external wallet address and an
intent in token units. It calls the existing WalletService quote/draft path. The
result binds its immutable raw SwapIntent, wallet, tenant, policy ID and version
in H2; no signed success is fabricated. Drafts expire after five minutes. The
versioned API reads the original persisted draft after a restart, without
requiring a new quote, nonce or signature. Its deadline, policy version and
revocation checks still apply. Legacy simulation routes cannot inspect registered
developer drafts, even when they remain in the shared demo cache.

`simulate` calls the existing eth_call dry-run path and both policy layers.
`authorize` with `{}` returns the exact EIP-712 domain/types/message. Sign it in
the external wallet on chain 31337, after inspecting the actual amounts and
minimum output. `authorize` with `{signature}` verifies the recovered wallet and
stores the signature without echoing it. The API cannot sign for that wallet.
The legacy owner-key signing route refuses drafts with an external wallet.
The SDK's `WalletAdapter` supports bring-your-own EOA signers. ERC-1271/Safe and
Privy-specific signing have not been implemented or tested.

`execute` uses a durable compare-and-set from AUTHORIZED to EXECUTING before
calling the original WalletService. The service checks the developer binding
and policy again at its existing signature/policy/nonce checkpoint, even when
called through legacy routes. Changed intent fields, revoked/versioned policies
or a non-admitted intent fail closed. Then the existing per-wallet lock, nonce
burn, exact approvals, simulations and sends apply. The developer layer creates
no parallel transaction engine. Application-enforced swap policies are not an
on-chain restriction on a wallet transacting through unrelated software.

States: DRAFT → AUTHORIZED → EXECUTING → FILLED | PARTIAL | BLOCKED | UNKNOWN.
Any legacy FAILED result is conservatively exposed as UNKNOWN because the
existing service can include unconfirmed transactions in that status. A restart
while executing can leave EXECUTING; reconcile it manually with the chain.
Neither state can be automatically retried, reauthorized or executed again.

## Idempotency and errors

All authenticated mutations other than read-only evaluation require
`Idempotency-Key` (8–128 allowed characters). The SDK supplies a random one or
accepts your journaled key. Reservations and completed responses are persisted
per tenant/path/key. A changed body returns IDEMPOTENCY_CONFLICT. An unfinished
request returns REQUEST_IN_PROGRESS; do not switch keys to resubmit an unknown
financial action. Failed reservations remain reserved for investigation.
There is currently no automatic idempotency/execution retention purge.
Anonymous session creation/redemption and evaluation do not require this header.

Errors use `{error:{code,message,requestId}}`. `X-Request-ID` is server-generated
on every API response. Codes include UNAUTHENTICATED, SCOPE_REQUIRED, NOT_FOUND,
INVALID_REQUEST, POLICY_REJECTED, POLICY_CHANGED, POLICY_REVOKED, INTENT_BOUND,
INTENT_STATE, INTENT_EXPIRED, EXECUTION_STARTED, IDEMPOTENCY_REQUIRED,
IDEMPOTENCY_CONFLICT, REQUEST_IN_PROGRESS, SESSION_EXPIRED, RATE_LIMITED,
ORIGIN_DENIED, REQUEST_TOO_LARGE, CONTENT_TYPE, SANDBOX_ONLY,
SANDBOX_CAPACITY, SETTLEMENT_UNKNOWN and SERVICE_UNAVAILABLE.

## Receipts, observability and analytics

Tenant execution records include intent and policy/version, wallet, draft/expected
output, stored simulation if requested, authorization lifecycle status, provider
route, original Trade record, actual output where recorded, transaction hash(es),
chain and settlement status. Timestamp comes from the original Trade.
`execution.chainEvidence`, when present, contains historical RPC observations:
submitted transaction hashes, sender/recipient, approval/execution classification,
mined status, block hash/number and gas used. It includes observed approvals and
cleanup transactions as well as swap/wrap sends. Hashes are journaled while the
operation is EXECUTING, and mined receipts update the same tenant-owned record.
Reads of the receipt do not initiate additional RPC requests.

`source: "rpc"` and `coverage: "observed_transactions"` identify this evidence;
it is not an independently verified blockchain proof. `completeness` describes
receipt coverage, not successful intent settlement. A gas total is present only
when every observed transaction has a mined receipt; pending/missing receipts
produce a partial record and a null total, not zero. Earlier records without
evidence remain readable. A failure can retain its hash while settlement remains
UNKNOWN; this does not permit another execution. A process/network failure
between node acceptance and journal persistence can still leave missing evidence,
and automatic settlement reconciliation remains unimplemented.

Records are application-generated and RPC-reported evidence depends on the
configured fork and observation time; it is not proof of production settlement,
current fork state after a reset, or a signed receipt.
Pagination uses bounded limit/offset with `hasMore`.

API usage logs contain method, request ID, response status and latency, without
bodies, API credentials or signatures. The existing execution logs report policy
blocks and settlement outcomes. A durable cross-service metrics exporter, order
retry metrics and tracing across all RPC providers remain follow-up work.
Name-only browser hooks and optional backend aggregates cover the conversion funnel, respecting DNT/GPC. Enable counters explicitly as documented below; no adoption figures are fabricated.

## Networks, protocols, orders and MCP

Network: local BSC fork, chain 31337, test funds only. Existing Java Dexes/Solver
supports configured PancakeSwap and Uniswap V2/V3 routes. Those are protocol
adapters, not partnerships or claims of support on other chains. Adjacent
Mandate-Solver is a separate Rust optimizer; no integration into this Java
backend was found, so no CoW compatibility is claimed.

Tenant LIMIT and STOP_LOSS orders use `/v1/orders` when capabilities reports
`orders.enabled=true`. The named external EOA signs an exact Permit2 witness;
activation reserves the policy's shared token/USD budget before any allowance
change. Cancellation of an active order requires a fresh wallet-signed proof
and confirmed on-chain nonce invalidation. Scoped orders are excluded from the
shared demo's list, signing, cancellation and solver paths. See [the order
lifecycle](TENANT_ORDERS.md) for endpoints, signatures and uncertain outcomes.
The published SDK 0.3 does not include order methods; use the documented HTTP API.

MCP: `/sse` and `/mcp/message` expose existing WalletTools over SSE, with the
original shared demo context, not developer Bearer scopes or tenant isolation.
Do not distribute those URLs as an authenticated tenant integration. Protect
or disable legacy MCP ingress for a developer-only deployment. Tenant-aware MCP
adapters are a separate dependency, not implicitly provided by the SDK.

## Security verification and remaining dependencies

Functional tests cover credential scope, concurrent execution admission, encoded path authentication, cross-tenant reads/evaluation/receipts,
single-use/expired handoffs, policy version concurrency, signature ownership,
policy checks at the legacy execution checkpoint, duplicate execution,
idempotency persistence, request/CORS limits and unknown settlement handling.
Existing tests cover signature field integrity, expired intents, nonce reuse,
solver constraints, token precision and contract behavior. Contract restrictions
remain exactly as before; no Solidity source is modified.

Production readiness still needs externally authorized order signing, wallet
adapter compatibility, malicious-token/failure-path fork coverage, a durable
settlement reconciler (including all approval/leg hashes), enforced per-tenant
contract permissions if required, multi-instance persistence/rate limiting,
key-management operations, full telemetry/privacy operations and independent
security review. No new mainnet contract, package publication, credential
rotation or production deployment is included.

Optional aggregate funnel measurement: set `MANDATE_ANALYTICS_ENABLED=true` on the
backend and `NEXT_PUBLIC_MANDATE_ANALYTICS_ENABLED=true` on the landing deployment.
`POST /v1/analytics/events` accepts only a fixed name-only browser event allowlist;
no client-supplied properties, identities, addresses or instructions are accepted.
Actual policy, session, successful simulation/execution and developer activation
milestones are recorded server-side. DNT/GPC disables counting. Counts use UTC
buckets; tenant milestone deduplication stores a SHA-256 pseudonym, not credentials.
Counts and pseudonyms expire after 30 days. Returning developers are tenants
active on a later UTC date within this retention window. Browser hooks are event
counts, not unique people or cross-device conversion attribution. No analytics
provider is required. Operator-only SQL on `developer_event_counts` provides
aggregate conversion counts; no unauthenticated metrics endpoint is exposed.

## Restart regression check

With the local backend and fork running, build the SDK and run
`node scripts/test-draft-restart.mjs prepare /tmp/mandate-draft.json`. Restart only
the backend with the same database, then run
`node scripts/test-draft-restart.mjs verify /tmp/mandate-draft.json` within five
minutes. The private state file is created with mode 0600 and contains the test
session credential; remove it after testing. Verification uses a fresh idempotency
key, compares the original draft/nonce and simulates again without signing or
submitting any transaction. The script refuses non-local backend origins.


## Optional daily and route constraints (API 1.2 / SDK 0.2 source)

The stable three-field configuration remains compatible with SDK 0.1. Fetch or
replace extra constraints using `/v1/policies/{id}/constraints` (GET/PATCH).
PATCH requires policies:write, an Idempotency-Key and `{version, constraints}`;
it increments the same policy version and invalidates older unsigned/signed
drafts. Ordinary configuration updates preserve these constraints and all ledger
entries. Revocation prevents future admission, not an already-sent transaction.

```json
{
  "version": 1,
  "constraints": {
    "dailyTokenCap": {"BNB": "0.015", "WBNB": "0.005"},
    "allowedOutputTokens": ["WBNB", "USDT"],
    "allowedProtocols": ["WBNB.deposit", "PancakeSwap V2"]
  }
}
```

`dailyTokenCap: {}` disables daily caps. When at least one daily cap exists,
inputs without an entry cannot be sold. Null or omitted allowlists allow all
server-configured options; an empty array denies all. Lists accept configured
output symbols/addresses and exact execution provider names, plus WBNB.deposit.
Restricted providers are filtered from real draft, simulation and execution
plans, including split and two-hop paths. These constraints are application
checks on this policy, not a wallet-wide guard against unrelated software.

`GET /v1/policies/{id}/spending` requires policies:read and returns exact raw-token
strings. Accounting reserves **maximum authorized input**, not measured actual
spending: FILLED and PARTIAL consume the full authorization; pre-send BLOCKED
releases it; EXECUTING and UNKNOWN keep it held across restarts and UTC boundaries.
Committed admissions use the UTC day of admission. Two transactions serialize on
the policy row so daily admission and EXECUTING transition commit atomically.
Policy updates never reset spending. On upgrade, historical admitted developer
executions are backfilled once; completed rows without an admission timestamp use
the latest possible UTC admission day (their signed deadline), conservatively.
Uncertain older executions stay held. There is no manual release for uncertain
settlement; reconciliation must establish an outcome first.

Public session creation accepts the same optional top-level `constraints` object.
It is installed atomically with the initial policy, version 1. Guests can read
constraints/spending but cannot change them. SDK 0.2 source supports
`policies.constraints/updateConstraints/spending` and the second createSession
argument `{constraints}`; the registry's 0.1 release does not include these methods.

USD max-trade/daily limits, feed freshness, coverage, evidence and conservative
revaluation are described in [USD_VALUATION.md](USD_VALUATION.md). USD limits use
exact micro-USD and never assume a stablecoin peg.

## Remaining infrastructure increment

See [Safe / ERC-1271](SAFE.md), [tenant MCP](TENANT_MCP.md),
[reconciliation / monitoring / retention / coordination](OPERATIONS.md), and
[CoW chain assessment](COW_CHAIN_SUPPORT.md). Check actual feature flags in
capabilities before use. The 2027-01-01 rollout and public checks are recorded in
[roadmap deployment evidence](roadmap-deployment-verification.json).

## Demo homepage entry

The root at `https://demo.mandate.fund/` now creates policy sessions directly.
Set token caps, daily budgets and routes, then select **Start policy & order
session** to open the existing wallet and tenant order UI. A valid saved session
can be resumed explicitly. The original shared demo is at `/trading.html`.
Desktop/phone handoff, exact persisted policy, resume and page-security checks
passed locally and publicly; see homepage-public-verification.json and
homepage-deployment-verification.json.
