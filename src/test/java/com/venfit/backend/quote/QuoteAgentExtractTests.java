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
import java.util.Optional;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** R-04 견적 추출 호출의 요청 본문·재시도 구분·시간 초과·형식 검증·로그 보호를 확인한다. */
@IntegrationTest
@Import(TestQuoteSupport.class)
class QuoteAgentExtractTests {

    private static final UUID PR_ID = UUID.fromString("10000000-0000-4000-8000-000000000001");
    private static final String MARKDOWN =
            """
            견적번호: Q-R04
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
    @Autowired JsonMapper json;

    @Value("${venfit.files.dir:/tmp/venfit}")
    Path files;

    @TempDir Path tempDir;

    UUID vendor;
    Path tokenFile;

    record Call(String method, String path, String bearer, String traceId, JsonNode body) {}

    @BeforeEach
    void setUp() throws Exception {
        TestQuoteSupport.reset();
        TempCommon.user = new CurrentUser("P20101", Set.of(Role.BUYER));
        vendor =
                QuoteFixtures.insertRfqAndThreeVendors(
                                jdbc, OffsetDateTime.now(ZoneOffset.UTC).plusDays(5))
                        .v14();
        tokenFile = Files.writeString(tempDir.resolve("agent.token"), "svc-token-1\n");
    }

    /** R-04 요청 본문의 필드·null 처리·수량 제외, 헤더, 외부 호출 중 트랜잭션 미유지를 확인한다. */
    @Test
    void sendsR04RequestFieldsAndNullsWithoutHoldingTransaction() throws Exception {
        var calls = new CopyOnWriteArrayList<Call>();
        var txActiveDuringConvert = new AtomicBoolean(true);
        var txActiveDuringExtract = new AtomicBoolean(true);

        try (var server =
                startServer((ex, call) -> {
                    calls.add(call);
                    sendJson(ex, 200, validExtractedJson(call.body().path("markdown").asString()));
                })) {
            var real = new AgentQuoteExtractor(server.url(), tokenFile, json);
            TestQuoteSupport.overrideRequestExtractor =
                    (request, traceId) -> {
                        txActiveDuringExtract.set(
                                TransactionSynchronizationManager.isActualTransactionActive());
                        return real.extract(request, traceId);
                    };

            UUID quote = quotes.open(reply("견적서 첨부합니다.", pdf("견적서")));
            var extractions =
                    with(content -> {
                        txActiveDuringConvert.set(
                                TransactionSynchronizationManager.isActualTransactionActive());
                        return Optional.of(MARKDOWN);
                    });

            assertThat(extractions.runNext()).isTrue();
            assertThat(txActiveDuringConvert).isFalse();
            assertThat(txActiveDuringExtract).isFalse();
            assertThat(quotes.detail(quote).finalAmount()).isEqualTo("196000.00");
            assertThat(state(quote)).isEqualTo("VALID/CONVERTED DONE/1");

            assertThat(calls).hasSize(1);
            Call first = calls.getFirst();
            assertThat(first.method()).isEqualTo("POST");
            assertThat(first.path()).isEqualTo("/agent/v1/quotes/extract");
            assertThat(first.bearer()).isEqualTo("Bearer svc-token-1");
            assertThat(first.traceId()).matches("[0-9a-f]{32}");
            assertThat(first.traceId()).isEqualTo(taskTraceId(quote));

            JsonNode body = first.body();
            assertThat(body.propertyNames())
                    .containsExactlyInAnyOrder(
                            "taskRunId",
                            "purchaseRequestId",
                            "purchaseRequestLineId",
                            "mailBody",
                            "markdown",
                            "itemName",
                            "itemCode",
                            "specs");
            assertThat(body.get("taskRunId").asString()).isEqualTo(taskRunId(quote).toString());
            assertThat(body.get("purchaseRequestId").asString()).isEqualTo(PR_ID.toString());
            assertThat(body.get("purchaseRequestLineId").asString())
                    .isEqualTo(QuoteFixtures.LINE.toString());
            assertThat(body.get("mailBody").asString()).isEqualTo("견적서 첨부합니다.");
            assertThat(body.get("markdown").asString()).isEqualTo(MARKDOWN);
            assertThat(body.get("itemName").asString()).isEqualTo("글라스 리프트 핀");
            assertThat(body.get("itemCode").asString()).isEqualTo("MAT-100110");
            assertThat(body.get("specs").isArray()).isTrue();
            assertThat(body.has("requestedQty")).isFalse();
            assertThat(body.has("erpQty")).isFalse();
            assertThat(body.has("basisQty")).isFalse();

            // 품목 코드와 규격이 없으면 null로 보낸다.
            jdbc.sql(
                            "UPDATE venfit.purchase_request_line SET erp_item_code = NULL, specs = NULL WHERE purchase_request_line_id = ?")
                    .param(QuoteFixtures.LINE)
                    .update();
            UUID quoteNoOptional = quotes.open(reply("두 번째 회신", pdf("두 번째 견적서")));
            assertThat(extractions.runNext()).isTrue();
            assertThat(calls).hasSize(2);
            JsonNode secondBody = calls.get(1).body();
            assertThat(secondBody.get("itemName").asString()).isEqualTo("글라스 리프트 핀");
            assertThat(secondBody.has("itemCode")).isTrue();
            assertThat(secondBody.get("itemCode").isNull()).isTrue();
            assertThat(secondBody.has("specs")).isTrue();
            assertThat(secondBody.get("specs").isNull()).isTrue();
            assertThat(state(quoteNoOptional)).isEqualTo("VALID/CONVERTED DONE/1");

            // 필수 품목명이 없으면 R-04를 호출하지 않고 바로 실패한다.
            jdbc.sql(
                            "UPDATE venfit.purchase_request_line SET item_name = NULL WHERE purchase_request_line_id = ?")
                    .param(QuoteFixtures.LINE)
                    .update();
            UUID quoteNoName = quotes.open(reply("세 번째 회신", pdf("세 번째 견적서")));
            assertThat(extractions.runNext()).isTrue();
            assertThat(calls).hasSize(2);
            assertThat(state(quoteNoName)).isEqualTo("EXTRACT_FAILED/CONVERTED FAILED/1");
            assertThat(taskReason(quoteNoName)).isEqualTo("VALIDATION_FAILED");
        }
    }

    /** 401·5xx·연결 실패는 같은 추적 번호와 새 토큰으로 다시 시도하고, 변환(R-05)도 같은 기준을 쓴다. */
    @Test
    void retriesOn401And5xxAndConnectionFailure() throws Exception {
        var calls = new CopyOnWriteArrayList<Call>();
        var attempt = new AtomicInteger();

        try (var server =
                startServer((ex, call) -> {
                    calls.add(call);
                    int n = attempt.incrementAndGet();
                    if (n == 1) {
                        sendText(ex, 401, "unauthorized");
                    } else if (n == 2) {
                        sendText(ex, 503, "unavailable");
                    } else {
                        sendJson(
                                ex,
                                200,
                                validExtractedJson(call.body().path("markdown").asString()));
                    }
                })) {
            var real = new AgentQuoteExtractor(server.url(), tokenFile, json);
            TestQuoteSupport.overrideRequestExtractor = real;

            UUID quote = quotes.open(reply("회신", pdf("견적서")));
            var extractions = with(content -> Optional.of(MARKDOWN));

            // 1차: 401 -> 재시도 대기
            assertThat(extractions.runNext()).isTrue();
            assertThat(state(quote)).isEqualTo("EXTRACT_FAILED/CONVERTED PENDING/1");

            // 토큰 교체 후 2차: 503 -> 재시도 대기
            Files.writeString(tokenFile, "svc-token-2\n");
            later();
            assertThat(extractions.runNext()).isTrue();
            assertThat(state(quote)).isEqualTo("EXTRACT_FAILED/CONVERTED PENDING/2");

            // 3차: 200 -> 완료
            later();
            assertThat(extractions.runNext()).isTrue();
            assertThat(state(quote)).isEqualTo("VALID/CONVERTED DONE/3");

            assertThat(calls)
                    .extracting(Call::bearer)
                    .containsExactly(
                            "Bearer svc-token-1", "Bearer svc-token-2", "Bearer svc-token-2");
            assertThat(calls).extracting(Call::traceId).containsOnly(taskTraceId(quote));
        }

        // 연결 실패도 재시도 대상이다.
        int closedPort;
        try (var socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        TestQuoteSupport.overrideRequestExtractor =
                new AgentQuoteExtractor("http://127.0.0.1:" + closedPort, tokenFile, json);
        UUID unreachable = quotes.open(reply("연결 실패 회신", pdf("연결 실패 견적서")));
        assertThat(with(content -> Optional.of(MARKDOWN)).runNext()).isTrue();
        assertThat(state(unreachable)).isEqualTo("EXTRACT_FAILED/CONVERTED PENDING/1");

        // 변환(R-05)도 같은 재시도 구분을 쓴다(503 재시도, 422·429 즉시 실패).
        UUID convertRetry = quotes.open(reply("변환 재시도", pdf("변환 재시도")));
        assertThat(
                        with(
                                        content -> {
                                            throw QuoteCallException.status(503);
                                        })
                                .runNext())
                .isTrue();
        assertThat(state(convertRetry)).isEqualTo("REVIEWING/PENDING PENDING/1");

        UUID convertFail = quotes.open(reply("변환 실패", pdf("변환 실패")));
        assertThat(
                        with(
                                        content -> {
                                            throw QuoteCallException.status(422);
                                        })
                                .runNext())
                .isTrue();
        assertThat(state(convertFail)).isEqualTo("EXTRACT_FAILED/FAILED FAILED/1");
        assertThat(taskReason(convertFail)).isEqualTo("HTTP_422");
    }

    /** 400·403·404·409·422·429는 재시도하지 않고 바로 실패로 끝낸다. */
    @ParameterizedTest
    @ValueSource(ints = {400, 403, 404, 409, 422, 429})
    void failsImmediatelyOnPermanentHttpStatus(int status) throws Exception {
        var count = new AtomicInteger();
        try (var server =
                startServer((ex, call) -> {
                    count.incrementAndGet();
                    sendText(ex, status, "{\"error\":\"rejected\"}");
                })) {
            TestQuoteSupport.overrideRequestExtractor =
                    new AgentQuoteExtractor(server.url(), tokenFile, json);
            UUID quote = quotes.open(reply("회신", pdf("견적서")));
            var extractions = with(content -> Optional.of(MARKDOWN));

            assertThat(extractions.runNext()).isTrue();
            assertThat(state(quote)).isEqualTo("EXTRACT_FAILED/CONVERTED FAILED/1");
            assertThat(taskReason(quote)).isEqualTo("HTTP_" + status);

            later();
            assertThat(extractions.runNext()).isFalse();
            assertThat(count).hasValue(1);
        }
    }

    /** 제한 시간을 넘기면 시간 초과로 처리하고 다시 시도한다. */
    @Test
    void retriesWhenR04TimesOut() throws Exception {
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
                    sendJson(ex, 200, validExtractedJson(call.body().path("markdown").asString()));
                })) {
            var shortTimeout =
                    new AgentQuoteExtractor(server.url(), tokenFile, Duration.ofMillis(200), json);
            TestQuoteSupport.overrideRequestExtractor = shortTimeout;

            UUID quote = quotes.open(reply("회신", pdf("견적서")));
            var extractions = with(content -> Optional.of(MARKDOWN));

            assertThat(extractions.runNext()).isTrue();
            assertThat(state(quote)).isEqualTo("EXTRACT_FAILED/CONVERTED PENDING/1");

            // 직접 호출 시에도 시간 초과는 재시도 가능한 TIMEOUT으로 구분한다.
            assertThatThrownBy(() ->
                            shortTimeout.extract(
                                    new QuoteExtractor.Request(
                                            UUID.randomUUID(),
                                            PR_ID,
                                            QuoteFixtures.LINE,
                                            "메일",
                                            MARKDOWN,
                                            "글라스 리프트 핀",
                                            null,
                                            null),
                                    "0123456789abcdef0123456789abcdef"))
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

    /** 응답이 비었거나 형식이 다르면 바로 실패로 끝낸다. */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "   ",
                "{not-json",
                "null",
                "[]",
                "{}",
                "{\"data\":{\"mail\":null,\"pdf\":null}}",
                "{\"mail\":\"wrong\"}",
                "{\"mail\":{\"finalAmount\":\"196000\"}}",
                "{\"mail\":{\"unknownOnly\":1}}"
            })
    void failsImmediatelyWhenResponseIsEmptyOrMalformed(String body) throws Exception {
        var count = new AtomicInteger();
        try (var server =
                startServer((ex, call) -> {
                    count.incrementAndGet();
                    sendText(ex, 200, body);
                })) {
            TestQuoteSupport.overrideRequestExtractor =
                    new AgentQuoteExtractor(server.url(), tokenFile, json);
            UUID quote = quotes.open(reply("회신", pdf("견적서")));
            var extractions = with(content -> Optional.of(MARKDOWN));

            assertThat(extractions.runNext()).isTrue();
            assertThat(state(quote)).isEqualTo("EXTRACT_FAILED/CONVERTED FAILED/1");
            assertThat(taskReason(quote)).isEqualTo("INVALID_RESPONSE");

            later();
            assertThat(extractions.runNext()).isFalse();
            assertThat(count).hasValue(1);
        }
    }

    @Test
    void failsImmediatelyOnNon200SuccessStatus() throws Exception {
        try (var server = startServer((ex, call) -> ex.sendResponseHeaders(204, -1))) {
            var real = new AgentQuoteExtractor(server.url(), tokenFile, json);
            assertThatThrownBy(() ->
                            real.extract(
                                    new QuoteExtractor.Request(
                                            UUID.randomUUID(),
                                            PR_ID,
                                            QuoteFixtures.LINE,
                                            "메일",
                                            MARKDOWN,
                                            "글라스 리프트 핀",
                                            null,
                                            null),
                                    "0123456789abcdef0123456789abcdef"))
                    .isInstanceOfSatisfying(
                            QuoteCallException.class,
                            e -> {
                                assertThat(e.retryable()).isFalse();
                                assertThat(e.reason()).isEqualTo("HTTP_204");
                            });
        }
    }

    /** 오류 응답·형식 오류·시간 초과로 실패해도 메일 본문과 금액이 로그와 결과에 남지 않는다. */
    @Test
    void neverLogsMailBodyOrAmountOnFailure() throws Exception {
        String secretBody = "비밀메일본문-SECRET-MAIL-991 합계 196,000원 단가 98,000원";
        String secretPayload =
                "{\"error\":\"원문 " + secretBody + " 금액 196000 196,000 98000 98,000\"}";
        var mode = new AtomicReference<>("500");

        Logger backendLogger = (Logger) LoggerFactory.getLogger("com.venfit.backend");
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        backendLogger.addAppender(appender);

        try (var server =
                startServer((ex, call) -> {
                    switch (mode.get()) {
                        case "500" -> sendText(ex, 500, secretPayload);
                        case "422" -> sendText(ex, 422, secretPayload);
                        default -> sendText(ex, 200, "{broken " + secretBody + " 196000");
                    }
                })) {
            TestQuoteSupport.overrideRequestExtractor =
                    new AgentQuoteExtractor(server.url(), tokenFile, json);
            var extractions = with(content -> Optional.of(MARKDOWN));

            // 1) 500 재시도 로그
            UUID q500 = quotes.open(reply(secretBody, pdf("견적서-500")));
            assertThat(extractions.runNext()).isTrue();
            assertThat(state(q500)).isEqualTo("EXTRACT_FAILED/CONVERTED PENDING/1");

            // 2) 422 즉시 실패 로그
            mode.set("422");
            UUID q422 = quotes.open(reply(secretBody, pdf("견적서-422")));
            assertThat(extractions.runNext()).isTrue();
            assertThat(state(q422)).isEqualTo("EXTRACT_FAILED/CONVERTED FAILED/1");

            // 3) 200 형식 오류 즉시 실패 로그
            mode.set("malformed");
            UUID qBad = quotes.open(reply(secretBody, pdf("견적서-bad")));
            assertThat(extractions.runNext()).isTrue();
            assertThat(state(qBad)).isEqualTo("EXTRACT_FAILED/CONVERTED FAILED/1");

            assertThat(appender.list).isNotEmpty();
            for (ILoggingEvent event : appender.list) {
                String text = fullLogText(event);
                assertThat(text)
                        .doesNotContain("비밀메일본문")
                        .doesNotContain("SECRET-MAIL-991")
                        .doesNotContain("196,000")
                        .doesNotContain("196000")
                        .doesNotContain("98,000")
                        .doesNotContain("98000");
            }
            List<String> results =
                    jdbc.sql("SELECT COALESCE(result::text, '') FROM venfit.task_run")
                            .query(String.class)
                            .list();
            for (String result : results) {
                assertThat(result)
                        .doesNotContain("비밀메일본문")
                        .doesNotContain("SECRET-MAIL-991")
                        .doesNotContain("196,000")
                        .doesNotContain("196000")
                        .doesNotContain("98,000")
                        .doesNotContain("98000");
            }
        } finally {
            backendLogger.detachAppender(appender);
            appender.stop();
        }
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

    private String validExtractedJson(String markdown) {
        return json.writeValueAsString(
                new QuoteExtractor.Extracted(null, TestQuoteSupport.parse(markdown, "pdf")));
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

    private UUID taskRunId(UUID quote) {
        return jdbc.sql(
                        "SELECT task_run_id FROM venfit.task_run WHERE task = 'QUOTE_EXTRACT' AND payload ->> 'quoteId' = ?")
                .param(quote.toString())
                .query(UUID.class)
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
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext(
                "/agent/v1/quotes/extract",
                ex -> {
                    try (ex) {
                        JsonNode body = json.readTree(ex.getRequestBody());
                        var call =
                                new Call(
                                        ex.getRequestMethod(),
                                        ex.getRequestURI().getPath(),
                                        ex.getRequestHeaders().getFirst("Authorization"),
                                        ex.getRequestHeaders().getFirst("X-Trace-Id"),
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
