package com.venfit.backend.quote;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.rfq.Documents;
import com.venfit.backend.temp.TempCommon;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

/** 등록된 추출 작업을 실제로 돌려 변환본 저장과 견적값까지 본다. */
@IntegrationTest
@Import(TestQuoteSupport.class)
class QuoteExtractionsTests {

    private static final String MARKDOWN =
            """
            견적번호: Q-1
            품목: 글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm)
            수량: 2 EA
            합계: 196,000원
            납기: 발주 후 9일 이내 입고 (달력일 기준)
            """;

    @Autowired Quotes quotes;
    @Autowired QuoteSupport support;
    @Autowired QuoteExtractor extractor;
    @Autowired Documents documents;
    @Autowired JdbcClient jdbc;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ObjectProvider<QuoteExtractions> bean;

    @Value("${venfit.files.dir:/tmp/venfit}")
    Path files;

    UUID vendor;

    @BeforeEach
    void setUp() {
        TestQuoteSupport.reset();
        TempCommon.user = new CurrentUser("P20101", Set.of(Role.BUYER));
        vendor =
                QuoteFixtures.insertRfqAndThreeVendors(
                                jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5))
                        .v14();
    }

    @Test
    void aReceivedPdfIsConvertedStoredAndRead() throws Exception {
        assertThat(bean.getIfAvailable()).as("기본은 꺼짐").isNull();
        UUID quote = quotes.open(reply(pdf("견적서")));
        var extractions =
                with(content ->
                        Optional.of(MARKDOWN + new String(content, StandardCharsets.UTF_8)));

        assertThat(extractions.runNext()).isTrue();

        assertThat(quotes.detail(quote).finalAmount()).isEqualTo("196000.00");
        assertThat(state(quote)).isEqualTo("VALID/CONVERTED DONE/1");
        UUID stored =
                jdbc.sql("SELECT md_raw_doc_id FROM venfit.quote WHERE quote_id = ?")
                        .param(quote)
                        .query(UUID.class)
                        .single();
        assertThat(new String(documents.content(stored), StandardCharsets.UTF_8))
                .isEqualTo(MARKDOWN + "견적서");
        assertThat(extractions.runNext()).isFalse();
    }

    /** 변환을 마친 뒤 추출만 실패하면 저장한 변환본으로 다시 하고, 5번 실패하면 담당자에게 넘긴다. */
    @Test
    void aFailedReadIsRetriedWithTheStoredConversionUpToTheLimit() throws Exception {
        UUID quote = quotes.open(reply(pdf("견적서")));
        var converted = new AtomicInteger();
        var extractions =
                with(content -> {
                    converted.incrementAndGet();
                    return Optional.of(MARKDOWN);
                });
        TestQuoteSupport.overrideExtractor =
                (mail, md) -> {
                    throw new IllegalStateException("모델 응답 없음");
                };
        extractions.runNext();
        assertThat(state(quote)).isEqualTo("EXTRACT_FAILED/CONVERTED PENDING/1");
        assertThat(QuoteFixtures.validationAlerts(jdbc, quote)).containsExactly("HUMAN_REVIEW");
        assertThat(extractions.runNext()).as("5분이 지나야 다시 한다").isFalse();

        TestQuoteSupport.overrideExtractor = null;
        later();
        extractions.runNext();
        assertThat(state(quote)).isEqualTo("VALID/CONVERTED DONE/2");
        assertThat(converted).hasValue(1);

        UUID other = quotes.open(reply(pdf("다음 견적서")));
        var down =
                with(content -> {
                    throw new IllegalStateException("변환 서버 없음");
                });
        for (int i = 0; i < 5; i++) {
            assertThat(down.runNext()).isTrue();
            later();
        }
        assertThat(state(other)).isEqualTo("EXTRACT_FAILED/FAILED FAILED/5");
        assertThat(down.runNext()).isFalse();
    }

    @Test
    void anUnreadablePdfIsHandedToTheBuyerAtOnce() throws Exception {
        UUID quote = quotes.open(reply(pdf("깨진 견적서")));
        with(content -> Optional.empty()).runNext();
        assertThat(state(quote)).isEqualTo("EXTRACT_FAILED/FAILED FAILED/1");
    }

    /** 변환하는 사이 담당자가 다른 PDF를 고르면 앞 PDF의 변환본과 실패를 새 PDF에 남기지 않는다. */
    @Test
    void aPdfChangedWhileConvertingKeepsTheNewChoice() throws Exception {
        UUID license = pdf("사업자등록증");
        UUID quotation = pdf("견적서");
        UUID quote = quotes.open(reply(license, quotation));
        quotes.selectSource(quote, new Quotes.SourceSelectionRequest(license));
        with(
                        content -> {
                            quotes.selectSource(
                                    quote, new Quotes.SourceSelectionRequest(quotation));
                            return Optional.of(MARKDOWN);
                        })
                .runNext();
        assertThat(
                        jdbc.sql(
                                        "SELECT status || '/' || convert_status || '/' || (md_raw_doc_id IS NULL) FROM venfit.quote WHERE quote_id = ?")
                                .param(quote)
                                .query(String.class)
                                .single())
                .isEqualTo("REVIEWING/PENDING/true");
        assertThat(conversions(license)).as("쓰이지 않을 변환본").isZero();

        with(content -> Optional.of(MARKDOWN)).runNext();
        assertThat(quotes.detail(quote).finalAmount()).isEqualTo("196000.00");
        assertThatThrownBy(() ->
                        quotes.extract(
                                quote,
                                new Quotes.ExtractRequest(null, null, license),
                                QuoteFixtures.LINE))
                .isInstanceOf(ApiException.class);
    }

    /** 다시 읽는 동안 같은 PDF를 또 골라도 변환본 연결이 남는다. */
    @Test
    void choosingTheSamePdfWhileReadingKeepsTheConversion() throws Exception {
        UUID pdf = pdf("견적서");
        UUID quote = quotes.open(reply(pdf));
        TestQuoteSupport.overrideExtractor =
                (mail, md) -> {
                    throw new IllegalStateException("모델 응답 없음");
                };
        var extractions = with(content -> Optional.of(MARKDOWN));
        extractions.runNext();
        TestQuoteSupport.overrideExtractor =
                (mail, md) -> {
                    quotes.selectSource(quote, new Quotes.SourceSelectionRequest(pdf));
                    return new QuoteExtractor.Extracted(null, TestQuoteSupport.parse(md, "pdf"));
                };
        later();
        extractions.runNext();
        assertThat(
                        jdbc.sql(
                                        "SELECT status || '/' || (md_raw_doc_id IS NOT NULL) FROM venfit.quote WHERE quote_id = ?")
                                .param(quote)
                                .query(String.class)
                                .single())
                .isEqualTo("VALID/true");
    }

    /** 저장한 변환본이 있으면 에이전트가 보낸 저장 위치를 원문으로 읽지 않는다. */
    @Test
    void theStoredConversionWinsOverTheRequest() throws Exception {
        UUID pdf = pdf("견적서");
        UUID quote = quotes.open(reply(pdf));
        TestQuoteSupport.overrideExtractor =
                (mail, md) -> {
                    throw new IllegalStateException("모델 응답 없음");
                };
        with(content -> Optional.of(MARKDOWN)).runNext();
        TestQuoteSupport.overrideExtractor = null;
        quotes.extract(
                quote, new Quotes.ExtractRequest("s3://bucket/key", null, pdf), QuoteFixtures.LINE);
        assertThat(quotes.detail(quote).finalAmount()).isEqualTo("196000.00");
    }

    /** 멈춘 작업은 15분 뒤 다시 가져오고, 늦게 끝난 앞 시도는 새 시도의 결과를 바꾸지 않는다. */
    @Test
    void anAbandonedTaskIsTakenOver() throws Exception {
        UUID quote = quotes.open(reply(pdf("견적서")));
        var next = with(content -> Optional.of(MARKDOWN));
        with(
                        content -> {
                            assertThat(next.runNext()).isFalse();
                            running("16 minutes", 1);
                            assertThat(next.runNext()).isTrue();
                            throw new IllegalStateException("늦은 실패");
                        })
                .runNext();
        assertThat(state(quote)).isEqualTo("VALID/CONVERTED DONE/2");

        UUID lost = quotes.open(reply(pdf("다음 견적서")));
        jdbc.sql(
                        "UPDATE venfit.task_run SET status = 'RUNNING' WHERE status = 'PENDING' AND task = 'QUOTE_EXTRACT'")
                .update();
        running("16 minutes", 5);
        assertThat(next.runNext()).isTrue();
        assertThat(state(lost)).isEqualTo("EXTRACT_FAILED/FAILED FAILED/6");
    }

    /** 다시 가져간 시도가 읽는 동안 앞 시도가 끝나도 견적 상태와 변환본을 바꾸지 않는다. */
    @Test
    void aLateAttemptLeavesTheQuoteToTheNewOne() throws Exception {
        UUID pdf = pdf("견적서");
        UUID quote = quotes.open(reply(pdf));
        with(
                        content -> {
                            running("0 minutes", 2);
                            return Optional.empty();
                        })
                .runNext();
        assertThat(state(quote)).isEqualTo("REVIEWING/PENDING RUNNING/2");

        running("16 minutes", 2);
        with(
                        content -> {
                            running("0 minutes", 4);
                            return Optional.of(MARKDOWN);
                        })
                .runNext();
        assertThat(state(quote)).isEqualTo("REVIEWING/PENDING RUNNING/4");
        assertThat(conversions(pdf)).isZero();

        running("16 minutes", 1);
        TestQuoteSupport.overrideExtractor =
                (mail, md) -> {
                    running("0 minutes", 3);
                    throw new IllegalStateException("모델 응답 없음");
                };
        with(content -> Optional.of(MARKDOWN)).runNext();
        assertThat(state(quote)).isEqualTo("REVIEWING/CONVERTED RUNNING/3");
    }

    /** 마지막 시도가 값을 저장한 직후 프로세스가 끝났으면 실패가 아니라 완료로 끝낸다. */
    @Test
    void aSavedLastAttemptIsFinishedAsDone() throws Exception {
        UUID quote = quotes.open(reply(pdf("견적서")));
        with(content -> Optional.of(MARKDOWN)).runNext();
        jdbc.sql("UPDATE venfit.task_run SET status = 'RUNNING' WHERE task = 'QUOTE_EXTRACT'")
                .update();
        running("16 minutes", 5);
        TestQuoteSupport.overrideExtractor =
                (mail, md) -> {
                    throw new AssertionError("다시 부르지 않는다");
                };
        assertThat(with(content -> Optional.empty()).runNext()).isTrue();
        assertThat(state(quote)).isEqualTo("VALID/CONVERTED DONE/6");
    }

    @Test
    void aLineClosedWhileReadingGetsNoValues() throws Exception {
        UUID quote = quotes.open(reply(pdf("견적서")));
        TestQuoteSupport.overrideExtractor =
                (mail, md) -> {
                    jdbc.sql(
                                    "UPDATE venfit.purchase_request_line SET closed_at = now(), closed_reason = 'LINE_DELETED' WHERE purchase_request_line_id = ?")
                            .param(QuoteFixtures.LINE)
                            .update();
                    return new QuoteExtractor.Extracted(null, TestQuoteSupport.parse(md, "pdf"));
                };
        with(content -> Optional.of(MARKDOWN)).runNext();
        assertThat(state(quote)).isEqualTo("REVIEWING/CONVERTED FAILED/1");
        assertThat(
                        jdbc.sql(
                                        "SELECT final_amount IS NULL AND NOT EXISTS (SELECT 1 FROM venfit.task_run WHERE task = 'QUOTE_COMPARE') FROM venfit.quote WHERE quote_id = ?")
                                .param(quote)
                                .query(Boolean.class)
                                .single())
                .isTrue();
    }

    /** 이 PDF의 변환본으로 저장한 자료와 파일 수 */
    private long conversions(UUID pdf) throws Exception {
        String key =
                jdbc.sql("SELECT storage_ref FROM venfit.raw_doc WHERE raw_doc_id = ?")
                                .param(pdf)
                                .query(String.class)
                                .single()
                        + "-md-";
        try (var saved = Files.list(files)) {
            return saved.filter(f -> f.getFileName().toString().startsWith(key)).count()
                    + jdbc.sql(
                                    "SELECT count(*) FROM venfit.raw_doc WHERE starts_with(document_key, ?)")
                            .param(key)
                            .query(Long.class)
                            .single();
        }
    }

    /** 보류 중에도 추출까지는 하고(E-04), 끝난 품목행은 읽지 않고 작업을 끝낸다. */
    @Test
    void aHeldLineIsReadButAClosedOneIsNot() throws Exception {
        jdbc.sql(
                        """
                        INSERT INTO venfit.work_record (tenant_id, purchase_request_id, purchase_request_line_id, kind, actor_kind)
                        SELECT tenant_id, purchase_request_id, purchase_request_line_id, 'HOLD', 'USER' FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?\
                        """)
                .param(QuoteFixtures.LINE)
                .update();
        UUID quote = quotes.open(reply(pdf("견적서")));
        var extractions = with(content -> Optional.of(MARKDOWN));
        assertThat(extractions.runNext()).isTrue();
        assertThat(state(quote)).isEqualTo("VALID/CONVERTED DONE/1");
        UUID closed = quotes.open(reply(pdf("다음 견적서")));
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET closed_at = now(), closed_reason = 'LINE_DELETED'")
                .update();
        TestQuoteSupport.overrideExtractor =
                (mail, md) -> {
                    throw new AssertionError("닫힌 품목행은 추출하지 않는다");
                };
        var failOnConvert =
                with(content -> {
                    throw new AssertionError("닫힌 품목행은 변환하지 않는다");
                });
        assertThat(failOnConvert.runNext()).isTrue();
        assertThat(state(closed)).isEqualTo("REVIEWING/PENDING FAILED/1");
        assertThat(reason(closed)).isEqualTo("LINE_CLOSED");
        assertThat(failOnConvert.runNext()).isFalse();
    }

    /** 닫힌 품목행의 남은 작업은 변환·추출 없이 끝내고, 이미 값을 저장한 견적은 완료로 끝낸다. */
    @Test
    void closedLineTasksFinishWithoutReading() throws Exception {
        UUID saved = quotes.open(reply(pdf("이미 읽은 견적서")));
        with(content -> Optional.of(MARKDOWN)).runNext();

        UUID retryPending = quotes.open(reply(pdf("재시도 대기 견적서")));
        TestQuoteSupport.overrideExtractor =
                (mail, md) -> {
                    throw new IllegalStateException("모델 응답 없음");
                };
        with(content -> Optional.of(MARKDOWN)).runNext();
        later();

        UUID stuck = quotes.open(reply(pdf("멈춘 견적서")));
        jdbc.sql(
                        "UPDATE venfit.task_run SET status = 'RUNNING' WHERE task = 'QUOTE_EXTRACT' AND (status = 'DONE' OR attempt_count = 0)")
                .update();
        running("16 minutes", 5);

        UUID pending = quotes.open(reply(pdf("대기 견적서")));
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET closed_at = now(), closed_reason = 'LINE_DELETED'")
                .update();

        TestQuoteSupport.overrideExtractor =
                (mail, md) -> {
                    throw new AssertionError("닫힌 품목행은 추출하지 않는다");
                };
        var extractions =
                with(content -> {
                    throw new AssertionError("닫힌 품목행은 변환하지 않는다");
                });

        assertThat(extractions.runNext()).isTrue();
        assertThat(extractions.runNext()).isTrue();
        assertThat(extractions.runNext()).isTrue();
        assertThat(extractions.runNext()).isTrue();
        assertThat(extractions.runNext()).isFalse();

        assertThat(state(saved)).isEqualTo("VALID/CONVERTED DONE/6");
        assertThat(state(stuck)).isEqualTo("REVIEWING/PENDING FAILED/6");
        assertThat(reason(stuck)).isEqualTo("LINE_CLOSED");
        assertThat(state(retryPending)).isEqualTo("EXTRACT_FAILED/CONVERTED FAILED/2");
        assertThat(reason(retryPending)).isEqualTo("LINE_CLOSED");
        assertThat(state(pending)).isEqualTo("REVIEWING/PENDING FAILED/1");
        assertThat(reason(pending)).isEqualTo("LINE_CLOSED");
    }

    /** 첨부 없이 본문에만 적은 견적은 변환 없이 본문만 읽는다(E-04, R-04). */
    @Test
    void aQuoteWrittenInTheMailIsReadWithoutConversion() {
        UUID quote = quotes.open(mailOnly(MARKDOWN));
        var markdown = new java.util.ArrayList<String>();
        TestQuoteSupport.overrideExtractor =
                (mail, md) -> {
                    markdown.add(md);
                    return new QuoteExtractor.Extracted(TestQuoteSupport.parse(mail, "mail"), null);
                };
        var extractions = with(NO_PDF);

        assertThat(extractions.runNext()).isTrue();

        assertThat(markdown).containsExactly((String) null);
        assertThat(quotes.detail(quote).finalAmount()).isEqualTo("196000.00");
        assertThat(state(quote)).isEqualTo("VALID/CONVERTED DONE/1");
        assertThat(extractions.runNext()).isFalse();
    }

    @Test
    void mailWithoutTextOrWithABlockedOrUnchosenAttachmentIsNotRead() throws Exception {
        quotes.open(mailOnly(" \n"));
        quotes.open(
                reply(
                        MARKDOWN,
                        "[{\"name\":\"견적서.xlsx\",\"scanStatus\":\"BLOCKED\",\"allowed\":false}]"));
        quotes.open(reply(pdf("사업자등록증"), pdf("견적서")));
        quotes.enqueueUnreadMails();
        assertThat(extractTasks()).isZero();
    }

    /** 본문만 있는 견적을 끝내 읽지 못하면 담당자가 원문을 보고 값을 채운다(U-127). 변환에 실패한 것으로 남기지 않는다. */
    @Test
    void theBuyerFillsInAMailThatCouldNotBeRead() throws Exception {
        UUID quote = quotes.open(mailOnly(MARKDOWN));
        TestQuoteSupport.overrideExtractor =
                (mail, md) -> {
                    throw new IllegalStateException("모델 응답 없음");
                };
        var extractions = with(NO_PDF);
        extractions.runNext();
        assertThat(state(quote)).isEqualTo("REVIEWING/CONVERTED PENDING/1");
        for (int i = 1; i < 5; i++) {
            later();
            assertThat(extractions.runNext()).isTrue();
        }
        assertThat(state(quote)).isEqualTo("EXTRACT_FAILED/CONVERTED FAILED/5");
        assertThat(QuoteFixtures.validationAlerts(jdbc, quote)).containsExactly("HUMAN_REVIEW");

        assertThatThrownBy(() -> quotes.patchFields(quote, fields("MISMATCH")))
                .isInstanceOf(ApiException.class);
        assertThat(quotes.patchFields(quote, fields("BUYER_CONFIRMED")).status())
                .isEqualTo("VALID");

        UUID unreadPdf = quotes.open(reply(pdf("깨진 견적서")));
        with(content -> Optional.empty()).runNext();
        assertThatThrownBy(() -> quotes.patchFields(unreadPdf, fields("BUYER_CONFIRMED")))
                .as("PDF를 읽지 못했으면 PDF를 다시 고른다(U-146)")
                .isInstanceOf(ApiException.class);
    }

    /** 모델 사용 한도로 멈춘 본문 견적도 담당자에게 넘긴다. */
    @Test
    void aMailStoppedByTheModelLimitIsHandedToTheBuyer() {
        UUID quote = quotes.open(mailOnly(MARKDOWN));
        UUID task =
                jdbc.sql(
                                "UPDATE venfit.task_run SET status = 'STOPPED', stop_reason = 'TOKEN_LIMIT', ended_at = now() WHERE task = 'QUOTE_EXTRACT' RETURNING task_run_id")
                        .query(UUID.class)
                        .single();
        QuoteSupport.stopExtraction(jdbc, QuoteFixtures.TENANT, task);
        assertThat(state(quote)).isEqualTo("EXTRACT_FAILED/CONVERTED STOPPED/0");
    }

    /** 작업 없이 멈춰 있던 본문 견적은 서버가 뜰 때 한 번만 등록한다. */
    @Test
    void mailsLeftUnreadAreEnqueuedOnce() {
        UUID stuck = quotes.open(mailOnly(MARKDOWN));
        UUID replaced = quotes.open(mailOnly(MARKDOWN));
        jdbc.sql("DELETE FROM venfit.task_run WHERE task = 'QUOTE_EXTRACT'").update();
        jdbc.sql("UPDATE venfit.quote SET status = 'SUPERSEDED' WHERE quote_id = ?")
                .param(replaced)
                .update();

        var extractions = with(NO_PDF);
        extractions.enqueueUnreadMails();
        extractions.enqueueUnreadMails();

        assertThat(extractTasks()).isEqualTo(1);
        assertThat(extractions.runNext()).isTrue();
        assertThat(state(stuck)).isEqualTo("VALID/CONVERTED DONE/1");
        extractions.enqueueUnreadMails();
        assertThat(extractTasks()).isEqualTo(1);
    }

    private static final QuoteConverter NO_PDF =
            content -> {
                throw new AssertionError("PDF가 없으면 변환하지 않는다");
            };

    private static Quotes.PatchFieldsRequest fields(String status) {
        return new Quotes.PatchFieldsRequest(
                java.util.Map.<String, Object>of(
                                "itemMatch",
                                true,
                                "quotedQty",
                                2,
                                "uom",
                                "EA",
                                "finalAmount",
                                196000,
                                "deliveryDate",
                                "2027-01-20")
                        .entrySet()
                        .stream()
                        .map(e ->
                                new Quotes.FieldPatch(
                                        e.getKey(),
                                        status,
                                        "MISMATCH".equals(status) ? null : e.getValue(),
                                        "메일 본문 확인"))
                        .toList());
    }

    private long extractTasks() {
        return jdbc.sql("SELECT count(*) FROM venfit.task_run WHERE task = 'QUOTE_EXTRACT'")
                .query(Long.class)
                .single();
    }

    private String reason(UUID quote) {
        return jdbc.sql(
                        "SELECT result ->> 'reason' FROM venfit.task_run WHERE task = 'QUOTE_EXTRACT' AND payload ->> 'quoteId' = ?")
                .param(quote.toString())
                .query(String.class)
                .single();
    }

    private void running(String age, int attempts) {
        jdbc.sql(
                        "UPDATE venfit.task_run SET updated_at = now() - ?::interval, attempt_count = ? WHERE status = 'RUNNING' AND task = 'QUOTE_EXTRACT'")
                .params(age, attempts)
                .update();
    }

    private QuoteExtractions with(QuoteConverter converter) {
        return new QuoteExtractions(
                quotes, support, converter, extractor, documents, jdbc, transactions);
    }

    private void later() {
        jdbc.sql(
                        "UPDATE venfit.task_run SET updated_at = now() - interval '6 minutes' WHERE status = 'PENDING'")
                .update();
    }

    /** 견적과 그 견적의 추출 작업 상태 */
    private String state(UUID quote) {
        return jdbc.sql(
                        """
                        SELECT q.status || '/' || q.convert_status || ' ' || t.status || '/' || t.attempt_count
                        FROM venfit.quote q JOIN venfit.task_run t ON t.task = 'QUOTE_EXTRACT' AND t.payload ->> 'quoteId' = q.quote_id::text
                        WHERE q.quote_id = ?\
                        """)
                .param(quote)
                .query(String.class)
                .single();
    }

    private UUID pdf(String content) throws Exception {
        String key = "test-" + UUID.randomUUID();
        Files.createDirectories(files);
        Files.writeString(files.resolve(key), content);
        return jdbc.sql(
                        "INSERT INTO venfit.raw_doc (tenant_id, document_key, storage_ref, sha256, captured_at) VALUES (?, ?, ?, ?, now()) RETURNING raw_doc_id")
                .params(QuoteFixtures.TENANT, key, key, "0".repeat(64))
                .query(UUID.class)
                .single();
    }

    private UUID reply(UUID... pdfs) {
        var attachments = new java.util.StringJoiner(",", "[", "]");
        for (UUID id : pdfs) {
            attachments.add(
                    "{\"name\":\"%s.pdf\",\"scanStatus\":\"ALLOWED\",\"allowed\":true,\"blockedReason\":null,\"rawDocId\":\"%s\"}"
                            .formatted(id, id));
        }
        return reply("견적서 첨부드립니다.", attachments.toString());
    }

    private UUID mailOnly(String body) {
        return reply(body, "[]");
    }

    private UUID reply(String body, String attachments) {
        return QuoteFixtures.insertReply(
                jdbc,
                vendor,
                "<" + UUID.randomUUID() + "@test>",
                "sales@v14.example",
                "RE",
                body,
                "QUOTE",
                OffsetDateTime.now(ZoneOffset.UTC),
                false,
                attachments);
    }
}
