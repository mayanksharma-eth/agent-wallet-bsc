# Agent Wallet (BSC)

Intent-based, policy-guarded swap execution for AI agents on BNB Smart Chain.
Java 21 · Spring Boot 3.4 · web3j · Spring AI MCP · PancakeSwap V2/V3

## Why this exists

An LLM that can call `swap` can also be talked into a bad trade, an unlimited approval, or a drainer's Permit2 signature.
This service sits between the agent and the chain. The agent signs an EIP-712 intent, and the wallet executes only what the signature, the nonce, the policy and an on-chain simulation all allow.
It exposes the same guarded path over REST and as MCP tools, so Claude or any other MCP client can trade without raw transaction power.

## Architecture

<img width="1752" height="897" alt="Architecture diagram" src="docs/architecture.png" />

```
   AI agent (Claude Desktop / Code, any MCP client)        scripts, curl
                │ MCP over SSE  /sse                             │ REST  /api
                ▼                                                ▼
 ┌──────────────────────────────── Agent Wallet (Spring Boot) ────────────────────────────────┐
 │  WalletTools (5 @Tool methods)                      WalletController                       │
 │              └──────────────────────┬──────────────────────┘                               │
 │                               WalletService                                                │
 │  sign     live quote ─► SwapIntent{tokenIn, tokenOut, amountIn, minAmountOut, nonce,       │
 │           deadline} ─► IntentSigner (EIP-712, domain AgentWallet/1/56)                     │
 │  execute  ① recover signer == wallet   ② PolicyEngine   ③ burn nonce (H2 primary key)      │
 │           ④ approve exactly amountIn   ⑤ eth_call the exact calldata   ⑥ sign + send       │
 │                                                                                            │
 │  SignatureGuard   risk-scores EIP-712 payloads before the agent signs them                 │
 │  TransferIndexer  ERC-20 Transfer logs ─► H2 (MERGE INTO … KEY), polled every 3s           │
 └──────────────────────────────────────────┬─────────────────────────────────────────────────┘
                                            │ web3j JSON-RPC
                                            ▼
          BSC, chain 56 (Anvil fork): PancakeSwap V2 Router · V3 QuoterV2 · V3 SwapRouter
```

| File | Role |
|---|---|
| [`IntentSigner`](src/main/java/com/agentwallet/IntentSigner.java) | EIP-712 digest, sign, recover |
| [`PolicyEngine`](src/main/java/com/agentwallet/PolicyEngine.java) | Pure checks that return human-readable reasons |
| [`WalletService`](src/main/java/com/agentwallet/WalletService.java) | Quote, sign and the execute pipeline |
| [`Pancake`](src/main/java/com/agentwallet/Pancake.java) | V2 `getAmountsOut`, V3 QuoterV2 per fee tier, swap calldata (`StaticStruct` params) |
| [`Chain`](src/main/java/com/agentwallet/Chain.java) | `eth_call`, and simulate-then-send |
| [`SignatureGuard`](src/main/java/com/agentwallet/SignatureGuard.java) | Permit / Permit2 / unknown typed-data risk |
| [`TransferIndexer`](src/main/java/com/agentwallet/TransferIndexer.java) | Transfer log poller |
| [`WalletTools`](src/main/java/com/agentwallet/WalletTools.java) | MCP tools |
| [`ChatController`](src/main/java/com/agentwallet/ChatController.java) and [`index.html`](src/main/resources/static/index.html) | Chat demo: Gemini calling the same tools, drawn live |
| [`Progress`](src/main/java/com/agentwallet/Progress.java) | Reports each wallet stage to a chat turn as it happens; does nothing for REST and MCP |

## How the wallet guard works

The agent never gets a raw "send transaction" tool. It can read balances and quotes and ask for a swap, and the wallet decides whether the swap happens. There are two guards: every swap goes through a fixed chain of checks, and SignatureGuard scores any other typed data the agent is asked to sign.

### 1. Swaps: sign an intent, then execute it

**Sign** (the `swap` tool, or `POST /api/intents`). The wallet quotes PancakeSwap V2 and all four V3 fee tiers and takes the best route. It builds a `SwapIntent` with `minAmountOut` set to that quote minus the requested slippage, a random 64-bit nonce and a deadline 5 minutes ahead, and signs it as EIP-712 typed data (domain `AgentWallet`, version `1`, chain 56).

