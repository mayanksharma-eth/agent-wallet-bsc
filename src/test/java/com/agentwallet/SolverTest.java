package com.agentwallet;

import static com.agentwallet.TestProps.ONE;
import static org.assertj.core.api.Assertions.assertThat;

import com.agentwallet.Dexes.Route;
import com.agentwallet.Solver.Leg;
import com.agentwallet.Solver.Plan;
import com.agentwallet.WalletProperties.Dex;
import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Two equal constant-product pools on different DEXes, 1,000 WBNB and 440,000 USDT each. No network. */
class SolverTest {

    private static final Route PANCAKE = new Route(new Dex("PancakeSwap V2", Dex.Kind.V2, "0x01", null, null), 0);
    private static final Route UNISWAP = new Route(new Dex("Uniswap V2", Dex.Kind.V2, "0x02", null, null), 0);
    private static final BigInteger RESERVE_IN = ONE.multiply(BigInteger.valueOf(1_000));
    private static final BigInteger RESERVE_OUT = ONE.multiply(BigInteger.valueOf(440_000));

    private static Solver solver(long wbnb) {
        return solver(ONE.multiply(BigInteger.valueOf(wbnb)));
    }

    private static Solver solver(BigInteger amountIn) {
        return new Solver(List.of(PANCAKE, UNISWAP), amountIn,
                (r, in) -> RESERVE_OUT.multiply(in).divide(RESERVE_IN.add(in)));
    }

    private static BigInteger usdt(long n) {
        return ONE.multiply(BigInteger.valueOf(n));
    }

    @Test
    void aSmallTradeStaysInOnePoolBecauseASplitDoesNotPayForItsExtraLeg() {
        Plan win = Solver.winner(solver(ONE.divide(BigInteger.TEN)).bids("competition", null)).orElseThrow();   // 0.1 WBNB
        assertThat(win.legs()).hasSize(1);
        assertThat(win.solver()).isEqualTo("Single pool");
    }

    @Test
    void aLargeTradeSplitsAcrossDexesAndEveryWeiIsRouted() {
        List<Plan> bids = solver(100).bids("competition", null);
        assertThat(bids).extracting(Plan::solver)
                .containsExactly("Single pool", "PancakeSwap only", "Uniswap only", "Cross-DEX split");
        Plan win = Solver.winner(bids).orElseThrow();
        assertThat(win.solver()).isEqualTo("Cross-DEX split");
        assertThat(win.describe()).isEqualTo("PancakeSwap V2 50% + Uniswap V2 50%");
        assertThat(win.amountIn()).isEqualTo(usdt(100));
        assertThat(win.amountOut()).isGreaterThan(bids.get(0).amountOut().multiply(BigInteger.valueOf(104)).divide(BigInteger.valueOf(100)));
    }

    @Test
    void bestModeNeverSplits() {
        assertThat(solver(100).bids("best", null)).extracting(Plan::solver).containsExactly("Single pool");
    }

    @Test
    void aPartialFillTakesOnlyThePartsThatPayTheLimitPrice() {
        BigInteger minOut = usdt(42_500);   // 425 USDT per WBNB for 100 WBNB; the whole amount only gets ~419
        Plan win = Solver.winner(solver(100).bids("competition", minOut)).orElseThrow();
        assertThat(win.amountIn()).isEqualTo(usdt(40));   // 2 parts of 10 WBNB in each pool; a third would pay < 425
        for (Leg l : win.legs()) {
            assertThat(l.quotedOut().multiply(usdt(100))).isGreaterThanOrEqualTo(l.amountIn().multiply(minOut));
        }
    }

    @Test
    void nothingFillsAboveTheBestPrice() {
        assertThat(Solver.winner(solver(100).bids("competition", usdt(50_000)))).isEmpty();
    }
}
