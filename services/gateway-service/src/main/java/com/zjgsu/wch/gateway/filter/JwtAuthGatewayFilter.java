package com.zjgsu.wch.gateway.filter;

import com.zjgsu.wch.gateway.security.GatewayJwtVerifier;
import com.zjgsu.wch.gateway.security.GatewayJwtVerifier.InvalidJwtException;
import com.zjgsu.wch.gateway.security.GatewayJwtVerifier.JwtPrincipal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Enforces JWT authentication, gateway-level RBAC, identity header anti-spoofing, and internal trust injection.
 */
@Component
public class JwtAuthGatewayFilter implements GlobalFilter, Ordered {
    private static final Logger log = LoggerFactory.getLogger(JwtAuthGatewayFilter.class);

    public static final String AUTH_USER_ID_HEADER = "X-Auth-User-Id";
    public static final String AUTH_USERNAME_HEADER = "X-Auth-Username";
    public static final String AUTH_ROLE_HEADER = "X-Auth-Role";
    public static final String INTERNAL_TOKEN_HEADER = "X-Internal-Token";
    public static final String INTERNAL_CALLER_HEADER = "X-Internal-Caller";

    private static final List<String> STRIPPED_HEADERS = List.of(
            AUTH_USER_ID_HEADER,
            AUTH_USERNAME_HEADER,
            AUTH_ROLE_HEADER,
            INTERNAL_TOKEN_HEADER,
            INTERNAL_CALLER_HEADER);

    private final GatewayJwtVerifier jwtVerifier;
    private final String internalToken;

    public JwtAuthGatewayFilter(
            GatewayJwtVerifier jwtVerifier,
            @Value("${app.internal.token:}") String internalToken) {
        if (internalToken == null || internalToken.isBlank()) {
            throw new IllegalStateException("app.internal.token must be configured");
        }
        this.jwtVerifier = jwtVerifier;
        this.internalToken = internalToken;
    }

    @Override
    public int getOrder() {
        return -100;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String rawPath = exchange.getRequest().getPath().pathWithinApplication().value();
        String path = normalizePath(rawPath);
        HttpMethod method = exchange.getRequest().getMethod();

        if (isGatewayHealthEndpoint(path)) {
            return chain.filter(exchange);
        }
        if (HttpMethod.OPTIONS.equals(method) || isPublicAuthRoute(method, path)) {
            return forwardWithSanitizedHeaders(exchange, chain, null);
        }

        String authHeader = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            return writeError(exchange, HttpStatus.UNAUTHORIZED, "未登录或缺少 Bearer Token", true);
        }

        JwtPrincipal principal;
        try {
            principal = jwtVerifier.verify(authHeader.substring(7).trim());
        } catch (InvalidJwtException ex) {
            return writeError(exchange, HttpStatus.UNAUTHORIZED, ex.getMessage(), true);
        }

        if (requiresAdminRole(method, path) && !"ADMIN".equals(principal.role())) {
            log.warn("Gateway denied {} {} for user={} role={}", method, path, principal.username(), principal.role());
            return writeError(exchange, HttpStatus.FORBIDDEN, "权限不足，需要管理员角色", false);
        }

        log.info("Gateway verified user={} role={} -> {} {}", principal.username(), principal.role(), method, path);
        return forwardWithSanitizedHeaders(exchange, chain, principal);
    }

    private Mono<Void> forwardWithSanitizedHeaders(
            ServerWebExchange exchange, GatewayFilterChain chain, JwtPrincipal principal) {
        ServerHttpRequest mutated = exchange.getRequest()
                .mutate()
                .headers(headers -> {
                    for (String name : STRIPPED_HEADERS) {
                        headers.remove(name);
                    }
                    headers.set(INTERNAL_TOKEN_HEADER, internalToken);
                    headers.set(INTERNAL_CALLER_HEADER, "gateway-service");
                    if (principal != null) {
                        headers.set(AUTH_USER_ID_HEADER, String.valueOf(principal.userId()));
                        headers.set(AUTH_USERNAME_HEADER, principal.username());
                        headers.set(AUTH_ROLE_HEADER, principal.role());
                    }
                })
                .build();
        return chain.filter(exchange.mutate().request(mutated).build());
    }

    private static boolean isGatewayHealthEndpoint(String path) {
        return "/api/health".equals(path) || "/actuator".equals(path) || path.startsWith("/actuator/");
    }

    private static boolean isPublicAuthRoute(HttpMethod method, String path) {
        return HttpMethod.POST.equals(method)
                && ("/api/auth/login".equals(path) || "/api/auth/register".equals(path));
    }

    private static boolean requiresAdminRole(HttpMethod method, String path) {
        if (("/api/books".equals(path) || path.startsWith("/api/books/")) && !HttpMethod.GET.equals(method)) {
            return true;
        }
        if (path.startsWith("/api/copies/") && !HttpMethod.GET.equals(method)) {
            return true;
        }
        if ("/api/readers".equals(path)) {
            return true;
        }
        return "/api/loans".equals(path) && HttpMethod.GET.equals(method);
    }

    private static String normalizePath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            return "/";
        }
        return rawPath.length() > 1 && rawPath.endsWith("/")
                ? rawPath.substring(0, rawPath.length() - 1)
                : rawPath;
    }

    private static Mono<Void> writeError(
            ServerWebExchange exchange, HttpStatus status, String detail, boolean bearerChallenge) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_PROBLEM_JSON);
        if (bearerChallenge) {
            response.getHeaders().set(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        }
        String path = exchange.getRequest().getPath().pathWithinApplication().value();
        String json = String.format(
                "{\"title\":\"%s\",\"status\":%d,\"detail\":\"%s\",\"instance\":\"%s\"}",
                escapeJson(status.getReasonPhrase()),
                status.value(),
                escapeJson(detail),
                escapeJson(path));
        DataBuffer buffer = response.bufferFactory().wrap(json.getBytes(StandardCharsets.UTF_8));
        return response.writeWith(Mono.just(buffer));
    }

    private static String escapeJson(String input) {
        return input.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
