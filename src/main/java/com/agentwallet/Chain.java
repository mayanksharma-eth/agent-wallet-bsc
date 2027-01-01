package com.agentwallet;

import static org.web3j.protocol.core.DefaultBlockParameterName.LATEST;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.FunctionReturnDecoder;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.Address;
import org.web3j.abi.datatypes.DynamicArray;
import org.web3j.abi.datatypes.DynamicBytes;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.Type;
import org.web3j.abi.datatypes.generated.Uint256;
import org.web3j.crypto.Credentials;
import org.web3j.crypto.Keys;
import org.web3j.crypto.RawTransaction;
import org.web3j.crypto.TransactionEncoder;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.DefaultBlockParameter;
import org.web3j.protocol.core.DefaultBlockParameterName;
import org.web3j.protocol.core.Request;
import org.web3j.protocol.core.Response;
import org.web3j.protocol.core.methods.request.Transaction;
import org.web3j.protocol.core.methods.response.EthCall;
import org.web3j.protocol.core.methods.response.EthEstimateGas;
import org.web3j.protocol.core.methods.response.EthSendTransaction;
import org.web3j.protocol.core.methods.response.TransactionReceipt;
import org.web3j.protocol.core.methods.response.VoidResponse;
import org.web3j.protocol.exceptions.TransactionException;
import org.web3j.protocol.http.HttpService;
import org.web3j.tx.response.PollingTransactionReceiptProcessor;
import org.web3j.utils.Numeric;

/**
 * web3j plumbing for one account: read calls, and simulate-then-send for writes. The wallet's is the Spring bean;
 * the order solver makes its own, with its own key and a send path through the settlement RPC.
 */
@Component
public class Chain {

    private static final Logger log = LoggerFactory.getLogger(Chain.class);
    private static final ThreadLocal<TransactionObserver> OBSERVER = new ThreadLocal<>();

    interface TransactionObserver {
        void submitted(String hash, String from, String to, String selector);
        void mined(TransactionReceipt receipt);
    }

    /** Captures only this execution's RPC evidence. Observing must never interrupt transaction handling. */
    static <T> T observeTransactions(TransactionObserver observer, Supplier<T> work) {
        TransactionObserver previous = OBSERVER.get();
        OBSERVER.set(observer);
        try {
            return work.get();
        } finally {
            if (previous == null) OBSERVER.remove();
            else OBSERVER.set(previous);
        }
    }

    static void observedSubmission(String hash, String from, String to, String selector) {
        TransactionObserver observer = OBSERVER.get();
        if (observer == null) return;
        try { observer.submitted(hash, from, to, selector); }
        catch (RuntimeException ignored) { log.warn("transaction evidence observer failed"); }
    }

    static void observedReceipt(TransactionReceipt receipt) {
        TransactionObserver observer = OBSERVER.get();
        if (observer == null) return;
        try { observer.mined(receipt); }
        catch (RuntimeException ignored) { log.warn("transaction evidence observer failed"); }
    }

    /** 0.01 BNB: enough gas for any swap, kept in an account that has less so it can still trade on the fork. */
    static final BigInteger GAS_FLOOR = BigInteger.TEN.pow(16);

    private static final String DRY_RUN = resource("/DryRun.bin");

    private final HttpService rpc;   // null for an account that never needs Anvil's own methods
    private final Web3j web3j;
    private final Web3j sendVia;
    private final Credentials credentials;
    private final long chainId;
    private final String wallet;
    private final PollingTransactionReceiptProcessor receipts;
    private DeveloperCoordination coordination;
    @Autowired
    void coordination(DeveloperCoordination coordination) {this.coordination=coordination;}

    @Autowired
    public Chain(HttpService rpc, Web3j web3j, Credentials credentials, WalletProperties props) {
        this(rpc, web3j, credentials, Keys.toChecksumAddress(credentials.getAddress()), props.chainId(), web3j);
    }

    /** @param sendVia where signed transactions go; reads, simulation, nonces and receipts use web3j */
    public Chain(Web3j web3j, Credentials credentials, long chainId, Web3j sendVia) {
        this(null, web3j, credentials, Keys.toChecksumAddress(credentials.getAddress()), chainId, sendVia);
    }

    private Chain(HttpService rpc, Web3j web3j, Credentials credentials, String wallet, long chainId, Web3j sendVia) {
        this.rpc = rpc;
        this.web3j = web3j;
        this.sendVia = sendVia;
        this.credentials = credentials;
        this.chainId = chainId;
        this.wallet = wallet;
        this.receipts = new PollingTransactionReceiptProcessor(web3j, 500, 240);   // up to 2 min: a fork fetching cold state can be slow to mine
    }

