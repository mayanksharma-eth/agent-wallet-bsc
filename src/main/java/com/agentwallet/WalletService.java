package com.agentwallet;

import com.agentwallet.Pancake.Quote;
import com.agentwallet.Store.Trade;
import com.agentwallet.WalletProperties.Token;
import java.math.BigInteger;
import java.security.SecureRandom;
import java.security.SignatureException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.Address;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.generated.Uint256;
import org.web3j.crypto.Hash;
import org.web3j.protocol.core.methods.response.Log;
import org.web3j.protocol.core.methods.response.TransactionReceipt;
import org.web3j.utils.Numeric;

/**
 * Quote, sign and execute. execute() is the single choke point:
 * signature → policy (incl. nonce) → burn nonce → exact approval → simulate → send.
 */
@Service
public class WalletService {

    static final String TRANSFER_TOPIC = Hash.sha3String("Transfer(address,address,uint256)");
    private static final BigInteger BPS = BigInteger.valueOf(10_000);
    private static final long INTENT_TTL_SECONDS = 300;
    private static final Token BNB = new Token("native", 18);
    private static final Logger log = LoggerFactory.getLogger(WalletService.class);

    public record QuoteView(String tokenIn, String tokenOut, String amountIn, String bestRoute, String amountOut,
                            Map<String, String> routes) {}

    public record SignedIntent(SwapIntent intent, String signature, String route, String quotedOut) {}

    private final WalletProperties props;
    private final Chain chain;
    private final Pancake pancake;
    private final IntentSigner signer;
    private final PolicyEngine policy;
    private final Store store;
    private final SecureRandom random = new SecureRandom();

    public WalletService(WalletProperties props, Chain chain, Pancake pancake, IntentSigner signer,
                         PolicyEngine policy, Store store) {
        this.props = props;
        this.chain = chain;
        this.pancake = pancake;
        this.signer = signer;
        this.policy = policy;
        this.store = store;
    }

    public QuoteView quote(String tokenIn, String tokenOut, String amount) {
        Token in = require(tokenIn), out = require(tokenOut);
        BigInteger amountIn = in.toRaw(amount);
        List<Quote> quotes = quoteRoutes(in, out, amountIn);
        Quote best = quotes.stream().max(Comparator.comparing(Quote::amountOut))
                .orElseThrow(() -> new IllegalArgumentException("no PancakeSwap V2/V3 single-hop route for this pair"));
        var routes = new LinkedHashMap<String, String>();
        quotes.forEach(q -> routes.put(q.route(), out.format(q.amountOut())));
        return new QuoteView(props.symbol(tokenIn), props.symbol(tokenOut), in.format(amountIn), best.route(),
                out.format(best.amountOut()), routes);
    }

    /** Builds a SwapIntent from the live best quote and signs it with the agent key. Does not execute. */
    public SignedIntent signIntent(String tokenIn, String tokenOut, String amount, int slippageBps) {
        if (slippageBps < 0 || slippageBps > 10_000) throw new IllegalArgumentException("slippageBps must be 0..10000");
        Token in = require(tokenIn), out = require(tokenOut);
        BigInteger amountIn = in.toRaw(amount);
        Quote best = quoteRoutes(in, out, amountIn).stream().max(Comparator.comparing(Quote::amountOut))
                .orElseThrow(() -> new IllegalArgumentException("no PancakeSwap V2/V3 single-hop route for this pair"));
        BigInteger minOut = best.amountOut().multiply(BPS.subtract(BigInteger.valueOf(slippageBps))).divide(BPS);
        var intent = new SwapIntent(in.address(), out.address(), amountIn, minOut, new BigInteger(64, random),
                Instant.now().getEpochSecond() + INTENT_TTL_SECONDS);
        String signature = signer.sign(intent);
        Progress.ok("sign", "EIP-712 SwapIntent signed by the agent key", Map.of("nonce", intent.nonce().toString(),
                "minOut", out.format(minOut) + " " + props.symbol(out.address()), "slippage", slippageBps / 100.0 + "%",
                "deadline", intent.deadline(), "domain", "AgentWallet · v1 · chainId " + props.chainId()));
        return new SignedIntent(intent, signature, best.route(), out.format(best.amountOut()));
    }

