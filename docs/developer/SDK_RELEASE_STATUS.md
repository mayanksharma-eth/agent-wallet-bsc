# SDK release — mandate-fund-sdk 0.3.0

Published on npm and independently verified from a fresh registry installation
on 2027-01-01. The install name remains Mandate-only:

```sh
npm install mandate-fund-sdk@0.3.0
```

- [npm package](https://www.npmjs.com/package/mandate-fund-sdk/v/0.3.0)
- [Matching release and exact archive](https://github.com/mayanksharma-eth/agent-wallet-bsc/releases/tag/sdk-v0.3.0)
- Source commit: `25a2dae9088f238e798fc12fe84d73c146041a3d`.
- Registry integrity and the fresh consumer lockfile match the tested archive.
- 26 offline tests pass; two separately enabled integration tests are skipped in
  that count. All five CI jobs pass, including SDK checks on Node 20, 22 and 24.
- The fresh registry consumer passed all six provider-adapter regressions, ESM
  exports, public provider example types and a live HTTPS guest policy rejection.
- MIT license, ESM and strict TypeScript declarations; no runtime dependencies.

Version 0.3 exports `createEip1193Adapter` and `createPrivyAdapter`. They consume a
supplied wallet provider, bind one account on chain 31337, validate the exact
unexpired SwapIntent schema, check account/network before and after signing,
and bind ownership proofs to the expected origin, purpose and lifetime.

Privy compatibility means a wallet supplied by an existing authenticated Privy
integration; no hosted account provisioning or hosted Privy integration test is
claimed. Earlier [real-fork supplied-provider settlement evidence](provider-adapter-local-verification.json)
uses the same adapter implementation shipped here. SDK 0.3 itself has no Safe/ERC-1271
or order lifecycle methods. The backend now exposes enabled Safe and tenant order
HTTP/MCP interfaces; the session order UI and typed HTTP companion are documented
in TENANT_ORDERS.md. CoW fork execution and mainnet remain unavailable.

[Registry verification](sdk-0.3-registry-verification.json) records the archive
integrity, source and publication/verification times. [Release procedure](../../sdk/RELEASING.md)
uses immutable tested archives. Existing SDK 0.1 and 0.2 releases remain unchanged.

Portal documentation is deployed at landing commit
`7adc9d54b60152f699857b5ee8f26e223507ca0f`. Vercel deployment, lint, production
build and 21 landing tests passed. Public homepage, SDK/provider availability
and API-reference version content were independently checked.

## Final order UI and documentation rollout

The repository now includes `sdk/examples/orders-http.ts`, compiled alongside SDK
examples. This companion is not an exported SDK API and does not change the
immutable npm 0.3 archive. Its explicit read-only entry point inspects capabilities
and optionally lists owned orders; financial methods require supplied persisted
keys, separate wallet review and explicit activation consent. New backend-only
scopes such as executions:reconcile can be selected in the developer account UI
or provisioned through HTTP; older SDK scope enums are unchanged.
