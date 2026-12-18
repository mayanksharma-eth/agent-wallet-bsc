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
