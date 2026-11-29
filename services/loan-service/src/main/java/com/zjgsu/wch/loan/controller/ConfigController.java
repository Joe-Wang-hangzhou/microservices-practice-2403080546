package com.zjgsu.wch.loan.controller;

import com.zjgsu.wch.loan.config.LoanPolicy;
import com.zaxxer.hikari.HikariDataSource;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class ConfigController {
    private final Environment env;
    private final HikariDataSource dataSource;
    private final LoanPolicy policy;

    public ConfigController(Environment env, HikariDataSource dataSource, LoanPolicy policy) {
        this.env = env;
        this.dataSource = dataSource;
        this.policy = policy;
    }

    @GetMapping("/api/loans/config")
    public Map<String, Object> config(@RequestHeader(value = "X-Auth-Role", required = false) String role) {
        if (!"ADMIN".equals(role)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅管理员可查看配置");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("service", env.getProperty("spring.application.name"));
        result.put("namespace", env.getProperty("spring.cloud.nacos.config.namespace"));
        result.put("group", env.getProperty("spring.cloud.nacos.config.group"));
        result.put("dataId", "loan-service.yaml");
        result.put("sharedConfig", env.getProperty("app.config-label"));
        result.put("maximumPoolSize", dataSource.getMaximumPoolSize());
        result.put("library.loan-days", policy.getDays());
        return result;
    }
}
