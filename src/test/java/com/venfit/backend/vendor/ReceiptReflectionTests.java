package com.venfit.backend.vendor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.rfq.RfqApiTest;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

class ReceiptReflectionTests extends RfqApiTest {

    private static final String MAPPINGS = "/api/v1/erp-code-mappings";
    private static final String RAW_NAME = "  SUS 볼트 M8  ";
    private static final String FIRST_QUERY = "since=2026-12-25";
    private static final OffsetDateTime FIRST = OffsetDateTime.parse("2026-12-28T01:00:00Z");

    @Autowired ReceiptReflection reflection;
    @Autowired Access access;
    @Autowired TransactionTemplate tx;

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
        assertThat(ADAPTER.count("GET", "/erp/v1/items")).isOne();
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
                .isOne();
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
    void doesNotCallAnOldItemWhenOnlyItsNamedReceiptIsReturnedAgain() {
        items(RAW_NAME);
        var old = receipt("A", "MAT-459");
        page(FIRST_QUERY, null, old);
        reflection.run(FIRST);

        page(FIRST_QUERY, null, old, receipt("B", "MAT-460"));
        items("MAT-460", "새 품목");
        ADAPTER.duringItems =
                () -> {
                    if ("code=MAT-459".equals(ADAPTER.itemQuery)) {
                        ADAPTER.items = "503 ERP_UNAVAILABLE";
                    }
                };
        reflection.run(FIRST.plusDays(1));

        assertThat(ADAPTER.count("GET", "/erp/v1/items")).isEqualTo(2);
        assertThat(names()).containsExactlyInAnyOrder(RAW_NAME, "새 품목");

        ADAPTER.duringItems = null;
        page(
                "since=2026-12-26",
                null,
                old,
                new ErpReceipt(
                        "A",
                        "receipt-459",
                        "00002",
                        "V459",
                        "0000001014",
                        "MAT-459",
                        "2026-12-27"));
        items("새 행에서 조회한 이름");
        reflection.run(FIRST.plusDays(2));

        assertThat(ADAPTER.count("GET", "/erp/v1/items")).isEqualTo(3);
        assertThat(names()).containsExactlyInAnyOrder(RAW_NAME, "새 품목", "새 행에서 조회한 이름");
    }

    @Test
    void appliesCorrectedErpBusinessNumberOnlyWhilePending() {
        items(RAW_NAME);
        var conflict = receipt("A", "MAT-459", "V14", "0000001001");
        page(FIRST_QUERY, null, conflict);
        reflection.run(FIRST);
        provideSpec();

        page(FIRST_QUERY, null, receipt("A", "MAT-459", "V14", null));
        reflection.run(FIRST.plusDays(1));
        assertThat(storedBusinessNumber()).isEqualTo("0000001001");
        assertThat(confirmedSites()).isEmpty();

        page("since=2026-12-26", null, receipt("A", "MAT-459", "V14", "0000001014"));
        reflection.run(FIRST.plusDays(2));
        assertThat(storedBusinessNumber()).isEqualTo("0000001014");
        assertThat(confirmedSites()).containsExactly("A");

        page("since=2026-12-27", null, conflict);
        reflection.run(FIRST.plusDays(3));
        assertThat(storedBusinessNumber()).isEqualTo("0000001014");
        assertThat(confirmedSites()).containsExactly("A");
    }

