package com.agentwallet;

import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class SafeIntentStore {
    record Envelope(SafeContracts.Identity identity,SafeContracts.SafeTx transaction,List<SafeContracts.Call> calls,List<String> providers,String checkpoint,String quotedOut) {}
    record Row(DeveloperStore.IntentRow intent,Envelope envelope,String hash,long block,boolean cancellationStarted,String cancellationEvidence) {}
    private final JdbcClient db;
    private final DeveloperStore store;
    private final org.springframework.transaction.support.TransactionTemplate transaction;
    SafeIntentStore(JdbcClient db,DeveloperStore store,org.springframework.transaction.PlatformTransactionManager manager){this.db=db;this.store=store;this.transaction=new org.springframework.transaction.support.TransactionTemplate(manager);}
    Row get(String tenant,String id) {
        var intent=store.intent(tenant,id);
        return db.sql("SELECT envelope,safe_tx_hash,created_block,cancel_started,cancel_evidence FROM developer_safe_intents WHERE tenant=? AND intent_id=?").params(tenant,id)
                .query((r,n)->new Row(intent,store.decode(r.getString(1),Envelope.class),r.getString(2),r.getLong(3),r.getBoolean(4),r.getString(5))).optional().orElseThrow(DeveloperApiException::notFound);
    }
    List<Row> list(String tenant,long offset,int limit) {
        return db.sql("SELECT intent_id FROM developer_safe_intents WHERE tenant=? ORDER BY created_block DESC,intent_id DESC LIMIT ? OFFSET ?").params(tenant,limit,offset)
                .query(String.class).list().stream().map(id->get(tenant,id)).toList();
    }
    void cancellation(Row row,String signature) {
        transaction.executeWithoutResult(tx->{
        if(db.sql("UPDATE developer_safe_intents SET cancel_started=TRUE,cancel_signature=? WHERE tenant=? AND intent_id=? AND cancel_started=FALSE")
                .params(signature,row.intent().tenant(),row.intent().id()).update()!=1)throw new DeveloperApiException(409,"CANCELLATION_STARTED","A cancellation was already admitted. Reconcile its evidence; do not submit another transaction.");
        if(db.sql("UPDATE developer_intents SET status='CANCELLING',signature=NULL WHERE tenant=? AND id=? AND wallet_kind='safe' AND status IN ('AUTHORIZED','UNKNOWN','EXECUTING')")
                .params(row.intent().tenant(),row.intent().id()).update()!=1)throw new DeveloperApiException(409,"CANCELLATION_STATE","Safe state changed before cancellation admission.");
        });
    }
    void cancelEvidence(Row row,ExecutionEvidence.Snapshot evidence) {
        db.sql("UPDATE developer_safe_intents SET cancel_evidence=? WHERE tenant=? AND intent_id=?")
                .params(store.encode(evidence),row.intent().tenant(),row.intent().id()).update();
    }
    void discardCancellationSignature(Row row){db.sql("UPDATE developer_safe_intents SET cancel_signature=NULL WHERE tenant=? AND intent_id=?").params(row.intent().tenant(),row.intent().id()).update();}
}
