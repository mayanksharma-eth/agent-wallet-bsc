# Remaining infrastructure roadmap

The owner authorized the remaining roadmap on 2026-12-30; work continues across
Wallet-Guard and Mandate-Landing. New mainnet contract deployment is outside this
fork-sandbox rollout. Features are advertised only after their actual adapters
and tests pass.

## Completed release

- Published `mandate-fund-sdk@0.1.0`, verified registry integrity and a clean npm
  consumer against the deployed API, and published the matching GitHub release.
- Deployed the original versioned API and landing integration; verified signed
  wrap/swap, tenant isolation, replay protection, quotes and a read-only AI turn.

## Deployed on 2027-01-01 — developer onboarding foundation

Implemented and verified against the public backend:

- Domain/chain-bound, expiring, single-use EOA ownership challenges.
- One-hour developer management sessions; hashed scoped app keys with explicit
  expiry, metadata pagination, immediate revocation, and management sign-out.
- Key creation secrets shown once, never stored in idempotency responses.
- One funding admission per guest session and wallet/fork; separate disposable
  faucet account, actual RPC chain guard and token-balance verification.
- Persistent uncertain funding status and fork-reset detection.
- Browser-only disposable test wallet, explicit signature review and no direct
  send method, with pinned library build and third-party notices.
- SDK 0.2 source methods, OpenAPI, isolated integration test and browser UI.

The backend release is `c8ddd9ae3366553cbcfecc5ced9e5c465038bf83`; the landing
release is `9fb3c10a402d5913226622fff1117df361f19f58`. Public HTTP/SDK and compiled
wallet integration passed. DOM browser review was subsequently completed using an isolated headless Chrome
profile, including mobile import, cancellation and actual signed fork settlement.

## Deployed on 2027-01-01 — daily token reservations and route constraints

- Atomic per-policy SQL admission and durable conservative input ledger.
- HELD reservations survive unknown outcomes, process restarts and UTC boundaries.
- FILLED/PARTIAL commit authorized maxima; known pre-send BLOCKED releases them.
- Versioned output-token/provider restrictions on actual draft/simulate/execute routes.
- Optional locked guest constraints, source SDK methods and landing controls.
- 82 Java tests, 19 offline SDK tests, packed consumer and actual funded fork
  wrap/rejected second admission/allowlisted swap passed. Full app restart
  preserved the ledger and exhausted-budget rejection. Public funded integration
  passed on backend 6868eb1; landing 7a5197e is live.

## Deployed on 2027-01-01 — oracle-reference USD budgets

- Read-only BSC price observation, block-pinned metadata/round checks, freshness,
  precise upward rounding and no fixed stablecoin peg or stale-price fallback.
- Atomic cross-token micro-USD admission, historical unvalued-input blocking,
  final pre-send revaluation and conservative peak reservations.
- Captured feed/block/round evidence, source SDK support and USD landing controls.
- 89 Java tests, 20 offline SDK tests and a real funded fork USD-limited wrap
  passed; the next USD admission sent nothing. The oracle answer and block were
  independently matched through read-only BSC RPC. Public USD integration and
  actual desktop/mobile browser settlement passed on backend 23f3d0b / landing
  7b8cd18.
- Isolated desktop/mobile DOM test passed with trusted signature approval,
  cancellation and actual route-restricted settlement; mobile spacing refinement
  was visually inspected and its final DOM run passed.

## Published — supplied wallet-provider adapters (SDK 0.3)

- `mandate-fund-sdk@0.3.0` is published and independently verified from npm.
  [Registry evidence](sdk-0.3-registry-verification.json) covers the fresh installed
  adapter regressions, public types and actual HTTPS policy rejection.
- EIP-1193 adapter binds an account and refuses non-fork/changed networks,
  changed accounts, foreign typed domains, altered schemas and expired intents.