    @Test
    void leavesNoWritesWhileAnotherTransactionHoldsTheReceiptLock() {
        items(RAW_NAME);
        page(FIRST_QUERY, null, receipt("A", "MAT-459"));
        tx.executeWithoutResult(status -> {
            jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")
                    .param("schedule.receipt-reflect.daily/" + access.tenantId())
                    .query((rs, i) -> true)
                    .single();
            CompletableFuture.runAsync(() -> reflection.run(FIRST))
                    .orTimeout(5, TimeUnit.SECONDS)
                    .join();
            assertThat(ADAPTER.count("GET", "/erp/v1/items")).isOne();
            assertThat(names()).isEmpty();
            assertThat(done()).isZero();
        });

        reflection.run(FIRST);
        assertThat(names()).containsExactly(RAW_NAME);
        assertThat(done()).isOne();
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
        String nextPage = FIRST_QUERY + "&cursor=next";
        items(RAW_NAME);
        page(FIRST_QUERY, "next", receipt("A", "MAT-459"));
        ADAPTER.receiptPages.put(nextPage, "503 ERP_UNAVAILABLE");
        expectLookupFailure(FIRST.plusDays(1));

        assertThat(names()).isEmpty();
        assertThat(done()).isOne();
        assertThat(ADAPTER.count("GET", "/erp/v1/items")).isZero();

        page(nextPage, null, receipt("B", "MAT-459"));
        ADAPTER.items = "503 ERP_UNAVAILABLE";
        expectLookupFailure(FIRST.plusDays(2));
        assertThat(names()).isEmpty();
        assertThat(done()).isOne();

        items(RAW_NAME);
        reflection.run(FIRST.plusDays(4));
        reflection.run(FIRST.plusDays(5));

        assertThat(names()).containsExactly(RAW_NAME, RAW_NAME);
        assertThat(ADAPTER.receiptQueries)
                .containsExactly(
                        FIRST_QUERY,
                        FIRST_QUERY,
                        nextPage,
                        FIRST_QUERY,
                        nextPage,
                        FIRST_QUERY,
                        nextPage,
                        "since=2026-12-29");
        assertThat(done()).isEqualTo(3);
    }

    @Test
    void keepsInitialSinceAcrossDaysWhenFirstRunFails() {
        String nextPage = FIRST_QUERY + "&cursor=next";
        var earliest =
                new ErpReceipt(
                        "A",
                        "receipt-459",
                        "00001",
                        "V459",
                        "000-00-01014",
                        "MAT-459",
                        "2026-12-25");
        page(FIRST_QUERY, "next", earliest);
        ADAPTER.receiptPages.put(nextPage, "503 ERP_UNAVAILABLE");
        expectLookupFailure(FIRST);

        assertThat(names()).isEmpty();
        assertThat(done()).isZero();

        page(nextPage, null, receipt("B", "MAT-459"));
        ADAPTER.items = "503 ERP_UNAVAILABLE";
        expectLookupFailure(FIRST.plusDays(1));

        assertThat(names()).isEmpty();
        assertThat(done()).isZero();

        items(RAW_NAME);
        reflection.run(FIRST.plusDays(2));
        reflection.run(FIRST.plusDays(3));

        assertThat(ADAPTER.receiptQueries)
                .containsExactly(
                        FIRST_QUERY,
                        nextPage,
                        FIRST_QUERY,
                        nextPage,
                        FIRST_QUERY,
                        nextPage,
                        "since=2026-12-27");
        assertThat(
                        jdbc.sql(
                                        """
                                        SELECT site_code || '/' || completed_on
                                        FROM venfit.receipt_record WHERE order_no = 'receipt-459' ORDER BY site_code
                                        """)
                                .query(String.class)
                                .list())
                .containsExactly("A/2026-12-25", "B/2026-12-27");
        assertThat(names()).containsExactly(RAW_NAME, RAW_NAME);
        assertThat(done()).isEqualTo(2);
    }

    @Test
    void retriesMissingNameAfterReceiptFallsOutsideOverlap() {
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
        reflection.run(FIRST.plusDays(7));
        assertThat(names()).containsExactly((String) null);

        items(" \t ");
        reflection.run(FIRST.plusDays(8));
        assertThat(names()).containsExactly((String) null);

        items(RAW_NAME);
        reflection.run(FIRST.plusDays(9));
        assertThat(names()).containsExactly(RAW_NAME);
        assertThat(ADAPTER.receiptQueries)
                .containsExactly(FIRST_QUERY, FIRST_QUERY, "since=2027-01-01", "since=2027-01-02");
        assertThat(ADAPTER.count("GET", "/erp/v1/items")).isEqualTo(4);
    }