**Execute** (the same `swap` tool, or `POST /api/intents/execute`). The signature is checked first, and a bad signature stops the trade there. Any change to a signed field changes the EIP-712 digest, so the signature recovers a different address:

```
sign:    digest(tokenIn, tokenOut, 1 WBNB,   minOut, nonce, deadline) → signature
execute: digest(tokenIn, tokenOut, 1.5 WBNB, minOut, nonce, deadline) + same signature
         → recovers 0x779e…, not the wallet → BLOCKED
```

The policy checks then all run, and every reason that applies is reported, not just the first. Every attempt is written to the `trades` table, blocked ones included.

| Check | Blocked with (verbatim) |
|---|---|
| EIP-712 signature recovers the wallet | `signature does not match this intent: recovered 0x…, expected 0x… (a field was changed after signing, or another key signed it)` |
| Nonce not used before | `nonce 1104… was already used (replay)` |
| Both tokens on the allowlist | `tokenIn 0x… is not on the token allowlist` |
| Per-trade cap, in tokenIn units | `amountIn 5 WBNB exceeds the per-trade cap of 2 WBNB` |
| `minAmountOut` within max slippage of a fresh quote | `minAmountOut allows 5.00% slippage below the current quote; policy max is 1.00%` |
| Deadline not passed | `intent expired 60s ago` (also passed to the router, which enforces it on-chain) |

Once those pass:

- **The nonce is burned first.** It's an insert into a primary-keyed table, so a concurrent replay fails.
- **The approval is exact.** The wallet calls `approve(router, amountIn)`, never more. If the swap then fails, it resets the allowance to 0.
- **The exact calldata is simulated** with `eth_call` before the transaction is signed. If the simulation reverts, nothing is broadcast and the trade is recorded as `FAILED` with the revert reason.
- **The signed values go on-chain.** `minAmountOut` and `deadline` come from the signed intent and become the router's `amountOutMinimum` and `deadline`, so the router itself reverts if the price moves past them between simulation and inclusion.
- **The result comes from the chain.** `realizedOut` is read from the `Transfer` logs in the swap receipt, not from the quote.

### 2. SignatureGuard: typed data the agent is asked to sign

Most wallet drainers need a single Permit or Permit2 signature: it grants spending rights, and there is no on-chain approval for anyone to review. `check_signature` (or `POST /api/signatures/check`) reads the EIP-712 typed data, walks nested fields and arrays (for `PermitBatch`), and returns a risk with its reasons:

| Risk | When |
|---|---|
| HIGH | The domain `chainId` is not 56, an `amount` or `value` is unlimited (≥ 2¹⁶⁰ − 1), the `spender` is not the PancakeSwap V2 or V3 router, or the payload cannot be parsed |
| MEDIUM | Any Permit or Permit2 message, an `expiration`, `deadline` or `sigDeadline` more than 30 days away, or typed data it does not recognise |
| LOW | The wallet's own `SwapIntent` |

The guard is advisory. The service has no tool that signs arbitrary typed data, so an agent cannot sign a Permit2 through it at all. The check is for requests the agent receives somewhere else, before it signs them.

## Quickstart

