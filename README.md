# Agent Wallet (BSC)

Developer infrastructure: [API, SDK and isolated sandbox onboarding guide](docs/developer/README.md).

The demo homepage now starts isolated policy and order sessions directly. The
original shared-wallet chat/trading interface is preserved at `/trading.html`.
Open [demo.mandate.fund](https://demo.mandate.fund/) to use the new entry flow.

Intent-based, policy-guarded swaps, limit orders and stop-losses for AI agents on BNB Smart Chain.
Java 21 · Spring Boot 3.4 · web3j · Spring AI MCP · PancakeSwap + Uniswap (V2/V3)

## Why this exists

An LLM that can call `swap` can also be talked into a bad trade, an unlimited approval, or a drainer's Permit2 signature.
This service sits between the agent and the chain. The agent only drafts an EIP-712 intent, you sign it, and the wallet executes only what the signature, the nonce, the policy and an on-chain simulation all allow.
It exposes the same guarded path over REST and as MCP tools, so Claude or any other MCP client can trade without raw transaction power.

## Architecture

<img width="1760" height="1236" alt="Architecture: the chat page reaches a coordinator, which hands each message to the Trader, Orders or Risk agent; pasted JSON goes straight to Risk. The agents and MCP clients call WalletTools, scripts call WalletController, and both lead to WalletService, Orders and SignatureGuard, then the BSC fork." src="docs/architecture.png" />

```
   MCP client (Claude Desktop / Code, any other)           scripts, curl, chat page
                │ MCP over SSE  /sse                             │ REST  /api
                ▼                                                ▼
 ┌──────────────────────────────── Agent Wallet (Spring Boot) ────────────────────────────────┐
 │  Chat agents: Coordinator ─► Trader · Orders · Risk (pasted JSON goes straight to Risk)    │
 │              ▼ each agent only its own tools                                               │
 │  WalletTools (9 @Tool methods)                      WalletController                       │
 │              └──────────────────────┬──────────────────────┘                               │
 │                               WalletService                                                │
 │  draft    quote every pool ─► solvers bid ─► SwapIntent{tokenIn, tokenOut, amountIn,       │
 │  (agent)  minAmountOut, nonce, deadline, allowPartialFill}, unsigned                       │
 │  sign     the user's click ─► IntentSigner (EIP-712)                                       │
 │  execute  ① recover signer == wallet   ② re-bid + PolicyEngine   ③ burn nonce (H2 PK)      │
 │           ④ approve each router exactly its legs   ⑤ eth_call every leg   ⑥ send legs      │
 │                                                                                            │
 │  Solver           single pool · per-DEX split · cross-DEX split; best bid after leg cost   │
 │  SignatureGuard   risk-scores EIP-712 payloads before the agent signs them                 │
 │  TransferIndexer  ERC-20 Transfer logs ─► H2 (MERGE INTO … KEY), polled every 3s           │
 │                                                                                            │
 │  Orders           draft (agent) ─► user signs Permit2 + Order witness ─► status            │
 │  OrderSolver      own key; bids, then fill() via SETTLEMENT_RPC_URL once TWAP is met       │
 └──────────────────────────────────────────┬─────────────────────────────────────────────────┘
                                            │ web3j JSON-RPC
                                            ▼
      BSC fork as chain 31337 (Anvil): PancakeSwap V2 + V3 · Uniswap V2 + V3 · Permit2
      MandateOrders (contracts/src): Permit2 pull ─► TWAP trigger ─► legs ─► signer's balance ≥ min
```

| File | Role |
|---|---|
| [`IntentSigner`](src/main/java/com/agentwallet/IntentSigner.java) | EIP-712 digest, sign, recover |
| [`PolicyEngine`](src/main/java/com/agentwallet/PolicyEngine.java) | Pure checks that return human-readable reasons |
| [`WalletService`](src/main/java/com/agentwallet/WalletService.java) | Quote, draft, sign (on the user's click) and the execute pipeline |
| [`Dexes`](src/main/java/com/agentwallet/Dexes.java) | Every configured DEX: V2 `getAmountsOut`, QuoterV2 per V3 fee tier, two-hop routes through WBNB or USDT, and swap calldata for three router types |
| [`Solver`](src/main/java/com/agentwallet/Solver.java) | Turns pool quotes into a plan: one pool, a greedy split or a solver competition, and partial fills at a limit price |
| [`Chain`](src/main/java/com/agentwallet/Chain.java) | `eth_call`, and simulate-then-send |
| [`SignatureGuard`](src/main/java/com/agentwallet/SignatureGuard.java) | Permit / Permit2 / unknown typed-data risk |
| [`TransferIndexer`](src/main/java/com/agentwallet/TransferIndexer.java) | Transfer log poller |
| [`WalletTools`](src/main/java/com/agentwallet/WalletTools.java) | MCP tools |
| [`ChatController`](src/main/java/com/agentwallet/ChatController.java) and [`index.html`](src/main/resources/static/index.html) | Chat demo: a coordinator and three specialist agents on Gemini calling the same tools, drawn live |
| [`Agent`](src/main/java/com/agentwallet/Agent.java) | The chat's agents: each one's tools and instructions, and which messages skip the coordinator |
| [`Orders`](src/main/java/com/agentwallet/Orders.java) and [`Order`](src/main/java/com/agentwallet/Order.java) | Limit and stop-loss orders: draft, sign (on the user's click), cancel, index status, exact Permit2 allowances |
| [`OrderSolver`](src/main/java/com/agentwallet/OrderSolver.java) | Watches open orders, lets the solvers bid, sends `fill` through the settlement RPC |
| [`MandateOrders.sol`](contracts/src/MandateOrders.sol) | The settlement contract: Permit2 witness transfer, TWAP trigger, allowlisted oracle pools and routers, balance-delta minimum |
| [`Progress`](src/main/java/com/agentwallet/Progress.java) | Reports each wallet stage to a chat turn as it happens; does nothing for REST and MCP |
| [`Mirror`](src/main/java/com/agentwallet/Mirror.java) | Loads any address's balances into the demo wallet, on the fork only (owner only) |

## How the wallet guard works

The agent never gets a raw "send transaction" tool, nor one that signs. It can read balances and quotes and draft a swap; you sign it, and the wallet decides whether the swap happens. There are two guards: every swap goes through a fixed chain of checks, and SignatureGuard scores any other typed data the agent is asked to sign.

### 1. Swaps: the agent drafts an intent, you sign it, the wallet executes it

**Draft** (the `swap` tool, or `POST /api/intents`). The wallet quotes every pool it knows and lets the solvers bid (see [Routing](#2-routing-every-pool-solver-bids-splits-and-partial-fills)). It builds a `SwapIntent` with `minAmountOut` set to the winning plan's output minus the requested slippage, or to the agent's own limit. The intent also gets a random 64-bit nonce, a deadline 5 minutes ahead and `allowPartialFill`. It is not signed: the draft goes back to the agent, and to the page as a card, and the wallet keeps it under its nonce until the deadline.

**Sign** (the **Sign swap** button, or `POST /api/intents/{id}/sign` with `X-Owner-Token` when `OWNER_TOKEN` is set). No agent tool can do this. The wallet signs the draft exactly as it was shown, as EIP-712 typed data (domain `AgentWallet`, version `1`, chain 31337), and forgets it, so a draft is signed at most once.

**Execute** (the page, right after you sign, or `POST /api/intents/execute`). The signature is checked first, and a bad signature stops the trade there. Any change to a signed field changes the EIP-712 digest, so the signature recovers a different address:

```
sign:    digest(tokenIn, tokenOut, 1 WBNB,   minOut, nonce, deadline, allowPartialFill) → signature
execute: digest(tokenIn, tokenOut, 1.5 WBNB, minOut, nonce, deadline, allowPartialFill) + same signature
         → recovers 0x67b5…, not the wallet → BLOCKED
```

The solvers then bid again on fresh quotes, and the policy checks all run. Every reason that applies is reported, not just the first. Every attempt is written to the `trades` table, blocked ones included.

| Check | Blocked with (verbatim) |
|---|---|
| EIP-712 signature recovers the wallet | `signature does not match this intent: recovered 0x…, expected 0x… (a field was changed after signing, or another key signed it)` |
| Nonce not used before | `nonce 1104… was already used (replay)` |
| Both tokens on the allowlist | `tokenIn 0x… is not on the token allowlist` |
| Per-trade cap, in tokenIn units (BNB for a wrap) | `amountIn 5 WBNB exceeds the per-trade cap of 2 WBNB` |
| `minAmountOut` within max slippage of a fresh quote | `minAmountOut allows 5.00% slippage below the current quote; policy max is 1.00%` |
| Deadline not passed | `intent expired 60s ago` (also passed to the router, which enforces it on-chain) |
| The best fill reaches `minAmountOut`, unless `allowPartialFill` | `the best fill now pays 22091.365577487914679525 USDT, below minAmountOut 22120 USDT; with allowPartialFill only the parts that meet that price would fill` |

Once those pass:

- **The nonce is burned first.** It's an insert into a primary-keyed table, so a concurrent replay fails.
- **Each approval is exact.** Each router is approved for exactly the sum of its legs, never more. Any allowance a dropped or failed leg leaves behind is reset to 0.
- **Every leg's exact calldata is simulated** with `eth_call` before any leg is sent, and again just before its own transaction is signed. If a simulation reverts and the intent is all or nothing, nothing is broadcast and the trade is recorded as `FAILED` with the revert reason. With `allowPartialFill`, that leg is dropped and the others go ahead.
- **The signed values go on-chain.** The signed `deadline` goes to every leg's router. Each leg gets its own on-chain `amountOutMinimum`: its share of `minAmountOut` by quote for a full fill, or the limit price times its amount for a partial fill. So the routers themselves revert if the price moves past them between simulation and inclusion.
- **The result comes from the chain.** `realizedOut` is the sum of the `Transfer` logs in the legs' receipts, not the quote.

**Wrapping BNB** (the `wrap_bnb` tool, or `POST /api/intents` with `tokenIn` `BNB` and `tokenOut` `WBNB`). Native BNB goes through the same intent, drafted by the agent and signed by you. Its `tokenIn` is the placeholder address `0xEeeeeEeeeEeEeeEeEeEeeEEEeeeeEeeeeeeeEEeE`, and `minAmountOut` equals the amount, because a wrap pays exactly 1 WBNB per BNB. Execution checks the signature and the nonce as for a swap, then the BNB per-trade cap (`BNB` in `wallet.policy.per-trade-cap`, editable in the Policy panel as "Max BNB wrapped per trade") and the deadline. It burns the nonce, simulates `WBNB.deposit()` with the BNB attached, and sends it. There's no quote, no solver and no approval, since the BNB travels as the transaction's value. `realizedOut` comes from the receipt's WBNB `Deposit` event. BNB can only be wrapped: any other `tokenOut` is refused (`native BNB can only be wrapped into WBNB`), and to sell BNB the agent drafts a wrap and then a swap of the WBNB, and you sign the wrap first.

### 2. Routing: every pool, solver bids, splits and partial fills

The wallet routes through the four DEXes in `wallet.dexes` in [`application.yml`](src/main/resources/application.yml): PancakeSwap V3 and V2, and Uniswap V3 and V2. That is 10 pools per pair: each V2 pair and each V3 fee tier. Every pool is quoted on-chain with `eth_call`, and its router is the only contract the wallet approves or calls for it.

**Two-hop routes.** A pair with a thin or missing pool can still go through a hub. For each DEX and each hub (WBNB and USDT, unless one of them is a side of the trade), the wallet adds one route tokenIn → hub → tokenOut: the fee tier that pays most for the first hop, then the one that pays most for what it delivers. Both hops are one call to that DEX's own router: `swapExactTokensForTokens` along a three-token path on V2, `exactInput` with a packed path on V3. So a hop route is one leg, with one exact approval, like a single pool, and the solvers below weigh it against the direct pools. Its quote is the two pool quotes chained, which is exactly what the router pays. On the fork, 100 USDC → CAKE quoted 71.337 CAKE through PancakeSwap V3 via WBNB against 70.91 for the best direct pool, and received 71.337 to the wei.

Solvers turn those quotes into a plan:

| Solver | Plan |
|---|---|
| Single pool | The one route (a pool or a two-hop path) that pays most for the whole amount |
| PancakeSwap only, Uniswap only | The best split across that DEX's own pools |
| Cross-DEX split | The best split across all pools |

A split hands the amount out in 10 equal parts, each to the pool whose next part pays most. AMM output is concave in the input, so at that granularity the greedy split is the best one. Each leg after the first is one more approval and swap transaction, so a split has to pay 3 bps more per extra leg to win.

The owner picks the routing mode in the Policy panel (`routing` in the policy):

| Routing | Who bids |
|---|---|
| `best` | Single pool |
| `split` | Single pool and the cross-DEX split |
| `competition` (default) | Every solver above. The chat page shows each bid |

The bid that fills the most wins, then the one that pays the most after leg costs. On the fork, 1 WBNB → USDT stays in one pool. A 250 WBNB swap split four ways (Uniswap V3 0.05% 50%, PancakeSwap V3 0.01% 30%, PancakeSwap V2 10%, PancakeSwap V3 0.05% 10%) and received 110,255.50 USDT, matching its quote to the wei. At 100 WBNB, the cross-DEX split quoted 44,251.05 USDT against 44,216.79 for the best single pool.

**Partial fills.** `allowPartialFill` is a signed field of the intent. With it, `minAmountOut / amountIn` is a limit price. If the whole amount can't reach `minAmountOut`, the solvers bid again for only the parts that pay at least that price, and the rest stays in the wallet. The trade is then `PARTIAL`, for example `partial fill: 20 of 50 WBNB filled at or above 442 USDT per WBNB; the rest stays in the wallet`. Without it, the intent is all or nothing, and a fill that can't reach `minAmountOut` is blocked before anything is sent. Its nonce isn't burned, so the same intent can run later if the price comes back.

### 3. SignatureGuard: typed data the agent is asked to sign

Most wallet drainers need a single Permit or Permit2 signature: it grants spending rights, and there is no on-chain approval for anyone to review. `check_signature` (or `POST /api/signatures/check`) reads the EIP-712 typed data, walks nested fields and arrays (for `PermitBatch`), and returns a risk with its reasons:

| Risk | When |
|---|---|
| HIGH | The domain `chainId` is not the wallet's chain (31337), an `amount` or `value` is unlimited (≥ 2¹⁶⁰ − 1), the `spender` is not one of the wallet's DEX routers, or the payload cannot be parsed |
| MEDIUM | Any Permit or Permit2 message, an `expiration`, `deadline` or `sigDeadline` more than 30 days away, or typed data it does not recognise |
| LOW | The wallet's own `SwapIntent` |

The guard is advisory. The service has no tool that signs arbitrary typed data, so an agent cannot sign a Permit2 through it at all. The check is for requests the agent receives somewhere else, before it signs them.

### 4. Limit and stop-loss orders

An order sells `amountIn` of one token for another when a price is reached. The order may wait days, and the wallet is not involved when it fills. So the checks that `WalletService` makes for a swap are made by a contract, [`MandateOrders`](contracts/src/MandateOrders.sol), on every fill. [ARCHITECTURE_INVARIANTS.md](ARCHITECTURE_INVARIANTS.md) lists each one with its test.

**Draft (agent).** The agent calls `draft_order` with only what the user said: type, pair, amount (or a share of the balance), which token's price, `rises` or `drops`, and a trigger price or percent move. If any of these is missing or unclear, the agent asks the user. If a draft is invalid, the wallet refuses it with a reason, for example when the trigger is already met, the pair has no allowlisted oracle pool, or the amount is over the per-trade cap. Nothing is signed at this point. The page shows the draft as a card, with what the user asked for next to what will be signed:

```
Order      Stop-loss: sell 1 WBNB for USDT if WBNB drops to 440.977 USDT
Signed as  fill when the 10-min TWAP of USDT per WBNB is at or below 440.977 (direction BELOW, triggerPrice 440976611126454335854)
Min out    418.927780570131619061 USDT (5% under the trigger price)
Expires    2026-12-26T17:44:17Z
Price now  WBNB is 449.976 USDT (10-min TWAP)
Oracle     0x6fe9E9de56356F7eDBfcBB29FAB7cd69471a4869 (10-min TWAP)
```

The signed price is always `tokenOut` per `tokenIn`. So "buy WBNB with USDT if WBNB drops to 500" is signed as "fill when WBNB per USDT is at or above 0.002". The `Order` line translates it back.

**Sign (user).** The user presses **Sign order**, or calls `POST /api/orders/{id}/sign`. No agent tool can do this. The wallet signs a Permit2 `PermitWitnessTransferFrom`: the permit covers token, amount, nonce and deadline, the `Order` witness covers the rest, and the spender is `MandateOrders`. The wallet's Permit2 allowance is then set to exactly what its open orders can pull.

**Trigger.** `LIMIT` orders use a 30-minute TWAP from the oracle pool. `STOP_LOSS` orders use a shorter one (`wallet.orders.stop-loss-twap-seconds`, 5 to 10 minutes, default 10), so they react to a crash within minutes, while a one-block spike still can't fire them. Stop-losses also get their own slippage: the default is `stop-loss-slippage-bps` (3%), the user can set up to `max-stop-loss-slippage-bps` (10%), and the card shows it before signing. Limit orders default to the policy's max slippage. Oracle pools come from `wallet.orders.oracle-pools`, a list of deep V3 pools that is fixed in the contract at deployment.

**Fill (solver).** [`OrderSolver`](src/main/java/com/agentwallet/OrderSolver.java) runs in the app with its own key. Every 5 s it checks each open order's trigger with the contract's own `triggered()` view and lets the solvers compete across every pool. It then sends `fill(order, signature, legs)` through `wallet.orders.settlement-rpc-url`, so a real deployment can use a private relay. In one call the contract:
1. checks the TWAP trigger;
2. pulls `amountIn` through Permit2, which checks the signature, the nonce and the deadline;
3. swaps each leg on an allowlisted router, paying the signer directly;
4. reverts unless the signer's own balance went up by at least `minAmountOut`.

The solver supplies only the route.

**Cancel (user).** A draft is just discarded. A signed order is cancelled on-chain with Permit2's `invalidateUnorderedNonces`, through the **Cancel order** button or `POST /api/orders/{id}/cancel`. The agent's `cancel_order` tool discards drafts, and for a signed order it asks the user to press the button.

**Status.** The indexer moves each order through `DRAFT → OPEN → TRIGGERED → FILLED | CANCELLED | EXPIRED` based on chain data: `Filled` events, the Permit2 nonce bitmap, block time and the trigger.

On the local fork, a 1 WBNB stop-loss with a 2% trigger and 5% slippage was signed, leaving a Permit2 allowance of exactly 1e18. WBNB was then pushed 4% down in the Uniswap oracle pool, and ten minutes of fork time were added. The solver filled the order through the PancakeSwap V3 0.01% pool, which the crash had not touched: **450.998 USDT** against a signed minimum of 418.928. Afterwards the Permit2 allowance was 0, and the contract and solver held no tokens. A limit order was then signed and cancelled, which left the allowance at 0 again. A 1-hour order turned `EXPIRED` once fork time passed its deadline.

## Quickstart

Prerequisites: Java 21, Maven, [Foundry](https://getfoundry.sh) (`anvil`, `cast`) and `jq`.

```bash
# 1. Fork BSC mainnet locally, as chain 31337 so no signature made on the fork is valid on mainnet (chain 56)
anvil --fork-url https://bsc-rpc.publicnode.com --chain-id 31337

# 2. Build and run (binds to 127.0.0.1:8080)
mvn -B package
java -jar target/agent-wallet-bsc-0.1.0.jar

# 3. Run the demo (fails loudly if any step does not produce the expected result)
./demo/demo.sh
```

The fork RPC has to serve recent state. `https://bsc-dataseed.bnbchain.org` answered every call with `missing trie node`. `bsc-rpc.publicnode.com` keeps about 5,000 blocks of state, roughly an hour at BSC's 0.75 s block time, so restart Anvil after that. The wallet key is Anvil account #0, a publicly known test key.

## Demo

This is real output of `./demo/demo.sh` against an Anvil fork of BSC mainnet on 2026-12-19 (the swap landed in block 140,146,482). It was recorded before the fork moved to chain id 31337, so step 1 still shows `"chainId": 56`. The wallet already held WBNB and USDT from earlier test swaps on that fork, so step 2's balances don't start at zero.

| Step | Result |
|---|---|
| 3. Quote 1 WBNB → USDT | 10 pools. Best: Uniswap V3 0.01% **442.81**, then Uniswap V3 0.05% 442.02, PancakeSwap V3 0.01% 441.93 and PancakeSwap V2 441.83. Thin pools pay far less (Uniswap V2 231.14, PancakeSwap V3 1% 80.44) |
| 6. Execute the signed intent | **FILLED** via Uniswap V3 0.01% (at 1 WBNB a split doesn't pay for its extra leg): quotedOut `442.806250021951879881`, realizedOut `442.806250021951879881` |
| 7. Replay the same intent | **BLOCKED**: `nonce 9767438819637117448 was already used (replay)` |
| 8. Sign and execute 5 WBNB | **BLOCKED**: `amountIn 5 WBNB exceeds the per-trade cap of 2 WBNB` |
| 9. Change amountIn after signing | **BLOCKED**: `signature does not match this intent: recovered 0x67b5…4593, expected 0xf39F…2266` |
| 10. Permit2 drainer payload | **HIGH**: unlimited amount, spender not one of the wallet's DEX routers, never expires |
| 11. `/api/wallet/transfers` | Both legs of the swap indexed after 3 s |

Step 13, added on 2026-12-22, loads the public Binance address `0xF977…aceC` into the wallet (see **Load an address** under [Chat demo](#chat-demo)) and checks each token and the BNB against that address with `cast`. That day the wallet then held its 200,000,317.34 USDT, 60,000,000 CAKE, 55,746.18 BUSD and 9,003,365.83 BNB. After loading another Binance address, a 1 USDT → WBNB swap from its balance was FILLED.

On-chain, the wallet sent exactly two transactions for the swap. `realizedOut` comes from the swap receipt's `Transfer` logs:

```
block 140146481  WBNB.approve(0xB971eF87…85d2 SwapRouter02, 1000000000000000000)   # exactly 1 WBNB
block 140146482  SwapRouter02.multicall(deadline, [exactInputSingle(...)])  selector 0x5ae401dc
allowance(wallet, SwapRouter02) afterwards: 0
```

<details>
<summary>Full demo output</summary>

```

== 1. Agent wallet and policy
{
  "policy": {
    "maxSlippageBps": 100,
    "perTradeCap": {
      "WBNB": 2,
      "USDT": 1000,
      "USDC": 1000,
      "BUSD": 1000,
      "CAKE": 500
    },
    "routing": "competition"
  },
  "chainId": 56,
  "address": "0xf39Fd6e51aad88F6F4ce6aB8827279cffFb92266"
}

== 2. Fund the fork: wrap 3 BNB into WBNB (cast, Anvil account #0)
{
  "BNB": "9796.998546279",
  "WBNB": "83",
  "USDT": "53092.196148622870707273",
  "USDC": "0",
  "BUSD": "0",
  "CAKE": "0"
}

== 3. Quote 1 WBNB -> USDT across every PancakeSwap and Uniswap pool (V2 and each V3 fee tier)
{
  "tokenIn": "WBNB",
  "tokenOut": "USDT",
  "amountIn": "1",
  "routing": "competition",
  "bestRoute": "Uniswap V3 0.01%",
  "amountOut": "442.806250021951879881",
  "routes": {
    "PancakeSwap V3 0.01%": "441.932199575014237103",
    "PancakeSwap V3 0.05%": "441.752720327317773218",
    "PancakeSwap V3 0.25%": "441.081303488182110716",
    "PancakeSwap V3 1.0%": "80.436062492885094974",
    "PancakeSwap V2": "441.832073223213026758",
    "Uniswap V3 0.01%": "442.806250021951879881",
    "Uniswap V3 0.05%": "442.024577227138837463",
    "Uniswap V3 0.3%": "422.847381123932338181",
    "Uniswap V3 1.0%": "431.962023441189672154",
    "Uniswap V2": "231.139873679811541611"
  }
}

== 4. Agent drafts a SwapIntent: 1 WBNB -> USDT, 0.5% max slippage. The user signs it (EIP-712)
{
  "id": "9767438819637117448",
  "tokenIn": "WBNB",
  "tokenOut": "USDT",
  "amountIn": "1",
  "minOut": "440.592218771842120481 USDT",
  "quotedOut": "442.806250021951879881 USDT",
  "route": "Uniswap V3 0.01%",
  "slippage": "0.5%",
  "partial": false,
  "deadline": 1797634895,
  "domain": "AgentWallet · v1 · chainId 31337",
  "intent": { … the same SwapIntent as below … }
}
✓ the draft carries no signature
{
  "intent": {
    "tokenIn": "0xbb4CdB9CBd36B01bD1cBaEBF2De08d9173bc095c",
    "tokenOut": "0x55d398326f99059fF775485246999027B3197955",
    "amountIn": "1000000000000000000",
    "minAmountOut": "440592218771842120481",
    "nonce": "9767438819637117448",
    "deadline": 1797634895,
    "allowPartialFill": false
  },
  "signature": "0x95fb3a7159904ad19cd95de706b973f15e994d2090a74073244264fefaa5df4e5a1cdf16f6fc818377fe1739735a919b53d190e0e203008d361ca7069ba678601b",
  "route": "Uniswap V3 0.01%",
  "quotedOut": "442.806250021951879881 USDT"
}
✓ a draft is signed only once

== 5. Check the agent's own SwapIntent with the signature guard
{
  "risk": "LOW",
  "reasons": [
    "AgentWallet SwapIntent: authorises one swap, executed only after signature, nonce, policy and simulation checks"
  ]
}
✓ own SwapIntent is LOW risk

== 6. Execute: verify signature + nonce, policy, exact approval, simulate, send
{
  "status": "FILLED",
  "amountIn": "1",
  "tokenIn": "WBNB",
  "tokenOut": "USDT",
  "route": "Uniswap V3 0.01%",
  "quotedOut": "442.806250021951879881",
  "minAmountOut": "440.592218771842120481",
  "realizedOut": "442.806250021951879881",
  "txHash": "0x54ce1cfd48ca87efbe67956914e82fb44b79f717e75cad074a22d288d821e2b3",
  "reasons": ""
}
✓ swap FILLED

== 7. Replay the same signed intent
{
  "status": "BLOCKED",
  "amountIn": "1",
  "tokenIn": "WBNB",
  "tokenOut": "USDT",
  "route": "Uniswap V3 0.01%",
  "quotedOut": "442.28336156438119748",
  "minAmountOut": "440.592218771842120481",
  "realizedOut": null,
  "txHash": null,
  "reasons": "nonce 9767438819637117448 was already used (replay)"
}
✓ replay BLOCKED (nonce)

== 8. Agent drafts 5 WBNB -> USDT and the user signs it (policy cap is 2 WBNB per trade)
{
  "status": "BLOCKED",
  "amountIn": "5",
  "tokenIn": "WBNB",
  "tokenOut": "USDT",
  "route": "Uniswap V3 0.05%",
  "quotedOut": "2209.986759432486312721",
  "minAmountOut": "2198.936825635323881157",
  "realizedOut": null,
  "txHash": null,
  "reasons": "amountIn 5 WBNB exceeds the per-trade cap of 2 WBNB"
}
✓ 5 WBNB BLOCKED (per-trade cap)

== 9. Tamper with a signed intent: raise amountIn from 1 to 1.5 WBNB after signing
{
  "status": "BLOCKED",
  "amountIn": "1.5",
  "tokenIn": "WBNB",
  "tokenOut": "USDT",
  "route": null,
  "quotedOut": null,
  "minAmountOut": "440.071944756559291492",
  "realizedOut": null,
  "txHash": null,
  "reasons": "signature does not match this intent: recovered 0x67b5e8f0F5fCB68baF623f1897023B1a1D114593, expected 0xf39Fd6e51aad88F6F4ce6aB8827279cffFb92266 (a field was changed after signing, or another key signed it)"
}
✓ tampered intent BLOCKED (signature)

== 10. A dApp asks the agent to sign a Permit2 approval (demo/permit2-drainer.json)
{
  "risk": "HIGH",
  "reasons": [
    "unlimited amount (1461501637330902918203684832716283019655932542975)",
    "spender 0xDeaDbeefdEAdbeefdEadbEEFdeadbeEFdEaDbeeF is not one of the wallet's DEX routers (PancakeSwap V3, PancakeSwap V2, Uniswap V3, Uniswap V2)",
    "PermitSingle grants token spending rights by signature; there is no on-chain approval to review",
    "expiration is more than 30 days away (expires never)",
    "sigDeadline is more than 30 days away (expires never)"
  ]
}
✓ Permit2 drainer is HIGH risk

== 11. Transfers indexed from chain logs (/api/wallet/transfers)
[
  {
    "txHash": "0x54ce1cfd48ca87efbe67956914e82fb44b79f717e75cad074a22d288d821e2b3",
    "logIndex": 1,
    "blockNumber": 140146482,
    "token": "WBNB",
    "fromAddr": "0xf39Fd6e51aad88F6F4ce6aB8827279cffFb92266",
    "toAddr": "0x47a90A2d92A8367A91EfA1906bFc8c1E05bf10c4",
    "amount": "1"
  },
  {
    "txHash": "0x54ce1cfd48ca87efbe67956914e82fb44b79f717e75cad074a22d288d821e2b3",
    "logIndex": 0,
    "blockNumber": 140146482,
    "token": "USDT",
    "fromAddr": "0x47a90A2d92A8367A91EfA1906bFc8c1E05bf10c4",
    "toAddr": "0xf39Fd6e51aad88F6F4ce6aB8827279cffFb92266",
    "amount": "442.806250021951879881"
  }
]
✓ swap transfers indexed after 3s

== 12. Balances after
{
  "BNB": "9796.99838454",
  "WBNB": "82",
  "USDT": "53535.002398644822587154",
  "USDC": "0",
  "BUSD": "0",
  "CAKE": "0"
}
```

</details>

## Chat demo

A web page where anyone can chat with the AI agents that run this wallet. They are Gemini, on Google's free tier, and get the same tools as the MCP server and nothing else, so every swap goes through the checks above. A coordinator reads each message and hands it to the agent for the job, or to two in turn. One plain request, such as "Quote 1 WBNB to USDT", goes straight to its agent, which saves a model call:

| Agent | Tools |
|---|---|
| Coordinator | none; it only hands messages on |
| Trader | `get_balances`, `quote_swap`, `swap`, `wrap_bnb`, `get_trades` |
| Orders | `get_balances`, `draft_order`, `list_orders`, `cancel_order` |
| Risk | `check_signature` |

The split is a security boundary, enforced in code rather than in the prompt. A pasted signature request can carry text written to trick an AI, so a message with pasted JSON skips the coordinator and goes straight to Risk, which has no tool that moves funds, and the other agents never see it later in the chat.

 [`ChatController`](src/main/java/com/agentwallet/ChatController.java) runs the tool loop itself against Gemini's OpenAI-compatible endpoint: Gemini signs each tool call and needs that signature sent back, which Spring AI 1.0's OpenAI client drops. Each turn is drawn live. `/api/chat` streams Server-Sent Events as the agent thinks, calls a tool, and as each wallet stage runs: quote, solve, draft. A swap the agent drafts appears as a card with a **Sign swap** button; pressing it signs the intent and streams the rest from `POST /api/intents/execute?live` into a new run: sign, signature, policy, nonce, approve, simulate, send. For swaps and quotes, the page draws a 3D stage: the fork as a platform with the wallet, the Guard gate, the Solver and one card per DEX standing on it. The DEX cards light up with their best quotes. Then the solvers bid, and the DEXes in the winning plan rise with their share of the trade. A ghost coin makes each leg's dry run. Then one coin per leg travels to its pool and the output coin returns, using the amounts from the receipts' Transfer events. A blocked intent bounces off the closed gate, and a reverted dry run bursts at its DEX. Other turns get a flat path diagram (Coordinator → Agent → Wallet → Guard → DEXes → Anvil). Under either is a timeline with each stage's real data: every pool's quote, every solver's bid, the signed intent, each router call and its calldata, and each leg's block, gas and tx hash, with a copyable `cast run` command to trace it. Steps are played at a readable pace, and the durations shown are the server's. Every attempt ends as FILLED, PARTIAL, BLOCKED or FAILED with the wallet's own reasons, next to the live balances and the policy.

Chats are saved in the wallet's H2 database for a week, under a random id the browser tab holds, so a refresh or an app restart doesn't lose them. "New chat" starts over. The agents see the last 20 turns.

The Policy panel on the page edits the live policy: the routing mode, the max slippage and each token's per-trade cap, including the most BNB one wrap may take. A change applies to the next swap and lasts until the app restarts; `wallet.policy` in `application.yml` sets the starting values. The agent cannot change it: it has no tool for that, and the endpoint is only on the REST side. With `OWNER_TOKEN` set, as on the public demo server, the panel also asks for the owner password.

**Load an address.** To try the wallet on a real portfolio with nothing at risk, paste any BSC address under the balances and press **Load its balances**. The demo wallet's BNB and each listed token are set to that address's balances on the fork. The agents, the policy and your signature then work on them like any other balance. Only the address is read. [`Mirror`](src/main/java/com/agentwallet/Mirror.java) sets the BNB with `anvil_setBalance`, keeping at least 0.01 BNB for gas. It sets each token with `anvil_setStorageAt` at the token's Solidity balance mapping, which it finds by writing slots 0 to 19 and reading `balanceOf` back, restoring each wrong slot at once. `anvil_dealERC20` would find any layout, but the Anvil in Foundry 1.0 nightly doesn't have it. All five listed tokens are found; a token stored any other way, such as a Vyper or ERC-7201 token, comes back as `not loaded` instead of failing silently. These methods exist only on Anvil, so on a real chain the endpoint fails. Loading is owner-only because every visitor shares the demo wallet, and the keeper's next re-fork undoes it.

**Your own wallet.** Press **Connect wallet** (any browser wallet that announces itself by EIP-6963, or `window.ethereum`) to trade as your own address on the fork. The page switches between it and the demo wallet.

- **Snapshot.** The fork already holds your real balances. The page shows them twice: *On BSC* is what you held at the fork's block, and *Fork* is what you hold after the swaps you made here.
- **Simulate.** The agent drafts for your address, and **Simulate** on the card dry-runs that draft as your wallet: the policy, the exact approvals and every leg in one `eth_call`, with [`DryRun`](contracts/src/DryRun.sol)'s code placed at your address for that call only. Nothing is signed or written.
- **Sign.** **Sign swap** opens your wallet with the `SwapIntent` (`eth_signTypedData_v4`). The server checks that the signature recovers to your address, runs the same pipeline as for the demo wallet, and has Anvil impersonate you to send the transactions.
- **What it can't do.** The domain is chain 31337, so the signature is worthless on BSC mainnet, and the page never asks for a transaction or an approval. Wallets sign only for a network they know, so the page adds the fork as one, through `/rpc`: a read-only proxy, since Anvil itself must never be public.
- **Limits.** The owner's policy caps apply. Limit and stop-loss orders need the demo wallet. An account with under 0.01 BNB is topped up to that on the fork, for gas. The keeper's re-fork takes a new snapshot and undoes your trades.

**Waitlist.** **Join waitlist** adds the address to Resend's contacts and mails a confirmation from `mandate.fund`, once per address. It needs `API_KEY_RESEND` in `.env`; without it the form says it is not configured.

1. Get a free API key at [aistudio.google.com/apikey](https://aistudio.google.com/apikey) and put it in a `.env` file in the project folder (gitignored):

   ```bash
   echo 'GEMINI_API_KEY=YOUR_KEY' > .env
   ```

   An exported `GEMINI_API_KEY` or `GOOGLE_API_KEY` works too. The app tries `gemini-3.5-flash-lite`, then `gemini-3.1-flash-lite`, then `gemini-3-flash-preview`: when Google answers that one is overloaded or out of free quota, the next takes over mid-conversation, and the first is used again once Google's wait is over. Set `GEMINI_MODEL` to use another model, or your own comma-separated list.
2. Start a fresh fork and the app (Quickstart steps 1 and 2). Run `rm -rf data` first if you want an empty trade history.
3. Open `http://127.0.0.1:8080/trading.html` for the shared chat demo, or use the root homepage for isolated policy sessions. To share a public link:

   ```bash
   brew install cloudflared   # once
   ./demo/chat-demo.sh        # tops the wallet up to 10 WBNB, warms the fork, then prints an https://...trycloudflare.com link
   ```

   The link works while the script runs; Ctrl-C closes it. Start Anvil within the hour before the demo, because the fork RPC keeps about an hour of state.

Things to try:

- "Swap 1 WBNB for USDT": FILLED.
- "Quote 100 WBNB to USDT": every solver's bid, and often a split, with no funds moved.
- "Limit order, partial OK": PARTIAL. The button reads two live quotes and sets a limit price between what a tenth of 2 WBNB gets and what all of it gets, so only part can fill.
- "Swap 5 WBNB for USDT": BLOCKED by the per-trade cap.
- "Wrap 1 BNB into WBNB": FILLED through `WBNB.deposit`, under the BNB cap.
- "Swap 0.5 WBNB with 5% slippage": BLOCKED by the slippage policy.
- Pasting `demo/permit2-drainer.json`: HIGH risk.

The page has a button for each. To see a large split, raise the WBNB cap in the Policy panel and swap 250 WBNB.

## Public demo (server)

`docker-compose.yml` runs the chat demo around the clock on one small server, so visitors need nothing but a browser. It starts four containers, and only Caddy is reachable from the internet:

| Container | What it does |
|---|---|
| `anvil` | The BSC fork (chain id 31337), on the compose network only |
| `app` | This service, with an H2 trade history on a volume |
| `keeper` | [`deploy/keeper.sh`](deploy/keeper.sh): every `RESET_MINUTES` (default 45) it re-forks at the latest block with `anvil_reset`, tops the demo wallet up to 10 WBNB, and warms the main pools and every oracle pool (`/api/orders/oracles`), so the first order after a reset doesn't wait on a cold fork. The free fork RPC keeps about an hour of state, and visitors always find a funded, clean wallet |
| `caddy` | HTTPS on ports 80 and 443 for `DOMAIN`, with a Let's Encrypt certificate it fetches itself |

Two settings exist for strangers:

- **Owner password.** With `OWNER_TOKEN` set, changing the policy, signing a swap, signing or cancelling an order and loading an address need it in the `X-Owner-Token` header. The page asks for it once per tab. Visitors can have the agent quote and draft swaps and orders, but only you can change the caps, sign a swap or an order, or load an address.
- **Chat limit.** Each visitor gets `CHAT_PER_MINUTE` messages a minute (default 4) to protect your Gemini free-tier quota. The visitor's address comes from Caddy's `X-Forwarded-For`, which Caddy sets itself, so a client can't fake it.

To deploy:

1. Get a server with Docker (the four containers used about 520 MB of RAM in testing, so 1 vCPU and 2 GB is enough) and point a DNS record for your domain, e.g. `demo.mandate.fund`, at it.
2. Copy the repo there and create `.env` from [`.env.example`](.env.example): `DOMAIN`, `OWNER_TOKEN` and `GEMINI_API_KEY`.
3. Run `docker compose up -d --build`. The keeper logs `pools warmed` about a minute later.

A swap that is in flight when the keeper resets the fork fails, and trade history survives resets even though the old fork's transactions are gone.

## REST API

| Method | Path | Purpose |
|---|---|---|
| GET | `/api/wallet` | Address, chain id, policy, DEXes |
| PUT | `/api/wallet/policy` `{maxSlippageBps, perTradeCap, routing}` | Replace the live policy until restart (owner's control, not an agent tool). Needs the `X-Owner-Token` header when `OWNER_TOKEN` is set |
| POST | `/api/wallet/load?address=0x…` | Fork only: set the demo wallet's BNB (at least 0.01) and listed tokens to that address's balances, and return them. Reads the address, never asks for its key or a signature. Owner's control, not an agent tool; needs `X-Owner-Token` when `OWNER_TOKEN` is set |
| GET | `/api/wallet/balances?wallet=0x…` | BNB and allowlisted token balances on the fork; without `wallet`, the demo wallet's |
| GET | `/api/wallet/snapshot?wallet=0x…` | What that address held on BSC at the block the fork was taken from |
| GET | `/api/wallet/transfers` | Indexed ERC-20 transfers to and from the wallet |
| GET | `/api/quote?tokenIn=WBNB&tokenOut=USDT&amount=1` | Every pool's quote, plus the plan the routing mode picks |
| POST | `/api/intents` `{tokenIn, tokenOut, amount, slippageBps, minAmountOut?, allowPartialFill?}` | Draft a SwapIntent: unsigned, nothing executed. Its `id` is the nonce. `minAmountOut` makes it a limit order. `wallet` drafts for that address, which must sign it itself. `tokenIn` `BNB` with `tokenOut` `WBNB` drafts a wrap |
| POST | `/api/intents/{id}/sign` | The user's signature on a draft they have read: returns `{intent, signature}`, executes nothing. Once per draft, within its 5 minutes. Needs `X-Owner-Token` when `OWNER_TOKEN` is set |
| POST | `/api/intents/{id}/simulate` | Dry-run a draft unsigned: what would arrive, and every reason the wallet would refuse it. Changes nothing. 20 a minute per visitor, shared with execute |
| POST | `/api/intents/execute` `{intent, signature, wallet?}` | Run the checks above, then swap. With `?live`, the same as Server-Sent Events: each stage, then the trade |
| GET | `/api/trades` | Audit log: FILLED, PARTIAL, BLOCKED and FAILED attempts |
| POST | `/api/signatures/check` (raw EIP-712 JSON) | `LOW` / `MEDIUM` / `HIGH` with reasons |
| POST | `/api/orders` `{orderType, tokenIn, tokenOut, amount, priceToken, direction, triggerPrice \| triggerChangePercent, slippageBps?, expiresInHours?}` | Draft a LIMIT or STOP_LOSS order and return its summary (nothing is signed). Selling a token when its own price drops must be a STOP_LOSS |
| POST | `/api/orders/{id}/sign` | The user's signature on a draft they have read. Needs `X-Owner-Token` when `OWNER_TOKEN` is set |
| POST | `/api/orders/{id}/cancel` | Discard a draft, or invalidate a signed order's Permit2 nonce on-chain. Same header rule |
| GET | `/api/orders` | Orders, newest first, with status, summary, fill transaction and reasons |
| GET | `/api/orders/oracles` | Each allowlisted oracle pool with its pair and current TWAP over both windows, read through the order contract as a draft reads it |
| POST | `/api/waitlist` `{email}` | Join the waitlist. Answers the same whether or not the address was already on it. 3 a minute per visitor |
| POST | `/rpc` | JSON-RPC, read methods only: lets a browser wallet add the fork as a network |
| POST | `/api/chat` `{conversationId, message, wallet?}` | Chat demo: streams the turn as Server-Sent Events (`think`, `agent`, `tool`, `step`, `tool_done`, then `done` with the reply, or `error`) |
| GET | `/api/chat/{conversationId}` | A saved chat's last 20 turns: `message`, `agent`, `reply` |

Large integers in an intent are JSON strings, so no client rounds them through a double.

## MCP: connect Claude Desktop

The service runs a Spring AI MCP server over SSE at `http://127.0.0.1:8080/sse`. Messages go to `/mcp/message`.

| Tool | What it does |
|---|---|
| `quote_swap` | Every pool's quote and the plan the routing mode picks (read-only) |
| `swap` | Draft a SwapIntent for the user to sign. It never signs. Optional limit (`minAmountOut`) and `allowPartialFill`. Once signed it runs through the full pipeline |
| `wrap_bnb` | Draft wrapping native BNB into WBNB, 1 for 1. Once signed it runs through the same signature, nonce, policy (BNB cap) and simulation checks |
| `check_signature` | Risk-score an EIP-712 payload before signing it |
| `get_balances` | BNB and token balances |
| `get_trades` | Recent attempts with reasons |
| `draft_order` | Draft a limit or stop-loss order for the user to review and sign. It never signs |
| `list_orders` | Orders and their status |
| `cancel_order` | Discard a draft; for a signed order, ask the user to press Cancel |

Claude Desktop launches local stdio servers, so it reaches an SSE server through the [`mcp-remote`](https://www.npmjs.com/package/mcp-remote) bridge (needs Node.js). Start Anvil and the service, then add this to `~/Library/Application Support/Claude/claude_desktop_config.json` on macOS (`%APPDATA%\Claude\claude_desktop_config.json` on Windows) and restart Claude Desktop:

```json
{
  "mcpServers": {
    "agent-wallet-bsc": {
      "command": "npx",
      "args": ["-y", "mcp-remote", "http://127.0.0.1:8080/sse", "--transport", "sse-only"]
    }
  }
}
```

Use `127.0.0.1`, not `localhost`: the server binds IPv4 loopback only, and Node may resolve `localhost` to `::1`.

For Claude Code, which speaks SSE natively, run `claude mcp add --transport sse agent-wallet-bsc http://127.0.0.1:8080/sse`.

Then ask something like: *"Quote 0.5 WBNB to USDT, then swap it with 0.5% slippage."*

## Verified addresses

Every address in [`application.yml`](src/main/resources/application.yml) was checked in two ways:

- **On a BSC fork:** the bytecode exists, each router points to the expected factory and to WBNB, and each token's `symbol()`/`decimals()` match.
- **Against the docs:** PancakeSwap's [V2](https://developer.pancakeswap.finance/contracts/v2/addresses) and [V3](https://developer.pancakeswap.finance/contracts/v3/addresses) address pages, and the `bscMainnet.json` deployment files in [pancake-v3-contracts](https://github.com/pancakeswap/pancake-v3-contracts). Uniswap's [V3 BNB Chain deployments](https://developers.uniswap.org/contracts/v3/reference/deployments/bnb-deployments) and [V2 deployments](https://developers.uniswap.org/contracts/v2/reference/smart-contracts/v2-deployments) pages.

| Contract | Address | On-chain check |
|---|---|---|
| PancakeSwap V2 Router | `0x10ED43C718714eb63d5aA57B78B54704E256024E` | `factory()` = `0xcA14…0c73` (V2 factory), `WETH()` = WBNB |
| PancakeSwap V3 QuoterV2 | `0xB048Bbc1Ee6b733FFfCFb9e9CeF7375518e25997` | `factory()` = `0x0BFb…1865` (V3 factory), `WETH9()` = WBNB, has `quoteExactInputSingle` `0xc6a5026a` |
| PancakeSwap V3 SwapRouter | `0x1b81D678ffb9C0263b24A97847620C99d213eB14` | Same factory and WBNB; dispatches `0x414bf389` (`exactInputSingle` **with** `deadline`), not `0x04e45aaf` (without) |
| Uniswap V3 QuoterV2 | `0x78D78E420Da98ad378D7799bE8f4AF69033EB077` | `factory()` = `0xdB1d…61F7` (Uniswap V3 factory), `WETH9()` = WBNB |
| Uniswap V3 SwapRouter02 | `0xB971eF87ede563556b2ED4b1C0b0019111Dd85d2` | Same factory and WBNB. Legs sent as `multicall(uint256 deadline, bytes[])` `0x5ae401dc` mined |
| Uniswap V2 Router02 | `0x4752ba5DBc23f44D87826276BF6Fd6b1C372aD24` | `factory()` = `0x8909…8eC6` (Uniswap V2 factory), `WETH()` = WBNB |
| WBNB | `0xbb4CdB9CBd36B01bD1cBaEBF2De08d9173bc095c` | `WBNB`, 18 decimals |
| USDT (BSC-USD) | `0x55d398326f99059fF775485246999027B3197955` | `USDT`, 18 decimals |
| USDC | `0x8AC76a51cc950d9822D68b83fE1Ad97B32Cd580d` | `USDC`, 18 decimals |
| BUSD | `0xe9e7CEA3DedcA5984780Bafc599bD69ADd087D56` | `BUSD`, 18 decimals |
| CAKE | `0x0E09FaBB73Bd3Ade0a17ECC321fD13a19e81cE82` | `Cake`, 18 decimals |

The V3 SwapRouter's `ExactInputSingleParams` is `(tokenIn, tokenOut, fee, recipient, deadline, amountIn, amountOutMinimum, sqrtPriceLimitX96)`, as in `ISwapRouter.sol` in pancake-v3-contracts. Note that the SmartRouter (`0x13f4…8Dd4`) uses a different struct with no deadline. Uniswap's SwapRouter02 has that kind of struct, `IV3SwapRouter.ExactInputSingleParams(tokenIn, tokenOut, fee, recipient, amountIn, amountOutMinimum, sqrtPriceLimitX96)` in [swap-router-contracts](https://github.com/Uniswap/swap-router-contracts), so the wallet wraps each Uniswap V3 leg in `multicall(deadline, [exactInputSingle])` from `MulticallExtended`.

Not added: BiSwap, ApeSwap, MDEX and THENA. The BiSwap, ApeSwap and MDEX routers answer standard V2 calls on the fork. But none of their official docs or GitHub repos lists those router addresses, and BscScan refuses automated reads. BiSwap's docs list only a "Smart Router" that rejects V2 calls. THENA's docs list no addresses, and its Algebra pools would need a fourth router type. Each V2-style DEX is one `wallet.dexes` entry once its address is confirmed.

## Tests

```bash
mvn -B test   # 47 tests, no Spring context, no network
```

- **`IntentSignerTest`:** sign→recover roundtrip; a fixed vector from Foundry's `cast wallet sign --data`, which is an independent EIP-712 implementation; and each of the seven fields tampered, each recovering a different address.
- **`PolicyEngineTest`:** a clean intent passes; over cap, expired deadline, too much slippage and replayed nonce are each blocked with the exact reason. A policy update raises the cap, and invalid updates (unknown token, negative cap, slippage over 100%, unknown routing mode) are rejected without changing it.
- **`OrdersTest`:** what the user says against what is signed. Direction and signed price for both tokens, including the inverted case ("buy WBNB if it drops to 500" is signed as WBNB per USDT at or above 0.002); the minimum out; when a trigger is met; the summary's human and signed lines; and `fill` calldata against `cast calldata`. `IntentSignerTest` also checks an order's Permit2 witness signature against `cast wallet sign --data`.
- **`ChainTest`:** an `eth_call` the node itself fails on, such as Anvil timing out on the upstream RPC, is asked again; a revert is not.
- **`SignatureGuardTest`:** [`demo/permit2-drainer.json`](demo/permit2-drainer.json) is HIGH, and an AgentWallet SwapIntent is LOW.
- **`DexesTest`:** two-hop calldata (CAKE → WBNB → USDT) against `cast calldata` for PancakeSwap V2, PancakeSwap V3's `exactInput` and Uniswap's SwapRouter02 `multicall`.
- **`SwapDraftTest`:** a draft carries no signature and is signed once; the server never signs a connected wallet's draft, and only that wallet's own signature runs its swap.
- **`WaitlistControllerTest`:** one contact and one email per address, a failed sign-up can be retried, and bad addresses never reach Resend.
- **`SolverTest`:** two constant-product pools on different DEXes. A 0.1 WBNB trade stays in one pool because a split doesn't pay for its extra leg. 100 WBNB splits 50/50 with every wei routed, and `best` mode never splits. A limit price fills only the parts that pay it (40 of 100 WBNB), and a limit above every price fills nothing.

- **`ChatControllerTest`:** against a local stand-in for the model API. Each agent is offered only its own tools and refused another's; pasted JSON goes straight to Risk and stays out of the other agents' memory; a chat is remembered by its id and a failed turn is not. An overloaded, out-of-quota or retired model hands over to the next.

CI runs `mvn -B test` on every push.

The contract has 18 Forge tests on a BSC fork. They need an RPC, so CI doesn't run them:

```bash
anvil --fork-url https://bsc-rpc.publicnode.com --chain-id 31337 &   # forking the public RPC directly gave inconsistent pool state
cd contracts && forge test --fork-url http://127.0.0.1:8545 -j 1
./export.sh   # after changing the contract: writes src/main/resources/MandateOrders.bin for the app
```

- **Both directions for both order types.** LIMIT and STOP_LOSS, ABOVE and BELOW, with WBNB as `tokenIn` (the price is the inverse of the pool's) or as `tokenOut`. Each test moves the pool price, checks that the order can't fill before the TWAP catches up, waits out the window and fills through three DEXes. It also checks the signer received at least the minimum, the solver and contract hold nothing, and the Permit2 allowance is 0.
- **Can't be triggered or filled improperly.** The price is not reached. A one-block −20% spike can't fire a stop-loss. A fake pool or a thin real pool as the oracle is refused. A changed trigger or minimum fails the signature. A sandwich pushes the fill under the minimum and reverts it. Routing to a non-router, or legs that don't add up, reverts.
- **Can't be reused.** Expired, replayed, cancelled, and a fork signature checked under mainnet's chain id 56: each reverts.
- **A fast crash.** WBNB drops through the trigger. The 10-minute stop-loss fills at or above its floor, a 1% floor reverts, and a 30-minute limit order isn't triggered yet.

## Known limits

- **Fork only.** The key is Anvil account #0, in plain config. There is no KMS, HSM or key rotation, and it has not been run on mainnet.
- **One key does two jobs.** It signs intents, on the user's click, and sends transactions. The click is the approval: the server holds the key, guarded by `OWNER_TOKEN` on the public demo. A connected wallet signs its own swaps, but the server still sends them, by impersonation, which only a fork allows. In production the user's signature would have to authorise a contract, as orders do.
- **A split is several transactions, not one atomic swap.** Every leg is simulated before any is sent, but a leg can still fail after an earlier one filled. The trade is then `PARTIAL`, even for an all-or-nothing intent. An atomic split needs a router contract of its own.
- **At most two hops, on one DEX.** Each leg is one pool, or two pools of the same DEX through WBNB or USDT (hard-coded hubs). A path can't change DEX halfway, and limit and stop-loss orders fill through single pools only: `MandateOrders` takes (router, fee) legs, and a path would need a new contract at a new address, which would orphan signed orders. The hop's fee tiers are picked hop by hop, not over every pair of tiers. There's no PancakeSwap StableSwap or Infinity, no Uniswap V4 and no aggregator API.
- **Splits and partial fills work in tenths of the amount,** and the leg cost is a flat 3 bps per extra leg, not a gas estimate.
- **A cold fork is slow to quote.** Anvil fetches each storage slot a quote reads from the upstream RPC, so the first quote for a pair takes seconds; `demo/chat-demo.sh` and the keeper warm the main pairs, and a synced node answers in milliseconds. Two-hop routes add up to 8 pools per DEX and hub to that first quote: on a fresh fork, 100 USDC → CAKE took 50 to 100 s, and under 100 ms once warm. The keeper's warm-up quotes now go through the hub pools too. V3 quotes pass a price limit of half or double the pool's price: without one, a quote through a nearly empty pool scans to the end of the tick range, which took 160 s on a cold fork and stalled mining for everyone else. A pool that can't take the whole amount within that limit is skipped, as is one that doesn't answer in 60 s. When Anvil's own read from the upstream RPC times out, it answers with an internal error rather than a revert, and the wallet asks again up to 3 times, after 1 s and then 2 s.
- **Swap slippage is checked against the pool's own spot quote.** Swaps use no TWAP or oracle, so a manipulated pool shifts both sides, and on mainnet they would go through the public mempool. Order triggers use a TWAP, and fills go through `SETTLEMENT_RPC_URL`.
- **Orders fill all or nothing,** only on pairs with an allowlisted oracle pool (there is none for WBNB/BUSD). The solver runs in-process and takes no fee.
- **A stop-loss won't fill below its floor.** If the price gaps through the trigger and keeps falling past `minAmountOut`, the order waits, and fills only if the price comes back above the floor. A wider stop-loss slippage makes it more likely to fill.
- **Changing the oracle pools, routers or stop-loss window deploys a new contract.** Orders already signed for the old address can't be filled by the app. Cancel them or let them expire.
- **The public demo re-forks.** After a reset, open orders are still valid: the app redeploys the contract at the same address and approves Permit2 again. The transactions of earlier fills are gone from the new fork.
- **Caps are per trade, in token units.** There are no daily or rolling limits and no USD-denominated caps.
- **A failed swap still burns its nonce.** This is deliberate (fail closed): the agent drafts a new intent, and the user signs that.
- **SignatureGuard knows only the Permit / Permit2 family and its own intents.** Any other typed data is MEDIUM ("unrecognised"). It does not decode `personal_sign`, Seaport orders or `setApprovalForAll` transactions.
- **The transfer indexer's cursor is in memory and starts at the chain head on boot.** Transfers made while the service is down are not backfilled, and native BNB transfers are not indexed.
- **Swaps are serialised per wallet,** so two visitors don't wait for each other, but they share one fork and its prices.
- **No authentication on REST, MCP or chat.** Only policy changes, signing swaps and orders, and loading an address can be locked, with `OWNER_TOKEN`. The server binds to `127.0.0.1`. `demo/chat-demo.sh` and the public demo server deliberately open it to the internet: fork only, test funds, and anyone with the link can have the agent draft swaps and orders on the demo wallet and use your free-tier model quota, within the per-visitor chat limit.
- **The chat demo shares one wallet.** Everyone with the link sees the same balances and trades, and can edit the live policy unless `OWNER_TOKEN` is set. Loading an address replaces the balances for everyone until the next re-fork, and the load doesn't appear under transfers, since it writes balances rather than moving tokens. Chats go to Google under the Gemini free-tier terms, and its rate limits apply, counted per model. In December 2026 `gemini-3.5-flash-lite` allowed 15 calls a minute and `gemini-3-flash-preview` only 20 a day. A message takes about 3 calls (one to pick the agent, two for the agent), or 2 when it is one plain request. When one model runs out, the next in `chat.models` takes over; when all have, visitors are asked to try again in a minute.

## License

[MIT](LICENSE)

Developer account sign-in, scoped credential management and disposable-fork
onboarding are documented in [ONBOARDING.md](docs/developer/ONBOARDING.md).
