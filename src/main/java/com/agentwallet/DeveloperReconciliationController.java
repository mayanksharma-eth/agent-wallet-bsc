package com.agentwallet;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/v1/executions")
class DeveloperReconciliationController {
    private final DeveloperReconciliation reconciler;
    private final DeveloperStore store;
    private final DeveloperController errors;
    DeveloperReconciliationController(DeveloperReconciliation reconciler,DeveloperStore store,DeveloperController errors) {
        this.reconciler=reconciler;this.store=store;this.errors=errors;
    }
    @PostMapping("/{id}/reconcile") Object reconcile(@PathVariable String id,@RequestBody JsonNode body,HttpServletRequest request) {
        var principal=(DeveloperApiFilter.Principal)request.getAttribute(DeveloperApiFilter.PRINCIPAL);principal.require("executions:reconcile");
        if(!body.isObject()||!body.isEmpty())throw new IllegalArgumentException("Expected an empty JSON object.");
        return store.idempotent(principal.tenant(),request.getRequestURI(),request.getHeader("Idempotency-Key"),body,()->reconciler.inspect(principal.tenant(),id));
    }
    @GetMapping("/{id}/reconciliation") Object status(@PathVariable String id,HttpServletRequest request) {
        var principal=(DeveloperApiFilter.Principal)request.getAttribute(DeveloperApiFilter.PRINCIPAL);principal.require("executions:read");
        store.intent(principal.tenant(),id);return store.reconciliation(principal.tenant(),id);
    }
    @ExceptionHandler(DeveloperApiException.class) ResponseEntity<?> error(DeveloperApiException error,HttpServletRequest request){return errors.apiError(error,request);}
    @ExceptionHandler(IllegalArgumentException.class) ResponseEntity<?> invalid(IllegalArgumentException error,HttpServletRequest request){return errors.invalid(error,request);}
    @ExceptionHandler(Exception.class) ResponseEntity<?> unavailable(Exception error,HttpServletRequest request){return errors.unavailable(error,request);}
}
