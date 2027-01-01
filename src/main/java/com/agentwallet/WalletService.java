package com.agentwallet;

import com.agentwallet.Dexes.Route;
import com.agentwallet.Solver.Leg;
import com.agentwallet.Solver.Plan;
import com.agentwallet.Store.Trade;
import com.agentwallet.WalletProperties.Token;
import java.math.BigInteger;
import java.math.MathContext;
import java.security.SecureRandom;
import java.security.SignatureException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.Address;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.generated.Uint256;
import org.web3j.crypto.Hash;
import org.web3j.crypto.WalletUtils;
import org.web3j.protocol.core.DefaultBlockParameter;
import org.web3j.protocol.core.DefaultBlockParameterName;
import org.web3j.protocol.core.methods.response.Log;
import org.web3j.protocol.core.methods.response.TransactionReceipt;
import org.web3j.protocol.exceptions.TransactionException;
import org.web3j.utils.Numeric;

/**
 * Quote, sign and execute. execute() is the single choke point:
 * signature → solve + policy (incl. nonce) → burn nonce → exact approval per router → simulate every leg → send.
 */
@Service
public class WalletService {

    static final String TRANSFER_TOPIC = Hash.sha3String("Transfer(address,address,uint256)");
    private static final String DEPOSIT_TOPIC = Hash.sha3String("Deposit(address,uint256)");   // WBNB.deposit: BNB wrapped for dst
    private static final String DEPOSIT = FunctionEncoder.encode(new Function("deposit", List.of(), List.of()));
    private static final BigInteger BPS = BigInteger.valueOf(10_000);
    private static final long INTENT_TTL_SECONDS = 300;
    private static final Token BNB = new Token("native", 18);
    private static final Logger log = LoggerFactory.getLogger(WalletService.class);

    public record QuoteView(String tokenIn, String tokenOut, String amountIn, String routing, String bestRoute,
                            String amountOut, Map<String, String> routes) {}

    public record SignedIntent(SwapIntent intent, String signature, String route, String quotedOut) {}

    /**
     * A swap or wrap as the agent drafts it: the intent to be signed, unsigned, and the same fields for people. The id is
     * the intent's random nonce, so a stale card can never name another draft. wallet: whose signature it needs.
     */
    public record SwapDraft(String id, String tokenIn, String tokenOut, String amountIn, String minOut, String quotedOut,
                            String route, String slippage, boolean partial, long deadline, String domain, SwapIntent intent,
                            String wallet) {}

    /** What a draft would do if signed now. received is null when it would revert; reasons is empty when it would go through. */
    public record Simulation(String received, String tokenOut, String minOut, String route, List<String> reasons) {}

    /** What an address really held on BSC at the block this fork was taken from. */
    public record Snapshot(long block, Map<String, String> balances) {}

    private final WalletProperties props;
    private final Chain chain;
    private final Dexes dexes;
    private final IntentSigner signer;
    private final PolicyEngine policy;
    private final Store store;
    private DeveloperStore developerStore;
    private UsdValuation valuation;
    @org.springframework.beans.factory.annotation.Autowired
    void valuation(UsdValuation valuation) {this.valuation=valuation;}
    private String budgetCheckpoint(SwapIntent intent,String wallet,boolean developerAdmission) {
        if(!developerAdmission || developerStore==null) return null;
        try {
            var binding=developerStore.executionBinding(intent,wallet,true);
            if(binding.constraints().usdLimited()) {
                if(valuation==null) return "Fresh USD valuation is unavailable at the execution checkpoint.";
                String token=SwapIntent.NATIVE.equalsIgnoreCase(intent.tokenIn())?"BNB":props.symbol(intent.tokenIn());
                developerStore.refreshBudget(intent,wallet,valuation.quote(token,intent.amountIn()));
            }
            return null;
        } catch(DeveloperApiException e) {return e.getMessage();}
    }

    @org.springframework.beans.factory.annotation.Autowired
    void developerStore(DeveloperStore store) { this.developerStore = store; }

    private final SecureRandom random = new SecureRandom();
    // ponytail: drafts live in memory and die with the app; each expires 5 minutes after it is drafted anyway
    private final Map<String, SwapDraft> drafts = new ConcurrentHashMap<>();
    private final Object[] locks=java.util.stream.IntStream.range(0,256).mapToObj(i->new Object()).toArray();
    private DeveloperCoordination coordination;
    @org.springframework.beans.factory.annotation.Autowired
    void coordination(DeveloperCoordination coordination) {this.coordination=coordination;}
    Object walletLock(String address) {return locks[(address.toLowerCase(java.util.Locale.ROOT).hashCode()&0x7fffffff)%locks.length];}
    <T> T coordinated(String address,String operation,java.util.function.Supplier<T> work) {
        return coordinated(address,operation,false,work);
    }
    <T> T coordinated(String address,String operation,boolean cancellation,java.util.function.Supplier<T> work) {
        synchronized(walletLock(address)) {
            java.util.function.Supplier<T> checked=()->{if(developerStore!=null&&!cancellation)developerStore.walletReady(address,operation);return work.get();};
            return coordination==null?checked.get():coordination.locked("wallet",address.toLowerCase(java.util.Locale.ROOT),checked);
        }
    }
    private final Map<String, Snapshot> snapshots = new ConcurrentHashMap<>();

    public WalletService(WalletProperties props, Chain chain, Dexes dexes, IntentSigner signer,
                         PolicyEngine policy, Store store) {
        this.props = props;
        this.chain = chain;
        this.dexes = dexes;
        this.signer = signer;
        this.policy = policy;
        this.store = store;
    }

    /** The demo wallet for null or blank, else this address on the same fork. Naming an address proves nothing: only a signature does. */
    Chain account(String address) {
        if (address == null || address.isBlank()) return chain;
        if (!WalletUtils.isValidAddress(address)) throw new IllegalArgumentException("not an address: " + address);
        return chain.as(address);
    }

