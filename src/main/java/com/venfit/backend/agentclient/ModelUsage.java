package com.venfit.backend.agentclient;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.ToolRun;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 구매요청별 모델 사용량과 한도. */
@Service
public class ModelUsage {

    /** 추천 누적 시간(recommendationTimeSec)에 넣는 작업. */
    private static final Set<String> RECOMMENDATIONS =
            Set.of("VENDOR_RECOMMEND", "RECOMMEND_MORE", "RECOMMEND_RERUN", "EVIDENCE_COLLECT");

    /** 한 호출의 누적 토큰. 캐시분은 input_tokens에 들어 있지 않다. */
    private static final String INPUT =
            "COALESCE(u.input_tokens, 0)::bigint + COALESCE(u.cache_read_tokens, 0) + COALESCE(u.cache_write_tokens, 0)";

    private static final String COST = "COALESCE(u.cost_usd, u.estimated_cost_usd)";

    private final JdbcClient jdbc;
    private final Access access;
    private final JsonMapper json;

    ModelUsage(JdbcClient jdbc, Access access, JsonMapper json) {
        this.jdbc = jdbc;
        this.access = access;
        this.json = json;
    }

    record Budget(
            Remaining remaining, List<ModelRemaining> perModel, MetadataCalls metadataCalls) {}

    record Remaining(long calls, long tokens, BigDecimal costUsd, long timeSec) {}

    record ModelRemaining(String modelId, long calls, long tokens, BigDecimal costUsd) {}

    // T-10은 설정 유무와 관계없이 품목행마다 세 번까지 허용한다.
    private static final long METADATA_LIMIT = 3;

    record MetadataCalls(UUID purchaseRequestLineId, int used, Long limit) {}

    record ModelTotal(
            String modelId,
            long callCount,
            long inputTokens,
            long outputTokens,
            BigDecimal costUsd,
            @JsonInclude(JsonInclude.Include.NON_NULL) OffsetDateTime limitReachedAt) {}

    record Summary(
            List<ModelTotal> perModel,
            BigDecimal totalCostUsd,
            JsonNode limits,
            List<MetadataCalls> metadataCalls,
            boolean stopped,
            @JsonInclude(JsonInclude.Include.NON_NULL) String stopReason) {}

    private record Scope(UUID requestId, UUID lineId) {}

    private record ModelLimit(long calls, long tokens, BigDecimal costUsd) {

        boolean reached(long usedCalls, long usedTokens, BigDecimal usedCost) {
            return usedCalls >= calls || usedTokens >= tokens || usedCost.compareTo(costUsd) >= 0;
        }
    }

    private record Limits(
            Map<String, ModelLimit> perModel,
            BigDecimal totalCostUsd,
            long recommendationTimeSec) {}

    private record Used(String modelId, long calls, long tokens, BigDecimal costUsd) {

        static final Used NONE = new Used(null, 0, 0, BigDecimal.ZERO);
    }

    private record Call(
            String modelId,
            long input,
            long output,
            BigDecimal costUsd,
            boolean costKnown,
            long calls,
            OffsetDateTime at) {}

    private record Line(UUID purchaseRequestLineId, int used) {}

    /** T-24 */
    Budget budget(ToolRun run, UUID requestId, UUID lineId) {
        Scope scope = scope(run, requestId, lineId);
        Limits limits = limits();
        Map<String, Used> used = used(scope.requestId(), run.taskRunId());
        List<ModelRemaining> models =
                limits.perModel().entrySet().stream()
                        .map(e -> {
                            ModelLimit limit = e.getValue();
                            Used now = used.getOrDefault(e.getKey(), Used.NONE);
                            return new ModelRemaining(
                                    e.getKey(),
                                    Math.max(0, limit.calls() - now.calls()),
                                    Math.max(0, limit.tokens() - now.tokens()),
                                    limit.costUsd().subtract(now.costUsd()).max(BigDecimal.ZERO));
                        })
                        .toList();
        MetadataCalls metadata =
                scope.lineId() == null
                        ? null
                        : jdbc.sql(
                                        "SELECT meta_agent_calls FROM venfit.purchase_request_line WHERE purchase_request_line_id = ? AND tenant_id = ?")
                                .params(scope.lineId(), access.tenantId())
                                .query(Integer.class)
                                .optional()
                                .map(n -> new MetadataCalls(scope.lineId(), n, METADATA_LIMIT))
                                .orElse(null);
        return new Budget(
                new Remaining(
                        models.stream().mapToLong(ModelRemaining::calls).min().orElse(0),
                        models.stream().mapToLong(ModelRemaining::tokens).min().orElse(0),
                        limits.totalCostUsd().subtract(total(used)).max(BigDecimal.ZERO),
                        Math.max(
                                0,
                                limits.recommendationTimeSec()
                                        - recommendationSeconds(scope.requestId()))),
                models,
                metadata);
    }

