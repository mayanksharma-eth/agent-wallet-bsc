package com.agentwallet;

import static com.agentwallet.TestProps.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.web3j.abi.datatypes.Address;
import org.web3j.abi.datatypes.Bool;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.generated.*;
import org.web3j.crypto.Credentials;
import org.web3j.crypto.Sign;
import org.web3j.crypto.StructuredDataEncoder;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.Request;
import org.web3j.protocol.core.Response;
import org.web3j.protocol.core.methods.response.*;
import org.web3j.utils.Numeric;

class DeveloperOrdersTest {
    static final Credentials EXTERNAL=Credentials.create("0x"+"4".repeat(64));
    static final String WALLET=EXTERNAL.getAddress();
    final ObjectMapper json=new ObjectMapper().findAndRegisterModules();
    MockMvc api;JdbcClient db;Store originalStore;DeveloperStore developer;DeveloperOrderStore rows;DeveloperOrders service;
    Chain chain,recipient,solver;Web3j rpc;Orders original;IntentSigner signer;Dexes dexes;
    AtomicBoolean used=new AtomicBoolean(),triggered=new AtomicBoolean();AtomicReference<BigInteger> allowance=new AtomicReference<>(BigInteger.ZERO);
    List<EthLog.LogObject> fills=new ArrayList<>();Map<String,TransactionReceipt> receipts=new HashMap<>();long transaction=0;
    String policy;
    @BeforeEach void setup() throws Exception {
        var source=new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(source);
        db=JdbcClient.create(source);var manager=new DataSourceTransactionManager(source);originalStore=new Store(db);developer=new DeveloperStore(db,json,manager);rows=new DeveloperOrderStore(db,developer,originalStore,manager);
        chain=mock(Chain.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));recipient=mock(Chain.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));solver=mock(Chain.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        rpc=mock(Web3j.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));when(chain.web3j()).thenReturn(rpc);when(chain.wallet()).thenReturn(ANVIL0);when(recipient.wallet()).thenReturn(WALLET);when(chain.as(argThat(a->a!=null&&a.equalsIgnoreCase(WALLET)))).thenReturn(recipient);
        when(chain.forkBlock()).thenReturn(123L);when(chain.time()).thenAnswer(c->DeveloperStore.now());when(chain.blockNumber()).thenReturn(100L);
        when(chain.code(anyString())).thenReturn("0x01");when(chain.code(argThat(a->a!=null&&a.equalsIgnoreCase(WALLET)))).thenReturn("0x");
        var id=new EthChainId();id.setResult("0x7a69");when(rpc.ethChainId()).thenAnswer(c->request(id));
        when(rpc.ethGetLogs(any())).thenAnswer(c->{var logs=new EthLog();logs.setResult(new ArrayList<>(fills));return request(logs);});
        when(chain.receipt(anyString())).thenAnswer(c->Optional.ofNullable(receipts.get(c.getArgument(0))));
        when(chain.call(anyString(),any())).thenAnswer(c->{Function f=c.getArgument(1);return switch(f.getName()) {
            case "token0"->Optional.of(List.of(new Address(WBNB)));case "token1"->Optional.of(List.of(new Address(USDT)));
            case "liquidity"->Optional.of(List.of(new Uint128(ONE)));
            case "twapPrice"->Optional.of(List.of(new Uint256(ONE.multiply(BigInteger.valueOf(500)))));
            case "triggered"->Optional.of(List.of(new Bool(triggered.get()),new Uint256(ONE.multiply(BigInteger.valueOf(triggered.get()?501:500)))));
            case "balanceOf"->Optional.of(List.of(new Uint256(ONE.multiply(BigInteger.valueOf(100)))));
            case "allowance"->Optional.of(List.of(new Uint256(allowance.get())));
            case "nonceBitmap"->Optional.of(List.of(new Uint256(used.get()?BigInteger.ONE.shiftLeft(256).subtract(BigInteger.ONE):BigInteger.ZERO)));
            default->Optional.empty();};});
        signer=new IntentSigner(31337,Credentials.create(ANVIL0_KEY));var engine=new PolicyEngine(props());original=new Orders(props(),chain,signer,engine,originalStore);
        dexes=mock(Dexes.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));var route=new Dexes.Route(props().dexes().get(1),0);when(dexes.routes()).thenReturn(List.of(route));
        when(dexes.quote(any(),anyString(),anyString(),any())).thenAnswer(c->c.<BigInteger>getArgument(3).multiply(BigInteger.valueOf(501)));
        var existingSolver=mock(OrderSolver.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));when(existingSolver.settlementChain()).thenReturn(solver);
        var wallet=new WalletService(props(),chain,dexes,signer,engine,originalStore);wallet.developerStore(developer);
        service=new DeveloperOrders(rows,developer,original,wallet,props(),chain,existingSolver,engine,dexes,signer,mock(UsdValuation.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS)),true);
        var controller=new DeveloperController(developer,engine,props(),wallet,signer,chain,"https://demo.mandate.fund");
        var keys=json.writeValueAsString(List.of(new DeveloperApiFilter.ApiKey(DeveloperStore.hash("alpha"),"tenant_a",DeveloperApiFilter.APPLICATION_SCOPES),new DeveloperApiFilter.ApiKey(DeveloperStore.hash("beta"),"tenant_b",DeveloperApiFilter.APPLICATION_SCOPES),new DeveloperApiFilter.ApiKey(DeveloperStore.hash("read"),"tenant_a",Set.of("orders:read"))));
        api=MockMvcBuilders.standaloneSetup(controller,new DeveloperOrderController(service,developer,controller)).addFilter(new DeveloperApiFilter(developer,json,keys,"")).build();
        policy=developer.createPolicy("tenant_a",new WalletProperties.Policy(100,Map.of("WBNB",new java.math.BigDecimal("1")),"best")).id();
        when(recipient.send(anyString(),anyString())).thenAnswer(c->{String to=c.getArgument(0),data=c.getArgument(1);
            if(to.equalsIgnoreCase(WBNB)) allowance.set(Numeric.toBigInt(data.substring(74)));
            else if(to.equalsIgnoreCase(IntentSigner.PERMIT2)) used.set(true);
            return mined(WALLET,to,data,List.of());
        });
        when(solver.send(anyString(),anyString())).thenAnswer(c->{
            var row=rows.open().isEmpty()?db.sql("SELECT o.id FROM orders o WHERE status='EXECUTING' AND execution_context='developer'").query(Long.class).single():rows.open().getFirst().id();
            var owned=rows.get("tenant_a",row);var log=new EthLog.LogObject();log.setAddress(owned.settlement());log.setTopics(List.of(Orders.FILLED_TOPIC,Numeric.toHexStringWithPrefixZeroPadded(Numeric.toBigInt(WALLET),64),Numeric.toHexStringWithPrefixZeroPadded(owned.order().nonce(),64),Numeric.toHexStringWithPrefixZeroPadded(Numeric.toBigInt(ANVIL0),64)));log.setData("0x"+Numeric.toHexStringNoPrefixZeroPadded(owned.order().amountIn(),64)+Numeric.toHexStringNoPrefixZeroPadded(owned.order().amountIn().multiply(BigInteger.valueOf(501)),64));
            var receipt=mined(ANVIL0,owned.settlement(),c.getArgument(1),List.of(log));log.setBlockHash(receipt.getBlockHash());log.setTransactionHash(receipt.getTransactionHash());fills.add(log);used.set(true);return receipt;
        });
    }
    @SuppressWarnings({"rawtypes","unchecked"}) <T extends Response<?>> Request<?,T> request(T value) throws Exception {Request request=mock(Request.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));when(request.send()).thenReturn(value);return request;}
    TransactionReceipt mined(String from,String to,String data,List<? extends org.web3j.protocol.core.methods.response.Log> logs) {
        String hash="0x"+String.format("%064x",++transaction);var r=new TransactionReceipt();r.setTransactionHash(hash);r.setBlockHash("0x"+"a".repeat(64));r.setBlockNumber("0x64");r.setGasUsed("0x5208");r.setFrom(from);r.setTo(to);r.setStatus("0x1");r.setLogs(new ArrayList<>(logs));receipts.put(hash,r);Chain.observedSubmission(hash,from,to,data.substring(0,10));Chain.observedReceipt(r);return r;
    }
    MockHttpServletRequestBuilder postJson(String path,String body,String token,String key) {var request=post(path).contentType("application/json").content(body).header("Authorization","Bearer "+token);if(key!=null)request.header("Idempotency-Key",key);return request;}
    JsonNode response(MockHttpServletRequestBuilder request,int status) throws Exception {return json.readTree(api.perform(request).andExpect(status().is(status)).andReturn().getResponse().getContentAsString());}
    long draft() throws Exception {
        var body=Map.of("policyId",policy,"wallet",WALLET,"expiresInSeconds",3600,"order",Map.of("orderType","LIMIT","tokenIn","WBNB","tokenOut","USDT","amount","1","priceToken","WBNB","direction","rises","triggerPrice","501","slippageBps",100));
        return Long.parseLong(response(postJson("/v1/orders",json.writeValueAsString(body),"alpha",UUID.randomUUID().toString()),200).get("id").asText());
    }
    String authorize(long id) throws Exception {
        var row=rows.get("tenant_a",id);var client=new IntentSigner(31337,EXTERNAL);String signature=client.signOrder(row.order(),row.settlement());
        response(postJson("/v1/orders/"+id+"/authorize",json.writeValueAsString(Map.of("signature",signature)),"alpha",UUID.randomUUID().toString()),200);return signature;
    }
    JsonNode activate(long id) throws Exception {return response(postJson("/v1/orders/"+id+"/activate","{}","alpha",UUID.randomUUID().toString()),200);}
    @Test void tenantAndScopesAreIndependentAndSignaturesRemainPrivate() throws Exception {
        long id=draft();response(get("/v1/orders/"+id).header("Authorization","Bearer beta"),404);
        response(postJson("/v1/orders/"+id+"/authorize","{}","read","read-only-order"),403);
        assertThat(originalStore.order(id)).isEmpty();assertThat(originalStore.orders(20)).isEmpty();
        var prepared=response(postJson("/v1/orders/"+id+"/authorize","{}","alpha","prepare-order"),200);
        assertThat(prepared.at("/typedData/domain/name").asText()).isEqualTo("Permit2");assertThat(prepared.at("/typedData/message/spender").asText()).isEqualTo(original.settlement());
        String signature=authorize(id);var record=response(get("/v1/orders/"+id).header("Authorization","Bearer alpha"),200);assertThat(record.toString()).doesNotContain(signature);
        response(postJson("/v1/orders/"+id+"/activate","{}","beta","foreign-activation"),404);verify(recipient,never()).send(anyString(),anyString());
    }
    @Test void malformedFinancialFieldsNeverCreateOrActivateAnOrder() throws Exception {
        var order=Map.of("orderType","LIMIT","tokenIn","WBNB","tokenOut","USDT","amount","1","priceToken","WBNB","direction","rises","triggerPrice","501","slippageBps",100);
        var valid=json.valueToTree(Map.of("policyId",policy,"wallet",WALLET,"order",order));
        for(String field:List.of("allowImmediateTrigger","expiresInSeconds")) {
            var body=((com.fasterxml.jackson.databind.node.ObjectNode)valid).deepCopy();body.put(field,"true");
            response(postJson("/v1/orders",body.toString(),"alpha",UUID.randomUUID().toString()),400);
        }
        var body=((com.fasterxml.jackson.databind.node.ObjectNode)valid).deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode)body.get("order")).put("amount",1);
        response(postJson("/v1/orders",body.toString(),"alpha",UUID.randomUUID().toString()),400);
        assertThat(rows.list("tenant_a",0,10)).isEmpty();
        long id=draft();authorize(id);
        response(postJson("/v1/orders/"+id+"/activate","{\"signature\":\"unexpected\"}","alpha",UUID.randomUUID().toString()),400);
        verify(recipient,never()).send(anyString(),anyString());
    }
    @Test void activationReservesOnceAndTheExistingContractSolverCommitsTheExactInput() throws Exception {
        long id=draft();String signature=authorize(id);var open=activate(id);assertThat(open.get("status").asText()).isEqualTo("OPEN");assertThat(allowance.get()).isEqualTo(ONE);
        assertThat(open.at("/spendingAdmission/state").asText()).isEqualTo("HELD");triggered.set(true);service.tick();
        var filled=response(get("/v1/orders/"+id).header("Authorization","Bearer alpha"),200);assertThat(filled.get("status").asText()).isEqualTo("FILLED");assertThat(filled.at("/spendingAdmission/state").asText()).isEqualTo("COMMITTED");assertThat(filled.toString()).doesNotContain(signature);
        assertThat(developer.spendingView("tenant_a",policy).get("committed")).isEqualTo(Map.of("WBNB",ONE.toString()));service.tick();verify(solver,times(1)).send(anyString(),anyString());
    }
    @Test void activeCancellationRequiresAFreshWalletProofAndReleasesOnlyAfterNonceInvalidation() throws Exception {
        long id=draft();authorize(id);activate(id);
        var prepared=response(postJson("/v1/orders/"+id+"/cancel","{}","alpha","prepare-cancel"),200);
        byte[] digest=new StructuredDataEncoder(json.writeValueAsString(prepared.get("typedData"))).hashStructuredData();var sig=Sign.signMessage(digest,EXTERNAL.getEcKeyPair(),false);
        String signature=Numeric.toHexString(concat(sig.getR(),sig.getS(),sig.getV()));String body=json.writeValueAsString(Map.of("challengeId",prepared.get("challengeId").asText(),"signature",signature));
        response(postJson("/v1/orders/"+id+"/cancel",body,"beta","foreign-cancel"),404);
        var cancelled=response(postJson("/v1/orders/"+id+"/cancel",body,"alpha","signed-cancel"),200);
        assertThat(cancelled.get("status").asText()).isEqualTo("CANCELLED");assertThat(cancelled.at("/spendingAdmission/state").asText()).isEqualTo("RELEASED");assertThat(used.get()).isTrue();assertThat(allowance.get()).isZero();
        response(postJson("/v1/orders/"+id+"/cancel",body,"alpha","replay-cancel"),409);assertThat(cancelled.toString()).doesNotContain(signature);
    }
    @Test void aTimedOutApprovalIsUnknownAndCannotBeAutomaticallyReactivated() throws Exception {
        long id=draft();authorize(id);doThrow(new java.io.IOException("timeout")).when(recipient).send(anyString(),anyString());
        var result=activate(id);assertThat(result.get("status").asText()).isEqualTo("UNKNOWN");assertThat(result.at("/spendingAdmission/state").asText()).isEqualTo("HELD");
        response(postJson("/v1/orders/"+id+"/activate","{}","alpha","retry-activation"),409);service.tick();verify(solver,never()).send(anyString(),anyString());verify(recipient,times(1)).send(anyString(),anyString());
    }
    @Test void anUnactivatedDraftCanExpireWithoutAnyWalletMutation() throws Exception {
        long id=draft();db.sql("UPDATE orders SET deadline=? WHERE id=?").params(DeveloperStore.now()-1,id).update();
        allowance.set(ONE);service.tick();assertThat(rows.get("tenant_a",id).status()).isEqualTo("EXPIRED");
        verify(recipient,never()).send(anyString(),anyString());assertThat(allowance.get()).isEqualTo(ONE);
    }
    @Test void activatedExpiryWaitsForBlockTimeAndKeepsOldForkReservations() throws Exception {
        long id=draft();authorize(id);activate(id);long deadline=DeveloperStore.now()-1;
        db.sql("UPDATE orders SET deadline=? WHERE id=?").params(deadline,id).update();
        when(chain.time()).thenReturn(deadline);service.tick();
        assertThat(rows.get("tenant_a",id).status()).isEqualTo("OPEN");
        assertThat(developer.reservation("tenant_a","order:"+id).get("state")).isEqualTo("HELD");
        when(chain.time()).thenReturn(deadline+1);service.tick();
        assertThat(rows.get("tenant_a",id).status()).isEqualTo("EXPIRED");
        assertThat(developer.reservation("tenant_a","order:"+id).get("state")).isEqualTo("RELEASED");
        assertThat(allowance.get()).isZero();
        long reset=draft();authorize(reset);activate(reset);
        db.sql("UPDATE orders SET deadline=? WHERE id=?").params(deadline,reset).update();
        when(chain.forkBlock()).thenReturn(124L);service.tick();
        assertThat(rows.get("tenant_a",reset).status()).isEqualTo("RESET");
        assertThat(developer.reservation("tenant_a","order:"+reset).get("state")).isEqualTo("HELD");
        verify(solver,never()).send(anyString(),anyString());
    }
    @Test void aChangedPolicyBlocksActivationAndARevokedActivePolicyKeepsItsHoldForCancellation() throws Exception {
        long id=draft();authorize(id);
        var p=developer.policy("tenant_a",policy);developer.updatePolicy("tenant_a",policy,1,p.configuration(),false);
        response(postJson("/v1/orders/"+id+"/activate","{}","alpha","stale-order-activation"),409);
        verify(recipient,never()).send(anyString(),anyString());
        long active=draft();authorize(active);activate(active);developer.updatePolicy("tenant_a",policy,2,p.configuration(),true);triggered.set(true);service.tick();
        var suspended=rows.get("tenant_a",active);assertThat(suspended.status()).isEqualTo("OPEN");assertThat(suspended.resource().reasons()).contains("suspended");
        assertThat(developer.reservation("tenant_a","order:"+active).get("state")).isEqualTo("HELD");
        response(postJson("/v1/orders/"+active+"/cancel","{}","alpha","revoked-order-cancel"),200);verify(solver,never()).send(anyString(),anyString());
    }
    @Test void signaturesCannotBeReusedForAnotherOwnedOrderAndReadScopesCannotActivate() throws Exception {
        long first=draft(),second=draft();String signature=authorize(first);
        response(postJson("/v1/orders/"+second+"/authorize",json.writeValueAsString(Map.of("signature",signature)),"alpha","wrong-order-witness"),403);
        response(postJson("/v1/orders/"+first+"/activate","{}","read","read-only-activation"),403);
        assertThat(rows.get("tenant_a",second).status()).isEqualTo("DRAFT");verify(recipient,never()).send(anyString(),anyString());
    }
    @Test void anUnconfirmedFillRetainsItsHashAndBudgetAndIsNeverAutomaticallyRetried() throws Exception {
        long id=draft();authorize(id);activate(id);triggered.set(true);
        doAnswer(c->{Chain.observedSubmission("0x"+"e".repeat(64),ANVIL0,original.settlement(),"0x12345678");throw new java.io.IOException("receipt timeout");}).when(solver).send(anyString(),anyString());
        service.tick();var unknown=response(get("/v1/orders/"+id).header("Authorization","Bearer alpha"),200);
        assertThat(unknown.get("status").asText()).isEqualTo("UNKNOWN");assertThat(unknown.at("/spendingAdmission/state").asText()).isEqualTo("HELD");
        assertThat(unknown.at("/chainEvidence/fill/transactions/0/transactionHash").asText()).isEqualTo("0x"+"e".repeat(64));
        service.tick();verify(solver,times(1)).send(anyString(),anyString());
    }
    @Test void aMissingReservationAndAForkResetCannotLeadToAnUnadmittedFill() throws Exception {
        long id=draft();authorize(id);activate(id);triggered.set(true);db.sql("DELETE FROM developer_spending WHERE intent_id=?").param("order:"+id).update();
        service.tick();assertThat(rows.get("tenant_a",id).status()).isEqualTo("OPEN");verify(solver,never()).send(anyString(),anyString());
        when(chain.forkBlock()).thenReturn(124L);service.tick();assertThat(rows.get("tenant_a",id).status()).isEqualTo("RESET");assertThat(rows.get("tenant_a",id).resource().signature()).isNull();verify(solver,never()).send(anyString(),anyString());
    }
    static byte[] concat(byte[]...arrays) {var out=new java.io.ByteArrayOutputStream();for(var a:arrays)out.writeBytes(a);return out.toByteArray();}
}