Prerequisites: Java 21, Maven, [Foundry](https://getfoundry.sh) (`anvil`, `cast`) and `jq`.

```bash
# 1. Fork BSC mainnet locally (chain id 56)
anvil --fork-url https://bsc-rpc.publicnode.com --chain-id 56

# 2. Build and run (binds to 127.0.0.1:8080)
mvn -B package
java -jar target/agent-wallet-bsc-0.1.0.jar

# 3. Run the demo (fails loudly if any step does not produce the expected result)
./demo/demo.sh
```

The fork RPC has to serve recent state. `https://bsc-dataseed.bnbchain.org` answered every call with `missing trie node`. `bsc-rpc.publicnode.com` keeps about 5,000 blocks of state, roughly an hour at BSC's 0.75 s block time, so restart Anvil after that. The wallet key is Anvil account #0, a publicly known test key.

## Demo

This is real output of `./demo/demo.sh` against an Anvil fork of BSC mainnet on 2026-12-19 (the swap landed in block 140,129,765).

| Step | Result |
|---|---|
| 3. Quote 1 WBNB → USDT | V2 442.57 · V3 0.01% **443.40** · V3 0.05% 443.38 · V3 0.25% 441.35 · V3 1% 80.23 |
| 6. Execute the signed intent | **FILLED** via V3 0.01%: quotedOut `443.404299087020659387`, realizedOut `443.404299087020659387` |
| 7. Replay the same intent | **BLOCKED**: `nonce 11045213831781666970 was already used (replay)` |
| 8. Sign and execute 5 WBNB | **BLOCKED**: `amountIn 5 WBNB exceeds the per-trade cap of 2 WBNB` |
| 9. Change amountIn after signing | **BLOCKED**: `signature does not match this intent: recovered 0x779e…0062, expected 0xf39F…2266` |
| 10. Permit2 drainer payload | **HIGH**: unlimited amount, unknown spender, never expires |
| 11. `/api/wallet/transfers` | Both legs of the swap indexed after 1 s |

On-chain, the wallet sent exactly two transactions for the swap. `realizedOut` comes from the swap receipt's `Transfer` logs:

```
block 140129764  WBNB.approve(0x1b81D678…eB14 SwapRouter, 1000000000000000000)   # exactly 1 WBNB
block 140129765  SwapRouter.exactInputSingle(...)  selector 0x414bf389
allowance(wallet, SwapRouter) afterwards: 0
```

<details>
<summary>Full demo output</summary>

```
== 1. Agent wallet and policy
{
  "address": "0xf39Fd6e51aad88F6F4ce6aB8827279cffFb92266",
  "policy": {
    "maxSlippageBps": 100,
    "perTradeCap": {
      "WBNB": 2,
      "USDT": 1000,
      "USDC": 1000,
      "BUSD": 1000,
      "CAKE": 500
    }
  },
  "chainId": 56
}

== 2. Fund the fork: wrap 3 BNB into WBNB (cast, Anvil account #0)
{
  "BNB": "9996.999954962",
  "WBNB": "3",
  "USDT": "0",
  "USDC": "0",
  "BUSD": "0",
  "CAKE": "0"
}

== 3. Quote 1 WBNB -> USDT across PancakeSwap V2 and V3 fee tiers
{
  "tokenIn": "WBNB",
  "tokenOut": "USDT",
  "amountIn": "1",
  "bestRoute": "V3 0.01%",
  "amountOut": "443.404299087020659387",
  "routes": {
    "V2": "442.571531294141057686",
    "V3 0.01%": "443.404299087020659387",
    "V3 0.05%": "443.378960619739192251",
    "V3 0.25%": "441.346580809794477238",
    "V3 1.0%": "80.230240917070068915"
  }
}

== 4. Agent signs a SwapIntent (EIP-712): 1 WBNB -> USDT, 0.5% max slippage
{
  "intent": {
    "tokenIn": "0xbb4CdB9CBd36B01bD1cBaEBF2De08d9173bc095c",
    "tokenOut": "0x55d398326f99059fF775485246999027B3197955",
    "amountIn": "1000000000000000000",
    "minAmountOut": "441187277591585556090",
    "nonce": "11045213831781666970",
    "deadline": 1797626363
  },
  "signature": "0x41cce21afbd155d33c2f61c3943fe1978db20a6004e220355fcd789bcca917c3505ec342aedcb8e6aad137b99fddda43fac3f7260d6f0c72581da3df6fd50ca81c",
  "route": "V3 0.01%",
  "quotedOut": "443.404299087020659387"
}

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
  "route": "V3 0.01%",
  "quotedOut": "443.404299087020659387",
  "minAmountOut": "441.18727759158555609",
  "realizedOut": "443.404299087020659387",
  "txHash": "0x39d712a68c7a5c1f24e05bce190ec275c240ec7dadce3a2827faf7a79c66e1eb",
  "reasons": ""
}
✓ swap FILLED

== 7. Replay the same signed intent
{
  "status": "BLOCKED",
  "amountIn": "1",
  "tokenIn": "WBNB",
  "tokenOut": "USDT",
  "route": "V3 0.01%",
  "quotedOut": "443.382292736555914898",
  "minAmountOut": "441.18727759158555609",
  "realizedOut": null,
  "txHash": null,
  "reasons": "nonce 11045213831781666970 was already used (replay)"
}
✓ replay BLOCKED (nonce)

== 8. Agent signs 5 WBNB -> USDT (policy cap is 2 WBNB per trade)
{
  "status": "BLOCKED",
  "amountIn": "5",
  "tokenIn": "WBNB",
  "tokenOut": "USDT",
  "route": "V3 0.01%",
  "quotedOut": "2216.691432764977170399",
  "minAmountOut": "2205.607975601152284547",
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
  "minAmountOut": "441.165381272873135323",
  "realizedOut": null,
  "txHash": null,
  "reasons": "signature does not match this intent: recovered 0x779e4dd5012B381E80BF553903594A3B68330062, expected 0xf39Fd6e51aad88F6F4ce6aB8827279cffFb92266 (a field was changed after signing, or another key signed it)"
}
✓ tampered intent BLOCKED (signature)

== 10. A dApp asks the agent to sign a Permit2 approval (demo/permit2-drainer.json)
{
  "risk": "HIGH",
  "reasons": [
    "unlimited amount (1461501637330902918203684832716283019655932542975)",
    "spender 0xDeaDbeefdEAdbeefdEadbEEFdeadbeEFdEaDbeeF is not a known PancakeSwap router",
    "PermitSingle grants token spending rights by signature; there is no on-chain approval to review",
    "expiration is more than 30 days away (expires never)",
    "sigDeadline is more than 30 days away (expires never)"
  ]
}
✓ Permit2 drainer is HIGH risk

== 11. Transfers indexed from chain logs (/api/wallet/transfers)
[
  {
    "txHash": "0x39d712a68c7a5c1f24e05bce190ec275c240ec7dadce3a2827faf7a79c66e1eb",
    "logIndex": 1,
    "blockNumber": 140129765,
    "token": "WBNB",
    "fromAddr": "0xf39Fd6e51aad88F6F4ce6aB8827279cffFb92266",
    "toAddr": "0x172fcD41E0913e95784454622d1c3724f546f849",
    "amount": "1"
  },
  {
    "txHash": "0x39d712a68c7a5c1f24e05bce190ec275c240ec7dadce3a2827faf7a79c66e1eb",
    "logIndex": 0,
    "blockNumber": 140129765,
    "token": "USDT",
    "fromAddr": "0x172fcD41E0913e95784454622d1c3724f546f849",
    "toAddr": "0xf39Fd6e51aad88F6F4ce6aB8827279cffFb92266",
    "amount": "443.404299087020659387"
  }
]
✓ swap transfers indexed after 1s

== 12. Balances after
{
  "BNB": "9996.999744443",
  "WBNB": "2",
  "USDT": "443.404299087020659387",
  "USDC": "0",
  "BUSD": "0",
  "CAKE": "0"
}
```

</details>

## Chat demo

A web page where anyone can chat with an AI agent that runs this wallet. The agent (Gemini, on Google's free tier) gets the same five tools as the MCP server and nothing else, so every swap it makes goes through the checks above. [`ChatController`](src/main/java/com/agentwallet/ChatController.java) runs the tool loop itself against Gemini's OpenAI-compatible endpoint: Gemini signs each tool call and needs that signature sent back, which Spring AI 1.0's OpenAI client drops. Each turn is drawn live. `/api/chat` streams Server-Sent Events as the agent thinks, calls a tool, and as each wallet stage runs: quote, sign, signature, policy, nonce, approve, simulate, send. For swaps and quotes, the page draws a 3D stage: the fork as a platform with the wallet, the Guard gate, the router and the five candidate pools standing on it. The pools light up with their quotes and the best one rises. A ghost coin makes the dry run, then the real input coin travels to the chosen pool and the output coin returns, using the amounts and pool address from the receipt's Transfer events. A blocked intent bounces off the closed gate, and a reverted dry run bursts at the pool. Other turns get a flat path diagram (Agent → Wallet → Guard → PancakeSwap → Anvil). Under either is a timeline with each stage's real data: every route's quote, the signed intent, the router call and its calldata, and the block, gas and tx hash, with a copyable `cast run` command to trace it. Steps are played at a readable pace, and the durations shown are the server's. Every attempt ends as FILLED, BLOCKED or FAILED with the wallet's own reasons, next to the live balances and the policy.

The Policy panel on the page edits the live policy: the max slippage and each token's per-trade cap. A change applies to the next swap and lasts until the app restarts; `wallet.policy` in `application.yml` sets the starting values. The agent cannot change it: it has no tool for that, and the endpoint is only on the REST side.

1. Get a free API key at [aistudio.google.com/apikey](https://aistudio.google.com/apikey) and put it in a `.env` file in the project folder (gitignored):

   ```bash
   echo 'GEMINI_API_KEY=YOUR_KEY' > .env
   ```

   An exported `GEMINI_API_KEY` or `GOOGLE_API_KEY` works too. The model defaults to `gemini-3.1-flash-lite`; set `GEMINI_MODEL` to use another.
2. Start a fresh fork and the app (Quickstart steps 1 and 2). Run `rm -rf data` first if you want an empty trade history.
3. Open `http://127.0.0.1:8080`, or share it with a public link:

   ```bash
   brew install cloudflared   # once
   ./demo/chat-demo.sh        # tops the wallet up to 10 WBNB, then prints an https://...trycloudflare.com link
   ```

   The link works while the script runs; Ctrl-C closes it. Start Anvil within the hour before the demo, because the fork RPC keeps about an hour of state.

Things to try: "Swap 1 WBNB for USDT" (FILLED), "Swap 5 WBNB for USDT" (BLOCKED by the per-trade cap), "Swap 0.5 WBNB with 5% slippage" (BLOCKED by the slippage policy), and pasting `demo/permit2-drainer.json` (HIGH risk). The page has buttons for each.

## REST API

| Method | Path | Purpose |
|---|---|---|
| GET | `/api/wallet` | Address, chain id, policy |
| PUT | `/api/wallet/policy` `{maxSlippageBps, perTradeCap}` | Replace the live policy until restart (owner's control, not an agent tool) |
| GET | `/api/wallet/balances` | BNB and allowlisted token balances |
| GET | `/api/wallet/transfers` | Indexed ERC-20 transfers to and from the wallet |
| GET | `/api/quote?tokenIn=WBNB&tokenOut=USDT&amount=1` | V2 and every V3 fee tier, plus the best route |
| POST | `/api/intents` `{tokenIn, tokenOut, amount, slippageBps}` | Build and sign a SwapIntent (nothing is executed) |
| POST | `/api/intents/execute` `{intent, signature}` | Run the checks above, then swap |
| GET | `/api/trades` | Audit log: FILLED, BLOCKED and FAILED attempts |
| POST | `/api/signatures/check` (raw EIP-712 JSON) | `LOW` / `MEDIUM` / `HIGH` with reasons |
| POST | `/api/chat` `{conversationId, message}` | Chat demo: streams the turn as Server-Sent Events (`think`, `tool`, `step`, `tool_done`, then `done` with the reply and swap attempts, or `error`) |

Large integers in an intent are JSON strings, so no client rounds them through a double.

## MCP: connect Claude Desktop

The service runs a Spring AI MCP server over SSE at `http://127.0.0.1:8080/sse`. Messages go to `/mcp/message`.

| Tool | What it does |
|---|---|
| `quote_swap` | Best route across V2 and the V3 fee tiers (read-only) |
| `swap` | Sign a SwapIntent and execute it through the full pipeline; returns FILLED, BLOCKED or FAILED |
| `check_signature` | Risk-score an EIP-712 payload before signing it |
| `get_balances` | BNB and token balances |
| `get_trades` | Recent attempts with reasons |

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
- **Against the docs:** PancakeSwap's [V2](https://developer.pancakeswap.finance/contracts/v2/addresses) and [V3](https://developer.pancakeswap.finance/contracts/v3/addresses) address pages, and the `bscMainnet.json` deployment files in [pancake-v3-contracts](https://github.com/pancakeswap/pancake-v3-contracts).

| Contract | Address | On-chain check |
|---|---|---|
| PancakeSwap V2 Router | `0x10ED43C718714eb63d5aA57B78B54704E256024E` | `factory()` = `0xcA14…0c73` (V2 factory), `WETH()` = WBNB |
| PancakeSwap V3 QuoterV2 | `0xB048Bbc1Ee6b733FFfCFb9e9CeF7375518e25997` | `factory()` = `0x0BFb…1865` (V3 factory), `WETH9()` = WBNB, has `quoteExactInputSingle` `0xc6a5026a` |
| PancakeSwap V3 SwapRouter | `0x1b81D678ffb9C0263b24A97847620C99d213eB14` | Same factory and WBNB; dispatches `0x414bf389` (`exactInputSingle` **with** `deadline`), not `0x04e45aaf` (without) |
| WBNB | `0xbb4CdB9CBd36B01bD1cBaEBF2De08d9173bc095c` | `WBNB`, 18 decimals |
| USDT (BSC-USD) | `0x55d398326f99059fF775485246999027B3197955` | `USDT`, 18 decimals |
| USDC | `0x8AC76a51cc950d9822D68b83fE1Ad97B32Cd580d` | `USDC`, 18 decimals |
| BUSD | `0xe9e7CEA3DedcA5984780Bafc599bD69ADd087D56` | `BUSD`, 18 decimals |
| CAKE | `0x0E09FaBB73Bd3Ade0a17ECC321fD13a19e81cE82` | `Cake`, 18 decimals |

The V3 SwapRouter's `ExactInputSingleParams` is `(tokenIn, tokenOut, fee, recipient, deadline, amountIn, amountOutMinimum, sqrtPriceLimitX96)`, as in `ISwapRouter.sol` in pancake-v3-contracts. Note that the SmartRouter (`0x13f4…8Dd4`) uses a different struct with no deadline.

## Tests

```bash
mvn -B test   # 10 tests, no Spring context, no network
```

- **`IntentSignerTest`:** sign→recover roundtrip; a fixed vector from Foundry's `cast wallet sign --data`, which is an independent EIP-712 implementation; and each of the six fields tampered, each recovering a different address.
- **`PolicyEngineTest`:** a clean intent passes; over cap, expired deadline, too much slippage and replayed nonce are each blocked with the exact reason. A policy update raises the cap, and invalid updates (unknown token, negative cap, slippage over 100%) are rejected without changing it.
- **`SignatureGuardTest`:** [`demo/permit2-drainer.json`](demo/permit2-drainer.json) is HIGH, and an AgentWallet SwapIntent is LOW.

CI runs `mvn -B test` on every push.

## Known limits

- **Fork only.** The key is Anvil account #0, in plain config. There is no KMS, HSM or key rotation, and it has not been run on mainnet.
- **One key does two jobs.** It signs intents and sends transactions, so the intent signature proves the intent was not changed between signing and execution and that a REST caller cannot forge one. It is not a second party's approval. In production the agent's signing key would be a separate, scoped session key.
- **Single-hop routes only:** one V2 pair or one V3 pool. No multi-hop, no split routes, and no gas-aware route choice.
- **Slippage is checked against the pool's own spot quote.** There is no TWAP or oracle, so a manipulated pool shifts both sides. On mainnet, transactions would go through the public mempool with no private relay.
- **Caps are per trade, in token units.** There are no daily or rolling limits and no USD-denominated caps.
- **A failed swap still burns its nonce.** This is deliberate (fail closed): the agent signs a new intent.
- **SignatureGuard knows only the Permit / Permit2 family and its own intents.** Any other typed data is MEDIUM ("unrecognised"). It does not decode `personal_sign`, Seaport orders or `setApprovalForAll` transactions.
- **The transfer indexer's cursor is in memory and starts at the chain head on boot.** Transfers made while the service is down are not backfilled, and native BNB transfers are not indexed.
- **One wallet, and sends are serialised by a single lock.**
- **No authentication on REST, MCP or chat.** The server binds to `127.0.0.1`. `demo/chat-demo.sh` deliberately opens it to the internet through a tunnel for the chat demo: fork only, test funds, and anyone with the link can use your free-tier model quota while it is open.
- **The chat demo shares one wallet.** Everyone with the link sees the same balances and trades, and can edit the live policy. Chats go to Google under the Gemini free-tier terms, and its rate limits apply.

## License

[MIT](LICENSE)
