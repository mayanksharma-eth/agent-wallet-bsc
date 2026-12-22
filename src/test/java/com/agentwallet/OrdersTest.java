package com.agentwallet;

import static com.agentwallet.Order.Direction.ABOVE;
import static com.agentwallet.Order.Direction.BELOW;
import static com.agentwallet.TestProps.ANVIL0;
import static com.agentwallet.TestProps.ONE;
import static com.agentwallet.TestProps.USDT;
import static com.agentwallet.TestProps.WBNB;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.agentwallet.Dexes.Route;
import com.agentwallet.Orders.OrderRequest;
import com.agentwallet.Solver.Leg;
import com.agentwallet.WalletProperties.Dex;
import com.agentwallet.WalletProperties.Token;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

/** What people say ↔ what is signed, and the fill calldata. No chain: the contract's own checks are in contracts/test. */
class OrdersTest {

    private static final Token W = new Token(WBNB, 18), U = new Token(USDT, 18);
    private static final String POOL = "0x172fcD41E0913e95784454622d1c3724f546f849";

    @Test
    void directionFollowsWhichTokensPriceMoves() {
        // The signed price is tokenOut per tokenIn. Selling WBNB for USDT, it is WBNB's price; buying WBNB, its inverse.
        assertThat(Orders.direction(true, true)).isEqualTo(ABOVE);    // sell WBNB if WBNB rises to 600
        assertThat(Orders.direction(true, false)).isEqualTo(BELOW);   // sell WBNB if WBNB drops to 400: a stop-loss
        assertThat(Orders.direction(false, false)).isEqualTo(ABOVE);  // buy WBNB with USDT if WBNB drops to 500
        assertThat(Orders.direction(false, true)).isEqualTo(BELOW);   // buy WBNB with USDT if WBNB rises to 600
    }

    @Test
    void sellingOnADropIsRefusedAsALimitOrder() throws Exception {
        var orders = new Orders(TestProps.props(), null, null, null, null);   // no chain: the refusal comes before any read
        assertThatThrownBy(() -> orders.draft(new OrderRequest("LIMIT", "WBNB", "USDT", "1", "WBNB", "drops", null, "10", null, null)))
                .hasMessageContaining("selling WBNB when its price drops is a stop-loss").hasMessageContaining("STOP_LOSS");
        // the same words as a stop-loss, and the limit orders people do mean, get past it (and fail on the missing trigger)
        for (var ok : List.of(List.of("STOP_LOSS", "WBNB", "USDT", "drops"), List.of("LIMIT", "WBNB", "USDT", "rises"),
                List.of("LIMIT", "USDT", "WBNB", "drops"))) {
            assertThatThrownBy(() -> orders.draft(new OrderRequest(ok.get(0), ok.get(1), ok.get(2), "1", "WBNB", ok.get(3), null, null, null, null)))
                    .hasMessageContaining("give exactly one of triggerPrice");
        }
    }

    @Test
    void signedPriceIsTokenOutPerTokenInEvenWhenThePricedTokenIsTokenOut() {
        assertThat(Orders.signedPrice(W, U, true, new BigDecimal("500"))).isEqualTo(new BigInteger("500").multiply(ONE));
        // "WBNB at 500 USDT" on a USDT → WBNB order is 0.002 WBNB per USDT
        assertThat(Orders.signedPrice(U, W, false, new BigDecimal("500"))).isEqualTo(new BigInteger("2000000000000000"));
        assertThat(Orders.signedPrice(W, new Token(USDT, 6), true, new BigDecimal("500"))).isEqualTo(new BigInteger("500000000"));
    }

    @Test
    void minOutIsSlippageUnderTheTriggerPrice() {
        assertThat(Orders.minOut(ONE, new BigInteger("500").multiply(ONE), 300)).isEqualTo(new BigInteger("485").multiply(ONE));
    }

    @Test
    void triggerIsMetAtOrBeyondThePriceInItsDirection() {
        Order above = order(WBNB, USDT, ABOVE, 500), below = order(WBNB, USDT, BELOW, 500);
        assertThat(Orders.met(above, price(500))).isTrue();
        assertThat(Orders.met(above, price(499))).isFalse();
        assertThat(Orders.met(below, price(500))).isTrue();
        assertThat(Orders.met(below, price(501))).isFalse();
    }

