package com.agentwallet;

import static com.agentwallet.TestProps.*;
import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.web3j.crypto.Credentials;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.methods.response.TransactionReceipt;
import org.web3j.protocol.http.HttpService;

class ExecutionEvidenceTest {
    private static final String HASH = "0x" + "a".repeat(64);
    private static final String BLOCK = "0x" + "b".repeat(64);

    private static TransactionReceipt receipt(String hash, String status, String gas) {
        var receipt = new TransactionReceipt();
        receipt.setTransactionHash(hash); receipt.setBlockHash(BLOCK); receipt.setStatus(status);
        receipt.setBlockNumber("0x10"); receipt.setGasUsed(gas); receipt.setFrom(ANVIL0); receipt.setTo(WBNB);
        return receipt;
    }

    @Test void minedReceiptsPreserveApprovalAndExecutionGasWithoutCountingDuplicates() {
        var evidence = new ExecutionEvidence(31337);
        String approval = "0x" + "c".repeat(64);
        evidence.submitted(approval, ANVIL0, WBNB, "0x095ea7b3");
        evidence.mined(receipt(approval, "0x1", "0x64"));
        evidence.submitted(HASH, ANVIL0, WBNB, "0xd0e30db0");
        evidence.mined(receipt(HASH, "0x0", "0x5208"));
        evidence.mined(receipt(HASH, "0x0", "0x5208"));
        var snapshot = evidence.snapshot();
        assertThat(snapshot.source()).isEqualTo("rpc");
        assertThat(snapshot.coverage()).isEqualTo("observed_transactions");
        assertThat(snapshot.completeness()).isEqualTo("complete");
        assertThat(snapshot.gasUsed()).isEqualTo("21100");
        assertThat(snapshot.transactions()).extracting(ExecutionEvidence.Transaction::operation)
                .containsExactly("approval", "execution");
        assertThat(snapshot.transactions().get(1).status()).isEqualTo("reverted");
    }

    @Test void pendingAndMalformedReceiptsNeverInventAGasTotalOrASuccess() {
        var evidence = new ExecutionEvidence(31337);
        assertThat(evidence.snapshot().completeness()).isEqualTo("unavailable");
        assertThat(evidence.snapshot().gasUsed()).isNull();
        evidence.submitted(HASH, ANVIL0, WBNB, "0xd0e30db0");
        var malformed = receipt(HASH, "0x1", null);
        assertThatCode(() -> evidence.mined(malformed)).doesNotThrowAnyException();
        assertThat(evidence.snapshot().completeness()).isEqualTo("partial");
        assertThat(evidence.snapshot().gasUsed()).isNull();
        assertThat(evidence.snapshot().transactions().getFirst().status()).isEqualTo("pending_or_unavailable");
        evidence.mined(receipt(HASH, "0x1", "0x5208"));
        assertThat(evidence.snapshot().gasUsed()).isEqualTo("21000");
        assertThat(evidence.snapshot().transactions().getFirst().blockHash()).isEqualTo(BLOCK);
    }

    @Test void observersAreScopedToOneThreadAndRestoreNestedScopes() throws Exception {
        var outer = new ExecutionEvidence(31337);
        var inner = new ExecutionEvidence(31337);
        Chain.observeTransactions(outer, () -> {
            Chain.observeTransactions(inner, () -> { Chain.observedSubmission(HASH,ANVIL0,WBNB,"0x"); return null; });
            try (var executor = java.util.concurrent.Executors.newSingleThreadExecutor()) {
                executor.submit(() -> Chain.observedSubmission("0x"+"d".repeat(64),ANVIL0,WBNB,"0x")).get();
            } catch (Exception e) { throw new RuntimeException(e); }
            Chain.observedSubmission("0x"+"c".repeat(64),ANVIL0,WBNB,"0x");
            return null;
        });
        Chain.observedSubmission("0x"+"e".repeat(64),ANVIL0,WBNB,"0x");
        assertThat(inner.snapshot().transactions()).hasSize(1);
        assertThat(outer.snapshot().transactions()).hasSize(1);
        assertThat(outer.snapshot().transactions().getFirst().transactionHash()).isEqualTo("0x"+"c".repeat(64));
    }

    @Test void actualSendCapturesRpcEvidenceAndAnObserverFailureDoesNotInterruptSettlement() throws Exception {
        var json = new ObjectMapper();
        var status = new AtomicReference<>("0x1");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/", exchange -> {
            var request = json.readTree(exchange.getRequestBody());
            Object result = switch(request.get("method").asText()) {
                case "eth_call" -> "0x";
                case "eth_estimateGas" -> "0x5208";
                case "eth_gasPrice" -> "0x1";
                case "eth_getTransactionCount" -> "0x0";
                case "eth_sendRawTransaction" -> HASH;
                case "eth_getTransactionReceipt" -> Map.of("transactionHash",HASH,"blockHash",BLOCK,
                        "blockNumber","0x10","gasUsed","0x5208","status",status.get(),"from",ANVIL0,"to",WBNB,"logs",List.of());
                default -> throw new AssertionError(request.get("method").asText());
            };
            byte[] body = json.writeValueAsString(Map.of("jsonrpc","2.0","id",request.get("id").asLong(),"result",result)).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(200,body.length);
            exchange.getResponseBody().write(body); exchange.close();
        });
        server.start();
        var web3j = Web3j.build(new HttpService("http://127.0.0.1:"+server.getAddress().getPort()));
        try {
            var chain = new Chain(web3j,Credentials.create(ANVIL0_KEY),31337,web3j);
            var evidence = new ExecutionEvidence(31337);
            Chain.observeTransactions(evidence, () -> send(chain));
            assertThat(evidence.snapshot().gasUsed()).isEqualTo("21000");
            assertThat(evidence.snapshot().transactions().getFirst().operation()).isEqualTo("execution");
            var broken = new Chain.TransactionObserver() {
                public void submitted(String hash,String from,String to,String selector) { throw new IllegalStateException("observer failed"); }
                public void mined(TransactionReceipt receipt) { throw new IllegalStateException("observer failed"); }
            };
            assertThat(Chain.observeTransactions(broken, () -> send(chain)).isStatusOK()).isTrue();
            status.set("0x0");
            var reverted = new ExecutionEvidence(31337);
            assertThatThrownBy(() -> Chain.observeTransactions(reverted, () -> send(chain))).hasCauseInstanceOf(org.web3j.protocol.exceptions.TransactionException.class);
            assertThat(reverted.snapshot().transactions().getFirst().status()).isEqualTo("reverted");
            assertThat(reverted.snapshot().gasUsed()).isEqualTo("21000");
        } finally { web3j.shutdown(); server.stop(0); }
    }

    private static TransactionReceipt send(Chain chain) {
        try { return chain.send(WBNB,"0xd0e30db0"); }
        catch (Exception e) { throw new RuntimeException(e); }
    }
}
