package com.agentwallet;

import static java.math.BigInteger.ZERO;

import com.agentwallet.Dexes.Route;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.stream.Stream;

/**
 * Turns route quotes (one pool, or two pools of one DEX) into a fill plan. Solvers bid; the winner fills the most, then pays the most after
 * LEG_COST_BPS for every leg past the first. Pure: quotes come in through a function, so tests need no chain.
 */
final class Solver {

    /** The amount is handed out in this many equal parts. Partial fills are whole parts too. */
    static final int PARTS = 10;
    /** Each extra leg is one more approval and swap transaction, so a split has to pay this much more per leg to win. */
    static final int LEG_COST_BPS = 3;
    static final List<String> ROUTING = List.of("best", "split", "competition");

    record Leg(Route route, BigInteger amountIn, BigInteger quotedOut) {}

    record Plan(String solver, List<Leg> legs) {
        BigInteger amountIn() {
            return legs.stream().map(Leg::amountIn).reduce(ZERO, BigInteger::add);
        }

        BigInteger amountOut() {
            return legs.stream().map(Leg::quotedOut).reduce(ZERO, BigInteger::add);
        }

        BigInteger score() {
            long legCost = (long) LEG_COST_BPS * Math.max(0, legs.size() - 1);
            return amountOut().multiply(BigInteger.valueOf(10_000 - legCost)).divide(BigInteger.valueOf(10_000));
        }

        /** "PancakeSwap V3 0.01%", or "PancakeSwap V3 0.01% 70% + Uniswap V3 0.05% 30%". */
        String describe() {
            if (legs.size() == 1) return legs.get(0).route().label();
            BigInteger total = amountIn();
            return String.join(" + ", legs.stream().map(l -> l.route().label() + " " + share(l.amountIn(), total)).toList());
        }
    }

    private record Key(Route route, BigInteger amountIn) {}

    private final List<Route> routes;
    private final BigInteger amountIn;
    private final BiFunction<Route, BigInteger, BigInteger> quote;
    private final Map<Key, Optional<BigInteger>> memo = new HashMap<>();

    /** @param quote amountOut for amountIn through one pool, or null when the pool can't take it */
    Solver(List<Route> routes, BigInteger amountIn, BiFunction<Route, BigInteger, BigInteger> quote) {
        this.routes = routes;
        this.amountIn = amountIn;
        this.quote = quote;
    }

    /**
     * Asks every pool for the whole amount and for one part at the same time: on a cold fork each first quote can
     * take seconds, and every solver needs these. Later quotes are one pool at a time.
     */
    void prefetch() {
        // ponytail: blocking calls on the common pool; a dedicated executor if quotes ever run beside other parallel work
        var keys = routes.stream().flatMap(r -> Stream.of(new Key(r, amountIn), new Key(r, slice(1))))
                .distinct().filter(k -> !memo.containsKey(k)).toList();
        keys.parallelStream().map(k -> Map.entry(k, Optional.ofNullable(quote.apply(k.route(), k.amountIn())))).toList()
                .forEach(e -> memo.put(e.getKey(), e.getValue()));
    }

    List<Route> routes() {
        return routes;
    }

    /** Quote through one route, asked once per amount. */
    BigInteger out(Route r, BigInteger amount) {
        return memo.computeIfAbsent(new Key(r, amount), k -> Optional.ofNullable(quote.apply(r, amount))).orElse(null);
    }

    /**
     * Bids from the solvers the routing mode lets in, empty ones left out. best: one pool. split: also the cross-DEX
     * split. competition: also one solver per DEX family that splits only across its own pools.
     * @param minOut null to fill the whole amount; else fill only parts that pay at least minOut / amountIn
     */
    List<Plan> bids(String routing, BigInteger minOut) {
        prefetch();
        var bids = new ArrayList<Plan>();
        bids.add(single(minOut));
        if (routing.equals("competition")) {
            routes.stream().map(Solver::family).distinct().forEach(f ->
                    bids.add(split(f + " only", routes.stream().filter(r -> family(r).equals(f)).toList(), minOut)));
        }
        if (!routing.equals("best")) bids.add(split("Cross-DEX split", routes, minOut));
        bids.removeIf(p -> p.legs().isEmpty());
        return bids;
    }

