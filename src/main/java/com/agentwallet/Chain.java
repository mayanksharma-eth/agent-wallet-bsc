package com.agentwallet;

import static org.web3j.protocol.core.DefaultBlockParameterName.LATEST;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Component;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.FunctionReturnDecoder;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.Type;
import org.web3j.crypto.Credentials;
import org.web3j.crypto.Keys;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.methods.request.Transaction;
import org.web3j.protocol.core.methods.response.EthCall;
import org.web3j.protocol.core.methods.response.EthEstimateGas;
import org.web3j.protocol.core.methods.response.EthSendTransaction;
import org.web3j.protocol.core.methods.response.TransactionReceipt;
import org.web3j.protocol.exceptions.TransactionException;
import org.web3j.tx.RawTransactionManager;
import org.web3j.tx.response.PollingTransactionReceiptProcessor;

/** web3j plumbing: read calls, and simulate-then-send for writes. */
@Component
public class Chain {

    private final Web3j web3j;
    private final String wallet;
    private final RawTransactionManager txManager;
    private final PollingTransactionReceiptProcessor receipts;

    public Chain(Web3j web3j, Credentials credentials, WalletProperties props) {
        this.web3j = web3j;
        this.wallet = Keys.toChecksumAddress(credentials.getAddress());
        this.txManager = new RawTransactionManager(web3j, credentials, props.chainId());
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
        EthCall r = ethCall(to, FunctionEncoder.encode(fn));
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
        EthCall sim = ethCall(to, data);
        if (!sim.hasError() && !sim.isReverted()) return Optional.empty();
        return Optional.of(String.valueOf(sim.hasError() ? sim.getError().getMessage() : sim.getRevertReason()));
    }

    /**
     * Simulates the exact calldata with eth_call, then signs and sends that same calldata.
     * Nothing is broadcast if the simulation reverts.
     */
    public TransactionReceipt send(String to, String data) throws IOException, TransactionException {
        Optional<String> revert = simulate(to, data);
        if (revert.isPresent()) throw new TransactionException("simulation reverted: " + revert.get());
        EthEstimateGas gas = web3j.ethEstimateGas(Transaction.createEthCallTransaction(wallet, to, data)).send();
        if (gas.hasError()) throw new TransactionException("gas estimation failed: " + gas.getError().getMessage());
        BigInteger gasLimit = gas.getAmountUsed().multiply(BigInteger.valueOf(12)).divide(BigInteger.TEN);
        BigInteger gasPrice = web3j.ethGasPrice().send().getGasPrice();

        EthSendTransaction sent = txManager.sendTransaction(gasPrice, gasLimit, to, data, BigInteger.ZERO);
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

    private EthCall ethCall(String to, String data) {
        try {
            return web3j.ethCall(Transaction.createEthCallTransaction(wallet, to, data), LATEST).send();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
