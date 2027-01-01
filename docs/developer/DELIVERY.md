# Delivery report — Mandate infrastructure integration

Implemented in Wallet-Guard and the adjacent Mandate-Landing repository, then
deployed to the existing public fork sandbox and landing on 2026-12-30. See
[LIVE_DEPLOYMENT.md](LIVE_DEPLOYMENT.md) for the live checks and rollback details.
Mandate-Solver was inspected for its documented role; it is a separate Rust
optimizer and was not wired into or changed by this implementation.

## Delivered behavior

The landing CTA sends validated token-unit caps/slippage to the existing backend,
creates an isolated policy-locked tenant session, and follows a single-use opaque
five-minute fragment reference. The sandbox removes the reference from the URL,
loads the policy, and obtains an actual rejection without an RPC/model call.

Visitors can edit the request, connect an external wallet already on chain 31337,
create/simulate a permitted intent, explicitly sign its EIP-712 payload, execute
once, and inspect the intent/receipt/history. Session policies cannot be edited,
revoked or replaced by guest credentials. The follow-up onboarding foundation adds ownership-proven disposable funding
and an optional browser-only test wallet; see [ONBOARDING.md](ONBOARDING.md). The original shared trading
and order demo remains separate.

The SDK provides the same backend contract to another application, without its
needing the trading UI. A provisioned developer credential can create policies;
every execution additionally needs its named external wallet's signature.

## Existing services reused

- PolicyEngine: configuration validation and explicit-policy checks. Tenant
  evaluation does not change the shared runtime policy.
- WalletService: quotes, draft creation, dry-run simulation, signature and policy
  checks, nonce burn, exact approvals, transaction submission and Trade records.
- IntentSigner: unchanged EIP-712 format and wallet recovery.
- Dexes/Solver: existing configured PancakeSwap/Uniswap routing and competition.
- Chain: existing fork impersonation, simulation-before-send, transaction receipts
  and fork-only gas floor behavior. No second execution engine was created.
- Store/JdbcClient/H2: existing persistence with added tenant/idempotency/session
  tables. Legacy trade history excludes registered developer nonces.
- Existing MandateOrders/Permit2/oracle protections were preserved. Solidity
  sources and order settlement logic are unchanged.

## New API operations

- `POST /v1/analytics/events` — Optional name-only aggregate event; disabled by default
- `GET /v1/health` — Application liveness; does not assert RPC readiness
- `GET /v1/networks` — Configured sandbox chain
- `GET /v1/capabilities` — Implemented capabilities and unavailable features
- `GET /v1/openapi.json` — This API specification
- `POST /v1/sandbox/sessions` — Create an isolated policy-locked fork session
- `POST /v1/sandbox/sessions/claim` — Redeem a reference once; reference expires in five minutes
- `POST /v1/policies` — Create tenant policy
- `GET /v1/policies/{id}` — Read a tenant policy
- `PATCH /v1/policies/{id}` — Replace policy configuration using optimistic concurrency
- `POST /v1/policies/{id}/revoke` — Revoke policy and invalidate future intent admission
- `POST /v1/policies/{id}/evaluate` — Read-only policy preflight; no market quote or wallet authorization
- `POST /v1/intents` — Draft an external-wallet swap or wrap on the fork
- `GET /v1/intents/{id}` — Read intent and execution status
- `POST /v1/intents/{id}/simulate` — Dry run the original draft through WalletService
- `POST /v1/intents/{id}/authorize` — Prepare EIP-712 payload or submit the named wallet signature
- `POST /v1/intents/{id}/execute` — Execute once; never blindly retry a financial mutation
- `GET /v1/executions` — List tenant application execution records
- `GET /v1/executions/{id}` — Read tenant application record; blockchain evidence is the transaction hash
- `GET /v1/executions/{id}/receipt` — Read tenant application record; blockchain evidence is the transaction hash

Unsupported `/v1/orders` routes return structured 404s; no fabricated order or
stop-loss success endpoints were added. GET health reports application liveness,
not RPC readiness. The complete schema is served at `/v1/openapi.json`.

## SDK methods and adapters

`capabilities()`;
`sandbox.createSession/claim`;
`policies.create/get/update/revoke/evaluate`;
`intents.create/get/simulate/prepareAuthorization/submitAuthorization/execute`;
`executions.list/get/receipt`.

The package includes strict types, decimal/integer strings, runtime validation,
structured errors, caller-supplied idempotency keys, timeouts and optional bounded
GET retries. It never automatically retries mutations. WalletAdapter,
PolicyEngine and ExecutionAdapter interfaces plus EIP-1193 and standalone
TypeScript examples wrap implemented capabilities. `mandate-fund-sdk@0.1.0` is
published on npm under the MIT license, with a tested installable tarball. A fresh
registry installation completed a real guest-session policy rejection against
the deployed API. See [the release procedure](../../sdk/RELEASING.md).

