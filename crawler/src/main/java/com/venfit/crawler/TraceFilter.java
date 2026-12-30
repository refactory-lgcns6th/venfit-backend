package com.venfit.crawler;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** 백엔드가 준 X-Trace-Id를 로그와 응답에 잇는다. 없거나 형식이 다르면 새로 만든다. */
@Component
@Order(1)
class TraceFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String given = request.getHeader("X-Trace-Id");
        String trace =
                given != null && given.matches("[0-9a-f]{32}")
                        ? given
                        : UUID.randomUUID().toString().replace("-", "");
        response.setHeader("X-Trace-Id", trace);
        try (var ignored = MDC.putCloseable("trace_id", trace)) {
            chain.doFilter(request, response);
        }
    }
}
