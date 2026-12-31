package com.venfit.backend.purchase;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.rfq.RfqLines;
import com.venfit.backend.rfq.RfqTargets;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
class Recommendations {

    private final RfqLines lines;
    private final RfqTargets targets;
    private final Access access;
    private final JdbcClient jdbc;
    private final JsonMapper json;

    Recommendations(
            RfqLines lines, RfqTargets targets, Access access, JdbcClient jdbc, JsonMapper json) {
        this.lines = lines;
        this.targets = targets;
        this.access = access;
        this.jdbc = jdbc;
        this.json = json;
    }

    record Recommendation(List<JsonNode> runs, List<Long> selectedVendorIds, Long mirrorVersion) {}

    record FallbackAcked(UUID evalRunId, String fallbackAckBy, OffsetDateTime fallbackAckAt) {}

    private record Run(JsonNode result, Long mirrorVersion) {}

    @Transactional
    Recommendation read(UUID lineId, UUID evalRunId) {
        lines.owned(lineId);
        return find(lineId, evalRunId, true);
    }

    /** U-022는 앞선 실행 없이 최신 실행만 보여 준다. */
    @Transactional
    Recommendation latest(UUID lineId) {
        lines.owned(lineId);
        return find(lineId, null, false);
    }

    /** T-28. 자동 작업은 요청에 평가 실행을 지정하지 않아도 작업에 연결된 평가만 읽는다. */
    @Transactional
    Recommendation readForTool(UUID lineId, UUID evalRunId, UUID headerLineId, ToolRun run) {
        RfqLines.requireSameLine(headerLineId, lineId);
        if (run.automatic()) {
            evalRunId =
                    jdbc.sql(
                                    """
                                    SELECT e.eval_run_id
                                    FROM venfit.task_run t JOIN venfit.eval_run e
                                      ON e.tenant_id = t.tenant_id
                                      AND e.purchase_request_line_id = t.purchase_request_line_id
                                      AND e.eval_run_id::text = t.payload ->> 'evalRunId'
                                    JOIN venfit.purchase_request_line l
                                      ON l.tenant_id = e.tenant_id AND l.purchase_request_line_id = e.purchase_request_line_id
                                    WHERE t.tenant_id = :tenant AND t.task_run_id = :task
                                      AND t.purchase_request_line_id = :line
                                      AND (:run::uuid IS NULL OR e.eval_run_id = :run::uuid)
                                    """)
                            .param("tenant", access.tenantId())
                            .param("task", run.taskRunId())
                            .param("line", lineId)
                            .param("run", evalRunId)
                            .query(UUID.class)
                            .optional()
                            .orElseThrow(RfqLines::notFound);
        }
        return find(lineId, evalRunId, !run.automatic());
    }

    private Recommendation find(UUID lineId, UUID evalRunId, boolean withPrevious) {
        var runs =
                runIds(lineId, evalRunId, withPrevious && evalRunId == null).stream()
                        .map(this::run)
                        .toList();
        if (evalRunId != null && runs.isEmpty()) {
            throw RfqLines.notFound();
        }
        return new Recommendation(
                runs.stream().map(Run::result).toList(),
                targets.selected(lineId).stream().map(RfqTargets.RfqTarget::vendorId).toList(),
                runs.isEmpty() ? null : runs.getFirst().mirrorVersion());
    }

    /** 최신(또는 지정한) 실행. withPrevious면 그보다 앞서 결과를 낸 가장 최근 실행이 뒤따른다. */
    private List<UUID> runIds(UUID lineId, UUID evalRunId, boolean withPrevious) {
        return jdbc.sql(
                        """
                        WITH line_run AS (
                            SELECT eval_run_id, status, result, created_at FROM venfit.eval_run
                            WHERE tenant_id = :tenant AND purchase_request_line_id = :line
                        ), latest AS (
                            SELECT * FROM line_run WHERE :run::uuid IS NULL OR eval_run_id = :run::uuid
                            ORDER BY created_at DESC, eval_run_id DESC LIMIT 1
                        ), previous AS (
                            SELECT r.* FROM line_run r JOIN latest l ON (r.created_at, r.eval_run_id) < (l.created_at, l.eval_run_id)
                            WHERE :previous AND r.status = 'DONE' AND r.result IS DISTINCT FROM 'LOOKUP_FAILED'
                            ORDER BY r.created_at DESC, r.eval_run_id DESC LIMIT 1
                        )
                        SELECT eval_run_id FROM (SELECT * FROM latest UNION ALL SELECT * FROM previous) picked
                        ORDER BY created_at DESC, eval_run_id DESC
                        """)
                .param("tenant", access.tenantId())
                .param("line", lineId)
                .param("run", evalRunId)
                .param("previous", withPrevious)
                .query(UUID.class)
                .list();
    }

