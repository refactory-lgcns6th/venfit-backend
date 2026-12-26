package com.venfit.backend.quote;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.temp.TempCommon;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** U-064 */
@IntegrationTest
@Import(TestQuoteSupport.class)
class LateDecisionTests {

    private static final OffsetDateTime DEADLINE = OffsetDateTime.now(ZoneOffset.UTC).minusHours(1);

    @Autowired Quotes quotes;
    @Autowired QuoteComparisons comparisons;
    @Autowired JdbcClient jdbc;
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;

    UUID vendor;
    UUID other;

    @BeforeEach
    void setUp() {
        TestQuoteSupport.reset();
        login("P20101", Role.BUYER);
        var setup = QuoteFixtures.insertRfqAndThreeVendors(jdbc, DEADLINE);
        vendor = setup.v14();
        other = setup.v01();
    }

    @AfterEach
    void restore() {
        login("P20101", Role.BUYER);
    }

    @Test
    void anAcceptedQuoteIsJudgedLikeOneInTimeAndCanBeTakenBack() {
        UUID first = extracted(vendor, DEADLINE.minusHours(1), "196,000");
        UUID late = extracted(vendor, DEADLINE.plusMinutes(10), "180,000");
        assertThat(latest(vendor)).isEqualTo(first);
        int tasks = tasks();

        String key = key();
        var accepted = decide(late, key, "ACCEPTED", "늦었지만 유리함");
        assertThat(accepted.status()).isEqualTo(200);
        assertThat(accepted.data().path("lateDecision").asString()).isEqualTo("ACCEPTED");
        assertThat(accepted.data().path("lateDecidedBy").asString()).isEqualTo("P20101");
        assertThat(latest(vendor)).isEqualTo(late);
        assertThat(state(first)).isEqualTo("SUPERSEDED/false");
        assertThat(state(late)).isEqualTo("VALID/true");
        assertThat(vendorStatus()).isEqualTo("QUOTED");
        assertThat(compared().finalAmount()).isEqualTo("180000.00");
        assertThat(decide(late, key, "ACCEPTED", "늦었지만 유리함").data()).isEqualTo(accepted.data());
        assertThat(decide(late, key(), "ACCEPTED", "다시").data()).isEqualTo(accepted.data());
        assertThat(decide(late, key, "DECLINED", "늦었지만 유리함").code())
                .isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(tasks()).isEqualTo(tasks + 1);
        assertThat(records(late)).isEqualTo(1);

        assertThat(decide(late, key(), "DECLINED", "취소").status()).isEqualTo(200);
        assertThat(latest(vendor)).isEqualTo(first);
        assertThat(state(first)).isEqualTo("VALID/true");
        assertThat(state(late)).isEqualTo("VALID/false");
        assertThat(vendorStatus()).isEqualTo("QUOTED");
        assertThat(compared().quoteId()).isEqualTo(first);
        assertThat(tasks()).isEqualTo(tasks + 2);
        assertThat(records(late)).isEqualTo(2);
        // 처음 요청을 다시 보내도 뒤에 바꾼 결정을 되돌리지 않는다.
        assertThat(decide(late, key, "ACCEPTED", "늦었지만 유리함").data()).isEqualTo(accepted.data());
        assertThat(latest(vendor)).isEqualTo(first);
        assertThat(decide(late, key(), "ACCEPTED", "다시 반영").status()).isEqualTo(200);
        assertThat(latest(vendor)).isEqualTo(late);
    }

    @Test
    void decliningKeepsTheQuoteOut() {
        UUID first = extracted(vendor, DEADLINE.minusHours(1), "196,000");
        UUID late = extracted(vendor, DEADLINE.plusMinutes(10), "180,000");
        int tasks = tasks();
        assertThat(decide(late, key(), "DECLINED", "늦음").data().path("lateDecision").asString())
                .isEqualTo("DECLINED");
        assertThat(latest(vendor)).isEqualTo(first);
        assertThat(compared().quoteId()).isEqualTo(first);
        assertThat(vendorStatus()).isEqualTo("QUOTED");
        assertThat(tasks()).isEqualTo(tasks);
    }

