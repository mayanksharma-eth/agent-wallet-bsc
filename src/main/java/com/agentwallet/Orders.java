package com.agentwallet;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.agentwallet.Order.Direction;
import com.agentwallet.Solver.Leg;
import com.agentwallet.Store.OrderRow;
import com.agentwallet.WalletProperties.Token;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.Address;
import org.web3j.abi.datatypes.Bool;
import org.web3j.abi.datatypes.DynamicArray;
import org.web3j.abi.datatypes.DynamicBytes;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.StaticStruct;
import org.web3j.abi.datatypes.generated.Uint128;
import org.web3j.abi.datatypes.generated.Uint24;
import org.web3j.abi.datatypes.generated.Uint256;
import org.web3j.abi.datatypes.generated.Uint32;
import org.web3j.abi.datatypes.generated.Uint8;
import org.web3j.crypto.Hash;
import org.web3j.protocol.core.DefaultBlockParameterName;
import org.web3j.protocol.core.DefaultBlockParameterNumber;
import org.web3j.protocol.core.Request;
import org.web3j.protocol.core.methods.request.EthFilter;
import org.web3j.protocol.core.methods.response.EthLog;
import org.web3j.protocol.core.methods.response.Log;
import org.web3j.protocol.core.methods.response.VoidResponse;
import org.web3j.protocol.http.HttpService;
import org.web3j.utils.Numeric;

/**
 * Limit and stop-loss orders, the user's side: draft (no signature), sign (the user's click, never an agent tool),
 * cancel, list, and an indexer that records what the chain says happened. Solvers fill orders separately
 * ({@link OrderSolver}); every check that protects the user runs in the MandateOrders contract.
 */
@Service
public class Orders {

    /** Arachnid's deterministic deployer, on BSC and most chains: the contract gets the same address after every re-fork. */
    static final String CREATE2_DEPLOYER = "0x4e59b44847b379578588920cA78FbF26c0B4956C";
    static final String FILLED_TOPIC = Hash.sha3String("Filled(address,uint256,address,uint256,uint256)");
    static final int LIMIT_TWAP_SECONDS = 1800;
    static final int DEFAULT_EXPIRY_HOURS = 168;
    static final int MAX_EXPIRY_HOURS = 720;
    private static final Set<String> STABLES = Set.of("USDT", "USDC", "BUSD");
    private static final List<String> OPEN = List.of("OPEN", "TRIGGERED");
    private static final BigInteger BPS = BigInteger.valueOf(10_000);
    private static final BigInteger E18 = BigInteger.TEN.pow(18);
    private static final MathContext MC = new MathContext(40);
    private static final Logger log = LoggerFactory.getLogger(Orders.class);

    /**
     * What the user asked for, before it becomes an Order. amount is token units or a share of the balance ("50%").
     * The trigger is the price of priceToken (tokenIn or tokenOut) in the other token: it fills when that price
     * "rises" or "drops" to triggerPrice, or by triggerChangePercent from the current TWAP. Exactly one of the two.
     */
    public record OrderRequest(String orderType, String tokenIn, String tokenOut, String amount, String priceToken,
                               String direction, String triggerPrice, String triggerChangePercent, Integer slippageBps,
                               Integer expiresInHours) {}

    /** An order for people: status, and a summary derived only from the fields that are (or will be) signed. */
    public record OrderView(long id, String status, String orderType, Map<String, String> summary, String txHash,
                            String realizedOut, String reasons, Instant updatedAt) {}

    /** The trigger read on-chain: whether it is met, and the TWAP price it was judged on (tokenOut per 1e18 tokenIn). */
    public record Twap(boolean met, BigInteger price) {}

    private final WalletProperties props;
    private final Chain chain;
    private final IntentSigner signer;
    private final PolicyEngine policy;
    private final Store store;
    private final String rpcUrl;
    private final String initcode;
    private final String settlement;
    private final Map<String, List<String>> poolTokens = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();

