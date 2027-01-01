package com.agentwallet;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.web3j.protocol.core.DefaultBlockParameterNumber;

/** Resolves order settlement with reads only; never reactivates, resubmits or cleans allowances. */
@Service
class DeveloperOrderReconciliation {
    private final DeveloperOrderStore rows;
    private final DeveloperStore store;
    private final DeveloperOrders orders;
    private final Orders original;
    private final Chain chain;
    private final DeveloperCoordination coordination;
    private final DeveloperReconciliation canonical;
    private final JdbcClient db;
    DeveloperOrderReconciliation(DeveloperOrderStore rows,DeveloperStore store,DeveloperOrders orders,Orders original,Chain chain,
            DeveloperCoordination coordination,DeveloperReconciliation canonical,JdbcClient db) {
        this.rows=rows;this.store=store;this.orders=orders;this.original=original;this.chain=chain;this.coordination=coordination;this.canonical=canonical;this.db=db;
    }
    Object inspect(String tenant,long id) {
        var initial=rows.get(tenant,id);
        if(!canonical.enabled())throw new DeveloperApiException(503,"RECONCILIATION_DISABLED","Settlement reconciliation is disabled.");
        return coordination.locked("wallet",initial.order().signer().toLowerCase(java.util.Locale.ROOT),()->{
            var row=rows.get(tenant,id);
            if(!Set.of("UNKNOWN","APPROVING","EXECUTING","CANCELLING","OPEN").contains(row.status()))return result(row,"UNCHANGED","The order is not an unresolved or open settlement.");
            try {
                orders.fork();
                if(row.forkBlock()!=chain.forkBlock()||!row.settlement().equalsIgnoreCase(original.settlement()))
                    return result(row,"FORK_MISMATCH","Fork or settlement identity changed; the reservation remains held.");
                if(row.resource().signedBlock()==null||store.reservation(tenant,"order:"+id)==null)
                    return result(row,"REVIEW_REQUIRED","A durable authorization and existing admission are required.");
                long latest=chain.blockNumber();
                var event=original.filledLog(row.resource()); // Fails closed if log history is unavailable.
                if(event.isPresent()) {
                    var log=event.get();var receipt=chain.receipt(log.getTransactionHash());
                    var expected=new ExecutionEvidence.Transaction(log.getTransactionHash(),null,row.settlement(),"execution","pending_or_unavailable",null,null,null);
                    if(receipt.isEmpty()||!canonical.canonical(receipt.get(),expected,latest)
                            ||!receipt.get().getLogs().stream().anyMatch(l->log.getTransactionHash().equalsIgnoreCase(l.getTransactionHash())
                            &&log.getLogIndex().equals(l.getLogIndex())&&log.getAddress().equalsIgnoreCase(l.getAddress())&&log.getTopics().equals(l.getTopics())&&log.getData().equals(l.getData())))
                        return result(row,"PENDING_RECEIPTS","The matching fill is not yet canonical and sufficiently confirmed. Hold retained.");
                    sameFork(row);orders.reconcileFill(row,log,receipt.get());
                    return result(rows.get(tenant,id),"CONFIRMED_FILLED","The exact signed order has a canonical full-fill receipt. No transaction was submitted.");
                }
                long confirmed=latest-canonical.confirmations()+1;
                if(confirmed<0)return result(row,"PENDING_RECEIPTS","A confirmed block is unavailable.");
                var block=chain.web3j().ethGetBlockByNumber(new DefaultBlockParameterNumber(BigInteger.valueOf(confirmed)),false).send();
                if(block.hasError()||block.getBlock()==null||block.getBlock().getHash()==null)
                    return result(row,"RPC_UNAVAILABLE","Confirmed expiry evidence is unavailable.");
                if(block.getBlock().getTimestamp().longValueExact()>row.order().deadline()) {
                    sameFork(row);
                    store.settleReservation(orders.budget(row),"EXPIRED",()->rows.move(row,List.of("OPEN","UNKNOWN","APPROVING","EXECUTING","CANCELLING"),"EXPIRED",null,null,"Confirmed on-chain expiry and complete matching-fill history; no transaction was submitted.",true));
                    return result(rows.get(tenant,id),"CONFIRMED_EXPIRED","The signed deadline has passed on a confirmed block, with no matching fill in available history.");
                }
                return result(row,"REVIEW_REQUIRED","No complete matching fill or confirmed expiry is available. The hold remains; no retry is authorized.");
            }catch(DeveloperApiException error){throw error;}
            catch(Exception unavailable){return result(row,"RPC_UNAVAILABLE","Order receipt dependencies are unavailable; financial state remains unchanged.");}
        });
    }
    private void sameFork(DeveloperOrderStore.Row row) {
        if(row.forkBlock()!=chain.forkBlock())throw new DeveloperApiException(409,"ORDER_RESET","Fork identity changed during reconciliation.");
    }
    private Object result(DeveloperOrderStore.Row row,String outcome,String detail) {
        store.reconciliation(row.tenant(),"order:"+row.id(),outcome,detail);
        return Map.of("id",Long.toString(row.id()),"status",row.status(),"reconciliation",store.reconciliation(row.tenant(),"order:"+row.id()),"transactionSubmission",false);
    }
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=60000,initialDelay=30000)
    void tick() {
        if(!canonical.enabled()||!orders.enabled())return;
        var pending=db.sql("SELECT d.tenant,o.id FROM orders o JOIN developer_orders d ON d.order_id=o.id LEFT JOIN developer_reconciliation r ON r.tenant=d.tenant AND r.resource_id=CONCAT('order:',o.id) WHERE o.execution_context='developer' AND o.status IN ('UNKNOWN','APPROVING','EXECUTING','CANCELLING') AND o.updated_at<? ORDER BY COALESCE(r.checked_at,0),o.id LIMIT 25")
                .param(java.time.Instant.now().minusSeconds(120)).query((r,n)->Map.entry(r.getString(1),r.getLong(2))).list();
        boolean success=true;
        for(var row:pending)try{inspect(row.getKey(),row.getValue());}catch(RuntimeException ignored){success=false;}
        store.jobStatus("order-reconciliation",success,pending.size());
    }
}
