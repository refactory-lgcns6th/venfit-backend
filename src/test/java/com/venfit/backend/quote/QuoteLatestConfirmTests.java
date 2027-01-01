package com.venfit.backend.quote;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.temp.TempCommon;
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
class QuoteLatestConfirmTests {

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
    void u128ConfirmsVersionConfirmWaitSupersedesOthersRecordsWorkAndIsIdempotent()
            throws Exception {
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
                QuoteFixtures.insertReply(
                        jdbc,
                        setup.v14(),
                        "<v14-same@test>",
                        "sales@v14.example",
                        "RE: v2",
                        """
                        견적번호: V14-Q2
                        품목: 글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm)
                        수량: 2 EA
                        합계: 190,000원
                        납기: 발주 후 9일 이내 입고 (달력일 기준)
                        """,
                        "REVISED_QUOTE",
                        t1,
                        false,
                        null);
        UUID q2 = quotes.open(m2);
        quotes.extract(q2, new Quotes.ExtractRequest(null, m2), QuoteFixtures.LINE);
        assertThat(quoteStatus(q2)).isEqualTo("VERSION_CONFIRM_WAIT");
        assertThat(QuoteFixtures.validationAlerts(jdbc, q2)).containsExactly("HUMAN_REVIEW");

        int tasksBefore = compareTaskCount();

        mvc.perform(
                        put("/api/v1/rfq-vendors/{id}/latest-quote", setup.v14())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"quoteId\":\""
                                                + q2
                                                + "\",\"reason\":\"전화 확인 결과 190,000원 견적이 최신본\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rfqVendorId").value(setup.v14().toString()))
                .andExpect(jsonPath("$.data.latestQuoteId").value(q2.toString()))
                .andExpect(jsonPath("$.data.status").value("VALID"));

        assertThat(quoteStatus(q1)).isEqualTo("SUPERSEDED");
        assertThat(quoteIsLatest(q1)).isFalse();
        assertThat(quoteStatus(q2)).isEqualTo("VALID");
        assertThat(quoteIsLatest(q2)).isTrue();
        assertThat(QuoteFixtures.validationAlerts(jdbc, q1)).containsExactly("REPLY_STATUS");
        assertThat(QuoteFixtures.validationAlerts(jdbc, q2))
                .containsExactlyInAnyOrder("HUMAN_REVIEW", "REPLY_STATUS");

        var rv =
                jdbc.sql(
                                "SELECT status, latest_quote_id, first_valid_quote_id FROM venfit.rfq_vendor WHERE rfq_vendor_id = ?")
                        .param(setup.v14())
                        .query()
                        .singleRow();
        assertThat(rv.get("status")).isEqualTo("QUOTED");
        assertThat(rv.get("latest_quote_id")).isEqualTo(q2);
        assertThat(rv.get("first_valid_quote_id")).isEqualTo(q1);

        var works =
                jdbc.sql(
                                """
                                SELECT from_status, to_status, detail::text AS detail
                                FROM venfit.work_record
                                WHERE kind = 'STATUS_CHANGED' AND target_type = 'QUOTE' AND target_id = ?\
                                """)
                        .param(q2)
                        .query()
                        .listOfRows();
        assertThat(works).hasSize(1);
        assertThat(works.getFirst().get("from_status")).isEqualTo("VERSION_CONFIRM_WAIT");
        assertThat(works.getFirst().get("to_status")).isEqualTo("VALID");
        var detail = json.readTree(works.getFirst().get("detail").toString());
        assertThat(detail.path("prev_quote_id").asString()).isEqualTo(q1.toString());
        assertThat(detail.path("new_quote_id").asString()).isEqualTo(q2.toString());
        assertThat(detail.path("reason").asString()).isEqualTo("전화 확인 결과 190,000원 견적이 최신본");
        assertThat(compareTaskCount()).isEqualTo(tasksBefore + 1);