    // ponytail: one global lock serialises sends from the single wallet (tx nonces); per-wallet queues if there are many wallets
    public synchronized Trade execute(SwapIntent intent, String signature) {
        try {
            String recovered = signer.recover(intent, signature);
            if (!recovered.equalsIgnoreCase(chain.wallet())) {
                Progress.fail("signature", "Recovered " + recovered + ", not the wallet: a field changed after signing");
                return record(intent, "BLOCKED", null, null, null, "signature does not match this intent: recovered "
                        + recovered + ", expected " + chain.wallet() + " (a field was changed after signing, or another key signed it)");
            }
            Progress.ok("signature", "ecrecover gives the wallet's own address", Map.of("signer", recovered));
        } catch (SignatureException | RuntimeException e) {
            Progress.fail("signature", "Malformed signature");
            return record(intent, "BLOCKED", null, null, null, "signature is malformed: " + e.getMessage());
        }

        Progress.run("policy", "Fresh quote, then token allowlist, per-trade cap, slippage, deadline and nonce");

        boolean allowlisted = props.symbol(intent.tokenIn()) != null && props.symbol(intent.tokenOut()) != null;
        Optional<Quote> best = allowlisted && intent.amountIn().signum() > 0
                ? pancake.best(intent.tokenIn(), intent.tokenOut(), intent.amountIn())
                : Optional.empty();
        var reasons = new ArrayList<>(policy.check(intent, best.map(Quote::amountOut).orElse(null),
                Instant.now().getEpochSecond(), store.nonceUsed(intent.nonce())));
        if (allowlisted && intent.amountIn().signum() > 0 && best.isEmpty()) {
            reasons.add("no PancakeSwap V2/V3 single-hop route with liquidity");
        }
        if (!reasons.isEmpty()) {
            Progress.fail("policy", String.join("; ", reasons));
            return record(intent, "BLOCKED", best.orElse(null), null, null, String.join("; ", reasons));
        }
        String symbolIn = props.symbol(intent.tokenIn());
        Progress.ok("policy", "All checks passed", Map.of("cap", policy.policy().perTradeCap().get(symbolIn) + " " + symbolIn,
                "maxSlippage", policy.policy().maxSlippageBps() / 100.0 + "%"));
        if (!store.useNonce(intent.nonce())) {
            Progress.fail("nonce", "Nonce already used: replay");
            return record(intent, "BLOCKED", best.get(), null, null, "nonce " + intent.nonce() + " was already used (replay)");
        }

        Progress.ok("nonce", "Nonce burned: this intent can never run again", Map.of("nonce", intent.nonce().toString()));

        Quote quote = best.get();
        String router = pancake.router(quote);
        String amountIn = props.token(intent.tokenIn()).format(intent.amountIn()) + " " + symbolIn;
        var stage = new AtomicReference<>("approve");
        try {
            Progress.run("approve", "approve(router, exactly " + amountIn + ")");
            String approveTx = approveExact(intent.tokenIn(), router, intent.amountIn());
            Progress.ok("approve", approveTx == null ? "Allowance was already exactly " + amountIn : "Exact approval mined: " + amountIn,
                    approveTx == null ? Map.of("spender", router) : Map.of("spender", router, "tx", approveTx));
            String calldata = pancake.swapCalldata(quote, intent, chain.wallet());
            String fn = quote.fee() == 0 ? "swapExactTokensForTokens" : "exactInputSingle";
            stage.set("simulate");
            Progress.run("simulate", "eth_call " + fn + " with the exact calldata", Map.of("router", router, "fn", fn, "route", quote.route()));
            TransactionReceipt receipt = chain.send(router, calldata, () -> {
                Progress.ok("simulate", "Dry run passed: no revert", Map.of("router", router, "fn", fn,
                        "selector", calldata.substring(0, 10), "bytes", (calldata.length() - 2) / 2, "calldata", calldata));
                stage.set("send");
                Progress.run("send", "Signing the transaction, sending it to the fork, waiting for the receipt");
            });
            BigInteger got = received(receipt, intent.tokenOut());
            Progress.ok("send", "Mined", Map.of("tx", receipt.getTransactionHash(), "block", receipt.getBlockNumber().toString(),
                    "gas", receipt.getGasUsed().toString(), "transfers", transfers(receipt)));
            return record(intent, "FILLED", quote, got, receipt.getTransactionHash(), "");
        } catch (Exception e) {
            Progress.fail(stage.get(), e.getMessage());
            revoke(intent.tokenIn(), router);
            return record(intent, "FAILED", quote, null, null, e.getMessage());
        }
    }

    public Map<String, String> balances() {
        var balances = new LinkedHashMap<String, String>();
        balances.put("BNB", BNB.format(chain.nativeBalance()));
        props.tokens().forEach((symbol, token) -> balances.put(symbol, token.format(erc20(token.address(), "balanceOf",
                new Address(chain.wallet())))));
        return balances;
    }

    /** Approves exactly amountIn, never more. Skipped only if the allowance already equals it. */
    private String approveExact(String token, String spender, BigInteger amount) throws Exception {
        if (erc20(token, "allowance", new Address(chain.wallet()), new Address(spender)).equals(amount)) return null;
        return chain.send(token, approve(spender, amount)).getTransactionHash();
    }

