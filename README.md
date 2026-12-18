# Agent Wallet (BSC)

Intent-based, policy-guarded swap execution for AI agents on BNB Smart Chain.
Java 21 · Spring Boot 3.4 · web3j · Spring AI MCP · PancakeSwap V2/V3

## Why this exists

An LLM that can call `swap` can also be talked into a bad trade, an unlimited approval, or a drainer's Permit2 signature.
This service sits between the agent and the chain. The agent signs an EIP-712 intent, and the wallet executes only what the signature, the nonce, the policy and an on-chain simulation all allow.
It exposes the same guarded path over REST and as MCP tools, so Claude or any other MCP client can trade without raw transaction power.

## Architecture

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

## What every execute enforces

Checks run in order and the first failure stops the trade. Every attempt is written to the `trades` table, blocked ones included.

| Check | Blocked with (verbatim) |
|---|---|
| EIP-712 signature recovers the wallet | `signature does not match this intent: recovered 0x…, expected 0x… (a field was changed after signing, or another key signed it)` |
| Nonce not used before | `nonce 1174… was already used (replay)` |
| Both tokens on the allowlist | `tokenIn 0x… is not on the token allowlist` |
| Per-trade cap, in tokenIn units | `amountIn 5 WBNB exceeds the per-trade cap of 2 WBNB` |
| `minAmountOut` within max slippage of a fresh quote | `minAmountOut allows 5.00% slippage below the current quote; policy max is 1.00%` |
| Deadline not passed | `intent expired 60s ago` (also passed to the router, which enforces it on-chain) |

Once those pass:

- **The nonce is burned first.** It's an insert into a primary-keyed table, so a concurrent replay fails.
- **The approval is exact.** The wallet calls `approve(router, amountIn)`, never more. If the swap then fails, it resets the allowance to 0.
- **The exact calldata is simulated** with `eth_call` before signing. If the simulation reverts, nothing is broadcast and the trade is recorded as `FAILED` with the revert reason.
- **The signed values go on-chain.** `minAmountOut` and `deadline` come from the signed intent and become the router's `amountOutMinimum` and `deadline`.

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

This is real output of `./demo/demo.sh` against an Anvil fork of BSC at block 140,071,358 on 2026-12-18, run on a fresh database.

| Step | Result |
|---|---|
| 3. Quote 1 WBNB → USDT | V2 431.18 · V3 0.01% **431.57** · V3 0.05% 431.18 · V3 0.25% 429.96 · V3 1% 79.14 |
| 6. Execute the signed intent | **FILLED** via V3 0.01%: quotedOut `431.567567853591754225`, realizedOut `431.567567853591754225` |
| 7. Replay the same intent | **BLOCKED**: `nonce 11744110179541827031 was already used (replay)` |
| 8. Sign and execute 5 WBNB | **BLOCKED**: `amountIn 5 WBNB exceeds the per-trade cap of 2 WBNB` |
| 9. Change amountIn after signing | **BLOCKED**: `signature does not match this intent: recovered 0x7FaE…126d, expected 0xf39F…2266` |
| 10. Permit2 drainer payload | **HIGH**: unlimited amount, unknown spender, never expires |
| 11. `/api/wallet/transfers` | Both legs of the swap indexed after 1 s |

On-chain, the wallet sent exactly two transactions for the swap. `realizedOut` comes from the swap receipt's `Transfer` logs:

