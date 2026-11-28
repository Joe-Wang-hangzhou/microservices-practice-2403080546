package com.zjgsu.wch.reader.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Rejects direct API calls that bypass the gateway or lack the shared internal trust token.
 */
@Component
public class InternalTrustFilter extends OncePerRequestFilter {
    public static final String INTERNAL_TOKEN_HEADER = "X-Internal-Token";

    private final byte[] expectedTokenBytes;
    private final boolean enforce;

    public InternalTrustFilter(
            @Value("${app.internal.token:}") String expectedToken,
            @Value("${app.internal.enforce:true}") boolean enforce) {
        if (enforce && (expectedToken == null || expectedToken.isBlank())) {
            throw new IllegalStateException("app.internal.token must be configured when app.internal.enforce=true");
        }
        this.expectedTokenBytes = expectedToken == null ? new byte[0] : expectedToken.getBytes(StandardCharsets.UTF_8);
        this.enforce = enforce;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        String path = request.getRequestURI();
        if (!enforce || !path.startsWith("/api/")) {
            filterChain.doFilter(request, response);
            return;
        }
        String provided = request.getHeader(INTERNAL_TOKEN_HEADER);
        if (provided == null
                || !MessageDigest.isEqual(expectedTokenBytes, provided.getBytes(StandardCharsets.UTF_8))) {
            response.setStatus(HttpStatus.FORBIDDEN.value());
            response.setContentType("application/problem+json;charset=UTF-8");
            response.getWriter().write(
                    "{\"title\":\"Forbidden\",\"status\":403,\"detail\":\"禁止绕过网关直接访问下游服务\",\"instance\":\""
                            + escapeJson(path)
                            + "\"}");
            return;
        }
        filterChain.doFilter(request, response);
    }

    private static String escapeJson(String input) {
        return input.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