        // 같은 요청을 다시 부르면 같은 결과이고 기록과 작업이 늘지 않는다.
        mvc.perform(
                        put("/api/v1/rfq-vendors/{id}/latest-quote", setup.v14())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"quoteId\":\"" + q2 + "\",\"reason\":\"재호출\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.latestQuoteId").value(q2.toString()))
                .andExpect(jsonPath("$.data.status").value("VALID"));
        assertThat(
                        jdbc.sql(
                                        "SELECT count(*) FROM venfit.work_record WHERE kind = 'STATUS_CHANGED' AND target_id = ?")
                                .param(q2)
                                .query(Integer.class)
                                .single())
                .isEqualTo(1);
        assertThat(compareTaskCount()).isEqualTo(tasksBefore + 1);

        // 비교표에도 q2가 INCLUDED로 반영된다.
        var comp =
                comparisons.compareForBuyer(
                        QuoteFixtures.LINE,
                        new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null));
        var row =
                comp.rows().stream()
                        .filter(r -> r.rfqVendorId().equals(setup.v14()))
                        .findFirst()
                        .orElseThrow();
        assertThat(row.inclusion()).isEqualTo("INCLUDED");
        assertThat(row.quoteId()).isEqualTo(q2);
        assertThat(row.finalAmount()).isEqualTo("190000.00");
    }

    @Test
    void u128ResolvesLaterIncompleteBothWaysAndKeepsUnreadAndLatePendingIntact() throws Exception {
        OffsetDateTime t1 = OffsetDateTime.now(ZoneOffset.UTC).minusHours(4);
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));

        // v14: q1(VALID) + 뒤에 온 q2(INCOMPLETE) -> q2를 최신으로 확정하면 INCOMPLETE·QUOTE_REVIEW·비교 보류 유지
        UUID m14a =
                QuoteFixtures.insertReplyFromResource(
                        jdbc, json, setup.v14(), "reply_V14.json", "QUOTE", t1, false);
        UUID q14a = quotes.open(m14a);
        quotes.extract(q14a, new Quotes.ExtractRequest(null, m14a), QuoteFixtures.LINE);

        UUID m14b =
                QuoteFixtures.insertReplyFromResource(
                        jdbc,
                        json,
                        setup.v14(),
                        "reply_V16_no_amount.json",
                        "REVISED_QUOTE",
                        t1.plusHours(1),
                        false);
        UUID q14b = quotes.open(m14b);
        quotes.extract(q14b, new Quotes.ExtractRequest(null, m14b), QuoteFixtures.LINE);
        assertThat(quoteStatus(q14b)).isEqualTo("INCOMPLETE");

        mvc.perform(
                        put("/api/v1/rfq-vendors/{id}/latest-quote", setup.v14())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"quoteId\":\"" + q14b + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.latestQuoteId").value(q14b.toString()))
                .andExpect(jsonPath("$.data.status").value("INCOMPLETE"));

        assertThat(quoteStatus(q14a)).isEqualTo("SUPERSEDED");
        assertThat(quoteIsLatest(q14b)).isTrue();
        assertThat(vendorStatus(setup.v14())).isEqualTo("QUOTE_REVIEW");
        var comp1 =
                comparisons.compareForBuyer(
                        QuoteFixtures.LINE,
                        new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null));
        assertThat(
                        comp1.rows().stream()
                                .filter(r -> r.rfqVendorId().equals(setup.v14()))
                                .findFirst()
                                .orElseThrow()
                                .inclusion())
                .isEqualTo("REFERENCE_ONLY");

        // v16: q1(VALID) + q2(INCOMPLETE) + q3(REVIEWING, 미추출) + qLate(late_decision=PENDING)
        UUID m16a =
                QuoteFixtures.insertReplyFromResource(
                        jdbc, json, setup.v16(), "reply_V16.json", "QUOTE", t1, false);
        UUID q16a = quotes.open(m16a);
        quotes.extract(q16a, new Quotes.ExtractRequest(null, m16a), QuoteFixtures.LINE);

        UUID m16b =
                QuoteFixtures.insertReplyFromResource(
                        jdbc,
                        json,
                        setup.v16(),
                        "reply_V16_no_amount.json",
                        "REVISED_QUOTE",
                        t1.plusHours(1),
                        false);
        UUID q16b = quotes.open(m16b);
        quotes.extract(q16b, new Quotes.ExtractRequest(null, m16b), QuoteFixtures.LINE);

        UUID m16Unread =
                QuoteFixtures.insertReplyFromResource(
                        jdbc,
                        json,
                        setup.v16(),
                        "reply_V16.json",
                        "REVISED_QUOTE",
                        t1.plusHours(2),
                        false);
        UUID q16Unread = quotes.open(m16Unread);

        // 기한 지난 회신 하나 추가
        jdbc.sql("UPDATE venfit.rfq_vendor SET reply_deadline = ? WHERE rfq_vendor_id = ?")
                .params(t1.plusHours(2).plusMinutes(30), setup.v16())
                .update();
        UUID m16Late =
                QuoteFixtures.insertReplyFromResource(
                        jdbc,
                        json,
                        setup.v16(),
                        "reply_V16.json",
                        "REVISED_QUOTE",
                        t1.plusHours(3),
                        true);
        UUID q16Late = quotes.open(m16Late);
        quotes.extract(q16Late, new Quotes.ExtractRequest(null, m16Late), QuoteFixtures.LINE);

        // 미추출(REVIEWING)이나 기한 후(PENDING) 견적 선택 -> 422
        mvc.perform(
                        put("/api/v1/rfq-vendors/{id}/latest-quote", setup.v16())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"quoteId\":\"" + q16Unread + "\"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
        mvc.perform(
                        put("/api/v1/rfq-vendors/{id}/latest-quote", setup.v16())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"quoteId\":\"" + q16Late + "\"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));

        // q16a를 최신으로 확정: q16b는 SUPERSEDED, q16Unread(REVIEWING)와 q16Late(PENDING)는 그대로 두고 보류도 이어진다.
        mvc.perform(
                        put("/api/v1/rfq-vendors/{id}/latest-quote", setup.v16())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"quoteId\":\"" + q16a + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("VALID"));

        assertThat(quoteStatus(q16b)).isEqualTo("SUPERSEDED");
        assertThat(quoteStatus(q16Unread)).isEqualTo("REVIEWING");
        assertThat(quoteStatus(q16Late)).isEqualTo("VALID");
        assertThat(
                        jdbc.sql("SELECT late_decision FROM venfit.quote WHERE quote_id = ?")
                                .param(q16Late)
                                .query(String.class)
                                .single())
                .isEqualTo("PENDING");
        assertThat(vendorStatus(setup.v16())).isEqualTo("QUOTE_REVIEW");
        var comp2 =
                comparisons.compareForBuyer(
                        QuoteFixtures.LINE,
                        new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null));
        assertThat(
                        comp2.rows().stream()
                                .filter(r -> r.rfqVendorId().equals(setup.v16()))
                                .findFirst()
                                .orElseThrow()
                                .inclusion())
                .isEqualTo("HOLD");
    }

    @Test
    void u128ValidatesErrorsAuthClosedLineAlreadySelectedAndConcurrency() throws Exception {
        OffsetDateTime t1 = OffsetDateTime.now(ZoneOffset.UTC).minusHours(2);
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));

        // v01: 정상 단일 견적 -> 대상 업체가 아니므로 422
        UUID m01 =
                QuoteFixtures.insertReplyFromResource(
                        jdbc, json, setup.v01(), "reply_V01.json", "QUOTE", t1, false);
        UUID q01 = quotes.open(m01);
        quotes.extract(q01, new Quotes.ExtractRequest(null, m01), QuoteFixtures.LINE);
        mvc.perform(
                        put("/api/v1/rfq-vendors/{id}/latest-quote", setup.v01())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"quoteId\":\"" + q01 + "\"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));

        // v14: 같은 시각 두 견적으로 VERSION_CONFIRM_WAIT 생성
        UUID m14a =
                QuoteFixtures.insertReplyFromResource(
                        jdbc, json, setup.v14(), "reply_V14.json", "QUOTE", t1, false);
        UUID q14a = quotes.open(m14a);
        quotes.extract(q14a, new Quotes.ExtractRequest(null, m14a), QuoteFixtures.LINE);
        UUID m14b =
                QuoteFixtures.insertReplyFromResource(
                        jdbc, json, setup.v14(), "reply_V14.json", "REVISED_QUOTE", t1, false);
        UUID q14b = quotes.open(m14b);
        quotes.extract(q14b, new Quotes.ExtractRequest(null, m14b), QuoteFixtures.LINE);

        // 다른 업체 견적·없는 견적 -> 404, 본문 누락 -> 422
        mvc.perform(
                        put("/api/v1/rfq-vendors/{id}/latest-quote", setup.v14())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"quoteId\":\"" + q01 + "\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
        mvc.perform(
                        put("/api/v1/rfq-vendors/{id}/latest-quote", setup.v14())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"quoteId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
        mvc.perform(
                        put("/api/v1/rfq-vendors/{id}/latest-quote", setup.v14())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));

        // 권한 확인: 요청자 403, 다른 구매 담당자 404
        TempCommon.user = new CurrentUser("M20101", Set.of(Role.REQUESTER));
        mvc.perform(
                        put("/api/v1/rfq-vendors/{id}/latest-quote", setup.v14())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"quoteId\":\"" + q14b + "\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
        TempCommon.user = new CurrentUser("P99999", Set.of(Role.BUYER));
        mvc.perform(
                        put("/api/v1/rfq-vendors/{id}/latest-quote", setup.v14())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"quoteId\":\"" + q14b + "\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
        TempCommon.user = new CurrentUser("P20101", Set.of(Role.BUYER));

        // 동시 호출 4건 -> 모두 성공하고 업무 기록·비교 작업은 1건만 추가된다.
        int tasksBefore = compareTaskCount();
        var req = new Quotes.ConfirmLatestQuoteRequest(q14b, "동시 확정");
        List<Quotes.ConfirmLatestQuoteResponse> responses =
                IntStream.range(0, 4)
                        .mapToObj(i ->
                                CompletableFuture.supplyAsync(
                                        () -> quotes.confirmLatestQuote(setup.v14(), req)))
                        .toList()
                        .stream()
                        .map(CompletableFuture::join)
                        .toList();
        assertThat(responses)
                .allMatch(r -> r.latestQuoteId().equals(q14b) && "VALID".equals(r.status()));
        assertThat(
                        jdbc.sql(
                                        "SELECT count(*) FROM venfit.work_record WHERE kind = 'STATUS_CHANGED' AND target_id = ?")
                                .param(q14b)
                                .query(Integer.class)
                                .single())
                .isEqualTo(1);
        assertThat(compareTaskCount()).isEqualTo(tasksBefore + 1);

        // 선정 완료(CONFIRMED) 품목행 -> 409 ALREADY_SELECTED
        jdbc.sql(
                        """
                        INSERT INTO venfit.quote_comparison (
                            tenant_id, purchase_request_line_id, version_no, kind, basis_qty, basis_uom,
                            assumed_order_date, calendar_key, status,
                            selected_rfq_vendor_id, selected_quote_id, selection_reason, selected_by, selected_at
                        ) VALUES (?, ?, 99, 'FINAL_REVIEW', 2, 'EA', '2027-01-01', 'KR_DEFAULT:v1', 'CONFIRMED', ?, ?, '선정 완료', 'P20101', now())\
                        """)
                .params(QuoteFixtures.TENANT, QuoteFixtures.LINE, setup.v14(), q14b)
                .update();
        mvc.perform(
                        put("/api/v1/rfq-vendors/{id}/latest-quote", setup.v14())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"quoteId\":\"" + q14b + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ALREADY_SELECTED"));

        // 닫힌 품목행 -> 409 LINE_CLOSED
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET closed_at = now(), closed_reason = 'LINE_DELETED' WHERE purchase_request_line_id = ?")
                .param(QuoteFixtures.LINE)
                .update();
        mvc.perform(
                        put("/api/v1/rfq-vendors/{id}/latest-quote", setup.v14())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"quoteId\":\"" + q14b + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("LINE_CLOSED"));
    }

    private String quoteStatus(UUID quoteId) {
        return jdbc.sql("SELECT status FROM venfit.quote WHERE quote_id = ?")
                .param(quoteId)
                .query(String.class)
                .single();
    }

    private boolean quoteIsLatest(UUID quoteId) {
        return jdbc.sql("SELECT is_latest FROM venfit.quote WHERE quote_id = ?")
                .param(quoteId)
                .query(Boolean.class)
                .single();
    }

    private String vendorStatus(UUID rfqVendorId) {
        return jdbc.sql("SELECT status FROM venfit.rfq_vendor WHERE rfq_vendor_id = ?")
                .param(rfqVendorId)
                .query(String.class)
                .single();
    }

    private int compareTaskCount() {
        return jdbc.sql(
                        "SELECT count(*) FROM venfit.task_run WHERE task = 'QUOTE_COMPARE' AND purchase_request_line_id = ?")
                .param(QuoteFixtures.LINE)
                .query(Integer.class)
                .single();
    }
}
