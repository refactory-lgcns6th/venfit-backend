package com.venfit.backend.quote;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.rfq.Documents;
import jakarta.annotation.PreDestroy;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 등록된 QUOTE_EXTRACT를 하나씩 꺼내 PDF를 변환하고 값을 추출한다. 보류 중인 품목행도 추출까지는 한다(E-04). */
@Component
@EnableScheduling
@ConditionalOnProperty(name = "venfit.quote.extract-enabled", havingValue = "true")
class QuoteExtractions {

    private static final Logger log = LoggerFactory.getLogger(QuoteExtractions.class);

    private static final int MAX_ATTEMPTS = 5;

    private final Quotes quotes;
    private final QuoteSupport support;
    private final QuoteConverter converter;
    private final Documents documents;
    private final JdbcClient jdbc;
    private final AtomicBoolean busy = new AtomicBoolean();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    QuoteExtractions(
            Quotes quotes,
            QuoteSupport support,
            QuoteConverter converter,
            // 추출기가 없으면 작업이 모두 실패로 끝나므로 뜰 때 알 수 있게 한다
            QuoteExtractor extractor,
            Documents documents,
            JdbcClient jdbc) {
        this.quotes = quotes;
        this.support = support;
        this.converter = converter;
        this.documents = documents;
        this.jdbc = jdbc;
    }

    private record Task(
            UUID taskRunId,
            UUID lineId,
            UUID quoteId,
            UUID rawDocId,
            String traceId,
            int attemptCount) {}

    /** 변환이 몇 분 걸릴 수 있어, 하나뿐인 예약 스레드를 막지 않게 따로 돌린다. */
    @Scheduled(fixedDelay = 1000)
    void poll() {
        if (busy.compareAndSet(false, true)) {
            executor.execute(() -> {
                try {
                    runNext();
                } catch (RuntimeException e) {
                    log.error("견적 추출 작업 처리 실패 error={}", e.getClass().getSimpleName());
                } finally {
                    busy.set(false);
                }
            });
        }
    }

    /** 요청을 끝내는 25초 뒤에 이어지므로 30초를 넘지 않게 짧게 기다린다. 끝내지 못한 작업은 15분 뒤 다시 가져온다. */
    @PreDestroy
    void stop() throws InterruptedException {
        executor.shutdown();
        executor.awaitTermination(4, TimeUnit.SECONDS);
    }

    /** 처리한 작업이 있으면 true. */
    boolean runNext() {
        Task task = next().orElse(null);
        if (task == null) {
            return false;
        }
        try (var ignored = MDC.putCloseable("trace_id", task.traceId())) {
            if (task.attemptCount() > MAX_ATTEMPTS) {
                // 마지막 시도 중 프로세스가 끝나 결과를 남기지 못한 작업이다.
                fail(task, "ATTEMPTS_EXHAUSTED");
                return true;
            }
            try {
                String refused = run(task);
                if (refused == null) {
                    end(task, "DONE", null);
                } else {
                    fail(task, refused);
                }
            } catch (ApiException e) {
                fail(task, e.code().name());
            } catch (RuntimeException e) {
                String reason = QuoteCallException.reasonOf(e);
                if (!QuoteCallException.isRetryable(e) || task.attemptCount() >= MAX_ATTEMPTS) {
                    fail(task, reason);
                    return true;
                }
                end(task, "PENDING", null);
                log.warn(
                        "견적 추출 실패, 다시 시도 task_run_id={} attempt={} reason={}",
                        task.taskRunId(),
                        task.attemptCount(),
                        reason);
            }
        }
        return true;
    }

