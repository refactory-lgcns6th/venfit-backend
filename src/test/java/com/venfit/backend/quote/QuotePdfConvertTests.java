package com.venfit.backend.quote;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.venfit.backend.IntegrationTest;
import com.venfit.backend.agentclient.AgentQuoteExtractor;
import com.venfit.backend.agentclient.PdfQuoteConverter;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.rfq.Documents;
import com.venfit.backend.temp.TempCommon;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

/** R-05 PDF 변환 호출의 요청 형식·전용 토큰 재읽기·응답 처리·재시도 구분·시간 초과·로그 보호를 확인한다. */
@IntegrationTest
@Import(TestQuoteSupport.class)
class QuotePdfConvertTests {

    private static final String MARKDOWN =
            """
            견적번호: Q-R05
            품목: 글라스 리프트 핀 (알루미나 세라믹, φ6 x 120mm)
            수량: 2 EA
            합계: 196,000원
            납기: 발주 후 9일 이내 입고 (달력일 기준)
            """;

    private static final byte[] SAMPLE_PDF =
            new byte[] {'%', 'P', 'D', 'F', '-', '1', '.', '4', '\n', 0, (byte) 0xff, 0x25, 'E'};

    @Autowired Quotes quotes;
    @Autowired QuoteSupport support;
    @Autowired QuoteExtractor extractor;
    @Autowired Documents documents;
    @Autowired JdbcClient jdbc;
    @Autowired PlatformTransactionManager transactions;
    @Autowired JsonMapper json;

    @Value("${venfit.files.dir:/tmp/venfit}")
    Path files;

    @TempDir Path tempDir;

    UUID vendor;
    Path converterTokenFile;
    Path agentTokenFile;

    record Call(
            String method,
            String path,
            String bearer,
            String traceId,
            String contentType,
            String accept,
            byte[] body) {}

