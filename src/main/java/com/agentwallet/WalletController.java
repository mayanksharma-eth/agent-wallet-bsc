package com.agentwallet;

import com.agentwallet.Orders.OrderRequest;
import com.agentwallet.Orders.OrderView;
import com.agentwallet.SignatureGuard.Verdict;
import com.agentwallet.Store.Trade;
import com.agentwallet.Store.Transfer;
import com.agentwallet.WalletProperties.Policy;
import com.agentwallet.WalletService.QuoteView;
import com.agentwallet.WalletService.Simulation;
import com.agentwallet.WalletService.Snapshot;
import com.agentwallet.WalletService.SwapDraft;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

@RestController
@RequestMapping("/api")
public class WalletController {

    /** minAmountOut (token units) makes it a limit order and overrides slippageBps. */
    public record IntentRequest(String tokenIn, String tokenOut, String amount, Integer slippageBps, String minAmountOut,
                                Boolean allowPartialFill, String wallet) {}

    /** wallet: the address that signed, or null for the demo wallet. The signature must recover to it. */
    public record ExecuteRequest(SwapIntent intent, String signature, String wallet) {}

    private final WalletService wallet;
    private final SignatureGuard guard;
    private final Store store;
    private final Chain chain;
    private final WalletProperties props;
    private final PolicyEngine policy;
    private final Orders orders;
    private final Mirror mirror;
    private final ObjectMapper json;
    private final byte[] ownerToken;
    private final PerMinuteLimit limit = new PerMinuteLimit(20);   // simulating and executing: a visitor's own wallet needs no password

    public WalletController(WalletService wallet, SignatureGuard guard, Store store, Chain chain, WalletProperties props,
                            PolicyEngine policy, Orders orders, Mirror mirror, ObjectMapper json, @Value("${wallet.owner-token:}") String ownerToken) {
        this.wallet = wallet;
        this.guard = guard;
        this.store = store;
        this.chain = chain;
        this.props = props;
        this.policy = policy;
        this.orders = orders;
        this.mirror = mirror;
        this.json = json;
        this.ownerToken = ownerToken.getBytes(StandardCharsets.UTF_8);
    }

    @GetMapping("/wallet")
    public Map<String, Object> info() {
        return Map.of("address", chain.wallet(), "chainId", props.chainId(), "policy", policy.policy(), "dexes", props.dexes());
    }

    /**
     * The owner's control: replaces the live policy until restart. Deliberately not one of the agent's tools.
     * With wallet.owner-token set (the public demo), the request must carry it in X-Owner-Token.
     */
    @PutMapping("/wallet/policy")
    public ResponseEntity<?> updatePolicy(@RequestBody Policy p, @RequestHeader(value = "X-Owner-Token", required = false) String token) {
        if (!owner(token)) return notOwner("change the policy");
        return ResponseEntity.ok(policy.update(p));
    }

    /**
     * Fork only: sets the demo wallet's BNB and listed tokens to this address's balances, so its owner can try the
     * wallet on their own portfolio. Reads the address and never asks for its key or a signature. Not an agent tool.
     * Needs X-Owner-Token when OWNER_TOKEN is set, since every visitor shares the demo wallet. The keeper's re-fork undoes it.
     */
    @PostMapping("/wallet/load")
    public ResponseEntity<?> load(@RequestParam String address, @RequestHeader(value = "X-Owner-Token", required = false) String token) {
        if (!owner(token)) return notOwner("load an address into the demo wallet");
        return ResponseEntity.ok(mirror.load(address));
    }

    /** Drafts a limit or stop-loss order and returns its summary. Nothing is signed. */
    @PostMapping("/orders")
    public OrderView draftOrder(@RequestBody OrderRequest r) {
        return orders.draft(r);
    }

    @GetMapping("/orders")
    public List<OrderView> orders(@RequestParam(defaultValue = "20") int limit) {
        return orders.list(limit);
    }

    /** Each allowlisted oracle pool and its TWAPs (read-only). The keeper calls it after a re-fork to warm the fork. */
    @GetMapping("/orders/oracles")
    public List<Map<String, String>> oracles() {
        return orders.oracles();
    }

    /** The user's signature on a draft they have read. Not an agent tool. Needs X-Owner-Token when OWNER_TOKEN is set. */
    @PostMapping("/orders/{id}/sign")
    public ResponseEntity<?> signOrder(@PathVariable long id, @RequestHeader(value = "X-Owner-Token", required = false) String token) {
        if (!owner(token)) return notOwner("sign an order");
        return ResponseEntity.ok(orders.sign(id));
    }

    /** Discards a draft, or invalidates a signed order's Permit2 nonce on-chain. Not an agent tool for signed orders. */
    @PostMapping("/orders/{id}/cancel")
    public ResponseEntity<?> cancelOrder(@PathVariable long id, @RequestHeader(value = "X-Owner-Token", required = false) String token) {
        if (!owner(token)) return notOwner("cancel an order");
        return ResponseEntity.ok(orders.cancel(id));
    }