    /** 실패는 5분 뒤에 다시 하고, 15분 넘게 끝나지 않은 것은 프로세스가 끝난 것으로 보고 다시 가져온다. */
    private Optional<Task> next() {
        return jdbc.sql(
                        """
                        WITH next AS (
                            SELECT t.task_run_id FROM venfit.task_run t
                            JOIN venfit.purchase_request_line l USING (tenant_id, purchase_request_line_id)
                            WHERE t.tenant_id = ? AND t.task = 'QUOTE_EXTRACT' AND l.closed_at IS NULL
                              AND (t.status = 'PENDING' AND (t.attempt_count = 0 OR t.updated_at < now() - interval '5 minutes')
                                   OR t.status = 'RUNNING' AND t.updated_at < now() - interval '15 minutes')
                            ORDER BY t.updated_at, t.task_run_id LIMIT 1 FOR UPDATE OF t SKIP LOCKED
                        )
                        UPDATE venfit.task_run t SET status = 'RUNNING', attempt_count = attempt_count + 1,
                            started_at = COALESCE(started_at, now()),
                            trace_id = COALESCE(t.trace_id, replace(gen_random_uuid()::text, '-', '')),
                            updated_at = now()
                        FROM next WHERE t.task_run_id = next.task_run_id
                        RETURNING t.task_run_id, t.purchase_request_line_id AS line_id, (t.payload ->> 'quoteId')::uuid AS quote_id,
                            (t.payload ->> 'rawDocId')::uuid AS raw_doc_id, t.trace_id, t.attempt_count\
                        """)
                .param(support.tenantId())
                .query(Task.class)
                .optional();
    }

    /** 끝까지 읽었으면 null, 다시 해도 읽을 수 없으면 그 이유. */
    private String run(Task task) {
        record Target(boolean waiting, UUID mdRawDocId) {}
        Target target =
                jdbc.sql(
                                """
                                SELECT status IN ('REVIEWING', 'EXTRACT_FAILED') AS waiting, md_raw_doc_id
                                FROM venfit.quote WHERE quote_id = ? AND tenant_id = ? AND raw_doc_id = ?\
                                """)
                        .params(task.quoteId(), support.tenantId(), task.rawDocId())
                        .query(Target.class)
                        .optional()
                        .orElse(null);
        if (target == null) {
            return "SOURCE_CHANGED";
        }
        if (!target.waiting()) {
            return null; // 같은 PDF를 앞 작업이 이미 읽었다
        }
        if (target.mdRawDocId() == null) {
            String markdown = converter.convert(documents.content(task.rawDocId())).orElse(null);
            if (markdown == null || markdown.isBlank()) {
                return "UNREADABLE_PDF";
            }
            UUID converted = documents.addMarkdown(task.rawDocId(), markdown);
            if (jdbc.sql(
                                    """
                                    UPDATE venfit.quote SET md_raw_doc_id = ?, convert_status = 'CONVERTED', updated_at = clock_timestamp()
                                    WHERE quote_id = ? AND tenant_id = ? AND raw_doc_id = ? AND status IN ('REVIEWING', 'EXTRACT_FAILED')\
                                    """)
                            .params(converted, task.quoteId(), support.tenantId(), task.rawDocId())
                            .update()
                    == 0) {
                return "SOURCE_CHANGED";
            }
        }
        quotes.extract(
                task.quoteId(),
                new Quotes.ExtractRequest(null, null, task.rawDocId()),
                task.lineId(),
                task.taskRunId(),
                task.traceId());
        return null;
    }

    /** 담당자가 PDF를 다시 고를 수 있게 견적도 추출 실패로 바꾼다. 그사이 PDF를 바꿨으면 건드리지 않는다. */
    private void fail(Task task, String reason) {
        jdbc.sql(
                        """
                        UPDATE venfit.quote SET status = 'EXTRACT_FAILED', convert_status = CASE WHEN md_raw_doc_id IS NULL THEN 'FAILED' ELSE convert_status END,
                            updated_at = clock_timestamp()
                        WHERE quote_id = ? AND tenant_id = ? AND raw_doc_id = ? AND status IN ('REVIEWING', 'EXTRACT_FAILED')\
                        """)
                .params(task.quoteId(), support.tenantId(), task.rawDocId())
                .update();
        end(task, "FAILED", reason);
        log.warn(
                "견적 추출 작업 실패로 종료 task_run_id={} attempt={} reason={}",
                task.taskRunId(),
                task.attemptCount(),
                reason);
    }

    private void end(Task task, String status, String reason) {
        jdbc.sql(
                        """
                        UPDATE venfit.task_run SET status = :status, updated_at = now(),
                            ended_at = CASE WHEN :status <> 'PENDING' THEN now() END,
                            result = CASE WHEN :status = 'FAILED' THEN jsonb_build_object('reason', :reason::text) ELSE result END
                        WHERE task_run_id = :id AND status = 'RUNNING' AND attempt_count = :attempt\
                        """)
                .param("status", status)
                .param("reason", reason)
                .param("id", task.taskRunId())
                .param("attempt", task.attemptCount())
                .update();
    }
}
