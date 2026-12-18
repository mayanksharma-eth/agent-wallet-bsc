package com.agentwallet;

import com.agentwallet.WalletProperties.Dex;
import com.agentwallet.WalletProperties.Dex.Kind;
import java.math.BigInteger;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.Address;
import org.web3j.abi.datatypes.DynamicArray;
import org.web3j.abi.datatypes.DynamicBytes;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.StaticStruct;
import org.web3j.abi.datatypes.generated.Uint160;
import org.web3j.abi.datatypes.generated.Uint24;
import org.web3j.abi.datatypes.generated.Uint256;
import org.web3j.abi.datatypes.generated.Uint32;
import org.web3j.utils.Numeric;

/** Every DEX in wallet.dexes: single-pool quotes and swap calldata. No other router is ever quoted, approved or called. */
@Component
public class Dexes {

    /** One pool: a DEX plus, for V3, its fee tier (0 for V2). */
    public record Route(Dex dex, int fee) {
        public String label() {
            return dex.kind() == Kind.V2 ? dex.name() : dex.name() + " " + fee / 10_000.0 + "%";
        }

        public String router() {
            return dex.router();
        }

        /** What the router is called with, for people reading the run. */
        public String function() {
            return switch (dex.kind()) {
                case V2 -> "swapExactTokensForTokens";
                case V3 -> "exactInputSingle";
                case V3_ROUTER02 -> "multicall(deadline, [exactInputSingle])";
            };
        }
    }

    /** QuoterV2.QuoteExactInputSingleParams(tokenIn, tokenOut, amountIn, fee, sqrtPriceLimitX96): same on PancakeSwap and Uniswap. */
    public static class QuoteExactInputSingleParams extends StaticStruct {
        public QuoteExactInputSingleParams(String tokenIn, String tokenOut, BigInteger amountIn, int fee) {
            super(new Address(tokenIn), new Address(tokenOut), new Uint256(amountIn), new Uint24(fee),
                    new Uint160(BigInteger.ZERO));
        }
    }

    /**
     * PancakeSwap SwapRouter (v3) ExactInputSingleParams(tokenIn, tokenOut, fee, recipient, deadline, amountIn,
     * amountOutMinimum, sqrtPriceLimitX96). Selector 0x414bf389, checked against the deployed router.
     */
    public static class ExactInputSingleParams extends StaticStruct {
        public ExactInputSingleParams(String tokenIn, String tokenOut, int fee, String recipient, long deadline,
                                      BigInteger amountIn, BigInteger minOut) {
            super(new Address(tokenIn), new Address(tokenOut), new Uint24(fee), new Address(recipient),
                    new Uint256(deadline), new Uint256(amountIn), new Uint256(minOut), new Uint160(BigInteger.ZERO));
        }
    }

    /**
     * Uniswap SwapRouter02 IV3SwapRouter.ExactInputSingleParams(tokenIn, tokenOut, fee, recipient, amountIn,
     * amountOutMinimum, sqrtPriceLimitX96): no deadline field. Selector 0x04e45aaf.
     */
    public static class ExactInputSingleParams02 extends StaticStruct {
        public ExactInputSingleParams02(String tokenIn, String tokenOut, int fee, String recipient,
                                        BigInteger amountIn, BigInteger minOut) {
            super(new Address(tokenIn), new Address(tokenOut), new Uint24(fee), new Address(recipient),
                    new Uint256(amountIn), new Uint256(minOut), new Uint160(BigInteger.ZERO));
        }
    }

    private static final Logger log = LoggerFactory.getLogger(Dexes.class);

    private final Chain chain;
    private final List<Route> routes;

    public Dexes(Chain chain, WalletProperties props) {
        this.chain = chain;
        this.routes = props.dexes().stream().flatMap(d -> d.fees().stream().map(fee -> new Route(d, fee))).toList();
    }

    public List<Route> routes() {
        return routes;
    }

    /**
     * amountOut for amountIn through one pool, or null when the pool doesn't exist, has no liquidity, reverts or
     * doesn't answer in time (a cold fork fetches every tick a big quote crosses from upstream).
     */
    public BigInteger quote(Route r, String tokenIn, String tokenOut, BigInteger amountIn) {
        try {
            return quoteOrThrow(r, tokenIn, tokenOut, amountIn);
        } catch (RuntimeException e) {
            log.warn("{} skipped: quote failed: {}", r.label(), e.getMessage());
            return null;
        }
    }

    private BigInteger quoteOrThrow(Route r, String tokenIn, String tokenOut, BigInteger amountIn) {
        Function fn = r.dex().kind() == Kind.V2
                ? new Function("getAmountsOut", List.of(new Uint256(amountIn), path(tokenIn, tokenOut)),
                        List.of(new TypeReference<DynamicArray<Uint256>>() {}))
                : new Function("quoteExactInputSingle", List.of(new QuoteExactInputSingleParams(tokenIn, tokenOut, amountIn, r.fee())),
                        List.of(new TypeReference<Uint256>() {}, new TypeReference<Uint160>() {},
                                new TypeReference<Uint32>() {}, new TypeReference<Uint256>() {}));
        BigInteger out = chain.call(r.dex().kind() == Kind.V2 ? r.router() : r.dex().quoter(), fn).map(o -> {
            if (r.dex().kind() != Kind.V2) return (BigInteger) o.get(0).getValue();
            @SuppressWarnings("unchecked")
            List<Uint256> amounts = ((DynamicArray<Uint256>) o.get(0)).getValue();
            return amounts.get(amounts.size() - 1).getValue();
        }).orElse(null);
        return out == null || out.signum() == 0 ? null : out;
    }

    /** Calldata for one leg. minOut and deadline are enforced by the router on-chain. */
    public String swapCalldata(Route r, String tokenIn, String tokenOut, BigInteger amountIn, BigInteger minOut,
                               long deadline, String recipient) {
        Function fn = switch (r.dex().kind()) {
            case V2 -> new Function("swapExactTokensForTokens", List.of(new Uint256(amountIn), new Uint256(minOut),
                    path(tokenIn, tokenOut), new Address(recipient), new Uint256(deadline)), List.of());
            case V3 -> new Function("exactInputSingle", List.of(new ExactInputSingleParams(tokenIn, tokenOut, r.fee(),
                    recipient, deadline, amountIn, minOut)), List.of());
            case V3_ROUTER02 -> {
                String swap = FunctionEncoder.encode(new Function("exactInputSingle", List.of(new ExactInputSingleParams02(
                        tokenIn, tokenOut, r.fee(), recipient, amountIn, minOut)), List.of()));
                yield new Function("multicall", List.of(new Uint256(deadline),
                        new DynamicArray<>(DynamicBytes.class, new DynamicBytes(Numeric.hexStringToByteArray(swap)))), List.of());
            }
        };
        return FunctionEncoder.encode(fn);
    }

    private static DynamicArray<Address> path(String tokenIn, String tokenOut) {
        return new DynamicArray<>(Address.class, new Address(tokenIn), new Address(tokenOut));
    }
}
