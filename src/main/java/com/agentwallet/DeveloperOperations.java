package com.agentwallet;

import jakarta.servlet.http.HttpServletRequest;
import java.math.BigInteger;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;

/** Operator-only aggregate monitoring. Tenant API credentials cannot access this surface. */
@RestController
@RequestMapping("/internal/ops")
class DeveloperOperations {
    private final JdbcClient db;
    private final Chain chain;
    private final DeveloperRetention retention;
    private final String owner;
    private final Set<String> origins;
    private final boolean enabled;
    private final long started=DeveloperStore.now();
    @Value("${mandate.reconciliation-enabled:false}") private boolean reconciliationEnabled;
    @Value("${mandate.developer-orders-enabled:false}") private boolean ordersEnabled;
    @Value("${mandate.safe-enabled:false}") private boolean safeEnabled;
    DeveloperOperations(JdbcClient db,Chain chain,DeveloperRetention retention,@Value("${wallet.owner-token:}") String owner,
            @Value("${mandate.allowed-origins:}") String origins,@Value("${mandate.operations-enabled:false}") boolean enabled) {
        this.db=db;this.chain=chain;this.retention=retention;this.owner=owner;this.enabled=enabled;
        this.origins=Set.copyOf(Arrays.stream(origins.split(",")).map(String::trim).filter(s->!s.isEmpty()).toList());
    }
    private void authenticate(HttpServletRequest request) {
        String supplied=request.getHeader("X-Owner-Token");
        if(!enabled||owner.isBlank()||supplied==null||supplied.length()>1024
                ||!MessageDigest.isEqual(DeveloperStore.hash(owner).getBytes(java.nio.charset.StandardCharsets.US_ASCII),DeveloperStore.hash(supplied).getBytes(java.nio.charset.StandardCharsets.US_ASCII)))
            throw new DeveloperApiException(401,"OPERATOR_AUTH_REQUIRED","Operator authentication is required.");
        String origin=request.getHeader("Origin");if(origin!=null&&!origins.contains(origin))throw new DeveloperApiException(403,"ORIGIN_DENIED","Origin is not allowed.");
    }
    @ModelAttribute void headers(jakarta.servlet.http.HttpServletResponse response) {
        response.setHeader("Cache-Control","no-store");response.setHeader("Referrer-Policy","no-referrer");response.setHeader("X-Content-Type-Options","nosniff");
    }
    private Map<String,Long> counts(String table) {
        var result=new LinkedHashMap<String,Long>();
        String where=table.equals("orders")?" WHERE execution_context='developer'":"";
        db.sql("SELECT status,COUNT(*) AS total FROM "+table+where+" GROUP BY status").query((r,n)->Map.entry(r.getString(1),r.getLong(2))).list().forEach(e->result.put(e.getKey(),e.getValue()));
        return result;
    }
    @GetMapping("/health") Object health(HttpServletRequest request) {
        authenticate(request);
        var intents=counts("developer_intents");var orders=counts("orders");
        long pending=intents.getOrDefault("UNKNOWN",0L)+intents.getOrDefault("EXECUTING",0L)+intents.getOrDefault("CANCELLING",0L)+orders.getOrDefault("UNKNOWN",0L)+orders.getOrDefault("EXECUTING",0L)+orders.getOrDefault("CANCELLING",0L)+orders.getOrDefault("APPROVING",0L);
        var jobs=db.sql("SELECT job,completed_at,successful,processed FROM developer_job_status ORDER BY job")
                .query((r,n)->Map.<String,Object>of("name",r.getString(1),"completedAt",r.getLong(2),"successful",r.getBoolean(3),"processed",r.getInt(4))).list();
        long failed=jobs.stream().filter(j->!Boolean.TRUE.equals(j.get("successful"))).count();
        long stale=jobs.stream().filter(j->(Long)j.get("completedAt")<DeveloperStore.now()-(j.get("name").equals("retention")?7200:180)).count();
        var expected=new java.util.ArrayList<String>();expected.add("fork-readiness");
        if(Boolean.TRUE.equals(retention.configuration().get("enabled")))expected.add("retention");
        if(reconciliationEnabled){expected.add("intent-reconciliation");if(ordersEnabled)expected.add("order-reconciliation");}
        if(safeEnabled)expected.add("safe-reconciliation");
        var missing=expected.stream().filter(name->jobs.stream().noneMatch(j->name.equals(j.get("name")))).toList();
        return Map.of("status",pending+failed+stale>0||!missing.isEmpty()&&DeveloperStore.now()-started>90?"attention_required":"ok","database","reachable","unresolved",pending,"intents",intents,"orders",orders,"jobs",jobs,"missingJobs",missing,"retention",retention.configuration(),"uptimeSeconds",Math.max(0,DeveloperStore.now()-started));
    }
    @GetMapping(value="/metrics",produces=MediaType.TEXT_PLAIN_VALUE) String metrics(HttpServletRequest request) {
        authenticate(request);var text=new StringBuilder("# HELP mandate_resources Current tenant resource states.\n# TYPE mandate_resources gauge\n");
        for(String kind:List.of("developer_intents","orders"))counts(kind).forEach((status,count)->{
            if(status.matches("[A-Z_]{1,24}"))text.append("mandate_resources{kind=\"").append(kind).append("\",status=\"").append(status).append("\"} ").append(count).append('\n');
        });
        text.append("# TYPE mandate_held_reservations gauge\nmandate_held_reservations ").append(db.sql("SELECT COUNT(*) FROM developer_spending WHERE state='HELD'").query(Long.class).single()).append('\n');
        text.append("# TYPE mandate_rate_events gauge\nmandate_rate_events ").append(db.sql("SELECT COUNT(*) FROM developer_rate_events WHERE admitted_at>?").param(System.currentTimeMillis()-60000).query(Long.class).single()).append('\n');
        return text.toString();
    }
    @GetMapping("/retention") Object retention(HttpServletRequest request){authenticate(request);return retention.configuration();}
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=60000,initialDelay=20000)
    void probe() {
        if(!enabled)return;boolean ready=false;
        try {ready=BigInteger.valueOf(31337).equals(chain.web3j().ethChainId().send().getChainId())&&chain.forkBlock()>0;}catch(Exception unavailable){ /* Fixed outcome only; RPC credentials never enter logs. */ }
        db.sql("MERGE INTO developer_job_status(job,completed_at,successful,processed) KEY(job) VALUES('fork-readiness',?,?,0)")
                .params(DeveloperStore.now(),ready).update();
    }
    @ExceptionHandler(DeveloperApiException.class) ResponseEntity<?> error(DeveloperApiException error) {
        return ResponseEntity.status(error.status).header("Cache-Control","no-store").body(Map.of("error",Map.of("code",error.code,"message",error.getMessage(),"requestId",UUID.randomUUID().toString())));
    }
    @ExceptionHandler(Exception.class) ResponseEntity<?> unavailable(Exception error) {
        return ResponseEntity.status(503).header("Cache-Control","no-store").body(Map.of("error",Map.of("code","MONITOR_UNAVAILABLE","message","Operator health data is unavailable.","requestId",UUID.randomUUID().toString())));
    }
}
