package com.venfit.backend.agentclient;

import static java.util.Map.entry;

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
import org.springframework.web.client.ResourceAccessException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** 등록된 작업(task_run)을 R-02로 에이전트에 넘긴다. 끝났다는 알림은 RunFinishes가 받는다. */
class AgentTasks {

    private static final Logger log = LoggerFactory.getLogger(AgentTasks.class);

    private static final int MAX_START_ATTEMPTS = 5;

    // 401은 토큰 교체 중일 수 있어 다시 시도한다.
    private static final Set<Integer> PERMANENT_ERRORS = Set.of(400, 403, 404, 409, 422);

    /** R-02의 작업과 input 항목. payload에 더 있는 값은 보내지 않는다. itemName은 보낼 때 품목행에서 읽는다. */
    private static final Map<String, Set<String>> INPUTS =
            Map.ofEntries(
                    entry("EVIDENCE_COLLECT", Set.of("evalRunId", "targets")),
                    entry("VENDOR_RECOMMEND", Set.of("evalRunId", "itemName")),
                    entry("RECOMMEND_RERUN", Set.of("evalRunId", "itemName")),
                    entry("RECOMMEND_MORE", Set.of("evalRunId", "shownRound", "itemName")),
                    entry("RFQ_DRAFT", Set.of("rfqId", "rfqVendorIds")),
                    entry("REMINDER_DRAFT", Set.of("rfqVendorIds")),
                    entry("REINQUIRY_DRAFT", Set.of("draftId", "rfqVendorId", "missingFields")),
                    entry("NOTICE_DRAFT", Set.of("draftIds", "rfqVendorIds", "reason")),
                    entry("QUOTE_COMPARE", Set.of("quoteId")),
                    entry("NEGO_TARGET", Set.of("rfqVendorIds", "quoteComparisonId")),
                    entry("NEGOTIATION_DRAFT", Set.of("draftId", "draftVersionId")),
                    entry("LEGAL_REVIEW", Set.of("draftId", "versionNo", "payloadHash")),
                    entry("FINAL_REVIEW", Set.of("quoteComparisonId")));

    /** 보류로 멈추는 작업. 통지 메일은 끝난 품목행에 쓰므로 보류와 관계없다. */
    static final List<String> HOLDABLE =
            INPUTS.keySet().stream().filter(task -> !"NOTICE_DRAFT".equals(task)).toList();

    /** 품목행(l)이나 구매요청(p) 전체가 보류 중인지. 기준은 RfqLines.get과 같다. */
    static final String HELD =
            """
            EXISTS (SELECT 1 FROM venfit.work_record h
                    WHERE h.kind = 'HOLD' AND h.purchase_request_id = p.purchase_request_id
                      AND (h.purchase_request_line_id = l.purchase_request_line_id OR h.purchase_request_line_id IS NULL)
                      AND NOT EXISTS (SELECT 1 FROM venfit.work_record r WHERE r.kind = 'RESUME' AND r.purchase_request_id = h.purchase_request_id
                          AND r.purchase_request_line_id IS NOT DISTINCT FROM h.purchase_request_line_id AND r.work_record_id > h.work_record_id))\
            """;

    /** 보류 재개가 거절돼 새 실행으로 이어받은 기존 실행인지. */
    static final String RESTARTED =
            """
            EXISTS (SELECT 1 FROM venfit.task_run next
                    WHERE next.tenant_id = t.tenant_id
                      AND next.event_id = 'resume:' || t.task_run_id::text
                      AND next.task = t.task)\
            """;

