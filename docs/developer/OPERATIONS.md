# Reconciliation, monitoring, retention and coordination

All execution remains on the private BSC fork, chain 31337. Defaults keep new
features disabled; `.env.example` lists independent switches. Keep the RPC
private. Back up the consistent H2 volume with the app stopped before migration;
preserve Anvil, keeper, tunnel and operator credentials during app recreation.

## Receipt reconciliation

`MANDATE_RECONCILIATION_ENABLED=true` enables bounded read-only background jobs
and tenant reconciliation endpoints. `MANDATE_RECONCILIATION_CONFIRMATIONS`
accepts 1–100 (the ephemeral demo uses 1). More confirmations can delay a terminal
result until another block is mined. RPC block hashes, transaction destinations,
signed amounts, fork identity and exact settlement events are checked. RPC
observations are not independent proofs or finality guarantees.

- EOA: `POST /v1/executions/{id}/reconcile`, scope `executions:reconcile`. Complete
  canonical receipts must match the durable full-fill trade and exact input and
  output. Missing application evidence and partial/reverted outcomes stay held.
- Orders: `POST /v1/orders/{id}/reconcile`, additionally `orders:read`. A canonical
  exact-order Filled event commits the existing reservation. Complete available
  fill history and confirmed signed-deadline expiry can release it. Ambiguous
  activation/cancellation is never re-opened. This path submits no cleanup.
- Safe: see [Safe lifecycle](SAFE.md). Reconciliation requires exact Safe and
  checkpoint evidence, or permanent revocation/confirmed expiry plus history.

Jobs examine bounded batches and retry evidence reads only. They never retry a
transaction submission. UNKNOWN/EXECUTING/CANCELLING wallet operations block
another financial admission across tenants and processes; cancellation can
invalidate a pending authorization while retaining the shared wallet mutex.

## Operator monitoring

Set `MANDATE_OPERATIONS_ENABLED=true` and a nonempty `OWNER_TOKEN`. Use
`X-Owner-Token` directly from an operator secret manager:

- `/internal/ops/health`: database reachability, aggregate resource states,
  unresolved count, job completion/success and stale-job attention status.
- `/internal/ops/metrics`: Prometheus gauges for resource states, held
  reservations and recent shared rate events.
- `/internal/ops/retention`: effective live database retention settings.

These routes require operator authentication; tenant Bearer credentials cannot
access them. They return no tokens, wallet addresses, private keys or signatures.
Responses are no-store. Configure your monitoring system to alert on non-OK
health, unresolved states, failed/stale jobs and growth in held reservations.
No external notification destination is implicitly configured. Public `/health`
is liveness only; operator fork-readiness probes check actual chain identity.

## Live database retention

`MANDATE_RETENTION_ENABLED=true` runs hourly bounded pruning, with
`MANDATE_RETENTION_DAYS=90` (1–3650 supported). Eligible terminal payloads need
settled evidence; never-admitted discarded resources need none. UNKNOWN,
in-flight resources, HELD reservations and incomplete financial evidence are
preserved. Legacy completion timestamps receive a fresh retention interval.
This is selective retention, not a promise that all data disappears after 90 days.

Expired resource ownership/nonce tombstones remain permanent. Retired own
resources return 410; foreign tenants receive 404. Idempotency payloads expire,
but request/key fences remain: old keys return 410 and never create another
operation. One-time key-creation request fences, funding wallet/fork and session
digests, nonce replay protection and numeric terminal spending counters remain.
Historical valuation payloads can expire without resetting counters. Revoked or
expired application key payloads are pruned after the retention interval.

This policy applies to the live database. Private release/database backups have
an independent operator retention policy and are not deleted by the app. Store
backups with restricted access, protect secrets in source backups, retain at
least the last known recoverable compatible image/database pair, and verify a
restore before pruning backups. Fork resets do not erase durable reservations.

## Multiple application processes

Every process must share the **same JDBC database** and execution fork. Separate
H2 files are separate systems and do not coordinate. The tested topology is two
JVMs connecting to one loopback H2 TCP server. Do not expose H2 TCP publicly.
Run schema initialization on one migration owner before starting replicas with
`SPRING_SQL_INIT_MODE=never`; simultaneous H2 DDL initialization is unsupported.
For an upgrade, stop app replicas, make a consistent backup, migrate once, then
join replicas. The single-app Compose deployment remains file-backed H2.

Connection-owned SQL row locks serialize wallet operations and shared sender
nonces. Lock connections are separate from short admission/journal transactions,
so a durable admission commits before RPC sends. No time-based lock takeover is
used. Connection loss releases the mutex; durable unresolved states prevent a
new financial admission from treating that loss as proof of non-submission.
Locks/quota failures fail closed. Provision a JDBC pool for nested coordination
plus normal queries; default 10 connections was tested with two JVMs. High
concurrency can time out rather than bypass coordination.

Shared sliding 60-second limits are 20 anonymous requests/address, 120 credential
requests/tenant and an additional 30 guest requests/address across all processes.
Quota subjects are hashed and recent events are pruned. Capacity admissions use
short SQL locks. This guarantee covers tenant API financial workflows; legacy
shared-demo workflows are not a supported horizontally scaled execution API.