    public Orders(WalletProperties props, Chain chain, IntentSigner signer, PolicyEngine policy, Store store) throws IOException {
        this.props = props;
        this.chain = chain;
        this.signer = signer;
        this.policy = policy;
        this.store = store;
        this.rpcUrl = props.rpcUrl();
        int window = props.orders().stopLossTwapSeconds();
        if (window < 300 || window > 600) throw new IllegalStateException("wallet.orders.stop-loss-twap-seconds must be 300 to 600");
        String bytecode = new String(new ClassPathResource("MandateOrders.bin").getInputStream().readAllBytes(), UTF_8).trim();
        String args = FunctionEncoder.encodeConstructor(List.of(new Address(IntentSigner.PERMIT2), new Uint32(window),
                new DynamicArray<>(Address.class, props.dexes().stream().map(d -> new Address(d.router())).toList()),
                new DynamicArray<>(Uint8.class, props.dexes().stream().map(d -> new Uint8(d.kind().ordinal() + 1)).toList()),
                new DynamicArray<>(Address.class, props.orders().oraclePools().stream().map(Address::new).toList())));
        this.initcode = Numeric.cleanHexPrefix(bytecode) + args;
        this.settlement = create2Address(CREATE2_DEPLOYER, initcode);
        log.info("MandateOrders at {} (CREATE2 of the bundled bytecode with this config)", settlement);
    }

    /** The MandateOrders contract for this config. */
    public String settlement() {
        return settlement;
    }

    record PreparedOrder(Order order,String currentPrice) {}
    public OrderView draft(OrderRequest r) {
        var prepared=prepare(r,null,false,0);
        long id=store.insertDraft(prepared.order());
        var view=view(store.order(id).orElseThrow());view.summary().put("now",prepared.currentPrice());return view;
    }
    PreparedOrder prepareExternal(OrderRequest request,String wallet,boolean allowImmediate,long deadline) {
        if(wallet==null || !org.web3j.crypto.WalletUtils.isValidAddress(wallet) || Numeric.toBigInt(wallet).signum()==0
                || wallet.equalsIgnoreCase(chain.wallet()) || wallet.equalsIgnoreCase(org.web3j.crypto.Credentials.create(props.orders().solverKey()).getAddress()))
            throw bad("Use an external wallet; shared demo and solver wallets are unavailable for developer orders.");
        if(request.amount()==null || !request.amount().matches("[0-9]{1,78}(\\.[0-9]{1,18})?")) throw bad("External order amount must be an exact token-unit decimal string.");
        String code=chain.code(wallet);
        if(code==null || !code.equals("0x")) throw bad("External orders currently require an EOA without delegated or contract code.");
        if(deadline<=DeveloperStore.now() || deadline>DeveloperStore.now()+MAX_EXPIRY_HOURS*3600L) throw bad("External order deadline must be in the next 30 days.");
        return prepare(request,org.web3j.crypto.Keys.toChecksumAddress(wallet),allowImmediate,deadline);
    }
    private PreparedOrder prepare(OrderRequest r,String owner,boolean allowImmediate,long fixedDeadline) {
        Order.Type type = parse(Order.Type.class, r.orderType(), "orderType must be LIMIT or STOP_LOSS");
        Token in = token(r.tokenIn(), "tokenIn"), out = token(r.tokenOut(), "tokenOut");
        String symIn = props.symbol(in.address()), symOut = props.symbol(out.address());
        if (in.equals(out)) throw bad("tokenIn and tokenOut are both " + symIn);
        Token priced = r.priceToken() == null ? null : props.token(r.priceToken());
        if (priced == null || !(priced.equals(in) || priced.equals(out))) {
            throw bad("say whose price triggers the order: priceToken must be " + symIn + " or " + symOut);
        }
        boolean pricedIsIn = priced.equals(in);
        String symPriced = pricedIsIn ? symIn : symOut, symQuote = pricedIsIn ? symOut : symIn;
        boolean rises = switch (r.direction() == null ? "" : r.direction().trim().toLowerCase()) {
            case "rises" -> true;
            case "drops" -> false;
            default -> throw bad("direction must be \"rises\" or \"drops\": does it fill when " + symPriced + " rises to the trigger or drops to it?");
        };
        if (type == Order.Type.LIMIT && pricedIsIn && !rises) {   // as a limit order it would react to a 30-minute average, too slow for a crash
            throw bad("selling " + symIn + " when its price drops is a stop-loss, not a limit order: draft it with orderType STOP_LOSS");
        }
        if ((r.triggerPrice() == null) == (r.triggerChangePercent() == null)) {
            throw bad("give exactly one of triggerPrice (" + symPriced + "'s price in " + symQuote
                    + ") and triggerChangePercent (a move from the current price)");
        }
        if(owner==null) owner=chain.wallet();
        BigInteger amountIn = amount(in, symIn, r.amount(),owner);
        int slippage = slippage(type, r.slippageBps());
        int hours = r.expiresInHours() == null ? DEFAULT_EXPIRY_HOURS : r.expiresInHours();
        if (hours < 1 || hours > MAX_EXPIRY_HOURS) throw bad("expiresInHours must be 1 to " + MAX_EXPIRY_HOURS);

        prepareFork();
        String oracle = oracle(in, out, symIn, symOut);
        long deadline = fixedDeadline>0?fixedDeadline:chain.time() + hours * 3600L;
        var probe = new Order(owner, in.address(), amountIn, fixedDeadline>0?new BigInteger(256,random):nonce(), deadline, type, out.address(), BigInteger.ONE,
                oracle, BigInteger.ONE, Direction.ABOVE);
        BigInteger now = twapPrice(probe);
        BigDecimal pricedNow = pricedIsIn ? outPerIn(in, out, now) : BigDecimal.ONE.divide(outPerIn(in, out, now), MC);

        BigDecimal trigger;
        if (r.triggerPrice() != null) {
            trigger = positive(r.triggerPrice(), "triggerPrice");
        } else {
            BigDecimal pct = positive(r.triggerChangePercent(), "triggerChangePercent");
            if (pct.compareTo(BigDecimal.valueOf(100)) >= 0) throw bad("triggerChangePercent must be under 100");
            trigger = pricedNow.multiply(BigDecimal.ONE.add((rises ? pct : pct.negate()).movePointLeft(2)), MC);
        }
        BigInteger triggerPrice = signedPrice(in, out, pricedIsIn, trigger);
        var o = new Order(probe.signer(), probe.tokenIn(), amountIn, probe.nonce(), deadline, type, probe.tokenOut(),
                minOut(amountIn, triggerPrice, slippage), oracle, triggerPrice, direction(pricedIsIn, rises));

        if (met(o, now) && !allowImmediate) {
            throw bad("the trigger is already met: " + symPriced + " is " + fmt(pricedNow) + " " + symQuote + " now ("
                    + window(type) / 60 + "-min TWAP). A swap trades now; an order needs a trigger the price has not reached");
        }
        if (o.minAmountOut().signum() == 0) throw bad("the minimum out rounds to zero; raise the amount");
        check(o,owner);
        return new PreparedOrder(o,symPriced + " is " + fmt(pricedNow) + " " + symQuote + " (" + window(type) / 60 + "-min TWAP)");
    }

