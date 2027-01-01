package com.agentwallet;

import java.math.BigInteger;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.SimplePropertyRowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Scoped metadata and state around the existing immutable order terms. Signatures are never returned by views. */
@Repository
@org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization
class DeveloperOrderStore {
    record Row(Store.OrderRow resource,String tenant,String policyId,int policyVersion,long forkBlock,String settlement,String evidence) {
        long id() {return resource.id();}
        Order order() {return resource.order();}
        String status() {return resource.status();}
    }
    record Cancellation(String id,long orderId,String tenant,String requestNonce,long deadline,boolean consumed) {}
    private static final String SELECT="SELECT o.*,d.tenant,d.policy_id,d.policy_version,d.fork_block,d.settlement,d.evidence FROM orders o JOIN developer_orders d ON d.order_id=o.id WHERE o.execution_context='developer'";
    private final JdbcClient db;
    private final DeveloperStore developer;
    private final Store original;
    private final TransactionTemplate transaction;
    private final SimplePropertyRowMapper<Store.OrderRow> resourceMapper=new SimplePropertyRowMapper<>(Store.OrderRow.class);
    DeveloperOrderStore(JdbcClient db,DeveloperStore developer,Store original,PlatformTransactionManager manager) {
        this.db=db;this.developer=developer;this.original=original;this.transaction=new TransactionTemplate(manager);
    }
    private Row row(java.sql.ResultSet r,int index) throws java.sql.SQLException {
        return new Row(resourceMapper.mapRow(r,index),r.getString("tenant"),r.getString("policy_id"),r.getInt("policy_version"),r.getLong("fork_block"),r.getString("settlement"),r.getString("evidence"));
    }
    Row get(String tenant,long id) {
        return db.sql(SELECT+" AND d.tenant=? AND o.id=?").params(tenant,id).query(this::row).optional().orElseThrow(()->developer.missingResource(tenant,"order",Long.toString(id)));
    }
    List<Row> list(String tenant,long offset,int limit) {
        return db.sql(SELECT+" AND d.tenant=? ORDER BY o.id DESC LIMIT ? OFFSET ?").params(tenant,limit,offset).query(this::row).list();
    }
    List<Row> open() {
        return db.sql(SELECT+" AND o.status='OPEN' ORDER BY o.id LIMIT 100").query(this::row).list();
    }
    List<Row> expired() {
        return db.sql(SELECT+" AND o.status IN ('DRAFT','AUTHORIZED','OPEN') AND o.deadline<=? ORDER BY o.id LIMIT 100")
                .param(DeveloperStore.now()).query(this::row).list();
    }
    Row create(String tenant,DeveloperStore.PolicyView policy,Order order,long forkBlock,String settlement) {
        return transaction.execute(tx->{
            // Short global SQL lock makes capacity checks consistent across application instances.
            db.sql("SELECT name FROM developer_resource_locks WHERE name='orders-capacity' FOR UPDATE").query(String.class).single();
            var current=developer.policy(tenant,policy.id());
            if(current.revoked() || current.version()!=policy.version()) throw new DeveloperApiException(409,"POLICY_CHANGED","Policy changed while preparing the order; create a new draft.");
            String active="o.status IN ('DRAFT','AUTHORIZED','APPROVING','OPEN','EXECUTING','CANCELLING','UNKNOWN')";
            long global=db.sql("SELECT count(*) FROM orders o WHERE o.execution_context='developer' AND "+active).query(Long.class).single();
            long own=db.sql("SELECT count(*) FROM orders o JOIN developer_orders d ON d.order_id=o.id WHERE d.tenant=? AND "+active).param(tenant).query(Long.class).single();
            if(global>=2000 || own>=50) throw new DeveloperApiException(429,"ORDER_CAPACITY","Active order capacity reached; cancel unused drafts or retrieve existing order status.");
            long id=original.insertDeveloperDraft(order);
            db.sql("INSERT INTO developer_orders(order_id,tenant,policy_id,policy_version,fork_block,settlement,created_at) VALUES(?,?,?,?,?,?,?)")
                    .params(id,tenant,policy.id(),policy.version(),forkBlock,settlement,DeveloperStore.now()).update();
            return get(tenant,id);
        });
    }
    void authorize(Row row,String signature,long block) {
        if(db.sql("UPDATE orders SET status='AUTHORIZED',signature=?,signed_block=?,updated_at=? WHERE execution_context='developer' AND id=? AND status IN ('DRAFT','AUTHORIZED') AND id IN (SELECT order_id FROM developer_orders WHERE tenant=?)")
                .params(signature,block,Instant.now(),row.id(),row.tenant()).update()!=1)
            throw new DeveloperApiException(409,"ORDER_STATE","This order cannot be authorized in its current state.");
    }
    /** Intended for use inside DeveloperStore's admission/settlement transaction. */
    void move(Row row,List<String> from,String status,String txHash,String realized,String reason,boolean discardSignature) {
        if(db.sql("UPDATE orders SET status=:status,tx_hash=COALESCE(:tx,tx_hash),realized_out=COALESCE(:realized,realized_out),reasons=:reason,updated_at=:now,signature=CASE WHEN :discard THEN NULL ELSE signature END WHERE execution_context='developer' AND id=:id AND status IN (:from) AND id IN (SELECT order_id FROM developer_orders WHERE tenant=:tenant)")
                .param("status",status).param("tx",txHash).param("realized",realized).param("reason",reason).param("now",Instant.now())
                .param("discard",discardSignature).param("id",row.id()).param("from",from).param("tenant",row.tenant()).update()!=1)
            throw new DeveloperApiException(409,"ORDER_STATE","Order already changed or execution started; retrieve its status.");
    }
    void note(Row row,String reason) {
        db.sql("UPDATE orders SET reasons=?,updated_at=? WHERE execution_context='developer' AND id=? AND status='OPEN' AND id IN (SELECT order_id FROM developer_orders WHERE tenant=?)")
                .params(reason,Instant.now(),row.id(),row.tenant()).update();
    }
    BigInteger approvedMaximum(String wallet,String token) {
        return db.sql("SELECT o.amount_in FROM orders o JOIN developer_orders d ON d.order_id=o.id JOIN developer_policies p ON p.id=d.policy_id AND p.tenant=d.tenant WHERE o.execution_context='developer' AND p.revoked=FALSE AND p.version=d.policy_version AND LOWER(o.signer)=? AND LOWER(o.token_in)=? AND o.status IN ('APPROVING','OPEN','EXECUTING','CANCELLING','UNKNOWN')")
                .params(wallet.toLowerCase(java.util.Locale.ROOT),token.toLowerCase(java.util.Locale.ROOT)).query(String.class).list().stream().map(BigInteger::new).reduce(BigInteger.ZERO,BigInteger::add);
    }
    void observed(Row row,String phase,ExecutionEvidence.Snapshot snapshot) {
        // Phases have separate journals so a later fill/cancel never erases approval observations.
        var latest=get(row.tenant(),row.id());
        @SuppressWarnings("unchecked") Map<String,Object> phases=latest.evidence()==null?new LinkedHashMap<>():new LinkedHashMap<>(developer.decode(latest.evidence(),Map.class));
        phases.put(phase,snapshot);
        db.sql("UPDATE developer_orders SET evidence=? WHERE tenant=? AND order_id=?")
                .params(developer.encode(phases),row.tenant(),row.id()).update();
    }
    Cancellation cancellation(Row row) {
        String id=DeveloperStore.id(),nonce="0x"+developer.secret();long deadline=DeveloperStore.now()+300;
        db.sql("INSERT INTO developer_order_cancellations(id,order_id,tenant,request_nonce,deadline) VALUES(?,?,?,?,?)")
                .params(id,row.id(),row.tenant(),nonce,deadline).update();
        return new Cancellation(id,row.id(),row.tenant(),nonce,deadline,false);
    }
    Cancellation cancellation(Row row,String id) {
        return db.sql("SELECT * FROM developer_order_cancellations WHERE id=? AND tenant=? AND order_id=?")
                .params(id,row.tenant(),row.id()).query((r,n)->new Cancellation(r.getString("id"),r.getLong("order_id"),r.getString("tenant"),r.getString("request_nonce"),r.getLong("deadline"),r.getBoolean("consumed")))
                .optional().orElseThrow(DeveloperApiException::notFound);
    }
    void consume(Cancellation request) {
        if(db.sql("UPDATE developer_order_cancellations SET consumed=TRUE WHERE id=? AND tenant=? AND order_id=? AND consumed=FALSE AND deadline>?")
                .params(request.id(),request.tenant(),request.orderId(),DeveloperStore.now()).update()!=1)
            throw new DeveloperApiException(410,"CANCELLATION_EXPIRED","Cancellation proof expired or was already used.");
    }
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=60000)
    void expireCancellationProofs() {
        db.sql("DELETE FROM developer_order_cancellations WHERE deadline<?").param(DeveloperStore.now()-3600).update();
    }
}
