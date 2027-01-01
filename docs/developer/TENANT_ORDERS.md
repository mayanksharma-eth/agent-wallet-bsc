# Tenant limit and stop-loss orders

Check `GET /v1/capabilities`: `orders.enabled` must be true. The operator enables
this fork-only API with `MANDATE_DEVELOPER_ORDERS_ENABLED=true`. The default is
false. All financial operations verify the actual RPC chain is 31337. Only
external EOAs without delegated code are supported; shared demo/solver wallets
and contract wallets are refused.

Application keys need the scopes below. Existing keys keep their original scopes;
create a new scoped key when necessary. Guest policy sessions receive order
scopes, but cannot modify their locked policy. Every mutation requires its own
`Idempotency-Key`; reuse that key and the exact body after a lost response.

| Endpoint | Scope | Behavior |
| --- | --- | --- |
| `GET /v1/orders/oracles` | `orders:read` | Exact raw TWAP prices and observation windows |
| `POST /v1/orders` | `orders:write` | Create immutable unsigned terms under an owned policy |
| `GET /v1/orders?offset=0&limit=20` | `orders:read` | Paginated own orders |
| `GET /v1/orders/{id}` | `orders:read` | State, raw terms, budget admission and captured RPC evidence |
| `POST /v1/orders/{id}/authorize` | `orders:authorize` | `{}` prepares Permit2 typed data; `{ "signature": "0x…" }` submits the external signature |
| `POST /v1/orders/{id}/activate` | `orders:execute` | `{}` admits budget and sets the exact combined Permit2 allowance |
| `POST /v1/orders/{id}/cancel` | `orders:cancel` | Discard an inactive draft, or prepare/submit active cancellation proof |
| `POST /v1/orders/{id}/reconcile` | `orders:read` + `executions:reconcile` | Read-only canonical fill/expiry reconciliation; never submits cleanup or a retry |

Example create body (token-unit amounts and prices are exact decimal strings):

```json
{
  "policyId": "your-owned-policy-id",
  "wallet": "0x1111111111111111111111111111111111111111",
  "expiresInSeconds": 1800,
  "allowImmediateTrigger": false,
  "order": {
    "orderType": "LIMIT",
    "tokenIn": "WBNB",
    "tokenOut": "USDT",
    "amount": "0.001",
    "priceToken": "WBNB",
    "direction": "rises",
    "triggerChangePercent": "5",
    "slippageBps": 100
  }
}
```

Use exactly one of `triggerPrice` or `triggerChangePercent`. `priceToken` names
which side's price is expressed in the other token; `direction` is `rises` or
`drops`. Selling an input when its price drops requires `STOP_LOSS`. Expiry is
60–2592000 seconds, shortened to a guest session's lifetime. A trigger already
met at draft time requires explicit `allowImmediateTrigger=true` consent.

The authorizing wallet reviews and signs `PermitWitnessTransferFrom` on chain
31337 with Permit2 as verifying contract. Its spender is the reported settlement;
the witness binds type, output, minimum, oracle, trigger and direction. Input,
amount, nonce and deadline are also signed. The server never creates this
signature. The published `mandate-fund-sdk@0.3.0` has no order methods; use HTTP for
orders. The [typed HTTP companion example](../../sdk/examples/orders-http.ts)
is compiled with SDK examples but is not an exported SDK method. Its runnable
entry point only inspects capabilities and lists owned records. Never bypass
the wallet's explicit review by automatically signing a prepared payload.

`DRAFT → AUTHORIZED → APPROVING → OPEN → EXECUTING → FILLED` is the successful
lifecycle. The solver checks the current policy/version, provider/output
restrictions, trigger and signed output floor. Token and oracle-reference USD
limits share the existing conservative ledger with swaps. Activation creates a
HELD reservation; verified settlement commits the authorized input maximum.
Order contract enforcement covers signed terms, while tenant policies are
application enforcement. Policy changes suspend open orders; cancel them with
the wallet to release the hold.