    /** The user's signature: DRAFT → OPEN, and the Permit2 allowance raised by exactly this order's amount. */
    public synchronized OrderView sign(long id) {
        OrderRow r = find(id);
        if (!r.status().equals("DRAFT")) throw bad("order " + id + " is " + r.status() + "; only a draft can be signed");
        Order o = r.order();
        if (o.deadline() <= chain.time()) throw bad("order " + id + " expired before it was signed");
        check(o);   // the cap or the balance may have changed since the draft
        prepareFork();
        if (!store.signOrder(id, signer.signOrder(o, settlement), chain.blockNumber())) throw bad("order " + id + " is no longer a draft");
        syncAllowances();
        return view(find(id));
    }

    /** A draft is just discarded. A signed order's Permit2 nonce is invalidated on-chain, so no solver can fill it. */
    public synchronized OrderView cancel(long id) {
        OrderRow r = find(id);
        if (r.status().equals("DRAFT")) {
            store.moveOrder(id, List.of("DRAFT"), "CANCELLED", null, null, "discarded before it was signed");
            return view(find(id));
        }
        if (!OPEN.contains(r.status())) throw bad("order " + id + " is already " + r.status());
        Order o = r.order();
        if (nonceUsed(o)) throw bad("order " + id + " was just filled or cancelled on-chain; its status updates in a few seconds");
        try {
            String tx = chain.send(IntentSigner.PERMIT2, FunctionEncoder.encode(new Function("invalidateUnorderedNonces",
                    List.of(new Uint256(o.nonce().shiftRight(8)), new Uint256(BigInteger.ONE.shiftLeft(o.nonce().intValue() & 0xff))),
                    List.of()))).getTransactionHash();
            store.moveOrder(id, OPEN, "CANCELLED", tx, null, "cancelled by the user: its Permit2 nonce is invalidated");
        } catch (Exception e) {
            throw new IllegalStateException("could not cancel order " + id + ": " + e.getMessage(), e);
        }
        syncAllowances();
        return view(find(id));
    }

