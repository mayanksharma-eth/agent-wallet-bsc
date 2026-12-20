package com.agentwallet;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("wallet")
public record WalletProperties(
        String rpcUrl,
        long chainId,
        String privateKey,
        List<Dex> dexes,
        Map<String, Token> tokens,
        Policy policy,
        Orders orders) {

    /**
     * Limit and stop-loss orders, settled by the MandateOrders contract.
     * settlementRpcUrl: where solvers send fills: a private RPC, so a fill never waits in the public mempool.
     * solverKey: the solver's own key; it pays gas and can only route, never change a signed order.
     * stopLossTwapSeconds: the stop-loss oracle window, 300 to 600 (limit orders use 30 minutes).
     * stopLossSlippageBps / maxStopLossSlippageBps: default and largest floor below the trigger price for a stop-loss.
     * oraclePools: the deep V3 pools a trigger may read. The contract is deployed with this list and rejects any other.
     */
    public record Orders(String settlementRpcUrl, String solverKey, int stopLossTwapSeconds, int stopLossSlippageBps,
                         int maxStopLossSlippageBps, List<String> oraclePools) {}

    /**
     * One DEX the wallet may route through. Its router is the only contract the wallet approves or calls for it.
     * V2: a UniswapV2Router02-style router. V3: QuoterV2 plus a SwapRouter whose exactInputSingle takes a deadline
     * (PancakeSwap). V3_ROUTER02: QuoterV2 plus SwapRouter02, whose exactInputSingle has no deadline, so the swap is
     * wrapped in multicall(deadline, [swap]) (Uniswap on BSC).
     */
    public record Dex(String name, Kind kind, String router, String quoter, List<Integer> fees) {
        public enum Kind { V2, V3, V3_ROUTER02 }

        public List<Integer> fees() {
            return kind == Kind.V2 || fees == null ? List.of(0) : fees;
        }
    }

    /** routing: best (one pool), split (one pool or a split across pools, whichever pays more) or competition (every solver bids). */
    public record Policy(int maxSlippageBps, Map<String, BigDecimal> perTradeCap, String routing) {}

    public record Token(String address, int decimals) {

        public BigInteger toRaw(String amount) {
            try {
                return new BigDecimal(amount).movePointRight(decimals).toBigIntegerExact();
            } catch (ArithmeticException e) {
                throw new IllegalArgumentException("amount " + amount + " has more than " + decimals + " decimals");
            }
        }

        public BigDecimal toDecimal(BigInteger raw) {
            return new BigDecimal(raw, decimals);
        }

        public String format(BigInteger raw) {
            return toDecimal(raw).stripTrailingZeros().toPlainString();
        }
    }

    /** Configured symbol for a symbol or address, or null when the token is not on the allowlist. */
    public String symbol(String symbolOrAddress) {
        for (var e : tokens.entrySet()) {
            if (e.getKey().equalsIgnoreCase(symbolOrAddress) || e.getValue().address().equalsIgnoreCase(symbolOrAddress)) {
                return e.getKey();
            }
        }
        return null;
    }

    public Token token(String symbolOrAddress) {
        String symbol = symbol(symbolOrAddress);
        return symbol == null ? null : tokens.get(symbol);
    }
}
