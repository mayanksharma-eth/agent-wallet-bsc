package com.agentwallet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClientResponseException;

/** Which model answers when some are down, against a local stand-in for the model API. */
class ChatControllerTest {

    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, Integer> status = new ConcurrentHashMap<>();   // model -> HTTP status
    private final List<String> asked = Collections.synchronizedList(new ArrayList<>());
    private HttpServer server;
    private ChatController chat;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", x -> {
            String model = json.readTree(x.getRequestBody()).path("model").asText();
            asked.add(model);
            byte[] body = ("{\"model\":\"" + model + "\"}").getBytes();
            x.getResponseHeaders().add("Content-Type", "application/json");
            x.sendResponseHeaders(status.getOrDefault(model, 200), body.length);
            x.getResponseBody().write(body);
            x.close();
        });
        server.start();
        chat = new ChatController(new WalletTools(null, null, null, null), null, json,
                "http://127.0.0.1:" + server.getAddress().getPort(), "key", List.of("a", "b", "c"), 0);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void anOverloadedOrRetiredModelHandsOverAndTheOneThatAnsweredIsAskedFirstNextTime() {
        status.putAll(Map.of("a", 503, "b", 404));
        assertThat(chat.complete(List.of()).path("model").asText()).isEqualTo("c");
        chat.complete(List.of());
        assertThat(asked).containsExactly("a", "b", "c", "c");

        status.clear();
        status.put("c", 429);   // out of quota: wraps round to the first model
        assertThat(chat.complete(List.of()).path("model").asText()).isEqualTo("a");
    }

    @Test
    void whenEveryModelIsDownItTriesTwiceThenSaysSoPlainly() {
        status.putAll(Map.of("a", 503, "b", 503, "c", 503));
        assertThatThrownBy(() -> chat.complete(List.of())).isInstanceOf(IllegalStateException.class)
                .hasMessage("none of the AI models is answering right now; try again in a minute");
        assertThat(asked).containsExactly("a", "b", "c", "a", "b", "c");
    }

    @Test
    void aBadRequestIsNotRepeatedOnEveryModel() {
        status.put("a", 400);
        assertThatThrownBy(() -> chat.complete(List.of())).isInstanceOf(RestClientResponseException.class);
        assertThat(asked).containsExactly("a");
    }
}