    @Test
    void summaryShowsTheHumanOrderNextToTheSignedOne() {
        var sell = Orders.summary(new Order(ANVIL0, WBNB, ONE, BigInteger.ONE, 1797699881L, Order.Type.STOP_LOSS, USDT,
                Orders.minOut(ONE, price(440), 300), POOL, price(440), BELOW), TestProps.props());
        assertThat(sell.get("order")).isEqualTo("Stop-loss: sell 1 WBNB for USDT if WBNB drops to 440 USDT");
        assertThat(sell.get("signed")).isEqualTo("fill when the 10-min TWAP of USDT per WBNB is at or below 440 "
                + "(direction BELOW, triggerPrice 440000000000000000000)");
        assertThat(sell.get("minOut")).isEqualTo("426.8 USDT (3% under the trigger price)");

        BigInteger p = Orders.signedPrice(U, W, false, new BigDecimal("500"));
        var buy = Orders.summary(new Order(ANVIL0, USDT, ONE.multiply(BigInteger.valueOf(500)), BigInteger.ONE, 1797699881L,
                Order.Type.LIMIT, WBNB, Orders.minOut(ONE.multiply(BigInteger.valueOf(500)), p, 100), POOL, p,
                Orders.direction(false, false)), TestProps.props());
        assertThat(buy.get("order")).isEqualTo("Limit: buy WBNB with 500 USDT if WBNB drops to 500 USDT");
        assertThat(buy.get("signed")).isEqualTo("fill when the 30-min TWAP of WBNB per USDT is at or above 0.002 "
                + "(direction ABOVE, triggerPrice 2000000000000000)");
        assertThat(buy.get("minOut")).isEqualTo("0.99 WBNB (1% under the trigger price)");
    }

    /** The same call encoded by `cast calldata`. */
    @Test
    void fillCalldataMatchesFoundry() {
        var order = new Order(ANVIL0, WBNB, ONE, BigInteger.valueOf(1234567), 1797699881L, Order.Type.STOP_LOSS, USDT,
                new BigInteger("428000000000000000000"), POOL, new BigInteger("441657523451238738775"), BELOW);
        var pcsV3 = new Route(new Dex("PancakeSwap V3", Dex.Kind.V3, "0x1b81D678ffb9C0263b24A97847620C99d213eB14", null, List.of(100)), 100);
        var pcsV2 = new Route(new Dex("PancakeSwap V2", Dex.Kind.V2, "0x10ED43C718714eb63d5aA57B78B54704E256024E", null, null), 0);
        String calldata = Orders.fillCalldata(order, "0xabcd", List.of(
                new Leg(pcsV3, new BigInteger("600000000000000000"), BigInteger.ZERO),
                new Leg(pcsV2, new BigInteger("400000000000000000"), BigInteger.ZERO)));
        assertThat(calldata).isEqualTo("0x519ad531"
                + "000000000000000000000000f39fd6e51aad88f6f4ce6ab8827279cfffb92266000000000000000000000000bb4cdb9cbd36b01bd1cbaebf2de08d9173bc095c"
                + "0000000000000000000000000000000000000000000000000de0b6b3a7640000000000000000000000000000000000000000000000000000000000000012d687"
                + "000000000000000000000000000000000000000000000000000000006b26b929000000000000000000000000000000000000000000000000000000000000000"
                + "100000000000000000000000055d398326f99059ff775485246999027b319795500000000000000000000000000000000000000000000001733b1745bdb30000"
                + "0000000000000000000000000172fcd41e0913e95784454622d1c3724f546f849000000000000000000000000000000000000000000000017f13ab993b9d6eb5"
                + "7000000000000000000000000000000000000000000000000000000000000000100000000000000000000000000000000000000000000000000000000000001a"
                + "000000000000000000000000000000000000000000000000000000000000001e00000000000000000000000000000000000000000000000000000000000000002"
                + "abcd000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000"
                + "20000000000000000000000001b81d678ffb9c0263b24a97847620c99d213eb1400000000000000000000000000000000000000000000000000000000000000640"
                + "000000000000000000000000000000000000000000000000853a0d2313c000000000000000000000000000010ed43c718714eb63d5aa57b78b54704e256024e000"
                + "0000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000058d15e176280000");
    }

    private static BigInteger price(long usdtPerWbnb) {
        return BigInteger.valueOf(usdtPerWbnb).multiply(ONE);
    }

    private static Order order(String in, String out, Order.Direction d, long trigger) {
        return new Order(ANVIL0, in, ONE, BigInteger.ONE, 1797699881L, Order.Type.LIMIT, out, BigInteger.ONE, POOL, price(trigger), d);
    }
}
