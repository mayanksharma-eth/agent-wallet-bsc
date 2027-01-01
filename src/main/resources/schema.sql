-- A nonce is burned before anything is sent. The primary key makes a concurrent replay lose.
CREATE TABLE IF NOT EXISTS used_nonces (
  nonce   VARCHAR(80) PRIMARY KEY,
  used_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP
);

-- Every execute attempt, including blocked and failed ones: the audit trail.
CREATE TABLE IF NOT EXISTS trades (
  id             BIGINT AUTO_INCREMENT PRIMARY KEY,
  created_at     TIMESTAMP WITH TIME ZONE NOT NULL,
  status         VARCHAR(10) NOT NULL,
  token_in       VARCHAR(42),
  token_out      VARCHAR(42),
  amount_in      VARCHAR(80),
  route          VARCHAR(400),
  quoted_out     VARCHAR(80),
  min_amount_out VARCHAR(80),
  realized_out   VARCHAR(80),
  nonce          VARCHAR(80),
  tx_hash        VARCHAR(1000),
  reasons        VARCHAR(4000)
);

-- A split trade has several legs, each with its own route and transaction. Widens tables made before splits.
ALTER TABLE trades ALTER COLUMN route SET DATA TYPE VARCHAR(400);
ALTER TABLE trades ALTER COLUMN tx_hash SET DATA TYPE VARCHAR(1000);

-- Whose swap it was. Rows from before visitors could use their own wallet are all the demo wallet's (Anvil account #0).
ALTER TABLE trades ADD COLUMN IF NOT EXISTS wallet VARCHAR(42) DEFAULT '0xf39Fd6e51aad88F6F4ce6aB8827279cffFb92266' NOT NULL;

CREATE TABLE IF NOT EXISTS transfers (
  tx_hash      VARCHAR(66) NOT NULL,
  log_index    INT         NOT NULL,
  block_number BIGINT      NOT NULL,
  token        VARCHAR(42) NOT NULL,
  from_addr    VARCHAR(42) NOT NULL,
  to_addr      VARCHAR(42) NOT NULL,
  amount       VARCHAR(80) NOT NULL,
  PRIMARY KEY (tx_hash, log_index)
);

-- Limit and stop-loss orders. DRAFT until the user signs; then OPEN → TRIGGERED → FILLED, or CANCELLED / EXPIRED.
-- Amounts and prices are raw on-chain values as signed (see Order.java); the summary is derived from them.
CREATE TABLE IF NOT EXISTS orders (
  id             BIGINT AUTO_INCREMENT PRIMARY KEY,
  created_at     TIMESTAMP WITH TIME ZONE NOT NULL,
  updated_at     TIMESTAMP WITH TIME ZONE NOT NULL,
  status         VARCHAR(10) NOT NULL,
  order_type     VARCHAR(10) NOT NULL,
  signer         VARCHAR(42) NOT NULL,
  token_in       VARCHAR(42) NOT NULL,
  token_out      VARCHAR(42) NOT NULL,
  amount_in      VARCHAR(80) NOT NULL,
  min_amount_out VARCHAR(80) NOT NULL,
  oracle         VARCHAR(42) NOT NULL,
  trigger_price  VARCHAR(80) NOT NULL,
  direction      VARCHAR(5)  NOT NULL,
  nonce          VARCHAR(80) NOT NULL,
  deadline       BIGINT      NOT NULL,
  signature      VARCHAR(132),
  signed_block   BIGINT,
  tx_hash        VARCHAR(66),
  realized_out   VARCHAR(80),
  reasons        VARCHAR(1000)
);

-- Finished chat turns, so a chat survives a page refresh and a restart. Kept for a week.
CREATE TABLE IF NOT EXISTS chat_turns (
  id              BIGINT AUTO_INCREMENT PRIMARY KEY,
  conversation_id VARCHAR(64) NOT NULL,
  created_at      TIMESTAMP WITH TIME ZONE NOT NULL,
  message         VARCHAR NOT NULL,
  agent           VARCHAR(40) NOT NULL,
  reply           VARCHAR NOT NULL
);
CREATE INDEX IF NOT EXISTS chat_turns_by_conversation ON chat_turns (conversation_id, id);

