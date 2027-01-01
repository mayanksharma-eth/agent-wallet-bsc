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
wallet integration passed. Native browser/mobile review is pending because the
browser was being actively used during the verification attempt.

## Locally verified — daily token reservations and route constraints

- Atomic per-policy SQL admission and durable conservative input ledger.
- HELD reservations survive unknown outcomes, process restarts and UTC boundaries.
- FILLED/PARTIAL commit authorized maxima; known pre-send BLOCKED releases them.
- Versioned output-token/provider restrictions on actual draft/simulate/execute routes.
- Optional locked guest constraints, source SDK methods and landing controls.
- 82 Java tests, 19 offline SDK tests, packed consumer and actual funded fork
  wrap/rejected second admission/allowlisted swap passed. Full app restart
  preserved the ledger and exhausted-budget rejection. Public rollout follows.

## Next dependent increments

1. Durable per-policy spending reservations and a daily ledger. Add output-token
   and route restrictions at the existing execution checkpoint. USD constraints
   require fresh, validated valuation inputs, never an assumed stablecoin peg.
2. Tenant-owned limit/stop-loss orders reusing the existing order contract and
   solver. External financial signatures, tenant-safe cancellation, legacy-route
   isolation and policy/version admission must be enforced before public access.
3. Wallet/provider adapters: ERC-1271/Safe authorization and externally supplied
   EIP-1193/Privy providers. Check chain support before a CoW adapter; do not
   pretend the current BSC fork provides an unsupported settlement protocol.
4. Settlement reconciliation, operator/tenant observability, retention controls,
   multi-process-safe persistence/rate limits and tenant-aware MCP access.
5. Expand generated portal/SDK examples, conversion observations and complete
   public/browser/mobile verification. Keep independent audit and mainnet
   readiness distinct from software tests.

## Release discipline

Each increment must keep existing signed terms, scoped ownership and ambiguous
settlement protection intact. Back up H2 before app recreation; preserve the
existing private fork, keeper, tunnel and owner credentials. Publish SDK versions
as immutable tested artifacts; do not overwrite 0.1.0. The source 0.2 work is not
a claim of registry availability until its own publish and consumer checks pass.
