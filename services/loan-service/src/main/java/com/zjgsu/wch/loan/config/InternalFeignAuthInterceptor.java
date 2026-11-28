package com.zjgsu.wch.loan.config;

import feign.RequestInterceptor;
import feign.RequestTemplate;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Stamps outgoing OpenFeign calls with the internal service trust token and caller identity.
 */
@Component
public class InternalFeignAuthInterceptor implements RequestInterceptor {
    private final String internalToken;

    public InternalFeignAuthInterceptor(@Value("${app.internal.token:}") String internalToken) {
        this.internalToken = internalToken;
    }

    @Override
    public void apply(RequestTemplate template) {
        if (internalToken != null && !internalToken.isBlank()) {
            template.header("X-Internal-Token", internalToken);
        }
        template.header("X-Internal-Caller", "loan-service");
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
            HttpServletRequest request = attrs.getRequest();
            forwardHeader(request, template, "X-Auth-User-Id");
            forwardHeader(request, template, "X-Auth-Username");
            forwardHeader(request, template, "X-Auth-Role");
        }
    }

    private static void forwardHeader(HttpServletRequest request, RequestTemplate template, String name) {
        String value = request.getHeader(name);
        if (value != null && !value.isBlank()) {
            template.header(name, value);
        }
    }
}
