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

        with(content -> Optional.of(MARKDOWN)).runNext();
        assertThat(quotes.detail(quote).finalAmount()).isEqualTo("196000.00");
        assertThatThrownBy(() ->
                        quotes.extract(
                                quote,
                                new Quotes.ExtractRequest(null, null, license),
                                QuoteFixtures.LINE))
                .isInstanceOf(ApiException.class);
    }

    private QuoteExtractions with(QuoteConverter converter) {
        return new QuoteExtractions(quotes, support, converter, extractor, documents, jdbc);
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
        return QuoteFixtures.insertReply(
                jdbc,
                vendor,
                "<" + UUID.randomUUID() + "@test>",
                "sales@v14.example",
                "RE",
                "견적서 첨부드립니다.",
                "QUOTE",
                OffsetDateTime.now(ZoneOffset.UTC),
                false,
                attachments.toString());
    }
}