    public OrderView get(long id) {
        return view(find(id));
    }

    /**
     * Every allowlisted oracle pool with its pair and current TWAP over both windows, read through the order contract the
     * way a draft reads it. The keeper calls this after each re-fork, so the first draft doesn't wait on a cold fork.
     */
    public List<Map<String, String>> oracles() {
        prepareFork();
        return props.orders().oraclePools().stream().map(pool -> {
            var row = new LinkedHashMap<String, String>();
            row.put("pool", pool);
            try {
                List<String> pair = pair(pool);
                Token in = props.token(pair.get(0)), out = props.token(pair.get(1));
                String si = props.symbol(in.address()), so = props.symbol(out.address());
                row.put("pair", si + "/" + so);
                row.put("liquidity", liquidity(pool).toString());
                for (Order.Type type : Order.Type.values()) {
                    var probe = new Order(chain.wallet(), in.address(), BigInteger.ONE, BigInteger.ONE, chain.time() + 3600, type,
                            out.address(), BigInteger.ONE, pool, BigInteger.ONE, Direction.ABOVE);
                    row.put(window(type) / 60 + "-min TWAP", fmt(outPerIn(in, out, twapPrice(probe))) + " " + so + " per " + si);
                }
            } catch (RuntimeException e) {
                row.put("error", e.getMessage());
            }
            return (Map<String, String>) row;
        }).toList();
    }

    /** Exact oracle values for scoped clients; price is raw tokenOut per 1e18 raw tokenIn. */
    List<Map<String,Object>> exactOracles() {
        prepareFork();
        return props.orders().oraclePools().stream().map(pool->{
            var result=new LinkedHashMap<String,Object>();result.put("pool",pool);
            try {
            String liquidity=liquidity(pool).toString();
            var pair=pair(pool);String in=pair.get(0),out=pair.get(1);result.put("tokenIn",in);result.put("tokenOut",out);
            result.put("symbolIn",props.symbol(in));result.put("symbolOut",props.symbol(out));
            result.put("decimalsIn",props.token(in).decimals());result.put("decimalsOut",props.token(out).decimals());
            var prices=new LinkedHashMap<String,Object>();
            for(var type:Order.Type.values()) {
                var probe=new Order(chain.wallet(),in,BigInteger.ONE,BigInteger.ONE,chain.time()+3600,type,out,BigInteger.ONE,pool,BigInteger.ONE,Direction.ABOVE);
                prices.put(type.name(),Map.of("windowSeconds",window(type),"priceRaw",twapPrice(probe).toString()));
            }
            result.put("liquidityRaw",liquidity);result.put("prices",prices);result.put("available",true);
            } catch(RuntimeException unavailable) {
                result.put("available",false);result.put("message","Verified TWAP data is unavailable for this pool; do not use it for an order.");
            }
            return (Map<String,Object>)result;
        }).toList();
    }

    public List<OrderView> list(int limit) {
        return store.orders(limit).stream().map(this::view).toList();
    }

    /**
     * The indexer: every few seconds, what the chain says about each open order. A used nonce is a fill (with its
     * Filled event) or a cancel; past the deadline it expired; a met trigger makes it TRIGGERED. Then the wallet's
     * Permit2 allowance is set to exactly what its open orders may pull.
     */
    @Scheduled(fixedDelay = 5000, initialDelay = 5000)
    public synchronized void index() {
        try {
            prepareFork();
            long now = chain.time();
            for (OrderRow r : store.openOrders()) {
                Order o = r.order();
                if (nonceUsed(o)) {
                    Optional<Log> fill = filledLog(r);
                    if (fill.isPresent()) {
                        BigInteger got = Numeric.toBigInt(Numeric.cleanHexPrefix(fill.get().getData()).substring(64, 128));
                        store.moveOrder(r.id(), OPEN, "FILLED", fill.get().getTransactionHash(),
                                props.token(o.tokenOut()).format(got), "filled by solver " + topicAddress(fill.get().getTopics().get(3)));
                    } else {
                        store.moveOrder(r.id(), OPEN, "CANCELLED", null, null, "its Permit2 nonce was invalidated outside this app");
                    }
                } else if (o.deadline() <= now) {
                    store.moveOrder(r.id(), OPEN, "EXPIRED", null, null, "expired before it filled");
                } else if (r.status().equals("OPEN")) {
                    Twap t = triggered(o);
                    if (t.met()) {
                        Token in = props.token(o.tokenIn()), out = props.token(o.tokenOut());
                        store.moveOrder(r.id(), List.of("OPEN"), "TRIGGERED", null, null, "the " + window(o.orderType()) / 60
                                + "-min TWAP reached the trigger: " + fmt(outPerIn(in, out, t.price())) + " " + props.symbol(o.tokenOut())
                                + " per " + props.symbol(o.tokenIn()));
                    }
                }
            }
            syncAllowances();
        } catch (Exception e) {
            log.warn("order indexer: {}", e.getMessage());
        }
    }

