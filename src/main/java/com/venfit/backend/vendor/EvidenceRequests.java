package com.venfit.backend.vendor;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.Tasks;
import com.venfit.backend.common.Tasks.TaskCommand;
import com.venfit.backend.rfq.Hashes;
import com.venfit.backend.rfq.RfqLines;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** 담당 구매자의 업체 평가 근거 보강 요청(U-045). 횟수는 T-10이 실제로 수집할 때 센다. */
@Service
class EvidenceRequests {

    private final JdbcClient jdbc;
    private final Access access;
    private final RfqLines lines;
    private final Tasks tasks;
    private final JsonMapper json;

    EvidenceRequests(JdbcClient jdbc, Access access, RfqLines lines, Tasks tasks, JsonMapper json) {
        this.jdbc = jdbc;
        this.access = access;
        this.lines = lines;
        this.tasks = tasks;
        this.json = json;
    }

    /** 항목 코드의 형식은 T-10과 같다. */
    record Target(
            @NotNull Long vendorId,
            @NotEmpty
                    List<@NotNull @Pattern(regexp = "(?!business_status$)\\w+") String>
                            metaCodes) {}

    record EvidenceRequest(List<@NotNull @Valid Target> targets) {

        /** 업체와 항목의 순서나 중복, 생략은 같은 요청으로 본다. */
        List<Target> merged() {
            var codes = new TreeMap<Long, TreeSet<String>>();
            for (Target t : targets == null ? List.<Target>of() : targets) {
                codes.computeIfAbsent(t.vendorId(), id -> new TreeSet<>()).addAll(t.metaCodes());
            }
            return codes.entrySet().stream()
                    .map(e -> new Target(e.getKey(), List.copyOf(e.getValue())))
                    .toList();
        }
    }

    record Accepted(UUID taskRunId, UUID evalRunId, int metadataCallsRemaining) {}

    private record State(int callsRemaining, boolean inProgress) {}

    @Transactional
    Accepted request(UUID lineId, String key, EvidenceRequest request) {
        String buyer = lines.owned(lineId).buyerEmpNo();
        List<Target> targets = request.merged();
        String hash = Hashes.sha256(json.writeValueAsBytes(targets));
        lines.serialize("EVIDENCE_COLLECT/" + key);
        var line = lines.lock(lineId);
        var before = accepted(lineId, key, hash);
        if (before.isPresent()) {
            return before.get();
        }
        line.requireOpen();
        if (line.held()) {
            throw new ApiException(ErrorCode.BUYER_HOLD, "보류 중인 구매요청입니다.");
        }
        State state = state(lineId);
        if (state.inProgress()) {
            throw new ApiException(
                    ErrorCode.RECOMMENDATION_IN_PROGRESS, "추천이 진행 중입니다. 끝난 뒤 다시 요청해 주세요.");
        }
        if (state.callsRemaining() == 0) {
            throw new ApiException(ErrorCode.METADATA_LIMIT_REACHED, "품목행의 근거 수집 횟수를 모두 썼습니다.");
        }
        UUID evalRunId = evaluation(lineId, key, targets);
        UUID taskRunId =
                tasks.enqueue(
                        new TaskCommand(
                                "USER_ACTION",
                                key,
                                "EVIDENCE_COLLECT",
                                lineId,
                                buyer,
                                Map.of(
                                        "evalRunId",
                                        evalRunId,
                                        "targets",
                                        targets,
                                        "requestHash",
                                        hash,
                                        "callsRemaining",
                                        state.callsRemaining())));
        return new Accepted(taskRunId, evalRunId, state.callsRemaining());
    }

    /** 끝나지 않은 평가가 있으면 진행 중이다. 보류로 멈춘 작업의 평가도 열려 있다. */
    private State state(UUID lineId) {
        return jdbc.sql(
                        """
                        SELECT 3 - l.meta_agent_calls AS calls_remaining,
                               EXISTS (SELECT 1 FROM venfit.eval_run e WHERE e.tenant_id = l.tenant_id AND e.purchase_request_line_id = l.purchase_request_line_id
                                   AND e.status NOT IN ('DONE', 'FAILED', 'STOPPED')) AS in_progress
                        FROM venfit.purchase_request_line l WHERE l.tenant_id = ? AND l.purchase_request_line_id = ?
                        """)
                .params(access.tenantId(), lineId)
                .query(State.class)
                .single();
    }

