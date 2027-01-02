package com.venfit.backend.vendor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.rfq.RfqApiTest;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class ReceiptReflectionTests extends RfqApiTest {

    private static final String MAPPINGS = "/api/v1/erp-code-mappings";
    private static final String RAW_NAME = "  SUS 볼트 M8  ";
    private static final String FIRST_QUERY = "since=2026-12-25";
    private static final OffsetDateTime FIRST = OffsetDateTime.parse("2026-12-28T01:00:00Z");

    @Autowired ReceiptReflection reflection;

    @AfterEach
    void removeReceipts() {
        jdbc.sql("DELETE FROM venfit.receipt_record WHERE order_no = 'receipt-459'").update();
    }

    @Test
    void keepsOneReceiptPerSiteOrderAndLineAndPreservesOriginalItemName() {
        items(RAW_NAME);
        page(FIRST_QUERY, null, receipt("A", "MAT-459"), receipt("B", "MAT-459"));
        reflection.run(FIRST);

        items("바뀐 이름");
        reflection.run(FIRST.plusDays(1));

        assertThat(ADAPTER.receiptQueries).containsExactly(FIRST_QUERY, FIRST_QUERY);
        assertThat(
                        jdbc.sql(
                                        """
                                        SELECT site_code || '/' || line_no
                                        FROM venfit.receipt_record WHERE order_no = 'receipt-459' ORDER BY site_code
                                        """)
                                .query(String.class)
                                .list())
                .containsExactly("A/00001", "B/00001");
        assertThat(names()).containsExactly(RAW_NAME, RAW_NAME);
        assertThat(
                        jdbc.sql(
                                        """
                                        SELECT count(*) FROM venfit.tenant_code_map
                                        WHERE source_key = 'V459' AND status = 'CONFIRMED' AND confirmed_by = 'SYSTEM'
                                        """)
                                .query(Integer.class)
                                .single())
                .isEqualTo(2);
        assertThat(
                        jdbc.sql(
                                        """
                                        SELECT count(*) FROM venfit.receipt_record
                                        WHERE order_no = 'receipt-459' AND spec IS NULL AND confirmed_at IS NULL
                                        """)
                                .query(Integer.class)
                                .single())
                .isEqualTo(2);
    }

    @Test
    void followsAllPagesWithSameSinceAndSkipsReceiptWithoutItemCode() {
        items(RAW_NAME);
        page(FIRST_QUERY, "second page", receipt("A", "MAT-459"), receipt("C", null));
        page(FIRST_QUERY + "&cursor=second page", null, receipt("B", "MAT-459"));

        reflection.run(FIRST);
        reflection.run(FIRST);

        assertThat(names()).containsExactly(RAW_NAME, RAW_NAME);
        assertThat(ADAPTER.receiptQueries)
                .containsExactly(FIRST_QUERY, FIRST_QUERY + "&cursor=second page");
        assertThat(ADAPTER.itemQuery).isEqualTo("code=MAT-459");
        assertThat(ADAPTER.count("GET", "/erp/v1/items")).isOne();
        assertThat(ADAPTER.calls)
                .allSatisfy(call -> assertThat(call.token()).isEqualTo("token-VENFIT_COMM"));
        assertThat(done()).isOne();
    }

    @Test
    void replaysFromLastSuccessfulDayAfterErpFailures() {
        reflection.run(FIRST);
        String laterQuery = FIRST_QUERY;
        items(RAW_NAME);
        page(laterQuery, "next", receipt("A", "MAT-459"));
        ADAPTER.receiptPages.put(laterQuery + "&cursor=next", "503 ERP_UNAVAILABLE");
        expectLookupFailure(FIRST.plusDays(1));

        assertThat(names()).isEmpty();
        assertThat(done()).isOne();

        page(laterQuery + "&cursor=next", null, receipt("B", "MAT-459"));
        ADAPTER.items = "503 ERP_UNAVAILABLE";
        expectLookupFailure(FIRST.plusDays(2));
        assertThat(done()).isOne();

        items(RAW_NAME);
        reflection.run(FIRST.plusDays(4));
        reflection.run(FIRST.plusDays(5));

        assertThat(names()).containsExactly(RAW_NAME, RAW_NAME);
        assertThat(ADAPTER.receiptQueries)
                .containsExactly(
                        FIRST_QUERY,
                        laterQuery,
                        laterQuery + "&cursor=next",
                        laterQuery,
                        laterQuery,
                        laterQuery + "&cursor=next",
                        "since=2026-12-29");
        assertThat(done()).isEqualTo(3);
    }

    @Test
    void waitsForItemLookupAndFillsOnlyMissingName() {
        page(FIRST_QUERY, null, receipt("A", "MAT-459"));
        ADAPTER.items = "{\"result\":\"NONE\",\"items\":[]}";
        reflection.run(FIRST);

        assertThat(names()).containsExactly((String) null);
        assertThat(
                        read(MAPPINGS + "?mapKind=ERP_ITEM_CODE")
                                .data()
                                .path(0)
                                .path("sourceKey")
                                .asString())
                .isEqualTo("MAT-459");

        ADAPTER.items =
                """
                {"result":"MULTIPLE","items":[{"itemCode":"MAT-459","standardName":"첫째"},
                                             {"itemCode":"MAT-459","standardName":"둘째"}]}
                """;
        reflection.run(FIRST.plusDays(1));
        assertThat(names()).containsExactly((String) null);

        page("since=2026-12-26", null, receipt("A", "MAT-459"));
        items(" \t ");
        reflection.run(FIRST.plusDays(2));
        assertThat(names()).containsExactly((String) null);

        page("since=2026-12-27", null, receipt("A", "MAT-459"));
        items(RAW_NAME);
        reflection.run(FIRST.plusDays(3));
        assertThat(names()).containsExactly(RAW_NAME);
    }

    @Test
    void exposesPreparedReceiptOnlyAfterBuyerConfirmsVendor() {
        jdbc.sql(
                        """
                        INSERT INTO venfit.receipt_record
                            (tenant_id, site_code, order_no, line_no, supplier_code, item_code, completed_on,
                             base_month, vendor_id, business_no, item_name, spec)
                        VALUES ('00000000-0000-4000-8000-0000000000c1', 'A', 'receipt-459', '00001', 'V459',
                                'MAT-459', '2026-10-01', '2026-10-01', 1014, '0000001014', ?,
                                '[{"axis":"길이","value":120,"unit":"mm"}]')
                        """)
                .param(RAW_NAME)
                .update();
        jdbc.sql(
                        """
                        INSERT INTO venfit.tenant_code_map (tenant_id, map_kind, source_scope, source_key, status)
                        VALUES ('00000000-0000-4000-8000-0000000000c1', 'ERP_VENDOR_CODE', 'A', 'V459', 'CANDIDATE')
                        """)
                .update();

        reflection.run(FIRST);
        assertThat(vendorItems()).doesNotContain(RAW_NAME);
        assertThat(signalCount()).isZero();
        var candidate = read(MAPPINGS + "?mapKind=ERP_VENDOR_CODE").data().path(0);
        assertThat(candidate.path("sourceKey").asString()).isEqualTo("V459");
        assertThat(
                        write(
                                        MAPPINGS
                                                + "/"
                                                + candidate.path("tenantCodeMapId").asString()
                                                + "/confirm",
                                        null,
                                        Map.of("vendorId", 1014))
                                .status())
                .isEqualTo(200);

        reflection.run(FIRST.plusDays(1));

        assertThat(vendorItems()).contains(RAW_NAME);
        assertThat(signalCount()).isOne();
    }

    @Test
    void overlappingRunsUseOneErpScan() throws Exception {
        items(RAW_NAME);
        page(FIRST_QUERY, null, receipt("A", "MAT-459"));
        var readingItem = new CountDownLatch(1);
        var continueReading = new CountDownLatch(1);
        ADAPTER.duringItems =
                () -> {
                    readingItem.countDown();
                    try {
                        if (!continueReading.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("겹치는 실행을 확인하지 못함");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                };

        try (var executor = Executors.newSingleThreadExecutor()) {
            var active = executor.submit(() -> reflection.run(FIRST));
            try {
                assertThat(readingItem.await(5, TimeUnit.SECONDS)).isTrue();
                reflection.run(FIRST);
            } finally {
                continueReading.countDown();
            }
            active.get(5, TimeUnit.SECONDS);
        }
        assertThat(ADAPTER.receiptQueries).containsExactly(FIRST_QUERY);
        assertThat(names()).containsExactly(RAW_NAME);
        assertThat(done()).isOne();
    }

    private void expectLookupFailure(OffsetDateTime at) {
        assertThatThrownBy(() -> reflection.run(at))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        error -> assertThat(error.code()).isEqualTo(ErrorCode.ERP_UNAVAILABLE));
    }

    private List<String> names() {
        return jdbc.sql(
                        "SELECT item_name FROM venfit.receipt_record WHERE order_no = 'receipt-459'")
                .query((rs, i) -> rs.getString(1))
                .list();
    }

    private int done() {
        return jdbc.sql(
                        "SELECT count(*) FROM venfit.task_run WHERE task = 'TXN_ITEM_REFLECT' AND status = 'DONE'")
                .query(Integer.class)
                .single();
    }

    private List<String> vendorItems() {
        return read("/api/v1/vendors/1014")
                .data()
                .path("items")
                .valueStream()
                .map(item -> item.path("rawName").asString())
                .toList();
    }

    private int signalCount() {
        return jdbc.sql("SELECT count(*) FROM venfit.signal_candidates WHERE item_name = ?")
                .param(RAW_NAME)
                .query(Integer.class)
                .single();
    }

    private void items(String name) {
        ADAPTER.items =
                json.writeValueAsString(
                        Map.of(
                                "result",
                                "SINGLE",
                                "items",
                                List.of(
                                        Map.of(
                                                "itemCode",
                                                "MAT-459",
                                                "standardName",
                                                name,
                                                "spec",
                                                "M8"))));
    }

    private void page(String query, String cursor, ErpReceipt... receipts) {
        ADAPTER.receiptPages.put(
                query, json.writeValueAsString(new ErpPage(List.of(receipts), cursor)));
    }

    private static ErpReceipt receipt(String site, String itemCode) {
        return new ErpReceipt(
                site, "receipt-459", "00001", "V459", "000-00-01014", itemCode, "2026-12-27");
    }

    private record ErpPage(List<ErpReceipt> receipts, String nextCursor) {}

    private record ErpReceipt(
            String siteCode,
            String orderNo,
            String lineNo,
            String supplierCode,
            String businessRegNo,
            String itemCode,
            String completedOn) {}
}
