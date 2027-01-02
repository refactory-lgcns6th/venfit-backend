package com.venfit.backend.purchase;

import com.venfit.backend.agentclient.ModelUsage;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.Tasks;
import com.venfit.backend.common.Tasks.TaskCommand;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.rfq.Hashes;
import com.venfit.backend.rfq.RfqLines;
import com.venfit.backend.rfq.RfqTargets;
import com.venfit.backend.vendor.EvaluationCopies;
import com.venfit.backend.vendor.MoreCandidates;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
class Recommendations {

    /** 결과를 낸 실행(r). 화면의 앞선 실행과 재추천이 이어받을 실행은 같은 기준으로 고른다. */
    private static final String PRODUCED_RESULT =
            "(r.status = 'DONE' AND r.result IS DISTINCT FROM 'LOOKUP_FAILED')";

    private final RfqLines lines;
    private final RfqTargets targets;
    private final Access access;
    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final Tasks tasks;
    private final ModelUsage usage;

    Recommendations(
            RfqLines lines,
            RfqTargets targets,
            Access access,
            JdbcClient jdbc,
            JsonMapper json,
            Tasks tasks,
            ModelUsage usage) {
        this.lines = lines;
        this.targets = targets;
        this.access = access;
        this.jdbc = jdbc;
        this.json = json;
        this.tasks = tasks;
        this.usage = usage;
    }

    record Recommendation(List<JsonNode> runs, List<Long> selectedVendorIds, Long mirrorVersion) {}

    record FallbackAcked(UUID evalRunId, String fallbackAckBy, OffsetDateTime fallbackAckAt) {}

    record Rerun(
            @NotNull List<@NotNull @Valid Condition> conditions,
            List<@NotBlank String> removeCriterionKeys) {

        /** 삭제할 키의 순서나 중복, 생략은 같은 요청으로 본다. */
        Set<String> removed() {
            return removeCriterionKeys == null ? Set.of() : new TreeSet<>(removeCriterionKeys);
        }
    }

    record Condition(
            @NotBlank @Size(max = 200) @Pattern(regexp = "[^\\x00]*") String text,
            @NotNull Boolean isRequired) {}

    record RerunStarted(UUID taskRunId, UUID evalRunId, int metadataCallsRemaining) {}

    record NextPage(@NotNull UUID evalRunId) {}

    record NextPageStarted(UUID taskRunId, int shownRound) {}

    private record Run(JsonNode result, Long mirrorVersion) {}

    private record Base(
            UUID evalRunId,
            String criteria,
            boolean producedResult,
            Long mirrorVersion,
            OffsetDateTime mirrorSyncedAt) {}

    @Transactional
    Recommendation read(UUID lineId, UUID evalRunId) {
        lines.owned(lineId);
        return find(lineId, evalRunId, true, false);
    }

    /** U-022는 앞선 실행 없이 최신 실행만 보여 준다. */
    @Transactional
    Recommendation latest(UUID lineId) {
        lines.owned(lineId);
        return find(lineId, null, false, false);
    }

