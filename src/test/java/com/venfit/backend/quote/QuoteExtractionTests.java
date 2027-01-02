package com.venfit.backend.quote;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.quote.QuoteExtractor.Extracted;
import com.venfit.backend.quote.QuoteExtractor.Field;
import com.venfit.backend.quote.QuoteExtractor.Fields;
import com.venfit.backend.temp.TempCommon;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
@Import(TestQuoteSupport.class)
class QuoteExtractionTests {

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
    void restoreUser() {
        TempCommon.user = new CurrentUser("P20101", Set.of(Role.BUYER));
    }

    /** 회신 수집(MailText)이 저장하는 모양 */
    private static final String PDF =
            "[{\"name\":\"quote.pdf\",\"scanStatus\":\"ALLOWED\",\"allowed\":true,\"blockedReason\":null}]";

    private static final String ITEM =
            "견적번호: X-1\n품목: 글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm)\n수량: 2 EA\n";
    private static final String DELIVERY = "\n납기: 발주 후 10일 이내 입고 (달력일 기준)\n";

    @Test
    void pdfReplyStaysUnreadUntilItsTextIsGiven() {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        UUID mail =
                QuoteFixtures.insertReply(
                        jdbc,
                        setup.v14(),
                        "<pdf@test>",
                        "sales@v14.example",
                        "RE",
                        ITEM + "합계: 196,000원" + DELIVERY,
                        "QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC),
                        false,
                        PDF);
        UUID quote = quotes.open(mail);
        assertThatThrownBy(() ->
                        quotes.extract(
                                quote, new Quotes.ExtractRequest(null, mail), QuoteFixtures.LINE))
                .isInstanceOf(ApiException.class);
        assertThat(quoteStatus(quote)).isEqualTo("REVIEWING");

        assertThatThrownBy(() ->
                        quotes.extract(
                                quote,
                                new Quotes.ExtractRequest("s3://venfit/quotes/q1.md", mail),
                                QuoteFixtures.LINE))
                .isInstanceOf(ApiException.class);
        assertThat(quoteStatus(quote)).isEqualTo("REVIEWING");

        quotes.extract(
                quote,
                new Quotes.ExtractRequest(ITEM + "합계: 196,000원" + DELIVERY, mail),
                QuoteFixtures.LINE);
        assertThat(quoteStatus(quote)).isEqualTo("VALID");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "합계: 210,000원",
                "합계: 210천원",
                "합계: 1,500 USD",
                "합계: 196,000 GBP",
                "비고: 금액은 메일 참고"
            })
    void bodyAmountDoesNotReplaceAnUnconfirmedPdfAmount(String inPdf) {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        UUID mail =
                QuoteFixtures.insertReply(
                        jdbc,
                        setup.v14(),
                        "<pdf@test>",
                        "sales@v14.example",
                        "RE",
                        ITEM + "합계: 196,000원" + DELIVERY,
                        "QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC),
                        false,
                        PDF);
        UUID quote = quotes.open(mail);
        quotes.extract(
                quote,
                new Quotes.ExtractRequest(ITEM + inPdf + DELIVERY, mail),
                QuoteFixtures.LINE);
        assertThat(quoteStatus(quote)).isEqualTo("INCOMPLETE");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "합계: 1,500 USD",
                "합계: 1,500 GBP",
                "합계: GBP 1,500 원산지: 영국",
                "합계: 1,500\n통화: PEN",
                "합계: 1,500\nCurrency: BDT",
                "합계: 1,500\n| 판매단가(PEN) |",
                "합계: 1,500 BDT",
                "합계: 1,500 (PEN)",
                "합계: 1,500 MAD",
                "합계: 1,500\n단위: BDT",
                "합계: | 베어링 | BDT 1,500 |",
                "합계: 1,500\n| 통화 | 수량 | 금액 |\n| --- | --- | --- |\n| GBP | 2 | 1,500 |",
                "합계: 1,500\n| Currency | Total |\n| BDT | 1,500 |",
                "합계: 1,500\n| 품명 | 금액 | 수량 | 통화 코드 |\n| 밸브 | 1,500 | 2 | PEN |",
                "합계: 1,500\nCurrency: British Pound (GBP)",
                "합계: 1,500\n통화: 인도 루피 (INR)",
                "합계: 1,500\n통화: 스위스 프랑 (CHF)",
                "합계: 1,500 (GBP)",
                "합계: (GBP) 1,500",
                "합계: [GBP] 1,500",
                "합계: 1,500 [GBP]",
                "합계: 1,500【GBP】",
                "합계: 1,500\n견적 통화: GBP",
                "합계: 1,500\n통화 코드: GBP",
                "합계: 1,500\n통화 단위: GBP",
                "합계: 1,500\nCurrency GBP",
                "합계: 1,500\nCurrency code = GBP",
                "합계: 1,500\nCurrency Unit: GBP",
                "합계: 1,500\nCurrency:\nGBP",
                "합계: 1,500\n통화:\nGBP",
                "합계: 1,500\n| 합계(GBP) |",
                "| 견적금액(GBP) |\n합계: 196,000",
                "| 합계 금액(GBP) |\n합계: 196,000",
                "| 판매단가(GBP) | 총 금액(GBP) |\n합계: 196,000",
                "| Extended Price (GBP) |\n합계: 196,000",
                "합계: 1,500\n| 단가(GBP) | 공급가액(GBP) |",
                "합계: 1,500\n| Unit Price (GBP) | Total Price (GBP) |",
                "합계: 1,500\n| Unit Price (GBP) | Amount (GBP) |",
                "합계: 1,500 Pounds Sterling",
                "All prices are in GBP\n합계: 1,500",
                "합계: 1,500\n단위: GBP",
                "합계: 1,500\n| Currency | GBP |",
                "합계: GBP: 1,500",
                "합계: | GBP | 1,500 |",
                "합계: 1,500 (파운드)",
                "합계: | 베어링 | 196,000 | 프랑 |",
                "합계: | 베어링 | 196,000 | 영국 파운드 |",
                "합계: ₹1,500",
                "합계: 1,500 바트",
                "합계: 1,500\n| 통화 | GBP |",
                "합계: 1,500\n금액(GBP)",
                "합계: 1,500\n(단위: GBP)",
                "합계: 1,500\n- **통화:** GBP",
                "합계: chf1,500",
                "합계: 1,500 TRY",
                "합계: £1,500",
                "합계: 1,500파운드",
                "합계: 1,500\n통화: GBP",
                "합계: 1,500\nCurrency: CAD",
                "합계: 1,500\n금액 단위: AUD",
                "합계: 196천원",
                "합계: 0원",
                "합계: 196,000.50원",
                "합계: 196,000원\n(단위: 천원)",
                "합계: 1,500\n통화: USD",
                "합계: 196 (천원)",
                "금액(천원)\n합계: 196",
                "단가: 98,000원\n합계: 98,000원"
            })
    void amountThatIsNotAWonTotalIsNotAccepted(String amount) {
        assertThat(
                        extractOne(
                                QuoteFixtures.insertRfqAndThreeVendors(
                                                jdbc,
                                                OffsetDateTime.now(ZoneOffset.UTC).plusDays(5))
                                        .v14(),
                                ITEM + amount + DELIVERY))
                .isEqualTo("INCOMPLETE");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "합계: 196,000원",
                "합계: 196,000",
                "합계: 196,000\n품번: TOP 196000\n규격: CUP-10\n조건: CIF\n비고: TRY ALL",
                "합계: | A-1 | 1 | ROL | 196,000 |",
                "합계: | A-1 | 1 | GEL | 196,000 |",
                "합계: | 베어링 | 196,000 | 프랑스 |",
                "합계: | 베어링 | 196,000 | 파운드리 가공 |",
                "| 견적금액(KRW) |\n합계: 196,000",
                "합계: 196,000\n| 단가(KRW) | 공급가액(KRW) |",
                "All prices are in KRW\n합계: 196,000",
                "합계: 196,000\nUnit: CUP",
                "합계: 196,000원 (중량: 196,000파운드(lb))",
                "합계: 196,000 KRW\n통화: KRW",
                "합계: PEN 196,000원",
                "합계: 196,000\n품번: PEN\n단위: ROL",
                "합계: 196,000 원산지: 한국",
                "| 품목 | 금액 |\n| TOP 커버 | 196,000 |\n합계: 196,000",
                "합계: | 베어링 | 196,000 | GEL |",
                "합계: 196,000\n| 통화 | 수량 | 금액 |\n| --- | --- | --- |\n| KRW | 2 | 196,000 |",
                "합계: 196,000\n| 품번 | 단위 | 통화 | 금액 |\n| PEN | ROL | KRW | 196,000 |",
                "합계: 196,000\nCurrency: Korean Won (KRW)",
                "합계: GEL 196,000 KRW",
                "합계: 196,000\n통화 코드: KRW",
                "합계: 196,000\n통화 단위: KRW",
                "합계: 196,000\nCurrency Unit: KRW",
                "합계: 196,000\nCurrency:\nKRW",
                "합계: 196,000\n품번: [GBP] 123",
                "합계: 196,000원\n해외 송금 계좌\n통화: USD",
                "합계: 196,000원\n해외 송금은 USD 계좌",
                "단가: 98,000원\n합계: 196,000원 (부가세 별도)"
            })
    void wonTotalIsAccepted(String amount) {
        assertThat(
                        extractOne(
                                QuoteFixtures.insertRfqAndThreeVendors(
                                                jdbc,
                                                OffsetDateTime.now(ZoneOffset.UTC).plusDays(5))
                                        .v14(),
                                ITEM + amount + DELIVERY))
                .isEqualTo("VALID");
    }

    @Test
    void extractorClaimsAreCheckedAgainstTheSource() {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        TestQuoteSupport.overrideExtractor =
                (mail, md) -> {
                    var f = TestQuoteSupport.parse(mail, "mail");
                    return QuoteExtractor.Extracted.mailOnly(
                            new QuoteExtractor.Fields(
                                    f.vendorQuoteNo(),
                                    f.rawItemText(),
                                    true,
                                    "같은 품목",
                                    f.quotedQty(),
                                    f.uom(),
                                    f.finalAmount() == null ? f.unitPrice() : f.finalAmount(),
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
        assertThat(extractOne(setup.v14(), ITEM + "단가: 98,000원" + DELIVERY))
                .isEqualTo("INCOMPLETE");
        assertThat(extractOne(setup.v01(), "품목: 완전히 다른 볼트\n수량: 2 EA\n합계: 196,000원" + DELIVERY))
                .isEqualTo("INCOMPLETE");
        assertThat(
                        extractOne(
                                setup.v16(),
                                "품목: 글라스 리프트핀 (알루미나 세라믹, φ6 x 120mm)\n수량: 2 개\n합계: 196,000원"
                                        + DELIVERY))
                .isEqualTo("VALID");
    }

    /** 규격이 빠지거나 다르면 담당자가 품목을 확인해야 유효하다. */
    @ParameterizedTest
    @ValueSource(
            strings = {"글라스 리프트 핀", "글라스 리프트 핀 (알루미나 세라믹, φ60 x 120mm)", "MAT-100110 글라스 리프트 핀"})
    void missingOrDifferentSpecWaitsForTheBuyer(String item) {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        assertThat(extractOne(setup.v14(), "품목: " + item + "\n수량: 2 EA\n합계: 196,000원" + DELIVERY))
                .isEqualTo("INCOMPLETE");
        var quote =
                jdbc.sql(
                                "SELECT quote_id, missing_fields, item_match ->> 'reason' AS reason FROM venfit.quote")
                        .query((rs, i) -> {
                            assertThat(rs.getArray("missing_fields").getArray())
                                    .isEqualTo(new String[] {"itemMatch"});
                            assertThat(rs.getString("reason")).contains("규격");
                            return rs.getObject("quote_id", UUID.class);
                        })
                        .single();
        assertThat(
                        quotes.patchFields(
                                        quote,
                                        new Quotes.PatchFieldsRequest(
                                                java.util.List.of(
                                                        new Quotes.FieldPatch(
                                                                "itemMatch",
                                                                "BUYER_CONFIRMED",
                                                                true,
                                                                "업체에 확인"))))
                                .status())
                .isEqualTo("VALID");
    }

    /** 막힌 첨부가 견적서일 수 있으면 본문을 읽지 않고 담당자가 값을 채운다. 서명 그림은 막지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"견적서.xlsx", "견적서_스캔.jpg"})
    void blockedDocumentWaitsForTheBuyer(String file) {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        String blocked =
                "{\"name\":\"%s\",\"scanStatus\":\"BLOCKED\",\"allowed\":false,\"blockedReason\":\"PDF 파일만 사용할 수 있습니다.\"}";
        UUID mail =
                QuoteFixtures.insertReply(
                        jdbc,
                        setup.v14(),
                        "<xlsx@test>",
                        "sales@v14.example",
                        "RE",
                        ITEM + "합계: 196,000원" + DELIVERY,
                        "QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC),
                        false,
                        "[" + blocked.formatted(file) + "]");
        UUID quote = quotes.open(mail);
        quotes.extract(quote, new Quotes.ExtractRequest(null, mail), QuoteFixtures.LINE);
        var shown = quotes.detail(quote);
        assertThat(QuoteFixtures.validationAlerts(jdbc, quote)).containsExactly("HUMAN_REVIEW");
        assertThat(shown.convertStatus()).isEqualTo("BLOCKED");
        assertThat(shown.status()).isEqualTo("INCOMPLETE");
        assertThat(shown.finalAmount()).isNull();
        assertThat(shown.missingFields())
                .containsExactly("itemMatch", "quotedQty", "uom", "finalAmount", "delivery");
        var filled =
                java.util.stream.Stream.of(
                                java.util.Map.entry("itemMatch", true),
                                java.util.Map.entry("quotedQty", 2),
                                java.util.Map.entry("uom", "EA"),
                                java.util.Map.entry("finalAmount", 196000),
                                java.util.Map.entry("deliveryDate", "2027-01-20"))
                        .map(e ->
                                new Quotes.FieldPatch(
                                        e.getKey(), "BUYER_CONFIRMED", e.getValue(), "엑셀 원문 확인"))
                        .toList();
        assertThat(quotes.patchFields(quote, new Quotes.PatchFieldsRequest(filled)).status())
                .isEqualTo("VALID");

        UUID signed =
                QuoteFixtures.insertReply(
                        jdbc,
                        setup.v01(),
                        "<logo@test>",
                        "sales@hangyeol.example",
                        "RE",
                        ITEM + "합계: 196,000원" + DELIVERY,
                        "QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC),
                        false,
                        "[" + blocked.formatted("image001.PNG") + "]");
        UUID read = quotes.open(signed);
        quotes.extract(read, new Quotes.ExtractRequest(null, signed), QuoteFixtures.LINE);
        assertThat(quoteStatus(read)).isEqualTo("VALID");

        // 유효 견적 뒤에 막힌 수정 견적이 오면 견적 완료로 보이지 않는다
        quotes.open(
                QuoteFixtures.insertReply(
                        jdbc,
                        setup.v01(),
                        "<revised@test>",
                        "sales@hangyeol.example",
                        "RE",
                        "수정 견적",
                        "REVISED_QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC).plusMinutes(1),
                        false,
                        "[" + blocked.formatted(file) + "]"));
        assertThat(
                        jdbc.sql("SELECT status FROM venfit.rfq_vendor WHERE rfq_vendor_id = ?")
                                .param(setup.v01())
                                .query(String.class)
                                .single())
                .isEqualTo("QUOTE_REVIEW");
    }

    /** 본문의 EA와 PDF의 개는 같은 단위다. */
    @Test
    void eaInTheBodyAndCountInThePdfAreTheSameUnit() {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        UUID mail =
                QuoteFixtures.insertReply(
                        jdbc,
                        setup.v14(),
                        "<unit@test>",
                        "sales@v14.example",
                        "RE",
                        ITEM + "합계: 196,000원" + DELIVERY,
                        "QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC),
                        false,
                        PDF);
        UUID quote = quotes.open(mail);
        quotes.extract(
                quote,
                new Quotes.ExtractRequest(
                        ITEM.replace("2 EA", "2 개") + "합계: 196,000원" + DELIVERY, mail),
                QuoteFixtures.LINE);
        assertThat(quoteStatus(quote)).isEqualTo("VALID");
    }

    private String extractOne(UUID vendor, String body) {
        UUID mail =
                QuoteFixtures.insertReply(
                        jdbc,
                        vendor,
                        "<" + UUID.randomUUID() + "@test>",
                        "sales@v14.example",
                        "RE",
                        body,
                        "QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC),
                        false,
                        null);
        UUID quote = quotes.open(mail);
        quotes.extract(quote, new Quotes.ExtractRequest(null, mail), QuoteFixtures.LINE);
        return quoteStatus(quote);
    }

    @Test
    void openLinksVersionsPdfStatusAndIsConcurrentSafe() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        UUID mail1 =
                QuoteFixtures.insertReply(
                        jdbc,
                        setup.v14(),
                        "<open-1@test>",
                        "sales@v14.example",
                        "RE: 1",
                        "body1",
                        "QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC),
                        false,
                        PDF);

        List<UUID> ids =
                IntStream.range(0, 4)
                        .mapToObj(i -> CompletableFuture.supplyAsync(() -> quotes.open(mail1)))
                        .toList()
                        .stream()
                        .map(CompletableFuture::join)
                        .toList();
        assertThat(ids).containsOnly(ids.getFirst());

        var row1 =
                jdbc.sql(
                                "SELECT version_no, prev_quote_id, relation, convert_status FROM venfit.quote WHERE quote_id = ?")
                        .param(ids.getFirst())
                        .query()
                        .singleRow();
        assertThat(row1.get("version_no")).isEqualTo(1);
        assertThat(row1.get("prev_quote_id")).isNull();
        assertThat(row1.get("relation")).isEqualTo("ORIGINAL");
        assertThat(row1.get("convert_status")).isEqualTo("PENDING");

        UUID mail2 =
                QuoteFixtures.insertReply(
                        jdbc,
                        setup.v14(),
                        "<open-2@test>",
                        "sales@v14.example",
                        "RE: 2",
                        "body2",
                        "REVISED_QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC).plusMinutes(1),
                        false,
                        null);
        UUID q2 = quotes.open(mail2);
        var row2 =
                jdbc.sql(
                                "SELECT version_no, prev_quote_id, relation, convert_status FROM venfit.quote WHERE quote_id = ?")
                        .param(q2)
                        .query()
                        .singleRow();
        assertThat(row2.get("version_no")).isEqualTo(2);
        assertThat(row2.get("prev_quote_id")).isEqualTo(ids.getFirst());
        assertThat(row2.get("relation")).isEqualTo("REVISED");
        assertThat(row2.get("convert_status")).isEqualTo("CONVERTED");
    }

    @Test
    void extractValidQuoteUpdatesVendorAndEnqueuesCompareTaskAndIsIdempotent() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        UUID mailId =
                QuoteFixtures.insertReplyFromResource(
                        jdbc,
                        json,
                        setup.v14(),
                        "reply_V14.json",
                        "QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC),
                        false);
        UUID quoteId = quotes.open(mailId);

        assertThat(QuoteFixtures.validationAlerts(jdbc, quoteId)).isEmpty();
        mvc.perform(
                        post("/tools/v1/quotes/{id}/extract", quoteId)
                                .header("X-Pr-Line-Id", QuoteFixtures.LINE.toString())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"mailMessageId\":\"" + mailId + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.vendorQuoteNo").value("V14-Q1"))
                .andExpect(jsonPath("$.data.quotedQty").value("2.000"))
                .andExpect(jsonPath("$.data.uom").value("EA"))
                .andExpect(jsonPath("$.data.finalAmount").value("196000.00"))
                .andExpect(jsonPath("$.data.unitPrice").value("98000.00"))
                .andExpect(jsonPath("$.data.leadTimeDays").value(10))
                .andExpect(jsonPath("$.data.leadTimeBasis").value("CALENDAR_DAYS"))
                .andExpect(jsonPath("$.data.validUntil").value("2027-01-31"))
                .andExpect(jsonPath("$.data.mismatches").isEmpty());

        var rv =
                jdbc.sql(
                                "SELECT status, first_valid_quote_id, latest_quote_id FROM venfit.rfq_vendor WHERE rfq_vendor_id = ?")
                        .param(setup.v14())
                        .query()
                        .singleRow();
        assertThat(rv.get("status")).isEqualTo("QUOTED");
        assertThat(rv.get("first_valid_quote_id")).isEqualTo(quoteId);
        assertThat(rv.get("latest_quote_id")).isEqualTo(quoteId);

        int taskCount =
                jdbc.sql(
                                "SELECT count(*) FROM venfit.task_run WHERE task = 'QUOTE_COMPARE' AND start_kind = 'MAIL_RECEIVED' AND event_id = ?")
                        .param(quoteId.toString())
                        .query(Integer.class)
                        .single();
        assertThat(taskCount).isEqualTo(1);

        var workRows =
                jdbc.sql(
                                """
                                SELECT purchase_request_id, purchase_request_line_id, target_type, target_id, detail::text AS detail
                                FROM venfit.work_record
                                WHERE kind = 'QUOTE_EXTRACTED' AND target_id = ?\
                                """)
                        .param(quoteId)
                        .query()
                        .listOfRows();
        assertThat(workRows).hasSize(1);
        assertThat(workRows.getFirst().get("target_type")).isEqualTo("QUOTE");
        assertThat(workRows.getFirst().get("purchase_request_line_id"))
                .isEqualTo(QuoteFixtures.LINE);
        String detailText = workRows.getFirst().get("detail").toString();
        var detailJson = json.readTree(detailText);
        assertThat(detailJson.path("version_no").asInt()).isEqualTo(1);
        assertThat(detailJson.path("valid").asBoolean()).isTrue();
        assertThat(detailText)
                .doesNotContain("196000")
                .doesNotContain("98000")
                .doesNotContain("sales@v14.example");

        // 이미 추출이 끝난 견적에 다시 부르면 추출기를 다시 호출하지 않고 저장된 결과를 준다.
        AtomicInteger calls = new AtomicInteger();
        TestQuoteSupport.overrideExtractor =
                (b, md) -> {
                    calls.incrementAndGet();
                    throw new AssertionError("should not be called");
                };
        mvc.perform(
                        post("/tools/v1/quotes/{id}/extract", quoteId)
                                .header("X-Pr-Line-Id", QuoteFixtures.LINE)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"mailMessageId\":\"" + mailId + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.finalAmount").value("196000.00"));
        assertThat(calls.get()).isZero();
        int workCountAfter =
                jdbc.sql(
                                "SELECT count(*) FROM venfit.work_record WHERE kind = 'QUOTE_EXTRACTED' AND target_id = ?")
                        .param(quoteId)
                        .query(Integer.class)
                        .single();
        assertThat(workCountAfter).isEqualTo(1);
        assertThat(QuoteFixtures.validationAlerts(jdbc, quoteId)).containsExactly("REPLY_STATUS");
        mvc.perform(get("/api/v1/notifications"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].targetRef.quoteId").value(quoteId.toString()))
                .andExpect(
                        jsonPath("$.data[0].targetRef.purchaseRequestLineIds[0]")
                                .value(QuoteFixtures.LINE.toString()));
    }

    @Test
    void missingAmountOrDeliveryOrUnitPriceOnlyIsIncompleteWithoutComputingTotal()
            throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));

        UUID mailNoAmt =
                QuoteFixtures.insertReplyFromResource(
                        jdbc,
                        json,
                        setup.v16(),
                        "reply_V16_no_amount.json",
                        "QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC),
                        false);
        UUID qNoAmt = quotes.open(mailNoAmt);
        mvc.perform(
                        post("/tools/v1/quotes/{id}/extract", qNoAmt)
                                .header("X-Pr-Line-Id", QuoteFixtures.LINE)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"mailMessageId\":\"" + mailNoAmt + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.finalAmount").doesNotExist())
                .andExpect(jsonPath("$.data.leadTimeDays").value(12));
        assertThat(quoteStatus(qNoAmt)).isEqualTo("INCOMPLETE");
        assertThat(vendorStatus(setup.v16())).isEqualTo("QUOTE_REVIEW");

        UUID mailNoDel =
                QuoteFixtures.insertReplyFromResource(
                        jdbc,
                        json,
                        setup.v01(),
                        "reply_V01_no_delivery.json",
                        "QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC),
                        false);
        UUID qNoDel = quotes.open(mailNoDel);
        mvc.perform(
                        post("/tools/v1/quotes/{id}/extract", qNoDel)
                                .header("X-Pr-Line-Id", QuoteFixtures.LINE)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"mailMessageId\":\"" + mailNoDel + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.finalAmount").value("208000.00"))
                .andExpect(jsonPath("$.data.leadTimeDays").doesNotExist());
        assertThat(quoteStatus(qNoDel)).isEqualTo("INCOMPLETE");

        // 단가만 있고 합계가 없으면 최종 금액을 곱해서 만들지 않는다.
        String unitOnlyBody =
                """
                견적번호: V14-UNIT
                품목: 글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm)
                수량: 2 EA
                단가: 98,000원
                납기: 발주 후 10일 이내 입고 (달력일 기준)
                """;
        UUID mailUnitOnly =
                QuoteFixtures.insertReply(
                        jdbc,
                        setup.v14(),
                        "<unit-only@test>",
                        "sales@v14.example",
                        "RE",
                        unitOnlyBody,
                        "QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC),
                        false,
                        null);
        UUID qUnitOnly = quotes.open(mailUnitOnly);
        mvc.perform(
                        post("/tools/v1/quotes/{id}/extract", qUnitOnly)
                                .header("X-Pr-Line-Id", QuoteFixtures.LINE)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"mailMessageId\":\"" + mailUnitOnly + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.unitPrice").value("98000.00"))
                .andExpect(jsonPath("$.data.finalAmount").doesNotExist());
        assertThat(quoteStatus(qUnitOnly)).isEqualTo("INCOMPLETE");
        assertThat(comparisonTasks(qNoAmt) + comparisonTasks(qNoDel) + comparisonTasks(qUnitOnly))
                .isZero();
    }

    @Test
    void incompleteRevisionQueuesOneComparisonWithoutThePreviousAmount() throws Exception {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        var setup = QuoteFixtures.insertRfqAndThreeVendors(jdbc, now.plusDays(1));
        extractReply(setup.v16(), "reply_V16.json", "QUOTE", now.minusHours(1));
        extractReply(setup.v14(), "reply_V14.json", "QUOTE", now.minusHours(1));
        var initial = comparisons.compareForBuyer(QuoteFixtures.LINE, null);
        assertThat(initial.rows())
                .filteredOn(row -> row.rfqVendorId().equals(setup.v16()))
                .singleElement()
                .satisfies(row -> {
                    assertThat(row.inclusion()).isEqualTo("INCLUDED");
                    assertThat(row.finalAmount()).isNotNull();
                });

        UUID revision = extractReply(setup.v16(), "reply_V16_no_amount.json", "REVISED_QUOTE", now);
        quotes.extract(revision, null, QuoteFixtures.LINE);
        assertThat(comparisonTasks(revision)).isEqualTo(1);
        UUID taskLine =
                jdbc.sql(
                                "SELECT purchase_request_line_id FROM venfit.task_run WHERE task = 'QUOTE_COMPARE' AND event_id = ? AND actor = 'SYSTEM' AND payload ->> 'quoteId' = ?")
                        .params(revision.toString(), revision.toString())
                        .query(UUID.class)
                        .single();
        var updated = comparisons.compareForTool(taskLine, null, taskLine);
        assertThat(updated.versionNo()).isGreaterThan(initial.versionNo());
        assertThat(updated.rows())
                .filteredOn(row -> row.rfqVendorId().equals(setup.v16()))
                .singleElement()
                .satisfies(row -> {
                    assertThat(row.quoteId()).isEqualTo(revision);
                    assertThat(row.inclusion()).isEqualTo("REFERENCE_ONLY");
                    assertThat(row.finalAmount()).isNull();
                });
        assertThat(updated.rows())
                .filteredOn(row -> row.rfqVendorId().equals(setup.v14()))
                .singleElement()
                .satisfies(row -> assertThat(row.inclusion()).isEqualTo("INCLUDED"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"older", "late", "selected"})
    void anIncompleteRevisionOutsideTheActiveComparisonIsNotQueued(String reason) throws Exception {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        var setup = QuoteFixtures.insertRfqAndThreeVendors(jdbc, now.plusDays(1));
        extractReply(setup.v16(), "reply_V16.json", "QUOTE", now.minusHours(2));
        comparisons.compareForBuyer(QuoteFixtures.LINE, null);

        OffsetDateTime receivedAt = now;
        switch (reason) {
            case "older" -> {
                extractReply(setup.v16(), "reply_V16_no_amount.json", "REVISED_QUOTE", now);
                receivedAt = now.minusHours(1);
            }
            case "late" -> receivedAt = now.plusDays(2);
            case "selected" -> QuoteFixtures.confirmSelection(jdbc, setup.v16());
            default -> throw new IllegalArgumentException(reason);
        }
        UUID revision =
                extractReply(setup.v16(), "reply_V16_no_amount.json", "REVISED_QUOTE", receivedAt);
        assertThat(quoteStatus(revision)).isEqualTo("INCOMPLETE");
        assertThat(comparisonTasks(revision)).isZero();
    }

    private UUID extractReply(
            UUID vendor, String resource, String replyType, OffsetDateTime receivedAt)
            throws Exception {
        UUID quote =
                quotes.open(
                        QuoteFixtures.insertReplyFromResource(
                                jdbc, json, vendor, resource, replyType, receivedAt, false));
        quotes.extract(quote, null, QuoteFixtures.LINE);
        return quote;
    }

    private long comparisonTasks(UUID quote) {
        return jdbc.sql(
                        "SELECT count(*) FROM venfit.task_run WHERE task = 'QUOTE_COMPARE' AND start_kind = 'MAIL_RECEIVED' AND event_id = ?")
                .param(quote.toString())
                .query(Long.class)
                .single();
    }

    @Test
    void hallucinatedAmountNotInSourceTextBecomesUnverified() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        UUID mailId =
                QuoteFixtures.insertReplyFromResource(
                        jdbc,
                        json,
                        setup.v14(),
                        "reply_V14.json",
                        "QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC),
                        false);
        UUID quoteId = quotes.open(mailId);

        TestQuoteSupport.overrideExtractor =
                (body, md) -> {
                    Fields base = TestQuoteSupport.parse(body, "mail");
                    Field fakeAmount = new Field("150000", "합계: 196,000원 (부가세 별도)", "mail:L8");
                    return Extracted.mailOnly(
                            new Fields(
                                    base.vendorQuoteNo(),
                                    base.rawItemText(),
                                    null,
                                    null,
                                    base.quotedQty(),
                                    base.uom(),
                                    fakeAmount,
                                    base.unitPrice(),
                                    base.deliveryDate(),
                                    base.leadTimeDays(),
                                    base.leadTimeBasis(),
                                    base.deliveryRaw(),
                                    base.moq(),
                                    base.priceTerms(),
                                    base.paymentTerms(),
                                    base.validUntil()));
                };

        mvc.perform(
                        post("/tools/v1/quotes/{id}/extract", quoteId)
                                .header("X-Pr-Line-Id", QuoteFixtures.LINE)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"mailMessageId\":\"" + mailId + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.finalAmount").doesNotExist())
                .andExpect(jsonPath("$.data.fieldStatus.finalAmount.status").value("UNVERIFIED"));
        assertThat(quoteStatus(quoteId)).isEqualTo("INCOMPLETE");
    }

    /** 말만 다른 부가세 조건은 같은 값으로 보고, 뜻이 다르면 불일치로 남긴다. */
    @ParameterizedTest
    @CsvSource({
        "부가세 별도, VAT별도, VERIFIED",
        "'부가가치세 별도, 할인 15%', VAT별도 할인 15%, VERIFIED",
        "부가가치세 별도, 별도, MISMATCH",
        "VAT 포함, 부가세 포함, VERIFIED",
        "부가세 별도, VAT 포함, MISMATCH",
        "부가세 별도, 운송비 별도, MISMATCH",
        "'운송비, 부가세 별도', 운송비 별도, MISMATCH",
        "할인 1.5% 부가세 별도, 할인 15% 부가세 별도, MISMATCH",
        "'할인 1,5% 부가세 별도', 할인 15% VAT 별도, MISMATCH",
    })
    void priceTermsAreComparedByMeaning(String inMail, String inPdf, String expected) {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        String amount = "합계: 196,000원 (%s)";
        UUID mail =
                QuoteFixtures.insertReply(
                        jdbc,
                        setup.v14(),
                        "<terms@test>",
                        "sales@v14.example",
                        "RE",
                        ITEM + amount.formatted(inMail) + DELIVERY,
                        "QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC),
                        false,
                        PDF);
        UUID quote = quotes.open(mail);
        quotes.extract(
                quote,
                new Quotes.ExtractRequest(ITEM + amount.formatted(inPdf) + DELIVERY, mail),
                QuoteFixtures.LINE);
        var read = quotes.detail(quote);
        assertThat(read.fieldStatus().get("priceTerms"))
                .asInstanceOf(InstanceOfAssertFactories.MAP)
                .containsEntry("status", expected);
        assertThat(read.priceTerms()).isEqualTo(expected.equals("VERIFIED") ? inMail : null);
        assertThat(quoteStatus(quote)).isEqualTo("VALID");
    }

    @Test
    void mailAndPdfMismatchMarksFieldUnverifiedAndRecordsMismatches() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        UUID mailId =
                QuoteFixtures.insertReplyFromResource(
                        jdbc,
                        json,
                        setup.v14(),
                        "reply_V14.json",
                        "QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC),
                        false);
        UUID quoteId = quotes.open(mailId);

        String pdfMd =
                """
                견적번호: V14-Q1
                품목: 글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm)
                수량: 2 EA
                단가: 98,000원
                합계: 190,000원 (부가세 별도)
                납기: 발주 후 10일 이내 입고 (달력일 기준)
                """;
        mvc.perform(
                        post("/tools/v1/quotes/{id}/extract", quoteId)
                                .header("X-Pr-Line-Id", QuoteFixtures.LINE)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Quotes.ExtractRequest(pdfMd, mailId))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.finalAmount").doesNotExist())
                .andExpect(jsonPath("$.data.mismatches[0].name").value("finalAmount"))
                .andExpect(jsonPath("$.data.mismatches[0].mailValue").value("196000.00"))
                .andExpect(jsonPath("$.data.mismatches[0].pdfValue").value("190000.00"))
                .andExpect(jsonPath("$.data.fieldStatus.finalAmount.status").value("MISMATCH"));
        assertThat(quoteStatus(quoteId)).isEqualTo("INCOMPLETE");
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            textBlock =
                    """
                    2027-01-05 입고 | 발주 후 60일 이내 입고 (달력일 기준) | INCOMPLETE
                    발주 후 10일 이내 입고 (달력일 기준) | 2027-01-05 입고 | INCOMPLETE
                    2027-01-05 입고 | 2027-01-15 입고 | INCOMPLETE
                    2027-01-05 입고 | 2027-01-05 입고 | VALID
                    발주 후 10일 이내 입고 (달력일 기준) | 발주 후 10일 이내 입고 (달력일 기준) | VALID\
                    """)
    void deliveryMustAgreeBetweenMailAndPdf(String inMail, String inPdf, String expected) {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        UUID mail =
                QuoteFixtures.insertReply(
                        jdbc,
                        setup.v14(),
                        "<d@test>",
                        "sales@v14.example",
                        "RE",
                        ITEM + "합계: 196,000원\n납기: " + inMail + "\n",
                        "QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC),
                        false,
                        null);
        UUID quote = quotes.open(mail);
        var result =
                quotes.extract(
                        quote,
                        new Quotes.ExtractRequest(ITEM + "합계: 196,000원\n납기: " + inPdf + "\n", mail),
                        QuoteFixtures.LINE);
        assertThat(quoteStatus(quote)).isEqualTo(expected);
        assertThat(result.mismatches().stream().anyMatch(m -> m.name().equals("deliveryDate")))
                .isEqualTo(expected.equals("INCOMPLETE"));
    }

    @Test
    void unitPriceNextToTheTotalIsNotTheTotalAndCrlfMailIsRead() {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        String oneLine = "단가 98,000원 합계 196,000원";
        String body = ITEM + oneLine + DELIVERY;
        for (var expected : List.of(List.of("98000", "INCOMPLETE"), List.of("196000", "VALID"))) {
            TestQuoteSupport.overrideExtractor =
                    (text, md) -> {
                        Fields base = TestQuoteSupport.parse(text, "mail");
                        return Extracted.mailOnly(
                                new Fields(
                                        base.vendorQuoteNo(),
                                        base.rawItemText(),
                                        null,
                                        null,
                                        base.quotedQty(),
                                        base.uom(),
                                        new Field(
                                                expected.getFirst(), "2 EA\n" + oneLine, "mail:L4"),
                                        null,
                                        base.deliveryDate(),
                                        base.leadTimeDays(),
                                        base.leadTimeBasis(),
                                        base.deliveryRaw(),
                                        base.moq(),
                                        base.priceTerms(),
                                        base.paymentTerms(),
                                        base.validUntil()));
                    };
            assertThat(extractOne(setup.v14(), body.replace("\n", "\r\n")))
                    .as(expected.getFirst())
                    .isEqualTo(expected.getLast());
        }
    }

    @Test
    void earlierReplyReadLaterLeavesTheVendorAsItIs() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        UUID newest =
                quotes.open(
                        QuoteFixtures.insertReplyFromResource(
                                jdbc, json, setup.v16(), "reply_V16.json", "QUOTE", now, false));
        quotes.extract(newest, null, QuoteFixtures.LINE);
        for (var older :
                List.of(
                        List.of("reply_V16.json", "SUPERSEDED"),
                        List.of("reply_V16_no_amount.json", "INCOMPLETE"))) {
            UUID quote =
                    quotes.open(
                            QuoteFixtures.insertReplyFromResource(
                                    jdbc,
                                    json,
                                    setup.v16(),
                                    older.getFirst(),
                                    "QUOTE",
                                    now.minusHours(2),
                                    false));
            quotes.extract(quote, null, QuoteFixtures.LINE);
            assertThat(quoteStatus(quote)).isEqualTo(older.getLast());
            assertThat(QuoteFixtures.validationAlerts(jdbc, quote))
                    .containsExactlyElementsOf(
                            "SUPERSEDED".equals(older.getLast())
                                    ? List.of()
                                    : List.of("HUMAN_REVIEW"));
            assertThat(vendorStatus(setup.v16())).isEqualTo("QUOTED");
            assertThat(quoteStatus(newest)).isEqualTo("VALID");
            assertThat(comparisonTasks(quote)).isZero();
        }
    }

    @Test
    void earlierQuoteDoesNotCompleteAVendorWhoseNewerReplyIsIncomplete() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        for (var reply :
                List.of(
                        List.of("reply_V16_no_amount.json", "0", "QUOTE_REVIEW"),
                        List.of("reply_V16.json", "2", "QUOTE_REVIEW"),
                        List.of("reply_V16.json", "1", "QUOTE_REVIEW"),
                        List.of("reply_V16.json", "-1", "QUOTED"))) {
            quotes.extract(
                    quotes.open(
                            QuoteFixtures.insertReplyFromResource(
                                    jdbc,
                                    json,
                                    setup.v16(),
                                    reply.getFirst(),
                                    "QUOTE",
                                    now.minusHours(Integer.parseInt(reply.get(1))),
                                    false)),
                    null,
                    QuoteFixtures.LINE);
            assertThat(vendorStatus(setup.v16())).as(reply.toString()).isEqualTo(reply.getLast());
        }
    }

    @Test
    void lateReplyDoesNotChangeLatestAndSetsPendingLateDecision() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).minusDays(1));
        UUID mail1 =
                QuoteFixtures.insertReplyFromResource(
                        jdbc,
                        json,
                        setup.v14(),
                        "reply_V14.json",
                        "QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC).minusDays(2),
                        false);
        UUID q1 = quotes.open(mail1);
        quotes.extract(q1, new Quotes.ExtractRequest(null, mail1), QuoteFixtures.LINE);

        UUID lateMail =
                QuoteFixtures.insertReply(
                        jdbc,
                        setup.v14(),
                        "<late-v14@test>",
                        "sales@v14.example",
                        "RE: late",
                        """
                        견적번호: V14-LATE
                        품목: 글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm)
                        수량: 2 EA
                        단가: 90,000원
                        합계: 180,000원 (부가세 별도)
                        납기: 발주 후 8일 이내 입고 (달력일 기준)
                        """,
                        "REVISED_QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC),
                        true,
                        null);
        UUID qLate = quotes.open(lateMail);
        quotes.extract(qLate, new Quotes.ExtractRequest(null, lateMail), QuoteFixtures.LINE);

        var lateRow =
                jdbc.sql(
                                "SELECT status, is_latest, late_decision FROM venfit.quote WHERE quote_id = ?")
                        .param(qLate)
                        .query()
                        .singleRow();
        assertThat(lateRow.get("status")).isEqualTo("VALID");
        assertThat(lateRow.get("is_latest")).isEqualTo(false);
        assertThat(lateRow.get("late_decision")).isEqualTo("PENDING");

        UUID latestId =
                jdbc.sql("SELECT latest_quote_id FROM venfit.rfq_vendor WHERE rfq_vendor_id = ?")
                        .param(setup.v14())
                        .query(UUID.class)
                        .single();
        assertThat(latestId).isEqualTo(q1);
        assertThat(comparisonTasks(qLate)).isZero();
    }

    @Test
    void extractorFailureSavesExtractFailedAndRetrySucceeds() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        UUID mailId =
                QuoteFixtures.insertReplyFromResource(
                        jdbc,
                        json,
                        setup.v14(),
                        "reply_V14.json",
                        "QUOTE",
                        OffsetDateTime.now(ZoneOffset.UTC),
                        false);
        UUID quoteId = quotes.open(mailId);

        TestQuoteSupport.overrideExtractor =
                (body, md) -> {
                    throw new IllegalStateException("LLM timeout");
                };
        for (int i = 0; i < 2; i++) {
            mvc.perform(
                            post("/tools/v1/quotes/{id}/extract", quoteId)
                                    .header("X-Pr-Line-Id", QuoteFixtures.LINE)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"mailMessageId\":\"" + mailId + "\"}"))
                    .andExpect(status().isServiceUnavailable());
        }
        assertThat(quoteStatus(quoteId)).isEqualTo("EXTRACT_FAILED");
        assertThat(QuoteFixtures.validationAlerts(jdbc, quoteId)).containsExactly("HUMAN_REVIEW");

        // EXTRACT_FAILED 상태에서는 다시 부르면 재추출한다.
        TestQuoteSupport.overrideExtractor = null;
        mvc.perform(
                        post("/tools/v1/quotes/{id}/extract", quoteId)
                                .header("X-Pr-Line-Id", QuoteFixtures.LINE)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"mailMessageId\":\"" + mailId + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.finalAmount").value("196000.00"));
        assertThat(quoteStatus(quoteId)).isEqualTo("VALID");
        assertThat(QuoteFixtures.validationAlerts(jdbc, quoteId))
                .containsExactlyInAnyOrder("HUMAN_REVIEW", "REPLY_STATUS");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void validationDoesNotAlertForMissingBuyerOrDeletedRequest(boolean unassigned)
            throws Exception {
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
                        OffsetDateTime.now(ZoneOffset.UTC),
                        false);
        UUID quote = quotes.open(mail);
        jdbc.sql(
                        unassigned
                                ? "UPDATE venfit.purchase_request SET buyer_emp_no = NULL"
                                : "UPDATE venfit.purchase_request SET deleted_at = now()")
                .update();
        quotes.extract(quote, null, QuoteFixtures.LINE);
        assertThat(quoteStatus(quote)).isEqualTo("VALID");
        assertThat(QuoteFixtures.validationAlerts(jdbc, quote)).isEmpty();
    }

    @Test
    void qtyMismatchAndUnknownBasisAndSameTimestampAndU070DetailWithAuthChecks() throws Exception {
        var setup =
                QuoteFixtures.insertRfqAndThreeVendors(
                        jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5));
        OffsetDateTime t1 = OffsetDateTime.now(ZoneOffset.UTC).minusHours(2);

        // 1) 정상 견적 추출 후 U-070 상세 조회
        UUID mail1 =
                QuoteFixtures.insertReplyFromResource(
                        jdbc, json, setup.v14(), "reply_V14.json", "QUOTE", t1, false);
        UUID q1 = quotes.open(mail1);
        quotes.extract(q1, new Quotes.ExtractRequest(null, mail1), QuoteFixtures.LINE);

        mvc.perform(get("/api/v1/quotes/{id}", q1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.quoteId").value(q1.toString()))
                .andExpect(jsonPath("$.data.versionNo").value(1))
                .andExpect(jsonPath("$.data.status").value("VALID"))
                .andExpect(jsonPath("$.data.isLatest").value(true))
                .andExpect(jsonPath("$.data.isFirstValid").value(true))
                .andExpect(jsonPath("$.data.finalAmount").value("196000.00"))
                .andExpect(jsonPath("$.data.quotedQty").value("2.000"))
                .andExpect(jsonPath("$.data.missingFields").isEmpty());

        // 2) 같은 시각 회신 -> VERSION_CONFIRM_WAIT, 기존 최신판 유지
        UUID mailSameTime =
                QuoteFixtures.insertReply(
                        jdbc,
                        setup.v14(),
                        "<same-time@test>",
                        "sales@v14.example",
                        "RE: dup",
                        """
                        견적번호: V14-DUP
                        품목: 글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm)
                        수량: 2 EA
                        합계: 195,000원
                        납기: 발주 후 9일 이내 입고 (달력일 기준)
                        """,
                        "REVISED_QUOTE",
                        t1,
                        false,
                        null);
        UUID qSame = quotes.open(mailSameTime);
        quotes.extract(qSame, new Quotes.ExtractRequest(null, mailSameTime), QuoteFixtures.LINE);
        assertThat(quoteStatus(qSame)).isEqualTo("VERSION_CONFIRM_WAIT");
        assertThat(
                        jdbc.sql(
                                        "SELECT latest_quote_id FROM venfit.rfq_vendor WHERE rfq_vendor_id = ?")
                                .param(setup.v14())
                                .query(UUID.class)
                                .single())
                .isEqualTo(q1);

        // 3) 요청 수량(2 EA)과 다른 수량(10 EA) -> 최종 금액 미확인, 기존 유효판 유지
        UUID mailWrongQty =
                QuoteFixtures.insertReply(
                        jdbc,
                        setup.v14(),
                        "<wrong-qty@test>",
                        "sales@v14.example",
                        "RE: qty",
                        """
                        견적번호: V14-QTY
                        품목: 글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm)
                        수량: 10 EA
                        합계: 950,000원
                        납기: 발주 후 10일 이내 입고 (달력일 기준)
                        """,
                        "REVISED_QUOTE",
                        t1.plusMinutes(10),
                        false,
                        null);
        UUID qWrongQty = quotes.open(mailWrongQty);
        quotes.extract(
                qWrongQty, new Quotes.ExtractRequest(null, mailWrongQty), QuoteFixtures.LINE);
        assertThat(quoteStatus(qWrongQty)).isEqualTo("INCOMPLETE");
        assertThat(vendorStatus(setup.v14())).isEqualTo("QUOTE_REVIEW");
        assertThat(
                        jdbc.sql(
                                        "SELECT latest_quote_id FROM venfit.rfq_vendor WHERE rfq_vendor_id = ?")
                                .param(setup.v14())
                                .query(UUID.class)
                                .single())
                .isEqualTo(q1);

        // 4) 납기 기준 불명 -> UNKNOWN + INCOMPLETE
        UUID mailUnknownBasis =
                QuoteFixtures.insertReply(
                        jdbc,
                        setup.v16(),
                        "<unknown-basis@test>",
                        "sales@v16.example",
                        "RE",
                        """
                        견적번호: V16-UNK
                        품목: 글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm)
                        수량: 2 EA
                        합계: 202,000원
                        납기: 발주 후 12일 이내 입고
                        """,
                        "QUOTE",
                        t1,
                        false,
                        null);
        UUID qUnk = quotes.open(mailUnknownBasis);
        quotes.extract(qUnk, new Quotes.ExtractRequest(null, mailUnknownBasis), QuoteFixtures.LINE);
        mvc.perform(get("/api/v1/quotes/{id}", qUnk))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("INCOMPLETE"))
                .andExpect(jsonPath("$.data.leadTimeBasis").value("UNKNOWN"))
                .andExpect(jsonPath("$.data.missingFields[0]").value("leadTimeBasis"));

        // 5) 도구 헤더 X-Pr-Line-Id 불일치 -> 404, 없으면 422
        mvc.perform(
                        post("/tools/v1/quotes/{id}/extract", q1)
                                .header("X-Pr-Line-Id", UUID.randomUUID().toString())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
        mvc.perform(
                        post("/tools/v1/quotes/{id}/extract", q1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.details[0].field").value("X-Pr-Line-Id"));

        // 6) 권한 확인: 다른 구매 담당자 -> 404, 요청자 역할 -> 403
        TempCommon.user = new CurrentUser("P99999", Set.of(Role.BUYER));
        mvc.perform(get("/api/v1/quotes/{id}", q1))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));

        TempCommon.user = new CurrentUser("M20101", Set.of(Role.REQUESTER));
        mvc.perform(get("/api/v1/quotes/{id}", q1))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
    }

    @Test
    void multiVendorLinkedMailOpensQuotePerVendorAndChecksEachVendorDeadline() throws Exception {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        var setup = QuoteFixtures.insertRfqAndThreeVendors(jdbc, now.plusDays(3));
        // v14는 기한 지남, v01과 v16은 기한 안
        jdbc.sql("UPDATE venfit.rfq_vendor SET reply_deadline = ? WHERE rfq_vendor_id = ?")
                .params(now.minusHours(2), setup.v14())
                .update();
        jdbc.sql("UPDATE venfit.rfq_vendor SET reply_deadline = ? WHERE rfq_vendor_id = ?")
                .params(now.plusHours(5), setup.v01())
                .update();

        // mail_message.rfq_vendor_id는 비고 is_late도 반대로 true지만, 각 업체의 reply_deadline으로 판정해야 한다.
        UUID sharedMail =
                QuoteFixtures.insertReply(
                        jdbc,
                        null,
                        "<multi-vendor@test>",
                        "sales@shared.example",
                        "RE: 공동 회신",
                        ITEM + "합계: 196,000원" + DELIVERY,
                        "QUOTE",
                        now,
                        true,
                        null);
        for (UUID rvId : List.of(setup.v14(), setup.v01(), setup.v16())) {
            jdbc.sql(
                            "INSERT INTO venfit.mail_message_link (tenant_id, mail_message_id, rfq_vendor_id, linked_by) VALUES (?, ?, ?, 'P20101')")
                    .params(QuoteFixtures.TENANT, sharedMail, rvId)
                    .update();
        }

        // 동시 호출해도 업체당 견적 1행씩 총 3행만 생성된다.
        List<UUID> returned =
                IntStream.range(0, 4)
                        .mapToObj(i -> CompletableFuture.supplyAsync(() -> quotes.open(sharedMail)))
                        .toList()
                        .stream()
                        .map(CompletableFuture::join)
                        .toList();
        assertThat(returned).containsOnly(returned.getFirst());

        var opened =
                jdbc.sql(
                                "SELECT quote_id, rfq_vendor_id, late_decision FROM venfit.quote WHERE mail_message_id = ?")
                        .param(sharedMail)
                        .query()
                        .listOfRows();
        assertThat(opened).hasSize(3);

        UUID q14 =
                opened.stream()
                                        .filter(r -> setup.v14().equals(r.get("rfq_vendor_id")))
                                        .findFirst()
                                        .orElseThrow()
                                        .get("quote_id")
                                instanceof UUID u
                        ? u
                        : null;
        UUID q01 =
                opened.stream()
                                        .filter(r -> setup.v01().equals(r.get("rfq_vendor_id")))
                                        .findFirst()
                                        .orElseThrow()
                                        .get("quote_id")
                                instanceof UUID u
                        ? u
                        : null;
        UUID q16 =
                opened.stream()
                                        .filter(r -> setup.v16().equals(r.get("rfq_vendor_id")))
                                        .findFirst()
                                        .orElseThrow()
                                        .get("quote_id")
                                instanceof UUID u
                        ? u
                        : null;

        assertThat(
                        opened.stream()
                                .filter(r -> setup.v14().equals(r.get("rfq_vendor_id")))
                                .findFirst()
                                .orElseThrow()
                                .get("late_decision"))
                .isEqualTo("PENDING");
        assertThat(
                        opened.stream()
                                .filter(r -> setup.v01().equals(r.get("rfq_vendor_id")))
                                .findFirst()
                                .orElseThrow()
                                .get("late_decision"))
                .isNull();
        assertThat(
                        opened.stream()
                                .filter(r -> setup.v16().equals(r.get("rfq_vendor_id")))
                                .findFirst()
                                .orElseThrow()
                                .get("late_decision"))
                .isNull();

        quotes.extract(q14, new Quotes.ExtractRequest(null, sharedMail), QuoteFixtures.LINE);
        quotes.extract(q01, new Quotes.ExtractRequest(null, sharedMail), QuoteFixtures.LINE);
        quotes.extract(q16, new Quotes.ExtractRequest(null, sharedMail), QuoteFixtures.LINE);

        // 기한 지난 v14만 PENDING/비최신, v01·v16은 최신 유효 견적
        assertThat(
                        jdbc.sql("SELECT is_latest FROM venfit.quote WHERE quote_id = ?")
                                .param(q14)
                                .query(Boolean.class)
                                .single())
                .isFalse();
        assertThat(
                        jdbc.sql("SELECT late_decision FROM venfit.quote WHERE quote_id = ?")
                                .param(q14)
                                .query(String.class)
                                .single())
                .isEqualTo("PENDING");
        assertThat(
                        jdbc.sql("SELECT is_latest FROM venfit.quote WHERE quote_id = ?")
                                .param(q01)
                                .query(Boolean.class)
                                .single())
                .isTrue();
        assertThat(
                        jdbc.sql("SELECT is_latest FROM venfit.quote WHERE quote_id = ?")
                                .param(q16)
                                .query(Boolean.class)
                                .single())
                .isTrue();
        assertThat(vendorStatus(setup.v01())).isEqualTo("QUOTED");
        assertThat(vendorStatus(setup.v16())).isEqualTo("QUOTED");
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
}
