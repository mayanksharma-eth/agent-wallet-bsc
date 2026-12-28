package com.agentwallet;

import com.agentwallet.Orders.OrderRequest;
import com.agentwallet.Orders.OrderView;
import com.agentwallet.SignatureGuard.Verdict;
import com.agentwallet.Store.Trade;
import com.agentwallet.WalletService.QuoteView;
import com.agentwallet.WalletService.SwapDraft;
import java.util.List;
import java.util.Map;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/** The MCP surface. Same code paths as the REST API. */
@Component
public class WalletTools {

    /** ToolContext key: the address a chat turn acts for. */
    static final String WALLET = "wallet";

    private final WalletService wallet;
    private final SignatureGuard guard;
    private final Store store;
    private final Orders orders;

    public WalletTools(WalletService wallet, SignatureGuard guard, Store store, Orders orders) {
        this.wallet = wallet;
        this.guard = guard;
        this.store = store;
        this.orders = orders;
    }

    /** The visitor's connected wallet, set by the chat turn and never by the model; null (MCP, or none connected) is the demo wallet. */
    private static String who(ToolContext context) {
        return (String) context.getContext().get(WALLET);
    }

    // ponytail: the server signs orders, cancels and Permit2 allowances for the one demo wallet; a visitor's own wallet would
    // have to sign the Permit2 witness in the browser and have its allowance kept in sync
    private static void demoWalletOnly(ToolContext context) {
        if (who(context) != null) {
            throw new IllegalArgumentException("limit and stop-loss orders only work with the demo wallet for now; with a connected "
                    + "wallet, swaps and wrapping BNB work. The user can switch back to the demo wallet on the page");
        }
    }

    @Tool(name = "quote_swap", description = "Quote a swap on BNB Smart Chain across every pool of the wallet's DEXes (PancakeSwap and "
            + "Uniswap, V2 and each V3 fee tier). Returns each pool's quote and the plan the owner's routing mode picks: one pool, a "
            + "split across DEXes, or the winner of a solver competition. Read-only.")
    public QuoteView quoteSwap(
            @ToolParam(description = "token to sell: WBNB, USDT, USDC, BUSD, CAKE or its address. Not native BNB, which only "
                    + "wrap_bnb can use: never put WBNB here when the user said BNB") String tokenIn,
            @ToolParam(description = "token to buy: WBNB, USDT, USDC, BUSD, CAKE or its address") String tokenOut,
            @ToolParam(description = "amount of tokenIn in token units, e.g. \"0.5\"") String amount) {
        return wallet.quote(tokenIn, tokenOut, amount);
    }

    @Tool(name = "swap", description = "Draft a token swap from the agent wallet. Drafts only: nothing is signed and nothing moves, "
            + "and you cannot sign. The wallet quotes every pool, lets the solvers bid by the owner's routing mode (one pool, a split "
            + "across DEXes, or a solver competition) and builds an EIP-712 SwapIntent with a minimum out. The user reads it and "
            + "signs it with the Sign swap button on the page within 5 minutes; only then does it run, if the signature, nonce, "
            + "policy (allowlist, per-trade cap, slippage, deadline) and an on-chain simulation all pass, approving the exact amount "
            + "only. For a limit order give minAmountOut; with allowPartialFill only the parts that pay at least that price fill "
            + "and the rest stays in the wallet.")
    public Map<String, Object> swap(
            @ToolParam(description = "token to sell: WBNB, USDT, USDC, BUSD, CAKE or its address. Not native BNB, which only "
                    + "wrap_bnb can use: never put WBNB here when the user said BNB") String tokenIn,
            @ToolParam(description = "token to buy: WBNB, USDT, USDC, BUSD, CAKE or its address") String tokenOut,
            @ToolParam(description = "amount of tokenIn in token units, e.g. \"0.5\"") String amount,
            @ToolParam(required = false, description = "max slippage in basis points; default 50 (0.5%)") Integer slippageBps,
            @ToolParam(required = false, description = "limit order: the least tokenOut to accept for the whole amount, in token "
                    + "units, e.g. \"900\"; overrides slippageBps") String minAmountOut,
            @ToolParam(required = false, description = "true to fill only the parts that pay at least minAmountOut / amount and "
                    + "keep the rest; default false: all of it or nothing") Boolean allowPartialFill,
            ToolContext context) {
        return drafted(wallet.draftIntent(tokenIn, tokenOut, amount, slippageBps == null ? 50 : slippageBps, minAmountOut,
                Boolean.TRUE.equals(allowPartialFill), who(context)));
    }

    @Tool(name = "wrap_bnb", description = "Draft wrapping the wallet's native BNB into WBNB, exactly 1 WBNB per BNB, through "
            + "WBNB.deposit. Drafts only: nothing is signed and nothing moves, and you cannot sign. The user signs it with the "
            + "Sign swap button on the page within 5 minutes; only then does it run, if the signature, nonce, policy (the owner's "
            + "BNB per-trade cap, deadline) and an on-chain simulation all pass. Native BNB can only be wrapped, never swapped directly.")
    public Map<String, Object> wrapBnb(@ToolParam(description = "amount of BNB in BNB units, e.g. \"0.5\"") String amount,
            ToolContext context) {
        return drafted(wallet.draftIntent("BNB", "WBNB", amount, 0, null, false, who(context)));
    }

