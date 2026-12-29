package com.venfit.backend.agentclient;

import com.venfit.backend.common.Access;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.HttpClientErrorException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** 등록된 작업(task_run)을 R-02로 에이전트에 넘긴다. 끝났다는 알림은 RunFinishes가 받는다. */
class AgentTasks {

    private static final Logger log = LoggerFactory.getLogger(AgentTasks.class);

    private static final int MAX_START_ATTEMPTS = 5;

    // 401은 토큰 교체 중일 수 있어 다시 시도한다.
    private static final Set<Integer> PERMANENT_ERRORS = Set.of(400, 403, 404, 409, 422);

    /** R-02의 작업과 input 항목. payload에 더 있는 값은 보내지 않는다. */
    private static final Map<String, Set<String>> INPUTS =
            Map.of(
                    "VENDOR_RECOMMEND", Set.of("evalRunId"),
                    "RFQ_DRAFT", Set.of("rfqId", "rfqVendorIds"),
                    "REMINDER_DRAFT", Set.of("rfqVendorIds"),
                    "REINQUIRY_DRAFT", Set.of("draftId", "rfqVendorId", "missingFields"),
                    "NOTICE_DRAFT", Set.of("draftIds", "rfqVendorIds", "reason"),
                    "QUOTE_COMPARE", Set.of("quoteId"),
                    "NEGO_TARGET", Set.of("rfqVendorIds", "quoteComparisonId"),
                    "NEGOTIATION_DRAFT", Set.of("draftId", "draftVersionId"),
                    "LEGAL_REVIEW", Set.of("draftId", "versionNo", "payloadHash"));

    private final Access access;
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final JsonMapper json;
    private final AgentRuns agent;
    private final List<String> tasks;

    AgentTasks(
            Access access,
            JdbcClient jdbc,
            PlatformTransactionManager transactions,
            JsonMapper json,
            AgentRuns agent) {
        this(access, jdbc, transactions, json, agent, "");
    }

