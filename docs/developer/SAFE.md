# Safe and ERC-1271 on the private fork

Check `safe.enabled` in `/v1/capabilities`. This implementation supports pinned
Safe and SafeL2 **1.4.1** proxies, at most 64 owners and a threshold of 1–16.
Proxy/singleton and MultiSendCallOnly runtime hashes are checked against pinned
Safe artifacts. Other versions and arbitrary smart accounts are not execution
adapters. Generic modern ERC-1271 ownership proofs are supported for sign-in and
fork funding; ownership does not grant transaction authority.

Use the HTTP API or tenant MCP. Published SDK 0.3 remains immutable and does not
contain Safe lifecycle methods. Provider adapters in SDK 0.3 accept supplied
EIP-1193/Privy-compatible providers; hosted Privy wallet provisioning is separate.

1. Create `POST /v1/safe/intents` with `policyId`, the Safe `wallet` and an exact
   swap/wrap `intent`. Use a fresh `Idempotency-Key` for each distinct operation.
2. `POST /{id}/authorize` with `{}` returns exact SafeTx typed data, calls, owners
   and threshold. Review every call, amount, recipient, chain, deadline and nonce.
3. Collect the actual Safe owner signatures with your wallet workflow. Submit
   the combined Safe-compatible signature in `POST /{id}/authorize`.
4. `POST /{id}/execute` with `{}` admits the input budget once and relays the
   real `Safe.execTransaction`. The Safe contract account is never impersonated.
5. Retrieve the record. For an uncertain outcome, `POST /{id}/reconcile` reads
   confirmed evidence; do not change keys to retry execution.

The full-fill batch uses pinned MultiSendCallOnly and the fork-only
`MandateSafeCheckpoint` contract. It atomically checks exact input spent,
minimum output received and zero router allowances. Native wrapping and
configured ERC-20 routes are supported; partial fills are not. Gas refunds are
zero and the relayer pays gas. Tenant route/output/token/USD restrictions are
checked before admission. General tenant policy enforcement remains application
logic; this checkpoint is not a complete on-chain policy engine.

Before authorization, cancellation discards a draft. After authorization,
`POST /{id}/cancel` with `{}` prepares a fresh SafeTx that permanently invalidates
that operation in the checkpoint. Real owners must sign and submit it using the
same endpoint. The transaction cannot transfer funds. Merely advancing a Safe
nonce does not release a reservation: an owner could otherwise reset that nonce.
Permanent checkpoint revocation or confirmed signed-deadline expiry is required,
with complete original event history and no matching fill. Missing receipts or
an observed original event with incomplete checkpoint evidence retain the hold.

Scopes are `safe:read`, `safe:write`, `safe:authorize`, `safe:execute`,
`safe:cancel`. Reconciliation additionally requires `executions:reconcile` and
`safe:read`. All records, idempotency admissions and spending are tenant scoped.
Views never return stored owner signatures. Fork changes retain unresolved
financial evidence for review. An externally broadcast batch without an
application admission is flagged for review rather than inventing a budget entry.

Reference inputs are locked in `contracts/package-lock.json`. Run
`npm ci --ignore-scripts --prefix contracts`,
`forge test --root contracts --match-contract MandateSafeCheckpointTest`, then
`python3 scripts/build-safe-reference.py`. The generated runtime hashes and own
checkpoint creation bytecode are checked by CI. These are software tests, not an
independent security audit or authorization for mainnet use.
