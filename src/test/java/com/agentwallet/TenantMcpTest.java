package com.agentwallet;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class TenantMcpTest {
    DeveloperApiTest base;MockMvc api;
    @BeforeEach void setup() throws Exception {
        base=new DeveloperApiTest();base.setup();
        var orders=new DeveloperOrderController(null,base.store,base.controller);
        var reconciliation=new DeveloperReconciliationController(null,base.store,base.controller);
        var mcp=new TenantMcpController(base.json,base.controller,orders,reconciliation,true);
        String keys=base.json.writeValueAsString(List.of(
                new DeveloperApiFilter.ApiKey(DeveloperStore.hash("alpha"),"tenant_a",DeveloperApiFilter.APPLICATION_SCOPES),
                new DeveloperApiFilter.ApiKey(DeveloperStore.hash("beta"),"tenant_b",DeveloperApiFilter.APPLICATION_SCOPES),
                new DeveloperApiFilter.ApiKey(DeveloperStore.hash("read"),"tenant_a",Set.of("mcp:use","policies:read")),
                new DeveloperApiFilter.ApiKey(DeveloperStore.hash("api-only"),"tenant_a",Set.of("policies:read"))));
        api=MockMvcBuilders.standaloneSetup(base.controller,mcp).addFilter(new DeveloperApiFilter(base.store,base.json,keys,"https://demo.mandate.fund")).build();
    }
    JsonNode packet(String method,Map<String,Object> params,String token,int expected) throws Exception {
        var response=api.perform(post("/v1/mcp").contentType("application/json").header("Accept","application/json, text/event-stream").header("MCP-Protocol-Version",TenantMcpController.VERSION).header("Authorization","Bearer "+token)
                .content(base.json.writeValueAsString(Map.of("jsonrpc","2.0","id",1,"method",method,"params",params))))
                .andExpect(status().is(expected)).andReturn().getResponse();return base.json.readTree(response.getContentAsString());
    }
    JsonNode call(String name,Map<String,Object> arguments,String token) throws Exception {return packet("tools/call",Map.of("name",name,"arguments",arguments),token,200);}
    JsonNode content(JsonNode packet) throws Exception {return base.json.readTree(packet.at("/result/content/0/text").asText());}
    @Test void initializationAndToolDiscoveryRetainExactCredentialScopes() throws Exception {
        var init=packet("initialize",Map.of("protocolVersion",TenantMcpController.VERSION,"capabilities",Map.of(),"clientInfo",Map.of("name","interoperability-test","version","1")),"alpha",200);
        assertThat(init.at("/result/protocolVersion").asText()).isEqualTo(TenantMcpController.VERSION);
        var tools=packet("tools/list",Map.of(),"read",200).at("/result/tools");
        assertThat(tools.toString()).contains("mandate_get_policy").doesNotContain("mandate_execute","mandate_create_policy","privateKey","keys_manage");
        packet("tools/list",Map.of(),"api-only",403);
        api.perform(get("/v1/mcp").header("Authorization","Bearer alpha")).andExpect(status().isMethodNotAllowed()).andExpect(header().string("Allow","POST"));
    }
    @Test void foreignResourcesAndReadOnlyCredentialsNeverFallBackToSharedWalletAuthority() throws Exception {
        String id=base.policy();
        assertThat(content(call("mandate_get_policy",Map.of("id",id),"beta")).at("/error/code").asText()).isEqualTo("NOT_FOUND");
        assertThat(content(call("mandate_execute",Map.of("id","1","idempotencyKey","read-only-key"),"read")).at("/error/code").asText()).isEqualTo("SCOPE_REQUIRED");
        assertThat(call("execute_swap",Map.of(),"alpha").at("/error/code").asInt()).isEqualTo(-32602);
        assertThat(base.db.sql("SELECT COUNT(*) FROM trades").query(Integer.class).single()).isZero();
    }
    @Test void mutationsRequireExplicitKeysAndShareRestIdempotencyAndWalletSignatureChecks() throws Exception {
        var policy=Map.<String,Object>of("maxSlippageBps",30,"perTradeCap",Map.of("WBNB","1"),"routing","best");
        assertThat(call("mandate_create_policy",Map.of("policy",policy),"alpha").at("/result/isError").asBoolean()).isTrue();
        var args=Map.<String,Object>of("policy",policy,"idempotencyKey","mcp-policy-key");
        var first=content(call("mandate_create_policy",args,"alpha"));assertThat(content(call("mandate_create_policy",args,"alpha"))).isEqualTo(first);
        assertThat(base.db.sql("SELECT COUNT(*) FROM developer_policies").query(Integer.class).single()).isEqualTo(1);
        String id=base.draft(base.policy());
        assertThat(content(call("mandate_execute",Map.of("id",id,"idempotencyKey","unsigned-intent-key"),"alpha")).at("/error/code").asText()).isEqualTo("EXECUTION_STARTED");
        assertThat(base.store.intent("tenant_a",id).status()).isEqualTo("DRAFT");
        assertThat(base.db.sql("SELECT COUNT(*) FROM developer_spending").query(Integer.class).single()).isZero();
    }
    @Test void spoofingHostNeverMakesAnUnlistedBrowserOriginTrusted() throws Exception {
        api.perform(post("/v1/mcp").header("Host","evil.example").header("Origin","http://evil.example").header("Authorization","Bearer alpha").contentType("application/json").content("{}"))
                .andExpect(status().isForbidden());
    }
}
