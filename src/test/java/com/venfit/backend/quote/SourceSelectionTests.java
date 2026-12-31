package com.venfit.backend.quote;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.rfq.Documents;
import com.venfit.backend.temp.TempCommon;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** PDF가 여러 개인 회신에서 견적서를 담당자가 고른다. */
@IntegrationTest
@Import(TestQuoteSupport.class)
class SourceSelectionTests {

    private static final OffsetDateTime NOW = OffsetDateTime.now(ZoneOffset.UTC);

    @Autowired Quotes quotes;
    @Autowired QuoteComparisons comparisons;
    @Autowired FinalReviews finalReviews;
    @Autowired Documents documents;
    @Autowired JdbcClient jdbc;
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;

    UUID vendor;
    UUID license;
    UUID quotation;

    @BeforeEach
    void setUp() {
        TestQuoteSupport.reset();
        login("P20101", Role.BUYER);
        vendor = QuoteFixtures.insertRfqAndThreeVendors(jdbc, NOW.plusDays(5)).v14();
        license = rawDoc();
        quotation = rawDoc();
    }

    @AfterEach
    void restore() {
        login("P20101", Role.BUYER);
    }

    @Test
    void aQuoteWithTwoPdfsWaitsUntilTheBuyerPicksOne() {
        UUID mail =
                reply(
                        NOW,
                        blocked("단가표.xlsx"),
                        pdf("사업자등록증.pdf", license),
                        blocked("image001.png"),
                        pdf("견적서.pdf", quotation));
        UUID quote = quotes.open(mail);

        var before = quotes.detail(quote);
        assertThat(before.status()).isEqualTo("REVIEWING");
        assertThat(before.sourceSelectionRequired()).isTrue();
        assertThat(before.sourceDocId()).isNull();
        assertThat(before.sourceCandidates())
                .containsExactly(
                        new Quotes.SourceCandidate(license, "사업자등록증.pdf", 1),
                        new Quotes.SourceCandidate(quotation, "견적서.pdf", 3));
        assertThat(before.mailMessageId()).isEqualTo(mail);
        assertThat(extractTasks(quote)).isEmpty();
        assertThat(before.blockedAttachments())
                .containsExactly(new Quotes.BlockedAttachment("단가표.xlsx", "PDF 파일만 사용할 수 있습니다."));
        assertThatThrownBy(() -> extract(quote, "196,000"))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        e -> {
                            assertThat(e.code().name()).isEqualTo("VALIDATION_FAILED");
                            assertThat(e.fields()).isEmpty();
                        });
        assertThatThrownBy(() -> confirmAmount(quote)).isInstanceOf(ApiException.class);
        assertThat(state(quote)).isEqualTo("REVIEWING/false");

        var picked = select(quote, quotation);
        assertThat(picked.status()).isEqualTo(200);
        assertThat(picked.body().at("/data/rawDocId").asString()).isEqualTo(quotation.toString());
        assertThat(picked.body().at("/data/status").asString()).isEqualTo("REVIEWING");
        assertThat(quotes.detail(quote).sourceSelectionRequired()).isFalse();
        assertThat(quotes.detail(quote).sourceDocId()).isEqualTo(quotation);
        assertThat(extractTasks(quote)).containsExactly("USER_ACTION " + quotation);
        extract(quote, "196,000");
        assertThat(state(quote)).isEqualTo("VALID/true");
        assertThat(records(quote)).isEqualTo(1);

