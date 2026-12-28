package com.agentwallet;

import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import jakarta.servlet.http.HttpServletRequest;

/** The page's waitlist form: adds the address to Resend's contacts and mails a confirmation, once per address. */
@RestController
public class WaitlistController {

    private static final Pattern EMAIL = Pattern.compile("[^\\s@<>\",;]+@[^\\s@<>\",;]+\\.[^\\s@<>\",;]+");
    private static final Map<String, Object> JOINED = Map.of("ok", true);
    private static final Logger log = LoggerFactory.getLogger(WaitlistController.class);

    private final Store store;
    private final RestClient resend;
    private final boolean hasKey;
    private final String from;
    private final String html;
    private final PerMinuteLimit limit = new PerMinuteLimit(3);

    public WaitlistController(Store store, @Value("${waitlist.base-url}") String baseUrl, @Value("${waitlist.api-key}") String apiKey,
                              @Value("${waitlist.from}") String from) throws IOException {
        var http = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build());
        http.setReadTimeout(Duration.ofSeconds(12));
        this.resend = RestClient.builder().requestFactory(http).baseUrl(baseUrl).defaultHeader("Authorization", "Bearer " + apiKey).build();
        this.store = store;
        this.hasKey = !apiKey.isBlank();
        this.from = from;
        this.html = new ClassPathResource("waitlist-email.html").getContentAsString(StandardCharsets.UTF_8);
    }

    public record JoinRequest(String email) {}

    /** Answers the same for a new address and one already on the list, so nobody can probe who has joined. */
    @PostMapping("/api/waitlist")
    public ResponseEntity<Map<String, Object>> join(@RequestBody JoinRequest r, HttpServletRequest http) {
        String email = r.email() == null ? "" : r.email().strip().toLowerCase(Locale.ROOT);
        if (email.length() > 254 || !EMAIL.matcher(email).matches()) return error(400, "that does not look like an email address");
        if (!hasKey) return error(503, "the waitlist is not configured: set API_KEY_RESEND");
        if (!limit.allow(http.getRemoteAddr(), System.currentTimeMillis())) return error(429, "too many sign-ups from here; try again in a minute");
        if (!store.joinWaitlist(email)) return ResponseEntity.ok(JOINED);
        try {
            post("/contacts", Map.of("email", email, "unsubscribed", false));
        } catch (RestClientException e) {
            store.leaveWaitlist(email);   // not on the list after all, so another try must go through
            log.warn("waitlist: Resend refused a contact: {}", why(e));
            return error(502, "could not add you right now; try again in a minute");
        }
        try {
            post("/emails", Map.of("from", from, "to", email, "subject", "You're on the Mandate waitlist", "html", html));
        } catch (RestClientException e) {   // they are on the list, which is what counts
            log.warn("waitlist: contact saved, but the confirmation email failed: {}", why(e));
        }
        return ResponseEntity.ok(JOINED);
    }

    private void post(String path, Map<String, ?> body) {
        resend.post().uri(path).contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toBodilessEntity();
    }

    /** Status only: Resend's error text can quote the address, which doesn't belong in the log. */
    private static String why(RestClientException e) {
        return e instanceof RestClientResponseException r ? "HTTP " + r.getStatusCode().value() : e.getClass().getSimpleName();
    }

    private static ResponseEntity<Map<String, Object>> error(int status, String message) {
        return ResponseEntity.status(status).body(Map.of("error", message));
    }
}
