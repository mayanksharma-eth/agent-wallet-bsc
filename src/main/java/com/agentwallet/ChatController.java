package com.agentwallet;

import com.agentwallet.Store.ChatTurn;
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
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.web3j.crypto.WalletUtils;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * Chat demo: a coordinator hands each message to specialist agents (see {@link Agent}), all on the same model (Gemini's
 * free tier by default). They share the MCP server's tools, each with only the ones its job needs; every swap still
 * goes through signature, nonce, policy and simulation.
 *
 * <p>The tool loop is written out here rather than taken from Spring AI's ChatClient: Gemini attaches a
 * thought signature to each tool call and rejects the next request without it, and Spring AI 1.0's
 * OpenAI client drops that field. Keeping each model message verbatim avoids the problem with any
 * OpenAI-compatible chat API.
 */
@RestController
public class ChatController {

    private static final int MAX_MODEL_CALLS = 8;     // per agent and turn
    private static final int MAX_MESSAGE = 20_000;    // characters: typed data is a few thousand
    private static final int MEMORY_TURNS = 20;       // how much of a chat the agents see, and the page shows after a refresh
    private static final Logger log = LoggerFactory.getLogger(ChatController.class);

    private final RestClient api;
    private final List<String> models;
    private final Map<String, Long> restingUntil = new ConcurrentHashMap<>();   // model -> epoch ms: a model that failed is asked last until then
    private final boolean hasKey;
    private final ObjectMapper json;
    private final Store store;
    private final Map<String, ToolCallback> tools = new LinkedHashMap<>();
    private final Map<Agent, ArrayNode> toolSpecs = new EnumMap<>(Agent.class);
    private final int perMinute;
    private final PerMinuteLimit limit;