    @Test
    void takingBackTheOnlyQuoteLeavesTheVendorWithoutOne() {
        UUID late = extracted(vendor, DEADLINE.plusMinutes(10), "180,000");
        decide(late, key(), "ACCEPTED", "반영");
        assertThat(count("rfq_vendor WHERE latest_quote_id = first_valid_quote_id")).isEqualTo(1);
        decide(late, key(), "DECLINED", "취소");
        assertThat(
                        count(
                                "rfq_vendor WHERE latest_quote_id IS NOT NULL OR first_valid_quote_id IS NOT NULL"))
                .isZero();
        assertThat(vendorStatus()).isEqualTo("REPLIED_NO_QUOTE");
    }

    /** 지연 견적 두 건을 차례로 반영한 뒤 어느 쪽부터 취소해도 남은 견적 중 가장 늦게 받은 것이 최신이다. */
    @Test
    void takingBackSeveralQuotesInAnyOrderReturnsToTheRemainingOne() {
        UUID first = extracted(vendor, DEADLINE.minusHours(1), "196,000");
        UUID second = extracted(vendor, DEADLINE.plusMinutes(10), "180,000");
        UUID third = extracted(vendor, DEADLINE.plusMinutes(20), "170,000");
        for (var order : List.of(List.of(second, third), List.of(third, second))) {
            decide(second, key(), "ACCEPTED", "반영");
            decide(third, key(), "ACCEPTED", "반영");
            assertThat(latest(vendor)).isEqualTo(third);
            decide(order.get(0), key(), "DECLINED", "취소");
            assertThat(latest(vendor)).isEqualTo(order.get(1));
            decide(order.get(1), key(), "DECLINED", "취소");
            assertThat(latest(vendor)).isEqualTo(first);
        }
    }

    /** 다른 견적이 최신일 때 반영을 취소하면 앞서 밀려난 견적은 살아나지 않는다. */
    @Test
    void takingBackAQuoteThatIsNotTheLatestRestoresNothing() {
        UUID first = extracted(vendor, DEADLINE.minusHours(1), "196,000");
        UUID late = extracted(vendor, DEADLINE.plusMinutes(10), "180,000");
        UUID later = extracted(vendor, DEADLINE.plusMinutes(20), "170,000");
        decide(late, key(), "ACCEPTED", "반영");
        decide(later, key(), "ACCEPTED", "반영");
        decide(late, key(), "DECLINED", "취소");
        assertThat(state(first)).isEqualTo("SUPERSEDED/false");
        assertThat(state(later)).isEqualTo("VALID/true");
        assertThat(latest(vendor)).isEqualTo(later);
    }

    /** 담당자가 최신을 확정한 뒤에는 그 앞에 밀려난 견적이 나중에도 살아나지 않는다. */
    @Test
    void aConfirmedLatestQuoteIsKeptWhenLateQuotesAreTakenBack() {
        UUID first = extracted(vendor, DEADLINE.minusHours(1), "196,000");
        UUID same = extracted(vendor, DEADLINE.minusHours(1), "190,000");
        assertThat(state(same)).isEqualTo("VERSION_CONFIRM_WAIT/false");
        UUID late = extracted(vendor, DEADLINE.plusMinutes(10), "180,000");
        UUID later = extracted(vendor, DEADLINE.plusMinutes(20), "170,000");
        decide(late, key(), "ACCEPTED", "반영");
        quotes.confirmLatestQuote(vendor, new Quotes.ConfirmLatestQuoteRequest(same, "확정"));
        decide(later, key(), "ACCEPTED", "반영");
        decide(late, key(), "DECLINED", "취소");
        decide(later, key(), "DECLINED", "취소");
        assertThat(latest(vendor)).isEqualTo(same);
        assertThat(state(first)).isEqualTo("SUPERSEDED/false");
    }

