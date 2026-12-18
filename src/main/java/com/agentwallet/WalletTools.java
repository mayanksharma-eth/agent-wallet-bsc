package com.agentwallet;

import com.agentwallet.SignatureGuard.Verdict;
import com.agentwallet.Store.Trade;
import com.agentwallet.WalletService.QuoteView;
import com.agentwallet.WalletService.SignedIntent;
import java.util.List;
import java.util.Map;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/** The MCP surface. Same code paths as the REST API. */
@Component
public class WalletTools {

    private final WalletService wallet;
    private final SignatureGuard guard;
    private final Store store;

    public WalletTools(WalletService wallet, SignatureGuard guard, Store store) {
        this.wallet = wallet;
        this.guard = guard;
        this.store = store;
    }

    @Tool(name = "quote_swap", description = "Quote a PancakeSwap swap on BNB Smart Chain. Compares V2 and each V3 fee tier and returns the best route. Read-only.")
    public QuoteView quoteSwap(
            @ToolParam(description = "token to sell: WBNB, USDT, USDC, BUSD, CAKE or its address") String tokenIn,
            @ToolParam(description = "token to buy: WBNB, USDT, USDC, BUSD, CAKE or its address") String tokenOut,
            @ToolParam(description = "amount of tokenIn in token units, e.g. \"0.5\"") String amount) {
        return wallet.quote(tokenIn, tokenOut, amount);
    }

    @Tool(name = "swap", description = "Swap tokens from the agent wallet. Signs an EIP-712 SwapIntent, then executes it only if "
            + "the signature, nonce, policy (allowlist, per-trade cap, slippage, deadline) and an on-chain simulation all pass. "
            + "Approves the exact amount only. Returns status FILLED, BLOCKED (with reasons) or FAILED.")
    public Trade swap(
            @ToolParam(description = "token to sell: WBNB, USDT, USDC, BUSD, CAKE or its address") String tokenIn,
            @ToolParam(description = "token to buy: WBNB, USDT, USDC, BUSD, CAKE or its address") String tokenOut,
            @ToolParam(description = "amount of tokenIn in token units, e.g. \"0.5\"") String amount,
            @ToolParam(required = false, description = "max slippage in basis points; default 50 (0.5%)") Integer slippageBps) {
        SignedIntent signed = wallet.signIntent(tokenIn, tokenOut, amount, slippageBps == null ? 50 : slippageBps);
        return wallet.execute(signed.intent(), signed.signature());
    }

    @Tool(name = "check_signature", description = "Call before signing any EIP-712 typed-data request, e.g. from a dApp. "
            + "Returns LOW, MEDIUM or HIGH risk with reasons. Flags Permit and Permit2 approvals, unlimited amounts, "
            + "unknown spenders, long expirations and wrong chain ids.")
    public Verdict checkSignature(
            @ToolParam(description = "the full EIP-712 typed data as JSON: types, primaryType, domain, message") String typedData) {
        return guard.check(typedData);
    }

    @Tool(name = "get_balances", description = "Native BNB and allowlisted token balances of the agent wallet.")
    public Map<String, String> getBalances() {
        return wallet.balances();
    }

    @Tool(name = "get_trades", description = "Recent swap attempts, newest first: FILLED, BLOCKED or FAILED with reasons and tx hash.")
    public List<Trade> getTrades(@ToolParam(required = false, description = "how many; default 20") Integer limit) {
        return store.trades(limit == null ? 20 : limit);
    }
}