    public ChatController(WalletTools walletTools, Store store, ObjectMapper json,
                          @Value("${chat.base-url}") String baseUrl,
                          @Value("${chat.api-key}") String apiKey,
                          @Value("${chat.models}") List<String> models,
                          @Value("${chat.per-minute:4}") int perMinute) throws JsonProcessingException {
        var http = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build());
        http.setReadTimeout(Duration.ofSeconds(12));   // answers take 1 to 9 s; an overloaded free-tier model can hang, so move on to the next one
        this.api = RestClient.builder().requestFactory(http).baseUrl(baseUrl)
                .defaultHeader("Authorization", "Bearer " + apiKey).build();
        if (models.isEmpty()) throw new IllegalStateException("chat.models must name at least one model");
        this.models = models;
        this.hasKey = !apiKey.isBlank();
        this.json = json;
        this.store = store;
        this.perMinute = perMinute;
        this.limit = new PerMinuteLimit(perMinute);
        for (Agent agent : Agent.values()) toolSpecs.put(agent, json.createArrayNode());
        for (ToolCallback tool : ToolCallbacks.from(walletTools)) {
            var d = tool.getToolDefinition();
            tools.put(d.name(), tool);
            for (Agent agent : Agent.values()) {
                if (agent.tools.contains(d.name())) spec(agent, d.name(), d.description(), d.inputSchema());
            }
        }
        spec(Agent.COORDINATOR, "handoff", "Pass the user's message to the specialists who should act on it, in order.", """
                {"type":"object","required":["agents"],"properties":{"agents":{"type":"array","minItems":1,
                 "items":{"type":"string","enum":["TRADER","ORDERS","RISK"]}}}}""");
    }

    private void spec(Agent agent, String name, String description, String schema) throws JsonProcessingException {
        toolSpecs.get(agent).addObject().put("type", "function").putObject("function")
                .put("name", name).put("description", description).set("parameters", json.readTree(schema));
    }

    /** wallet: the visitor's connected address, or null for the demo wallet. Unproven, so it can only read and draft. */
    public record ChatRequest(String conversationId, String message, String wallet) {}

    /**
     * Streams the turn as Server-Sent Events, so the page can show each stage live: think (a model call), agent (a
     * specialist takes over), tool and tool_done (its tool calls), step (wallet stages from {@link Progress}), then
     * done {agent, reply} or error. With a conversationId, finished turns are saved and remembered.
     */
    @PostMapping("/api/chat")
    public ResponseEntity<StreamingResponseBody> chat(@RequestBody ChatRequest req, HttpServletRequest http) {
        if (req.message() == null || req.message().isBlank()) throw new IllegalArgumentException("message is empty");
        if (req.message().length() > MAX_MESSAGE) throw new IllegalArgumentException("message is over " + MAX_MESSAGE + " characters");
        String id = req.conversationId();
        if (id != null && !id.matches("[\\w-]{1,64}")) throw new IllegalArgumentException("conversationId must be 1 to 64 letters, digits, _ or -");
        if (req.wallet() != null && !WalletUtils.isValidAddress(req.wallet())) throw new IllegalArgumentException("wallet is not an address");
        if (!hasKey) throw new IllegalStateException("no model API key: set GEMINI_API_KEY (free at https://aistudio.google.com/apikey)");
        // the visitor's address: behind Caddy or cloudflared, server.forward-headers-strategy takes it from X-Forwarded-For
        if (!limit.allow(http.getRemoteAddr(), System.currentTimeMillis())) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "this demo allows " + perMinute + " messages a minute per visitor; try again in a minute");
        }
        StreamingResponseBody body = out -> Progress.listen(step -> send(out, step.event()), () -> turn(id, req.message(), req.wallet(), out));
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM).header("Cache-Control", "no-cache").body(body);
    }

    /** A saved chat, oldest turn first. The page's random id is the only key to it. */
    @GetMapping("/api/chat/{conversationId}")
    public List<ChatTurn> history(@PathVariable String conversationId) {
        return store.chat(conversationId, MEMORY_TURNS);
    }

    private void turn(String conversationId, String message, String wallet, OutputStream out) {
        // never empty: Spring AI refuses to run a tool that takes a ToolContext without one
        var context = new ToolContext(wallet == null ? Map.of("conversation", String.valueOf(conversationId)) : Map.of(WalletTools.WALLET, wallet));
        try {
            List<ChatTurn> past = conversationId == null ? List.of() : store.chat(conversationId, MEMORY_TURNS);
            Agent plain = Agent.pasted(message) ? Agent.RISK : Agent.plain(message);
            List<Agent> team = plain == null ? List.of() : List.of(plain);
            String reply = "";
            if (plain == null) {
                JsonNode answer = think(Agent.COORDINATOR, messages(Agent.COORDINATOR, past, message, ""), out);
                var handoffs = new ArrayList<JsonNode>();
                answer.path("tool_calls").forEach(c -> handoffs.add(parse(c.path("function").path("arguments").asText("{}"))));
                team = Agent.team(handoffs);
                reply = answer.path("content").asText("");
                if (team.isEmpty() && reply.isBlank()) throw new IllegalStateException("no agent took that message; try saying it another way");
            }
            var replies = new ArrayList<String>();
            for (Agent agent : team) {
                send(out, Map.of("type", "agent", "agent", agent, "tools", agent.tools.size(), "pasted", Agent.pasted(message)));
                String note = team.size() == 1 ? "" : "\n\n(Note from the coordinator: this message also has work for " + team.stream().filter(a -> a != agent)
                        .map(Agent::name).collect(Collectors.joining(" and ")) + (replies.isEmpty() ? ", who acts after you."
                        : ", who already did it and told the user: \"" + replies.getLast() + "\"")
                        + " Do only your own part. Don't mention theirs, or that you can't do it.)";
                replies.add(work(agent, messages(agent, past, message, note), context, out));
            }
            if (!team.isEmpty()) reply = String.join("\n\n", replies);
            String by = team.isEmpty() ? Agent.COORDINATOR.name() : team.stream().map(Agent::name).collect(Collectors.joining(","));
            if (conversationId != null) store.saveChat(conversationId, new ChatTurn(message, by, reply));
            send(out, Map.of("type", "done", "agent", by, "reply", reply));
        } catch (RuntimeException e) {   // nothing is saved: a half-finished turn would confuse the next one
            send(out, Map.of("type", "error", "error",
                    (e instanceof RestClientException ? "model call failed: " : "") + e.getMessage()));
        }
    }

    /**
     * What an agent reads: its instructions, the chat so far and the new message. Only Risk sees what was said to Risk:
     * a pasted request stays out of the context of the agents that can act.
     */
    private List<JsonNode> messages(Agent agent, List<ChatTurn> past, String message, String note) {
        var all = new ArrayList<JsonNode>();
        all.add(says("system", agent.system()));
        for (ChatTurn t : past) {
            boolean hidden = agent != Agent.RISK && t.agent().equals(Agent.RISK.name());
            all.add(says("user", hidden ? "(I asked the Risk agent about a signature request.)" : t.message()));
            all.add(says("assistant", hidden ? "(The Risk agent answered.)"
                    : agent == Agent.COORDINATOR ? "(" + t.agent() + " answered) " + t.reply() : t.reply()));
        }
        all.add(says("user", message + note));
        return all;
    }

    private ObjectNode says(String role, String content) {
        return json.createObjectNode().put("role", role).put("content", content);
    }

    /** One specialist's tool loop, until it answers in words. */
    private String work(Agent agent, List<JsonNode> messages, ToolContext context, OutputStream out) {
        for (int i = 0; i < MAX_MODEL_CALLS; i++) {
            JsonNode reply = think(agent, messages, out);
            messages.add(reply);   // verbatim, thought signatures included
            JsonNode calls = reply.path("tool_calls");
            if (calls.isEmpty()) return reply.path("content").asText("");
            for (JsonNode call : calls) {
                String name = call.path("function").path("name").asText();
                send(out, Map.of("type", "tool", "name", name, "args", parse(call.path("function").path("arguments").asText("{}"))));
                ObjectNode result = runTool(agent, call, context);
                messages.add(result);
                send(out, Map.of("type", "tool_done", "name", name, "result", parse(result.path("content").asText())));
            }
        }
        throw new IllegalStateException("the agent made more than " + MAX_MODEL_CALLS + " model calls in one turn");
    }

    private JsonNode think(Agent agent, List<JsonNode> messages, OutputStream out) {
        send(out, Map.of("type", "think", "state", "run", "agent", agent));
        long start = System.nanoTime();
        JsonNode reply = complete(agent, messages).path("choices").path(0).path("message");
        send(out, Map.of("type", "think", "state", "ok", "agent", agent, "ms", (System.nanoTime() - start) / 1_000_000));
        return reply;
    }

    private void send(OutputStream out, Map<String, ?> event) {
        sse(json, out, event);
    }

    /** One SSE event. Never throws: if the tab is gone, the turn (and any swap in it) still finishes. */
    static void sse(ObjectMapper json, OutputStream out, Map<String, ?> event) {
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
     * next in chat.models: free-tier capacity and quota are per model. It then rests, so the next calls don't wait on it,
     * and the first models are used again as soon as they can be: later ones may allow only a few calls a day.
     * After two rounds the visitor gets a plain message.
     */
    JsonNode complete(Agent agent, List<JsonNode> messages) {
        ObjectNode body = json.createObjectNode();
        body.putArray("messages").addAll(messages);
        body.set("tools", toolSpecs.get(agent));
        long now = System.currentTimeMillis();
        List<String> order = models.stream().sorted(Comparator.comparing(m -> restingUntil.getOrDefault(m, 0L) > now)).toList();
        for (int attempt = 0; ; attempt++) {
            String model = order.get(attempt % order.size());
            body.put("model", model);
            long start = System.nanoTime();
            try {
                JsonNode response = api.post().uri("/chat/completions").contentType(MediaType.APPLICATION_JSON)
                        .body(body.toString().getBytes(StandardCharsets.UTF_8))
                        .retrieve().body(JsonNode.class);
                log.info("model call: {} on {}, {} ms, {} messages", agent, model, (System.nanoTime() - start) / 1_000_000, messages.size());
                return response;
            } catch (RestClientException e) {
                if (!anotherModelMayAnswer(e)) throw e;
                restingUntil.put(model, System.currentTimeMillis() + 1000 * restSeconds(e.getMessage()));
                log.warn("model {} failed after {} ms: {}", model, (System.nanoTime() - start) / 1_000_000, e.getMessage());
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

    /** How long Google asks to wait: seconds for a minute's quota, hours for a day's. A minute if it doesn't say. */
    static long restSeconds(String error) {
        var delay = Pattern.compile("retryDelay\\W+(\\d{1,6})").matcher(String.valueOf(error));
        return delay.find() ? Long.parseLong(delay.group(1)) + 1 : 60;
    }

    private static void pause() {
        try {
            Thread.sleep(2_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for a model", e);
        }
    }

    /** Runs one tool call, if the tool is one of this agent's. Errors go back to the model as the tool's result, so it can explain them. */
    private ObjectNode runTool(Agent agent, JsonNode call, ToolContext context) {
        String name = call.path("function").path("name").asText();
        ToolCallback tool = agent.tools.contains(name) ? tools.get(name) : null;
        String result;
        try {
            result = tool == null
                    ? json.createObjectNode().put("error", agent + " has no tool " + name).toString()
                    : tool.call(call.path("function").path("arguments").asText("{}"), context);
        } catch (RuntimeException e) {
            result = json.createObjectNode().put("error", String.valueOf(e.getMessage())).toString();
        }
        return json.createObjectNode().put("role", "tool").put("tool_call_id", call.path("id").asText()).put("content", result);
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