    /** U-044. 한도 설정을 읽을 수 없는 경우에는 재추천을 접수한다. */
    public void requireRerunBudget(UUID requestId) {
        Limits limits;
        try {
            limits = limits();
        } catch (ApiException e) {
            if (e.code() == ErrorCode.POLICY_UNAVAILABLE) {
                return;
            }
            throw e;
        }
        Map<String, Used> used = used(requestId, null);
        if (total(used).compareTo(limits.totalCostUsd()) >= 0
                || recommendationSeconds(requestId) >= limits.recommendationTimeSec()
                || limits.perModel().entrySet().stream()
                        .allMatch(e -> {
                            Used now = used.getOrDefault(e.getKey(), Used.NONE);
                            return e.getValue().reached(now.calls(), now.tokens(), now.costUsd());
                        })) {
            throw new ApiException(ErrorCode.USAGE_LIMIT_REACHED, "모델 사용 한도를 다 썼습니다.");
        }
    }

    /** U-112 */
    Summary summary(UUID requestId) {
        var user = access.currentUser();
        boolean all = user.roles().contains(Role.ADMIN) || user.roles().contains(Role.OPERATOR);
        if (!all && !user.roles().contains(Role.BUYER)) {
            throw new ApiException(ErrorCode.FORBIDDEN, "접근 권한이 없습니다.");
        }
        jdbc.sql(
                        "SELECT 1 FROM venfit.purchase_request WHERE purchase_request_id = ? AND tenant_id = ? AND (? OR buyer_emp_no = ?)")
                .params(requestId, access.tenantId(), all, user.empNo())
                .query(Integer.class)
                .optional()
                .orElseThrow(ModelUsage::notFound);
        JsonNode value = config();
        Map<String, ModelLimit> perModel = perModel(value);
        var totals = new LinkedHashMap<String, ModelTotal>();
        var unknownCost = new HashSet<String>();
        // 예약 시점에 횟수와 예상 비용을 더하고 정산 시점에 실제 토큰과 비용 차액만 반영한다.
        jdbc.sql(
                        """
                        SELECT u.model_id, e.input, e.output, e.cost_usd, u.cost_usd IS NOT NULL AS cost_known,
                               e.calls, e.event_at AS "at"
                        FROM venfit.llm_usage u CROSS JOIN LATERAL (
                            SELECT u.created_at AS event_at, 1 AS calls, 0::bigint AS input, 0::bigint AS output,
                                   u.estimated_cost_usd AS cost_usd
                            UNION ALL
                            SELECT u.updated_at, 0, %s, COALESCE(u.output_tokens, 0), %s - u.estimated_cost_usd
                            WHERE u.status <> 'STARTED'
                        ) e
                        WHERE u.tenant_id = ? AND u.purchase_request_id = ? AND u.status <> 'BLOCKED'
                        ORDER BY e.event_at, u.llm_usage_id, e.calls DESC
                        """
                                .formatted(INPUT, COST))
                .params(access.tenantId(), requestId)
                .query(Call.class)
                .list()
                .forEach(c -> {
                    if (!c.costKnown()) {
                        unknownCost.add(c.modelId());
                    }
                    totals.compute(c.modelId(), (key, sum) -> add(sum, c, perModel));
                });
        // 예상 비용은 한도 계산에만 쓴다. 실제 비용을 모르는 호출이 있으면 U-111처럼 null로 보여 준다
        unknownCost.forEach(m ->
                totals.computeIfPresent(
                        m,
                        (k, t) ->
                                new ModelTotal(
                                        k,
                                        t.callCount(),
                                        t.inputTokens(),
                                        t.outputTokens(),
                                        null,
                                        t.limitReachedAt())));
        BigDecimal cost =
                unknownCost.isEmpty()
                        ? totals.values().stream()
                                .map(ModelTotal::costUsd)
                                .reduce(BigDecimal.ZERO, BigDecimal::add)
                        : null;
        List<MetadataCalls> metadata =
                jdbc
                        .sql(
                                "SELECT purchase_request_line_id, meta_agent_calls AS used FROM venfit.purchase_request_line WHERE purchase_request_id = ? AND tenant_id = ? ORDER BY line_no")
                        .params(requestId, access.tenantId())
                        .query(Line.class)
                        .list()
                        .stream()
                        .map(l ->
                                new MetadataCalls(
                                        l.purchaseRequestLineId(), l.used(), METADATA_LIMIT))
                        .toList();
        String reason = stopReason(requestId);
        return new Summary(
                List.copyOf(totals.values()),
                cost,
                value.isMissingNode() ? null : value,
                metadata,
                reason != null,
                reason);
    }

