#!/usr/bin/env bash
# End-to-end demo on a local BSC fork. Needs: anvil on :8545, the app on :8080, curl, jq, cast.
# Exits non-zero if any step does not produce the expected result.
set -euo pipefail
cd "$(dirname "$0")"

API=${API:-http://localhost:8080}
RPC=${RPC:-http://127.0.0.1:8545}
ANVIL0_KEY=0xac0974bec39a17e36ba4a6b4d238ff944bacb478cbed5efcae784d7bf4f2ff80 # Anvil account #0, public test key
WBNB=0xbb4CdB9CBd36B01bD1cBaEBF2De08d9173bc095c
export FOUNDRY_DISABLE_NIGHTLY_WARNING=1

step() { printf '\n\033[1m== %s\033[0m\n' "$*"; }
get() { curl -sS "$API$1"; }
post() { curl -sS -X POST "$API$1" -H 'content-type: application/json' --data "$2"; }
sign() { curl -sS -X POST "$API/api/intents/$(jq -r .id <<<"$1")/sign" -H "X-Owner-Token: ${OWNER_TOKEN:-}"; }   # the user's signature, never the agent's
expect() { # expect <json> <jq-filter> <value> <label>
  local got; got=$(jq -r "$2" <<<"$1")
  if [[ "$got" == "$3" ]]; then printf '\033[32m✓ %s\033[0m\n' "$4"; else printf '\033[31m✗ %s: expected %s, got %s\033[0m\n' "$4" "$3" "$got"; exit 1; fi
}
trade_view='{status, amountIn, tokenIn, tokenOut, route, quotedOut, minAmountOut, realizedOut, txHash, reasons}'

step "1. Agent wallet and policy"
get /api/wallet | jq

step "2. Fund the fork: wrap 3 BNB into WBNB (cast, Anvil account #0)"
cast send "$WBNB" 'deposit()' --value 3ether --private-key "$ANVIL0_KEY" --rpc-url "$RPC" >/dev/null
get /api/wallet/balances | jq

step "3. Quote 1 WBNB -> USDT across every PancakeSwap and Uniswap pool (V2 and each V3 fee tier)"
get '/api/quote?tokenIn=WBNB&tokenOut=USDT&amount=1' | jq

step "4. Agent drafts a SwapIntent: 1 WBNB -> USDT, 0.5% max slippage. The user signs it (EIP-712)"
DRAFT=$(post /api/intents '{"tokenIn":"WBNB","tokenOut":"USDT","amount":"1","slippageBps":50}')
jq <<<"$DRAFT"; expect "$DRAFT" 'has("signature")' false "the draft carries no signature"
SIGNED=$(sign "$DRAFT")
jq <<<"$SIGNED"
EXEC=$(jq -c '{intent, signature}' <<<"$SIGNED")
R=$(sign "$DRAFT"); expect "$R" '.error | startswith("no unsigned swap draft")' true "a draft is signed only once"

step "5. Check the agent's own SwapIntent with the signature guard"
TYPED=$(jq -c --argjson chain "$(get /api/wallet | jq .chainId)" '{types: {EIP712Domain: [{name:"name",type:"string"},{name:"version",type:"string"},{name:"chainId",type:"uint256"}],
  SwapIntent: [{name:"tokenIn",type:"address"},{name:"tokenOut",type:"address"},{name:"amountIn",type:"uint256"},
  {name:"minAmountOut",type:"uint256"},{name:"nonce",type:"uint256"},{name:"deadline",type:"uint256"},
  {name:"allowPartialFill",type:"bool"}]},
  primaryType: "SwapIntent", domain: {name:"AgentWallet", version:"1", chainId:$chain}, message: .intent}' <<<"$SIGNED")
R=$(post /api/signatures/check "$TYPED"); jq <<<"$R"; expect "$R" .risk LOW "own SwapIntent is LOW risk"

step "6. Execute: verify signature + nonce, policy, exact approval, simulate, send"
R=$(post /api/intents/execute "$EXEC"); jq "$trade_view" <<<"$R"; expect "$R" .status FILLED "swap FILLED"
TX=$(jq -r '.txHash | split(",")[0]' <<<"$R")   # a split trade has one tx per leg

step "7. Replay the same signed intent"
R=$(post /api/intents/execute "$EXEC"); jq "$trade_view" <<<"$R"; expect "$R" .status BLOCKED "replay BLOCKED (nonce)"

step "8. Agent drafts 5 WBNB -> USDT and the user signs it (policy cap is 2 WBNB per trade)"
BIG=$(sign "$(post /api/intents '{"tokenIn":"WBNB","tokenOut":"USDT","amount":"5"}')" | jq -c '{intent, signature}')
R=$(post /api/intents/execute "$BIG"); jq "$trade_view" <<<"$R"; expect "$R" .status BLOCKED "5 WBNB BLOCKED (per-trade cap)"

step "9. Tamper with a signed intent: raise amountIn from 1 to 1.5 WBNB after signing"
TAMPERED=$(sign "$(post /api/intents '{"tokenIn":"WBNB","tokenOut":"USDT","amount":"1"}')" \
  | jq -c '{intent: (.intent | .amountIn = "1500000000000000000"), signature}')
R=$(post /api/intents/execute "$TAMPERED"); jq "$trade_view" <<<"$R"; expect "$R" .status BLOCKED "tampered intent BLOCKED (signature)"

step "10. A dApp asks the agent to sign a Permit2 approval (demo/permit2-drainer.json)"
R=$(curl -sS -X POST "$API/api/signatures/check" -H 'content-type: application/json' --data @permit2-drainer.json)
jq <<<"$R"; expect "$R" .risk HIGH "Permit2 drainer is HIGH risk"

step "11. Transfers indexed from chain logs (/api/wallet/transfers)"
for i in $(seq 1 15); do
  T=$(get /api/wallet/transfers); [[ $(jq --arg tx "$TX" '[.[] | select(.txHash==$tx)] | length' <<<"$T") -ge 2 ]] && break; sleep 1
done
jq --arg tx "$TX" '[.[] | select(.txHash==$tx)]' <<<"$T"
expect "$(jq --arg tx "$TX" '[.[] | select(.txHash==$tx)] | length >= 2' <<<"$T")" . true "swap transfers indexed after ${i}s"

step "12. Balances after"
get /api/wallet/balances | jq

step "13. Load an address into the demo wallet (fork only): it now holds that address's BNB and tokens"
WHO=${LOAD_ADDRESS:-0xF977814e90dA44bFA03b6295A0616a897441aceC}   # a public Binance address on BSC; only its balances are read
WALLET=$(get /api/wallet | jq -r .address)
R=$(curl -sS -X POST "$API/api/wallet/load?address=$WHO" -H "X-Owner-Token: ${OWNER_TOKEN:-}"); jq <<<"$R"
same() { expect "$([[ "$1" == "$2" ]] && echo true || echo false)" . true "$3 ($1)"; }   # big integers compared as text, not by jq
bal() { cast call "$1" 'balanceOf(address)(uint256)' "$2" --rpc-url "$RPC" | cut -d' ' -f1; }
for t in $WBNB 0x55d398326f99059fF775485246999027B3197955 0x8AC76a51cc950d9822D68b83fE1Ad97B32Cd580d \
         0xe9e7CEA3DedcA5984780Bafc599bD69ADd087D56 0x0E09FaBB73Bd3Ade0a17ECC321fD13a19e81cE82; do   # WBNB USDT USDC BUSD CAKE
  same "$(bal "$t" "$WALLET")" "$(bal "$t" "$WHO")" "wallet holds what $WHO holds of $t"
done
same "$(cast balance "$WALLET" --rpc-url "$RPC")" "$(cast balance "$WHO" --rpc-url "$RPC")" "wallet holds its BNB"