## Security assumptions and protections

The service runs only on a private local BSC fork, chain 31337. The external
wallet path requires Anvil impersonation and does not work on a normal mainnet
RPC. The existing public Anvil demo keys must never be used for real funds.
Application API keys and one-hour guest credentials do not replace signatures.

Credentials and handoff references are hashed at rest; tenant-qualified queries,
exact scopes, optimistic policy versions, immutable draft bindings, durable
execution admission and persistent idempotency prevent cross-tenant access and
repeat execution. Registered developer nonces are refused by legacy execution
and simulation routes. V1 simulation reads tenant-owned durable drafts and
rechecks their state, policy and expiry after restart. Revocation/version changes prevent
new admission, not reversal of an already-admitted transaction. Expired unused
authorization signatures are cleared after ten minutes.

A failed or uncertain send is conservatively UNKNOWN. UNKNOWN/EXECUTING cannot
be blindly resubmitted; a restart can require manual settlement reconciliation.
Swap policies are application-enforced and do not constrain a wallet using
unrelated software. Order signed terms remain contract-enforced. Application
receipts are distinguished from independently inspectable fork transaction
hashes; no cryptographically verified receipt scheme is claimed.

Public traffic is bounded to 20 requests/minute/address; authenticated traffic
120/minute/tenant; guest traffic additionally 30/minute/address across sessions.
Requests are limited to 64 KiB. Exact CORS, CSP/frame restrictions on the new
pages, correlation IDs, RPC/client timeouts and sanitized usage logs are included.
The H2 deployment and in-process limits assume one server process.

## Validation results

- `mvn -q package`: 66 tests passed, no failures/errors/skips; executable JAR built.
- Landing lint/type/unused checks and 20 tests passed; Next.js production build passed.
- SDK build, source/example type checking and all 13 tests passed with live API/fork
  integration enabled; no tests skipped in the final integration run.
- Real fork integration used a policy-locked guest credential to settle a
  0.02 BNB wrap and a 0.01 WBNB→USDT swap, with external EIP-712 signatures,
  receipt status 0x1, positive actual output, idempotent response replay and
  rejection of a second execution under another key.
- All 18 existing Forge tests passed against the local BSC fork, covering order
  cancellation, expiry, replay, chain separation, router/recipient constraints,
  oracle triggers, stop-loss behavior and minimum output.
- Landing→session→backend rejection HTTP integration passed in 58 ms locally;
  it also checked a permitted preflight, guest policy immutability, single-use
  reference, frame restrictions and generated API portal. This is a local test
  observation, not a public latency guarantee.
- Compose configuration validation, JS syntax checks and both repository diff
  whitespace checks passed.
- Home-page rendered prose (excluding code blocks) reduced from 1,612 to 1,202
  words, approximately 25.4%, while retaining the headline and visual components.
- The browser connector remained unavailable, but native Chrome automation
  verified the landing CTA, one-use reference removal, backend rejection, permitted
  preflight and developer-mode request/response display. Full visual/mobile layout
  review and extension-wallet signing remain unperformed. The signed guest
  lifecycle was exercised over the actual backend/SDK/fork.
- A live two-phase restart check preserved the original draft/nonce in H2,
  restarted the backend, and forced a fresh successful simulation under a distinct
  idempotency key, without any signature or transaction submission.
- New tests cover legacy simulation isolation, revoked/expired/admitted drafts,
  durable RPC observations, pending hashes, exact gas totals, observer failure
  isolation and scoped thread-local capture. The live fork test compared captured
  block hashes and gas to RPC receipts for approvals, execution and cleanup.

Local review servers were started on loopback only: landing
`http://127.0.0.1:13000`, backend `http://127.0.0.1:18080`, RPC
`http://127.0.0.1:18545`. They use an isolated temporary H2 database and known
local test credentials, not production state.

## Required deployment configuration

Backend: `MANDATE_API_KEYS` is a JSON array of SHA-256 credential digest, tenant
and exact scopes; defaults to no developer accounts. Configure
`MANDATE_ALLOWED_ORIGINS` and `MANDATE_SANDBOX_URL`; keep RPC access private and
retain the existing OWNER_TOKEN for the shared demo. The new tables are created
by the existing schema initializer. Back up the database before deploying.

Landing: server-only `MANDATE_API_BASE_URL` and `MANDATE_SANDBOX_ORIGIN` default
to `https://demo.mandate.fund`; override both for local development. No developer credential
belongs in this proxy. Rebuild the local SDK before installing its directory.
Both repositories have example configuration. Public sandbox deployment was
completed with existing credentials preserved. The initial SDK package is published as `mandate-fund-sdk@0.1.0`.

