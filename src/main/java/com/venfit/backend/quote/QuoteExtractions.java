package com.venfit.backend.quote;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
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
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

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
    private final TransactionTemplate tx;
    private final AtomicBoolean busy = new AtomicBoolean();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    QuoteExtractions(
            Quotes quotes,
            QuoteSupport support,
            QuoteConverter converter,
            // 추출기가 없으면 작업이 모두 실패로 끝나므로 뜰 때 알 수 있게 한다
            QuoteExtractor extractor,
            Documents documents,
            JdbcClient jdbc,
            PlatformTransactionManager transactions) {
        this.quotes = quotes;
        this.support = support;
        this.converter = converter;
        this.documents = documents;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactions);
    }

    private record Task(
            UUID taskRunId,
            UUID lineId,
            UUID quoteId,
            UUID rawDocId,
            String traceId,
            int attemptCount) {}

    /** 원문을 읽는 동안 서버가 요청을 받기 시작하는 것을 늦추지 않게 따로 돌린다. */
    @EventListener(ApplicationReadyEvent.class)
    void enqueueUnreadMails() {
        executor.execute(() -> {
            try {
                quotes.enqueueUnreadMails();
            } catch (RuntimeException e) {
                log.error("읽지 않은 본문 견적 등록 실패 error={}", e.getClass().getSimpleName());
            }
        });
    }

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
            try {
                String refused = run(task);
                if (refused == null) {
                    end(task, "DONE", null);
                } else {
                    fail(task, refused);
                }
            } catch (QuoteConverter.UnreadablePdf e) {
                fail(task, new Failure("UNREADABLE_PDF", e.notice));
            } catch (ApiException e) {
                if (e.code() == ErrorCode.LINE_CLOSED) {
                    end(task, "FAILED", new Failure(e.code().name(), null)); // 끝난 품목행의 견적은 그대로 둔다
                } else {
                    fail(task, e.code().name());
                }
            } catch (RuntimeException e) {
                String reason = QuoteCallException.reasonOf(e);
                if (!QuoteCallException.isRetryable(e) || task.attemptCount() >= MAX_ATTEMPTS) {
                    fail(task, reason);
                    return true;
                }
                endUnread(task, "PENDING", null);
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
                            SELECT task_run_id FROM venfit.task_run
                            WHERE tenant_id = ? AND task = 'QUOTE_EXTRACT'
                              AND (status = 'PENDING' AND (attempt_count = 0 OR updated_at < now() - interval '5 minutes')
                                   OR status = 'RUNNING' AND updated_at < now() - interval '15 minutes')
                            ORDER BY updated_at, task_run_id LIMIT 1 FOR UPDATE SKIP LOCKED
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
                                FROM venfit.quote WHERE quote_id = ? AND tenant_id = ? AND raw_doc_id IS NOT DISTINCT FROM ?\
                                """)
                        .params(task.quoteId(), support.tenantId(), task.rawDocId())
                        .query(Target.class)
                        .optional()
                        .orElse(null);
        if (target == null) {
            return "SOURCE_CHANGED";
        }
        if (!target.waiting()) {
            return null; // 같은 PDF를 앞 작업이나 앞 시도가 이미 읽었다
        }
        support.requireNotClosed(task.lineId());
        if (task.attemptCount() > MAX_ATTEMPTS) {
            return "ATTEMPTS_EXHAUSTED"; // 마지막 시도 중 프로세스가 끝나 결과를 남기지 못했다
        }
        if (task.rawDocId() != null && target.mdRawDocId() == null) {
            String markdown = converter.convert(documents.content(task.rawDocId())).orElse(null);
            if (markdown == null || markdown.isBlank()) {
                return "UNREADABLE_PDF";
            }
            if (!tx.execute(status -> saveMarkdown(task, markdown))) {
                return "SOURCE_CHANGED";
            }
        }
        quotes.extract(
                task.quoteId(),
                new Quotes.ExtractRequest(null, null, task.rawDocId()),
                task.lineId(),
                task.taskRunId(),
                task.traceId(),
                false);
        return null;
    }

    /** 쓰이지 않을 변환본이 남지 않게, 아직 이 시도의 작업이고 PDF도 그대로인지 잠그고 확인한 뒤 저장한다. */
    private boolean saveMarkdown(Task task, String markdown) {
        boolean current =
                jdbc.sql(
                                        "SELECT 1 FROM venfit.task_run WHERE task_run_id = ? AND status = 'RUNNING' AND attempt_count = ? FOR UPDATE")
                                .params(task.taskRunId(), task.attemptCount())
                                .query(Integer.class)
                                .optional()
                                .isPresent()
                        && jdbc.sql(
                                        """
                                        SELECT 1 FROM venfit.quote WHERE quote_id = ? AND tenant_id = ? AND raw_doc_id = ?
                                            AND status IN ('REVIEWING', 'EXTRACT_FAILED') FOR UPDATE\
                                        """)
                                .params(task.quoteId(), support.tenantId(), task.rawDocId())
                                .query(Integer.class)
                                .optional()
                                .isPresent();
        if (current) {
            jdbc.sql(
                            "UPDATE venfit.quote SET md_raw_doc_id = ?, convert_status = 'CONVERTED', updated_at = clock_timestamp() WHERE quote_id = ?")
                    .params(documents.addMarkdown(task.rawDocId(), markdown), task.quoteId())
                    .update();
        }
        return current;
    }

    private void fail(Task task, String reason) {
        fail(task, new Failure(reason, null));
    }

    private record Failure(String reason, String message) {}

    private void fail(Task task, Failure failure) {
        endUnread(task, "FAILED", failure);
        log.warn(
                "견적 추출 작업 실패로 종료 task_run_id={} attempt={} reason={}",
                task.taskRunId(),
                task.attemptCount(),
                failure.reason());
    }

    /**
     * 담당자가 PDF를 다시 고를 수 있게 견적도 추출 실패로 바꾼다. 다른 파드가 작업을 다시 가져갔거나 그사이 PDF를 바꿨으면 건드리지 않는다. 변환만 못 했고 다시
     * 시도할 견적은 그대로 둔다.
     */
    private void endUnread(Task task, String status, Failure failure) {
        tx.executeWithoutResult(ignored -> {
            if (end(task, status, failure)) {
                int updated =
                        jdbc.sql(
                                        """
                                        UPDATE venfit.quote SET status = 'EXTRACT_FAILED', convert_status = CASE WHEN raw_doc_id IS NOT NULL AND md_raw_doc_id IS NULL THEN 'FAILED' ELSE convert_status END,
                                            updated_at = clock_timestamp()
                                        WHERE quote_id = ? AND tenant_id = ? AND raw_doc_id IS NOT DISTINCT FROM ? AND status IN ('REVIEWING', 'EXTRACT_FAILED')
                                          AND (md_raw_doc_id IS NOT NULL OR ? = 'FAILED')\
                                        """)
                                .params(task.quoteId(), support.tenantId(), task.rawDocId(), status)
                                .update();
                if (updated == 1) {
                    support.notifyValidation(task.quoteId(), support.tenantId());
                }
            }
        });
    }

    /** 다른 파드가 다시 가져간 작업이면 바꾸지 않고 false. */
    private boolean end(Task task, String status, Failure failure) {
        return jdbc.sql(
                                """
                                UPDATE venfit.task_run SET status = :status, updated_at = now(),
                                    ended_at = CASE WHEN :status <> 'PENDING' THEN now() END,
                                    result = CASE WHEN :status = 'FAILED' THEN jsonb_strip_nulls(jsonb_build_object('reason', :reason::text, 'message', :message::text)) ELSE result END
                                WHERE task_run_id = :id AND status = 'RUNNING' AND attempt_count = :attempt\
                                """)
                        .param("status", status)
                        .param("reason", failure == null ? null : failure.reason())
                        .param("message", failure == null ? null : failure.message())
                        .param("id", task.taskRunId())
                        .param("attempt", task.attemptCount())
                        .update()
                == 1;
    }
}
