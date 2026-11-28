package com.zjgsu.wch.reader.service;

import com.zjgsu.wch.reader.exception.BusinessException;
import com.zjgsu.wch.reader.model.Reader;
import com.zjgsu.wch.reader.model.ReaderView;
import com.zjgsu.wch.reader.repository.ReaderRepository;
import com.zjgsu.wch.reader.security.JwtService;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Handles reader registration, BCrypt password verification, and JWT issuance.
 */
@Service
@Transactional
public class AuthService {
    private final ReaderRepository readers;
    private final BCryptPasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public AuthService(
            ReaderRepository readers, BCryptPasswordEncoder passwordEncoder, JwtService jwtService) {
        this.readers = readers;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    public record LoginResponse(String accessToken, String tokenType, long expiresIn, ReaderView user) {}

    @Transactional(readOnly = true)
    public LoginResponse login(String username, String password) {
        String normalized = username == null ? "" : username.trim();
        Reader reader = readers.findByUsername(normalized)
                .orElseThrow(() -> new BusinessException(HttpStatus.UNAUTHORIZED, "用户名或密码错误"));
        if (reader.passwordHash == null
                || password == null
                || !passwordEncoder.matches(password, reader.passwordHash)) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "用户名或密码错误");
        }
        if (!reader.active) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "账号已停用");
        }
        String token = jwtService.generateToken(reader);
        return new LoginResponse(token, "Bearer", jwtService.expirationSeconds(), ReaderView.from(reader));
    }

    public ReaderView register(String username, String password, String name) {
        String normalized = username.trim();
        if (readers.existsByUsername(normalized)) {
            throw new BusinessException(HttpStatus.CONFLICT, "用户名已存在");
        }
        String encodedHash = passwordEncoder.encode(password);
        Reader saved = readers.save(new Reader(name.trim(), normalized, encodedHash, "READER"));
        return ReaderView.from(saved);
    }

    @Transactional(readOnly = true)
    public ReaderView me(String authorizationHeader, String headerUserId) {
        Long userId;
        if (authorizationHeader != null && authorizationHeader.startsWith("Bearer ")) {
            String token = authorizationHeader.substring(7).trim();
            userId = jwtService.parseAndVerify(token).userId();
        } else if (headerUserId != null && !headerUserId.isBlank()) {
            try {
                userId = Long.parseLong(headerUserId.trim());
            } catch (NumberFormatException ex) {
                throw new BusinessException(HttpStatus.UNAUTHORIZED, "无效的用户身份标识");
            }
        } else {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "未提供有效的认证凭证");
        }
        Reader reader = readers.findById(userId)
                .orElseThrow(() -> new BusinessException(HttpStatus.UNAUTHORIZED, "用户不存在或令牌无效"));
        return ReaderView.from(reader);
    }
}
