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
policy decision. Persistent applications can use wallet ownership sign-in and self-service scoped
keys, or an operator-provisioned credential.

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
strings. Basic policies use sold-token units. SDK 0.2 adds conservative daily token budgets, oracle-valued USD inputs and output/provider restrictions.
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
wallet. Version 0.3 adds adapters for supplied EIP-1193 and authenticated
Privy-compatible providers. Safe/ERC-1271 and tenant order lifecycles are available
through the backend HTTP/MCP interfaces when enabled; SDK 0.3 has no methods for
them. Hosted Privy provisioning, a verified private-fork CoW solver and production
execution remain unavailable.

## Tenant orders with SDK 0.3

The published package stays immutable. The [typed HTTP companion](examples/orders-http.ts)
is a repository example, not an exported `Mandate.orders` API. Use the SDK for
policy access and its existing swap/wrap methods, and the companion for tenant
LIMIT/STOP_LOSS operations. Its requests have explicit persisted idempotency keys,
no retries, no automatic signing and no implicit activation. Wallet adapters in
SDK 0.3 intentionally sign SwapIntent only; collect order signatures with a
separately reviewed, connected wallet provider using the exact Permit2 payload.

The [sandbox order UI](https://demo.mandate.fund/sandbox.html) shares your imported
session's locked policy and wallet. It separates draft, signature and activation,
requires separate owner-signed active cancellation, displays the budget/receipt,
and fences attempted financial operations across reloads. Open it using a policy
playground handoff; a bare URL does not create a session.

```ts
import { orderHttp } from "./examples/orders-http.ts"; // repository example

const orders = orderHttp({ baseUrl: "https://demo.mandate.fund", apiKey });
const draft = await orders.create({
  policyId, wallet, expiresInSeconds: 1800, allowImmediateTrigger: false,
  order: { orderType: "LIMIT", tokenIn: "WBNB", tokenOut: "USDT",
    amount: "0.001", priceToken: "WBNB", direction: "rises",
    triggerChangePercent: "5", slippageBps: 100 }
}, journal.createKey);
const review = await orders.prepareAuthorization(draft.id, journal.prepareKey);
// Stop here for wallet review. Verify chain, wallet, Permit2, settlement,
// exact input/output floor, nonce, oracle, trigger and deadline before signing.
// Submit the user's signature, then obtain separate activation consent:
// await orders.submitAuthorization(draft.id, signature, journal.authorizeKey);
// await orders.activate(draft.id, journal.activateKey);
```

Run read-only inspection on Node 22.18+ after building the SDK:
`MANDATE_ORDERS_EXAMPLE_READ=1 node examples/orders-http.ts`.
Add `MANDATE_API_KEY` to list that credential's own orders. This entry point never
creates, signs, activates, cancels or funds an order. See the
[HTTP lifecycle guide](../docs/developer/TENANT_ORDERS.md) for scopes, stop-loss
directions, cancellation and uncertain settlement handling. A timeout is not
permission to use another key; retrieve status and reconcile receipts first.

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


## Developer access and disposable funding (0.2)

Version 0.2 adds the following methods:
`auth.challenge/verify/logout`, `keys.create/list/revoke`, and
`sandbox.fundingChallenge/fund/fundingStatus`. See
[onboarding](https://github.com/mayanksharma-eth/agent-wallet-bsc/blob/main/docs/developer/ONBOARDING.md).
Ownership messages require a separate explicit EOA signature. App keys cannot
manage credentials or sign financial intents. Key-creation replay returns 409
because secrets are shown only once. An unknown funding outcome is reserved;
query status and balances instead of changing keys to retry it.


### Daily budgets and route restrictions (0.2)

```ts
const extra = await mandate.policies.updateConstraints(policy.id, policy.version, {
  dailyTokenCap: { BNB: "0.015", WBNB: "0.005" },
  allowedOutputTokens: ["WBNB", "USDT"],
  allowedProtocols: ["WBNB.deposit", "PancakeSwap V2"]
});
const spending = await mandate.policies.spending(policy.id);
```

Constraint updates increment the policy version; create new intents afterward.
Basic configuration updates preserve constraints and spending. Null/omitted
allowlists permit server-configured options; [] denies all. An empty daily map
disables daily caps; with entries, absent input tokens cannot be sold.
Spending reports exact raw-unit strings for full authorized maxima. PARTIAL
consumes its full authorization and UNKNOWN keeps its hold across UTC days and
restarts. This is conservative admission accounting, not an actual-spend total.

Optional `maxTradeUSD` and `dailyLimitUSD` strings in the constraints object use
at most six fractional digits. Null disables a USD limit. `spending.usd` reports
exact micro-USD, including unvalued prior admissions that can block new daily USD
admission. `IntentResource.spendingAdmission` captures the peak reservation and
latest admitted feed/block observation. See the backend
[USD valuation guide](https://github.com/mayanksharma-eth/agent-wallet-bsc/blob/main/docs/developer/USD_VALUATION.md).


### Supplied wallet providers (0.3)

```ts
import { createEip1193Adapter, createPrivyAdapter } from "mandate-fund-sdk";
const adapter = createEip1193Adapter(provider, { origin: "https://demo.mandate.fund" });
const wallet = await adapter.getAddress();
const prepared = await guest.intents.prepareAuthorization(intent.id);
const signature = await adapter.signAuthorization(prepared.typedData);
await guest.intents.submitAuthorization(intent.id, signature);
```

For an existing authenticated Privy wallet, use
`await createPrivyAdapter(privyWallet, {origin})`. It consumes that wallet's
EIP-1193 provider; it does not provision Privy, bypass its authentication, import
keys or claim a hosted Privy integration. Ownership proof signing requires the
expected backend origin and explicit purpose (`login` or `funding`). Financial
signing accepts only the exact unexpired private-fork SwapIntent schema. The
adapter binds one account, checks chain 31337 before and after signing, and refuses
account/network changes. It never switches networks or requests direct sends.
The backend remains responsible for verifying the returned signature. See the
[typed example](examples/provider.ts). These methods are not in npm 0.1/0.2.
