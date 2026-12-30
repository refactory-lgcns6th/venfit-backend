package com.venfit.crawler;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

@Component
@Order(2)
class FetchLimit extends OncePerRequestFilter {

    static final int MAX_ACTIVE = 8;
    static final String SLOT = "crawlerFetchSlot";

    private final Semaphore slots = new Semaphore(MAX_ACTIVE);
    private final HandlerExceptionResolver errors;
    private final Duration budget;

    @Autowired
    FetchLimit(@Qualifier("handlerExceptionResolver") HandlerExceptionResolver errors) {
        this(errors, Duration.ofSeconds(20));
    }

    FetchLimit(HandlerExceptionResolver errors, Duration budget) {
        this.errors = errors;
        this.budget = budget;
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
        var slot = new Slot(slots, System.nanoTime() + budget.toNanos());
        request.setAttribute(SLOT, slot);
        try {
            chain.doFilter(request, response);
            response.flushBuffer();
        } finally {
            slot.release();
        }
    }

    static final class Slot {

        private final Semaphore slots;
        private final long deadline;
        // 응답 전송과 읽기 작업이 각각 끝나야 요청 자리를 돌려준다.
        private final AtomicInteger users = new AtomicInteger(1);

        Slot(Semaphore slots, long deadline) {
            this.slots = slots;
            this.deadline = deadline;
        }

        long remainingNanos() {
            return deadline - System.nanoTime();
        }

        void retain() {
            users.incrementAndGet();
        }

        void release() {
            if (users.decrementAndGet() == 0) {
                slots.release();
            }
        }
    }
}