-- Waitlist sign-ups. Resend holds the contact list; this makes sure one address is only ever mailed once.
CREATE TABLE IF NOT EXISTS waitlist (
  email     VARCHAR(254) PRIMARY KEY,
  joined_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP
);

-- Developer infrastructure: every resource is tenant-qualified, including idempotency.
CREATE TABLE IF NOT EXISTS developer_policies (
  id VARCHAR(64) PRIMARY KEY, tenant VARCHAR(128) NOT NULL,
  version INT NOT NULL, revoked BOOLEAN NOT NULL DEFAULT FALSE,
  body CLOB NOT NULL, created_at BIGINT NOT NULL
);
CREATE INDEX IF NOT EXISTS developer_policies_tenant ON developer_policies(tenant, id);
CREATE TABLE IF NOT EXISTS sandbox_sessions (
  id VARCHAR(64) PRIMARY KEY, reference_hash VARCHAR(64) NOT NULL UNIQUE,
  credential_hash VARCHAR(64) UNIQUE, reference_expires BIGINT NOT NULL,
  expires BIGINT NOT NULL, policy_id VARCHAR(64) NOT NULL, redeemed BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE TABLE IF NOT EXISTS developer_intents (
  id VARCHAR(80) PRIMARY KEY, tenant VARCHAR(128) NOT NULL,
  policy_id VARCHAR(64) NOT NULL, policy_version INT NOT NULL,
  wallet VARCHAR(42) NOT NULL, body CLOB NOT NULL,
  status VARCHAR(24) NOT NULL, signature VARCHAR(132), simulation CLOB,
  execution CLOB, created_at BIGINT NOT NULL
);
CREATE INDEX IF NOT EXISTS developer_intents_tenant ON developer_intents(tenant, id);
CREATE TABLE IF NOT EXISTS developer_idempotency (
  tenant VARCHAR(128) NOT NULL, path VARCHAR(256) NOT NULL, key_hash VARCHAR(64) NOT NULL,
  request_hash VARCHAR(64) NOT NULL, response CLOB, created_at BIGINT NOT NULL,
  PRIMARY KEY(tenant, path, key_hash)
);

-- Optional aggregate analytics: event names and UTC day only; no payloads, IPs or signing data.
CREATE TABLE IF NOT EXISTS developer_event_counts (
  bucket_day VARCHAR(10) NOT NULL, event_name VARCHAR(64) NOT NULL, source_kind VARCHAR(16) NOT NULL,
  total BIGINT NOT NULL, PRIMARY KEY(bucket_day,event_name,source_kind)
);
CREATE TABLE IF NOT EXISTS developer_milestones (
  subject_hash VARCHAR(64) NOT NULL, event_name VARCHAR(96) NOT NULL,
  bucket_day VARCHAR(10) NOT NULL, PRIMARY KEY(subject_hash,event_name)
);

-- Public wallet ownership challenges are short-lived, purpose- and tenant-bound,
-- and atomically consumed. No wallet key or signature is retained here.
CREATE TABLE IF NOT EXISTS developer_wallet_challenges (
  id VARCHAR(64) PRIMARY KEY, wallet VARCHAR(42) NOT NULL,
  purpose VARCHAR(32) NOT NULL, subject VARCHAR(128) NOT NULL,
  message CLOB NOT NULL, expires BIGINT NOT NULL,
  consumed BOOLEAN NOT NULL DEFAULT FALSE, created_at BIGINT NOT NULL
);
CREATE INDEX IF NOT EXISTS developer_challenges_wallet ON developer_wallet_challenges(wallet,created_at);
CREATE INDEX IF NOT EXISTS developer_challenges_expiry ON developer_wallet_challenges(expires);
CREATE TABLE IF NOT EXISTS developer_keys (
  id VARCHAR(64) PRIMARY KEY, tenant VARCHAR(128) NOT NULL,
  name VARCHAR(80) NOT NULL, token_hash VARCHAR(64) NOT NULL UNIQUE,
  scopes CLOB NOT NULL, kind VARCHAR(16) NOT NULL,
  created_at BIGINT NOT NULL, expires BIGINT NOT NULL,
  revoked BOOLEAN NOT NULL DEFAULT FALSE,
  request_hash VARCHAR(64), UNIQUE(tenant,request_hash)
);
CREATE INDEX IF NOT EXISTS developer_keys_tenant ON developer_keys(tenant,created_at);
CREATE INDEX IF NOT EXISTS developer_keys_live ON developer_keys(kind,expires,revoked);
CREATE TABLE IF NOT EXISTS sandbox_funding (
  session_id VARCHAR(64) PRIMARY KEY, wallet VARCHAR(42) NOT NULL,
  fork_block BIGINT NOT NULL, status VARCHAR(16) NOT NULL,
  result CLOB, created_at BIGINT NOT NULL, UNIQUE(wallet,fork_block)
);

-- Optional constraints preserve the legacy three-field policy configuration wire format.
ALTER TABLE developer_policies ADD COLUMN IF NOT EXISTS constraints CLOB NOT NULL DEFAULT '{}';
ALTER TABLE developer_policies ADD COLUMN IF NOT EXISTS raw_caps CLOB NOT NULL DEFAULT '{}';
CREATE TABLE IF NOT EXISTS developer_spending (
  intent_id VARCHAR(80) PRIMARY KEY, tenant VARCHAR(128) NOT NULL,
  policy_id VARCHAR(64) NOT NULL, bucket_day VARCHAR(10) NOT NULL,
  token VARCHAR(32) NOT NULL, amount_raw VARCHAR(80) NOT NULL,
  state VARCHAR(16) NOT NULL, created_at BIGINT NOT NULL
);
CREATE INDEX IF NOT EXISTS developer_spending_policy ON developer_spending(tenant,policy_id,bucket_day,state);

ALTER TABLE developer_spending ADD COLUMN IF NOT EXISTS usd_micro VARCHAR(80);
ALTER TABLE developer_spending ADD COLUMN IF NOT EXISTS valuation CLOB;

-- A permanent context marker prevents legacy handlers or indexers from seeing scoped orders.
ALTER TABLE orders ADD COLUMN IF NOT EXISTS execution_context VARCHAR(16) NOT NULL DEFAULT 'legacy';

ALTER TABLE orders ALTER COLUMN status SET DATA TYPE VARCHAR(24);
CREATE TABLE IF NOT EXISTS developer_orders (
  order_id BIGINT PRIMARY KEY, tenant VARCHAR(128) NOT NULL,
  policy_id VARCHAR(64) NOT NULL, policy_version INT NOT NULL,
  fork_block BIGINT NOT NULL, settlement VARCHAR(42) NOT NULL,
  evidence CLOB, created_at BIGINT NOT NULL
);
CREATE INDEX IF NOT EXISTS developer_orders_tenant ON developer_orders(tenant,order_id);
CREATE TABLE IF NOT EXISTS developer_order_cancellations (
  id VARCHAR(64) PRIMARY KEY, order_id BIGINT NOT NULL, tenant VARCHAR(128) NOT NULL,
  request_nonce VARCHAR(66) NOT NULL, deadline BIGINT NOT NULL,
  consumed BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE INDEX IF NOT EXISTS developer_order_cancellations_expiry ON developer_order_cancellations(deadline);
CREATE TABLE IF NOT EXISTS developer_resource_locks (name VARCHAR(64) PRIMARY KEY);
MERGE INTO developer_resource_locks(name) KEY(name) VALUES('orders-capacity');

-- Connection-owned row locks coordinate processes using the same JDBC database.
-- Lock connections are deliberately separate from resource/admission transactions.
CREATE TABLE IF NOT EXISTS developer_coordination (
  lock_key VARCHAR(96) PRIMARY KEY
);
CREATE TABLE IF NOT EXISTS developer_rate_events (
  id VARCHAR(64) PRIMARY KEY, subject_hash VARCHAR(64) NOT NULL, admitted_at BIGINT NOT NULL
);
CREATE INDEX IF NOT EXISTS developer_rate_window ON developer_rate_events(subject_hash,admitted_at);
ALTER TABLE developer_intents ADD COLUMN IF NOT EXISTS fork_block BIGINT NOT NULL DEFAULT 0;
ALTER TABLE developer_intents ADD COLUMN IF NOT EXISTS execution_started_at BIGINT NOT NULL DEFAULT 0;
CREATE TABLE IF NOT EXISTS developer_reconciliation (
  tenant VARCHAR(128) NOT NULL, resource_id VARCHAR(96) NOT NULL, checked_at BIGINT NOT NULL,
  outcome VARCHAR(40) NOT NULL, detail VARCHAR(500) NOT NULL,
  PRIMARY KEY(tenant,resource_id)
);
ALTER TABLE developer_intents ADD COLUMN IF NOT EXISTS completed_at BIGINT NOT NULL DEFAULT 0;
ALTER TABLE developer_idempotency ADD COLUMN IF NOT EXISTS expired BOOLEAN NOT NULL DEFAULT FALSE;
CREATE TABLE IF NOT EXISTS developer_resource_tombstones (
  tenant VARCHAR(128) NOT NULL, resource_kind VARCHAR(16) NOT NULL, resource_id VARCHAR(96) NOT NULL,
  expired_at BIGINT NOT NULL, PRIMARY KEY(resource_kind,resource_id)
);
CREATE INDEX IF NOT EXISTS developer_tombstones_tenant ON developer_resource_tombstones(tenant,resource_kind,resource_id);
CREATE TABLE IF NOT EXISTS developer_job_status (
  job VARCHAR(40) PRIMARY KEY, completed_at BIGINT NOT NULL, successful BOOLEAN NOT NULL, processed INT NOT NULL
);
CREATE TABLE IF NOT EXISTS developer_funding_admissions (
  subject_hash VARCHAR(64) PRIMARY KEY, session_hash VARCHAR(64) NOT NULL UNIQUE
);
MERGE INTO developer_resource_locks(name) KEY(name) VALUES('funding-capacity');
MERGE INTO developer_resource_locks(name) KEY(name) VALUES('keys-capacity');
MERGE INTO developer_resource_locks(name) KEY(name) VALUES('sessions-capacity');
ALTER TABLE developer_keys ADD COLUMN IF NOT EXISTS revoked_at BIGINT NOT NULL DEFAULT 0;
CREATE TABLE IF NOT EXISTS developer_key_tombstones (
  tenant VARCHAR(128) NOT NULL, request_hash VARCHAR(64) NOT NULL, PRIMARY KEY(tenant,request_hash)
);

MERGE INTO developer_resource_locks(name) KEY(name) VALUES('challenges-capacity');
MERGE INTO developer_resource_locks(name) KEY(name) VALUES('accounts-capacity');
ALTER TABLE developer_intents ADD COLUMN IF NOT EXISTS wallet_kind VARCHAR(16) NOT NULL DEFAULT 'eoa';
-- Threshold Safe and nested ERC-1271 signatures may contain multiple owner proofs.
ALTER TABLE developer_intents ALTER COLUMN signature SET DATA TYPE VARCHAR(32770);
CREATE TABLE IF NOT EXISTS developer_safe_intents (
  intent_id VARCHAR(80) PRIMARY KEY REFERENCES developer_intents(id) ON DELETE CASCADE,
  tenant VARCHAR(128) NOT NULL, envelope CLOB NOT NULL, safe_tx_hash VARCHAR(66) NOT NULL,
  created_block BIGINT NOT NULL, cancel_signature CLOB, cancel_started BOOLEAN NOT NULL DEFAULT FALSE,
  cancel_evidence CLOB
);
CREATE INDEX IF NOT EXISTS developer_safe_tenant ON developer_safe_intents(tenant,intent_id);
