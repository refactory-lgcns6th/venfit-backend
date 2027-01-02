package com.venfit.backend.quote;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.handoff.Handoffs;
import com.venfit.backend.temp.TempCommon;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
@Import(TestQuoteSupport.class)
class FinalReviewTests {

    @Autowired Quotes quotes;
    @Autowired QuoteComparisons comparisons;
    @Autowired FinalReviews finalReviews;
    @Autowired JdbcClient jdbc;
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;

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
    void registersOneTaskPerNewReviewEvenWhenAnotherLineUsesTheSameKey() throws Exception {
        UUID otherLine =
                jdbc.sql(
                                """
                                INSERT INTO venfit.purchase_request_line (
                                    tenant_id, purchase_request_id, line_no, raw_text, item_name,
                                    requested_qty, requested_uom, erp_qty, erp_uom, requested_delivery_date, line_status
                                )
                                SELECT tenant_id, purchase_request_id, 2, raw_text, item_name,
                                       requested_qty, requested_uom, erp_qty, erp_uom, requested_delivery_date, line_status
                                FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?
                                RETURNING purchase_request_line_id
                                """)
                        .param(QuoteFixtures.LINE)
                        .query(UUID.class)
                        .single();
        var compare = new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null);
        var deadline = OffsetDateTime.now(ZoneOffset.UTC).minusDays(1);
        var firstRfq = QuoteFixtures.insertRfqAndThreeVendors(jdbc, QuoteFixtures.LINE, deadline);
        var otherRfq = QuoteFixtures.insertRfqAndThreeVendors(jdbc, otherLine, deadline);
        extractFromResource(firstRfq.v14(), "reply_V14.json", deadline.minusDays(1));
        UUID otherMail =
                QuoteFixtures.insertReplyFromResource(
                        jdbc,
                        json,
                        otherRfq.v14(),
                        "reply_V14.json",
                        "QUOTE",
                        deadline.minusDays(1),
                        false);
        quotes.extract(
                quotes.open(otherMail), new Quotes.ExtractRequest(null, otherMail), otherLine);
        UUID basis = comparisons.compareForBuyer(QuoteFixtures.LINE, compare).quoteComparisonId();
        UUID otherBasis = comparisons.compareForBuyer(otherLine, compare).quoteComparisonId();
        var request = new FinalReviews.FinalReviewRequest(basis, null);
        String key = UUID.randomUUID().toString();

        UUID first =
                finalReviews.createForBuyer(QuoteFixtures.LINE, key, request).quoteComparisonId();
        var expected = new ReviewTask(first.toString(), QuoteFixtures.LINE, basis.toString());
        assertThat(reviewTasks()).containsExactly(expected);
        assertThat(
                        finalReviews
                                .createForBuyer(QuoteFixtures.LINE, key, request)
                                .quoteComparisonId())
                .isEqualTo(first);
        assertThat(
                        finalReviews
                                .createForBuyer(
                                        QuoteFixtures.LINE, UUID.randomUUID().toString(), request)
                                .quoteComparisonId())
                .isEqualTo(first);
        assertThat(reviewTasks()).containsExactly(expected);

