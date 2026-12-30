# Mandate TypeScript SDK

Local, unpublished `@mandate/sdk` package. Node 20+ / modern browser fetch.
The package is private until registry name availability, release review and
explicit publishing approval are complete. No package has been published.

```sh
cd sdk
npm ci
npm test
npm run build
# From your application: npm install /absolute/path/to/Wallet-Guard/sdk
```

```ts
import { Mandate } from "@mandate/sdk";

const mandate = new Mandate({
  environment: "sandbox",
  baseUrl: "http://localhost:8080",
  apiKey: process.env.MANDATE_API_KEY,
  timeoutMs: 65000,
  maxReadRetries: 0
});
const capabilities = await mandate.capabilities();
const policy = await mandate.policies.create({
  maxSlippageBps: 30,
  perTradeCap: { WBNB: "1" },
  routing: capabilities.routing
});
const decision = await mandate.policies.evaluate({
  policyId: policy.id,
  intent: { action: "swap", tokenIn: "WBNB", tokenOut: "USDT", amount: "2", slippageBps: 30 }
});
console.log(decision);
```

Methods: `capabilities`; `sandbox.createSession/claim`;
`policies.create/get/update/revoke/evaluate`;
`intents.create/get/simulate/prepareAuthorization/submitAuthorization/execute`;
`executions.list/get/receipt`. All are backed by implemented `/v1` routes.
Policy-locked guest credentials can evaluate their session policy and complete
an external-wallet fork lifecycle, but cannot create or modify policies.
Developer credentials can create policies within their tenant. Every execution
requires the named external wallet's signature. API keys cannot sign for a wallet.

Amounts and caps are decimal strings; signed amounts and nonces are integer
strings. Policies use sold-token units, not USD. There is no daily ledger.
The server's routing mode and token/router allowlists still apply. A developer
policy can further restrict spending, but cannot expand the shared server policy.

Mutations receive a random idempotency key, or pass `{ idempotencyKey: "..." }`
to persist one in your own request journal. The SDK never retries a mutation,
including a timeout or an execute with an unknown outcome. Retrieve the intent
by its ID. Only GET retries are configurable (0–2). Long `Retry-After` delays are
returned to the caller rather than hidden by a retry loop. `MandateError` exposes
`code`, `status`, `requestId`, and `retryAfterSeconds` without including secrets.

See [the developer guide](../docs/developer/README.md) and TypeScript
[agent example](examples/agent.ts). `examples/evaluate.ts` is runnable on Node
22.18+ with native TypeScript support after building; no transaction is submitted.
`ExternalWallet` demonstrates EIP-1193 integration with an already-connected
wallet. Safe/ERC-1271, Privy, CoW, tenant limit/stop-loss orders and production
execution are not implemented. No successful order response is fabricated.

Tests: `npm test`. The optional real backend test is enabled by
`MANDATE_TEST_BASE_URL=http://localhost:8080 MANDATE_TEST_API_KEY=... npm test`.

Receipt responses preserve optional `execution.chainEvidence`: historical RPC
transaction hashes, mined/reverted/pending status, block metadata and exact gas
strings. It covers observed approvals, swap/wrap execution and cleanup. Totals
are null until every observed transaction has a mined receipt. The SDK validates
coverage, quantities and gas sums, without treating these observations as
independently verified proofs or permission to retry an UNKNOWN execution.
Unexpired developer drafts can be simulated after a backend restart; the original
persisted nonce, deadline and policy binding remain in force.
