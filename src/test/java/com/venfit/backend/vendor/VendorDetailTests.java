package com.venfit.backend.vendor;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.rfq.RfqApiTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 업체 상세(U-047). 1014는 제조, 1001은 판매로 같은 게시 품목에 이어져 있다. */
class VendorDetailTests extends RfqApiTest {

    private static final String TERM = "20000000-0000-4000-8000-000000000047";

    @BeforeEach
    void seedDetails() {
        removeDetails();
        run(
                """
                INSERT INTO common_mirror.source_vendor (source_vendor_id, source_id, vendor_id, raw_vendor_name)
                VALUES (900000471, 900000001, 1014, '유니진공'), (900000472, 900000001, 1001, '한결세라믹');
                INSERT INTO common_mirror.listing (listing_id, source_id, source_listing_key) VALUES (900000047, 900000001, 'u047');
                INSERT INTO common_mirror.listing_item (listing_item_id, listing_id, raw_item_name) VALUES (900000047, 900000047, '리프트 핀 A');
                INSERT INTO common_mirror.evidence (evidence_id, source_id, captured_at, locator, listing_item_id)
                VALUES (900000047, 900000001, '2026-12-01T00:00:00Z', 'test', 900000047);
                INSERT INTO common_mirror.supply_relation (supply_relation_id, evidence_id, source_id, listing_id, listing_item_id, source_vendor_id, role_code, vendor_id)
                VALUES (900000471, 900000047, 900000001, 900000047, 900000047, 900000471, 'manufacturer', 1014),
                       (900000472, 900000047, 900000001, 900000047, 900000047, 900000472, 'seller', 1001);
                INSERT INTO common_mirror.graph_schema_version VALUES (900000047, 'u047');
                INSERT INTO common_mirror.product_spec (product_spec_id, listing_item_id, graph_schema_version_id, spec_name, raw_value, spec_type, spec_data, evidence_id)
                VALUES (900000047, 900000047, 900000047, '재질', '알루미나', '범주', '"알루미나"', 900000047);
                INSERT INTO common_mirror.business_status (business_status_id, evidence_id, registration_no, status_name, checked_at)
                VALUES (900000471, 900000001, '0000001014', '휴업자', '2026-11-01T00:00:00Z'), (900000472, 900000001, '0000001014', '계속사업자', '2026-12-01T00:00:00Z');
                INSERT INTO common_mirror.supply_summary (summary_id, business_no, item_name, spec, evidence)
                VALUES ('20000000-0000-4000-8000-000000000471', '0000001014', '세라믹 핀', '[]', 'goods_received'),
                       ('20000000-0000-4000-8000-000000000472', '0000001016', '다른 업체 품목', '[]', 'goods_received');
                INSERT INTO common_mirror.expression (term_id, source_id, expression_type, raw_text, context, definition)
                VALUES ('20000000-0000-4000-8000-000000000047', 900000001, 'item', '리프트 핀', '{}', '시험');
                INSERT INTO venfit.tenant_code_map (tenant_id, map_kind, source_key, term_id, status, confirmed_by, confirmed_at)
                VALUES ('00000000-0000-4000-8000-0000000000c1', 'ERP_ITEM_CODE', 'MAT-047', '20000000-0000-4000-8000-000000000047', 'CONFIRMED', 'seed', now());
                INSERT INTO venfit.app_config (tenant_id, config_key, value)
                VALUES ('00000000-0000-4000-8000-0000000000c1', 'mirror/applied/aurora', '{"bundle_version": 47}');
                """);
        // 같은 품목을 두 번 입고했고, 확정 전 기록과 다른 고객사의 기록이 섞여 있다
        receipt("c1", "1", "MAT-047", "입고 핀", "2026-10-01", true);
        receipt("c1", "2", "MAT-047", "입고 핀", "2026-11-01", true);
        receipt("c1", "3", "MAT-048", "확정 전 품목", "2026-11-02", false);
        receipt("c2", "4", "MAT-049", "다른 고객사 품목", "2026-11-03", true);
    }

    private void receipt(
            String tenant, String order, String code, String name, String date, boolean confirmed) {
        jdbc.sql(
                        """
                        INSERT INTO venfit.receipt_record (tenant_id, site_code, order_no, line_no, supplier_code, item_code, completed_on,
                                vendor_id, business_no, item_name, spec, base_month, checked_at, confirmed_at)
                        VALUES (('00000000-0000-4000-8000-0000000000' || ?)::uuid, 'IC', 'U047-' || ?, '1', 'V14', ?, ?::date, 1014, '0000001014', ?,
                                '[{"axis": "길이", "value": 120, "unit": "mm"}]', date_trunc('month', ?::date), now(), CASE WHEN ? THEN now() END)\
                        """)
                .params(tenant, order, code, date, name, date, confirmed)
                .update();
    }

    private void run(String statements) {
        for (String statement : statements.split(";\\s*\n")) {
            if (!statement.isBlank()) {
                jdbc.sql(statement).update();
            }
        }
    }

