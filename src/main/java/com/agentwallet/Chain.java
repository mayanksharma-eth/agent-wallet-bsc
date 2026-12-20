package com.agentwallet;

import static org.web3j.protocol.core.DefaultBlockParameterName.LATEST;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.FunctionReturnDecoder;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.Type;
import org.web3j.crypto.Credentials;
import org.web3j.crypto.Keys;
import org.web3j.crypto.RawTransaction;
import org.web3j.crypto.TransactionEncoder;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.DefaultBlockParameterName;
import org.web3j.protocol.core.methods.request.Transaction;
import org.web3j.protocol.core.methods.response.EthCall;
import org.web3j.protocol.core.methods.response.EthEstimateGas;
import org.web3j.protocol.core.methods.response.EthSendTransaction;
import org.web3j.protocol.core.methods.response.TransactionReceipt;
import org.web3j.protocol.exceptions.TransactionException;
import org.web3j.tx.response.PollingTransactionReceiptProcessor;
import org.web3j.utils.Numeric;

/**
 * web3j plumbing for one account: read calls, and simulate-then-send for writes. The wallet's is the Spring bean;
 * the order solver makes its own, with its own key and a send path through the settlement RPC.
 */
@Component
public class Chain {

    private static final Logger log = LoggerFactory.getLogger(Chain.class);

    private final Web3j web3j;
    private final Web3j sendVia;
    private final Credentials credentials;
    private final long chainId;
    private final String wallet;
    private final PollingTransactionReceiptProcessor receipts;

    @Autowired
    public Chain(Web3j web3j, Credentials credentials, WalletProperties props) {
        this(web3j, credentials, props.chainId(), web3j);
    }

    /** @param sendVia where signed transactions go; reads, simulation, nonces and receipts use web3j */
    public Chain(Web3j web3j, Credentials credentials, long chainId, Web3j sendVia) {
        this.web3j = web3j;
        this.sendVia = sendVia;
        this.credentials = credentials;
        this.chainId = chainId;
        this.wallet = Keys.toChecksumAddress(credentials.getAddress());
        this.receipts = new PollingTransactionReceiptProcessor(web3j, 500, 240);   // up to 2 min: a fork fetching cold state can be slow to mine
    }

    public String wallet() {
        return wallet;
    }

    public Web3j web3j() {
        return web3j;
    }

    /** eth_call from the wallet; empty when the call reverts. */
    public Optional<List<Type>> call(String to, Function fn) {
        EthCall r = ethCall(to, FunctionEncoder.encode(fn), BigInteger.ZERO);
        if (r.hasError() || r.isReverted() || r.getValue() == null || r.getValue().equals("0x")) return Optional.empty();
        return Optional.of(FunctionReturnDecoder.decode(r.getValue(), fn.getOutputParameters()));
    }

    public BigInteger nativeBalance() {
        try {
            return web3j.ethGetBalance(wallet, LATEST).send().getBalance();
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
        EthCall sim = ethCall(to, data, value);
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
        Optional<String> revert = simulate(to, data, value);
        if (revert.isPresent()) throw new TransactionException("simulation reverted: " + revert.get());
        EthEstimateGas gas = web3j.ethEstimateGas(call(to, data, value)).send();
        if (gas.hasError()) throw new TransactionException("gas estimation failed: " + gas.getError().getMessage());
        BigInteger gasLimit = gas.getAmountUsed().multiply(BigInteger.valueOf(12)).divide(BigInteger.TEN);
        BigInteger gasPrice = web3j.ethGasPrice().send().getGasPrice();

        EthSendTransaction sent;
        synchronized (this) {   // one nonce per transaction: the wallet's swaps and its order approvals share this account
            BigInteger nonce = web3j.ethGetTransactionCount(wallet, DefaultBlockParameterName.PENDING).send().getTransactionCount();
            byte[] signed = TransactionEncoder.signMessage(
                    RawTransaction.createTransaction(nonce, gasPrice, gasLimit, to, value, data), chainId, credentials);
            sent = sendVia.ethSendRawTransaction(Numeric.toHexString(signed)).send();
        }
        if (sent.hasError()) throw new TransactionException("send failed: " + sent.getError().getMessage());
        TransactionReceipt receipt = receipts.waitForTransactionReceipt(sent.getTransactionHash());
        if (!receipt.isStatusOK()) throw new TransactionException("transaction " + receipt.getTransactionHash() + " reverted");
        return receipt;
    }

    /** The receipt of a sent transaction, or empty if it is not mined yet (or the node can't be reached). */
    public Optional<TransactionReceipt> receipt(String hash) {
        try {
            return web3j.ethGetTransactionReceipt(hash).send().getTransactionReceipt();
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /** Deployed bytecode at an address, "0x" for none. */
    public String code(String address) {
        try {
            return web3j.ethGetCode(address, LATEST).send().getCode();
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
    private EthCall ethCall(String to, String data, BigInteger value) {
        for (int attempt = 1; ; attempt++) {
            EthCall r;
            try {
                r = web3j.ethCall(call(to, data, value), LATEST).send();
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
