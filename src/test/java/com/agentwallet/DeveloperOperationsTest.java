package com.agentwallet;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.*;

class DeveloperOperationsTest {
    @Test void monitoringRequiresOperatorHeaderAndReturnsOnlyAggregatesWithNoCaching() throws Exception {
        var base=new DeveloperApiTest();base.setup();var retention=new DeveloperRetention(base.db,base.store,new DeveloperCoordination(base.manager.getDataSource()),base.manager,true,90);
        var controller=new DeveloperOperations(base.db,base.chain,retention,"operator-test-token","https://demo.mandate.fund",true);
        var api=MockMvcBuilders.standaloneSetup(controller).build();
        api.perform(get("/internal/ops/health")).andExpect(status().isUnauthorized());
        api.perform(get("/internal/ops/health").header("Authorization","Bearer alpha")).andExpect(status().isUnauthorized());
        api.perform(get("/internal/ops/health").header("X-Owner-Token","operator-test-token").header("Origin","https://evil.example")).andExpect(status().isForbidden());
        var body=api.perform(get("/internal/ops/health").header("X-Owner-Token","operator-test-token")).andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store")).andReturn().getResponse().getContentAsString();
        assertThat(body).contains("uncertainEvidenceRetained").doesNotContain("operator-test-token",DeveloperApiTest.VISITOR,"alpha");
        api.perform(get("/internal/ops/metrics").header("X-Owner-Token","operator-test-token")).andExpect(status().isOk()).andExpect(content().string(org.hamcrest.Matchers.containsString("mandate_held_reservations")));
    }
    @RestController static class LegacyStub {@GetMapping("/sse") Object legacy(){return Map.of("operator","legacy");}}
    @Test void tenantBearerCannotReachTheSharedLegacyMcpEvenWhenItIsExplicitlyEnabled() throws Exception {
        var api=MockMvcBuilders.standaloneSetup(new LegacyStub()).addFilter(new LegacyMcpFilter("operator-test-token",true)).build();
        api.perform(get("/sse").header("Authorization","Bearer alpha")).andExpect(status().isUnauthorized());
        api.perform(get("/sse").header("X-Owner-Token","operator-test-token")).andExpect(status().isOk());
        api.perform(get("/sse").header("X-Owner-Token","operator-test-token").header("Origin","https://demo.mandate.fund")).andExpect(status().isUnauthorized());
        var disabled=MockMvcBuilders.standaloneSetup(new LegacyStub()).addFilter(new LegacyMcpFilter("operator-test-token",false)).build();
        disabled.perform(get("/sse").header("X-Owner-Token","operator-test-token")).andExpect(status().isUnauthorized());
    }
}
