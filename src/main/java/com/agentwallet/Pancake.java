package com.agentwallet;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Component;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.Address;
import org.web3j.abi.datatypes.DynamicArray;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.StaticStruct;
import org.web3j.abi.datatypes.generated.Uint160;
import org.web3j.abi.datatypes.generated.Uint24;
import org.web3j.abi.datatypes.generated.Uint256;
import org.web3j.abi.datatypes.generated.Uint32;

/** PancakeSwap V2 router and V3 QuoterV2/SwapRouter: single-hop quotes and swap calldata. */
@Component
public class Pancake {

    /** fee == 0 means V2. */
    public record Quote(String route, int fee, BigInteger amountOut) {}

    /** QuoterV2.QuoteExactInputSingleParams(tokenIn, tokenOut, amountIn, fee, sqrtPriceLimitX96). */
    public static class QuoteExactInputSingleParams extends StaticStruct {
        public QuoteExactInputSingleParams(String tokenIn, String tokenOut, BigInteger amountIn, int fee) {
            super(new Address(tokenIn), new Address(tokenOut), new Uint256(amountIn), new Uint24(fee),
                    new Uint160(BigInteger.ZERO));
        }
    }

    /**
     * SwapRouter (v3) ExactInputSingleParams(tokenIn, tokenOut, fee, recipient, deadline, amountIn,
     * amountOutMinimum, sqrtPriceLimitX96). Selector 0x414bf389, checked against the deployed router.
     */
    public static class ExactInputSingleParams extends StaticStruct {
        public ExactInputSingleParams(SwapIntent i, int fee, String recipient) {
            super(new Address(i.tokenIn()), new Address(i.tokenOut()), new Uint24(fee), new Address(recipient),
                    new Uint256(i.deadline()), new Uint256(i.amountIn()), new Uint256(i.minAmountOut()),
                    new Uint160(BigInteger.ZERO));
        }
    }

    private final Chain chain;
    private final WalletProperties.Pancake cfg;

    public Pancake(Chain chain, WalletProperties props) {
        this.chain = chain;
        this.cfg = props.pancake();
    }

    /** V2 plus every V3 fee tier that has a pool; routes that revert are skipped. */
    public List<Quote> quotes(String tokenIn, String tokenOut, BigInteger amountIn) {
        var quotes = new ArrayList<Quote>();
        chain.call(cfg.v2Router(), new Function("getAmountsOut",
                        List.of(new Uint256(amountIn), path(tokenIn, tokenOut)),
                        List.of(new TypeReference<DynamicArray<Uint256>>() {})))
                .ifPresent(out -> {
                    @SuppressWarnings("unchecked")
                    List<Uint256> amounts = ((DynamicArray<Uint256>) out.get(0)).getValue();
                    quotes.add(new Quote("V2", 0, amounts.get(amounts.size() - 1).getValue()));
                });
        for (int fee : cfg.v3Fees()) {
            chain.call(cfg.v3Quoter(), new Function("quoteExactInputSingle",
                            List.of(new QuoteExactInputSingleParams(tokenIn, tokenOut, amountIn, fee)),
                            List.of(new TypeReference<Uint256>() {}, new TypeReference<Uint160>() {},
                                    new TypeReference<Uint32>() {}, new TypeReference<Uint256>() {})))
                    .ifPresent(out -> quotes.add(new Quote("V3 " + fee / 10_000.0 + "%", fee, (BigInteger) out.get(0).getValue())));
        }
        quotes.removeIf(q -> q.amountOut().signum() == 0);
        return quotes;
    }

    public Optional<Quote> best(String tokenIn, String tokenOut, BigInteger amountIn) {
        return quotes(tokenIn, tokenOut, amountIn).stream().max(Comparator.comparing(Quote::amountOut));
    }

    public String router(Quote q) {
        return q.fee() == 0 ? cfg.v2Router() : cfg.v3Router();
    }

    /** Calldata for the router; minAmountOut and deadline come straight from the signed intent. */
    public String swapCalldata(Quote q, SwapIntent i, String recipient) {
        Function fn = q.fee() == 0
                ? new Function("swapExactTokensForTokens", List.of(new Uint256(i.amountIn()), new Uint256(i.minAmountOut()),
                        path(i.tokenIn(), i.tokenOut()), new Address(recipient), new Uint256(i.deadline())), List.of())
                : new Function("exactInputSingle", List.of(new ExactInputSingleParams(i, q.fee(), recipient)), List.of());
        return FunctionEncoder.encode(fn);
    }

    private static DynamicArray<Address> path(String tokenIn, String tokenOut) {
        return new DynamicArray<>(Address.class, new Address(tokenIn), new Address(tokenOut));
    }
}
