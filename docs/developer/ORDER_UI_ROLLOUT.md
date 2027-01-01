# Final order UI / SDK documentation rollout — 2027-01-01

The tenant order UI is deployed at `https://demo.mandate.fund/sandbox.html`.
Open it through a policy playground handoff, then use **Your session orders**.
The portal guide and API documentation are live at `https://www.mandate.fund/docs`.

The UI supports LIMIT/STOP_LOSS draft creation, exact/percentage triggers, explicit
already-met-trigger consent, review/sign, separate activation consent, owner-signed
active cancellation, history, budget/receipt display and read-only reconciliation.
It uses the same locked policy and scoped APIs as the imported session. It supports
external EOAs without delegated code and disposable browser wallets. Signatures
are bound to the exact reviewed terms, fork, configured settlement and wallet.

The operation journal contains only activation/cancellation keys. Repeat clicks
and reloads never automatically resubmit an uncertain operation. Account/network
changes block authorization submission. A disposable key is lost on reload;
active orders can continue until cancellation, fill or expiry, and active
cancellation requires the original wallet. No real assets or mainnet execution
were introduced.

The published package remains immutable `mandate-fund-sdk@0.3.0`. Its repository
README and the portal now document the compiled `sdk/examples/orders-http.ts`
companion. This is not an exported SDK order API. Its runnable entry point only
reads capabilities and optionally lists owned orders. Financial methods require
explicit persisted keys and separate wallet review/activation. No npm release
was needed or performed for this documentation rollout.

Validation passed: 136 Java tests, nine wallet-signing tests, 29 SDK tests with
two optional network tests skipped, type checks, package consumer checks and
all six CI jobs. The standalone browser guards now run in CI and verify lost
response/reload fencing, disabled-feature behavior, wrong-network refusal and
320/390/768/1440px layout. The older homepage browser suite was refreshed for
the current token-budget product and passed locally and publicly, including
320–2560px layout, navigation, clipboard, policy import and mocked waitlist states.
No email was transmitted by those tests.

Real local and public DOM integrations used trusted approval clicks and actual
fork transactions for both order types, separate owner-signed cancellation, a
controlled lost successful activation response, an actual solver fill, committed
budget/receipt review and mobile/reload behavior. Independent RPC reads matched
receipts, cancellation calldata, consumed nonces, exact fill amounts and zero
remaining Permit2 allowance. Public operator health was OK, with no unresolved
operations and every expected job present. Obscura confirmed the deployed order
UI guide, separate activation explanation and companion link.

Backend source: `d111660bc9077f0181f8a4eaaaa69f15d8f0c7e8`. Portal: `21f7e3d`.
The application was recreated after a consistent H2 backup. Existing feature
settings, environment, Anvil, keeper and tunnel were preserved. The rollout
changes no runtime Java, schema or existing execution API. See
[deployment identity](order-ui-deployment-verification.json),
[public order evidence](order-ui-public-verification.json), and
[public operator evidence](order-ui-operations-public-verification.json).
