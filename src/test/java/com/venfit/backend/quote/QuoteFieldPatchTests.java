package com.venfit.backend.quote;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
@Import(TestQuoteSupport.class)
class QuoteFieldPatchTests {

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
    void u127ConfirmsMissingAmountOnScannedQuoteUpdatesVendorPreservesSourceAndIsIdempotent()
            throws Exception {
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
        assertThat(quoteStatus(q)).isEqualTo("INCOMPLETE");

        String origSourceLocations =
                jdbc.sql("SELECT source_locations::text FROM venfit.quote WHERE quote_id = ?")
                        .param(q)
                        .query(String.class)
                        .single();
        int tasksBefore = compareTaskCount();

        String payload =
                json.writeValueAsString(
                        new Quotes.PatchFieldsRequest(
                                List.of(
                                        new Quotes.FieldPatch(
                                                "finalAmount",
                                                "BUYER_CONFIRMED",
                                                "205000",
                                                "스캔본 견적서 2쪽 하단 합계 확인"))));

        mvc.perform(
                        patch("/api/v1/quotes/{id}/fields", q)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.quoteId").value(q.toString()))
                .andExpect(jsonPath("$.data.status").value("VALID"))
                .andExpect(jsonPath("$.data.missingFields").isEmpty())
                .andExpect(
                        jsonPath("$.data.fieldStatus.finalAmount.status").value("BUYER_CONFIRMED"))
                .andExpect(jsonPath("$.data.fieldStatus.finalAmount.value").value("205000.00"))
                .andExpect(jsonPath("$.data.fieldStatus.finalAmount.by").value("P20101"))
                .andExpect(jsonPath("$.data.fieldStatus.finalAmount.at").exists());

        // 원문 위치는 고치지 않고, 업체 최신·최초 유효 견적과 상태가 갱신된다.
        assertThat(
                        jdbc.sql(
                                        "SELECT source_locations::text FROM venfit.quote WHERE quote_id = ?")
                                .param(q)
                                .query(String.class)
                                .single())
                .isEqualTo(origSourceLocations);
        var rv =
                jdbc.sql(
                                "SELECT status, latest_quote_id, first_valid_quote_id FROM venfit.rfq_vendor WHERE rfq_vendor_id = ?")
                        .param(setup.v16())
                        .query()
                        .singleRow();
        assertThat(rv.get("status")).isEqualTo("QUOTED");
        assertThat(rv.get("latest_quote_id")).isEqualTo(q);
        assertThat(rv.get("first_valid_quote_id")).isEqualTo(q);

        // 업무 기록에는 필드 이름과 상태만 남고 금액·근거 원문은 들어가지 않는다.
        var works =
                jdbc.sql(
                                "SELECT from_status, to_status, detail::text AS detail FROM venfit.work_record WHERE kind = 'STATUS_CHANGED' AND target_id = ?")
                        .param(q)
                        .query()
                        .listOfRows();
        assertThat(works).hasSize(1);
        assertThat(works.getFirst().get("from_status")).isEqualTo("INCOMPLETE");
        assertThat(works.getFirst().get("to_status")).isEqualTo("VALID");
        String detailText = works.getFirst().get("detail").toString();
        assertThat(detailText)
                .contains("finalAmount")
                .contains("BUYER_CONFIRMED")
                .doesNotContain("205000")
                .doesNotContain("스캔본");
        assertThat(compareTaskCount()).isEqualTo(tasksBefore + 1);

        // 같은 요청을 두 번 불러도 기록과 작업이 늘지 않는다.
        mvc.perform(
                        patch("/api/v1/quotes/{id}/fields", q)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("VALID"));
        assertThat(
                        jdbc.sql(
                                        "SELECT count(*) FROM venfit.work_record WHERE kind = 'STATUS_CHANGED' AND target_id = ?")
                                .param(q)
                                .query(Integer.class)
                                .single())
                .isEqualTo(1);
        assertThat(compareTaskCount()).isEqualTo(tasksBefore + 1);
        assertThat(QuoteFixtures.validationAlerts(jdbc, q))
                .containsExactlyInAnyOrder("HUMAN_REVIEW", "REPLY_STATUS");
        mvc.perform(
                        patch("/api/v1/quotes/{id}/fields", q)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(payload.replace("205000", "206000")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("VALID"));
        assertThat(QuoteFixtures.validationAlerts(jdbc, q))
                .containsExactlyInAnyOrder("HUMAN_REVIEW", "REPLY_STATUS", "REPLY_STATUS");
    }

    @Test
    void
            u127MismatchOnRequiredInvalidatesAndStalesReviewWhileOptionalKeepsValidAndPreviousPersists()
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
                        deadline.minusDays(1),
                        false);
        UUID q14 = quotes.open(m14);
        quotes.extract(q14, new Quotes.ExtractRequest(null, m14), QuoteFixtures.LINE);

        // 비교표와 최종 검토판 생성
        var comp =
                comparisons.compareForBuyer(
                        QuoteFixtures.LINE,
                        new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null));
        var review =
                finalReviews.createForBuyer(
                        QuoteFixtures.LINE,
                        "00000000000000000000000000000145",
                        new FinalReviews.FinalReviewRequest(comp.quoteComparisonId(), null));

