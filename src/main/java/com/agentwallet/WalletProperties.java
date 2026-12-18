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
        Pancake pancake,
        Map<String, Token> tokens,
        Policy policy) {

    public record Pancake(String v2Router, String v3Quoter, String v3Router, List<Integer> v3Fees) {}

    public record Policy(int maxSlippageBps, Map<String, BigDecimal> perTradeCap) {}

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