    /** All routes for the pair, reported to the chat page as they come back. */
    private List<Quote> quoteRoutes(Token in, Token out, BigInteger amountIn) {
        String symbolOut = props.symbol(out.address());
        Progress.run("quote", "eth_call PancakeSwap V2 getAmountsOut and V3 QuoterV2 for " + in.format(amountIn) + " "
                + props.symbol(in.address()) + " → " + symbolOut);
        List<Quote> quotes = pancake.quotes(in.address(), out.address(), amountIn);
        var routes = new LinkedHashMap<String, String>();
        quotes.forEach(q -> routes.put(q.route(), out.format(q.amountOut())));
        quotes.stream().max(Comparator.comparing(Quote::amountOut)).ifPresentOrElse(
                best -> Progress.ok("quote", "Best route " + best.route() + ": " + out.format(best.amountOut()) + " " + symbolOut,
                        Map.of("routes", routes, "best", best.route(), "router", pancake.router(best), "token", symbolOut)),
                () -> Progress.fail("quote", "No route with liquidity"));
        return quotes;
    }

    /** Leaves no allowance behind when a swap fails after its approval. */
    private void revoke(String token, String spender) {
        try {
            if (erc20(token, "allowance", new Address(chain.wallet()), new Address(spender)).signum() > 0) {
                chain.send(token, approve(spender, BigInteger.ZERO));
                Progress.ok("revoke", "Leftover approval reset to 0");
            }
        } catch (Exception e) {
            log.warn("could not revoke allowance of {} for {}: {}", token, spender, e.getMessage());
        }
    }

    private static String approve(String spender, BigInteger amount) {
        return FunctionEncoder.encode(new Function("approve", List.of(new Address(spender), new Uint256(amount)), List.of()));
    }

    private BigInteger erc20(String token, String method, Address... args) {
        Function fn = new Function(method, List.of(args), List.of(new TypeReference<Uint256>() {}));
        return chain.call(token, fn).map(out -> (BigInteger) out.get(0).getValue())
                .orElseThrow(() -> new IllegalStateException(method + " reverted on " + token));
    }

    /** Every allowlisted-token Transfer in the receipt, so the chat page can draw where the funds actually went. */
    private List<Map<String, String>> transfers(TransactionReceipt receipt) {
        return receipt.getLogs().stream()
                .filter(l -> l.getTopics().size() == 3 && l.getTopics().get(0).equals(TRANSFER_TOPIC) && props.token(l.getAddress()) != null)
                .map(l -> Map.of("token", props.symbol(l.getAddress()), "from", topicAddress(l.getTopics().get(1)),
                        "to", topicAddress(l.getTopics().get(2)), "amount", props.token(l.getAddress()).format(Numeric.toBigInt(l.getData()))))
                .toList();
    }

    private static String topicAddress(String topic) {
        return "0x" + topic.substring(topic.length() - 40);
    }

    /** Sum of tokenOut Transfer events to the wallet in this receipt: what we actually got. */
    private BigInteger received(TransactionReceipt receipt, String tokenOut) {
        String to = "0x" + "0".repeat(24) + chain.wallet().substring(2).toLowerCase();
        return receipt.getLogs().stream()
                .filter(l -> l.getAddress().equalsIgnoreCase(tokenOut) && l.getTopics().size() == 3
                        && l.getTopics().get(0).equals(TRANSFER_TOPIC) && l.getTopics().get(2).equalsIgnoreCase(to))
                .map(Log::getData).map(Numeric::toBigInt).reduce(BigInteger.ZERO, BigInteger::add);
    }

    private Trade record(SwapIntent i, String status, Quote quote, BigInteger realized, String txHash, String reasons) {
        String in = Optional.ofNullable(props.symbol(i.tokenIn())).orElse(i.tokenIn());
        String out = Optional.ofNullable(props.symbol(i.tokenOut())).orElse(i.tokenOut());
        Token tIn = props.token(i.tokenIn()), tOut = props.token(i.tokenOut());
        Trade trade = store.insert(new Trade(null, Instant.now(), status, in, out, fmt(tIn, i.amountIn()),
                quote == null ? null : quote.route(), quote == null ? null : fmt(tOut, quote.amountOut()),
                fmt(tOut, i.minAmountOut()), realized == null ? null : fmt(tOut, realized),
                i.nonce().toString(), txHash, reasons));
        log.info("{} {} {} -> {} {}", status, trade.amountIn(), in, out, reasons);
        return trade;
    }

    private static String fmt(Token token, BigInteger raw) {
        return token == null ? raw.toString() : token.format(raw);
    }

    private Token require(String symbolOrAddress) {
        Token t = props.token(symbolOrAddress);
        if (t == null) throw new IllegalArgumentException(symbolOrAddress + " is not on the token allowlist " + props.tokens().keySet());
        return t;
    }
}
