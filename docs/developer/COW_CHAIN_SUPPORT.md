# CoW chain-support assessment — 2027-01-01

The [official network directory](https://docs.cow.fi/reference/networks-and-deployments)
lists BNB Chain 56 and the BNB production/staging API bases. A read-only request to
`https://api.cow.fi/bnb/api/v1/version` returned the version recorded in
[cow-chain-assessment.json](cow-chain-assessment.json). That confirms endpoint
routing, not liquidity, a private-fork solver or readiness to submit an order.

Mandate execution remains on private fork 31337. No orderbook/solver service for
that fork is verified, so CoW stays unavailable and no approval/signature/order
submission adapter is exposed. Staging on BNB mainnet still uses real assets.
A future integration needs a separately authorized supported test environment or
verified private services, followed by settlement bytecode, domain and vault
relayer checks. This assessment does not authorize new mainnet execution.
