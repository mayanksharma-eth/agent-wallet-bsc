package com.agentwallet;

import static com.agentwallet.TestProps.ONE;
import static com.agentwallet.TestProps.USDT;
import static com.agentwallet.TestProps.WBNB;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.agentwallet.WalletProperties.Policy;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PolicyEngineTest {

    private static final long NOW = 1_800_000_000L;
    private static final BigInteger QUOTE = new BigInteger("433").multiply(ONE);
    /** 0.5% under the quote: inside the 1% policy limit. */
    private static final BigInteger MIN_OUT = QUOTE.multiply(BigInteger.valueOf(9950)).divide(BigInteger.valueOf(10_000));

    private final PolicyEngine policy = new PolicyEngine(TestProps.props());

    private static SwapIntent intent(BigInteger amountIn, BigInteger minOut, long deadline) {
        return new SwapIntent(WBNB, USDT, amountIn, minOut, BigInteger.valueOf(7), deadline, false);
    }

    @Test
    void allowsAnIntentWithinPolicy() {
        assertThat(policy.check(intent(ONE, MIN_OUT, NOW + 300), QUOTE, NOW, false)).isEmpty();
    }

    @Test
    void blocksAmountOverThePerTradeCap() {
        assertThat(policy.check(intent(ONE.multiply(BigInteger.valueOf(5)), MIN_OUT, NOW + 300), QUOTE, NOW, false))
                .containsExactly("amountIn 5 WBNB exceeds the per-trade cap of 2 WBNB");
    }

    @Test
    void blocksAnExpiredDeadline() {
        assertThat(policy.check(intent(ONE, MIN_OUT, NOW - 60), QUOTE, NOW, false))
                .containsExactly("intent expired 60s ago");
    }

    @Test
    void blocksTooMuchSlippage() {
        BigInteger fivePercentUnder = QUOTE.multiply(BigInteger.valueOf(95)).divide(BigInteger.valueOf(100));
        assertThat(policy.check(intent(ONE, fivePercentUnder, NOW + 300), QUOTE, NOW, false))
                .containsExactly("minAmountOut allows 5.00% slippage below the current quote; policy max is 1.00%");
    }

    @Test
    void blocksAReplayedNonce() {
        assertThat(policy.check(intent(ONE, MIN_OUT, NOW + 300), QUOTE, NOW, true))
                .containsExactly("nonce 7 was already used (replay)");
    }

    @Test
    void wrapsNativeBnbOnlyIntoWbnbAndUnderTheBnbCap() {
        assertThat(policy.check(new SwapIntent(SwapIntent.NATIVE, WBNB, ONE, ONE, BigInteger.ONE, NOW + 300, false), ONE, NOW, false))
                .isEmpty();
        BigInteger five = ONE.multiply(BigInteger.valueOf(5));
        assertThat(policy.check(new SwapIntent(SwapIntent.NATIVE, WBNB, five, five, BigInteger.ONE, NOW + 300, false), five, NOW, false))
                .containsExactly("amountIn 5 BNB exceeds the per-trade cap of 2 BNB");
        assertThat(policy.check(new SwapIntent(SwapIntent.NATIVE, USDT, ONE, ONE, BigInteger.ONE, NOW + 300, false), null, NOW, false))
                .containsExactly("native BNB can only be wrapped into WBNB");
        assertThat(policy.update(new Policy(100, Map.of("bnb", new BigDecimal("0.5")), null)).perTradeCap())
                .containsEntry("BNB", new BigDecimal("0.5"));
    }

    @Test
    void ownerCanRaiseTheCapButOnlyWithValidValues() {
        policy.update(new Policy(100, Map.of("wbnb", new BigDecimal("10"), "USDT", new BigDecimal("1000")), null));
        assertThat(policy.check(intent(ONE.multiply(BigInteger.valueOf(5)), MIN_OUT, NOW + 300), QUOTE, NOW, false)).isEmpty();

        assertThatThrownBy(() -> policy.update(new Policy(100, Map.of("DOGE", BigDecimal.ONE), null)))
                .hasMessage("DOGE is not on the token allowlist");
        assertThatThrownBy(() -> policy.update(new Policy(100, Map.of("WBNB", new BigDecimal("-1")), null)))
                .hasMessage("the cap for WBNB must be zero or more");
        assertThatThrownBy(() -> policy.update(new Policy(20_000, Map.of(), null))).hasMessage("maxSlippageBps must be between 0 and 10000");
        assertThatThrownBy(() -> policy.update(new Policy(100, Map.of(), "fastest")))
                .hasMessage("routing must be one of [best, split, competition]");
        assertThat(policy.policy().perTradeCap()).containsEntry("WBNB", new BigDecimal("10"));   // rejected edits change nothing
        assertThat(policy.policy().routing()).isEqualTo("best");   // left out: unchanged
        assertThat(policy.update(new Policy(100, Map.of(), " Competition")).routing()).isEqualTo("competition");
    }
}
