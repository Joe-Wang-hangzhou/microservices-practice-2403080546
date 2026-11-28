package com.zjgsu.wch.reader.controller;

import com.zjgsu.wch.reader.exception.BusinessException;
import com.zjgsu.wch.reader.model.ReaderView;
import com.zjgsu.wch.reader.service.ReaderService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/readers")
public class ReaderController {
    private final ReaderService service;

    public ReaderController(ReaderService service) {
        this.service = service;
    }

    public record CreateReader(@NotBlank @Size(max = 50) String name) {}

    @GetMapping
    public List<ReaderView> list(@RequestHeader(value = "X-Auth-Role", required = false) String role) {
        requireAdmin(role, "仅管理员可查看全部读者列表");
        return service.findAll().stream().map(ReaderView::from).toList();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ReaderView create(
            @RequestHeader(value = "X-Auth-Role", required = false) String role,
            @Valid @RequestBody CreateReader body) {
        requireAdmin(role, "仅管理员可创建读者");
        return ReaderView.from(service.create(body.name()));
    }

    @GetMapping("/{id}")
    public ReaderView find(
            @PathVariable Long id,
            @RequestHeader(value = "X-Auth-Role", required = false) String role,
            @RequestHeader(value = "X-Auth-User-Id", required = false) String userIdHeader,
            @RequestHeader(value = "X-Internal-Caller", required = false) String internalCaller) {
        if ("loan-service".equals(internalCaller) || "ADMIN".equals(role)) {
            return ReaderView.from(service.find(id));
        }
        if (role == null || role.isBlank()) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "未认证访问");
        }
        if ("READER".equals(role) && matchesUserId(userIdHeader, id)) {
            return ReaderView.from(service.find(id));
        }
        throw new BusinessException(HttpStatus.FORBIDDEN, "无权访问其他读者信息");
    }

    private static void requireAdmin(String role, String forbiddenMessage) {
        if (role == null || role.isBlank()) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "未认证访问");
        }
        if (!"ADMIN".equals(role)) {
            throw new BusinessException(HttpStatus.FORBIDDEN, forbiddenMessage);
        }
    }

    private static boolean matchesUserId(String userIdHeader, Long targetId) {
        if (userIdHeader == null || userIdHeader.isBlank()) {
            return false;
        }
        try {
            return Long.parseLong(userIdHeader.trim()) == targetId;
        } catch (NumberFormatException ex) {
            return false;
        }
    }
}
