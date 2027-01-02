package com.venfit.backend.quote;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.temp.TempCommon;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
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
class QuoteComparisonTests {

    @Autowired Quotes quotes;
    @Autowired QuoteComparisons comparisons;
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
    void pastRoundKeepsTermsIncludingNullWhileLegacyRowsUseCurrentQuote() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        UUID q14 =
                extractFromResource(
                        setup.v14(), "reply_V14.json", OffsetDateTime.now(ZoneOffset.UTC), false);
        extractFromResource(
                setup.v01(), "reply_V01.json", OffsetDateTime.now(ZoneOffset.UTC), false);
        jdbc.sql(
                        "UPDATE venfit.quote SET payment_terms = '선불', moq = 1, price_terms = NULL, valid_until = '2027-02-01' WHERE rfq_vendor_id = ?")
                .param(setup.v14())
                .update();
        jdbc.sql(
                        "UPDATE venfit.quote SET payment_terms = NULL, moq = NULL, price_terms = NULL, valid_until = NULL WHERE rfq_vendor_id = ?")
                .param(setup.v01())
                .update();
        var req = new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null);
        var old = comparisons.compareForBuyer(QuoteFixtures.LINE, req);

        mvc.perform(
                        patch("/api/v1/quotes/{id}/fields", q14)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Quotes.PatchFieldsRequest(
                                                        List.of(
                                                                new Quotes.FieldPatch(
                                                                        "paymentTerms",
                                                                        "BUYER_CONFIRMED",
                                                                        "월말",
                                                                        "결제 조건 변경"),
                                                                new Quotes.FieldPatch(
                                                                        "moq",
                                                                        "BUYER_CONFIRMED",
                                                                        2,
                                                                        "MOQ 변경"),
                                                                new Quotes.FieldPatch(
                                                                        "priceTerms",
                                                                        "BUYER_CONFIRMED",
                                                                        "FOB",
                                                                        "가격 조건 입력"),
                                                                new Quotes.FieldPatch(
                                                                        "validUntil",
                                                                        "BUYER_CONFIRMED",
                                                                        "2027-03-01",
                                                                        "유효 기한 변경"))))))
                .andExpect(status().isOk());
        jdbc.sql(
                        "UPDATE venfit.quote SET payment_terms = '후불', moq = 5, price_terms = 'CIF', valid_until = '2027-04-01', updated_at = clock_timestamp() WHERE rfq_vendor_id = ?")
                .param(setup.v01())
                .update();

        var current = comparisons.compareForBuyer(QuoteFixtures.LINE, req);
        assertThat(current.versionNo()).isEqualTo(2);
        mvc.perform(get("/api/v1/comparisons/{id}", current.quoteComparisonId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rows[0].paymentTerms").value("월말"))
                .andExpect(jsonPath("$.data.rows[0].moq").value("2.000"))
                .andExpect(jsonPath("$.data.rows[0].priceTerms").value("FOB"))
                .andExpect(jsonPath("$.data.rows[0].validUntil").value("2027-03-01"))
                .andExpect(jsonPath("$.data.rows[1].paymentTerms").value("후불"))
                .andExpect(jsonPath("$.data.rows[1].moq").value("5.000"))
                .andExpect(jsonPath("$.data.rows[1].priceTerms").value("CIF"))
                .andExpect(jsonPath("$.data.rows[1].validUntil").value("2027-04-01"));

        mvc.perform(get("/api/v1/comparisons/{id}", old.quoteComparisonId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rows[0].paymentTerms").value("선불"))
                .andExpect(jsonPath("$.data.rows[0].moq").value("1.000"))
                .andExpect(jsonPath("$.data.rows[0].priceTerms").doesNotExist())
                .andExpect(jsonPath("$.data.rows[0].validUntil").value("2027-02-01"))
                .andExpect(jsonPath("$.data.rows[1].paymentTerms").doesNotExist())
                .andExpect(jsonPath("$.data.rows[1].moq").doesNotExist())
                .andExpect(jsonPath("$.data.rows[1].priceTerms").doesNotExist())
                .andExpect(jsonPath("$.data.rows[1].validUntil").doesNotExist());

        jdbc.sql(
                        "UPDATE venfit.quote_comparison_row SET quote_snapshot = NULL WHERE quote_comparison_id = ?")
                .param(old.quoteComparisonId())
                .update();
        mvc.perform(get("/api/v1/comparisons/{id}", old.quoteComparisonId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rows[0].paymentTerms").value("월말"))
                .andExpect(jsonPath("$.data.rows[0].moq").value("2.000"))
                .andExpect(jsonPath("$.data.rows[0].priceTerms").value("FOB"))
                .andExpect(jsonPath("$.data.rows[0].validUntil").value("2027-03-01"))
                .andExpect(jsonPath("$.data.rows[1].paymentTerms").value("후불"))
                .andExpect(jsonPath("$.data.rows[1].moq").value("5.000"))
                .andExpect(jsonPath("$.data.rows[1].priceTerms").value("CIF"))
                .andExpect(jsonPath("$.data.rows[1].validUntil").value("2027-04-01"));
        assertThat(
                        jdbc.sql(
                                        "SELECT count(*) FROM venfit.quote_comparison_row WHERE quote_comparison_id = ? AND quote_snapshot IS NOT NULL")
                                .param(old.quoteComparisonId())
                                .query(Integer.class)
                                .single())
                .isZero();
    }

    @Test
    void noQuotesReturns409AndToolGetReturns404BeforeCreation() throws Exception {
        QuoteFixtures.insertRfqAndThreeVendors(
                jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));

        mvc.perform(
                        get("/tools/v1/purchase-request-lines/{id}/comparisons", QuoteFixtures.LINE)
                                .header("X-Pr-Line-Id", QuoteFixtures.LINE))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));

        mvc.perform(
                        post("/api/v1/purchase-request-lines/{id}/comparisons", QuoteFixtures.LINE)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("NO_VALID_QUOTE"));
    }

    @Test
    void threeValidQuotesBuildComparisonReusesSameRoundAndSupersedesOnChange() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        extractFromResource(
                setup.v14(),
                "reply_V14.json",
                OffsetDateTime.now(ZoneOffset.UTC).minusHours(3),
                false);
        extractFromResource(
                setup.v01(),
                "reply_V01.json",
                OffsetDateTime.now(ZoneOffset.UTC).minusHours(2),
                false);
        extractFromResource(
                setup.v16(),
                "reply_V16.json",
                OffsetDateTime.now(ZoneOffset.UTC).minusHours(1),
                false);

        String body1 =
                mvc.perform(
                                post(
                                                "/api/v1/purchase-request-lines/{id}/comparisons",
                                                QuoteFixtures.LINE)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content("{\"assumedOrderDate\":\"2027-01-01\"}"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.versionNo").value(1))
                        .andExpect(jsonPath("$.data.item.erpItemCode").value("MAT-100110"))
                        .andExpect(jsonPath("$.data.basisQty").value("2.000"))
                        .andExpect(jsonPath("$.data.assumedOrderDate").value("2027-01-01"))
                        .andExpect(jsonPath("$.data.rows.length()").value(3))
                        .andExpect(jsonPath("$.data.rows[0].inclusion").value("INCLUDED"))
                        .andExpect(jsonPath("$.data.rows[0].finalAmount").value("196000.00"))
                        .andExpect(
                                jsonPath("$.data.rows[0].expectedArrivalDate").value("2027-01-11"))
                        .andExpect(jsonPath("$.data.rows[0].meetsRequestedDate").value(true))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        String id1 = json.readTree(body1).path("data").path("quoteComparisonId").asString();

        // 같은 조건으로 T-17 POST를 다시 부르면 같은 회차를 돌려주고 업무 기록을 추가하지 않는다.
        mvc.perform(
                        post(
                                        "/tools/v1/purchase-request-lines/{id}/comparisons",
                                        QuoteFixtures.LINE)
                                .header("X-Pr-Line-Id", QuoteFixtures.LINE.toString())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"assumedOrderDate\":\"2027-01-01\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.quoteComparisonId").value(id1))
                .andExpect(jsonPath("$.data.versionNo").value(1));

        var work1 =
                jdbc.sql(
                                """
                                SELECT purchase_request_id, purchase_request_line_id, target_type, target_id, detail::text AS detail
                                FROM venfit.work_record WHERE kind = 'COMPARISON_CREATED'\
                                """)
                        .query()
                        .listOfRows();
        assertThat(work1).hasSize(1);
        assertThat(work1.getFirst().get("target_type")).isEqualTo("QUOTE_COMPARISON");
        assertThat(work1.getFirst().get("target_id")).isEqualTo(UUID.fromString(id1));
        String workDetailText = work1.getFirst().get("detail").toString();
        var workDetailJson = json.readTree(workDetailText);
        assertThat(workDetailJson.path("version_no").asInt()).isEqualTo(1);
        assertThat(workDetailJson.path("basis_qty").asString()).isEqualTo("2.000");
        assertThat(workDetailText).doesNotContain("196000");

        // T-17 GET은 저장된 최신 비교표만 돌려준다.
        mvc.perform(
                        get("/tools/v1/purchase-request-lines/{id}/comparisons", QuoteFixtures.LINE)
                                .header("X-Pr-Line-Id", QuoteFixtures.LINE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.quoteComparisonId").value(id1));

        // 가정 발주일이 바뀌면 새 회차(v2)를 만들고 이전 회차는 SUPERSEDED가 된다.
        mvc.perform(
                        post("/api/v1/purchase-request-lines/{id}/comparisons", QuoteFixtures.LINE)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"assumedOrderDate\":\"2027-01-10\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.versionNo").value(2))
                .andExpect(jsonPath("$.data.rows[0].expectedArrivalDate").value("2027-01-20"))
                .andExpect(jsonPath("$.data.rows[0].meetsRequestedDate").value(true))
                .andExpect(jsonPath("$.data.rows[1].expectedArrivalDate").value("2027-01-24"))
                .andExpect(jsonPath("$.data.rows[1].meetsRequestedDate").value(false));

        String oldStatus =
                jdbc.sql("SELECT status FROM venfit.quote_comparison WHERE quote_comparison_id = ?")
                        .param(UUID.fromString(id1))
                        .query(String.class)
                        .single();
        assertThat(oldStatus).isEqualTo("SUPERSEDED");
        int workCount =
                jdbc.sql(
                                "SELECT count(*) FROM venfit.work_record WHERE kind = 'COMPARISON_CREATED'")
                        .query(Integer.class)
                        .single();
        assertThat(workCount).isEqualTo(2);

        // U-082: 과거(SUPERSEDED) 비교 회차 상세도 그대로 조회된다.
        mvc.perform(get("/api/v1/comparisons/{id}", id1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.quoteComparisonId").value(id1))
                .andExpect(jsonPath("$.data.versionNo").value(1))
                .andExpect(jsonPath("$.data.status").value("SUPERSEDED"))
                .andExpect(jsonPath("$.data.assumedOrderDate").value("2027-01-01"))
                .andExpect(jsonPath("$.data.rows.length()").value(3));

        // 다른 담당자 -> 404, 요청자 역할 -> 403
        TempCommon.user = new CurrentUser("P99999", Set.of(Role.BUYER));
        mvc.perform(get("/api/v1/comparisons/{id}", id1))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));

        TempCommon.user = new CurrentUser("M20101", Set.of(Role.REQUESTER));
        mvc.perform(get("/api/v1/comparisons/{id}", id1))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
    }

    @Test
    void incompleteBusinessDaysUnknownAndNoReplyInclusionsWorkCorrectly() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        // V16: 금액 없음 -> REFERENCE_ONLY, V01: 납기 없음 -> REFERENCE_ONLY, V14: 미회신 -> NO_REPLY
        extractFromResource(
                setup.v16(), "reply_V16_no_amount.json", OffsetDateTime.now(ZoneOffset.UTC), false);
        extractFromResource(
                setup.v01(),
                "reply_V01_no_delivery.json",
                OffsetDateTime.now(ZoneOffset.UTC),
                false);

        mvc.perform(
                        post("/api/v1/purchase-request-lines/{id}/comparisons", QuoteFixtures.LINE)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"assumedOrderDate\":\"2027-01-01\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rows[0].inclusion").value("NO_REPLY"))
                .andExpect(jsonPath("$.data.rows[1].inclusion").value("REFERENCE_ONLY"))
                .andExpect(jsonPath("$.data.rows[1].finalAmount").value("208000.00"))
                .andExpect(jsonPath("$.data.rows[2].inclusion").value("REFERENCE_ONLY"))
                .andExpect(jsonPath("$.data.rows[2].finalAmount").doesNotExist())
                .andExpect(jsonPath("$.data.rows[2].expectedArrivalDate").value("2027-01-13"));

        // V14에 영업일 납기 회신 -> 영업일 달력이 없으면 HOLD
        UUID bizMail =
                QuoteFixtures.insertReply(
                        jdbc,
                        setup.v14(),
                        "<biz-days@test>",
                        "sales@v14.example",
                        "RE",
                        """
                        견적번호: V14-BIZ
                        품목: 글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm)
                        수량: 2 EA
                        합계: 196,000원
                        납기: 발주 후 10일 이내 입고 (영업일 기준)
                        """,
                        "QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC),
                        false,
                        null);
        UUID qBiz = quotes.open(bizMail);
        quotes.extract(qBiz, new Quotes.ExtractRequest(null, bizMail), QuoteFixtures.LINE);

        mvc.perform(
                        post("/api/v1/purchase-request-lines/{id}/comparisons", QuoteFixtures.LINE)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"assumedOrderDate\":\"2027-01-01\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.versionNo").value(2))
                .andExpect(jsonPath("$.data.rows[0].inclusion").value("HOLD"))
                .andExpect(jsonPath("$.data.rows[0].expectedArrivalDate").doesNotExist());

        // 달력이 들어오면 휴일을 빼고 계산하고 적용한 달력의 버전을 남긴다
        jdbc.sql(
                        "INSERT INTO venfit.app_config (config_key, tenant_id, value, version) VALUES ('business_calendar/2027', ?, '[{\"date\": \"2027-01-06\", \"name\": \"임시공휴일\"}]', 2)")
                .param(QuoteFixtures.TENANT)
                .update();
        mvc.perform(
                        post("/api/v1/purchase-request-lines/{id}/comparisons", QuoteFixtures.LINE)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"assumedOrderDate\":\"2027-01-01\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.versionNo").value(3))
                .andExpect(jsonPath("$.data.calendarKey").value("business_calendar/2027:v2"))
                .andExpect(jsonPath("$.data.rows[0].inclusion").value("INCLUDED"))
                .andExpect(jsonPath("$.data.rows[0].expectedArrivalDate").value("2027-01-18"));
    }

    /** 선정했거나 닫힌 품목행은 새 회차를 만들지 않고, 같은 조건의 기존 회차와 조회만 준다. */
    @Test
    void selectedOrClosedLineKeepsItsComparisons() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        extractFromResource(
                setup.v14(), "reply_V14.json", OffsetDateTime.now(ZoneOffset.UTC), false);
        var same = new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null);
        var other = new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 4), null);
        var made = comparisons.compareForBuyer(QuoteFixtures.LINE, same);
        QuoteFixtures.confirmSelection(jdbc, setup.v14());
        assertThat(comparisons.compareForBuyer(QuoteFixtures.LINE, same).quoteComparisonId())
                .isEqualTo(made.quoteComparisonId());
        assertRefused(other, ErrorCode.ALREADY_SELECTED);
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET closed_at = now(), closed_reason = 'LINE_DELETED' WHERE purchase_request_line_id = ?")
                .param(QuoteFixtures.LINE)
                .update();
        assertRefused(other, ErrorCode.LINE_CLOSED);
        assertThat(
                        comparisons
                                .latestForTool(QuoteFixtures.LINE, QuoteFixtures.LINE)
                                .quoteComparisonId())
                .isEqualTo(made.quoteComparisonId());
        assertThat(
                        jdbc.sql(
                                        "SELECT count(*) FROM venfit.quote_comparison WHERE kind = 'COMPARISON'")
                                .query(Integer.class)
                                .single())
                .isEqualTo(1);
    }

    private void assertRefused(QuoteComparisons.CompareRequest req, ErrorCode code) {
        for (ThrowingCallable call :
                List.<ThrowingCallable>of(
                        () -> comparisons.compareForBuyer(QuoteFixtures.LINE, req),
                        () ->
                                comparisons.compareForTool(
                                        QuoteFixtures.LINE, req, QuoteFixtures.LINE))) {
            assertThatThrownBy(call)
                    .isInstanceOfSatisfying(
                            ApiException.class, e -> assertThat(e.code()).isEqualTo(code));
        }
    }

    @Test
    void unreadRevisedReplyHoldsOnlyThatVendorUntilExtracted() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        extractFromResource(
                setup.v14(),
                "reply_V14.json",
                OffsetDateTime.now(ZoneOffset.UTC).minusHours(2),
                false);
        extractFromResource(
                setup.v16(),
                "reply_V16.json",
                OffsetDateTime.now(ZoneOffset.UTC).minusHours(2),
                false);
        var req = new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null);
        assertThat(comparisons.compareForBuyer(QuoteFixtures.LINE, req).rows().get(0).inclusion())
                .isEqualTo("INCLUDED");

        UUID mail =
                QuoteFixtures.insertReply(
                        jdbc,
                        setup.v14(),
                        "<revised-14@test>",
                        "sales@v14.example",
                        "RE: revised",
                        """
                        견적번호: V14-Q2
                        품목: 글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm)
                        수량: 2 EA
                        합계: 220,000원
                        납기: 발주 후 5일 이내 입고 (달력일 기준)
                        """,
                        "REVISED_QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC),
                        false,
                        null);
        UUID quote = quotes.open(mail);
        var held = comparisons.compareForBuyer(QuoteFixtures.LINE, req);
        assertThat(held.rows().get(0).inclusion()).isEqualTo("HOLD");
        assertThat(held.rows().get(0).finalAmount()).isNull();
        assertThat(
                        held.rows().stream()
                                .filter(r -> r.rfqVendorId().equals(setup.v16()))
                                .findFirst()
                                .orElseThrow()
                                .inclusion())
                .isEqualTo("INCLUDED");

        quotes.extract(quote, new Quotes.ExtractRequest(null, mail), QuoteFixtures.LINE);
        var fresh = comparisons.compareForBuyer(QuoteFixtures.LINE, req);
        assertThat(fresh.rows().get(0).inclusion()).isEqualTo("INCLUDED");
        assertThat(fresh.rows().get(0).finalAmount()).isEqualTo("220000.00");
    }

    @Test
    void revisedReplyWithoutAmountDoesNotFallBackToEarlierQuote() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        extractFromResource(
                setup.v14(),
                "reply_V14.json",
                OffsetDateTime.now(ZoneOffset.UTC).minusHours(2),
                false);
        extractFromResource(
                setup.v16(),
                "reply_V16.json",
                OffsetDateTime.now(ZoneOffset.UTC).minusHours(2),
                false);
        extractFromResource(
                setup.v16(), "reply_V16_no_amount.json", OffsetDateTime.now(ZoneOffset.UTC), false);

        var rows =
                comparisons
                        .compareForBuyer(
                                QuoteFixtures.LINE,
                                new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null))
                        .rows();
        assertThat(rows.get(0).inclusion()).isEqualTo("INCLUDED");
        var v16 =
                rows.stream()
                        .filter(r -> r.rfqVendorId().equals(setup.v16()))
                        .findFirst()
                        .orElseThrow();
        assertThat(v16.inclusion()).isEqualTo("REFERENCE_ONLY");
        assertThat(v16.finalAmount()).isNull();
    }

    @Test
    void unclassifiedReplyAndOutOfOrderReadingDoNotRevealAnOlderQuote() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        var now = OffsetDateTime.now(ZoneOffset.UTC);
        extractFromResource(setup.v14(), "reply_V14.json", now.minusHours(4), false);
        QuoteFixtures.insertReply(
                jdbc,
                setup.v14(),
                "<unread@test>",
                "sales@v14.example",
                "RE: 새 견적",
                "아직 분류하지 않은 회신",
                null,
                now,
                false,
                null);
        // 늦게 받은 회신(금액 없음)을 먼저 읽고, 먼저 받은 회신을 나중에 읽는다
        extractFromResource(setup.v16(), "reply_V16_no_amount.json", now, false);
        extractFromResource(setup.v16(), "reply_V16.json", now.minusHours(3), false);

        var rows =
                comparisons
                        .compareForBuyer(
                                QuoteFixtures.LINE,
                                new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null))
                        .rows();
        assertThat(rows)
                .extracting(r -> r.rfqVendorId(), r -> r.inclusion(), r -> r.finalAmount())
                .contains(
                        org.assertj.core.groups.Tuple.tuple(setup.v14(), "HOLD", null),
                        org.assertj.core.groups.Tuple.tuple(setup.v16(), "REFERENCE_ONLY", null));
    }

    @Test
    void sameTimeRepliesAreHeldUntilAClearlyNewerQuoteArrives() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        var sameTime = OffsetDateTime.now(ZoneOffset.UTC).minusHours(3);
        var req = new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null);
        extractFromResource(setup.v16(), "reply_V16_no_amount.json", sameTime, false);
        extractFromResource(setup.v16(), "reply_V16.json", sameTime, false);
        extractFromResource(setup.v14(), "reply_V14.json", sameTime, false);
        extractFromResource(setup.v14(), "reply_V14.json", sameTime, false);
        assertThat(comparisons.compareForBuyer(QuoteFixtures.LINE, req).rows())
                .extracting(r -> r.rfqVendorId(), r -> r.inclusion())
                .contains(
                        org.assertj.core.groups.Tuple.tuple(setup.v14(), "HOLD"),
                        org.assertj.core.groups.Tuple.tuple(setup.v16(), "REFERENCE_ONLY"));

        extractFromResource(setup.v14(), "reply_V14.json", sameTime.plusHours(1), false);
        assertThat(comparisons.compareForBuyer(QuoteFixtures.LINE, req).rows())
                .extracting(r -> r.rfqVendorId(), r -> r.inclusion())
                .contains(org.assertj.core.groups.Tuple.tuple(setup.v14(), "INCLUDED"));
    }

    @Test
    void replyWithoutAQuoteIsNotShownAsNoReply() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        extractFromResource(
                setup.v14(),
                "reply_V14.json",
                OffsetDateTime.now(ZoneOffset.UTC).minusHours(2),
                false);
        QuoteFixtures.insertReply(
                jdbc,
                setup.v16(),
                "<decline@test>",
                "sales@v16.example",
                "RE",
                "이번에는 견적이 어렵습니다.",
                "OTHER",
                OffsetDateTime.now(ZoneOffset.UTC),
                false,
                null);
        var rows =
                comparisons
                        .compareForBuyer(
                                QuoteFixtures.LINE,
                                new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null))
                        .rows();
        assertThat(rows)
                .extracting(r -> r.rfqVendorId(), r -> r.inclusion(), r -> r.inclusionReason())
                .contains(
                        org.assertj.core.groups.Tuple.tuple(setup.v16(), "HOLD", "견적 없는 회신"),
                        org.assertj.core.groups.Tuple.tuple(setup.v01(), "NO_REPLY", null));
    }

    @Test
    void lateReplyDoesNotChangeComparisonTable() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).minusDays(1));
        extractFromResource(
                setup.v14(),
                "reply_V14.json",
                OffsetDateTime.now(ZoneOffset.UTC).minusDays(2),
                false);

        var first =
                comparisons.compareForBuyer(
                        QuoteFixtures.LINE,
                        new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null));
        assertThat(first.versionNo()).isEqualTo(1);

        // 기한 후 회신 도착(V14 더 싼 수정견적 + V16 첫 기한후 견적) -> 비교표 변화 없음
        UUID late14 =
                QuoteFixtures.insertReply(
                        jdbc,
                        setup.v14(),
                        "<late-14@test>",
                        "sales@v14.example",
                        "RE: late",
                        """
                        견적번호: V14-LATE
                        품목: 글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm)
                        수량: 2 EA
                        합계: 150,000원
                        납기: 발주 후 5일 이내 입고 (달력일 기준)
                        """,
                        "REVISED_QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC),
                        true,
                        null);
        quotes.extract(
                quotes.open(late14), new Quotes.ExtractRequest(null, late14), QuoteFixtures.LINE);

        UUID late16 =
                QuoteFixtures.insertReplyFromResource(
                        jdbc,
                        json,
                        setup.v16(),
                        "reply_V16.json",
                        "QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC),
                        true);
        quotes.extract(
                quotes.open(late16), new Quotes.ExtractRequest(null, late16), QuoteFixtures.LINE);

        var second =
                comparisons.compareForBuyer(
                        QuoteFixtures.LINE,
                        new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null));
        assertThat(second.quoteComparisonId()).isEqualTo(first.quoteComparisonId());
        assertThat(second.versionNo()).isEqualTo(1);
        assertThat(second.rows().get(0).finalAmount()).isEqualTo("196000.00");
        assertThat(second.rows().get(2).inclusion()).isEqualTo("NO_REPLY");
    }

    @Test
    void concurrentComparisonRequestsCreateOnlyOneRound() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        extractFromResource(
                setup.v14(), "reply_V14.json", OffsetDateTime.now(ZoneOffset.UTC), false);

        var req = new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null);
        List<UUID> ids =
                IntStream.range(0, 4)
                        .mapToObj(i ->
                                CompletableFuture.supplyAsync(() ->
                                        comparisons
                                                .compareForBuyer(QuoteFixtures.LINE, req)
                                                .quoteComparisonId()))
                        .toList()
                        .stream()
                        .map(CompletableFuture::join)
                        .toList();
        assertThat(ids).containsOnly(ids.getFirst());
        int count =
                jdbc.sql(
                                "SELECT count(*) FROM venfit.quote_comparison WHERE purchase_request_line_id = ? AND kind = 'COMPARISON'")
                        .param(QuoteFixtures.LINE)
                        .query(Integer.class)
                        .single();
        assertThat(count).isEqualTo(1);
    }

    @Test
    void authChecksReturn403ForRequesterAnd404ForOtherBuyer() throws Exception {
        TempCommon.user = new CurrentUser("M20101", Set.of(Role.REQUESTER));
        mvc.perform(
                        post("/api/v1/purchase-request-lines/{id}/comparisons", QuoteFixtures.LINE)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));

        TempCommon.user = new CurrentUser("P99999", Set.of(Role.BUYER));
        mvc.perform(
                        post("/api/v1/purchase-request-lines/{id}/comparisons", QuoteFixtures.LINE)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
    }

    @Test
    void u073ListsComparisonsLatestFirstWithPaginationLatestFlagErrorsAndAuth() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));

        // 판이 없으면 빈 목록이고 새 판을 만들지 않는다.
        mvc.perform(get("/api/v1/purchase-request-lines/{id}/comparisons", QuoteFixtures.LINE))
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
                setup.v14(),
                "reply_V14.json",
                OffsetDateTime.now(ZoneOffset.UTC).minusHours(3),
                false);
        var c1 =
                comparisons.compareForBuyer(
                        QuoteFixtures.LINE,
                        new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null));
        var c2 =
                comparisons.compareForBuyer(
                        QuoteFixtures.LINE,
                        new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 2), null));
        // FINAL_REVIEW 판은 U-073 목록에 섞이지 않아야 한다.
        jdbc.sql(
                        """
                        INSERT INTO venfit.quote_comparison (
                            tenant_id, purchase_request_line_id, version_no, kind, basis_qty, basis_uom,
                            assumed_order_date, calendar_key, status
                        ) VALUES (?, ?, 3, 'FINAL_REVIEW', 2, 'EA', '2027-01-02', 'KR_DEFAULT:v1', 'READY')\
                        """)
                .params(QuoteFixtures.TENANT, QuoteFixtures.LINE)
                .update();
        var c4 =
                comparisons.compareForBuyer(
                        QuoteFixtures.LINE,
                        new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 3), null));
        assertThat(c4.versionNo()).isEqualTo(4);

        // 최신순 + 커서 페이징
        String page1 =
                mvc.perform(
                                get(
                                                "/api/v1/purchase-request-lines/{id}/comparisons",
                                                QuoteFixtures.LINE)
                                        .param("limit", "2"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.length()").value(2))
                        .andExpect(
                                jsonPath("$.data[0].quoteComparisonId")
                                        .value(c4.quoteComparisonId().toString()))
                        .andExpect(jsonPath("$.data[0].versionNo").value(4))
                        .andExpect(jsonPath("$.data[0].assumedOrderDate").value("2027-01-03"))
                        .andExpect(jsonPath("$.data[0].calendarKey").value("KR_DEFAULT:v1"))
                        .andExpect(jsonPath("$.data[0].createdAt").exists())
                        .andExpect(
                                jsonPath("$.data[1].quoteComparisonId")
                                        .value(c2.quoteComparisonId().toString()))
                        .andExpect(jsonPath("$.data[1].versionNo").value(2))
                        .andExpect(jsonPath("$.meta.nextCursor").value("2"))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();

        // 두 번 불러도 같은 결과, 판 증가 없음
        String page1Again =
                mvc.perform(
                                get(
                                                "/api/v1/purchase-request-lines/{id}/comparisons",
                                                QuoteFixtures.LINE)
                                        .param("limit", "2"))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        assertThat(page1Again).isEqualTo(page1);
        assertThat(
                        jdbc.sql(
                                        "SELECT count(*) FROM venfit.quote_comparison WHERE purchase_request_line_id = ? AND kind = 'COMPARISON'")
                                .param(QuoteFixtures.LINE)
                                .query(Integer.class)
                                .single())
                .isEqualTo(3);

        mvc.perform(
                        get("/api/v1/purchase-request-lines/{id}/comparisons", QuoteFixtures.LINE)
                                .param("limit", "2")
                                .param("cursor", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(
                        jsonPath("$.data[0].quoteComparisonId")
                                .value(c1.quoteComparisonId().toString()))
                .andExpect(jsonPath("$.data[0].versionNo").value(1))
                .andExpect(jsonPath("$.meta.nextCursor").doesNotExist());

        // latest=true -> 최신 1건, nextCursor=null
        mvc.perform(
                        get("/api/v1/purchase-request-lines/{id}/comparisons", QuoteFixtures.LINE)
                                .param("latest", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(
                        jsonPath("$.data[0].quoteComparisonId")
                                .value(c4.quoteComparisonId().toString()))
                .andExpect(jsonPath("$.meta.nextCursor").doesNotExist());

        // 없는 커서·다른 kind의 커서 -> 빈 목록
        mvc.perform(
                        get("/api/v1/purchase-request-lines/{id}/comparisons", QuoteFixtures.LINE)
                                .param("cursor", "999"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty())
                .andExpect(jsonPath("$.meta.nextCursor").doesNotExist());
        mvc.perform(
                        get("/api/v1/purchase-request-lines/{id}/comparisons", QuoteFixtures.LINE)
                                .param("cursor", "3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());

        // 잘못된 커서·limit -> 400 INVALID_QUERY
        mvc.perform(
                        get("/api/v1/purchase-request-lines/{id}/comparisons", QuoteFixtures.LINE)
                                .param("cursor", "abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_QUERY"));
        mvc.perform(
                        get("/api/v1/purchase-request-lines/{id}/comparisons", QuoteFixtures.LINE)
                                .param("limit", "101"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_QUERY"));

        // 없는 품목행·다른 담당자 -> 404, 요청자 -> 403
        mvc.perform(get("/api/v1/purchase-request-lines/{id}/comparisons", UUID.randomUUID()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
        TempCommon.user = new CurrentUser("P99999", Set.of(Role.BUYER));
        mvc.perform(get("/api/v1/purchase-request-lines/{id}/comparisons", QuoteFixtures.LINE))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
        TempCommon.user = new CurrentUser("M20101", Set.of(Role.REQUESTER));
        mvc.perform(get("/api/v1/purchase-request-lines/{id}/comparisons", QuoteFixtures.LINE))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
    }

    @Test
    void multiVendorLinkedRepliesHoldByEachVendorDeadlineAndResolveOwnQuote() throws Exception {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        var setup = QuoteFixtures.insertRfqAndThreeVendors(jdbc, now.plusDays(3));
        // v14는 기한 안, v16은 기한 지남, v01은 기한 안
        jdbc.sql("UPDATE venfit.rfq_vendor SET reply_deadline = ? WHERE rfq_vendor_id = ?")
                .params(now.plusHours(5), setup.v14())
                .update();
        jdbc.sql("UPDATE venfit.rfq_vendor SET reply_deadline = ? WHERE rfq_vendor_id = ?")
                .params(now.minusHours(1), setup.v16())
                .update();

        extractFromResource(setup.v14(), "reply_V14.json", now.minusHours(3), false);
        extractFromResource(setup.v16(), "reply_V16.json", now.minusHours(3), false);

        // 아직 분류하지 않은 회신 하나를 v14·v16에 함께 연결(mail_message.rfq_vendor_id는 NULL)
        UUID unread =
                QuoteFixtures.insertReply(
                        jdbc,
                        null,
                        "<linked-unread@test>",
                        "sales@shared.example",
                        "RE: 추가 회신",
                        "미분류 본문",
                        null,
                        now,
                        false,
                        null);
        jdbc.sql(
                        "INSERT INTO venfit.mail_message_link (tenant_id, mail_message_id, rfq_vendor_id, linked_by) VALUES (?, ?, ?, 'P20101'), (?, ?, ?, 'P20101')")
                .params(
                        QuoteFixtures.TENANT,
                        unread,
                        setup.v14(),
                        QuoteFixtures.TENANT,
                        unread,
                        setup.v16())
                .update();

        // v01에는 견적 없는 회신(OTHER)을 mail_message_link로만 연결
        UUID noQuote =
                QuoteFixtures.insertReply(
                        jdbc,
                        null,
                        "<linked-other@test>",
                        "sales@hangyeol.example",
                        "RE: 안내",
                        "검토 중입니다.",
                        "OTHER",
                        now,
                        true,
                        null);
        jdbc.sql(
                        "INSERT INTO venfit.mail_message_link (tenant_id, mail_message_id, rfq_vendor_id, linked_by) VALUES (?, ?, ?, 'P20101')")
                .params(QuoteFixtures.TENANT, noQuote, setup.v01())
                .update();

        var rows =
                comparisons
                        .compareForBuyer(
                                QuoteFixtures.LINE,
                                new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null))
                        .rows();
        // v14는 기한 안 미분류 회신 때문에 HOLD, v16은 기한 후 회신이라 영향 없이 INCLUDED, v01은 기한 안 OTHER 회신이라 HOLD(견적 없는
        // 회신)
        assertThat(rows)
                .extracting(r -> r.rfqVendorId(), r -> r.inclusion(), r -> r.inclusionReason())
                .contains(
                        org.assertj.core.groups.Tuple.tuple(setup.v14(), "HOLD", "새 회신 확인 대기"),
                        org.assertj.core.groups.Tuple.tuple(setup.v16(), "INCLUDED", null),
                        org.assertj.core.groups.Tuple.tuple(setup.v01(), "HOLD", "견적 없는 회신"));
    }

    private UUID extractFromResource(
            UUID rfqVendorId, String resource, OffsetDateTime receivedAt, boolean isLate)
            throws Exception {
        UUID mailId =
                QuoteFixtures.insertReplyFromResource(
                        jdbc, json, rfqVendorId, resource, "QUOTE", receivedAt, isLate);
        UUID quoteId = quotes.open(mailId);
        quotes.extract(quoteId, new Quotes.ExtractRequest(null, mailId), QuoteFixtures.LINE);
        return quoteId;
    }
}