    private boolean owner(String token) {
        return ownerToken.length == 0 || (token != null && MessageDigest.isEqual(ownerToken, token.getBytes(StandardCharsets.UTF_8)));
    }

    private static ResponseEntity<Map<String, String>> notOwner(String what) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(Map.of("error", "only the wallet owner can " + what + ": wrong or missing owner password"));
    }

    @GetMapping("/wallet/balances")
    public Map<String, String> balances(@RequestParam(required = false) String wallet) {
        return this.wallet.balances(wallet);
    }

    /** What an address really held on BSC at the block the fork was taken from. Reads the address only. */
    @GetMapping("/wallet/snapshot")
    public Snapshot snapshot(@RequestParam String wallet) {
        return this.wallet.snapshot(wallet);
    }

    @GetMapping("/wallet/transfers")
    public List<Transfer> transfers(@RequestParam(defaultValue = "50") int limit) {
        return store.transfers(limit);
    }

    @GetMapping("/quote")
    public QuoteView quote(@RequestParam String tokenIn, @RequestParam String tokenOut, @RequestParam String amount) {
        return wallet.quote(tokenIn, tokenOut, amount);
    }

    /** Drafts a SwapIntent: quoted and solved, unsigned, nothing executed. Its id is the intent's nonce. */
    @PostMapping("/intents")
    public SwapDraft draft(@RequestBody IntentRequest r) {
        return wallet.draftIntent(r.tokenIn(), r.tokenOut(), r.amount(), r.slippageBps() == null ? 50 : r.slippageBps(),
                r.minAmountOut(), Boolean.TRUE.equals(r.allowPartialFill()), r.wallet());
    }

    /** The user's signature on a swap draft they have read. Not an agent tool. Needs X-Owner-Token when OWNER_TOKEN is set. */
    @PostMapping("/intents/{id}/sign")
    public ResponseEntity<?> signIntent(@PathVariable String id, @RequestHeader(value = "X-Owner-Token", required = false) String token) {
        if (!owner(token)) return notOwner("sign a swap");
        return ResponseEntity.ok(wallet.sign(id));
    }

    /** Dry-runs a draft without signing it: what would arrive, and every reason the wallet would refuse it. Changes nothing. */
    @PostMapping("/intents/{id}/simulate")
    public Simulation simulate(@PathVariable String id, HttpServletRequest http) {
        slowDown(http);
        return wallet.simulate(id);
    }

    @PostMapping("/intents/execute")
    public Trade execute(@RequestBody ExecuteRequest r, HttpServletRequest http) {
        if (r.intent() == null || r.signature() == null) throw new IllegalArgumentException("intent and signature are required");
        slowDown(http);
        return wallet.execute(r.intent(), r.signature(), r.wallet());
    }

    private void slowDown(HttpServletRequest http) {
        if (!limit.allow(http.getRemoteAddr(), System.currentTimeMillis())) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "too many swaps and simulations from here; try again in a minute");
        }
    }

    /** The same, streamed as Server-Sent Events (?live), so the page draws each check as it runs. The last event holds the trade. */
    @PostMapping(value = "/intents/execute", params = "live")
    public ResponseEntity<StreamingResponseBody> executeLive(@RequestBody ExecuteRequest r, HttpServletRequest http) {
        if (r.intent() == null || r.signature() == null) throw new IllegalArgumentException("intent and signature are required");
        slowDown(http);
        wallet.account(r.wallet());   // refuses a malformed address before the stream starts
        String tool = SwapIntent.NATIVE.equalsIgnoreCase(r.intent().tokenIn()) ? "wrap_bnb" : "swap";
        StreamingResponseBody body = out -> Progress.listen(step -> ChatController.sse(json, out, step.event()), () -> {
            try {
                ChatController.sse(json, out, Map.of("type", "tool_done", "name", tool, "result", wallet.execute(r.intent(), r.signature(), r.wallet())));
            } catch (RuntimeException e) {
                ChatController.sse(json, out, Map.of("type", "error", "error", String.valueOf(e.getMessage())));
            }
        });
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM).header("Cache-Control", "no-cache").body(body);
    }

    @GetMapping("/trades")
    public List<Trade> trades(@RequestParam(defaultValue = "20") int limit, @RequestParam(required = false) String wallet) {
        return store.trades(this.wallet.account(wallet).wallet(), limit);
    }

    @PostMapping("/signatures/check")
    public Verdict checkSignature(@RequestBody String typedData) {
        return guard.check(typedData);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> status(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode()).body(Map.of("error", String.valueOf(e.getReason())));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, String>> chainError(IllegalStateException e) {
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of("error", e.getMessage()));
    }
}
