#!/bin/sh
# Keeps the public demo usable. Every RESET_MINUTES it re-forks Anvil at the latest BSC block (free RPCs keep
# only about an hour of state), wraps 10 BNB into WBNB for the demo wallet, and quotes the common pairs and reads
# every oracle pool's TWAP once, so the first visitor's swap or order does not wait for the fork to fetch pool
# state. Uses Anvil's unlocked test account #0.
set -u
RPC=http://anvil:8545
APP=http://app:8080
WALLET=0xf39Fd6e51aad88F6F4ce6aB8827279cffFb92266
WBNB=0xbb4CdB9CBd36B01bD1cBaEBF2De08d9173bc095c

rpc() { curl -s --max-time 120 -H 'Content-Type: application/json' -d "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"$1\",\"params\":$2}" "$RPC"; }

until rpc eth_chainId '[]' | grep -q result; do sleep 2; done
first=1
while :; do
  if [ "$first" = 0 ]; then
    # A failed reset leaves the old fork, whose state the RPC soon prunes, so every read then fails: retry.
    until rpc anvil_reset "[{\"forking\":{\"jsonRpcUrl\":\"$FORK_URL\"}}]" | grep -q '"result"'; do
      echo "re-fork failed; retrying in 15s"; sleep 15
    done
  fi
  first=0
  echo "fork at block $(rpc eth_blockNumber '[]' | sed 's/.*"result":"\([^"]*\)".*/\1/' | xargs printf '%d')"
  rpc eth_sendTransaction "[{\"from\":\"$WALLET\",\"to\":\"$WBNB\",\"value\":\"0x8ac7230489e80000\",\"data\":\"0xd0e30db0\"}]" | grep -q result \
    && echo "demo wallet funded: +10 WBNB"
  until curl -sf -o /dev/null "$APP/api/wallet"; do sleep 3; done
  for out in USDT USDC CAKE; do curl -s -o /dev/null --max-time 180 "$APP/api/quote?tokenIn=WBNB&tokenOut=$out&amount=1"; done
  # USDC -> CAKE pays most through a hub, so this warms the two-hop pools too (78 s cold on the live fork, under 1 s warm)
  curl -s -o /dev/null --max-time 180 "$APP/api/quote?tokenIn=USDC&tokenOut=CAKE&amount=100"
  # every oracle pool's TWAP, read as an order draft reads it, so the first limit or stop-loss doesn't hit a cold fork
  curl -s -o /dev/null --max-time 300 "$APP/api/orders/oracles"
  echo "pools and oracles warmed; next reset in $RESET_MINUTES minutes"
  sleep $((RESET_MINUTES * 60))
done
