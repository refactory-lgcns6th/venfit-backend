package com.venfit.backend.purchase;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.venfit.backend.agentclient.AgentRuns;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.Tasks;
import com.venfit.backend.common.Tasks.TaskCommand;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.HttpClientErrorException;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;
import tools.jackson.databind.json.JsonMapper;

/** 구매요청 등록 이벤트의 발행, 수신, 품목행별 추천 시작. */
class PrRegisteredWorkflow {

    private static final Logger log = LoggerFactory.getLogger(PrRegisteredWorkflow.class);
    private static final int MAX_START_ATTEMPTS = 5;
    // 401은 토큰 교체 중일 수 있어 다시 시도한다.
    private static final Set<Integer> PERMANENT_ERRORS = Set.of(400, 403, 404, 409, 422);

    private final Access access;
    private final JdbcClient jdbc;
    private final Tasks tasks;
    private final TransactionTemplate tx;
    private final JsonMapper json;
    private final SqsClient sqs;
    private final String queueUrl;
    private final AgentRuns agent;
    private final String erpSystem;

    PrRegisteredWorkflow(
            Access access,
            JdbcClient jdbc,
            Tasks tasks,
            PlatformTransactionManager transactions,
            JsonMapper json,
            SqsClient sqs,
            String queueUrl,
            AgentRuns agent,
            String erpSystem) {
        this.access = access;
        this.jdbc = jdbc;
        this.tasks = tasks;
        this.tx = new TransactionTemplate(transactions);
        this.json = json;
        this.sqs = sqs;
        this.queueUrl = queueUrl;
        this.agent = agent;
        this.erpSystem = erpSystem;
    }

    private record Outbox(UUID taskRunId, String payload) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Event(UUID eventId, Payload payload) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Payload(
            UUID purchaseRequestId,
            String erpPrNo,
            String erpSystem,
            List<UUID> purchaseRequestLineIds) {}

    private record Request(String buyerEmpNo, boolean deleted) {}

    private record Line(UUID id, String erpLineRef, boolean closed) {}

    private record Evaluation(UUID id, String key, String status) {}

    private record Start(
            UUID taskRunId, UUID purchaseRequestLineId, UUID evalRunId, int attemptCount) {}

    @Scheduled(fixedDelay = 1000)
    void publish() {
        tx.executeWithoutResult(status ->
                jdbc.sql(
                                """
                                SELECT task_run_id, payload::text FROM venfit.task_run
                                WHERE tenant_id = ? AND start_kind = 'OUTBOX' AND task = 'PUBLISH' AND status = 'PENDING'
                                  AND payload ->> 'type' = 'pr.registered'
                                ORDER BY updated_at, task_run_id LIMIT 1 FOR UPDATE SKIP LOCKED
                                """)
                        .param(access.tenantId())
                        .query(Outbox.class)
                        .optional()
                        .ifPresent(outbox -> {
                            try {
                                sqs.sendMessage(
                                        SendMessageRequest.builder()
                                                .queueUrl(queueUrl)
                                                .messageBody(outbox.payload())
                                                .build());
                            } catch (RuntimeException e) {
                                log.warn(
                                        "구매요청 등록 이벤트 발행 실패 task_run_id={} reason={}",
                                        outbox.taskRunId(),
                                        e.getClass().getSimpleName());
                                published(outbox.taskRunId(), "PENDING");
                                return;
                            }
                            published(outbox.taskRunId(), "DONE");
                        }));
    }

    private void published(UUID id, String state) {
        jdbc.sql(
                        """
                        UPDATE venfit.task_run SET status = ?, ended_at = CASE WHEN ? = 'DONE' THEN now() ELSE NULL END,
                            attempt_count = attempt_count + 1, updated_at = now()
                        WHERE tenant_id = ? AND task_run_id = ?
                        """)
                .params(state, state, access.tenantId(), id)
                .update();
    }

    @Scheduled(fixedDelay = 1000)
    void consume() {
        List<Message> messages;
        try {
            messages =
                    sqs.receiveMessage(
                                    ReceiveMessageRequest.builder()
                                            .queueUrl(queueUrl)
                                            .waitTimeSeconds(1)
                                            .visibilityTimeout(300)
                                            .maxNumberOfMessages(1)
                                            .build())
                            .messages();
        } catch (RuntimeException e) {
            log.warn("구매요청 등록 이벤트 수신 실패 reason={}", e.getClass().getSimpleName());
            return;
        }
        for (var message : messages) {
            try {
                var body = json.readTree(message.body());
                if (!"pr.registered".equals(body.path("type").asString())) {
                    // 처리기가 없는 이벤트는 삭제하지 않아 공유 큐의 재전달 정책을 따른다.
                    continue;
                }
                Event event = json.treeToValue(body, Event.class);
                tx.executeWithoutResult(status -> accept(event));
                sqs.deleteMessage(request ->
                        request.queueUrl(queueUrl).receiptHandle(message.receiptHandle()));
            } catch (RuntimeException e) {
                log.warn(
                        "구매요청 등록 이벤트 처리 실패 message_id={} reason={}",
                        message.messageId(),
                        e.getClass().getSimpleName());
            }
        }
    }

