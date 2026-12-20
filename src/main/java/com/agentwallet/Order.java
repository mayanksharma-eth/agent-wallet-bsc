package com.agentwallet;

import java.math.BigInteger;
import org.web3j.abi.datatypes.Address;
import org.web3j.abi.datatypes.StaticStruct;
import org.web3j.abi.datatypes.generated.Uint256;
import org.web3j.abi.datatypes.generated.Uint8;

/**
 * A limit or stop-loss order exactly as the user signs it: MandateOrders.Order. Amounts are raw token units.
 * triggerPrice is tokenOut per 1e18 of tokenIn, in raw units, compared with the oracle pool's TWAP in the
 * direction given. signer, tokenIn, amountIn, nonce and deadline go in Permit2's envelope, the rest in its witness.
 */
public record Order(String signer, String tokenIn, BigInteger amountIn, BigInteger nonce, long deadline, Type orderType,
                    String tokenOut, BigInteger minAmountOut, String oracle, BigInteger triggerPrice, Direction direction) {

    public enum Type { LIMIT, STOP_LOSS }

    /** ABOVE fills when the TWAP price is at or above triggerPrice, BELOW when it is at or below. */
    public enum Direction { ABOVE, BELOW }

    /** The Order tuple for MandateOrders' fill, triggered and twapPrice. Enums encode as their ordinal (uint8). */
    StaticStruct abi() {
        return new StaticStruct(new Address(signer), new Address(tokenIn), new Uint256(amountIn), new Uint256(nonce),
                new Uint256(deadline), new Uint8(orderType.ordinal()), new Address(tokenOut), new Uint256(minAmountOut),
                new Address(oracle), new Uint256(triggerPrice), new Uint8(direction.ordinal()));
    }
}
