package com.agentwallet;

import com.agentwallet.DeveloperApiFilter.Principal;
import com.agentwallet.DeveloperStore.IntentRow;
import com.agentwallet.DeveloperStore.PolicyView;
import com.agentwallet.WalletProperties.Policy;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;

/** v1 adapters over the existing policy, wallet, signer and simulation services. Fork only. */
@RestController
@RequestMapping("/v1")
public class DeveloperController {
    private final DeveloperStore store;
    private final PolicyEngine engine;
    private final WalletProperties props;
    private final WalletService wallet;
    private final IntentSigner signer;
    private final Chain chain;
    private final String sandboxUrl;
    private DeveloperTelemetry telemetry;
    private DeveloperAccess access;
    private DeveloperOrders orders;
    private SafeService safe;
    private DeveloperReconciliation reconciliation;
    private DeveloperRetention retention;
    @Value("${mandate.tenant-mcp-enabled:false}") private boolean tenantMcpEnabled;
    @org.springframework.beans.factory.annotation.Autowired
    void safe(SafeService safe){this.safe=safe;}
    @org.springframework.beans.factory.annotation.Autowired
    void reconciliation(DeveloperReconciliation reconciliation){this.reconciliation=reconciliation;}
    @org.springframework.beans.factory.annotation.Autowired
    void retention(DeveloperRetention retention){this.retention=retention;}
    @org.springframework.beans.factory.annotation.Autowired
    void orders(DeveloperOrders orders) {this.orders=orders;}
    private UsdValuation valuation;
    @org.springframework.beans.factory.annotation.Autowired
    void valuation(UsdValuation valuation) {this.valuation=valuation;}
    @org.springframework.beans.factory.annotation.Autowired
    void access(DeveloperAccess access) { this.access=access; }
    @org.springframework.beans.factory.annotation.Autowired
    void telemetry(DeveloperTelemetry telemetry) { this.telemetry=telemetry; }
    private boolean tracking(HttpServletRequest r) { return !"1".equals(r.getHeader("DNT")) && !"1".equals(r.getHeader("Sec-GPC")); }
    private void count(HttpServletRequest r,String event) { if(telemetry!=null && tracking(r)) { try { telemetry.count(event,"server"); } catch(RuntimeException ignored) { } } }
    private void first(HttpServletRequest r,String tenant,String event) { if(telemetry!=null && tracking(r)) { try { telemetry.first(tenant,event); } catch(RuntimeException ignored) { } } }
    public DeveloperController(DeveloperStore store, PolicyEngine engine, WalletProperties props, WalletService wallet,
                               IntentSigner signer, Chain chain, @Value("${mandate.sandbox-url:https://demo.mandate.fund}") String sandboxUrl) {
        this.store=store; this.engine=engine; this.props=props; this.wallet=wallet; this.signer=signer; this.chain=chain;
        var uri = java.net.URI.create(sandboxUrl);
        if (!("https".equals(uri.getScheme()) || ("http".equals(uri.getScheme()) && Set.of("localhost","127.0.0.1").contains(uri.getHost())))
                || uri.getRawQuery()!=null || uri.getRawFragment()!=null || uri.getUserInfo()!=null || uri.getHost()==null)
            throw new IllegalArgumentException("Sandbox URL must be HTTPS, or HTTP on localhost, without credentials, query or fragment.");
        this.sandboxUrl=sandboxUrl.replaceAll("/+$", "");
    }
    private Principal principal(HttpServletRequest r, String scope) {
        Principal p = (Principal) r.getAttribute(DeveloperApiFilter.PRINCIPAL); p.require(scope); return p;
    }
    private Object write(HttpServletRequest r, String scope, JsonNode body, java.util.function.Supplier<Object> work) {
        Principal p=principal(r,scope);
        return store.idempotent(p.tenant(), r.getRequestURI(), r.getHeader("Idempotency-Key"), body, work);
    }
    private static void fields(JsonNode node, String... allowed) {
        if (node==null || !node.isObject()) throw new IllegalArgumentException("Expected a JSON object.");
        Set<String> names=Set.of(allowed);
        node.fieldNames().forEachRemaining(k -> { if (!names.contains(k)) throw new IllegalArgumentException("Unsupported field: " + k); });
    }
    private static String text(JsonNode node, String name) {
        JsonNode value=node.get(name);
        if(value==null || !value.isTextual() || value.textValue().isBlank() || value.textValue().length()>256)
            throw new IllegalArgumentException(name+" must be a non-empty string of at most 256 characters.");
        return value.textValue();
    }
    private static int integer(JsonNode node, String name, int fallback) {
        JsonNode value=node.get(name);
        if(value==null) return fallback;
        if(!value.isIntegralNumber() || !value.canConvertToInt()) throw new IllegalArgumentException(name+" must be an integer.");
        return value.intValue();
    }
    private static String amount(JsonNode node) {
        String value=text(node,"amount");
        if(!value.matches("[0-9]{1,78}(\\.[0-9]{1,18})?")) throw new IllegalArgumentException("amount must be a positive decimal string in token units.");
        return value;
    }
    private static int version(JsonNode body) {
        int value=integer(body,"version",-1);
        if(value<1) throw new IllegalArgumentException("version must be a positive integer.");
        return value;
    }
    private Policy configuration(JsonNode body) {
        fields(body,"maxSlippageBps","perTradeCap","routing");
        if(!body.has("maxSlippageBps") || !body.has("perTradeCap") || !body.get("perTradeCap").isObject())
            throw new IllegalArgumentException("maxSlippageBps and perTradeCap are required.");
        int slippage=integer(body,"maxSlippageBps",-1);
        var caps=new LinkedHashMap<String,java.math.BigDecimal>();
        body.get("perTradeCap").fields().forEachRemaining(e -> {
            String value=e.getValue().asText();
            if(!(e.getValue().isNumber() || e.getValue().isTextual()) || !value.matches("[0-9]{1,78}(\\.[0-9]{1,18})?"))
                throw new IllegalArgumentException("Token caps must be non-negative decimal values.");
            caps.put(e.getKey(),new java.math.BigDecimal(value));
        });
        String routing=body.has("routing") ? text(body,"routing") : engine.policy().routing();
        // A tenant policy may restrict caps/slippage; routing remains the existing server's choice.
        if(!routing.equals(engine.policy().routing())) throw new IllegalArgumentException("routing must match the server routing: "+engine.policy().routing());
        return engine.validated(new Policy(slippage,caps,routing),routing);
    }
    private DeveloperConstraints constraints(JsonNode body) {
        fields(body,"dailyTokenCap","allowedOutputTokens","allowedProtocols","maxTradeUSD","dailyLimitUSD");
        var caps=new LinkedHashMap<String,String>();
        if(body.has("dailyTokenCap")) {
            JsonNode node=body.get("dailyTokenCap");
            if(!node.isObject()) throw new IllegalArgumentException("dailyTokenCap must be an object.");
            node.fields().forEachRemaining(e->{
                String symbol="BNB".equalsIgnoreCase(e.getKey())?"BNB":props.symbol(e.getKey());
                if(symbol==null || !e.getValue().isTextual() || !e.getValue().textValue().matches("[0-9]{1,78}(\\.[0-9]{1,18})?"))
                    throw new IllegalArgumentException("Daily token caps must be exact non-negative decimal strings for configured tokens.");
                int decimals="BNB".equals(symbol)?18:props.token(symbol).decimals();
                java.math.BigInteger raw;
                try { raw=new java.math.BigDecimal(e.getValue().textValue()).movePointRight(decimals).toBigIntegerExact(); }
                catch(ArithmeticException e1) { throw new IllegalArgumentException("Daily cap exceeds token precision."); }
                if(raw.bitLength()>256 || caps.putIfAbsent(symbol,e.getValue().textValue())!=null)
                    throw new IllegalArgumentException("Duplicate daily cap or amount exceeds uint256.");
            });
        }
        return new DeveloperConstraints(caps,constraintList(body,"allowedOutputTokens",true),constraintList(body,"allowedProtocols",false),usdLimit(body,"maxTradeUSD"),usdLimit(body,"dailyLimitUSD"));
    }
    private String usdLimit(JsonNode node,String field) {
        if(!node.has(field) || node.get(field).isNull()) return null;
        if(!node.get(field).isTextual() || !node.get(field).textValue().matches("[0-9]{1,12}(\\.[0-9]{1,6})?"))
            throw new IllegalArgumentException(field+" must be a non-negative USD decimal string with up to 6 fractional digits.");
        return node.get(field).textValue();
    }
    private UsdValuation.Quote quote(DeveloperConstraints constraints,String token,BigInteger amount) {
        if(!constraints.usdLimited()) return null;
        if(valuation==null) throw new DeveloperApiException(503,"USD_PRICE_UNAVAILABLE","USD valuation is not configured.");
        return valuation.quote(token,amount);
    }
    private List<String> constraintList(JsonNode body,String field,boolean token) {
        if(!body.has(field) || body.get(field).isNull()) return null;
        JsonNode node=body.get(field);
        int maximum=token?props.tokens().size():props.dexes().size()+1;
        if(!node.isArray() || node.size()>maximum) throw new IllegalArgumentException(field+" must be a bounded array or null.");
        var result=new ArrayList<String>();
        for(var value:node) {
            String name=value.isTextual()?(token?props.symbol(value.textValue()):value.textValue()):null;
            if(name==null || (!token && !"WBNB.deposit".equals(name) && props.dexes().stream().noneMatch(d->d.name().equals(name))) || result.contains(name))
                throw new IllegalArgumentException("Unknown or duplicate entry in "+field+".");
            result.add(name);
        }
        return result;
    }
    private List<String> extraPreflight(String tenant,PolicyView p,JsonNode request) {
        String in=text(request,"tokenIn");
        var token="BNB".equalsIgnoreCase(in)?new WalletProperties.Token(SwapIntent.NATIVE,18):props.token(in);
        if(token==null) return List.of();
        var reasons=new ArrayList<>(store.constraints(tenant,p.id()).check(props,token.address(),text(request,"tokenOut"),token.toRaw(amount(request))));
        String symbol="BNB".equalsIgnoreCase(in)?"BNB":props.symbol(in);BigInteger amount=token.toRaw(amount(request));
        UsdValuation.Quote quote=null;
        try {quote=quote(store.constraints(tenant,p.id()),symbol,amount);}
        catch(DeveloperApiException e) {reasons.add(e.getMessage());}
        reasons.addAll(store.budgetReasons(tenant,p.id(),symbol,amount,quote));
        return reasons;
    }
    @GetMapping("/policies/{id}/constraints") public Object getConstraints(@PathVariable String id,HttpServletRequest r) {
        return store.constraintsView(principal(r,"policies:read").tenant(),id);
    }
    @PatchMapping("/policies/{id}/constraints") public Object updateConstraints(@PathVariable String id,@RequestBody JsonNode body,HttpServletRequest r) {
        fields(body,"version","constraints"); int version=version(body); var constraints=constraints(body.get("constraints"));
        return write(r,"policies:write",body,()->store.updateConstraints(principal(r,"policies:write").tenant(),id,version,constraints,rawCaps(constraints)));
    }
    private Map<String,String> rawCaps(DeveloperConstraints constraints) {
        var rawCaps=new LinkedHashMap<String,String>();
        constraints.dailyTokenCap().forEach((token,cap)->rawCaps.put(token,new java.math.BigDecimal(cap)
                .movePointRight("BNB".equals(token)?18:props.token(token).decimals()).toBigIntegerExact().toString()));
        return rawCaps;
    }
    @GetMapping("/policies/{id}/spending") public Object spending(@PathVariable String id,HttpServletRequest r) {
        return store.spendingView(principal(r,"policies:read").tenant(),id);
    }
    private PolicyView active(String tenant,String id) {
        PolicyView p=store.policy(tenant,id);
        if(p.revoked()) throw new DeveloperApiException(409,"POLICY_REVOKED","This policy was revoked.");
        return p;
    }
    private List<String> preflight(Policy p,JsonNode intent) {
        fields(intent,"action","tokenIn","tokenOut","amount","slippageBps");
        String action=text(intent,"action"), in=text(intent,"tokenIn"), out=text(intent,"tokenOut");
        String quantity=amount(intent);
        int slippage=integer(intent,"slippageBps",p.maxSlippageBps());
        if(slippage<0 || slippage>10000) throw new IllegalArgumentException("slippageBps must be between 0 and 10000.");
        var reasons=new ArrayList<String>();
        if(!Set.of("swap","wrap").contains(action)) { reasons.add("Only swap and wrap requests are implemented; external transfers are unavailable."); return reasons; }
        boolean nativeIn="BNB".equalsIgnoreCase(in);
        var tokenIn=nativeIn ? new WalletProperties.Token(SwapIntent.NATIVE,18) : props.token(in);
        var tokenOut=props.token(out);
        if(tokenIn==null) reasons.add("tokenIn is not on the token allowlist");
        if(tokenOut==null) reasons.add("tokenOut is not on the token allowlist");
        if(tokenIn==null || tokenOut==null) return reasons;
        if(("wrap".equals(action) && !nativeIn) || ("swap".equals(action) && nativeIn)) reasons.add("Use action wrap for BNB to WBNB and action swap for ERC-20 swaps.");
        var raw=tokenIn.toRaw(quantity);
        var probe=new SwapIntent(tokenIn.address(),tokenOut.address(),raw,BigInteger.ZERO,BigInteger.ZERO,DeveloperStore.now()+300,false);
        reasons.addAll(engine.check(p,probe,null,DeveloperStore.now(),false));
        if(slippage>p.maxSlippageBps()) reasons.add("requested slippage exceeds policy maxSlippageBps of "+p.maxSlippageBps());
        return reasons;
    }
    @PostMapping("/analytics/events") public Map<String,Object> analytics(@RequestBody JsonNode body,HttpServletRequest r) {
        fields(body,"event"); String name=text(body,"event");
        if(!DeveloperTelemetry.BROWSER_EVENTS.contains(name)) throw new IllegalArgumentException("Unsupported analytics event.");
        if(telemetry!=null && tracking(r)) telemetry.browser(name);
        return Map.of("accepted",telemetry!=null && telemetry.enabled() && tracking(r));
    }
    @GetMapping("/health") public Map<String,Object> health() { return Map.of("status","ok","version","v1","environment","sandbox","chainReadiness","not_checked"); }
    @GetMapping("/networks") public Map<String,Object> networks() { return Map.of("networks",List.of(Map.of("chainId",props.chainId(),"name","Local BSC fork","production",false))); }
    @GetMapping("/capabilities") public Map<String,Object> capabilities() {
        var supported=new ArrayList<>(List.of("isolated_policy_sessions","token_unit_caps","slippage_limits","policy_evaluation","external_wallet_swap_intents","simulation","execution_records","developer_wallet_signin","developer_credentials","daily_token_limits","output_token_restrictions","protocol_restrictions"));
        var unavailable=new ArrayList<>(List.of("usd_limits","tenant_orders","production_execution","contract_enforced_swap_policies","safe","privy","cow_protocol"));
        if(orders!=null && orders.enabled()) {supported.add("tenant_orders");unavailable.remove("tenant_orders");}
        if(safe!=null&&safe.enabled()){supported.add("safe");unavailable.remove("safe");}
        if(access!=null)supported.add("erc1271_ownership");
        if(tenantMcpEnabled)supported.add("tenant_mcp");
        if(reconciliation!=null&&reconciliation.enabled())supported.add("settlement_reconciliation");
        if(valuation!=null && valuation.configured()) {supported.add("usd_limits");unavailable.remove("usd_limits");}
        if(access!=null && access.fundingEnabled()) supported.add("session_wallet_funding");else unavailable.add("session_wallet_funding");
        var result=new LinkedHashMap<String,Object>(Map.of("environment","sandbox","chainId",props.chainId(),"policyEnforcement","application", "walletAuthorization","external_eip712_signature",
                "supported",supported,"unavailable",unavailable,
                "tokens",props.tokens(),"executionProviders",props.dexes().stream().map(WalletProperties.Dex::name).toList(),
                "routing",engine.policy().routing(),"analyticsEnabled",telemetry!=null && telemetry.enabled()));
        result.put("usdValuation",Map.of("sourceChainId",56,"configured",valuation!=null && valuation.configured(),"tokens",valuation==null?List.of():valuation.tokens(),"basis","live_oracle_reference_input","freshnessRequired",true));
        if(orders!=null) result.put("orders",orders.metadata());
        if(safe!=null)result.put("safe",safe.metadata());
        result.put("mcp",Map.of("enabled",tenantMcpEnabled,"endpoint","/v1/mcp","protocolVersion",TenantMcpController.VERSION,"transport","stateless_streamable_http","authentication","scoped_bearer"));
        if(reconciliation!=null)result.put("reconciliation",Map.of("enabled",reconciliation.enabled(),"transactionSubmission",false,"requiredConfirmations",reconciliation.confirmations()));
        if(retention!=null)result.put("retention",retention.configuration());
        result.put("coordination",Map.of("backend","shared_jdbc","rateWindow","sliding_60_seconds","walletLocks","connection_owned","ambiguousOutcomesBlockWallet",true));
        return result;
    }
    @GetMapping(value="/openapi.json",produces="application/json") public ClassPathResource openapi() { return new ClassPathResource("static/developer-openapi.json"); }
    @PostMapping("/sandbox/sessions") public Map<String,Object> session(@RequestBody JsonNode body,HttpServletRequest r) {
        requireFork(); fields(body,"policy","constraints");
        var constraints=body.has("constraints")?constraints(body.get("constraints")):DeveloperConstraints.unrestricted();
        var handoff=store.createSession(configuration(body.get("policy")),constraints,rawCaps(constraints));
        count(r,"sandbox_session_created");
        return Map.of("session",handoff.session(),"redirectUrl",sandboxUrl+"/sandbox.html#session="+handoff.reference(),"referenceExpiresIn",300,"mode","policy_locked");
    }
    @PostMapping("/sandbox/sessions/claim") public Map<String,Object> claim(@RequestBody JsonNode body) {
        fields(body,"reference"); var claim=store.claim(text(body,"reference"));
        return Map.of("session",claim.session(),"token",claim.token(),"scopes",DeveloperApiFilter.GUEST_SCOPES.stream().sorted().toList());
    }
    @PostMapping("/policies") public Object createPolicy(@RequestBody JsonNode body,HttpServletRequest r) {
        Policy configuration=configuration(body);
        return write(r,"policies:write",body,()->store.createPolicy(principal(r,"policies:write").tenant(),configuration));
    }
    @GetMapping("/policies/{id}") public PolicyView getPolicy(@PathVariable String id,HttpServletRequest r) { return store.policy(principal(r,"policies:read").tenant(),id); }
    @PatchMapping("/policies/{id}") public Object updatePolicy(@PathVariable String id,@RequestBody JsonNode body,HttpServletRequest r) {
        fields(body,"version","configuration"); version(body); Policy configuration=configuration(body.get("configuration"));
        return write(r,"policies:write",body,()->store.updatePolicy(principal(r,"policies:write").tenant(),id,version(body),configuration,false));
    }
    @PostMapping("/policies/{id}/revoke") public Object revokePolicy(@PathVariable String id,@RequestBody JsonNode body,HttpServletRequest r) {
        fields(body,"version"); version(body);
        return write(r,"policies:write",body,()->{ var p=active(principal(r,"policies:write").tenant(),id); return store.updatePolicy(principal(r,"policies:write").tenant(),id,version(body),p.configuration(),true); });
    }
    @PostMapping("/policies/{id}/evaluate") public Map<String,Object> evaluate(@PathVariable String id,@RequestBody JsonNode body,HttpServletRequest r) {
        fields(body,"intent"); var p=active(principal(r,"policies:evaluate").tenant(),id);
        var reasons=new ArrayList<>(preflight(p.configuration(),body.get("intent")));
        reasons.addAll(extraPreflight(principal(r,"policies:evaluate").tenant(),p,body.get("intent")));
        count(r,"policy_evaluated"); if(!reasons.isEmpty()) first(r,principal(r,"policies:evaluate").tenant(),"first_policy_rejection");
        return Map.of("policyId",p.id(),"policyVersion",p.version(),"allowed",reasons.isEmpty(),"reasons",reasons,"stage","preflight",
                "enforcement","application","marketQuoteChecked",false,"walletAuthorizationRequired",true);
    }
    private void requireFork() { if(props.chainId()!=31337) throw new DeveloperApiException(503,"SANDBOX_ONLY","Developer infrastructure is restricted to chain 31337."); }
    @PostMapping("/intents") public Object createIntent(@RequestBody JsonNode body,HttpServletRequest r) {
        requireFork(); fields(body,"policyId","wallet","intent");
        return write(r,"intents:write",body,()->{
            Principal owner=principal(r,"intents:write"); var p=active(owner.tenant(),text(body,"policyId"));
            String address=text(body,"wallet");
            if(!address.matches("0x[0-9a-fA-F]{40}") || address.equalsIgnoreCase(chain.wallet())
                    || address.equalsIgnoreCase(org.web3j.crypto.Credentials.create(props.orders().solverKey()).getAddress()))
                throw new IllegalArgumentException("Use an external wallet address; the shared demo and solver wallets are unavailable through v1.");
            String deployed=chain.code(address);
            if(deployed!=null&&!deployed.equals("0x"))throw new DeveloperApiException(409,"SAFE_ENDPOINT_REQUIRED","Contract wallets must use the supported Safe transaction lifecycle.");
            var request=body.get("intent");
            var reasons=new ArrayList<>(preflight(p.configuration(),request)); reasons.addAll(preflight(engine.policy(),request)); reasons.addAll(extraPreflight(owner.tenant(),p,request));
            if(!reasons.isEmpty()) throw new DeveloperApiException(409,"POLICY_REJECTED",String.join("; ",reasons));
            long fork=chain.forkBlock();
            if(fork<=0)throw new DeveloperApiException(503,"FORK_REQUIRED","A verifiable private fork is required.");
            var d=wallet.draftDeveloperIntent(text(request,"tokenIn"),text(request,"tokenOut"),amount(request),integer(request,"slippageBps",p.configuration().maxSlippageBps()),null,false,address,store.constraints(owner.tenant(),p.id()));
            if(chain.forkBlock()!=fork)throw new DeveloperApiException(409,"FORK_CHANGED","Fork changed while drafting; create a fresh draft.");
            store.insertIntent(owner.tenant(),p,d);store.bindFork(owner.tenant(),d.id(),fork);
            return view(store.intent(owner.tenant(),d.id()));
        });
    }
    private Map<String,Object> view(IntentRow row) {
        store.normalIntent(row);
        var result=new LinkedHashMap<String,Object>();
        result.put("id",row.id()); result.put("policyId",row.policyId()); result.put("policyVersion",row.policyVersion());
        result.put("status",row.status()); result.put("wallet",row.wallet()); result.put("draft",row.draft());
        var admission=store.admission(row);if(admission!=null) result.put("spendingAdmission",admission);
        if(row.simulation()!=null) result.put("simulation",store.decode(row.simulation(),Object.class));
        if(row.execution()!=null) result.put("execution",store.decode(row.execution(),Object.class));
        return result;
    }
    @GetMapping("/intents/{id}") public Object getIntent(@PathVariable String id,HttpServletRequest r) { return view(store.intent(principal(r,"intents:read").tenant(),id)); }
    @PostMapping("/intents/{id}/simulate") public Object simulate(@PathVariable String id,@RequestBody JsonNode body,HttpServletRequest r) {
        fields(body);
        return write(r,"intents:simulate",body,()->{ var row=store.intent(principal(r,"intents:simulate").tenant(),id); store.normalIntent(row); var result=wallet.simulateDeveloper(row.tenant(),id); store.simulated(row,result); if(result.received()!=null && result.reasons().isEmpty()) first(r,row.tenant(),"first_successful_simulation"); return result; });
    }
    private Map<String,Object> typedData(IntentRow row) {
        var fields=List.of(Map.of("name","tokenIn","type","address"),Map.of("name","tokenOut","type","address"),Map.of("name","amountIn","type","uint256"),
                Map.of("name","minAmountOut","type","uint256"),Map.of("name","nonce","type","uint256"),Map.of("name","deadline","type","uint256"),Map.of("name","allowPartialFill","type","bool"));
        return Map.of("domain",Map.of("name","AgentWallet","version","1","chainId",props.chainId()),"primaryType","SwapIntent",
                "types",Map.of("EIP712Domain",List.of(Map.of("name","name","type","string"),Map.of("name","version","type","string"),Map.of("name","chainId","type","uint256")),"SwapIntent",fields),"message",row.draft().intent());
    }
    @PostMapping("/intents/{id}/authorize") public Object authorize(@PathVariable String id,@RequestBody JsonNode body,HttpServletRequest r) {
        fields(body,"signature"); requireFork();
        return write(r,"intents:authorize",body,()->{
            var row=store.intent(principal(r,"intents:authorize").tenant(),id); store.activePolicy(row);store.normalIntent(row);
            if(!Set.of("DRAFT","AUTHORIZED").contains(row.status())) throw new DeveloperApiException(409,"INTENT_STATE","Intent cannot be authorized in its current state.");
            if(body.has("signature")) {
                String signature=text(body,"signature");
                try { if(!signature.matches("0x[0-9a-fA-F]{130}") || !signer.recover(row.draft().intent(),signature).equalsIgnoreCase(row.wallet())) throw new IllegalArgumentException("Wallet signature does not match this intent."); }
                catch(java.security.SignatureException e) { throw new IllegalArgumentException("Malformed wallet signature."); }
                store.authorize(row,signature);
                return Map.of("id",id,"status","AUTHORIZED");
            }
            return Map.of("id",id,"wallet",row.wallet(),"typedData",typedData(row),"status",row.status());
        });
    }
    @PostMapping("/intents/{id}/execute") public Object execute(@PathVariable String id,@RequestBody JsonNode body,HttpServletRequest r) {
        fields(body); requireFork();
        return write(r,"intents:execute",body,()->{
            var row=store.intent(principal(r,"intents:execute").tenant(),id); store.activePolicy(row);
            store.normalIntent(row);
            return wallet.coordinated(row.wallet(),row.id(),()->{
            store.sameFork(row.tenant(),row.id(),chain.forkBlock());
            var constraints=store.constraints(row.tenant(),row.policyId());
            var quote=quote(constraints,row.draft().tokenIn(),row.draft().intent().amountIn());
            store.start(row,quote);
            var evidence = new ExecutionEvidence(props.chainId(), snapshot -> store.observedEvidence(row, snapshot));
            try {
                var trade=Chain.observeTransactions(evidence,
                        () -> wallet.executeDeveloper(row.draft().intent(),row.signature(),row.wallet()));
                // Legacy FAILED can include an unconfirmed send. Conservatively expose UNKNOWN, never retry it.
                String status="FAILED".equals(trade.status()) ? "UNKNOWN" : trade.status();
                if(Set.of("FILLED","PARTIAL").contains(status)) first(r,row.tenant(),"first_authorized_execution");
                store.finish(row,status,Map.of("recordType","application","chainId",props.chainId(),"trade",trade,"settlementStatus",status,"chainEvidence",evidence.snapshot()));
            } catch(Exception e) {
                store.finish(row,"UNKNOWN",Map.of("recordType","application","chainId",props.chainId(),"settlementStatus","UNKNOWN","message","Execution outcome is unknown. Inspect the chain and do not resubmit.","chainEvidence",evidence.snapshot()));
                throw new DeveloperApiException(502,"SETTLEMENT_UNKNOWN","Execution outcome is unknown; retrieve this intent and inspect the chain before further action.");
            }
            return view(store.intent(row.tenant(),id));
            });
        });
    }
    @GetMapping("/executions") public Object executions(@RequestParam(defaultValue="0") long offset,@RequestParam(defaultValue="20") int limit,HttpServletRequest r) {
        if(offset<0 || offset>1000000 || limit<1 || limit>100) throw new IllegalArgumentException("offset must be 0–1000000 and limit 1–100.");
        var rows=store.executions(principal(r,"executions:read").tenant(),offset,limit+1);
        return Map.of("items",rows.stream().limit(limit).map(this::view).toList(),"offset",offset,"limit",limit,"hasMore",rows.size()>limit);
    }
    @GetMapping({"/executions/{id}","/executions/{id}/receipt"}) public Object receipt(@PathVariable String id,HttpServletRequest r) {
        var row=store.intent(principal(r,"executions:read").tenant(),id);
        if(!Set.of("EXECUTING","FILLED","PARTIAL","BLOCKED","FAILED","UNKNOWN").contains(row.status())) throw DeveloperApiException.notFound();
        return view(row);
    }
    @RequestMapping("/**") public Object missing() { throw DeveloperApiException.notFound(); }
    @ExceptionHandler(DeveloperApiException.class) public ResponseEntity<?> apiError(DeveloperApiException e,HttpServletRequest r) { return error(e.status,e.code,e.getMessage(),r); }
    @ExceptionHandler({IllegalArgumentException.class,HttpMessageNotReadableException.class,org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class})
    public ResponseEntity<?> invalid(Exception e,HttpServletRequest r) {
        return error(400,"INVALID_REQUEST",e instanceof IllegalArgumentException ? e.getMessage() : "Malformed request body or parameter.",r);
    }
    @ExceptionHandler(Exception.class) public ResponseEntity<?> unavailable(Exception e,HttpServletRequest r) { return error(503,"SERVICE_UNAVAILABLE","A backend dependency is unavailable. Check resource status before retrying a mutation.",r); }
    private ResponseEntity<?> error(int status,String code,String message,HttpServletRequest r) {
        return ResponseEntity.status(status).body(Map.of("error",Map.of("code",code,"message",message,"requestId",String.valueOf(r.getAttribute(DeveloperApiFilter.REQUEST_ID)))));
    }
}
