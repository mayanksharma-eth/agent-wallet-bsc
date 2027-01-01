package com.agentwallet;

import com.agentwallet.WalletProperties.Policy;
import com.agentwallet.WalletService.SwapDraft;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.math.BigInteger;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Durable ownership and admission records. Never stores API keys or session references. */
@Repository
@org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization
public class DeveloperStore {
    public record PolicyView(String id, int version, boolean revoked, Policy configuration) {
        // Token amounts remain exact across JavaScript JSON decoding.
        @com.fasterxml.jackson.annotation.JsonGetter("configuration")
        public Map<String,Object> jsonConfiguration() {
            var caps = new java.util.LinkedHashMap<String,String>();
            configuration.perTradeCap().forEach((k,v) -> caps.put(k,v.toPlainString()));
            return Map.of("maxSlippageBps",configuration.maxSlippageBps(),"perTradeCap",caps,"routing",configuration.routing());
        }
    }
    public record SessionView(String id, String policyId, long expiresAt) {}
    public record Handoff(String reference, SessionView session) {}
    public record Claimed(String token, SessionView session) {}
    public record IntentRow(String id, String tenant, String policyId, int policyVersion, String wallet,
                            SwapDraft draft, String status, String signature, String simulation, String execution) {}
    private final JdbcClient db;
    private final ObjectMapper json;
    private final org.springframework.transaction.support.TransactionTemplate transaction;
    private final SecureRandom random = new SecureRandom();

