package com.venfit.backend.vendor;

import com.venfit.backend.common.Access;
import com.venfit.backend.rfq.RfqLines;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 업체 상세(U-047). 게시 품목, 확인된 입고 품목, 중앙 공급 집계를 섞지 않고 준다. */
@Service
class VendorDetails {

    private final RfqLines lines;
    private final JdbcClient jdbc;
    private final Access access;
    private final JsonMapper json;

    VendorDetails(RfqLines lines, JdbcClient jdbc, Access access, JsonMapper json) {
        this.lines = lines;
        this.jdbc = jdbc;
        this.access = access;
        this.json = json;
    }

    JsonNode read(long vendorId) {
        lines.buyer();
        // 사업자번호나 ERP 거래처 코드가 여러 개면 하나를 고르지 않고 생략한다. 입고 기록으로는 제조인지 유통인지 알 수 없어 supplyKind를 넣지 않는다.
        return jdbc.sql(
                        """
                        WITH registrations AS (
                            SELECT b.registration_no, s.status_name, to_char(s.checked_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"') AS checked_at
                            FROM common_mirror.business_registration b LEFT JOIN LATERAL (
                                SELECT status_name, checked_at FROM common_mirror.business_status
                                WHERE registration_no = b.registration_no ORDER BY checked_at DESC, business_status_id DESC LIMIT 1) s ON true
                            WHERE b.vendor_id = :vendor
                        ), only_one AS (
                            SELECT min(registration_no) AS registration_no, min(status_name) AS status_name, min(checked_at) AS checked_at
                            FROM registrations HAVING count(*) = 1
                        ), listed AS (
                            SELECT r.listing_item_id, r.role_code, max(e.captured_at) AS captured_at
                            FROM common_mirror.supply_relation r JOIN common_mirror.evidence e ON e.evidence_id = r.evidence_id
                            WHERE r.vendor_id = :vendor GROUP BY r.listing_item_id, r.role_code
                        ), specs AS ( -- 미러의 규격 표에는 색인이 없어 품목마다 찾지 않고 한 번에 읽는다
                            SELECT listing_item_id, jsonb_agg(jsonb_build_object('name', spec_name, 'value', raw_value) ORDER BY product_spec_id) AS specs
                            FROM common_mirror.product_spec WHERE listing_item_id IN (SELECT listing_item_id FROM listed) GROUP BY listing_item_id
                        ), received AS (
                            SELECT DISTINCT ON (item_code, item_name, spec) item_code, item_name, spec, completed_on, checked_at
                            FROM venfit.receipt_record
                            WHERE tenant_id = :tenant AND vendor_id = :vendor AND confirmed_at IS NOT NULL
                            ORDER BY item_code, item_name, spec, completed_on DESC, checked_at DESC NULLS LAST
                        )
                        SELECT (jsonb_strip_nulls(jsonb_build_object(
                            'vendorId', v.vendor_id, 'vendorName', v.vendor_name,
                            'businessRegNo', o.registration_no, 'bizStatus', o.status_name, 'bizStatusAsOf', o.checked_at,
                            'erpVendorCode', (SELECT min(source_key) FROM venfit.tenant_code_map
                                              WHERE tenant_id = :tenant AND map_kind = 'ERP_VENDOR_CODE' AND vendor_id = v.vendor_id
                                                AND status = 'CONFIRMED' AND deleted_at IS NULL HAVING count(DISTINCT source_key) = 1)
                        )) || jsonb_build_object(
                            'registrations', COALESCE((SELECT jsonb_agg(jsonb_build_object(
                                'businessRegNo', registration_no, 'bizStatus', status_name, 'bizStatusAsOf', checked_at
                            ) ORDER BY registration_no) FROM registrations), '[]'::jsonb),
                            'items', COALESCE((SELECT jsonb_agg(jsonb_build_object(
                                'listingItemId', l.listing_item_id, 'rawName', i.raw_item_name, 'supplyKind', l.role_code, 'collectionOrigin', 'BASE',
                                'checkedAt', to_char(l.captured_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
                                'specs', COALESCE(p.specs, '[]'::jsonb)
                            ) ORDER BY l.listing_item_id, l.role_code)
                                FROM listed l JOIN common_mirror.listing_item i ON i.listing_item_id = l.listing_item_id LEFT JOIN specs p ON p.listing_item_id = l.listing_item_id), '[]'::jsonb)
                            || COALESCE((SELECT jsonb_agg(jsonb_strip_nulls(jsonb_build_object(
                                'termId', (SELECT min(m.term_id::text) FROM venfit.tenant_code_map m
                                           WHERE m.tenant_id = :tenant AND m.map_kind = 'ERP_ITEM_CODE' AND m.source_key = r.item_code
                                             AND m.status = 'CONFIRMED' AND m.deleted_at IS NULL HAVING count(DISTINCT m.term_id) = 1),
                                'rawName', r.item_name, 'collectionOrigin', 'TRANSACTION', 'referenceDate', r.completed_on,
                                'checkedAt', to_char(r.checked_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
                                'specs', COALESCE((SELECT jsonb_agg(jsonb_build_object('name', s ->> 'axis', 'value', s -> 'value', 'unit', s ->> 'unit') ORDER BY n)
                                                   FROM jsonb_array_elements(r.spec) WITH ORDINALITY x(s, n)), '[]'::jsonb)
                            )) ORDER BY r.completed_on DESC, r.item_code, r.item_name) FROM received r), '[]'::jsonb),
                            'supplySummaries', COALESCE((SELECT jsonb_agg(jsonb_build_object(
                                'summaryId', s.summary_id, 'businessNo', s.business_no, 'itemName', s.item_name, 'spec', s.spec, 'evidence', s.evidence
                            ) ORDER BY s.item_name, s.summary_id)
                                FROM common_mirror.supply_summary s JOIN registrations r ON r.registration_no = s.business_no), '[]'::jsonb),
                            'distributionVersion', (SELECT value -> 'bundle_version' FROM venfit.app_config
                                                    WHERE tenant_id = :tenant AND config_key = 'mirror/applied/aurora')
                        ))::text
                        FROM common_mirror.vendor v LEFT JOIN only_one o ON true WHERE v.vendor_id = :vendor
                        """)
                .param("vendor", vendorId)
                .param("tenant", access.tenantId())
                .query((rs, i) -> json.readTree(rs.getString(1)))
                .optional()
                .orElseThrow(RfqLines::notFound);
    }
}