    /** 담당자가 확정한 지연 견적까지 모두 취소하면 기한 안에 받은 견적으로 돌아간다. */
    @Test
    void takingBackTheConfirmedQuoteTooReturnsToTheOneInTime() {
        UUID first = extracted(vendor, DEADLINE.minusHours(1), "196,000");
        UUID late = extracted(vendor, DEADLINE.plusMinutes(10), "180,000");
        UUID later = extracted(vendor, DEADLINE.plusMinutes(20), "170,000");
        UUID mail =
                QuoteFixtures.insertReply(
                        jdbc,
                        vendor,
                        "<" + UUID.randomUUID() + "@test>",
                        "sales@v14.example",
                        "RE",
                        "품목: 글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm)\n수량: 2 EA\n합계: 160,000원",
                        "QUOTE",
                        DEADLINE.plusMinutes(30),
                        false,
                        null);
        UUID incomplete = quotes.open(mail);
        quotes.extract(incomplete, new Quotes.ExtractRequest(null, mail), QuoteFixtures.LINE);
        var all = List.of(late, later, incomplete);
        all.forEach(id -> decide(id, key(), "ACCEPTED", "반영"));
        quotes.confirmLatestQuote(vendor, new Quotes.ConfirmLatestQuoteRequest(later, "확정"));
        all.forEach(id -> decide(id, key(), "DECLINED", "취소"));
        assertThat(latest(vendor)).isEqualTo(first);
        assertThat(vendorStatus()).isEqualTo("QUOTED");
    }

    /** 읽지 못한 회신이 뒤에 와도 담당자가 앞 견적을 확정하면 그 견적으로 비교한다. */
    @ParameterizedTest
    @ValueSource(
            strings = {"status = 'EXTRACT_FAILED'", "created_at = now() - interval '61 minutes'"})
    void anUnreadableReplyDoesNotBlockTheConfirmedQuote(String unread) {
        UUID first = extracted(vendor, DEADLINE.minusHours(2), "196,000");
        UUID unreadable = quotes.open(mail(vendor, DEADLINE.minusHours(1), "150,000"));
        jdbc.sql("UPDATE venfit.quote SET " + unread + " WHERE quote_id = ?")
                .param(unreadable)
                .update();
        assertThat(compared().quoteId()).isNotEqualTo(first);
        quotes.confirmLatestQuote(vendor, new Quotes.ConfirmLatestQuoteRequest(first, "원문 확인"));
        assertThat(state(unreadable)).isEqualTo("SUPERSEDED/false");
        assertThat(compared().quoteId()).isEqualTo(first);
        assertThat(vendorStatus()).isEqualTo("QUOTED");
    }

    /** 처음 유효했던 견적의 반영을 취소하면, 남은 견적 중 가장 먼저 받은 것이 처음 유효 견적이다. */
    @Test
    void theFirstValidQuoteIsTheEarliestRemainingOne() {
        UUID late = extracted(vendor, DEADLINE.plusMinutes(10), "180,000");
        decide(late, key(), "ACCEPTED", "반영");
        UUID second = extracted(vendor, DEADLINE.plusMinutes(20), "175,000");
        UUID third = extracted(vendor, DEADLINE.plusMinutes(30), "170,000");
        decide(second, key(), "ACCEPTED", "반영");
        decide(third, key(), "ACCEPTED", "반영");
        assertThat(count("rfq_vendor WHERE first_valid_quote_id = '" + late + "'")).isEqualTo(1);
        decide(late, key(), "DECLINED", "취소");
        assertThat(
                        count(
                                "rfq_vendor WHERE first_valid_quote_id = '"
                                        + second
                                        + "' AND latest_quote_id = '"
                                        + third
                                        + "'"))
                .isEqualTo(1);
    }

