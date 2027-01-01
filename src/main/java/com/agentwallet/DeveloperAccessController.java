package com.agentwallet;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.Set;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;

/** Public ownership proofs plus tenant-scoped credential and disposable-fork funding operations. */
@RestController
@RequestMapping("/v1")
public class DeveloperAccessController {
    private final DeveloperAccess access;
    private final DeveloperStore store;
    public DeveloperAccessController(DeveloperAccess access,DeveloperStore store) { this.access=access;this.store=store; }
    private static DeveloperApiFilter.Principal principal(HttpServletRequest r,String scope) {
        var p=(DeveloperApiFilter.Principal)r.getAttribute(DeveloperApiFilter.PRINCIPAL);p.require(scope);return p;
    }
    private static void fields(JsonNode body,String... allowed) {
        if(body==null || !body.isObject()) throw new IllegalArgumentException("Expected a JSON object.");
        var names=Set.of(allowed);body.fieldNames().forEachRemaining(k->{if(!names.contains(k)) throw new IllegalArgumentException("Unsupported field: "+k);});
    }
    private static String text(JsonNode body,String field,int max) {
        var v=body.get(field);
        if(v==null || !v.isTextual() || v.textValue().isBlank() || v.textValue().length()>max) throw new IllegalArgumentException(field+" is required and exceeds its limit or is invalid.");
        return v.textValue();
    }
    @PostMapping("/auth/challenge") public Object challenge(@RequestBody JsonNode body) {
        fields(body,"wallet");return access.challenge(text(body,"wallet",42),"login","public-login");
    }
    @PostMapping("/auth/verify") public Object login(@RequestBody JsonNode body) {
        fields(body,"challengeId","signature");return access.login(text(body,"challengeId",64),text(body,"signature",32770));
    }
    @PostMapping("/auth/logout") public Object logout(@RequestBody JsonNode body,HttpServletRequest r) {
        fields(body);var p=principal(r,"keys:manage");
        return access.logout(p.tenant(),DeveloperStore.hash(r.getHeader("Authorization").substring(7)));
    }
    @GetMapping("/keys") public Object keys(@RequestParam(defaultValue="0") long offset,@RequestParam(defaultValue="20") int limit,HttpServletRequest r) {
        if(offset<0 || offset>1000000 || limit<1 || limit>100) throw new IllegalArgumentException("offset must be 0–1000000 and limit 1–100.");
        var rows=access.keys(principal(r,"keys:manage").tenant(),offset,limit+1);
        return Map.of("items",rows.stream().limit(limit).toList(),"offset",offset,"limit",limit,"hasMore",rows.size()>limit);
    }
    @PostMapping("/keys") public Object create(@RequestBody JsonNode body,HttpServletRequest r) {
        fields(body,"name","scopes","expiresInDays");var p=principal(r,"keys:manage");
        var scopes=body.get("scopes");
        if(scopes==null || !scopes.isArray() || scopes.isEmpty() || scopes.size()>64) throw new IllegalArgumentException("Supply a non-empty list of scopes.");
        var names=new java.util.HashSet<String>();
        scopes.forEach(v->{ if(!v.isTextual() || !names.add(v.textValue())) throw new IllegalArgumentException("Scopes must be unique strings."); });
        var days=body.get("expiresInDays");
        if(days==null || !days.isIntegralNumber() || !days.canConvertToInt()) throw new IllegalArgumentException("expiresInDays must be an integer.");
        // Deliberately not cached in developer_idempotency: key secrets are shown
        // once and only their digest is ever persisted.
        return access.createKey(p.tenant(),text(body,"name",80),Set.copyOf(names),days.intValue(),r.getHeader("Idempotency-Key"));
    }
    @PostMapping("/keys/{id}/revoke") public Object revoke(@PathVariable String id,@RequestBody JsonNode body,HttpServletRequest r) {
        fields(body);var p=principal(r,"keys:manage");
        return store.idempotent(p.tenant(),r.getRequestURI(),r.getHeader("Idempotency-Key"),body,()->access.revoke(p.tenant(),id));
    }
    @PostMapping("/sandbox/funding/challenge") public Object fundingChallenge(@RequestBody JsonNode body,HttpServletRequest r) {
        fields(body,"wallet");return access.fundingChallenge(principal(r,"sandbox:fund"),text(body,"wallet",42));
    }
    @PostMapping("/sandbox/funding") public Object fund(@RequestBody JsonNode body,HttpServletRequest r) {
        fields(body,"challengeId","signature");var p=principal(r,"sandbox:fund");
        String id=text(body,"challengeId",64),signature=text(body,"signature",32770);
        return store.idempotent(p.tenant(),r.getRequestURI(),r.getHeader("Idempotency-Key"),body,()->access.fund(p,id,signature));
    }
    @GetMapping("/sandbox/funding") public Object funding(HttpServletRequest r) { return access.funding(principal(r,"sandbox:fund")); }
    @ExceptionHandler(DeveloperApiException.class) public ResponseEntity<?> apiError(DeveloperApiException e,HttpServletRequest r) { return error(e.status,e.code,e.getMessage(),r); }
    @ExceptionHandler({IllegalArgumentException.class,HttpMessageNotReadableException.class}) public ResponseEntity<?> invalid(Exception e,HttpServletRequest r) {
        return error(400,"INVALID_REQUEST",e instanceof IllegalArgumentException ? e.getMessage():"Malformed request body.",r);
    }
    @ExceptionHandler(Exception.class) public ResponseEntity<?> unavailable(Exception e,HttpServletRequest r) {
        return error(503,"SERVICE_UNAVAILABLE","A backend dependency is unavailable. Retrieve resource status before retrying a mutation.",r);
    }
    private ResponseEntity<?> error(int status,String code,String message,HttpServletRequest r) {
        return ResponseEntity.status(status).body(Map.of("error",Map.of("code",code,"message",message,"requestId",String.valueOf(r.getAttribute(DeveloperApiFilter.REQUEST_ID)))));
    }
}
