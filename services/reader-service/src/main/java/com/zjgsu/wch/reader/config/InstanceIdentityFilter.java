package com.zjgsu.wch.reader.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Stamps each HTTP response with the serving instance ID (container HOSTNAME by default)
 * and logs API requests for multi-instance scaling verification.
 */
@Component
public class InstanceIdentityFilter extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger(InstanceIdentityFilter.class);
    private final String instanceId;

    public InstanceIdentityFilter(@Value("${app.instance-id:${HOSTNAME:reader-service-local}}") String instanceId) {
        this.instanceId = instanceId;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        response.setHeader("X-Service-Instance", instanceId);
        if (request.getRequestURI().startsWith("/api/")) {
            log.info("Reader instance [{}] handling {} {}", instanceId, request.getMethod(), request.getRequestURI());
        }
        filterChain.doFilter(request, response);
    }
}
