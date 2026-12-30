package com.venfit.crawler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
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

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.hc.client5.http.DnsResolver;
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

    /** 답하지 않는 주소가 많은 이름. 취소한 뒤 남은 주소로 넘어가면 자리가 몇 분 동안 돌아오지 않는다. */
    @Test
    @Timeout(20)
    void returnsTheSlotSoonAfterCancellingANameWithManyDeadAddresses() throws Exception {
        var connects = new AtomicInteger();
        var slots = new Semaphore(1);
        try (var reader = new PageReader(deadNames(), proxy -> new DeadSocket(connects), null)) {
            var pages = new PageReads(reader);
            try {
                slots.acquire();
                var slot = new FetchLimit.Slot(slots, System.nanoTime() + 1_000_000_000L);
                assertThat(
                                catchThrowableOfType(
                                                ReadFailure.class,
                                                () -> pages.read("http://many.example/", slot))
                                        .reason)
                        .isEqualTo(ReadFailure.Reason.TIMEOUT);
                slot.release();
                assertThat(slots.tryAcquire(1, TimeUnit.SECONDS)).isTrue();
                assertThat(connects).hasValue(1);
            } finally {
                pages.shutdown();
            }
        }
    }

    @Test
    @Timeout(20)
    void connectsOnlyToTheFirstFewAddresses() throws Exception {
        var connects = new AtomicInteger();
        try (var reader = new PageReader(deadNames(), proxy -> new DeadSocket(connects), null)) {
            assertThatThrownBy(() ->
                            reader.read(
                                    URI.create("http://many.example/"), new ComplexCancellable()))
                    .isInstanceOf(ReadFailure.class);
        }
        assertThat(connects).hasValue(PublicAddresses.MAX_ADDRESSES);
    }

    @Test
    @Timeout(10)
    void runningOutOfMemoryFailsOnlyThatRead() throws Exception {
        var reader = mock(PageReader.class);
        var url = URI.create("http://shop.example/big");
        var page = new PageReader.Page(url.toString(), new byte[0], "", Instant.now());
        when(reader.read(eq(url), any())).thenThrow(new OutOfMemoryError("test")).thenReturn(page);
        var slots = new Semaphore(1);
        var pages = new PageReads(reader);
        try {
            slots.acquire();
            var slot = new FetchLimit.Slot(slots, System.nanoTime() + 5_000_000_000L);
            assertThatThrownBy(() -> pages.read(url.toString(), slot))
                    .isInstanceOf(ReadFailure.class);
            assertThat(pages.read(url.toString(), slot)).isEqualTo(page);
            slot.release();
            assertThat(slots.tryAcquire(1, TimeUnit.SECONDS)).isTrue();
        } finally {
            pages.shutdown();
        }
    }

    private static DnsResolver deadNames() {
        return new DnsResolver() {
            @Override
            public InetAddress[] resolve(String host) throws UnknownHostException {
                var addresses = new InetAddress[100];
                Arrays.fill(addresses, InetAddress.getByName("93.184.215.14"));
                return addresses;
            }

            @Override
            public String resolveCanonicalHostname(String host) {
                return host;
            }
        };
    }

    /** 닫거나 제한 시간이 지날 때까지 연결되지 않는다. */
    private static class DeadSocket extends Socket {

        private final CountDownLatch closed = new CountDownLatch(1);
        private final AtomicInteger connects;

        DeadSocket(AtomicInteger connects) {
            this.connects = connects;
        }

        @Override
        public void connect(SocketAddress address, int timeout) throws IOException {
            connects.incrementAndGet();
            long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
            // 실제 소켓처럼 인터럽트로는 깨지 않고 닫아야 깬다
            while (closed.getCount() > 0 && System.nanoTime() < end) {
                Thread.onSpinWait();
            }
            throw new SocketTimeoutException();
        }

        @Override
        public synchronized void close() throws IOException {
            closed.countDown();
            super.close();
        }
    }

    private static MockHttpServletRequestBuilder fetch(URI uri) {
        return post("/crawler/v1/fetch")
                .contentType("application/json")
                .content("{\"url\":\"" + uri + "\"}");
    }
}
