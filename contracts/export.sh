#!/usr/bin/env bash
# Copies MandateOrders' creation bytecode into the app, which deploys it with CREATE2 when the fork lacks it, and
# DryRun's runtime bytecode, which the app only ever uses inside an eth_call.
# Run after any change to contracts/src. foundry.toml leaves the metadata hash out, so the output depends on the source only.
set -euo pipefail
cd "$(dirname "$0")"
export FOUNDRY_DISABLE_NIGHTLY_WARNING=1
forge inspect MandateOrders bytecode > ../src/main/resources/MandateOrders.bin
forge inspect DryRun deployedBytecode > ../src/main/resources/DryRun.bin
echo "wrote src/main/resources/MandateOrders.bin ($(( ($(wc -c < ../src/main/resources/MandateOrders.bin) - 3) / 2 )) bytes)"
