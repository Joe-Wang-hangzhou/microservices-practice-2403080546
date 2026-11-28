package com.zjgsu.wch.book.controller;

import com.zjgsu.wch.book.exception.BusinessException;
import com.zjgsu.wch.book.model.*;
import com.zjgsu.wch.book.service.BookService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class BookController {
    private final BookService service;

    public BookController(BookService service) {
        this.service = service;
    }

    public record CreateBook(
            @NotBlank @Size(max = 100) String title,
            @NotBlank @Size(max = 100) String author,
            @NotBlank @Size(max = 20) String isbn) {}

    public record CopyView(Long id, Long bookId, boolean borrowed) {
        static CopyView from(BookCopy c) {
            return new CopyView(c.getId(), c.getBook().getId(), c.isBorrowed());
        }
    }

    @PostMapping("/books")
    @ResponseStatus(HttpStatus.CREATED)
    public Book create(
            @RequestHeader(value = "X-Auth-Role", required = false) String role,
            @Valid @RequestBody CreateBook body) {
        requireAdmin(role, "仅管理员可新增书目");
        return service.create(body.title(), body.author(), body.isbn());
    }

    @GetMapping("/books")
    public List<Book> books(
            @RequestHeader(value = "X-Auth-Role", required = false) String role,
            @RequestHeader(value = "X-Internal-Caller", required = false) String internalCaller) {
        requireAuthenticated(role, internalCaller);
        return service.books();
    }

    @GetMapping("/copies")
    public List<CopyView> copies(
            @RequestHeader(value = "X-Auth-Role", required = false) String role,
            @RequestHeader(value = "X-Internal-Caller", required = false) String internalCaller) {
        requireAuthenticated(role, internalCaller);
        return service.copies().stream().map(CopyView::from).toList();
    }

    @GetMapping("/copies/{id}")
    public CopyView copy(
            @PathVariable Long id,
            @RequestHeader(value = "X-Auth-Role", required = false) String role,
            @RequestHeader(value = "X-Internal-Caller", required = false) String internalCaller) {
        requireAuthenticated(role, internalCaller);
        return CopyView.from(service.copy(id));
    }

    @PostMapping("/copies/{id}/borrow")
    public CopyView borrow(
            @PathVariable Long id,
            @RequestHeader(value = "X-Auth-Role", required = false) String role,
            @RequestHeader(value = "X-Internal-Caller", required = false) String internalCaller) {
        requireInternalOrAdmin(role, internalCaller);
        return CopyView.from(service.borrow(id));
    }

    @PostMapping("/copies/{id}/return")
    public CopyView release(
            @PathVariable Long id,
            @RequestHeader(value = "X-Auth-Role", required = false) String role,
            @RequestHeader(value = "X-Internal-Caller", required = false) String internalCaller) {
        requireInternalOrAdmin(role, internalCaller);
        return CopyView.from(service.release(id));
    }

    private static void requireAuthenticated(String role, String internalCaller) {
        if ("loan-service".equals(internalCaller) || "ADMIN".equals(role) || "READER".equals(role)) {
            return;
        }
        if (role == null || role.isBlank()) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "未认证访问");
        }
        throw new BusinessException(HttpStatus.FORBIDDEN, "无权访问图书资源");
    }

    private static void requireAdmin(String role, String forbiddenMessage) {
        if (role == null || role.isBlank()) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "未认证访问");
        }
        if (!"ADMIN".equals(role)) {
            throw new BusinessException(HttpStatus.FORBIDDEN, forbiddenMessage);
        }
    }

    private static void requireInternalOrAdmin(String role, String internalCaller) {
        if ("loan-service".equals(internalCaller) || "ADMIN".equals(role)) {
            return;
        }
        if (role == null || role.isBlank()) {
            throw new BusinessException(HttpStatus.UNAUTHORIZED, "未认证访问");
        }
        throw new BusinessException(HttpStatus.FORBIDDEN, "禁止越权直接操作馆藏副本");
    }
}
