package com.venfit.crawler;

import com.venfit.crawler.ReadFailure.Reason;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.hc.core5.concurrent.ComplexCancellable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
class PageReads {

    private static final Logger log = LoggerFactory.getLogger(PageReads.class);
    private final ExecutorService workers =
            Executors.newFixedThreadPool(
                    FetchLimit.MAX_ACTIVE,
                    Thread.ofPlatform().daemon().name("page-read-", 1).factory());
    private final PageReader reader;

    PageReads(PageReader reader) {
        this.reader = reader;
    }

    PageReader.Page read(String url, FetchLimit.Slot slot) {
        String host = "-";
        String result = "OK";
        try {
            URI at = PageReader.allowed(URI.create(""), url);
            host = at.getHost();
            PageReader.Page page = await(at, slot);
            host = URI.create(page.url()).getHost();
            return page;
        } catch (ReadFailure e) {
            result = e.reason.name();
            throw e;
        } finally {
            log.info("웹 페이지 읽기: host={}, result={}", host, result);
        }
    }

    private PageReader.Page await(URI at, FetchLimit.Slot slot) {
        if (slot.remainingNanos() <= 0) {
            throw new ReadFailure(Reason.TIMEOUT);
        }
        var connection = new ComplexCancellable();
        var task =
                new FutureTask<>(() -> reader.read(at, connection)) {
                    @Override
                    public void run() {
                        try {
                            super.run();
                        } finally {
                            // Future가 취소돼도 DNS나 파서가 실제로 반환할 때까지 자리를 유지한다.
                            slot.release();
                        }
                    }
                };
        slot.retain();
        try {
            workers.execute(task);
        } catch (RejectedExecutionException e) {
            slot.release();
            throw new ReadFailure(Reason.BUSY);
        }
        try {
            PageReader.Page page = task.get(slot.remainingNanos(), TimeUnit.NANOSECONDS);
            if (slot.remainingNanos() <= 0) {
                throw new ReadFailure(Reason.TIMEOUT);
            }
            return page;
        } catch (TimeoutException e) {
            stop(task, connection);
            throw new ReadFailure(Reason.TIMEOUT);
        } catch (InterruptedException e) {
            stop(task, connection);
            Thread.currentThread().interrupt();
            throw new ReadFailure(Reason.TIMEOUT);
        } catch (ExecutionException e) {
            if (slot.remainingNanos() <= 0) {
                throw new ReadFailure(Reason.TIMEOUT);
            }
            if (e.getCause() instanceof ReadFailure failure) {
                throw failure;
            }
            log.warn("웹 페이지 읽기 작업 실패: type={}", e.getCause().getClass().getSimpleName());
            throw new ReadFailure(Reason.CONNECTION_FAILED);
        }
    }

    private static void stop(FutureTask<?> task, ComplexCancellable connection) {
        task.cancel(true);
        connection.cancel();
    }

    @PreDestroy
    void shutdown() {
        workers.shutdown();
    }
}
