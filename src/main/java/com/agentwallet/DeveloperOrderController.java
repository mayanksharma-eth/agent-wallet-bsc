package com.agentwallet;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Set;
import java.util.function.Supplier;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;

/** No owner/demo endpoints are reused for scoped mutations. Financial signatures always come from the named EOA. */
@RestController
@RequestMapping("/v1/orders")
class DeveloperOrderController {
    private final DeveloperOrders orders;
    private final DeveloperStore store;
    private final DeveloperController errors;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private DeveloperOrderReconciliation reconciler;
    DeveloperOrderController(DeveloperOrders orders,DeveloperStore store,DeveloperController errors) {this.orders=orders;this.store=store;this.errors=errors;}
    private DeveloperApiFilter.Principal principal(HttpServletRequest r,String scope) {
        var p=(DeveloperApiFilter.Principal)r.getAttribute(DeveloperApiFilter.PRINCIPAL);p.require(scope);return p;
    }
    private void fields(JsonNode body,String...allowed) {
        if(body==null || !body.isObject()) throw new IllegalArgumentException("Expected a JSON object.");
        var names=Set.of(allowed);body.fieldNames().forEachRemaining(key->{if(!names.contains(key))throw new IllegalArgumentException("Unsupported field: "+key);});
    }
    private String text(JsonNode body,String key,boolean required) {
        if(!body.has(key)) {if(!required)return null;throw new IllegalArgumentException(key+" is required.");}
        var value=body.get(key);if(!value.isTextual() || value.textValue().isBlank() || value.textValue().length()>256) throw new IllegalArgumentException(key+" must be a non-empty string of at most 256 characters.");return value.textValue();
    }
    private int integer(JsonNode body,String key,int fallback) {
        if(!body.has(key)) return fallback;var value=body.get(key);if(!value.isIntegralNumber() || !value.canConvertToInt())throw new IllegalArgumentException(key+" must be an integer.");return value.intValue();
    }
    private Object write(HttpServletRequest r,String scope,JsonNode body,Supplier<Object> work) {
        var p=principal(r,scope);return store.idempotent(p.tenant(),r.getRequestURI(),r.getHeader("Idempotency-Key"),body,work);
    }
    @PostMapping Object create(@RequestBody JsonNode body,HttpServletRequest r) {
        fields(body,"policyId","wallet","order","allowImmediateTrigger","expiresInSeconds");
        var order=body.get("order");fields(order,"orderType","tokenIn","tokenOut","amount","priceToken","direction","triggerPrice","triggerChangePercent","slippageBps");
        boolean immediate=false;if(body.has("allowImmediateTrigger")){if(!body.get("allowImmediateTrigger").isBoolean())throw new IllegalArgumentException("allowImmediateTrigger must be a boolean.");immediate=body.get("allowImmediateTrigger").booleanValue();}
        var input=new Orders.OrderRequest(text(order,"orderType",true),text(order,"tokenIn",true),text(order,"tokenOut",true),text(order,"amount",true),text(order,"priceToken",true),text(order,"direction",true),text(order,"triggerPrice",false),text(order,"triggerChangePercent",false),order.has("slippageBps")?integer(order,"slippageBps",0):null,1);
        final boolean allow=immediate;int seconds=integer(body,"expiresInSeconds",3600);
        return write(r,"orders:write",body,()->orders.create(principal(r,"orders:write"),text(body,"policyId",true),text(body,"wallet",true),input,allow,seconds));
    }
    @GetMapping Object list(@RequestParam(defaultValue="0") long offset,@RequestParam(defaultValue="20") int limit,HttpServletRequest r) {
        return orders.list(principal(r,"orders:read").tenant(),offset,limit);
    }
    @GetMapping("/oracles") Object oracles(HttpServletRequest r) {principal(r,"orders:read");return orders.oracles();}
    @GetMapping("/{id}") Object get(@PathVariable long id,HttpServletRequest r) {return orders.get(principal(r,"orders:read").tenant(),id);}
    @PostMapping("/{id}/authorize") Object authorize(@PathVariable long id,@RequestBody JsonNode body,HttpServletRequest r) {
        fields(body,"signature");return write(r,"orders:authorize",body,()->orders.authorization(principal(r,"orders:authorize").tenant(),id,text(body,"signature",false)));
    }
    @PostMapping("/{id}/activate") Object activate(@PathVariable long id,@RequestBody JsonNode body,HttpServletRequest r) {
        fields(body);return write(r,"orders:execute",body,()->orders.activate(principal(r,"orders:execute").tenant(),id));
    }
    @PostMapping("/{id}/cancel") Object cancel(@PathVariable long id,@RequestBody JsonNode body,HttpServletRequest r) {
        fields(body,"challengeId","signature");return write(r,"orders:cancel",body,()->orders.cancel(principal(r,"orders:cancel").tenant(),id,text(body,"challengeId",false),text(body,"signature",false)));
    }
    @PostMapping("/{id}/reconcile") Object reconcile(@PathVariable long id,@RequestBody JsonNode body,HttpServletRequest r) {
        fields(body);principal(r,"orders:read");
        return write(r,"executions:reconcile",body,()->reconciler.inspect(principal(r,"orders:read").tenant(),id));
    }
    @ExceptionHandler(DeveloperApiException.class) ResponseEntity<?> error(DeveloperApiException e,HttpServletRequest r) {return errors.apiError(e,r);}
    @ExceptionHandler({IllegalArgumentException.class,HttpMessageNotReadableException.class,org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class}) ResponseEntity<?> invalid(Exception e,HttpServletRequest r) {return errors.invalid(e,r);}
    @ExceptionHandler(Exception.class) ResponseEntity<?> unavailable(Exception e,HttpServletRequest r) {return errors.unavailable(e,r);}
}