For an OPEN or UNKNOWN order, `POST …/cancel {}` returns a five-minute
`CancelOrder` typed payload plus `challengeId`. Sign with the named EOA and submit
`{ "challengeId": "…", "signature": "0x…" }` with a new idempotency key. A
proof is single use and bound to this order, nonce, settlement and wallet. Budget
is released only after confirmed Permit2 nonce invalidation and a checked fill
history. If a fill wins the race, the order is FILLED and budget is committed.
Inactive DRAFT/AUTHORIZED orders can be discarded with `{}` without a transaction.

On timeout or ambiguous receipts, UNKNOWN retains its reservation and observed
hashes. APPROVING, EXECUTING and CANCELLING interrupted by a process crash also
require evidence review; they are never automatically resubmitted. GET status
before acting again. A fork/configuration reset invalidates old terms and retains
uncertain holds. Confirmed cancellation/expiry discards signatures and reduces
allowance where possible; cleanup failure does not make a consumed nonce usable.
RPC evidence is historical observation, not an independent cryptographic proof.

The private keeper resets test assets periodically. Tenant MCP also exposes the
same scoped lifecycle at `/v1/mcp` when enabled; see [tenant MCP](TENANT_MCP.md).
These routes do not add mainnet execution. The existing `/api/orders` paths
continue to serve only the separate shared demo context.

## Session order UI

Open a policy handoff in `/sandbox.html`. Connect an external EOA or create a
disposable browser wallet, request test funds, and use **Your session orders**.
Choose LIMIT/STOP_LOSS, input/output, whose token price is expressed in the other
token, direction, exact price or percentage move, expiry and slippage. An already
met trigger is refused unless the explicit immediate-trigger checkbox is checked.
The backend selects a verified allowlisted TWAP pool; raw immutable terms are
shown before signing. Retrieving TWAP prices does not authorize a trigger.

Review/sign and activation are separate controls. The disposable wallet accepts
only the exact fork order/cancellation schemas, pinned Permit2 and configured
settlement; every signature requires a trusted approval click. Activation has a
separate review dialog explaining automatic fills and the budget hold. Active
cancellation requests another wallet signature, while an inactive draft can be
discarded directly. A wallet account or network change blocks signature submission.

The UI shows session order history, exact raw terms, budget admission, captured
RPC receipt evidence and read-only reconciliation. It never automatically polls,
resubmits an unknown financial operation or replaces its idempotency key. Only
operation keys are saved for activation/cancellation across reloads. The
disposable key and signatures are never put in that journal. Reload loses the
disposable wallet key; existing orders can still be inspected, but signing needs
the original wallet. A new wallet cannot cancel an active order for the old one.

Run the explicit DOM integration (trusted signature dialogs, both order types,
controlled lost activation response, real solver fill, mobile layout and reload):

```sh
MANDATE_ORDER_UI_TEST=1 MANDATE_TEST_BASE_URL=http://127.0.0.1:18085 \
  MANDATE_ORDER_UI_REPORT_DIR=/tmp/order-ui-check node web/test/order-ui.mjs
```

Run the explicit financial integration against an isolated fork backend:

```sh
MANDATE_ORDER_TEST=1 MANDATE_TEST_BASE_URL=http://127.0.0.1:18081 \
  MANDATE_ORDER_REPORT=/tmp/tenant-orders-report.json \
  node scripts/test-scoped-orders.mjs
```

Run the read-only independent RPC check while the fork evidence still exists:

```sh
node scripts/verify-order-evidence.mjs /tmp/tenant-orders-report.json
```

The financial integration uses a generated disposable wallet, real ownership funding, Permit2 witness
authorization, both order types, confirmed nonce-invalidation cancellation,
idempotent replay, actual solver settlement, isolation and the shared budget.

Final UI validation includes nine disposable-wallet tests, the standalone browser
reload/disabled/network/layout guards, 29 passing SDK tests (two optional network
tests skipped), 136 Java tests, and a real fork DOM integration. Independent RPC
reads matched cancellation calldata, consumed nonces, full-fill event amounts and
zero remaining Permit2 allowance. See order-ui-local-verification.json.