    /**
     * The same fork, acting as another address: a visitor's own wallet, whose key never leaves it. Anvil impersonates
     * the address, so only a fork can run its transactions. Callers must first check that address's signature.
     */
    public Chain as(String address) {
        if(address.equalsIgnoreCase(wallet))return this;
        var other=new Chain(rpc,web3j,null,Keys.toChecksumAddress(address),chainId,web3j);other.coordination=coordination;return other;
    }

    public String wallet() {
        return wallet;
    }

    public Web3j web3j() {
        return web3j;
    }

    /** eth_call from the wallet; empty when the call reverts. */
    public Optional<List<Type>> call(String to, Function fn) {
        return call(to, fn, LATEST);
    }

    /** As {@link #call(String, Function)}, on the state of a given block. */
    public Optional<List<Type>> call(String to, Function fn, DefaultBlockParameter at) {
        EthCall r = ethCall(to, FunctionEncoder.encode(fn), BigInteger.ZERO, at);
        if (r.hasError() || r.isReverted() || r.getValue() == null || r.getValue().equals("0x")) return Optional.empty();
        return Optional.of(FunctionReturnDecoder.decode(r.getValue(), fn.getOutputParameters()));
    }

    public BigInteger nativeBalance() {
        return nativeBalance(LATEST);
    }