    /** 추출 전에 정한 결정과 그 뒤의 기한 연장은 추출할 때 덮이지 않는다. */
    @Test
    void theDecisionBeforeExtractionIsKept() {
        UUID first = extracted(vendor, DEADLINE.minusHours(1), "196,000");
        UUID mail = mail(vendor, DEADLINE.plusMinutes(10), "180,000");
        UUID late = quotes.open(mail);
        assertThat(decide(late, key(), "ACCEPTED", "반영").status()).isEqualTo(200);
        assertThat(latest(vendor)).isEqualTo(first);
        assertThat(vendorStatus()).isEqualTo("QUOTE_REVIEW");
        quotes.extract(late, new Quotes.ExtractRequest(null, mail), QuoteFixtures.LINE);
        assertThat(latest(vendor)).isEqualTo(late);
        assertThat(vendorStatus()).isEqualTo("QUOTED");

        UUID pendingMail = mail(other, DEADLINE.plusMinutes(10), "150,000");
        UUID pending = quotes.open(pendingMail);
        jdbc.sql("UPDATE venfit.rfq_vendor SET reply_deadline = now() + interval '5 days'")
                .update();
        quotes.extract(pending, new Quotes.ExtractRequest(null, pendingMail), QuoteFixtures.LINE);
        assertThat(
                        count(
                                "quote WHERE quote_id = '"
                                        + pending
                                        + "' AND late_decision = 'PENDING' AND NOT is_latest"))
                .isEqualTo(1);
    }

    @Test
    void refusesWrongRequests() {
        UUID first = extracted(vendor, DEADLINE.minusHours(1), "196,000");
        UUID late = extracted(vendor, DEADLINE.plusMinutes(10), "180,000");
        assertThat(decide(first, key(), "ACCEPTED", "반영").code()).isEqualTo("NOT_LATE");
        assertThat(decide(late, key(), "ACCEPTED", " ").code()).isEqualTo("REASON_REQUIRED");
        assertThat(decide(late, key(), "PENDING", "반영").code()).isEqualTo("VALIDATION_FAILED");
        assertThat(decide(late, "not-hex", "ACCEPTED", "반영").code()).isEqualTo("VALIDATION_FAILED");
        assertThat(decide(UUID.randomUUID(), key(), "ACCEPTED", "반영").status()).isEqualTo(404);
        login("P99999", Role.BUYER);
        assertThat(decide(late, key(), "ACCEPTED", "반영").status()).isEqualTo(404);
        login("P20101", Role.ADMIN);
        assertThat(decide(late, key(), "ACCEPTED", "반영").code()).isEqualTo("FORBIDDEN");
        login("P20101", Role.BUYER);
        jdbc.sql(
                        """
                        INSERT INTO venfit.quote_comparison (tenant_id, purchase_request_line_id, version_no, kind, basis_qty, basis_uom, assumed_order_date, calendar_key, status,
                            selected_rfq_vendor_id, selected_quote_id, selection_reason, selected_by, selected_at)
                        VALUES (?, ?, 99, 'FINAL_REVIEW', 2, 'EA', '2027-01-01', 'KR_DEFAULT:v1', 'CONFIRMED', ?, ?, '선정', 'P20101', now())\
                        """)
                .params(QuoteFixtures.TENANT, QuoteFixtures.LINE, vendor, first)
                .update();
        assertThat(decide(late, key(), "ACCEPTED", "반영").code()).isEqualTo("ALREADY_SELECTED");
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET closed_at = now() WHERE purchase_request_line_id = ?")
                .param(QuoteFixtures.LINE)
                .update();
        assertThat(decide(late, key(), "ACCEPTED", "반영").code()).isEqualTo("LINE_CLOSED");
        assertThat(latest(vendor)).isEqualTo(first);
        assertThat(records(late)).isZero();
    }

