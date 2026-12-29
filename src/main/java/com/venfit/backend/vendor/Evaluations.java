package com.venfit.backend.vendor;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.rfq.RfqLines;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** T-13. 업체별 추천 평가를 저장한다. 전체 평가는 T-34가 끝낸다. */
@Service
class Evaluations {

    private static final int SHOWN_PER_ROUND = 5;

    private final JdbcClient jdbc;
    private final Access access;
    private final JsonMapper json;

    Evaluations(JdbcClient jdbc, Access access, JsonMapper json) {
        this.jdbc = jdbc;
        this.access = access;
        this.json = json;
    }

    enum Status {
        CANDIDATE,
        EXCLUDED,
        ELIGIBLE,
        RECOMMENDABLE,
        NOT_RECOMMENDED
    }

    enum Exclusion {
        ITEM_NOT_HANDLED,
        BIZ_NO_INVALID,
        SUSPENDED,
        CLOSED,
        STATUS_UNKNOWN,
        ERP_RESTRICTED,
        ERP_LOOKUP_FAILED,
        REQUIRED_UNMET,
        REQUIRED_UNKNOWN
    }

    enum Trading {
        TRADABLE,
        RESTRICTED,
        UNREGISTERED,
        LOOKUP_FAILED
    }

    enum SpecMatch {
        VERIFIED,
        PARTIAL,
        NOT_MATCHED,
        PENDING
    }

    /** 뒤의 차수가 앞의 판정을 대신한다. */
    enum Round {
        CODE,
        FIRST,
        REJUDGE
    }

    enum Verdict {
        MET,
        UNMET,
        UNKNOWN
    }

    enum Judge {
        CODE,
        LLM
    }

    enum UnknownReason {
        GRAPH_UNAVAILABLE,
        NOT_TRIED,
        NO_RESULT,
        ACCESS_BLOCKED,
        AMBIGUOUS,
        SEARCH_ERROR,
        CONFLICT,
        LIMIT_REACHED
    }

    record ItemMatch(Integer matchedSpecCount, Integer totalSpecCount, List<JsonNode> matches) {}

    record Judgment(
            String criterionKey,
            Round round,
            Boolean isRequired,
            Verdict verdict,
            Judge judgedBy,
            String reason,
            UnknownReason unknownReason,
            JsonNode appliesTo,
            List<String> evidenceIds) {}

    /** exclusionReason과 bizStatus는 에이전트가 본 값이다. 저장하는 값은 백엔드가 다시 정한다. */
    record Evaluation(
            Status status,
            Exclusion exclusionReason,
            Trading erpTradingStatus,
            String businessRegNo,
            String bizStatus,
            Integer rank,
            String reason,
            List<String> reasonEvidenceIds,
            SpecMatch specMatch,
            ItemMatch itemMatch,
            List<Judgment> judgments) {}

    record Saved(UUID evalCandidateId) {}

    /** 평가한 등록번호와 공통 자료의 영업 상태. 번호를 정하지 못했으면 모두 null이다. */
    private record Business(String regNo, String status, OffsetDateTime asOf) {}