    public QuoteView quote(String tokenIn, String tokenOut, String amount) {
        Token in = require(tokenIn), out = require(tokenOut);
        BigInteger amountIn = in.toRaw(amount);
        Solver solver = solver(in, out, amountIn);
        Map<String, String> routes = quoteRoutes(solver, in, out, amountIn);
        Plan best = solve(solver, in, out, null).orElseThrow(this::noRoute);
        return new QuoteView(props.symbol(tokenIn), props.symbol(tokenOut), in.format(amountIn), routing(), best.describe(),
                out.format(best.amountOut()), routes);
    }

    /**
     * Builds a SwapIntent from the live winning plan, unsigned: the agent's whole part in a swap. Nothing is signed and
     * nothing moves until the user signs it ({@link #sign}).
     * @param limit minAmountOut in tokenOut units, or null to take the plan's output less slippageBps
     * @param wallet the address that will sign it, or null for the demo wallet
     */
    public SwapDraft draftIntent(String tokenIn, String tokenOut, String amount, int slippageBps, String limit,
                                 boolean allowPartialFill, String wallet) {
        return draftDeveloperIntent(tokenIn,tokenOut,amount,slippageBps,limit,allowPartialFill,wallet,DeveloperConstraints.unrestricted());
    }
    SwapDraft draftDeveloperIntent(String tokenIn,String tokenOut,String amount,int slippageBps,String limit,
                                  boolean allowPartialFill,String wallet,DeveloperConstraints constraints) {
        String owner = wallet == null || wallet.isBlank() ? null : account(wallet).wallet();
        if ("BNB".equalsIgnoreCase(tokenIn) || SwapIntent.NATIVE.equalsIgnoreCase(tokenIn)) return draftWrap(tokenOut, amount, owner);
        if (slippageBps < 0 || slippageBps > 10_000) throw new IllegalArgumentException("slippageBps must be 0..10000");
        Token in = require(tokenIn), out = require(tokenOut);
        BigInteger amountIn = in.toRaw(amount);
        Solver solver = solver(in, out, amountIn, constraints);
        quoteRoutes(solver, in, out, amountIn);
        Plan best = solve(solver, in, out, null).orElseThrow(this::noRoute);
        BigInteger minOut = limit != null ? out.toRaw(limit)
                : best.amountOut().multiply(BPS.subtract(BigInteger.valueOf(slippageBps))).divide(BPS);
        var intent = new SwapIntent(in.address(), out.address(), amountIn, minOut, new BigInteger(256, random),
                Instant.now().getEpochSecond() + INTENT_TTL_SECONDS, allowPartialFill);
        String symbolOut = props.symbol(out.address());
        return keep(intent, best.describe(), out.format(best.amountOut()) + " " + symbolOut,
                limit != null ? "limit " + price(in, out, amountIn, minOut) + " " + symbolOut : slippageBps / 100.0 + "%", owner);
    }

    /** Native BNB into WBNB: no quote, no solver, no approval. minAmountOut is the amount itself, 1 WBNB per BNB. */
    private SwapDraft draftWrap(String tokenOut, String amount, String owner) {
        Token wbnb = require("WBNB");
        if (!wbnb.address().equalsIgnoreCase(props.token(tokenOut) == null ? "" : props.token(tokenOut).address())) {
            throw new IllegalArgumentException("native BNB can only be wrapped into WBNB, not swapped for " + tokenOut);
        }
        BigInteger amountIn = BNB.toRaw(amount);
        var intent = new SwapIntent(SwapIntent.NATIVE, wbnb.address(), amountIn, amountIn, new BigInteger(256, random),
                Instant.now().getEpochSecond() + INTENT_TTL_SECONDS, false);
        return keep(intent, "WBNB.deposit", wbnb.format(amountIn) + " WBNB", "0%", owner);
    }

    private SwapDraft keep(SwapIntent intent, String route, String quotedOut, String slippage, String owner) {
        boolean wrap = SwapIntent.NATIVE.equalsIgnoreCase(intent.tokenIn());
        Token in = wrap ? BNB : props.token(intent.tokenIn()), out = props.token(intent.tokenOut());
        String symbolOut = props.symbol(intent.tokenOut());
        var d = new SwapDraft(intent.nonce().toString(), wrap ? "BNB" : props.symbol(intent.tokenIn()), symbolOut,
                in.format(intent.amountIn()), out.format(intent.minAmountOut()) + " " + symbolOut, quotedOut, route, slippage,
                intent.allowPartialFill(), intent.deadline(), "AgentWallet · v1 · chainId " + props.chainId(), intent, owner);
        long now = Instant.now().getEpochSecond();
        drafts.values().removeIf(old -> old.deadline() <= now);
        drafts.put(d.id(), d);
        Progress.ok("draft", "EIP-712 SwapIntent drafted, not signed: it runs only once the user signs it", Map.of(
                "nonce", d.id(), "minOut", d.minOut(), "slippage", slippage, "partial", d.partial(), "deadline", d.deadline(),
                "domain", d.domain()));
        return d;
    }

    /**
     * The user's signature on a draft they have read: a click on the page or the owner's REST call, never an agent tool.
     * A draft is signed once: it is gone afterwards, so a second click can't sign it again. Does not execute.
     */
    public SignedIntent sign(String id) {
        SwapDraft d = drafts.get(id);
        if (d != null && d.wallet() != null) throw new IllegalArgumentException("swap draft " + id + " belongs to " + d.wallet() + ": only that wallet can sign it");
        d = drafts.remove(id);
        if (d == null) throw new IllegalArgumentException("no unsigned swap draft " + id + ": it was signed already or expired; ask the agent for a new one");
        if (d.deadline() <= Instant.now().getEpochSecond()) {
            throw new IllegalArgumentException("swap draft " + id + " expired before it was signed; ask the agent for a new one");
        }
        return new SignedIntent(d.intent(), signer.sign(d.intent()), d.route(), d.quotedOut());
    }

    /**
     * Dry-runs a draft as its own wallet: the same quotes, policy checks, plan and calldata as {@link #execute}, with the
     * exact approvals and every leg in one eth_call. This legacy path cannot inspect developer drafts.
     */
    public Simulation simulate(String id) {
        if (developerStore != null && developerStore.developerIntent(id)) {
            throw new IllegalArgumentException("no unsigned swap draft " + id);
        }
        SwapDraft d = drafts.get(id);
        if (d == null) throw new IllegalArgumentException("no unsigned swap draft " + id + ": it was signed already or expired; ask the agent for a new one");
        return simulate(d, null);
    }

