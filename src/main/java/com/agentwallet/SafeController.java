package com.agentwallet;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Set;
import java.util.function.Supplier;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/v1/safe/intents")
class SafeController {
    private final SafeService service;
    private final DeveloperStore store;
    private final DeveloperController errors;
    SafeController(SafeService service,DeveloperStore store,DeveloperController errors){this.service=service;this.store=store;this.errors=errors;}
    private DeveloperApiFilter.Principal principal(HttpServletRequest request,String scope){var p=(DeveloperApiFilter.Principal)request.getAttribute(DeveloperApiFilter.PRINCIPAL);p.require(scope);return p;}
    private void fields(JsonNode body,String...names){if(body==null||!body.isObject())throw new IllegalArgumentException("Expected a JSON object.");var allowed=Set.of(names);body.fieldNames().forEachRemaining(name->{if(!allowed.contains(name))throw new IllegalArgumentException("Unsupported request field.");});}
    private String text(JsonNode body,String name,int maximum){var value=body.get(name);if(value==null||!value.isTextual()||value.textValue().isBlank()||value.textValue().length()>maximum)throw new IllegalArgumentException("A required string is missing or too long.");return value.textValue();}
    private Object write(HttpServletRequest request,String scope,JsonNode body,Supplier<Object> work){var p=principal(request,scope);return store.idempotent(p.tenant(),request.getRequestURI(),request.getHeader("Idempotency-Key"),body,work);}
    @PostMapping Object create(@RequestBody JsonNode body,HttpServletRequest request) {
        fields(body,"policyId","wallet","intent");var intent=body.get("intent");fields(intent,"action","tokenIn","tokenOut","amount","slippageBps");
        int slippage=-1;if(intent.has("slippageBps")){var value=intent.get("slippageBps");if(!value.isIntegralNumber()||!value.canConvertToInt()||value.intValue()<0)throw new IllegalArgumentException("slippageBps must be a non-negative integer.");slippage=value.intValue();}
        int bps=slippage;return write(request,"safe:write",body,()->service.create(principal(request,"safe:write"),text(body,"policyId",80),text(body,"wallet",42),text(intent,"action",10),text(intent,"tokenIn",42),text(intent,"tokenOut",42),text(intent,"amount",100),bps));
    }
    @GetMapping Object list(@RequestParam(defaultValue="0") long offset,@RequestParam(defaultValue="20") int limit,HttpServletRequest request){return service.list(principal(request,"safe:read").tenant(),offset,limit);}
    @GetMapping("/{id}") Object get(@PathVariable String id,HttpServletRequest request){return service.get(principal(request,"safe:read").tenant(),id);}
    @PostMapping("/{id}/authorize") Object authorize(@PathVariable String id,@RequestBody JsonNode body,HttpServletRequest request){fields(body,"signature");return write(request,"safe:authorize",body,()->service.authorization(principal(request,"safe:authorize").tenant(),id,body.has("signature")?text(body,"signature",32770):null));}
    @PostMapping("/{id}/execute") Object execute(@PathVariable String id,@RequestBody JsonNode body,HttpServletRequest request){fields(body);return write(request,"safe:execute",body,()->service.execute(principal(request,"safe:execute").tenant(),id));}
    @PostMapping("/{id}/cancel") Object cancel(@PathVariable String id,@RequestBody JsonNode body,HttpServletRequest request){fields(body,"signature");return write(request,"safe:cancel",body,()->service.cancel(principal(request,"safe:cancel").tenant(),id,body.has("signature")?text(body,"signature",32770):null));}
    @PostMapping("/{id}/reconcile") Object reconcile(@PathVariable String id,@RequestBody JsonNode body,HttpServletRequest request){fields(body);principal(request,"safe:read");return write(request,"executions:reconcile",body,()->service.reconcile(principal(request,"safe:read").tenant(),id));}
    @ExceptionHandler(DeveloperApiException.class) ResponseEntity<?> error(DeveloperApiException error,HttpServletRequest request){return errors.apiError(error,request);}
    @ExceptionHandler({IllegalArgumentException.class,org.springframework.http.converter.HttpMessageNotReadableException.class,org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class}) ResponseEntity<?> invalid(Exception error,HttpServletRequest request){return errors.invalid(error,request);}
    @ExceptionHandler(Exception.class) ResponseEntity<?> unavailable(Exception error,HttpServletRequest request){return errors.unavailable(error,request);}
}
