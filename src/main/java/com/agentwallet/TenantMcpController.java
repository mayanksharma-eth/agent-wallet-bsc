package com.agentwallet;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;

/** Stateless Streamable HTTP MCP. Every call retains the authenticated tenant and exact REST scope checks. */
@RestController
@RequestMapping("/v1/mcp")
class TenantMcpController {
    static final String VERSION="2025-06-18";
    record Tool(String name,String scope,String description,boolean write,ObjectNode schema) {}
    private final ObjectMapper json;
    private final DeveloperController api;
    private final DeveloperOrderController orders;
    private final DeveloperReconciliationController reconciliation;
    private final boolean enabled;
    private final Map<String,Tool> tools=new LinkedHashMap<>();
    private SafeController safe;
    private boolean safeEnabled;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void safe(SafeController controller,SafeService service) {
        safe=controller;safeEnabled=service.enabled();
        if(!safeEnabled)return;
        add("list_safe_intents","safe:read",false,"List only this tenant's Safe transactions.",Map.of("offset",integer(0,1000000),"limit",integer(1,100)),List.of());
        add("get_safe_intent","safe:read",false,"Review the exact owned Safe transaction, calls and receipt evidence.",Map.of("id",string()),List.of("id"));
        var intent=json.createObjectNode().put("type","object").put("additionalProperties",false);
        var props=intent.putObject("properties");for(String field:List.of("action","tokenIn","tokenOut","amount"))props.set(field,string());props.set("slippageBps",integer(0,10000));
        intent.putArray("required").add("action").add("tokenIn").add("tokenOut").add("amount");
        add("create_safe_intent","safe:write",true,"Prepare an atomic full-fill Safe draft; requires separate real Safe owner signatures.",Map.of("policyId",string(),"wallet",string(),"intent",intent),List.of("policyId","wallet","intent"));
        add("prepare_safe_authorization","safe:authorize",true,"Review exact SafeTx typed data and owner threshold; no signing is performed.",Map.of("id",string()),List.of("id"));
        var signatures=json.createObjectNode().put("type","string").put("minLength",2).put("maxLength",32770).put("pattern","^0x(?:[0-9a-fA-F]{2})*$");
        add("submit_safe_authorization","safe:authorize",true,"Submit owner signatures for the exact prepared Safe transaction.",Map.of("id",string(),"signature",signatures),List.of("id","signature"));
        add("execute_safe_intent","safe:execute",true,"Submit an already owner-authorized Safe transaction once; never resubmit an unknown outcome.",Map.of("id",string()),List.of("id"));
        add("cancel_safe_intent","safe:cancel",true,"Prepare or submit owner-signed permanent checkpoint revocation; API access alone cannot revoke an authorized transaction.",Map.of("id",string(),"signature",signatures),List.of("id"));
        add("reconcile_safe_intent","executions:reconcile",true,"Read confirmed Safe/checkpoint history; requires safe:read too. Sends no transaction.",Map.of("id",string()),List.of("id"));
    }
    TenantMcpController(ObjectMapper json,DeveloperController api,DeveloperOrderController orders,DeveloperReconciliationController reconciliation,
            @Value("${mandate.tenant-mcp-enabled:false}") boolean enabled) throws java.io.IOException {
        this.json=json;this.api=api;this.orders=orders;this.reconciliation=reconciliation;this.enabled=enabled;
        JsonNode schemas=json.readTree(new ClassPathResource("static/developer-openapi.json").getInputStream()).path("components").path("schemas");
        add("capabilities","",false,"Read actual fork capabilities.",Map.of(),List.of());
        add("get_policy","policies:read",false,"Read an owned policy.",Map.of("id",string()),List.of("id"));
        add("evaluate","policies:evaluate",false,"Evaluate an owned policy; no quote or spending authority.",Map.of("policyId",string(),"intent",expand(schemas.path("IntentRequest"),schemas,0)),List.of("policyId","intent"));
        add("create_policy","policies:write",true,"Create a policy inside the authenticated tenant.",Map.of("policy",expand(schemas.path("PolicyConfiguration"),schemas,0)),List.of("policy"));
        add("get_constraints","policies:read",false,"Read policy route/output/budget constraints.",Map.of("id",string()),List.of("id"));
        add("get_spending","policies:read",false,"Read conservative authorized-input accounting.",Map.of("id",string()),List.of("id"));
        add("create_intent","intents:write",true,"Create an unsigned external-wallet fork intent.",Map.of("policyId",string(),"wallet",string(),"intent",expand(schemas.path("IntentRequest"),schemas,0)),List.of("policyId","wallet","intent"));
        add("get_intent","intents:read",false,"Read an owned intent; signatures are never returned.",Map.of("id",string()),List.of("id"));
        add("simulate","intents:simulate",true,"Simulate the original owned draft; does not authorize execution.",Map.of("id",string()),List.of("id"));
        add("prepare_authorization","intents:authorize",true,"Prepare exact terms for a separate external-wallet review/signature.",Map.of("id",string()),List.of("id"));
        add("submit_authorization","intents:authorize",true,"Submit a signature already produced by the named wallet.",Map.of("id",string(),"signature",string()),List.of("id","signature"));
        add("execute","intents:execute",true,"Execute an already externally authorized intent once. Never retry an unknown outcome with a new key.",Map.of("id",string()),List.of("id"));
        add("get_receipt","executions:read",false,"Read an owned execution and captured RPC evidence.",Map.of("id",string()),List.of("id"));
        add("list_executions","executions:read",false,"List only this tenant's executions.",Map.of("offset",integer(0,1000000),"limit",integer(1,100)),List.of());
        add("reconcile","executions:reconcile",true,"Refresh confirmed receipt evidence without transaction submission.",Map.of("id",string()),List.of("id"));
        add("list_orders","orders:read",false,"List only this tenant's orders.",Map.of("offset",integer(0,1000000),"limit",integer(1,100)),List.of());
        add("get_order","orders:read",false,"Read an owned order, admission and evidence.",Map.of("id",string()),List.of("id"));
        add("order_oracles","orders:read",false,"Read verified allowlisted TWAP observations.",Map.of(),List.of());
        add("create_order","orders:write",true,"Draft a tenant LIMIT/STOP_LOSS order; does not sign or activate it.",Map.of("policyId",string(),"wallet",string(),"order",expand(schemas.path("OrderRequest"),schemas,0),"allowImmediateTrigger",json.createObjectNode().put("type","boolean"),"expiresInSeconds",integer(60,2592000)),List.of("policyId","wallet","order"));
        add("prepare_order_authorization","orders:authorize",true,"Prepare an immutable Permit2 witness for separate wallet signing.",Map.of("id",string()),List.of("id"));
        add("submit_order_authorization","orders:authorize",true,"Submit the named wallet's exact Permit2 witness signature.",Map.of("id",string(),"signature",string()),List.of("id","signature"));
        add("activate_order","orders:execute",true,"Admit an externally authorized order once; automatic fills may follow the signed trigger.",Map.of("id",string()),List.of("id"));
        add("cancel_order","orders:cancel",true,"Prepare or submit wallet-authorized cancellation. API access alone cannot cancel an active order.",Map.of("id",string(),"challengeId",string(),"signature",string()),List.of("id"));
        add("reconcile_order","executions:reconcile",true,"Read confirmed order settlement or expiry; requires orders:read too. Sends no transaction.",Map.of("id",string()),List.of("id"));
    }
    boolean enabled(){return enabled;}
    private ObjectNode string(){return json.createObjectNode().put("type","string").put("minLength",1).put("maxLength",256);}
    private ObjectNode integer(int minimum,int maximum){return json.createObjectNode().put("type","integer").put("minimum",minimum).put("maximum",maximum);}
    private JsonNode expand(JsonNode value,JsonNode schemas,int depth) {
        if(depth>15)throw new IllegalArgumentException("Recursive MCP schema is unsupported.");
        if(value.has("$ref"))return expand(schemas.path(value.get("$ref").asText().substring("#/components/schemas/".length())),schemas,depth+1);
        if(value.isObject()){var result=json.createObjectNode();value.fields().forEachRemaining(e->result.set(e.getKey(),expand(e.getValue(),schemas,depth+1)));return result;}
        if(value.isArray()){var result=json.createArrayNode();value.forEach(e->result.add(expand(e,schemas,depth+1)));return result;}
        return value.deepCopy();
    }
    private void add(String name,String scope,boolean write,String description,Map<String,? extends JsonNode> properties,List<String> required) {
        var schema=json.createObjectNode().put("type","object").put("additionalProperties",false);var props=schema.putObject("properties");properties.forEach(props::set);
        var fields=schema.putArray("required");required.forEach(fields::add);
        if(write){props.set("idempotencyKey",json.createObjectNode().put("type","string").put("pattern","^[A-Za-z0-9._:-]{8,128}$"));fields.add("idempotencyKey");}
        tools.put("mandate_"+name,new Tool("mandate_"+name,scope,description,write,schema));
    }
    private DeveloperApiFilter.Principal principal(HttpServletRequest request) {
        var principal=(DeveloperApiFilter.Principal)request.getAttribute(DeveloperApiFilter.PRINCIPAL);principal.require("mcp:use");
        if(!enabled)throw new DeveloperApiException(503,"TENANT_MCP_DISABLED","Tenant MCP is disabled.");return principal;
    }
    @GetMapping Object stream(HttpServletRequest request){principal(request);return ResponseEntity.status(405).header("Allow","POST").build();}
    @PostMapping(produces="application/json") ResponseEntity<?> post(@RequestBody JsonNode packet,HttpServletRequest request) {
        var principal=principal(request);JsonNode id=packet.path("id");
        String accept=request.getHeader("Accept");if(accept==null||!accept.contains("application/json")||!accept.contains("text/event-stream"))return ResponseEntity.status(406).build();
        if(!packet.isObject()||!"2.0".equals(packet.path("jsonrpc").asText())||!packet.path("method").isTextual())return rpcError(null,-32600,"Invalid JSON-RPC request",400);
        if(packet.has("id")&&!(id.isTextual()||id.isIntegralNumber())||id.isTextual()&&id.textValue().length()>128)return rpcError(null,-32600,"Invalid request ID",400);
        String method=packet.get("method").asText();
        if(!method.equals("initialize")&&!VERSION.equals(request.getHeader("MCP-Protocol-Version")))return rpcError(id,-32600,"Unsupported or missing MCP-Protocol-Version",400);
        if(!packet.has("id")) {
            if(Set.of("notifications/initialized","notifications/cancelled").contains(method))return ResponseEntity.accepted().build();
            return rpcError(null,-32600,"Unsupported notification",400);
        }
        if(method.equals("initialize")&&(!packet.path("params").path("protocolVersion").isTextual()||!packet.path("params").path("capabilities").isObject()||!packet.path("params").path("clientInfo").isObject()))return rpcError(id,-32602,"Invalid initialization parameters",200);
        if(method.equals("initialize"))return result(id,Map.of("protocolVersion",VERSION,"capabilities",Map.of("tools",Map.of("listChanged",false)),"serverInfo",Map.of("name","Mandate tenant sandbox","version","1.0.0"),"instructions","Use only this tenant's scoped tools. Wallet signatures must come from the user. Never change keys to retry an unknown financial operation."));
        if(method.equals("ping"))return result(id,Map.of());
        if(method.equals("tools/list"))return result(id,Map.of("tools",tools.values().stream().filter(t->visible(t,principal)).map(t->Map.of("name",t.name(),"description",t.description(),"inputSchema",t.schema(),"annotations",Map.of("readOnlyHint",!t.write(),"destructiveHint",t.write()))).toList()));
        if(!method.equals("tools/call"))return rpcError(id,-32601,"Method not found",200);
        JsonNode params=packet.path("params");if(!params.isObject()||!params.path("name").isTextual())return rpcError(id,-32602,"Invalid tool parameters",200);
        Tool tool=tools.get(params.path("name").asText());if(tool==null)return rpcError(id,-32602,"Unknown tool",200);
        JsonNode args=params.path("arguments");if(args.isMissingNode())args=json.createObjectNode();
        try {
            if(!tool.scope().isEmpty())principal.require(tool.scope());
            if(!args.isObject())throw new IllegalArgumentException();
            var names=args.fieldNames();while(names.hasNext())if(!tool.schema().path("properties").has(names.next()))throw new IllegalArgumentException();
            for(var field:tool.schema().path("required"))if(!args.has(field.asText()))throw new IllegalArgumentException();
            String key=tool.write()?text(args,"idempotencyKey"):null;
            if(key!=null&&!key.matches("[A-Za-z0-9._:-]{8,128}"))throw new IllegalArgumentException();
            var body=((ObjectNode)args).deepCopy();body.remove(List.of("id","idempotencyKey"));
            String resource=args.has("id")?text(args,"id"):null;
            if(resource!=null&&!resource.matches("[A-Za-z0-9_-]{1,80}"))throw new IllegalArgumentException();
            Object value=call(tool.name(),resource,body,args,request,key);
            return result(id,Map.of("content",List.of(Map.of("type","text","text",json.writeValueAsString(value))),"isError",false));
        } catch(DeveloperApiException error){return toolError(id,error.code,error.getMessage(),request);}
        catch(IllegalArgumentException error){return toolError(id,"INVALID_REQUEST","Invalid tool arguments or resource identifier.",request);}
        catch(Exception unavailable){return toolError(id,"SERVICE_UNAVAILABLE","The tool is unavailable. Retrieve resource status before retrying a mutation.",request);}
    }
    private Object call(String tool,String id,ObjectNode body,JsonNode args,HttpServletRequest request,String key) {
        return switch(tool) {
            case "mandate_capabilities"->api.capabilities();
            case "mandate_get_policy"->api.getPolicy(id,request);
            case "mandate_evaluate"->api.evaluate(text(args,"policyId"),json.createObjectNode().set("intent",body.get("intent")),request);
            case "mandate_create_policy"->api.createPolicy(body.get("policy"),wrapped(request,"/v1/policies",key));
            case "mandate_get_constraints"->api.getConstraints(id,request);
            case "mandate_get_spending"->api.spending(id,request);
            case "mandate_create_intent"->api.createIntent(body,wrapped(request,"/v1/intents",key));
            case "mandate_get_intent"->api.getIntent(id,request);
            case "mandate_simulate"->api.simulate(id,body,wrapped(request,"/v1/intents/"+id+"/simulate",key));
            case "mandate_prepare_authorization","mandate_submit_authorization"->api.authorize(id,body,wrapped(request,"/v1/intents/"+id+"/authorize",key));
            case "mandate_execute"->api.execute(id,body,wrapped(request,"/v1/intents/"+id+"/execute",key));
            case "mandate_get_receipt"->api.receipt(id,request);
            case "mandate_list_executions"->api.executions(number(args,"offset",0),Math.toIntExact(number(args,"limit",20)),request);
            case "mandate_reconcile"->reconciliation.reconcile(id,body,wrapped(request,"/v1/executions/"+id+"/reconcile",key));
            case "mandate_list_orders"->orders.list(number(args,"offset",0),Math.toIntExact(number(args,"limit",20)),request);
            case "mandate_get_order"->orders.get(orderId(id),request);
            case "mandate_order_oracles"->orders.oracles(request);
            case "mandate_create_order"->orders.create(body,wrapped(request,"/v1/orders",key));
            case "mandate_prepare_order_authorization","mandate_submit_order_authorization"->orders.authorize(orderId(id),body,wrapped(request,"/v1/orders/"+id+"/authorize",key));
            case "mandate_activate_order"->orders.activate(orderId(id),body,wrapped(request,"/v1/orders/"+id+"/activate",key));
            case "mandate_cancel_order"->orders.cancel(orderId(id),body,wrapped(request,"/v1/orders/"+id+"/cancel",key));
            case "mandate_reconcile_order"->orders.reconcile(orderId(id),body,wrapped(request,"/v1/orders/"+id+"/reconcile",key));
            case "mandate_list_safe_intents"->safe.list(number(args,"offset",0),Math.toIntExact(number(args,"limit",20)),request);
            case "mandate_get_safe_intent"->safe.get(id,request);
            case "mandate_create_safe_intent"->safe.create(body,wrapped(request,"/v1/safe/intents",key));
            case "mandate_prepare_safe_authorization","mandate_submit_safe_authorization"->safe.authorize(id,body,wrapped(request,"/v1/safe/intents/"+id+"/authorize",key));
            case "mandate_execute_safe_intent"->safe.execute(id,body,wrapped(request,"/v1/safe/intents/"+id+"/execute",key));
            case "mandate_cancel_safe_intent"->safe.cancel(id,body,wrapped(request,"/v1/safe/intents/"+id+"/cancel",key));
            case "mandate_reconcile_safe_intent"->safe.reconcile(id,body,wrapped(request,"/v1/safe/intents/"+id+"/reconcile",key));
            default->throw new IllegalArgumentException();
        };
    }
    private boolean visible(Tool tool,DeveloperApiFilter.Principal principal) {
        if(!tool.scope().isEmpty()&&!principal.scopes().contains(tool.scope()))return false;
        if(tool.name().equals("mandate_reconcile_safe_intent"))return safeEnabled&&principal.scopes().contains("safe:read");
        return !tool.name().equals("mandate_reconcile_order")||principal.scopes().contains("orders:read");
    }
    private long orderId(String id){long value=Long.parseLong(id);if(value<=0)throw new IllegalArgumentException();return value;}
    private String text(JsonNode node,String field){var value=node.get(field);if(value==null||!value.isTextual()||value.textValue().isBlank()||value.textValue().length()>32770)throw new IllegalArgumentException();return value.textValue();}
    private long number(JsonNode node,String field,long fallback){var value=node.get(field);if(value==null)return fallback;if(!value.isIntegralNumber()||!value.canConvertToLong())throw new IllegalArgumentException();return value.longValue();}
    private HttpServletRequest wrapped(HttpServletRequest request,String path,String key) {
        return new HttpServletRequestWrapper(request){@Override public String getRequestURI(){return path;}@Override public String getHeader(String name){return name.equalsIgnoreCase("Idempotency-Key")?key:super.getHeader(name);}};
    }
    private ResponseEntity<?> result(JsonNode id,Object value){return ResponseEntity.ok().body(Map.of("jsonrpc","2.0","id",id,"result",value));}
    private ResponseEntity<?> rpcError(JsonNode id,int code,String message,int status){return ResponseEntity.status(status).body(Map.of("jsonrpc","2.0","id",id==null?json.nullNode():id,"error",Map.of("code",code,"message",message)));}
    private ResponseEntity<?> toolError(JsonNode id,String code,String message,HttpServletRequest request) {
        try {return result(id,Map.of("content",List.of(Map.of("type","text","text",json.writeValueAsString(Map.of("error",Map.of("code",code,"message",message,"requestId",request.getAttribute(DeveloperApiFilter.REQUEST_ID)))))),"isError",true));}
        catch(Exception impossible){return rpcError(id,-32603,"Tool failed",200);}
    }
    @ExceptionHandler(HttpMessageNotReadableException.class) ResponseEntity<?> malformed(HttpMessageNotReadableException ignored){return rpcError(null,-32700,"Invalid JSON",400);}
    @ExceptionHandler(DeveloperApiException.class) ResponseEntity<?> authentication(DeveloperApiException error){return ResponseEntity.status(error.status).body(Map.of("error",Map.of("code",error.code,"message",error.getMessage())));}
}
