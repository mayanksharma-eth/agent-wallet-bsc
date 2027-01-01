# SDK release — mandate-fund-sdk 0.1.0

Published on npm on 2026-12-30 and independently verified from the registry on
2027-01-01. Install with:

```sh
npm install mandate-fund-sdk
```

- [npm package](https://www.npmjs.com/package/mandate-fund-sdk)
- Source commit: `f20eecb915653b846799f51c55f08ef91cc5bdcf`.
- The registry integrity matches the exact tested release tarball.
- A fresh consumer installed the registry version, created a guest policy session
  against the deployed HTTPS API, and obtained a real over-limit rejection.
- MIT license, ESM and TypeScript declarations, no runtime dependencies.
- Distribution contents, consumer import/types and the SDK tests passed on Node
  20, 22 and 24 in CI. Signed fork wrap/swap integration passed before release.

[Registry verification](sdk-registry-verification.json) records the integrity and
publication/verification timestamps. [Release procedure](../../sdk/RELEASING.md)
describes future releases; never replace an already-published version.

This release supports the implemented fork sandbox API, chain 31337. Wallet
funding, credential self-service, tenant orders and additional policy controls are
tracked separately in the remaining implementation roadmap. The published SDK
never bypasses wallet signatures, tenant ownership or execution policy checks.
