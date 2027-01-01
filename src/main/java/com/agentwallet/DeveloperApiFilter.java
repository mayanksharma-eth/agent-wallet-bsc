package com.agentwallet;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Authentication grants API access only; it never replaces wallet authorization. */
@Component
public class DeveloperApiFilter extends OncePerRequestFilter {
    public record Principal(String tenant, Set<String> scopes, String sessionId) {
        void require(String scope) {
            if (!scopes.contains(scope)) throw new DeveloperApiException(403, "SCOPE_REQUIRED", "Credential requires scope " + scope + ".");
        }
    }
    public record ApiKey(String tokenHash, String tenant, Set<String> scopes) {}
    static final String PRINCIPAL = "mandate.principal";
    static final String REQUEST_ID = "mandate.requestId";
    private static final Logger log = LoggerFactory.getLogger(DeveloperApiFilter.class);
    static final Set<String> GUEST_SCOPES = Set.of("policies:read", "policies:evaluate", "intents:read", "intents:write", "intents:simulate", "intents:authorize", "intents:execute", "executions:read", "executions:reconcile", "mcp:use", "sandbox:fund", "orders:read", "orders:write", "orders:authorize", "orders:execute", "orders:cancel", "safe:read", "safe:write", "safe:authorize", "safe:execute", "safe:cancel");
    static final Set<String> APPLICATION_SCOPES = Set.of("policies:read", "policies:write", "policies:evaluate", "intents:read",
            "intents:write", "intents:simulate", "intents:authorize", "intents:execute", "executions:read", "executions:reconcile", "mcp:use", "orders:read", "orders:write", "orders:authorize", "orders:execute", "orders:cancel", "safe:read", "safe:write", "safe:authorize", "safe:execute", "safe:cancel");
    private static final Set<String> VALID_SCOPES = java.util.stream.Stream.concat(APPLICATION_SCOPES.stream(),java.util.stream.Stream.of("keys:manage","sandbox:fund")).collect(java.util.stream.Collectors.toUnmodifiableSet());
    private final List<ApiKey> keys;
    private final Set<String> origins;
    private final DeveloperStore store;
    private final ObjectMapper json;
    private DeveloperTelemetry telemetry;
    private DeveloperCoordination coordination;
    @org.springframework.beans.factory.annotation.Autowired
    void coordination(DeveloperCoordination coordination) {this.coordination=coordination;}
    @org.springframework.beans.factory.annotation.Autowired
    void telemetry(DeveloperTelemetry telemetry) { this.telemetry=telemetry; }
    private final PerMinuteLimit anonymous = new PerMinuteLimit(20), authenticated = new PerMinuteLimit(120), guests = new PerMinuteLimit(30);