        // 1) 필수 아닌 priceTerms 불일치 -> 열만 비우고 VALID 유지
        mvc.perform(
                        patch("/api/v1/quotes/{id}/fields", q14)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Quotes.PatchFieldsRequest(
                                                        List.of(
                                                                new Quotes.FieldPatch(
                                                                        "priceTerms",
                                                                        "MISMATCH",
                                                                        null,
                                                                        "메일과 PDF 가격조건 상이"))))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("VALID"))
                .andExpect(jsonPath("$.data.missingFields").isEmpty())
                .andExpect(jsonPath("$.data.fieldStatus.priceTerms.status").value("MISMATCH"))
                .andExpect(
                        jsonPath("$.data.fieldStatus.priceTerms.previous.status")
                                .value("VERIFIED"));
        assertThat(
                        jdbc.sql("SELECT price_terms FROM venfit.quote WHERE quote_id = ?")
                                .param(q14)
                                .query()
                                .singleRow()
                                .get("price_terms"))
                .isNull();
        assertThat(vendorStatus(setup.v14())).isEqualTo("QUOTED");

        // 2) 필수인 finalAmount 불일치 -> INCOMPLETE, is_latest·latest_quote_id·first_valid_quote_id 유지,
        // 업체 QUOTE_REVIEW
        mvc.perform(
                        patch("/api/v1/quotes/{id}/fields", q14)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Quotes.PatchFieldsRequest(
                                                        List.of(
                                                                new Quotes.FieldPatch(
                                                                        "finalAmount",
                                                                        "MISMATCH",
                                                                        null,
                                                                        "PDF 합계 불일치 확인"))))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("INCOMPLETE"))
                .andExpect(jsonPath("$.data.missingFields[0]").value("finalAmount"))
                .andExpect(
                        jsonPath("$.data.fieldStatus.finalAmount.previous.status")
                                .value("VERIFIED"));

        assertThat(
                        jdbc.sql("SELECT is_latest FROM venfit.quote WHERE quote_id = ?")
                                .param(q14)
                                .query(Boolean.class)
                                .single())
                .isTrue();
        var rv =
                jdbc.sql(
                                "SELECT status, latest_quote_id, first_valid_quote_id FROM venfit.rfq_vendor WHERE rfq_vendor_id = ?")
                        .param(setup.v14())
                        .query()
                        .singleRow();
        assertThat(rv.get("status")).isEqualTo("QUOTE_REVIEW");
        assertThat(rv.get("latest_quote_id")).isEqualTo(q14);
        assertThat(rv.get("first_valid_quote_id")).isEqualTo(q14);

        // U-070 상세 조회의 mismatches에 반영되고, 이미 만든 비교표·검토판은 고치지 않는다.
        mvc.perform(get("/api/v1/quotes/{id}", q14))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("INCOMPLETE"))
                .andExpect(jsonPath("$.data.finalAmount").doesNotExist())
                .andExpect(jsonPath("$.data.mismatches[?(@.name=='finalAmount')]").exists());
        assertThat(
                        jdbc.sql(
                                        "SELECT status FROM venfit.quote_comparison WHERE quote_comparison_id = ?")
                                .param(review.quoteComparisonId())
                                .query(String.class)
                                .single())
                .isEqualTo("READY");

        // 이전 비교표로 U-090 호출·이전 검토판으로 U-096 선정 호출 모두 409 REVIEW_VERSION_STALE
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/final-reviews",
                                        QuoteFixtures.LINE)
                                .header("Idempotency-Key", "00000000000000000000000000000144")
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
                                                        "selectionReason", "선정 테스트",
                                                        "draftId", UUID.randomUUID(),
                                                        "versionNo", 1,
                                                        "approvedPayloadHash", "a".repeat(64)))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("REVIEW_VERSION_STALE"));

        // 새 비교표에서는 유효 견적(INCLUDED)에서 빠진다.
        var comp2 =
                comparisons.compareForBuyer(
                        QuoteFixtures.LINE,
                        new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null));
        assertThat(
                        comp2.rows().stream()
                                .filter(r -> r.rfqVendorId().equals(setup.v14()))
                                .findFirst()
                                .orElseThrow()
                                .inclusion())
                .isEqualTo("REFERENCE_ONLY");

        // 3) 같은 필드를 여러 번 고쳐도 previous는 처음 추출한 VERIFIED 그대로 유지되고, 다시 채우면 VALID·QUOTED로 돌아온다.
        mvc.perform(
                        patch("/api/v1/quotes/{id}/fields", q14)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Quotes.PatchFieldsRequest(
                                                        List.of(
                                                                new Quotes.FieldPatch(
                                                                        "finalAmount",
                                                                        "BUYER_CONFIRMED",
                                                                        195000,
                                                                        "재발송 PDF 합계 확인"))))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("VALID"))
                .andExpect(
                        jsonPath("$.data.fieldStatus.finalAmount.status").value("BUYER_CONFIRMED"))
                .andExpect(jsonPath("$.data.fieldStatus.finalAmount.value").value("195000.00"))
                .andExpect(
                        jsonPath("$.data.fieldStatus.finalAmount.previous.status")
                                .value("VERIFIED"));

        mvc.perform(
                        patch("/api/v1/quotes/{id}/fields", q14)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Quotes.PatchFieldsRequest(
                                                        List.of(
                                                                new Quotes.FieldPatch(
                                                                        "finalAmount",
                                                                        "BUYER_CONFIRMED",
                                                                        194000,
                                                                        "최종 수정본 확인"))))))
                .andExpect(status().isOk())
                .andExpect(
                        jsonPath("$.data.fieldStatus.finalAmount.previous.status")
                                .value("VERIFIED"));

        assertThat(vendorStatus(setup.v14())).isEqualTo("QUOTED");
        mvc.perform(get("/api/v1/quotes/{id}", q14))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.mismatches[?(@.name=='finalAmount')]").doesNotExist());
    }

    @Test
    void u127HandlesDeliverySettlementItemMatchAndLatestRulesForOlderSameTimeAndLateQuotes()
            throws Exception {
        OffsetDateTime t1 = OffsetDateTime.now(ZoneOffset.UTC).minusHours(3);
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));

        // 1) 메일 날짜 vs PDF 일수 불일치 -> deliveryDate BUYER_CONFIRMED로 보완 시 deliverySettled 통과하여 VALID
        String itemPrefix =
                "견적번호: D-1\n품목: 글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm)\n수량: 2 EA\n합계: 196,000원\n";
        UUID mailDel =
                QuoteFixtures.insertReply(
                        jdbc,
                        setup.v14(),
                        "<del-mis@test>",
                        "sales@v14.example",
                        "RE",
                        itemPrefix + "납기: 2027-01-12 입고\n",
                        "QUOTE",
                        t1,
                        false,
                        null);
        UUID qDel = quotes.open(mailDel);
        quotes.extract(
                qDel,
                new Quotes.ExtractRequest(itemPrefix + "납기: 발주 후 20일 이내 입고 (달력일 기준)\n", mailDel),
                QuoteFixtures.LINE);
        assertThat(quoteStatus(qDel)).isEqualTo("INCOMPLETE");

        mvc.perform(
                        patch("/api/v1/quotes/{id}/fields", qDel)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Quotes.PatchFieldsRequest(
                                                        List.of(
                                                                new Quotes.FieldPatch(
                                                                        "deliveryDate",
                                                                        "BUYER_CONFIRMED",
                                                                        "2027-01-12",
                                                                        "유선 확인으로 확정 납품일 확정"))))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("VALID"))
                .andExpect(jsonPath("$.data.missingFields").isEmpty());

        // 2) 품목 불일치(itemMatch) 보완 + 납기 일수만 넣으면 leadTimeBasis 누락 -> 기준까지 보완 시 VALID
        UUID mailItem =
                QuoteFixtures.insertReply(
                        jdbc,
                        setup.v01(),
                        "<item-mis@test>",
                        "sales@hangyeol.example",
                        "RE",
                        "견적번호: I-1\n품목: 별칭 세라믹 부품\n수량: 2 EA\n합계: 200,000원\n",
                        "QUOTE",
                        t1,
                        false,
                        null);
        UUID qItem = quotes.open(mailItem);
        quotes.extract(qItem, new Quotes.ExtractRequest(null, mailItem), QuoteFixtures.LINE);
        assertThat(quoteStatus(qItem)).isEqualTo("INCOMPLETE");

        mvc.perform(
                        patch("/api/v1/quotes/{id}/fields", qItem)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Quotes.PatchFieldsRequest(
                                                        List.of(
                                                                new Quotes.FieldPatch(
                                                                        "itemMatch",
                                                                        "BUYER_CONFIRMED",
                                                                        true,
                                                                        "도면 번호 일치 확인"),
                                                                new Quotes.FieldPatch(
                                                                        "leadTimeDays",
                                                                        "BUYER_CONFIRMED",
                                                                        7,
                                                                        "전화 확인"))))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("INCOMPLETE"))
                .andExpect(jsonPath("$.data.missingFields[0]").value("leadTimeBasis"));

        mvc.perform(
                        patch("/api/v1/quotes/{id}/fields", qItem)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Quotes.PatchFieldsRequest(
                                                        List.of(
                                                                new Quotes.FieldPatch(
                                                                        "leadTimeBasis",
                                                                        "BUYER_CONFIRMED",
                                                                        "CALENDAR_DAYS",
                                                                        "달력일 기준 확인"))))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("VALID"));

        // 3) 먼저 온 불완전 견적(t1 - 1h)을 보완 -> 이미 t1 최신 견적이 있으므로 SUPERSEDED
        UUID mailOld =
                QuoteFixtures.insertReplyFromResource(
                        jdbc,
                        json,
                        setup.v14(),
                        "reply_V16_no_amount.json",
                        "QUOTE",
                        t1.minusHours(1),
                        false);
        UUID qOld = quotes.open(mailOld);
        quotes.extract(qOld, new Quotes.ExtractRequest(null, mailOld), QuoteFixtures.LINE);
        mvc.perform(
                        patch("/api/v1/quotes/{id}/fields", qOld)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Quotes.PatchFieldsRequest(
                                                        List.of(
                                                                new Quotes.FieldPatch(
                                                                        "finalAmount",
                                                                        "BUYER_CONFIRMED",
                                                                        190000,
                                                                        "구버전 합계 확인"))))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SUPERSEDED"));

        // 4) 같은 시각(t1) 불완전 견적을 보완 -> VERSION_CONFIRM_WAIT
        UUID mailSame =
                QuoteFixtures.insertReplyFromResource(
                        jdbc,
                        json,
                        setup.v14(),
                        "reply_V16_no_amount.json",
                        "REVISED_QUOTE",
                        t1,
                        false);
        UUID qSame = quotes.open(mailSame);
        quotes.extract(qSame, new Quotes.ExtractRequest(null, mailSame), QuoteFixtures.LINE);
        mvc.perform(
                        patch("/api/v1/quotes/{id}/fields", qSame)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Quotes.PatchFieldsRequest(
                                                        List.of(
                                                                new Quotes.FieldPatch(
                                                                        "finalAmount",
                                                                        "BUYER_CONFIRMED",
                                                                        191000,
                                                                        "동시 회신 합계 확인"))))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("VERSION_CONFIRM_WAIT"));

        // 5) 기한 뒤(PENDING) 불완전 견적을 보완 -> VALID지만 is_latest=false, late_decision=PENDING 유지
        jdbc.sql("UPDATE venfit.rfq_vendor SET reply_deadline = ? WHERE rfq_vendor_id = ?")
                .params(t1.plusHours(1), setup.v16())
                .update();
        UUID mailLate =
                QuoteFixtures.insertReplyFromResource(
                        jdbc,
                        json,
                        setup.v16(),
                        "reply_V16_no_amount.json",
                        "QUOTE",
                        t1.plusHours(2),
                        true);
        UUID qLate = quotes.open(mailLate);
        quotes.extract(qLate, new Quotes.ExtractRequest(null, mailLate), QuoteFixtures.LINE);
        mvc.perform(
                        patch("/api/v1/quotes/{id}/fields", qLate)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Quotes.PatchFieldsRequest(
                                                        List.of(
                                                                new Quotes.FieldPatch(
                                                                        "finalAmount",
                                                                        "BUYER_CONFIRMED",
                                                                        185000,
                                                                        "지연 견적 합계 확인"))))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("VALID"));
        assertThat(
                        jdbc.sql("SELECT is_latest FROM venfit.quote WHERE quote_id = ?")
                                .param(qLate)
                                .query(Boolean.class)
                                .single())
                .isFalse();
        assertThat(
                        jdbc.sql("SELECT late_decision FROM venfit.quote WHERE quote_id = ?")
                                .param(qLate)
                                .query(String.class)
                                .single())
                .isEqualTo("PENDING");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"1500 USD", "$1500", "0", "-1000", "196000.5", "196천원", "19.6만원", "196K"})
    void u127RejectsInvalidFinalAmountFormats(String badAmount) throws Exception {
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
                        OffsetDateTime.now(ZoneOffset.UTC),
                        false);
        UUID q = quotes.open(mail);
        quotes.extract(q, new Quotes.ExtractRequest(null, mail), QuoteFixtures.LINE);

        mvc.perform(
                        patch("/api/v1/quotes/{id}/fields", q)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Quotes.PatchFieldsRequest(
                                                        List.of(
                                                                new Quotes.FieldPatch(
                                                                        "finalAmount",
                                                                        "BUYER_CONFIRMED",
                                                                        badAmount,
                                                                        "근거"))))))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
    }

    @Test
    void u127ValidatesAllErrorCodesAuthStateLocksAndConcurrency() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        UUID mailUnread =
                QuoteFixtures.insertReplyFromResource(
                        jdbc,
                        json,
                        setup.v16(),
                        "reply_V16.json",
                        "QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC),
                        false);
        UUID qUnread = quotes.open(mailUnread);

        // 아직 추출하지 않은 견적(REVIEWING) -> 422
        mvc.perform(
                        patch("/api/v1/quotes/{id}/fields", qUnread)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Quotes.PatchFieldsRequest(
                                                        List.of(
                                                                new Quotes.FieldPatch(
                                                                        "paymentTerms",
                                                                        "MISMATCH",
                                                                        null,
                                                                        "근거"))))))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));

        UUID m14a =
                QuoteFixtures.insertReplyFromResource(
                        jdbc,
                        json,
                        setup.v14(),
                        "reply_V14.json",
                        "QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC).minusHours(2),
                        false);
        UUID q14a = quotes.open(m14a);
        quotes.extract(q14a, new Quotes.ExtractRequest(null, m14a), QuoteFixtures.LINE);
        UUID m14b =
                QuoteFixtures.insertReplyFromResource(
                        jdbc,
                        json,
                        setup.v14(),
                        "reply_V14.json",
                        "REVISED_QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC).minusHours(1),
                        false);
        UUID q14b = quotes.open(m14b);
        quotes.extract(q14b, new Quotes.ExtractRequest(null, m14b), QuoteFixtures.LINE);
        assertThat(quoteStatus(q14a)).isEqualTo("SUPERSEDED");

        // 대체된 견적(SUPERSEDED) -> 422
        mvc.perform(
                        patch("/api/v1/quotes/{id}/fields", q14a)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Quotes.PatchFieldsRequest(
                                                        List.of(
                                                                new Quotes.FieldPatch(
                                                                        "paymentTerms",
                                                                        "MISMATCH",
                                                                        null,
                                                                        "근거"))))))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));

        // 근거 누락(MISMATCH·BUYER_CONFIRMED) 및 BUYER_CONFIRMED 값 누락 -> 422 EVIDENCE_REQUIRED
        for (var bad :
                List.of(
                        new Quotes.FieldPatch("paymentTerms", "MISMATCH", null, "   "),
                        new Quotes.FieldPatch("paymentTerms", "BUYER_CONFIRMED", "현금", null),
                        new Quotes.FieldPatch("paymentTerms", "BUYER_CONFIRMED", null, "근거 있음"))) {
            mvc.perform(
                            patch("/api/v1/quotes/{id}/fields", q14b)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(
                                            json.writeValueAsString(
                                                    new Quotes.PatchFieldsRequest(List.of(bad)))))
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.error.code").value("EVIDENCE_REQUIRED"));
        }

        // 모르는 이름, 중복 이름, MISMATCH에 값, itemMatch=false, evidence 1001자 -> 422 VALIDATION_FAILED
        for (var body :
                List.of(
                        Map.of(
                                "fields",
                                List.of(
                                        Map.of(
                                                "name",
                                                "unknownField",
                                                "status",
                                                "MISMATCH",
                                                "evidence",
                                                "근거"))),
                        Map.of(
                                "fields",
                                List.of(
                                        Map.of(
                                                "name",
                                                "paymentTerms",
                                                "status",
                                                "MISMATCH",
                                                "evidence",
                                                "근거1"),
                                        Map.of(
                                                "name",
                                                "paymentTerms",
                                                "status",
                                                "MISMATCH",
                                                "evidence",
                                                "근거2"))),
                        Map.of(
                                "fields",
                                List.of(
                                        Map.of(
                                                "name",
                                                "paymentTerms",
                                                "status",
                                                "MISMATCH",
                                                "value",
                                                "현금",
                                                "evidence",
                                                "근거"))),
                        Map.of(
                                "fields",
                                List.of(
                                        Map.of(
                                                "name",
                                                "itemMatch",
                                                "status",
                                                "BUYER_CONFIRMED",
                                                "value",
                                                false,
                                                "evidence",
                                                "근거"))),
                        Map.of(
                                "fields",
                                List.of(
                                        Map.of(
                                                "name",
                                                "paymentTerms",
                                                "status",
                                                "MISMATCH",
                                                "evidence",
                                                "가".repeat(1001)))))) {
            mvc.perform(
                            patch("/api/v1/quotes/{id}/fields", q14b)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(json.writeValueAsString(body)))
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
        }

        // 권한 확인: 요청자 403, 다른 구매 담당자 404, 없는 견적 404
        TempCommon.user = new CurrentUser("M20101", Set.of(Role.REQUESTER));
        mvc.perform(
                        patch("/api/v1/quotes/{id}/fields", q14b)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Quotes.PatchFieldsRequest(
                                                        List.of(
                                                                new Quotes.FieldPatch(
                                                                        "paymentTerms",
                                                                        "MISMATCH",
                                                                        null,
                                                                        "근거"))))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
        TempCommon.user = new CurrentUser("P99999", Set.of(Role.BUYER));
        mvc.perform(
                        patch("/api/v1/quotes/{id}/fields", q14b)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Quotes.PatchFieldsRequest(
                                                        List.of(
                                                                new Quotes.FieldPatch(
                                                                        "paymentTerms",
                                                                        "MISMATCH",
                                                                        null,
                                                                        "근거"))))))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
        TempCommon.user = new CurrentUser("P20101", Set.of(Role.BUYER));
        mvc.perform(
                        patch("/api/v1/quotes/{id}/fields", UUID.randomUUID())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Quotes.PatchFieldsRequest(
                                                        List.of(
                                                                new Quotes.FieldPatch(
                                                                        "paymentTerms",
                                                                        "MISMATCH",
                                                                        null,
                                                                        "근거"))))))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));

        // 동시 호출 4건 -> 모두 성공하고 업무 기록·작업은 1건만 추가된다.
        int tasksBefore = compareTaskCount();
        var sameReq =
                new Quotes.PatchFieldsRequest(
                        List.of(
                                new Quotes.FieldPatch(
                                        "paymentTerms", "BUYER_CONFIRMED", "납품 후 30일", "계약서 확인")));
        List<Quotes.PatchFieldsResponse> concurrent =
                IntStream.range(0, 4)
                        .mapToObj(i ->
                                CompletableFuture.supplyAsync(
                                        () -> quotes.patchFields(q14b, sameReq)))
                        .toList()
                        .stream()
                        .map(CompletableFuture::join)
                        .toList();
        assertThat(concurrent).allMatch(r -> "VALID".equals(r.status()));
        assertThat(
                        jdbc.sql(
                                        "SELECT count(*) FROM venfit.work_record WHERE kind = 'STATUS_CHANGED' AND target_id = ?")
                                .param(q14b)
                                .query(Integer.class)
                                .single())
                .isEqualTo(1);
        assertThat(compareTaskCount()).isEqualTo(tasksBefore + 1);

        // 선정 완료 품목행 -> 409 ALREADY_SELECTED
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
                        patch("/api/v1/quotes/{id}/fields", q14b)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(sameReq)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ALREADY_SELECTED"));

        // 닫힌 품목행 -> 409 LINE_CLOSED
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET closed_at = now(), closed_reason = 'LINE_DELETED' WHERE purchase_request_line_id = ?")
                .param(QuoteFixtures.LINE)
                .update();
        mvc.perform(
                        patch("/api/v1/quotes/{id}/fields", q14b)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(sameReq)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("LINE_CLOSED"));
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

    private int compareTaskCount() {
        return jdbc.sql(
                        "SELECT count(*) FROM venfit.task_run WHERE task = 'QUOTE_COMPARE' AND purchase_request_line_id = ?")
                .param(QuoteFixtures.LINE)
                .query(Integer.class)
                .single();
    }
}