    /** Fills the most, then pays the most after leg costs. Ties go to the earlier bid, so to fewer legs. */
    static Optional<Plan> winner(List<Plan> bids) {
        return bids.stream().max(Comparator.comparing(Plan::amountIn).thenComparing(Plan::score));
    }

    /** The one pool that pays most for the whole amount. With a limit it can't meet, the parts of it that do. */
    Plan single(BigInteger minOut) {
        Route best = null;
        BigInteger bestOut = null;
        for (Route r : routes) {
            BigInteger o = out(r, amountIn);
            if (o != null && (bestOut == null || o.compareTo(bestOut) > 0)) {
                best = r;
                bestOut = o;
            }
        }
        if (best != null && (minOut == null || bestOut.compareTo(minOut) >= 0)) {
            return new Plan("Single pool", List.of(new Leg(best, amountIn, bestOut)));
        }
        if (minOut == null) return new Plan("Single pool", List.of());
        if (best == null) {   // no pool takes the whole amount: start from the best price for one part
            for (Route r : routes) {
                BigInteger o = out(r, slice(1));
                if (o != null && (bestOut == null || o.compareTo(bestOut) > 0)) {
                    best = r;
                    bestOut = o;
                }
            }
        }
        return best == null ? new Plan("Single pool", List.of()) : split("Single pool", List.of(best), minOut);
    }

    /**
     * Greedy: each of the PARTS parts goes to the pool whose next part pays most. AMM output is concave in the
     * input, so this is the best split at this granularity. With minOut it stops at the first part that would pay
     * less than its share of minOut; every later part would pay less still, so the rest is left unfilled.
     */
    Plan split(String name, List<Route> pools, BigInteger minOut) {
        var parts = new LinkedHashMap<Route, Integer>();
        for (int n = 0; n < PARTS; n++) {
            Route pick = null;
            BigInteger gain = null, size = null;
            for (Route r : pools) {
                int k = parts.getOrDefault(r, 0);
                BigInteger next = out(r, slice(k + 1));
                if (next == null) continue;
                BigInteger g = next.subtract(k == 0 ? ZERO : out(r, slice(k)));
                if (gain == null || g.compareTo(gain) > 0) {
                    pick = r;
                    gain = g;
                    size = slice(k + 1).subtract(slice(k));
                }
            }
            if (pick == null) break;
            if (minOut != null && gain.multiply(amountIn).compareTo(minOut.multiply(size)) < 0) break;
            parts.merge(pick, 1, Integer::sum);
        }
        var legs = new ArrayList<Leg>();
        parts.forEach((r, k) -> legs.add(new Leg(r, slice(k), out(r, slice(k)))));
        legs.sort(Comparator.comparing(Leg::amountIn).reversed());
        if (parts.values().stream().mapToInt(Integer::intValue).sum() == PARTS && !legs.isEmpty()) {
            Leg top = legs.get(0);   // rounding leaves up to a few wei; the biggest leg takes them
            BigInteger dust = amountIn.subtract(legs.stream().map(Leg::amountIn).reduce(ZERO, BigInteger::add));
            legs.set(0, new Leg(top.route(), top.amountIn().add(dust), top.quotedOut()));
        }
        return new Plan(name, legs);
    }

    private BigInteger slice(int k) {
        return amountIn.multiply(BigInteger.valueOf(k)).divide(BigInteger.valueOf(PARTS));
    }

    /** First word of the DEX name: PancakeSwap V2 and V3 are one family. */
    static String family(Route r) {
        return r.dex().name().split(" ")[0];
    }

    static String share(BigInteger part, BigInteger total) {
        return part.multiply(BigInteger.valueOf(1000)).divide(total).add(BigInteger.valueOf(5)).divide(BigInteger.TEN) + "%";
    }
}
