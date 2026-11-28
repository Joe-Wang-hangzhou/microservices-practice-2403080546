package com.zjgsu.wch.loan.client;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;

/**
 * Declarative OpenFeign client for borrowing and returning book copies on book-service.
 */
@FeignClient(name = "book-service")
public interface BookFeignClient {
    record CopyView(Long id, Long bookId, boolean borrowed) {}

    @PostMapping("/api/copies/{id}/borrow")
    ResponseEntity<CopyView> borrowCopy(@PathVariable("id") Long id);

    @PostMapping("/api/copies/{id}/return")
    ResponseEntity<CopyView> returnCopy(@PathVariable("id") Long id);
}