    /** Reads the original immutable draft from tenant-qualified storage, including after a restart. */
    Simulation simulateDeveloper(String tenant, String id) {
        if (developerStore == null) throw new IllegalStateException("Developer storage is not configured");
        var row = developerStore.intent(tenant, id);
        var binding=developerStore.activeBinding(row);
        WalletProperties.Policy boundPolicy = binding.configuration();
        if (!java.util.Set.of("DRAFT", "AUTHORIZED").contains(row.status())) {
            throw new DeveloperApiException(409, "INTENT_STATE", "Intent cannot be simulated after execution admission.");
        }
        return simulate(row.draft(), boundPolicy, binding.constraints());
    }

    private Simulation simulate(SwapDraft d, WalletProperties.Policy boundPolicy) {
        return simulate(d,boundPolicy,DeveloperConstraints.unrestricted());
    }
    private Simulation simulate(SwapDraft d, WalletProperties.Policy boundPolicy,DeveloperConstraints constraints) {
        var exclusions=constraints.check(props,d.intent().tokenIn(),d.intent().tokenOut(),d.intent().amountIn());
        if(!exclusions.isEmpty()) return new Simulation(null,d.tokenOut(),d.minOut(),d.route(),exclusions);
        SwapIntent intent = d.intent();
        Chain me = account(d.wallet());
        long now = Instant.now().getEpochSecond();
        boolean used = store.nonceUsed(intent.nonce());
        var to = new ArrayList<String>();
        var data = new ArrayList<String>();
        BigInteger value = BigInteger.ZERO;
        String route = d.route();
        List<String> reasons;
        Token out = props.token(intent.tokenOut());
        if (SwapIntent.NATIVE.equalsIgnoreCase(intent.tokenIn())) {
            reasons = new ArrayList<>(policy.check(intent, intent.amountIn(), now, used));
            if (boundPolicy != null) reasons.addAll(policy.check(boundPolicy, intent, intent.amountIn(), now, used));
            value = intent.amountIn();
            to.add(intent.tokenOut());
            data.add(DEPOSIT);
        } else {
            Token in = props.token(intent.tokenIn());
            BigInteger held = erc20(intent.tokenIn(), "balanceOf", new Address(me.wallet()));
            if (held.compareTo(intent.amountIn()) < 0) {   // else the router reverts with a bare "STF"
                return new Simulation(null, d.tokenOut(), d.minOut(), route, List.of("the wallet holds only " + in.format(held) + " " + d.tokenIn()));
            }
            Solver solver = solver(in, out, intent.amountIn(),constraints);
            Plan plan = Solver.winner(solver.bids(routing(), null)).orElseThrow(this::noRoute);
            reasons = new ArrayList<>(policy.check(intent, plan.amountOut(), now, used));
            if (boundPolicy != null) reasons.addAll(policy.check(boundPolicy, intent, plan.amountOut(), now, used));
            boolean partial = plan.amountOut().compareTo(intent.minAmountOut()) < 0;
            if (partial) {
                Optional<Plan> part = intent.allowPartialFill() ? Solver.winner(solver.bids(routing(), intent.minAmountOut())) : Optional.empty();
                if (part.isEmpty()) {
                    reasons.add("the best fill now pays " + out.format(plan.amountOut()) + ", below the minimum of " + d.minOut());
                    return new Simulation(null, d.tokenOut(), d.minOut(), plan.describe(), reasons);
                }
                plan = part.get();
            }
            route = plan.describe();
            totals(plan).forEach((router, amount) -> {
                to.add(intent.tokenIn());
                data.add(approve(router, amount));
            });
            for (Leg l : plan.legs()) {
                to.add(l.route().router());
                data.add(dexes.swapCalldata(l.route(), intent.tokenIn(), intent.tokenOut(), l.amountIn(), legMin(intent, plan, l, partial),
                        intent.deadline(), me.wallet()));
            }
        }
        try {
            BigInteger got = me.dryRun(to, data, value, intent.tokenOut());
            return new Simulation(out.format(got), d.tokenOut(), d.minOut(), route, reasons);
        } catch (IllegalStateException e) {
            reasons.add("it would revert: " + e.getMessage());
            return new Simulation(null, d.tokenOut(), d.minOut(), route, reasons);
        }
    }

    /**
     * Runs a signed intent as the wallet that signed it.
     * @param wallet the address that says it signed, or null for the demo wallet; the signature must recover to it
     */
    public Trade execute(SwapIntent intent, String signature, String wallet) {
        return execute(intent, signature, wallet, false);
    }

    /** Internal v1 admission; deliberately absent from REST/MCP tool interfaces. */
    Trade executeDeveloper(SwapIntent intent, String signature, String wallet) {
        return execute(intent, signature, wallet, true);
    }