    public Twap triggered(Order o) {
        var fn = new Function("triggered", List.of(o.abi()), List.of(new TypeReference<Bool>() {}, new TypeReference<Uint256>() {}));
        var out = chain.call(settlement, fn).orElseThrow(() -> new IllegalStateException("triggered() reverted for oracle " + o.oracle()));
        return new Twap((Boolean) out.get(0).getValue(), (BigInteger) out.get(1).getValue());
    }

    /** calldata for MandateOrders.fill: the signed order, its signature, and the solver's legs (router, fee, amount). */
    static String fillCalldata(Order o, String signature, List<Leg> legs) {
        if (legs.stream().anyMatch(l -> l.route().via() != null)) throw new IllegalArgumentException("MandateOrders fills single pools only");
        List<StaticStruct> tuples = legs.stream().map(l -> new StaticStruct(new Address(l.route().router()),
                new Uint24(l.route().fee()), new Uint256(l.amountIn()))).toList();
        return FunctionEncoder.encode(new Function("fill", List.of(o.abi(), new DynamicBytes(Numeric.hexStringToByteArray(signature)),
                new DynamicArray<>(StaticStruct.class, tuples)), List.of()));
    }

    // ---------- conversions between what people say and what is signed ----------

    /** "priced rises/drops to p": ABOVE when tokenOut per tokenIn must rise to meet it, BELOW when it must fall. */
    static Direction direction(boolean pricedIsIn, boolean rises) {
        return pricedIsIn == rises ? Direction.ABOVE : Direction.BELOW;
    }

    /** p is the priced token's price in the other token; the signed price is tokenOut per 1e18 tokenIn, raw units. */
    static BigInteger signedPrice(Token in, Token out, boolean pricedIsIn, BigDecimal p) {
        BigDecimal outPerIn = pricedIsIn ? p : BigDecimal.ONE.divide(p, MC);
        return outPerIn.movePointRight(18 + out.decimals() - in.decimals()).setScale(0, RoundingMode.HALF_UP).toBigInteger();
    }

    static BigDecimal outPerIn(Token in, Token out, BigInteger raw) {
        return new BigDecimal(raw).movePointLeft(18 + out.decimals() - in.decimals());
    }

    /** slippageBps under the trigger price, for the whole amount. */
    static BigInteger minOut(BigInteger amountIn, BigInteger triggerPrice, int slippageBps) {
        return amountIn.multiply(triggerPrice).multiply(BPS.subtract(BigInteger.valueOf(slippageBps))).divide(E18.multiply(BPS));
    }

    static boolean met(Order o, BigInteger price) {
        int c = price.compareTo(o.triggerPrice());
        return o.direction() == Direction.ABOVE ? c >= 0 : c <= 0;
    }