Optional analytics: enable `MANDATE_ANALYTICS_ENABLED` on the backend and
`NEXT_PUBLIC_MANDATE_ANALYTICS_ENABLED` on the landing. These aggregate fixed
name-only events and real server activation milestones; honor DNT/GPC; retain
UTC-day counts and hashed tenant milestones for 30 days. No financial instructions,
wallet keys, API tokens or signature payloads are accepted as analytics properties.
There is no external analytics provider or public cross-tenant metrics endpoint.

## Remaining dependencies / limitations

- Disposable browser wallets and funding are implemented in the onboarding
  follow-up; custody/import of real wallet keys is not provided.
- No tenant limit/stop-loss API or SDK methods: existing orders still use the
  owner-controlled shared demo. External order authorization and tenant-safe
  cancellation need implementation first.
- No USD valuation, rolling daily ledger, per-tenant protocol/output-token list,
  transfer execution, auto-approval thresholds, Safe/ERC-1271, Privy or CoW adapter.
- No mainnet support or independently verified production contract addresses,
  audit, adoption metrics, partnership or production-readiness claims.
- Receipts now persist observed broadcast hashes, receipt block/status metadata
  and gas, including approvals and cleanup. Missing RPC responses or a crash
  between node acceptance and journal persistence can still leave incomplete
  evidence. Automatic settlement reconciliation, independently verified proofs,
  full distributed metrics/provider tracing, malicious-token coverage and
  production security review remain follow-up work.
- The shared legacy demo still uses its in-memory draft cache. V1 simulation
  restores unexpired drafts from tenant-qualified storage without changing their
  nonce, deadline, signature payload or policy binding.
- Multi-process database/rate-limit operations, credential lifecycle/self-service,
  tenant-aware MCP and formal retention for developer records need further work.
  Existing SSE MCP tools retain shared-demo semantics.

See [the developer guide](README.md) for authentication, actual request examples,
policy semantics, lifecycle, errors, network/protocol support and security details.

## Files changed

### Wallet-Guard

- `scripts/test-draft-restart.mjs`
- `src/main/java/com/agentwallet/Chain.java`
- `src/main/java/com/agentwallet/ExecutionEvidence.java`
- `src/test/java/com/agentwallet/ExecutionEvidenceTest.java`
- `docs/developer/DELIVERY.md`
- `.env.example`
- `.github/workflows/ci.yml`
- `ARCHITECTURE_INVARIANTS.md`
- `README.md`
- `docker-compose.yml`
- `docs/developer/IMPLEMENTATION.md`
- `docs/developer/README.md`
- `scripts/generate-openapi.py`
- `scripts/test-onboarding.mjs`
- `sdk/.gitignore`
- `sdk/README.md`
- `sdk/examples/agent.ts`
- `sdk/examples/evaluate.ts`
- `sdk/examples/external-wallet.ts`
- `sdk/package-lock.json`
- `sdk/package.json`
- `sdk/src/index.ts`
- `sdk/test/client.test.mjs`
- `sdk/test/fork.test.mjs`
- `sdk/tsconfig.examples.json`
- `sdk/tsconfig.json`
- `src/main/java/com/agentwallet/AgentWalletApplication.java`
- `src/main/java/com/agentwallet/DeveloperApiException.java`
- `src/main/java/com/agentwallet/DeveloperApiFilter.java`
- `src/main/java/com/agentwallet/DeveloperController.java`
- `src/main/java/com/agentwallet/DeveloperStore.java`
- `src/main/java/com/agentwallet/DeveloperTelemetry.java`
- `src/main/java/com/agentwallet/PolicyEngine.java`
- `src/main/java/com/agentwallet/Store.java`
- `src/main/java/com/agentwallet/WalletService.java`
- `src/main/resources/application.yml`
- `src/main/resources/schema.sql`
- `src/main/resources/static/developer-openapi.json`
- `src/main/resources/static/developer.css`
- `src/main/resources/static/developer.html`
- `src/main/resources/static/developer.js`
- `src/main/resources/static/index.html`
- `src/main/resources/static/sandbox.html`
- `src/main/resources/static/sandbox.js`
- `src/test/java/com/agentwallet/DeveloperApiTest.java`

### Mandate-Landing

- `.env.example`
- `README.md`
- `app/api/analytics/route.ts`
- `app/api/sandbox/sessions/route.ts`
- `app/components/analytics.tsx`
- `app/components/developer-playground.tsx`
- `app/components/footer.tsx`
- `app/components/policy-playground.tsx`
- `app/components/risk-scenarios.tsx`
- `app/docs/api/page.tsx`
- `app/docs/page.tsx`
- `app/lib/api-reference.ts`
- `app/lib/examples.ts`
- `app/page.tsx`
- `app/privacy/page.tsx`
- `scripts/sync-api-reference.mjs`
- `tests/sandbox.test.mjs`