    private void accept(Event event) {
        Payload payload = event.payload();
        if (event.eventId() == null
                || payload == null
                || payload.purchaseRequestId() == null
                || payload.erpPrNo() == null
                || !erpSystem.equals(payload.erpSystem())
                || payload.purchaseRequestLineIds() == null
                || payload.purchaseRequestLineIds().isEmpty()) {
            throw new IllegalArgumentException("구매요청 등록 이벤트의 필수 항목이 없습니다.");
        }
        UUID tenant = access.tenantId();
        Request request =
                jdbc.sql(
                                """
                                SELECT buyer_emp_no, deleted_at IS NOT NULL AS deleted
                                FROM venfit.purchase_request WHERE tenant_id = ? AND purchase_request_id = ? AND erp_pr_no = ?
                                  AND status IN ('REGISTERED', 'DELETED') FOR UPDATE
                                """)
                        .params(tenant, payload.purchaseRequestId(), payload.erpPrNo())
                        .query(Request.class)
                        .optional()
                        .orElseThrow();
        List<Line> lines =
                jdbc.sql(
                                """
                                SELECT purchase_request_line_id AS id, erp_line_ref, closed_at IS NOT NULL AS closed
                                FROM venfit.purchase_request_line WHERE tenant_id = ? AND purchase_request_id = ? ORDER BY line_no
                                """)
                        .params(tenant, payload.purchaseRequestId())
                        .query(Line.class)
                        .list();
        if (lines.size() != payload.purchaseRequestLineIds().size()
                || !new HashSet<>(lines.stream().map(Line::id).toList())
                        .equals(new HashSet<>(payload.purchaseRequestLineIds()))) {
            throw new IllegalArgumentException("이벤트의 품목행이 등록된 구매요청과 일치하지 않습니다.");
        }
        if (request.deleted()) {
            return;
        }
        for (Line line : lines) {
            if (!line.closed()) {
                prepareLine(tenant, request, line, event);
            }
        }
    }

    private void prepareLine(UUID tenant, Request request, Line line, Event event) {
        if (line.erpLineRef() == null) {
            throw new IllegalArgumentException("ERP 원본 품목행 참조가 없습니다.");
        }
        Evaluation evaluation =
                jdbc.sql(
                                """
                                SELECT eval_run_id AS id, request_key AS key, status FROM venfit.eval_run
                                WHERE tenant_id = ? AND purchase_request_line_id = ? AND trigger = 'PR_REGISTERED'
                                ORDER BY created_at, eval_run_id LIMIT 1
                                """)
                        .params(tenant, line.id())
                        .query(Evaluation.class)
                        .optional()
                        .orElseGet(() ->
                                jdbc.sql(
                                                """
                                                INSERT INTO venfit.eval_run (tenant_id, purchase_request_line_id, trigger, request_key, status, criteria)
                                                VALUES (?, ?, 'PR_REGISTERED', ?, 'CANDIDATE_LOOKUP', '[]'::jsonb)
                                                RETURNING eval_run_id AS id, request_key AS key, status
                                                """)
                                        .params(tenant, line.id(), event.eventId().toString())
                                        .query(Evaluation.class)
                                        .single());
        if (request.buyerEmpNo() != null) {
            jdbc.sql(
                            """
                            INSERT INTO venfit.conversation (tenant_id, emp_no, channel, purchase_request_line_id, session_key, status)
                            VALUES (?, ?, 'BUYER', ?, ?, 'OPEN') ON CONFLICT DO NOTHING
                            """)
                    .params(
                            tenant,
                            request.buyerEmpNo(),
                            line.id(),
                            event.payload().erpPrNo() + "-" + line.erpLineRef())
                    .update();
        }
        // task_run의 고유 키는 event_id와 task라서 행별 실행은 원 사건과 품목행을 함께 쓴다.
        String lineEvent = evaluation.key() + "/" + line.id();
        if (!List.of("DONE", "FAILED", "STOPPED").contains(evaluation.status())) {
            tasks.enqueue(
                    new TaskCommand(
                            "ERP_EVENT",
                            lineEvent,
                            "VENDOR_RECOMMEND",
                            line.id(),
                            "SYSTEM",
                            Map.of("evalRunId", evaluation.id())));
        }
    }

