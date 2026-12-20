package com.agentwallet;

import com.fasterxml.jackson.annotation.JsonFormat;
import java.math.BigInteger;
import java.util.regex.Pattern;

/**
 * What the agent commits to, signed as EIP-712 typed data. Amounts are raw token units.
 * Big integers travel as JSON strings so no client rounds them through a double.
 * allowPartialFill: fill only the parts that pay at least minAmountOut / amountIn and keep the rest. False
 * (also when the field is missing) means all of it at minAmountOut or more, or nothing.
 * tokenIn {@link #NATIVE} is the wallet's native BNB, which can only be wrapped into WBNB, 1 WBNB per BNB.
 */
public record SwapIntent(
        String tokenIn,
        String tokenOut,
        @JsonFormat(shape = JsonFormat.Shape.STRING) BigInteger amountIn,
        @JsonFormat(shape = JsonFormat.Shape.STRING) BigInteger minAmountOut,
        @JsonFormat(shape = JsonFormat.Shape.STRING) BigInteger nonce,
        long deadline,
        boolean allowPartialFill) {

    /** The usual placeholder address for a chain's native coin; no contract lives there. */
    public static final String NATIVE = "0xEeeeeEeeeEeEeeEeEeEeeEEEeeeeEeeeeeeeEEeE";

    private static final Pattern ADDRESS = Pattern.compile("0x[0-9a-fA-F]{40}");

    public SwapIntent {
        address("tokenIn", tokenIn);
        address("tokenOut", tokenOut);
        uint256("amountIn", amountIn);
        uint256("minAmountOut", minAmountOut);
        uint256("nonce", nonce);
        if (deadline < 0) throw new IllegalArgumentException("deadline must be a unix timestamp");
    }

    private static void address(String field, String value) {
        if (value == null || !ADDRESS.matcher(value).matches()) {
            throw new IllegalArgumentException(field + " must be a 0x-prefixed 20-byte address");
        }
    }

    private static void uint256(String field, BigInteger value) {
        if (value == null || value.signum() < 0 || value.bitLength() > 256) {
            throw new IllegalArgumentException(field + " must be a uint256");
        }
    }
}
