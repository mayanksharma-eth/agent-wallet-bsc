package com.agentwallet;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.Set;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * A read-only window on the fork for browser wallets: a wallet only signs for chain 31337 once it has that network, and a
 * network needs an RPC URL. Anvil itself must never be public, since its own methods can rewrite any balance, so only the
 * reads listed here pass. Nothing can be sent through it: swaps go through the wallet's checks, as a signed intent.
 */
@RestController
public class RpcController {

    static final Set<String> READS = Set.of("eth_chainId", "net_version", "eth_blockNumber", "eth_getBalance", "eth_getCode", "eth_call",
            "eth_estimateGas", "eth_gasPrice", "eth_maxPriorityFeePerGas", "eth_feeHistory", "eth_getBlockByNumber",
            "eth_getTransactionCount", "eth_getTransactionByHash", "eth_getTransactionReceipt");
    private static final int MAX_BODY = 100_000, MAX_BATCH = 20;

    private final RestClient anvil;
    private final ObjectMapper json;
    private final PerMinuteLimit limit = new PerMinuteLimit(300);   // wallets poll; a batch counts once

    public RpcController(WalletProperties props, ObjectMapper json) {
        var http = new JdkClientHttpRequestFactory();
        http.setReadTimeout(Duration.ofSeconds(60));
        this.anvil = RestClient.builder().requestFactory(http).baseUrl(props.rpcUrl()).build();
        this.json = json;
    }

    @CrossOrigin
    @PostMapping(value = "/rpc", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> rpc(@RequestBody JsonNode body, HttpServletRequest http) {
        if (!limit.allow(http.getRemoteAddr(), System.currentTimeMillis())) return ResponseEntity.status(429).body(error(null, -32005, "too many requests"));
        if (body.toString().length() > MAX_BODY || body.size() > MAX_BATCH) return ResponseEntity.badRequest().body(error(null, -32600, "request too large"));
        if (!body.isArray()) return ResponseEntity.ok(one(body));
        ArrayNode out = json.createArrayNode();
        body.forEach(r -> out.add(one(r)));
        return ResponseEntity.ok(out);
    }

    private JsonNode one(JsonNode r) {
        String method = r.path("method").asText();
        if (!READS.contains(method)) return error(r.get("id"), -32601, method + " is not available: this RPC only reads the fork");
        try {
            return anvil.post().contentType(MediaType.APPLICATION_JSON).body(r).retrieve().body(JsonNode.class);
        } catch (RestClientException e) {
            return error(r.get("id"), -32603, "the fork did not answer");
        }
    }

    private ObjectNode error(JsonNode id, int code, String message) {
        ObjectNode n = json.createObjectNode().put("jsonrpc", "2.0");
        n.set("id", id == null ? json.nullNode() : id);
        n.putObject("error").put("code", code).put("message", message);
        return n;
    }
}