    public DeveloperStore(JdbcClient db, ObjectMapper json, org.springframework.transaction.PlatformTransactionManager manager) {
        this.db = db; this.json = json;
        this.transaction = new org.springframework.transaction.support.TransactionTemplate(manager);
    }
    private void lockPolicy(String tenant,String id) {
        db.sql("SELECT id FROM developer_policies WHERE tenant=? AND id=? FOR UPDATE").params(tenant,id)
                .query(String.class).optional().orElseThrow(DeveloperApiException::notFound);
    }
    <T> T capacity(String name,Supplier<T> work) {
        return transaction.execute(tx->{db.sql("SELECT name FROM developer_resource_locks WHERE name=? FOR UPDATE").param(name).query(String.class).single();return work.get();});
    }
    void preserveFundingAdmission(String wallet,long fork,String session) {
        String subject=hash(wallet.toLowerCase(java.util.Locale.ROOT)+":"+fork),digest=hash(session);
        if(db.sql("SELECT COUNT(*) FROM developer_funding_admissions WHERE subject_hash=? OR session_hash=?").params(subject,digest).query(Integer.class).single()==0)
            db.sql("INSERT INTO developer_funding_admissions(subject_hash,session_hash) VALUES(?,?)").params(subject,digest).update();
    }
    void admitFunding(String session,String wallet,long fork) {
        capacity("funding-capacity",()->{
            String subject=hash(wallet.toLowerCase(java.util.Locale.ROOT)+":"+fork),digest=hash(session);
            if(db.sql("SELECT COUNT(*) FROM sandbox_funding WHERE session_id=? OR (wallet=? AND fork_block=?)").params(session,wallet,fork).query(Integer.class).single()>0
                    ||db.sql("SELECT COUNT(*) FROM developer_funding_admissions WHERE subject_hash=? OR session_hash=?").params(subject,digest).query(Integer.class).single()>0)
                throw new DeveloperApiException(409,"ALREADY_FUNDED","This session or wallet already requested funding on this fork. Inspect its balances.");
            preserveFundingAdmission(wallet,fork,session);
            db.sql("INSERT INTO sandbox_funding(session_id,wallet,fork_block,status,created_at) VALUES(?,?,?,'PENDING',?)").params(session,wallet,fork,now()).update();return null;
        });
    }
    DeveloperConstraints constraints(String tenant,String id) {
        return db.sql("SELECT constraints FROM developer_policies WHERE tenant=? AND id=?").params(tenant,id)
                .query((r,n)->decode(r.getString(1),DeveloperConstraints.class)).optional().orElseThrow(DeveloperApiException::notFound);
    }
    Map<String,Object> constraintsView(String tenant,String id) {
        return transaction.execute(tx->{lockPolicy(tenant,id); var p=policy(tenant,id);
            return Map.of("policyId",id,"policyVersion",p.version(),"constraints",constraints(tenant,id));});
    }
    Map<String,Object> updateConstraints(String tenant,String id,int version,DeveloperConstraints constraints,Map<String,String> rawCaps) {
        return transaction.execute(tx->{
            lockPolicy(tenant,id); var p=policy(tenant,id);
            if(p.revoked() || p.version()!=version) throw new DeveloperApiException(409,"POLICY_CHANGED","Policy changed or was revoked; fetch it before updating.");
            db.sql("UPDATE developer_policies SET constraints=?,raw_caps=?,version=version+1 WHERE tenant=? AND id=?")
                    .params(encode(constraints),encode(rawCaps),tenant,id).update();
            return constraintsView(tenant,id);
        });
    }
    /** Conservative migration: older admitted developer executions must not disappear from new budgets. */
    @jakarta.annotation.PostConstruct
    void backfillSpending() {
        var previous=db.sql("SELECT i.* FROM developer_intents i WHERE i.status IN ('EXECUTING','FILLED','PARTIAL','FAILED','UNKNOWN') AND EXISTS (SELECT 1 FROM developer_policies p WHERE p.id=i.policy_id AND p.tenant=i.tenant) AND NOT EXISTS (SELECT 1 FROM developer_spending s WHERE s.intent_id=i.id)")
                .query((r,n)->row(r)).list();
        for(var row:previous) transaction.executeWithoutResult(tx->{
            lockPolicy(row.tenant(),row.policyId());
            if(db.sql("SELECT count(*) FROM developer_spending WHERE intent_id=?").param(row.id()).query(Integer.class).single()!=0) return;
            String state=java.util.Set.of("FILLED","PARTIAL").contains(row.status())?"COMMITTED":"HELD";
            // Historical rows have no admission timestamp. Charge the latest possible UTC admission day
            // (the signed deadline) instead of undercounting around midnight. Never release ambiguity.
            String day=java.time.Instant.ofEpochSecond(row.draft().deadline()).atZone(java.time.ZoneOffset.UTC).toLocalDate().toString();
            db.sql("INSERT INTO developer_spending(intent_id,tenant,policy_id,bucket_day,token,amount_raw,state,created_at) VALUES(?,?,?,?,?,?,?,?)")
                    .params(row.id(),row.tenant(),row.policyId(),day,row.draft().tokenIn(),row.draft().intent().amountIn().toString(),state,now()).update();
        });
    }
    private record Spend(String token,BigInteger raw,String state,String usdMicro) {}
    private static String day() { return java.time.LocalDate.now(java.time.ZoneOffset.UTC).toString(); }
    private List<Spend> spending(String tenant,String policyId,String day) {return spending(tenant,policyId,day,"");}
    private List<Spend> spending(String tenant,String policyId,String day,String exclude) {
        // Unresolved reservations survive UTC boundaries; only committed admissions reset daily.
        return db.sql("SELECT token,amount_raw,state,usd_micro FROM developer_spending WHERE tenant=? AND policy_id=? AND (bucket_day=? OR state='HELD') AND state<>'RELEASED' AND intent_id<>?")
                .params(tenant,policyId,day,exclude).query((r,n)->new Spend(r.getString(1),new java.math.BigInteger(r.getString(2)),r.getString(3),r.getString(4))).list();
    }
    Map<String,Object> spendingView(String tenant,String id) {
        return transaction.execute(tx->{
            lockPolicy(tenant,id); String day=day(); var held=new java.util.TreeMap<String,String>(); var committed=new java.util.TreeMap<String,String>();
            for(var spend:spending(tenant,id,day)) {
                var target="HELD".equals(spend.state())?held:committed;
                target.put(spend.token(),new java.math.BigInteger(target.getOrDefault(spend.token(),"0")).add(spend.raw()).toString());
            }
            var spends=spending(tenant,id,day);
            BigInteger usdHeld=BigInteger.ZERO,usdCommitted=BigInteger.ZERO;int unvalued=0;
            for(var spend:spends) {
                if(spend.usdMicro()==null) {unvalued++;continue;}
                if("HELD".equals(spend.state())) usdHeld=usdHeld.add(new BigInteger(spend.usdMicro()));
                else usdCommitted=usdCommitted.add(new BigInteger(spend.usdMicro()));
            }
            return Map.of("policyId",id,"utcDay",day,"accounting","authorized_input_maximum","units","raw_token_units",
                    "held",held,"committed",committed,"unresolvedHoldsCarryForward",true,
                    "usd",Map.of("units","micro_usd","held",usdHeld.toString(),"committed",usdCommitted.toString(),"unvaluedAdmissions",unvalued));
        });
    }
    static long now() { return Instant.now().getEpochSecond(); }
    static String id() { return java.util.UUID.randomUUID().toString(); }
    String secret() { byte[] bytes = new byte[32]; random.nextBytes(bytes); return HexFormat.of().formatHex(bytes); }
    public static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException e) { throw new IllegalStateException("cannot encode resource", e); }
    }
    <T> T decode(String body, Class<T> type) {
        try { return json.readValue(body, type); }
        catch (JsonProcessingException e) { throw new IllegalStateException("cannot decode resource", e); }
    }
    PolicyView createPolicy(String tenant, Policy configuration) {
        String id = id();
        db.sql("INSERT INTO developer_policies(id,tenant,version,body,created_at) VALUES(?,?,1,?,?)")
                .params(id, tenant, encode(configuration), now()).update();
        return policy(tenant, id);
    }
    PolicyView policy(String tenant, String id) {
        return db.sql("SELECT * FROM developer_policies WHERE tenant=? AND id=?").params(tenant, id)
                .query((r, n) -> new PolicyView(r.getString("id"), r.getInt("version"), r.getBoolean("revoked"),
                        decode(r.getString("body"), Policy.class))).optional().orElseThrow(DeveloperApiException::notFound);
    }
    PolicyView updatePolicy(String tenant, String id, int version, Policy configuration, boolean revoke) {
        return transaction.execute(tx->{
            lockPolicy(tenant,id);
            int changed = db.sql("UPDATE developer_policies SET body=?, revoked=?, version=version+1 WHERE tenant=? AND id=? AND version=? AND revoked=FALSE")
                    .params(encode(configuration), revoke, tenant, id, version).update();
            if (changed == 0) throw new DeveloperApiException(409, "POLICY_CHANGED", "Policy changed or was revoked; fetch it before updating.");
            return policy(tenant, id);
        });
    }

    Handoff createSession(Policy configuration) {
        return createSession(configuration,DeveloperConstraints.unrestricted(),Map.of());
    }
    synchronized Handoff createSession(Policy configuration,DeveloperConstraints constraints,Map<String,String> rawCaps) {
        return transaction.execute(tx->{
        db.sql("SELECT name FROM developer_resource_locks WHERE name='sessions-capacity' FOR UPDATE").query(String.class).single();
        if (db.sql("SELECT count(*) FROM sandbox_sessions WHERE expires>?").param(now()).query(Integer.class).single() >= 10000)
            throw new DeveloperApiException(503,"SANDBOX_CAPACITY","Sandbox session capacity reached; try again later.");
        String id = id(), tenant = "sandbox:" + id, reference = secret();
        PolicyView p = createPolicy(tenant, configuration);
        db.sql("UPDATE developer_policies SET constraints=?,raw_caps=? WHERE tenant=? AND id=?")
                .params(encode(constraints),encode(rawCaps),tenant,p.id()).update();
        long expires = now() + 3600;
        db.sql("INSERT INTO sandbox_sessions(id,reference_hash,reference_expires,expires,policy_id) VALUES(?,?,?,?,?)")
                .params(id, hash(reference), now() + 300, expires, p.id()).update();
        return new Handoff(reference, new SessionView(id, p.id(), expires));
        });
    }
    Claimed claim(String reference) {
        if (reference == null || !reference.matches("[a-f0-9]{64}")) throw DeveloperApiException.notFound();
        String token = secret();
        int changed = db.sql("UPDATE sandbox_sessions SET redeemed=TRUE,credential_hash=? WHERE reference_hash=? AND redeemed=FALSE AND reference_expires>? AND expires>?")
                .params(hash(token), hash(reference), now(), now()).update();
        if (changed == 0) throw new DeveloperApiException(410, "SESSION_EXPIRED", "The sandbox link expired or was already used. Create a new session.");
        return new Claimed(token, session(hash(token)).orElseThrow(DeveloperApiException::notFound));
    }
    Optional<SessionView> session(String credentialHash) {
        return db.sql("SELECT * FROM sandbox_sessions WHERE credential_hash=? AND redeemed=TRUE AND expires>?")
                .params(credentialHash, now()).query((r,n) -> new SessionView(r.getString("id"), r.getString("policy_id"), r.getLong("expires"))).optional();
    }
    long sessionExpiry(String id) {
        return db.sql("SELECT expires FROM sandbox_sessions WHERE id=? AND expires>?").params(id,now()).query(Long.class).optional()
                .orElseThrow(()->new DeveloperApiException(410,"SESSION_EXPIRED","Sandbox session expired; create a new one."));
    }
    Optional<DeveloperApiFilter.Principal> credential(String digest) {
        return db.sql("SELECT tenant,scopes FROM developer_keys WHERE token_hash=? AND revoked=FALSE AND expires>?")
                .params(digest,now()).query((r,n) -> new DeveloperApiFilter.Principal(r.getString("tenant"),
                        java.util.Set.copyOf(List.of(decode(r.getString("scopes"),String[].class))),null)).optional();
    }
    void insertIntent(String tenant, PolicyView p, SwapDraft draft) {
        db.sql("INSERT INTO developer_intents(id,tenant,policy_id,policy_version,wallet,body,status,created_at) VALUES(?,?,?,?,?,?,'DRAFT',?)")
                .params(draft.id(), tenant, p.id(), p.version(), draft.wallet(), encode(draft), now()).update();
    }
    void normalIntent(IntentRow row) {
        String kind=db.sql("SELECT wallet_kind FROM developer_intents WHERE tenant=? AND id=?").params(row.tenant(),row.id()).query(String.class).single();
        if(!"eoa".equals(kind))throw new DeveloperApiException(409,"SAFE_ENDPOINT_REQUIRED","Use the owner-authorized Safe transaction lifecycle for this resource.");
    }
    void insertSafeIntent(String tenant,PolicyView policy,SwapDraft draft,long fork,String envelope,String hash,long block) {
        transaction.executeWithoutResult(tx->{
            insertIntent(tenant,policy,draft);bindFork(tenant,draft.id(),fork);
            db.sql("UPDATE developer_intents SET wallet_kind='safe' WHERE id=? AND tenant=?").params(draft.id(),tenant).update();
            db.sql("INSERT INTO developer_safe_intents(intent_id,tenant,envelope,safe_tx_hash,created_block) VALUES(?,?,?,?,?)")
                    .params(draft.id(),tenant,envelope,hash,block).update();
        });
    }
    void bindFork(String tenant,String id,long fork) {
        if(fork<=0)throw new DeveloperApiException(503,"FORK_REQUIRED","A verifiable private fork is required.");
        if(db.sql("UPDATE developer_intents SET fork_block=? WHERE tenant=? AND id=? AND fork_block=0 AND status='DRAFT'")
                .params(fork,tenant,id).update()!=1)throw new DeveloperApiException(409,"FORK_BINDING","Intent fork binding already exists or its state changed.");
    }
    long intentFork(String tenant,String id) {
        return db.sql("SELECT fork_block FROM developer_intents WHERE tenant=? AND id=?").params(tenant,id).query(Long.class).optional().orElseThrow(DeveloperApiException::notFound);
    }
    void sameFork(String tenant,String id,long fork) {
        if(fork<=0 || intentFork(tenant,id)!=fork)throw new DeveloperApiException(409,"FORK_CHANGED","The intent belongs to an earlier or unverified fork; create a new draft.");
    }
    private IntentRow row(java.sql.ResultSet r) throws java.sql.SQLException {
        return new IntentRow(r.getString("id"), r.getString("tenant"), r.getString("policy_id"), r.getInt("policy_version"),
                r.getString("wallet"), decode(r.getString("body"), SwapDraft.class), r.getString("status"),
                r.getString("signature"), r.getString("simulation"), r.getString("execution"));
    }
    IntentRow intent(String tenant, String id) {
        return db.sql("SELECT * FROM developer_intents WHERE tenant=? AND id=?").params(tenant, id)
                .query((r,n) -> row(r)).optional().orElseThrow(()->missingResource(tenant,"intent",id));
    }
    DeveloperApiException missingResource(String tenant,String kind,String id) {
        if(db.sql("SELECT COUNT(*) FROM developer_resource_tombstones WHERE tenant=? AND resource_kind=? AND resource_id=?").params(tenant,kind,id).query(Integer.class).single()>0)
            return new DeveloperApiException(410,"RESOURCE_EXPIRED","The retained resource payload expired; its replay fence remains active.");
        return DeveloperApiException.notFound();
    }
    List<IntentRow> executions(String tenant, long offset, int limit) {
        return db.sql("SELECT * FROM developer_intents WHERE tenant=? AND wallet_kind='eoa' AND status IN ('EXECUTING','FILLED','PARTIAL','BLOCKED','FAILED','UNKNOWN') ORDER BY created_at DESC,id DESC LIMIT ? OFFSET ?")
                .params(tenant, limit, offset).query((r,n) -> row(r)).list();
    }
    void walletReady(String wallet,String operation) {
        int pending=db.sql("SELECT COUNT(*) FROM developer_intents WHERE LOWER(wallet)=? AND id<>? AND status IN ('EXECUTING','CANCELLING','UNKNOWN')")
                .params(wallet.toLowerCase(java.util.Locale.ROOT),operation).query(Integer.class).single();
        int orders=db.sql("SELECT COUNT(*) FROM orders WHERE execution_context='developer' AND LOWER(signer)=? AND CONCAT('order:',id)<>? AND status IN ('APPROVING','EXECUTING','CANCELLING','UNKNOWN')")
                .params(wallet.toLowerCase(java.util.Locale.ROOT),operation).query(Integer.class).single();
        if(pending+orders>0)throw new DeveloperApiException(409,"WALLET_UNRESOLVED","This wallet has an unresolved operation. Reconcile its evidence before admitting another execution.");
    }
    void simulated(IntentRow row, Object simulation) {
        int changed = db.sql("UPDATE developer_intents SET simulation=? WHERE tenant=? AND id=? AND status IN ('DRAFT','AUTHORIZED')")
                .params(encode(simulation), row.tenant(), row.id()).update();
        if (changed == 0) throw new DeveloperApiException(409, "INTENT_STATE", "Intent is already being executed.");
    }
    void authorize(IntentRow row, String signature) {
        int changed = db.sql("UPDATE developer_intents SET signature=?,status='AUTHORIZED' WHERE tenant=? AND id=? AND status IN ('DRAFT','AUTHORIZED')")
                .params(signature, row.tenant(), row.id()).update();
        if (changed == 0) throw new DeveloperApiException(409, "INTENT_STATE", "Intent cannot be authorized in its current state.");
    }
    record BudgetRequest(String id,String tenant,String policyId,int policyVersion,String token,BigInteger amount,long deadline) {}
    private BudgetRequest budget(IntentRow row) {
        return new BudgetRequest(row.id(),row.tenant(),row.policyId(),row.policyVersion(),row.draft().tokenIn(),row.draft().intent().amountIn(),row.draft().deadline());
    }
    private void activeBudgetPolicy(BudgetRequest request) {
        var p=policy(request.tenant(),request.policyId());
        if(p.revoked() || p.version()!=request.policyVersion()) throw new DeveloperApiException(409,"POLICY_CHANGED","Policy was changed or revoked after drafting; create a new authorization.");
        if(request.deadline()<=now()) throw new DeveloperApiException(409,"INTENT_EXPIRED","Authorization expired; create a new one.");
    }
    /** The callback only changes SQL state on this transaction; it must never perform RPC side effects. */
    void reserve(BudgetRequest request,UsdValuation.Quote valuation,Runnable transition) {
        transaction.executeWithoutResult(tx->{
            lockPolicy(request.tenant(),request.policyId());activeBudgetPolicy(request);
            String token=request.token();BigInteger amount=request.amount();String day=day();
            var constraints=constraints(request.tenant(),request.policyId());
            if(constraints.usdLimited() && (!UsdValuation.fresh(valuation) || !valuation.token().equals(token) || !valuation.amountRaw().equals(amount.toString())))
                throw new DeveloperApiException(503,"USD_PRICE_UNAVAILABLE","Fresh USD valuation is required before execution admission.");
            var reasons=budgetReasons(request.tenant(),request.policyId(),token,amount,day,valuation);
            if(!reasons.isEmpty()) throw new DeveloperApiException(409,"DAILY_LIMIT",String.join("; ",reasons));
            transition.run();
            db.sql("INSERT INTO developer_spending(intent_id,tenant,policy_id,bucket_day,token,amount_raw,state,created_at,usd_micro,valuation) VALUES(?,?,?,?,?,?,'HELD',?,?,?)")
                    .param(request.id()).param(request.tenant()).param(request.policyId()).param(day).param(token).param(amount.toString()).param(now())
                    .param(8,valuation==null?null:valuation.usdMicro(),java.sql.Types.VARCHAR)
                    .param(9,valuation==null?null:encode(valuation),java.sql.Types.CLOB).update();
        });
    }
    void start(IntentRow row) {start(row,null);}
    void start(IntentRow row,UsdValuation.Quote valuation) {
        reserve(budget(row),valuation,()->{
            int changed=db.sql("UPDATE developer_intents SET status='EXECUTING',execution_started_at=? WHERE tenant=? AND id=? AND status='AUTHORIZED' AND signature IS NOT NULL")
                    .params(now(),row.tenant(),row.id()).update();
            if(changed==0) throw new DeveloperApiException(409,"EXECUTION_STARTED","Execution already started or requires a wallet signature. Retrieve its status; do not resubmit.");
        });
    }
    /** Atomically update resource state and its existing reservation; uncertainty never releases budget. */
    void settleReservation(BudgetRequest request,String status,Runnable transition) {
        transaction.executeWithoutResult(tx->{
            lockPolicy(request.tenant(),request.policyId());transition.run();
            String state=java.util.Set.of("FILLED","PARTIAL").contains(status)?"COMMITTED"
                    :java.util.Set.of("BLOCKED","CANCELLED","EXPIRED","POLICY_BLOCKED").contains(status)?"RELEASED":"HELD";
            db.sql("UPDATE developer_spending SET state=? WHERE tenant=? AND intent_id=? AND state='HELD'")
                    .params(state,request.tenant(),request.id()).update();
        });
    }
    void finish(IntentRow row,String status,Object execution) {
        settleReservation(budget(row),status,()->{
            if(db.sql("UPDATE developer_intents SET status=?,execution=?,signature=NULL,completed_at=? WHERE tenant=? AND id=? AND status='EXECUTING'")
                    .params(status,encode(execution),now(),row.tenant(),row.id()).update()!=1)
                throw new DeveloperApiException(409,"EXECUTION_STATE","Execution already reached another state; retrieve its status.");
        });
    }
    void reconciled(IntentRow row,Store.Trade trade,ExecutionEvidence.Snapshot evidence) {
        settleReservation(budget(row),"FILLED",()->{
            var execution=Map.of("recordType","application","chainId",31337,"settlementStatus","FILLED","trade",trade,"chainEvidence",evidence,"reconciled",true);
            if(db.sql("UPDATE developer_intents SET status='FILLED',signature=NULL,execution=?,completed_at=? WHERE tenant=? AND id=? AND status IN ('UNKNOWN','EXECUTING')")
                    .params(encode(execution),now(),row.tenant(),row.id()).update()!=1)throw new DeveloperApiException(409,"EXECUTION_STATE","Execution state changed during reconciliation.");
        });
    }
    void safeTransition(IntentRow row,List<String> from,String status,Object execution,boolean terminal) {
        if(db.sql("UPDATE developer_intents SET status=:status,execution=COALESCE(:execution,execution),signature=CASE WHEN :clear THEN NULL ELSE signature END,completed_at=CASE WHEN :terminal THEN :now ELSE completed_at END WHERE tenant=:tenant AND id=:id AND wallet_kind='safe' AND status IN (:from)")
                .param("status",status).param("execution",execution==null?null:encode(execution)).param("clear",terminal||"UNKNOWN".equals(status)).param("terminal",terminal).param("now",now())
                .param("tenant",row.tenant()).param("id",row.id()).param("from",from).update()!=1)
            throw new DeveloperApiException(409,"EXECUTION_STATE","Safe execution state changed; retrieve its status.");
    }
    void safeFinish(IntentRow row,String status,Object execution) {
        settleReservation(budget(row),status,()->{
            if(db.sql("UPDATE developer_intents SET status=?,execution=?,signature=NULL,completed_at=? WHERE tenant=? AND id=? AND wallet_kind='safe' AND status IN ('DRAFT','AUTHORIZED','EXECUTING','CANCELLING','UNKNOWN')")
                    .params(status,encode(execution),now(),row.tenant(),row.id()).update()!=1)throw new DeveloperApiException(409,"EXECUTION_STATE","Safe execution state changed; retrieve its status.");
        });
    }
    void reconciliation(String tenant,String id,String outcome,String detail) {
        db.sql("MERGE INTO developer_reconciliation(tenant,resource_id,checked_at,outcome,detail) KEY(tenant,resource_id) VALUES(?,?,?,?,?)")
                .params(tenant,id,now(),outcome,detail).update();
    }
    void jobStatus(String job,boolean successful,int processed) {
        db.sql("MERGE INTO developer_job_status(job,completed_at,successful,processed) KEY(job) VALUES(?,?,?,?)")
                .params(job,now(),successful,processed).update();
    }
    Map<String,Object> reconciliation(String tenant,String id) {
        return db.sql("SELECT checked_at,outcome,detail FROM developer_reconciliation WHERE tenant=? AND resource_id=?").params(tenant,id)
                .query((r,n)->Map.<String,Object>of("checkedAt",r.getLong(1),"outcome",r.getString(2),"detail",r.getString(3))).optional().orElse(Map.of("outcome","NOT_CHECKED"));
    }
    void observedEvidence(IntentRow row, ExecutionEvidence.Snapshot evidence) {
        var execution = Map.of("recordType", "application", "chainId", evidence.chainId(),
                "settlementStatus", "EXECUTING", "chainEvidence", evidence);
        db.sql("UPDATE developer_intents SET execution=? WHERE tenant=? AND id=? AND status='EXECUTING'")
                .params(encode(execution), row.tenant(), row.id()).update();
    }
    PolicyView activePolicy(IntentRow row) {
        PolicyView p = policy(row.tenant(), row.policyId());
        if (p.revoked() || p.version() != row.policyVersion())
            throw new DeveloperApiException(409, "POLICY_CHANGED", "Policy was changed or revoked after drafting; create a new intent.");
        if (row.draft().deadline() <= now()) throw new DeveloperApiException(409, "INTENT_EXPIRED", "Intent expired; create a new one.");
        return p;
    }
    boolean developerIntent(String id) {
        return db.sql("SELECT count(*) FROM developer_intents WHERE id=?").param(id).query(Integer.class).single()!=0
                ||db.sql("SELECT count(*) FROM developer_resource_tombstones WHERE resource_kind='intent' AND resource_id=?").param(id).query(Integer.class).single()!=0;
    }
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 60000)
    public void expireSessions() {
        db.sql("DELETE FROM developer_wallet_challenges WHERE expires<?").param(now()-3600).update();
        db.sql("DELETE FROM developer_keys WHERE kind='session' AND expires<?").param(now()-3600).update();
        db.sql("UPDATE sandbox_funding SET status='UNKNOWN' WHERE status='PENDING' AND created_at<?").param(now()-600).update();
        db.sql("UPDATE developer_intents SET signature=NULL WHERE status IN ('DRAFT','AUTHORIZED') AND created_at<?").param(now()-600).update();
        db.sql("DELETE FROM developer_policies WHERE tenant IN (SELECT CONCAT('sandbox:',id) FROM sandbox_sessions WHERE expires<=?) AND id NOT IN (SELECT policy_id FROM developer_spending) AND id NOT IN (SELECT policy_id FROM developer_intents) AND id NOT IN (SELECT policy_id FROM developer_orders)").param(now()).update();
        db.sql("DELETE FROM sandbox_sessions WHERE expires<=?").param(now()).update();
    }
    record PolicyBinding(Policy configuration,DeveloperConstraints constraints) {}
    PolicyBinding activeBinding(IntentRow row) {
        return transaction.execute(tx->{
            lockPolicy(row.tenant(),row.policyId());
            return new PolicyBinding(activePolicy(row).configuration(),constraints(row.tenant(),row.policyId()));
        });
    }
    /** Called by the original WalletService, even for attempts through legacy REST/MCP. */
    PolicyBinding executionBinding(SwapIntent intent,String wallet,boolean developerAdmission) {
        var record=db.sql("SELECT * FROM developer_intents WHERE id=?").param(intent.nonce().toString())
                .query((r,n)->row(r)).optional();
        if(record.isEmpty()) { if(developerAdmission||developerIntent(intent.nonce().toString())) throw DeveloperApiException.notFound(); return null; }
        var row=record.get();
        normalIntent(row);
        if(!developerAdmission || !"EXECUTING".equals(row.status()) || !row.draft().intent().equals(intent) || !row.wallet().equalsIgnoreCase(wallet))
            throw new DeveloperApiException(409,"INTENT_BOUND","This intent must execute through its authenticated developer API lifecycle.");
        return activeBinding(row);
    }
    private List<String> budgetReasons(String tenant,String policyId,String token,BigInteger amount,String day,UsdValuation.Quote quote) {
        return budgetReasons(tenant,policyId,token,amount,day,quote,"");
    }
    private List<String> budgetReasons(String tenant,String policyId,String token,BigInteger amount,String day,UsdValuation.Quote quote,String exclude) {
        var constraints=constraints(tenant,policyId);var reasons=new java.util.ArrayList<String>();
        var spends=spending(tenant,policyId,day,exclude);
        if(!constraints.dailyTokenCap().isEmpty()) {
            String body=db.sql("SELECT raw_caps FROM developer_policies WHERE tenant=? AND id=?")
                    .params(tenant,policyId).query(String.class).single();
            var caps=decode(body,java.util.LinkedHashMap.class);Object maximum=caps.get(token);
            BigInteger total=spends.stream().filter(x->x.token().equals(token)).map(Spend::raw).reduce(BigInteger.ZERO,BigInteger::add);
            if(maximum==null || total.add(amount).compareTo(new BigInteger(maximum.toString()))>0)
                reasons.add("Daily token budget would be exceeded, including unresolved reservations.");
        }
        if(constraints.usdLimited()) {
            if(!UsdValuation.fresh(quote) || !quote.token().equals(token) || !quote.amountRaw().equals(amount.toString())) reasons.add("A fresh validated USD price is unavailable.");
            else {
                BigInteger usd=new BigInteger(quote.usdMicro());
                if(constraints.maxTradeUSD()!=null && usd.compareTo(DeveloperConstraints.usdMicro(constraints.maxTradeUSD()))>0)
                    reasons.add("Oracle-valued input exceeds maxTradeUSD.");
                if(constraints.dailyLimitUSD()!=null) {
                    if(spends.stream().anyMatch(x->x.usdMicro()==null)) reasons.add("Daily USD accounting contains unvalued prior admissions; no additional USD-constrained input can be admitted.");
                    else if(spends.stream().map(Spend::usdMicro).map(BigInteger::new).reduce(BigInteger.ZERO,BigInteger::add).add(usd)
                            .compareTo(DeveloperConstraints.usdMicro(constraints.dailyLimitUSD()))>0)
                        reasons.add("Daily USD budget would be exceeded, including unresolved reservations.");
                }
            }
        }
        return reasons;
    }
    List<String> budgetReasons(String tenant,String policyId,String token,BigInteger amount) {
        return budgetReasons(tenant,policyId,token,amount,null);
    }
    List<String> budgetReasons(String tenant,String policyId,String token,BigInteger amount,UsdValuation.Quote quote) {
        return transaction.execute(tx->{lockPolicy(tenant,policyId);return budgetReasons(tenant,policyId,token,amount,day(),quote);});
    }
    Map<String,Object> admission(IntentRow row) {return reservation(row.tenant(),row.id());}
    Map<String,Object> reservation(String tenant,String id) {
        return db.sql("SELECT bucket_day,token,amount_raw,state,usd_micro,valuation FROM developer_spending WHERE tenant=? AND intent_id=?")
                .params(tenant,id).query((r,n)->{
                    var result=new java.util.LinkedHashMap<String,Object>();
                    result.put("utcDay",r.getString(1));result.put("token",r.getString(2));result.put("amountRaw",r.getString(3));result.put("state",r.getString(4));
                    if(r.getString(5)!=null) result.put("usdMicro",r.getString(5));
                    if(r.getString(6)!=null) result.put("valuation",decode(r.getString(6),Object.class));return (Map<String,Object>)result;
                }).optional().orElse(null);
    }
    /** Reprice before a wallet side effect. Holds can increase, never decrease on price moves. */
    void refreshBudget(SwapIntent intent,String wallet,UsdValuation.Quote quote) {
        var row=db.sql("SELECT * FROM developer_intents WHERE id=?").param(intent.nonce().toString()).query((r,n)->row(r)).optional().orElseThrow(DeveloperApiException::notFound);
        refreshReservation(budget(row),quote,()->executionBinding(intent,wallet,true));
    }
    void refreshReservation(BudgetRequest request,UsdValuation.Quote quote,Runnable verification) {
        transaction.executeWithoutResult(tx->{
            lockPolicy(request.tenant(),request.policyId());activeBudgetPolicy(request);verification.run();
            if(db.sql("SELECT count(*) FROM developer_spending WHERE tenant=? AND intent_id=? AND policy_id=? AND token=? AND amount_raw=? AND state='HELD'")
                    .params(request.tenant(),request.id(),request.policyId(),request.token(),request.amount().toString()).query(Integer.class).single()!=1)
                throw new DeveloperApiException(409,"ADMISSION_REQUIRED","The exact durable input reservation is required before execution.");
            var limits=constraints(request.tenant(),request.policyId());if(!limits.usdLimited()) return;
            if(!UsdValuation.fresh(quote) || !quote.token().equals(request.token()) || !quote.amountRaw().equals(request.amount().toString()))
                throw new DeveloperApiException(503,"USD_PRICE_UNAVAILABLE","Fresh USD valuation is required at the execution checkpoint.");
            String previous=db.sql("SELECT usd_micro FROM developer_spending WHERE tenant=? AND intent_id=? AND state='HELD'")
                    .params(request.tenant(),request.id()).query(String.class).optional().orElseThrow(()->new DeveloperApiException(409,"USD_ACCOUNTING","An admitted USD reservation is required."));
            String peak=new BigInteger(previous).max(new BigInteger(quote.usdMicro())).toString();
            var reserved=new UsdValuation.Quote(quote.token(),quote.amountRaw(),peak,quote.price(),quote.sourceChainId());
            var reasons=budgetReasons(request.tenant(),request.policyId(),request.token(),request.amount(),day(),reserved,request.id());
            if(!reasons.isEmpty()) throw new DeveloperApiException(409,"USD_LIMIT",String.join("; ",reasons));
            db.sql("UPDATE developer_spending SET usd_micro=?,valuation=? WHERE tenant=? AND intent_id=? AND state='HELD'")
                    .params(peak,encode(quote),request.tenant(),request.id()).update();
        });
    }
    /** Reserve before mutation. In-flight/ambiguous requests stay reserved across restarts. */
    Object idempotent(String tenant, String path, String key, Object request, Supplier<Object> work) {
        if (key == null || !key.matches("[A-Za-z0-9._:-]{8,128}"))
            throw new DeveloperApiException(400, "IDEMPOTENCY_REQUIRED", "Supply an Idempotency-Key of 8–128 letters, digits, dots, colons, underscores or hyphens.");
        String keyHash = hash(key), requestHash = hash(encode(request));
        try {
            db.sql("INSERT INTO developer_idempotency(tenant,path,key_hash,request_hash,created_at) VALUES(?,?,?,?,?)")
                    .params(tenant, path, keyHash, requestHash, now()).update();
        } catch (DuplicateKeyException e) {
            var previous = db.sql("SELECT request_hash,response,expired FROM developer_idempotency WHERE tenant=? AND path=? AND key_hash=?")
                    .params(tenant, path, keyHash).query((r,n) -> Map.of("hash", r.getString(1), "response", Optional.ofNullable(r.getString(2)),"expired",r.getBoolean(3))).single();
            if(Boolean.TRUE.equals(previous.get("expired")))throw new DeveloperApiException(410,"IDEMPOTENCY_EXPIRED","This request's retained response expired. Its key remains reserved and cannot create another operation.");
            if (!requestHash.equals(previous.get("hash"))) throw new DeveloperApiException(409, "IDEMPOTENCY_CONFLICT", "This key was already used with a different request.");
            @SuppressWarnings("unchecked") var response = (Optional<String>) previous.get("response");
            if (response.isEmpty()) throw new DeveloperApiException(409, "REQUEST_IN_PROGRESS", "The request is in progress or its outcome is unknown. Retrieve resource status before retrying.");
            return decode(response.get(), Object.class);
        }
        Object result = work.get();
        db.sql("UPDATE developer_idempotency SET response=? WHERE tenant=? AND path=? AND key_hash=?")
                .params(encode(result), tenant, path, keyHash).update();
        return result;
    }
}
