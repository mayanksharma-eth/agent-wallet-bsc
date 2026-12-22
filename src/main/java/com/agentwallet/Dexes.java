package com.agentwallet;

import com.agentwallet.WalletProperties.Dex;
import com.agentwallet.WalletProperties.Dex.Kind;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.Address;
import org.web3j.abi.datatypes.DynamicArray;
import org.web3j.abi.datatypes.DynamicBytes;
import org.web3j.abi.datatypes.DynamicStruct;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.StaticStruct;
import org.web3j.abi.datatypes.generated.Uint160;
import org.web3j.abi.datatypes.generated.Uint24;
import org.web3j.abi.datatypes.generated.Uint256;
import org.web3j.abi.datatypes.generated.Uint32;
import org.web3j.utils.Numeric;

/**
 * Every DEX in wallet.dexes: quotes and swap calldata, through one pool or two pools of the same DEX via a hub token.
 * No other router is ever quoted, approved or called.
 */
@Component
public class Dexes {

    /** The middle of a two-hop route: tokenIn → token → tokenOut, the second pool at fee (0 for V2). */
    public record Hop(String symbol, String token, int fee) {}

    /** One pool: a DEX plus, for V3, its fee tier (0 for V2). With via, two pools of that DEX in one router call. */
    public record Route(Dex dex, int fee, Hop via) {
        public Route(Dex dex, int fee) {
            this(dex, fee, null);
        }

        /** "PancakeSwap V3 0.05%", or "PancakeSwap V3 via WBNB (0.25%, 0.05%)": always starts with the DEX's name. */
        public String label() {
            if (via == null) return dex.kind() == Kind.V2 ? dex.name() : dex.name() + " " + percent(fee);
            return dex.name() + " via " + via.symbol() + (dex.kind() == Kind.V2 ? "" : " (" + percent(fee) + ", " + percent(via.fee()) + ")");
        }

        public String router() {
            return dex.router();
        }

        /** What the router is called with, for people reading the run. */
        public String function() {
            String v3 = via == null ? "exactInputSingle" : "exactInput";
            return switch (dex.kind()) {
                case V2 -> "swapExactTokensForTokens";
                case V3 -> v3;
                case V3_ROUTER02 -> "multicall(deadline, [" + v3 + "])";
            };
        }

        private static String percent(int fee) {
            return fee / 10_000.0 + "%";
        }
    }

    // ponytail: BSC's two deepest hubs, hard-coded; a config list if another chain needs other ones
    private static final List<String> HUBS = List.of("WBNB", "USDT");

