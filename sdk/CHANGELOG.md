# Changelog

## 0.3.0 — source preview, not published

- Supplied EIP-1193 and Privy-compatible provider adapters with exact typed intent validation.
- Origin/purpose/expiry-bound ownership signing and account/network change detection.
- No hosted Privy provisioning, network switching or direct transaction-send methods.

## 0.2.0 — 2027-01-01

- Wallet ownership sign-in and management-session sign-out.
- Scoped app-key creation, paginated metadata and immediate revocation.
- Guest funding challenges, one-time funding admission and current/reset status.
- One-time secrets stay out of persisted idempotency responses.
- Daily token reservations, spending reads and versioned output/provider constraints.
- Optional immutable constraints at guest-session creation.
- Fresh oracle-reference USD constraints, conservative micro-USD totals and captured admission evidence.


## 0.1.0 — 2026-12-30

- Typed ESM client for the deployed Mandate v1 fork-sandbox API.
- Public guest sessions, scoped policy evaluation, policy CRUD for provisioned
  developer credentials, external-wallet intent lifecycle and execution history.
- Runtime response validation, exact decimal/integer strings, bounded opt-in GET
  retries, mutation idempotency, timeouts and structured errors.
- EIP-712 authorization types and historical RPC receipt/gas observations.
- MIT license, zero runtime dependencies, Node 20+ and fetch-capable browsers.
- Distribution tests install the packed tarball in a separate consumer, verify
  ESM exports and TypeScript declarations, and can test a public guest decision.

Sandbox chain 31337 only. API credentials do not authorize wallet spending.
Published as `mandate-fund-sdk@0.1.0`; registry installation and the deployed guest quickstart were verified.
