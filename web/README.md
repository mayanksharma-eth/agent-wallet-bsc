# Disposable browser wallet for the private sandbox

Build with `npm ci --ignore-scripts && npm test && npm run build`.
`ethers` provides key generation and standard EIP-191/EIP-712 signing; no custom
signature algorithm is implemented. The compiled self-hosted bundle and all
included dependency licenses are checked into the backend's static resources.
CI rebuilds them and checks that they match.

A fresh test key stays in a closure in page memory. The provider has no private
key export/import, storage, direct transaction-send or arbitrary-message signing
method. Every signature needs a review callback and checks the actual RPC's
chain 31337, first-party funding-message context or exact AgentWallet intent
schema. The sandbox callback requires a real user click in its review dialog.
Reloading loses the test key; never send real assets to its address.

Five tests cover signature correctness with the established library, explicit
approval and decline, mainnet/foreign-domain/type rejection, unsupported sends
and disposal. The WebSocket dependency is pinned to its patched version even
though it is not part of the browser wallet's self-hosted build. This is tested
sandbox software, not an independent wallet-security audit.
