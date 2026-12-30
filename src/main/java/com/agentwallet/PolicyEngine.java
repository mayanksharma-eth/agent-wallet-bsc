package com.agentwallet;

import com.agentwallet.WalletProperties.Policy;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Pure policy checks. Every reason is a sentence a human can act on. */
@Component
public class PolicyEngine {

    private static final BigInteger BPS = BigInteger.valueOf(10_000);
    private static final Logger log = LoggerFactory.getLogger(PolicyEngine.class);

    private final WalletProperties props;
    /** Starts from config. The owner can replace it at runtime (PUT /api/wallet/policy); the agent's tools cannot. */
    private volatile Policy current;

    public PolicyEngine(WalletProperties props) {
        this.props = props;
        this.current = validated(props.policy(), "best");
    }

    public Policy policy() {
        return current;
    }

    /** Replaces the live policy after validating it. In memory only: a restart goes back to the config values. */
    public Policy update(Policy p) {
        current = validated(p, current.routing());
        log.info("policy changed: {}", current);
        return current;
    }

    /** routing may be left out: it then stays as it was. */
    public Policy validated(Policy p, String routing) {
        if (p == null || p.perTradeCap() == null) throw new IllegalArgumentException("maxSlippageBps and perTradeCap are required");
        if (p.maxSlippageBps() < 0 || p.maxSlippageBps() > 10_000) {
            throw new IllegalArgumentException("maxSlippageBps must be between 0 and 10000");
        }
        if (p.perTradeCap().size() > props.tokens().size() + 1) throw new IllegalArgumentException("too many token caps");
        var caps = new LinkedHashMap<String, BigDecimal>();
        p.perTradeCap().forEach((token, cap) -> {
            String symbol = "BNB".equalsIgnoreCase(token) ? "BNB" : props.symbol(token);   // BNB: the most wrapped into WBNB per trade
            if (symbol == null) throw new IllegalArgumentException(token + " is not on the token allowlist");
            if (cap == null || cap.signum() < 0) throw new IllegalArgumentException("the cap for " + symbol + " must be zero or more");
            int decimals = "BNB".equals(symbol) ? 18 : props.tokens().get(symbol).decimals();
            if (cap.precision() > 78 || cap.scale() > decimals || cap.scale() < -78)
                throw new IllegalArgumentException("the cap for " + symbol + " exceeds token precision or uint256 range");
            if (cap.movePointRight(decimals).toBigIntegerExact().bitLength() > 256)
                throw new IllegalArgumentException("the cap for " + symbol + " exceeds uint256 range");
            if (caps.putIfAbsent(symbol, cap) != null) throw new IllegalArgumentException("duplicate cap for " + symbol);
        });
        String r = p.routing() == null ? routing : p.routing().trim().toLowerCase();
        if (!Solver.ROUTING.contains(r)) throw new IllegalArgumentException("routing must be one of " + Solver.ROUTING);
        return new Policy(p.maxSlippageBps(), Collections.unmodifiableMap(caps), r);
    }

    /**
     * @param quotedOut fresh best quote for this intent, or null when there is no route
     * @param now       unix seconds
     * @param nonceUsed whether the nonce was already consumed
     * @return reasons to block; empty means allowed
     */
    public List<String> check(SwapIntent intent, BigInteger quotedOut, long now, boolean nonceUsed) {
        return check(current, intent, quotedOut, now, nonceUsed);
    }

    /** Evaluates an explicit policy without changing the shared demo policy. */
    public List<String> check(Policy policy, SwapIntent intent, BigInteger quotedOut, long now, boolean nonceUsed) {
        var reasons = new ArrayList<String>();
        boolean wrap = SwapIntent.NATIVE.equalsIgnoreCase(intent.tokenIn());
        String in = wrap ? "BNB" : props.symbol(intent.tokenIn());
        String out = props.symbol(intent.tokenOut());
        if (wrap && !"WBNB".equals(out)) reasons.add("native BNB can only be wrapped into WBNB");

        if (in == null) reasons.add("tokenIn " + intent.tokenIn() + " is not on the token allowlist");
        if (out == null) reasons.add("tokenOut " + intent.tokenOut() + " is not on the token allowlist");
        if (in != null && in.equals(out)) reasons.add("tokenIn and tokenOut are both " + in);

        if (nonceUsed) reasons.add("nonce " + intent.nonce() + " was already used (replay)");
        if (intent.deadline() <= now) reasons.add("intent expired " + (now - intent.deadline()) + "s ago");
        if (intent.amountIn().signum() == 0) reasons.add("amountIn is zero");

        if (in != null) {
            BigDecimal cap = policy.perTradeCap().get(in);
            BigDecimal amount = new BigDecimal(intent.amountIn(), wrap ? 18 : props.tokens().get(in).decimals()).stripTrailingZeros();
            if (cap == null) {
                reasons.add("no per-trade cap is configured for " + in + ", so it cannot be sold");
            } else if (amount.compareTo(cap) > 0) {
                reasons.add("amountIn %s %s exceeds the per-trade cap of %s %s"
                        .formatted(amount.toPlainString(), in, cap.toPlainString(), in));
            }
        }

        if (quotedOut != null && quotedOut.signum() > 0) {
            BigInteger slippageBps = quotedOut.subtract(intent.minAmountOut()).multiply(BPS).divide(quotedOut);
            int max = policy.maxSlippageBps();
            if (slippageBps.compareTo(BigInteger.valueOf(max)) > 0) {
                reasons.add("minAmountOut allows %s%% slippage below the current quote; policy max is %s%%"
                        .formatted(percent(slippageBps.longValue()), percent(max)));
            }
        }
        return reasons;
    }

    private static String percent(long bps) {
        return BigDecimal.valueOf(bps, 2).toPlainString();
    }
}
