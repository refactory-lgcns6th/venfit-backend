package com.venfit.crawler;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

@Component
@Order(2)
class FetchLimit extends OncePerRequestFilter {

    private final Semaphore slots = new Semaphore(8);
    private final HandlerExceptionResolver errors;

    FetchLimit(@Qualifier("handlerExceptionResolver") HandlerExceptionResolver errors) {
        this.errors = errors;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getMethod().equals("POST");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!slots.tryAcquire()) {
            errors.resolveException(
                    request, response, null, new ReadFailure(ReadFailure.Reason.BUSY));
            return;
        }
        try {
            chain.doFilter(request, response);
            response.flushBuffer();
        } finally {
            slots.release();
        }
    }
}
