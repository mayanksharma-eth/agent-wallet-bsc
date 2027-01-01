package com.agentwallet;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.web3j.crypto.Hash;
import org.web3j.protocol.core.DefaultBlockParameterNumber;
import org.web3j.protocol.core.methods.response.TransactionReceipt;
import org.web3j.utils.Numeric;

/** Receipt reconciliation performs RPC reads only. Missing evidence never authorizes a resubmission or refund. */
@Service
class DeveloperReconciliation {
    private static final String TRANSFER=Hash.sha3String("Transfer(address,address,uint256)"),DEPOSIT=Hash.sha3String("Deposit(address,uint256)");
    private final DeveloperStore store;
    private final JdbcClient db;
    private final Chain chain;
    private final WalletProperties props;
    private final DeveloperCoordination coordination;
    private final boolean enabled;
    private final int confirmations;
    DeveloperReconciliation(DeveloperStore store,JdbcClient db,Chain chain,WalletProperties props,DeveloperCoordination coordination,
            @Value("${mandate.reconciliation-enabled:false}") boolean enabled,@Value("${mandate.reconciliation-confirmations:2}") int confirmations) {
        if(confirmations<1||confirmations>100)throw new IllegalArgumentException("Reconciliation confirmations must be 1–100.");
        this.store=store;this.db=db;this.chain=chain;this.props=props;this.coordination=coordination;this.enabled=enabled;this.confirmations=confirmations;
    }
    boolean enabled(){return enabled;}
    int confirmations(){return confirmations;}
    Map<String,Object> inspect(String tenant,String id) {
        var initial=store.intent(tenant,id);
        store.normalIntent(initial);
        if(!enabled)throw new DeveloperApiException(503,"RECONCILIATION_DISABLED","Settlement reconciliation is disabled.");
        return coordination.locked("wallet",initial.wallet().toLowerCase(Locale.ROOT),()->{
            var row=store.intent(tenant,id);
            if(!Set.of("UNKNOWN","EXECUTING").contains(row.status()))return result(row,"UNCHANGED","This resource is not an unresolved execution.");
            try {
                if(props.chainId()!=31337||!BigInteger.valueOf(31337).equals(chain.web3j().ethChainId().send().getChainId()))
                    return result(row,"CHAIN_MISMATCH","RPC chain does not match the private fork; no financial state changed.");
                if(chain.forkBlock()<=0||store.intentFork(tenant,id)!=chain.forkBlock())
                    return result(row,"FORK_MISMATCH","Fork identity is missing or changed. Historical reservations remain held.");
                var current=row.execution()==null?new LinkedHashMap<String,Object>():new LinkedHashMap<>(store.decode(row.execution(),Map.class));
                var prior=current.get("chainEvidence")==null?null:store.decode(store.encode(current.get("chainEvidence")),ExecutionEvidence.Snapshot.class);
                if(prior==null||prior.chainId()!=31337||!"rpc".equals(prior.source())||prior.transactions().isEmpty()||prior.transactions().size()>100)
                    return result(row,"REVIEW_REQUIRED","A bounded durable transaction journal is required; no absence of submission is inferred.");
                var evidence=ExecutionEvidence.refresh(prior);var receipts=new LinkedHashMap<String,TransactionReceipt>();long latest=chain.blockNumber();
                for(var observed:prior.transactions()) {
                    var receipt=chain.receipt(observed.transactionHash());
                    if(receipt.isEmpty()||!canonical(receipt.get(),observed,latest))continue;
                    evidence.mined(receipt.get());receipts.put(observed.transactionHash().toLowerCase(Locale.ROOT),receipt.get());
                }
                var refreshed=evidence.snapshot();current.put("chainEvidence",refreshed);
                if(!current.containsKey("previousChainEvidence"))current.put("previousChainEvidence",prior);
                db.sql("UPDATE developer_intents SET execution=? WHERE tenant=? AND id=? AND status IN ('UNKNOWN','EXECUTING')")
                        .params(store.encode(current),tenant,id).update();
                if(!refreshed.completeness().equals("complete"))return result(row,"PENDING_RECEIPTS","Some recorded transactions are pending, unavailable, non-canonical or insufficiently confirmed. Hold retained.");
                var trade=db.sql("SELECT t.* FROM trades t JOIN developer_intents i ON i.id=t.nonce AND LOWER(i.wallet)=LOWER(t.wallet) WHERE i.tenant=? AND i.id=? ORDER BY t.id DESC LIMIT 1")
                        .params(tenant,id).query(Store.Trade.class).optional();
                if(trade.isPresent()&&fullFill(row,trade.get(),refreshed,receipts)) {
                    store.sameFork(tenant,id,chain.forkBlock());
                    store.reconciled(row,trade.get(),refreshed);return result(store.intent(tenant,id),"CONFIRMED_FILLED","Canonical receipts and exact signed input/output matched the durable completed trade. No transaction was sent.");
                }
                return result(row,"REVIEW_REQUIRED","Receipts were refreshed, but complete matching full-fill evidence is unavailable. No retry or release was authorized.");
            } catch(DeveloperApiException e){throw e;}
            catch(Exception unavailable){return result(row,"RPC_UNAVAILABLE","Receipt dependencies are unavailable. Financial state and reservations are unchanged.");}
        });
    }
    boolean canonical(TransactionReceipt receipt,ExecutionEvidence.Transaction observed,long latest) throws Exception {
        if(receipt.getTransactionHash()==null||!receipt.getTransactionHash().equalsIgnoreCase(observed.transactionHash())||receipt.getBlockHash()==null
                ||receipt.getFrom()==null||receipt.getTo()==null||receipt.getBlockNumber()==null
                ||observed.from()!=null&&!observed.from().equalsIgnoreCase(receipt.getFrom())||observed.to()!=null&&!observed.to().equalsIgnoreCase(receipt.getTo()))return false;
        long number=receipt.getBlockNumber().longValueExact();if(number<0||latest-number+1<confirmations)return false;
        var block=chain.web3j().ethGetBlockByNumber(new DefaultBlockParameterNumber(receipt.getBlockNumber()),false).send();
        return !block.hasError()&&block.getBlock()!=null&&receipt.getBlockHash().equalsIgnoreCase(block.getBlock().getHash());
    }
    private boolean fullFill(DeveloperStore.IntentRow row,Store.Trade trade,ExecutionEvidence.Snapshot evidence,Map<String,TransactionReceipt> receipts) {
        var intent=row.draft().intent();boolean wrap=SwapIntent.NATIVE.equalsIgnoreCase(intent.tokenIn());
        if(!"FILLED".equals(trade.status())||trade.txHash()==null||trade.reasons()!=null&&!trade.reasons().isBlank()||!trade.wallet().equalsIgnoreCase(row.wallet()))return false;
        var input=wrap?new WalletProperties.Token(SwapIntent.NATIVE,18):props.token(intent.tokenIn());var output=props.token(intent.tokenOut());
        if(input==null||output==null||!input.toRaw(trade.amountIn()).equals(intent.amountIn())||!output.toRaw(trade.minAmountOut()).equals(intent.minAmountOut()))return false;
        var hashes=Arrays.stream(trade.txHash().split(",")).map(h->h.toLowerCase(Locale.ROOT)).toList();
        if(hashes.isEmpty()||new java.util.HashSet<>(hashes).size()!=hashes.size()||hashes.stream().anyMatch(h->!h.matches("0x[0-9a-f]{64}")||!receipts.containsKey(h)))return false;
        if(evidence.transactions().stream().anyMatch(tx->!"approval".equals(tx.operation())&&!hashes.contains(tx.transactionHash().toLowerCase(Locale.ROOT))))return false;
        BigInteger spent=BigInteger.ZERO,received=BigInteger.ZERO;String walletTopic="0x"+"0".repeat(24)+row.wallet().substring(2);
        for(String hash:hashes) {
            var receipt=receipts.get(hash);if(!receipt.isStatusOK()||!receipt.getFrom().equalsIgnoreCase(row.wallet()))return false;
            if(wrap) {if(!receipt.getTo().equalsIgnoreCase(intent.tokenOut()))return false;}
            else if(props.dexes().stream().noneMatch(d->d.router().equalsIgnoreCase(receipt.getTo())))return false;
            for(var log:receipt.getLogs()) {
                var topics=log.getTopics();if(log.getAddress()==null||topics==null||log.getData()==null||!log.getData().matches("0x[0-9a-fA-F]{64}"))continue;
                if(wrap&&log.getAddress().equalsIgnoreCase(intent.tokenOut())&&topics.size()==2&&topics.getFirst().equalsIgnoreCase(DEPOSIT)&&topics.get(1).equalsIgnoreCase(walletTopic)) {
                    BigInteger value=Numeric.toBigInt(log.getData());spent=spent.add(value);received=received.add(value);
                }
                if(!wrap&&topics.size()==3&&topics.getFirst().equalsIgnoreCase(TRANSFER)) {
                    if(log.getAddress().equalsIgnoreCase(intent.tokenIn())&&topics.get(1).equalsIgnoreCase(walletTopic))spent=spent.add(Numeric.toBigInt(log.getData()));
                    if(log.getAddress().equalsIgnoreCase(intent.tokenOut())&&topics.get(2).equalsIgnoreCase(walletTopic))received=received.add(Numeric.toBigInt(log.getData()));
                }
            }
        }
        return spent.equals(intent.amountIn())&&received.compareTo(intent.minAmountOut())>=0&&trade.realizedOut()!=null&&received.equals(output.toRaw(trade.realizedOut()));
    }
    private Map<String,Object> result(DeveloperStore.IntentRow row,String outcome,String detail) {
        store.reconciliation(row.tenant(),row.id(),outcome,detail);
        return Map.of("id",row.id(),"status",row.status(),"reconciliation",store.reconciliation(row.tenant(),row.id()),"transactionSubmission",false);
    }
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=60000,initialDelay=30000)
    void tick() {
        if(!enabled)return;
        var pending=db.sql("SELECT i.tenant,i.id FROM developer_intents i LEFT JOIN developer_reconciliation r ON r.tenant=i.tenant AND r.resource_id=i.id WHERE i.wallet_kind='eoa' AND i.status IN ('UNKNOWN','EXECUTING') AND i.execution_started_at<? ORDER BY COALESCE(r.checked_at,0),i.created_at LIMIT 25")
                .param(DeveloperStore.now()-120).query((r,n)->List.of(r.getString(1),r.getString(2))).list();
        boolean success=true;
        for(var row:pending)try{inspect(row.getFirst(),row.getLast());}catch(RuntimeException ignored){success=false;}
        store.jobStatus("intent-reconciliation",success,pending.size());
    }
}
