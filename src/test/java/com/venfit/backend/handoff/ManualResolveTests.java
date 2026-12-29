package com.venfit.backend.handoff;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpServer;
import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.quote.Quotes;
import com.venfit.backend.temp.TempCommon;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
class ManualResolveTests {

    static final String SEND_KEY = "11111111111111111111111111111111";
    static final String RESOLVE_KEY_1 = "22222222222222222222222222222221";
    static final String RESOLVE_KEY_2 = "22222222222222222222222222222222";
    static final String RESOLVE_KEY_3 = "22222222222222222222222222222223";
    static final String RESOLVE_KEY_4 = "22222222222222222222222222222224";

    static HttpServer server;
    static volatile boolean dropOnSend;
    static volatile boolean failSubmissions;
    static volatile boolean forbidSubmissions;
    static volatile Runnable onSubmissionsLookup;
    static final List<String> submissionTokens = new CopyOnWriteArrayList<>();
    static final Map<String, Map<String, Object>> submissionOverrides = new ConcurrentHashMap<>();
    static final Map<String, Map<String, Object>> lastSentByKey = new ConcurrentHashMap<>();

    @DynamicPropertySource
    static void adapter(DynamicPropertyRegistry registry) throws Exception {
        JsonMapper mapper = JsonMapper.builder().build();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(
                java.util.concurrent.Executors
                        .newVirtualThreadPerTaskExecutor()); // 대사의 조회가 끝나기 전에 담당자의 조회도 받아야 한다
        server.createContext(
                "/erp/v1/suppliers",
                ex -> {
                    String q = ex.getRequestURI().getRawQuery();
                    String code =
                            q != null && q.startsWith("supplierCode=")
                                    ? q.substring("supplierCode=".length())
                                    : "";
                    byte[] bytes =
                            ("{\"data\":{\"supplierCode\":\""
                                            + code
                                            + "\",\"registered\":true,\"tradable\":true,\"contactDirectorySupported\":true,\"contacts\":[]}}")
                                    .getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().add("Content-Type", "application/json");
                    ex.sendResponseHeaders(200, bytes.length);
                    ex.getResponseBody().write(bytes);
                    ex.close();
                });
        server.createContext(
                "/erp/v1/quotations/preflight",
                ex -> {
                    String reqBody =
                            new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    JsonNode root = mapper.readTree(reqBody);
                    List<Map<String, Object>> results = new ArrayList<>();
                    for (JsonNode q : root.path("quotes")) {
                        results.add(
                                Map.of(
                                        "supplierCode",
                                        q.path("supplierCode").asString(),
                                        "eligible",
                                        true));
                    }
                    byte[] bytes =
                            mapper.writeValueAsBytes(Map.of("data", Map.of("results", results)));
                    ex.getResponseHeaders().add("Content-Type", "application/json");
                    ex.sendResponseHeaders(200, bytes.length);
                    ex.getResponseBody().write(bytes);
                    ex.close();
                });
        server.createContext(
                "/erp/v1/purchase-requests/",
                ex -> {
                    byte[] bytes =
                            "{\"data\":{\"prNo\":\"0010001046\",\"status\":\"Approved\",\"lines\":[{\"lineNo\":\"00001\",\"status\":\"Approved\"}],\"erpCondition\":{\"ready\":true}}}"
                                    .getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().add("Content-Type", "application/json");
                    ex.sendResponseHeaders(200, bytes.length);
                    ex.getResponseBody().write(bytes);
                    ex.close();
                });
        server.createContext(
                "/erp/v1/quotations",
                ex -> {
                    String reqBody =
                            new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    JsonNode root = mapper.readTree(reqBody);
                    int seq = 107;
                    List<Map<String, Object>> results = new ArrayList<>();
                    for (JsonNode q : root.path("quotes")) {
                        String key = q.path("transferKey").asString();
                        String supplier = q.path("supplierCode").asString();
                        Map<String, Object> content = new LinkedHashMap<>();
                        content.put("transferKey", key);
                        content.put("supplierCode", supplier);
                        content.put("rfqNo", q.path("rfqNo").asString());
                        content.put("quotedOn", q.path("quotedOn").asString());
                        content.put("lineNo", q.path("lineNo").asString());
                        content.put("uom", q.path("uom").asString());
                        content.put("qty", q.path("qty").asString());
                        content.put("finalAmount", q.path("finalAmount").asString());
                        content.put("leadTimeDays", q.path("leadTimeDays").asInt());
                        lastSentByKey.put(key, content);
                        results.add(
                                Map.of(
                                        "transferKey",
                                        key,
                                        "supplierCode",
                                        supplier,
                                        "status",
                                        "RECEIVED",
                                        "receiptNo",
                                        "8000000" + (seq++),
                                        "revision",
                                        1));
                    }
                    if (dropOnSend) {
                        ex.close();
                        return;
                    }
                    byte[] bytes =
                            mapper.writeValueAsBytes(Map.of("data", Map.of("results", results)));
                    ex.getResponseHeaders().add("Content-Type", "application/json");
                    ex.sendResponseHeaders(200, bytes.length);
                    ex.getResponseBody().write(bytes);
                    ex.close();
                });
        server.createContext(
                "/erp/v1/submissions",
                ex -> {
                    Runnable hook = onSubmissionsLookup;
                    if (hook != null) {
                        onSubmissionsLookup = null;
                        hook.run();
                    }
                    String token = ex.getRequestHeaders().getFirst("X-ERP-Access-Token");
                    if (token != null) {
                        submissionTokens.add(token);
                    }
                    if (forbidSubmissions) {
                        byte[] err =
                                "{\"error\":{\"code\":\"ERP_FORBIDDEN\",\"message\":\"ERP 권한이 없습니다.\",\"details\":[],\"traceId\":\"\"}}"
                                        .getBytes(StandardCharsets.UTF_8);
                        ex.getResponseHeaders().add("Content-Type", "application/json");
                        ex.sendResponseHeaders(403, err.length);
                        ex.getResponseBody().write(err);
                        ex.close();
                        return;
                    }
                    if (failSubmissions) {
                        byte[] err =
                                "{\"error\":{\"code\":\"ERP_UNAVAILABLE\",\"message\":\"장애\",\"details\":[],\"traceId\":\"\"}}"
                                        .getBytes(StandardCharsets.UTF_8);
                        ex.getResponseHeaders().add("Content-Type", "application/json");
                        ex.sendResponseHeaders(503, err.length);
                        ex.getResponseBody().write(err);
                        ex.close();
                        return;
                    }
                    String rawQuery = ex.getRequestURI().getRawQuery();
                    List<String> keys = new ArrayList<>();
                    if (rawQuery != null) {
                        for (String part : rawQuery.split("&")) {
                            if (part.startsWith("transferKeys=")) {
                                for (String k :
                                        part.substring("transferKeys=".length()).split(",")) {
                                    if (!k.isBlank()) {
                                        keys.add(k);
                                    }
                                }
                            }
                        }
                    }
                    List<Map<String, Object>> results = new ArrayList<>();
                    int seq = 201;
                    for (String k : keys) {
                        Map<String, Object> sent = lastSentByKey.get(k);
                        String supplier =
                                sent == null ? "V14" : sent.get("supplierCode").toString();
                        Map<String, Object> override =
                                submissionOverrides.getOrDefault(
                                        k, submissionOverrides.get(supplier));
                        if (override != null) {
                            Map<String, Object> item = new LinkedHashMap<>(override);
                            item.put("transferKey", k);
                            item.put("supplierCode", supplier);
                            if ("RECEIVED".equals(item.get("status"))
                                    && !item.containsKey("content")
                                    && sent != null) {
                                item.put("content", sent);
                            }
                            results.add(item);
                        } else if (sent != null) {
                            results.add(
                                    Map.of(
                                            "transferKey",
                                            k,
                                            "supplierCode",
                                            supplier,
                                            "status",
                                            "RECEIVED",
                                            "receiptNo",
                                            "8000000" + (seq++),
                                            "revision",
                                            1,
                                            "content",
                                            sent));
                        }
                    }
                    byte[] bytes =
                            mapper.writeValueAsBytes(Map.of("data", Map.of("results", results)));
                    ex.getResponseHeaders().add("Content-Type", "application/json");
                    ex.sendResponseHeaders(200, bytes.length);
                    ex.getResponseBody().write(bytes);
                    ex.close();
                });
        server.start();
        registry.add(
                "spring.http.serviceclient.erp.base-url",
                () -> "http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterAll
    static void stop() {
        server.stop(0);
    }

    @Autowired TransferDrafts transferDrafts;
    @Autowired Handoffs handoffs;
    @Autowired Quotes quotes;
    @Autowired JdbcClient jdbc;
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;

    @BeforeEach
    void reset() {
        dropOnSend = false;
        failSubmissions = false;
        forbidSubmissions = false;
        TempCommon.loginEnded = false;
        onSubmissionsLookup = null;
        submissionTokens.clear();
        submissionOverrides.clear();
        lastSentByKey.clear();
        TempCommon.user = new CurrentUser("P20101", Set.of(Role.BUYER));
    }

    @AfterEach
    void restore() {
        TempCommon.loginEnded = false;
        TempCommon.user = new CurrentUser("P20101", Set.of(Role.BUYER));
    }

    private record UnknownSetup(
            HandoffFixtures.ReadySetup fixtures,
            TransferDrafts.TransferDraftResponse draft,
            UUID v14ReceiptId,
            UUID v01ReceiptId,
            UUID v16ReceiptId) {}

    /** V14·V01은 RECEIVED(matched=true), V16만 UNKNOWN(PARTIAL) 상태를 만든다. */
    private UnknownSetup setupPartialWithV16Unknown() {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var draft =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);
        dropOnSend = true;
        submissionOverrides.put("V16", Map.of("status", "NOT_FOUND"));
        var out =
                handoffs.selectAndApprove(
                        HandoffFixtures.LINE,
                        SEND_KEY,
                        new Handoffs.SelectRequest(
                                setup.finalReviewId(),
                                setup.rv14(),
                                "최저가",
                                draft.draftId(),
                                draft.versionNo(),
                                draft.payloadHash()));
        assertThat(out.status()).isEqualTo("PARTIAL");
        submissionTokens.clear();
        return new UnknownSetup(
                setup,
                draft,
                receiptIdOf(setup.rv14()),
                receiptIdOf(setup.rv01()),
                receiptIdOf(setup.rv16()));
    }

    /** 3개 업체 모두 UNKNOWN(EXECUTING) 상태를 만든다. */
    private UnknownSetup setupAllThreeUnknown() {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var draft =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);
        dropOnSend = true;
        failSubmissions = true;
        var out =
                handoffs.selectAndApprove(
                        HandoffFixtures.LINE,
                        SEND_KEY,
                        new Handoffs.SelectRequest(
                                setup.finalReviewId(),
                                setup.rv14(),
                                "최저가",
                                draft.draftId(),
                                draft.versionNo(),
                                draft.payloadHash()));
        assertThat(out.status()).isEqualTo("EXECUTING");
        submissionTokens.clear();
        return new UnknownSetup(
                setup,
                draft,
                receiptIdOf(setup.rv14()),
                receiptIdOf(setup.rv01()),
                receiptIdOf(setup.rv16()));
    }

