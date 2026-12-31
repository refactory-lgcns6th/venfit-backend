package com.venfit.backend.purchase;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.Tasks;
import com.venfit.backend.common.Tasks.TaskCommand;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;
import tools.jackson.databind.json.JsonMapper;

/** 구매요청 등록 이벤트의 발행, 수신, 품목행별 추천 등록. 추천은 agentclient의 AgentTasks가 시작한다. */
class PrRegisteredWorkflow {

    private static final Logger log = LoggerFactory.getLogger(PrRegisteredWorkflow.class);

    /** 업체마다 같은 참고 조건(U-040). 여러 자료를 함께 보므로 항목 코드가 없다. */
    private static final String BASE_CRITERIA =
            """
            [{"key": "CAPABILITY", "area": "CAPABILITY", "source": "BASE", "text": "기술·공급 역량", "importance": "REFERENCE"},
             {"key": "STABILITY", "area": "STABILITY", "source": "BASE", "text": "기업 안정성", "importance": "REFERENCE"},
             {"key": "TRADE_FIT", "area": "TRADE_FIT", "source": "BASE", "text": "거래 적합성", "importance": "REFERENCE"}]
            """;

    private final Access access;
    private final JdbcClient jdbc;
    private final Tasks tasks;
    private final TransactionTemplate tx;
    private final JsonMapper json;
    private final SqsClient sqs;
    private final String queueUrl;
    private final String erpSystem;

    PrRegisteredWorkflow(
            Access access,
            JdbcClient jdbc,
            Tasks tasks,
            PlatformTransactionManager transactions,
            JsonMapper json,
            SqsClient sqs,
            String queueUrl,
            String erpSystem) {
        this.access = access;
        this.jdbc = jdbc;
        this.tasks = tasks;
        this.tx = new TransactionTemplate(transactions);
        this.json = json;
        this.sqs = sqs;
        this.queueUrl = queueUrl;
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

    private record Request(boolean deleted) {}

    private record Line(UUID id, String erpLineRef, boolean closed) {}

    private record Evaluation(UUID id, String key, String status) {}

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
                                SELECT deleted_at IS NOT NULL AS deleted
                                FROM venfit.purchase_request WHERE tenant_id = ? AND purchase_request_id = ? AND erp_pr_no = ?
                                  AND status IN ('REGISTERED', 'DELETED') FOR UPDATE
                                """)
                        .params(tenant, payload.purchaseRequestId(), payload.erpPrNo())
                        .query(Request.class)
                        .optional()
                        .orElseThrow();
        // 등록 전 초안에서 지운 행은 ERP에 보낸 적이 없어 이벤트에도 없다
        List<Line> lines =
                jdbc.sql(
                                """
                                SELECT purchase_request_line_id AS id, erp_line_ref, closed_at IS NOT NULL AS closed
                                FROM venfit.purchase_request_line WHERE tenant_id = ? AND purchase_request_id = ?
                                  AND (closed_at IS NULL OR erp_line_ref IS NOT NULL) ORDER BY line_no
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
                prepareLine(tenant, line, event);
            }
        }
        openBuyerConversations(jdbc, tenant, payload.purchaseRequestId());
    }

    /** 담당 구매자의 품목별 대화와 신규 구매요청 알림 중 빠진 것만 만든다. 구매요청 행을 잠근 트랜잭션에서 부른다. */
    static void openBuyerConversations(JdbcClient jdbc, UUID tenant, UUID purchaseRequestId) {
        jdbc.sql(
                        """
                        INSERT INTO venfit.conversation (tenant_id, emp_no, channel, purchase_request_line_id, session_key, status)
                        SELECT p.tenant_id, p.buyer_emp_no, 'BUYER', l.purchase_request_line_id, p.erp_pr_no || '-' || l.erp_line_ref, 'OPEN'
                        FROM venfit.purchase_request p JOIN venfit.purchase_request_line l
                          ON l.tenant_id = p.tenant_id AND l.purchase_request_id = p.purchase_request_id
                        WHERE p.tenant_id = ? AND p.purchase_request_id = ? AND p.buyer_emp_no IS NOT NULL AND p.deleted_at IS NULL
                          AND l.closed_at IS NULL AND l.erp_line_ref IS NOT NULL
                        ORDER BY l.line_no ON CONFLICT DO NOTHING
                        """)
                .params(tenant, purchaseRequestId)
                .update();
        // 등록 이벤트를 다시 받거나 담당 구매자를 나중에 채워도 한 건이 되도록 사건 번호를 구매요청으로 만든다.
        jdbc.sql(
                        """
                        INSERT INTO venfit.notification (tenant_id, recipient_emp_no, kind, purchase_request_id, target_ref, message, status, event_id)
                        SELECT p.tenant_id, p.buyer_emp_no, 'NEW_PR', p.purchase_request_id,
                            jsonb_build_object('purchaseRequestLineIds', jsonb_agg(l.purchase_request_line_id ORDER BY l.line_no)),
                            '새 구매요청이 등록됐습니다.', 'PENDING', 'NEW_PR/' || p.purchase_request_id
                        FROM venfit.purchase_request p JOIN venfit.purchase_request_line l
                          ON l.tenant_id = p.tenant_id AND l.purchase_request_id = p.purchase_request_id
                        WHERE p.tenant_id = ? AND p.purchase_request_id = ? AND p.buyer_emp_no IS NOT NULL AND p.deleted_at IS NULL
                          AND l.closed_at IS NULL
                        GROUP BY p.purchase_request_id ON CONFLICT DO NOTHING
                        """)
                .params(tenant, purchaseRequestId)
                .update();
    }

    private void prepareLine(UUID tenant, Line line, Event event) {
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
                                                SELECT l.tenant_id, l.purchase_request_line_id, 'PR_REGISTERED', ?, 'CANDIDATE_LOOKUP',
                                                    COALESCE((SELECT jsonb_agg(jsonb_build_object('key', 'SPEC_' || n, 'area', 'ITEM_FIT', 'source', 'PR_EXTRA',
                                                            'meta_code', 'product_spec', 'importance', 'REQUIRED', 'value', spec) ORDER BY n)
                                                        FROM jsonb_array_elements(CASE WHEN jsonb_typeof(l.specs -> 'specList') = 'array' THEN l.specs -> 'specList'
                                                            WHEN jsonb_typeof(l.specs) = 'array' THEN l.specs ELSE '[]' END) WITH ORDINALITY AS s (spec, n)), '[]') || ?::jsonb
                                                FROM venfit.purchase_request_line l WHERE l.tenant_id = ? AND l.purchase_request_line_id = ?
                                                RETURNING eval_run_id AS id, request_key AS key, status
                                                """)
                                        .params(
                                                event.eventId().toString(),
                                                BASE_CRITERIA,
                                                tenant,
                                                line.id())
                                        .query(Evaluation.class)
                                        .single());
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
}