    /** 마지막으로 결과를 낸 실행의 조건, 후보, 근거, 최종 판정을 복사한 새 실행. 이전 실행은 고치지 않는다. 대체 모델 재확인은 복사하지 않아 다시 받는다. */
    private UUID evaluation(UUID lineId, String key, List<Target> targets) {
        UUID tenant = access.tenantId();
        UUID previous =
                jdbc.sql(
                                """
                                SELECT eval_run_id FROM venfit.eval_run
                                WHERE tenant_id = ? AND purchase_request_line_id = ? AND status = 'DONE' AND result IS DISTINCT FROM 'LOOKUP_FAILED'
                                ORDER BY created_at DESC, eval_run_id DESC LIMIT 1
                                """)
                        .params(tenant, lineId)
                        .query(UUID.class)
                        .optional()
                        .orElseThrow(RfqLines::notFound);
        // 필수 조건을 확인하지 못했거나 못 맞춘 업체는 근거가 늘면 판정이 바뀔 수 있어 받는다
        int eligible =
                jdbc.sql(
                                """
                                SELECT count(*) FROM venfit.eval_candidate
                                WHERE tenant_id = ? AND eval_run_id = ? AND vendor_id = ANY (?)
                                  AND (status <> 'EXCLUDED' OR exclusion_reason IN ('REQUIRED_UNMET', 'REQUIRED_UNKNOWN'))
                                """)
                        .params(
                                tenant,
                                previous,
                                targets.stream().map(Target::vendorId).toArray(Long[]::new))
                        .query(Integer.class)
                        .single();
        if (eligible != targets.size()) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED, "근거를 보강할 수 없는 업체가 있습니다.", List.of("targets"));
        }
        // 품목행의 request_key는 다른 요청(U-044)과 겹칠 수 없어 앞에 종류를 붙인다
        UUID run =
                jdbc.sql(
                                """
                                INSERT INTO venfit.eval_run (tenant_id, purchase_request_line_id, trigger, parent_run_id, request_key, status, criteria,
                                                             mirror_version, mirror_synced_at, shown_rounds)
                                SELECT tenant_id, purchase_request_line_id, 'EVIDENCE_REQUEST', eval_run_id, ?, 'COLLECTING', criteria,
                                       mirror_version, mirror_synced_at, shown_rounds
                                FROM venfit.eval_run WHERE tenant_id = ? AND eval_run_id = ?
                                RETURNING eval_run_id
                                """)
                        .params("EVIDENCE_COLLECT/" + key, tenant, previous)
                        .query(UUID.class)
                        .single();
        jdbc.sql(
                        """
                        INSERT INTO venfit.eval_candidate (tenant_id, eval_run_id, vendor_id, biz_status, biz_status_as_of, business_reg_no, spec_match,
                            is_existing_supplier, erp_vendor_code, erp_trading_status, trade_snapshot, item_match, status, exclusion_reason, rank,
                            shown_round, reason, reason_evidence_ids)
                        SELECT tenant_id, ?, vendor_id, biz_status, biz_status_as_of, business_reg_no, spec_match,
                            is_existing_supplier, erp_vendor_code, erp_trading_status, trade_snapshot, item_match, status, exclusion_reason, rank,
                            shown_round, reason, reason_evidence_ids
                        FROM venfit.eval_candidate WHERE tenant_id = ? AND eval_run_id = ?
                        """)
                .params(run, tenant, previous)
                .update();
        jdbc.sql(
                        """
                        INSERT INTO venfit.eval_evidence (tenant_id, eval_candidate_id, evidence_ref, source_kind, source_versions, snapshot, saved_at)
                        SELECT e.tenant_id, n.eval_candidate_id, e.evidence_ref, e.source_kind, e.source_versions, e.snapshot, e.saved_at
                        FROM venfit.eval_evidence e
                        JOIN venfit.eval_candidate o ON o.tenant_id = e.tenant_id AND o.eval_candidate_id = e.eval_candidate_id
                        JOIN venfit.eval_candidate n ON n.eval_run_id = ? AND n.vendor_id = o.vendor_id
                        WHERE o.tenant_id = ? AND o.eval_run_id = ?
                        """)
                .params(run, tenant, previous)
                .update();
        jdbc.sql(
                        """
                        INSERT INTO venfit.eval_judgment (tenant_id, eval_candidate_id, criterion_key, round, verdict, judged_by, evidence_ids, applies_to,
                            valid_until, unknown_reason, reason, llm_usage_id, is_final)
                        SELECT j.tenant_id, n.eval_candidate_id, j.criterion_key, j.round, j.verdict, j.judged_by, j.evidence_ids, j.applies_to,
                            j.valid_until, j.unknown_reason, j.reason, j.llm_usage_id, j.is_final
                        FROM venfit.eval_judgment j
                        JOIN venfit.eval_candidate o ON o.tenant_id = j.tenant_id AND o.eval_candidate_id = j.eval_candidate_id
                        JOIN venfit.eval_candidate n ON n.eval_run_id = ? AND n.vendor_id = o.vendor_id
                        WHERE o.tenant_id = ? AND o.eval_run_id = ? AND j.is_final
                        """)
                .params(run, tenant, previous)
                .update();
        return run;
    }

    /** 같은 키로 이미 받은 요청. 남은 횟수도 처음 접수할 때의 값이다. 품목행이나 내용이 다르면 거절한다. */
    private Optional<Accepted> accepted(UUID lineId, String key, String hash) {
        return jdbc.sql(
                        """
                        SELECT task_run_id, payload ->> 'evalRunId' AS eval_run_id, (payload ->> 'callsRemaining')::int AS remaining,
                               purchase_request_line_id = ? AND payload ->> 'requestHash' = ? AS same
                        FROM venfit.task_run WHERE tenant_id = ? AND event_id = ? AND task = 'EVIDENCE_COLLECT'
                        """)
                .params(lineId, hash, access.tenantId(), key)
                .query((rs, i) -> {
                    if (!rs.getBoolean("same")) {
                        throw new ApiException(
                                ErrorCode.IDEMPOTENCY_CONFLICT, "같은 요청 키로 다른 내용을 보냈습니다.");
                    }
                    return new Accepted(
                            rs.getObject("task_run_id", UUID.class),
                            UUID.fromString(rs.getString("eval_run_id")),
                            rs.getInt("remaining"));
                })
                .optional();
    }
}