    private static ModelTotal add(ModelTotal sum, Call call, Map<String, ModelLimit> perModel) {
        long calls = (sum == null ? 0 : sum.callCount()) + call.calls();
        long input = (sum == null ? 0 : sum.inputTokens()) + call.input();
        long output = (sum == null ? 0 : sum.outputTokens()) + call.output();
        BigDecimal cost = sum == null ? call.costUsd() : sum.costUsd().add(call.costUsd());
        OffsetDateTime reached = sum == null ? null : sum.limitReachedAt();
        ModelLimit limit = perModel.get(call.modelId());
        if (reached == null && limit != null && limit.reached(calls, input + output, cost)) {
            reached = call.at();
        }
        return new ModelTotal(call.modelId(), calls, input, output, cost, reached);
    }

    /**
     * 한도 때문에 멈춘 채 남은 작업의 사유. 품목행과 대상이 같은 작업을 나중에 끝마쳤으면 멈춘 것이 아니다. 추천은 재추천(RECOMMEND_RERUN)으로도 다시
     * 끝낸다.
     */
    private String stopReason(UUID requestId) {
        return jdbc.sql(
                        """
                        WITH runs AS (
                        SELECT t.purchase_request_line_id, replace(t.task, 'RECOMMEND_RERUN', 'VENDOR_RECOMMEND') AS task,
                               CASE t.task
                                   WHEN 'REINQUIRY_DRAFT' THEN t.payload -> 'rfqVendorId'
                                   WHEN 'NEGOTIATION_DRAFT' THEN t.payload -> 'draftId'
                                   WHEN 'LEGAL_REVIEW' THEN t.payload -> 'draftId'
                                   WHEN 'QUOTE_EXTRACT' THEN jsonb_build_array(t.payload -> 'quoteId', t.payload -> 'rawDocId')
                                   ELSE vendor.id
                               END AS target, t.status, t.stop_reason, t.ended_at, t.task_run_id
                        FROM venfit.task_run t
                        -- 여러 업체를 한 번에 요청해도 중단 해제는 완료한 업체에만 적용한다.
                        LEFT JOIN LATERAL jsonb_array_elements(
                            CASE WHEN t.task IN ('REMINDER_DRAFT', 'NOTICE_DRAFT', 'RFQ_DRAFT', 'NEGO_TARGET')
                                THEN t.payload -> 'rfqVendorIds' END) vendor(id) ON true
                        WHERE t.tenant_id = :tenant AND t.ended_at IS NOT NULL
                          AND (t.purchase_request_id = :request
                               OR t.purchase_request_line_id IN (SELECT l.purchase_request_line_id FROM venfit.purchase_request_line l WHERE l.purchase_request_id = :request))
                          AND (t.status = 'STOPPED' AND t.stop_reason IN ('MODEL_CALL_LIMIT', 'TOKEN_LIMIT', 'COST_LIMIT', 'PR_BUDGET', 'TIME_LIMIT')
                               OR t.status = 'DONE')
                        )
                        SELECT last.stop_reason FROM (
                            SELECT DISTINCT ON (purchase_request_line_id, task, target) status, stop_reason, ended_at
                            FROM runs ORDER BY purchase_request_line_id, task, target, ended_at DESC, task_run_id) last
                        WHERE last.status = 'STOPPED' ORDER BY last.ended_at DESC LIMIT 1
                        """)
                .param("tenant", access.tenantId())
                .param("request", requestId)
                .query(String.class)
                .optional()
                .orElse(null);
    }

    /** 실행에 연결된 대상이 먼저다. 헤더의 대상은 도구 앞단이 확인했다. */
    private Scope scope(ToolRun run, UUID requestId, UUID lineId) {
        return jdbc.sql(
                        """
                        SELECT COALESCE(t.purchase_request_id, l.purchase_request_id, :request::uuid) AS request_id, l.purchase_request_line_id AS line_id
                        FROM venfit.task_run t LEFT JOIN venfit.purchase_request_line l
                          ON l.purchase_request_line_id = COALESCE(t.purchase_request_line_id, :line::uuid) AND l.tenant_id = t.tenant_id
                        WHERE t.task_run_id = :run AND t.tenant_id = :tenant
                        """)
                .param("request", requestId)
                .param("line", lineId)
                .param("run", run.taskRunId())
                .param("tenant", access.tenantId())
                .query(Scope.class)
                .single();
    }