    /**
     * Built only from the signed fields. "order" is how a person would say it (a stablecoin pair reads as buying or
     * selling the other token); "signed" is what the contract will check.
     */
    static Map<String, String> summary(Order o, WalletProperties props) {
        Token in = props.token(o.tokenIn()), out = props.token(o.tokenOut());
        String si = props.symbol(o.tokenIn()), so = props.symbol(o.tokenOut());
        BigDecimal t = outPerIn(in, out, o.triggerPrice());
        boolean buy = STABLES.contains(si) && !STABLES.contains(so);
        boolean rises = buy == (o.direction() == Direction.BELOW);
        String kind = o.orderType() == Order.Type.LIMIT ? "Limit" : "Stop-loss";
        String amount = in.format(o.amountIn());
        String human = buy
                ? "%s: buy %s with %s %s if %s %s to %s %s".formatted(kind, so, amount, si, so, rises ? "rises" : "drops",
                        fmt(BigDecimal.ONE.divide(t, MC)), si)
                : "%s: sell %s %s for %s if %s %s to %s %s".formatted(kind, amount, si, so, si, rises ? "rises" : "drops", fmt(t), so);
        BigDecimal atTrigger = new BigDecimal(o.amountIn().multiply(o.triggerPrice()).divide(E18));
        BigDecimal under = atTrigger.signum() == 0 ? BigDecimal.ZERO
                : BigDecimal.ONE.subtract(new BigDecimal(o.minAmountOut()).divide(atTrigger, MC)).movePointRight(2).setScale(2, RoundingMode.HALF_UP);
        var s = new LinkedHashMap<String, String>();
        s.put("order", human);
        s.put("signed", "fill when the %d-min TWAP of %s per %s is at or %s %s (direction %s, triggerPrice %s)".formatted(
                window(o.orderType(), props) / 60, so, si, o.direction() == Direction.ABOVE ? "above" : "below", fmt(t), o.direction(),
                o.triggerPrice()));
        s.put("amount", amount + " " + si);
        s.put("minOut", out.format(o.minAmountOut()) + " " + so + " (" + under.stripTrailingZeros().toPlainString()
                + "% under the trigger price)");
        s.put("expires", Instant.ofEpochSecond(o.deadline()).toString());
        s.put("oracle", o.oracle() + " (" + window(o.orderType(), props) / 60 + "-min TWAP)");
        s.put("nonce", o.nonce().toString());
        return s;
    }

    // ---------- helpers ----------

    private OrderView view(OrderRow r) {
        return new OrderView(r.id(), r.status(), r.orderType(), summary(r.order(), props), r.txHash(), r.realizedOut(), r.reasons(),
                r.updatedAt());
    }

    /** Allowlist, per-trade cap and deadline from the swap policy, and the balance the order would sell. */
    private void check(Order o) {check(o,chain.wallet());}
    private void check(Order o,String owner) {
        var reasons = policy.check(new SwapIntent(o.tokenIn(), o.tokenOut(), o.amountIn(), o.minAmountOut(), o.nonce(),
                o.deadline(), false), null, chain.time(), false);
        if (!reasons.isEmpty()) throw bad(String.join("; ", reasons));
        BigInteger balance = erc20(o.tokenIn(), "balanceOf", new Address(owner));
        if (balance.compareTo(o.amountIn()) < 0) {
            Token in = props.token(o.tokenIn());
            throw bad("the wallet holds " + in.format(balance) + " " + props.symbol(o.tokenIn()) + ", less than the order's "
                    + in.format(o.amountIn()));
        }
    }

    private BigInteger amount(Token in, String symbol, String amount,String owner) {
        if (amount == null || amount.isBlank()) throw bad("amount is required: " + symbol + " units, or a share of the balance like \"50%\"");
        String a = amount.trim();
        BigInteger raw;
        if (a.endsWith("%")) {
            BigDecimal pct = positive(a.substring(0, a.length() - 1), "amount");
            if (pct.compareTo(BigDecimal.valueOf(100)) > 0) throw bad("amount can't be more than 100% of the balance");
            raw = new BigDecimal(erc20(in.address(), "balanceOf", new Address(owner))).multiply(pct)
                    .movePointLeft(2).setScale(0, RoundingMode.DOWN).toBigInteger();
        } else {
            raw = in.toRaw(positive(a, "amount").toPlainString());
        }
        if (raw.signum() <= 0) throw bad("amount is zero");
        return raw;
    }

    private int slippage(Order.Type type, Integer requested) {
        boolean stop = type == Order.Type.STOP_LOSS;
        int max = stop ? props.orders().maxStopLossSlippageBps() : policy.policy().maxSlippageBps();
        int bps = requested != null ? requested : stop ? props.orders().stopLossSlippageBps() : max;
        if (bps < 0 || bps > max) {
            throw bad("slippageBps " + bps + " is outside 0 to " + max + ", the most a " + (stop ? "stop-loss" : "limit order") + " may use");
        }
        return bps;
    }