    public DeveloperApiFilter(DeveloperStore store, ObjectMapper json,
            @Value("${mandate.api-keys:[]}") String apiKeys,
            @Value("${mandate.allowed-origins:}") String allowedOrigins) {
        this.store = store; this.json = json;
        try { keys = List.of(json.readValue(apiKeys, ApiKey[].class)); }
        catch (Exception e) { throw new IllegalArgumentException("MANDATE_API_KEYS must be an array of tokenHash, tenant and scopes records."); }
        for (var key : keys) {
            if (key.tokenHash() == null || !key.tokenHash().matches("[a-f0-9]{64}") || key.tenant() == null
                    || !key.tenant().matches("[A-Za-z0-9_-]{1,100}") || key.scopes() == null || !VALID_SCOPES.containsAll(key.scopes()))
                throw new IllegalArgumentException("Invalid developer credential configuration; supply a SHA-256 digest, tenant identifier and supported scopes.");
        }
        if (keys.stream().map(ApiKey::tokenHash).distinct().count() != keys.size()) throw new IllegalArgumentException("Duplicate API credential digest.");
        origins = Set.copyOf(Arrays.stream(allowedOrigins.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList());
        if (origins.contains("*") || origins.contains("null")) throw new IllegalArgumentException("CORS requires explicit origins.");
    }
    private static boolean sandboxPage(HttpServletRequest request) {
        return Set.of("/","/index.html","/sandbox.html","/developer.html").contains(org.springframework.web.util.UrlPathHelper.defaultInstance.getPathWithinApplication(request));
    }
    @Override protected boolean shouldNotFilter(HttpServletRequest request) {
        return !org.springframework.web.util.UrlPathHelper.defaultInstance.getPathWithinApplication(request).startsWith("/v1/") && !sandboxPage(request);
    }
    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain) throws ServletException, IOException {
        String requestId = UUID.randomUUID().toString();
        request.setAttribute(REQUEST_ID, requestId);
        response.setHeader("X-Request-ID", requestId);
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("X-Content-Type-Options", "nosniff");
        if(sandboxPage(request)) {
            response.setHeader("X-Frame-Options","DENY");
            response.setHeader("Content-Security-Policy","default-src 'self'; script-src 'self'; style-src 'self'; connect-src 'self'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'");
            chain.doFilter(request,response); return;
        }
        long start = System.nanoTime();
        try {
            String origin = request.getHeader("Origin");
            if (origin != null) {
                if (!origins.contains(origin)) throw new DeveloperApiException(403, "ORIGIN_DENIED", "Origin is not allowed.");
                response.setHeader("Access-Control-Allow-Origin", origin);
                response.setHeader("Vary", "Origin");
                response.setHeader("Access-Control-Expose-Headers", "X-Request-ID, Retry-After");
                if ("OPTIONS".equals(request.getMethod())) {
                    response.setHeader("Access-Control-Allow-Methods", "GET, POST, PATCH, OPTIONS");
                response.setHeader("Access-Control-Allow-Headers", "Authorization, Content-Type, Idempotency-Key, MCP-Protocol-Version");
                    response.setHeader("Access-Control-Max-Age", "600");
                    response.setStatus(204); return;
                }
            }
            boolean isPublic = ("GET".equals(request.getMethod()) && Set.of("/v1/health", "/v1/capabilities", "/v1/networks", "/v1/openapi.json").contains(request.getRequestURI()))
                    || ("POST".equals(request.getMethod()) && Set.of("/v1/sandbox/sessions", "/v1/sandbox/sessions/claim", "/v1/analytics/events", "/v1/auth/challenge", "/v1/auth/verify").contains(request.getRequestURI()));
            Principal principal = null;
            if (!isPublic) {
                String authorization = request.getHeader("Authorization");
                if (authorization == null || !authorization.startsWith("Bearer ") || authorization.length() > 1024)
                    throw new DeveloperApiException(401, "UNAUTHENTICATED", "A scoped Bearer credential is required.");
                String digest = DeveloperStore.hash(authorization.substring(7));
                for (var key : keys) {
                    if (MessageDigest.isEqual(key.tokenHash().getBytes(StandardCharsets.US_ASCII), digest.getBytes(StandardCharsets.US_ASCII))) {
                        principal = new Principal(key.tenant(), key.scopes(), null); break;
                    }
                }
                if (principal == null) principal = store.credential(digest).orElse(null);
                if (principal == null) {
                    var session = store.session(digest).orElseThrow(() -> new DeveloperApiException(401, "UNAUTHENTICATED", "Credential is invalid or expired."));
                    principal = new Principal("sandbox:" + session.id(), GUEST_SCOPES, session.id());
                }
                request.setAttribute(PRINCIPAL, principal);
            }
            long now=System.currentTimeMillis();
            boolean allowed = coordination==null
                    ? (principal==null?anonymous.allow(request.getRemoteAddr(),now):authenticated.allow(principal.tenant(),now))
                    : coordination.rate(principal==null?"anonymous":"tenant",principal==null?request.getRemoteAddr():principal.tenant(),principal==null?20:120,now);
            if (principal != null && principal.sessionId() != null) allowed = allowed && (coordination==null?guests.allow(request.getRemoteAddr(),now):coordination.rate("guest-address",request.getRemoteAddr(),30,now));
            if (!allowed) { response.setHeader("Retry-After", "60"); throw new DeveloperApiException(429, "RATE_LIMITED", "Request limit reached; try again later."); }
            byte[] body = request.getInputStream().readNBytes(65_537);
            if (body.length > 65_536) throw new DeveloperApiException(413, "REQUEST_TOO_LARGE", "Maximum request size is 64 KiB.");
            if (body.length > 0 && (request.getContentType() == null || !request.getContentType().toLowerCase(java.util.Locale.ROOT).startsWith("application/json")))
                throw new DeveloperApiException(415, "CONTENT_TYPE", "Use application/json.");
            chain.doFilter(new HttpServletRequestWrapper(request) {
                @Override public ServletInputStream getInputStream() {
                    var stream = new ByteArrayInputStream(body);
                    return new ServletInputStream() {
                        public int read() { return stream.read(); }
                        public boolean isFinished() { return stream.available() == 0; }
                        public boolean isReady() { return true; }
                        public void setReadListener(ReadListener listener) { throw new UnsupportedOperationException(); }
                    };
                }
                @Override public java.io.BufferedReader getReader() { return new java.io.BufferedReader(new java.io.InputStreamReader(getInputStream(), StandardCharsets.UTF_8)); }
            }, response);
        } catch (DeveloperApiException e) {
            response.setStatus(e.status); response.setContentType("application/json");
            if (e.status == 401) response.setHeader("WWW-Authenticate", "Bearer");
            json.writeValue(response.getOutputStream(), Map.of("error", Map.of("code", e.code, "message", e.getMessage(), "requestId", requestId)));
        } catch (RuntimeException e) {
            if(!response.isCommitted()) {
                response.setStatus(503); response.setContentType("application/json");
                json.writeValue(response.getOutputStream(),Map.of("error",Map.of("code","SERVICE_UNAVAILABLE","message","The API is temporarily unavailable. Inspect resource status before retrying a mutation.","requestId",requestId)));
            }
            log.warn("developer_api_failure requestId={} type={}",requestId,e.getClass().getSimpleName());
        } finally {
            Principal usage=(Principal) request.getAttribute(PRINCIPAL);
            if(telemetry!=null && usage!=null && usage.sessionId()==null && response.getStatus()<400 && !"1".equals(request.getHeader("DNT")) && !"1".equals(request.getHeader("Sec-GPC"))) {
                try { telemetry.request(usage.tenant()); } catch(RuntimeException ignored) { log.warn("developer telemetry unavailable requestId={}",requestId); }
            }
            // No request bodies, tokens, signatures, addresses or instructions in the usage log.
            log.info("developer_api requestId={} method={} status={} latencyMs={}", requestId, request.getMethod(), response.getStatus(), (System.nanoTime()-start)/1_000_000);
        }
    }
}
