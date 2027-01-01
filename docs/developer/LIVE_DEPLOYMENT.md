# Public sandbox deployment — 2026-12-30

The existing backend and connected landing are deployed publicly:

- [Policy playground](https://www.mandate.fund/#policy-playground)
- [Trading demo](https://demo.mandate.fund/)
- [API health](https://demo.mandate.fund/v1/health)
- [Developer documentation](https://www.mandate.fund/docs)
- [OpenAPI](https://demo.mandate.fund/v1/openapi.json)
- [SDK source](https://github.com/mayanksharma-eth/agent-wallet-bsc/tree/main/sdk)

## Verified against the public deployment

`scripts/test-deployed-sandbox.mjs` exercised the public HTTPS landing and backend
using the real TypeScript SDK. A private SSH-forwarded RPC was used only to fund
a newly generated disposable fork address and inspect receipts. The test refuses
any chain other than 31337 and never logs credentials, keys or signatures.

- Landing → one-use opaque handoff → actual rejected policy request: 3,906 ms
  for this observation, including redemption and policy retrieval. This is not
  a latency guarantee. A permitted request also passed preflight.
- The session policy refused guest modification (403); a second session could
  not read its policy or intent (404). Reusing the handoff failed.
- A 0.02 BNB wrap simulated, accepted the external EIP-712 signature, and settled
  FILLED with 0.02 WBNB received and 45,038 observed transaction gas.
- A 0.01 WBNB→USDT swap followed the same lifecycle and settled FILLED with
  4.588166950445460933 USDT received and 201,853 observed transaction gas.
- Both receipts' transaction hashes, block hashes, successful status and gas
  matched the private fork RPC. Swap evidence included the approval transaction.
- Replaying each original idempotency key returned the original result; a fresh
  execution attempt was refused (409).
- Public RPC reads reported chain 31337 and public transaction submission was
  refused. Health, capabilities, authentication, exact CORS, sandbox CSP/frame
  restrictions and OpenAPI checks passed.
- Native Chrome verified the actual public CTA, imported configuration, fragment
  removal and backend rejection. Full mobile visual review and extension-wallet
  signing were not performed; signed transactions were tested through the SDK.

The sanitized result is [deployment-verification.json](deployment-verification.json).
The keeper periodically resets this private fork, so these hashes are historical
test observations and will cease to resolve after reset.

Local release validation passed: 66 Java tests, 20 landing tests, SDK type/example
checks and all 13 SDK tests with the live local fork test enabled. The existing
18 contract tests passed against the local fork; contracts were unchanged.
Landing lint and optimized production build passed.

## Deployment and recovery

The backend uses the existing single-server Compose project `mandate-demo`, its
existing H2 volume, private Anvil container, keeper and Cloudflare tunnel. Only
the application image was rebuilt/recreated. No domain, tunnel, credential or
contract deployment was changed. The application binds to loopback through the
existing `server.override.yml`; privileged RPC remains private.

Before cutover, the previous image was tagged for rollback, the source directory
was archived, and the app was stopped briefly for a consistent H2 copy. Private
backups are under `~/mandate-backups/<release>/`; source archives and checksums
are under `~/mandate-releases/`. Backups include deployment secrets and must not
be published or made world-readable.

Recovery uses the saved image and original Compose files with the same project
name and volume. Stop only `app`, preserve a new database copy, restore the
previous source configuration, tag the saved image back to `mandate-demo-app`,
then start only `app` without building or touching Anvil/keeper. Check health and
logs before considering any database restoration; do not reset the database or
fork as part of an ordinary app rollback.

Landing publication uses the existing GitHub `main` → Vercel production
integration. Its successful deployment status and the public domain were checked.
The anonymous onboarding proxy defaults to the existing first-party demo origin;
local development can override it. Existing email-provider settings are preserved.

## Remaining availability boundaries

This is a public **fork sandbox**, not mainnet execution infrastructure. Guest sessions can now create a disposable browser wallet or connect an
external EOA and request ownership-proven fork funding. Every financial intent
still requires a separate explicit signature. The original
shared trading demo remains available separately.

The SDK is published as `mandate-fund-sdk@0.1.0`; registry installation and the
public guest quickstart were verified. Source remains available to build locally.
Developer app keys now support wallet ownership sign-in and self-service scoped
creation/revocation. The public playground uses policy-locked guest credentials. Aggregate analytics
remain disabled. Tenant orders, USD/daily limits, Safe, Privy and CoW adapters are
not implemented. See [DELIVERY.md](DELIVERY.md) for the full limitations.


## Onboarding follow-up — 2027-01-01

Backend `c8ddd9ae3366553cbcfecc5ced9e5c465038bf83` was deployed with a consistent
H2 backup and rollback image. Public funding, EOA ownership sign-in and scoped
key management are enabled. The private fork, keeper and Cloudflare tunnel kept
running. A temporary workstation-only SSH ingress rule was removed after use;
no credential was rotated and the original network rules were preserved.

All 76 Java tests passed, SDK source/example checks and 15 offline tests passed,
and five browser-wallet tests passed. The two optional SDK integrations were
not counted as offline passes. CI passed on Node 20, 22 and 24 and rebuilt the
self-hosted wallet bundle reproducibly. Landing lint, 20 tests and production
build passed; Vercel deployed `9fb3c10a402d5913226622fff1117df361f19f58`.

The public onboarding check verified sign-in proof replay refusal, scoped app-key
use, metadata without secrets, immediate revocation, management sign-out, isolated
funding with actual receipts, funding admission replay/refusal, and separately
signed wrap and swap settlement with exact gas evidence. A second check ran the
actual compiled browser-wallet bundle against the public API and settled a funded
swap. It used a browser-like JS context with explicit test approval callbacks;
this is not a DOM/mobile test. Native browser review was paused when the user
was actively using Chrome.

See [onboarding verification](onboarding-public-verification.json),
[compiled-wallet verification](browser-wallet-public-verification.json), and
[the account/funding guide](ONBOARDING.md). The matching SDK additions are in
source 0.2; npm 0.1.0 remains the verified published package until the next release.


## Daily token and provider policy rollout — 2027-01-01

Backend `6868eb1d547eeba9332aca8580e71b55b221d5ca` is deployed as
`mandate-policy-20270101T070617Z`, with archive SHA-256
`ef5a1707b85ee15126266f87fbbc533a81801edc2776c0c5938f1a636a15d270`.
Image: `sha256:9c3c0f4aa51c14f5e2b9da2280923be43e963c5c0b4938dfe382f337ade9f01f`.
A consistent H2 backup and rollback image preceded app recreation; private Anvil,
keeper, tunnel and credentials were preserved. All five CI jobs passed.

[Public policy verification](policy-public-verification.json) confirms real
funding, idempotent settled wrap, second admission rejection without sending,
actual allowlisted DEX swap and exact daily ledger. Landing `7a5197e` deployed
through its existing Vercel integration. Temporary exact-workstation SSH ingress
was removed after deployment, preserving other rules.


## USD budgets and public browser verification — 2027-01-01

Backend `23f3d0b27af267af31bb2daf00b22def9b8ca30c` is deployed as `mandate-usd-20270101T072150Z`.
Archive SHA-256: `b70ff813ddffafbd4d8d27558157d683e9aebf3eeddadcd5ed969e4a583a6a99`.
Image: `sha256:679836cf430423c0964717028d8accf3994ed8b4bd67b70b72ae91918f2fb18f`.
All five CI jobs passed. The consistent database backup, private fork, keeper,
tunnel and existing credentials were preserved; the temporary SSH rule was
removed and a fresh OCI read confirmed zero matching rules.

[Public USD verification](usd-public-verification.json) confirms real funded
fork settlement, independently matched read-only BSC feed answer/block and
second USD admission rejection without sending. The exact tested SDK 0.2 tarball
also passed a fresh installed consumer against live USD metadata, locked
constraints and an actual oracle-valued rejection. Registry publication remains
pending npm authentication; npm 0.1.0 remains the published version until its
successor is independently verified.

Landing `7b8cd18` is deployed through the existing Vercel integration.
[Public browser verification](browser-ui-public-verification.json) used an
isolated headless Chrome profile, not the user's active Chrome session. Actual
1440px desktop and 390px mobile DOM checks passed, including locked constraints,
over-limit rejection, cancellation, trusted signature approval, separate-account
funding, simulation, actual allowed-provider settlement, USD evidence and the
committed ledger. No page errors or horizontal overflow were observed. Screenshots
were visually inspected; this is browser testing, not an independent audit.


## Tenant order rollout — 2027-01-01

Backend `e6890f604991aebad5575c18ed8c8f3b968e0375` is deployed as `mandate-orders-20270101T125555Z`.
Archive SHA-256: `2fa239d195441eeb8b530287358d01c3ea0082cd0c1c30aec5e02751b747877f`.
Image: `sha256:aac93af81ff71d222694d41af7805ebdeb9560423bd2947cb7c0c0840a833d1c`. All five CI jobs passed; 106 Java tests pass.
Only app was recreated, after a consistent H2 backup and a rollback image tag.
The existing private Anvil, keeper, tunnel and credentials were preserved.

Tenant LIMIT and STOP_LOSS orders are enabled in public capabilities. The
[public verification](orders-public-verification.json) confirms external Permit2
witness signatures, exact-input activation, wallet-signed nonce invalidation,
idempotent cancellation replay, actual existing-contract solver fill and shared
token/USD accounting. A separate guest could not read, authorize or cancel the
first tenant's order. Legacy shared-demo lists exclude these orders.

Read-only RPC verification independently matched all receipts and block hashes,
exact cancellation calldata, consumed Permit2 nonce bits, the Filled event's
signer/nonce/input/minimum, and zero remaining Permit2 allowance. Local full-app
restart preserved order states, evidence and spending. These are functional fork
tests and historical observations, not an independent audit.

[HTTP lifecycle](TENANT_ORDERS.md) documents scopes, signatures, feature flags,
expiry and uncertain states. Published SDK `mandate-fund-sdk@0.2.0` remains
immutable and has no order methods. The current order integration uses HTTP.

For feature rollback after tenant orders exist, disable
`MANDATE_DEVELOPER_ORDERS_ENABLED` using this release's app image and preserve the
current database/evidence. Do not restore an older app lacking scoped-order
isolation against a database containing tenant orders. Disabling the feature
does not revoke signatures already issued; inspect and resolve active orders.


Portal `57a0516517d5c43f507ec336b397fbca249c8f68` is deployed through the existing
Vercel integration. Lint, optimized production build and all 21 landing tests
passed. Public `/`, `/docs` and `/docs/api` were checked for the live tenant-order
availability text and generated lifecycle endpoints. The backend evidence commit
`ced0191` passed all five CI jobs.

The remote environment file matches its protected pre-release backup; a
consistent nonempty H2 backup and private backup directory were verified. The
temporary exact-workstation SSH rule was removed; a fresh OCI read confirmed zero
matching rules. Local review app and newly created test nodes were stopped after
saving fork state. Pre-existing local nodes and public services were preserved.

## Remaining roadmap release — 2027-01-01

Backend `bf10cbd930b9e4e2b98c45d6727e358c8a981cfe` was deployed as
`mandate-roadmap-20270101T143300Z`. Image identity, archive checksum, backup and
preserved-services checks are in [roadmap-deployment-verification.json](roadmap-deployment-verification.json).
The app was recreated after a consistent H2 backup; Anvil, keeper, tunnel and
operator environment were preserved. Safe, tenant MCP, reconciliation, live DB
retention and operator monitoring are enabled. Legacy demo MCP remains disabled.

Validation: 136 Java tests, seven pure checkpoint contract tests and six CI jobs
passed. Real local EOA/order/Safe recovery tests resolved known mined full fills
from controlled UNKNOWN/HELD fixtures without resubmission or duplicate spending.
Two JVMs shared one H2 TCP database for mutex/quota/admission tests and restart
persistence. The public deployment remains one app process.

Public verification used a real pinned 2-of-2 Safe: ERC-1271 ownership/funding,
actual Safe.execTransaction wrap/swap, zero allowances, concurrent admission,
permanent owner-signed revocation, idempotent no-send replay and management key
revocation. The official MCP client passed protocol negotiation, scope/tenant
isolation, shared REST idempotency, Origin denial and the guest quota. Authenticated
operator checks were healthy with every expected job present; unauthenticated
operator routes returned 401. See the Safe/MCP/operations public JSON reports.

Portal commit `1e1c157` deployed successfully on Vercel. Its generated reference
includes 50 routes, Safe and tenant MCP. The published SDK remains immutable
`mandate-fund-sdk@0.3.0`; Safe/order lifecycles use HTTP or MCP. CoW chain-support
assessment is complete, but its adapter remains unavailable without verified
private-fork services. No mainnet execution, hosted Privy provisioning or audit
is claimed.

Portal validation included lint, npm tests, production build and 12 responsive
checks across the homepage, docs and API reference at 320/390/768/1440px, locally
and publicly. Obscura confirmed the live API page title and Safe/MCP/reconciliation
routes with 50 endpoint rows. The older full-homepage browser script still expects
the previously removed Daily allocation scenario and stops at that selector; it
was not used as the release gate for these documentation changes.

## Final order UI rollout — 2027-01-01

Backend `d111660bc9077f0181f8a4eaaaa69f15d8f0c7e8` and portal `21f7e3d` are
deployed and verified. The session now has a tenant order UI with guarded
disposable-wallet Permit2 signing, explicit activation, cancellation, history
and receipt reconciliation. The immutable SDK 0.3 has a documented repository
HTTP companion rather than newly exported order methods. Real public/local
DOM flows, independent RPC evidence and all CI jobs passed. The old homepage
browser script was refreshed for current product controls and now passes
locally and publicly. See [final rollout](ORDER_UI_ROLLOUT.md).

## Demo homepage corrected — 2027-01-01

Backend `fe956b66ea7b1faa5055ea92ad9283788b07e7c5` serves the new policy/session
entry directly at `/`. The old shared-wallet page is preserved at `/trading.html`,
and sandbox navigation points there explicitly. The homepage has a visible
setup action, editable policy form, capability status and saved-session resume.
It creates no session or wallet operation automatically. Cross-origin handoffs
are refused; references remain in the fragment and are cleared by the session UI.

137 Java tests and all CI jobs passed, including homepage browser guards. Real
local/public desktop and phone flows verified the exact stored caps/constraints,
visible order controls, no wallet requests, resume, strict page headers and the
preserved shared demo. Obscura verified the root URL, new title, policy form and
backend connection. Portal commit `b5168d2` is deployed on Vercel. Consistent H2
backup and existing environment, feature flags, Anvil, keeper and tunnel were
preserved. See homepage-deployment-verification.json.
