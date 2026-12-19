package com.agentwallet;

import com.agentwallet.SignatureGuard.Verdict;
import com.agentwallet.Store.Trade;
import com.agentwallet.Store.Transfer;
import com.agentwallet.WalletProperties.Policy;
import com.agentwallet.WalletService.QuoteView;
import com.agentwallet.WalletService.SignedIntent;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class WalletController {

    /** minAmountOut (token units) makes it a limit order and overrides slippageBps. */
    public record IntentRequest(String tokenIn, String tokenOut, String amount, Integer slippageBps, String minAmountOut,
                                Boolean allowPartialFill) {}

    public record ExecuteRequest(SwapIntent intent, String signature) {}

    private final WalletService wallet;
    private final SignatureGuard guard;
    private final Store store;
    private final Chain chain;
    private final WalletProperties props;
    private final PolicyEngine policy;
    private final byte[] ownerToken;

    public WalletController(WalletService wallet, SignatureGuard guard, Store store, Chain chain, WalletProperties props,
                            PolicyEngine policy, @Value("${wallet.owner-token:}") String ownerToken) {
        this.wallet = wallet;
        this.guard = guard;
        this.store = store;
        this.chain = chain;
        this.props = props;
        this.policy = policy;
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
        if (ownerToken.length > 0 && (token == null || !MessageDigest.isEqual(ownerToken, token.getBytes(StandardCharsets.UTF_8)))) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "only the wallet owner can change the policy: wrong or missing owner password"));
        }
        return ResponseEntity.ok(policy.update(p));
    }

    @GetMapping("/wallet/balances")
    public Map<String, String> balances() {
        return wallet.balances();
    }

    @GetMapping("/wallet/transfers")
    public List<Transfer> transfers(@RequestParam(defaultValue = "50") int limit) {
        return store.transfers(limit);
    }

    @GetMapping("/quote")
    public QuoteView quote(@RequestParam String tokenIn, @RequestParam String tokenOut, @RequestParam String amount) {
        return wallet.quote(tokenIn, tokenOut, amount);
    }

    /** The agent's signing step: returns a signed SwapIntent. Nothing is executed. */
    @PostMapping("/intents")
    public SignedIntent sign(@RequestBody IntentRequest r) {
        return wallet.signIntent(r.tokenIn(), r.tokenOut(), r.amount(), r.slippageBps() == null ? 50 : r.slippageBps(),
                r.minAmountOut(), Boolean.TRUE.equals(r.allowPartialFill()));
    }

    @PostMapping("/intents/execute")
    public Trade execute(@RequestBody ExecuteRequest r) {
        if (r.intent() == null || r.signature() == null) throw new IllegalArgumentException("intent and signature are required");
        return wallet.execute(r.intent(), r.signature());
    }

    @GetMapping("/trades")
    public List<Trade> trades(@RequestParam(defaultValue = "20") int limit) {
        return store.trades(limit);
    }

    @PostMapping("/signatures/check")
    public Verdict checkSignature(@RequestBody String typedData) {
        return guard.check(typedData);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }
}
