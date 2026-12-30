package com.venfit.backend.common;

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

/** 모든 요청의 추적 번호. 응답 헤더와 오류, 로그, 외부 호출이 같은 값을 쓴다. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestTrace extends OncePerRequestFilter {

    public static final String HEADER = "X-Trace-Id";
    public static final String KEY = "trace_id";

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String trace = UUID.randomUUID().toString().replace("-", "");
        response.setHeader(HEADER, trace);
        try (var ignored = MDC.putCloseable(KEY, trace)) {
            chain.doFilter(request, response);
        }
    }
}
