package com.zjgsu.wch.gateway.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import javax.crypto.SecretKey;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Verifies HS256 JWT signatures, issuers, and expirations at the API gateway.
 */
@Component
public class GatewayJwtVerifier {
    private final SecretKey key;
    private final String issuer;

    public GatewayJwtVerifier(
            @Value("${app.jwt.secret:}") String secret,
            @Value("${app.jwt.issuer:library-reader-service}") String issuer) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("app.jwt.secret must be configured");
        }
        byte[] keyBytes = secret.getBytes(StandardCharsets.UTF_8);
        if (keyBytes.length < 32) {
            throw new IllegalStateException("app.jwt.secret must be at least 32 bytes for HS256");
        }
        this.key = Keys.hmacShaKeyFor(keyBytes);
        this.issuer = issuer;
    }

    public record JwtPrincipal(Long userId, String username, String role) {}

    public static class InvalidJwtException extends RuntimeException {
        public InvalidJwtException(String message) {
            super(message);
        }
    }

    public JwtPrincipal verify(String token) {
        if (token == null || token.isBlank()) {
            throw new InvalidJwtException("缺少认证令牌");
        }
        try {
            Claims claims = Jwts.parser()
                    .verifyWith(key)
                    .requireIssuer(issuer)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();
            Number uid = claims.get("uid", Number.class);
            String username = claims.getSubject();
            String role = claims.get("role", String.class);
            Date expiration = claims.getExpiration();
            if (uid == null
                    || username == null
                    || username.isBlank()
                    || role == null
                    || role.isBlank()
                    || expiration == null) {
                throw new InvalidJwtException("令牌声明不完整");
            }
            return new JwtPrincipal(uid.longValue(), username, role);
        } catch (InvalidJwtException ex) {
            throw ex;
        } catch (JwtException | IllegalArgumentException ex) {
            throw new InvalidJwtException("令牌无效或已过期");
        }
    }
}
