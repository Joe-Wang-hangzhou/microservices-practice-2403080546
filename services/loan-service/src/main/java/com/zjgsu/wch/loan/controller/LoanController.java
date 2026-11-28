package com.zjgsu.wch.loan.controller;

import com.zjgsu.wch.loan.exception.BusinessException;
import com.zjgsu.wch.loan.model.Loan;
import com.zjgsu.wch.loan.service.LoanService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/loans")
public class LoanController {
    private final LoanService service;

    public LoanController(LoanService service) {
        this.service = service;
    }

    public record BorrowRequest(@NotNull @Positive Long readerId, @NotNull @Positive Long copyId) {}

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Loan borrow(
            @RequestHeader(value = "X-Auth-Role", required = false) String role,
            @RequestHeader(value = "X-Auth-User-Id", required = false) String userIdHeader,
            @Valid @RequestBody BorrowRequest body) {
        requireRole(role);
        if (!"ADMIN".equals(role)) {
            long authUserId = requireUserId(userIdHeader);
            if (!"READER".equals(role) || authUserId != body.readerId()) {
                throw new BusinessException(HttpStatus.FORBIDDEN, "普通读者只能为本人办理借阅");
            }
        }
        return service.borrow(body.readerId(), body.copyId());
    }

    @PostMapping("/{id}/return")
    public Loan release(
            @PathVariable Long id,
            @RequestHeader(value = "X-Auth-Role", required = false) String role,
            @RequestHeader(value = "X-Auth-User-Id", required = false) String userIdHeader) {
        requireRole(role);
        if (!"ADMIN".equals(role)) {
            long authUserId = requireUserId(userIdHeader);
            Loan existing = service.find(id);
            if (!"READER".equals(role) || !existing.readerId.equals(authUserId)) {
                throw new BusinessException(HttpStatus.FORBIDDEN, "普通读者只能归还本人借阅");
            }
        }
        return service.returnBook(id);
    }

    @GetMapping
    public List<Loan> all(@RequestHeader(value = "X-Auth-Role", required = false) String role) {
        requireRole(role);
        if (!"ADMIN".equals(role)) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "仅管理员可查看全馆借阅记录");
        }
        return service.all();
    }

    @GetMapping("/my")
    public List<Loan> myLoans(
            @RequestHeader(value = "X-Auth-Role", required = false) String role,
            @RequestHeader(value = "X-Auth-User-Id", required = false) String userIdHeader) {
        requireRole(role);
        long authUserId = requireUserId(userIdHeader);
        return service.findByReaderId(authUserId);
    }

    @GetMapping("/{id}")
    public Loan find(
            @PathVariable Long id,
            @RequestHeader(value = "X-Auth-Role", required = false) String role,
            @RequestHeader(value = "X-Auth-User-Id", required = false) String userIdHeader) {
        requireRole(role);
        Loan loan = service.find(id);
        if ("ADMIN".equals(role)) {
            return loan;
        }
        long authUserId = requireUserId(userIdHeader);
        if ("READER".equals(role) && loan.readerId.equals(authUserId)) {
            return loan;
        }
        throw new BusinessException(HttpStatus.FORBIDDEN, "无权查看他人借阅记录");
    }

    private static void requireRole(String role) {
        if (role == null || role.isBlank()) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "未认证访问");
        }
    }

    private static long requireUserId(String userIdHeader) {
        if (userIdHeader == null || userIdHeader.isBlank()) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "缺少用户身份标识");
        }
        try {
            return Long.parseLong(userIdHeader.trim());
        } catch (NumberFormatException ex) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "无效的用户身份标识");
        }
    }
}
