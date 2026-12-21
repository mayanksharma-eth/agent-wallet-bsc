package com.agentwallet;

import com.agentwallet.Store.Trade;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.OutputStream;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * Chat demo: a model (Gemini's free tier by default) drives the same tools as the MCP server. It can only
 * ask for quotes, swaps and signature checks; every swap still goes through signature, nonce, policy and simulation.
 *
 * <p>The tool loop is written out here rather than taken from Spring AI's ChatClient: Gemini attaches a
 * thought signature to each tool call and rejects the next request without it, and Spring AI 1.0's
 * OpenAI client drops that field. Keeping each model message verbatim avoids the problem with any
 * OpenAI-compatible chat API.
 */
@RestController
public class ChatController {

    private static final String SYSTEM = """
            You are the agent of an AI-agent wallet on a local fork of BNB Smart Chain (chain id 31337). All funds are test funds.
            You act only through your tools. Tokens: WBNB, USDT, USDC, BUSD, CAKE. Amounts are token units ("1" means 1 WBNB).
            Each swap is signed as an EIP-712 intent and runs only if the signature, nonce, policy and an on-chain
            simulation all pass, so do not refuse a swap yourself: call the tool and let the wallet decide.
            Do a clear swap request without asking for confirmation. Pass slippage as slippageBps (1% = 100).
            For a price limit ("at least 440 USDT each"), pass minAmountOut for the whole amount (440 x amount), and
            allowPartialFill=true only if the user accepts a partial fill.
            After a swap, give its status and route. If it is PARTIAL, say how much filled and that the rest stayed in the wallet.
            If it is BLOCKED or FAILED, quote the reasons word for word and never say it went through.
            BNB (the wallet's native coin) and WBNB are different tokens: never spend WBNB when the user says BNB. wrap_bnb
            wraps BNB into WBNB, 1 for 1, under the owner's BNB per-trade cap. swap can't take BNB: for a clear request to swap
            BNB (amount and token to buy both given), call wrap_bnb for that amount, then swap that WBNB. If the token to buy
            is missing, ask for it before calling any tool.
            Limit and stop-loss orders ("buy WBNB if it drops to 500", "sell half my WBNB if it drops 15%") are drafted with
            draft_order. You only draft: the user reads the summary card and signs it with the Sign button; you can never sign.
            Never guess a field. If the pair, the amount, whose price triggers it, the direction (rises or drops) or the trigger
            is missing or ambiguous, ask a short question instead of calling the tool. After a draft, quote its order line and
            minimum out, and tell the user to check the card and press Sign. list_orders shows orders and their status.
            cancel_order discards a draft; for a signed order it shows the user a Cancel button, so say they must press it.
            If the user pastes EIP-712 typed data, call check_signature and explain the risk.
            The policy (per-trade caps, max slippage, routing: best pool, split or solver competition) is set by the wallet owner on the page and you cannot change it.
            If asked to change it, say the owner can edit it in the Policy panel.
            Keep replies short and plain.""";
    private static final int MAX_MODEL_CALLS = 8;
    private static final Logger log = LoggerFactory.getLogger(ChatController.class);

    private final RestClient api;
    private final List<String> models;
    private volatile int current;   // the model that answered last: tried first, so an outage costs one failed call, not one per call
    private final boolean hasKey;
    private final ObjectMapper json;
    private final Store store;
    private final Map<String, ToolCallback> tools = new LinkedHashMap<>();
    private final ArrayNode toolSpecs;
    private final int perMinute;
    private final PerMinuteLimit limit;
    // ponytail: conversations live in memory for the life of the process; fine for a demo run, use a store if it ever isn't
    private final Map<String, List<JsonNode>> conversations = new ConcurrentHashMap<>();

    public ChatController(WalletTools walletTools, Store store, ObjectMapper json,
                          @Value("${chat.base-url}") String baseUrl,
                          @Value("${chat.api-key}") String apiKey,
                          @Value("${chat.models}") List<String> models,
                          @Value("${chat.per-minute:6}") int perMinute) throws JsonProcessingException {
        var http = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build());
        http.setReadTimeout(Duration.ofSeconds(20));   // an overloaded free-tier model can hang; move on to the next one instead
        this.api = RestClient.builder().requestFactory(http).baseUrl(baseUrl)
                .defaultHeader("Authorization", "Bearer " + apiKey).build();
        if (models.isEmpty()) throw new IllegalStateException("chat.models must name at least one model");
        this.models = models;
        this.hasKey = !apiKey.isBlank();
        this.json = json;
        this.store = store;
        this.perMinute = perMinute;
        this.limit = new PerMinuteLimit(perMinute);
        this.toolSpecs = json.createArrayNode();
        for (ToolCallback tool : ToolCallbacks.from(walletTools)) {
            var d = tool.getToolDefinition();
            tools.put(d.name(), tool);
            toolSpecs.addObject().put("type", "function").putObject("function")
                    .put("name", d.name()).put("description", d.description())
                    .set("parameters", json.readTree(d.inputSchema()));
        }
    }

    public record ChatRequest(String conversationId, String message) {}

    /**
     * Streams the turn as Server-Sent Events, so the page can show each stage live: think (a model call), tool and
     * tool_done (the agent's tool calls), step (wallet stages from {@link Progress}), then done {reply, trades} or error.
     */
    @PostMapping("/api/chat")
    public ResponseEntity<StreamingResponseBody> chat(@RequestBody ChatRequest req, HttpServletRequest http) {
        if (req.message() == null || req.message().isBlank()) throw new IllegalArgumentException("message is empty");
        if (!hasKey) throw new IllegalStateException("no model API key: set GEMINI_API_KEY (free at https://aistudio.google.com/apikey)");
        // the visitor's address: behind Caddy or cloudflared, server.forward-headers-strategy takes it from X-Forwarded-For
        if (!limit.allow(http.getRemoteAddr(), System.currentTimeMillis())) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "this demo allows " + perMinute + " messages a minute per visitor; try again in a minute");
        }
        List<JsonNode> history = conversations.computeIfAbsent(
                req.conversationId() == null ? "default" : req.conversationId(), id -> new ArrayList<>());
        StreamingResponseBody body = out -> Progress.listen(
                step -> send(out, Map.of("type", "step", "step", step.step(), "state", step.state(),
                        "detail", String.valueOf(step.detail()), "data", step.data())),
                () -> turn(req.message(), history, out));
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM).header("Cache-Control", "no-cache").body(body);
    }

    private void turn(String message, List<JsonNode> history, OutputStream out) {
        long before = store.trades(1).stream().findFirst().map(Trade::id).orElse(0L);
        synchronized (history) {
            int mark = history.size();
            try {
                history.add(json.createObjectNode().put("role", "user").put("content", message));
                for (int i = 0; i < MAX_MODEL_CALLS; i++) {
                    send(out, Map.of("type", "think", "state", "run"));
                    long start = System.nanoTime();
                    JsonNode reply = complete(history).path("choices").path(0).path("message");
                    send(out, Map.of("type", "think", "state", "ok", "ms", (System.nanoTime() - start) / 1_000_000));
                    history.add(reply);   // verbatim, thought signatures included
                    JsonNode calls = reply.path("tool_calls");
                    if (calls.isEmpty()) {
                        send(out, Map.of("type", "done", "reply", reply.path("content").asText(""), "trades", tradesSince(before)));
                        return;
                    }
                    for (JsonNode call : calls) {
                        String name = call.path("function").path("name").asText();
                        send(out, Map.of("type", "tool", "name", name, "args", parse(call.path("function").path("arguments").asText("{}"))));
                        ObjectNode result = runTool(call);
                        history.add(result);
                        send(out, Map.of("type", "tool_done", "name", name, "result", parse(result.path("content").asText())));
                    }
                }
                throw new IllegalStateException("the agent made more than " + MAX_MODEL_CALLS + " model calls in one turn");
            } catch (RuntimeException e) {
                history.subList(mark, history.size()).clear();   // a half-finished turn would break the next request
                send(out, Map.of("type", "error", "error",
                        (e instanceof RestClientException ? "model call failed: " : "") + e.getMessage()));
            }
        }
    }

    /** One SSE event. Never throws: if the tab is gone, the turn (and any swap in it) still finishes. */
    private void send(OutputStream out, Map<String, ?> event) {
        try {
            var timed = new LinkedHashMap<String, Object>(event);
            timed.put("at", System.currentTimeMillis());   // the page shows real durations even when it paces playback
            synchronized (out) {
                out.write(("data: " + json.writeValueAsString(timed) + "\n\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        } catch (IOException e) {
            log.debug("chat stream closed: {}", e.getMessage());
        }
    }

    private JsonNode parse(String text) {
        try {
            return json.readTree(text);
        } catch (JsonProcessingException e) {
            return json.getNodeFactory().textNode(text);
        }
    }

    /**
     * One model call. A model that is overloaded (503), out of quota (429), retired (404) or hanging hands over to the
     * next in chat.models: free-tier capacity and quota are per model. After two rounds the visitor gets a plain message.
     */
    JsonNode complete(List<JsonNode> history) {
        ObjectNode body = json.createObjectNode();
        ArrayNode messages = body.putArray("messages");
        messages.addObject().put("role", "system").put("content", SYSTEM);
        messages.addAll(history);
        body.set("tools", toolSpecs);
        int first = current;
        for (int attempt = 0; ; attempt++) {
            int m = (first + attempt) % models.size();
            body.put("model", models.get(m));
            long start = System.nanoTime();
            try {
                JsonNode response = api.post().uri("/chat/completions").contentType(MediaType.APPLICATION_JSON)
                        .body(body.toString().getBytes(StandardCharsets.UTF_8))
                        .retrieve().body(JsonNode.class);
                log.info("model call: {}, {} ms, {} messages", models.get(m), (System.nanoTime() - start) / 1_000_000, messages.size());
                current = m;
                return response;
            } catch (RestClientException e) {
                if (!anotherModelMayAnswer(e)) throw e;
                log.warn("model {} failed after {} ms: {}", models.get(m), (System.nanoTime() - start) / 1_000_000, e.getMessage());
                if (attempt == 2 * models.size() - 1) {
                    throw new IllegalStateException("none of the AI models is answering right now; try again in a minute", e);
                }
            }
            if (attempt == models.size() - 1) pause();
        }
    }

    /** False for a request every model would refuse: malformed (400, also Gemini's answer to a bad key), 401 or 403. */
    private static boolean anotherModelMayAnswer(RestClientException e) {
        return !(e instanceof RestClientResponseException r) || !List.of(400, 401, 403).contains(r.getStatusCode().value());
    }

    private static void pause() {
        try {
            Thread.sleep(2_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for a model", e);
        }
    }

    /** Runs one tool call. Errors go back to the model as the tool's result, so it can explain them. */
    private ObjectNode runTool(JsonNode call) {
        String name = call.path("function").path("name").asText();
        ToolCallback tool = tools.get(name);
        String result;
        try {
            result = tool == null
                    ? json.createObjectNode().put("error", "unknown tool " + name).toString()
                    : tool.call(call.path("function").path("arguments").asText("{}"));
        } catch (RuntimeException e) {
            result = json.createObjectNode().put("error", String.valueOf(e.getMessage())).toString();
        }
        return json.createObjectNode().put("role", "tool").put("tool_call_id", call.path("id").asText()).put("content", result);
    }

    // ponytail: one shared demo wallet, so a turn's trades are "rows newer than before"; another visitor's
    // swap in the same moment shows up too. Tag trades with the conversation id if that ever matters.
    private List<Trade> tradesSince(long id) {
        return store.trades(20).stream().filter(t -> t.id() > id).toList().reversed();
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> status(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode()).body(Map.of("error", String.valueOf(e.getReason())));
    }

    /** Model errors (bad key, free-tier rate limit) go back to the page instead of a stack trace. */
    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<Map<String, String>> modelError(RuntimeException e) {
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of("error", "model call failed: " + e.getMessage()));
    }
}