    @Test
    void usesBuyerMappingForUnregisteredBusinessNumberAndKeepsMissingNumberPending() {
        items(RAW_NAME);
        page(
                FIRST_QUERY,
                null,
                receipt("A", "MAT-459", "V459", "1234567459"),
                receipt("B", "MAT-459", "V459", null));
        reflection.run(FIRST);
        ADAPTER.receiptPages.clear();
        assertThat(vendorItems()).doesNotContain(RAW_NAME);
        assertThat(signalCount()).isZero();
        confirmVendor("V459", 1014);

        reflection.run(FIRST.plusDays(1));
        assertThat(confirmedSites()).isEmpty();
        provideSpec();
        reflection.run(FIRST.plusDays(2));

        assertThat(vendorItems()).contains(RAW_NAME);
        assertThat(signalCount()).isOne();
        assertThat(confirmedSites()).containsExactly("A");
        assertThat(
                        jdbc.sql(
                                        """
                                        SELECT business_no FROM venfit.receipt_record WHERE order_no = 'receipt-459' AND site_code = 'B'
                                        """)
                                .query((rs, i) -> rs.getString(1))
                                .list())
                .containsExactly((String) null);
    }

    @Test
    void preservesConfirmedAndReleasedMappingsAndHoldsConflictingRegistration() {
        items(RAW_NAME);
        page(
                FIRST_QUERY,
                null,
                receipt("A", "MAT-459", "V459", "1234567459"),
                receipt("B", "MAT-459", "V459-RELEASED", "1234567459"));
        reflection.run(FIRST);
        confirmVendor("V459", 1014);
        jdbc.sql(
                        """
                        UPDATE venfit.tenant_code_map SET status = 'RELEASED'
                        WHERE map_kind = 'ERP_VENDOR_CODE' AND source_key = 'V459-RELEASED'
                        """)
                .update();

        page(
                FIRST_QUERY,
                null,
                receipt("C", "MAT-459", "V459", "0000001001"),
                receipt("D", "MAT-459", "V459-RELEASED", "0000001001"));
        reflection.run(FIRST.plusDays(1));
        provideSpec();
        reflection.run(FIRST.plusDays(2));

        assertThat(
                        jdbc.sql(
                                        """
                                        SELECT source_key || '/' || status || '/' || coalesce(vendor_id::text, '')
                                            || '/' || coalesce(confirmed_by, '')
                                        FROM venfit.tenant_code_map
                                        WHERE map_kind = 'ERP_VENDOR_CODE' AND source_key IN ('V459', 'V459-RELEASED')
                                        ORDER BY source_key
                                        """)
                                .query(String.class)
                                .list())
                .containsExactly("V459/CONFIRMED/1014/P20101", "V459-RELEASED/RELEASED//");
        assertThat(confirmedSites()).containsExactly("A");
    }

    @Test
    void retriesMissingItemCodeFromEarliestCompletionUntilRepaired() {
        items(RAW_NAME);
        page(
                FIRST_QUERY,
                null,
                receipt("A", null),
                new ErpReceipt(
                        "B", "receipt-459", "00001", "V459", "0000001014", " ", "2026-12-26"),
                receipt("C", "MAT-459"));
        reflection.run(FIRST);

        assertThat(names()).containsExactly(RAW_NAME);
        assertThat(missingCodeResult()).isEqualTo("2/2026-12-26");
        reflection.run(FIRST.plusDays(7));
        assertThat(missingCodeResult()).isEqualTo("2/2026-12-26");

        String catchUp = "since=2026-12-26";
        page(
                catchUp,
                null,
                receipt("A", "MAT-459"),
                new ErpReceipt(
                        "B", "receipt-459", "00001", "V459", "0000001014", "MAT-459", "2026-12-26"),
                receipt("C", "MAT-459"));
        reflection.run(FIRST.plusDays(8));
        assertThat(names()).containsExactly(RAW_NAME, RAW_NAME, RAW_NAME);
        assertThat(missingCodeResult()).isEqualTo("0/");

        reflection.run(FIRST.plusDays(9));
        assertThat(ADAPTER.receiptQueries)
                .containsExactly(FIRST_QUERY, FIRST_QUERY, catchUp, "since=2027-01-02");
        assertThat(names()).containsExactly(RAW_NAME, RAW_NAME, RAW_NAME);
    }