    private Map<String, Used> used(UUID requestId, UUID taskRunId) {
        return jdbc
                .sql(
                        "SELECT u.model_id, count(*) AS calls, sum("
                                + INPUT
                                + " + COALESCE(u.output_tokens, 0))::bigint AS tokens, sum("
                                + COST
                                + ") AS cost_usd"
                                + " FROM venfit.llm_usage u"
                                + " WHERE u.tenant_id = :tenant AND u.status <> 'BLOCKED' AND "
                                + (requestId == null
                                        ? "u.task_run_id = :id AND u.purchase_request_id IS NULL"
                                        : "u.purchase_request_id = :id")
                                + " GROUP BY u.model_id")
                .param("tenant", access.tenantId())
                .param("id", requestId == null ? taskRunId : requestId)
                .query(Used.class)
                .list()
                .stream()
                .collect(Collectors.toMap(Used::modelId, u -> u));
    }

    private static BigDecimal total(Map<String, Used> used) {
        return used.values().stream().map(Used::costUsd).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private long recommendationSeconds(UUID requestId) {
        if (requestId == null) {
            return 0;
        }
        return jdbc.sql(
                        """
                        SELECT COALESCE(sum(
                            COALESCE((t.payload ->> 'elapsedSeconds')::double precision, 0) +
                            CASE WHEN t.started_at IS NOT NULL
                                THEN GREATEST(0, extract(epoch FROM COALESCE(t.ended_at, now()) - t.started_at))
                                ELSE 0 END), 0)::bigint
                        FROM venfit.task_run t
                        WHERE t.tenant_id = :tenant AND t.task IN (:tasks)
                          AND (t.purchase_request_id = :request
                               OR t.purchase_request_line_id IN (SELECT l.purchase_request_line_id FROM venfit.purchase_request_line l WHERE l.purchase_request_id = :request))
                        """)
                .param("tenant", access.tenantId())
                .param("tasks", RECOMMENDATIONS)
                .param("request", requestId)
                .query(Long.class)
                .single();
    }

    /** 값이 빠졌거나 형식이 다르면 한도를 알 수 없으므로 막는다. 초기 시험값으로 대신하지 않는다. */
    private Limits limits() {
        JsonNode value = config();
        Map<String, ModelLimit> perModel = perModel(value);
        BigDecimal total = money(value.path("totalCostUsd"));
        Long seconds = count(value.path("recommendationTimeSec"));
        Long concurrent = count(value.path("concurrentCalls"));
        Long maxInput = count(value.path("maxInputTokensPerCall"));
        Long metadata = count(value.path("metadataCalls"));
        if (perModel.isEmpty()
                || total == null
                || seconds == null
                || concurrent == null
                || maxInput == null
                || metadata == null) {
            throw unavailable();
        }
        return new Limits(perModel, total, seconds);
    }

    private JsonNode config() {
        return jdbc.sql(
                        "SELECT value::text FROM venfit.app_config WHERE config_key = 'limits' AND tenant_id = ?")
                .param(access.tenantId())
                .query(String.class)
                .optional()
                .map(json::readTree)
                .orElseGet(json::missingNode);
    }

    /** 필수 한도가 모두 있는 모델만 넣는다. */
    private static Map<String, ModelLimit> perModel(JsonNode value) {
        var models = new LinkedHashMap<String, ModelLimit>();
        value.path("perModel")
                .properties()
                .forEach(e -> {
                    Long calls = count(e.getValue().path("calls"));
                    Long tokens = count(e.getValue().path("tokens"));
                    BigDecimal cost = money(e.getValue().path("costUsd"));
                    if (calls != null && tokens != null && cost != null) {
                        models.put(e.getKey(), new ModelLimit(calls, tokens, cost));
                    }
                });
        return models;
    }

    private static Long count(JsonNode node) {
        return node.isIntegralNumber() && node.canConvertToLong() && node.longValue() >= 0
                ? node.longValue()
                : null;
    }

    private static BigDecimal money(JsonNode node) {
        return node.isString() && node.stringValue().matches("\\d{1,12}(\\.\\d{1,12})?")
                ? new BigDecimal(node.stringValue())
                : null;
    }

    private static ApiException unavailable() {
        return new ApiException(ErrorCode.POLICY_UNAVAILABLE, "모델 사용 한도가 설정되지 않아 부를 수 없습니다.");
    }

    private static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "대상을 찾을 수 없습니다.");
    }
}
