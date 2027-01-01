package com.agentwallet;

import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.web3j.crypto.Hash;
import org.web3j.protocol.core.DefaultBlockParameterName;
import org.web3j.protocol.core.DefaultBlockParameterNumber;
import org.web3j.protocol.core.methods.request.EthFilter;
import org.web3j.protocol.core.methods.response.Log;
import org.web3j.protocol.core.methods.response.TransactionReceipt;
import org.web3j.utils.Numeric;

/** Full-fill Safe transactions use the real pinned Safe contract, never contract-account impersonation. */
@Service
class SafeService {
    private static final String SUCCESS=Hash.sha3String("ExecutionSuccess(bytes32,uint256)"),FAILURE=Hash.sha3String("ExecutionFailure(bytes32,uint256)"),COMPLETED=Hash.sha3String("Completed(address,bytes32,address,address,uint256,uint256)");
    private final DeveloperStore store;
    private final SafeIntentStore rows;
    private final SafeContracts contracts;
    private final WalletService wallet;
    private final WalletProperties props;
    private final Chain chain;
    private final JdbcClient db;
    private final UsdValuation valuation;
    private final DeveloperReconciliation canonical;
    private final boolean enabled;
    SafeService(DeveloperStore store,SafeIntentStore rows,SafeContracts contracts,WalletService wallet,WalletProperties props,Chain chain,JdbcClient db,UsdValuation valuation,DeveloperReconciliation canonical,
            @Value("${mandate.safe-enabled:false}") boolean enabled) {
        this.store=store;this.rows=rows;this.contracts=contracts;this.wallet=wallet;this.props=props;this.chain=chain;this.db=db;this.valuation=valuation;this.canonical=canonical;this.enabled=enabled;
    }
    boolean enabled(){return enabled;}
    Map<String,Object> metadata(){return Map.of("enabled",enabled,"versions",List.of("1.4.1","1.4.1-L2"),"chainId",31337,"maximumThreshold",16,"maximumOwners",64,"authorization","safe_owner_signatures","execution","actual_safe_execTransaction","partialFills",false,"checkpoint",contracts.checkpoint());}
    private void available(){if(!enabled)throw new DeveloperApiException(503,"SAFE_DISABLED","Safe execution is disabled.");contracts.fork();}
    private UsdValuation.Quote quote(DeveloperStore.IntentRow row) {
        return store.constraints(row.tenant(),row.policyId()).usdLimited()?valuation.quote(row.draft().tokenIn(),row.draft().intent().amountIn()):null;
    }
    Map<String,Object> create(DeveloperApiFilter.Principal principal,String policyId,String address,String action,String tokenIn,String tokenOut,String amount,int slippage) {
        available();var policy=store.policy(principal.tenant(),policyId);if(policy.revoked())throw new DeveloperApiException(409,"POLICY_REVOKED","This policy was revoked.");
        if(slippage==-1)slippage=policy.configuration().maxSlippageBps();
        if(!Set.of("swap","wrap").contains(action)||amount==null||!amount.matches("[0-9]{1,78}(\\.[0-9]{1,18})?")||slippage<0||slippage>policy.configuration().maxSlippageBps())throw new IllegalArgumentException("Use an exact swap/wrap amount and permitted slippage.");
        boolean nativeInput="BNB".equalsIgnoreCase(tokenIn)||SwapIntent.NATIVE.equalsIgnoreCase(tokenIn);
        if(nativeInput!=action.equals("wrap"))throw new IllegalArgumentException("Native input requires wrap; swaps require a configured ERC-20 input.");
        long fork=chain.forkBlock();var identity=contracts.identity(address);contracts.infrastructure();
        var constraints=store.constraints(principal.tenant(),policyId);
        var draft=wallet.draftDeveloperIntent(tokenIn,tokenOut,amount,slippage,null,false,identity.address(),constraints);
        var plan=wallet.safePlan(draft.intent(),identity.address(),policy.configuration(),constraints,contracts);
        var usd=constraints.usdLimited()?valuation.quote(draft.tokenIn(),draft.intent().amountIn()):null;
        var reasons=store.budgetReasons(principal.tenant(),policyId,draft.tokenIn(),draft.intent().amountIn(),usd);
        if(!reasons.isEmpty())throw new DeveloperApiException(409,"POLICY_REJECTED",String.join("; ",reasons));
        var transaction=contracts.transaction(plan.calls(),identity.nonce());String hash=contracts.hash(identity.address(),transaction);
        if(chain.forkBlock()!=fork||!contracts.identity(identity.address()).nonce().equals(identity.nonce()))throw new DeveloperApiException(409,"SAFE_CHANGED","The Safe nonce or fork changed during preparation; create a fresh draft.");
        var envelope=new SafeIntentStore.Envelope(identity,transaction,plan.calls(),plan.providers(),contracts.checkpoint(),plan.quotedOut().toString());
        store.insertSafeIntent(principal.tenant(),policy,draft,fork,store.encode(envelope),hash,chain.blockNumber());
        return view(rows.get(principal.tenant(),draft.id()));
    }
    Map<String,Object> get(String tenant,String id){return view(rows.get(tenant,id));}
    Map<String,Object> list(String tenant,long offset,int limit) {
        if(offset<0||offset>1000000||limit<1||limit>100)throw new IllegalArgumentException("Invalid pagination.");
        var items=rows.list(tenant,offset,limit+1);return Map.of("items",items.stream().limit(limit).map(this::view).toList(),"offset",offset,"limit",limit,"hasMore",items.size()>limit);
    }
    private Map<String,Object> view(SafeIntentStore.Row row) {
        var base=row.intent();var result=new LinkedHashMap<String,Object>();
        result.put("id",base.id());result.put("policyId",base.policyId());result.put("policyVersion",base.policyVersion());result.put("status",base.status());result.put("wallet",base.wallet());result.put("chainId",31337);
        result.put("walletAuthorization","safe_owner_signatures");result.put("safe",row.envelope().identity());result.put("safeTxHash",row.hash());result.put("transaction",row.envelope().transaction());
        result.put("calls",row.envelope().calls());result.put("providers",row.envelope().providers());result.put("draft",base.draft());result.put("cancellationStarted",row.cancellationStarted());
        var admission=store.admission(base);if(admission!=null)result.put("spendingAdmission",admission);
        if(base.execution()!=null)result.put("execution",store.decode(base.execution(),Object.class));
        result.put("reconciliation",store.reconciliation(base.tenant(),base.id()));return result;
    }
    private void bound(SafeIntentStore.Row row,boolean activePolicy) {
        var base=row.intent();if(activePolicy)store.activePolicy(base);store.sameFork(base.tenant(),base.id(),chain.forkBlock());contracts.deployedInfrastructure();
        var identity=contracts.identity(base.wallet());
        if(!identity.nonce().equals(row.envelope().transaction().nonce()))throw new DeveloperApiException(409,"SAFE_NONCE_CHANGED","The Safe nonce changed; reconcile the original resource before another attempt.");
        if(!row.envelope().checkpoint().equalsIgnoreCase(contracts.checkpoint())||!contracts.hash(base.wallet(),row.envelope().transaction()).equalsIgnoreCase(row.hash()))throw new DeveloperApiException(409,"SAFE_TERMS_CHANGED","The exact Safe transaction dependencies or hash changed.");
    }
    Map<String,Object> authorization(String tenant,String id,String signature) {
        available();var first=rows.get(tenant,id);
        return wallet.coordinated(first.intent().wallet(),id,()->{
            var row=rows.get(tenant,id);bound(row,true);
            if(!Set.of("DRAFT","AUTHORIZED").contains(row.intent().status()))throw new DeveloperApiException(409,"INTENT_STATE","Safe intent cannot be authorized in its current state.");
            if(signature!=null) {
                if(!contracts.signatures(row.intent().wallet(),row.envelope().transaction(),signature))throw new DeveloperApiException(403,"SAFE_SIGNATURES_REQUIRED","The Safe's required owners must authorize this exact transaction.");
                store.authorize(row.intent(),signature);return Map.of("id",id,"status","AUTHORIZED");
            }
            return Map.of("id",id,"wallet",row.intent().wallet(),"status",row.intent().status(),"safeTxHash",row.hash(),"typedData",contracts.typedData(row.intent().wallet(),row.envelope().transaction()),"calls",row.envelope().calls(),"owners",row.envelope().identity().owners(),"threshold",row.envelope().identity().threshold());
        });
    }
    Map<String,Object> execute(String tenant,String id) {
        available();var first=rows.get(tenant,id);
        return wallet.coordinated(first.intent().wallet(),id,()->{
            var row=rows.get(tenant,id);var base=row.intent();
            if(!base.status().equals("AUTHORIZED")||row.cancellationStarted())throw new DeveloperApiException(409,"EXECUTION_STARTED","Safe execution requires authorization and cannot be resubmitted after admission or cancellation.");
            bound(row,true);var policy=store.activePolicy(base);var limits=store.constraints(tenant,base.policyId());
            wallet.safePlan(base.draft().intent(),base.wallet(),policy.configuration(),limits,contracts);
            if(limits.allowedProtocols()!=null&&row.envelope().providers().stream().anyMatch(p->!limits.allowedProtocols().contains(p)))throw new DeveloperApiException(409,"POLICY_REJECTED","The signed Safe batch uses a provider no longer permitted by this policy.");
            if(!contracts.signatures(base.wallet(),row.envelope().transaction(),base.signature()))throw new DeveloperApiException(403,"SAFE_SIGNATURES_REQUIRED","Current Safe owners must authorize the exact batch.");
            String data=contracts.execution(row.envelope().transaction(),base.signature());
            if(contracts.relayer().simulate(base.wallet(),data).isPresent())throw new DeveloperApiException(409,"SAFE_SIMULATION_REJECTED","The exact owner-authorized Safe batch did not pass simulation.");
            store.start(base,quote(base));var evidence=new ExecutionEvidence(31337,snapshot->store.observedEvidence(base,snapshot));
            try {
                TransactionReceipt receipt=Chain.observeTransactions(evidence,()->{
                    try {return contracts.relayer().send(base.wallet(),data);}catch(Exception e){throw new SafeSendFailure(e);}
                });
                if(confirmed(row,receipt,row.hash())&&completion(row,receipt)!=null)complete(row,receipt,evidence.snapshot());
                else store.safeFinish(base,"UNKNOWN",execution(row,"UNKNOWN",evidence.snapshot(),"Safe receipt is not yet fully verified; reconcile evidence without resubmission."));
            } catch(Exception uncertain) {
                if(store.intent(tenant,id).status().equals("EXECUTING"))store.safeFinish(base,"UNKNOWN",execution(row,"UNKNOWN",evidence.snapshot(),"Safe execution outcome is unknown; the input reservation remains held."));
            }
            return view(rows.get(tenant,id));
        });
    }
    private static class SafeSendFailure extends RuntimeException {SafeSendFailure(Exception cause){super(cause);}}
    private Map<String,Object> execution(SafeIntentStore.Row row,String status,ExecutionEvidence.Snapshot evidence,String message) {
        return Map.of("recordType","application","chainId",31337,"settlementStatus",status,"safeTxHash",row.hash(),"chainEvidence",evidence,"message",message);
    }
    private boolean event(TransactionReceipt receipt,String safe,String topic,String hash) {
        return receipt.getLogs().stream().anyMatch(log->log.getAddress()!=null&&log.getAddress().equalsIgnoreCase(safe)&&log.getTopics()!=null&&log.getTopics().size()==2&&log.getTopics().getFirst().equalsIgnoreCase(topic)
                &&log.getTopics().get(1).equalsIgnoreCase(hash)&&log.getData()!=null&&log.getData().matches("0x0{64}"));
    }
    private boolean confirmed(SafeIntentStore.Row row,TransactionReceipt receipt,String hash) throws Exception {
        if(receipt==null||!receipt.isStatusOK()||receipt.getTo()==null||!receipt.getTo().equalsIgnoreCase(row.intent().wallet())||!event(receipt,row.intent().wallet(),SUCCESS,hash))return false;
        var observed=new ExecutionEvidence.Transaction(receipt.getTransactionHash(),null,row.intent().wallet(),"execution","pending_or_unavailable",null,null,null);
        return canonical.canonical(receipt,observed,chain.blockNumber());
    }
    private BigInteger completion(SafeIntentStore.Row row,TransactionReceipt receipt) {
        var intent=row.intent().draft().intent();String input=SwapIntent.NATIVE.equalsIgnoreCase(intent.tokenIn())?SafeContracts.ZERO:intent.tokenIn();
        for(var log:receipt.getLogs()) {
            if(log.getAddress()==null||!log.getAddress().equalsIgnoreCase(row.envelope().checkpoint())||log.getTopics()==null||log.getTopics().size()!=3||!log.getTopics().getFirst().equalsIgnoreCase(COMPLETED)
                    ||!Numeric.toBigInt(log.getTopics().get(1)).equals(Numeric.toBigInt(row.intent().wallet()))||!Numeric.toBigInt(log.getTopics().get(2)).equals(intent.nonce())||log.getData()==null||!log.getData().matches("0x[0-9a-fA-F]{256}"))continue;
            String data=Numeric.cleanHexPrefix(log.getData());
            if(!Numeric.toBigInt(data.substring(0,64)).equals(Numeric.toBigInt(input))||!Numeric.toBigInt(data.substring(64,128)).equals(Numeric.toBigInt(intent.tokenOut()))||!Numeric.toBigInt(data.substring(128,192)).equals(intent.amountIn()))continue;
            BigInteger received=Numeric.toBigInt(data.substring(192,256));if(received.compareTo(intent.minAmountOut())>=0)return received;
        }
        return null;
    }
    private void complete(SafeIntentStore.Row row,TransactionReceipt receipt,ExecutionEvidence.Snapshot evidence) {
        var base=row.intent();store.sameFork(base.tenant(),base.id(),chain.forkBlock());BigInteger received=completion(row,receipt);if(received==null)throw new DeveloperApiException(502,"SAFE_EVIDENCE_INCOMPLETE","The exact Safe checkpoint completion is unavailable.");
        if(store.admission(base)==null) {
            store.safeTransition(base,List.of("DRAFT","AUTHORIZED","EXECUTING","CANCELLING","UNKNOWN"),"UNKNOWN",execution(row,"UNKNOWN",evidence,"An externally submitted Safe settlement was observed without an application reservation. Operator review is required."),false);return;
        }
        var intent=base.draft().intent();var input=SwapIntent.NATIVE.equalsIgnoreCase(intent.tokenIn())?new WalletProperties.Token(SafeContracts.ZERO,18):props.token(intent.tokenIn());var output=props.token(intent.tokenOut());
        var trade=db.sql("SELECT * FROM trades WHERE nonce=? AND LOWER(wallet)=? AND status='FILLED' AND tx_hash=? ORDER BY id DESC LIMIT 1")
                .params(base.id(),base.wallet().toLowerCase(Locale.ROOT),receipt.getTransactionHash()).query(Store.Trade.class).optional()
                .orElseGet(()->new Store(db).insert(new Store.Trade(null,Instant.now(),"FILLED",base.draft().tokenIn(),base.draft().tokenOut(),input.format(intent.amountIn()),"Safe atomic MultiSendCallOnly",row.envelope().quotedOut(),output.format(intent.minAmountOut()),output.format(received),base.id(),receipt.getTransactionHash(),"",base.wallet())));
        var execution=new LinkedHashMap<>(execution(row,"FILLED",evidence,"The real Safe and atomic checkpoint confirmed the exact owner-authorized full fill."));execution.put("trade",trade);
        store.safeFinish(base,"FILLED",execution);rows.discardCancellationSignature(row);
    }
    Map<String,Object> cancel(String tenant,String id,String signature) {
        available();var initial=rows.get(tenant,id);
        return wallet.coordinated(initial.intent().wallet(),id,true,()->{
            var row=rows.get(tenant,id);var base=row.intent();
            if(base.status().equals("DRAFT")&&signature==null) {store.safeFinish(base,"CANCELLED",Map.of("recordType","application","chainId",31337,"settlementStatus","CANCELLED","message","Discarded before owner signatures were submitted; no Safe transaction was broadcast."));return view(rows.get(tenant,id));}
            if(!Set.of("AUTHORIZED","UNKNOWN","EXECUTING").contains(base.status())||row.cancellationStarted())throw new DeveloperApiException(409,"CANCELLATION_STATE","Safe cancellation already started or this resource is terminal. Reconcile its evidence.");
            store.sameFork(tenant,id,chain.forkBlock());contracts.deployedInfrastructure();var identity=contracts.identity(base.wallet());
            if(!identity.nonce().equals(row.envelope().transaction().nonce())){
                var checked=reconcileLocked(row);if(Set.of("FILLED","CANCELLED","EXPIRED","BLOCKED").contains(checked.get("status")))return checked;
            }
            var replacement=contracts.cancellation(base.draft().intent().nonce(),identity.nonce());String hash=contracts.hash(base.wallet(),replacement);
            if(signature==null)return Map.of("id",id,"wallet",base.wallet(),"safeTxHash",hash,"typedData",contracts.typedData(base.wallet(),replacement),"purpose","Permanently invalidate this exact checkpoint operation and consume the current Safe nonce; it cannot move tokens.");
            if(!contracts.signatures(base.wallet(),replacement,signature))throw new DeveloperApiException(403,"SAFE_SIGNATURES_REQUIRED","Current Safe owners must authorize the exact nonce-invalidation transaction.");
            rows.cancellation(row,signature);
            var evidence=new ExecutionEvidence(31337,snapshot->rows.cancelEvidence(row,snapshot));
            try {
                Chain.observeTransactions(evidence,()->{try{return contracts.relayer().send(base.wallet(),contracts.execution(replacement,signature));}catch(Exception e){throw new SafeSendFailure(e);}});
            } catch(RuntimeException uncertain){ /* Reconcile the signed replacement or original; never resubmit automatically. */ }
            finally {rows.discardCancellationSignature(row);}
            return reconcileLocked(rows.get(tenant,id));
        });
    }
    Map<String,Object> reconcile(String tenant,String id) {
        available();var initial=rows.get(tenant,id);return wallet.coordinated(initial.intent().wallet(),id,true,()->reconcileLocked(rows.get(tenant,id)));
    }
    private Map<String,Object> reconcileLocked(SafeIntentStore.Row row) {
        var base=row.intent();if(Set.of("FILLED","CANCELLED","EXPIRED","BLOCKED").contains(base.status()))return view(row);
        try {
            store.sameFork(base.tenant(),base.id(),chain.forkBlock());contracts.deployedInfrastructure();
            long latest=chain.blockNumber(),height=latest-canonical.confirmations()+1;
            if(height<row.block()){store.reconciliation(base.tenant(),base.id(),"SAFE_PENDING","The required confirmed block is not yet available. Hold retained.");return view(row);}
            var filter=new EthFilter(new DefaultBlockParameterNumber(row.block()),new DefaultBlockParameterNumber(BigInteger.valueOf(height)),base.wallet());filter.addOptionalTopics(SUCCESS,FAILURE);filter.addSingleTopic(row.hash());
            var logs=chain.web3j().ethGetLogs(filter).send();if(logs.hasError()||logs.getLogs().size()>1000)throw new IllegalStateException();
            boolean originalObserved=false;
            for(var item:logs.getLogs()) {
                var log=(Log)item.get();if(log.getTopics()==null||log.getTopics().size()!=2||!log.getTopics().get(1).equalsIgnoreCase(row.hash()))continue;
                originalObserved=true;
                var receipt=chain.receipt(log.getTransactionHash());if(receipt.isEmpty())continue;
                if(confirmed(row,receipt.get(),row.hash())&&completion(row,receipt.get())!=null) {
                    var evidence=new ExecutionEvidence(31337);evidence.mined(receipt.get());complete(row,receipt.get(),evidence.snapshot());store.reconciliation(base.tenant(),base.id(),"SAFE_CONFIRMED_FILLED","The exact Safe transaction and checkpoint were confirmed without a resubmission.");return view(rows.get(base.tenant(),base.id()));
                }
            }
            if(originalObserved){store.reconciliation(base.tenant(),base.id(),"SAFE_REVIEW_REQUIRED","The original Safe event exists but complete canonical checkpoint evidence is unavailable. Hold retained.");return view(rows.get(base.tenant(),base.id()));}
            contracts.identity(base.wallet());boolean revoked=contracts.invalidatedAt(base.wallet(),base.draft().intent().nonce(),height);
            var block=chain.web3j().ethGetBlockByNumber(new DefaultBlockParameterNumber(BigInteger.valueOf(height)),false).send();
            if(block.hasError()||block.getBlock()==null||block.getBlock().getHash()==null)throw new IllegalStateException();
            boolean expired=block.getBlock().getTimestamp().longValueExact()>base.draft().deadline();
            // Complete Safe history was checked. Permanent revocation or confirmed expiry
            // prevents the original checkpoint from spending, including after a Safe nonce reset.
            if(revoked||expired) {
                store.sameFork(base.tenant(),base.id(),chain.forkBlock());
                String status=revoked?"CANCELLED":"EXPIRED";
                var resolution=base.execution()==null?new LinkedHashMap<String,Object>():new LinkedHashMap<String,Object>(store.decode(base.execution(),Map.class));
                resolution.putAll(Map.of("recordType","application","chainId",31337,"settlementStatus",status,"safeTxHash",row.hash(),"message",revoked?"The Safe permanently invalidated this exact checkpoint operation; its original batch cannot execute again.":"The on-chain checkpoint deadline passed with no matching full-fill event; the batch can no longer spend.","transactionSubmission",false));
                resolution.put("resolutionEvidence",Map.of("source","rpc","blockNumber",height,"blockHash",block.getBlock().getHash(),"forkBlock",chain.forkBlock(),"operationRevoked",revoked,"deadlineExpired",expired));
                if(row.cancellationEvidence()!=null)resolution.put("cancellationChainEvidence",store.decode(row.cancellationEvidence(),Object.class));
                store.safeFinish(base,status,resolution);
                store.reconciliation(base.tenant(),base.id(),"SAFE_REVOCATION_OR_EXPIRY_CONFIRMED","Safe identity and complete event history were checked; the original batch cannot execute again.");rows.discardCancellationSignature(row);
            } else {
                if(Set.of("EXECUTING","CANCELLING").contains(base.status()))store.safeTransition(base,List.of(base.status()),"UNKNOWN",null,false);
                store.reconciliation(base.tenant(),base.id(),"SAFE_PENDING","Safe nonce and checkpoint still permit a pending execution. Hold retained; no automatic resubmission.");
            }
        }catch(Exception unavailable){store.reconciliation(base.tenant(),base.id(),"SAFE_REVIEW_REQUIRED","Safe receipt/fork dependencies could not establish a terminal outcome. Reservations remain held.");}
        return view(rows.get(base.tenant(),base.id()));
    }
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=60000,initialDelay=45000)
    void tick() {
        if(!enabled)return;
        var candidates=db.sql("SELECT tenant,id FROM developer_intents WHERE wallet_kind='safe' AND status IN ('DRAFT','AUTHORIZED','UNKNOWN','EXECUTING','CANCELLING') AND created_at<? ORDER BY created_at LIMIT 25")
                .param(DeveloperStore.now()-120).query((r,n)->List.of(r.getString(1),r.getString(2))).list();
        boolean success=true;
        for(var item:candidates)try{reconcile(item.getFirst(),item.getLast());}catch(RuntimeException ignored){success=false;}
        store.jobStatus("safe-reconciliation",success,candidates.size());
    }
}