    // 통지 메일은 삭제된 뒤에 쓴다. 삭제된 품목행은 보류를 풀 수 없어 보류도 보지 않는다
    private static final String NOT_HELD = " AND (t.task = 'NOTICE_DRAFT' OR NOT " + HELD + ")\n";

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
            // R-02의 자동 전달 대상이 아니다. 에이전트가 받을 수 있게 되면 AGENT_RUN_TASKS에 적어 넘긴다
            return INPUTS.keySet().stream().filter(task -> !"RECOMMEND_MORE".equals(task)).toList();
        }
        // 쉼표만 있는 설정이 "모든 작업"이 되지 않게 빈 이름도 모르는 이름으로 본다
        List<String> selected =
                Arrays.stream(configured.split(",", -1)).map(String::trim).distinct().toList();
        List<String> unknown = selected.stream().filter(task -> !INPUTS.containsKey(task)).toList();
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException("AGENT_RUN_TASKS에 알 수 없거나 빈 작업이 있습니다: " + unknown);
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
                        SELECT t.task_run_id FROM venfit.task_run t
                        JOIN venfit.purchase_request_line l USING (tenant_id, purchase_request_line_id)
                        JOIN venfit.purchase_request p ON p.tenant_id = t.tenant_id AND p.purchase_request_id = l.purchase_request_id
                        WHERE t.tenant_id = :tenant AND t.task IN (:tasks)
                          AND (t.task = 'NOTICE_DRAFT' OR (l.closed_at IS NULL AND p.deleted_at IS NULL))
                        """
                                + NOT_HELD
                                + """
                                  AND (t.status = 'PENDING' OR (t.status = 'RUNNING' AND t.started_at IS NULL
                                       AND t.updated_at < now() - interval '5 minutes'))
                                ORDER BY t.updated_at, t.task_run_id LIMIT 1 FOR UPDATE OF t SKIP LOCKED
                                """)
                .param("tenant", access.tenantId())
                .param("tasks", tasks)
                .query(UUID.class)
                .optional()
                .flatMap(this::claim);
    }

    /** 고르는 사이에 커밋된 보류는 앞 조회에 보이지 않으므로 잠근 뒤 다시 본다. */
    private Optional<Start> claim(UUID taskRunId) {
        return jdbc.sql(
                        """
                        UPDATE venfit.task_run t SET status = 'RUNNING', updated_at = now(), attempt_count = attempt_count + 1,
                            trace_id = COALESCE(t.trace_id, replace(gen_random_uuid()::text, '-', ''))
                        FROM venfit.purchase_request_line l JOIN venfit.purchase_request p USING (tenant_id, purchase_request_id)
                        WHERE t.task_run_id = :run AND l.tenant_id = t.tenant_id AND l.purchase_request_line_id = t.purchase_request_line_id
                        """
                                + NOT_HELD
                                + """
                                RETURNING t.task_run_id, t.task, p.purchase_request_id, t.purchase_request_line_id,
                                    (CASE WHEN t.task IN ('VENDOR_RECOMMEND', 'RECOMMEND_RERUN', 'RECOMMEND_MORE')
                                        THEN t.payload || jsonb_build_object('itemName', l.item_name)
                                        ELSE t.payload END)::text AS payload, t.trace_id, t.attempt_count
                                """)
                .param("run", taskRunId)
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
        boolean resume = input.path("resume").asBoolean(false);
        try {
            agent.start(
                    start.taskRunId(),
                    start.task(),
                    start.purchaseRequestId(),
                    start.purchaseRequestLineId(),
                    input.retain(names),
                    resume,
                    start.traceId());
            log.info("에이전트 작업 시작 task={} task_run_id={}", start.task(), start.taskRunId());
            // 답이 오기 전에 T-34로 끝났으면 그대로 둔다
            jdbc.sql(
                            """
                            UPDATE venfit.task_run SET started_at = COALESCE(started_at, now()), updated_at = now()
                            WHERE tenant_id = ? AND task_run_id = ? AND status = 'RUNNING'
                            """)
                    .params(access.tenantId(), start.taskRunId())
                    .update();
        } catch (RuntimeException e) {
            if (resume && isNotResumable(e)) {
                restart(start);
                return;
            }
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

    /** R-03. 멈춘 실행은 도구를 쓸 수 없으므로 알리지 못해도 다시 시도하지 않는다. */
    void stop(List<UUID> taskRunIds) {
        for (UUID taskRunId : taskRunIds) {
            try {
                agent.stop(taskRunId, "BUYER_HOLD");
                log.info("에이전트 작업 멈춤 task_run_id={}", taskRunId);
            } catch (RuntimeException e) {
                log.warn(
                        "에이전트 멈춤 알림 실패 task_run_id={} reason={}",
                        taskRunId,
                        e.getClass().getSimpleName());
                if (e instanceof ResourceAccessException) {
                    return; // 연결되지 않으면 나머지도 제한 시간까지 기다리게 된다
                }
            }
        }
    }

    private boolean isNotResumable(RuntimeException e) {
        if (!(e instanceof HttpClientErrorException http) || http.getStatusCode().value() != 409) {
            return false;
        }
        String body = http.getResponseBodyAsString();
        if (body.isBlank()) {
            return false;
        }
        try {
            var tree = json.readTree(body);
            return "NOT_RESUMABLE".equals(tree.path("error").path("code").asString(""))
                    || "NOT_RESUMABLE".equals(tree.path("code").asString(""));
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** 이어 갈 수 없는 실행은 보류 중단 상태로 남기고, 새 실행 ID로 처음부터 다시 시작하게 1건만 만든다. */
    private void restart(Start start) {
        UUID next =
                tx.execute(status -> {
                    // 보류(Holds)와 같은 순서로 먼저 잠근다. 새 실행을 넣을 때의 외래 키 잠금이 뒤에 오면 서로 기다린다
                    jdbc.sql(
                                    "SELECT 1 FROM venfit.purchase_request WHERE purchase_request_id = ? FOR KEY SHARE")
                            .param(start.purchaseRequestId())
                            .query(Integer.class)
                            .single();
                    jdbc.sql(
                                    "SELECT 1 FROM venfit.purchase_request_line WHERE purchase_request_line_id = ? FOR KEY SHARE")
                            .param(start.purchaseRequestLineId())
                            .query(Integer.class)
                            .single();
                    int stopped =
                            jdbc.sql(
                                            """
                                            UPDATE venfit.task_run
                                            SET status = 'STOPPED', stop_reason = 'BUYER_HOLD',
                                                payload = COALESCE(payload, '{}'::jsonb) - 'resume',
                                                ended_at = COALESCE(ended_at, now()), updated_at = now()
                                            WHERE tenant_id = ? AND task_run_id = ? AND status = 'RUNNING' AND started_at IS NULL
                                            """)
                                    .params(access.tenantId(), start.taskRunId())
                                    .update();
                    if (stopped != 1) {
                        return null;
                    }
                    return jdbc.sql(
                                    """
                                    INSERT INTO venfit.task_run (
                                        tenant_id, start_kind, event_id, task, status,
                                        chat_message_id, purchase_request_id, purchase_request_line_id, mail_message_id,
                                        actor, payload)
                                    SELECT tenant_id, start_kind, 'resume:' || task_run_id::text, task, 'PENDING',
                                        chat_message_id, purchase_request_id, purchase_request_line_id, mail_message_id,
                                        actor, (COALESCE(payload, '{}'::jsonb) - 'resume' - 'elapsedSeconds') ||
                                            jsonb_build_object('resumedFrom', task_run_id::text)
                                    FROM venfit.task_run
                                    WHERE tenant_id = ? AND task_run_id = ?
                                    ON CONFLICT (tenant_id, event_id, task) DO NOTHING
                                    RETURNING task_run_id
                                    """)
                            .params(access.tenantId(), start.taskRunId())
                            .query(UUID.class)
                            .optional()
                            .orElse(null);
                });
        if (next != null) {
            log.info(
                    "보류 재개 불가로 새 실행 생성 task={} old_task_run_id={} new_task_run_id={}",
                    start.task(),
                    start.taskRunId(),
                    next);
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
