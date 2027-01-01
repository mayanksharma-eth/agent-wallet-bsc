package com.agentwallet;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

/** The legacy MCP tools retain shared-demo authority and cannot accept tenant Bearer credentials. */
@Component
@Order(20)
class LegacyMcpFilter extends OncePerRequestFilter {
    private final String owner;
    private final boolean enabled;
    LegacyMcpFilter(@Value("${wallet.owner-token:}") String owner,@Value("${mandate.legacy-mcp-enabled:false}") boolean enabled){this.owner=owner;this.enabled=enabled;}
    @Override protected boolean shouldNotFilter(HttpServletRequest request) {
        String path=UrlPathHelper.defaultInstance.getPathWithinApplication(request);
        return !path.equals("/sse")&&!path.equals("/mcp")&&!path.startsWith("/mcp/");
    }
    @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain next) throws ServletException,IOException {
        response.setHeader("Cache-Control","no-store");response.setHeader("X-Content-Type-Options","nosniff");
        String token=request.getHeader("X-Owner-Token");
        if(!enabled||owner.isBlank()||token==null||token.length()>1024||request.getHeader("Origin")!=null
                ||!MessageDigest.isEqual(DeveloperStore.hash(owner).getBytes(StandardCharsets.US_ASCII),DeveloperStore.hash(token).getBytes(StandardCharsets.US_ASCII))) {
            response.setStatus(401);response.setContentType("application/json");response.getWriter().write("{\"error\":{\"code\":\"LEGACY_MCP_RESTRICTED\",\"message\":\"Use the scoped tenant endpoint at /v1/mcp.\"}}");return;
        }
        next.doFilter(request,response);
    }
}