    @Test
    void overlappingRunsCanReadErpButOnlyOneWritesAndRecordsSuccess() throws Exception {
        items(RAW_NAME);
        page(FIRST_QUERY, null, receipt("A", "MAT-459"));
        var readingItem = new CountDownLatch(1);
        var continueReading = new CountDownLatch(1);
        var firstRead = new AtomicBoolean(true);
        ADAPTER.duringItems =
                () -> {
                    if (!firstRead.getAndSet(false)) {
                        return;
                    }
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
                assertThat(done()).isOne();
                assertThat(names()).containsExactly(RAW_NAME);
            } finally {
                continueReading.countDown();
            }
            active.get(5, TimeUnit.SECONDS);
        }
        assertThat(ADAPTER.receiptQueries).containsExactly(FIRST_QUERY, FIRST_QUERY);
        assertThat(names()).containsExactly(RAW_NAME);
        assertThat(done()).isOne();
        assertThat(
                        jdbc.sql(
                                        """
                                        SELECT ended_at > created_at FROM venfit.task_run WHERE task = 'TXN_ITEM_REFLECT'
                                        """)
                                .query(Boolean.class)
                                .single())
                .isTrue();
    }

    private void confirmVendor(String code, long vendorId) {
        var candidate =
                read(MAPPINGS + "?mapKind=ERP_VENDOR_CODE")
                        .data()
                        .valueStream()
                        .filter(item -> code.equals(item.path("sourceKey").asString()))
                        .findFirst()
                        .orElseThrow();
        assertThat(
                        write(
                                        MAPPINGS
                                                + "/"
                                                + candidate.path("tenantCodeMapId").asString()
                                                + "/confirm",
                                        null,
                                        Map.of("vendorId", vendorId))
                                .status())
                .isEqualTo(200);
    }

    private void provideSpec() {
        jdbc.sql(
                        """
                        UPDATE venfit.receipt_record SET spec = '[{"axis":"길이","value":120,"unit":"mm"}]'
                        WHERE order_no = 'receipt-459'
                        """)
                .update();
    }

    private List<String> confirmedSites() {
        return jdbc.sql(
                        """
                        SELECT site_code FROM venfit.receipt_record
                        WHERE order_no = 'receipt-459' AND confirmed_at IS NOT NULL ORDER BY site_code
                        """)
                .query(String.class)
                .list();
    }

    private String missingCodeResult() {
        return jdbc.sql(
                        """
                        SELECT (result #>> '{missingItemCode,count}') || '/' ||
                               coalesce(result #>> '{missingItemCode,earliestCompletedOn}', '')
                        FROM venfit.task_run WHERE task = 'TXN_ITEM_REFLECT' AND status = 'DONE'
                        ORDER BY started_at DESC LIMIT 1
                        """)
                .query(String.class)
                .single();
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

    private String storedBusinessNumber() {
        return jdbc.sql(
                        "SELECT business_no FROM venfit.receipt_record WHERE order_no = 'receipt-459'")
                .query(String.class)
                .single();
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
        items("MAT-459", name);
    }

    private void items(String code, String name) {
        ADAPTER.items =
                json.writeValueAsString(
                        Map.of(
                                "result",
                                "SINGLE",
                                "items",
                                List.of(
                                        Map.of(
                                                "itemCode",
                                                code,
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
        return receipt(site, itemCode, "V459", "000-00-01014");
    }

    private static ErpReceipt receipt(
            String site, String itemCode, String supplierCode, String businessRegNo) {
        return new ErpReceipt(
                site, "receipt-459", "00001", supplierCode, businessRegNo, itemCode, "2026-12-27");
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