    record SafePlan(List<SafeContracts.Call> calls,List<String> providers,BigInteger quotedOut) {}
    /** Fixed full-fill calls only; Safe owners sign this batch and the Safe contract executes it. */
    SafePlan safePlan(SwapIntent intent,String safe,WalletProperties.Policy bound,DeveloperConstraints constraints,SafeContracts contracts) {
        if(intent.allowPartialFill())throw new IllegalArgumentException("Safe batches require atomic full fills.");
        var calls=new ArrayList<SafeContracts.Call>();var providers=new ArrayList<String>();var routers=new ArrayList<String>();
        Plan plan=null;boolean wrap=SwapIntent.NATIVE.equalsIgnoreCase(intent.tokenIn());BigInteger quoted;
        if(wrap) {
            if(!intent.tokenOut().equalsIgnoreCase(require("WBNB").address()))throw new IllegalArgumentException("Native input only supports WBNB wrapping.");
            quoted=intent.amountIn();providers.add("WBNB.deposit");
        } else {
            var selected=Solver.winner(solver(require(intent.tokenIn()),require(intent.tokenOut()),intent.amountIn(),constraints).bids(routing(),null));
            if(selected.isEmpty())throw new DeveloperApiException(409,"NO_ROUTE","No permitted full-fill route is available.");
            plan=selected.get();quoted=plan.amountOut();routers.addAll(totals(plan).keySet());
            providers.addAll(plan.legs().stream().map(leg->leg.route().dex().name()).distinct().toList());
        }
        var reasons=new ArrayList<>(policy.check(intent,quoted,DeveloperStore.now(),store.nonceUsed(intent.nonce())));
        reasons.addAll(policy.check(bound,intent,quoted,DeveloperStore.now(),store.nonceUsed(intent.nonce())));
        reasons.addAll(constraints.check(props,intent.tokenIn(),intent.tokenOut(),intent.amountIn()));
        if(constraints.allowedProtocols()!=null&&providers.stream().anyMatch(p->!constraints.allowedProtocols().contains(p)))reasons.add("The Safe batch uses a provider outside this policy.");
        if(quoted.compareTo(intent.minAmountOut())<0)reasons.add("The current full-fill quote is below the signed minimum.");
        if(!reasons.isEmpty())throw new DeveloperApiException(409,"POLICY_REJECTED",String.join("; ",reasons));
        calls.add(new SafeContracts.Call(contracts.checkpoint(),"0",contracts.begin(intent,routers),"Start exact-input/output and deadline checkpoint"));
        if(wrap)calls.add(new SafeContracts.Call(intent.tokenOut(),intent.amountIn().toString(),DEPOSIT,"Wrap native BNB into WBNB"));
        else {
            for(var entry:totals(plan).entrySet()) {
                calls.add(new SafeContracts.Call(intent.tokenIn(),"0",approve(entry.getKey(),BigInteger.ZERO),"Reset existing router allowance"));
                calls.add(new SafeContracts.Call(intent.tokenIn(),"0",approve(entry.getKey(),entry.getValue()),"Approve only this batch's exact router input"));
            }
            for(var leg:plan.legs())calls.add(new SafeContracts.Call(leg.route().router(),"0",dexes.swapCalldata(leg.route(),intent.tokenIn(),intent.tokenOut(),leg.amountIn(),legMin(intent,plan,leg,false),intent.deadline(),safe),"Swap to the Safe with the signed minimum and deadline"));
            for(String router:routers)calls.add(new SafeContracts.Call(intent.tokenIn(),"0",approve(router,BigInteger.ZERO),"Clear remaining router allowance"));
        }
        calls.add(new SafeContracts.Call(contracts.checkpoint(),"0",contracts.finish(routers),"Assert exact input, minimum output and zero remaining allowances"));
        return new SafePlan(List.copyOf(calls),List.copyOf(providers),quoted);
    }

    private Trade execute(SwapIntent intent, String signature, String wallet, boolean developerAdmission) {
        if (wallet != null && !wallet.equalsIgnoreCase(chain.wallet())
                && wallet.equalsIgnoreCase(org.web3j.crypto.Credentials.create(props.orders().solverKey()).getAddress()))
            throw new IllegalArgumentException("The server solver wallet is unavailable for visitor execution.");
        Chain me = account(wallet);
        // one swap at a time per wallet: they share its transaction nonces and allowances
        return coordinated(me.wallet(),intent.nonce().toString(),()->execute(intent,signature,me,developerAdmission));
    }

    private Trade execute(SwapIntent intent, String signature, Chain me, boolean developerAdmission) {
        try {
            String recovered = signer.recover(intent, signature);
            if (!recovered.equalsIgnoreCase(me.wallet())) {
                Progress.fail("signature", "Recovered " + recovered + ", not the wallet: a field changed after signing");
                return record(me, intent, "BLOCKED", null, null, null, "signature does not match this intent: recovered "
                        + recovered + ", expected " + me.wallet() + " (a field was changed after signing, or another key signed it)");
            }
            Progress.ok("signature", "ecrecover gives the wallet's own address", Map.of("signer", recovered));
        } catch (SignatureException | RuntimeException e) {
            Progress.fail("signature", "Malformed signature");
            return record(me, intent, "BLOCKED", null, null, null, "signature is malformed: " + e.getMessage());
        }

        var binding=developerStore==null?null:developerStore.executionBinding(intent,me.wallet(),developerAdmission);
        WalletProperties.Policy boundPolicy=binding==null?null:binding.configuration();
        DeveloperConstraints constraints=binding==null?DeveloperConstraints.unrestricted():binding.constraints();
        var exclusions=constraints.check(props,intent.tokenIn(),intent.tokenOut(),intent.amountIn());
        if(!exclusions.isEmpty()) return record(me,intent,"BLOCKED",null,null,null,String.join("; ",exclusions));
        if (SwapIntent.NATIVE.equalsIgnoreCase(intent.tokenIn())) return wrap(me, intent, boundPolicy,developerAdmission);

        Progress.run("policy", "Fresh quotes from every solver, then token allowlist, per-trade cap, slippage, deadline and nonce");

        Token in = props.token(intent.tokenIn()), out = props.token(intent.tokenOut());
        boolean quotable = in != null && out != null && intent.amountIn().signum() > 0;
        Solver solver = quotable ? solver(in, out, intent.amountIn(),constraints) : null;
        Optional<Plan> best = quotable ? Solver.winner(solver.bids(routing(), null)) : Optional.empty();
        var reasons = new ArrayList<>(policy.check(intent, best.map(Plan::amountOut).orElse(null),
                Instant.now().getEpochSecond(), store.nonceUsed(intent.nonce())));
        if (boundPolicy != null) reasons.addAll(policy.check(boundPolicy, intent, best.map(Plan::amountOut).orElse(null),
                Instant.now().getEpochSecond(), store.nonceUsed(intent.nonce())));
        if (quotable && best.isEmpty()) reasons.add("no pool on " + dexNames() + " has liquidity for this pair");
        boolean shortOfMin = best.isPresent() && best.get().amountOut().compareTo(intent.minAmountOut()) < 0;
        String symbolIn = props.symbol(intent.tokenIn()), symbolOut = props.symbol(intent.tokenOut());
        if (shortOfMin && !intent.allowPartialFill()) {
            reasons.add("the best fill now pays %s %s, below minAmountOut %s %s; with allowPartialFill only the parts that meet that price would fill"
                    .formatted(out.format(best.get().amountOut()), symbolOut, out.format(intent.minAmountOut()), symbolOut));
        }
        if (!reasons.isEmpty()) {
            Progress.fail("policy", String.join("; ", reasons));
            return record(me, intent, "BLOCKED", best.orElse(null), null, null, String.join("; ", reasons));
        }
        Progress.ok("policy", "All checks passed", Map.of("cap", policy.policy().perTradeCap().get(symbolIn) + " " + symbolIn,
                "maxSlippage", policy.policy().maxSlippageBps() / 100.0 + "%", "routing", routing(), "plan", best.get().describe()));

        Plan plan = best.get();
        if (shortOfMin) {   // allowPartialFill: re-solve for only the parts that pay the limit price
            Optional<Plan> partial = solve(solver, in, out, intent.minAmountOut());
            if (partial.isEmpty()) {
                return record(me, intent, "BLOCKED", plan, null, null, "no part of the trade pays the limit price of "
                        + price(in, out, intent.amountIn(), intent.minAmountOut()) + " " + symbolOut + " per " + symbolIn);
            }
            plan = partial.get();
        }
        String budgetFailure=budgetCheckpoint(intent,me.wallet(),developerAdmission);
        if(budgetFailure!=null) return record(me,intent,"BLOCKED",null,null,null,budgetFailure);
        if (!store.useNonce(intent.nonce())) {
            Progress.fail("nonce", "Nonce already used: replay");
            return record(me, intent, "BLOCKED", plan, null, null, "nonce " + intent.nonce() + " was already used (replay)");
        }
        Progress.ok("nonce", "Nonce burned: this intent can never run again", Map.of("nonce", intent.nonce().toString()));
        return fill(me, intent, plan, shortOfMin, in, out);
    }