    AgentTasks(
            Access access,
            JdbcClient jdbc,
            PlatformTransactionManager transactions,
            JsonMapper json,
            AgentRuns agent,
            String runTasks) {
        this.access = access;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactions);
        this.json = json;
        this.agent = agent;
        this.tasks = allowedTasks(runTasks);
    }

    private static List<String> allowedTasks(String configured) {
        if (configured == null || configured.isBlank()) {
            return List.copyOf(INPUTS.keySet());
        }
        List<String> selected =
                Arrays.stream(configured.split(","))
                        .map(String::trim)
                        .filter(task -> !task.isEmpty())
                        .distinct()
                        .toList();
        if (selected.isEmpty()) {
            return List.copyOf(INPUTS.keySet());
        }
        List<String> unknown = selected.stream().filter(task -> !INPUTS.containsKey(task)).toList();
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException(
                    "AGENT_RUN_TASKS에 알 수 없는 작업이 있습니다: " + String.join(", ", unknown));
        }
        return selected;
    }

    private record Start(
            UUID taskRunId,
            String task,
            UUID purchaseRequestId,
            UUID purchaseRequestLineId,
            String payload,
            String traceId,
            int attemptCount) {}

    @Scheduled(fixedDelay = 1000)
    void startNext() {
        tx.execute(status -> next())
                .ifPresent(start -> {
                    try (var ignored = MDC.putCloseable("trace_id", start.traceId())) {
                        start(start);
                    }
                });
    }

    private Optional<Start> next() {
        return jdbc.sql(
                        """
                        WITH next AS (
                            SELECT t.task_run_id, p.purchase_request_id FROM venfit.task_run t
                            JOIN venfit.purchase_request_line l USING (tenant_id, purchase_request_line_id)
                            JOIN venfit.purchase_request p ON p.tenant_id = t.tenant_id AND p.purchase_request_id = l.purchase_request_id
                            WHERE t.tenant_id = :tenant AND t.task IN (:tasks)
                              -- 통지 메일은 삭제된 뒤에 쓴다. 삭제된 품목행은 보류를 풀 수 없어 보류도 보지 않는다
                              AND (t.task = 'NOTICE_DRAFT' OR (l.closed_at IS NULL AND p.deleted_at IS NULL
                              AND NOT EXISTS ( -- 보류 기준은 RfqLines.get과 같다
                                  SELECT 1 FROM venfit.work_record h
                                  WHERE h.kind = 'HOLD' AND h.purchase_request_id = p.purchase_request_id
                                    AND (h.purchase_request_line_id = l.purchase_request_line_id OR h.purchase_request_line_id IS NULL)
                                    AND NOT EXISTS (SELECT 1 FROM venfit.work_record r WHERE r.kind = 'RESUME' AND r.purchase_request_id = h.purchase_request_id
                                        AND r.purchase_request_line_id IS NOT DISTINCT FROM h.purchase_request_line_id AND r.work_record_id > h.work_record_id))))
                              AND (t.status = 'PENDING' OR (t.status = 'RUNNING' AND t.started_at IS NULL
                                   AND t.updated_at < now() - interval '5 minutes'))
                            ORDER BY t.updated_at, t.task_run_id LIMIT 1 FOR UPDATE OF t SKIP LOCKED
                        )
                        UPDATE venfit.task_run t SET status = 'RUNNING', updated_at = now(), attempt_count = attempt_count + 1,
                            trace_id = COALESCE(t.trace_id, replace(gen_random_uuid()::text, '-', ''))
                        FROM next WHERE t.task_run_id = next.task_run_id
                        RETURNING t.task_run_id, t.task, next.purchase_request_id, t.purchase_request_line_id, t.payload::text AS payload, t.trace_id, t.attempt_count
                        """)
                .param("tenant", access.tenantId())
                .param("tasks", tasks)
                .query(Start.class)
                .optional();
    }

    private void start(Start start) {
        if (start.attemptCount() > MAX_START_ATTEMPTS) {
            // 마지막 시도 중 프로세스가 끝나 결과를 남기지 못한 실행이다.
            fail(start, "ATTEMPTS_EXHAUSTED");
            return;
        }
        var names = INPUTS.get(start.task());
        if (!(json.readTree(start.payload() == null ? "{}" : start.payload())
                        instanceof ObjectNode input)
                || names.stream().anyMatch(name -> !input.hasNonNull(name))) {
            fail(start, "INPUT_MISSING");
            return;
        }
        try {
            agent.start(
                    start.taskRunId(),
                    start.task(),
                    start.purchaseRequestId(),
                    start.purchaseRequestLineId(),
                    input.retain(names),
                    start.traceId());
            // 답이 오기 전에 T-34로 끝났으면 그대로 둔다
            jdbc.sql(
                            """
                            UPDATE venfit.task_run SET started_at = COALESCE(started_at, now()), updated_at = now()
                            WHERE tenant_id = ? AND task_run_id = ? AND status = 'RUNNING'
                            """)
                    .params(access.tenantId(), start.taskRunId())
                    .update();
        } catch (RuntimeException e) {
            String reason = e.getClass().getSimpleName();
            if (start.attemptCount() >= MAX_START_ATTEMPTS
                    || e instanceof HttpClientErrorException http
                            && PERMANENT_ERRORS.contains(http.getStatusCode().value())) {
                fail(start, reason);
                return;
            }
            // R-02 응답이 유실돼도 다음 호출은 같은 taskRunId를 쓴다.
            log.warn(
                    "에이전트 작업 시작 확인 실패 task={} task_run_id={} attempt={} reason={}",
                    start.task(),
                    start.taskRunId(),
                    start.attemptCount(),
                    reason);
        }
    }

    private void fail(Start start, String reason) {
        tx.executeWithoutResult(status -> {
            int failed =
                    jdbc.sql(
                                    """
                                    UPDATE venfit.task_run SET status = 'FAILED', result = jsonb_build_object('reason', ?::text), ended_at = now(), updated_at = now()
                                    WHERE tenant_id = ? AND task_run_id = ? AND status = 'RUNNING' AND started_at IS NULL
                                    """)
                            .params(reason, access.tenantId(), start.taskRunId())
                            .update();
            if (failed == 1) {
                RunFinishes.cleanUp(jdbc, start.taskRunId());
            }
        });
        log.error(
                "에이전트 작업 시작 실패로 종료 task={} task_run_id={} attempt={} reason={}",
                start.task(),
                start.taskRunId(),
                start.attemptCount(),
                reason);
    }
}