    @BeforeEach
    void setUp() throws Exception {
        TestQuoteSupport.reset();
        TempCommon.user = new CurrentUser("P20101", Set.of(Role.BUYER));
        vendor =
                QuoteFixtures.insertRfqAndThreeVendors(
                                jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5))
                        .v14();
        converterTokenFile =
                Files.writeString(tempDir.resolve("pdf-converter.token"), "pdf-token-1\n");
        agentTokenFile = Files.writeString(tempDir.resolve("agent.token"), "agent-token-1\n");
    }

    /** POST /convert 주소·헤더·원문 바이트·200 응답 처리, 끝 슬래시 정규화, 에이전트 토큰과 분리, 트랜잭션 미유지를 확인한다. */
    @Test
    void sendsPdfToConvertEndpointWithSeparateTokenAndWithoutTransaction() throws Exception {
        assertThat(PdfQuoteConverter.TIMEOUT).isEqualTo(Duration.ofSeconds(330));

        var calls = new CopyOnWriteArrayList<Call>();
        var txActiveDuringConvert = new AtomicBoolean(true);

        try (var server =
                startServer((ex, call) -> {
                    calls.add(call);
                    boolean scanned = calls.size() == 2;
                    sendJson(
                            ex,
                            200,
                            json.writeValueAsString(
                                    Map.of("markdown", MARKDOWN, "scanned", scanned)));
                })) {
            var converter = new PdfQuoteConverter(server.url(), converterTokenFile, json);
            UUID quote = quotes.open(reply("견적서 첨부합니다.", pdf(SAMPLE_PDF)));
            var extractions =
                    with(content -> {
                        txActiveDuringConvert.set(
                                TransactionSynchronizationManager.isActualTransactionActive());
                        return converter.convert(content);
                    });

            assertThat(extractions.runNext()).isTrue();
            assertThat(txActiveDuringConvert).isFalse();
            assertThat(quotes.detail(quote).finalAmount()).isEqualTo("196000.00");
            assertThat(state(quote)).isEqualTo("VALID/CONVERTED DONE/1");

            assertThat(calls).hasSize(1);
            Call first = calls.getFirst();
            assertThat(first.method()).isEqualTo("POST");
            assertThat(first.path()).isEqualTo("/convert");
            assertThat(first.bearer()).isEqualTo("Bearer pdf-token-1");
            assertThat(first.traceId()).isEqualTo(taskTraceId(quote));
            assertThat(first.contentType()).startsWith("application/pdf");
            assertThat(first.accept()).contains("application/json");
            assertThat(first.body()).isEqualTo(SAMPLE_PDF);

            // 끝 슬래시가 있는 주소와 scanned=true 응답도 /convert 한 번으로 호출하고 정상 변환한다.
            Files.writeString(converterTokenFile, "pdf-token-2\n");
            Files.writeString(agentTokenFile, "agent-token-changed\n");
            var trailingSlashConverter =
                    new PdfQuoteConverter(server.url() + "/", converterTokenFile, json);
            assertThat(trailingSlashConverter.convert(SAMPLE_PDF)).contains(MARKDOWN);

            assertThat(calls).hasSize(2);
            Call second = calls.get(1);
            assertThat(second.path()).isEqualTo("/convert");
            assertThat(second.bearer()).isEqualTo("Bearer pdf-token-2");
            assertThat(second.traceId()).matches("[0-9a-f]{32}");

            // 에이전트 추출기는 별도 토큰 파일을 읽는다.
            var agentTokens = new CopyOnWriteArrayList<String>();
            try (var agentServer =
                    startPathServer(
                            "/agent/v1/quotes/extract",
                            (ex, call) -> {
                                agentTokens.add(call.bearer());
                                sendJson(
                                        ex,
                                        200,
                                        json.writeValueAsString(
                                                new QuoteExtractor.Extracted(
                                                        null,
                                                        TestQuoteSupport.parse(MARKDOWN, "pdf"))));
                            })) {
                var agentExtractor =
                        new AgentQuoteExtractor(agentServer.url(), agentTokenFile, json);
                agentExtractor.extract(
                        new QuoteExtractor.Request(
                                UUID.randomUUID(),
                                UUID.fromString("10000000-0000-4000-8000-000000000001"),
                                QuoteFixtures.LINE,
                                "메일",
                                MARKDOWN,
                                "글라스 리프트 핀",
                                null,
                                null),
                        "0123456789abcdef0123456789abcdef");
                assertThat(agentTokens).containsExactly("Bearer agent-token-changed");
            }
        }
    }

    /** 422(읽을 수 없는 PDF·쪽 수 또는 크기 초과)는 Optional.empty()로 돌려줘 UNREADABLE_PDF로 끝낸다. */
    @Test
    void maps422ToEmptyAndUnreadablePdf() throws Exception {
        var count = new AtomicInteger();
        try (var server =
                startServer((ex, call) -> {
                    count.incrementAndGet();
                    sendText(ex, 422, "{\"error\":\"unreadable\"}");
                })) {
            var converter = new PdfQuoteConverter(server.url(), converterTokenFile, json);
            assertThat(converter.convert(SAMPLE_PDF)).isEmpty();

            UUID quote = quotes.open(reply("깨진 첨부", pdf(SAMPLE_PDF)));
            var extractions = with(converter);
            assertThat(extractions.runNext()).isTrue();
            assertThat(state(quote)).isEqualTo("EXTRACT_FAILED/FAILED FAILED/1");
            assertThat(taskReason(quote)).isEqualTo("UNREADABLE_PDF");

            later();
            assertThat(extractions.runNext()).isFalse();
            assertThat(count).hasValue(2);
        }
    }

    @Test
    void onlyShowsFailureOfCurrentPdfAndLatestAttempt() throws Exception {
        String notice = "암호나 보안 설정이 걸린 PDF입니다.";
        Logger logger = (Logger) LoggerFactory.getLogger("com.venfit.backend");
        var logs = new ListAppender<ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try (var server =
                startServer((ex, call) ->
                        sendJson(
                                ex,
                                422,
                                json.writeValueAsString(
                                        Map.of("error", Map.of("message", notice)))))) {
            var extractions = with(new PdfQuoteConverter(server.url(), converterTokenFile, json));
            UUID first = pdf(SAMPLE_PDF);
            UUID second = pdf(SAMPLE_PDF);
            UUID quote = quotes.open(reply("회신", first, second));
            quotes.selectSource(quote, new Quotes.SourceSelectionRequest(first));
            assertThat(extractions.runNext()).isTrue();
            assertThat(quotes.detail(quote).conversionFailure())
                    .isEqualTo(new Quotes.ConversionFailure("UNREADABLE_PDF", notice));
            assertThat(logs.list)
                    .isNotEmpty()
                    .allSatisfy(event -> assertThat(fullLogText(event)).doesNotContain(notice));

            quotes.selectSource(quote, new Quotes.SourceSelectionRequest(second));
            assertThat(json.writeValueAsString(quotes.detail(quote)))
                    .doesNotContain("conversionFailure");
            assertThat(extractions.runNext()).isTrue();
            assertThat(quotes.detail(quote).conversionFailure()).isNotNull();

            quotes.selectSource(quote, new Quotes.SourceSelectionRequest(second));
            assertThat(
                            with(
                                            content -> {
                                                throw QuoteCallException.status(400);
                                            })
                                    .runNext())
                    .isTrue();
            assertThat(quotes.detail(quote).conversionFailure()).isNull();

            quotes.selectSource(quote, new Quotes.SourceSelectionRequest(first));
            assertThat(with(content -> java.util.Optional.of(MARKDOWN)).runNext()).isTrue();
            assertThat(quotes.detail(quote).convertStatus()).isEqualTo("CONVERTED");
            assertThat(quotes.detail(quote).conversionFailure()).isNull();
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    @Test
    void limitsPageListAndRejectsUnapprovedMessages() throws Exception {
        String longNotice = "글자를 읽지 못한 쪽이 있습니다: " + "10, ".repeat(30) + "11쪽";
        var notice = new AtomicReference<>(longNotice);
        try (var server =
                startServer((ex, call) ->
                        sendJson(
                                ex,
                                422,
                                json.writeValueAsString(
                                        Map.of("error", Map.of("message", notice.get())))))) {
            var extractions = with(new PdfQuoteConverter(server.url(), converterTokenFile, json));
            UUID quote = quotes.open(reply("회신", pdf(SAMPLE_PDF)));
            assertThat(extractions.runNext()).isTrue();
            assertThat(quotes.detail(quote).conversionFailure().message())
                    .isEqualTo(longNotice.substring(0, 99) + "…");

            notice.set("PDF의 내용을 읽지 못했습니다. secret.pdf");
            UUID other = quotes.open(reply("다른 회신", pdf(SAMPLE_PDF)));
            assertThat(extractions.runNext()).isTrue();
            assertThat(taskReason(other)).isEqualTo("UNREADABLE_PDF");
            assertThat(quotes.detail(other).conversionFailure()).isNull();
            assertThat(
                            jdbc.sql(
                                            "SELECT result::text FROM venfit.task_run WHERE task = 'QUOTE_EXTRACT'")
                                    .query(String.class)
                                    .list())
                    .allSatisfy(
                            result -> assertThat(result).doesNotContain("secret.pdf", longNotice));
        }
    }

    /** 401·503(5xx)·연결 실패·토큰 읽기 실패는 재시도하고, 호출마다 토큰 파일을 다시 읽는다. */
    @Test
    void retriesOn401And503AndConnectionFailureAndRereadsToken() throws Exception {
        var calls = new CopyOnWriteArrayList<Call>();
        var attempt = new AtomicInteger();

        try (var server =
                startServer((ex, call) -> {
                    calls.add(call);
                    int n = attempt.incrementAndGet();
                    if (n == 1) {
                        sendText(ex, 401, "unauthorized");
                    } else if (n == 2) {
                        sendText(ex, 503, "busy");
                    } else {
                        sendJson(
                                ex,
                                200,
                                json.writeValueAsString(
                                        Map.of("markdown", MARKDOWN, "scanned", false)));
                    }
                })) {
            var converter = new PdfQuoteConverter(server.url(), converterTokenFile, json);
            UUID quote = quotes.open(reply("회신", pdf(SAMPLE_PDF)));
            var extractions = with(converter);

            // 1차: 401 -> 재시도 대기
            assertThat(extractions.runNext()).isTrue();
            assertThat(state(quote)).isEqualTo("REVIEWING/PENDING PENDING/1");

            // 토큰 교체 후 2차: 503 -> 재시도 대기
            Files.writeString(converterTokenFile, "pdf-token-rotated\n");
            later();
            assertThat(extractions.runNext()).isTrue();
            assertThat(state(quote)).isEqualTo("REVIEWING/PENDING PENDING/2");

            // 3차: 200 -> 완료
            later();
            assertThat(extractions.runNext()).isTrue();
            assertThat(state(quote)).isEqualTo("VALID/CONVERTED DONE/3");

            assertThat(calls)
                    .extracting(Call::bearer)
                    .containsExactly(
                            "Bearer pdf-token-1",
                            "Bearer pdf-token-rotated",
                            "Bearer pdf-token-rotated");
            assertThat(calls).extracting(Call::traceId).containsOnly(taskTraceId(quote));
        }

        // 연결 실패도 재시도 대상이다.
        int closedPort;
        try (var socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        var unreachable =
                new PdfQuoteConverter("http://127.0.0.1:" + closedPort, converterTokenFile, json);
        assertThatThrownBy(() -> unreachable.convert(SAMPLE_PDF))
                .isInstanceOfSatisfying(
                        QuoteCallException.class,
                        e -> {
                            assertThat(e.retryable()).isTrue();
                            assertThat(e.reason()).isEqualTo("CONNECTION_FAILED");
                        });

        UUID unreachableQuote = quotes.open(reply("연결 실패", pdf(SAMPLE_PDF)));
        assertThat(with(unreachable).runNext()).isTrue();
        assertThat(state(unreachableQuote)).isEqualTo("REVIEWING/PENDING PENDING/1");

        // 토큰 파일이 없거나 비어 있으면 재시도 가능한 TOKEN_UNAVAILABLE다.
        var missingToken =
                new PdfQuoteConverter(
                        "http://127.0.0.1:" + closedPort, tempDir.resolve("missing.token"), json);
        assertThatThrownBy(() -> missingToken.convert(SAMPLE_PDF))
                .isInstanceOfSatisfying(
                        QuoteCallException.class,
                        e -> {
                            assertThat(e.retryable()).isTrue();
                            assertThat(e.reason()).isEqualTo("TOKEN_UNAVAILABLE");
                        });

        Path emptyTokenFile = Files.writeString(tempDir.resolve("empty.token"), "  \n");
        var emptyToken =
                new PdfQuoteConverter("http://127.0.0.1:" + closedPort, emptyTokenFile, json);
        assertThatThrownBy(() -> emptyToken.convert(SAMPLE_PDF))
                .isInstanceOfSatisfying(
                        QuoteCallException.class,
                        e -> {
                            assertThat(e.retryable()).isTrue();
                            assertThat(e.reason()).isEqualTo("TOKEN_UNAVAILABLE");
                        });
    }

    /** 400·403·404·409·429는 재시도하지 않고 바로 실패로 끝낸다. */
    @ParameterizedTest
    @ValueSource(ints = {400, 403, 404, 409, 429})
    void failsImmediatelyOnPermanentHttpStatus(int status) throws Exception {
        var count = new AtomicInteger();
        try (var server =
                startServer((ex, call) -> {
                    count.incrementAndGet();
                    sendText(ex, status, "{\"error\":\"rejected\"}");
                })) {
            var converter = new PdfQuoteConverter(server.url(), converterTokenFile, json);
            assertThatThrownBy(() -> converter.convert(SAMPLE_PDF))
                    .isInstanceOfSatisfying(
                            QuoteCallException.class,
                            e -> {
                                assertThat(e.retryable()).isFalse();
                                assertThat(e.reason()).isEqualTo("HTTP_" + status);
                            });

            UUID quote = quotes.open(reply("회신", pdf(SAMPLE_PDF)));
            var extractions = with(converter);
            assertThat(extractions.runNext()).isTrue();
            assertThat(state(quote)).isEqualTo("EXTRACT_FAILED/FAILED FAILED/1");
            assertThat(taskReason(quote)).isEqualTo("HTTP_" + status);

            later();
            assertThat(extractions.runNext()).isFalse();
            assertThat(count).hasValue(2);
        }
    }

    /** 5xx(500·502·503·504)는 재시도 대상으로 구분한다. */
    @ParameterizedTest
    @ValueSource(ints = {500, 502, 503, 504})
    void treats5xxAsRetryable(int status) throws Exception {
        try (var server = startServer((ex, call) -> sendText(ex, status, "server error"))) {
            var converter = new PdfQuoteConverter(server.url(), converterTokenFile, json);
            assertThatThrownBy(() -> converter.convert(SAMPLE_PDF))
                    .isInstanceOfSatisfying(
                            QuoteCallException.class,
                            e -> {
                                assertThat(e.retryable()).isTrue();
                                assertThat(e.reason()).isEqualTo("HTTP_" + status);
                            });
        }
    }

    /** 제한 시간을 넘기면 재시도 가능한 TIMEOUT으로 구분하고 다음 시도에 이어서 처리한다. */
    @Test
    void retriesWhenConvertTimesOut() throws Exception {
        var release = new CountDownLatch(1);
        var attempt = new AtomicInteger();
        try (var server =
                startServer((ex, call) -> {
                    if (attempt.incrementAndGet() <= 2) {
                        try {
                            release.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                        return;
                    }
                    sendJson(
                            ex,
                            200,
                            json.writeValueAsString(
                                    Map.of("markdown", MARKDOWN, "scanned", false)));
                })) {
            var shortTimeout =
                    new PdfQuoteConverter(
                            server.url(), converterTokenFile, Duration.ofMillis(200), json);

            UUID quote = quotes.open(reply("회신", pdf(SAMPLE_PDF)));
            var extractions = with(shortTimeout);
            assertThat(extractions.runNext()).isTrue();
            assertThat(state(quote)).isEqualTo("REVIEWING/PENDING PENDING/1");

            assertThatThrownBy(() -> shortTimeout.convert(SAMPLE_PDF))
                    .isInstanceOfSatisfying(
                            QuoteCallException.class,
                            e -> {
                                assertThat(e.retryable()).isTrue();
                                assertThat(e.reason()).isEqualTo("TIMEOUT");
                            });

            release.countDown();
            later();
            assertThat(extractions.runNext()).isTrue();
            assertThat(state(quote)).isEqualTo("VALID/CONVERTED DONE/2");
        } finally {
            release.countDown();
        }
    }

    /** 응답이 비었거나 {markdown, scanned} 형식이 맞지 않으면 재시도하지 않고 바로 실패한다. */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "   ",
                "{not-json",
                "null",
                "[]",
                "{}",
                "{\"markdown\":\"# only markdown\"}",
                "{\"scanned\":false}",
                "{\"markdown\":null,\"scanned\":false}",
                "{\"markdown\":123,\"scanned\":false}",
                "{\"markdown\":\"# ok\",\"scanned\":\"false\"}",
                "{\"markdown\":\"# ok\",\"scanned\":null}"
            })
    void failsImmediatelyOnMalformedResponse(String body) throws Exception {
        var count = new AtomicInteger();
        try (var server =
                startServer((ex, call) -> {
                    count.incrementAndGet();
                    sendText(ex, 200, body);
                })) {
            var converter = new PdfQuoteConverter(server.url(), converterTokenFile, json);
            assertThatThrownBy(() -> converter.convert(SAMPLE_PDF))
                    .isInstanceOfSatisfying(
                            QuoteCallException.class,
                            e -> {
                                assertThat(e.retryable()).isFalse();
                                assertThat(e.reason()).isEqualTo("INVALID_RESPONSE");
                            });

            UUID quote = quotes.open(reply("회신", pdf(SAMPLE_PDF)));
            var extractions = with(converter);
            assertThat(extractions.runNext()).isTrue();
            assertThat(state(quote)).isEqualTo("EXTRACT_FAILED/FAILED FAILED/1");
            assertThat(taskReason(quote)).isEqualTo("INVALID_RESPONSE");

            later();
            assertThat(extractions.runNext()).isFalse();
            assertThat(count).hasValue(2);
        }
    }

    /** 200 응답의 markdown이 공백뿐이거나 204처럼 본문이 없는 성공 상태, 빈 PDF 입력을 안전하게 처리한다. */
    @Test
    void handlesBlankMarkdownAndEmptyPdfAndNon200Success() throws Exception {
        try (var server =
                startServer((ex, call) ->
                        sendJson(ex, 200, "{\"markdown\":\"   \",\"scanned\":true}"))) {
            var converter = new PdfQuoteConverter(server.url(), converterTokenFile, json);
            assertThat(converter.convert(SAMPLE_PDF)).isEmpty();
            assertThat(converter.convert(new byte[0])).isEmpty();
            assertThat(converter.convert(null)).isEmpty();
        }

        try (var server = startServer((ex, call) -> ex.sendResponseHeaders(204, -1))) {
            var converter = new PdfQuoteConverter(server.url(), converterTokenFile, json);
            assertThatThrownBy(() -> converter.convert(SAMPLE_PDF))
                    .isInstanceOfSatisfying(
                            QuoteCallException.class,
                            e -> {
                                assertThat(e.retryable()).isFalse();
                                assertThat(e.reason()).isEqualTo("HTTP_204");
                            });
        }
    }

    /** 실패 시 토큰·PDF 내용·변환된 글·금액이 로그, 예외 문구, 작업 결과에 남지 않는다. */
    @Test
    void neverLogsTokenPdfMarkdownOrAmountOnFailure() throws Exception {
        String secretToken = "PDF-SECRET-TOKEN-771";
        String secretPdf = "PDF-RAW-SECRET-882 합계 196,000원 단가 98,000원";
        String secretMarkdown = "CONVERTED-MD-SECRET-993 합계 196000 단가 98000";
        String secretErrorBody =
                "{\"error\":\"" + secretToken + " " + secretPdf + " " + secretMarkdown + "\"}";

        Files.writeString(converterTokenFile, secretToken + "\n");
        byte[] secretPdfBytes = secretPdf.getBytes(StandardCharsets.UTF_8);
        var mode = new AtomicReference<>("500");

        Logger backendLogger = (Logger) LoggerFactory.getLogger("com.venfit.backend");
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        backendLogger.addAppender(appender);

        try (var server =
                startServer((ex, call) -> {
                    switch (mode.get()) {
                        case "500" -> sendText(ex, 500, secretErrorBody);
                        case "401" -> sendText(ex, 401, secretErrorBody);
                        case "400" -> sendText(ex, 400, secretErrorBody);
                        case "422" -> sendText(ex, 422, secretErrorBody);
                        default ->
                                sendText(
                                        ex,
                                        200,
                                        "{broken "
                                                + secretToken
                                                + " "
                                                + secretMarkdown
                                                + " 196000");
                    }
                })) {
            var converter = new PdfQuoteConverter(server.url(), converterTokenFile, json);
            var extractions = with(converter);

            for (String m : List.of("500", "401", "400", "422", "malformed")) {
                mode.set(m);
                UUID quote = quotes.open(reply("회신-" + m, pdf(secretPdfBytes)));
                assertThat(extractions.runNext()).isTrue();
                assertThat(quote).isNotNull();
                if (!"422".equals(m)) {
                    assertThatThrownBy(() -> converter.convert(secretPdfBytes))
                            .isInstanceOfSatisfying(
                                    QuoteCallException.class,
                                    e ->
                                            assertNoSecrets(
                                                    e.getMessage(),
                                                    secretToken,
                                                    secretPdf,
                                                    secretMarkdown));
                }
            }

            assertThat(appender.list).isNotEmpty();
            for (ILoggingEvent event : appender.list) {
                assertNoSecrets(fullLogText(event), secretToken, secretPdf, secretMarkdown);
            }
            List<String> results =
                    jdbc.sql("SELECT COALESCE(result::text, '') FROM venfit.task_run")
                            .query(String.class)
                            .list();
            for (String result : results) {
                assertNoSecrets(result, secretToken, secretPdf, secretMarkdown);
            }
        } finally {
            backendLogger.detachAppender(appender);
            appender.stop();
        }
    }

    private static void assertNoSecrets(
            String text, String secretToken, String secretPdf, String secretMarkdown) {
        assertThat(text)
                .doesNotContain(secretToken)
                .doesNotContain("PDF-RAW-SECRET-882")
                .doesNotContain("CONVERTED-MD-SECRET-993")
                .doesNotContain(secretPdf)
                .doesNotContain(secretMarkdown)
                .doesNotContain("196,000")
                .doesNotContain("196000")
                .doesNotContain("98,000")
                .doesNotContain("98000");
    }

    private static String fullLogText(ILoggingEvent event) {
        var sb = new StringBuilder();
        if (event.getFormattedMessage() != null) {
            sb.append(event.getFormattedMessage());
        }
        for (IThrowableProxy proxy = event.getThrowableProxy();
                proxy != null;
                proxy = proxy.getCause()) {
            sb.append(' ').append(proxy.getClassName()).append(' ').append(proxy.getMessage());
        }
        return sb.toString();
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

    private String taskTraceId(UUID quote) {
        return jdbc.sql(
                        "SELECT trace_id FROM venfit.task_run WHERE task = 'QUOTE_EXTRACT' AND payload ->> 'quoteId' = ?")
                .param(quote.toString())
                .query(String.class)
                .single();
    }

    private String taskReason(UUID quote) {
        return jdbc.sql(
                        "SELECT result ->> 'reason' FROM venfit.task_run WHERE task = 'QUOTE_EXTRACT' AND payload ->> 'quoteId' = ?")
                .param(quote.toString())
                .query(String.class)
                .single();
    }

    private UUID pdf(byte[] content) throws Exception {
        String key = "test-" + UUID.randomUUID();
        Files.createDirectories(files);
        Files.write(files.resolve(key), content);
        return jdbc.sql(
                        "INSERT INTO venfit.raw_doc (tenant_id, document_key, storage_ref, sha256, captured_at) VALUES (?, ?, ?, ?, now()) RETURNING raw_doc_id")
                .params(QuoteFixtures.TENANT, key, key, "0".repeat(64))
                .query(UUID.class)
                .single();
    }

    private UUID reply(String body, UUID... pdfs) {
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
                body,
                "QUOTE",
                OffsetDateTime.now(ZoneOffset.UTC),
                false,
                attachments.toString());
    }

    @FunctionalInterface
    private interface Handler {
        void handle(HttpExchange exchange, Call call) throws IOException;
    }

    private final class Server implements AutoCloseable {
        private final HttpServer http;

        private Server(HttpServer http) {
            this.http = http;
        }

        String url() {
            return "http://127.0.0.1:" + http.getAddress().getPort();
        }

        @Override
        public void close() {
            http.stop(0);
        }
    }

    private Server startServer(Handler handler) throws IOException {
        return startPathServer("/convert", handler);
    }

    private Server startPathServer(String path, Handler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext(
                path,
                ex -> {
                    try (ex) {
                        byte[] body = ex.getRequestBody().readAllBytes();
                        var call =
                                new Call(
                                        ex.getRequestMethod(),
                                        ex.getRequestURI().getPath(),
                                        ex.getRequestHeaders().getFirst("Authorization"),
                                        ex.getRequestHeaders().getFirst("X-Trace-Id"),
                                        ex.getRequestHeaders().getFirst("Content-Type"),
                                        ex.getRequestHeaders().getFirst("Accept"),
                                        body);
                        handler.handle(ex, call);
                    }
                });
        server.start();
        return new Server(server);
    }

    private static void sendJson(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
    }

    private static void sendText(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/plain; charset=UTF-8");
        if (bytes.length == 0) {
            ex.sendResponseHeaders(status, -1);
            return;
        }
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
    }
}
