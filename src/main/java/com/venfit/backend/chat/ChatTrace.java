package com.venfit.backend.chat;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** 채팅 요청의 추적 번호. 응답 헤더와 오류, 로그, task_run, R-01이 같은 값을 쓴다. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class ChatTrace extends OncePerRequestFilter {

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/api/v1/chat/");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String trace = UUID.randomUUID().toString().replace("-", "");
        response.setHeader("X-Trace-Id", trace);
        try (var ignored = MDC.putCloseable("trace_id", trace)) {
            chain.doFilter(request, response);
        }
    }
}