    public BigInteger nativeBalance(DefaultBlockParameter at) {
        try {
            return web3j.ethGetBalance(wallet, at).send().getBalance();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** eth_call with the exact calldata: empty when it would succeed, else why it reverts. */
    public Optional<String> simulate(String to, String data) {
        return simulate(to, data, BigInteger.ZERO);
    }

    /** As {@link #simulate(String, String)}, with value wei of native BNB attached. */
    public Optional<String> simulate(String to, String data, BigInteger value) {
        EthCall sim = ethCall(to, data, value, LATEST);
        if (!sim.hasError() && !sim.isReverted()) return Optional.empty();
        return Optional.of(String.valueOf(sim.hasError() ? sim.getError().getMessage() : sim.getRevertReason()));
    }

    /**
     * Simulates the exact calldata with eth_call, then signs and sends that same calldata.
     * Nothing is broadcast if the simulation reverts.
     */
    public TransactionReceipt send(String to, String data) throws IOException, TransactionException {
        return send(to, data, BigInteger.ZERO);
    }

    /** As {@link #send(String, String)}, with value wei of native BNB attached. */
    public TransactionReceipt send(String to, String data, BigInteger value) throws IOException, TransactionException {
        if(coordination==null)return sendLocked(to,data,value);
        try {
            return coordination.locked("sender",chainId+":"+wallet.toLowerCase(java.util.Locale.ROOT),()->{
                try {return sendLocked(to,data,value);}catch(IOException|TransactionException e){throw new SendFailure(e);}
            });
        } catch(SendFailure failure) {
            if(failure.getCause() instanceof IOException e)throw e;
            throw (TransactionException)failure.getCause();
        }
    }
    private static class SendFailure extends RuntimeException {SendFailure(Exception cause){super(cause);}}
    private TransactionReceipt sendLocked(String to,String data,BigInteger value) throws IOException,TransactionException {
        if (credentials == null) impersonate(value);
        Optional<String> revert = simulate(to, data, value);
        if (revert.isPresent()) throw new TransactionException("simulation reverted: " + revert.get());
        EthEstimateGas gas = web3j.ethEstimateGas(call(to, data, value)).send();
        if (gas.hasError()) throw new TransactionException("gas estimation failed: " + gas.getError().getMessage());
        BigInteger gasLimit = gas.getAmountUsed().multiply(BigInteger.valueOf(12)).divide(BigInteger.TEN);
        BigInteger gasPrice = web3j.ethGasPrice().send().getGasPrice();

        EthSendTransaction sent;
        if (credentials == null) {
            sent = web3j.ethSendTransaction(new Transaction(wallet, null, gasPrice, gasLimit, to, value, data)).send();
        } else synchronized (this) {   // one nonce per transaction: the wallet's swaps and its order approvals share this account
            BigInteger nonce = web3j.ethGetTransactionCount(wallet, DefaultBlockParameterName.PENDING).send().getTransactionCount();
            byte[] signed = TransactionEncoder.signMessage(
                    RawTransaction.createTransaction(nonce, gasPrice, gasLimit, to, value, data), chainId, credentials);
            sent = sendVia.ethSendRawTransaction(Numeric.toHexString(signed)).send();
        }
        if (sent.hasError()) throw new TransactionException("send failed: " + sent.getError().getMessage());
        observedSubmission(sent.getTransactionHash(), wallet, to, data != null && data.length() >= 10 ? data.substring(0, 10) : data);
        TransactionReceipt receipt = receipts.waitForTransactionReceipt(sent.getTransactionHash());
        observedReceipt(receipt);
        if (!receipt.isStatusOK()) throw new TransactionException("transaction " + receipt.getTransactionHash() + " reverted");
        return receipt;
    }

    /** Unlocks the address, and tops its BNB up to the gas floor beyond the value it sends. Never covers the value itself. */
    private void impersonate(BigInteger value) {
        anvil("anvil_impersonateAccount", VoidResponse.class, wallet);
        BigInteger have = nativeBalance(), need = value.add(GAS_FLOOR);
        if (have.compareTo(value) >= 0 && have.compareTo(need) < 0) {
            anvil("anvil_setBalance", VoidResponse.class, wallet, Numeric.toHexStringWithPrefix(need));
        }
    }

    /** One of Anvil's own methods; on anything but an Anvil fork it fails, so no caller can change a real chain. */
    <T extends Response<?>> T anvil(String method, Class<T> type, Object... params) {
        try {
            T r = new Request<>(method, List.of(params), rpc, type).send();
            if (r.hasError()) throw new IllegalStateException(method + " failed (" + r.getError().getMessage() + "): this needs the Anvil fork");
            return r;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The mainnet block this fork was taken from: state at that block is what the chain really held. */
    public long forkBlock() {
        return anvil("anvil_nodeInfo", NodeInfo.class).getResult().path("forkConfig").path("forkBlockNumber").asLong();
    }

    static final class NodeInfo extends Response<JsonNode> {}

    /**
     * Runs calls in order as this account inside one eth_call, with DryRun's code placed at its address for that call
     * only. Writes nothing and needs no signature. Returns how much tokenOut would arrive, or throws with the revert.
     */
    public BigInteger dryRun(List<String> to, List<String> data, BigInteger value, String tokenOut) {
        var fn = new Function("run", List.of(new DynamicArray<>(Address.class, to.stream().map(Address::new).toList()),
                new DynamicArray<>(DynamicBytes.class, data.stream().map(d -> new DynamicBytes(Numeric.hexStringToByteArray(d))).toList()),
                new Uint256(value), new Address(tokenOut)), List.of(new TypeReference<Uint256>() {}));
        EthCall r;
        try {
            r = new Request<>("eth_call", List.of(new Transaction(wallet, null, null, null, wallet, null, FunctionEncoder.encode(fn)),
                    "latest", Map.of(wallet, Map.of("code", DRY_RUN))), rpc, EthCall.class).send();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (r.hasError()) throw new IllegalStateException(r.getError().getMessage());
        return (BigInteger) FunctionReturnDecoder.decode(r.getValue(), fn.getOutputParameters()).get(0).getValue();
    }

    private static String resource(String name) {
        try (var in = Chain.class.getResourceAsStream(name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).strip();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The receipt of a sent transaction, or empty if it is not mined yet (or the node can't be reached). */
    public Optional<TransactionReceipt> receipt(String hash) {
        try {
            var receipt = web3j.ethGetTransactionReceipt(hash).send().getTransactionReceipt();
            receipt.ifPresent(Chain::observedReceipt);
            return receipt;
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /** Deployed bytecode at an address, "0x" for none. */
    public String code(String address) {
        try {
            var response=web3j.ethGetCode(address, LATEST).send();
            String code=response.getCode();
            if(response.hasError()||code==null||!code.matches("0x(?:[0-9a-fA-F]{2})*"))
                throw new IllegalStateException("Contract bytecode is unavailable.");
            return code;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The latest block's timestamp: what Permit2 checks a deadline against, ahead of the wall clock on a time-warped fork. */
    public long time() {
        try {
            return web3j.ethGetBlockByNumber(LATEST, false).send().getBlock().getTimestamp().longValueExact();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public long blockNumber() {
        try {
            return web3j.ethBlockNumber().send().getBlockNumber().longValueExact();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * eth_call, asked again (up to 3 times) when the node failed rather than the call reverting. A fork reads state
     * from its upstream RPC the first time it is used, and a slow upstream comes back as an internal error, for example
     * "failed to get storage for <oracle pool> at 852: operation timed out". A revert is returned at once.
     */
    private EthCall ethCall(String to, String data, BigInteger value, DefaultBlockParameter at) {
        for (int attempt = 1; ; attempt++) {
            EthCall r;
            try {
                r = web3j.ethCall(call(to, data, value), at).send();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            if (!nodeError(r) || attempt == 3) return r;
            log.warn("eth_call to {} failed in the node ({}); trying again", to, r.getError().getMessage());
            try {
                Thread.sleep(attempt * 1000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return r;
            }
        }
    }

    private Transaction call(String to, String data, BigInteger value) {
        return new Transaction(wallet, null, null, null, to, value.signum() == 0 ? null : value, data);
    }

    /** The node itself failed, as opposed to the call reverting (JSON-RPC error 3, or a message naming the revert). */
    static boolean nodeError(EthCall r) {
        return r.hasError() && r.getError().getCode() != 3 && !String.valueOf(r.getError().getMessage()).contains("revert");
    }
}