    /** The allowlisted pool of this pair with the most in-range liquidity. */
    private String oracle(Token in, Token out, String symIn, String symOut) {
        String best = null;
        BigInteger bestLiquidity = BigInteger.ZERO;
        for (String pool : props.orders().oraclePools()) {
            List<String> pair = pair(pool);
            if (!(pair.contains(in.address().toLowerCase()) && pair.contains(out.address().toLowerCase()))) continue;
            BigInteger l = liquidity(pool);
            if (best == null || l.compareTo(bestLiquidity) > 0) {
                best = pool;
                bestLiquidity = l;
            }
        }
        if (best == null) throw bad("no deep oracle pool is allowlisted for " + symIn + "/" + symOut + ", so orders on this pair are refused");
        return best;
    }

    /** A pool's token0 and token1, lowercase: fixed for its lifetime, so read once. */
    private List<String> pair(String pool) {
        return poolTokens.computeIfAbsent(pool.toLowerCase(), p -> List.of(address(p, "token0"), address(p, "token1")));
    }

    private BigInteger liquidity(String pool) {
        return chain.call(pool, new Function("liquidity", List.of(), List.of(new TypeReference<Uint128>() {})))
                .map(v -> (BigInteger) v.get(0).getValue()).orElse(BigInteger.ZERO);
    }

    private BigInteger twapPrice(Order o) {
        var fn = new Function("twapPrice", List.of(o.abi()), List.of(new TypeReference<Uint256>() {}));
        return chain.call(settlement, fn).map(v -> (BigInteger) v.get(0).getValue())
                .orElseThrow(() -> bad("could not read the TWAP from oracle pool " + o.oracle()));
    }

    boolean nonceUsed(Order o) {
        BigInteger word = chain.call(IntentSigner.PERMIT2, new Function("nonceBitmap",
                        List.of(new Address(o.signer()), new Uint256(o.nonce().shiftRight(8))), List.of(new TypeReference<Uint256>() {})))
                .map(v -> (BigInteger) v.get(0).getValue()).orElseThrow(() -> new IllegalStateException("Permit2 nonceBitmap reverted"));
        return word.testBit(o.nonce().intValue() & 0xff);
    }

    Optional<Log> filledLog(OrderRow r) throws IOException {
        var filter = new EthFilter(new DefaultBlockParameterNumber(r.signedBlock()), DefaultBlockParameterName.LATEST, settlement);
        filter.addSingleTopic(FILLED_TOPIC);
        filter.addSingleTopic(Numeric.toHexStringWithPrefixZeroPadded(Numeric.toBigInt(r.signer()), 64));
        filter.addSingleTopic(Numeric.toHexStringWithPrefixZeroPadded(new BigInteger(r.nonce()), 64));
        EthLog logs = chain.web3j().ethGetLogs(filter).send();
        if (logs.hasError()) throw new IOException(logs.getError().getMessage());
        return logs.getLogs().stream().map(l -> (Log) l.get()).findFirst();
    }

    /**
     * Sets the wallet's ERC-20 allowance to Permit2, per token, to exactly the sum its open orders may pull: never
     * unlimited, and back to 0 when none are open. Permit2 then lets MandateOrders pull one order's amount per signature.
     */
    // ponytail: a fill that lands between the nonce check and this sync is re-approved until the next tick; per-order approvals if that matters
    private void syncAllowances() {
        var want = new LinkedHashMap<String, BigInteger>();
        props.tokens().values().forEach(t -> want.put(t.address().toLowerCase(), BigInteger.ZERO));
        store.openOrders().forEach(r -> want.merge(r.tokenIn().toLowerCase(), new BigInteger(r.amountIn()), BigInteger::add));
        want.forEach((token, amount) -> {
            BigInteger now = erc20(token, "allowance", new Address(chain.wallet()), new Address(IntentSigner.PERMIT2));
            if (now.equals(amount)) return;
            try {
                chain.send(token, FunctionEncoder.encode(new Function("approve",
                        List.of(new Address(IntentSigner.PERMIT2), new Uint256(amount)), List.of())));
                log.info("Permit2 allowance for {}: {} → {} (sum of open orders)", props.symbol(token), now, amount);
            } catch (Exception e) {
                log.warn("could not set the Permit2 allowance for {}: {}", props.symbol(token), e.getMessage());
            }
        });
    }

