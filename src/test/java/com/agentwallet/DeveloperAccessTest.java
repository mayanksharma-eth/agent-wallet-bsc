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
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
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
import org.web3j.crypto.Sign;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.Request;
import org.web3j.protocol.core.methods.response.EthChainId;
import org.web3j.protocol.core.methods.response.TransactionReceipt;
import org.web3j.utils.Numeric;

class DeveloperAccessTest {
    static final String KEY="0x59c6995e998f97a5a0044966f0945389dc9e86dae88c7a8412f4603b6b78690d";
    static final String WALLET=Credentials.create(KEY).getAddress();
    final ObjectMapper json=new ObjectMapper().findAndRegisterModules();
    JdbcClient db; org.springframework.jdbc.datasource.DataSourceTransactionManager manager;DeveloperStore store;DeveloperAccess access;MockMvc api;Chain chain,source,recipient;Web3j web3j;
    @BeforeEach void setup() throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);
        manager=new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds); db=JdbcClient.create(ds);store=new DeveloperStore(db,json,manager);
        chain=mock(Chain.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        source=mock(Chain.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        recipient=mock(Chain.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));web3j=mock(Web3j.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        when(chain.wallet()).thenReturn(ANVIL0);when(chain.web3j()).thenReturn(web3j);when(chain.forkBlock()).thenReturn(123L);
        when(chain.code(WBNB)).thenReturn("0x01");
        when(chain.call(eq(WBNB),any())).thenReturn(java.util.Optional.of(List.of(new org.web3j.abi.datatypes.generated.Uint256(BigInteger.ZERO))));
        when(chain.as(anyString())).thenReturn(source);when(chain.as(eq(WALLET.toLowerCase()))).thenReturn(recipient);
        when(recipient.nativeBalance()).thenReturn(BigInteger.ZERO);
        access=new DeveloperAccess(store,db,chain,props(),"https://demo.mandate.fund",true);
        api=MockMvcBuilders.standaloneSetup(new DeveloperAccessController(access,store))
                .addFilter(new DeveloperApiFilter(store,json,"[]","https://demo.mandate.fund")).build();
    }
    String signature(String message,String key) {
        var s=Sign.signPrefixedMessage(message.getBytes(StandardCharsets.UTF_8),Credentials.create(key).getEcKeyPair());
        var bytes=new byte[65];System.arraycopy(s.getR(),0,bytes,0,32);System.arraycopy(s.getS(),0,bytes,32,32);bytes[64]=s.getV()[0];
        return Numeric.toHexString(bytes);
    }
    MockHttpServletRequestBuilder postJson(String path,Object body,String token) throws Exception {
        var r=post(path).contentType("application/json").content(json.writeValueAsString(body));
        if(token!=null)r.header("Authorization","Bearer "+token);return r;
    }
    JsonNode response(MockHttpServletRequestBuilder r,int status) throws Exception {
        var out=api.perform(r).andExpect(status().is(status)).andReturn().getResponse();
        return json.readTree(out.getContentAsString());
    }
    String login() throws Exception {
        var c=response(postJson("/v1/auth/challenge",Map.of("wallet",WALLET),null),200);
        return response(postJson("/v1/auth/verify",Map.of("challengeId",c.get("id").asText(),"signature",signature(c.get("message").asText(),KEY)),null),200).get("token").asText();
    }
    DeveloperApiFilter.Principal guest() {
        var h=store.createSession(props().policy());var c=store.claim(h.reference());
        return new DeveloperApiFilter.Principal("sandbox:"+c.session().id(),DeveloperApiFilter.GUEST_SCOPES,c.session().id());
    }
    @Test void ownershipProofIsDomainBoundShortLivedAndSingleUse() throws Exception {
        var c=response(postJson("/v1/auth/challenge",Map.of("wallet",WALLET),null),200);
        assertThat(c.get("message").asText()).contains("demo.mandate.fund","Chain ID: 31337","does not authorize a transaction","urn:mandate:purpose:login");
        String id=c.get("id").asText(),sig=signature(c.get("message").asText(),KEY);
        response(postJson("/v1/auth/verify",Map.of("challengeId",id,"signature",signature(c.get("message").asText(),ANVIL0_KEY)),null),403);
        var result=response(postJson("/v1/auth/verify",Map.of("challengeId",id,"signature",sig),null),200);
        response(postJson("/v1/auth/verify",Map.of("challengeId",id,"signature",sig),null),410);
        assertThat(result.get("scopes").toString()).contains("keys:manage");
        assertThat(db.sql("SELECT token_hash FROM developer_keys").query(String.class).single()).isEqualTo(DeveloperStore.hash(result.get("token").asText()));
        verifyNoInteractions(chain);
    }
    @Test void expiredProofAndChangedMessageCannotAuthenticate() throws Exception {
        var c=access.challenge(WALLET,"login","public-login");
        assertThatThrownBy(()->access.login(c.id(),signature(c.message()+"other origin",KEY))).isInstanceOf(DeveloperApiException.class);
        db.sql("UPDATE developer_wallet_challenges SET expires=0").update();
        assertThatThrownBy(()->access.login(c.id(),signature(c.message(),KEY))).hasMessageContaining("expired");
    }
    @Test void persistentKeysAreScopedHashedOneTimeAndRevocable() throws Exception {
        String token=login();
        var body=Map.of("name","read-only integration","scopes",List.of("policies:read"),"expiresInDays",30);
        var created=response(postJson("/v1/keys",body,token).header("Idempotency-Key","one-time-secret"),200);
        String key=created.get("token").asText(),id=created.get("key").get("id").asText();
        assertThat(db.sql("SELECT token_hash FROM developer_keys WHERE id=?").param(id).query(String.class).single()).isEqualTo(DeveloperStore.hash(key));
        var listed=response(get("/v1/keys").header("Authorization","Bearer "+token),200);
        assertThat(listed.toString()).doesNotContain(key,token,"token_hash");
        assertThat(db.sql("SELECT count(*) FROM developer_idempotency").query(Integer.class).single()).isZero();
        response(postJson("/v1/keys",body,token).header("Idempotency-Key","one-time-secret"),409);
        response(get("/v1/keys").header("Authorization","Bearer "+key),403);
        response(postJson("/v1/keys/"+id+"/revoke",Map.of(),token).header("Idempotency-Key","revoke-key-1"),200);
        response(get("/v1/keys").header("Authorization","Bearer "+key),401);
        response(postJson("/v1/auth/logout",Map.of(),token),200);
        response(get("/v1/keys").header("Authorization","Bearer "+token),401);
    }
    @Test void keyScopesCannotEscalateAndForeignTenantCannotRevoke() throws Exception {
        String token=login();
        response(postJson("/v1/keys",Map.of("name","bad","scopes",List.of("keys:manage"),"expiresInDays",1),token).header("Idempotency-Key","escalate-key"),400);
        var made=response(postJson("/v1/keys",Map.of("name","app","scopes",List.of("policies:read"),"expiresInDays",1),token).header("Idempotency-Key","valid-key-1"),200);
        var foreign=access.challenge(ANVIL0,"login","public-login");var other=access.login(foreign.id(),signature(foreign.message(),ANVIL0_KEY));
        response(postJson("/v1/keys/"+made.get("key").get("id").asText()+"/revoke",Map.of(),other.token()).header("Idempotency-Key","foreign-revoke"),404);
        db.sql("UPDATE developer_keys SET expires=0 WHERE kind='application'").update();
        response(get("/v1/keys").header("Authorization","Bearer "+made.get("token").asText()),401);
    }
    @Test void proofPurposeAndTenantAreBoundAndSharedFundingWalletsAreRejected() {
        var p=guest();var challenge=access.fundingChallenge(p,WALLET);
        assertThatThrownBy(()->access.login(challenge.id(),signature(challenge.message(),KEY))).isInstanceOf(DeveloperApiException.class);
        var other=guest();
        assertThatThrownBy(()->access.fund(other,challenge.id(),signature(challenge.message(),KEY))).isInstanceOf(DeveloperApiException.class);
        assertThatThrownBy(()->access.fundingChallenge(p,ANVIL0)).hasMessageContaining("shared demo");
        var persistent=new DeveloperApiFilter.Principal("app",Set.of("sandbox:fund"),null);
        assertThatThrownBy(()->access.fundingChallenge(persistent,WALLET)).hasMessageContaining("requires a policy-locked");
        verifyNoInteractions(web3j);
    }
    @SuppressWarnings({"unchecked","rawtypes"}) void rpcChain(long id) throws Exception {
        Request request=mock(Request.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));EthChainId result=new EthChainId();result.setResult(Numeric.toHexStringWithPrefix(BigInteger.valueOf(id)));
        when(web3j.ethChainId()).thenReturn(request);when(request.send()).thenReturn(result);
    }
    @Test void fundingRefusesRpcChainMismatchBeforeAnyMutation() throws Exception {
        rpcChain(56);var p=guest();var c=access.fundingChallenge(p,WALLET);
        assertThatThrownBy(()->access.fund(p,c.id(),signature(c.message(),KEY))).hasMessageContaining("not the private sandbox");
        verify(chain,never()).forkBlock();verifyNoInteractions(source,recipient);
    }
    @Test void fundingOnceUsesSeparateFaucetAndUncertainOutcomeCannotBeRetried() throws Exception {
        rpcChain(31337);var p=guest();var c=access.fundingChallenge(p,WALLET);
        when(source.send(anyString(),anyString(),any())).thenThrow(new java.io.IOException("uncertain"));
        assertThatThrownBy(()->access.fund(p,c.id(),signature(c.message(),KEY))).hasMessageContaining("uncertain");
        assertThat(db.sql("SELECT status FROM sandbox_funding").query(String.class).single()).isEqualTo("UNKNOWN");
        var retry=access.fundingChallenge(p,WALLET);
        assertThatThrownBy(()->access.fund(p,retry.id(),signature(retry.message(),KEY))).hasMessageContaining("already requested funding");
        verify(source,times(1)).send(anyString(),anyString(),any());
        verify(chain,never()).anvil(eq("anvil_setBalance"),any(),eq(WALLET.toLowerCase()),any());
    }
    @Test void successfulFundingPersistsOnlyScopedStatusAndTransactionHashes() throws Exception {
        rpcChain(31337);var receipt=new TransactionReceipt();receipt.setTransactionHash("0x"+"a".repeat(64));
        when(chain.call(eq(WBNB),any())).thenReturn(java.util.Optional.of(List.of(new org.web3j.abi.datatypes.generated.Uint256(BigInteger.ZERO))),java.util.Optional.of(List.of(new org.web3j.abi.datatypes.generated.Uint256(BigInteger.TEN.pow(16).multiply(BigInteger.TWO)))));
        when(source.send(anyString(),anyString(),any())).thenReturn(receipt);when(source.send(anyString(),anyString())).thenReturn(receipt);
        var p=guest();var c=access.fundingChallenge(p,WALLET);Object out=access.fund(p,c.id(),signature(c.message(),KEY));
        assertThat(json.valueToTree(out).get("status").asText()).isEqualTo("FUNDED");
        assertThat(json.valueToTree(access.funding(p)).get("transactionHashes").size()).isEqualTo(3);
        assertThat(json.valueToTree(access.funding(guest())).get("status").asText()).isEqualTo("NOT_REQUESTED");
        assertThat(db.sql("SELECT result FROM sandbox_funding").query(String.class).single()).doesNotContain(KEY,"signature","token_hash");
        when(chain.forkBlock()).thenReturn(124L);
        assertThat(json.valueToTree(access.funding(p)).get("status").asText()).isEqualTo("RESET");
    }
    @Test void aSuccessfulTransferReceiptDoesNotFabricateMissingTokenDelivery() throws Exception {
        rpcChain(31337);var receipt=new TransactionReceipt();receipt.setTransactionHash("0x"+"a".repeat(64));
        when(source.send(anyString(),anyString(),any())).thenReturn(receipt);when(source.send(anyString(),anyString())).thenReturn(receipt);
        var p=guest();var c=access.fundingChallenge(p,WALLET);
        assertThatThrownBy(()->access.fund(p,c.id(),signature(c.message(),KEY))).hasMessageContaining("uncertain");
        assertThat(db.sql("SELECT status FROM sandbox_funding").query(String.class).single()).isEqualTo("UNKNOWN");
    }
}
