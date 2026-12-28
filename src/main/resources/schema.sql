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