    /** QuoterV2.QuoteExactInputSingleParams(tokenIn, tokenOut, amountIn, fee, sqrtPriceLimitX96): same on PancakeSwap and Uniswap. */
    public static class QuoteExactInputSingleParams extends StaticStruct {
        public QuoteExactInputSingleParams(String tokenIn, String tokenOut, BigInteger amountIn, int fee, BigInteger sqrtPriceLimitX96) {
            super(new Address(tokenIn), new Address(tokenOut), new Uint256(amountIn), new Uint24(fee),
                    new Uint160(sqrtPriceLimitX96));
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

    // TickMath bounds: a sqrtPriceLimitX96 outside them makes the quoter revert.
    private static final BigInteger MIN_SQRT_RATIO = new BigInteger("4295128739");
    private static final BigInteger MAX_SQRT_RATIO = new BigInteger("1461446703485210103287273052203988822378723970342");

    private final Chain chain;
    private final WalletProperties props;
    private final List<Route> routes;
    private final Map<String, String> factories = new ConcurrentHashMap<>();   // quoter -> its factory

    public Dexes(Chain chain, WalletProperties props) {
        this.chain = chain;
        this.props = props;
        this.routes = props.dexes().stream().flatMap(d -> d.fees().stream().map(fee -> new Route(d, fee))).toList();
    }

    /** Every single pool. MandateOrders fills only these. */
    public List<Route> routes() {
        return routes;
    }

    /**
     * Every single pool, plus one two-hop route per DEX and hub: tokenIn → hub → tokenOut through the fee tiers that pay
     * most for amountIn, the first hop chosen first. A thin or missing direct pool then still has a way through.
     */
    public List<Route> routes(String tokenIn, String tokenOut, BigInteger amountIn) {
        var hubs = HUBS.stream().filter(h -> props.token(h) != null).map(h -> props.token(h).address())
                .filter(h -> !h.equalsIgnoreCase(tokenIn) && !h.equalsIgnoreCase(tokenOut)).toList();
        var hops = props.dexes().stream().flatMap(d -> hubs.stream().map(h -> Map.entry(d, h))).toList().parallelStream()
                .map(e -> hop(e.getKey(), e.getValue(), tokenIn, tokenOut, amountIn)).filter(Objects::nonNull).toList();
        return Stream.concat(routes.stream(), hops.stream()).toList();
    }

    private Route hop(Dex d, String hub, String tokenIn, String tokenOut, BigInteger amountIn) {
        Map.Entry<Integer, BigInteger> first = best(d, tokenIn, hub, amountIn);
        Map.Entry<Integer, BigInteger> second = first == null ? null : best(d, hub, tokenOut, first.getValue());
        return second == null ? null : new Route(d, first.getKey(), new Hop(props.symbol(hub), hub, second.getKey()));
    }

    /** The fee tier of d that pays most for amountIn of tokenIn, and what it pays; null when no pool can take it. */
    private Map.Entry<Integer, BigInteger> best(Dex d, String tokenIn, String tokenOut, BigInteger amountIn) {
        Map.Entry<Integer, BigInteger> best = null;
        for (int fee : d.fees()) {
            BigInteger o = quote(new Route(d, fee), tokenIn, tokenOut, amountIn);
            if (o != null && (best == null || o.compareTo(best.getValue()) > 0)) best = Map.entry(fee, o);
        }
        return best;
    }

    /**
     * amountOut for amountIn through one pool, or null when the pool doesn't exist, has no liquidity, reverts or
     * doesn't answer in time (a cold fork fetches every tick a big quote crosses from upstream).
     */
    public BigInteger quote(Route r, String tokenIn, String tokenOut, BigInteger amountIn) {
        if (r.via() != null) {   // two pools in a row quote exactly what the router's path pays: each hop feeds the next
            BigInteger mid = quote(new Route(r.dex(), r.fee()), tokenIn, r.via().token(), amountIn);
            return mid == null ? null : quote(new Route(r.dex(), r.via().fee()), r.via().token(), tokenOut, mid);
        }
        try {
            return quoteOrThrow(r, tokenIn, tokenOut, amountIn);
        } catch (RuntimeException e) {
            log.warn("{} skipped: quote failed: {}", r.label(), e.getMessage());
            return null;
        }
    }

    private BigInteger quoteOrThrow(Route r, String tokenIn, String tokenOut, BigInteger amountIn) {
        BigInteger limit = r.dex().kind() == Kind.V2 ? null : priceLimit(r, tokenIn, tokenOut);
        if (r.dex().kind() != Kind.V2 && limit == null) return null;   // no such pool
        Function fn = r.dex().kind() == Kind.V2
                ? new Function("getAmountsOut", List.of(new Uint256(amountIn), path(tokenIn, tokenOut)),
                        List.of(new TypeReference<DynamicArray<Uint256>>() {}))
                : new Function("quoteExactInputSingle", List.of(new QuoteExactInputSingleParams(tokenIn, tokenOut, amountIn, r.fee(), limit)),
                        List.of(new TypeReference<Uint256>() {}, new TypeReference<Uint160>() {},
                                new TypeReference<Uint32>() {}, new TypeReference<Uint256>() {}));
        BigInteger out = chain.call(r.dex().kind() == Kind.V2 ? r.router() : r.dex().quoter(), fn).map(o -> {
            if (r.dex().kind() != Kind.V2) {
                // Stopped at the limit: the pool can't take amountIn without moving its price 2x, and the output
                // covers only part of the input. Not a quote for this trade, so the pool is skipped.
                return limit.equals(o.get(1).getValue()) ? null : (BigInteger) o.get(0).getValue();
            }
            @SuppressWarnings("unchecked")
            List<Uint256> amounts = ((DynamicArray<Uint256>) o.get(0)).getValue();
            return amounts.get(amounts.size() - 1).getValue();
        }).orElse(null);
        return out == null || out.signum() == 0 ? null : out;
    }

    /**
     * sqrtPriceLimitX96 at half or double the pool's current price, or null when the pool doesn't exist. Without a
     * limit, a quote through a nearly empty pool runs the price to the end of the tick range, reading thousands of
     * empty tick-bitmap words: minutes on a cold fork, during which the node mines nothing else.
     */
    private BigInteger priceLimit(Route r, String tokenIn, String tokenOut) {
        String factory = factories.computeIfAbsent(r.dex().quoter(), q -> chain.call(q,
                new Function("factory", List.of(), List.of(new TypeReference<Address>() {})))
                .map(o -> o.get(0).getValue().toString()).orElseThrow(() -> new IllegalStateException("quoter " + q + " has no factory()")));
        String pool = chain.call(factory, new Function("getPool", List.of(new Address(tokenIn), new Address(tokenOut), new Uint24(r.fee())),
                List.of(new TypeReference<Address>() {}))).map(o -> o.get(0).getValue().toString()).orElse(null);
        if (pool == null || Numeric.toBigInt(pool).signum() == 0) return null;
        BigInteger sqrtPrice = chain.call(pool, new Function("slot0", List.of(), List.of(new TypeReference<Uint160>() {})))
                .map(o -> (BigInteger) o.get(0).getValue()).orElse(null);
        if (sqrtPrice == null || sqrtPrice.signum() == 0) return null;
        // Selling token0 (the lower address) lowers the price token1/token0; selling token1 raises it. sqrt(2) = 1.41421356.
        boolean zeroForOne = Numeric.toBigInt(tokenIn).compareTo(Numeric.toBigInt(tokenOut)) < 0;
        BigInteger limit = zeroForOne ? sqrtPrice.multiply(BigInteger.valueOf(100_000_000)).divide(BigInteger.valueOf(141_421_356))
                : sqrtPrice.multiply(BigInteger.valueOf(141_421_356)).divide(BigInteger.valueOf(100_000_000));
        return limit.max(MIN_SQRT_RATIO.add(BigInteger.ONE)).min(MAX_SQRT_RATIO.subtract(BigInteger.ONE));
    }

    /** Calldata for one leg. minOut and deadline are enforced by the router on-chain. */
    public String swapCalldata(Route r, String tokenIn, String tokenOut, BigInteger amountIn, BigInteger minOut,
                               long deadline, String recipient) {
        if (r.via() != null) return FunctionEncoder.encode(hopCall(r, tokenIn, tokenOut, amountIn, minOut, deadline, recipient));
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

    /**
     * Two hops in one call. V2: swapExactTokensForTokens along [tokenIn, hub, tokenOut]. V3: exactInput with the packed
     * path tokenIn | fee | hub | fee | tokenOut; PancakeSwap's ExactInputParams(path, recipient, deadline, amountIn,
     * amountOutMinimum), selector 0xc04b8d59, and SwapRouter02's without the deadline, 0xb858183f, inside multicall.
     */
    private static Function hopCall(Route r, String tokenIn, String tokenOut, BigInteger amountIn, BigInteger minOut,
                                    long deadline, String recipient) {
        String hub = r.via().token();
        if (r.dex().kind() == Kind.V2) {
            return new Function("swapExactTokensForTokens", List.of(new Uint256(amountIn), new Uint256(minOut),
                    path(tokenIn, hub, tokenOut), new Address(recipient), new Uint256(deadline)), List.of());
        }
        var packed = new DynamicBytes(Numeric.hexStringToByteArray(Numeric.cleanHexPrefix(tokenIn) + "%06x".formatted(r.fee())
                + Numeric.cleanHexPrefix(hub) + "%06x".formatted(r.via().fee()) + Numeric.cleanHexPrefix(tokenOut)));
        if (r.dex().kind() == Kind.V3) {
            return new Function("exactInput", List.of(new DynamicStruct(packed, new Address(recipient), new Uint256(deadline),
                    new Uint256(amountIn), new Uint256(minOut))), List.of());
        }
        String swap = FunctionEncoder.encode(new Function("exactInput", List.of(new DynamicStruct(packed, new Address(recipient),
                new Uint256(amountIn), new Uint256(minOut))), List.of()));
        return new Function("multicall", List.of(new Uint256(deadline),
                new DynamicArray<>(DynamicBytes.class, new DynamicBytes(Numeric.hexStringToByteArray(swap)))), List.of());
    }

    private static DynamicArray<Address> path(String... tokens) {
        return new DynamicArray<>(Address.class, Arrays.stream(tokens).map(Address::new).toList());
    }
}