    /**
     * The signature is already checked. Policy (BNB per-trade cap, deadline, nonce, tokenOut WBNB), burn the nonce,
     * simulate WBNB.deposit with the BNB attached, send it, and count what the receipt's Deposit event says arrived.
     */
    private Trade wrap(Chain me, SwapIntent intent, WalletProperties.Policy boundPolicy,boolean developerAdmission) {
        Progress.run("policy", "BNB per-trade cap, deadline and nonce; a wrap pays exactly 1 WBNB per BNB");
        String amount = BNB.format(intent.amountIn()) + " BNB";
        var reasons = new ArrayList<>(policy.check(intent, intent.amountIn(), Instant.now().getEpochSecond(),
                store.nonceUsed(intent.nonce())));
        if (boundPolicy != null) reasons.addAll(policy.check(boundPolicy, intent, intent.amountIn(), Instant.now().getEpochSecond(),
                store.nonceUsed(intent.nonce())));
        if (intent.minAmountOut().compareTo(intent.amountIn()) > 0) {
            reasons.add("minAmountOut %s WBNB is more than the %s wrapped; a wrap pays exactly 1 WBNB per BNB"
                    .formatted(BNB.format(intent.minAmountOut()), amount));
        }
        if (!reasons.isEmpty()) {
            Progress.fail("policy", String.join("; ", reasons));
            return record(me, intent, "BLOCKED", null, null, null, null, String.join("; ", reasons));
        }
        Progress.ok("policy", "All checks passed", Map.of("cap", policy.policy().perTradeCap().get("BNB") + " BNB",
                "maxSlippage", "0% (1 WBNB per BNB)", "routing", "wrap", "plan", "WBNB.deposit"));
        String budgetFailure=budgetCheckpoint(intent,me.wallet(),developerAdmission);
        if(budgetFailure!=null) return record(me,intent,"BLOCKED",null,null,null,budgetFailure);
        if (!store.useNonce(intent.nonce())) {
            Progress.fail("nonce", "Nonce already used: replay");
            return record(me, intent, "BLOCKED", null, null, null, null, "nonce " + intent.nonce() + " was already used (replay)");
        }
        Progress.ok("nonce", "Nonce burned: this intent can never run again", Map.of("nonce", intent.nonce().toString()));

        String wbnb = intent.tokenOut(), calldata = DEPOSIT;
        var leg = Map.<String, Object>of("route", "WBNB", "dex", "WBNB", "router", wbnb, "fn", "deposit", "amount", amount,
                "out", BNB.format(intent.amountIn()), "leg", 1, "legs", 1);
        Progress.run("simulate", "eth_call WBNB.deposit() with " + amount + " attached", leg);
        Optional<String> revert = me.simulate(wbnb, calldata, intent.amountIn());
        if (revert.isPresent()) {
            Progress.fail("simulate", "WBNB.deposit: " + revert.get());
            return record(me, intent, "FAILED", "WBNB.deposit", intent.amountIn(), null, null, "WBNB.deposit reverted in simulation: " + revert.get());
        }
        Progress.ok("simulate", "Dry run passed: no revert", with(with(with(with(leg, "selector", calldata), "bytes", 4),
                "calldata", calldata), "minOut", BNB.format(intent.minAmountOut()) + " WBNB"));
        Progress.run("send", "Wrap " + amount + " into WBNB", leg);
        try {
            TransactionReceipt receipt = me.send(wbnb, calldata, intent.amountIn());
            String dst = "0x" + "0".repeat(24) + me.wallet().substring(2).toLowerCase();
            BigInteger got = receipt.getLogs().stream()
                    .filter(l -> l.getAddress().equalsIgnoreCase(wbnb) && l.getTopics().size() == 2
                            && l.getTopics().get(0).equals(DEPOSIT_TOPIC) && l.getTopics().get(1).equalsIgnoreCase(dst))
                    .map(Log::getData).map(Numeric::toBigInt).reduce(BigInteger.ZERO, BigInteger::add);
            Progress.ok("send", "Mined", mined(leg, receipt));
            return record(me, intent, "FILLED", "WBNB.deposit", intent.amountIn(), got, receipt.getTransactionHash(), "");
        } catch (Exception e) {
            Progress.fail("send", "WBNB.deposit: " + e.getMessage());
            return record(me, intent, "FAILED", "WBNB.deposit", intent.amountIn(), null, null, e.getMessage());
        }
    }

