#!/usr/bin/env bash
# Interview-day launcher for the chat demo. Start Anvil and the app first (README "Chat demo").
# Tops the shared demo wallet up to 10 WBNB, then opens a free Cloudflare quick tunnel to the app
# and prints its public https URL. Ctrl-C closes the tunnel.
set -euo pipefail

API=${API:-http://127.0.0.1:8080}
RPC=${RPC:-http://127.0.0.1:8545}
ANVIL0_KEY=0xac0974bec39a17e36ba4a6b4d238ff944bacb478cbed5efcae784d7bf4f2ff80   # Anvil account #0, a public test key: fork only
WBNB=0xbb4CdB9CBd36B01bD1cBaEBF2De08d9173bc095c

curl -sf "$API/api/wallet" >/dev/null || { echo "The app is not answering at $API. Start Anvil and the app first."; exit 1; }

have=$(curl -sf "$API/api/wallet/balances" | jq -r '.WBNB | tonumber | floor')
if (( have < 10 )); then
  cast send "$WBNB" 'deposit()' --value "$((10 - have))ether" --private-key "$ANVIL0_KEY" --rpc-url "$RPC" >/dev/null
fi
echo "Demo wallet: $(curl -sf "$API/api/wallet/balances" | jq -c .)"

# A fresh fork fetches each pool's state from the upstream RPC the first time it is quoted, which can take a minute.
# Quote once now so the first chat swap doesn't wait for it.
echo "Warming the fork's pool cache..."
for amount in 1 100; do curl -sf "$API/api/quote?tokenIn=WBNB&tokenOut=USDT&amount=$amount" >/dev/null || true; done

command -v cloudflared >/dev/null || { echo "Install cloudflared first: brew install cloudflared"; exit 1; }
echo "While the tunnel is open, anyone with its URL can use the chat and the REST API on this fork. (MCP over SSE does not pass through quick tunnels.)"
echo "Share the https://...trycloudflare.com URL printed below."
exec cloudflared tunnel --url "$API"