- Ownership proofs require the configured origin and exact purpose/lifetime.
- Privy-compatible adapter consumes an already-authenticated supplied Ethereum
  provider. Hosted Privy provisioning and Safe execution remain separate work.
- 26 offline SDK tests pass; actual compiled disposable-wallet funding and signed
  settlement passed through the supplied-provider adapter. This is EIP-1193
  interoperability, not a claim of a live hosted Privy account test.

## Tenant orders — implementation verified on 2027-01-01

- Externally signed Permit2 LIMIT/STOP_LOSS witnesses, tenant/scoped lifecycle,
  exact combined allowance and separate legacy execution context.
- Atomic shared token/USD reservations, current policy/provider checks before
  fill, single-use wallet cancellation and confirmed nonce invalidation.
- Unknown outcomes and fork resets retain holds; active expiry follows chain
  time. Oracle discovery reports unavailable pools without fabricated prices.
- 106 Java tests pass. Actual fork authorization/activation/cancellation for both
  order types, a solver fill and full app restart persistence passed. See
  [local verification](orders-local-verification.json) and
  [HTTP lifecycle documentation](TENANT_ORDERS.md).
- Public access is controlled by `orders.enabled` in capabilities. The default
  deployment flag is false; public rollout and independent RPC verification
  passed on backend e6890f6. See LIVE_DEPLOYMENT.md and
  [public verification](orders-public-verification.json).
  SDK 0.2 is published and immutable; this order API currently uses HTTP.

## Remaining roadmap implementation — 2027-01-01

The remaining increment is implemented and deployed on backend `bf10cbd`.
All six CI jobs passed. Public real Safe and official MCP client checks passed;
see [deployment evidence](roadmap-deployment-verification.json).

- Safe/modern ERC-1271: pinned real Safe 1.4.1/SafeL2, actual owner signatures,
  atomic full-fill checkpoint, permanent owner-signed operation revocation.
  A real 2-of-2 Safe wrap/swap/cancel test passed on a fresh BSC fork.
  See [Safe](SAFE.md).
- CoW: [chain assessment](COW_CHAIN_SUPPORT.md) completed. BNB mainnet is listed;
  private fork 31337 has no verified orderbook/solver, so the adapter stays off.
- Reconciliation: bounded read-only jobs for EOA, order and Safe resources;
  incomplete/ambiguous financial evidence retains reservations.
- Monitoring and retention: authenticated aggregate operator health/metrics,
  job heartbeats and configurable live-database terminal payload pruning with
  permanent replay/funding/idempotency fences. See [operations](OPERATIONS.md).
- Coordination: shared JDBC wallet/sender locks, durable pre-send admission,
  global sliding quotas and capacity locks. Separate-JVM and real Safe duplicate
  execution tests passed against one shared H2 TCP database.
- [Tenant MCP](TENANT_MCP.md): scoped stateless Streamable HTTP, fixed REST-backed
  tools, external financial authorization and shared idempotency. The official
  MCP TypeScript client passed tenant/scope/origin and cross-process quota tests.

Externally supplied EIP-1193/Privy-compatible adapters were already released in
immutable SDK 0.3. Hosted Privy provisioning, an independent audit, mainnet
execution and an unsupported private-fork CoW adapter are not claimed.

## Release discipline

Each increment must keep existing signed terms, scoped ownership and ambiguous
settlement protection intact. Back up H2 before app recreation; preserve the
existing private fork, keeper, tunnel and owner credentials. Publish SDK versions
as immutable tested artifacts; do not overwrite 0.1.0. SDK 0.3 publication and fresh-registry consumer checks are recorded in
SDK_RELEASE_STATUS.md; new HTTP/MCP features do not alter that immutable package.

## Final order rollout

The session order UI, SDK HTTP companion documentation, local/public DOM
integration and application/portal deployments are complete. See
[final rollout](ORDER_UI_ROLLOUT.md). The previously stale homepage browser
selector was refreshed; the complete suite now passes.