    /**
     * Exact approval per router, then every leg simulated before any is sent, then the legs one by one.
     * Each leg's router enforces its own minimum on-chain: its share of minAmountOut by quote for a full fill,
     * the limit price times its amount for a partial fill.
     */
    private Trade fill(Chain me, SwapIntent intent, Plan plan, boolean partial, Token in, Token out) {
        String symbolIn = props.symbol(intent.tokenIn()), symbolOut = props.symbol(intent.tokenOut());
        var approved = new ArrayList<String>();
        var ready = new LinkedHashMap<Leg, String>();
        var problems = new ArrayList<String>();
        try {
            for (var e : totals(plan).entrySet()) {
                String router = e.getKey(), dex = dexName(router), amount = in.format(e.getValue()) + " " + symbolIn;
                var data = Map.<String, Object>of("spender", router, "dex", dex, "amount", amount);
                Progress.run("approve", "approve(" + dex + " router, exactly " + amount + ")", data);
                approved.add(router);
                String tx = approveExact(me, intent.tokenIn(), router, e.getValue());
                Progress.ok("approve", tx == null ? "Allowance was already exactly " + amount : "Exact approval mined: " + amount,
                        tx == null ? data : with(data, "tx", tx));
            }
        } catch (Exception e) {
            Progress.fail("approve", e.getMessage());
            // Sent but unconfirmed: the allowance may still read 0, so reset without checking; the later nonce lands after it.
            if (e instanceof TransactionException te && te.getTransactionHash().isPresent()) {
                try {
                    me.send(intent.tokenIn(), approve(approved.get(approved.size() - 1), BigInteger.ZERO));
                } catch (Exception r) {
                    log.warn("could not reset the unconfirmed approval {}: {}", te.getTransactionHash().get(), r.getMessage());
                }
            }
            revoke(me, intent.tokenIn(), approved);
            return record(me, intent, "FAILED", plan, null, null, e.getMessage());
        }

        int n = plan.legs().size(), i = 0;
        for (Leg l : plan.legs()) {
            BigInteger legMin = legMin(intent, plan, l, partial);
            String calldata = dexes.swapCalldata(l.route(), intent.tokenIn(), intent.tokenOut(), l.amountIn(), legMin,
                    intent.deadline(), me.wallet());
            var leg = legInfo(l, ++i, n, in, out);
            Progress.run("simulate", "eth_call " + l.route().function() + " on " + l.route().label() + " with the exact calldata", leg);
            Optional<String> revert = me.simulate(l.route().router(), calldata);
            if (revert.isPresent()) {
                Progress.fail("simulate", l.route().label() + ": " + revert.get());
                problems.add(l.route().label() + " reverted in simulation: " + revert.get());
                if (!intent.allowPartialFill()) break;
                continue;
            }
            Progress.ok("simulate", "Dry run passed: no revert", with(with(with(with(leg, "selector", calldata.substring(0, 10)),
                    "bytes", (calldata.length() - 2) / 2), "calldata", calldata), "minOut", out.format(legMin) + " " + symbolOut));
            ready.put(l, calldata);
        }
        if (ready.isEmpty() || (!problems.isEmpty() && !intent.allowPartialFill())) {
            revoke(me, intent.tokenIn(), approved);
            return record(me, intent, "FAILED", plan, null, null, String.join("; ", problems));
        }

        var filled = new ArrayList<Leg>();
        var txs = new ArrayList<String>();
        BigInteger got = BigInteger.ZERO;
        var late = new LinkedHashMap<Leg, Map<String, Object>>();   // sent, but no receipt within the wait
        i = 0;
        for (var e : ready.entrySet()) {
            Leg l = e.getKey();
            var leg = legInfo(l, ++i, ready.size(), in, out);
            Progress.run("send", "Leg " + i + "/" + ready.size() + ": " + leg.get("amount") + " into " + l.route().label(), leg);
            try {
                TransactionReceipt receipt = me.send(l.route().router(), e.getValue());
                got = got.add(received(me, receipt, intent.tokenOut()));
                filled.add(l);
                txs.add(receipt.getTransactionHash());
                Progress.ok("send", "Mined", mined(leg, receipt));
            } catch (Exception ex) {
                Progress.fail("send", l.route().label() + ": " + ex.getMessage());
                if (ex instanceof TransactionException te && te.getTransactionHash().isPresent()) late.put(l, with(leg, "tx", te.getTransactionHash().get()));
                else problems.add(l.route().label() + " failed: " + ex.getMessage());
                if (!intent.allowPartialFill()) break;
            }
        }
        revoke(me, intent.tokenIn(), approved);

        // The reset is sent with a later nonce, so once it is mined every swap sent before it is too:
        // a leg whose receipt wait timed out has now either filled or reverted, and the record says which.
        for (var e : late.entrySet()) {
            Leg l = e.getKey();
            String hash = (String) e.getValue().get("tx");
            Optional<TransactionReceipt> receipt = chain.receipt(hash);
            if (receipt.isPresent() && receipt.get().isStatusOK()) {
                got = got.add(received(me, receipt.get(), intent.tokenOut()));
                filled.add(l);
                txs.add(hash);
                Progress.ok("send", "Mined after the receipt wait timed out", mined(e.getValue(), receipt.get()));
            } else {
                problems.add(l.route().label() + " failed: " + (receipt.isPresent() ? "transaction " + hash + " reverted"
                        : "no receipt for " + hash + " yet; it may still mine"));
            }
        }

        BigInteger filledIn = filled.stream().map(Leg::amountIn).reduce(BigInteger.ZERO, BigInteger::add);
        if (filled.isEmpty()) return record(me, intent, "FAILED", plan, null, null, String.join("; ", problems));
        Plan done = new Plan(plan.solver(), filled);
        if (filledIn.equals(intent.amountIn())) return record(me, intent, "FILLED", done, got, String.join(",", txs), "");
        String why = "partial fill: %s of %s %s filled at or above %s %s per %s; the rest stays in the wallet".formatted(
                in.format(filledIn), in.format(intent.amountIn()), symbolIn,
                price(in, out, intent.amountIn(), intent.minAmountOut()), symbolOut, symbolIn);
        if (!intent.allowPartialFill()) why += "; the intent asked for all or nothing, but legs are separate transactions";
        if (!problems.isEmpty()) why += "; " + String.join("; ", problems);
        return record(me, intent, "PARTIAL", done, got, String.join(",", txs), why);
    }

