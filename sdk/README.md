# Mandate TypeScript SDK

TypeScript client for Mandate's public fork sandbox API. Node 20+ or a modern
browser with `fetch`. ESM, strict types and runtime response validation; no runtime
dependencies. Sandbox execution is restricted to chain 31337.

```sh
npm install mandate-fund-sdk
```

To build and test from source:

```sh
git clone https://github.com/mayanksharma-eth/agent-wallet-bsc.git
cd agent-wallet-bsc/sdk
npm ci
npm test
npm run test:package
# From your application: npm install /absolute/path/to/agent-wallet-bsc/sdk
```

## First policy decision, without an application API key

```ts
import { Mandate } from "mandate-fund-sdk";

const anonymous = new Mandate({ environment: "sandbox" });
const capabilities = await anonymous.capabilities();
const handoff = await anonymous.sandbox.createSession({
  maxSlippageBps: 30,
  perTradeCap: { WBNB: "1" },
  routing: capabilities.routing
});
const reference = new URLSearchParams(new URL(handoff.redirectUrl).hash.slice(1))
  .get("session");
if (!reference) throw new Error("The sandbox handoff is missing");
const claimed = await anonymous.sandbox.claim(reference);
const mandate = new Mandate({ environment: "sandbox", apiKey: claimed.token });
const decision = await mandate.policies.evaluate({
  policyId: claimed.session.policyId,
  intent: { action: "swap", tokenIn: "WBNB", tokenOut: "USDT", amount: "2", slippageBps: 30 }
});
console.log(decision.allowed, decision.reasons); // Actual backend rejection.
```

Guest policies are locked for the one-hour session. Never log the guest token,
reference or signatures. No wallet, signature or transaction is needed for this
policy decision. Persistent applications require an operator-provisioned scoped
credential; there is no automatic developer-key issuance.

## Persistent application credentials

```ts
import { Mandate } from "mandate-fund-sdk";

const mandate = new Mandate({
  environment: "sandbox",
  baseUrl: "https://demo.mandate.fund",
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

See [the developer guide](https://github.com/mayanksharma-eth/agent-wallet-bsc/blob/main/docs/developer/README.md) and TypeScript
[agent example](https://github.com/mayanksharma-eth/agent-wallet-bsc/blob/main/sdk/examples/agent.ts). The source
[`examples/evaluate.ts`](https://github.com/mayanksharma-eth/agent-wallet-bsc/blob/main/sdk/examples/evaluate.ts) is runnable on Node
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


## Package and release checks

`npm run test:package` builds and packs the distribution, checks its file allowlist
and license, installs the tarball in a separate temporary consumer, verifies ESM
imports and the public TypeScript declarations, and tests an actual client request
through an injected transport. Set `MANDATE_PACK_TEST_LIVE=1` to additionally test
a guest policy decision against the deployed HTTPS API; no signing or execution
is performed by that check. `prepack` always builds the distribution.


## Source 0.2 preview: developer access and disposable funding

The following additions are in source 0.2, separate from npm 0.1.0:
`auth.challenge/verify/logout`, `keys.create/list/revoke`, and
`sandbox.fundingChallenge/fund/fundingStatus`. See
[onboarding](https://github.com/mayanksharma-eth/agent-wallet-bsc/blob/main/docs/developer/ONBOARDING.md).
Ownership messages require a separate explicit EOA signature. App keys cannot
manage credentials or sign financial intents. Key-creation replay returns 409
because secrets are shown only once. An unknown funding outcome is reserved;
query status and balances instead of changing keys to retry it.