    @Scheduled(fixedDelay = 1000)
    void startRecommendations() {
        var next =
                tx.execute(status ->
                        jdbc.sql(
                                        """
                                        WITH next AS (
                                            SELECT t.task_run_id FROM venfit.task_run t
                                            JOIN venfit.purchase_request_line l USING (tenant_id, purchase_request_line_id)
                                            JOIN venfit.purchase_request p ON p.tenant_id = t.tenant_id AND p.purchase_request_id = t.purchase_request_id
                                            WHERE t.tenant_id = ? AND t.start_kind = 'ERP_EVENT' AND t.task = 'VENDOR_RECOMMEND'
                                              AND l.closed_at IS NULL AND p.deleted_at IS NULL
                                              AND NOT EXISTS ( -- 보류 기준은 RfqLines.get과 같다
                                                  SELECT 1 FROM venfit.work_record h
                                                  WHERE h.kind = 'HOLD' AND h.purchase_request_id = p.purchase_request_id
                                                    AND (h.purchase_request_line_id = l.purchase_request_line_id OR h.purchase_request_line_id IS NULL)
                                                    AND NOT EXISTS (SELECT 1 FROM venfit.work_record r WHERE r.kind = 'RESUME' AND r.purchase_request_id = h.purchase_request_id
                                                        AND r.purchase_request_line_id IS NOT DISTINCT FROM h.purchase_request_line_id AND r.work_record_id > h.work_record_id))
                                              AND (t.status = 'PENDING' OR (t.status = 'RUNNING' AND t.started_at IS NULL
                                                   AND t.updated_at < now() - interval '5 minutes'))
                                            ORDER BY t.updated_at, t.task_run_id LIMIT 1 FOR UPDATE OF t SKIP LOCKED
                                        )
                                        UPDATE venfit.task_run t SET status = 'RUNNING', updated_at = now(), attempt_count = attempt_count + 1
                                        FROM next WHERE t.task_run_id = next.task_run_id
                                        RETURNING t.task_run_id, t.purchase_request_line_id, (t.payload ->> 'evalRunId')::uuid AS eval_run_id, t.attempt_count
                                        """)
                                .param(access.tenantId())
                                .query(Start.class)
                                .optional());
        next.ifPresent(start -> {
            if (start.attemptCount() > MAX_START_ATTEMPTS) {
                // 마지막 시도 중 프로세스가 끝나 결과를 남기지 못한 실행이다.
                failStart(start, "ATTEMPTS_EXHAUSTED");
                return;
            }
            try {
                agent.recommend(
                        start.taskRunId(), start.purchaseRequestLineId(), start.evalRunId());
                jdbc.sql(
                                """
                                UPDATE venfit.task_run SET started_at = COALESCE(started_at, now()), updated_at = now()
                                WHERE tenant_id = ? AND task_run_id = ?
                                """)
                        .params(access.tenantId(), start.taskRunId())
                        .update();
            } catch (RuntimeException e) {
                String reason = e.getClass().getSimpleName();
                if (start.attemptCount() >= MAX_START_ATTEMPTS
                        || e instanceof HttpClientErrorException http
                                && PERMANENT_ERRORS.contains(http.getStatusCode().value())) {
                    failStart(start, reason);
                    return;
                }
                // R-02 응답이 유실돼도 다음 호출은 같은 taskRunId를 쓴다.
                log.warn(
                        "업체 추천 시작 확인 실패 task_run_id={} attempt={} reason={}",
                        start.taskRunId(),
                        start.attemptCount(),
                        reason);
            }
        });
    }

    private void failStart(Start start, String reason) {
        jdbc.sql(
                        """
                        WITH failed AS (
                            UPDATE venfit.task_run SET status = 'FAILED', ended_at = now(), updated_at = now()
                            WHERE tenant_id = ? AND task_run_id = ? AND status = 'RUNNING' AND started_at IS NULL
                            RETURNING tenant_id
                        )
                        UPDATE venfit.eval_run e SET status = 'FAILED', completed_at = now(), updated_at = now()
                        FROM failed WHERE e.tenant_id = failed.tenant_id AND e.eval_run_id = ?
                          AND e.status NOT IN ('DONE', 'FAILED', 'STOPPED')
                        """)
                .params(access.tenantId(), start.taskRunId(), start.evalRunId())
                .update();
        log.error(
                "업체 추천 시작 실패로 종료 task_run_id={} attempt={} reason={}",
                start.taskRunId(),
                start.attemptCount(),
                reason);
    }
}