    @Transactional
    Saved save(ToolRun run, UUID lineId, UUID evalRunId, long vendorId, Evaluation input) {
        lock(run, lineId, evalRunId);
        validate(input);
        Business business = business(vendorId, input.businessRegNo());
        requireEvidence(lineId, vendorId, input);
        Map<String, Judgment> finals = finals(input.judgments());
        Exclusion exclusion = exclusion(evalRunId, vendorId, input, business, finals);
        if (input.status() == Status.EXCLUDED && exclusion == null) {
            throw invalid("제외할 사유를 확인하지 못했습니다.", "exclusionReason");
        }
        Status status = exclusion == null ? input.status() : Status.EXCLUDED;
        boolean recommended = status == Status.RECOMMENDABLE;
        UUID candidateId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.eval_candidate (tenant_id, eval_run_id, vendor_id, biz_status, biz_status_as_of, business_reg_no, spec_match,
                                    is_existing_supplier, erp_trading_status, item_match, status, exclusion_reason, rank, reason, reason_evidence_ids)
                                VALUES (:tenant, :run, :vendor, :bizStatus, :asOf, :regNo, :specMatch,
                                    CASE :trading WHEN 'UNREGISTERED' THEN false
                                        -- ERP가 답하지 않으면 전에 확인한 거래처 대응으로 정한다
                                        WHEN 'LOOKUP_FAILED' THEN EXISTS (SELECT 1 FROM venfit.tenant_code_map m WHERE m.tenant_id = :tenant AND m.vendor_id = :vendor
                                            AND m.map_kind = 'ERP_VENDOR_CODE' AND m.status = 'CONFIRMED' AND m.deleted_at IS NULL)
                                        ELSE true END,
                                    :trading, :itemMatch::jsonb, :status, :exclusion, :rank, :reason, :evidence)
                                ON CONFLICT (eval_run_id, vendor_id) DO UPDATE SET biz_status = EXCLUDED.biz_status, biz_status_as_of = EXCLUDED.biz_status_as_of,
                                    business_reg_no = EXCLUDED.business_reg_no, spec_match = EXCLUDED.spec_match, is_existing_supplier = EXCLUDED.is_existing_supplier,
                                    erp_trading_status = EXCLUDED.erp_trading_status, item_match = EXCLUDED.item_match, status = EXCLUDED.status,
                                    exclusion_reason = EXCLUDED.exclusion_reason, rank = EXCLUDED.rank, reason = EXCLUDED.reason,
                                    reason_evidence_ids = EXCLUDED.reason_evidence_ids, updated_at = now()
                                RETURNING eval_candidate_id
                                """)
                        .param("tenant", access.tenantId())
                        .param("run", evalRunId)
                        .param("vendor", vendorId)
                        .param("bizStatus", business.status())
                        .param("asOf", business.asOf())
                        .param("regNo", business.regNo())
                        .param("specMatch", input.specMatch().name())
                        .param("trading", input.erpTradingStatus().name())
                        .param("itemMatch", json.writeValueAsString(input.itemMatch()))
                        .param("status", status.name())
                        .param("exclusion", exclusion == null ? null : exclusion.name())
                        .param("rank", recommended ? input.rank() : null)
                        .param("reason", input.reason())
                        .param("evidence", input.reasonEvidenceIds().toArray(String[]::new))
                        .query(UUID.class)
                        .single();
        replaceJudgments(candidateId, input.judgments(), finals);
        // 평가를 잠근 채로 세므로 동시에 저장해도 넘지 않는다
        if (recommended
                && input.rank() <= SHOWN_PER_ROUND
                && topRanked(evalRunId) > SHOWN_PER_ROUND) {
            throw invalid("5위 이내 추천은 5곳까지입니다. 여섯 번째 업체부터는 순위를 6 이상으로 저장해 주세요.", "rank");
        }
        showTopRanked(evalRunId);
        jdbc.sql(
                        """
                        UPDATE venfit.eval_run SET fallback_ack_by = NULL, fallback_ack_at = NULL, updated_at = now(),
                            shown_rounds = (SELECT COALESCE(max(shown_round), 0) FROM venfit.eval_candidate WHERE eval_run_id = :run)
                        WHERE eval_run_id = :run
                        """)
                .param("run", evalRunId)
                .update();
        return new Saved(candidateId);
    }

    /** T-34와 같은 순서(실행, 평가)로 잠근다. 먼저 끝났으면 저장하지 않고, 저장 중이면 T-34가 기다린다. */
    private void lock(ToolRun run, UUID lineId, UUID evalRunId) {
        String runStatus =
                jdbc.sql(
                                "SELECT status FROM venfit.task_run WHERE tenant_id = ? AND task_run_id = ? AND payload ->> 'evalRunId' = ? FOR SHARE")
                        .params(access.tenantId(), run.taskRunId(), evalRunId.toString())
                        .query(String.class)
                        .optional()
                        .orElseThrow(RfqLines::notFound);
        String evalStatus =
                jdbc.sql(
                                "SELECT status FROM venfit.eval_run WHERE tenant_id = ? AND eval_run_id = ? AND purchase_request_line_id = ? FOR UPDATE")
                        .params(access.tenantId(), evalRunId, lineId)
                        .query(String.class)
                        .optional()
                        .orElseThrow(RfqLines::notFound);
        if (!"RUNNING".equals(runStatus)
                || Set.of("DONE", "FAILED", "STOPPED").contains(evalStatus)) {
            throw new ApiException(ErrorCode.ACTION_NOT_ALLOWED, "이미 끝난 평가에는 저장할 수 없습니다.");
        }
    }

    private void validate(Evaluation e) {
        require(e.status(), "status");
        require(e.erpTradingStatus(), "erpTradingStatus");
        require(e.specMatch(), "specMatch");
        require(e.reasonEvidenceIds(), "reasonEvidenceIds");
        requireText(e.reason(), "reason");
        if (e.status() == Status.RECOMMENDABLE && e.rank() == null
                || e.rank() != null && e.rank() < 1) {
            throw invalid("rank");
        }
        ItemMatch items = e.itemMatch();
        if (items == null
                || items.matchedSpecCount() == null
                || items.totalSpecCount() == null
                || items.matches() == null
                || items.matchedSpecCount() < 0
                || items.matchedSpecCount() > items.totalSpecCount()) {
            throw invalid("itemMatch");
        }
        require(e.judgments(), "judgments");
        var seen = new HashSet<List<Object>>();
        for (Judgment j : e.judgments()) {
            require(j, "judgments");
            requireText(j.criterionKey(), "judgments.criterionKey");
            require(j.round(), "judgments.round");
            require(j.isRequired(), "judgments.isRequired");
            require(j.verdict(), "judgments.verdict");
            require(j.judgedBy(), "judgments.judgedBy");
            requireText(j.reason(), "judgments.reason");
            require(j.evidenceIds(), "judgments.evidenceIds");
            if ((j.verdict() == Verdict.UNKNOWN) != (j.unknownReason() != null)) {
                throw invalid("judgments.unknownReason");
            }
            if (!seen.add(List.of(j.criterionKey(), j.round()))) {
                throw invalid("judgments.round");
            }
        }
        // PostgreSQL의 글자와 jsonb에는 NUL을 넣을 수 없다
        if (json.writeValueAsString(e).contains("\\u0000")) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "입력값을 확인해 주세요.");
        }
    }

    /** 추천과 충족·미충족 판정에는 근거가 있어야 하고, 적은 근거는 모두 이 업체의 것이어야 한다. */
    private void requireEvidence(UUID lineId, long vendorId, Evaluation e) {
        if (e.status() == Status.RECOMMENDABLE && e.reasonEvidenceIds().isEmpty()) {
            throw noEvidence("reasonEvidenceIds");
        }
        if (e.judgments().stream()
                .anyMatch(j -> j.verdict() != Verdict.UNKNOWN && j.evidenceIds().isEmpty())) {
            throw noEvidence("judgments.evidenceIds");
        }
        if (!usable(lineId, vendorId, e.reasonEvidenceIds())) {
            throw noEvidence("reasonEvidenceIds");
        }
        if (!usable(
                lineId,
                vendorId,
                e.judgments().stream().flatMap(j -> j.evidenceIds().stream()).toList())) {
            throw noEvidence("judgments.evidenceIds");
        }
    }

    /**
     * 공통 근거는 이 업체의 자료에 쓰인 것, 고객사 근거는 이 고객사가 이 업체에서 얻은 관측 중 이 구매요청에 다시 쓸 수 있는 것만 쓴다. 정의 판본이나 수집 출처를
     * 모르는 관측은 쓰지 않는다.
     */
    private boolean usable(UUID lineId, long vendorId, List<String> evidenceIds) {
        if (evidenceIds.stream().anyMatch(Objects::isNull)) {
            return false;
        }
        Set<String> ids = new HashSet<>(evidenceIds);
        return ids.isEmpty()
                || jdbc.sql(
                                        """
                                        SELECT count(*) FROM (
                                            SELECT e.evidence_id::text FROM common_mirror.evidence e WHERE e.evidence_id::text IN (:ids) AND (
                                                EXISTS (SELECT 1 FROM common_mirror.vendor x WHERE x.vendor_id = :vendor AND x.evidence_id = e.evidence_id)
                                                OR EXISTS (SELECT 1 FROM common_mirror.business_registration x WHERE x.vendor_id = :vendor AND x.evidence_id = e.evidence_id)
                                                OR EXISTS (SELECT 1 FROM common_mirror.business_status x JOIN common_mirror.business_registration b USING (registration_no)
                                                           WHERE b.vendor_id = :vendor AND x.evidence_id = e.evidence_id)
                                                OR EXISTS (SELECT 1 FROM common_mirror.site x WHERE x.vendor_id = :vendor AND x.evidence_id = e.evidence_id)
                                                OR EXISTS (SELECT 1 FROM common_mirror.site_capability x JOIN common_mirror.site s USING (site_id)
                                                           WHERE s.vendor_id = :vendor AND x.evidence_id = e.evidence_id)
                                                OR EXISTS (SELECT 1 FROM common_mirror.certification x WHERE x.vendor_id = :vendor AND x.evidence_id = e.evidence_id
                                                           AND (x.valid_from IS NULL OR x.valid_from <= (now() AT TIME ZONE 'Asia/Seoul')::date)
                                                           AND (x.valid_until IS NULL OR x.valid_until >= (now() AT TIME ZONE 'Asia/Seoul')::date))
                                                OR EXISTS (SELECT 1 FROM common_mirror.financial_record x WHERE x.vendor_id = :vendor AND x.evidence_id = e.evidence_id)
                                                OR EXISTS (SELECT 1 FROM common_mirror.supply_relation x WHERE x.vendor_id = :vendor AND x.evidence_id = e.evidence_id)
                                                OR EXISTS (SELECT 1 FROM common_mirror.metadata_fact x WHERE x.vendor_id = :vendor AND x.evidence_id = e.evidence_id
                                                           AND (x.valid_from IS NULL OR x.valid_from <= (now() AT TIME ZONE 'Asia/Seoul')::date)
                                                           AND (x.valid_until IS NULL OR x.valid_until >= (now() AT TIME ZONE 'Asia/Seoul')::date)
                                                           AND (x.reuse_until IS NULL OR x.reuse_until > now()))
                                                -- 같은 게시 품목을 여러 업체가 공급할 수 있어 품목 근거는 규격에 쓰인 것만 함께 쓴다
                                                OR EXISTS (SELECT 1 FROM common_mirror.product_spec x JOIN common_mirror.supply_relation r USING (listing_item_id)
                                                           WHERE r.vendor_id = :vendor AND x.evidence_id = e.evidence_id))
                                            UNION
                                            SELECT l.evidence_id::text FROM venfit.local_evidence l JOIN venfit.vendor_meta m USING (tenant_id, evidence_id)
                                            WHERE l.tenant_id = :tenant AND m.vendor_id = :vendor AND l.evidence_id::text IN (:ids)
                                              AND (m.valid_until IS NULL OR m.valid_until >= (now() AT TIME ZONE 'Asia/Seoul')::date)
                                              AND m.revoked_at IS NULL AND m.meta_version IS NOT NULL
                                              AND (m.collection_origin = 'CUSTOMER' OR m.collection_origin = 'REQUEST' AND m.reuse_pr_id =
                                                  (SELECT purchase_request_id FROM venfit.purchase_request_line WHERE purchase_request_line_id = :line))) usable
                                        """)
                                .param("ids", ids)
                                .param("line", lineId)
                                .param("vendor", vendorId)
                                .param("tenant", access.tenantId())
                                .query(Integer.class)
                                .single()
                        == ids.size();
    }

    /** 번호를 받았으면 이 업체의 것인지 확인하고, 안 받았으면 등록번호가 하나일 때만 쓴다. */
    private Business business(long vendorId, String given) {
        List<Business> all =
                jdbc.sql(
                                """
                                SELECT b.registration_no AS reg_no, s.status_name AS status, s.checked_at AS as_of
                                FROM common_mirror.vendor v LEFT JOIN common_mirror.business_registration b USING (vendor_id)
                                LEFT JOIN LATERAL (SELECT status_name, checked_at FROM common_mirror.business_status x WHERE x.registration_no = b.registration_no
                                                   ORDER BY checked_at DESC, business_status_id DESC LIMIT 1) s ON true
                                WHERE v.vendor_id = ?
                                """)
                        .param(vendorId)
                        .query(Business.class)
                        .list();
        if (all.isEmpty()) {
            throw RfqLines.notFound();
        }
        if (given == null) {
            return all.size() == 1 ? all.getFirst() : new Business(null, null, null);
        }
        String regNo = given.strip().replace("-", "");
        return all.stream()
                .filter(b -> regNo.equals(b.regNo()))
                .findFirst()
                .orElseThrow(() -> invalid("이 업체의 사업자등록번호가 아닙니다.", "businessRegNo"));
    }

    /** 기본 적격성은 언제나 보고, 거래 제한과 필수 조건은 평가를 마친 결과에만 적용한다. ERP 미등록은 제외 사유가 아니다. */
    private Exclusion exclusion(
            UUID evalRunId,
            long vendorId,
            Evaluation e,
            Business business,
            Map<String, Judgment> finals) {
        if (e.specMatch() == SpecMatch.NOT_MATCHED || !suppliesAnything(vendorId)) {
            return Exclusion.ITEM_NOT_HANDLED;
        }
        Exclusion closed = businessExclusion(business);
        if (closed != null) {
            return closed;
        }
        if (e.status() == Status.CANDIDATE || e.status() == Status.ELIGIBLE) {
            return null;
        }
        if (e.erpTradingStatus() == Trading.RESTRICTED) {
            return Exclusion.ERP_RESTRICTED;
        }
        if (e.erpTradingStatus() == Trading.LOOKUP_FAILED) {
            return Exclusion.ERP_LOOKUP_FAILED;
        }
        // 에이전트가 필수가 아니라고 해도 평가 조건에 필수로 적혀 있으면 필수다
        List<Verdict> required =
                Stream.concat(
                                requiredKeys(evalRunId).stream(),
                                e.judgments().stream()
                                        .filter(Judgment::isRequired)
                                        .map(Judgment::criterionKey))
                        .distinct()
                        .map(finals::get)
                        .map(j -> j == null ? Verdict.UNKNOWN : j.verdict())
                        .toList();
        if (required.contains(Verdict.UNMET)) {
            return Exclusion.REQUIRED_UNMET;
        }
        return required.contains(Verdict.UNKNOWN) ? Exclusion.REQUIRED_UNKNOWN : null;
    }

    /** 국세청 상태를 확인한 번호는 그 상태를 따르고, 상태가 없으면 번호가 틀린 것과 미확인을 나눈다. */
    private static Exclusion businessExclusion(Business business) {
        String status = business.status() == null ? "" : business.status().strip();
        if ("계속사업자".equals(status)) {
            return null;
        }
        if (status.startsWith("휴업")) {
            return Exclusion.SUSPENDED;
        }
        if (status.startsWith("폐업")) {
            return Exclusion.CLOSED;
        }
        return business.regNo() != null && !validRegNo(business.regNo())
                ? Exclusion.BIZ_NO_INVALID
                : Exclusion.STATUS_UNKNOWN;
    }

    /** 사업자등록번호의 마지막 자리는 앞 아홉 자리로 계산한 검증 번호다. */
    static boolean validRegNo(String regNo) {
        int[] weights = {1, 3, 7, 1, 3, 7, 1, 3, 5};
        int sum = (regNo.charAt(8) - '0') * 5 / 10;
        for (int i = 0; i < weights.length; i++) {
            sum += (regNo.charAt(i) - '0') * weights[i];
        }
        return (10 - sum % 10) % 10 == regNo.charAt(9) - '0' && !"0000000000".equals(regNo);
    }

    /** shortcut: 공급 품목이 하나도 없는 업체만 가린다. itemMatch.matches의 형식이 명세에 정해지면 품목별로 대조한다 */
    private boolean suppliesAnything(long vendorId) {
        return jdbc.sql(
                        "SELECT EXISTS (SELECT 1 FROM common_mirror.supply_relation WHERE vendor_id = ?)")
                .param(vendorId)
                .query(Boolean.class)
                .single();
    }

    private List<String> requiredKeys(UUID evalRunId) {
        return jdbc.sql(
                        """
                        SELECT COALESCE(c ->> 'criterionKey', c ->> 'key') FROM venfit.eval_run r CROSS JOIN LATERAL jsonb_array_elements(
                            CASE WHEN jsonb_typeof(r.criteria) = 'array' THEN r.criteria ELSE '[]'::jsonb END) c
                        WHERE r.eval_run_id = ? AND COALESCE((c ->> 'isRequired')::boolean, c ->> 'importance' = 'REQUIRED', false)
                        """)
                .param(evalRunId)
                .query(String.class)
                .list();
    }

    /** 조건별 최종 판정. 코드가 가린 충족·미충족은 LLM이 뒤집지 못하고, 나머지는 마지막 차수를 따른다. */
    private static Map<String, Judgment> finals(List<Judgment> judgments) {
        Comparator<Judgment> order =
                Comparator.comparing((Judgment j) ->
                                j.judgedBy() == Judge.CODE && j.verdict() != Verdict.UNKNOWN)
                        .thenComparing(Judgment::round);
        var finals = new HashMap<String, Judgment>();
        judgments.forEach(
                j -> finals.merge(j.criterionKey(), j, (a, b) -> order.compare(a, b) > 0 ? a : b));
        return finals;
    }

    private void replaceJudgments(
            UUID candidateId, List<Judgment> judgments, Map<String, Judgment> finals) {
        jdbc.sql("DELETE FROM venfit.eval_judgment WHERE eval_candidate_id = ?")
                .param(candidateId)
                .update();
        for (Judgment j : judgments) {
            jdbc.sql(
                            """
                            INSERT INTO venfit.eval_judgment (tenant_id, eval_candidate_id, criterion_key, round, verdict, judged_by, evidence_ids, applies_to, unknown_reason, reason, is_final)
                            VALUES (:tenant, :candidate, :key, :round, :verdict, :judgedBy, :evidence, :appliesTo::jsonb, :unknown, :reason, :final)
                            """)
                    .param("tenant", access.tenantId())
                    .param("candidate", candidateId)
                    .param("key", j.criterionKey())
                    .param("round", j.round().name())
                    .param("verdict", j.verdict().name())
                    .param("judgedBy", j.judgedBy().name())
                    .param("evidence", j.evidenceIds().toArray(String[]::new))
                    .param("appliesTo", j.appliesTo() == null ? null : j.appliesTo().toString())
                    .param("unknown", j.unknownReason() == null ? null : j.unknownReason().name())
                    .param("reason", j.reason())
                    .param("final", finals.get(j.criterionKey()) == j)
                    .update();
        }
    }

    private int topRanked(UUID evalRunId) {
        return jdbc.sql(
                        "SELECT count(*) FROM venfit.eval_candidate WHERE eval_run_id = ? AND status = 'RECOMMENDABLE' AND rank <= ?")
                .params(evalRunId, SHOWN_PER_ROUND)
                .query(Integer.class)
                .single();
    }

    /** 상위 업체가 제외되면 다음 순위가 올라오도록 저장할 때마다 다시 정한다. 순위가 같으면 업체 번호순이다. */
    private void showTopRanked(UUID evalRunId) {
        // shortcut: 회차는 최초 제시(1)만 정한다. 추가 후보(U-043)를 만들 때 그 실행의 회차를 받는다
        jdbc.sql(
                        """
                        UPDATE venfit.eval_candidate c SET shown_round = n.shown_round, updated_at = now()
                        FROM (SELECT eval_candidate_id, CASE WHEN status = 'RECOMMENDABLE'
                                  AND row_number() OVER (PARTITION BY status = 'RECOMMENDABLE' ORDER BY rank, vendor_id) <= ? THEN 1 END AS shown_round
                              FROM venfit.eval_candidate WHERE eval_run_id = ?) n
                        WHERE c.eval_candidate_id = n.eval_candidate_id AND c.shown_round IS DISTINCT FROM n.shown_round
                        """)
                .params(SHOWN_PER_ROUND, evalRunId)
                .update();
    }

    private static void require(Object value, String field) {
        if (value == null) {
            throw invalid(field);
        }
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw invalid(field);
        }
    }

    private static ApiException invalid(String field) {
        return invalid("입력값을 확인해 주세요.", field);
    }

    private static ApiException invalid(String message, String field) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, message, List.of(field));
    }

    private static ApiException noEvidence(String field) {
        return new ApiException(
                ErrorCode.EVIDENCE_REQUIRED, "이 업체의 유효한 근거가 필요합니다.", List.of(field));
    }
}
