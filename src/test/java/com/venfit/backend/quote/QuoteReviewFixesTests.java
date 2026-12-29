package com.venfit.backend.quote;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.Data;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.erpclient.ErpClient;
import com.venfit.backend.handoff.TransferDrafts;
import com.venfit.backend.quote.QuoteExtractor.Extracted;
import com.venfit.backend.quote.QuoteExtractor.Field;
import com.venfit.backend.quote.QuoteExtractor.Fields;
import com.venfit.backend.temp.TempCommon;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
@Import(TestQuoteSupport.class)
class QuoteReviewFixesTests {

    @Autowired Quotes quotes;
    @Autowired QuoteComparisons comparisons;
    @Autowired FinalReviews finalReviews;
    @Autowired TransferDrafts transferDrafts;
    @Autowired JdbcClient jdbc;
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired PlatformTransactionManager txManager;
    @MockitoBean ErpClient erpClient;

    private static final String ITEM =
            "견적번호: X-1\n품목: 글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm)\n수량: 2 EA\n";
    private static final String DELIVERY = "\n납기: 발주 후 10일 이내 입고 (달력일 기준)\n";

    @BeforeEach
    void reset() {
        TestQuoteSupport.reset();
        TempCommon.user = new CurrentUser("P20101", Set.of(Role.BUYER));
    }

    @AfterEach
    void restore() {
        TempCommon.user = new CurrentUser("P20101", Set.of(Role.BUYER));
    }

    @Test
    void issue1CompareRefreshesAfterU127UnitPriceAndU128SameQuoteSoU090Succeeds() throws Exception {
        OffsetDateTime deadline = OffsetDateTime.now(ZoneOffset.UTC).minusDays(1);
        var setup = QuoteFixtures.insertRfqAndThreeVendors(jdbc, deadline);

        // A) V14 유효 -> 비교표(v1) -> unitPrice BUYER_CONFIRMED -> 비교표(v2) -> U-090 성공
        UUID m14 =
                QuoteFixtures.insertReplyFromResource(
                        jdbc,
                        json,
                        setup.v14(),
                        "reply_V14.json",
                        "QUOTE",
                        deadline.minusHours(5),
                        false);
        UUID q14 = quotes.open(m14);
        quotes.extract(q14, new Quotes.ExtractRequest(null, m14), QuoteFixtures.LINE);

        var req = new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null);
        var comp1 = comparisons.compareForBuyer(QuoteFixtures.LINE, req);
        assertThat(comp1.versionNo()).isEqualTo(1);

        quotes.patchFields(
                q14,
                new Quotes.PatchFieldsRequest(
                        List.of(
                                new Quotes.FieldPatch(
                                        "unitPrice", "BUYER_CONFIRMED", 97000, "단가 확인"))));

        var comp2 = comparisons.compareForBuyer(QuoteFixtures.LINE, req);
        assertThat(comp2.versionNo()).isGreaterThan(comp1.versionNo());
        assertThat(comp2.quoteComparisonId()).isNotEqualTo(comp1.quoteComparisonId());

        // 견적이 바뀌지 않으면 같은 회차를 돌려준다.
        var comp2Again = comparisons.compareForBuyer(QuoteFixtures.LINE, req);
        assertThat(comp2Again.quoteComparisonId()).isEqualTo(comp2.quoteComparisonId());

        var fr1 =
                finalReviews.createForBuyer(
                        QuoteFixtures.LINE,
                        "00000000000000000000000000000148",
                        new FinalReviews.FinalReviewRequest(comp2.quoteComparisonId(), null));
        assertThat(fr1.status()).isEqualTo("READY");

        // B) 앞 견적 A로 비교표 -> INCOMPLETE B -> U-128로 A 확정 -> T-17 비교표 새 회차 -> U-090 성공
        UUID mB =
                QuoteFixtures.insertReplyFromResource(
                        jdbc,
                        json,
                        setup.v14(),
                        "reply_V16_no_amount.json",
                        "REVISED_QUOTE",
                        deadline.minusHours(3),
                        false);
        UUID qB = quotes.open(mB);
        quotes.extract(qB, new Quotes.ExtractRequest(null, mB), QuoteFixtures.LINE);
        quotes.confirmLatestQuote(
                setup.v14(), new Quotes.ConfirmLatestQuoteRequest(q14, "앞 견적 A가 최신"));

        var comp3 = comparisons.compareForTool(QuoteFixtures.LINE, req, QuoteFixtures.LINE);
        assertThat(comp3.versionNo()).isGreaterThan(comp2.versionNo());

