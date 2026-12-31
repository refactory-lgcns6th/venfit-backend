package com.venfit.backend.vendor;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.rfq.RfqLines;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** T-09. 업체의 근거를 조회한다. 여기서 준 근거를 T-13이 받도록 두 도구가 같은 SQL을 쓴다. */
@Service
class VendorFacts {

    static final String MODEL_REF = "(product|listing_item):(0|[1-9][0-9]*)";

    static final String SITE_REF = "(0|[1-9][0-9]*)";

    static boolean validRef(String ref, String format) {
        if (!ref.matches(format)) {
            return false;
        }
        try {
            Long.parseLong(ref, ref.indexOf(':') + 1, ref.length(), 10);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** 이 구매요청에 다시 쓸 수 있는 고객사 관측(vendor_meta). 값은 tenant, line이다. */
    static final String REUSABLE =
            """
            tenant_id = :tenant AND (valid_until IS NULL OR valid_until >= (statement_timestamp() AT TIME ZONE 'Asia/Seoul')::date)
              AND revoked_at IS NULL AND meta_version IS NOT NULL
              AND (collection_origin = 'CUSTOMER' OR collection_origin = 'REQUEST' AND reuse_pr_id =
                  (SELECT purchase_request_id FROM venfit.purchase_request_line WHERE purchase_request_line_id = :line))
            """;

    /**
     * 업체의 자료마다 한 행인 scoped까지의 WITH 절. 값은 vendor, line, tenant, given(평가한 등록번호, 정하지 못했으면 null)이다.
     *
     * <p>공통 근거는 이 업체의 자료에 쓰인 것, 고객사 근거는 이 고객사가 이 업체에서 얻은 관측 중 이 구매요청에 다시 쓸 수 있는 것만 쓴다. 정의 판본이나 수집
     * 출처를 모르는 관측은 쓰지 않는다. 관측은 기한이 지나면 지금 효력을 알 수 없어 뺀다. 등록번호와 영업 상태는 평가한 번호(정하지 못했으면 이 업체의 모든 번호)의
     * 것만, 상태는 번호마다 최신 것만 쓴다.
     */
    static final String SQL =
            """
            WITH numbers AS (
                SELECT b.registration_no, b.evidence_id, s.status_name, s.checked_at, s.evidence_id AS status_evidence_id,
                       CASE WHEN :given::text IS NULL AND count(*) OVER () > 1 THEN 'AMBIGUOUS' ELSE 'VALID' END AS effect
                FROM common_mirror.business_registration b
                LEFT JOIN LATERAL (SELECT * FROM common_mirror.business_status x WHERE x.registration_no = b.registration_no
                                   ORDER BY checked_at DESC, business_status_id DESC LIMIT 1) s ON true
                WHERE b.vendor_id = :vendor AND b.registration_no = COALESCE(:given, b.registration_no)
            ), facts (origin, id, code, value, valid_from, valid_until, meta_version, checked_at, effect,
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
                SELECT collection_origin, evidence_id::text, meta_code, value, NULL, valid_until, meta_version, NULL,
                       CASE WHEN meta_code IN ('management_certification', 'product_certification') THEN 'UNCONFIRMED' ELSE 'VALID' END,
                       num_nonnulls(product_model_ref, site_ref) > 0, NULL, NULL, product_model_ref, site_ref
                FROM venfit.vendor_meta WHERE vendor_id = :vendor AND \
            """
                    + REUSABLE
                    + """
                    ), scoped AS (
                        -- 게시 품목이 공통 제품에 연결돼 있으면 제품으로 적는다
                        SELECT f.*, CASE origin WHEN 'BASE' THEN 'BASE' ELSE 'CUSTOMER' END AS kind,
                               COALESCE('product:' || COALESCE(f.product_id, i.product_id), product_ref, 'listing_item:' || f.listing_item_id) AS model_ref
                        FROM facts f
                        LEFT JOIN common_mirror.listing_item i ON i.listing_item_id = COALESCE(f.listing_item_id,
                            CASE WHEN pg_input_is_valid(substring(f.product_ref FROM '^listing_item:([0-9]+)$'), 'bigint')
                                 THEN substring(f.product_ref FROM '^listing_item:([0-9]+)$')::bigint END)
                    """;

    private final JdbcClient jdbc;
    private final RfqLines lines;
    private final Access access;
    private final JsonMapper json;

    VendorFacts(JdbcClient jdbc, RfqLines lines, Access access, JsonMapper json) {
        this.jdbc = jdbc;
        this.lines = lines;
        this.access = access;
        this.json = json;
    }

    enum Status {
        CONFIRMED,
        SCOPE_UNKNOWN
    }

    record EvidenceRef(String origin, String id) {}

    record Value(
            String metaCode,
            Integer metaVersion,
            JsonNode value,
            Status status,
            String productModelRef,
            String siteRef,
            LocalDate validUntil,
            String collectionOrigin,
            List<EvidenceRef> evidenceRefs) {}

    record Values(List<Value> values) {}

    /**
     * 모델·사업장을 지정하면 다른 모델·사업장의 값만 뺀다. 업체 전체의 값과 범위를 모르는 값은 참조와 status로 구분해 함께 준다. 만료된 인증은 T-13에서
     * 미충족의 근거가 되므로 지난 validUntil과 함께 준다. 항목 코드는 정해진 목록이 없어 모르는 코드도 값이 없는 것으로 답한다.
     */
    Values find(UUID lineId, long vendorId, List<String> metaCodes, String model, String site) {
        lines.get(lineId);
        if (metaCodes == null
                || metaCodes.isEmpty()
                || metaCodes.stream().anyMatch(String::isBlank)) {
            throw invalid("metaCodes");
        }
        if (model != null && !validRef(model, MODEL_REF)) {
            throw invalid("productModelRef");
        }
        if (site != null && !validRef(site, SITE_REF)) {
            throw invalid("siteRef");
        }
        if (!jdbc.sql("SELECT EXISTS (SELECT 1 FROM common_mirror.vendor WHERE vendor_id = ?)")
                .param(vendorId)
                .query(Boolean.class)
                .single()) {
            throw RfqLines.notFound();
        }
        return new Values(
                jdbc.sql(
                                SQL
                                        + """
                                        )
                                        SELECT code, meta_version, value::text AS value, kind, origin, valid_until,
                                               -- 등록번호가 여럿이면 어느 번호의 값인지 정하지 못해 T-13도 미확인 판정에만 쓴다
                                               CASE WHEN scope_known AND effect <> 'AMBIGUOUS' THEN 'CONFIRMED' ELSE 'SCOPE_UNKNOWN' END AS status,
                                               CASE WHEN scope_known THEN model_ref END AS model_ref, CASE WHEN scope_known THEN site_ref END AS site_ref,
                                               array_agg(DISTINCT id ORDER BY id) AS ids
                                        FROM scoped
                                        WHERE code = ANY (:codes) AND id IS NOT NULL AND jsonb_typeof(value) <> 'null'
                                          -- 공통 제품에 연결된 게시 품목을 물으면 그 제품의 값도 찾는다
                                          AND (:model::text IS NULL OR model_ref IS NULL OR model_ref = :model
                                              OR model_ref = (SELECT 'product:' || product_id FROM common_mirror.listing_item
                                                              WHERE listing_item_id = substring(:model FROM '^listing_item:([0-9]+)$')::bigint))
                                          AND (:site::text IS NULL OR site_ref IS NULL OR site_ref = :site)
                                        GROUP BY 1, 2, scoped.value, 4, 5, 6, 7, 8, 9
                                        ORDER BY 1, 7, 8, 9, 5, 6, 2, scoped.value
                                        """)
                        .param("codes", metaCodes.toArray(String[]::new))
                        .param("model", model)
                        .param("site", site)
                        .param("line", lineId)
                        .param("vendor", vendorId)
                        .param("given", null)
                        .param("tenant", access.tenantId())
                        .query((rs, n) ->
                                new Value(
                                        rs.getString("code"),
                                        rs.getObject("meta_version", Integer.class),
                                        json.readTree(rs.getString("value")),
                                        Status.valueOf(rs.getString("status")),
                                        rs.getString("model_ref"),
                                        rs.getString("site_ref"),
                                        rs.getObject("valid_until", LocalDate.class),
                                        rs.getString("origin"),
                                        evidenceRefs(
                                                rs.getString("kind"),
                                                (String[]) rs.getArray("ids").getArray())))
                        .list());
    }

    private static List<EvidenceRef> evidenceRefs(String kind, String[] ids) {
        return Stream.of(ids).map(id -> new EvidenceRef(kind, id)).toList();
    }

    private static ApiException invalid(String field) {
        return new ApiException(ErrorCode.INVALID_QUERY, "검색 조건을 확인해 주세요.", List.of(field));
    }
}
