package com.venfit.crawler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.apache.hc.core5.concurrent.ComplexCancellable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.servlet.ModelAndView;

class PageReadsTests {

    @Test
    @Timeout(12)
    void repliesOnTimeAndHoldsSlotsUntilUninterruptibleReadsExit() throws Exception {
        int count = FetchLimit.MAX_ACTIVE;
        var running = new CountDownLatch(count);
        var cancelled = new CountDownLatch(count);
        var interrupted = new CountDownLatch(count);
        var finish = new Semaphore(0);
        var reader = mock(PageReader.class);
        var stalled = URI.create("http://shop.example/stall");
        var quick = URI.create("http://shop.example/quick");
        var page = new PageReader.Page(quick.toString(), new byte[] {'a'}, "a", Instant.now());
        when(reader.read(eq(stalled), any()))
                .thenAnswer(call -> {
                    ComplexCancellable connection = call.getArgument(1);
                    connection.setDependency(() -> {
                        cancelled.countDown();
                        return true;
                    });
                    running.countDown();
                    finish.acquireUninterruptibly();
                    if (Thread.interrupted()) {
                        interrupted.countDown();
                    }
                    return page;
                });
        when(reader.read(eq(quick), any())).thenReturn(page);
        var pages = new PageReads(reader);
        var filter =
                new FetchLimit(
                        (request, response, handler, failure) -> {
                            var reason = ((ReadFailure) failure).reason;
                            response.setStatus(reason.status);
                            response.setHeader("X-Test-Read-Failure", reason.name());
                            return new ModelAndView();
                        },
                        Duration.ofSeconds(2));
        var mvc =
                standaloneSetup(new PageController(pages))
                        .setControllerAdvice(new ApiErrors())
                        .addFilters(new TraceFilter(), filter)
                        .build();

        try (var callers = Executors.newFixedThreadPool(count)) {
            try {
                mvc.perform(fetch(quick)).andExpect(status().isOk());
                var responses = new ArrayList<Future<Void>>();
                for (int i = 0; i < count; i++) {
                    responses.add(
                            callers.submit(() -> {
                                mvc.perform(fetch(stalled))
                                        .andExpect(status().isServiceUnavailable())
                                        .andExpect(
                                                jsonPath("$.error.message")
                                                        .value(ReadFailure.Reason.TIMEOUT.message));
                                return null;
                            }));
                }
                assertThat(running.await(2, TimeUnit.SECONDS)).isTrue();
                for (var response : responses) {
                    response.get(4, TimeUnit.SECONDS);
                }
                assertThat(cancelled.getCount()).isZero();
                mvc.perform(fetch(quick))
                        .andExpect(status().isServiceUnavailable())
                        .andExpect(header().string("X-Test-Read-Failure", "BUSY"));

                finish.release(count);
                await().atMost(Duration.ofSeconds(2))
                        .untilAsserted(() -> mvc.perform(fetch(quick)).andExpect(status().isOk()));
                assertThat(interrupted.await(1, TimeUnit.SECONDS)).isTrue();
            } finally {
                finish.release(count);
                pages.shutdown();
            }
        }
    }

    private static MockHttpServletRequestBuilder fetch(URI uri) {
        return post("/crawler/v1/fetch")
                .contentType("application/json")
                .content("{\"url\":\"" + uri + "\"}");
    }
}
