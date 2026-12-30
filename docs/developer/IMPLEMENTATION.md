# Infrastructure audit and implementation plan

Audit date: 2026-12-29. Repositories inspected: Wallet-Guard (Java/Spring backend,
static sandbox, Solidity contracts), Mandate-Landing (Next.js), and the adjacent
Mandate-Solver README/configuration. No production changes are authorized.

## Capability matrix

| Capability | Existing implementation | External access boundary |
| --- | --- | --- |
| REST / MCP | WalletController, RpcController, WalletTools, SSE | Existing /api and MCP are a shared fork demo, not tenant APIs |
| Agent orchestration / parsing | Agent, ChatController, tool allowlists | Model drafts only; user must authorize |
| Policy | PolicyEngine; token-unit caps, slippage, allowlisted tokens | Global mutable policy; no USD valuation or daily ledger |
| Wallet / EIP-712 | IntentSigner, WalletService | External swap signer supported; demo key publicly known; chain 31337 only |
| Permit2 / orders | Orders, OrderSolver, MandateOrders | Server signs shared wallet orders; unsuitable for tenant API |
| Routing | Dexes, Solver; PancakeSwap/Uniswap V2/V3 | BSC-fork addresses; no Privy, Safe or CoW adapter implemented here |
| Rust solver | Adjacent Mandate-Solver | Separate optimizer; no evidence Java backend calls it; do not claim integration |
| Simulation | WalletService.simulate, Chain.dryRun/send | Existing eth_call path; fork impersonation, not production wallet execution |
| Settlement / history | Chain, Store, Orders.index | Swap nonces in H2; shared history; RPC timeout can leave settlement uncertain |
| Authentication | OWNER_TOKEN on owner actions | No developer scopes or tenant ownership |
| Contracts | MandateOrders, Permit2, oracle/router allowlists | Orders enforce signed terms on-chain; swap policy is application enforced |
| Session onboarding | None | Must not reuse shared wallet, mirror balances, or alter global policy |
| Developer API / SDK | None | Build versioned adapters only for actual capabilities |

## Dependency-aware plan

1. Establish baselines (`mvn test`; landing lint, typecheck, tests).
2. Reuse pure PolicyEngine validation/evaluation with explicit immutable policy
   values, without modifying the running demo policy.
3. Add persistent, scoped tenant resources, hashed credentials, short-lived
   single-use handoff references, request limits, errors, and idempotency.
4. Add policy CRUD/evaluation and external-wallet swap lifecycle adapters. Bind
   developer drafts to a persistent policy/version/owner record checked at the
   existing WalletService choke point, including calls through legacy routes.
5. Add SDK transport/types, real examples, OpenAPI and security documentation.
6. Connect landing onboarding to isolated policy-locked sessions; show backend results
   in a dedicated sandbox page. Offer the existing trading demo separately, with
   its shared-state boundary explicit. Do not imply session wallet provisioning.
7. Verify APIs, tenant boundaries, lifecycle, SDK and landing build. Exercise a
   fork round trip if RPC access is available. Record failures and dependencies.

## Security-sensitive changes

Authentication and session redemption; tenant-qualified database reads; policy
version/revocation enforcement; signature ownership; execute-once persistence;
idempotency across restarts; no automatic transaction retry; legacy-path bypass
prevention. Guest sessions cannot use a server key, fund wallets, or modify the shared wallet.
They can complete an external-wallet lifecycle only under their immutable policy
and after that wallet explicitly signs a chain-31337 intent.
No contracts, deployment, package publication or credentials are changed. Existing
order execution stays in the owner-controlled demo until external-wallet order
signing and tenant ownership are implemented.