    private static Map<String, Object> drafted(SwapDraft d) {
        return Map.of("draft", d, "next", "Show the user this draft in your own short words: amount, minimum out and route. "
                + "They sign it with the Sign swap button on the page (or the owner's POST /api/intents/" + d.id() + "/sign) "
                + "within 5 minutes. Until then nothing has moved, so never say it went through.");
    }

    @Tool(name = "check_signature", description = "Call before signing any EIP-712 typed-data request, e.g. from a dApp. "
            + "Returns LOW, MEDIUM or HIGH risk with reasons. Flags Permit and Permit2 approvals, unlimited amounts, "
            + "unknown spenders, long expirations and wrong chain ids.")
    public Verdict checkSignature(
            @ToolParam(description = "the full EIP-712 typed data as JSON: types, primaryType, domain, message") String typedData) {
        return guard.check(typedData);
    }

    @Tool(name = "get_balances", description = "Native BNB and allowlisted token balances of the agent wallet.")
    public Map<String, String> getBalances(ToolContext context) {
        return wallet.balances(who(context));
    }

    @Tool(name = "get_trades", description = "Recent swap attempts, newest first: FILLED, PARTIAL, BLOCKED or FAILED with reasons and tx hashes.")
    public List<Trade> getTrades(@ToolParam(required = false, description = "how many; default 20") Integer limit, ToolContext context) {
        return store.trades(wallet.account(who(context)).wallet(), limit == null ? 20 : limit);
    }

    @Tool(name = "draft_order", description = "Draft a limit or stop-loss order. Drafts only: nothing is signed and nothing moves. "
            + "The user reviews the returned summary and signs it themselves with the Sign button on the page; you cannot sign. "
            + "The order fills later, when the oracle's TWAP price reaches the trigger, at no less than its signed minimum out. "
            + "Every field must come from what the user said: if the pair, amount, whose price, the direction (rises or drops) "
            + "or the trigger is missing or unclear, ask the user instead of calling this. The wallet refuses a draft with a reason "
            + "if a field is invalid, the trigger is already met, or the pair has no allowlisted oracle pool.")
    public Map<String, Object> draftOrder(
            @ToolParam(description = "STOP_LOSS to sell a token when its own price drops (\"sell half my WBNB if it drops 10%\"), even if the "
                    + "user doesn't say stop-loss. LIMIT to buy a token when it drops, or to sell it when it rises") String orderType,
            @ToolParam(description = "token to sell: WBNB, USDT, USDC, BUSD, CAKE") String tokenIn,
            @ToolParam(description = "token to buy: WBNB, USDT, USDC, BUSD, CAKE") String tokenOut,
            @ToolParam(description = "amount of tokenIn in token units, e.g. \"0.5\", or a share of the balance, e.g. \"50%\"") String amount,
            @ToolParam(description = "the token whose price triggers the order: tokenIn or tokenOut (for \"buy WBNB if it drops "
                    + "to 500\" it is WBNB)") String priceToken,
            @ToolParam(description = "\"rises\" or \"drops\": the order fills when priceToken's price rises to the trigger or drops to it") String direction,
            @ToolParam(required = false, description = "priceToken's trigger price in the other token, e.g. \"500\"; give this or "
                    + "triggerChangePercent") String triggerPrice,
            @ToolParam(required = false, description = "a move from the current price in percent, e.g. \"15\" with direction drops "
                    + "for \"if it drops 15%\"; give this or triggerPrice") String triggerChangePercent,
            @ToolParam(required = false, description = "how far under the trigger price the fill may land, in basis points. Only if "
                    + "the user says; the default is the policy's max slippage for LIMIT and the stop-loss default for STOP_LOSS") Integer slippageBps,
            @ToolParam(required = false, description = "hours until the order expires; default 168 (7 days), at most 720") Integer expiresInHours,
            ToolContext context) {
        demoWalletOnly(context);
        OrderView v = orders.draft(new OrderRequest(orderType, tokenIn, tokenOut, amount, priceToken, direction, triggerPrice,
                triggerChangePercent, slippageBps, expiresInHours));
        return Map.of("order", v, "next", "Show the user this summary in your own short words, quoting the order line. "
                + "They sign it with the Sign button on the page; until then it is only a draft.");
    }

    @Tool(name = "list_orders", description = "The wallet's limit and stop-loss orders, newest first: DRAFT, OPEN, TRIGGERED, FILLED, "
            + "CANCELLED or EXPIRED, with each order's summary, fill transaction and reasons.")
    public List<OrderView> listOrders(@ToolParam(required = false, description = "how many; default 20") Integer limit, ToolContext context) {
        demoWalletOnly(context);
        return orders.list(limit == null ? 20 : limit);
    }

    @Tool(name = "cancel_order", description = "Cancel an order by id. A draft is discarded at once. A signed order needs the user: "
            + "this returns it with a Cancel button for the user to press, which invalidates its Permit2 nonce on-chain.")
    public Map<String, Object> cancelOrder(@ToolParam(description = "the order id") Long id, ToolContext context) {
        demoWalletOnly(context);
        OrderView v = orders.get(id);
        if (v.status().equals("DRAFT")) return Map.of("order", orders.cancel(id), "next", "The draft is discarded.");
        if (!v.status().equals("OPEN") && !v.status().equals("TRIGGERED")) {
            return Map.of("order", v, "next", "Nothing to cancel: the order is already " + v.status() + ".");
        }
        return Map.of("order", v, "next", "Ask the user to press Cancel order on the page. Until they do, the order stays open.");
    }
}
