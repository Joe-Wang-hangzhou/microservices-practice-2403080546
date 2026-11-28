package com.zjgsu.wch.loan.client;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

/**
 * Declarative OpenFeign client for querying reader status from reader-service.
 */
@FeignClient(name = "reader-service")
public interface ReaderFeignClient {
    record ReaderView(Long id, String name, boolean active) {}

    @GetMapping("/api/readers/{id}")
    ReaderView findReader(@PathVariable("id") Long id);
}
