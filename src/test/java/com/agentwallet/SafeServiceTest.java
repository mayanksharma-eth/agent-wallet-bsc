package com.agentwallet;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.web3j.crypto.Hash;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.Request;
import org.web3j.protocol.core.Response;
import org.web3j.protocol.core.methods.response.*;

class SafeServiceTest {
    DeveloperApiTest base;SafeIntentStore rows;SafeContracts contracts;SafeService service;Web3j rpc;String id;
    final String HASH="0x"+"a".repeat(64),TX="0x"+"b".repeat(64),CHECKPOINT="0x"+"c".repeat(40);
    @BeforeEach void setup() throws Exception {
        base=new DeveloperApiTest();base.setup();id=base.draft(base.policy());
        base.db.sql("UPDATE developer_intents SET wallet_kind='safe' WHERE id=?").param(id).update();
        var identity=new SafeContracts.Identity(DeveloperApiTest.VISITOR,TestProps.WBNB,"1.4.1",List.of(TestProps.ANVIL0),1,"0");
        var tx=new SafeContracts.SafeTx(TestProps.WBNB,"0","0x",1,"0","0","0",SafeContracts.ZERO,SafeContracts.ZERO,"0");
        var envelope=new SafeIntentStore.Envelope(identity,tx,List.of(),List.of(),CHECKPOINT,"1");
        base.db.sql("INSERT INTO developer_safe_intents(intent_id,tenant,envelope,safe_tx_hash,created_block) VALUES(?,?,?,?,?)").params(id,"tenant_a",base.store.encode(envelope),HASH,10).update();
        rows=new SafeIntentStore(base.db,base.store,base.manager);contracts=mock(SafeContracts.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));
        rpc=mock(Web3j.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));when(base.chain.web3j()).thenReturn(rpc);when(base.chain.blockNumber()).thenReturn(100L);
        when(contracts.identity(anyString())).thenReturn(identity);when(contracts.hash(anyString(),any())).thenReturn(HASH);when(contracts.checkpoint()).thenReturn(CHECKPOINT);
        var canonical=new DeveloperReconciliation(base.store,base.db,base.chain,TestProps.props(),new DeveloperCoordination(base.manager.getDataSource()),true,1);
        service=new SafeService(base.store,rows,contracts,base.wallet,TestProps.props(),base.chain,base.db,mock(UsdValuation.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS)),canonical,true);
    }
    @SuppressWarnings({"rawtypes","unchecked"}) Request request(Response response) throws Exception {Request request=mock(Request.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));when(request.send()).thenReturn(response);return request;}
    void unresolved() {
        var row=base.store.intent("tenant_a",id);base.store.authorize(row,"0x"+"dd".repeat(130));base.store.start(base.store.intent("tenant_a",id));
        base.store.safeFinish(row,"UNKNOWN",Map.of("message","uncertain"));
    }
    @Test void safeRowsCannotUseTheEoaExecutionBindingAndSignaturesNeverAppearInViews() throws Exception {
        var row=base.store.intent("tenant_a",id);String proof="0x"+"dd".repeat(130);base.store.authorize(row,proof);
        assertThatThrownBy(()->base.store.normalIntent(row)).isInstanceOf(DeveloperApiException.class);
        assertThat(base.wallet.execute(row.draft().intent(),proof,row.wallet()).status()).isEqualTo("BLOCKED");
        verify(base.visitor,never()).send(anyString(),anyString());
        assertThat(base.store.encode(service.get("tenant_a",id))).doesNotContain(proof);
        assertThatThrownBy(()->service.get("tenant_b",id)).isInstanceOf(DeveloperApiException.class);
    }
    @Test void thresholdCheckMustPassBeforeAuthorizationIsStored() {
        when(contracts.signatures(anyString(),any(),anyString())).thenReturn(false);
        assertThatThrownBy(()->service.authorization("tenant_a",id,"0x00")).isInstanceOfSatisfying(DeveloperApiException.class,e->assertThat(e.code).isEqualTo("SAFE_SIGNATURES_REQUIRED"));
        assertThat(base.store.intent("tenant_a",id).status()).isEqualTo("DRAFT");
        when(contracts.signatures(anyString(),any(),anyString())).thenReturn(true);String aggregate="0x"+"aa".repeat(130);
        service.authorization("tenant_a",id,aggregate);assertThat(base.store.intent("tenant_a",id).signature()).isEqualTo(aggregate);
    }
    @Test void anObservedOriginalEventWithMissingReceiptCannotFallThroughToRefund() throws Exception {
        unresolved();var event=new EthLog.LogObject();event.setAddress(DeveloperApiTest.VISITOR);event.setTopics(List.of(Hash.sha3String("ExecutionSuccess(bytes32,uint256)"),HASH));event.setTransactionHash(TX);
        var logs=new EthLog();logs.setResult(List.of(event));when(rpc.ethGetLogs(any())).thenAnswer(c->request(logs));when(base.chain.receipt(TX)).thenReturn(Optional.empty());
        when(contracts.invalidatedAt(anyString(),any(),anyLong())).thenReturn(true);
        service.reconcile("tenant_a",id);
        assertThat(base.store.intent("tenant_a",id).status()).isEqualTo("UNKNOWN");assertThat(base.store.admission(base.store.intent("tenant_a",id)).get("state")).isEqualTo("HELD");
        verify(contracts,never()).invalidatedAt(anyString(),any(),anyLong());verify(contracts,never()).relayer();
    }
    @Test void cancellationAdmissionIsAtomicAndPermanentWithoutExposingItsSignature() {
        unresolved();var row=rows.get("tenant_a",id);String proof="0x"+"ab".repeat(130);rows.cancellation(row,proof);
        assertThat(rows.get("tenant_a",id).cancellationStarted()).isTrue();assertThat(base.store.intent("tenant_a",id).signature()).isNull();
        assertThatThrownBy(()->rows.cancellation(row,proof)).isInstanceOf(DeveloperApiException.class);
        assertThatThrownBy(()->service.execute("tenant_a",id)).isInstanceOf(DeveloperApiException.class);assertThat(base.store.encode(service.get("tenant_a",id))).doesNotContain(proof);
        assertThat(base.store.admission(base.store.intent("tenant_a",id)).get("state")).isEqualTo("HELD");
    }
    @Test void confirmedRevocationReleasesTheHoldAndPreservesTheOriginalUncertainJournal() throws Exception {
        unresolved();var journal=new ExecutionEvidence(31337);journal.submitted(TX,TestProps.ANVIL0,DeveloperApiTest.VISITOR,"0x6a761202");
        base.db.sql("UPDATE developer_intents SET execution=? WHERE id=?").params(base.store.encode(Map.of("chainEvidence",journal.snapshot())),id).update();
        var logs=new EthLog();logs.setResult(List.of());when(rpc.ethGetLogs(any())).thenAnswer(c->request(logs));
        when(contracts.invalidatedAt(anyString(),any(),anyLong())).thenReturn(true);
        var block=new EthBlock.Block();block.setHash("0x"+"e".repeat(64));block.setTimestamp("0x"+Long.toHexString(DeveloperStore.now()));var response=new EthBlock();response.setResult(block);
        when(rpc.ethGetBlockByNumber(any(),eq(false))).thenAnswer(c->request(response));
        var result=service.reconcile("tenant_a",id);assertThat(result.get("status")).isEqualTo("CANCELLED");
        assertThat(base.store.admission(base.store.intent("tenant_a",id)).get("state")).isEqualTo("RELEASED");
        assertThat(base.store.intent("tenant_a",id).execution()).contains(TX,"pending_or_unavailable","resolutionEvidence");verify(contracts,never()).relayer();
    }
}
