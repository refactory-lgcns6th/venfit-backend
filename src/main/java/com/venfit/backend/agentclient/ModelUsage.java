package com.venfit.backend.agentclient;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 구매요청별 모델 사용량과 한도. */
@Service
class ModelUsage {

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

    private record ModelLimit(long calls, long tokens, BigDecimal costUsd) {}

    private record Call(
            String modelId,
            long input,
            long output,
            BigDecimal costUsd,
            boolean costKnown,
            long calls,
            OffsetDateTime at) {}

    private record Line(UUID purchaseRequestLineId, int used) {}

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
        // T-10은 설정 유무와 관계없이 품목행마다 세 번까지 허용한다.
        long metadataLimit = 3;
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
                                        l.purchaseRequestLineId(), l.used(), metadataLimit))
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
        if (reached == null
                && limit != null
                && (calls >= limit.calls()
                        || input + output >= limit.tokens()
                        || cost.compareTo(limit.costUsd()) >= 0)) {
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
                                   WHEN 'LEGAL_REVIEW' THEN jsonb_build_array(t.payload -> 'draftId', t.payload -> 'versionNo')
                                   WHEN 'QUOTE_COMPARE' THEN t.payload -> 'quoteId'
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

    private static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "대상을 찾을 수 없습니다.");
    }
}
