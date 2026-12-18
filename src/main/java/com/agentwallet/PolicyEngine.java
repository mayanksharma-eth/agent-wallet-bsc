package com.agentwallet;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

/** Pure policy checks. Every reason is a sentence a human can act on. */
@Component
public class PolicyEngine {

    private static final BigInteger BPS = BigInteger.valueOf(10_000);

    private final WalletProperties props;

    public PolicyEngine(WalletProperties props) {
        this.props = props;
    }

    /**
     * @param quotedOut fresh best quote for this intent, or null when there is no route
     * @param now       unix seconds
     * @param nonceUsed whether the nonce was already consumed
     * @return reasons to block; empty means allowed
     */
    public List<String> check(SwapIntent intent, BigInteger quotedOut, long now, boolean nonceUsed) {
        var reasons = new ArrayList<String>();
        String in = props.symbol(intent.tokenIn());
        String out = props.symbol(intent.tokenOut());

        if (in == null) reasons.add("tokenIn " + intent.tokenIn() + " is not on the token allowlist");
        if (out == null) reasons.add("tokenOut " + intent.tokenOut() + " is not on the token allowlist");
        if (in != null && in.equals(out)) reasons.add("tokenIn and tokenOut are both " + in);

        if (nonceUsed) reasons.add("nonce " + intent.nonce() + " was already used (replay)");
        if (intent.deadline() <= now) reasons.add("intent expired " + (now - intent.deadline()) + "s ago");
        if (intent.amountIn().signum() == 0) reasons.add("amountIn is zero");

        if (in != null) {
            BigDecimal cap = props.policy().perTradeCap().get(in);
            BigDecimal amount = props.tokens().get(in).toDecimal(intent.amountIn()).stripTrailingZeros();
            if (cap == null) {
                reasons.add("no per-trade cap is configured for " + in + ", so it cannot be sold");
            } else if (amount.compareTo(cap) > 0) {
                reasons.add("amountIn %s %s exceeds the per-trade cap of %s %s"
                        .formatted(amount.toPlainString(), in, cap.toPlainString(), in));
            }
        }

        if (quotedOut != null && quotedOut.signum() > 0) {
            BigInteger slippageBps = quotedOut.subtract(intent.minAmountOut()).multiply(BPS).divide(quotedOut);
            int max = props.policy().maxSlippageBps();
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