        UUID second =
                finalReviews
                        .createForBuyer(
                                otherLine,
                                key,
                                new FinalReviews.FinalReviewRequest(otherBasis, null))
                        .quoteComparisonId();
        assertThat(second).isNotEqualTo(first);
        assertThat(reviewTasks())
                .containsExactlyInAnyOrder(
                        expected,
                        new ReviewTask(second.toString(), otherLine, otherBasis.toString()));
    }

    private record ReviewTask(String eventId, UUID lineId, String basisId) {}

    private List<ReviewTask> reviewTasks() {
        return jdbc.sql(
                        """
                        SELECT event_id, purchase_request_line_id AS line_id, payload ->> 'quoteComparisonId' AS basis_id
                        FROM venfit.task_run WHERE task = 'FINAL_REVIEW'
                        """)
                .query(ReviewTask.class)
                .list();
    }

    @Test
    void sharedThreeRepliesRankV14ThenV16ThenV01AndGetDetailMatches() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        extractFromResource(
                setup.v14(), "reply_V14.json", OffsetDateTime.now(ZoneOffset.UTC).minusHours(3));
        extractFromResource(
                setup.v01(), "reply_V01.json", OffsetDateTime.now(ZoneOffset.UTC).minusHours(2));
        extractFromResource(
                setup.v16(), "reply_V16.json", OffsetDateTime.now(ZoneOffset.UTC).minusHours(1));

        // 회신 파일에서 실제 합계 확인: V14 196,000원, V16 202,000원, V01 208,000원
        assertThat(QuoteFixtures.readReplyJson(json, "reply_V14.json").get("body").toString())
                .contains("196,000원");
        assertThat(QuoteFixtures.readReplyJson(json, "reply_V16.json").get("body").toString())
                .contains("202,000원");
        assertThat(QuoteFixtures.readReplyJson(json, "reply_V01.json").get("body").toString())
                .contains("208,000원");

        var comp =
                comparisons.compareForBuyer(
                        QuoteFixtures.LINE,
                        new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null));

        String resp =
                mvc.perform(
                                post(
                                                "/api/v1/purchase-request-lines/{id}/final-reviews",
                                                QuoteFixtures.LINE)
                                        .header(
                                                "Idempotency-Key",
                                                "00000000000000000000000000000127")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                "{\"basisQuoteComparisonId\":\""
                                                        + comp.quoteComparisonId()
                                                        + "\"}"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.status").value("READY"))
                        .andExpect(jsonPath("$.data.rankingBasis").value("BASE"))
                        .andExpect(jsonPath("$.data.isFallbackModel").value(false))
                        .andExpect(jsonPath("$.data.selection").doesNotExist())
                        .andExpect(jsonPath("$.data.rows[0].vendorId").value(1014))
                        .andExpect(jsonPath("$.data.rows[0].finalAmount").value("196000.00"))
                        .andExpect(jsonPath("$.data.rows[0].rank").value(1))
                        .andExpect(jsonPath("$.data.rows[1].vendorId").value(1016))
                        .andExpect(jsonPath("$.data.rows[1].finalAmount").value("202000.00"))
                        .andExpect(jsonPath("$.data.rows[1].rank").value(2))
                        .andExpect(jsonPath("$.data.rows[2].vendorId").value(1001))
                        .andExpect(jsonPath("$.data.rows[2].finalAmount").value("208000.00"))
                        .andExpect(jsonPath("$.data.rows[2].rank").value(3))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();

        String reviewId = json.readTree(resp).path("data").path("quoteComparisonId").asString();
        mvc.perform(get("/api/v1/final-reviews/{id}", reviewId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.quoteComparisonId").value(reviewId))
                .andExpect(jsonPath("$.data.rows[0].vendorName").value("유니진공"));
    }

    /** 기준 단위 EA와 견적 단위 개는 같고, 수량이 다르면 비교표와 최종 검토에서 빠진다. */
    @Test
    void countUnitMatchesBasisEaAndDifferentQtyIsExcluded() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(30));
        extractBody(
                setup.v14(),
                """
                견적번호: V14-EA
                품목: 글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm)
                수량: 2 개
                합계: 196,000원
                납기: 발주 후 10일 이내 입고 (달력일 기준)
                """,
                OffsetDateTime.now(ZoneOffset.UTC).minusHours(2));
        extractBody(
                setup.v01(),
                """
                견적번호: V01-QTY
                품목: 글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm)
                수량: 3 개
                합계: 180,000원
                납기: 발주 후 10일 이내 입고 (달력일 기준)
                """,
                OffsetDateTime.now(ZoneOffset.UTC).minusHours(1));

        var comp =
                comparisons.compareForBuyer(
                        QuoteFixtures.LINE,
                        new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null));
        assertThat(comp.rows())
                .filteredOn(r -> r.rfqVendorId().equals(setup.v14()))
                .extracting(QuoteComparisons.ComparisonRowResponse::inclusion)
                .containsExactly("INCLUDED");
        assertThat(comp.rows())
                .filteredOn(r -> r.rfqVendorId().equals(setup.v01()))
                .extracting(QuoteComparisons.ComparisonRowResponse::inclusion)
                .doesNotContain("INCLUDED");

        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/final-reviews",
                                        QuoteFixtures.LINE)
                                .header("Idempotency-Key", "00000000000000000000000000000322")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"basisQuoteComparisonId\":\""
                                                + comp.quoteComparisonId()
                                                + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rows[0].vendorId").value(1014))
                .andExpect(jsonPath("$.data.rows[0].meetsRequired").value(true))
                .andExpect(jsonPath("$.data.rows[0].rank").value(1))
                .andExpect(jsonPath("$.data.rows[1].vendorId").value(1001))
                .andExpect(jsonPath("$.data.rows[1].meetsRequired").value(false))
                .andExpect(jsonPath("$.data.rows[1].rank").doesNotExist());
    }

    /** 선정이 끝난 품목행에는 새 검토판을 만들지 않는다. */
    @Test
    void selectedLineGetsNoNewReview() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).minusHours(1));
        extractFromResource(
                setup.v14(), "reply_V14.json", OffsetDateTime.now(ZoneOffset.UTC).minusHours(3));
        UUID basis =
                comparisons
                        .compareForBuyer(
                                QuoteFixtures.LINE,
                                new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null))
                        .quoteComparisonId();
        QuoteFixtures.confirmSelection(jdbc, setup.v14());
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/final-reviews",
                                        QuoteFixtures.LINE)
                                .header("Idempotency-Key", "00000000000000000000000000000199")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"basisQuoteComparisonId\":\"" + basis + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ALREADY_SELECTED"));
        mvc.perform(
                        post(
                                        "/tools/v1/purchase-request-lines/{id}/final-reviews",
                                        QuoteFixtures.LINE)
                                .header("X-Pr-Line-Id", QuoteFixtures.LINE)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"basisQuoteComparisonId\":\""
                                                + basis
                                                + "\",\"explanations\":[]}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ALREADY_SELECTED"));
        assertThat(
                        jdbc.sql(
                                        "SELECT count(*) FROM venfit.quote_comparison WHERE kind = 'FINAL_REVIEW'")
                                .query(Integer.class)
                                .single())
                .isEqualTo(1);
    }

    @Test
    void incompleteQuotesHaveNoRankAndCheaperLateVendorRanksBehindOnTime() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).minusDays(1));

        // V14: 최저가(150,000원)이지만 납기 30일 -> 예상 입고일 2027-01-31 > 희망 입고일 2027-01-20 (초과)
        UUID mailLateDelivery =
                QuoteFixtures.insertReply(
                        jdbc,
                        setup.v14(),
                        "<late-del@test>",
                        "sales@v14.example",
                        "RE",
                        """
                        견적번호: V14-SLOW
                        품목: 글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm)
                        수량: 2 EA
                        합계: 150,000원
                        납기: 발주 후 30일 이내 입고 (달력일 기준)
                        """,
                        "QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC).minusDays(2),
                        false,
                        null);
        quotes.extract(
                quotes.open(mailLateDelivery),
                new Quotes.ExtractRequest(null, mailLateDelivery),
                QuoteFixtures.LINE);

        // V01: 더 비싸지만(208,000원) 희망 입고일 충족 (14일 -> 2027-01-15 <= 2027-01-20)
        extractFromResource(
                setup.v01(), "reply_V01.json", OffsetDateTime.now(ZoneOffset.UTC).minusDays(2));

        // V16: 금액 없음 -> INCOMPLETE -> REFERENCE_ONLY -> 순위 없음
        extractFromResource(
                setup.v16(),
                "reply_V16_no_amount.json",
                OffsetDateTime.now(ZoneOffset.UTC).minusDays(2));

        var comp =
                comparisons.compareForBuyer(
                        QuoteFixtures.LINE,
                        new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null));

        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/final-reviews",
                                        QuoteFixtures.LINE)
                                .header("Idempotency-Key", "00000000000000000000000000000128")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"basisQuoteComparisonId\":\""
                                                + comp.quoteComparisonId()
                                                + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rows[0].vendorId").value(1001))
                .andExpect(jsonPath("$.data.rows[0].meetsRequestedDate").value(true))
                .andExpect(jsonPath("$.data.rows[0].rank").value(1))
                .andExpect(jsonPath("$.data.rows[1].vendorId").value(1014))
                .andExpect(jsonPath("$.data.rows[1].meetsRequestedDate").value(false))
                .andExpect(jsonPath("$.data.rows[1].rank").value(2))
                .andExpect(jsonPath("$.data.rows[2].vendorId").value(1016))
                .andExpect(jsonPath("$.data.rows[2].inclusion").value("REFERENCE_ONLY"))
                .andExpect(jsonPath("$.data.rows[2].rank").doesNotExist());
    }

    @Test
    void preferenceCalculationCovers7to3And6to4And9Records() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).minusDays(1));
        // V14: 더 싸고 느림(190,000원, 15일), V16: 더 비싸고 빠름(202,000원, 5일) — 둘 다 희망일(2027-01-20) 충족
        UUID m14 =
                QuoteFixtures.insertReply(
                        jdbc,
                        setup.v14(),
                        "<pref-14@test>",
                        "sales@v14.example",
                        "RE",
                        """
                        견적번호: V14-P
                        품목: 글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm)
                        수량: 2 EA
                        합계: 190,000원
                        납기: 발주 후 15일 이내 입고 (달력일 기준)
                        """,
                        "QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC).minusDays(2),
                        false,
                        null);
        quotes.extract(quotes.open(m14), new Quotes.ExtractRequest(null, m14), QuoteFixtures.LINE);

        UUID m16 =
                QuoteFixtures.insertReply(
                        jdbc,
                        setup.v16(),
                        "<pref-16@test>",
                        "sales@v16.example",
                        "RE",
                        """
                        견적번호: V16-P
                        품목: 글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm)
                        수량: 2 EA
                        합계: 202,000원
                        납기: 발주 후 5일 이내 입고 (달력일 기준)
                        """,
                        "QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC).minusDays(2),
                        false,
                        null);
        quotes.extract(quotes.open(m16), new Quotes.ExtractRequest(null, m16), QuoteFixtures.LINE);

        var comp =
                comparisons.compareForBuyer(
                        QuoteFixtures.LINE,
                        new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null));

        // 1) 유효 9건 + 최저가·최단납기 동일업체 2건(제외됨) -> 10건 미만이므로 BASE
        insertConfirmedHistory(9, 0, 2);
        var res9 =
                finalReviews.createForBuyer(
                        QuoteFixtures.LINE,
                        "00000000000000000000000000000134",
                        new FinalReviews.FinalReviewRequest(comp.quoteComparisonId(), null));
        assertThat(res9.rankingBasis()).isEqualTo("BASE");
        assertThat(res9.rows().get(0).vendorId()).isEqualTo(1014L);

        // 2) 6:4 (납기 6건, 가격 4건) -> BASE
        clearHistory();
        insertConfirmedHistory(4, 6, 1);
        var res64 =
                finalReviews.createForBuyer(
                        QuoteFixtures.LINE,
                        "00000000000000000000000000000135",
                        new FinalReviews.FinalReviewRequest(comp.quoteComparisonId(), null));
        assertThat(res64.rankingBasis()).isEqualTo("BASE");

        // 3) 7:3 (납기 7건, 가격 3건) -> LEAD_TIME_FIRST (빠른 V16이 1위!)
        clearHistory();
        insertConfirmedHistory(3, 7, 1);
        var resLead73 =
                finalReviews.createForBuyer(
                        QuoteFixtures.LINE,
                        "00000000000000000000000000000136",
                        new FinalReviews.FinalReviewRequest(comp.quoteComparisonId(), null));
        assertThat(resLead73.rankingBasis()).isEqualTo("LEAD_TIME_FIRST");
        assertThat(resLead73.rows().get(0).vendorId()).isEqualTo(1016L);
        assertThat(resLead73.rows().get(0).rank()).isEqualTo(1);

        // 4) 7:3 (가격 7건, 납기 3건) -> PRICE_FIRST (싼 V14가 1위!)
        clearHistory();
        insertConfirmedHistory(7, 3, 0);
        var resPrice73 =
                finalReviews.createForBuyer(
                        QuoteFixtures.LINE,
                        "00000000000000000000000000000137",
                        new FinalReviews.FinalReviewRequest(comp.quoteComparisonId(), null));
        assertThat(resPrice73.rankingBasis()).isEqualTo("PRICE_FIRST");
        assertThat(resPrice73.rows().get(0).vendorId()).isEqualTo(1014L);
    }

    @Test
    void staleComparisonNegotiationOpenEarlyDecisionAndConcurrencyChecks() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        extractFromResource(
                setup.v14(), "reply_V14.json", OffsetDateTime.now(ZoneOffset.UTC).minusHours(3));
        var comp1 =
                comparisons.compareForBuyer(
                        QuoteFixtures.LINE,
                        new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null));

        // 회신 기한 전 + 미회신 업체(V01, V16) 존재 -> earlyDecision.reason 없으면 422 REASON_REQUIRED
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/final-reviews",
                                        QuoteFixtures.LINE)
                                .header("Idempotency-Key", "00000000000000000000000000000129")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"basisQuoteComparisonId\":\""
                                                + comp1.quoteComparisonId()
                                                + "\"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("REASON_REQUIRED"));

        // 협상 중인 업체가 있으면 409 NEGOTIATION_NOT_CLOSED
        jdbc.sql("UPDATE venfit.rfq_vendor SET status = 'NEGOTIATING' WHERE rfq_vendor_id = ?")
                .param(setup.v14())
                .update();
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/final-reviews",
                                        QuoteFixtures.LINE)
                                .header("Idempotency-Key", "00000000000000000000000000000130")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"basisQuoteComparisonId\":\""
                                                + comp1.quoteComparisonId()
                                                + "\",\"earlyDecision\":{\"reason\":\"긴급 발주\"}}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("NEGOTIATION_NOT_CLOSED"));
        jdbc.sql("UPDATE venfit.rfq_vendor SET status = 'QUOTED' WHERE rfq_vendor_id = ?")
                .param(setup.v14())
                .update();

        // 동시 요청 4건 -> 검토판 한 회차만 생성
        var req =
                new FinalReviews.FinalReviewRequest(
                        comp1.quoteComparisonId(), new FinalReviews.EarlyDecisionInput("긴급 진행"));
        List<UUID> reviewIds =
                IntStream.range(0, 4)
                        .mapToObj(i ->
                                CompletableFuture.supplyAsync(() ->
                                        finalReviews
                                                .createForBuyer(
                                                        QuoteFixtures.LINE, "conc-" + i, req)
                                                .quoteComparisonId()))
                        .toList()
                        .stream()
                        .map(CompletableFuture::join)
                        .toList();
        assertThat(reviewIds).containsOnly(reviewIds.getFirst());

        // 새 견적판이 온 뒤 예전 비교표로 U-090 -> 409 REVIEW_VERSION_STALE
        extractFromResource(
                setup.v16(), "reply_V16.json", OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(5));
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/final-reviews",
                                        QuoteFixtures.LINE)
                                .header("Idempotency-Key", "00000000000000000000000000000131")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"basisQuoteComparisonId\":\""
                                                + comp1.quoteComparisonId()
                                                + "\",\"earlyDecision\":{\"reason\":\"긴급 진행\"}}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("REVIEW_VERSION_STALE"));
    }

    @Test
    void authChecksReturn403ForRequesterAnd404ForOtherBuyer() throws Exception {
        TempCommon.user = new CurrentUser("M20101", Set.of(Role.REQUESTER));
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/final-reviews",
                                        QuoteFixtures.LINE)
                                .header("Idempotency-Key", "00000000000000000000000000000132")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"basisQuoteComparisonId\":\""
                                                + UUID.randomUUID()
                                                + "\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));

        TempCommon.user = new CurrentUser("P99999", Set.of(Role.BUYER));
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/final-reviews",
                                        QuoteFixtures.LINE)
                                .header("Idempotency-Key", "00000000000000000000000000000133")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"basisQuoteComparisonId\":\""
                                                + UUID.randomUUID()
                                                + "\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
    }

    @Test
    void t21ValidatesExplanationNumbersAndDatesAndRejectsMismatches() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        extractFromResource(
                setup.v14(), "reply_V14.json", OffsetDateTime.now(ZoneOffset.UTC).minusHours(3));
        extractFromResource(
                setup.v16(), "reply_V16.json", OffsetDateTime.now(ZoneOffset.UTC).minusHours(2));
        extractFromResource(
                setup.v01(), "reply_V01.json", OffsetDateTime.now(ZoneOffset.UTC).minusHours(1));

        var comp =
                comparisons.compareForBuyer(
                        QuoteFixtures.LINE,
                        new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null));

        // 비교표 값과 일치하는 수치(196,000원, 10일, 2 EA)·날짜(2027-01-11, 2027년 1월 20일) -> 성공
        var okReq =
                new FinalReviews.PrepareRequest(
                        comp.quoteComparisonId(),
                        List.of(
                                new FinalReviews.ExplanationInput(
                                        setup.v14(),
                                        "유니진공은 2 EA 기준 최종 금액 196,000원, 납기 10일(예상 입고일 2027-01-11, 희망 입고일 2027년 1월 20일 충족)으로 1위입니다.",
                                        List.of("ev-1", "ev-2"))));
        String resp =
                mvc.perform(
                                post(
                                                "/tools/v1/purchase-request-lines/{id}/final-reviews",
                                                QuoteFixtures.LINE)
                                        .header("X-Pr-Line-Id", QuoteFixtures.LINE.toString())
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(json.writeValueAsString(okReq)))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.quoteComparisonId").exists())
                        .andExpect(jsonPath("$.data.versionNo").value(2))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();

        String reviewId = json.readTree(resp).path("data").path("quoteComparisonId").asString();
        mvc.perform(get("/api/v1/final-reviews/{id}", reviewId))
                .andExpect(status().isOk())
                .andExpect(
                        jsonPath("$.data.rows[0].reason")
                                .value(
                                        "유니진공은 2 EA 기준 최종 금액 196,000원, 납기 10일(예상 입고일 2027-01-11, 희망 입고일 2027년 1월 20일 충족)으로 1위입니다."))
                .andExpect(jsonPath("$.data.rows[0].reasonEvidenceIds[0]").value("ev-1"));

        // 비교표에 없는 금액(180,000원) -> 422 VALIDATION_FAILED
        var badNumReq =
                new FinalReviews.PrepareRequest(
                        comp.quoteComparisonId(),
                        List.of(
                                new FinalReviews.ExplanationInput(
                                        setup.v14(), "최종 금액 180,000원입니다.", List.of("ev-1"))));
        mvc.perform(
                        post(
                                        "/tools/v1/purchase-request-lines/{id}/final-reviews",
                                        QuoteFixtures.LINE)
                                .header("X-Pr-Line-Id", QuoteFixtures.LINE)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(badNumReq)))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));

        // 비교표에 없는 날짜(2027-01-09) -> 422 VALIDATION_FAILED
        var badDateReq =
                new FinalReviews.PrepareRequest(
                        comp.quoteComparisonId(),
                        List.of(
                                new FinalReviews.ExplanationInput(
                                        setup.v14(), "예상 입고일은 2027-01-09입니다.", List.of("ev-1"))));
        mvc.perform(
                        post(
                                        "/tools/v1/purchase-request-lines/{id}/final-reviews",
                                        QuoteFixtures.LINE)
                                .header("X-Pr-Line-Id", QuoteFixtures.LINE)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(badDateReq)))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
    }

    @Test
    void t21ShortQuoteNoAndItemCodeDoNotBreakAmounts() {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).minusDays(1));
        extractBody(
                setup.v14(),
                "견적번호: V14-Q1\n수량: 2 EA\n단가: 600,000원\n합계: 1,200,000원 (부가세 별도)\n납기: 발주 후 10일",
                OffsetDateTime.now(ZoneOffset.UTC).minusDays(2));
        var basis =
                comparisons
                        .compareForBuyer(
                                QuoteFixtures.LINE,
                                new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null))
                        .quoteComparisonId();

        // {견적번호, ERP 품목 코드}
        for (String[] codes :
                List.of(
                        new String[] {"200", "X-1"},
                        new String[] {"1", "X-1"},
                        new String[] {"V14-Q1", "200"},
                        new String[] {"V14-Q1", "1"},
                        new String[] {"Q(1)+", "X-1"})) {
            jdbc.sql("UPDATE venfit.quote SET vendor_quote_no = ?").param(codes[0]).update();
            jdbc.sql(
                            "UPDATE venfit.purchase_request_line SET erp_item_code = ? WHERE purchase_request_line_id = ?")
                    .params(codes[1], QuoteFixtures.LINE)
                    .update();
            for (String right :
                    List.of(
                            "최종 금액 1,200,000원입니다.",
                            "최종 금액 1200000원.",
                            "견적 " + codes[0] + ", 품목 " + codes[1] + ". 최종 금액 1,200,000원",
                            "최종 금액 1,200,000원, 견적 " + codes[0] + ".")) {
                assertThat(prepare(basis, setup.v14(), right))
                        .as(codes[0] + "/" + codes[1] + " " + right)
                        .isEqualTo("OK");
            }
            assertThat(prepare(basis, setup.v14(), "최종 금액 1,100,000원입니다."))
                    .isEqualTo("VALIDATION_FAILED");
        }
        // 글자가 섞인 번호(Q(1)+, X-1)는 구분자 뒤에 금액이 바로 붙어도 지운다.
        for (String right :
                List.of("견적 Q(1)+,1,200,000원", "견적 Q(1)+.1,200,000원", "품목 X-1,1,200,000원")) {
            assertThat(prepare(basis, setup.v14(), right)).as(right).isEqualTo("OK");
        }

        // 숫자로만 된 번호는 쉼표 뒤의 수치와 한 숫자로 합치지 않는다.
        jdbc.sql("UPDATE venfit.quote SET vendor_quote_no = '7'").update();
        for (String right :
                List.of(
                        "견적 7,2EA, 최종 금액 1,200,000원",
                        "견적 7,1,200,000원",
                        "견적 7.1,200,000원",
                        "견적 7.1200000.00원")) {
            assertThat(prepare(basis, setup.v14(), right)).as(right).isEqualTo("OK");
        }
        assertThat(prepare(basis, setup.v14(), "견적 7,3EA")).isEqualTo("VALIDATION_FAILED");
        // 합치면 최종 금액(1200000)과 같아지는 틀린 수량
        jdbc.sql("UPDATE venfit.quote SET vendor_quote_no = '120000'").update();
        assertThat(prepare(basis, setup.v14(), "견적 120000,0EA")).isEqualTo("VALIDATION_FAILED");
        // 마침표 뒤의 소수 수량(0.2)도 번호와 나눠 읽는다.
        jdbc.sql("UPDATE venfit.quote SET vendor_quote_no = '1200000'").update();
        assertThat(prepare(basis, setup.v14(), "견적 1200000.0.2EA")).isEqualTo("VALIDATION_FAILED");
    }

    @Test
    void t21NeedsEarlyReasonAndReadsEveryNumber() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        extractFromResource(
                setup.v14(), "reply_V14.json", OffsetDateTime.now(ZoneOffset.UTC).minusHours(3));
        var basis =
                comparisons
                        .compareForBuyer(
                                QuoteFixtures.LINE,
                                new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null))
                        .quoteComparisonId();
        assertThat(prepare(basis, setup.v14(), "최종 금액 196,000원입니다.")).isEqualTo("REASON_REQUIRED");

        finalReviews.createForBuyer(
                QuoteFixtures.LINE,
                "00000000000000000000000000000138",
                new FinalReviews.FinalReviewRequest(
                        basis, new FinalReviews.EarlyDecisionInput("납기가 급함")));
        assertThat(prepare(basis, setup.v14(), "φ6 x 120mm 2EA를 196,000KRW에 냅니다. 최종 금액은 196,000."))
                .isEqualTo("OK");
        for (String right :
                List.of(
                        "납기 10일 만족",
                        "수량 2 EA 원형 핀",
                        "2개를 1위로 추천",
                        "단가 98,000원 x 2EA",
                        "196,000 만족",
                        "최종 금액 1위",
                        "최종 금액 2 EA 기준 196,000원",
                        "₩196,000",
                        "납기 10일로 만족")) {
            assertThat(prepare(basis, setup.v14(), right)).as(right).isEqualTo("OK");
        }
        for (String wrong :
                List.of(
                        "최종 금액 2만 원",
                        "2억 원",
                        "196,000만 원",
                        "최종 금액 2원",
                        "2십만 원",
                        "2조 원",
                        "2 만 원",
                        "최종 금액 KRW 2",
                        "최종 금액 ₩2",
                        "2달러",
                        "최종 금액 2",
                        "단가는 2입니다",
                        "최종 금액 2K",
                        "2K KRW",
                        "196,000K",
                        "최종 금액 2로 최저",
                        "약 2",
                        "총 2",
                        "10여만 원",
                        "2 won",
                        "GBP 2",
                        "$196,000",
                        "196,000달러",
                        "2개월",
                        "납기 2일",
                        "2위",
                        "150000KRW",
                        "최종 금액 150000.",
                        "수량 99EA",
                        "KRW150000")) {
            assertThat(prepare(basis, setup.v14(), wrong)).as(wrong).isEqualTo("VALIDATION_FAILED");
        }
    }

    /** U-142. 재확인은 담당자가 본 설명에만 남는다. */
    @Test
    void changedExplanationNeedsANewAcknowledgement() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).minusDays(1));
        extractFromResource(
                setup.v14(), "reply_V14.json", OffsetDateTime.now(ZoneOffset.UTC).minusDays(2));
        var basis =
                comparisons
                        .compareForBuyer(
                                QuoteFixtures.LINE,
                                new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null))
                        .quoteComparisonId();
        assertThat(prepare(basis, setup.v14(), "납기 10일 만족")).isEqualTo("OK");
        assertThat(reviewTasks()).isEmpty();
        UUID review =
                finalReviews
                        .listForBuyer(QuoteFixtures.LINE, true, null, null)
                        .data()
                        .getFirst()
                        .quoteComparisonId();
        finalReviews.acknowledgeFallback(review);

        assertThat(prepare(basis, setup.v14(), "납기 10일 만족")).isEqualTo("OK");
        assertThat(finalReviews.detailForBuyer(review).fallbackAckAt()).isNotNull();
        assertThat(prepare(basis, setup.v14(), "최종 금액 1위")).isEqualTo("OK");
        UUID replacement =
                finalReviews
                        .listForBuyer(QuoteFixtures.LINE, true, null, null)
                        .data()
                        .getFirst()
                        .quoteComparisonId();
        assertThat(replacement).isNotEqualTo(review);
        assertThat(reviewTasks()).isEmpty();
        finalReviews.acknowledgeFallback(review);
        assertThat(finalReviews.detailForBuyer(replacement).fallbackAckAt()).isNull();
    }

    @Test
    void firstFillLinksFallbackUsageFromTheGuardedRunAndRequiresAcknowledgement() throws Exception {
        var setup = QuoteFixtures.insertRfqAndThreeVendors(jdbc, OffsetDateTime.now().minusDays(1));
        extractFromResource(setup.v14(), "reply_V14.json", OffsetDateTime.now().minusDays(2));
        UUID basis = createBasis();
        var first =
                finalReviews.createForBuyer(
                        QuoteFixtures.LINE,
                        UUID.randomUUID().toString(),
                        new FinalReviews.FinalReviewRequest(basis, null));
        finalReviews.acknowledgeFallback(first.quoteComparisonId());

        UUID run = finalReviewRun();
        UUID fallback = usage(run, QuoteFixtures.TENANT, true, "PASS", 3);
        usage(run, QuoteFixtures.TENANT, false, "PASS", 2);
        usage(run, QuoteFixtures.TENANT, true, "CHECK_FAILED", 1);
        UUID otherRun = finalReviewRun();
        usage(otherRun, QuoteFixtures.TENANT, true, "PASS", 0);
        usage(run, UUID.randomUUID(), true, "PASS", 0);

        var explanation =
                new FinalReviews.ExplanationInput(setup.v14(), "Quote reviewed", List.of("mail"));
        UUID review = prepareReview(run, otherRun, basis, explanation);
        assertThat(review).isEqualTo(first.quoteComparisonId());
        assertThat(linkedUsage(review)).isEqualTo(fallback);
        mvc.perform(get("/api/v1/final-reviews/{id}", review))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.isFallbackModel").value(true))
                .andExpect(jsonPath("$.data.fallbackAckAt").doesNotExist());
        expectSelectionConflict(review, setup.v14(), "FALLBACK_ACK_REQUIRED");

        finalReviews.acknowledgeFallback(review);
        assertThat(prepareReview(otherRun, run, basis, explanation)).isEqualTo(review);
        assertThat(finalReviews.detailForBuyer(review).fallbackAckAt()).isNotNull();
        assertThat(linkedUsage(review)).isEqualTo(fallback);
    }

    @Test
    void fallbackCallWhoseResultIsRecordedLaterStillRequiresAcknowledgement() throws Exception {
        var setup = QuoteFixtures.insertRfqAndThreeVendors(jdbc, OffsetDateTime.now().minusDays(1));
        extractFromResource(setup.v14(), "reply_V14.json", OffsetDateTime.now().minusDays(2));
        UUID basis = createBasis();
        UUID run = finalReviewRun();
        usage(run, QuoteFixtures.TENANT, false, "PASS", 1);
        UUID fallback = usage(run, QuoteFixtures.TENANT, true, "STARTED", 2);
        usage(run, QuoteFixtures.TENANT, false, "STARTED", 0);

        UUID review =
                prepareReview(
                        run,
                        run,
                        basis,
                        new FinalReviews.ExplanationInput(
                                setup.v14(), "Quote reviewed", List.of()));
        jdbc.sql("UPDATE venfit.llm_usage SET status = 'PASS' WHERE llm_usage_id = ?")
                .param(fallback)
                .update();
        assertThat(linkedUsage(review)).isEqualTo(fallback);
        assertThat(finalReviews.detailForBuyer(review).isFallbackModel()).isTrue();
        expectSelectionConflict(review, setup.v14(), "FALLBACK_ACK_REQUIRED");
    }

    @Test
    void reviewWithoutExplanationsHasNoFallbackFlagUntilTheFirstExplanationIsSaved()
            throws Exception {
        var setup = QuoteFixtures.insertRfqAndThreeVendors(jdbc, OffsetDateTime.now().minusDays(1));
        extractFromResource(setup.v14(), "reply_V14.json", OffsetDateTime.now().minusDays(2));
        UUID basis = createBasis();
        UUID run = finalReviewRun();
        UUID fallback = usage(run, QuoteFixtures.TENANT, true, "PASS", 0);

        UUID review = prepareReview(run, run, basis);
        assertThat(linkedUsage(review)).isNull();
        assertThat(finalReviews.detailForBuyer(review).isFallbackModel()).isFalse();

        var explanation =
                new FinalReviews.ExplanationInput(setup.v14(), "Quote reviewed", List.of());
        assertThat(prepareReview(run, run, basis, explanation)).isEqualTo(review);
        assertThat(linkedUsage(review)).isEqualTo(fallback);
        expectSelectionConflict(review, setup.v14(), "FALLBACK_ACK_REQUIRED");

        UUID cleared =
                prepareReview(
                        run,
                        run,
                        basis,
                        new FinalReviews.ExplanationInput(setup.v14(), null, List.of()));
        assertThat(cleared).isNotEqualTo(review);
        assertThat(linkedUsage(cleared)).isNull();
    }

    @Test
    void blankAndMissingTextAreTheSameEmptyExplanation() throws Exception {
        var setup = QuoteFixtures.insertRfqAndThreeVendors(jdbc, OffsetDateTime.now().minusDays(1));
        extractFromResource(setup.v14(), "reply_V14.json", OffsetDateTime.now().minusDays(2));
        UUID basis = createBasis();
        UUID run = finalReviewRun();

        UUID review =
                prepareReview(
                        run,
                        run,
                        basis,
                        new FinalReviews.ExplanationInput(setup.v14(), "", List.of()));
        // 정규화 전에 빈 문자열로 저장된 행도 빈 설명으로 본다.
        jdbc.sql("UPDATE venfit.quote_comparison_row SET reason = '' WHERE quote_comparison_id = ?")
                .param(review)
                .update();
        for (String text : new String[] {null, " ", ""}) {
            assertThat(
                            prepareReview(
                                    run,
                                    run,
                                    basis,
                                    new FinalReviews.ExplanationInput(setup.v14(), text, null)))
                    .isEqualTo(review);
        }
    }

    @Test
    void revisionKeepsOtherExplanationsEarlyDecisionAndFallbackButRequiresItsOwnAcknowledgement()
            throws Exception {
        var setup = QuoteFixtures.insertRfqAndThreeVendors(jdbc, OffsetDateTime.now().plusDays(1));
        extractFromResource(setup.v14(), "reply_V14.json", OffsetDateTime.now().minusDays(1));
        UUID basis = createBasis();
        var request =
                new FinalReviews.FinalReviewRequest(
                        basis, new FinalReviews.EarlyDecisionInput("Proceed before the deadline"));
        var first =
                finalReviews.createForBuyer(
                        QuoteFixtures.LINE, UUID.randomUUID().toString(), request);
        UUID fallbackRun = finalReviewRun();
        UUID fallback = usage(fallbackRun, QuoteFixtures.TENANT, true, "PASS", 0);
        prepareReview(
                fallbackRun,
                fallbackRun,
                basis,
                new FinalReviews.ExplanationInput(setup.v14(), "Quote reviewed", List.of("mail")),
                new FinalReviews.ExplanationInput(
                        setup.v16(), "Awaiting quote", List.of("thread")));

        UUID primaryRun = finalReviewRun();
        usage(primaryRun, QuoteFixtures.TENANT, false, "PASS", 0);
        UUID revised =
                prepareReview(
                        primaryRun,
                        fallbackRun,
                        basis,
                        new FinalReviews.ExplanationInput(
                                setup.v14(), "Quote reviewed", List.of("attachment")));
        assertThat(revised).isNotEqualTo(first.quoteComparisonId());
        finalReviews.acknowledgeFallback(first.quoteComparisonId());
        var detail = finalReviews.detailForBuyer(revised);
        assertThat(detail.earlyDecision()).isEqualTo(first.earlyDecision());
        assertThat(detail.fallbackAckAt()).isNull();
        assertThat(detail.isFallbackModel()).isTrue();
        assertThat(linkedUsage(revised)).isEqualTo(fallback);
        assertThat(detail.rows())
                .anyMatch(row ->
                        row.rfqVendorId().equals(setup.v16())
                                && "Awaiting quote".equals(row.reason())
                                && List.of("thread").equals(row.reasonEvidenceIds()));
        assertThat(detail.rows())
                .anyMatch(row ->
                        row.rfqVendorId().equals(setup.v14())
                                && List.of("attachment").equals(row.reasonEvidenceIds()));
        expectSelectionConflict(first.quoteComparisonId(), setup.v14(), "REVIEW_VERSION_STALE");
        expectSelectionConflict(revised, setup.v14(), "FALLBACK_ACK_REQUIRED");
        assertThat(
                        finalReviews
                                .createForBuyer(
                                        QuoteFixtures.LINE, UUID.randomUUID().toString(), request)
                                .quoteComparisonId())
                .isEqualTo(revised);

        UUID added =
                prepareReview(
                        primaryRun,
                        fallbackRun,
                        basis,
                        new FinalReviews.ExplanationInput(
                                setup.v01(), "New vendor explanation", List.of()));
        assertThat(added).isNotEqualTo(revised);
        assertThat(finalReviews.detailForBuyer(added).rows())
                .anyMatch(row ->
                        row.rfqVendorId().equals(setup.v01())
                                && "New vendor explanation".equals(row.reason()));

        UUID replaced =
                prepareReview(
                        primaryRun,
                        fallbackRun,
                        basis,
                        new FinalReviews.ExplanationInput(
                                setup.v14(), "Updated quote explanation", List.of()),
                        new FinalReviews.ExplanationInput(
                                setup.v16(), "No quote received", List.of()),
                        new FinalReviews.ExplanationInput(
                                setup.v01(), "Updated vendor explanation", List.of()));
        assertThat(replaced).isNotEqualTo(added);
        assertThat(finalReviews.detailForBuyer(replaced).isFallbackModel()).isFalse();
    }

    @Test
    void newReviewLinksLatestPrimaryPassAndIgnoresUnrelatedUsage() throws Exception {
        var setup = QuoteFixtures.insertRfqAndThreeVendors(jdbc, OffsetDateTime.now().minusDays(1));
        extractFromResource(setup.v14(), "reply_V14.json", OffsetDateTime.now().minusDays(2));
        UUID basis = createBasis();
        UUID run = finalReviewRun();
        UUID unrelated = finalReviewRun();
        usage(unrelated, QuoteFixtures.TENANT, true, "PASS", 0);
        usage(run, UUID.randomUUID(), true, "PASS", 0);
        usage(run, QuoteFixtures.TENANT, true, "CHECK_FAILED", 0);
        usage(run, QuoteFixtures.TENANT, false, "PASS", 2);
        UUID latest = usage(run, QuoteFixtures.TENANT, false, "PASS", 1);
        UUID review =
                prepareReview(
                        run,
                        unrelated,
                        basis,
                        new FinalReviews.ExplanationInput(
                                setup.v14(), "Quote reviewed", List.of()));
        assertThat(linkedUsage(review)).isEqualTo(latest);
        mvc.perform(get("/api/v1/final-reviews/{id}", review))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.isFallbackModel").value(false));

        UUID noUsage =
                prepareReview(
                        finalReviewRun(),
                        unrelated,
                        basis,
                        new FinalReviews.ExplanationInput(
                                setup.v14(), "Revised quote explanation", List.of()));
        assertThat(noUsage).isNotEqualTo(review);
        assertThat(linkedUsage(noUsage)).isNull();
    }

    private UUID createBasis() {
        return comparisons
                .compareForBuyer(
                        QuoteFixtures.LINE,
                        new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null))
                .quoteComparisonId();
    }

    private UUID finalReviewRun() {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.task_run
                            (tenant_id, start_kind, event_id, task, status, purchase_request_line_id, actor, started_at)
                        VALUES (?, 'USER_ACTION', gen_random_uuid()::text, 'FINAL_REVIEW', 'RUNNING', ?, 'P20101', now())
                        RETURNING task_run_id\
                        """)
                .params(QuoteFixtures.TENANT, QuoteFixtures.LINE)
                .query(UUID.class)
                .single();
    }

    private UUID usage(UUID run, UUID tenant, boolean fallback, String status, int minutesAgo) {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.llm_usage
                            (tenant_id, task_run_id, judgment_name, agent, model_id, model_tier, model_policy_version,
                             region, is_fallback_model, prompt_version, input_hash, status, estimated_cost_usd, created_at)
                        VALUES (?, ?, 'test-judgment', 'handoff', 'test-model', 'MID', 1, 'local', ?, '1',
                                gen_random_uuid()::text, ?, 0, now() - make_interval(mins => ?))
                        RETURNING llm_usage_id\
                        """)
                .params(tenant, run, fallback, status, minutesAgo)
                .query(UUID.class)
                .single();
    }

    private UUID linkedUsage(UUID review) {
        return jdbc.sql(
                        "SELECT llm_usage_id FROM venfit.quote_comparison WHERE quote_comparison_id = ?")
                .param(review)
                .query(UUID.class)
                .optional()
                .orElse(null);
    }

    private UUID prepareReview(
            UUID run, UUID headerRun, UUID basis, FinalReviews.ExplanationInput... explanations)
            throws Exception {
        var result =
                mvc.perform(
                                post(
                                                "/tools/v1/purchase-request-lines/{id}/final-reviews",
                                                QuoteFixtures.LINE)
                                        .header("X-Pr-Line-Id", QuoteFixtures.LINE)
                                        .header("X-Run-Id", headerRun)
                                        .requestAttr(
                                                ToolRun.NAME,
                                                new ToolRun(run, "FINAL_REVIEW", "P20101"))
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                json.writeValueAsString(
                                                        new FinalReviews.PrepareRequest(
                                                                basis, List.of(explanations)))))
                        .andExpect(status().isOk())
                        .andReturn();
        return UUID.fromString(
                json.readTree(result.getResponse().getContentAsString())
                        .path("data")
                        .path("quoteComparisonId")
                        .stringValue());
    }

    private void expectSelectionConflict(UUID review, UUID vendor, String code) throws Exception {
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/erp-transfers",
                                        QuoteFixtures.LINE)
                                .header("Idempotency-Key", UUID.randomUUID().toString())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Handoffs.SelectRequest(
                                                        review,
                                                        vendor,
                                                        "Selection",
                                                        UUID.randomUUID(),
                                                        1,
                                                        "a".repeat(64)))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value(code));
    }

    @Test
    void confirmedReviewIsReturnedInsteadOfANewOne() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).minusDays(1));
        extractFromResource(
                setup.v14(), "reply_V14.json", OffsetDateTime.now(ZoneOffset.UTC).minusDays(2));
        var basis =
                comparisons
                        .compareForBuyer(
                                QuoteFixtures.LINE,
                                new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null))
                        .quoteComparisonId();
        var request = new FinalReviews.FinalReviewRequest(basis, null);
        var first =
                finalReviews.createForBuyer(
                        QuoteFixtures.LINE, "00000000000000000000000000000139", request);
        assertThat(prepare(basis, setup.v14(), "최종 금액 196,000원입니다.")).isEqualTo("OK");
        jdbc.sql(
                        "UPDATE venfit.quote_comparison SET status = 'CONFIRMED', selected_rfq_vendor_id = ?, selected_quote_id = (SELECT latest_quote_id FROM venfit.rfq_vendor WHERE rfq_vendor_id = ?), selected_at = now(), selected_by = 'P20101', selection_reason = '사유' WHERE quote_comparison_id = ?")
                .params(setup.v14(), setup.v14(), first.quoteComparisonId())
                .update();
        assertThat(
                        finalReviews
                                .createForBuyer(
                                        QuoteFixtures.LINE,
                                        "00000000000000000000000000000140",
                                        request)
                                .quoteComparisonId())
                .isEqualTo(first.quoteComparisonId());
        assertThat(prepare(basis, setup.v14(), "바꾼 설명")).isEqualTo("OK");
        assertThat(
                        finalReviews
                                .detailForBuyer(first.quoteComparisonId())
                                .rows()
                                .getFirst()
                                .reason())
                .isEqualTo("최종 금액 196,000원입니다.");
    }

    @Test
    void u091ListsFinalReviewsLatestFirstWithPaginationLatestFlagErrorsAndAuth() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).minusDays(1));

        // 판이 없으면 빈 목록이고 새 판을 만들지 않는다.
        mvc.perform(get("/api/v1/purchase-request-lines/{id}/final-reviews", QuoteFixtures.LINE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty())
                .andExpect(jsonPath("$.meta.nextCursor").doesNotExist());
        assertThat(
                        jdbc.sql(
                                        "SELECT count(*) FROM venfit.quote_comparison WHERE purchase_request_line_id = ?")
                                .param(QuoteFixtures.LINE)
                                .query(Integer.class)
                                .single())
                .isZero();

        extractFromResource(
                setup.v14(), "reply_V14.json", OffsetDateTime.now(ZoneOffset.UTC).minusDays(2));
        var c1 =
                comparisons.compareForBuyer(
                        QuoteFixtures.LINE,
                        new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null));
        var r2 =
                finalReviews.createForBuyer(
                        QuoteFixtures.LINE,
                        "00000000000000000000000000000141",
                        new FinalReviews.FinalReviewRequest(c1.quoteComparisonId(), null));
        var c3 =
                comparisons.compareForBuyer(
                        QuoteFixtures.LINE,
                        new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 2), null));
        var r4 =
                finalReviews.createForBuyer(
                        QuoteFixtures.LINE,
                        "00000000000000000000000000000142",
                        new FinalReviews.FinalReviewRequest(c3.quoteComparisonId(), null));
        var c5 =
                comparisons.compareForBuyer(
                        QuoteFixtures.LINE,
                        new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 3), null));
        var r6 =
                finalReviews.createForBuyer(
                        QuoteFixtures.LINE,
                        "00000000000000000000000000000143",
                        new FinalReviews.FinalReviewRequest(c5.quoteComparisonId(), null));

        // 최신순 + 페이징 (COMPARISON 판 v1·v3·v5는 제외)
        String page1 =
                mvc.perform(
                                get(
                                                "/api/v1/purchase-request-lines/{id}/final-reviews",
                                                QuoteFixtures.LINE)
                                        .param("limit", "2"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.length()").value(2))
                        .andExpect(
                                jsonPath("$.data[0].quoteComparisonId")
                                        .value(r6.quoteComparisonId().toString()))
                        .andExpect(jsonPath("$.data[0].versionNo").value(6))
                        .andExpect(jsonPath("$.data[0].rankingBasis").value("BASE"))
                        .andExpect(jsonPath("$.data[0].status").value("READY"))
                        .andExpect(jsonPath("$.data[0].createdAt").exists())
                        .andExpect(
                                jsonPath("$.data[1].quoteComparisonId")
                                        .value(r4.quoteComparisonId().toString()))
                        .andExpect(jsonPath("$.data[1].versionNo").value(4))
                        .andExpect(jsonPath("$.data[1].status").value("SUPERSEDED"))
                        .andExpect(jsonPath("$.meta.nextCursor").value("4"))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();

        // 두 번 불러도 같은 결과, 판 증가 없음
        assertThat(
                        mvc.perform(
                                        get(
                                                        "/api/v1/purchase-request-lines/{id}/final-reviews",
                                                        QuoteFixtures.LINE)
                                                .param("limit", "2"))
                                .andExpect(status().isOk())
                                .andReturn()
                                .getResponse()
                                .getContentAsString())
                .isEqualTo(page1);
        assertThat(
                        jdbc.sql(
                                        "SELECT count(*) FROM venfit.quote_comparison WHERE purchase_request_line_id = ? AND kind = 'FINAL_REVIEW'")
                                .param(QuoteFixtures.LINE)
                                .query(Integer.class)
                                .single())
                .isEqualTo(3);

        mvc.perform(
                        get("/api/v1/purchase-request-lines/{id}/final-reviews", QuoteFixtures.LINE)
                                .param("limit", "2")
                                .param("cursor", "4"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(
                        jsonPath("$.data[0].quoteComparisonId")
                                .value(r2.quoteComparisonId().toString()))
                .andExpect(jsonPath("$.data[0].versionNo").value(2))
                .andExpect(jsonPath("$.meta.nextCursor").doesNotExist());

        // latest=true -> 최신 1건, nextCursor=null
        mvc.perform(
                        get("/api/v1/purchase-request-lines/{id}/final-reviews", QuoteFixtures.LINE)
                                .param("latest", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(
                        jsonPath("$.data[0].quoteComparisonId")
                                .value(r6.quoteComparisonId().toString()))
                .andExpect(jsonPath("$.meta.nextCursor").doesNotExist());

        // 없는 커서·COMPARISON 커서 -> 빈 목록
        mvc.perform(
                        get("/api/v1/purchase-request-lines/{id}/final-reviews", QuoteFixtures.LINE)
                                .param("cursor", "999"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());
        mvc.perform(
                        get("/api/v1/purchase-request-lines/{id}/final-reviews", QuoteFixtures.LINE)
                                .param("cursor", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());

        // 잘못된 커서·limit -> 400 INVALID_QUERY
        mvc.perform(
                        get("/api/v1/purchase-request-lines/{id}/final-reviews", QuoteFixtures.LINE)
                                .param("cursor", "bad"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_QUERY"));
        mvc.perform(
                        get("/api/v1/purchase-request-lines/{id}/final-reviews", QuoteFixtures.LINE)
                                .param("limit", "0"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_QUERY"));

        // 없는 품목행·다른 담당자 -> 404, 요청자 -> 403
        mvc.perform(get("/api/v1/purchase-request-lines/{id}/final-reviews", UUID.randomUUID()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
        TempCommon.user = new CurrentUser("P99999", Set.of(Role.BUYER));
        mvc.perform(get("/api/v1/purchase-request-lines/{id}/final-reviews", QuoteFixtures.LINE))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
        TempCommon.user = new CurrentUser("M20101", Set.of(Role.REQUESTER));
        mvc.perform(get("/api/v1/purchase-request-lines/{id}/final-reviews", QuoteFixtures.LINE))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
    }

    private String prepare(UUID basis, UUID vendor, String text) {
        try {
            finalReviews.prepareForTool(
                    QuoteFixtures.LINE,
                    new FinalReviews.PrepareRequest(
                            basis,
                            List.of(new FinalReviews.ExplanationInput(vendor, text, List.of()))),
                    QuoteFixtures.LINE,
                    UUID.randomUUID());
            return "OK";
        } catch (com.venfit.backend.common.ApiException e) {
            return e.code().name();
        }
    }

    private int histSeq = 100;

    private void clearHistory() {
        jdbc.sql(
                        """
                        DELETE FROM venfit.quote_comparison_row
                        WHERE quote_comparison_id IN (
                            SELECT quote_comparison_id FROM venfit.quote_comparison
                            WHERE kind = 'FINAL_REVIEW' AND status = 'CONFIRMED' AND purchase_request_line_id <> ?
                        )\
                        """)
                .param(QuoteFixtures.LINE)
                .update();
        jdbc.sql(
                        """
                        DELETE FROM venfit.quote_comparison
                        WHERE kind = 'FINAL_REVIEW' AND status = 'CONFIRMED' AND purchase_request_line_id <> ?\
                        """)
                .param(QuoteFixtures.LINE)
                .update();
    }

    private void insertConfirmedHistory(int pricePicks, int leadPicks, int sameVendorPicks) {
        OffsetDateTime baseTime = OffsetDateTime.now(ZoneOffset.UTC).minusDays(30);
        for (int i = 0; i < sameVendorPicks; i++) {
            int s = histSeq++;
            insertConfirmedCase(s, baseTime.plusHours(s), true, false);
        }
        for (int i = 0; i < pricePicks; i++) {
            int s = histSeq++;
            insertConfirmedCase(s, baseTime.plusHours(s), false, true);
        }
        for (int i = 0; i < leadPicks; i++) {
            int s = histSeq++;
            insertConfirmedCase(s, baseTime.plusHours(s), false, false);
        }
    }

    private void insertConfirmedCase(
            int seq, OffsetDateTime selectedAt, boolean sameVendorWinner, boolean pickCheapest) {
        UUID histLine =
                jdbc.sql(
                                """
                                INSERT INTO venfit.purchase_request_line (
                                    tenant_id, purchase_request_id, line_no, raw_text, item_name,
                                    requested_qty, requested_uom, erp_qty, erp_uom, requested_delivery_date, line_status
                                ) VALUES (?, '10000000-0000-4000-8000-000000000001', ?, '이력 품목', '이력 품목', 2, 'EA', 2, 'EA', '2027-01-20', 'REGISTERED')
                                RETURNING purchase_request_line_id\
                                """)
                        .params(QuoteFixtures.TENANT, seq)
                        .query(UUID.class)
                        .single();
        UUID rfqId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.rfq (tenant_id, purchase_request_line_id, rfq_type, snapshot, reply_deadline, created_by, status)
                                VALUES (?, ?, 'STANDARD', '{}'::jsonb, now(), 'P20101', 'CLOSED') RETURNING rfq_id\
                                """)
                        .params(QuoteFixtures.TENANT, histLine)
                        .query(UUID.class)
                        .single();
        UUID rvA =
                QuoteFixtures.insertVendor(
                        jdbc, rfqId, 1014L, "a@test", OffsetDateTime.now(ZoneOffset.UTC));
        UUID rvB =
                QuoteFixtures.insertVendor(
                        jdbc, rfqId, 1016L, "b@test", OffsetDateTime.now(ZoneOffset.UTC));
        UUID mailA =
                QuoteFixtures.insertReply(
                        jdbc,
                        rvA,
                        "<hist-a-" + seq + "@t>",
                        "a@test",
                        "RE",
                        "body",
                        "QUOTE",
                        selectedAt,
                        false,
                        null);
        UUID mailB =
                QuoteFixtures.insertReply(
                        jdbc,
                        rvB,
                        "<hist-b-" + seq + "@t>",
                        "b@test",
                        "RE",
                        "body",
                        "QUOTE",
                        selectedAt,
                        false,
                        null);
        UUID qA =
                insertValidHistQuote(
                        rvA, mailA, new BigDecimal("100000.00"), sameVendorWinner ? 5 : 15);
        UUID qB =
                insertValidHistQuote(
                        rvB, mailB, new BigDecimal("120000.00"), sameVendorWinner ? 10 : 5);

        UUID selectedRv = (sameVendorWinner || pickCheapest) ? rvA : rvB;
        UUID selectedQ = (sameVendorWinner || pickCheapest) ? qA : qB;

        UUID compId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.quote_comparison (
                                    tenant_id, purchase_request_line_id, version_no, kind, basis_qty, basis_uom,
                                    assumed_order_date, calendar_key, status,
                                    selected_rfq_vendor_id, selected_quote_id, selection_reason, selected_by, selected_at
                                ) VALUES (?, ?, 1, 'FINAL_REVIEW', 2, 'EA', '2027-01-01', 'KR_DEFAULT:v1', 'CONFIRMED', ?, ?, '이력 선정', 'P20101', ?)
                                RETURNING quote_comparison_id\
                                """)
                        .params(QuoteFixtures.TENANT, histLine, selectedRv, selectedQ, selectedAt)
                        .query(UUID.class)
                        .single();

        jdbc.sql(
                        """
                        INSERT INTO venfit.quote_comparison_row (
                            tenant_id, quote_comparison_id, rfq_vendor_id, quote_id, inclusion,
                            final_amount, lead_time_kind, expected_arrival_date, meets_requested_date, meets_required, rank
                        ) VALUES
                            (?, ?, ?, ?, 'INCLUDED', ?, 'LEAD_DAYS', ?, true, true, 1),
                            (?, ?, ?, ?, 'INCLUDED', ?, 'LEAD_DAYS', ?, true, true, 2)\
                        """)
                .params(
                        QuoteFixtures.TENANT,
                        compId,
                        rvA,
                        qA,
                        new BigDecimal("100000.00"),
                        sameVendorWinner ? LocalDate.of(2027, 1, 6) : LocalDate.of(2027, 1, 16),
                        QuoteFixtures.TENANT,
                        compId,
                        rvB,
                        qB,
                        new BigDecimal("120000.00"),
                        sameVendorWinner ? LocalDate.of(2027, 1, 11) : LocalDate.of(2027, 1, 6))
                .update();
    }

    private UUID insertValidHistQuote(UUID rfqVendorId, UUID mailId, BigDecimal amount, int days) {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.quote (
                            tenant_id, rfq_vendor_id, version_no, relation, mail_message_id, convert_status,
                            final_amount, lead_time_days, lead_time_basis, source_locations, field_status, status, is_latest
                        ) VALUES (?, ?, 1, 'ORIGINAL', ?, 'CONVERTED', ?, ?, 'CALENDAR_DAYS', '{}'::jsonb, '{}'::jsonb, 'VALID', true)
                        RETURNING quote_id\
                        """)
                .params(QuoteFixtures.TENANT, rfqVendorId, mailId, amount, days)
                .query(UUID.class)
                .single();
    }

    private void extractBody(UUID rfqVendorId, String body, OffsetDateTime receivedAt) {
        UUID mailId =
                QuoteFixtures.insertReply(
                        jdbc,
                        rfqVendorId,
                        "<" + UUID.randomUUID() + "@test>",
                        "sales@v14.example",
                        "RE",
                        body,
                        "QUOTE",
                        receivedAt,
                        false,
                        null);
        quotes.extract(
                quotes.open(mailId), new Quotes.ExtractRequest(null, mailId), QuoteFixtures.LINE);
    }

    private UUID extractFromResource(UUID rfqVendorId, String resource, OffsetDateTime receivedAt)
            throws Exception {
        UUID mailId =
                QuoteFixtures.insertReplyFromResource(
                        jdbc, json, rfqVendorId, resource, "QUOTE", receivedAt, false);
        UUID quoteId = quotes.open(mailId);
        quotes.extract(quoteId, new Quotes.ExtractRequest(null, mailId), QuoteFixtures.LINE);
        return quoteId;
    }

    /** U-050을 거친 업체는 그 업체의 기한을 보고, 고르기만 한 업체의 기본 기한은 조기 진행 사유를 요구하는 근거가 아니다. */
    @Test
    void unconfirmedVendorIsJudgedByRfqDeadline() throws Exception {
        var now = OffsetDateTime.now(ZoneOffset.UTC);
        var setup = QuoteFixtures.insertRfqAndThreeVendors(jdbc, now.minusHours(1));
        jdbc.sql(
                        "UPDATE venfit.rfq_vendor SET status = 'SELECTED', sent_at = NULL, reply_deadline = ? WHERE rfq_vendor_id = ?")
                .params(now.plusDays(7), setup.v16())
                .update();
        extractFromResource(setup.v14(), "reply_V14.json", now.minusHours(3));
        var comp =
                comparisons.compareForBuyer(
                        QuoteFixtures.LINE,
                        new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null));
        assertThat(comp.rows())
                .anyMatch(r ->
                        r.rfqVendorId().equals(setup.v16()) && "NO_REPLY".equals(r.inclusion()));

        jdbc.sql(
                        """
                        INSERT INTO venfit.work_record (tenant_id, purchase_request_id, purchase_request_line_id, kind, actor_kind, detail)
                        SELECT tenant_id, purchase_request_id, purchase_request_line_id, 'RFQ_TARGET_CONFIRMED', 'USER', '{"vendor_ids": [1016]}'
                        FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?\
                        """)
                .param(QuoteFixtures.LINE)
                .update();
        assertThat(prepare(comp.quoteComparisonId(), setup.v14(), "최종 금액 196,000원입니다."))
                .isEqualTo("REASON_REQUIRED");

        jdbc.sql("DELETE FROM venfit.work_record WHERE kind = 'RFQ_TARGET_CONFIRMED'").update();
        assertThat(prepare(comp.quoteComparisonId(), setup.v14(), "최종 금액 196,000원입니다."))
                .isEqualTo("OK");
    }
}
