# Changelog

## 0.1.0 — release candidate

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
No npm publication is claimed until the registry confirms the release.
