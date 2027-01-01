package com.agentwallet;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Live database retention. Replay fences and unresolved financial evidence are never removed. */
@Service
@org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization
class DeveloperRetention {
    private final JdbcClient db;
    private final DeveloperStore store;
    private final DeveloperCoordination coordination;
    private final TransactionTemplate transaction;
    private final boolean enabled;
    private final int days;
    DeveloperRetention(JdbcClient db,DeveloperStore store,DeveloperCoordination coordination,PlatformTransactionManager manager,
            @Value("${mandate.retention-enabled:false}") boolean enabled,@Value("${mandate.retention-days:90}") int days) {
        if(days<1||days>3650)throw new IllegalArgumentException("Retention must be 1–3650 days.");
        this.db=db;this.store=store;this.coordination=coordination;this.transaction=new TransactionTemplate(manager);this.enabled=enabled;this.days=days;
    }
    Map<String,Object> configuration(){return Map.of("enabled",enabled,"terminalDays",days,"uncertainEvidenceRetained",true,"replayTombstonesRetained",true,"scope","live_database");}
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=3600000,initialDelay=60000)
    void tick() {
        if(!enabled)return;
        try {int count=run(DeveloperStore.now());job(true,count);}catch(RuntimeException failure){job(false,0);}
    }
    int run(long now) {
        return coordination.locked("maintenance","retention",()->{
            long cutoff=now-days*86400L;int removed=0;
            // Unknown legacy completion dates receive a fresh retention interval on migration.
            db.sql("UPDATE developer_intents SET completed_at=? WHERE completed_at=0 AND status IN ('FILLED','PARTIAL','BLOCKED','CANCELLED','EXPIRED')").param(now).update();
            var candidates=db.sql("SELECT tenant,id,wallet,execution,status FROM developer_intents i WHERE completed_at>0 AND completed_at<? AND status IN ('FILLED','PARTIAL','BLOCKED','CANCELLED','EXPIRED') AND NOT EXISTS(SELECT 1 FROM developer_spending s WHERE s.intent_id=i.id AND s.state='HELD') ORDER BY completed_at LIMIT 100")
                    .param(cutoff).query((r,n)->List.of(r.getString(1),r.getString(2),r.getString(3),r.getString(4)==null?"":r.getString(4),r.getString(5))).list();
            for(var item:candidates) {
                boolean neverAdmitted=db.sql("SELECT COUNT(*) FROM developer_spending WHERE intent_id=?").param(item.get(1)).query(Integer.class).single()==0;
                if(!(neverAdmitted&&List.of("BLOCKED","CANCELLED","EXPIRED").contains(item.get(4)))&&!settledEvidence(item.get(3)))continue;
                removed+=transaction.execute(tx->{
                    var row=db.sql("SELECT status FROM developer_intents WHERE tenant=? AND id=? FOR UPDATE").params(item.get(0),item.get(1)).query(String.class).optional();
                    if(row.isEmpty()||!List.of("FILLED","PARTIAL","BLOCKED","CANCELLED","EXPIRED").contains(row.get()))return 0;
                    if(db.sql("SELECT COUNT(*) FROM developer_spending WHERE intent_id=? AND state='HELD'").param(item.get(1)).query(Integer.class).single()>0)return 0;
                    tombstone(item.get(0),"intent",item.get(1),now);
                    db.sql("DELETE FROM trades WHERE nonce=? AND LOWER(wallet)=?").params(item.get(1),item.get(2).toLowerCase(java.util.Locale.ROOT)).update();
                    db.sql("DELETE FROM developer_reconciliation WHERE tenant=? AND resource_id=?").params(item.get(0),item.get(1)).update();
                    return db.sql("DELETE FROM developer_intents WHERE tenant=? AND id=?").params(item.get(0),item.get(1)).update();
                });
            }
            var orders=db.sql("SELECT d.tenant,o.id,d.evidence FROM orders o JOIN developer_orders d ON d.order_id=o.id WHERE o.execution_context='developer' AND o.status IN ('FILLED','CANCELLED','EXPIRED') AND o.updated_at<? AND NOT EXISTS(SELECT 1 FROM developer_spending s WHERE s.intent_id=CONCAT('order:',o.id) AND s.state='HELD') ORDER BY o.updated_at LIMIT 100")
                    .param(Instant.ofEpochSecond(cutoff)).query((r,n)->List.of(r.getString(1),Long.toString(r.getLong(2)),r.getString(3)==null?"":r.getString(3))).list();
            for(var item:orders) {
                boolean neverAdmitted=db.sql("SELECT COUNT(*) FROM developer_spending WHERE intent_id=?").param("order:"+item.get(1)).query(Integer.class).single()==0;
                if(!neverAdmitted&&!settledPhases(item.get(2)))continue;
                removed+=transaction.execute(tx->{
                    var state=db.sql("SELECT status FROM orders WHERE id=? AND execution_context='developer' FOR UPDATE").param(Long.parseLong(item.get(1))).query(String.class).optional();
                    if(state.isEmpty()||!List.of("FILLED","CANCELLED","EXPIRED").contains(state.get()))return 0;
                    if(db.sql("SELECT COUNT(*) FROM developer_spending WHERE intent_id=? AND state='HELD'").param("order:"+item.get(1)).query(Integer.class).single()>0)return 0;
                    tombstone(item.get(0),"order",item.get(1),now);
                    db.sql("DELETE FROM developer_order_cancellations WHERE tenant=? AND order_id=?").params(item.get(0),Long.parseLong(item.get(1))).update();
                    db.sql("DELETE FROM developer_orders WHERE tenant=? AND order_id=?").params(item.get(0),Long.parseLong(item.get(1))).update();
                    db.sql("DELETE FROM developer_reconciliation WHERE tenant=? AND resource_id=?").params(item.get(0),"order:"+item.get(1)).update();
                    return db.sql("DELETE FROM orders WHERE id=? AND execution_context='developer'").param(Long.parseLong(item.get(1))).update();
                });
            }
            db.sql("UPDATE developer_idempotency SET response=NULL,expired=TRUE WHERE created_at<? AND response IS NOT NULL").param(cutoff).update();
            db.sql("UPDATE developer_spending SET valuation=NULL WHERE created_at<? AND state IN ('COMMITTED','RELEASED')").param(cutoff).update();
            db.sql("UPDATE developer_keys SET revoked_at=? WHERE revoked=TRUE AND revoked_at=0").param(now).update();
            store.capacity("keys-capacity",()->{
                var expired=db.sql("SELECT tenant,id,request_hash FROM developer_keys WHERE kind='application' AND (expires<? OR (revoked=TRUE AND revoked_at>0 AND revoked_at<?)) LIMIT 100").params(cutoff,cutoff)
                        .query((r,n)->java.util.Arrays.asList(r.getString(1),r.getString(2),r.getString(3))).list();
                for(var key:expired) {
                    if(key.get(2)!=null)db.sql("MERGE INTO developer_key_tombstones(tenant,request_hash) KEY(tenant,request_hash) VALUES(?,?)").params(key.get(0),key.get(2)).update();
                    db.sql("DELETE FROM developer_keys WHERE tenant=? AND id=?").params(key.get(0),key.get(1)).update();
                }return null;
            });
            // Funding fences are permanent digests; raw successful records may expire.
            store.capacity("funding-capacity",()->{
                var funding=db.sql("SELECT wallet,fork_block,session_id FROM sandbox_funding WHERE status='FUNDED' AND created_at<? LIMIT 100").param(cutoff)
                        .query((r,n)->List.of(r.getString(1),Long.toString(r.getLong(2)),r.getString(3))).list();
                for(var row:funding) {
                    store.preserveFundingAdmission(row.get(0),Long.parseLong(row.get(1)),row.get(2));
                    db.sql("DELETE FROM sandbox_funding WHERE session_id=? AND status='FUNDED'").param(row.get(2)).update();
                }return null;
            });
            return removed;
        });
    }
    private boolean settledEvidence(String json) {
        if(json.isBlank())return false;
        try {var value=store.decode(json,Map.class);return value.get("chainEvidence")!=null&&complete(value.get("chainEvidence"));}catch(RuntimeException invalid){return false;}
    }
    private boolean settledPhases(String json) {
        if(json.isBlank())return false;
        try {var phases=store.decode(json,Map.class);return !phases.isEmpty()&&phases.values().stream().allMatch(this::complete);}catch(RuntimeException invalid){return false;}
    }
    private boolean complete(Object value) {
        var snapshot=store.decode(store.encode(value),ExecutionEvidence.Snapshot.class);
        return !snapshot.transactions().isEmpty()&&"complete".equals(snapshot.completeness());
    }
    private void tombstone(String tenant,String kind,String id,long now) {
        db.sql("MERGE INTO developer_resource_tombstones(tenant,resource_kind,resource_id,expired_at) KEY(resource_kind,resource_id) VALUES(?,?,?,?)").params(tenant,kind,id,now).update();
    }
    private void job(boolean success,int count) {
        db.sql("MERGE INTO developer_job_status(job,completed_at,successful,processed) KEY(job) VALUES('retention',?,?,?)")
                .params(DeveloperStore.now(),success,count).update();
    }
}
