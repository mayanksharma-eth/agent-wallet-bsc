# Architecture invariants

These must stay true after every change. Each one names where it is enforced and the test that fails if it breaks. To change one, do it on purpose and update this file in the same commit.

Java tests run with `mvn -B test`. Forge tests (`contracts/test/MandateOrders.t.sol`) need a local fork; see [README › Tests](README.md#tests).

## Wallet-wide

**W1. Fork only, as chain 31337.** Anvil runs BSC with `--chain-id 31337`. Every EIP-712 domain carries that chain id: the wallet's `SwapIntent` and Permit2's domain for orders. A signature made on the fork does not verify on BSC mainnet (chain 56). The server's key is Anvil account #0, a public test key, never a real key. A visitor may connect their own wallet: it shares its address and signs a `SwapIntent` for chain 31337, and its key never leaves it. The page asks a real wallet for nothing else: no transaction, no approval, no signature for another chain.
Enforced in `wallet.chain-id`, `docker-compose.yml`, `contracts/foundry.toml`, and in `SignatureGuard`, which rates any other chain id HIGH.
Tests: `IntentSignerTest` (cast vectors on chain 31337), `test_forkSignature_doesNotWorkOnMainnetChainId`.

**W2. Exact approvals only.** No component ever grants an unlimited approval.
- **Swaps.** Each router is approved exactly its legs' amount and revoked afterwards. A BNB wrap approves nothing: the BNB is the transaction's value.
- **Orders.** The wallet approves Permit2 exactly the sum of its open orders in each token, and resets that to 0 when none are open. The Mandate contract gets no ERC-20 allowance from the wallet. Inside a fill, the contract approves each router exactly that leg's amount.

Enforced in `WalletService`, `Orders.syncAllowances` and `MandateOrders._swap`.
Tests: the forge round trips assert a Permit2 allowance of 0 after every fill. The E2E run showed 1e18 while one 1 WBNB order was open, then 0.

**W3. Simulate before send.** `Chain.send` runs `eth_call` before it signs a transaction, with the same value attached. This covers swaps, BNB wraps, approvals, order fills and cancels.

**W4. Every signature and nonce is verified on every execution.** Swaps and BNB wraps are checked by `WalletService` (signer, then nonce burned in H2). Orders are checked by Permit2 inside `fill`, in the same call that moves the tokens: signer, unordered nonce, deadline.
Tests: `IntentSignerTest` (each field tampered), `PolicyEngineTest` (replay), `test_replayedSignature_reverts`, `test_expiredOrder_reverts`.

**W5. Refusals are human-readable.** Policy blocks, order-draft refusals and order status changes each carry a sentence saying why, such as `the trigger is already met: WBNB is 449.976 USDT now (10-min TWAP)`.

**W6. The agents draft; the user signs.** The agents' tools, all of them together, are `get_balances`, `quote_swap`, `swap`, `wrap_bnb`, `get_trades`, `check_signature`, `draft_order`, `list_orders` and `cancel_order`. Three actions are not agent tools, only a person's click on the page or a REST call (with `X-Owner-Token` when `OWNER_TOKEN` is set):
- signing a swap or BNB wrap for the demo wallet: `POST /api/intents/{id}/sign`. A draft made for a connected wallet is signed in that wallet (`eth_signTypedData_v4`), and this endpoint refuses it
- signing an order: `POST /api/orders/{id}/sign`
- cancelling a signed order: `POST /api/orders/{id}/cancel`

`swap` and `wrap_bnb` only draft: `WalletService.draftIntent` quotes and builds the `SwapIntent`, unsigned, and keeps it for 5 minutes under its random nonce. A draft is signed at most once: signing removes it. Executing a signed intent (`POST /api/intents/execute`) needs no password, since only a valid signature gets past W4. `cancel_order` only discards unsigned drafts.
Tests: `SwapDraftTest` (the tool's result carries no signature; a second sign is refused), `demo/demo.sh` step 4.

**W7. The wallet validates and never guesses.** `Orders.draft` refuses an order with a missing or unclear pair, amount, price token, direction or trigger. It also refuses one whose trigger is already met, or whose pair has no allowlisted oracle pool, and a `LIMIT` order that sells a token when its own price drops: that is a stop-loss, and needs the stop-loss's shorter average and wider slippage. The system prompt tells the agent to ask instead of filling fields in, but the refusal comes from the server, not from the prompt.

**W8. Each chat agent has only its own tools, and pasted data never reaches one that can act.** The coordinator has no wallet tools and only hands messages on. The Trader has `get_balances`, `quote_swap`, `swap`, `wrap_bnb` and `get_trades`; Orders has `get_balances`, `draft_order`, `list_orders` and `cancel_order`; Risk has `check_signature`. The lists are in `Agent`, and `ChatController.runTool` refuses any other call, whatever the model asks for.
- A message with pasted JSON goes to Risk without asking a model, and Risk always works alone.
- A message that is one plain request from start to end (`Agent.plain`) skips the coordinator to save a model call. The pasted-data check comes first, and the agent still has only its own tools.
- What was said to Risk, and its answer, are left out of what the other agents read later in the chat.

The test for pasted data is a `{` in the message. An attack pasted as plain prose still reaches the coordinator, and then the policy, the simulation and the user's own signature on swaps and orders are what limit it. MCP clients are not split up: they get all nine tools.
Tests: `ChatControllerTest` (offered tools, a call to another agent's tool, pasted data).

**W9. A swap runs only as the address that signed it.** `WalletService.execute` recovers the signer and compares it with the wallet the request names, before anything else. Only then does `Chain.as` have Anvil impersonate that address, so naming someone's address lets you read and draft, never trade. Anvil itself is never public: browser wallets reach the fork through `/rpc`, which passes a fixed list of read methods (`RpcController.READS`).
Tests: `SwapDraftTest` (the server's signature on a visitor's draft is refused, both ways).

## Limit and stop-loss orders

An order is a Permit2 `PermitWitnessTransferFrom` with an `Order` witness. The spender is the `MandateOrders` contract.

**O1. Signed fields can't change.** The permit covers `tokenIn`, `amountIn`, `nonce` and `deadline`. The witness covers `orderType`, `tokenOut`, `minAmountOut`, `oracle`, `triggerPrice` and `direction`. Changing any of them, as the agent, a solver or anyone else, makes Permit2 revert with `InvalidSigner`.
Test: `test_solverCannotSupplyAPrice` (changed trigger and minimum out).

**O2. The trigger is judged on-chain from a TWAP, never from a price someone supplies.** `fill` reads `observe()` on the signed oracle pool and compares the time-weighted price with `triggerPrice`:
- `LIMIT` uses a 30-minute window.
- `STOP_LOSS` uses a shorter window, 5 to 10 minutes. It is a constructor argument: `wallet.orders.stop-loss-twap-seconds`, default 600.

A one-block spike or flash loan barely moves the average.
Tests: `test_oneBlockSpike_doesNotTriggerStopLoss`, `test_priceNotReached_doesNotFill`, `test_fastCrash_stopLossFillsAtOrAboveItsFloor`, and the eight direction tests (both directions × LIMIT and STOP_LOSS × WBNB priced directly or inverted).

**O3. Oracle pools come from an allowlist of deep pools.** The contract's allowlist is fixed at deployment (`wallet.orders.oracle-pools`). A fill reverts on any other pool (`OracleNotAllowed`) or on a pool for another pair (`OracleWrongPair`). A draft can only pick from the same list: the deepest allowlisted pool for the pair.
Test: `test_solverCannotSupplyAPrice` (a fake pool and a thin real pool).

**O4. The minimum out is checked on what the signer actually receives.** The contract measures the signer's `tokenOut` balance before and after the swap legs, and reverts with `InsufficientOutput` if the increase is below `minAmountOut`. Router or solver output claims are never used.
Test: `test_sandwich_revertsOnMinAmountOut`.

**O5. Output goes only to the signer.** Every leg's recipient is `o.signer`. The legs add up to exactly `amountIn` (`LegsDoNotAddUp`) and use only allowlisted routers (`RouterNotAllowed`). The contract reverts if any `tokenIn` stays behind (`FundsLeftBehind`).
Tests: the round trips assert that the solver and the contract hold nothing afterwards. Also `test_solverCannotRouteElsewhere`.

**O6. Solvers are trusted with nothing.** `fill` is open to anyone. A solver supplies only the route (`legs`). It can't change the price, the trigger, the recipient or the minimum, so the worst it can do is not fill. The in-process solver (`OrderSolver`) uses its own key (Anvil #1), which pays gas and holds no user funds.

**O7. A cancel takes effect on-chain.** Cancelling a signed order sends Permit2 `invalidateUnorderedNonces` from the wallet, so the signature can never be used again. Marking it cancelled in the database is not enough.
Test: `test_cancelledOrder_cannotFill`.

**O8. Order status follows the chain.** The indexer (`Orders.index`) derives each status from chain data:
- `FILLED` comes only from a `Filled` event for the signer and nonce.
- A used nonce with no `Filled` event means `CANCELLED`.
- `EXPIRED` is judged by block time, which is what Permit2 checks, not the server clock.
- `TRIGGERED` means the contract's own `triggered()` view returned true.

Statuses run `DRAFT → OPEN → TRIGGERED → FILLED | CANCELLED | EXPIRED`.

**O9. Fills are sent through a configurable settlement RPC.** `wallet.orders.settlement-rpc-url` (`SETTLEMENT_RPC_URL`) sends fill transactions, so on a real chain they can go to a private relay instead of the public mempool. Reads stay on `RPC_URL`. On the fork both point at Anvil.

## Fork-specific behavior

- **EIP-7702 delegations.** On BSC mainnet, Anvil accounts #0–#2 carry 7702 delegation code (`0xef0100…`). Permit2 checks a signer that has code with ERC-1271 instead of `ecrecover`, so orders from the wallet would fail. On the fork only, the app clears that code from the wallet with `anvil_setCode`, and only when it is a 7702 delegation.
- **Deployment.** The app deploys `MandateOrders` with CREATE2 (the Arachnid deployer, salt 0). The address follows from the bundled bytecode and the config. After a re-fork it redeploys at the same address, so signed orders stay valid. If the routers, oracle pools or stop-loss window change, the address changes, and orders signed for the old one can't be filled by the app.

## Follow-ups: known breaks

**F1. Shared-demo swaps and legacy orders use the server-held key on the user's click.** The click is guarded by `OWNER_TOKEN` on the public demo. Developer swaps and tenant orders require signatures produced by the named external wallet; their handlers never use the shared demo signing methods.

## Developer infrastructure

**D1. Guest onboarding never touches the shared wallet.** Sandbox policies live
under unique tenants; one-use five-minute references redeem into one-hour
policy-locked credentials. Guests may create/simulate intents and submit their
external wallet signature before one-time fork execution. They cannot modify
policies, sign with a server key, fund wallets, or use the shared demo wallet.
Expired sessions and their policy records are removed.
Test: `DeveloperApiTest.handoffsAreOpaqueSingleUseExpiringAndPolicyLocked`.

**D2. Application credentials cannot authorize wallet spending.** Developer
intents require an external wallet, reject the shared demo wallet, and require
that wallet's EIP-712 signature. Credentials are stored only as configured
SHA-256 digests. Test: `DeveloperApiTest.externalWalletLifecycleEnforcesBindingAndExecutesOnce`;
actual fork test: `sdk/test/fork.test.mjs`.

**D3. Developer intents stay bound at the original execution checkpoint.** The
persistent nonce record fixes tenant, wallet, exact SwapIntent and policy
version. WalletService checks it on every entry path, applies both the server
and tenant policies, and refuses revoked/stale policies. Legacy REST/MCP cannot
skip these checks for a registered developer nonce. This is application
admission, not an on-chain restriction on unrelated wallet software.
Tests: `DeveloperApiTest.freshQuotePolicyCannotBeWeakenedByTheLegacyEntryPoint`,
`policyChangesAfterSignatureBlockExecutionAndUnknownSettlementCannotRetry`.

**D4. Ambiguous execution is never retried automatically.** A persistent atomic
AUTHORIZED→EXECUTING transition admits one winner. UNKNOWN/EXECUTING stay closed
to repeat execution; idempotency reservations survive restart. SDK mutations have
no automatic retries. Tests: `DeveloperApiTest.concurrentExecutionsHaveOneDurableWinnerAndEncodedPathsCannotSkipAuthentication`,
`idempotencyIsPersistentAndRejectsChangedBodies`; `sdk/test/client.test.mjs`.

**D5. Developer records never appear in shared-demo history.** Tenant-qualified
reads protect policies, intents and receipts. Store.trades excludes registered
developer nonces on legacy REST/MCP paths. Test:
`DeveloperApiTest.externalWalletLifecycleEnforcesBindingAndExecutesOnce`.

**D6. Developer simulation uses tenant-owned durable drafts.** The legacy
simulation method refuses registered developer IDs. The internal v1 method reads
the persisted draft, checks tenant, deadline, policy version/revocation and
DRAFT/AUTHORIZED state before RPC access; restarting never changes its nonce or
signed terms. Tests: `DeveloperApiTest.developerSimulationIsTenantScopedAndCannotUseTheLegacyEndpoint`,
`persistedDraftsCanBeSimulatedAfterRestartWithoutRequotingOrResigning`,
`revokedExpiredAndAdmittedDraftsCannotBeSimulatedAfterRestart`.

**D7. Evidence never changes financial authority or invents settlement.** A
thread-scoped observer records only RPC transaction hashes and mined receipt
metadata for its own execution. It journals pending hashes while EXECUTING,
preserves UNKNOWN on failure and emits a total only for fully observed mined
receipts. Observer failures cannot interrupt settlement or cleanup. Receipt
reads use persisted data, with no extra RPC calls or automatic resubmission.
Tests: `ExecutionEvidenceTest`,
`DeveloperApiTest.rpcEvidenceIsJournaledDuringExecutionAndPersistsInTenantReceipts`,
`aTimedOutSendRetainsItsHashWithoutInventingSettlementOrRetrying`; SDK receipt
validation and live-fork tests.


## Tenant order invariants

- Scoped orders use a permanent `execution_context=developer` marker and tenant
  joins. Legacy list/read/sign/cancel/indexer/solver paths exclude those rows.
  The shared demo and solver accounts cannot be used as tenant signers.
- Only the external EOA signs the immutable Permit2 order witness. Activation
  reserves the policy/version's token and USD input before setting the exact
  combined allowance. Current policy, provider/output restrictions and fresh USD
  admission are checked again before the one-time solver transition.
- Active cancellation requires a fresh, single-use wallet proof. Confirmed nonce
  invalidation and matching fill-history inspection precede reservation release;
  a winning fill commits its input instead. Expiry of an active order requires
  block time past its signed deadline on the same fork, not just the server clock.
- Pending transaction observations persist by activation/fill/cancellation/cleanup
  phase. UNKNOWN and interrupted operations retain holds and cannot automatically
  resubmit. A fork reset retains the old hold for evidence review.
- Oracle discovery reports unavailable pools individually with no usable price
  fields; it never invents or substitutes a TWAP. Drafts still bind one exact
  allowlisted oracle and the contract checks it at fill time.

Tests: `DeveloperOrdersTest`, `ExternalOrderDraftTest`, existing contract tests,
and the explicit real-fork `scripts/test-scoped-orders.mjs` integration.

## Developer ownership and disposable-fork onboarding

- EOA ownership proofs are origin/chain/purpose/subject bound, expiring and
  atomically single-use. Login is application authentication, not financial
  authorization. Every swap/wrap still needs its exact EIP-712 signature.
- Self-service application keys are scoped, hashed at rest and expire; secrets
  appear once and never enter idempotency responses. App keys cannot receive
  keys:manage. Listings and revocations are tenant-qualified and paginated.
- Funding reserves admission durably before side effects, checks actual chain
  31337/fork/token deployment, and uses a new faucet account rather than the
  visitor, shared demo or solver account. It sends positive top-ups without
  overwriting visitor balances and verifies delivered WBNB before success.
- Funding uncertainty remains reserved, and fork-reset detection requires a new
  session. No mutation is automatically retried after an uncertain outcome.
- The optional browser wallet generates a disposable test key in page memory,
  never imports/exports it or sends it to the backend, and requires a real review
  click for each signature. Its provider refuses other chains, arbitrary-message
  signing and direct transaction sends. Reloading loses this disposable key.
