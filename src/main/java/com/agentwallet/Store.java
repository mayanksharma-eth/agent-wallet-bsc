package com.agentwallet;

import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

@Repository
public class Store {

    public record Trade(Long id, Instant createdAt, String status, String tokenIn, String tokenOut, String amountIn,
                        String route, String quotedOut, String minAmountOut, String realizedOut, String nonce,
                        String txHash, String reasons, String wallet) {}

    public record Transfer(String txHash, int logIndex, long blockNumber, String token, String fromAddr,
                           String toAddr, String amount) {}

    /** One finished chat turn: what the user said, which agents answered (comma-separated) and their reply. */
    public record ChatTurn(String message, String agent, String reply) {}

    /** One row of the orders table: the order as signed (raw values), plus where it stands. */
    public record OrderRow(Long id, Instant createdAt, Instant updatedAt, String status, String orderType, String signer,
                           String tokenIn, String tokenOut, String amountIn, String minAmountOut, String oracle,
                           String triggerPrice, String direction, String nonce, long deadline, String signature,
                           Long signedBlock, String txHash, String realizedOut, String reasons) {

        public Order order() {
            return new Order(signer, tokenIn, new BigInteger(amountIn), new BigInteger(nonce), deadline,
                    Order.Type.valueOf(orderType), tokenOut, new BigInteger(minAmountOut), oracle, new BigInteger(triggerPrice),
                    Order.Direction.valueOf(direction));
        }
    }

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
                                    min_amount_out, realized_out, nonce, tx_hash, reasons, wallet)
                VALUES (:createdAt, :status, :tokenIn, :tokenOut, :amountIn, :route, :quotedOut,
                        :minAmountOut, :realizedOut, :nonce, :txHash, :reasons, :wallet)""")
                .paramSource(t).update(keys, "id");
        return new Trade(keys.getKey().longValue(), t.createdAt(), t.status(), t.tokenIn(), t.tokenOut(), t.amountIn(),
                t.route(), t.quotedOut(), t.minAmountOut(), t.realizedOut(), t.nonce(), t.txHash(), t.reasons(), t.wallet());
    }

    /** One wallet's attempts, newest first. */
    public List<Trade> trades(String wallet, int limit) {
        return jdbc.sql("SELECT * FROM trades WHERE wallet = ? AND NOT EXISTS (SELECT 1 FROM developer_intents d WHERE d.id=trades.nonce) AND NOT EXISTS (SELECT 1 FROM developer_resource_tombstones t WHERE t.resource_kind='intent' AND t.resource_id=trades.nonce) ORDER BY id DESC LIMIT ?").params(wallet, limit).query(Trade.class).list();
    }

    /** The last turns of a chat, oldest first. */
    public List<ChatTurn> chat(String conversationId, int limit) {
        return jdbc.sql("SELECT message, agent, reply FROM chat_turns WHERE conversation_id = ? ORDER BY id DESC LIMIT ?")
                .params(conversationId, limit).query(ChatTurn.class).list().reversed();
    }

    /** Saves a turn, and drops every chat's turns older than a week: the page says so, and the table stays small. */
    public void saveChat(String conversationId, ChatTurn t) {
        jdbc.sql("DELETE FROM chat_turns WHERE created_at < ?").param(Instant.now().minus(Duration.ofDays(7))).update();
        jdbc.sql("INSERT INTO chat_turns (conversation_id, created_at, message, agent, reply) VALUES (?, ?, ?, ?, ?)")
                .params(conversationId, Instant.now(), t.message(), t.agent(), t.reply()).update();
    }

    /** False if the address is already on the list; the primary key makes this atomic. */
    public boolean joinWaitlist(String email) {
        try {
            jdbc.sql("INSERT INTO waitlist (email) VALUES (?)").param(email).update();
            return true;
        } catch (DuplicateKeyException e) {
            return false;
        }
    }

    public void leaveWaitlist(String email) {
        jdbc.sql("DELETE FROM waitlist WHERE email = ?").param(email).update();
    }

    public long insertDraft(Order o) {return insertDraft(o,"legacy");}
    long insertDeveloperDraft(Order o) {return insertDraft(o,"developer");}
    private long insertDraft(Order o,String context) {
        var keys = new GeneratedKeyHolder();
        Instant now = Instant.now();
        jdbc.sql("""
                INSERT INTO orders (created_at, updated_at, status, order_type, signer, token_in, token_out, amount_in,
                                    min_amount_out, oracle, trigger_price, direction, nonce, deadline, execution_context)
                VALUES (?, ?, 'DRAFT', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(now, now, o.orderType().name(), o.signer(), o.tokenIn(), o.tokenOut(), o.amountIn().toString(),
                        o.minAmountOut().toString(), o.oracle(), o.triggerPrice().toString(), o.direction().name(),
                        o.nonce().toString(), o.deadline(),context)
                .update(keys, "id");
        return keys.getKey().longValue();
    }

    public Optional<OrderRow> order(long id) {
        return jdbc.sql("SELECT * FROM orders WHERE execution_context='legacy' AND id = ?").param(id).query(OrderRow.class).optional();
    }

    public List<OrderRow> orders(int limit) {
        return jdbc.sql("SELECT * FROM orders WHERE execution_context='legacy' ORDER BY id DESC LIMIT ?").param(limit).query(OrderRow.class).list();
    }

    /** Signed orders still waiting to fill: what an order book would publish to solvers. */
    public List<OrderRow> openOrders() {
        return jdbc.sql("SELECT * FROM orders WHERE execution_context='legacy' AND status IN ('OPEN', 'TRIGGERED') ORDER BY id").query(OrderRow.class).list();
    }

    /** DRAFT → OPEN. False if it was no longer a draft. */
    public boolean signOrder(long id, String signature, long block) {
        return jdbc.sql("UPDATE orders SET status = 'OPEN', signature = ?, signed_block = ?, updated_at = ? WHERE execution_context='legacy' AND id = ? AND status = 'DRAFT'")
                .params(signature, block, Instant.now(), id).update() == 1;
    }

    /** Moves an order to status only from one of the given statuses, so two writers can't undo each other. */
    public boolean moveOrder(long id, List<String> from, String status, String txHash, String realizedOut, String reasons) {
        return jdbc.sql("""
                UPDATE orders SET status = :status, tx_hash = COALESCE(:txHash, tx_hash),
                       realized_out = COALESCE(:realizedOut, realized_out), reasons = :reasons, updated_at = :now
                WHERE execution_context='legacy' AND id = :id AND status IN (:from)""")
                .param("status", status).param("txHash", txHash).param("realizedOut", realizedOut)
                .param("reasons", reasons).param("now", Instant.now()).param("id", id).param("from", from).update() == 1;
    }

    /** The latest word on an open order, e.g. why a triggered order is still waiting. */
    public void noteOrder(long id, String reasons) {
        jdbc.sql("UPDATE orders SET reasons = ?, updated_at = ? WHERE execution_context='legacy' AND id = ?").params(reasons, Instant.now(), id).update();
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