    private Run run(UUID evalRunId) {
        return jdbc.sql(
                        """
                        WITH run AS (
                            SELECT * FROM venfit.eval_run
                            WHERE tenant_id = :tenant AND eval_run_id = :run
                        ), criteria AS (
                            SELECT COALESCE(c ->> 'criterionKey', c ->> 'key') AS key,
                                   COALESCE(c ->> 'criterionSource', c ->> 'source') AS source,
                                   COALESCE((c ->> 'isRequired')::boolean, c ->> 'importance' = 'REQUIRED', false) AS required,
                                   c -> 'value' AS value,
                                   COALESCE(NULLIF(c ->> 'metaCode', ''), NULLIF(c ->> 'meta_code', '')) AS meta_code
                            FROM run r CROSS JOIN LATERAL jsonb_array_elements(
                                CASE WHEN jsonb_typeof(r.criteria) = 'array' THEN r.criteria ELSE '[]'::jsonb END
                            ) c
                        ), candidates AS (
                            SELECT c.* FROM run r JOIN venfit.eval_candidate c USING (tenant_id, eval_run_id)
                        ), judgments AS (
                            SELECT j.*, t.source, t.required
                            FROM venfit.eval_judgment j JOIN candidates c USING (tenant_id, eval_candidate_id)
                            LEFT JOIN criteria t ON t.key = j.criterion_key WHERE j.is_final
                        ), exclusions AS (
                            SELECT CASE WHEN c.exclusion_reason = 'REQUIRED_UNKNOWN' AND EXISTS (
                                SELECT 1 FROM judgments j WHERE j.eval_candidate_id = c.eval_candidate_id
                                  AND j.required AND j.unknown_reason = 'GRAPH_UNAVAILABLE'
                            ) THEN 'SPEC_PENDING' ELSE c.exclusion_reason END AS reason
                            FROM candidates c WHERE c.exclusion_reason IS NOT NULL
                        ), counts AS (
                            SELECT reason, count(*) AS count FROM exclusions GROUP BY reason
                        ), shown AS (
                            SELECT c.*, v.vendor_name
                            FROM candidates c LEFT JOIN common_mirror.vendor v USING (vendor_id)
                            WHERE c.status = 'RECOMMENDABLE' AND c.shown_round IS NOT NULL
                        )
                        SELECT r.mirror_version, jsonb_build_object(
                            'evalRunId', r.eval_run_id, 'trigger', r.trigger, 'status', r.status, 'result', r.result,
                            'noneReason', r.none_reason, 'shownRounds', r.shown_rounds, 'fallbackAckAt', to_char(r.fallback_ack_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
                            'hasMore', EXISTS (SELECT 1 FROM candidates c WHERE c.status = 'RECOMMENDABLE' AND c.shown_round IS NULL),
                            'isFallbackModel', EXISTS (
                                SELECT 1 FROM venfit.task_run t JOIN venfit.llm_usage u USING (tenant_id, task_run_id)
                                WHERE t.tenant_id = r.tenant_id AND t.purchase_request_line_id = r.purchase_request_line_id
                                  AND t.task IN ('VENDOR_RECOMMEND', 'RECOMMEND_MORE', 'RECOMMEND_RERUN')
                                  AND t.payload ->> 'evalRunId' = r.eval_run_id::text
                                  AND u.judgment_name = 'vendor_rank' AND u.status = 'PASS' AND u.is_fallback_model
                            ),
                            'criteria', COALESCE((SELECT jsonb_agg(jsonb_build_object(
                                'criterionKey', key, 'criterionSource', source, 'isRequired', required, 'value', value
                            ) || jsonb_strip_nulls(jsonb_build_object('metaCode', meta_code)) ORDER BY key) FROM criteria), '[]'::jsonb),
                            'exclusions', COALESCE((SELECT jsonb_agg(to_jsonb(c) ORDER BY c.reason) FROM counts c), '[]'::jsonb),
                            'vendors', COALESCE((SELECT jsonb_agg(jsonb_build_object(
                                'evalCandidateId', c.eval_candidate_id, 'vendorId', c.vendor_id, 'vendorName', c.vendor_name,
                                'isExistingSupplier', c.is_existing_supplier, 'erpTradingStatus', c.erp_trading_status,
                                'status', c.status, 'rank', c.rank, 'shownRound', c.shown_round, 'reason', c.reason,
                                'specMatch', c.spec_match, 'matchedSpecCount', c.item_match -> 'matchedSpecCount',
                                'totalSpecCount', c.item_match -> 'totalSpecCount',
                                'judgments', COALESCE((SELECT jsonb_agg(jsonb_build_object(
                                    'criterionKey', j.criterion_key, 'criterionSource', j.source, 'isRequired', j.required,
                                    'verdict', j.verdict, 'reason', j.reason, 'unknownReason', j.unknown_reason, 'appliesTo', j.applies_to
                                ) ORDER BY j.criterion_key) FROM judgments j WHERE j.eval_candidate_id = c.eval_candidate_id), '[]'::jsonb)
                            ) ORDER BY c.shown_round, c.rank, c.vendor_id) FROM shown c), '[]'::jsonb)
                        )::text AS result FROM run r
                        """)
                .param("tenant", access.tenantId())
                .param("run", evalRunId)
                .query((rs, i) ->
                        new Run(
                                json.readTree(rs.getString("result")),
                                rs.getObject("mirror_version", Long.class)))
                .single();
    }

    /** U-141. 처음 확인한 사람과 시각을 유지한다. 끝나지 않은 추천은 아직 확인할 결과가 없어 없는 것으로 답한다. */
    @Transactional
    FallbackAcked acknowledgeFallback(UUID evalRunId) {
        String buyer = lines.buyer();
        return jdbc.sql(
                        """
                        UPDATE venfit.eval_run r SET fallback_ack_by = COALESCE(r.fallback_ack_by, :buyer), fallback_ack_at = COALESCE(r.fallback_ack_at, now()), updated_at = now()
                        FROM venfit.purchase_request_line l JOIN venfit.purchase_request p ON p.purchase_request_id = l.purchase_request_id
                        WHERE l.purchase_request_line_id = r.purchase_request_line_id AND r.eval_run_id = :run AND r.tenant_id = :tenant
                          AND p.buyer_emp_no = :buyer AND r.status = 'DONE'
                        RETURNING r.eval_run_id, r.fallback_ack_by, r.fallback_ack_at
                        """)
                .param("buyer", buyer)
                .param("run", evalRunId)
                .param("tenant", access.tenantId())
                .query(FallbackAcked.class)
                .optional()
                .orElseThrow(RfqLines::notFound);
    }
}
