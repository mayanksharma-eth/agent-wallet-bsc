package com.agentwallet;

import static com.agentwallet.TestProps.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.web3j.crypto.Hash;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.Request;
import org.web3j.protocol.core.Response;
import org.web3j.protocol.core.methods.response.*;
import org.web3j.utils.Numeric;

class DeveloperReconciliationTest {
    static final String TX="0x"+"d".repeat(64),BLOCK="0x"+"a".repeat(64);
    DeveloperApiTest base;DeveloperReconciliation service;Web3j rpc;DeveloperStore.IntentRow row;
    @BeforeEach void setup() throws Exception {
        base=new DeveloperApiTest();base.setup();String id=base.draft(base.policy());base.authorize(id);row=base.store.intent("tenant_a",id);base.store.start(row);
        var journal=new ExecutionEvidence(31337);journal.submitted(TX,DeveloperApiTest.VISITOR,WBNB,"0xd0e30db0");
        base.store.finish(row,"UNKNOWN",Map.of("recordType","application","chainId",31337,"settlementStatus","UNKNOWN","chainEvidence",journal.snapshot()));
        rpc=mock(Web3j.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));when(base.chain.web3j()).thenReturn(rpc);when(base.chain.blockNumber()).thenReturn(100L);
        var chainId=new EthChainId();chainId.setResult("0x7a69");when(rpc.ethChainId()).thenAnswer(c->request(chainId));
        var block=new EthBlock.Block();block.setHash(BLOCK);var blockResponse=new EthBlock();blockResponse.setResult(block);
        when(rpc.ethGetBlockByNumber(any(),eq(false))).thenAnswer(c->request(blockResponse));
        when(base.chain.receipt(TX)).thenReturn(Optional.of(receipt()));
        service=new DeveloperReconciliation(base.store,base.db,base.chain,props(),new DeveloperCoordination(base.manager.getDataSource()),true,2);
        clearInvocations(base.visitor);
    }
    @SuppressWarnings({"rawtypes","unchecked"}) <T extends Response<?>> Request<?,T> request(T response) throws Exception {
        Request request=mock(Request.class,withSettings().mockMaker(org.mockito.MockMakers.SUBCLASS));when(request.send()).thenReturn(response);return request;
    }
    TransactionReceipt receipt() {
        var receipt=new TransactionReceipt();receipt.setTransactionHash(TX);receipt.setBlockHash(BLOCK);receipt.setBlockNumber("0x63");receipt.setGasUsed("0x5208");receipt.setStatus("0x1");receipt.setFrom(DeveloperApiTest.VISITOR);receipt.setTo(WBNB);
        var log=new EthLog.LogObject();log.setAddress(WBNB);log.setTopics(List.of(Hash.sha3String("Deposit(address,uint256)"),Numeric.toHexStringWithPrefixZeroPadded(Numeric.toBigInt(DeveloperApiTest.VISITOR),64)));log.setData(Numeric.toHexStringWithPrefixZeroPadded(ONE,64));receipt.setLogs(List.of(log));return receipt;
    }
    void trade() {
        new Store(base.db).insert(new Store.Trade(null,java.time.Instant.now(),"FILLED","BNB","WBNB","1","WBNB.deposit","1","1","1",row.id(),TX,"",row.wallet()));
    }
    @Test void confirmedExactTradeResolvesWithoutAnySubmissionAndCommitsItsExistingHold() {
        trade();var response=service.inspect("tenant_a",row.id());assertThat(response.get("status")).isEqualTo("FILLED");
        assertThat(base.store.admission(row).get("state")).isEqualTo("COMMITTED");assertThat(response.get("transactionSubmission")).isEqualTo(false);
        assertThat(base.store.intent("tenant_a",row.id()).execution()).contains("reconciled");
        verifyNoInteractions(base.visitor);
    }
    @Test void missingReceiptReorgAndUnverifiedForkNeverReleaseOrResubmit() {
        trade();when(base.chain.receipt(TX)).thenReturn(Optional.empty());
        assertThat(((Map<?,?>)service.inspect("tenant_a",row.id()).get("reconciliation")).get("outcome")).isEqualTo("PENDING_RECEIPTS");
        when(base.chain.receipt(TX)).thenReturn(Optional.of(receipt()));when(base.chain.blockNumber()).thenReturn(99L);
        assertThat(((Map<?,?>)service.inspect("tenant_a",row.id()).get("reconciliation")).get("outcome")).isEqualTo("PENDING_RECEIPTS");
        when(base.chain.forkBlock()).thenReturn(124L);
        assertThat(((Map<?,?>)service.inspect("tenant_a",row.id()).get("reconciliation")).get("outcome")).isEqualTo("FORK_MISMATCH");
        assertThat(base.store.admission(row).get("state")).isEqualTo("HELD");assertThat(base.store.intent("tenant_a",row.id()).status()).isEqualTo("UNKNOWN");
        verifyNoInteractions(base.visitor);
    }
    @Test void incompleteApplicationJournalAndForeignTenantCannotInventSettlement() {
        assertThat(((Map<?,?>)service.inspect("tenant_a",row.id()).get("reconciliation")).get("outcome")).isEqualTo("REVIEW_REQUIRED");
        assertThatThrownBy(()->service.inspect("tenant_b",row.id())).isInstanceOf(DeveloperApiException.class);
        assertThat(base.store.admission(row).get("state")).isEqualTo("HELD");
    }
    @Test void anUnresolvedWalletBlocksAnotherAdmittedOperationBeforeItsCallback() {
        var entered=new AtomicBoolean();
        assertThatThrownBy(()->base.wallet.coordinated(row.wallet(),"new-operation",()->{entered.set(true);return null;}))
                .isInstanceOf(DeveloperApiException.class).hasMessageContaining("unresolved");assertThat(entered).isFalse();
    }
}
