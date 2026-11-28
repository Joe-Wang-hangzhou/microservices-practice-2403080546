package com.zjgsu.wch.reader.controller;

import com.zjgsu.wch.reader.model.ReaderView;
import com.zjgsu.wch.reader.service.AuthService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/auth")
public class AuthController {
    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    public record LoginRequest(
            @NotBlank @Size(max = 50) String username,
            @NotBlank @Size(max = 64) String password) {}

    public record RegisterRequest(
            @NotBlank @Size(min = 3, max = 50) String username,
            @NotBlank @Size(min = 6, max = 64) String password,
            @NotBlank @Size(max = 50) String name) {}

    @PostMapping("/login")
    public AuthService.LoginResponse login(@Valid @RequestBody LoginRequest body) {
        return authService.login(body.username(), body.password());
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public ReaderView register(@Valid @RequestBody RegisterRequest body) {
        return authService.register(body.username(), body.password(), body.name());
    }

    @GetMapping("/me")
    public ReaderView me(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "X-Auth-User-Id", required = false) String userIdHeader) {
        return authService.me(authorization, userIdHeader);
    }
}