    @Test
    void simultaneousDecisionsAreMadeOnce() {
        UUID late = extracted(vendor, DEADLINE.plusMinutes(10), "180,000");
        var replies =
                Stream.of(key(), key())
                        .map(k ->
                                CompletableFuture.supplyAsync(
                                        () -> decide(late, k, "ACCEPTED", "반영")))
                        .toList()
                        .stream()
                        .map(CompletableFuture::join)
                        .toList();
        assertThat(replies).allMatch(r -> r.status() == 200);
        assertThat(records(late)).isEqualTo(1);
        assertThat(latest(vendor)).isEqualTo(late);
    }

    private record Reply(int status, JsonNode body) {

        JsonNode data() {
            return body.path("data");
        }

        String code() {
            return body.path("error").path("code").asString();
        }
    }

    private Reply decide(UUID quoteId, String key, String decision, String reason) {
        try {
            var response =
                    mvc.perform(
                                    post("/api/v1/quotes/{id}/late-decision", quoteId)
                                            .header("Idempotency-Key", key)
                                            .contentType("application/json")
                                            .content(
                                                    json.writeValueAsString(
                                                            Map.of(
                                                                    "decision",
                                                                    decision,
                                                                    "reason",
                                                                    reason))))
                            .andReturn()
                            .getResponse();
            return new Reply(
                    response.getStatus(),
                    json.readTree(response.getContentAsString(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private UUID mail(UUID rfqVendorId, OffsetDateTime receivedAt, String amount) {
        return QuoteFixtures.insertReply(
                jdbc,
                rfqVendorId,
                "<" + UUID.randomUUID() + "@test>",
                "sales@v14.example",
                "RE",
                """
                견적번호: Q-1
                품목: 글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm)
                수량: 2 EA
                합계: %s원
                납기: 발주 후 9일 이내 입고 (달력일 기준)
                """
                        .formatted(amount),
                "QUOTE",
                receivedAt,
                false,
                null);
    }

    private UUID extracted(UUID rfqVendorId, OffsetDateTime receivedAt, String amount) {
        UUID mail = mail(rfqVendorId, receivedAt, amount);
        UUID quote = quotes.open(mail);
        quotes.extract(quote, new Quotes.ExtractRequest(null, mail), QuoteFixtures.LINE);
        return quote;
    }

    private QuoteComparisons.ComparisonRowResponse compared() {
        return comparisons
                .compareForBuyer(
                        QuoteFixtures.LINE,
                        new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null))
                .rows()
                .stream()
                .filter(r -> r.rfqVendorId().equals(vendor))
                .findFirst()
                .orElseThrow();
    }

    private UUID latest(UUID rfqVendorId) {
        return jdbc.sql("SELECT latest_quote_id FROM venfit.rfq_vendor WHERE rfq_vendor_id = ?")
                .param(rfqVendorId)
                .query(UUID.class)
                .single();
    }

    private String state(UUID quoteId) {
        return jdbc.sql("SELECT status || '/' || is_latest FROM venfit.quote WHERE quote_id = ?")
                .param(quoteId)
                .query(String.class)
                .single();
    }

    private String vendorStatus() {
        return jdbc.sql("SELECT status FROM venfit.rfq_vendor WHERE rfq_vendor_id = ?")
                .param(vendor)
                .query(String.class)
                .single();
    }

    private int tasks() {
        return count("task_run WHERE task = 'QUOTE_COMPARE'");
    }

    private int records(UUID quoteId) {
        return count(
                "work_record WHERE target_id = '"
                        + quoteId
                        + "' AND detail ->> 'action' = 'LATE_DECIDED'");
    }

    private int count(String from) {
        return jdbc.sql("SELECT count(*) FROM venfit." + from).query(Integer.class).single();
    }

    private static String key() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private static void login(String empNo, Role... roles) {
        TempCommon.user = new CurrentUser(empNo, Set.of(roles));
    }
}