    /**
     * Fork setup, checked every tick because the public demo re-forks. Anvil's test accounts carry EIP-7702 delegations
     * on BSC mainnet, so Permit2 would ask the delegate for an ERC-1271 signature instead of using ecrecover: the
     * wallet's delegation is cleared on the fork. Then MandateOrders is deployed with CREATE2 if it is missing.
     */
    private synchronized void prepareFork() {
        String code = chain.code(chain.wallet());
        if (code != null && code.toLowerCase().startsWith("0xef0100")) {
            log.warn("wallet {} has an EIP-7702 delegation to 0x{} on this fork; clearing it (anvil_setCode) so Permit2 can verify its signatures",
                    chain.wallet(), code.substring(8));
            try {
                new Request<>("anvil_setCode", List.of(chain.wallet(), "0x"), new HttpService(rpcUrl), VoidResponse.class).send();
            } catch (IOException e) {
                log.warn("anvil_setCode failed ({}); orders signed by this wallet cannot be filled", e.getMessage());
            }
        }
        String deployed = chain.code(settlement);
        if (deployed == null || deployed.equals("0x")) {
            try {
                chain.send(CREATE2_DEPLOYER, "0x" + "0".repeat(64) + initcode);
                log.info("deployed MandateOrders at {}", settlement);
            } catch (Exception e) {
                throw new IllegalStateException("could not deploy MandateOrders: " + e.getMessage(), e);
            }
        }
    }

    static String create2Address(String deployer, String initcode) {
        byte[] hash = Hash.sha3(Numeric.hexStringToByteArray("ff" + Numeric.cleanHexPrefix(deployer).toLowerCase() + "0".repeat(64)
                + Numeric.toHexStringNoPrefix(Hash.sha3(Numeric.hexStringToByteArray(initcode)))));
        return org.web3j.crypto.Keys.toChecksumAddress(Numeric.toHexString(hash).substring(26));
    }

    private BigInteger nonce() {
        return new BigInteger(64, random);
    }

    private int window(Order.Type type) {
        return window(type, props);
    }

    private static int window(Order.Type type, WalletProperties props) {
        return type == Order.Type.LIMIT ? LIMIT_TWAP_SECONDS : props.orders().stopLossTwapSeconds();
    }

    private OrderRow find(long id) {
        return store.order(id).orElseThrow(() -> bad("no order " + id));
    }

    private Token token(String symbolOrAddress, String field) {
        Token t = symbolOrAddress == null ? null : props.token(symbolOrAddress);
        if (t == null) throw bad(field + " " + symbolOrAddress + " is not on the token allowlist " + props.tokens().keySet());
        return t;
    }

    private String address(String contract, String method) {
        return chain.call(contract, new Function(method, List.of(), List.of(new TypeReference<Address>() {})))
                .map(v -> v.get(0).getValue().toString().toLowerCase())
                .orElseThrow(() -> new IllegalStateException(method + "() reverted on " + contract));
    }

    private BigInteger erc20(String token, String method, Address... args) {
        return chain.call(token, new Function(method, List.of(args), List.of(new TypeReference<Uint256>() {})))
                .map(v -> (BigInteger) v.get(0).getValue()).orElseThrow(() -> new IllegalStateException(method + " reverted on " + token));
    }

    private static <E extends Enum<E>> E parse(Class<E> type, String value, String error) {
        try {
            return Enum.valueOf(type, value.trim().toUpperCase().replace('-', '_'));
        } catch (RuntimeException e) {
            throw bad(error);
        }
    }

    private static BigDecimal positive(String value, String field) {
        try {
            BigDecimal d = new BigDecimal(value.trim());
            if (d.signum() > 0) return d;
        } catch (NumberFormatException e) {
            // reported below
        }
        throw bad(field + " must be a positive number, got \"" + value + "\"");
    }

    /** 6 significant digits. */
    static String fmt(BigDecimal d) {
        return d.round(new MathContext(6)).stripTrailingZeros().toPlainString();
    }

    private static String topicAddress(String topic) {
        return "0x" + topic.substring(topic.length() - 40);
    }

    private static IllegalArgumentException bad(String message) {
        return new IllegalArgumentException(message);
    }
}
