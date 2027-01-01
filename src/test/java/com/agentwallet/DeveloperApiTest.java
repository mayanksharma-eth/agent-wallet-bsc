package com.agentwallet;

import static com.agentwallet.TestProps.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigInteger;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.web3j.crypto.Credentials;
import org.web3j.protocol.core.methods.response.TransactionReceipt;

class DeveloperApiTest {
    static final String VISITOR_KEY="0x59c6995e998f97a5a0044966f0945389dc9e86dae88c7a8412f4603b6b78690d";
    static final String VISITOR=Credentials.create(VISITOR_KEY).getAddress();
    static final String POLICY="{\"maxSlippageBps\":50,\"perTradeCap\":{\"WBNB\":\"1\",\"BNB\":\"1\"},\"routing\":\"best\"}";
    static final String REQUEST="{\"action\":\"swap\",\"tokenIn\":\"WBNB\",\"tokenOut\":\"USDT\",\"amount\":\"2\",\"slippageBps\":30}";
    final ObjectMapper json=new ObjectMapper().findAndRegisterModules();
    MockMvc api; DeveloperController controller; DeveloperStore store; JdbcClient db; org.springframework.jdbc.datasource.DataSourceTransactionManager manager; PolicyEngine engine; WalletService wallet; Chain chain,visitor;
    @BeforeEach void setup() throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);
        manager=new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds); db=JdbcClient.create(ds); store=new DeveloperStore(db,json,manager); engine=new PolicyEngine(props());
        chain=mock(Chain.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS)); visitor=mock(Chain.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        when(chain.forkBlock()).thenReturn(123L); when(chain.wallet()).thenReturn(ANVIL0); when(chain.as(anyString())).thenReturn(visitor); when(visitor.wallet()).thenReturn(VISITOR);
        when(visitor.simulate(anyString(),anyString(),any())).thenReturn(Optional.empty());
        when(visitor.dryRun(anyList(),anyList(),any(),anyString())).thenReturn(ONE);
        var signer=new IntentSigner(31337,Credentials.create(ANVIL0_KEY));
        wallet=new WalletService(props(),chain,null,signer,engine,new Store(db)); wallet.developerStore(store);
        controller=new DeveloperController(store,engine,props(),wallet,signer,chain,"https://demo.mandate.fund");
        controller.telemetry(new DeveloperTelemetry(db,true));
        var scopes=Set.of("policies:read","policies:write","policies:evaluate","intents:read","intents:write","intents:simulate","intents:authorize","intents:execute","executions:read");
        String keys=json.writeValueAsString(List.of(new DeveloperApiFilter.ApiKey(DeveloperStore.hash("alpha"),"tenant_a",scopes),
                new DeveloperApiFilter.ApiKey(DeveloperStore.hash("beta"),"tenant_b",scopes),
                new DeveloperApiFilter.ApiKey(DeveloperStore.hash("read"),"tenant_a",Set.of("policies:read"))));
        api=MockMvcBuilders.standaloneSetup(controller).addFilter(new DeveloperApiFilter(store,json,keys,"https://www.mandate.fund")).build();
    }
    MockHttpServletRequestBuilder postJson(String path,String body,String token,String key) {
        var request=post(java.net.URI.create(path)).contentType("application/json").content(body);
        if(token!=null) request.header("Authorization","Bearer "+token);
        if(key!=null) request.header("Idempotency-Key",key);
        return request;
    }
    JsonNode response(MockHttpServletRequestBuilder r,int status) throws Exception {
        var out=api.perform(r).andExpect(status().is(status)).andExpect(header().exists("X-Request-ID")).andReturn().getResponse();
        return json.readTree(out.getContentAsString());
    }
    String policy() throws Exception { return response(postJson("/v1/policies",POLICY,"alpha",UUID.randomUUID().toString()),200).get("id").asText(); }
    String draft(String policyId) throws Exception {
        return response(postJson("/v1/intents","{\"policyId\":\""+policyId+"\",\"wallet\":\""+VISITOR+"\",\"intent\":{\"action\":\"wrap\",\"tokenIn\":\"BNB\",\"tokenOut\":\"WBNB\",\"amount\":\"1\",\"slippageBps\":0}}","alpha",UUID.randomUUID().toString()),200).get("id").asText();
    }
    String authorize(String id) throws Exception {
        var row=store.intent("tenant_a",id);
        String signature=new IntentSigner(31337,Credentials.create(VISITOR_KEY)).sign(row.draft().intent());
        response(postJson("/v1/intents/"+id+"/authorize","{\"signature\":\""+signature+"\"}","alpha",UUID.randomUUID().toString()),200);
        return signature;
    }
    @Test void homepageAndSessionPagesKeepStrictBrowserHeadersWithoutBlockingTheSharedDemo() throws Exception {
        for(String path:List.of("/","/index.html","/sandbox.html","/developer.html")) {
            api.perform(get(path)).andExpect(header().string("X-Frame-Options","DENY"))
                    .andExpect(header().string("Cache-Control","no-store"))
                    .andExpect(header().string("Content-Security-Policy",org.hamcrest.Matchers.containsString("frame-ancestors 'none'")));
        }
        api.perform(get("/trading.html")).andExpect(header().doesNotExist("Content-Security-Policy"));
    }
    @Test void credentialsScopesAndTenantOwnershipAreIndependent() throws Exception {
        response(postJson("/v1/policies",POLICY,null,"abcdefgh"),401);
        response(get("/v1/orders").header("Authorization","Bearer alpha"),404);
        response(postJson("/v1/policies",POLICY,"read","abcdefgh"),403);
        String id=policy();
        response(get("/v1/policies/"+id).header("Authorization","Bearer beta"),404);
        response(postJson("/v1/policies/"+id+"/evaluate","{\"intent\":"+REQUEST+"}","beta",null),404);
        var decision=response(postJson("/v1/policies/"+id+"/evaluate","{\"intent\":"+REQUEST+"}","alpha",null),200);
        assertThat(decision.get("allowed").asBoolean()).isFalse();
        assertThat(decision.get("reasons").toString()).contains("per-trade cap");
        assertThat(engine.policy().perTradeCap().get("WBNB")).isEqualByComparingTo("2");
    }
    @Test void serverSolverCannotBeUsedAsADeveloperWallet() throws Exception {
        String policyId=policy();var p=props();var o=p.orders();
        var isolated=new WalletProperties(p.rpcUrl(),p.chainId(),p.privateKey(),p.dexes(),p.tokens(),p.policy(),
                new WalletProperties.Orders(o.settlementRpcUrl(),VISITOR_KEY,o.stopLossTwapSeconds(),o.stopLossSlippageBps(),o.maxStopLossSlippageBps(),o.oraclePools()));
        var controller=new DeveloperController(store,engine,isolated,wallet,new IntentSigner(31337,Credentials.create(ANVIL0_KEY)),chain,"https://demo.mandate.fund");
        String keys=json.writeValueAsString(List.of(new DeveloperApiFilter.ApiKey(DeveloperStore.hash("alpha"),"tenant_a",Set.of("intents:write"))));
        api=MockMvcBuilders.standaloneSetup(controller).addFilter(new DeveloperApiFilter(store,json,keys,"")).build();
        var denied=response(postJson("/v1/intents","{\"policyId\":\""+policyId+"\",\"wallet\":\""+VISITOR+"\",\"intent\":{\"action\":\"wrap\",\"tokenIn\":\"BNB\",\"tokenOut\":\"WBNB\",\"amount\":\"0.01\",\"slippageBps\":0}}","alpha","solver-isolation"),400);
        assertThat(denied.get("error").get("message").asText()).contains("solver");
        var intent=new SwapIntent(SwapIntent.NATIVE,WBNB,ONE,ONE,BigInteger.TEN,java.time.Instant.now().getEpochSecond()+300,false);
        String signature=new IntentSigner(31337,Credentials.create(VISITOR_KEY)).sign(intent);
        var guarded=new WalletService(isolated,chain,null,new IntentSigner(31337,Credentials.create(ANVIL0_KEY)),engine,new Store(db));
        assertThatThrownBy(()->guarded.execute(intent,signature,VISITOR)).hasMessageContaining("solver");
    }
    @Test void developerSimulationIsTenantScopedAndCannotUseTheLegacyEndpoint() throws Exception {
        String id = draft(policy());
        assertThatThrownBy(() -> wallet.simulate(id)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no unsigned swap draft");
        response(postJson("/v1/intents/"+id+"/simulate","{}","beta","foreign-simulation"),404);
        verify(visitor,never()).dryRun(anyList(),anyList(),any(),anyString());
        response(postJson("/v1/intents/"+id+"/simulate","{}","alpha","owned-simulation"),200);
    }
    @Test void persistedDraftsCanBeSimulatedAfterRestartWithoutRequotingOrResigning() throws Exception {
        String id = draft(policy());
        var persisted = store.intent("tenant_a",id).draft();
        var restarted = new WalletService(props(),chain,null,new IntentSigner(31337,Credentials.create(ANVIL0_KEY)),engine,new Store(db));
        restarted.developerStore(new DeveloperStore(db,json,manager));
        assertThat(restarted.simulateDeveloper("tenant_a",id).reasons()).isEmpty();
        assertThat(store.intent("tenant_a",id).draft()).isEqualTo(persisted);
        assertThat(store.intent("tenant_a",id).status()).isEqualTo("DRAFT");
        assertThatThrownBy(() -> restarted.simulateDeveloper("tenant_b",id)).isInstanceOf(DeveloperApiException.class);
        verify(visitor,times(1)).dryRun(anyList(),anyList(),any(),anyString());
        verify(visitor,never()).send(anyString(),anyString(),any());
    }
    @Test void revokedExpiredAndAdmittedDraftsCannotBeSimulatedAfterRestart() throws Exception {
        String policyId=policy(), revoked=draft(policyId);
        store.updatePolicy("tenant_a",policyId,1,store.policy("tenant_a",policyId).configuration(),true);
        assertThatThrownBy(() -> wallet.simulateDeveloper("tenant_a",revoked)).hasMessageContaining("changed or revoked");
        String expired=draft(policy());
        var body=(com.fasterxml.jackson.databind.node.ObjectNode)json.valueToTree(store.intent("tenant_a",expired).draft());
        body.put("deadline",0);
        db.sql("UPDATE developer_intents SET body=? WHERE id=?").params(body.toString(),expired).update();
        assertThatThrownBy(() -> wallet.simulateDeveloper("tenant_a",expired)).hasMessageContaining("expired");
        String admitted=draft(policy()); authorize(admitted); store.start(store.intent("tenant_a",admitted));
        assertThatThrownBy(() -> wallet.simulateDeveloper("tenant_a",admitted)).hasMessageContaining("after execution admission");
        verify(visitor,never()).dryRun(anyList(),anyList(),any(),anyString());
    }
    @Test void handoffsAreOpaqueSingleUseExpiringAndPolicyLocked() throws Exception {
        var handoff=response(postJson("/v1/sandbox/sessions","{\"policy\":"+POLICY+"}",null,null),200);
        String redirect=handoff.get("redirectUrl").asText(), reference=redirect.substring(redirect.indexOf("#session=")+9);
        assertThat(redirect).startsWith("https://demo.mandate.fund/sandbox.html#session=").doesNotContain("WBNB","token=");
        var claim=response(postJson("/v1/sandbox/sessions/claim","{\"reference\":\""+reference+"\"}",null,null),200);
        response(postJson("/v1/sandbox/sessions/claim","{\"reference\":\""+reference+"\"}",null,null),410);
        String token=claim.get("token").asText(), id=claim.get("session").get("policyId").asText();
        response(get("/v1/policies/"+id).header("Authorization","Bearer "+token),200);
        response(postJson("/v1/policies/"+id+"/evaluate","{\"intent\":"+REQUEST+"}",token,null),200);
        response(postJson("/v1/policies",POLICY,token,"abcdefgh"),403);
        response(postJson("/v1/intents","{\"policyId\":\""+id+"\",\"wallet\":\""+ANVIL0+"\",\"intent\":{"+"\"action\":\"swap\",\"tokenIn\":\"WBNB\",\"tokenOut\":\"USDT\",\"amount\":\"0.1\"}}",token,"guest-01"),400);
        response(postJson("/v1/policies/"+id+"/revoke","{\"version\":1}",token,"guest-02"),403);
        var expired=store.createSession(engine.policy());
        db.sql("UPDATE sandbox_sessions SET reference_expires=0 WHERE redeemed=FALSE").update();
        response(postJson("/v1/sandbox/sessions/claim","{\"reference\":\""+expired.reference()+"\"}",null,null),410);
        db.sql("UPDATE sandbox_sessions SET expires=0").update();
        response(get("/v1/policies/"+id).header("Authorization","Bearer "+token),401);
        assertThat(db.sql("SELECT credential_hash FROM sandbox_sessions WHERE redeemed=TRUE").query(String.class).single()).isNotEqualTo(token);
        store.expireSessions();
        assertThat(db.sql("SELECT count(*) FROM sandbox_sessions").query(Integer.class).single()).isZero();
    }
    @Test void idempotencyIsPersistentAndRejectsChangedBodies() throws Exception {
        var first=response(postJson("/v1/policies",POLICY,"alpha","persistent-key"),200);
        var replay=response(postJson("/v1/policies",POLICY,"alpha","persistent-key"),200);
        assertThat(replay).isEqualTo(first);
        response(postJson("/v1/policies",POLICY.replace("50","40"),"alpha","persistent-key"),409);
        assertThat(db.sql("SELECT count(*) FROM developer_policies").query(Integer.class).single()).isEqualTo(1);
        var reopened=new DeveloperStore(db,json,manager);
        var value=reopened.idempotent("tenant_a","/v1/policies","persistent-key",json.readTree(POLICY),()->{ throw new AssertionError("must not run again"); });
        assertThat((JsonNode) json.valueToTree(value)).isEqualTo(first);
    }
    @Test void validationCorsPayloadBoundsAndVersionedUpdatesFailClosed() throws Exception {
        response(postJson("/v1/policies",POLICY.replace("50","null"),"alpha","abcdefgh"),400);
        response(postJson("/v1/policies",POLICY.replace("50","1.5"),"alpha","abcdefgh"),400);
        response(postJson("/v1/policies",POLICY.replace("\"routing\":\"best\"","\"dailyLimitUSD\":5000"),"alpha","abcdefgh"),400);
        response(postJson("/v1/sandbox/sessions","x".repeat(65537),null,null),413);
        response(postJson("/v1/sandbox/sessions","{\"policy\":"+POLICY+"}",null,null).header("Origin","https://evil.example"),403);
        api.perform(options("/v1/policies").header("Origin","https://www.mandate.fund").header("Access-Control-Request-Method","POST"))
                .andExpect(status().isNoContent()).andExpect(header().string("Access-Control-Allow-Origin","https://www.mandate.fund"));
        String id=policy();
        response(patch("/v1/policies/"+id).header("Authorization","Bearer alpha").header("Idempotency-Key","update-01").contentType("application/json").content("{\"version\":1,\"configuration\":"+POLICY+"}"),200);
        response(patch("/v1/policies/"+id).header("Authorization","Bearer alpha").header("Idempotency-Key","update-02").contentType("application/json").content("{\"version\":1,\"configuration\":"+POLICY+"}"),409);
    }
    @Test void externalWalletLifecycleEnforcesBindingAndExecutesOnce() throws Exception {
        String id=draft(policy()); var row=store.intent("tenant_a",id);
        var authorization=response(postJson("/v1/intents/"+id+"/authorize","{}","alpha","prepare-01"),200);
        assertThat(authorization.get("typedData").get("message").get("nonce").isTextual()).isTrue();
        assertThat(authorization.get("typedData").get("domain").get("chainId").asInt()).isEqualTo(31337);
        response(postJson("/v1/intents/"+id+"/simulate","{}","alpha","simulate-01"),200);
        String signature=authorize(id);
        assertThatThrownBy(()->wallet.execute(row.draft().intent(),signature,VISITOR)).isInstanceOf(DeveloperApiException.class).hasMessageContaining("authenticated developer API");
        var mined=new TransactionReceipt(); mined.setTransactionHash("0x"+"a".repeat(64)); mined.setLogs(List.of()); mined.setBlockNumber("0x1"); mined.setGasUsed("0x5208");
        when(visitor.send(anyString(),anyString(),any())).thenReturn(mined);
        var execution=response(postJson("/v1/intents/"+id+"/execute","{}","alpha","execute-01"),200);
        assertThat(execution.get("status").asText()).isEqualTo("FILLED");
        assertThat(execution.toString()).doesNotContain(signature);
        response(postJson("/v1/intents/"+id+"/execute","{}","alpha","execute-01"),200);
        response(postJson("/v1/intents/"+id+"/execute","{}","alpha","execute-02"),409);
        verify(visitor,times(1)).send(anyString(),anyString(),any());
        assertThat(new Store(db).trades(VISITOR,20)).isEmpty();
        response(get("/v1/executions/"+id+"/receipt").header("Authorization","Bearer beta"),404);
        var page=response(get("/v1/executions?limit=1").header("Authorization","Bearer alpha"),200);
        assertThat(page.get("items").size()).isEqualTo(1);
    }
    @Test void policyChangesAfterSignatureBlockExecutionAndUnknownSettlementCannotRetry() throws Exception {
        String policy=policy(), id=draft(policy); authorize(id);
        response(postJson("/v1/policies/"+policy+"/revoke","{\"version\":1}","alpha","revoke-01"),200);
        response(postJson("/v1/intents/"+id+"/execute","{}","alpha","execute-01"),409);
        verify(visitor,never()).send(anyString(),anyString(),any());
        String other=draft(policy()); authorize(other);
        when(visitor.send(anyString(),anyString(),any())).thenThrow(new IllegalStateException("RPC timeout"));
        var result=response(postJson("/v1/intents/"+other+"/execute","{}","alpha","execute-02"),200);
        assertThat(result.get("status").asText()).isEqualTo("UNKNOWN");
        response(postJson("/v1/intents/"+other+"/execute","{}","alpha","execute-03"),409);
        verify(visitor,times(1)).send(anyString(),anyString(),any());
    }
    @Test void rpcEvidenceIsJournaledDuringExecutionAndPersistsInTenantReceipts() throws Exception {
        String id=draft(policy()); String signature=authorize(id);
        String hash="0x"+"c".repeat(64);
        var mined=new TransactionReceipt(); mined.setTransactionHash(hash); mined.setBlockHash("0x"+"d".repeat(64));
        mined.setStatus("0x1"); mined.setLogs(List.of()); mined.setBlockNumber("0x10"); mined.setGasUsed("0x5208");
        when(visitor.send(anyString(),anyString(),any())).thenAnswer(call -> {
            Chain.observedSubmission(hash,VISITOR,WBNB,"0xd0e30db0");
            var journal=new DeveloperStore(db,json,manager).intent("tenant_a",id);
            assertThat(journal.status()).isEqualTo("EXECUTING");
            assertThat(json.readTree(journal.execution()).at("/chainEvidence/transactions/0/transactionHash").asText()).isEqualTo(hash);
            Chain.observedReceipt(mined);
            return mined;
        });
        response(postJson("/v1/intents/"+id+"/execute","{}","alpha","evidence-execute"),200);
        var receipt=response(get("/v1/executions/"+id+"/receipt").header("Authorization","Bearer alpha"),200);
        assertThat(receipt.at("/execution/chainEvidence/gasUsed").asText()).isEqualTo("21000");
        assertThat(receipt.at("/execution/chainEvidence/completeness").asText()).isEqualTo("complete");
        assertThat(receipt.toString()).doesNotContain(signature);
        response(get("/v1/executions/"+id+"/receipt").header("Authorization","Bearer beta"),404);
        verify(chain,never()).receipt(anyString());
    }
    @Test void aTimedOutSendRetainsItsHashWithoutInventingSettlementOrRetrying() throws Exception {
        String id=draft(policy()); authorize(id);
        String hash="0x"+"e".repeat(64);
        when(visitor.send(anyString(),anyString(),any())).thenAnswer(call -> {
            Chain.observedSubmission(hash,VISITOR,WBNB,"0xd0e30db0");
            throw new IllegalStateException("RPC receipt timeout");
        });
        var execution=response(postJson("/v1/intents/"+id+"/execute","{}","alpha","pending-execute"),200);
        assertThat(execution.get("status").asText()).isEqualTo("UNKNOWN");
        assertThat(execution.at("/execution/chainEvidence/transactions/0/transactionHash").asText()).isEqualTo(hash);
        assertThat(execution.at("/execution/chainEvidence/completeness").asText()).isEqualTo("partial");
        assertThat(execution.at("/execution/chainEvidence/gasUsed").isNull()).isTrue();
        response(postJson("/v1/intents/"+id+"/execute","{}","alpha","pending-retry"),409);
        verify(visitor,times(1)).send(anyString(),anyString(),any());
    }
    @Test void concurrentExecutionsHaveOneDurableWinnerAndEncodedPathsCannotSkipAuthentication() throws Exception {
        response(postJson("/%76%31/policies",POLICY,null,"encoded-01"),401);
        response(postJson("/v1;ignored/policies",POLICY,null,"encoded-02"),401);
        String id=draft(policy()); authorize(id);
        var mined=new TransactionReceipt(); mined.setTransactionHash("0x"+"b".repeat(64)); mined.setLogs(List.of()); mined.setBlockNumber("0x1"); mined.setGasUsed("0x5208");
        when(visitor.send(anyString(),anyString(),any())).thenReturn(mined);
        var gate=new java.util.concurrent.CountDownLatch(1);
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var first=pool.submit(()->{gate.await(); return api.perform(postJson("/v1/intents/"+id+"/execute","{}","alpha","concurrent-01")).andReturn().getResponse().getStatus();});
            var second=pool.submit(()->{gate.await(); return api.perform(postJson("/v1/intents/"+id+"/execute","{}","alpha","concurrent-02")).andReturn().getResponse().getStatus();});
            gate.countDown();
            assertThat(List.of(first.get(10,java.util.concurrent.TimeUnit.SECONDS),second.get(10,java.util.concurrent.TimeUnit.SECONDS))).containsExactlyInAnyOrder(200,409);
        }
        verify(visitor,times(1)).send(anyString(),anyString(),any());
    }
    @Test void publicTrafficHasABoundedSlidingWindowAndStructuredRateErrors() throws Exception {
        for(int i=0;i<20;i++) response(get("/v1/health"),200);
        api.perform(get("/v1/health")).andExpect(status().isTooManyRequests()).andExpect(header().string("Retry-After","60")).andExpect(jsonPath("$.error.code").value("RATE_LIMITED"));
    }
    @Test void analyticsAreNameOnlyRespectPrivacyAndDeduplicateMilestones() throws Exception {
        response(postJson("/v1/analytics/events","{\"event\":\"developer_mode_opened\"}",null,null),200);
        response(postJson("/v1/analytics/events","{\"event\":\"developer_mode_opened\",\"signature\":\"secret\"}",null,null),400);
        response(postJson("/v1/analytics/events","{\"event\":\"developer_mode_opened\"}",null,null).header("DNT","1"),200);
        assertThat(db.sql("SELECT total FROM developer_event_counts WHERE event_name='developer_mode_opened'").query(Long.class).single()).isEqualTo(1L);
        var telemetry=new DeveloperTelemetry(db,true);
        telemetry.first("tenant_a","first_policy_rejection"); telemetry.first("tenant_a","first_policy_rejection");
        assertThat(db.sql("SELECT total FROM developer_event_counts WHERE event_name='first_policy_rejection'").query(Long.class).single()).isEqualTo(1L);
        assertThat(db.sql("SELECT subject_hash FROM developer_milestones").query(String.class).single()).isEqualTo(DeveloperStore.hash("tenant_a"));
        new DeveloperTelemetry(db,false).count("disabled_event","server");
        assertThat(db.sql("SELECT count(*) FROM developer_event_counts WHERE event_name='disabled_event'").query(Integer.class).single()).isZero();
    }
    @Test void freshQuotePolicyCannotBeWeakenedByTheLegacyEntryPoint() throws Exception {
        String id=draft(policy()); var row=store.intent("tenant_a",id); String signature=authorize(id);
        store.start(store.intent("tenant_a",id));
        // Tighten the tenant cap after drafting without changing the version: simulate corrupted/stale admission.
        db.sql("UPDATE developer_policies SET body=? WHERE id=?").params(POLICY.replace("\"BNB\":\"1\"","\"BNB\":\"0.5\""),row.policyId()).update();
        assertThatThrownBy(()->wallet.execute(row.draft().intent(),signature,VISITOR)).isInstanceOf(DeveloperApiException.class);
        var trade=wallet.executeDeveloper(row.draft().intent(),signature,VISITOR);
        assertThat(trade.status()).isEqualTo("BLOCKED"); assertThat(trade.reasons()).contains("cap of 0.5");
        verify(visitor,never()).send(anyString(),anyString(),any());
    }
    JsonNode setConstraints(String policyId,int version,String constraints,String token,int expected) throws Exception {
        return response(patch("/v1/policies/"+policyId+"/constraints").contentType("application/json")
                .content("{\"version\":"+version+",\"constraints\":"+constraints+"}")
                .header("Authorization","Bearer "+token).header("Idempotency-Key",UUID.randomUUID().toString()),expected);
    }
    @Test void constraintChangesInvalidateSignaturesAndLegacyConfigurationUpdatesPreserveConstraints() throws Exception {
        String p=policy(), old=draft(p); authorize(old);
        var limits=setConstraints(p,1,"{\"dailyTokenCap\":{\"BNB\":\"1.5\"},\"allowedOutputTokens\":[\"WBNB\"],\"allowedProtocols\":[\"WBNB.deposit\"]}","alpha",200);
        assertThat(limits.get("policyVersion").asInt()).isEqualTo(2);
        response(postJson("/v1/intents/"+old+"/execute","{}","alpha","stale-constraints"),409);
        response(get("/v1/policies/"+p+"/constraints").header("Authorization","Bearer beta"),404);
        setConstraints(p,2,"{}","read",403);
        setConstraints(p,1,"{}","alpha",409);
        response(patch("/v1/policies/"+p).contentType("application/json").content("{\"version\":2,\"configuration\":"+POLICY+"}")
                .header("Authorization","Bearer alpha").header("Idempotency-Key","legacy-policy-update"),200);
        var retained=response(get("/v1/policies/"+p+"/constraints").header("Authorization","Bearer alpha"),200);
        assertThat(retained.at("/constraints/dailyTokenCap/BNB").asText()).isEqualTo("1.5");
        assertThat(retained.get("policyVersion").asInt()).isEqualTo(3);
        var legacy=response(get("/v1/policies/"+p).header("Authorization","Bearer alpha"),200);
        assertThat(legacy.get("configuration").size()).isEqualTo(3);
    }
    @Test void dailyAdmissionIsAtomicAcrossStoreInstancesAndUnknownHoldsSurviveRestartAndMidnight() throws Exception {
        String p=policy();setConstraints(p,1,"{\"dailyTokenCap\":{\"BNB\":\"1.5\"}}","alpha",200);
        String a=draft(p),b=draft(p);authorize(a);authorize(b);
        var reopened=new DeveloperStore(db,json,manager);var gate=new java.util.concurrent.CountDownLatch(1);
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var results=new ArrayList<java.util.concurrent.Future<String>>();
            for(String id:List.of(a,b)) results.add(pool.submit(()->{gate.await();try { reopened.start(reopened.intent("tenant_a",id));return "admitted"; }
                catch(DeveloperApiException e) {return e.code;} }));
            gate.countDown();
            assertThat(List.of(results.get(0).get(10,java.util.concurrent.TimeUnit.SECONDS),results.get(1).get(10,java.util.concurrent.TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("admitted","DAILY_LIMIT");
        }
        String admitted="EXECUTING".equals(store.intent("tenant_a",a).status())?a:b;
        String waiting=admitted.equals(a)?b:a;
        store.finish(store.intent("tenant_a",admitted),"UNKNOWN",Map.of("settlementStatus","UNKNOWN"));
        db.sql("UPDATE developer_spending SET bucket_day='2000-01-01' WHERE intent_id=?").param(admitted).update();
        assertThatThrownBy(()->new DeveloperStore(db,json,manager).start(store.intent("tenant_a",waiting))).hasMessageContaining("Daily token budget");
        assertThat(store.intent("tenant_a",waiting).status()).isEqualTo("AUTHORIZED");
        var ledger=response(get("/v1/policies/"+p+"/spending").header("Authorization","Bearer alpha"),200);
        assertThat(ledger.at("/held/BNB").asText()).isEqualTo(ONE.toString());
        assertThat(ledger.at("/committed/BNB").isMissingNode()).isTrue();
        response(get("/v1/policies/"+p+"/spending").header("Authorization","Bearer beta"),404);
        assertThat(db.sql("SELECT count(*) FROM developer_spending").query(Integer.class).single()).isEqualTo(1);
    }
    @Test void blockedAdmissionReleasesBudgetAndFilledAdmissionCountsTheFullAuthorizedInput() throws Exception {
        String p=policy();setConstraints(p,1,"{\"dailyTokenCap\":{\"BNB\":\"1\"}}","alpha",200);
        String a=draft(p),b=draft(p);authorize(a);authorize(b);
        store.start(store.intent("tenant_a",a));store.finish(store.intent("tenant_a",a),"BLOCKED",Map.of());
        store.start(store.intent("tenant_a",b));store.finish(store.intent("tenant_a",b),"PARTIAL",Map.of());
        var ledger=response(get("/v1/policies/"+p+"/spending").header("Authorization","Bearer alpha"),200);
        assertThat(ledger.at("/held").size()).isZero();
        assertThat(ledger.at("/committed/BNB").asText()).isEqualTo(ONE.toString());
        var decision=response(postJson("/v1/policies/"+p+"/evaluate","{\"intent\":{\"action\":\"wrap\",\"tokenIn\":\"BNB\",\"tokenOut\":\"WBNB\",\"amount\":\"0.1\"}}","alpha",null),200);
        assertThat(decision.get("allowed").asBoolean()).isFalse();
        assertThat(decision.get("reasons").toString()).contains("Daily token budget");
        // A policy version bump does not reset the policy's accumulated spending.
        setConstraints(p,2,"{\"dailyTokenCap\":{\"BNB\":\"1\"}}","alpha",200);
        assertThat(store.spendingView("tenant_a",p).get("committed")).isEqualTo(Map.of("BNB",ONE.toString()));
    }
    @Test void constraintValidationRejectsUnknownsAndEmptyAllowlistsDenyTheAction() throws Exception {
        String p=policy();
        for(String bad:List.of("{\"autoApproveUSD\":\"10\"}","{\"dailyTokenCap\":{\"XYZ\":\"1\"}}","{\"dailyTokenCap\":{\"BNB\":1}}",
                "{\"allowedProtocols\":[\"arbitrary router\"]}","{\"allowedOutputTokens\":[\"WBNB\",\"wbnb\"]}")) setConstraints(p,1,bad,"alpha",400);
        setConstraints(p,1,"{\"allowedOutputTokens\":[]}","alpha",200);
        var decision=response(postJson("/v1/policies/"+p+"/evaluate","{\"intent\":{\"action\":\"wrap\",\"tokenIn\":\"BNB\",\"tokenOut\":\"WBNB\",\"amount\":\"1\"}}","alpha",null),200);
        assertThat(decision.get("allowed").asBoolean()).isFalse();
        assertThat(decision.get("reasons").toString()).contains("allowedOutputTokens");
        setConstraints(p,2,"{\"allowedProtocols\":[]}","alpha",200);
        decision=response(postJson("/v1/policies/"+p+"/evaluate","{\"intent\":{\"action\":\"wrap\",\"tokenIn\":\"BNB\",\"tokenOut\":\"WBNB\",\"amount\":\"1\"}}","alpha",null),200);
        assertThat(decision.get("reasons").toString()).contains("Wrapping is excluded");
    }
    @Test void protocolRestrictionsFilterActualQuotesAndSimulationCalldata() throws Exception {
        var dex=mock(Dexes.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        var allowed=new Dexes.Route(props().dexes().get(1),0);
        var excluded=new Dexes.Route(props().dexes().get(3),0);
        when(dex.routes(eq(WBNB),eq(USDT),any())).thenReturn(List.of(allowed,excluded));
        when(dex.quote(eq(allowed),anyString(),anyString(),any())).thenAnswer(call->call.<BigInteger>getArgument(3));
        when(dex.quote(eq(excluded),anyString(),anyString(),any())).thenAnswer(call->call.<BigInteger>getArgument(3).multiply(BigInteger.TWO));
        when(chain.call(anyString(),any(),any())).thenReturn(Optional.of(List.of(new org.web3j.abi.datatypes.generated.Uint256(ONE.multiply(BigInteger.TEN)))));
        when(visitor.simulate(anyString(),anyString())).thenReturn(Optional.empty());
        var mined=new TransactionReceipt();mined.setTransactionHash("0x"+"b".repeat(64));mined.setLogs(List.of());mined.setBlockNumber("0x1");mined.setGasUsed("0x5208");
        when(visitor.send(anyString(),anyString())).thenReturn(mined);
        when(dex.swapCalldata(eq(allowed),anyString(),anyString(),any(),any(),anyLong(),anyString())).thenReturn("0x12345678");
        var restricted=new WalletService(props(),chain,dex,new IntentSigner(31337,Credentials.create(ANVIL0_KEY)),engine,new Store(db));restricted.developerStore(store);
        String p=policy();setConstraints(p,1,"{\"allowedProtocols\":[\"PancakeSwap V2\"],\"allowedOutputTokens\":[\"USDT\"]}","alpha",200);
        var policy=store.policy("tenant_a",p);
        var draft=restricted.draftDeveloperIntent("WBNB","USDT","1",50,null,false,VISITOR,store.constraints("tenant_a",p));
        assertThat(draft.route()).isEqualTo(allowed.label());
        assertThat(draft.quotedOut()).isEqualTo("1 USDT");
        store.insertIntent("tenant_a",policy,draft);
        var simulation=restricted.simulateDeveloper("tenant_a",draft.id());
        assertThat(simulation.route()).isEqualTo(allowed.label());
        verify(dex,never()).quote(eq(excluded),anyString(),anyString(),any());
        verify(visitor).dryRun(eq(List.of(WBNB,allowed.router())),anyList(),eq(BigInteger.ZERO),eq(USDT));
        // Admission uses the same filter when it requotes for the actual execution.
        String signature=new IntentSigner(31337,Credentials.create(VISITOR_KEY)).sign(draft.intent());
        store.authorize(store.intent("tenant_a",draft.id()),signature);store.start(store.intent("tenant_a",draft.id()));
        restricted.executeDeveloper(draft.intent(),signature,VISITOR);
        verify(dex,never()).quote(eq(excluded),anyString(),anyString(),any());
        verify(visitor,never()).send(eq(excluded.router()),anyString());
        verify(visitor).send(eq(allowed.router()),eq("0x12345678"));
    }

    @Test void upgradeBackfillsHistoricalAdmissionsOnceAndNeverDropsAnUnknownHold() throws Exception {
        String p=policy(),a=draft(p),b=draft(p);authorize(a);authorize(b);
        store.start(store.intent("tenant_a",a));store.finish(store.intent("tenant_a",a),"FILLED",Map.of());
        store.start(store.intent("tenant_a",b));store.finish(store.intent("tenant_a",b),"UNKNOWN",Map.of());
        db.sql("DELETE FROM developer_spending").update();
        new DeveloperStore(db,json,manager).backfillSpending();
        new DeveloperStore(db,json,manager).backfillSpending();
        assertThat(db.sql("SELECT count(*) FROM developer_spending").query(Integer.class).single()).isEqualTo(2);
        assertThat(store.spendingView("tenant_a",p).get("held")).isEqualTo(Map.of("BNB",ONE.toString()));
        assertThat(store.spendingView("tenant_a",p).get("committed")).isEqualTo(Map.of("BNB",ONE.toString()));
        setConstraints(p,1,"{\"dailyTokenCap\":{\"BNB\":\"2\"}}","alpha",200);
        assertThat(store.budgetReasons("tenant_a",p,"BNB",BigInteger.ONE)).isNotEmpty();
    }

    UsdValuation.Quote usd(String token,BigInteger raw,String micro) {
        long now=DeveloperStore.now();return new UsdValuation.Quote(token,raw.toString(),micro,
                new UsdValuation.Price("0x"+"c".repeat(40),"BNB / USD","50000000000",8,"10",now,now,"100","0x"+"d".repeat(64),now,60),56);
    }
    @Test void usdAdmissionRequiresFreshPriceAndCountsReservedInputsAcrossTokens() throws Exception {
        var valuation=mock(UsdValuation.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        when(valuation.quote(anyString(),any())).thenAnswer(c->usd(c.getArgument(0),c.getArgument(1),"500000000"));controller.valuation(valuation);
        String p=policy();setConstraints(p,1,"{\"maxTradeUSD\":\"600\",\"dailyLimitUSD\":\"750\"}","alpha",200);
        String a=draft(p),b=draft(p);authorize(a);authorize(b);
        var quote=usd("BNB",ONE,"500000000");
        assertThatThrownBy(()->store.start(store.intent("tenant_a",a))).hasMessageContaining("Fresh USD valuation");
        assertThat(store.intent("tenant_a",a).status()).isEqualTo("AUTHORIZED");
        store.start(store.intent("tenant_a",a),quote);
        assertThatThrownBy(()->store.start(store.intent("tenant_a",b),quote)).hasMessageContaining("Daily USD budget");
        store.finish(store.intent("tenant_a",a),"UNKNOWN",Map.of());
        assertThat(store.spendingView("tenant_a",p).get("usd")).isEqualTo(Map.of("units","micro_usd","held","500000000","committed","0","unvaluedAdmissions",0));
        assertThat(store.admission(store.intent("tenant_a",a)).get("usdMicro")).isEqualTo("500000000");
        assertThat(store.admission(store.intent("tenant_a",a)).toString()).contains("sourceChainId=56");
    }
    @Test void enablingUsdAfterUnvaluedSpendingCannotResetOrInventEarlierValuations() throws Exception {
        String p=policy(),a=draft(p);authorize(a);store.start(store.intent("tenant_a",a));store.finish(store.intent("tenant_a",a),"FILLED",Map.of());
        setConstraints(p,1,"{\"dailyLimitUSD\":\"1000\"}","alpha",200);
        assertThat(store.budgetReasons("tenant_a",p,"BNB",ONE,usd("BNB",ONE,"500000000"))).anyMatch(r->r.contains("unvalued prior admissions"));
        assertThat(store.spendingView("tenant_a",p).get("usd")).isEqualTo(Map.of("units","micro_usd","held","0","committed","0","unvaluedAdmissions",1));
        assertThat(store.budgetReasons("tenant_a",p,"WBNB",ONE,usd("WBNB",ONE,"500000000"))).isNotEmpty();
    }

    @Test void finalCheckpointRepricesTheReservationAndLatePriceRejectionSendsNothing() throws Exception {
        var atAdmission=mock(UsdValuation.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        when(atAdmission.quote(anyString(),any())).thenAnswer(c->usd(c.getArgument(0),c.getArgument(1),"500000000"));controller.valuation(atAdmission);
        var atSend=mock(UsdValuation.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        when(atSend.quote(anyString(),any())).thenAnswer(c->usd(c.getArgument(0),c.getArgument(1),"800000000"));wallet.valuation(atSend);
        String p=policy();setConstraints(p,1,"{\"maxTradeUSD\":\"600\",\"dailyLimitUSD\":\"750\"}","alpha",200);
        String a=draft(p);authorize(a);
        var result=response(postJson("/v1/intents/"+a+"/execute","{}","alpha","usd-late-price"),200);
        assertThat(result.get("status").asText()).isEqualTo("BLOCKED");
        assertThat(result.at("/spendingAdmission/state").asText()).isEqualTo("RELEASED");
        assertThat(result.at("/execution/trade/reasons").asText()).contains("maxTradeUSD");
        verify(visitor,never()).send(anyString(),anyString(),any());
        assertThat(new Store(db).nonceUsed(store.intent("tenant_a",a).draft().intent().nonce())).isFalse();
        String b=draft(p);authorize(b);store.start(store.intent("tenant_a",b),usd("BNB",ONE,"500000000"));
        var intent=store.intent("tenant_a",b).draft().intent();
        store.refreshBudget(intent,VISITOR,usd("BNB",ONE,"550000000"));
        store.refreshBudget(intent,VISITOR,usd("BNB",ONE,"450000000"));
        assertThat(store.admission(store.intent("tenant_a",b)).get("usdMicro")).isEqualTo("550000000");
        assertThat(store.admission(store.intent("tenant_a",b)).get("valuation").toString()).contains("usdMicro=450000000");
    }

    @Test void scopedOrderRowsCannotBeReadSignedCancelledOrIndexedByLegacyStoreMethods() {
        var legacy=new Store(db);
        var order=new Order(VISITOR,WBNB,ONE,BigInteger.valueOf(99),DeveloperStore.now()+3600,Order.Type.LIMIT,USDT,ONE,
                props().orders().oraclePools().getFirst(),ONE,Order.Direction.ABOVE);
        long scoped=legacy.insertDeveloperDraft(order),shared=legacy.insertDraft(order);
        assertThat(legacy.order(scoped)).isEmpty();assertThat(legacy.order(shared)).isPresent();
        assertThat(legacy.orders(10)).extracting(Store.OrderRow::id).containsExactly(shared);
        assertThat(legacy.signOrder(scoped,"0x"+"a".repeat(130),100)).isFalse();
        assertThat(legacy.moveOrder(scoped,List.of("DRAFT"),"CANCELLED",null,null,"foreign cancellation")).isFalse();
        legacy.noteOrder(scoped,"foreign note");
        assertThat(db.sql("SELECT status FROM orders WHERE id=?").param(scoped).query(String.class).single()).isEqualTo("DRAFT");
        assertThat(legacy.signOrder(shared,"0x"+"a".repeat(130),100)).isTrue();
        assertThat(legacy.openOrders()).extracting(Store.OrderRow::id).containsExactly(shared);
    }
    @Test void sharedReservationRollsBackTheResourceTransitionWhenAdmissionFails() throws Exception {
        String p=policy(),id=draft(p);authorize(id);
        var request=new DeveloperStore.BudgetRequest("order-test", "tenant_a",p,1,"BNB",ONE,DeveloperStore.now()+3600);
        assertThatThrownBy(()->store.reserve(request,null,()->{
            db.sql("UPDATE developer_intents SET status='EXECUTING' WHERE id=?").param(id).update();
            throw new IllegalStateException("failed SQL resource admission");
        })).hasMessageContaining("failed SQL resource admission");
        assertThat(store.intent("tenant_a",id).status()).isEqualTo("AUTHORIZED");
        assertThat(store.reservation("tenant_a","order-test")).isNull();
        assertThat(db.sql("SELECT count(*) FROM developer_spending").query(Integer.class).single()).isZero();
    }

}