    /** What a wallet holds on the fork now; null for the demo wallet. */
    public Map<String, String> balances(String wallet) {
        return balances(account(wallet), DefaultBlockParameterName.LATEST);
    }

    /** What the wallet really holds on BSC: its balances at the fork's own block, before anything was traded here. */
    public Snapshot snapshot(String wallet) {
        Chain me = account(wallet);
        long block = chain.forkBlock();
        Snapshot s = snapshots.get(me.wallet());
        if (s != null && s.block() == block) return s;
        snapshots.values().removeIf(old -> old.block() != block);   // re-forked: every older snapshot is stale
        s = new Snapshot(block, balances(me, DefaultBlockParameter.valueOf(BigInteger.valueOf(block))));
        snapshots.put(me.wallet(), s);
        return s;
    }

    private Map<String, String> balances(Chain me, DefaultBlockParameter at) {
        var balances = new LinkedHashMap<String, String>();
        balances.put("BNB", BNB.format(me.nativeBalance(at)));
        props.tokens().forEach((symbol, token) -> balances.put(symbol, token.format(erc20(at, token.address(), "balanceOf",
                new Address(me.wallet())))));
        return balances;
    }

    /** Approves exactly amountIn, never more. Skipped only if the allowance already equals it. */
    private String approveExact(Chain me, String token, String spender, BigInteger amount) throws Exception {
        if (erc20(token, "allowance", new Address(me.wallet()), new Address(spender)).equals(amount)) return null;
        return me.send(token, approve(spender, amount)).getTransactionHash();
    }

    private Solver solver(Token in, Token out, BigInteger amountIn) {
        return solver(in,out,amountIn,DeveloperConstraints.unrestricted());
    }
    private Solver solver(Token in,Token out,BigInteger amountIn,DeveloperConstraints constraints) {
        var routes=dexes.routes(in.address(),out.address(),amountIn).stream()
                .filter(r->constraints.allowedProtocols()==null || constraints.allowedProtocols().contains(r.dex().name())).toList();
        return new Solver(routes, amountIn, (r, a) -> dexes.quote(r, in.address(), out.address(), a));
    }

    private String routing() {
        return policy.policy().routing();
    }

    /** Every pool for the whole amount, reported to the chat page as they come back. */
    private Map<String, String> quoteRoutes(Solver solver, Token in, Token out, BigInteger amountIn) {
        String symbolOut = props.symbol(out.address());
        Progress.run("quote", "eth_call every pool on " + dexNames() + " for " + in.format(amountIn) + " "
                + props.symbol(in.address()) + " → " + symbolOut);
        solver.prefetch();
        var routes = new LinkedHashMap<String, String>();
        var venues = new LinkedHashMap<String, String>();
        Route best = null;
        for (Route r : solver.routes()) {
            BigInteger o = solver.out(r, amountIn);
            if (o == null) continue;
            routes.put(r.label(), out.format(o));
            venues.put(r.label(), r.dex().name());
            if (best == null || o.compareTo(solver.out(best, amountIn)) > 0) best = r;
        }
        if (best == null) Progress.fail("quote", "No pool takes the whole amount");
        else Progress.ok("quote", "Best single pool " + best.label() + ": " + routes.get(best.label()) + " " + symbolOut,
                Map.of("routes", routes, "venues", venues, "best", best.label(), "router", best.router(), "token", symbolOut));
        return routes;
    }

    /** Runs the solvers the routing mode allows and reports every bid; empty when none can fill anything. */
    private Optional<Plan> solve(Solver solver, Token in, Token out, BigInteger minOut) {
        String symbolIn = props.symbol(in.address()), symbolOut = props.symbol(out.address());
        Progress.run("solve", (minOut == null ? "Solvers bid for the whole amount" : "Solvers bid for the parts that pay the limit price")
                + " (routing: " + routing() + ")");
        List<Plan> bids = solver.bids(routing(), minOut);
        Optional<Plan> win = Solver.winner(bids);
        if (win.isEmpty()) {
            Progress.fail("solve", minOut == null ? "No solver found a fill" : "No part of the trade pays the limit price");
            return win;
        }
        Plan w = win.get();
        var board = bids.stream().map(p -> Map.of("solver", p.solver(), "route", p.describe(), "in", in.format(p.amountIn()),
                "out", out.format(p.amountOut()), "legs", p.legs().stream().map(l -> legInfo(l, 0, 0, in, out)).toList(),
                "winner", p == w)).toList();
        Progress.ok("solve", (bids.size() > 1 ? bids.size() + " bids; " : "") + w.solver() + " wins: " + w.describe() + " → "
                        + out.format(w.amountOut()) + " " + symbolOut,
                Map.of("routing", routing(), "token", symbolOut, "tokenIn", symbolIn, "bids", board, "winner", w.solver(),
                        "partial", minOut != null));
        return win;
    }

    private Map<String, Object> legInfo(Leg l, int i, int n, Token in, Token out) {
        return Map.of("route", l.route().label(), "dex", l.route().dex().name(), "router", l.route().router(),
                "fn", l.route().function(), "amount", in.format(l.amountIn()) + " " + props.symbol(in.address()),
                "out", out.format(l.quotedOut()), "leg", i, "legs", n);
    }

    private Map<String, Object> mined(Map<String, Object> leg, TransactionReceipt receipt) {
        return with(with(with(with(leg, "tx", receipt.getTransactionHash()), "block", receipt.getBlockNumber().toString()),
                "gas", receipt.getGasUsed().toString()), "transfers", transfers(receipt));
    }

    private static Map<String, Object> with(Map<String, Object> m, String k, Object v) {
        var copy = new LinkedHashMap<>(m);
        copy.put(k, v);
        return copy;
    }

    private String dexNames() {
        return String.join(", ", props.dexes().stream().map(WalletProperties.Dex::name).toList());
    }