        // 같은 PDF를 다시 골라도 읽은 값을 지우지 않는다.
        assertThat(select(quote, quotation).body().at("/data/status").asString())
                .isEqualTo("VALID");
        assertThat(records(quote)).isEqualTo(1);
        assertThat(extractTasks(quote)).hasSize(1);
    }

    @Test
    void onePdfIsReadWithoutAChoiceAndBlockedFilesAreShown() {
        UUID quote = quotes.open(reply(NOW, blocked("단가표.xlsx"), pdf("견적서.pdf", quotation)));
        var shown = quotes.detail(quote);
        assertThat(shown.sourceSelectionRequired()).isFalse();
        assertThat(shown.sourceDocId()).isEqualTo(quotation);
        assertThat(shown.blockedAttachments())
                .extracting(Quotes.BlockedAttachment::name)
                .containsExactly("단가표.xlsx");
        assertThat(extractTasks(quote)).containsExactly("MAIL_RECEIVED " + quotation);
        extract(quote, "196,000");
        assertThat(state(quote)).isEqualTo("VALID/true");
    }

    @Test
    void onlyAnAllowedPdfOfTheSameReplyCanBePickedByItsBuyer() {
        UUID quote =
                quotes.open(
                        reply(
                                NOW,
                                pdf("사업자등록증.pdf", license),
                                pdf("견적서.pdf", quotation),
                                blocked("단가표.xlsx")));
        assertThat(select(quote, rawDoc()).code()).isEqualTo("422 VALIDATION_FAILED");
        assertThat(select(quote, null).code()).isEqualTo("422 VALIDATION_FAILED");
        login("P20999", Role.BUYER);
        assertThat(select(quote, quotation).code()).isEqualTo("404 NOT_FOUND");
        login("P20101", Role.REQUESTER);
        assertThat(select(quote, quotation).code()).isEqualTo("403 FORBIDDEN");
        login("P20101", Role.BUYER);
        assertThat(quotes.detail(quote).sourceDocId()).isNull();
        jdbc.sql("UPDATE venfit.rfq_vendor SET status = 'REMOVED' WHERE rfq_vendor_id = ?")
                .param(vendor)
                .update();
        assertThat(select(quote, quotation).code()).isEqualTo("422 VENDOR_NOT_ELIGIBLE");
    }

    /** 읽은 견적의 PDF를 바꾸면 값과 담당자의 보완은 앞 견적판에 남고, 새 견적판을 처음부터 읽는다. */
    @Test
    void changingThePdfKeepsWhatWasReadAndReadsANewVersion() {
        UUID first = quotes.open(reply(NOW.minusHours(2), pdf("견적서.pdf", rawDoc())));
        extract(first, "200,000");
        UUID mail = reply(NOW.minusHours(1), pdf("지난 견적서.pdf", license), pdf("견적서.pdf", quotation));
        UUID old = quotes.open(mail);
        select(old, license);
        extract(old, "210,000");
        confirmAmount(old);
        assertThat(state(first)).isEqualTo("SUPERSEDED/false");
        var before = quotes.detail(old);
        int tasks = compareTasks();

        UUID revised = replaced(old, quotation);
        assertThat(revised).isNotEqualTo(old);
        assertThat(state(old)).isEqualTo("SUPERSEDED/false");
        var kept = quotes.detail(old);
        assertThat(kept.finalAmount()).isEqualTo("196000.00");
        assertThat(kept.fieldStatus()).isEqualTo(before.fieldStatus()).containsKey("finalAmount");
        assertThat(kept.sourceLocations()).isEqualTo(before.sourceLocations()).isNotEmpty();
        assertThat(kept.sourceDocId()).isEqualTo(license);
        var started = quotes.detail(revised);
        assertThat(started.finalAmount()).isNull();
        assertThat(started.fieldStatus()).isEmpty();
        assertThat(started.sourceLocations()).isEmpty();
        assertThat(started.sourceDocId()).isEqualTo(quotation);
        assertThat(extractTasks(revised)).containsExactly("USER_ACTION " + quotation);
        assertThat(
                        jdbc.sql(
                                        "SELECT detail ->> 'prev_quote_id' FROM venfit.work_record WHERE target_id = ? AND detail ->> 'action' = 'SOURCE_SELECTED'")
                                .param(revised)
                                .query(String.class)
                                .single())
                .isEqualTo(old.toString());
        // 다시 읽는 동안은 앞 회신의 견적이 최신이되 더 늦은 회신을 읽는 중이라 견적 완료가 아니다.
        assertThat(state(first)).isEqualTo("VALID/true");
        assertThat(vendorStatus()).isEqualTo("QUOTE_REVIEW");
        assertThat(compareTasks()).isEqualTo(tasks + 1);

        extract(revised, "190,000");
        assertThat(state(revised)).isEqualTo("VALID/true");
        assertThat(state(first)).isEqualTo("SUPERSEDED/false");
        assertThat(state(old)).isEqualTo("SUPERSEDED/false");
        assertThat(vendorStatus()).isEqualTo("QUOTED");
        assertThat(compareTasks()).isEqualTo(tasks + 2);
        assertThat(quotes.open(mail)).isEqualTo(revised);
    }

    /** 같은 요청을 다시 보내면 이미 만든 견적판을 주고, 대체된 견적으로는 더 바꿀 수 없다. */
    @Test
    void aReplacedQuoteCannotBeChangedAnyMore() {
        UUID old = quotes.open(reply(NOW, pdf("사업자등록증.pdf", license), pdf("견적서.pdf", quotation)));
        select(old, license);
        extract(old, "210,000");
        UUID current = replaced(old, quotation);
        assertThat(replaced(old, quotation)).isEqualTo(current);
        assertThat(jdbc.sql("SELECT count(*) FROM venfit.quote").query(Integer.class).single())
                .isEqualTo(2);
        assertThat(select(old, license).code()).isEqualTo("422 VALIDATION_FAILED");
        assertThatThrownBy(() -> confirmAmount(old)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> extract(old, "210,000", license))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        e -> {
                            assertThat(e.code().name()).isEqualTo("VALIDATION_FAILED");
                            assertThat(e.fields()).isEmpty();
                        });
    }

    /** 같은 PDF를 겹쳐 읽는 사이 먼저 끝난 견적이 대체되면, 늦게 끝난 쪽에 대체된 값을 주지 않는다. */
    @Test
    void anOverlappingExtractionOfAReplacedQuoteIsRefused() {
        UUID old = quotes.open(reply(NOW, pdf("사업자등록증.pdf", license), pdf("견적서.pdf", quotation)));
        select(old, license);
        TestQuoteSupport.overrideExtractor =
                (mail, md) -> {
                    TestQuoteSupport.overrideExtractor = null;
                    extract(old, "210,000");
                    replaced(old, quotation);
                    return new QuoteExtractor.Extracted(null, TestQuoteSupport.parse(md, "pdf"));
                };
        assertThatThrownBy(() -> extract(old, "210,000"))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        e -> assertThat(e.code().name()).isEqualTo("VALIDATION_FAILED"));
        assertThat(state(old)).isEqualTo("SUPERSEDED/false");
    }

    /** 늦은 회신의 반영 결정은 새 견적판이 이어받고, 결정을 취소하면 밀려난 견적만 돌아온다. */
    @Test
    void theLateDecisionMovesToTheNewVersion() {
        jdbc.sql("UPDATE venfit.rfq_vendor SET reply_deadline = ? WHERE rfq_vendor_id = ?")
                .params(NOW.minusMinutes(90), vendor)
                .update();
        UUID first = quotes.open(reply(NOW.minusHours(2), pdf("견적서.pdf", rawDoc())));
        extract(first, "200,000");
        UUID old =
                quotes.open(
                        reply(
                                NOW.minusHours(1),
                                pdf("사업자등록증.pdf", license),
                                pdf("견적서.pdf", quotation)));
        select(old, license);
        extract(old, "210,000");
        decideLate(old, "ACCEPTED");
        assertThat(state(old)).isEqualTo("VALID/true");

        UUID current = replaced(old, quotation);
        assertThatThrownBy(() -> decideLate(old, "DECLINED"))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        e -> assertThat(e.code().name()).isEqualTo("VALIDATION_FAILED"));
        extract(current, "196,000");
        assertThat(state(current)).isEqualTo("VALID/true");
        assertThat(state(first)).isEqualTo("SUPERSEDED/false");

        decideLate(current, "DECLINED");
        assertThat(state(current)).isEqualTo("VALID/false");
        assertThat(state(first)).isEqualTo("VALID/true");
        assertThat(state(old)).isEqualTo("SUPERSEDED/false");
        assertThat(
                        jdbc.sql(
                                        "SELECT latest_quote_id FROM venfit.rfq_vendor WHERE rfq_vendor_id = ?")
                                .param(vendor)
                                .query(UUID.class)
                                .single())
                .isEqualTo(first);
    }

    /** 대체된 견적은 최신이 없을 때도 비교 대상이나 최초 유효 견적이 되지 않는다. */
    @Test
    void aReplacedQuoteIsNeverUsedAgain() {
        jdbc.sql("UPDATE venfit.rfq_vendor SET reply_deadline = ? WHERE rfq_vendor_id = ?")
                .params(NOW.minusMinutes(90), vendor)
                .update();
        UUID old =
                quotes.open(
                        reply(
                                NOW.minusHours(1),
                                pdf("사업자등록증.pdf", license),
                                pdf("견적서.pdf", quotation)));
        select(old, license);
        extract(old, "210,000");
        decideLate(old, "ACCEPTED");
        UUID current = replaced(old, quotation);
        assertThat(
                        jdbc.sql(
                                        "SELECT count(*) FROM venfit.rfq_vendor WHERE latest_quote_id IS NOT NULL OR first_valid_quote_id IS NOT NULL")
                                .query(Integer.class)
                                .single())
                .isZero();
        extract(current, "196,000");
        decideLate(current, "DECLINED");
        assertThat(state(old)).isEqualTo("SUPERSEDED/false");
        assertThat(
                        jdbc.sql(
                                        "SELECT count(*) FROM venfit.rfq_vendor WHERE latest_quote_id IS NOT NULL OR first_valid_quote_id IS NOT NULL")
                                .query(Integer.class)
                                .single())
                .isZero();
        assertThat(comparisons.activeQuoteByVendor(QuoteFixtures.LINE).get(vendor)).isNull();
    }

    /** 추출하는 사이에 다른 PDF로 바꾸면 앞 PDF에서 읽은 값도 실패도 남기지 않는다. */
    @Test
    void whatWasReadFromThePreviousPdfIsNotSaved() {
        UUID quote = quotes.open(reply(NOW, pdf("사업자등록증.pdf", license), pdf("견적서.pdf", quotation)));
        select(quote, license);
        TestQuoteSupport.overrideExtractor =
                (mail, md) -> {
                    quotes.selectSource(quote, new Quotes.SourceSelectionRequest(quotation));
                    return new QuoteExtractor.Extracted(null, TestQuoteSupport.parse(md, "pdf"));
                };
        assertThatThrownBy(() -> extract(quote, "210,000")).isInstanceOf(ApiException.class);
        assertThat(state(quote)).isEqualTo("REVIEWING/false");

        TestQuoteSupport.overrideExtractor =
                (mail, md) -> {
                    quotes.selectSource(quote, new Quotes.SourceSelectionRequest(license));
                    throw new IllegalStateException("읽기 실패");
                };
        assertThatThrownBy(() -> extract(quote, "196,000"))
                .isInstanceOf(ResponseStatusException.class);
        assertThat(state(quote)).isEqualTo("REVIEWING/false");
    }

    /** 추출하는 사이에 다른 PDF로 바뀌고 그 추출이 먼저 끝나도, 앞 PDF의 요청은 새 PDF의 값을 받지 않는다. */
    @Test
    void theRequestForThePreviousPdfDoesNotGetTheNewValues() {
        UUID quote = quotes.open(reply(NOW, pdf("사업자등록증.pdf", license), pdf("견적서.pdf", quotation)));
        select(quote, license);
        TestQuoteSupport.overrideExtractor =
                (mail, md) -> {
                    TestQuoteSupport.overrideExtractor = null;
                    select(quote, quotation);
                    extract(quote, "196,000");
                    return new QuoteExtractor.Extracted(null, TestQuoteSupport.parse(md, "pdf"));
                };
        assertThatThrownBy(() -> extract(quote, "210,000"))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        e -> {
                            assertThat(e.code().name()).isEqualTo("VALIDATION_FAILED");
                            assertThat(e.details()).containsExactly("rawDocId");
                        });
        assertThat(quotes.detail(quote).finalAmount()).isEqualTo("196000.00");
        assertThat(state(quote)).isEqualTo("VALID/true");
    }

    @Test
    void aStoredMarkdownFailureDoesNotPointAtTheBodyReference() {
        UUID quote = quotes.open(reply(NOW, pdf("견적서.pdf", license)));
        UUID markdown = documents.addMarkdown(license, "한 줄");
        jdbc.sql(
                        "UPDATE venfit.quote SET md_raw_doc_id = ?, convert_status = 'PENDING' WHERE quote_id = ?")
                .params(markdown, quote)
                .update();
        assertThatThrownBy(() -> extract(quote, "210,000"))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        e -> {
                            assertThat(e.code().name()).isEqualTo("VALIDATION_FAILED");
                            assertThat(e.fields()).isEmpty();
                        });
    }

    @Test
    void aConcurrentPdfChangeWithoutAnInputPdfHasNoField() {
        UUID quote = quotes.open(reply(NOW, pdf("견적서.pdf", license)));
        TestQuoteSupport.overrideExtractor =
                (mail, md) -> {
                    jdbc.sql("UPDATE venfit.quote SET raw_doc_id = ? WHERE quote_id = ?")
                            .params(quotation, quote)
                            .update();
                    return new QuoteExtractor.Extracted(null, TestQuoteSupport.parse(md, "pdf"));
                };
        assertThatThrownBy(() -> extract(quote, "210,000", null))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        e -> {
                            assertThat(e.code().name()).isEqualTo("VALIDATION_FAILED");
                            assertThat(e.fields()).isEmpty();
                        });
    }

    /** 추출에 실패하면 PDF가 하나뿐이어도 같은 PDF를 다시 골라 읽게 할 수 있다. */
    @Test
    void aFailedPdfCanBePickedAgain() {
        UUID quote = quotes.open(reply(NOW, pdf("견적서.pdf", quotation)));
        TestQuoteSupport.overrideExtractor =
                (mail, md) -> {
                    throw new IllegalStateException("읽기 실패");
                };
        assertThatThrownBy(() -> extract(quote, "196,000"))
                .isInstanceOf(ResponseStatusException.class);
        assertThat(state(quote)).isEqualTo("EXTRACT_FAILED/false");

        assertThat(select(quote, quotation).body().at("/data/status").asString())
                .isEqualTo("REVIEWING");
        assertThat(select(quote, quotation).body().at("/data/status").asString())
                .isEqualTo("REVIEWING");
        assertThat(extractTasks(quote))
                .containsExactly("MAIL_RECEIVED " + quotation, "USER_ACTION " + quotation);
        TestQuoteSupport.overrideExtractor = null;
        extract(quote, "196,000");
        assertThat(state(quote)).isEqualTo("VALID/true");
    }

    /** PDF를 바꾼 뒤에 앞 PDF의 추출 작업이 늦게 끝나도 바뀐 PDF의 값이 되지 않는다. */
    @Test
    void aLateResultOfThePreviousPdfIsRefused() {
        UUID quote = quotes.open(reply(NOW, pdf("사업자등록증.pdf", license), pdf("견적서.pdf", quotation)));
        select(quote, license);
        select(quote, quotation);
        assertThat(extractTasks(quote))
                .containsExactly("USER_ACTION " + license, "USER_ACTION " + quotation);
        for (UUID read : Arrays.asList(license, null)) {
            assertThatThrownBy(() -> extract(quote, "210,000", read))
                    .isInstanceOfSatisfying(
                            ApiException.class,
                            e -> {
                                assertThat(e.code().name()).isEqualTo("VALIDATION_FAILED");
                                assertThat(e.details()).containsExactly("rawDocId");
                            });
            assertThat(state(quote)).isEqualTo("REVIEWING/false");
        }
        extract(quote, "196,000", quotation);
        assertThat(quotes.detail(quote).finalAmount()).isEqualTo("196000.00");
        for (UUID read : Arrays.asList(license, null)) {
            assertThatThrownBy(() -> extract(quote, "210,000", read))
                    .isInstanceOfSatisfying(
                            ApiException.class,
                            e -> assertThat(e.code().name()).isEqualTo("VALIDATION_FAILED"));
        }
    }

    /** 고르기를 기다리는 동안은 읽지 못한 견적이 아니고, 고른 뒤 1시간이 지나야 읽지 못한 견적이다. */
    @Test
    void waitingForTheBuyerIsNotUnreadable() {
        UUID first = quotes.open(reply(NOW.minusHours(3), pdf("견적서.pdf", rawDoc())));
        extract(first, "200,000");
        UUID waiting =
                quotes.open(
                        reply(
                                NOW.minusHours(2),
                                pdf("사업자등록증.pdf", license),
                                pdf("견적서.pdf", quotation)));
        jdbc.sql(
                        "UPDATE venfit.quote SET created_at = now() - interval '2 hours' WHERE quote_id = ?")
                .param(waiting)
                .update();
        var confirm = new Quotes.ConfirmLatestQuoteRequest(first, "원문 확인");
        assertThatThrownBy(() -> quotes.confirmLatestQuote(vendor, confirm))
                .isInstanceOf(ApiException.class);
        select(waiting, quotation);
        assertThatThrownBy(() -> quotes.confirmLatestQuote(vendor, confirm))
                .isInstanceOf(ApiException.class);
        assertThat(state(waiting)).isEqualTo("REVIEWING/false");

        jdbc.sql(
                        "UPDATE venfit.work_record SET created_at = now() - interval '61 minutes' WHERE target_id = ?")
                .param(waiting)
                .update();
        quotes.confirmLatestQuote(vendor, confirm);
        assertThat(state(waiting)).isEqualTo("SUPERSEDED/false");
    }

    @Test
    void aQuoteUsedInAFinalReviewKeepsItsPdf() {
        UUID used =
                quotes.open(
                        reply(
                                NOW.minusHours(1),
                                pdf("사업자등록증.pdf", license),
                                pdf("견적서.pdf", quotation)));
        select(used, quotation);
        extract(used, "196,000");
        var comparison =
                comparisons.compareForBuyer(
                        QuoteFixtures.LINE,
                        new QuoteComparisons.CompareRequest(LocalDate.of(2027, 1, 1), null));
        finalReviews.createForBuyer(
                QuoteFixtures.LINE,
                UUID.randomUUID().toString().replace("-", ""),
                new FinalReviews.FinalReviewRequest(
                        comparison.quoteComparisonId(),
                        new FinalReviews.EarlyDecisionInput("먼저 결정")));
        assertThat(select(used, license).code()).isEqualTo("409 SOURCE_SELECTION_LOCKED");
        assertThat(state(used)).isEqualTo("VALID/true");

        // 고르지 않아 빠진 채로 최종 검토에 올라간 견적은 고를 수 있다.
        jdbc.sql("UPDATE venfit.quote_comparison_row SET inclusion = 'HOLD' WHERE quote_id = ?")
                .param(used)
                .update();
        assertThat(select(used, license).status()).isEqualTo(200);
    }

    private record Response(int status, JsonNode body) {
        String code() {
            return status + " " + body.at("/error/code").asString();
        }
    }

    private Response select(UUID quote, UUID rawDocId) {
        try {
            var response =
                    mvc.perform(
                                    put("/api/v1/quotes/{id}/source-selection", quote)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(
                                                    rawDocId == null
                                                            ? "{}"
                                                            : json.writeValueAsString(
                                                                    Map.of("rawDocId", rawDocId))))
                            .andReturn()
                            .getResponse();
            return new Response(
                    response.getStatus(),
                    json.readTree(response.getContentAsString(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 다른 PDF를 고르고 지금 쓰는 견적판을 받는다. */
    private UUID replaced(UUID quote, UUID rawDocId) {
        var picked = select(quote, rawDocId);
        assertThat(picked.status()).isEqualTo(200);
        return UUID.fromString(picked.body().at("/data/quoteId").asString());
    }

    private void decideLate(UUID quote, String decision) {
        quotes.decideLate(
                quote,
                UUID.randomUUID().toString().replace("-", ""),
                new Quotes.LateDecisionRequest(decision, "담당자 확인"));
    }

    private void extract(UUID quote, String amount) {
        extract(quote, amount, quotes.detail(quote).sourceDocId());
    }

    private void extract(UUID quote, String amount, UUID read) {
        quotes.extract(
                quote,
                new Quotes.ExtractRequest(
                        """
                        견적번호: Q-1
                        품목: 글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm)
                        수량: 2 EA
                        합계: %s원
                        납기: 발주 후 9일 이내 입고 (달력일 기준)
                        """
                                .formatted(amount),
                        null,
                        read),
                QuoteFixtures.LINE);
    }

    private void confirmAmount(UUID quote) {
        quotes.patchFields(
                quote,
                new Quotes.PatchFieldsRequest(
                        List.of(
                                new Quotes.FieldPatch(
                                        "finalAmount", "BUYER_CONFIRMED", 196000, "원문 확인"))));
    }

    private UUID reply(OffsetDateTime receivedAt, String... attachments) {
        return QuoteFixtures.insertReply(
                jdbc,
                vendor,
                "<" + UUID.randomUUID() + "@test>",
                "sales@v14.example",
                "RE",
                "견적서 첨부드립니다.",
                "QUOTE",
                receivedAt,
                false,
                Arrays.stream(attachments).collect(Collectors.joining(",", "[", "]")));
    }

    /** 회신 수집(MailText)이 저장하는 모양 */
    private static String pdf(String name, UUID rawDocId) {
        return "{\"name\":\"%s\",\"scanStatus\":\"ALLOWED\",\"allowed\":true,\"blockedReason\":null,\"rawDocId\":\"%s\"}"
                .formatted(name, rawDocId);
    }

    private static String blocked(String name) {
        return "{\"name\":\"%s\",\"scanStatus\":\"BLOCKED\",\"allowed\":false,\"blockedReason\":\"PDF 파일만 사용할 수 있습니다.\"}"
                .formatted(name);
    }

    private UUID rawDoc() {
        String key = UUID.randomUUID().toString();
        return jdbc.sql(
                        "INSERT INTO venfit.raw_doc (tenant_id, document_key, storage_ref, sha256, captured_at) VALUES (?, ?, ?, ?, now()) RETURNING raw_doc_id")
                .params(QuoteFixtures.TENANT, key, key, "0".repeat(64))
                .query(UUID.class)
                .single();
    }

    private String state(UUID quote) {
        return jdbc.sql("SELECT status || '/' || is_latest FROM venfit.quote WHERE quote_id = ?")
                .param(quote)
                .query(String.class)
                .single();
    }

    private String vendorStatus() {
        return jdbc.sql("SELECT status FROM venfit.rfq_vendor WHERE rfq_vendor_id = ?")
                .param(vendor)
                .query(String.class)
                .single();
    }

    private int compareTasks() {
        return jdbc.sql("SELECT count(*) FROM venfit.task_run WHERE task = 'QUOTE_COMPARE'")
                .query(Integer.class)
                .single();
    }

    private List<String> extractTasks(UUID quote) {
        return jdbc.sql(
                        """
                        SELECT start_kind || ' ' || (payload ->> 'rawDocId') FROM venfit.task_run
                        WHERE task = 'QUOTE_EXTRACT' AND payload ->> 'quoteId' = ? AND purchase_request_line_id = ? ORDER BY created_at\
                        """)
                .params(quote.toString(), QuoteFixtures.LINE)
                .query(String.class)
                .list();
    }

    private int records(UUID quote) {
        return jdbc.sql(
                        "SELECT count(*) FROM venfit.work_record WHERE target_id = ? AND detail ->> 'action' = 'SOURCE_SELECTED'")
                .param(quote)
                .query(Integer.class)
                .single();
    }

    private static void login(String empNo, Role... roles) {
        TempCommon.user = new CurrentUser(empNo, Set.of(roles));
    }
}