```
block 140071360  WBNB.approve(0x1b81D678…eB14 SwapRouter, 1000000000000000000)   # exactly 1 WBNB
block 140071361  SwapRouter.exactInputSingle(...)  selector 0x414bf389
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
  "amountOut": "431.567567853591754225",
  "routes": {
    "V2": "431.177506356274911071",
    "V3 0.01%": "431.567567853591754225",
    "V3 0.05%": "431.181730434939354286",
    "V3 0.25%": "429.955179132788995619",
    "V3 1.0%": "79.136914973317501085"
  }
}

== 4. Agent signs a SwapIntent (EIP-712): 1 WBNB -> USDT, 0.5% max slippage
{
  "intent": {
    "tokenIn": "0xbb4CdB9CBd36B01bD1cBaEBF2De08d9173bc095c",
    "tokenOut": "0x55d398326f99059fF775485246999027B3197955",
    "amountIn": "1000000000000000000",
    "minAmountOut": "429409730014323795453",
    "nonce": "11744110179541827031",
    "deadline": 1797600034
  },
  "signature": "0xceb5e7d9d2d70d4da5561a7e102859b2c726ea7ae76ac0b8052095a0a5717779311802ffa1d09e9ffbbedfd70e4d5aac59e3a9ad5fd9f7ad547625cc975aa5d51b",
  "route": "V3 0.01%",
  "quotedOut": "431.567567853591754225"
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
  "quotedOut": "431.567567853591754225",
  "minAmountOut": "429.409730014323795453",
  "realizedOut": "431.567567853591754225",
  "txHash": "0x0b3f4fe83f5ea8d7549695396e44e3106e2a6b0b85db6b560a9a7751e0ee92f5",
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
  "quotedOut": "431.545686759896160798",
  "minAmountOut": "429.409730014323795453",
  "realizedOut": null,
  "txHash": null,
  "reasons": "nonce 11744110179541827031 was already used (replay)"
}
✓ replay BLOCKED (nonce)

== 8. Agent signs 5 WBNB -> USDT (policy cap is 2 WBNB per trade)
{
  "status": "BLOCKED",
  "amountIn": "5",
  "tokenIn": "WBNB",
  "tokenOut": "USDT",
  "route": "V3 0.01%",
  "quotedOut": "2157.509656141233837103",
  "minAmountOut": "2146.722107860527667917",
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
  "minAmountOut": "429.387958326096679994",
  "realizedOut": null,
  "txHash": null,
  "reasons": "signature does not match this intent: recovered 0x7FaE50CDf9e1e545fE68737673EF44DcFDAA126d, expected 0xf39Fd6e51aad88F6F4ce6aB8827279cffFb92266 (a field was changed after signing, or another key signed it)"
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
    "txHash": "0x0b3f4fe83f5ea8d7549695396e44e3106e2a6b0b85db6b560a9a7751e0ee92f5",
    "logIndex": 1,
    "blockNumber": 140071361,
    "token": "WBNB",
    "fromAddr": "0xf39Fd6e51aad88F6F4ce6aB8827279cffFb92266",
    "toAddr": "0x172fcD41E0913e95784454622d1c3724f546f849",
    "amount": "1"
  },
  {
    "txHash": "0x0b3f4fe83f5ea8d7549695396e44e3106e2a6b0b85db6b560a9a7751e0ee92f5",
    "logIndex": 0,
    "blockNumber": 140071361,
    "token": "USDT",
    "fromAddr": "0x172fcD41E0913e95784454622d1c3724f546f849",
    "toAddr": "0xf39Fd6e51aad88F6F4ce6aB8827279cffFb92266",
    "amount": "431.567567853591754225"
  }
]
✓ swap transfers indexed after 1s

== 12. Balances after
{
  "BNB": "9996.999753177",
  "WBNB": "2",
  "USDT": "431.567567853591754225",
  "USDC": "0",
  "BUSD": "0",
  "CAKE": "0"
}
```

</details>

## REST API

| Method | Path | Purpose |
|---|---|---|
| GET | `/api/wallet` | Address, chain id, policy |
| GET | `/api/wallet/balances` | BNB and allowlisted token balances |
| GET | `/api/wallet/transfers` | Indexed ERC-20 transfers to and from the wallet |
| GET | `/api/quote?tokenIn=WBNB&tokenOut=USDT&amount=1` | V2 and every V3 fee tier, plus the best route |
| POST | `/api/intents` `{tokenIn, tokenOut, amount, slippageBps}` | Build and sign a SwapIntent (nothing is executed) |
| POST | `/api/intents/execute` `{intent, signature}` | Run the checks above, then swap |
| GET | `/api/trades` | Audit log: FILLED, BLOCKED and FAILED attempts |
| POST | `/api/signatures/check` (raw EIP-712 JSON) | `LOW` / `MEDIUM` / `HIGH` with reasons |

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
- **`PolicyEngineTest`:** a clean intent passes; over cap, expired deadline, too much slippage and replayed nonce are each blocked with the exact reason.
- **`SignatureGuardTest`:** [`demo/permit2-drainer.json`](demo/permit2-drainer.json) is HIGH, and an AgentWallet SwapIntent is LOW.

CI runs `mvn -B test` on every push.

## Known limits

- **Fork only.** The key is Anvil account #0, in plain config. There is no KMS, HSM or key rotation, and it has not been run on mainnet.
- **One key does two jobs.** It signs intents and sends transactions. In production the agent's signing key would be a separate, scoped session key.
- **Single-hop routes only:** one V2 pair or one V3 pool. No multi-hop, no split routes, and no gas-aware route choice.
- **Slippage is checked against the pool's own spot quote.** There is no TWAP or oracle, so a manipulated pool shifts both sides. On mainnet, transactions would go through the public mempool with no private relay.
- **Caps are per trade, in token units.** There are no daily or rolling limits and no USD-denominated caps.
- **A failed swap still burns its nonce.** This is deliberate (fail closed): the agent signs a new intent.
- **SignatureGuard knows only the Permit / Permit2 family and its own intents.** Any other typed data is MEDIUM ("unrecognised"). It does not decode `personal_sign`, Seaport orders or `setApprovalForAll` transactions.
- **The transfer indexer's cursor is in memory and starts at the chain head on boot.** Transfers made while the service is down are not backfilled, and native BNB transfers are not indexed.
- **One wallet, and sends are serialised by a single lock.**
- **No authentication on REST or MCP.** The server binds to `127.0.0.1`; keep it there.

## License

[MIT](LICENSE)