    @AfterEach
    void removeDetails() {
        run(
                """
                DELETE FROM venfit.receipt_record WHERE order_no LIKE 'U047-%';
                DELETE FROM venfit.tenant_code_map WHERE source_key IN ('MAT-047', 'V14-2');
                DELETE FROM venfit.app_config WHERE config_key = 'mirror/applied/aurora';
                DELETE FROM common_mirror.expression WHERE term_id = '20000000-0000-4000-8000-000000000047';
                DELETE FROM common_mirror.supply_summary WHERE summary_id::text LIKE '20000000-0000-4000-8000-00000000047%';
                DELETE FROM common_mirror.business_status WHERE business_status_id IN (900000471, 900000472);
                DELETE FROM common_mirror.business_registration WHERE registration_no = '0000009014';
                DELETE FROM common_mirror.supply_relation WHERE supply_relation_id IN (900000471, 900000472);
                DELETE FROM common_mirror.product_spec WHERE product_spec_id = 900000047;
                DELETE FROM common_mirror.graph_schema_version WHERE graph_schema_version_id = 900000047;
                DELETE FROM common_mirror.evidence WHERE evidence_id = 900000047;
                DELETE FROM common_mirror.listing_item WHERE listing_item_id = 900000047;
                DELETE FROM common_mirror.listing WHERE listing_id = 900000047;
                DELETE FROM common_mirror.source_vendor WHERE source_vendor_id IN (900000471, 900000472);
                """);
    }

    @Test
    void keepsListedItemsReceiptsAndSummariesApart() {
        var reply = read("/api/v1/vendors/1014");
        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.data().path("registrations"))
                .isEqualTo(
                        json.readTree(
                                """
                                [{"businessRegNo":"0000001014","bizStatus":"계속사업자","bizStatusAsOf":"2026-12-01T00:00:00.000000Z"}]\
                                """));
        assertThat(reply.data().path("businessRegNo").asString()).isEqualTo("0000001014");
        assertThat(reply.data().path("bizStatus").asString()).isEqualTo("계속사업자");
        assertThat(reply.data().path("erpVendorCode").asString()).isEqualTo("V14");
        assertThat(reply.data().path("distributionVersion").asInt()).isEqualTo(47);

        var items = reply.data().path("items");
        assertThat(items.size()).isEqualTo(2);
        assertThat(items.path(0))
                .isEqualTo(
                        json.readTree(
                                """
                                {"listingItemId":900000047,"rawName":"리프트 핀 A","supplyKind":"manufacturer","collectionOrigin":"BASE",
                                 "checkedAt":"2026-12-01T00:00:00.000000Z","specs":[{"name":"재질","value":"알루미나"}]}\
                                """));
        var received = items.path(1);
        assertThat(received.path("rawName").asString()).isEqualTo("입고 핀");
        assertThat(received.path("termId").asString()).isEqualTo(TERM);
        assertThat(received.path("collectionOrigin").asString()).isEqualTo("TRANSACTION");
        assertThat(received.path("referenceDate").asString()).isEqualTo("2026-11-01");
        assertThat(received.path("specs"))
                .isEqualTo(json.readTree("[{\"name\":\"길이\",\"value\":120,\"unit\":\"mm\"}]"));
        assertThat(received.has("supplyKind")).isFalse();
        assertThat(items.toString()).doesNotContain("isMainProduct", "U047-");

        assertThat(reply.data().path("supplySummaries").size()).isEqualTo(1);
        assertThat(reply.data().path("supplySummaries").path(0).path("itemName").asString())
                .isEqualTo("세라믹 핀");
    }

    @Test
    void sellerIsNotShownAsManufacturer() {
        var items = read("/api/v1/vendors/1001").data().path("items");
        assertThat(items.size()).isEqualTo(1);
        assertThat(items.path(0).path("supplyKind").asString()).isEqualTo("seller");
    }

    @Test
    void doesNotPickOneOfSeveralNumbersOrCodes() {
        run(
                """
                INSERT INTO common_mirror.business_registration VALUES ('0000009014', 1014, 900000001);
                INSERT INTO venfit.tenant_code_map (tenant_id, map_kind, source_key, vendor_id, status, confirmed_by, confirmed_at)
                VALUES ('00000000-0000-4000-8000-0000000000c1', 'ERP_VENDOR_CODE', 'V14-2', 1014, 'CONFIRMED', 'seed', now());
                """);
        var data = read("/api/v1/vendors/1014").data();
        assertThat(data.has("businessRegNo")).isFalse();
        assertThat(data.has("bizStatus")).isFalse();
        assertThat(data.has("bizStatusAsOf")).isFalse();
        assertThat(data.has("erpVendorCode")).isFalse();
        assertThat(data.path("registrations").size()).isEqualTo(2);
        // 상태를 확인하지 못한 번호도 빼지 않는다
        assertThat(data.path("registrations").path(1).path("bizStatus").isNull()).isTrue();
    }

    @Test
    void onlyBuyersSeeKnownVendors() {
        assertThat(read("/api/v1/vendors/9999999").status()).isEqualTo(404);
        var empty = read("/api/v1/vendors/1016");
        assertThat(empty.status()).isEqualTo(200);
        assertThat(empty.data().path("items").size()).isZero();
        login("M20101", Role.REQUESTER);
        assertThat(read("/api/v1/vendors/1014").status()).isEqualTo(403);
    }
}
