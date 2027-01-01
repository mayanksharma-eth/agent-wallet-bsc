package com.agentwallet;

import java.math.BigInteger;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import org.web3j.protocol.core.methods.response.TransactionReceipt;

/** Historical observations from the configured RPC, not independently verified blockchain proofs. */
final class ExecutionEvidence implements Chain.TransactionObserver {
    record Transaction(String transactionHash, String from, String to, String operation,
                       String status, String blockHash, String blockNumber, String gasUsed) {}
    record Snapshot(String source, long chainId, String observedAt, String coverage,
                    String completeness, String gasUsed, List<Transaction> transactions) {}

    private final long chainId;
    private final Map<String, Transaction> transactions = new LinkedHashMap<>();
    private final Consumer<Snapshot> journal;

    ExecutionEvidence(long chainId) { this(chainId, snapshot -> {}); }
    ExecutionEvidence(long chainId, Consumer<Snapshot> journal) {
        this.chainId = chainId;
        this.journal = journal;
    }

    ExecutionEvidence(long chainId,Consumer<Snapshot> journal,Snapshot previous) {
        this(chainId,journal);
        if(previous!=null) {
            if(previous.chainId()!=chainId || !"rpc".equals(previous.source())) throw new IllegalArgumentException("Evidence belongs to a different source or chain.");
            for(var value:previous.transactions()) {
                if(!hash(value.transactionHash())) throw new IllegalArgumentException("Invalid historical transaction hash.");
                transactions.put(value.transactionHash().toLowerCase(Locale.ROOT),value);
            }
        }
    }
    static ExecutionEvidence refresh(Snapshot previous) {
        if(previous==null)return new ExecutionEvidence(31337);
        var pending=previous.transactions().stream().map(t->new Transaction(t.transactionHash(),t.from(),t.to(),t.operation(),"pending_or_unavailable",null,null,null)).toList();
        return new ExecutionEvidence(previous.chainId(),snapshot->{},new Snapshot("rpc",previous.chainId(),previous.observedAt(),"observed_transactions","partial",null,pending));
    }

    @Override public void submitted(String hash, String from, String to, String selector) {
        if (!hash(hash)) return;
        String key = hash.toLowerCase(Locale.ROOT);
        String operation = "0x095ea7b3".equalsIgnoreCase(selector) ? "approval" : "execution";
        transactions.putIfAbsent(key, new Transaction(key, address(from), address(to), operation,
                "pending_or_unavailable", null, null, null));
        journal.accept(snapshot());
    }

    @Override public void mined(TransactionReceipt receipt) {
        if (receipt == null || !hash(receipt.getTransactionHash())) return;
        String key = receipt.getTransactionHash().toLowerCase(Locale.ROOT);
        Transaction previous = transactions.get(key);
        if (previous == null) {
            previous = new Transaction(key, address(receipt.getFrom()), address(receipt.getTo()),
                    "unknown", "pending_or_unavailable", null, null, null);
            transactions.put(key, previous);
        }
        if (!hash(receipt.getBlockHash()) || !("0x1".equals(receipt.getStatus()) || "0x0".equals(receipt.getStatus()))) return;
        String block, gas;
        try {
            block = quantity(receipt.getBlockNumber());
            gas = quantity(receipt.getGasUsed());
        } catch (RuntimeException incompleteReceipt) { return; }
        if (block == null || gas == null) return;
        transactions.put(key, new Transaction(key,
                address(receipt.getFrom()) == null ? previous.from() : receipt.getFrom(),
                address(receipt.getTo()) == null ? previous.to() : receipt.getTo(), previous.operation(),
                receipt.isStatusOK() ? "success" : "reverted", receipt.getBlockHash(), block, gas));
        journal.accept(snapshot());
    }

    Snapshot snapshot() {
        List<Transaction> observed = List.copyOf(transactions.values());
        boolean complete = !observed.isEmpty()
                && observed.stream().noneMatch(t -> "pending_or_unavailable".equals(t.status()));
        String gas = complete ? observed.stream().map(Transaction::gasUsed).map(BigInteger::new)
                .reduce(BigInteger.ZERO, BigInteger::add).toString() : null;
        return new Snapshot("rpc", chainId, Instant.now().toString(), "observed_transactions",
                observed.isEmpty() ? "unavailable" : complete ? "complete" : "partial", gas, observed);
    }

    private static boolean hash(String value) { return value != null && value.matches("0x[0-9a-fA-F]{64}"); }
    private static String address(String value) {
        return value != null && value.matches("0x[0-9a-fA-F]{40}") ? value : null;
    }
    private static String quantity(BigInteger value) {
        return value != null && value.signum() >= 0 && value.bitLength() <= 256 ? value.toString() : null;
    }
}