    private String dexName(String router) {
        return props.dexes().stream().filter(d -> d.router().equalsIgnoreCase(router)).map(WalletProperties.Dex::name)
                .findFirst().orElse(router);
    }

    private IllegalArgumentException noRoute() {
        return new IllegalArgumentException("no pool on " + dexNames() + " has liquidity for this pair and amount");
    }

    /** tokenOut per tokenIn at minOut, 6 significant digits. */
    private static String price(Token in, Token out, BigInteger amountIn, BigInteger minOut) {
        return out.toDecimal(minOut).divide(in.toDecimal(amountIn), new MathContext(6)).stripTrailingZeros().toPlainString();
    }

    /** What each router must be approved for: exactly the sum of its legs. */
    private static Map<String, BigInteger> totals(Plan plan) {
        var totals = new LinkedHashMap<String, BigInteger>();
        plan.legs().forEach(l -> totals.merge(l.route().router(), l.amountIn(), BigInteger::add));
        return totals;
    }

    /** One leg's own minimum: its share of minAmountOut by quote, or for a partial fill the limit price times its amount. */
    private static BigInteger legMin(SwapIntent intent, Plan plan, Leg l, boolean partial) {
        return partial ? ceilDiv(l.amountIn().multiply(intent.minAmountOut()), intent.amountIn())
                : ceilDiv(l.quotedOut().multiply(intent.minAmountOut()), plan.amountOut());
    }

    private static BigInteger ceilDiv(BigInteger a, BigInteger b) {
        BigInteger[] qr = a.divideAndRemainder(b);
        return qr[1].signum() == 0 ? qr[0] : qr[0].add(BigInteger.ONE);
    }

    /** Leaves no allowance behind: a dropped or failed leg would otherwise leave its approval unspent. */
    private void revoke(Chain me, String token, List<String> spenders) {
        for (String spender : spenders) {
            try {
                if (erc20(token, "allowance", new Address(me.wallet()), new Address(spender)).signum() > 0) {
                    me.send(token, approve(spender, BigInteger.ZERO));
                    Progress.ok("revoke", "Leftover approval for " + dexName(spender) + " reset to 0", Map.of("spender", spender));
                }
            } catch (Exception e) {
                log.warn("could not revoke allowance of {} for {}: {}", token, spender, e.getMessage());
            }
        }
    }

    private static String approve(String spender, BigInteger amount) {
        return FunctionEncoder.encode(new Function("approve", List.of(new Address(spender), new Uint256(amount)), List.of()));
    }

    private BigInteger erc20(String token, String method, Address... args) {
        return erc20(DefaultBlockParameterName.LATEST, token, method, args);
    }

    private BigInteger erc20(DefaultBlockParameter at, String token, String method, Address... args) {
        Function fn = new Function(method, List.of(args), List.of(new TypeReference<Uint256>() {}));
        return chain.call(token, fn, at).map(out -> (BigInteger) out.get(0).getValue())
                .orElseThrow(() -> new IllegalStateException(method + " reverted on " + token));
    }

    /** Every allowlisted-token Transfer in the receipt, so the chat page can draw where the funds actually went. */
    private List<Map<String, String>> transfers(TransactionReceipt receipt) {
        return receipt.getLogs().stream()
                .filter(l -> l.getTopics().size() == 3 && l.getTopics().get(0).equals(TRANSFER_TOPIC) && props.token(l.getAddress()) != null)
                .map(l -> Map.of("token", props.symbol(l.getAddress()), "from", topicAddress(l.getTopics().get(1)),
                        "to", topicAddress(l.getTopics().get(2)), "amount", props.token(l.getAddress()).format(Numeric.toBigInt(l.getData()))))
                .toList();
    }

    private static String topicAddress(String topic) {
        return "0x" + topic.substring(topic.length() - 40);
    }

    /** Sum of tokenOut Transfer events to the wallet in this receipt: what we actually got. */
    private BigInteger received(Chain me, TransactionReceipt receipt, String tokenOut) {
        String to = "0x" + "0".repeat(24) + me.wallet().substring(2).toLowerCase();
        return receipt.getLogs().stream()
                .filter(l -> l.getAddress().equalsIgnoreCase(tokenOut) && l.getTopics().size() == 3
                        && l.getTopics().get(0).equals(TRANSFER_TOPIC) && l.getTopics().get(2).equalsIgnoreCase(to))
                .map(Log::getData).map(Numeric::toBigInt).reduce(BigInteger.ZERO, BigInteger::add);
    }

    private Trade record(Chain me, SwapIntent i, String status, Plan plan, BigInteger realized, String txHash, String reasons) {
        return record(me, i, status, plan == null ? null : plan.describe(), plan == null ? null : plan.amountOut(), realized, txHash, reasons);
    }

    private Trade record(Chain me, SwapIntent i, String status, String route, BigInteger quoted, BigInteger realized, String txHash,
                         String reasons) {
        boolean wrap = SwapIntent.NATIVE.equalsIgnoreCase(i.tokenIn());
        String in = wrap ? "BNB" : Optional.ofNullable(props.symbol(i.tokenIn())).orElse(i.tokenIn());
        String out = Optional.ofNullable(props.symbol(i.tokenOut())).orElse(i.tokenOut());
        Token tIn = wrap ? BNB : props.token(i.tokenIn()), tOut = props.token(i.tokenOut());
        Trade trade = store.insert(new Trade(null, Instant.now(), status, in, out, fmt(tIn, i.amountIn()),
                route, quoted == null ? null : fmt(tOut, quoted),
                fmt(tOut, i.minAmountOut()), realized == null ? null : fmt(tOut, realized),
                i.nonce().toString(), txHash, reasons, me.wallet()));
        log.info("{} {} {} -> {} {}", status, trade.amountIn(), in, out, reasons);
        return trade;
    }

    private static String fmt(Token token, BigInteger raw) {
        return token == null ? raw.toString() : token.format(raw);
    }

    private Token require(String symbolOrAddress) {
        Token t = props.token(symbolOrAddress);
        if (t == null) throw new IllegalArgumentException(symbolOrAddress + " is not on the token allowlist " + props.tokens().keySet());
        return t;
    }
}