    /** 세 업체 모두 A-09가 접수 없음이라고 답하게 한다. */
    private void erpKnowsNothing() {
        failSubmissions = false;
        List.of("V14", "V01", "V16")
                .forEach(code -> submissionOverrides.put(code, Map.of("status", "NOT_FOUND")));
    }

    private void assertNotReceivedRefused(UnknownSetup s, int httpStatus, String code)
            throws Exception {
        mvc.perform(
                        post(
                                        "/api/v1/erp-transfers/{draftId}/receipts/{receiptId}/resolve",
                                        s.draft().draftId(),
                                        s.v16ReceiptId())
                                .header("Idempotency-Key", RESOLVE_KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Handoffs.ManualResolveRequest(
                                                        "CONFIRMED_NOT_RECEIVED",
                                                        null,
                                                        null,
                                                        null,
                                                        "ERP 견적 목록에서 미접수로 보고 해소 요청함"))))
                .andExpect(status().is(httpStatus))
                .andExpect(jsonPath("$.error.code").value(code));
        assertThat(
                        jdbc.sql(
                                        "SELECT status FROM venfit.handoff_receipt WHERE handoff_receipt_id = ?")
                                .param(s.v16ReceiptId())
                                .query(String.class)
                                .single())
                .isEqualTo("UNKNOWN");
        assertThat(
                        jdbc.sql(
                                        "SELECT count(*) FROM venfit.work_record WHERE target_type = 'HANDOFF_RECEIPT' AND target_id = ?")
                                .param(s.v16ReceiptId())
                                .query(Integer.class)
                                .single())
                .isZero();
    }

    /** V16을 ERP 확인 없이 접수로 푼 뒤 수정 견적을 받아 정정 새 판을 만든다. */
    private JsonNode patchAfterResolvingWithoutRevision(UnknownSetup s, Integer enteredRevision)
            throws Exception {
        mvc.perform(
                        post(
                                        "/api/v1/erp-transfers/{draftId}/receipts/{receiptId}/resolve",
                                        s.draft().draftId(),
                                        s.v16ReceiptId())
                                .header("Idempotency-Key", RESOLVE_KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Handoffs.ManualResolveRequest(
                                                        "CONFIRMED_RECEIVED",
                                                        "8000000999",
                                                        enteredRevision,
                                                        true,
                                                        "ERP 화면에서 접수번호와 금액 일치 확인 완료"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.erpRevision").isEmpty());
        // 전송이 끝난 묶음도 접수된 견적이 바뀌면 정정 대기로 돌아온다.
        jdbc.sql(
                        "UPDATE venfit.draft SET status = 'CORRECTION_WAIT', completed_at = NULL WHERE draft_id = ?")
                .param(s.draft().draftId())
                .update();
        for (UUID rv : List.of(s.fixtures().rv14(), s.fixtures().rv16())) {
            HandoffFixtures.insertValidQuote(
                    jdbc,
                    rv,
                    "<revised-" + rv + "@t>",
                    "Q2",
                    new BigDecimal("190000.00"),
                    new BigDecimal("95000.00"),
                    8,
                    OffsetDateTime.now(ZoneOffset.UTC));
        }
        return json.readTree(
                        mvc.perform(
                                        patch(
                                                        "/api/v1/erp-transfers/{draftId}",
                                                        s.draft().draftId())
                                                .header("If-Match", s.draft().payloadHash())
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .content("{\"excluded\":[]}"))
                                .andExpect(status().isOk())
                                .andReturn()
                                .getResponse()
                                .getContentAsString())
                .path("data");
    }

    private UUID receiptIdOf(UUID rfqVendorId) {
        return jdbc.sql(
                        "SELECT handoff_receipt_id FROM venfit.handoff_receipt WHERE rfq_vendor_id = ?")
                .param(rfqVendorId)
                .query(UUID.class)
                .single();
    }

    @Test
    void confirmedReceivedWhenA09NotFoundTransitionsToReceivedAndRecordsAudit() throws Exception {
        UnknownSetup s = setupPartialWithV16Unknown();
        String note = "ERP 화면에서 접수번호 8000000999 및 금액과 납기를 직접 확인함";

        Logger handoffLogger = (Logger) LoggerFactory.getLogger("com.venfit.backend.handoff");
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        handoffLogger.addAppender(appender);
        try {
            mvc.perform(
                            post(
                                            "/api/v1/erp-transfers/{draftId}/receipts/{receiptId}/resolve",
                                            s.draft().draftId(),
                                            s.v16ReceiptId())
                                    .header("Idempotency-Key", RESOLVE_KEY_1)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(
                                            json.writeValueAsString(
                                                    new Handoffs.ManualResolveRequest(
                                                            "CONFIRMED_RECEIVED",
                                                            "8000000999",
                                                            null,
                                                            true,
                                                            note))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.draftId").value(s.draft().draftId().toString()))
                    .andExpect(
                            jsonPath("$.data.handoffReceiptId").value(s.v16ReceiptId().toString()))
                    .andExpect(jsonPath("$.data.receiptStatus").value("RECEIVED"))
                    .andExpect(jsonPath("$.data.receiptNo").value("8000000999"))
                    .andExpect(jsonPath("$.data.erpRevision").isEmpty())
                    .andExpect(jsonPath("$.data.matched").value(true))
                    .andExpect(jsonPath("$.data.draftStatus").value("DONE"))
                    .andExpect(jsonPath("$.data.erpLookupStatus").value("NOT_FOUND"))
                    .andExpect(jsonPath("$.data.resolvedBy").value("P20101"))
                    .andExpect(jsonPath("$.data.resolvedAt").isNotEmpty());

            assertThat(submissionTokens).containsExactly("token-P20101"); // 담당자 본인의 조회용 토큰

            var draftRow =
                    jdbc.sql("SELECT status, completed_at FROM venfit.draft WHERE draft_id = ?")
                            .param(s.draft().draftId())
                            .query()
                            .singleRow();
            assertThat(draftRow.get("status")).isEqualTo("DONE");
            assertThat(draftRow.get("completed_at")).isNotNull();

            String execStatus =
                    jdbc.sql("SELECT status FROM venfit.execution").query(String.class).single();
            assertThat(execStatus).isEqualTo("SUCCEEDED");

            var audit =
                    jdbc.sql(
                                    """
                                    SELECT kind, actor_kind, actor, from_status, to_status, detail::text AS detail
                                    FROM venfit.work_record
                                    WHERE target_type = 'HANDOFF_RECEIPT' AND target_id = ?\
                                    """)
                            .param(s.v16ReceiptId())
                            .query()
                            .singleRow();
            assertThat(audit.get("kind")).isEqualTo("STATUS_CHANGED");
            assertThat(audit.get("actor_kind")).isEqualTo("USER");
            assertThat(audit.get("actor")).isEqualTo("P20101");
            assertThat(audit.get("from_status")).isEqualTo("UNKNOWN");
            assertThat(audit.get("to_status")).isEqualTo("RECEIVED");
            JsonNode detail = json.readTree(audit.get("detail").toString());
            assertThat(detail.path("action").asString()).isEqualTo("MANUAL_RESOLVE_RECEIVED");
            assertThat(detail.path("actor").asString()).isEqualTo("P20101");
            assertThat(detail.path("idempotency_key").asString()).isEqualTo(RESOLVE_KEY_1);
            assertThat(detail.path("payload_hash").asString()).isNotBlank();
            assertThat(detail.path("receipt_no").asString()).isEqualTo("8000000999");
            assertThat(detail.path("content_confirmed").asBoolean()).isTrue();
            assertThat(detail.has("erp_revision")).isFalse();
            assertThat(detail.path("evidence_note").asString()).isEqualTo(note);
            assertThat(detail.path("erp_lookup_status").asString()).isEqualTo("NOT_FOUND");

            for (ILoggingEvent ev : appender.list) {
                assertThat(ev.getFormattedMessage()).doesNotContain(note).doesNotContain("token-");
            }
        } finally {
            handoffLogger.detachAppender(appender);
        }
    }

    @Test
    void confirmedReceivedWhenA09UnavailableProceedsWithOperatorValues() throws Exception {
        UnknownSetup s = setupPartialWithV16Unknown();
        failSubmissions = true;

        mvc.perform(
                        post(
                                        "/api/v1/erp-transfers/{draftId}/receipts/{receiptId}/resolve",
                                        s.draft().draftId(),
                                        s.v16ReceiptId())
                                .header("Idempotency-Key", RESOLVE_KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Handoffs.ManualResolveRequest(
                                                        "CONFIRMED_RECEIVED",
                                                        "8000000777",
                                                        2,
                                                        true,
                                                        "ERP 장애 중 담당자가 ERP 화면에서 직접 접수번호 확인"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.receiptStatus").value("RECEIVED"))
                .andExpect(jsonPath("$.data.receiptNo").value("8000000777"))
                .andExpect(jsonPath("$.data.erpRevision").isEmpty())
                .andExpect(jsonPath("$.data.matched").value(true))
                .andExpect(jsonPath("$.data.draftStatus").value("DONE"))
                .andExpect(jsonPath("$.data.erpLookupStatus").value("UNAVAILABLE"));

        String detailJson =
                jdbc.sql(
                                """
                                SELECT detail::text FROM venfit.work_record
                                WHERE target_type = 'HANDOFF_RECEIPT' AND target_id = ?\
                                """)
                        .param(s.v16ReceiptId())
                        .query(String.class)
                        .single();
        assertThat(json.readTree(detailJson).path("erp_lookup_status").asString())
                .isEqualTo("UNAVAILABLE");
        assertThat(json.readTree(detailJson).path("entered_revision").asInt()).isEqualTo(2);
    }

    @Test
    void confirmedReceivedWhenA09ReceivedAdoptsAuthoritativeReceiptAndContentMatch()
            throws Exception {
        UnknownSetup s = setupPartialWithV16Unknown();
        submissionOverrides.put(
                "V16", Map.of("status", "RECEIVED", "receiptNo", "8000000888", "revision", 3));

        mvc.perform(
                        post(
                                        "/api/v1/erp-transfers/{draftId}/receipts/{receiptId}/resolve",
                                        s.draft().draftId(),
                                        s.v16ReceiptId())
                                .header("Idempotency-Key", RESOLVE_KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Handoffs.ManualResolveRequest(
                                                        "CONFIRMED_RECEIVED",
                                                        "MANUAL-IGNORED",
                                                        1,
                                                        true,
                                                        "ERP 화면 확인 후 수동 해소 요청함 (재대조 우선)"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.receiptStatus").value("RECEIVED"))
                .andExpect(jsonPath("$.data.receiptNo").value("8000000888"))
                .andExpect(jsonPath("$.data.erpRevision").value(3))
                .andExpect(jsonPath("$.data.matched").value(true))
                .andExpect(jsonPath("$.data.draftStatus").value("DONE"))
                .andExpect(jsonPath("$.data.erpLookupStatus").value("RECEIVED"));
    }

    @Test
    void confirmedReceivedWhenA09ReceivedWithMismatchedContentSetsMatchedFalseAndCorrectionWait()
            throws Exception {
        UnknownSetup s = setupPartialWithV16Unknown();
        Map<String, Object> badContent = new LinkedHashMap<>();
        badContent.put("supplierCode", "V16");
        badContent.put("rfqNo", "7000000109");
        badContent.put("lineNo", "00001");
        badContent.put("uom", "EA");
        badContent.put("qty", "2.000");
        badContent.put("finalAmount", "999999.00");
        badContent.put("leadTimeDays", 12);
        submissionOverrides.put(
                "V16",
                Map.of(
                        "status",
                        "RECEIVED",
                        "receiptNo",
                        "8000000889",
                        "revision",
                        2,
                        "content",
                        badContent));

        mvc.perform(
                        post(
                                        "/api/v1/erp-transfers/{draftId}/receipts/{receiptId}/resolve",
                                        s.draft().draftId(),
                                        s.v16ReceiptId())
                                .header("Idempotency-Key", RESOLVE_KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Handoffs.ManualResolveRequest(
                                                        "CONFIRMED_RECEIVED",
                                                        "MANUAL-999",
                                                        1,
                                                        true,
                                                        "ERP 화면에서 접수 확인했으나 실제 금액은 재대조 결과 반영"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.receiptStatus").value("RECEIVED"))
                .andExpect(jsonPath("$.data.receiptNo").value("8000000889"))
                .andExpect(jsonPath("$.data.erpRevision").value(2))
                .andExpect(jsonPath("$.data.matched").value(false))
                .andExpect(jsonPath("$.data.draftStatus").value("CORRECTION_WAIT"))
                .andExpect(jsonPath("$.data.erpLookupStatus").value("RECEIVED"));
    }

    @Test
    void confirmedReceivedWhenA09RejectedThrows409WithReasonAndKeepsUnknown() throws Exception {
        UnknownSetup s = setupPartialWithV16Unknown();
        submissionOverrides.put(
                "V16", Map.of("status", "REJECTED", "rejectReason", "SUPPLIER_BLOCKED"));

        mvc.perform(
                        post(
                                        "/api/v1/erp-transfers/{draftId}/receipts/{receiptId}/resolve",
                                        s.draft().draftId(),
                                        s.v16ReceiptId())
                                .header("Idempotency-Key", RESOLVE_KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Handoffs.ManualResolveRequest(
                                                        "CONFIRMED_RECEIVED",
                                                        "8000000999",
                                                        1,
                                                        true,
                                                        "담당자 오판으로 접수 확인 시도했으나 실제 ERP 거절"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ALREADY_COMPLETED"))
                .andExpect(jsonPath("$.error.details[0]").value("SUPPLIER_BLOCKED"));

        String receiptStatus =
                jdbc.sql("SELECT status FROM venfit.handoff_receipt WHERE handoff_receipt_id = ?")
                        .param(s.v16ReceiptId())
                        .query(String.class)
                        .single();
        assertThat(receiptStatus).isEqualTo("UNKNOWN");

        int auditCount =
                jdbc.sql(
                                "SELECT count(*) FROM venfit.work_record WHERE target_type = 'HANDOFF_RECEIPT' AND target_id = ?")
                        .param(s.v16ReceiptId())
                        .query(Integer.class)
                        .single();
        assertThat(auditCount).isZero();
    }

    @Test
    void confirmedNotReceivedUnblocksPatchU129AndReapproveU131() throws Exception {
        UnknownSetup s = setupPartialWithV16Unknown();

        // UNKNOWN 상태에서는 U-129(PATCH)가 409 TRANSFER_IN_PROGRESS로 막힌다.
        mvc.perform(
                        patch("/api/v1/erp-transfers/{draftId}", s.draft().draftId())
                                .header("If-Match", s.draft().payloadHash())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"excluded\":[]}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("TRANSFER_IN_PROGRESS"));

        // CONFIRMED_NOT_RECEIVED로 수동 해소 -> A-09를 한 번 조회해 NOT_FOUND를 확인, FAILED + CORRECTION_WAIT
        mvc.perform(
                        post(
                                        "/api/v1/erp-transfers/{draftId}/receipts/{receiptId}/resolve",
                                        s.draft().draftId(),
                                        s.v16ReceiptId())
                                .header("Idempotency-Key", RESOLVE_KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Handoffs.ManualResolveRequest(
                                                        "CONFIRMED_NOT_RECEIVED",
                                                        null,
                                                        null,
                                                        null,
                                                        "ERP 견적 목록 전수 조회 결과 V16 미접수 확인 완료"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.receiptStatus").value("FAILED"))
                .andExpect(jsonPath("$.data.receiptNo").isEmpty())
                .andExpect(jsonPath("$.data.erpRevision").isEmpty())
                .andExpect(jsonPath("$.data.matched").isEmpty())
                .andExpect(jsonPath("$.data.draftStatus").value("CORRECTION_WAIT"))
                .andExpect(jsonPath("$.data.erpLookupStatus").value("NOT_FOUND"))
                .andExpect(jsonPath("$.data.resolvedBy").value("P20101"));

        assertThat(submissionTokens)
                .hasSize(1)
                .allSatisfy(tok -> assertThat(tok).doesNotContain("-write"));
        String rejectReason =
                jdbc.sql(
                                "SELECT reject_reason FROM venfit.handoff_receipt WHERE handoff_receipt_id = ?")
                        .param(s.v16ReceiptId())
                        .query(String.class)
                        .single();
        assertThat(rejectReason).isEqualTo("MANUAL_CONFIRMED_NOT_RECEIVED");

        // U-129(PATCH)가 즉시 풀려 V16만 담은 v2(APPROVAL_WAIT) 생성 가능
        String v2Body =
                mvc.perform(
                                patch("/api/v1/erp-transfers/{draftId}", s.draft().draftId())
                                        .header("If-Match", s.draft().payloadHash())
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content("{\"excluded\":[]}"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.versionNo").value(2))
                        .andExpect(jsonPath("$.data.targets.length()").value(1))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        String hashV2 = json.readTree(v2Body).path("data").path("payloadHash").asString();

        // U-131(reapprove)도 즉시 풀려 재전송 후 DONE 도달. ERP는 미접수로 푼 건을 여전히 모른다.
        dropOnSend = false;
        submissionOverrides.clear();
        submissionOverrides.put(s.v16ReceiptId().toString(), Map.of("status", "NOT_FOUND"));
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/approve", s.draft().draftId())
                                .header("Idempotency-Key", "33333333333333333333333333333333")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Handoffs.ReapproveRequest(2, hashV2))))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("DONE"));
    }

    @Test
    void confirmedNotReceivedUnblocksRevokeU099() throws Exception {
        UnknownSetup s = setupAllThreeUnknown();

        // UNKNOWN 상태에서는 U-099(revoke)가 409 TRANSFER_IN_PROGRESS로 막힌다.
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/revoke", s.draft().draftId())
                                .header("Idempotency-Key", "44444444444444444444444444444441")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"reason\":\"전송 철회 요청\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("TRANSFER_IN_PROGRESS"));

        erpKnowsNothing();
        // 3건 모두 CONFIRMED_NOT_RECEIVED 해소 -> execution=FAILED, draft=CORRECTION_WAIT
        var req =
                new Handoffs.ManualResolveRequest(
                        "CONFIRMED_NOT_RECEIVED", null, null, null, "ERP 전송 실패 확인 및 미접수 확정 완료");
        mvc.perform(
                        post(
                                        "/api/v1/erp-transfers/{draftId}/receipts/{receiptId}/resolve",
                                        s.draft().draftId(),
                                        s.v14ReceiptId())
                                .header("Idempotency-Key", RESOLVE_KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(req)))
                .andExpect(status().isOk());
        mvc.perform(
                        post(
                                        "/api/v1/erp-transfers/{draftId}/receipts/{receiptId}/resolve",
                                        s.draft().draftId(),
                                        s.v01ReceiptId())
                                .header("Idempotency-Key", RESOLVE_KEY_2)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(req)))
                .andExpect(status().isOk());
        mvc.perform(
                        post(
                                        "/api/v1/erp-transfers/{draftId}/receipts/{receiptId}/resolve",
                                        s.draft().draftId(),
                                        s.v16ReceiptId())
                                .header("Idempotency-Key", RESOLVE_KEY_3)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(req)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.draftStatus").value("CORRECTION_WAIT"));

        assertThat(jdbc.sql("SELECT status FROM venfit.execution").query(String.class).single())
                .isEqualTo("FAILED");

        // U-099(revoke)가 즉시 풀려 WITHDRAWN 성공
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/revoke", s.draft().draftId())
                                .header("Idempotency-Key", "44444444444444444444444444444442")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"reason\":\"전송 미접수 확정 후 승인 철회\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.decision").value("WITHDRAWN"));
    }

    @Test
    void idempotencyReplayReturnsPreviousResponseAndDifferentBodyReturns409Conflict()
            throws Exception {
        UnknownSetup s = setupPartialWithV16Unknown();
        var req =
                new Handoffs.ManualResolveRequest(
                        "CONFIRMED_RECEIVED", "8000000999", 1, true, "ERP 화면에서 접수번호와 금액 일치 확인 완료");

        String firstBody =
                mvc.perform(
                                post(
                                                "/api/v1/erp-transfers/{draftId}/receipts/{receiptId}/resolve",
                                                s.draft().draftId(),
                                                s.v16ReceiptId())
                                        .header("Idempotency-Key", RESOLVE_KEY_1)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(json.writeValueAsString(req)))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        JsonNode firstData = json.readTree(firstBody).path("data");
        assertThat(submissionTokens).hasSize(1);

        // 같은 키 + 같은 본문 -> A-09 재호출 없이 200 동일 응답 재생
        String replayBody =
                mvc.perform(
                                post(
                                                "/api/v1/erp-transfers/{draftId}/receipts/{receiptId}/resolve",
                                                s.draft().draftId(),
                                                s.v16ReceiptId())
                                        .header("Idempotency-Key", RESOLVE_KEY_1)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(json.writeValueAsString(req)))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        JsonNode replayData = json.readTree(replayBody).path("data");
        assertThat(replayData).isEqualTo(firstData);
        assertThat(submissionTokens).hasSize(1);

        // 같은 키 + 다른 본문 -> 409 IDEMPOTENCY_CONFLICT
        var differentBody =
                new Handoffs.ManualResolveRequest(
                        "CONFIRMED_RECEIVED", "8000000000", 1, true, "ERP 화면에서 접수번호와 금액 일치 확인 완료");
        mvc.perform(
                        post(
                                        "/api/v1/erp-transfers/{draftId}/receipts/{receiptId}/resolve",
                                        s.draft().draftId(),
                                        s.v16ReceiptId())
                                .header("Idempotency-Key", RESOLVE_KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(differentBody)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("IDEMPOTENCY_CONFLICT"));

        // 같은 키를 다른 접수행에 재사용 -> 409 IDEMPOTENCY_CONFLICT
        mvc.perform(
                        post(
                                        "/api/v1/erp-transfers/{draftId}/receipts/{receiptId}/resolve",
                                        s.draft().draftId(),
                                        s.v14ReceiptId())
                                .header("Idempotency-Key", RESOLVE_KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(req)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("IDEMPOTENCY_CONFLICT"));
    }

    @Test
    void nonUnknownAndConcurrentRaceReturn409AlreadyCompletedWithoutOverwrite() throws Exception {
        UnknownSetup s = setupPartialWithV16Unknown();
        var req =
                new Handoffs.ManualResolveRequest(
                        "CONFIRMED_RECEIVED", "8000000999", 1, true, "ERP 화면에서 접수번호와 금액 일치 확인 완료");

        // 이미 RECEIVED 상태인 V14 행 -> 409 ALREADY_COMPLETED
        mvc.perform(
                        post(
                                        "/api/v1/erp-transfers/{draftId}/receipts/{receiptId}/resolve",
                                        s.draft().draftId(),
                                        s.v14ReceiptId())
                                .header("Idempotency-Key", RESOLVE_KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(req)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ALREADY_COMPLETED"));

        // A-09 조회 도중 배경 대사가 먼저 UNKNOWN -> RECEIVED로 확정한 경합 상황 재현 -> WHERE status = 'UNKNOWN' 펜싱으로
        // 409 차단
        onSubmissionsLookup =
                () ->
                        jdbc.sql(
                                        """
                                        UPDATE venfit.handoff_receipt
                                        SET status = 'RECEIVED', receipt_no = 'ERP-WIN-01', erp_revision = 1, matched = true, updated_at = now()
                                        WHERE handoff_receipt_id = ?\
                                        """)
                                .param(s.v16ReceiptId())
                                .update();

        mvc.perform(
                        post(
                                        "/api/v1/erp-transfers/{draftId}/receipts/{receiptId}/resolve",
                                        s.draft().draftId(),
                                        s.v16ReceiptId())
                                .header("Idempotency-Key", RESOLVE_KEY_2)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(req)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ALREADY_COMPLETED"));

        // 먼저 확정된 ERP-WIN-01이 덮어쓰이지 않았다.
        String savedReceiptNo =
                jdbc.sql(
                                "SELECT receipt_no FROM venfit.handoff_receipt WHERE handoff_receipt_id = ?")
                        .param(s.v16ReceiptId())
                        .query(String.class)
                        .single();
        assertThat(savedReceiptNo).isEqualTo("ERP-WIN-01");
    }

    @Test
    void concurrentSameKeyResolvesOnceAndReplaysCleanly() {
        UnknownSetup s = setupPartialWithV16Unknown();
        var req =
                new Handoffs.ManualResolveRequest(
                        "CONFIRMED_RECEIVED",
                        "8000000999",
                        1,
                        true,
                        "동시 요청에서도 한 번만 기록되고 같은 결과를 돌려준다");

        CompletableFuture<Handoffs.ManualResolveResponse> c1 =
                CompletableFuture.supplyAsync(() ->
                        handoffs.resolveUnknown(
                                s.draft().draftId(), s.v16ReceiptId(), RESOLVE_KEY_1, req));
        CompletableFuture<Handoffs.ManualResolveResponse> c2 =
                CompletableFuture.supplyAsync(() ->
                        handoffs.resolveUnknown(
                                s.draft().draftId(), s.v16ReceiptId(), RESOLVE_KEY_1, req));

        var r1 = c1.join();
        var r2 = c2.join();
        assertThat(r1.receiptNo()).isEqualTo("8000000999");
        assertThat(r2).isEqualTo(r1);

        int auditCount =
                jdbc.sql(
                                "SELECT count(*) FROM venfit.work_record WHERE target_type = 'HANDOFF_RECEIPT' AND target_id = ?")
                        .param(s.v16ReceiptId())
                        .query(Integer.class)
                        .single();
        assertThat(auditCount).isEqualTo(1);
    }

    @Test
    void validationAndAuthorizationAndNotFoundChecks() throws Exception {
        UnknownSetup s = setupAllThreeUnknown();
        String url = "/api/v1/erp-transfers/{draftId}/receipts/{receiptId}/resolve";

        // 1) evidenceNote 누락·공백·10자 미만 -> 422 EVIDENCE_REQUIRED
        for (String badNote : List.of("", "         ", "짧은근거9자입니다")) {
            mvc.perform(
                            post(url, s.draft().draftId(), s.v14ReceiptId())
                                    .header("Idempotency-Key", RESOLVE_KEY_1)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(
                                            json.writeValueAsString(
                                                    new Handoffs.ManualResolveRequest(
                                                            "CONFIRMED_RECEIVED",
                                                            "8000000101",
                                                            1,
                                                            true,
                                                            badNote))))
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.error.code").value("EVIDENCE_REQUIRED"));
        }

        // 2) evidenceNote 500자 초과 -> 422 VALIDATION_FAILED
        mvc.perform(
                        post(url, s.draft().draftId(), s.v14ReceiptId())
                                .header("Idempotency-Key", RESOLVE_KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Handoffs.ManualResolveRequest(
                                                        "CONFIRMED_RECEIVED",
                                                        "8000000101",
                                                        1,
                                                        true,
                                                        "가".repeat(501)))))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));

        // 3) CONFIRMED_RECEIVED에 receiptNo 누락·64자 초과·revision<=0 -> 422 VALIDATION_FAILED
        mvc.perform(
                        post(url, s.draft().draftId(), s.v14ReceiptId())
                                .header("Idempotency-Key", RESOLVE_KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Handoffs.ManualResolveRequest(
                                                        "CONFIRMED_RECEIVED",
                                                        null,
                                                        1,
                                                        true,
                                                        "충분히 긴 확인 근거 문구입니다"))))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));

        mvc.perform(
                        post(url, s.draft().draftId(), s.v14ReceiptId())
                                .header("Idempotency-Key", RESOLVE_KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Handoffs.ManualResolveRequest(
                                                        "CONFIRMED_RECEIVED",
                                                        "R".repeat(65),
                                                        1,
                                                        true,
                                                        "충분히 긴 확인 근거 문구입니다"))))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));

        mvc.perform(
                        post(url, s.draft().draftId(), s.v14ReceiptId())
                                .header("Idempotency-Key", RESOLVE_KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Handoffs.ManualResolveRequest(
                                                        "CONFIRMED_RECEIVED",
                                                        "8000000101",
                                                        0,
                                                        true,
                                                        "충분히 긴 확인 근거 문구입니다"))))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));

        // 4) CONFIRMED_NOT_RECEIVED에 receiptNo 또는 revision 지정 -> 422 VALIDATION_FAILED
        mvc.perform(
                        post(url, s.draft().draftId(), s.v14ReceiptId())
                                .header("Idempotency-Key", RESOLVE_KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Handoffs.ManualResolveRequest(
                                                        "CONFIRMED_NOT_RECEIVED",
                                                        "8000000101",
                                                        null,
                                                        null,
                                                        "충분히 긴 확인 근거 문구입니다"))))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));

        mvc.perform(
                        post(url, s.draft().draftId(), s.v14ReceiptId())
                                .header("Idempotency-Key", RESOLVE_KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Handoffs.ManualResolveRequest(
                                                        "CONFIRMED_NOT_RECEIVED",
                                                        null,
                                                        null,
                                                        true,
                                                        "충분히 긴 확인 근거 문구입니다"))))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));

        // CONFIRMED_RECEIVED인데 내용 일치를 확인하지 않음 -> 422 VALIDATION_FAILED
        for (Boolean notConfirmed : new Boolean[] {null, false}) {
            mvc.perform(
                            post(url, s.draft().draftId(), s.v14ReceiptId())
                                    .header("Idempotency-Key", RESOLVE_KEY_1)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(
                                            json.writeValueAsString(
                                                    new Handoffs.ManualResolveRequest(
                                                            "CONFIRMED_RECEIVED",
                                                            "8000000101",
                                                            1,
                                                            notConfirmed,
                                                            "충분히 긴 확인 근거 문구입니다"))))
                    .andExpect(status().isUnprocessableContent())
                    .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
        }

        // 5) 잘못된 resolution, 누락된 Idempotency-Key -> 422 VALIDATION_FAILED
        mvc.perform(
                        post(url, s.draft().draftId(), s.v14ReceiptId())
                                .header("Idempotency-Key", RESOLVE_KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Handoffs.ManualResolveRequest(
                                                        "INVALID",
                                                        "8000000101",
                                                        1,
                                                        true,
                                                        "충분히 긴 확인 근거 문구입니다"))))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));

        mvc.perform(
                        post(url, s.draft().draftId(), s.v14ReceiptId())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Handoffs.ManualResolveRequest(
                                                        "CONFIRMED_NOT_RECEIVED",
                                                        null,
                                                        null,
                                                        null,
                                                        "충분히 긴 확인 근거 문구입니다"))))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));

        // 6) 없는 draftId 또는 다른 묶음의 receiptId -> 404 NOT_FOUND
        var validNotReceived =
                new Handoffs.ManualResolveRequest(
                        "CONFIRMED_NOT_RECEIVED", null, null, null, "ERP 견적 목록에서 미접수 확인 완료");
        mvc.perform(
                        post(url, UUID.randomUUID(), s.v14ReceiptId())
                                .header("Idempotency-Key", RESOLVE_KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(validNotReceived)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));

        mvc.perform(
                        post(url, s.draft().draftId(), UUID.randomUUID())
                                .header("Idempotency-Key", RESOLVE_KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(validNotReceived)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));

        // 7) 권한: REQUESTER -> 403 FORBIDDEN, 담당 아닌 BUYER -> 404 NOT_FOUND
        TempCommon.user = new CurrentUser("M20101", Set.of(Role.REQUESTER));
        mvc.perform(
                        post(url, s.draft().draftId(), s.v14ReceiptId())
                                .header("Idempotency-Key", RESOLVE_KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(validNotReceived)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));

        TempCommon.user = new CurrentUser("P99999", Set.of(Role.BUYER));
        mvc.perform(
                        post(url, s.draft().draftId(), s.v14ReceiptId())
                                .header("Idempotency-Key", RESOLVE_KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(validNotReceived)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));

        // 8) 조회만 할 수 있는 ADMIN·OPERATOR -> 403 FORBIDDEN, 담당 BUYER -> 200
        erpKnowsNothing();
        for (Role role : List.of(Role.ADMIN, Role.OPERATOR)) {
            TempCommon.user = new CurrentUser("A00001", Set.of(role));
            mvc.perform(
                            post(url, s.draft().draftId(), s.v14ReceiptId())
                                    .header("Idempotency-Key", RESOLVE_KEY_2)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(json.writeValueAsString(validNotReceived)))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
        }

        TempCommon.user = new CurrentUser("P20101", Set.of(Role.BUYER));
        mvc.perform(
                        post(url, s.draft().draftId(), s.v16ReceiptId())
                                .header("Idempotency-Key", RESOLVE_KEY_4)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(validNotReceived)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.resolvedBy").value("P20101"));
    }

    @Test
    void confirmedNotReceivedIsRefusedWhenErpAlreadyHasResult() throws Exception {
        UnknownSetup s = setupPartialWithV16Unknown();
        submissionOverrides.put(
                "V16", Map.of("status", "RECEIVED", "receiptNo", "8000000888", "revision", 1));
        assertNotReceivedRefused(s, 409, "ALREADY_COMPLETED");
        submissionOverrides.put(
                "V16", Map.of("status", "REJECTED", "rejectReason", "SUPPLIER_BLOCKED"));
        assertNotReceivedRefused(s, 409, "ALREADY_COMPLETED");
    }

    @Test
    void confirmedNotReceivedIsRefusedWhenErpCannotTell() throws Exception {
        UnknownSetup s = setupPartialWithV16Unknown();
        failSubmissions = true;
        assertNotReceivedRefused(s, 503, "ERP_UNAVAILABLE");
        failSubmissions = false;
        submissionOverrides.put("V16", Map.of("status", "UNKNOWN"));
        assertNotReceivedRefused(s, 503, "ERP_UNAVAILABLE");
        // 응답에 이 건이 없음
        submissionOverrides.clear();
        lastSentByKey.clear();
        assertNotReceivedRefused(s, 503, "ERP_UNAVAILABLE");
    }

    /** 로그인 만료와 ERP 권한 거절은 조회 장애와 다르다. 접수됨으로도 풀지 않고 그대로 알린다. */
    @ParameterizedTest
    @EnumSource(
            value = ErrorCode.class,
            names = {"AUTH_REQUIRED", "ERP_FORBIDDEN"})
    void erpRefusalIsNotTreatedAsOutage(ErrorCode refusal) throws Exception {
        UnknownSetup s = setupPartialWithV16Unknown();
        refuse(refusal);
        assertNotReceivedRefused(s, refusal.status, refusal.name());
        assertThatThrownBy(() ->
                        handoffs.resolveUnknown(
                                s.draft().draftId(),
                                s.v16ReceiptId(),
                                RESOLVE_KEY_1,
                                new Handoffs.ManualResolveRequest(
                                        "CONFIRMED_RECEIVED",
                                        "8000000999",
                                        null,
                                        true,
                                        "ERP 화면에서 접수번호 확인 완료")))
                .isInstanceOfSatisfying(
                        ApiException.class, e -> assertThat(e.code()).isEqualTo(refusal));

        refuse(null);
        handoffs.resolveUnknown(
                s.draft().draftId(),
                s.v16ReceiptId(),
                RESOLVE_KEY_1,
                new Handoffs.ManualResolveRequest(
                        "CONFIRMED_NOT_RECEIVED", null, null, null, "ERP 견적 목록에서 미접수 확인 완료"));
        var v2 =
                transferDrafts.patchForBuyer(
                        s.draft().draftId(),
                        s.draft().payloadHash(),
                        new TransferDrafts.PatchDraftRequest(List.of()));
        submissionTokens.clear();
        refuse(refusal);
        assertReapproveRefused(
                s, new Handoffs.ReapproveRequest(v2.versionNo(), v2.payloadHash()), refusal);
        assertThat(submissionTokens)
                .isEqualTo(
                        refusal == ErrorCode.ERP_FORBIDDEN ? List.of("token-P20101") : List.of());
    }

    private static void refuse(ErrorCode code) {
        TempCommon.loginEnded = code == ErrorCode.AUTH_REQUIRED;
        forbidSubmissions = code == ErrorCode.ERP_FORBIDDEN;
    }

    /** 정정에 쓸 ERP의 접수번호를 물을 때도 거절을 장애로 바꾸지 않는다. */
    @Test
    void refusalWhileFillingTheReceiptForCorrectionIsPassedOn() throws Exception {
        UnknownSetup s = setupPartialWithV16Unknown();
        JsonNode patched = patchAfterResolvingWithoutRevision(s, null);
        forbidSubmissions = true;
        mvc.perform(
                        patch("/api/v1/erp-transfers/{draftId}", s.draft().draftId())
                                .header("If-Match", patched.path("payloadHash").asString())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"excluded\":[]}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("ERP_FORBIDDEN"));
    }

    /** 접수로 풀어 실행이 성공으로 끝난 뒤 ERP가 거절했음을 알게 돼 접수된 업체가 없으면 승인을 철회할 수 있다. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void approvalCanBeRevokedWhenErpTurnsOutToHaveReceivedNothing(boolean v16NeverSent) {
        UnknownSetup s = setupAllThreeUnknown();
        Map<UUID, String> resolveKeys =
                new LinkedHashMap<>(
                        Map.of(s.v14ReceiptId(), RESOLVE_KEY_1, s.v01ReceiptId(), RESOLVE_KEY_2));
        if (v16NeverSent) {
            jdbc.sql(
                            "UPDATE venfit.handoff_receipt SET status = 'FAILED' WHERE handoff_receipt_id = ?")
                    .param(s.v16ReceiptId())
                    .update();
        } else {
            resolveKeys.put(s.v16ReceiptId(), RESOLVE_KEY_3);
        }
        failSubmissions = false;
        List.of("V14", "V01", "V16")
                .forEach(code ->
                        submissionOverrides.put(
                                code,
                                Map.of("status", "REJECTED", "rejectReason", "SUPPLIER_BLOCKED")));
        onSubmissionsLookup =
                () -> {
                    failSubmissions = true;
                    CompletableFuture.runAsync(() ->
                                    resolveKeys.forEach((receiptId, key) ->
                                            handoffs.resolveUnknown(
                                                    s.draft().draftId(),
                                                    receiptId,
                                                    key,
                                                    new Handoffs.ManualResolveRequest(
                                                            "CONFIRMED_RECEIVED",
                                                            "8000000999",
                                                            null,
                                                            true,
                                                            "ERP 화면에서 접수번호 확인 완료"))))
                            .join();
                    assertThat(
                                    jdbc.sql("SELECT status FROM venfit.execution")
                                            .query(String.class)
                                            .single())
                            .isEqualTo("SUCCEEDED");
                    failSubmissions = false;
                };
        handoffs.reconcileForUser(s.draft().draftId());
        assertThat(draftStatus(s.draft().draftId())).isEqualTo("CORRECTION_WAIT");
        assertThat(jdbc.sql("SELECT status FROM venfit.execution").query(String.class).single())
                .isEqualTo(v16NeverSent ? "FAILED" : "REJECTED");
        assertThat(
                        handoffs.revokeForBuyer(
                                        s.draft().draftId(),
                                        "44444444444444444444444444444443",
                                        new Handoffs.RevokeRequest("ERP가 모두 거절함"))
                                .decision())
                .isEqualTo("WITHDRAWN");
    }

    /** 먼저 시작한 대사가 ERP의 답을 받아 오는 사이 담당자가 ERP 확인 없이 접수로 풀어 묶음이 끝났어도, ERP의 답을 반영한다. */
    @ParameterizedTest
    @ValueSource(strings = {"REJECTED", "MISMATCH", "MATCH"})
    void erpAnswerSeenByReconcileWinsOverUnconfirmedManualReceived(String answer) {
        UnknownSetup s = setupPartialWithV16Unknown();
        submissionOverrides.put(
                "V16",
                switch (answer) {
                    case "REJECTED" ->
                            Map.of("status", "REJECTED", "rejectReason", "SUPPLIER_BLOCKED");
                    case "MISMATCH" ->
                            Map.of(
                                    "status",
                                    "RECEIVED",
                                    "receiptNo",
                                    "8000000888",
                                    "revision",
                                    2,
                                    "content",
                                    Map.of("supplierCode", "V16", "finalAmount", "1.00"));
                    default ->
                            Map.of("status", "RECEIVED", "receiptNo", "8000000888", "revision", 2);
                });
        // 대사의 조회가 응답하기 전에 담당자의 조회는 실패하고 접수로 푼다.
        onSubmissionsLookup =
                () -> {
                    failSubmissions = true;
                    CompletableFuture.runAsync(() ->
                                    handoffs.resolveUnknown(
                                            s.draft().draftId(),
                                            s.v16ReceiptId(),
                                            RESOLVE_KEY_1,
                                            new Handoffs.ManualResolveRequest(
                                                    "CONFIRMED_RECEIVED",
                                                    "8000000999",
                                                    null,
                                                    true,
                                                    "ERP 화면에서 접수번호 확인 완료")))
                            .join();
                    assertThat(draftStatus(s.draft().draftId())).isEqualTo("DONE");
                    failSubmissions = false;
                };
        handoffs.reconcileForUser(s.draft().draftId());

        assertThat(
                        jdbc.sql(
                                        "SELECT concat_ws(' ', status, receipt_no, erp_revision, matched) FROM venfit.handoff_receipt WHERE handoff_receipt_id = ?")
                                .param(s.v16ReceiptId())
                                .query(String.class)
                                .single())
                .isEqualTo(
                        switch (answer) {
                            case "REJECTED" -> "REJECTED";
                            case "MISMATCH" -> "RECEIVED 8000000888 2 f";
                            default -> "RECEIVED 8000000888 2 t";
                        });
        assertThat(draftStatus(s.draft().draftId()))
                .isEqualTo("MATCH".equals(answer) ? "DONE" : "CORRECTION_WAIT");
        assertThat(
                        jdbc.sql(
                                        "SELECT detail->>'action' FROM venfit.work_record WHERE target_type = 'HANDOFF_RECEIPT' AND target_id = ? ORDER BY work_record_id")
                                .param(s.v16ReceiptId())
                                .query(String.class)
                                .list())
                .containsExactly(
                        "MANUAL_RESOLVE_RECEIVED",
                        ("REJECTED".equals(answer) ? "REJECTED" : "RECEIVED")
                                + "_AFTER_MANUAL_RESOLVE");
    }

    /** 담당자가 판 번호를 틀리게 적었어도 정정에는 ERP의 값을 쓴다. */
    @ParameterizedTest
    @NullSource
    @ValueSource(ints = 9)
    void correctionAfterUnconfirmedResolveUsesReceiptFromErp(Integer enteredRevision)
            throws Exception {
        UnknownSetup s = setupPartialWithV16Unknown();
        JsonNode patched = patchAfterResolvingWithoutRevision(s, enteredRevision);
        assertThat(patched.path("targets")).hasSize(1); // ERP가 V16을 여전히 모르므로 V14만
        assertThat(patched.path("excluded").get(0).path("rfqVendorId").asString())
                .isEqualTo(s.fixtures().rv16().toString());
        assertThat(patched.path("excluded").get(0).path("reason").asString())
                .isEqualTo("ERP_NOT_READY");

        // ERP 조회에 V16이 보이면 ERP의 접수번호와 판 번호로 정정 전송까지 된다.
        submissionOverrides.put(
                "V16", Map.of("status", "RECEIVED", "receiptNo", "8000000888", "revision", 3));
        patched =
                json.readTree(
                                mvc.perform(
                                                patch(
                                                                "/api/v1/erp-transfers/{draftId}",
                                                                s.draft().draftId())
                                                        .header(
                                                                "If-Match",
                                                                patched.path("payloadHash")
                                                                        .asString())
                                                        .contentType(MediaType.APPLICATION_JSON)
                                                        .content("{\"excluded\":[]}"))
                                        .andExpect(status().isOk())
                                        .andExpect(jsonPath("$.data.targets.length()").value(2))
                                        .andReturn()
                                        .getResponse()
                                        .getContentAsString())
                        .path("data");
        JsonNode quotes =
                json.readTree(
                                jdbc.sql(
                                                "SELECT content::text FROM venfit.draft_version WHERE draft_id = ? AND version_no = 3")
                                        .param(s.draft().draftId())
                                        .query(String.class)
                                        .single())
                        .path("quotes");
        for (JsonNode q : quotes) {
            if ("V16".equals(q.path("supplierCode").asString())) {
                assertThat(q.path("previous").path("transferKey").asString())
                        .isEqualTo(s.v16ReceiptId().toString());
                assertThat(q.path("previous").path("receiptNo").asString()).isEqualTo("8000000888");
                assertThat(q.path("previous").path("revision").asInt()).isEqualTo(3);
            }
        }

        dropOnSend = false;
        submissionOverrides.clear();
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/approve", s.draft().draftId())
                                .header("Idempotency-Key", "33333333333333333333333333333333")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Handoffs.ReapproveRequest(
                                                        3,
                                                        patched.path("payloadHash").asString()))))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("DONE"));
    }

    /** 대사가 ERP에서 접수됨을 받아 오는 사이 미접수로 풀어도 접수 결과를 버리지 않는다. 버리면 다시 보낼 때 두 번 접수된다. */
    @Test
    void receivedSeenByReconcileWinsOverManualNotReceived() {
        UnknownSetup s = setupPartialWithV16Unknown();
        submissionOverrides.clear();
        onSubmissionsLookup =
                () ->
                        jdbc.sql(
                                        """
                                        UPDATE venfit.handoff_receipt SET status = 'FAILED', reject_reason = 'MANUAL_CONFIRMED_NOT_RECEIVED'
                                        WHERE handoff_receipt_id = ?\
                                        """)
                                .param(s.v16ReceiptId())
                                .update();
        handoffs.reconcileForUser(s.draft().draftId());
        var row =
                jdbc.sql(
                                "SELECT status, receipt_no, reject_reason FROM venfit.handoff_receipt WHERE handoff_receipt_id = ?")
                        .param(s.v16ReceiptId())
                        .query()
                        .singleRow();
        assertThat(row.get("status")).isEqualTo("RECEIVED");
        assertThat(row.get("receipt_no")).isNotNull();
        assertThat(row.get("reject_reason")).isNull();
    }

    /** 미접수로 푼 뒤 ERP가 늦게 접수했으면 재승인이 다시 보내지 않고 접수로 되돌린다. */
    @Test
    void reapproveDoesNotResendWhatErpReceivedAfterManualNotReceived() {
        UnknownSetup s = setupPartialWithV16Unknown();
        handoffs.resolveUnknown(
                s.draft().draftId(),
                s.v16ReceiptId(),
                RESOLVE_KEY_1,
                new Handoffs.ManualResolveRequest(
                        "CONFIRMED_NOT_RECEIVED", null, null, null, "ERP 견적 목록에서 미접수 확인 완료"));
        var v2 =
                transferDrafts.patchForBuyer(
                        s.draft().draftId(),
                        s.draft().payloadHash(),
                        new TransferDrafts.PatchDraftRequest(List.of()));
        assertThat(v2.targets()).hasSize(1);
        var request = new Handoffs.ReapproveRequest(v2.versionNo(), v2.payloadHash());
        int sent = lastSentByKey.size();
        dropOnSend = false;

        // 접수 여부를 모르면 보내지 않는다.
        failSubmissions = true;
        assertReapproveRefused(s, request, ErrorCode.ERP_UNAVAILABLE);
        failSubmissions = false;
        submissionOverrides.put("V16", Map.of("status", "UNKNOWN"));
        assertReapproveRefused(s, request, ErrorCode.ERP_UNAVAILABLE);

        submissionOverrides.put(
                "V16", Map.of("status", "RECEIVED", "receiptNo", "8000000888", "revision", 1));
        assertReapproveRefused(s, request, ErrorCode.ALREADY_COMPLETED);
        assertThat(lastSentByKey).hasSize(sent);
        assertThat(
                        jdbc.sql(
                                        "SELECT status || ' ' || receipt_no || ' ' || matched FROM venfit.handoff_receipt WHERE handoff_receipt_id = ?")
                                .param(s.v16ReceiptId())
                                .query(String.class)
                                .single())
                .isEqualTo("RECEIVED 8000000888 true");
        assertThat(
                        jdbc.sql(
                                        "SELECT to_status FROM venfit.work_record WHERE target_type = 'HANDOFF_RECEIPT' AND target_id = ? ORDER BY work_record_id")
                                .param(s.v16ReceiptId())
                                .query(String.class)
                                .list())
                .containsExactly("FAILED", "RECEIVED");

        // 전송 대상을 다시 확인하면 보낼 것이 없어 끝난다.
        assertThat(
                        transferDrafts
                                .patchForBuyer(
                                        s.draft().draftId(),
                                        v2.payloadHash(),
                                        new TransferDrafts.PatchDraftRequest(List.of()))
                                .targets())
                .isEmpty();
        assertThat(
                        jdbc.sql("SELECT status FROM venfit.draft WHERE draft_id = ?")
                                .param(s.draft().draftId())
                                .query(String.class)
                                .single())
                .isEqualTo("DONE");
    }

    /** V16을 미접수로 풀고 빼서 묶음을 끝낸 뒤, V16만 담은 추가 묶음을 만든다. */
    private TransferDrafts.TransferDraftResponse additionalDraftForV16(UnknownSetup s) {
        handoffs.resolveUnknown(
                s.draft().draftId(),
                s.v16ReceiptId(),
                RESOLVE_KEY_1,
                new Handoffs.ManualResolveRequest(
                        "CONFIRMED_NOT_RECEIVED", null, null, null, "ERP 견적 목록에서 미접수 확인 완료"));
        transferDrafts.patchForBuyer(
                s.draft().draftId(),
                s.draft().payloadHash(),
                new TransferDrafts.PatchDraftRequest(
                        List.of(new TransferDrafts.BuyerExclusion(s.fixtures().rv16(), "나중에 보냄"))));
        assertThat(draftStatus(s.draft().draftId())).isEqualTo("DONE");
        return transferDrafts.createAdditionalForBuyer(
                HandoffFixtures.LINE,
                RESOLVE_KEY_2,
                new TransferDrafts.CreateAdditionalDraftRequest(List.of(s.fixtures().rv16())));
    }

    private String draftStatus(UUID draftId) {
        return jdbc.sql("SELECT status FROM venfit.draft WHERE draft_id = ?")
                .param(draftId)
                .query(String.class)
                .single();
    }

    /** 추가 묶음의 업체가 앞 묶음에서 늦게 접수됐으면 추가 묶음은 보낼 것이 없어 닫힌다. */
    @Test
    void additionalDraftClosesWhenItsVendorWasReceivedLate() {
        UnknownSetup s = setupPartialWithV16Unknown();
        var extra = additionalDraftForV16(s);
        submissionOverrides.put(
                "V16", Map.of("status", "RECEIVED", "receiptNo", "8000000888", "revision", 1));
        assertReapproveRefused(
                extra.draftId(),
                new Handoffs.ReapproveRequest(extra.versionNo(), extra.payloadHash()),
                ErrorCode.ALREADY_COMPLETED);
        assertThat(
                        transferDrafts
                                .patchForBuyer(
                                        extra.draftId(),
                                        extra.payloadHash(),
                                        new TransferDrafts.PatchDraftRequest(List.of()))
                                .targets())
                .isEmpty();
        assertThat(draftStatus(extra.draftId())).isEqualTo("CLOSED");
        assertThat(draftStatus(s.draft().draftId())).isEqualTo("DONE");
    }

    /** 늦게 접수된 내용이 승인본과 달라도 끝난 묶음을 다시 열지 않고, 열려 있는 추가 묶음에서 정정한다. */
    @Test
    void additionalDraftCorrectsWhatWasReceivedLateWithOtherContent() {
        UnknownSetup s = setupPartialWithV16Unknown();
        var extra = additionalDraftForV16(s);
        submissionOverrides.put(
                "V16",
                Map.of(
                        "status",
                        "RECEIVED",
                        "receiptNo",
                        "8000000888",
                        "revision",
                        1,
                        "content",
                        Map.of("supplierCode", "V16", "finalAmount", "1.00")));
        assertReapproveRefused(
                extra.draftId(),
                new Handoffs.ReapproveRequest(extra.versionNo(), extra.payloadHash()),
                ErrorCode.ALREADY_COMPLETED);
        assertThat(
                        jdbc.sql(
                                        "SELECT status || ' ' || matched FROM venfit.handoff_receipt WHERE handoff_receipt_id = ?")
                                .param(s.v16ReceiptId())
                                .query(String.class)
                                .single())
                .isEqualTo("RECEIVED false");
        assertThat(draftStatus(s.draft().draftId())).isEqualTo("DONE");

        // 그 업체를 빼도 ERP에 틀린 견적이 남아 있으므로 닫지 않는다. 닫으면 정정할 방법이 없다.
        var excluded =
                transferDrafts.patchForBuyer(
                        extra.draftId(),
                        extra.payloadHash(),
                        new TransferDrafts.PatchDraftRequest(
                                List.of(
                                        new TransferDrafts.BuyerExclusion(
                                                s.fixtures().rv16(), "보내지 않음"))));
        assertThat(draftStatus(extra.draftId())).isEqualTo("APPROVAL_WAIT");
        var correction =
                transferDrafts.patchForBuyer(
                        extra.draftId(),
                        excluded.payloadHash(),
                        new TransferDrafts.PatchDraftRequest(List.of()));
        assertThat(correction.targets()).hasSize(1);
        submissionOverrides.clear();
        dropOnSend = false;
        assertThat(
                        handoffs.reapprove(
                                        extra.draftId(),
                                        "33333333333333333333333333333333",
                                        new Handoffs.ReapproveRequest(
                                                correction.versionNo(), correction.payloadHash()))
                                .status())
                .isEqualTo("DONE");
    }

    /** 추가 묶음의 다른 업체가 다 접수돼도, 뺀 업체의 틀린 견적이 ERP에 남아 있으면 끝내지 않는다. */
    @Test
    void additionalDraftStaysOpenWhileAnExcludedVendorIsWrongInErp() {
        UnknownSetup s = setupAllThreeUnknown();
        erpKnowsNothing();
        submissionOverrides.remove("V14");
        handoffs.reconcileForUser(s.draft().draftId());
        var notReceived =
                new Handoffs.ManualResolveRequest(
                        "CONFIRMED_NOT_RECEIVED", null, null, null, "ERP 견적 목록에서 미접수 확인 완료");
        handoffs.resolveUnknown(s.draft().draftId(), s.v01ReceiptId(), RESOLVE_KEY_1, notReceived);
        handoffs.resolveUnknown(s.draft().draftId(), s.v16ReceiptId(), RESOLVE_KEY_2, notReceived);
        UUID rv01 = s.fixtures().rv01();
        UUID rv16 = s.fixtures().rv16();
        transferDrafts.patchForBuyer(
                s.draft().draftId(),
                s.draft().payloadHash(),
                new TransferDrafts.PatchDraftRequest(
                        List.of(
                                new TransferDrafts.BuyerExclusion(rv01, "나중에 보냄"),
                                new TransferDrafts.BuyerExclusion(rv16, "나중에 보냄"))));
        var extra =
                transferDrafts.createAdditionalForBuyer(
                        HandoffFixtures.LINE,
                        RESOLVE_KEY_3,
                        new TransferDrafts.CreateAdditionalDraftRequest(List.of(rv01, rv16)));

        submissionOverrides.clear();
        submissionOverrides.put(s.v01ReceiptId().toString(), Map.of("status", "NOT_FOUND"));
        submissionOverrides.put(
                s.v16ReceiptId().toString(),
                Map.of(
                        "status",
                        "RECEIVED",
                        "receiptNo",
                        "8000000888",
                        "revision",
                        1,
                        "content",
                        Map.of("supplierCode", "V16", "finalAmount", "1.00")));
        assertReapproveRefused(
                extra.draftId(),
                new Handoffs.ReapproveRequest(extra.versionNo(), extra.payloadHash()),
                ErrorCode.ALREADY_COMPLETED);

        dropOnSend = false;
        var onlyV01 =
                transferDrafts.patchForBuyer(
                        extra.draftId(),
                        extra.payloadHash(),
                        new TransferDrafts.PatchDraftRequest(
                                List.of(new TransferDrafts.BuyerExclusion(rv16, "보내지 않음"))));
        assertThat(
                        handoffs.reapprove(
                                        extra.draftId(),
                                        "33333333333333333333333333333331",
                                        new Handoffs.ReapproveRequest(
                                                onlyV01.versionNo(), onlyV01.payloadHash()))
                                .status())
                .isEqualTo("CORRECTION_WAIT");
        var still =
                transferDrafts.patchForBuyer(
                        extra.draftId(),
                        onlyV01.payloadHash(),
                        new TransferDrafts.PatchDraftRequest(
                                List.of(new TransferDrafts.BuyerExclusion(rv16, "보내지 않음"))));
        assertThat(draftStatus(extra.draftId())).isEqualTo("APPROVAL_WAIT");

        // 값이 빠진 새 회신이 와도 담당자가 채워서 정정할 수 있다.
        UUID revised =
                HandoffFixtures.insertValidQuote(
                        jdbc,
                        rv16,
                        "<revised@t>",
                        "Q2",
                        new BigDecimal("190000.00"),
                        new BigDecimal("95000.00"),
                        8,
                        OffsetDateTime.now(ZoneOffset.UTC));
        jdbc.sql(
                        "UPDATE venfit.quote SET status = 'INCOMPLETE', final_amount = NULL WHERE quote_id = ?")
                .param(revised)
                .update();
        quotes.patchFields(
                revised,
                new Quotes.PatchFieldsRequest(
                        List.of(
                                new Quotes.FieldPatch(
                                        "finalAmount", "BUYER_CONFIRMED", 190000, "원문 확인"))));
        var correction =
                transferDrafts.patchForBuyer(
                        extra.draftId(),
                        still.payloadHash(),
                        new TransferDrafts.PatchDraftRequest(List.of()));
        assertThat(correction.targets()).hasSize(1);
        assertThat(
                        handoffs.reapprove(
                                        extra.draftId(),
                                        "33333333333333333333333333333332",
                                        new Handoffs.ReapproveRequest(
                                                correction.versionNo(), correction.payloadHash()))
                                .status())
                .isEqualTo("DONE");
    }

    private void assertReapproveRefused(
            UnknownSetup s, Handoffs.ReapproveRequest request, ErrorCode code) {
        assertReapproveRefused(s.draft().draftId(), request, code);
    }

    private void assertReapproveRefused(
            UUID draftId, Handoffs.ReapproveRequest request, ErrorCode code) {
        assertThatThrownBy(() ->
                        handoffs.reapprove(draftId, "33333333333333333333333333333333", request))
                .isInstanceOfSatisfying(
                        ApiException.class, e -> assertThat(e.code()).isEqualTo(code));
        assertThat(jdbc.sql("SELECT count(*) FROM venfit.execution").query(Integer.class).single())
                .isEqualTo(1);
    }

    @Test
    void nulInTheEvidenceIsRefused() {
        UnknownSetup s = setupPartialWithV16Unknown();
        for (var req :
                List.of(
                        new Handoffs.ManualResolveRequest(
                                "CONFIRMED_NOT_RECEIVED", null, null, null, "ERP 화면에서\0확인했습니다"),
                        new Handoffs.ManualResolveRequest(
                                "CONFIRMED_RECEIVED", "RC\0-1", 1, true, "ERP 화면에서 확인했습니다"))) {
            assertThatThrownBy(() ->
                            handoffs.resolveUnknown(
                                    s.draft().draftId(),
                                    s.v16ReceiptId(),
                                    UUID.randomUUID().toString(),
                                    req))
                    .isInstanceOfSatisfying(
                            ApiException.class,
                            e -> assertThat(e.code()).isEqualTo(ErrorCode.VALIDATION_FAILED));
        }
    }
}
