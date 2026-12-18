package com.agentwallet;

import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

@Repository
public class Store {

    public record Trade(Long id, Instant createdAt, String status, String tokenIn, String tokenOut, String amountIn,
                        String route, String quotedOut, String minAmountOut, String realizedOut, String nonce,
                        String txHash, String reasons) {}

    public record Transfer(String txHash, int logIndex, long blockNumber, String token, String fromAddr,
                           String toAddr, String amount) {}

    private final JdbcClient jdbc;

    public Store(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public boolean nonceUsed(BigInteger nonce) {
        return jdbc.sql("SELECT COUNT(*) FROM used_nonces WHERE nonce = ?")
                .param(nonce.toString()).query(Integer.class).single() > 0;
    }

    /** Burns the nonce. False if it was already used; the primary key makes this atomic. */
    public boolean useNonce(BigInteger nonce) {
        try {
            jdbc.sql("INSERT INTO used_nonces (nonce) VALUES (?)").param(nonce.toString()).update();
            return true;
        } catch (DuplicateKeyException e) {
            return false;
        }
    }

    public Trade insert(Trade t) {
        var keys = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO trades (created_at, status, token_in, token_out, amount_in, route, quoted_out,
                                    min_amount_out, realized_out, nonce, tx_hash, reasons)
                VALUES (:createdAt, :status, :tokenIn, :tokenOut, :amountIn, :route, :quotedOut,
                        :minAmountOut, :realizedOut, :nonce, :txHash, :reasons)""")
                .paramSource(t).update(keys, "id");
        return new Trade(keys.getKey().longValue(), t.createdAt(), t.status(), t.tokenIn(), t.tokenOut(), t.amountIn(),
                t.route(), t.quotedOut(), t.minAmountOut(), t.realizedOut(), t.nonce(), t.txHash(), t.reasons());
    }

    public List<Trade> trades(int limit) {
        return jdbc.sql("SELECT * FROM trades ORDER BY id DESC LIMIT ?").param(limit).query(Trade.class).list();
    }

    /** Idempotent: re-indexing the same log is a no-op. */
    public void upsert(Transfer t) {
        jdbc.sql("""
                MERGE INTO transfers (tx_hash, log_index, block_number, token, from_addr, to_addr, amount)
                KEY (tx_hash, log_index)
                VALUES (:txHash, :logIndex, :blockNumber, :token, :fromAddr, :toAddr, :amount)""")
                .paramSource(t).update();
    }

    public List<Transfer> transfers(int limit) {
        return jdbc.sql("SELECT * FROM transfers ORDER BY block_number DESC, log_index DESC LIMIT ?")
                .param(limit).query(Transfer.class).list();
    }
}
