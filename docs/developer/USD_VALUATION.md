# USD input budgets

USD limits are application constraints on the private fork, chain 31337. They
value the maximum authorized **input**, excluding gas and fees, using read-only
BSC chain 56 oracle observations. No mainnet transaction is signed or sent.
They do not guarantee a fiat execution price or value a portfolio continuously.

`maxTradeUSD` and `dailyLimitUSD` accept exact non-negative decimal strings with
at most six fractional digits. Null disables that constraint. They live beside
dailyTokenCap and allowlists at the versioned constraints endpoint. Basic policy
configuration and the published 0.1 SDK remain compatible. New SDK methods are
in 0.2 source until that version's own registry publication is verified.

Set MANDATE_USD_RPC_URL to an HTTPS BSC read RPC, or leave it empty to disable
valuation. Compose defaults to the [official BSC public RPC](https://docs.bnbchain.org/bnb-smart-chain/developers/json_rpc/json-rpc-endpoint/).
Packaged feed metadata in `src/main/resources/usd-feeds.json` was checked against
Chainlink's [reference directory](https://reference-data-directory.vercel.app/feeds-bsc-mainnet.json)
on 2027-01-01 and against actual contract metadata. An optional MANDATE_USD_FEEDS
JSON override is operator configuration, never request input.

Coverage is BNB, canonical wrapped BNB using the BNB reference, USDT, USDC and
CAKE. BUSD is intentionally uncovered. Stablecoins use their actual feed answer,
never an assumed dollar peg. Packaged stablecoin feeds are capped reference
feeds; answers at or above their documented upper bound are rejected. Feed
selection and operating assumptions still require operator monitoring; see
[Chainlink's feed selection guidance](https://docs.chain.link/data-feeds/selecting-data-feeds).

Every new observation verifies chain 56 and a recent block, pins metadata and
latestRoundData reads to that block number, checks expected description/decimals,
a positive complete round, monotonic round metadata, valid update/start times,
and wall-clock freshness. Freshness is 60 seconds for BNB, 120 for CAKE and 1200
for USDT/USDC. A recent block is required within 30 seconds. Positive observations
are cached for at most 10 seconds while their feed freshness still holds. Prices
are RPC observations, not independent or cryptographic proofs. No DEX-price,
fixed-peg or stale-price fallback is used. Feed semantics follow Chainlink's
[API reference](https://docs.chain.link/data-feeds/api-reference).

Input value is rounded **up** to integer micro-USD. The durable reservation is
admitted under the policy row lock with the intent transition. After route
quotes and immediately before the first wallet side effect, a fresh price must
pass again; the reservation can increase to the largest observed authorized-input
value and never decreases on a price move. A known pre-send rejection releases
it; unknown outcomes retain it. FILLED/PARTIAL commit the conservative maximum.
`spendingAdmission` on intent/receipt responses includes current state, exact raw
input, peak USD reservation and the latest admitted feed/block/round observation.
The latest observation's value can be below the peak reservation.

The daily ledger sums current UTC-day committed admissions and all unresolved
holds, across input tokens. It never invents values for earlier admissions made
without USD accounting. Enabling daily USD limits with unvalued current-day or
held history blocks new USD-constrained execution until that history no longer
counts or is reconciled from evidence. Per-trade USD limits alone can still
check new inputs. Reconfiguring or incrementing a policy version does not erase
its history. Budgets apply per policy; they are not a wallet-wide restriction on
other policies or external wallet software.
