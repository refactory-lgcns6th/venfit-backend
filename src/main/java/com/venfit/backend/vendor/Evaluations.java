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
import java.util.LinkedHashSet;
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

    /** evidence()가 공통 자료에 붙이는 항목 코드. 관측의 코드는 정해진 목록이 없어 보낸 근거에서 찾는다. */
    private static final Set<String> ITEM_CODES =
            Set.of(
                    "company_name",
                    "business_no",
                    "business_status",
                    "headquarters_address",
                    "site_address",
                    "manufacturing_process",
                    "processable_material",
                    "production_equipment_type",
                    "production_equipment_spec",
                    "inspection_equipment",
                    "management_certification",
                    "product_certification",
                    "revenue",
                    "operating_profit",
                    "total_assets",
                    "total_liabilities",
                    "total_equity",
                    "supply_kind",
                    "product_spec");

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

    /** 평가한 등록번호와 공통 자료의 영업 상태, 공급 품목이 있는지. 번호를 정하지 못했으면 번호와 상태가 null이다. */
    private record Business(
            String regNo, String status, OffsetDateTime asOf, boolean suppliesAnything) {}

    /**
     * 인증은 기한이 남아도 지금 효력을 알 수 없다(UNCONFIRMED). 만료는 공통 자료의 인증에서만 확인한다. 평가한 등록번호를 정하지 못하면 등록번호와 영업 상태가
     * 어느 번호의 것인지 모른다(AMBIGUOUS).
     */
    private enum Effect {
        VALID,
        EXPIRED,
        UNCONFIRMED,
        AMBIGUOUS
    }

    /** 판정의 appliesTo이면 null은 적지 않은 값이고, 둘 다 null이면 업체 전체다. */
    private record Scope(String productModelRef, String siteRef) {}

    /** 모델·사업장이 둘 다 null이면 scopeKnown일 때만 업체 전체의 자료다. */
    private record Item(
            String code,
            boolean hasValue,
            Effect effect,
            boolean scopeKnown,
            String productModelRef,
            String siteRef) {}

    /** 저장할 때의 근거. 한 근거에 여러 항목이 있을 수 있어 효력은 항목마다 둔다(effects는 Item의 JSON 배열). */
    private record Evidence(
            String id,
            String effects,
            String sourceKind,
            String evidenceRef,
            String sourceVersions,
            String snapshot) {}

    /** 한 SQL로 읽은 것이라 서로 같은 시점의 값이다. */
    private record Mirror(Business business, List<Evidence> evidence) {}

    @Transactional
    Saved save(ToolRun run, UUID lineId, UUID evalRunId, long vendorId, Evaluation input) {
        lock(run, lineId, evalRunId);
        validate(input);
        Mirror mirror = mirror(lineId, vendorId, input);
        Business business = mirror.business();
        Map<String, String> metaCodes = metaCodes(evalRunId);
        // 없는 키를 받으면 키를 틀리게 보내 항목 대조를 피할 수 있다. 조건이 아직 채워지지 않은 평가는 대조할 것이 없다
        if (!metaCodes.isEmpty()
                && !input.judgments().stream()
                        .allMatch(j -> metaCodes.containsKey(j.criterionKey()))) {
            throw invalid("judgments.criterionKey");
        }
        requireEvidence(input, mirror.evidence(), metaCodes);
        Map<String, Judgment> finals = finals(input.judgments());
        Exclusion exclusion = exclusion(evalRunId, input, business, finals);
        if (input.status() == Status.EXCLUDED && exclusion == null) {
            throw invalid("제외할 사유를 확인하지 못했습니다.", "status");
        }
        Status status = exclusion == null ? input.status() : Status.EXCLUDED;
        boolean recommended = status == Status.RECOMMENDABLE;
        UUID candidateId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.eval_candidate (tenant_id, eval_run_id, vendor_id, biz_status, biz_status_as_of, business_reg_no, spec_match,
                                    is_existing_supplier, erp_trading_status, item_match, status, exclusion_reason, rank, reason)
                                VALUES (:tenant, :run, :vendor, :bizStatus, :asOf, :regNo, :specMatch,
                                    CASE :trading WHEN 'UNREGISTERED' THEN false
                                        -- ERP가 답하지 않으면 전에 확인한 거래처 대응으로 정한다
                                        WHEN 'LOOKUP_FAILED' THEN EXISTS (SELECT 1 FROM venfit.tenant_code_map m WHERE m.tenant_id = :tenant AND m.vendor_id = :vendor
                                            AND m.map_kind = 'ERP_VENDOR_CODE' AND m.status = 'CONFIRMED' AND m.deleted_at IS NULL)
                                        ELSE true END,
                                    :trading, :itemMatch::jsonb, :status, :exclusion, :rank, :reason)
                                ON CONFLICT (eval_run_id, vendor_id) DO UPDATE SET biz_status = EXCLUDED.biz_status, biz_status_as_of = EXCLUDED.biz_status_as_of,
                                    business_reg_no = EXCLUDED.business_reg_no, spec_match = EXCLUDED.spec_match, is_existing_supplier = EXCLUDED.is_existing_supplier,
                                    erp_trading_status = EXCLUDED.erp_trading_status, item_match = EXCLUDED.item_match, status = EXCLUDED.status,
                                    exclusion_reason = EXCLUDED.exclusion_reason, rank = EXCLUDED.rank, reason = EXCLUDED.reason, updated_at = now()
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
                        .query(UUID.class)
                        .single();
        Map<String, String> refs = saveEvidence(candidateId, mirror.evidence());
        jdbc.sql(
                        "UPDATE venfit.eval_candidate SET reason_evidence_ids = ? WHERE eval_candidate_id = ?")
                .params(refs(input.reasonEvidenceIds(), refs), candidateId)
                .update();
        replaceJudgments(candidateId, input.judgments(), finals, refs);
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
            scope(j.appliesTo());
        }
        // PostgreSQL의 글자와 jsonb에는 NUL을 넣을 수 없다
        String serialized = json.writeValueAsString(e);
        if (serialized.contains("\\u0000")) {
            JsonNode body = json.readTree(serialized);
            Set<String> fields = new LinkedHashSet<>();
            nulFields(body, fields, "itemMatch", "judgments");
            nulFields(body.path("itemMatch"), fields);
            for (JsonNode judgment : body.path("judgments")) {
                nulFields(judgment, fields);
            }
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED, "입력값을 확인해 주세요.", List.copyOf(fields));
        }
    }

    private static void nulFields(JsonNode node, Set<String> fields, String... nested) {
        var skip = Set.of(nested);
        node.properties()
                .forEach(property -> {
                    if (!skip.contains(property.getKey())
                            && property.getValue().toString().contains("\\u0000")) {
                        fields.add(property.getKey());
                    }
                });
    }

    /** 추천과 충족·미충족 판정에는 근거가 있어야 하고, 적은 근거는 모두 이 업체의 것이어야 한다. */
    private void requireEvidence(
            Evaluation e, List<Evidence> evidence, Map<String, String> metaCodes) {
        if (e.status() == Status.RECOMMENDABLE && e.reasonEvidenceIds().isEmpty()) {
            throw noEvidence("reasonEvidenceIds");
        }
        if (e.judgments().stream()
                .anyMatch(j -> j.verdict() != Verdict.UNKNOWN && j.evidenceIds().isEmpty())) {
            throw noEvidence("judgments.evidenceIds");
        }
        if (e.reasonEvidenceIds().contains(null)) {
            throw noEvidence("reasonEvidenceIds");
        }
        if (e.judgments().stream().anyMatch(j -> j.evidenceIds().contains(null))) {
            throw noEvidence("judgments.evidenceIds");
        }
        Map<String, List<Item>> items = new HashMap<>();
        for (Evidence x : evidence) {
            items.put(x.id(), List.of(json.readValue(x.effects(), Item[].class)));
        }
        // 추천 이유에는 항목과 적용 범위가 없어, 범위를 아는 자료 중 인증 말고 쓸 수 있는 것이 하나는 있는지만 본다
        if (!e.reasonEvidenceIds().stream()
                .allMatch(id ->
                        items.getOrDefault(id, List.of()).stream()
                                .anyMatch(i ->
                                        i.hasValue()
                                                && i.scopeKnown()
                                                && (i.effect() == Effect.VALID
                                                        || i.effect() == Effect.AMBIGUOUS)))) {
            throw noEvidence("reasonEvidenceIds");
        }
        if (!e.judgments().stream()
                .allMatch(j -> supported(j, metaCodes.get(j.criterionKey()), items))) {
            throw noEvidence("judgments.evidenceIds");
        }
    }

    /**
     * 조건에 metaCode가 있으면 그 항목의 자료로만 본다. 없으면 조건 키가 항목 코드일 때 그 항목의 자료로만, 아니면 근거의 자료 전부로 본다. 그중 판정의 적용
     * 범위와 같은 자료만 쓰고, 범위를 모르는 자료는 미확인 판정에만 쓴다. 효력이 섞여 무엇으로 판정했는지 모르면 충족·미충족의 근거로 쓰지 않는다.
     */
    private static boolean supported(Judgment j, String metaCode, Map<String, List<Item>> items) {
        String code = metaCode == null ? j.criterionKey() : metaCode;
        boolean byCode =
                metaCode != null
                        || ITEM_CODES.contains(code)
                        || j.evidenceIds().stream()
                                .flatMap(id -> items.getOrDefault(id, List.of()).stream())
                                .anyMatch(i -> code.equals(i.code()));
        boolean unknown = j.verdict() == Verdict.UNKNOWN;
        Scope scope = scope(j.appliesTo());
        for (String id : j.evidenceIds()) {
            List<Item> all = items.getOrDefault(id, List.of());
            List<Item> same = all.stream().filter(i -> code.equals(i.code())).toList();
            Set<Effect> effects = new HashSet<>();
            (metaCode == null && unknown && same.isEmpty() || !byCode ? all : same)
                    .stream()
                            .filter(i ->
                                    i.scopeKnown()
                                            ? scope.equals(
                                                    new Scope(i.productModelRef(), i.siteRef()))
                                            : unknown)
                            .filter(i -> unknown || i.hasValue() && i.effect() != Effect.AMBIGUOUS)
                            .forEach(i -> effects.add(i.effect()));
            boolean ok =
                    unknown
                            ? !Set.of(Effect.EXPIRED).containsAll(effects)
                            : effects.equals(Set.of(Effect.VALID))
                                    || j.verdict() == Verdict.UNMET
                                            && effects.equals(Set.of(Effect.EXPIRED));
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    /** 업체 전체는 appliesTo를 생략해 나타내므로 빈 객체는 받지 않는다. 모르는 필드를 버리면 범위가 넓어져 거절한다. */
    private static Scope scope(JsonNode appliesTo) {
        if (appliesTo == null || appliesTo.isNull()) {
            return new Scope(null, null);
        }
        if (!appliesTo.isObject()
                || !Set.of("productModelRef", "siteRef").containsAll(appliesTo.propertyNames())) {
            throw invalid("judgments.appliesTo");
        }
        var scope =
                new Scope(
                        ref(appliesTo.get("productModelRef"), "(product|listing_item):[0-9]+"),
                        ref(appliesTo.get("siteRef"), "[0-9]+"));
        if (scope.productModelRef() == null && scope.siteRef() == null) {
            throw invalid("judgments.appliesTo");
        }
        return scope;
    }

    private static String ref(JsonNode value, String format) {
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isString() || !value.asString().matches(format)) {
            throw invalid("judgments.appliesTo");
        }
        return value.asString();
    }

    /**
     * 번호를 받았으면 이 업체의 것인지 확인하고, 안 받았으면 등록번호가 하나일 때만 쓴다. 저장하는 영업 상태와 근거가 어긋나지 않도록 한 SQL로 함께 읽는다.
     *
     * <p>공통 근거는 이 업체의 자료에 쓰인 것, 고객사 근거는 이 고객사가 이 업체에서 얻은 관측 중 이 구매요청에 다시 쓸 수 있는 것만 쓴다. 정의 판본이나 수집
     * 출처를 모르는 관측은 쓰지 않는다. 관측은 기한이 지나면 지금 효력을 알 수 없어 뺀다. 등록번호와 영업 상태는 평가한 번호(정하지 못했으면 이 업체의 모든 번호)의
     * 것만, 상태는 번호마다 최신 것만 쓴다.
     */
    private Mirror mirror(UUID lineId, long vendorId, Evaluation e) {
        String given =
                e.businessRegNo() == null ? null : e.businessRegNo().strip().replace("-", "");
        String[] ids =
                Stream.concat(
                                e.reasonEvidenceIds().stream(),
                                e.judgments().stream().flatMap(j -> j.evidenceIds().stream()))
                        .toArray(String[]::new);
        List<Mirror> rows =
                jdbc.sql(
                                """
                                WITH numbers AS (
                                    SELECT b.registration_no, b.evidence_id, s.status_name, s.checked_at, s.evidence_id AS status_evidence_id,
                                           CASE WHEN :given::text IS NULL AND count(*) OVER () > 1 THEN 'AMBIGUOUS' ELSE 'VALID' END AS effect
                                    FROM common_mirror.business_registration b
                                    LEFT JOIN LATERAL (SELECT * FROM common_mirror.business_status x WHERE x.registration_no = b.registration_no
                                                       ORDER BY checked_at DESC, business_status_id DESC LIMIT 1) s ON true
                                    WHERE b.vendor_id = :vendor AND b.registration_no = COALESCE(:given, b.registration_no)
                                ), facts (kind, id, code, value, valid_from, valid_until, meta_version, checked_at, effect,
                                        scope_known, listing_item_id, product_id, product_ref, site_ref) AS (
                                    SELECT 'BASE', evidence_id::text, 'company_name', to_jsonb(vendor_name), NULL::date, NULL::date, NULL::int, NULL::timestamptz, 'VALID', true, NULL::bigint, NULL::bigint, NULL::text, NULL::text
                                    FROM common_mirror.vendor WHERE vendor_id = :vendor
                                    UNION ALL
                                    SELECT 'BASE', evidence_id::text, 'business_no', to_jsonb(registration_no), NULL, NULL, NULL, NULL, effect, true, NULL, NULL, NULL, NULL FROM numbers
                                    UNION ALL
                                    SELECT 'BASE', status_evidence_id::text, 'business_status', to_jsonb(status_name), NULL, NULL, NULL, checked_at, effect, true, NULL, NULL, NULL, NULL FROM numbers
                                    UNION ALL
                                    SELECT 'BASE', evidence_id::text, CASE WHEN is_head_office THEN 'headquarters_address' ELSE 'site_address' END, to_jsonb(address),
                                           NULL, NULL, NULL, NULL, 'VALID', true, NULL, NULL, NULL, site_id::text
                                    FROM common_mirror.site WHERE vendor_id = :vendor
                                    UNION ALL
                                    SELECT 'BASE', x.evidence_id::text, c.code, to_jsonb(c.value), NULL, NULL, NULL, NULL, 'VALID', true, NULL, NULL, NULL, site_id::text
                                    FROM common_mirror.site_capability x JOIN common_mirror.site s USING (site_id)
                                    CROSS JOIN LATERAL (VALUES ('manufacturing_process', x.process_name), ('processable_material', x.processable_material),
                                        ('production_equipment_type', x.equipment_type), ('production_equipment_spec', x.equipment_spec),
                                        ('inspection_equipment', x.inspection_equipment)) c (code, value)
                                    WHERE s.vendor_id = :vendor
                                    UNION ALL
                                    SELECT 'BASE', evidence_id::text,
                                           CASE WHEN listing_item_id IS NULL AND product_id IS NULL THEN 'management_certification' ELSE 'product_certification' END,
                                           jsonb_build_object('type', certification_type, 'name', certification_name, 'certificateNo', certificate_no),
                                           valid_from, valid_until, NULL, NULL, CASE WHEN valid_until < (now() AT TIME ZONE 'Asia/Seoul')::date
                                                AND num_nonnulls(listing_item_id, product_id, site_id) > 0 THEN 'EXPIRED' ELSE 'UNCONFIRMED' END,
                                           -- 모델·사업장이 비어 있어도 업체 전체의 인증이라는 뜻이 아니다
                                           num_nonnulls(listing_item_id, product_id, site_id) > 0, listing_item_id, product_id, NULL, site_id::text
                                    FROM common_mirror.certification WHERE vendor_id = :vendor AND (valid_from IS NULL OR valid_from <= (now() AT TIME ZONE 'Asia/Seoul')::date)
                                    UNION ALL
                                    SELECT 'BASE', x.evidence_id::text, c.code,
                                           CASE WHEN c.amount IS NOT NULL THEN
                                               jsonb_build_object('amount', c.amount, 'unit', x.amount_unit, 'periodStart', x.period_start, 'periodEnd', x.period_end) END,
                                           NULL, NULL, NULL, NULL, 'VALID', true, NULL, NULL, NULL, NULL
                                    FROM common_mirror.financial_record x
                                    CROSS JOIN LATERAL (VALUES ('revenue', x.revenue), ('operating_profit', x.operating_profit), ('total_assets', x.total_assets),
                                        ('total_liabilities', x.total_liabilities), ('total_equity', x.total_equity)) c (code, amount)
                                    WHERE x.vendor_id = :vendor
                                    UNION ALL
                                    SELECT 'BASE', evidence_id::text, 'supply_kind', to_jsonb(role_code), NULL, NULL, NULL, NULL, 'VALID', true, listing_item_id, NULL, NULL, site_id::text
                                    FROM common_mirror.supply_relation WHERE vendor_id = :vendor
                                    UNION ALL
                                    SELECT 'BASE', m.evidence_id::text, meta_code, value, valid_from, valid_until, meta_version, m.checked_at,
                                           CASE WHEN meta_code IN ('management_certification', 'product_certification') THEN 'UNCONFIRMED' ELSE COALESCE(n.effect, 'VALID') END,
                                           -- shortcut: 어느 법인인지 적는 열이 없어 법인의 자료는 범위를 모르는 것으로 본다. 열이 생기면 평가 대상과 대조한다
                                           CASE subject_type WHEN 'vendor' THEN true WHEN 'corporation' THEN false WHEN 'registered_business' THEN n.registration_no IS NOT NULL
                                               WHEN 'site' THEN site_id IS NOT NULL WHEN 'item' THEN num_nonnulls(listing_item_id, product_id) > 0
                                               ELSE num_nonnulls(listing_item_id, product_id, site_id) > 0 END,
                                           listing_item_id, product_id, NULL, site_id::text
                                    FROM common_mirror.metadata_fact m LEFT JOIN numbers n ON subject_type = 'registered_business' AND n.registration_no = m.registration_no
                                    WHERE vendor_id = :vendor AND (subject_type <> 'registered_business' OR m.registration_no IS NULL OR n.registration_no IS NOT NULL)
                                      AND (valid_from IS NULL OR valid_from <= (now() AT TIME ZONE 'Asia/Seoul')::date)
                                      AND (valid_until IS NULL OR valid_until >= (now() AT TIME ZONE 'Asia/Seoul')::date) AND (reuse_until IS NULL OR reuse_until > now())
                                    UNION ALL
                                    -- 같은 게시 품목을 여러 업체가 공급할 수 있어 품목 근거는 규격에 쓰인 것만 함께 쓴다
                                    SELECT 'BASE', evidence_id::text, 'product_spec', jsonb_build_object('name', spec_name, 'value', raw_value), NULL, NULL, NULL, NULL, 'VALID', true, listing_item_id, NULL, NULL, NULL
                                    FROM common_mirror.product_spec
                                    WHERE listing_item_id IN (SELECT listing_item_id FROM common_mirror.supply_relation WHERE vendor_id = :vendor)
                                    UNION ALL
                                    SELECT 'CUSTOMER', evidence_id::text, meta_code, value, NULL, valid_until, meta_version, NULL,
                                           CASE WHEN meta_code IN ('management_certification', 'product_certification') THEN 'UNCONFIRMED' ELSE 'VALID' END,
                                           num_nonnulls(product_model_ref, site_ref) > 0, NULL, NULL, product_model_ref, site_ref
                                    FROM venfit.vendor_meta WHERE tenant_id = :tenant AND vendor_id = :vendor AND (valid_until IS NULL OR valid_until >= (now() AT TIME ZONE 'Asia/Seoul')::date)
                                      AND revoked_at IS NULL AND meta_version IS NOT NULL
                                      AND (collection_origin = 'CUSTOMER' OR collection_origin = 'REQUEST' AND reuse_pr_id =
                                          (SELECT purchase_request_id FROM venfit.purchase_request_line WHERE purchase_request_line_id = :line))
                                ), scoped AS (
                                    -- 게시 품목이 공통 제품에 연결돼 있으면 제품으로 적는다
                                    SELECT f.*, COALESCE(product_ref, 'product:' || COALESCE(f.product_id, i.product_id), 'listing_item:' || f.listing_item_id) AS model_ref
                                    FROM facts f LEFT JOIN common_mirror.listing_item i ON i.listing_item_id = f.listing_item_id
                                    WHERE id = ANY (:ids)
                                ), used AS (
                                    SELECT kind, id,
                                           -- 값이 없는 항목은 추천 이유와 충족·미충족의 근거로 쓰지 않는다
                                           jsonb_agg(DISTINCT jsonb_build_object('code', code, 'hasValue', COALESCE(jsonb_typeof(value) <> 'null', false), 'effect', effect,
                                               'scopeKnown', scope_known, 'siteRef', site_ref, 'productModelRef', model_ref)) AS effects,
                                           string_agg(DISTINCT meta_version::text, ',') AS meta_version,
                                           coalesce(jsonb_agg(DISTINCT jsonb_build_object('code', code, 'value', value, 'validFrom', valid_from, 'validUntil', valid_until,
                                               'metaVersion', meta_version, 'checkedAt', checked_at,
                                               'scopeKnown', scope_known, 'productModelRef', model_ref, 'siteRef', site_ref)) FILTER (WHERE jsonb_typeof(value) <> 'null'), '[]') AS items
                                    FROM scoped GROUP BY kind, id
                                ), sourced AS (
                                    SELECT u.*, a.value ->> 'bundle_version' AS bundle_version, NULL::timestamptz AS checked_at,
                                           jsonb_build_object('sourceUrl', e.source_url, 'locator', e.locator, 'capturedAt', e.captured_at) AS source
                                    FROM used u JOIN common_mirror.evidence e ON e.evidence_id::text = u.id
                                    LEFT JOIN venfit.app_config a ON a.tenant_id = :tenant AND a.config_key = 'mirror/applied/aurora'
                                    WHERE u.kind = 'BASE'
                                    UNION ALL
                                    SELECT u.*, NULL, l.checked_at,
                                           jsonb_build_object('sourceUrl', l.source_url, 'locator', l.locator, 'checkedAt', l.checked_at, 'snippet', l.snippet)
                                    FROM used u JOIN venfit.local_evidence l ON l.tenant_id = :tenant AND l.evidence_id::text = u.id
                                    WHERE u.kind = 'CUSTOMER'
                                ), used_evidence AS (
                                    SELECT id, effects::text AS effects, kind AS source_kind,
                                           kind || ':' || id || '@' || CASE kind WHEN 'BASE' THEN bundle_version ELSE meta_version END AS evidence_ref,
                                           jsonb_strip_nulls(jsonb_build_object('bundleVersion', bundle_version, 'metaVersion', meta_version, 'checkedAt', checked_at))::text AS source_versions,
                                           (jsonb_build_object('vendorName', (SELECT vendor_name FROM common_mirror.vendor WHERE vendor_id = :vendor), 'items', items) || source)::text AS snapshot
                                    FROM sourced
                                )
                                SELECT n.registration_no, n.status_name, n.checked_at,
                                       EXISTS (SELECT 1 FROM common_mirror.supply_relation r WHERE r.vendor_id = :vendor) AS supplies_anything, e.*
                                FROM common_mirror.vendor v LEFT JOIN numbers n ON n.effect = 'VALID' LEFT JOIN used_evidence e ON true
                                WHERE v.vendor_id = :vendor
                                """)
                        .param("ids", ids)
                        .param("line", lineId)
                        .param("vendor", vendorId)
                        .param("given", given)
                        .param("tenant", access.tenantId())
                        .query((rs, n) ->
                                new Mirror(
                                        new Business(
                                                rs.getString("registration_no"),
                                                rs.getString("status_name"),
                                                rs.getObject("checked_at", OffsetDateTime.class),
                                                rs.getBoolean("supplies_anything")),
                                        rs.getString("id") == null
                                                ? List.of()
                                                : List.of(
                                                        new Evidence(
                                                                rs.getString("id"),
                                                                rs.getString("effects"),
                                                                rs.getString("source_kind"),
                                                                rs.getString("evidence_ref"),
                                                                rs.getString("source_versions"),
                                                                rs.getString("snapshot")))))
                        .list();
        if (rows.isEmpty()) {
            throw RfqLines.notFound();
        }
        Business business = rows.getFirst().business();
        if (given != null && business.regNo() == null) {
            throw invalid("이 업체의 사업자등록번호가 아닙니다.", "businessRegNo");
        }
        return new Mirror(business, rows.stream().flatMap(r -> r.evidence().stream()).toList());
    }

    /** 앞선 평가의 근거는 지우거나 고치지 않고, 판본이나 내용이 다른 근거만 더한다. 입력한 근거 ID마다 저장된 참조를 돌려준다. */
    private Map<String, String> saveEvidence(UUID candidateId, List<Evidence> evidence) {
        var refs = new HashMap<String, String>();
        for (Evidence e : evidence) {
            if (e.evidenceRef() == null) {
                throw new IllegalStateException("적용한 공통 자료의 배포 판본이 없습니다.");
            }
            String ref = contentRef(candidateId, e);
            jdbc.sql(
                            """
                            INSERT INTO venfit.eval_evidence (tenant_id, eval_candidate_id, evidence_ref, source_kind, source_versions, snapshot)
                            VALUES (?, ?, ?, ?, ?::jsonb, ?::jsonb)
                            ON CONFLICT (tenant_id, eval_candidate_id, evidence_ref) DO NOTHING
                            """)
                    .params(
                            access.tenantId(),
                            candidateId,
                            ref,
                            e.sourceKind(),
                            e.sourceVersions(),
                            e.snapshot())
                    .update();
            refs.put(e.id(), ref);
        }
        return refs;
    }

    /** 같은 판본으로 먼저 저장한 근거와 내용이 다르면 참조에 내용의 해시를 붙인다. 확인·수집 시각은 내용으로 보지 않는다. */
    private String contentRef(UUID candidateId, Evidence e) {
        return jdbc.sql(
                        """
                        WITH snapshots (is_new, snapshot) AS (
                            SELECT true, :snapshot::jsonb
                            UNION ALL
                            SELECT false, snapshot FROM venfit.eval_evidence WHERE tenant_id = :tenant AND eval_candidate_id = :candidate AND evidence_ref = :ref
                        ), contents AS (
                            SELECT is_new, snapshot - 'checkedAt' - 'capturedAt' || jsonb_build_object('items',
                                (SELECT jsonb_agg(DISTINCT i - 'checkedAt') FROM jsonb_array_elements(snapshot -> 'items') i)) AS content
                            FROM snapshots
                        )
                        SELECT :ref || CASE WHEN count(DISTINCT content) = 1 THEN ''
                            ELSE '#' || max(encode(sha256(convert_to(content::text, 'UTF8')), 'hex')) FILTER (WHERE is_new) END
                        FROM contents
                        """)
                .param("snapshot", e.snapshot())
                .param("tenant", access.tenantId())
                .param("candidate", candidateId)
                .param("ref", e.evidenceRef())
                .query(String.class)
                .single();
    }

    private static String[] refs(List<String> ids, Map<String, String> refs) {
        return ids.stream().map(refs::get).toArray(String[]::new);
    }

    /** 기본 적격성은 언제나 보고, 거래 제한과 필수 조건은 평가를 마친 결과에만 적용한다. ERP 미등록은 제외 사유가 아니다. */
    private Exclusion exclusion(
            UUID evalRunId, Evaluation e, Business business, Map<String, Judgment> finals) {
        // shortcut: 공급 품목이 하나도 없는 업체만 가린다. itemMatch.matches의 형식이 명세에 정해지면 품목별로 대조한다
        if (e.specMatch() == SpecMatch.NOT_MATCHED || !business.suppliesAnything()) {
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
        List<Judgment> judged =
                Stream.concat(
                                requiredKeys(evalRunId).stream(),
                                e.judgments().stream()
                                        .filter(Judgment::isRequired)
                                        .map(Judgment::criterionKey))
                        .distinct()
                        .map(finals::get)
                        .toList();
        if (judged.stream().anyMatch(j -> j != null && j.verdict() == Verdict.UNMET)) {
            return Exclusion.REQUIRED_UNMET;
        }
        if (judged.stream().anyMatch(j -> j == null || j.verdict() == Verdict.UNKNOWN)) {
            return Exclusion.REQUIRED_UNKNOWN;
        }
        // 모델마다 조건을 나눠 충족하면 모두 충족하는 모델이 있는지 모른다. 사업장은 같아야 한다는 기준이 없어 보지 않는다
        long models =
                judged.stream()
                        .map(j -> scope(j.appliesTo()).productModelRef())
                        .filter(Objects::nonNull)
                        .distinct()
                        .count();
        return models > 1 ? Exclusion.REQUIRED_UNKNOWN : null;
    }

    /** 번호가 틀리면 함께 온 영업 상태를 믿지 않는다. */
    private static Exclusion businessExclusion(Business business) {
        if (business.regNo() != null && !validRegNo(business.regNo())) {
            return Exclusion.BIZ_NO_INVALID;
        }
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
        return Exclusion.STATUS_UNKNOWN;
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

    /** 자료로 판단하는 조건의 항목 코드. 없는 조건은 자료로 판단하지 않는다. */
    private Map<String, String> metaCodes(UUID evalRunId) {
        var codes = new HashMap<String, String>();
        jdbc.sql(
                        """
                        SELECT COALESCE(c ->> 'criterionKey', c ->> 'key') AS key, COALESCE(c ->> 'metaCode', c ->> 'meta_code') AS code
                        FROM venfit.eval_run r CROSS JOIN LATERAL jsonb_array_elements(
                            CASE WHEN jsonb_typeof(r.criteria) = 'array' THEN r.criteria ELSE '[]'::jsonb END) c
                        WHERE r.eval_run_id = ?
                        """)
                .param(evalRunId)
                .query(rs -> {
                    codes.put(rs.getString("key"), rs.getString("code"));
                });
        return codes;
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
            UUID candidateId,
            List<Judgment> judgments,
            Map<String, Judgment> finals,
            Map<String, String> refs) {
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
                    .param("evidence", refs(j.evidenceIds(), refs))
                    .param(
                            "appliesTo",
                            j.appliesTo() == null || j.appliesTo().isNull()
                                    ? null
                                    : j.appliesTo().toString())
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