    /** T-28. 추천과 재추천 작업은 누가 시작했든 작업에 연결된 평가만 읽는다. */
    @Transactional
    Recommendation readForTool(UUID lineId, UUID evalRunId, UUID headerLineId, ToolRun run) {
        RfqLines.requireSameLine(headerLineId, lineId);
        if (Set.of("VENDOR_RECOMMEND", "RECOMMEND_RERUN").contains(run.task())) {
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
        return find(lineId, evalRunId, true, "RECOMMEND_RERUN".equals(run.task()));
    }

    private Recommendation find(
            UUID lineId, UUID evalRunId, boolean withPrevious, boolean rerunTool) {
        var runs =
                runIds(lineId, evalRunId, withPrevious && evalRunId == null).stream()
                        .map(id -> run(id, rerunTool))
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
                            WHERE :previous AND %s
                            ORDER BY r.created_at DESC, r.eval_run_id DESC LIMIT 1
                        )
                        SELECT eval_run_id FROM (SELECT * FROM latest UNION ALL SELECT * FROM previous) picked
                        ORDER BY created_at DESC, eval_run_id DESC
                        """
                                .formatted(PRODUCED_RESULT))
                .param("tenant", access.tenantId())
                .param("line", lineId)
                .param("run", evalRunId)
                .param("previous", withPrevious)
                .query(UUID.class)
                .list();
    }

    private Run run(UUID evalRunId, boolean rerunTool) {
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
                                   -- 규격 조건은 문구 없이 값만 저장돼 있어 이름, 값, 단위로 만든다
                                   COALESCE(c ->> 'text', CASE WHEN jsonb_typeof(c -> 'value') = 'object' THEN (
                                       SELECT concat_ws(' ', COALESCE(v ->> 'specName', v ->> 'name'),
                                           COALESCE(v ->> 'value', v ->> 'categorical', (v ->> 'minValue') || '~' || (v ->> 'maxValue'), v ->> 'minValue', v ->> 'maxValue'),
                                           v ->> 'unit', CASE WHEN v ->> 'maxValue' IS NULL AND v ->> 'minValue' IS NOT NULL THEN '이상'
                                               WHEN v ->> 'minValue' IS NULL AND v ->> 'maxValue' IS NOT NULL THEN '이하' END)
                                       FROM (SELECT c -> 'value' AS v) s) ELSE c ->> 'value' END) AS text,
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
                        ), visible AS (
                            SELECT c.*, v.vendor_name
                            FROM candidates c LEFT JOIN common_mirror.vendor v USING (vendor_id)
                            WHERE c.status = 'RECOMMENDABLE' AND c.shown_round IS NOT NULL
                               -- 복사는 실행을 만드는 트랜잭션에서 하므로 생성 시각이 같다. T-13이 새로 더한 업체는 다르다
                               OR (:rerun AND c.status IN ('CANDIDATE', 'ELIGIBLE') AND c.rank IS NULL
                                   AND c.created_at = (SELECT created_at FROM run))
                        )
                        SELECT r.mirror_version, jsonb_build_object(
                            'evalRunId', r.eval_run_id, 'trigger', r.trigger, 'status', r.status, 'result', r.result,
                            'noneReason', r.none_reason, 'shownRounds', r.shown_rounds, 'fallbackAckAt', to_char(r.fallback_ack_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
                            'hasMore', (r.status NOT IN ('DONE', 'FAILED', 'STOPPED') OR r.status = 'DONE' AND r.result IS NOT DISTINCT FROM 'RECOMMENDED')
                                AND EXISTS (SELECT 1 FROM candidates c WHERE c.status = 'RECOMMENDABLE' AND c.shown_round IS NULL),
                            'isFallbackModel', %s,
                            'criteria', COALESCE((SELECT jsonb_agg(jsonb_build_object(
                                'criterionKey', key, 'criterionSource', source, 'isRequired', required, 'value', value, 'text', text,
                                'isAmbiguous', source IS NOT DISTINCT FROM 'BUYER_ADDED' AND COALESCE((
                                    SELECT bool_and(j.verdict = 'UNKNOWN' AND j.unknown_reason IS NOT DISTINCT FROM 'AMBIGUOUS')
                                    FROM judgments j WHERE j.criterion_key = criteria.key), false)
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
                            ) || CASE WHEN :rerun THEN
                                jsonb_strip_nulls(jsonb_build_object('businessRegNo', c.business_reg_no)) ||
                                jsonb_build_object('bizStatus', c.biz_status, 'itemMatch', jsonb_build_object('matches',
                                    CASE WHEN jsonb_typeof(c.item_match -> 'matches') = 'array' THEN
                                        jsonb_path_query_array(c.item_match -> 'matches',
                                            '$[*] ? (@.itemId.type() == "number" && @.rawName.type() == "string")')
                                    ELSE '[]'::jsonb END),
                                    'reasonEvidenceIds', COALESCE((
                                        SELECT jsonb_agg(m.parts[1] ORDER BY x.n)
                                        FROM unnest(c.reason_evidence_ids) WITH ORDINALITY x(ref, n)
                                        JOIN venfit.eval_evidence e ON e.tenant_id = c.tenant_id
                                            AND e.eval_candidate_id = c.eval_candidate_id AND e.evidence_ref = x.ref
                                        CROSS JOIN LATERAL regexp_matches(e.evidence_ref, '^(?:BASE|CUSTOMER):([^@]+)@') m(parts)
                                    ), '[]'::jsonb))
                            ELSE '{}'::jsonb END ORDER BY c.shown_round, c.rank, c.vendor_id) FROM visible c), '[]'::jsonb)
                        )::text AS result FROM run r
                        """
                                .formatted(RfqTargets.FALLBACK_RANKED))
                .param("tenant", access.tenantId())
                .param("run", evalRunId)
                .param("rerun", rerunTool)
                .query((rs, i) ->
                        new Run(
                                json.readTree(rs.getString("result")),
                                rs.getObject("mirror_version", Long.class)))
                .single();
    }

    /** U-044. 앞선 조건에 더하고 뺀 새 평가를 만들어 추천을 다시 맡긴다. 앞선 추천이 끝나지 않았으면 거절한다. 보류 중이면 작업은 풀릴 때까지 기다린다. */
    @Transactional
    RerunStarted rerun(UUID lineId, String key, Rerun request) {
        String buyer = lines.owned(lineId).buyerEmpNo();
        if (request.conditions().isEmpty() && request.removed().isEmpty()) {
            throw invalid("더하거나 뺄 조건을 하나 이상 보내 주세요.");
        }
        String hash =
                Hashes.sha256(
                        json.writeValueAsString(List.of(request.conditions(), request.removed()))
                                .getBytes(StandardCharsets.UTF_8));
        lines.serialize("RECOMMEND_RERUN/" + key);
        var line = lines.lock(lineId);
        var before = started(lineId, key, hash);
        if (before.isPresent()) {
            return before.get();
        }
        line.requireOpen();
        if (inProgress(lineId)) {
            throw stillInProgress();
        }
        Base base = base(lineId);
        String criteria = changed(base.criteria(), request);
        usage.requireRerunBudget(line.purchaseRequestId());
        UUID evalRunId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.eval_run (tenant_id, purchase_request_line_id, trigger, parent_run_id, request_key, status, criteria,
                                                             mirror_version, mirror_synced_at)
                                VALUES (?, ?, 'ADDED_CONDITION', ?, ?, 'CANDIDATE_LOOKUP', ?::jsonb, ?, ?) RETURNING eval_run_id
                                """)
                        .params(
                                access.tenantId(),
                                lineId,
                                base.evalRunId(),
                                key,
                                criteria,
                                base.producedResult() ? base.mirrorVersion() : null,
                                base.producedResult() ? base.mirrorSyncedAt() : null)
                        .query(UUID.class)
                        .single();
        if (base.producedResult()) {
            EvaluationCopies.copy(
                    jdbc, access.tenantId(), base.evalRunId(), evalRunId, request.removed());
            jdbc.sql(
                            """
                            UPDATE venfit.eval_candidate
                            SET status = 'ELIGIBLE', exclusion_reason = NULL, rank = NULL, shown_round = NULL
                            WHERE tenant_id = ? AND eval_run_id = ?
                              AND (status IN ('RECOMMENDABLE', 'NOT_RECOMMENDED')
                                   OR (status = 'EXCLUDED' AND exclusion_reason IN ('REQUIRED_UNMET', 'REQUIRED_UNKNOWN')))
                            """)
                    .params(access.tenantId(), evalRunId)
                    .update();
        }
        tasks.enqueue(
                new TaskCommand(
                        "USER_ACTION",
                        key,
                        "RECOMMEND_RERUN",
                        lineId,
                        buyer,
                        Map.of(
                                "evalRunId",
                                evalRunId,
                                "requestHash",
                                hash,
                                "callsRemaining",
                                callsRemaining(lineId))));
        return started(lineId, key, hash).orElseThrow();
    }

    /** 끝나지 않은 평가가 있는지. 보류로 멈춘 작업의 평가는 열려 있고, 실패하거나 중단된 작업의 평가는 닫힌다. */
    private boolean inProgress(UUID lineId) {
        return jdbc.sql(
                        """
                        SELECT EXISTS (SELECT 1 FROM venfit.eval_run WHERE tenant_id = ? AND purchase_request_line_id = ?
                                       AND status NOT IN ('DONE', 'FAILED', 'STOPPED'))\
                        """)
                .params(access.tenantId(), lineId)
                .query(Boolean.class)
                .single();
    }

    private int callsRemaining(UUID lineId) {
        return jdbc.sql(
                        "SELECT 3 - meta_agent_calls FROM venfit.purchase_request_line WHERE tenant_id = ? AND purchase_request_line_id = ?")
                .params(access.tenantId(), lineId)
                .query(Integer.class)
                .single();
    }

    /** 같은 키로 이미 만든 재추천. 남은 횟수도 처음 접수할 때의 값이다. 품목행이나 내용이 다르면 거절한다. */
    private Optional<RerunStarted> started(UUID lineId, String key, String hash) {
        return jdbc.sql(
                        """
                        SELECT task_run_id, payload ->> 'evalRunId' AS eval_run_id, (payload ->> 'callsRemaining')::int AS remaining,
                               purchase_request_line_id = ? AND payload ->> 'requestHash' = ? AS same
                        FROM venfit.task_run WHERE tenant_id = ? AND event_id = ? AND task = 'RECOMMEND_RERUN'
                        """)
                .params(lineId, hash, access.tenantId(), key)
                .query((rs, i) -> {
                    if (!rs.getBoolean("same")) {
                        throw new ApiException(
                                ErrorCode.IDEMPOTENCY_CONFLICT, "같은 요청 키로 다른 재추천을 요청했습니다.");
                    }
                    return new RerunStarted(
                            rs.getObject("task_run_id", UUID.class),
                            UUID.fromString(rs.getString("eval_run_id")),
                            rs.getInt("remaining"));
                })
                .optional();
    }

    /** 결과를 낸 가장 최근 실행. 없으면 구매요청을 등록할 때 만든 최초 평가다. */
    private Base base(UUID lineId) {
        return jdbc.sql(
                        """
                        SELECT r.eval_run_id, r.criteria::text AS criteria, %1$s AS produced_result,
                               r.mirror_version, r.mirror_synced_at
                        FROM venfit.eval_run r
                        WHERE r.tenant_id = ? AND r.purchase_request_line_id = ? AND (%1$s OR r.trigger = 'PR_REGISTERED')
                        ORDER BY %1$s DESC, r.created_at DESC, r.eval_run_id DESC LIMIT 1
                        """
                                .formatted(PRODUCED_RESULT))
                .params(access.tenantId(), lineId)
                .query(Base.class)
                .optional()
                .orElseThrow(RfqLines::notFound);
    }

    private String changed(String before, Rerun request) {
        var criteria = json.createArrayNode();
        var missing = new HashSet<>(request.removed());
        for (JsonNode c : json.readTree(before)) {
            String key = c.path("criterionKey").asString(c.path("key").asString(""));
            if (!missing.remove(key)) {
                criteria.add(c);
            } else if (!"BUYER_ADDED"
                    .equals(c.path("criterionSource").asString(c.path("source").asString("")))) {
                throw invalid("담당자가 추가한 조건만 뺄 수 있습니다.");
            }
        }
        if (!missing.isEmpty()) {
            throw invalid("뺄 조건을 찾을 수 없습니다.");
        }
        // 항목 코드와 겹치지 않는 키를 준다. 영역은 담당자가 쓴 문구로 알 수 없어 비운다
        for (Condition c : request.conditions()) {
            criteria.addObject()
                    .put("key", "BUYER_" + UUID.randomUUID())
                    .put("source", "BUYER_ADDED")
                    .put("text", c.text().strip())
                    .put("importance", c.isRequired() ? "REQUIRED" : "REFERENCE");
        }
        return json.writeValueAsString(criteria);
    }

    private static ApiException stillInProgress() {
        return new ApiException(
                ErrorCode.RECOMMENDATION_IN_PROGRESS, "추천이 진행 중입니다. 끝난 뒤 다시 요청해 주세요.");
    }

    private static ApiException invalid(String message) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, message);
    }

    /**
     * U-043. 끝난 평가에서 아직 보여 주지 않은 다음 업체를 보여 주고 에이전트에 알린다. 새 평가는 만들지 않는다. 회차는 여기서 정해지므로 앞선
     * RECOMMEND_MORE가 남아 있어도 받는다. 비어 있으면 더 보여 줄 업체가 없다. 그때도 영업 상태로 제외한 결과는 저장돼야 해서 예외로 되돌리지 않는다.
     */
    @Transactional
    Optional<NextPageStarted> nextPage(UUID lineId, String key, UUID evalRunId) {
        String buyer = lines.owned(lineId).buyerEmpNo();
        lines.serialize("RECOMMEND_MORE/" + key);
        var line = lines.lock(lineId);
        var before = nextPageStarted(lineId, key, evalRunId);
        if (before.isPresent()) {
            return before;
        }
        line.requireOpen();
        boolean recommended =
                jdbc.sql(
                                """
                                SELECT status = 'DONE' AND result IS NOT DISTINCT FROM 'RECOMMENDED' FROM venfit.eval_run
                                WHERE tenant_id = ? AND purchase_request_line_id = ? AND eval_run_id = ?
                                """)
                        .params(access.tenantId(), lineId, evalRunId)
                        .query(Boolean.class)
                        .optional()
                        .orElseThrow(RfqLines::notFound);
        if (inProgress(lineId)) {
            throw stillInProgress();
        }
        if (!recommended) {
            return Optional.empty();
        }
        return MoreCandidates.show(jdbc, access.tenantId(), evalRunId)
                .map(round ->
                        new NextPageStarted(
                                tasks.enqueue(
                                        new TaskCommand(
                                                "USER_ACTION",
                                                key,
                                                "RECOMMEND_MORE",
                                                lineId,
                                                buyer,
                                                Map.of(
                                                        "evalRunId",
                                                        evalRunId,
                                                        "shownRound",
                                                        round))),
                                round));
    }

    private Optional<NextPageStarted> nextPageStarted(UUID lineId, String key, UUID evalRunId) {
        return jdbc.sql(
                        """
                        SELECT task_run_id, (payload ->> 'shownRound')::int AS shown_round,
                               purchase_request_line_id = ? AND payload ->> 'evalRunId' = ? AS same
                        FROM venfit.task_run WHERE tenant_id = ? AND event_id = ? AND task = 'RECOMMEND_MORE'
                        """)
                .params(lineId, evalRunId.toString(), access.tenantId(), key)
                .query((rs, i) -> {
                    if (!rs.getBoolean("same")) {
                        throw new ApiException(
                                ErrorCode.IDEMPOTENCY_CONFLICT, "같은 요청 키로 다른 추가 후보를 요청했습니다.");
                    }
                    return new NextPageStarted(
                            rs.getObject("task_run_id", UUID.class), rs.getInt("shown_round"));
                })
                .optional();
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
