package com.agentwallet;

import java.math.BigInteger;
import java.security.SignatureException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.Address;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.generated.Uint256;
import org.web3j.crypto.Hash;
import org.web3j.crypto.Sign;
import org.web3j.protocol.core.methods.response.Log;
import org.web3j.protocol.core.methods.response.TransactionReceipt;
import org.web3j.utils.Numeric;

/** Externally authorized, fork-only orders. No v1 path calls the demo wallet's order signing method. */
@Service
class DeveloperOrders {
    private final DeveloperOrderStore rows;
    private final DeveloperStore developer;
    private final Orders original;
    private final WalletService wallet;
    private final WalletProperties props;
    private final Chain chain,solver;
    private final PolicyEngine policy;
    private final Dexes dexes;
    private final IntentSigner signer;
    private final UsdValuation valuation;
    private final boolean enabled;
    DeveloperOrders(DeveloperOrderStore rows,DeveloperStore developer,Orders original,WalletService wallet,
                    WalletProperties props,Chain chain,OrderSolver orderSolver,PolicyEngine policy,Dexes dexes,
                    IntentSigner signer,UsdValuation valuation,@Value("${mandate.developer-orders-enabled:false}") boolean enabled) {
        this.rows=rows;this.developer=developer;this.original=original;this.wallet=wallet;this.props=props;this.chain=chain;
        this.solver=orderSolver.settlementChain();this.policy=policy;this.dexes=dexes;this.signer=signer;this.valuation=valuation;this.enabled=enabled;
    }
    boolean enabled() {return enabled;}
    Map<String,Object> metadata() {return Map.of("enabled",enabled,"settlement",original.settlement(),"permit2",IntentSigner.PERMIT2,"orderTypes",List.of("LIMIT","STOP_LOSS"),"maximumExpirySeconds",2592000,"maximumActivePerTenant",50,"autoFill",true,"authorization","external_permit2_witness_signature","contractEnforcement","signed_terms_only");}
    Object oracles() {fork();return Map.of("chainId",31337,"oracles",original.exactOracles());}
    void fork() {
        if(!enabled) throw new DeveloperApiException(503,"ORDERS_DISABLED","Scoped orders are disabled on this backend.");
        try {
            if(props.chainId()!=31337 || !BigInteger.valueOf(31337).equals(chain.web3j().ethChainId().send().getChainId()) || chain.forkBlock()<=0)
                throw new DeveloperApiException(503,"SANDBOX_ONLY","Scoped orders require the private BSC fork, chain 31337.");
        } catch(java.io.IOException e) {throw new DeveloperApiException(503,"FORK_UNAVAILABLE","Cannot verify the private fork.");}
    }
    DeveloperStore.BudgetRequest budget(DeveloperOrderStore.Row row) {
        var o=row.order();return new DeveloperStore.BudgetRequest("order:"+row.id(),row.tenant(),row.policyId(),row.policyVersion(),props.symbol(o.tokenIn()),o.amountIn(),o.deadline());
    }
    private DeveloperStore.PolicyView active(DeveloperOrderStore.Row row) {
        var p=developer.policy(row.tenant(),row.policyId());
        if(p.revoked() || p.version()!=row.policyVersion()) throw new DeveloperApiException(409,"POLICY_CHANGED","Order policy changed or was revoked; create a new order authorization.");
        if(row.order().deadline()<=Math.max(DeveloperStore.now(),chain.time())) throw new DeveloperApiException(409,"ORDER_EXPIRED","Order authorization expired.");
        if(row.forkBlock()!=chain.forkBlock() || !row.settlement().equalsIgnoreCase(original.settlement()))
            throw new DeveloperApiException(409,"ORDER_RESET","Fork or settlement configuration changed; this order cannot be reactivated.");
        return p;
    }
    private UsdValuation.Quote quote(DeveloperOrderStore.Row row) {
        return developer.constraints(row.tenant(),row.policyId()).usdLimited()?valuation.quote(props.symbol(row.order().tokenIn()),row.order().amountIn()):null;
    }
    private void checks(String tenant,DeveloperStore.PolicyView p,Order order,BigInteger quoted) {
        var intent=new SwapIntent(order.tokenIn(),order.tokenOut(),order.amountIn(),order.minAmountOut(),order.nonce(),order.deadline(),false);
        var reasons=new ArrayList<>(policy.check(intent,quoted,DeveloperStore.now(),false));
        reasons.addAll(policy.check(p.configuration(),intent,quoted,DeveloperStore.now(),false));
        var constraints=developer.constraints(tenant,p.id());
        reasons.addAll(constraints.check(props,order.tokenIn(),order.tokenOut(),order.amountIn()));
        if(constraints.allowedProtocols()!=null && props.dexes().stream().noneMatch(d->constraints.allowedProtocols().contains(d.name())))
            reasons.add("No permitted swap provider remains in this policy.");
        if(!reasons.isEmpty()) throw new DeveloperApiException(409,"POLICY_REJECTED",String.join("; ",reasons));
    }
    Map<String,Object> create(DeveloperApiFilter.Principal principal,String policyId,String address,Orders.OrderRequest request,boolean immediate,int seconds) {
        fork();var p=developer.policy(principal.tenant(),policyId);
        if(p.revoked()) throw new DeveloperApiException(409,"POLICY_REVOKED","This policy was revoked.");
        if(seconds<60 || seconds>Orders.MAX_EXPIRY_HOURS*3600) throw new IllegalArgumentException("expiresInSeconds must be 60–2592000.");
        long deadline=DeveloperStore.now()+seconds;
        if(principal.sessionId()!=null) deadline=Math.min(deadline,developer.sessionExpiry(principal.sessionId()));
        if(deadline<=DeveloperStore.now()+30) throw new DeveloperApiException(410,"SESSION_EXPIRED","Create a fresh session before authorizing an order.");
        int bps=request.slippageBps()!=null?request.slippageBps():Math.min(p.configuration().maxSlippageBps(),"STOP_LOSS".equals(request.orderType())?props.orders().stopLossSlippageBps():p.configuration().maxSlippageBps());
        if(bps<0 || bps>p.configuration().maxSlippageBps()) throw new DeveloperApiException(409,"POLICY_REJECTED","Order floor exceeds the policy slippage limit.");
        request=new Orders.OrderRequest(request.orderType(),request.tokenIn(),request.tokenOut(),request.amount(),request.priceToken(),request.direction(),request.triggerPrice(),request.triggerChangePercent(),bps,1);
        long fork=chain.forkBlock();var prepared=original.prepareExternal(request,address,immediate,deadline);checks(principal.tenant(),p,prepared.order(),null);
        var limits=developer.constraints(principal.tenant(),p.id());var valuation=limits.usdLimited()?this.valuation.quote(props.symbol(prepared.order().tokenIn()),prepared.order().amountIn()):null;
        var reasons=developer.budgetReasons(principal.tenant(),p.id(),props.symbol(prepared.order().tokenIn()),prepared.order().amountIn(),valuation);
        if(!reasons.isEmpty()) throw new DeveloperApiException(409,"POLICY_REJECTED",String.join("; ",reasons));
        if(fork!=chain.forkBlock()) throw new DeveloperApiException(409,"ORDER_RESET","The fork reset while quoting; create a new order.");
        return view(rows.create(principal.tenant(),p,prepared.order(),fork,original.settlement()));
    }
    Map<String,Object> get(String tenant,long id) {return view(rows.get(tenant,id));}
    Map<String,Object> list(String tenant,long offset,int limit) {
        if(offset<0 || offset>1000000 || limit<1 || limit>100) throw new IllegalArgumentException("Invalid order pagination.");
        var found=rows.list(tenant,offset,limit+1);return Map.of("items",found.stream().limit(limit).map(this::view).toList(),"offset",offset,"limit",limit,"hasMore",found.size()>limit);
    }
    private Map<String,Object> terms(Order o) {
        var v=new LinkedHashMap<String,Object>();v.put("signer",o.signer());v.put("tokenIn",o.tokenIn());v.put("tokenOut",o.tokenOut());v.put("amountIn",o.amountIn().toString());v.put("minAmountOut",o.minAmountOut().toString());
        v.put("nonce",o.nonce().toString());v.put("deadline",o.deadline());v.put("orderType",o.orderType().name());v.put("oracle",o.oracle());v.put("triggerPrice",o.triggerPrice().toString());v.put("direction",o.direction().name());return v;
    }
    private Map<String,Object> view(DeveloperOrderStore.Row row) {
        var result=new LinkedHashMap<String,Object>();result.put("id",Long.toString(row.id()));result.put("policyId",row.policyId());result.put("policyVersion",row.policyVersion());result.put("status",row.status());result.put("chainId",31337);result.put("forkBlock",row.forkBlock());result.put("settlement",row.settlement());result.put("order",terms(row.order()));result.put("summary",props.token(row.order().tokenIn())!=null && props.token(row.order().tokenOut())!=null?Orders.summary(row.order(),props):Map.of("signed","See the exact historical raw order terms; this token is no longer configured."));result.put("updatedAt",row.resource().updatedAt().toString());
        if(row.resource().txHash()!=null) result.put("transactionHash",row.resource().txHash());if(row.resource().realizedOut()!=null) result.put("realizedOut",row.resource().realizedOut());if(row.resource().reasons()!=null) result.put("message",row.resource().reasons());
        if(row.evidence()!=null) result.put("chainEvidence",developer.decode(row.evidence(),Object.class));var reservation=developer.reservation(row.tenant(),"order:"+row.id());if(reservation!=null) result.put("spendingAdmission",reservation);return result;
    }
    private static Map<String,String> field(String name,String type) {return Map.of("name",name,"type",type);}
    Map<String,Object> authorization(String tenant,long id,String signature) {
        fork();var row=rows.get(tenant,id);active(row);
        if(!Set.of("DRAFT","AUTHORIZED").contains(row.status())) throw new DeveloperApiException(409,"ORDER_STATE","Order is no longer an unsigned/unactivated authorization.");
        if(signature!=null) {
            verify(row,signature);rows.authorize(row,signature,chain.blockNumber());return Map.of("id",Long.toString(id),"status","AUTHORIZED");
        }
        var o=row.order();var types=Map.of("EIP712Domain",List.of(field("name","string"),field("chainId","uint256"),field("verifyingContract","address")),
                "TokenPermissions",List.of(field("token","address"),field("amount","uint256")),
                "Order",List.of(field("orderType","uint8"),field("tokenOut","address"),field("minAmountOut","uint256"),field("oracle","address"),field("triggerPrice","uint256"),field("direction","uint8")),
                "PermitWitnessTransferFrom",List.of(field("permitted","TokenPermissions"),field("spender","address"),field("nonce","uint256"),field("deadline","uint256"),field("witness","Order")));
        var witness=Map.of("orderType",o.orderType().ordinal(),"tokenOut",o.tokenOut(),"minAmountOut",o.minAmountOut().toString(),"oracle",o.oracle(),"triggerPrice",o.triggerPrice().toString(),"direction",o.direction().ordinal());
        var message=Map.of("permitted",Map.of("token",o.tokenIn(),"amount",o.amountIn().toString()),"spender",row.settlement(),"nonce",o.nonce().toString(),"deadline",o.deadline(),"witness",witness);
        return Map.of("id",Long.toString(id),"wallet",o.signer(),"status",row.status(),"typedData",Map.of("domain",Map.of("name","Permit2","chainId",31337,"verifyingContract",IntentSigner.PERMIT2),"types",types,"primaryType","PermitWitnessTransferFrom","message",message));
    }
    private void verify(DeveloperOrderStore.Row row,String signature) {
        try {
            if(signature==null || !signature.matches("0x[0-9a-fA-F]{130}") || !signer.recoverOrder(row.order(),row.settlement(),signature).equalsIgnoreCase(row.order().signer())) throw new SignatureException();
        } catch(Exception e) {throw new DeveloperApiException(403,"WALLET_SIGNATURE_REQUIRED","The external wallet must sign this exact Permit2 order witness.");}
        if(!"0x".equals(chain.code(row.order().signer()))) throw new DeveloperApiException(409,"ORDER_WALLET_CHANGED","This order requires the original EOA without delegated or contract code.");
    }
    private BigInteger erc20(String token,String method,Address...args) {
        return chain.call(token,new Function(method,List.of(args),List.of(new TypeReference<Uint256>(){})))
                .map(v->(BigInteger)v.getFirst().getValue()).orElseThrow(()->new DeveloperApiException(503,"TOKEN_UNAVAILABLE","Cannot read order input token state."));
    }
    private void allowance(String wallet,String token) throws Exception {
        BigInteger maximum=rows.approvedMaximum(wallet,token);if(maximum.bitLength()>256) throw new IllegalStateException("Combined authorized inputs exceed uint256.");
        if(erc20(token,"allowance",new Address(wallet),new Address(IntentSigner.PERMIT2)).equals(maximum)) return;
        chain.as(wallet).send(token,FunctionEncoder.encode(new Function("approve",List.of(new Address(IntentSigner.PERMIT2),new Uint256(maximum)),List.of())));
    }
    @FunctionalInterface private interface CheckedWork<T> {T run() throws Exception;}
    private <T> T observe(ExecutionEvidence evidence,CheckedWork<T> work) throws Exception {
        try {return Chain.observeTransactions(evidence,()->{try{return work.run();}catch(Exception e){throw new OperationFailure(e);}});}
        catch(OperationFailure e) {throw (Exception)e.getCause();}
    }
    private static class OperationFailure extends RuntimeException {OperationFailure(Exception e){super(e);}}
    Map<String,Object> activate(String tenant,long id) {
        fork();var initial=rows.get(tenant,id);
        return wallet.coordinated(initial.order().signer(),"order:"+initial.id(),()->{
            var row=rows.get(tenant,id);
            if(!row.status().equals("AUTHORIZED")) throw new DeveloperApiException(409,"ORDER_STATE","Authorize the order before activation; activated/uncertain orders cannot be resubmitted.");
            var p=active(row);checks(tenant,p,row.order(),null);verify(row,row.resource().signature());
            developer.reserve(budget(row),quote(row),()->rows.move(row,List.of("AUTHORIZED"),"APPROVING",null,null,"Admitted; setting the exact combined Permit2 allowance.",false));
            var evidence=new ExecutionEvidence(props.chainId(),snapshot->rows.observed(row,"activation",snapshot));
            try {
                observe(evidence,()->{allowance(row.order().signer(),row.order().tokenIn());return null;});
                rows.move(row,List.of("APPROVING"),"OPEN",null,null,"Activated. The solver may fill once the signed trigger and current policy pass.",false);
            } catch(Exception e) {
                developer.settleReservation(budget(row),"UNKNOWN",()->rows.move(row,List.of("APPROVING"),"UNKNOWN",null,null,"Activation outcome is unknown; inspect evidence and do not resubmit.",false));
            }
            return view(rows.get(tenant,id));
        });
    }
    private void terminal(DeveloperOrderStore.Row row,String status,String message) {
        Runnable transition=()->rows.move(row,List.of("DRAFT","AUTHORIZED","OPEN"),status,null,null,message,true);
        if(developer.reservation(row.tenant(),"order:"+row.id())==null) transition.run();else developer.settleReservation(budget(row),status,transition);
    }
    private java.util.Optional<Log> filledLog(DeveloperOrderStore.Row row) {
        try {return original.filledLog(row.resource());}
        catch(java.io.IOException unavailable) {throw new DeveloperApiException(503,"EVIDENCE_UNAVAILABLE","Order event history is unavailable; retrieve status before further action.");}
    }
    private Map<String,Object> cancellationData(DeveloperOrderStore.Row row,DeveloperOrderStore.Cancellation request) {
        var fields=List.of(field("wallet","address"),field("orderId","uint256"),field("orderNonce","uint256"),field("requestNonce","bytes32"),field("deadline","uint256"));
        return Map.of("domain",Map.of("name","MandateOrderCancellation","version","1","chainId",31337,"verifyingContract",row.settlement()),
                "primaryType","CancelOrder","types",Map.of("EIP712Domain",List.of(field("name","string"),field("version","string"),field("chainId","uint256"),field("verifyingContract","address")),"CancelOrder",fields),
                "message",Map.of("wallet",row.order().signer(),"orderId",Long.toString(row.id()),"orderNonce",row.order().nonce().toString(),"requestNonce",request.requestNonce(),"deadline",request.deadline()));
    }
    private void sameFork(DeveloperOrderStore.Row row) {
        if(row.forkBlock()!=chain.forkBlock() || !row.settlement().equalsIgnoreCase(original.settlement()))
            throw new DeveloperApiException(409,"ORDER_RESET","The order belongs to an earlier fork or settlement configuration.");
    }
    Map<String,Object> cancel(String tenant,long id,String challengeId,String signature) {
        fork();var initial=rows.get(tenant,id);
        return wallet.coordinated(initial.order().signer(),"order:"+initial.id(),true,()->{
            var row=rows.get(tenant,id);
            if(Set.of("DRAFT","AUTHORIZED").contains(row.status()) && challengeId==null && signature==null) {
                terminal(row,"CANCELLED","Discarded before activation. No on-chain nonce invalidation was broadcast.");return view(rows.get(tenant,id));
            }
            if(!Set.of("OPEN","UNKNOWN").contains(row.status())) throw new DeveloperApiException(409,"ORDER_STATE","This order is already terminal or an operation is in progress; retrieve its status.");
            sameFork(row);
            if(original.nonceUsed(row.order())) {
                var log=filledLog(row);
                if(log.isPresent()) {complete(row,log.get(),chain.receipt(log.get().getTransactionHash()).orElseThrow());return view(rows.get(tenant,id));}
                throw new DeveloperApiException(409,"ORDER_NONCE_USED","Permit2 nonce is already consumed; inspect settlement evidence before further action.");
            }
            if(challengeId==null && signature==null) {
                var proof=rows.cancellation(row);
                return Map.of("id",Long.toString(id),"wallet",row.order().signer(),"status",row.status(),"challengeId",proof.id(),"typedData",cancellationData(row,proof));
            }
            if(challengeId==null || signature==null) throw new IllegalArgumentException("Both cancellation challengeId and signature are required.");
            var proof=rows.cancellation(row,challengeId);
            if(proof.consumed() || proof.deadline()<=DeveloperStore.now()) throw new DeveloperApiException(410,"CANCELLATION_EXPIRED","Cancellation proof expired or was already consumed.");
            try {
                var digest=new org.web3j.crypto.StructuredDataEncoder(developer.encode(cancellationData(row,proof))).hashStructuredData();
                if(!signature.matches("0x[0-9a-fA-F]{130}") || !signer.recoverHash(digest,signature).equalsIgnoreCase(row.order().signer())) throw new SignatureException();
            } catch(Exception invalid) {throw new DeveloperApiException(403,"WALLET_SIGNATURE_REQUIRED","The named wallet must sign this exact cancellation request.");}
            developer.settleReservation(budget(row),"CANCELLING",()->{
                rows.consume(proof);rows.move(row,List.of("OPEN","UNKNOWN"),"CANCELLING",null,null,"Cancellation admitted once; Permit2 nonce invalidation pending.",false);
            });
            var evidence=new ExecutionEvidence(props.chainId(),snapshot->rows.observed(row,"cancellation",snapshot));
            try {
                var nonce=row.order().nonce();
                String data=FunctionEncoder.encode(new Function("invalidateUnorderedNonces",List.of(new Uint256(nonce.shiftRight(8)),new Uint256(BigInteger.ONE.shiftLeft(nonce.intValue()&255))),List.of()));
                var receipt=observe(evidence,()->chain.as(row.order().signer()).send(IntentSigner.PERMIT2,data));
                sameFork(row);
                if(!receipt.isStatusOK() || receipt.getBlockHash()==null || receipt.getFrom()==null || !receipt.getFrom().equalsIgnoreCase(row.order().signer())
                        || receipt.getTo()==null || !receipt.getTo().equalsIgnoreCase(IntentSigner.PERMIT2) || !original.nonceUsed(row.order()))
                    throw new IllegalStateException("Nonce invalidation could not be verified.");
                // A matching fill that won the race must count as spending, not as a refunded cancellation.
                var filled=filledLog(row);
                if(filled.isPresent()) complete(row,filled.get(),chain.receipt(filled.get().getTransactionHash()).orElseThrow());
                else developer.settleReservation(budget(row),"CANCELLED",()->rows.move(row,List.of("CANCELLING"),"CANCELLED",receipt.getTransactionHash(),null,"Confirmed Permit2 nonce invalidation; no matching fill was observed.",true));
            } catch(Exception uncertain) {
                var current=rows.get(tenant,id);
                if(current.status().equals("CANCELLING")) developer.settleReservation(budget(row),"UNKNOWN",()->rows.move(row,List.of("CANCELLING"),"UNKNOWN",null,null,"Cancellation outcome is unknown; inspect evidence and do not resubmit.",false));
            }
            var current=rows.get(tenant,id);
            if(Set.of("CANCELLED","FILLED").contains(current.status())) cleanup(current);
            return view(rows.get(tenant,id));
        });
    }
    private void cleanup(DeveloperOrderStore.Row row) {
        var evidence=new ExecutionEvidence(props.chainId(),snapshot->rows.observed(row,"cleanup",snapshot));
        try {observe(evidence,()->{
            var desired=rows.approvedMaximum(row.order().signer(),row.order().tokenIn());
            var current=erc20(row.order().tokenIn(),"allowance",new Address(row.order().signer()),new Address(IntentSigner.PERMIT2));
            // Cleanup can only reduce an allowance. A different activation must explicitly authorize any increase.
            if(current.compareTo(desired)>0) chain.as(row.order().signer()).send(row.order().tokenIn(),FunctionEncoder.encode(new Function("approve",List.of(new Address(IntentSigner.PERMIT2),new Uint256(desired)),List.of())));
            return null;
        });} catch(Exception uncertain) { /* The confirmed consumed order nonce remains unusable even if cleanup is unavailable. */ }
    }
    @Scheduled(fixedDelay=5000,initialDelay=10000)
    void tick() {
        if(!enabled) return;
        try {fork();}catch(RuntimeException unavailable){return;}
        for(var row:rows.expired()) {try {expire(row);}catch(RuntimeException ignored){}}
        for(var row:rows.open()) {try {fill(row);}catch(Exception unavailable){rows.note(row,"Waiting for a verified trigger, policy and RPC dependencies; no automatic retry after submission.");}}
    }
    private void expire(DeveloperOrderStore.Row initial) {
        wallet.coordinated(initial.order().signer(),"order:"+initial.id(),()->{
            var row=rows.get(initial.tenant(),initial.id());if(!Set.of("DRAFT","AUTHORIZED","OPEN").contains(row.status())) return null;
            if(row.status().equals("OPEN") && (row.forkBlock()!=chain.forkBlock() || !row.settlement().equalsIgnoreCase(original.settlement()))) {
                terminal(row,"RESET","Fork or settlement changed; the prior reservation remains held for evidence review.");return null;
            }
            if(row.status().equals("OPEN") && original.nonceUsed(row.order())) {
                var event=filledLog(row);
                if(event.isPresent()) complete(row,event.get(),chain.receipt(event.get().getTransactionHash()).orElseThrow());
                else developer.settleReservation(budget(row),"UNKNOWN",()->rows.move(row,List.of("OPEN"),"UNKNOWN",null,null,"Expired order nonce was consumed; settlement evidence is incomplete.",false));
                return null;
            }
            // Permit2 judges expiry by block time. A server-clock deadline alone cannot release a live signature's hold.
            if(row.status().equals("OPEN") && chain.time()<=row.order().deadline()) return null;
            boolean admitted=row.status().equals("OPEN") && developer.reservation(row.tenant(),"order:"+row.id())!=null;
            terminal(row,"EXPIRED","Order expired without an admitted fill; its signature was discarded.");
            if(admitted) cleanup(rows.get(row.tenant(),row.id()));
            return null;
        });
    }
    private void fill(DeveloperOrderStore.Row initial) throws Exception {
        wallet.coordinated(initial.order().signer(),"order:"+initial.id(),()->{
            var row=rows.get(initial.tenant(),initial.id());if(!row.status().equals("OPEN")) return null;
            if(row.forkBlock()!=chain.forkBlock() || !row.settlement().equalsIgnoreCase(original.settlement())) {terminal(row,"RESET","The private fork or settlement changed. Create a fresh order; prior reservations remain held for evidence review.");return null;}
            DeveloperStore.PolicyView p;
            try {p=active(row);}catch(DeveloperApiException changed) {
                if("ORDER_EXPIRED".equals(changed.code)) expire(row);
                else rows.note(row,"Order is suspended: "+changed.getMessage()+" Cancel with a wallet signature to release its reservation.");
                return null;
            }
            if(original.nonceUsed(row.order())) {
                var event=filledLog(row);
                if(event.isPresent()) complete(row,event.get(),chain.receipt(event.get().getTransactionHash()).orElseThrow());
                else developer.settleReservation(budget(row),"UNKNOWN",()->rows.move(row,List.of("OPEN"),"UNKNOWN",null,null,"Permit2 nonce was consumed, but complete settlement evidence is unavailable.",false));
                return null;
            }
            if(!original.triggered(row.order()).met()) return null;
            var limits=developer.constraints(row.tenant(),row.policyId());
            var routes=dexes.routes().stream().filter(r->limits.allowedProtocols()==null || limits.allowedProtocols().contains(r.dex().name())).toList();
            var o=row.order();var engine=new Solver(routes,o.amountIn(),(route,amount)->dexes.quote(route,o.tokenIn(),o.tokenOut(),amount));
            var plan=Solver.winner(engine.bids(policy.policy().routing(),null));
            if(plan.isEmpty() || plan.get().amountOut().compareTo(o.minAmountOut())<0) {rows.note(row,"Trigger met, but no permitted route currently pays the signed minimum.");return null;}
            try {checks(row.tenant(),p,o,plan.get().amountOut());verify(row,row.resource().signature());}
            catch(DeveloperApiException rejected) {rows.note(row,"Policy blocks this fill: "+rejected.getMessage());return null;}
            var valuation=quote(row);
            developer.refreshReservation(budget(row),valuation,()->rows.move(row,List.of("OPEN"),"EXECUTING",null,null,"Execution admitted once; settlement pending.",false));
            var evidence=new ExecutionEvidence(props.chainId(),snapshot->rows.observed(row,"fill",snapshot));
            try {
                var receipt=observe(evidence,()->solver.send(row.settlement(),Orders.fillCalldata(o,row.resource().signature(),plan.get().legs())));
                var event=receipt.getLogs().stream().filter(l->filledFor(row,l)).findFirst().orElseThrow();complete(row,event,receipt);
            } catch(Exception e) {
                developer.settleReservation(budget(row),"UNKNOWN",()->rows.move(row,List.of("EXECUTING"),"UNKNOWN",null,null,"Settlement outcome is unknown; inspect evidence and do not resubmit.",false));
            }
            return null;
        });
    }
    private boolean filledFor(DeveloperOrderStore.Row row,Log log) {
        return log.getAddress()!=null && log.getAddress().equalsIgnoreCase(row.settlement()) && log.getTopics().size()==4 && log.getTopics().getFirst().equalsIgnoreCase(Orders.FILLED_TOPIC)
                && Numeric.toBigInt(log.getTopics().get(1)).equals(Numeric.toBigInt(row.order().signer())) && Numeric.toBigInt(log.getTopics().get(2)).equals(row.order().nonce());
    }
    private void complete(DeveloperOrderStore.Row row,Log log,TransactionReceipt receipt) {
        complete(row,log,receipt,true);
    }
    void reconcileFill(DeveloperOrderStore.Row row,Log log,TransactionReceipt receipt) {
        complete(row,log,receipt,false);
    }
    private void complete(DeveloperOrderStore.Row row,Log log,TransactionReceipt receipt,boolean reduceAllowance) {
        if(!filledFor(row,log) || !receipt.isStatusOK() || receipt.getBlockHash()==null || !receipt.getBlockHash().equalsIgnoreCase(log.getBlockHash())) throw new DeveloperApiException(502,"SETTLEMENT_UNKNOWN","Complete matching fill evidence is unavailable.");
        String data=Numeric.cleanHexPrefix(log.getData());if(data.length()!=128) throw new IllegalStateException("Unexpected Filled event data.");
        BigInteger input=Numeric.toBigInt(data.substring(0,64)),output=Numeric.toBigInt(data.substring(64,128));
        if(!input.equals(row.order().amountIn()) || output.compareTo(row.order().minAmountOut())<0) throw new IllegalStateException("Fill does not match signed input/minimum.");
        sameFork(row);
        var latest=rows.get(row.tenant(),row.id());ExecutionEvidence.Snapshot prior=null;
        if(latest.evidence()!=null) {
            var phases=developer.decode(latest.evidence(),Map.class);
            if(phases.get("fill")!=null) prior=developer.decode(developer.encode(phases.get("fill")),ExecutionEvidence.Snapshot.class);
        }
        var evidence=new ExecutionEvidence(props.chainId(),snapshot->rows.observed(row,"fill",snapshot),prior);evidence.mined(receipt);
        developer.settleReservation(budget(row),"FILLED",()->rows.move(row,List.of("OPEN","EXECUTING","UNKNOWN","CANCELLING"),"FILLED",receipt.getTransactionHash(),props.token(row.order().tokenOut()).format(output),"Confirmed Filled event for the exact signed order.",true));
        if(reduceAllowance)cleanup(rows.get(row.tenant(),row.id()));
    }
}
