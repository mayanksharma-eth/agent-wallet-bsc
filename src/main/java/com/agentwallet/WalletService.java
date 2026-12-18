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
        List<Quote> quotes = pancake.quotes(in.address(), out.address(), amountIn);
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
        Quote best = pancake.best(in.address(), out.address(), amountIn)
                .orElseThrow(() -> new IllegalArgumentException("no PancakeSwap V2/V3 single-hop route for this pair"));
        BigInteger minOut = best.amountOut().multiply(BPS.subtract(BigInteger.valueOf(slippageBps))).divide(BPS);
        var intent = new SwapIntent(in.address(), out.address(), amountIn, minOut, new BigInteger(64, random),
                Instant.now().getEpochSecond() + INTENT_TTL_SECONDS);
        return new SignedIntent(intent, signer.sign(intent), best.route(), out.format(best.amountOut()));
    }

    // ponytail: one global lock serialises sends from the single wallet (tx nonces); per-wallet queues if there are many wallets
    public synchronized Trade execute(SwapIntent intent, String signature) {
        try {
            String recovered = signer.recover(intent, signature);
            if (!recovered.equalsIgnoreCase(chain.wallet())) {
                return record(intent, "BLOCKED", null, null, null, "signature does not match this intent: recovered "
                        + recovered + ", expected " + chain.wallet() + " (a field was changed after signing, or another key signed it)");
            }
        } catch (SignatureException | RuntimeException e) {
            return record(intent, "BLOCKED", null, null, null, "signature is malformed: " + e.getMessage());
        }

        boolean allowlisted = props.symbol(intent.tokenIn()) != null && props.symbol(intent.tokenOut()) != null;
        Optional<Quote> best = allowlisted && intent.amountIn().signum() > 0
                ? pancake.best(intent.tokenIn(), intent.tokenOut(), intent.amountIn())
                : Optional.empty();
        var reasons = new ArrayList<>(policy.check(intent, best.map(Quote::amountOut).orElse(null),
                Instant.now().getEpochSecond(), store.nonceUsed(intent.nonce())));
        if (allowlisted && intent.amountIn().signum() > 0 && best.isEmpty()) {
            reasons.add("no PancakeSwap V2/V3 single-hop route with liquidity");
        }
        if (!reasons.isEmpty()) return record(intent, "BLOCKED", best.orElse(null), null, null, String.join("; ", reasons));
        if (!store.useNonce(intent.nonce())) {
            return record(intent, "BLOCKED", best.get(), null, null, "nonce " + intent.nonce() + " was already used (replay)");
        }

        Quote quote = best.get();
        String router = pancake.router(quote);
        try {
            approveExact(intent.tokenIn(), router, intent.amountIn());
            TransactionReceipt receipt = chain.send(router, pancake.swapCalldata(quote, intent, chain.wallet()));
            return record(intent, "FILLED", quote, received(receipt, intent.tokenOut()), receipt.getTransactionHash(), "");
        } catch (Exception e) {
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
    private void approveExact(String token, String spender, BigInteger amount) throws Exception {
        if (erc20(token, "allowance", new Address(chain.wallet()), new Address(spender)).equals(amount)) return;
        chain.send(token, approve(spender, amount));
    }

    /** Leaves no allowance behind when a swap fails after its approval. */
    private void revoke(String token, String spender) {
        try {
            if (erc20(token, "allowance", new Address(chain.wallet()), new Address(spender)).signum() > 0) {
                chain.send(token, approve(spender, BigInteger.ZERO));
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
