package com.venfit.crawler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.HandlerExceptionResolver;

class FetchLimitTests {

    @Test
    @Timeout(12)
    void holdsSlotsDuringResponseFlushAndReleasesThemWhenClientsDisconnect() throws Exception {
        var errors = mock(HandlerExceptionResolver.class);
        var limit = new FetchLimit(errors);
        var flushing = new CountDownLatch(8);
        var disconnect = new CountDownLatch(1);
        var completed = new ArrayList<Future<?>>();
        try (var requests = Executors.newFixedThreadPool(8)) {
            try {
                for (int slot = 0; slot < 8; slot++) {
                    var response = mock(HttpServletResponse.class);
                    doAnswer(
                                    invocation -> {
                                        flushing.countDown();
                                        disconnect.await();
                                        throw new IOException("disconnected");
                                    })
                            .when(response)
                            .flushBuffer();
                    completed.add(
                            requests.submit(() ->
                                    assertThatThrownBy(() ->
                                                    limit.doFilter(
                                                            request(), response, (req, res) -> {}))
                                            .isInstanceOf(IOException.class)));
                }
                assertThat(flushing.await(5, TimeUnit.SECONDS)).isTrue();
                var overflow = request();
                var response = new MockHttpServletResponse();
                limit.doFilter(
                        overflow,
                        response,
                        (req, res) -> {
                            throw new AssertionError();
                        });
                var failure = ArgumentCaptor.forClass(ReadFailure.class);
                verify(errors)
                        .resolveException(eq(overflow), eq(response), isNull(), failure.capture());
                assertThat(failure.getValue().reason).isEqualTo(ReadFailure.Reason.BUSY);
            } finally {
                disconnect.countDown();
            }
            for (var request : completed) {
                request.get();
            }
        }
        FilterChain next = mock(FilterChain.class);
        var request = request();
        var response = new MockHttpServletResponse();
        limit.doFilter(request, response, next);
        verify(next).doFilter(request, response);
    }

    private static MockHttpServletRequest request() {
        return new MockHttpServletRequest("POST", "/crawler/v1/fetch");
    }
}