        var fr2 =
                finalReviews.createForBuyer(
                        QuoteFixtures.LINE,
                        "00000000000000000000000000000149",
                        new FinalReviews.FinalReviewRequest(comp3.quoteComparisonId(), null));
        assertThat(fr2.status()).isEqualTo("READY");
    }

    @Test
    void issue2ClockTimestampAfterLineLockDetectsConcurrentU127AndSameTimestampAsStale()
            throws Exception {
        OffsetDateTime deadline = OffsetDateTime.now(ZoneOffset.UTC).minusDays(1);
        var setup = QuoteFixtures.insertRfqAndThreeVendors(jdbc, deadline);
        UUID m14 =
                QuoteFixtures.insertReplyFromResource(
                        jdbc,
                        json,
                        setup.v14(),
                        "reply_V14.json",
                        "QUOTE",
                        deadline.minusHours(5),
                        false);
        UUID q14 = quotes.open(m14);
        quotes.extract(q14, new Quotes.ExtractRequest(null, m14), QuoteFixtures.LINE);

        // Tx1이 먼저 시작(트랜잭션 시작 시각 고정)하고 품목행 잠금을 기다리는 동안, Tx2가 비교표·검토판을 만든 뒤 Tx1이 U-127을 실행한다.
        TransactionTemplate tx = new TransactionTemplate(txManager);
        CountDownLatch tx1Started = new CountDownLatch(1);
        CountDownLatch reviewCommitted = new CountDownLatch(1);

        CompletableFuture<Void> u127Future =
                CompletableFuture.runAsync(() ->
                        tx.executeWithoutResult(status -> {
                            jdbc.sql("SELECT 1").query(Integer.class).single();
                            tx1Started.countDown();
                            try {
                                assertThat(reviewCommitted.await(10, TimeUnit.SECONDS)).isTrue();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new RuntimeException(e);
                            }
                            quotes.patchFields(
                                    q14,
                                    new Quotes.PatchFieldsRequest(
                                            List.of(
                                                    new Quotes.FieldPatch(
                                                            "finalAmount",
                                                            "BUYER_CONFIRMED",
                                                            195000,
                                                            "동시 수정"))));
                        }));

        assertThat(tx1Started.await(5, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(30);

        var comp =
                comparisons.compareForBuyer(
                        QuoteFixtures.LINE,
                        new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null));
        var review =
                finalReviews.createForBuyer(
                        QuoteFixtures.LINE,
                        "00000000000000000000000000000150",
                        new FinalReviews.FinalReviewRequest(comp.quoteComparisonId(), null));
        reviewCommitted.countDown();
        u127Future.join();

        OffsetDateTime quoteUpdatedAt =
                jdbc.sql("SELECT updated_at FROM venfit.quote WHERE quote_id = ?")
                        .param(q14)
                        .query(OffsetDateTime.class)
                        .single();
        OffsetDateTime reviewCreatedAt =
                jdbc.sql(
                                "SELECT created_at FROM venfit.quote_comparison WHERE quote_comparison_id = ?")
                        .param(review.quoteComparisonId())
                        .query(OffsetDateTime.class)
                        .single();
        assertThat(quoteUpdatedAt).isAfterOrEqualTo(reviewCreatedAt);

        // 옛 비교표로 U-090 -> 409 REVIEW_VERSION_STALE, 옛 검토판으로 U-096 -> 409 REVIEW_VERSION_STALE
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/final-reviews",
                                        QuoteFixtures.LINE)
                                .header("Idempotency-Key", "00000000000000000000000000000146")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"basisQuoteComparisonId\":\""
                                                + comp.quoteComparisonId()
                                                + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("REVIEW_VERSION_STALE"));
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/erp-transfers",
                                        QuoteFixtures.LINE)
                                .header("Idempotency-Key", "00000000000000000000000000000001")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                Map.of(
                                                        "quoteComparisonId",
                                                                review.quoteComparisonId(),
                                                        "rfqVendorId", setup.v14(),
                                                        "selectionReason", "선정",
                                                        "draftId", UUID.randomUUID(),
                                                        "versionNo", 1,
                                                        "approvedPayloadHash", "a".repeat(64)))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("REVIEW_VERSION_STALE"));

        // 같은 시각(updated_at == created_at)도 바뀐 것으로 본다.
        var compFresh =
                comparisons.compareForBuyer(
                        QuoteFixtures.LINE,
                        new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null));
        jdbc.sql(
                        "UPDATE venfit.quote SET updated_at = (SELECT created_at FROM venfit.quote_comparison WHERE quote_comparison_id = ?) WHERE quote_id = ?")
                .params(compFresh.quoteComparisonId(), q14)
                .update();
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/final-reviews",
                                        QuoteFixtures.LINE)
                                .header("Idempotency-Key", "00000000000000000000000000000147")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"basisQuoteComparisonId\":\""
                                                + compFresh.quoteComparisonId()
                                                + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("REVIEW_VERSION_STALE"));
        var compAfterSameTs =
                comparisons.compareForBuyer(
                        QuoteFixtures.LINE,
                        new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null));
        assertThat(compAfterSameTs.quoteComparisonId()).isNotEqualTo(compFresh.quoteComparisonId());
    }

    @Test
    void issue3RawItemTextChangeReevaluatesItemMatchAndAllowsSameRequestItemMatchConfirm()
            throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        UUID m14 =
                QuoteFixtures.insertReplyFromResource(
                        jdbc,
                        json,
                        setup.v14(),
                        "reply_V14.json",
                        "QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC).minusHours(1),
                        false);
        UUID q14 = quotes.open(m14);
        quotes.extract(q14, new Quotes.ExtractRequest(null, m14), QuoteFixtures.LINE);
        assertThat(quoteStatus(q14)).isEqualTo("VALID");

        // 1) rawItemText 불일치 -> item_match 일치 해제, INCOMPLETE
        mvc.perform(
                        patch("/api/v1/quotes/{id}/fields", q14)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Quotes.PatchFieldsRequest(
                                                        List.of(
                                                                new Quotes.FieldPatch(
                                                                        "rawItemText",
                                                                        "MISMATCH",
                                                                        null,
                                                                        "품목명 상이"))))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("INCOMPLETE"))
                .andExpect(jsonPath("$.data.missingFields[?(@=='itemMatch')]").exists());

        // 2) 다른 품목으로 rawItemText 확인 -> item_match 미일치, INCOMPLETE
        mvc.perform(
                        patch("/api/v1/quotes/{id}/fields", q14)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Quotes.PatchFieldsRequest(
                                                        List.of(
                                                                new Quotes.FieldPatch(
                                                                        "rawItemText",
                                                                        "BUYER_CONFIRMED",
                                                                        "완전히 다른 볼트 M8",
                                                                        "PDF 원문 확인"))))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("INCOMPLETE"))
                .andExpect(jsonPath("$.data.missingFields[?(@=='itemMatch')]").exists());

        // 3) 요청 품목명과 규격이 포함된 원문으로 확인 -> T-16과 같은 규칙으로 일치, VALID
        mvc.perform(
                        patch("/api/v1/quotes/{id}/fields", q14)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Quotes.PatchFieldsRequest(
                                                        List.of(
                                                                new Quotes.FieldPatch(
                                                                        "rawItemText",
                                                                        "BUYER_CONFIRMED",
                                                                        "글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm)",
                                                                        "원문 확인"))))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("VALID"));

        // 4) 다른 표기인데 같은 품목이면 같은 요청에 itemMatch와 함께 확인(순서 무관) -> VALID
        mvc.perform(
                        patch("/api/v1/quotes/{id}/fields", q14)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Quotes.PatchFieldsRequest(
                                                        List.of(
                                                                new Quotes.FieldPatch(
                                                                        "itemMatch",
                                                                        "BUYER_CONFIRMED",
                                                                        true,
                                                                        "도면 번호 일치"),
                                                                new Quotes.FieldPatch(
                                                                        "rawItemText",
                                                                        "BUYER_CONFIRMED",
                                                                        "세라믹 핀 별칭 A",
                                                                        "견적서 표기"))))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("VALID"));
    }

    @Test
    void issue4BuyerConfirmedDeliveryOverridesOtherSideClearsColumnAndReachesComparisonAndT22()
            throws Exception {
        OffsetDateTime deadline = OffsetDateTime.now(ZoneOffset.UTC).minusDays(1);
        var setup = QuoteFixtures.insertRfqAndThreeVendors(jdbc, deadline);
        jdbc.sql("UPDATE venfit.rfq_vendor SET erp_rfq_no = 'RFQ-14' WHERE rfq_vendor_id = ?")
                .param(setup.v14())
                .update();
        when(erpClient.supplierByCode(anyString(), anyString()))
                .thenReturn(
                        new Data<>(
                                new ErpClient.Supplier("V14", true, true, null, true, List.of())));
        when(erpClient.preflightQuotations(anyString(), any()))
                .thenReturn(
                        new Data<>(
                                new ErpClient.PreflightResults(
                                        List.of(
                                                new ErpClient.PreflightResult(
                                                        "V14", true, null)))));

        // A) 확정 납품일(2027-01-25) 견적 -> 담당자가 일수(5일, 달력일) 확인 -> delivery_date 비워지고 비교표·T-22가 일수를 사용
        UUID mDate =
                QuoteFixtures.insertReply(
                        jdbc,
                        setup.v14(),
                        "<fixed-date@test>",
                        "sales@v14.example",
                        "RE",
                        ITEM + "합계: 196,000원\n납기: 2027-01-25 입고\n",
                        "QUOTE",
                        deadline.minusHours(4),
                        false,
                        null);
        UUID q14 = quotes.open(mDate);
        quotes.extract(q14, new Quotes.ExtractRequest(null, mDate), QuoteFixtures.LINE);
        assertThat(quoteStatus(q14)).isEqualTo("VALID");

        quotes.patchFields(
                q14,
                new Quotes.PatchFieldsRequest(
                        List.of(
                                new Quotes.FieldPatch(
                                        "leadTimeDays", "BUYER_CONFIRMED", 5, "발주 후 5일 확인"),
                                new Quotes.FieldPatch(
                                        "leadTimeBasis",
                                        "BUYER_CONFIRMED",
                                        "CALENDAR_DAYS",
                                        "달력일 확인"))));
        var rowA =
                jdbc.sql(
                                "SELECT delivery_date, lead_time_days, lead_time_basis, status FROM venfit.quote WHERE quote_id = ?")
                        .param(q14)
                        .query()
                        .singleRow();
        assertThat(rowA.get("status")).isEqualTo("VALID");
        assertThat(rowA.get("delivery_date")).isNull();
        assertThat(rowA.get("lead_time_days")).isEqualTo(5);
        assertThat(rowA.get("lead_time_basis")).isEqualTo("CALENDAR_DAYS");

        var compA =
                comparisons.compareForBuyer(
                        QuoteFixtures.LINE,
                        new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null));
        var compRowA =
                compA.rows().stream()
                        .filter(r -> r.rfqVendorId().equals(setup.v14()))
                        .findFirst()
                        .orElseThrow();
        assertThat(compRowA.leadTimeKind()).isEqualTo("LEAD_DAYS");
        assertThat(compRowA.expectedArrivalDate()).isEqualTo(LocalDate.of(2027, 1, 6));

        finalReviews.createForBuyer(
                QuoteFixtures.LINE,
                "00000000000000000000000000000151",
                new FinalReviews.FinalReviewRequest(compA.quoteComparisonId(), null));
        var draftA =
                transferDrafts.prepareForTool(
                        new ToolRun(UUID.randomUUID(), "FINAL_REVIEW", "P20101"),
                        QuoteFixtures.LINE,
                        QuoteFixtures.LINE);
        assertThat(draftA.targets()).hasSize(1);
        assertThat(draftA.targets().getFirst().deliveryDate()).isNull();
        assertThat(draftA.targets().getFirst().leadTimeDays()).isEqualTo(5);

        // B) 메일 날짜 vs PDF 일수 불일치(deliveryDate=MISMATCH) -> 담당자가 leadTimeDays+leadTimeBasis 확인 ->
        // VALID(다른 쪽 불일치가 막지 않음)
        UUID mCross =
                QuoteFixtures.insertReply(
                        jdbc,
                        setup.v01(),
                        "<cross-del@test>",
                        "sales@hangyeol.example",
                        "RE",
                        ITEM + "합계: 200,000원\n납기: 2027-01-05 입고\n",
                        "QUOTE",
                        deadline.minusHours(4),
                        false,
                        null);
        UUID q01 = quotes.open(mCross);
        quotes.extract(
                q01,
                new Quotes.ExtractRequest(
                        ITEM + "합계: 200,000원\n납기: 발주 후 15일 이내 입고 (달력일 기준)\n", mCross),
                QuoteFixtures.LINE);
        assertThat(quoteStatus(q01)).isEqualTo("INCOMPLETE");

        // 기준 없이 일수만 확인하면 아직 INCOMPLETE
        var rDaysOnly =
                quotes.patchFields(
                        q01,
                        new Quotes.PatchFieldsRequest(
                                List.of(
                                        new Quotes.FieldPatch(
                                                "leadTimeDays",
                                                "BUYER_CONFIRMED",
                                                15,
                                                "PDF 15일 채택"))));
        assertThat(rDaysOnly.status()).isEqualTo("INCOMPLETE");
        assertThat(rDaysOnly.missingFields()).contains("leadTimeBasis");

        // 기준까지 확인하면 deliveryDate MISMATCH가 있어도 VALID
        var rWithBasis =
                quotes.patchFields(
                        q01,
                        new Quotes.PatchFieldsRequest(
                                List.of(
                                        new Quotes.FieldPatch(
                                                "leadTimeBasis",
                                                "BUYER_CONFIRMED",
                                                "CALENDAR_DAYS",
                                                "달력일 확인"))));
        assertThat(rWithBasis.status()).isEqualTo("VALID");
        assertThat(
                        jdbc.sql("SELECT delivery_date FROM venfit.quote WHERE quote_id = ?")
                                .param(q01)
                                .query()
                                .singleRow()
                                .get("delivery_date"))
                .isNull();

        // C) 둘 다 함께 확인하면 둘 다 둔다.
        var rBoth =
                quotes.patchFields(
                        q14,
                        new Quotes.PatchFieldsRequest(
                                List.of(
                                        new Quotes.FieldPatch(
                                                "deliveryDate",
                                                "BUYER_CONFIRMED",
                                                "2027-01-12",
                                                "확정일 확인"),
                                        new Quotes.FieldPatch(
                                                "leadTimeDays", "BUYER_CONFIRMED", 11, "상대일 확인"),
                                        new Quotes.FieldPatch(
                                                "leadTimeBasis",
                                                "BUYER_CONFIRMED",
                                                "CALENDAR_DAYS",
                                                "달력일 확인"))));
        assertThat(rBoth.status()).isEqualTo("VALID");
        var rowBoth =
                jdbc.sql(
                                "SELECT delivery_date, lead_time_days, lead_time_basis FROM venfit.quote WHERE quote_id = ?")
                        .param(q14)
                        .query()
                        .singleRow();
        assertThat(rowBoth.get("delivery_date")).isNotNull();
        assertThat(rowBoth.get("lead_time_days")).isEqualTo(11);
        assertThat(rowBoth.get("lead_time_basis")).isEqualTo("CALENDAR_DAYS");

        // D) 날짜만 확인하면 일수·기준 열을 비운다.
        quotes.patchFields(
                q14,
                new Quotes.PatchFieldsRequest(
                        List.of(
                                new Quotes.FieldPatch(
                                        "deliveryDate",
                                        "BUYER_CONFIRMED",
                                        "2027-01-14",
                                        "날짜로 확정"))));
        var rowDateOnly =
                jdbc.sql(
                                "SELECT delivery_date, lead_time_days, lead_time_basis FROM venfit.quote WHERE quote_id = ?")
                        .param(q14)
                        .query()
                        .singleRow();
        assertThat(rowDateOnly.get("delivery_date").toString()).isEqualTo("2027-01-14");
        assertThat(rowDateOnly.get("lead_time_days")).isNull();
        assertThat(rowDateOnly.get("lead_time_basis")).isNull();
    }

    @Test
    void issue5ConcurrentU127AndT16OnSameVendorTwentyTimesHasZeroDeadlocks() throws Exception {
        OffsetDateTime base = OffsetDateTime.now(ZoneOffset.UTC).minusHours(5);
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        UUID mA =
                QuoteFixtures.insertReplyFromResource(
                        jdbc, json, setup.v14(), "reply_V14.json", "QUOTE", base, false);
        UUID qA = quotes.open(mA);
        quotes.extract(qA, new Quotes.ExtractRequest(null, mA), QuoteFixtures.LINE);

        for (int i = 0; i < 20; i++) {
            int round = i;
            UUID targetA = qA;
            UUID mB =
                    QuoteFixtures.insertReply(
                            jdbc,
                            setup.v14(),
                            "<race-b-" + i + "@test>",
                            "sales@v14.example",
                            "RE: " + i,
                            ITEM + "합계: " + (190000 + i) + "원" + DELIVERY,
                            "REVISED_QUOTE",
                            base.plusMinutes(i + 1),
                            false,
                            null);
            UUID qB = quotes.open(mB);

            // 같은 업체의 견적 A 수정(U-127)과 B 추출(T-16)을 동시에 실행한다.
            CyclicBarrier barrier = new CyclicBarrier(2);
            CompletableFuture<Void> fEdit =
                    CompletableFuture.runAsync(() -> {
                        try {
                            barrier.await(5, TimeUnit.SECONDS);
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                        try {
                            quotes.patchFields(
                                    targetA,
                                    new Quotes.PatchFieldsRequest(
                                            List.of(
                                                    new Quotes.FieldPatch(
                                                            "paymentTerms",
                                                            "BUYER_CONFIRMED",
                                                            "조건-" + round,
                                                            "동시 시험-" + round))));
                        } catch (com.venfit.backend.common.ApiException e) {
                            // B 추출이 먼저 끝나 A가 SUPERSEDED가 되면 422 VALIDATION_FAILED가 정상이다.
                            assertThat(e.code().name()).isEqualTo("VALIDATION_FAILED");
                        }
                    });
            CompletableFuture<Void> fExtract =
                    CompletableFuture.runAsync(() -> {
                        try {
                            barrier.await(5, TimeUnit.SECONDS);
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                        quotes.extract(qB, new Quotes.ExtractRequest(null, mB), QuoteFixtures.LINE);
                    });
            CompletableFuture.allOf(fEdit, fExtract).join();
            assertThat(quoteStatus(qB)).isEqualTo("VALID");
            // 다음 회차에 qA가 다시 수정 가능하도록 새로 만든 qB를 다음 대상 A로 쓰지 않고, 방금 유효해진 qB를 다음 A로 넘긴다.
            qA = qB;
        }
    }

    @Test
    void issue6StrictAmountFormatAndNoDoublePrecisionLossInU127AndT16() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        UUID mail =
                QuoteFixtures.insertReplyFromResource(
                        jdbc,
                        json,
                        setup.v16(),
                        "reply_V16_no_amount.json",
                        "QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC).minusHours(1),
                        false);
        UUID q = quotes.open(mail);
        quotes.extract(q, new Quotes.ExtractRequest(null, mail), QuoteFixtures.LINE);

        // 잘못된 문자열 형식 및 Double 반올림 함정(1.0000000000000001) 모두 422 VALIDATION_FAILED
        for (String rawJsonValue :
                List.of(
                        "\"196,00\"",
                        "\"1960,000\"",
                        "\"196 000\"",
                        "\"196원000\"",
                        "\"₩196,000원\"",
                        "\"KRW 196,000\"",
                        "\"196,000원원\"",
                        "\"1e5\"",
                        "1.0000000000000001")) {
            String body =
                    "{\"fields\":[{\"name\":\"finalAmount\",\"status\":\"BUYER_CONFIRMED\",\"value\":"
                            + rawJsonValue
                            + ",\"evidence\":\"근거\"}]}";
            mvc.perform(
                            patch("/api/v1/quotes/{id}/fields", q)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(body))
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
        }

        // 허용 형식: 196000, 196,000, 앞 ₩ 하나, 뒤 원·KRW 하나, 16자리 큰 정수(Double 정밀도 손실 없음)
        for (var ok :
                List.of(
                        List.of("\"196000\"", "196000.00"),
                        List.of("\"196,000\"", "196000.00"),
                        List.of("\"₩196,000\"", "196000.00"),
                        List.of("\"196,000원\"", "196000.00"),
                        List.of("\"196,000 KRW\"", "196000.00"),
                        List.of("9999999999999999", "9999999999999999.00"))) {
            String body =
                    "{\"fields\":[{\"name\":\"finalAmount\",\"status\":\"BUYER_CONFIRMED\",\"value\":"
                            + ok.getFirst()
                            + ",\"evidence\":\"확인-"
                            + ok.getFirst().replace("\"", "")
                            + "\"}]}";
            mvc.perform(
                            patch("/api/v1/quotes/{id}/fields", q)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(body))
                    .andExpect(status().isOk())
                    .andExpect(
                            jsonPath("$.data.fieldStatus.finalAmount.value").value(ok.getLast()));
        }

        // T-16에서도 잘못된 쉼표 묶음("196,00")은 읽지 못한 값(UNVERIFIED)으로 둔다.
        UUID mBad =
                QuoteFixtures.insertReply(
                        jdbc,
                        setup.v14(),
                        "<bad-comma@test>",
                        "sales@v14.example",
                        "RE",
                        ITEM + "합계: 196,00원" + DELIVERY,
                        "QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC),
                        false,
                        null);
        UUID qBad = quotes.open(mBad);
        TestQuoteSupport.overrideExtractor =
                (b, md) -> {
                    Fields f = TestQuoteSupport.parse(b, "mail");
                    return Extracted.mailOnly(
                            new Fields(
                                    f.vendorQuoteNo(),
                                    f.rawItemText(),
                                    null,
                                    null,
                                    f.quotedQty(),
                                    f.uom(),
                                    new Field("196,00원", "합계: 196,00원", "mail:L4"),
                                    null,
                                    f.deliveryDate(),
                                    f.leadTimeDays(),
                                    f.leadTimeBasis(),
                                    f.deliveryRaw(),
                                    null,
                                    null,
                                    null,
                                    null));
                };
        quotes.extract(qBad, new Quotes.ExtractRequest(null, mBad), QuoteFixtures.LINE);
        assertThat(quoteStatus(qBad)).isEqualTo("INCOMPLETE");
    }

    @Test
    void issue7BoundsCheckForLeadTimeDaysDatesAmountsAndQtyInU127AndT16() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        UUID mail =
                QuoteFixtures.insertReplyFromResource(
                        jdbc,
                        json,
                        setup.v14(),
                        "reply_V14.json",
                        "QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC).minusHours(1),
                        false);
        UUID q = quotes.open(mail);
        quotes.extract(q, new Quotes.ExtractRequest(null, mail), QuoteFixtures.LINE);

        // U-127 범위 초과 -> 422 VALIDATION_FAILED
        for (String patchJson :
                List.of(
                        "{\"fields\":[{\"name\":\"leadTimeDays\",\"status\":\"BUYER_CONFIRMED\",\"value\":0,\"evidence\":\"근거\"}]}",
                        "{\"fields\":[{\"name\":\"leadTimeDays\",\"status\":\"BUYER_CONFIRMED\",\"value\":3651,\"evidence\":\"근거\"}]}",
                        "{\"fields\":[{\"name\":\"leadTimeDays\",\"status\":\"BUYER_CONFIRMED\",\"value\":999999999,\"evidence\":\"근거\"}]}",
                        "{\"fields\":[{\"name\":\"deliveryDate\",\"status\":\"BUYER_CONFIRMED\",\"value\":\"1999-12-31\",\"evidence\":\"근거\"}]}",
                        "{\"fields\":[{\"name\":\"deliveryDate\",\"status\":\"BUYER_CONFIRMED\",\"value\":\"2101-01-01\",\"evidence\":\"근거\"}]}",
                        "{\"fields\":[{\"name\":\"validUntil\",\"status\":\"BUYER_CONFIRMED\",\"value\":\"1999-12-31\",\"evidence\":\"근거\"}]}",
                        "{\"fields\":[{\"name\":\"validUntil\",\"status\":\"BUYER_CONFIRMED\",\"value\":\"2101-01-01\",\"evidence\":\"근거\"}]}",
                        "{\"fields\":[{\"name\":\"finalAmount\",\"status\":\"BUYER_CONFIRMED\",\"value\":10000000000000000,\"evidence\":\"근거\"}]}",
                        "{\"fields\":[{\"name\":\"quotedQty\",\"status\":\"BUYER_CONFIRMED\",\"value\":1000000000000000,\"evidence\":\"근거\"}]}")) {
            mvc.perform(
                            patch("/api/v1/quotes/{id}/fields", q)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(patchJson))
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
        }

        // T-16 범위 초과 -> DB 오류 없이 UNVERIFIED(INCOMPLETE)
        for (String snippet :
                List.of(
                        "합계: 196,000원\n납기: 발주 후 0일 이내 입고 (달력일 기준)\n",
                        "합계: 196,000원\n납기: 발주 후 3651일 이내 입고 (달력일 기준)\n",
                        "합계: 196,000원\n납기: 2101-01-01 입고\n",
                        "합계: 196,000원\n납기: 1999-12-31 입고\n",
                        "합계: 10000000000000000원" + DELIVERY)) {
            UUID m =
                    QuoteFixtures.insertReply(
                            jdbc,
                            setup.v16(),
                            "<bound-" + UUID.randomUUID() + "@test>",
                            "sales@v16.example",
                            "RE",
                            ITEM + snippet,
                            "QUOTE",
                            OffsetDateTime.now(ZoneOffset.UTC),
                            false,
                            null);
            UUID qOut = quotes.open(m);
            quotes.extract(qOut, new Quotes.ExtractRequest(null, m), QuoteFixtures.LINE);
            assertThat(quoteStatus(qOut)).as(snippet).isEqualTo("INCOMPLETE");
        }
    }

    @Test
    void issue8NulCharRejectedWith422InU127U128AndT16() throws Exception {
        OffsetDateTime t1 = OffsetDateTime.now(ZoneOffset.UTC).minusHours(2);
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        UUID m1 =
                QuoteFixtures.insertReplyFromResource(
                        jdbc, json, setup.v14(), "reply_V14.json", "QUOTE", t1, false);
        UUID q1 = quotes.open(m1);
        quotes.extract(q1, new Quotes.ExtractRequest(null, m1), QuoteFixtures.LINE);
        UUID m2 =
                QuoteFixtures.insertReplyFromResource(
                        jdbc, json, setup.v14(), "reply_V14.json", "REVISED_QUOTE", t1, false);
        UUID q2 = quotes.open(m2);
        quotes.extract(q2, new Quotes.ExtractRequest(null, m2), QuoteFixtures.LINE);

        // U-127 evidence·value에 \u0000 -> 422 VALIDATION_FAILED
        mvc.perform(
                        patch("/api/v1/quotes/{id}/fields", q1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"fields\":[{\"name\":\"paymentTerms\",\"status\":\"MISMATCH\",\"evidence\":\"근거\\u0000포함\"}]}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
        mvc.perform(
                        patch("/api/v1/quotes/{id}/fields", q1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"fields\":[{\"name\":\"paymentTerms\",\"status\":\"BUYER_CONFIRMED\",\"value\":\"현금\\u0000결제\",\"evidence\":\"정상 근거\"}]}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));

        // U-128 reason에 \u0000 -> 422 VALIDATION_FAILED
        mvc.perform(
                        put("/api/v1/rfq-vendors/{id}/latest-quote", setup.v14())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"quoteId\":\"" + q2 + "\",\"reason\":\"사유\\u0000포함\"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));

        // T-16 추출 텍스트 값에 \u0000 -> 제거하지 않고 422 VALIDATION_FAILED
        UUID mNul =
                QuoteFixtures.insertReply(
                        jdbc,
                        setup.v16(),
                        "<nul@test>",
                        "sales@v16.example",
                        "RE",
                        ITEM + "합계: 196,000원\n결제조건: 현금\u0000결제" + DELIVERY,
                        "QUOTE",
                        t1,
                        false,
                        null);
        UUID qNul = quotes.open(mNul);
        mvc.perform(
                        post("/tools/v1/quotes/{id}/extract", qNul)
                                .header("X-Pr-Line-Id", QuoteFixtures.LINE)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"mailMessageId\":\"" + mNul + "\"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
    }

    @Test
    void issue9RemovedEndedNegotiatingVendorStatusPreservedAndRemovedEndedBlockedOnU127AndU128()
            throws Exception {
        OffsetDateTime t1 = OffsetDateTime.now(ZoneOffset.UTC).minusHours(3);
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));

        // 1) NEGOTIATING: T-16, U-127, U-128 모두 최신·유효는 갱신하되 업체 상태 NEGOTIATING은 유지
        jdbc.sql("UPDATE venfit.rfq_vendor SET status = 'NEGOTIATING' WHERE rfq_vendor_id = ?")
                .param(setup.v14())
                .update();
        UUID m14a =
                QuoteFixtures.insertReplyFromResource(
                        jdbc, json, setup.v14(), "reply_V14.json", "QUOTE", t1, false);
        UUID q14a = quotes.open(m14a);
        quotes.extract(q14a, new Quotes.ExtractRequest(null, m14a), QuoteFixtures.LINE);
        assertThat(vendorStatus(setup.v14())).isEqualTo("NEGOTIATING");
        assertThat(vendorLatestQuoteId(setup.v14())).isEqualTo(q14a);

        quotes.patchFields(
                q14a,
                new Quotes.PatchFieldsRequest(
                        List.of(new Quotes.FieldPatch("finalAmount", "MISMATCH", null, "불일치"))));
        assertThat(quoteStatus(q14a)).isEqualTo("INCOMPLETE");
        assertThat(vendorStatus(setup.v14())).isEqualTo("NEGOTIATING");

        quotes.patchFields(
                q14a,
                new Quotes.PatchFieldsRequest(
                        List.of(
                                new Quotes.FieldPatch(
                                        "finalAmount", "BUYER_CONFIRMED", 195000, "확인"))));
        assertThat(quoteStatus(q14a)).isEqualTo("VALID");
        assertThat(vendorStatus(setup.v14())).isEqualTo("NEGOTIATING");

        UUID m14b =
                QuoteFixtures.insertReplyFromResource(
                        jdbc, json, setup.v14(), "reply_V14.json", "REVISED_QUOTE", t1, false);
        UUID q14b = quotes.open(m14b);
        quotes.extract(q14b, new Quotes.ExtractRequest(null, m14b), QuoteFixtures.LINE);
        assertThat(vendorStatus(setup.v14())).isEqualTo("NEGOTIATING");
        quotes.confirmLatestQuote(setup.v14(), new Quotes.ConfirmLatestQuoteRequest(q14b, "확정"));
        assertThat(vendorStatus(setup.v14())).isEqualTo("NEGOTIATING");
        assertThat(vendorLatestQuoteId(setup.v14())).isEqualTo(q14b);

        // 2) REMOVED / ENDED: T-16은 상태 덮지 않고 최신 견적만 갱신, U-127·U-128은 422 VENDOR_NOT_ELIGIBLE
        for (var pair :
                List.of(Map.entry(setup.v01(), "REMOVED"), Map.entry(setup.v16(), "ENDED"))) {
            UUID rvId = pair.getKey();
            String st = pair.getValue();
            jdbc.sql("UPDATE venfit.rfq_vendor SET status = ? WHERE rfq_vendor_id = ?")
                    .params(st, rvId)
                    .update();
            UUID m =
                    QuoteFixtures.insertReplyFromResource(
                            jdbc, json, rvId, "reply_V01.json", "QUOTE", t1, false);
            UUID q = quotes.open(m);
            quotes.extract(q, new Quotes.ExtractRequest(null, m), QuoteFixtures.LINE);
            assertThat(quoteStatus(q)).isEqualTo("VALID");
            assertThat(vendorLatestQuoteId(rvId)).isEqualTo(q);
            assertThat(vendorStatus(rvId)).isEqualTo(st);

            mvc.perform(
                            patch("/api/v1/quotes/{id}/fields", q)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(
                                            "{\"fields\":[{\"name\":\"paymentTerms\",\"status\":\"MISMATCH\",\"evidence\":\"근거\"}]}"))
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.error.code").value("VENDOR_NOT_ELIGIBLE"));

            mvc.perform(
                            put("/api/v1/rfq-vendors/{id}/latest-quote", rvId)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"quoteId\":\"" + q + "\"}"))
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.error.code").value("VENDOR_NOT_ELIGIBLE"));
        }
    }

    /** 같은 글자를 다시 확인하면 품목 판정이 그대로고, 추출기가 다른 품목이라고 한 견적은 itemMatch를 확인해야 유효해진다. */
    @Test
    void confirmingItemTextKeepsTheExtractorsJudgement() {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        UUID rejected = extractWithItem(setup.v14(), "글라스 리프트 핀 (φ9 x 200mm)", false, null);
        assertThat(quoteStatus(rejected)).isEqualTo("INCOMPLETE");
        assertThat(confirm(rejected, "rawItemText", "글라스 리프트 핀 (φ9 x 200mm)").missingFields())
                .containsExactly("itemMatch");
        assertThat(confirm(rejected, "rawItemText", "글라스 리프트 핀 (φ6 x 120mm)").missingFields())
                .containsExactly("itemMatch");
        assertThat(confirm(rejected, "itemMatch", true).status()).isEqualTo("VALID");
        // 품목 일치를 확인했어도 품목명을 다시 바꾸면 추출기의 판단이 살아 있어 다시 확인해야 한다
        quotes.patchFields(
                rejected,
                new Quotes.PatchFieldsRequest(
                        List.of(new Quotes.FieldPatch("rawItemText", "MISMATCH", null, "다른 품목"))));
        assertThat(confirm(rejected, "rawItemText", "글라스 리프트 핀 (φ9 x 200mm)").missingFields())
                .containsExactly("itemMatch");

        UUID alias = extractWithItem(setup.v01(), "리프트핀 글라스 (알루미나 세라믹, φ6 x 120mm)", true, null);
        assertThat(quoteStatus(alias)).isEqualTo("VALID");
        assertThat(confirm(alias, "rawItemText", "리프트핀 글라스 (알루미나 세라믹, φ6 x 120mm)").status())
                .isEqualTo("VALID");

        // 확인한 뒤 다른 품목명으로 바꾸면 예전 확인은 남지 않는다
        confirm(alias, "itemMatch", true);
        var changed = confirm(alias, "rawItemText", "볼트 M8");
        assertThat(changed.missingFields()).containsExactly("itemMatch");
        assertThat(changed.fieldStatus()).doesNotContainKey("itemMatch");

        // 품목이 다르다고 표시하면 추출기 판단은 남고, 품목명을 고쳐도 일치로 돌아가지 않는다
        UUID other = extractWithItem(setup.v16(), "글라스 리프트 핀 (φ9 x 200mm)", false, null);
        quotes.patchFields(
                other,
                new Quotes.PatchFieldsRequest(
                        List.of(new Quotes.FieldPatch("itemMatch", "MISMATCH", null, "규격 다름"))));
        confirm(other, "rawItemText", "글라스 리프트 핀 (φ6 x 120mm)");
        assertThat(
                        jdbc.sql(
                                        "SELECT (item_match ->> 'matched') || (item_match ->> 'extractorMatched') FROM venfit.quote WHERE quote_id = ?")
                                .param(other)
                                .query(String.class)
                                .single())
                .isEqualTo("falsefalse");
    }

    /** 품목명을 읽지 못한 견적도 품목명이 다르다고 표시하면 앞서 확인한 품목 일치가 풀린다. */
    @Test
    void mismatchedItemTextUndoesTheConfirmedMatchEvenWhenTextIsMissing() {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        UUID quote = extractWithItem(setup.v14(), "글라스 리프트 핀", null, null);
        jdbc.sql("UPDATE venfit.quote SET raw_item_text = NULL WHERE quote_id = ?")
                .param(quote)
                .update();
        assertThat(confirm(quote, "itemMatch", true).status()).isEqualTo("VALID");
        var undone =
                quotes.patchFields(
                        quote,
                        new Quotes.PatchFieldsRequest(
                                List.of(
                                        new Quotes.FieldPatch(
                                                "rawItemText", "MISMATCH", null, "다른 품목"))));
        assertThat(undone.status()).isEqualTo("INCOMPLETE");
        assertThat(undone.missingFields()).containsExactly("itemMatch");
    }

    @Test
    void leadTimeBasisAloneKeepsTheDateAndClearedValuesStayInFieldStatus() {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        UUID mail =
                QuoteFixtures.insertReply(
                        jdbc,
                        setup.v14(),
                        "<date-only@test>",
                        "sales@v14.example",
                        "RE",
                        ITEM + "합계: 196,000원\n납기: 2027-01-20 입고\n",
                        "QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC),
                        false,
                        null);
        UUID quote = quotes.open(mail);
        quotes.extract(quote, new Quotes.ExtractRequest(null, mail), QuoteFixtures.LINE);
        assertThat(confirm(quote, "leadTimeBasis", "CALENDAR_DAYS").status()).isEqualTo("VALID");
        assertThat(
                        jdbc.sql("SELECT delivery_date::text FROM venfit.quote WHERE quote_id = ?")
                                .param(quote)
                                .query(String.class)
                                .single())
                .isEqualTo("2027-01-20");

        assertThat(confirm(quote, "leadTimeDays", 5).status()).isEqualTo("VALID");
        assertThat(
                        jdbc.sql(
                                        "SELECT (field_status -> 'deliveryDate' ->> 'value') || (field_status -> 'deliveryDate' ->> 'status') FROM venfit.quote WHERE quote_id = ?")
                                .param(quote)
                                .query(String.class)
                                .single())
                .isEqualTo("2027-01-20UNVERIFIED");

        assertThat(confirm(quote, "deliveryDate", "2027-01-22").status()).isEqualTo("VALID");
        assertThat(
                        jdbc.sql(
                                        "SELECT (field_status -> 'leadTimeBasis' ->> 'value') || (field_status -> 'leadTimeBasis' ->> 'status') FROM venfit.quote WHERE quote_id = ?")
                                .param(quote)
                                .query(String.class)
                                .single())
                .isEqualTo("CALENDAR_DAYSUNVERIFIED");
    }

    @Test
    void hugeExponentsAreRefusedAndWholeDecimalDaysAreRead() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        UUID quote =
                extractWithItem(
                        setup.v14(),
                        "글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm)",
                        null,
                        new Field("10.0", "발주 후 10일 이내 입고", "mail:L5"));
        assertThat(quoteStatus(quote)).isEqualTo("VALID");
        for (String name :
                List.of("finalAmount", "unitPrice", "quotedQty", "moq", "leadTimeDays")) {
            mvc.perform(
                            patch("/api/v1/quotes/{id}/fields", quote)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(
                                            "{\"fields\":[{\"name\":\""
                                                    + name
                                                    + "\",\"status\":\"BUYER_CONFIRMED\",\"value\":1e2147483647,\"evidence\":\"근거\"}]}"))
                    .andExpect(status().isUnprocessableContent());
        }
    }

    /** 추출기가 준 품목 판단(과 일수)만 바꾼 본문 견적을 읽는다. */
    private UUID extractWithItem(UUID rfqVendorId, String item, Boolean itemMatched, Field days) {
        UUID mail =
                QuoteFixtures.insertReply(
                        jdbc,
                        rfqVendorId,
                        "<" + UUID.randomUUID() + "@test>",
                        "sales@v.example",
                        "RE",
                        "견적번호: X-1\n품목: " + item + "\n수량: 2 EA\n합계: 196,000원" + DELIVERY,
                        "QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC),
                        false,
                        null);
        UUID quote = quotes.open(mail);
        TestQuoteSupport.overrideExtractor =
                (b, md) -> {
                    Fields f = TestQuoteSupport.parse(b, "mail");
                    return Extracted.mailOnly(
                            new Fields(
                                    f.vendorQuoteNo(),
                                    f.rawItemText(),
                                    itemMatched,
                                    null,
                                    f.quotedQty(),
                                    f.uom(),
                                    f.finalAmount(),
                                    null,
                                    f.deliveryDate(),
                                    days == null ? f.leadTimeDays() : days,
                                    f.leadTimeBasis(),
                                    f.deliveryRaw(),
                                    null,
                                    null,
                                    null,
                                    null));
                };
        quotes.extract(quote, new Quotes.ExtractRequest(null, mail), QuoteFixtures.LINE);
        return quote;
    }

    private Quotes.PatchFieldsResponse confirm(UUID quoteId, String name, Object value) {
        return quotes.patchFields(
                quoteId,
                new Quotes.PatchFieldsRequest(
                        List.of(new Quotes.FieldPatch(name, "BUYER_CONFIRMED", value, "원문 확인"))));
    }

    private String quoteStatus(UUID quoteId) {
        return jdbc.sql("SELECT status FROM venfit.quote WHERE quote_id = ?")
                .param(quoteId)
                .query(String.class)
                .single();
    }

    private String vendorStatus(UUID rfqVendorId) {
        return jdbc.sql("SELECT status FROM venfit.rfq_vendor WHERE rfq_vendor_id = ?")
                .param(rfqVendorId)
                .query(String.class)
                .single();
    }

    private UUID vendorLatestQuoteId(UUID rfqVendorId) {
        return jdbc.sql("SELECT latest_quote_id FROM venfit.rfq_vendor WHERE rfq_vendor_id = ?")
                .param(rfqVendorId)
                .query(UUID.class)
                .single();
    }
}
