package com.venfit.backend.handoff;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.venfit.backend.ExposureTests;
import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.temp.TempCommon;
import java.io.IOException;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
@ExtendWith(OutputCaptureExtension.class)
class TransferReconcileTests {

    static final String KEY_1 = "11111111111111111111111111111111";

    static HttpServer server;
    static volatile boolean dropOnSend;
    static volatile boolean rejectSend;
    static volatile boolean failSubmissions;
    static volatile Runnable onSubmissionsLookup;
    static final AtomicInteger sendCalls = new AtomicInteger();
    static final List<String> sentQuoteBodies = new CopyOnWriteArrayList<>();
    static final List<String> submissionTokens = new CopyOnWriteArrayList<>();
    static final List<String> supplierAndPreflightTokens = new CopyOnWriteArrayList<>();
    static volatile boolean forbidLookups;
    static volatile boolean forbidPreflight;
    static final Map<String, Map<String, Object>> submissionOverrides = new ConcurrentHashMap<>();
    static final Map<String, Map<String, Object>> lastSentByKey = new ConcurrentHashMap<>();

    @DynamicPropertySource
    static void adapter(DynamicPropertyRegistry registry) throws Exception {
        JsonMapper mapper = JsonMapper.builder().build();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/erp/v1/suppliers",
                ex -> {
                    supplierAndPreflightTokens.add(
                            ex.getRequestHeaders().getFirst("X-ERP-Access-Token"));
                    if (forbidLookups) {
                        forbidden(ex);
                        return;
                    }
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
                    supplierAndPreflightTokens.add(
                            ex.getRequestHeaders().getFirst("X-ERP-Access-Token"));
                    if (forbidPreflight) {
                        forbidden(ex);
                        return;
                    }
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
                    sendCalls.incrementAndGet();
                    String reqBody =
                            new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    sentQuoteBodies.add(reqBody);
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
                    if (rejectSend) {
                        byte[] err =
                                mapper.writeValueAsBytes(
                                        Map.of(
                                                "error",
                                                Map.of(
                                                        "code",
                                                        "VALIDATION_FAILED",
                                                        "message",
                                                        ExposureTests.ERP_TEXT,
                                                        "details",
                                                        List.of(ExposureTests.ERP_TEXT))));
                        ex.sendResponseHeaders(422, err.length);
                        ex.getResponseBody().write(err);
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
                    if (forbidLookups) {
                        forbidden(ex);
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
                        Map<String, Object> override = submissionOverrides.get(supplier);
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

    private static void forbidden(HttpExchange ex) throws IOException {
        byte[] err =
                "{\"error\":{\"code\":\"ERP_FORBIDDEN\",\"message\":\"ERP 권한이 없습니다.\",\"details\":[],\"traceId\":\"\"}}"
                        .getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(403, err.length);
        ex.getResponseBody().write(err);
        ex.close();
    }

    @AfterAll
    static void stop() {
        server.stop(0);
    }

    @Autowired TransferDrafts transferDrafts;
    @Autowired Handoffs handoffs;
    @Autowired TransferReconciler reconciler;
    @Autowired JdbcClient jdbc;
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired DataSource dataSource;

    @BeforeEach
    void reset() {
        dropOnSend = false;
        rejectSend = false;
        failSubmissions = false;
        onSubmissionsLookup = null;
        sendCalls.set(0);
        sentQuoteBodies.clear();
        submissionTokens.clear();
        supplierAndPreflightTokens.clear();
        forbidLookups = false;
        forbidPreflight = false;
        TempCommon.loginEnded = false;
        submissionOverrides.clear();
        lastSentByKey.clear();
        TempCommon.user = new CurrentUser("P20101", Set.of(Role.BUYER));
    }

    @AfterEach
    void restore() {
        TempCommon.loginEnded = false;
        TempCommon.user = new CurrentUser("P20101", Set.of(Role.BUYER));
    }

    @Test
    void dropOnSendThenReconcileRecoversReceiptNosUsesReadOnlyTokenAndRecordsDoneOnce() {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var draft =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);

        // 로그에 금액·사유·토큰이 남지 않는지 확인
        Logger handoffLogger = (Logger) LoggerFactory.getLogger("com.venfit.backend.handoff");
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        handoffLogger.addAppender(appender);
        try {
            dropOnSend = true;
            failSubmissions = true; // U-096 직후 1차 접수 확인이 실패해도 U-096은 성공(202)한다.
            String secretReason = "LOG_CHECK_REASON_777";
            var out =
                    handoffs.selectAndApprove(
                            HandoffFixtures.LINE,
                            KEY_1,
                            new Handoffs.SelectRequest(
                                    setup.finalReviewId(),
                                    setup.rv14(),
                                    secretReason,
                                    draft.draftId(),
                                    draft.versionNo(),
                                    draft.payloadHash()));
            assertThat(out.status()).isEqualTo("EXECUTING");
            assertThat(sendCalls.get()).isEqualTo(1);

            // 다시 보내지 않고 reconcile로 접수번호 복구 -> DONE + ERP_TRANSFERRED 1건
            failSubmissions = false;
            reconciler.reconcile(draft.draftId());
            assertThat(sendCalls.get()).isEqualTo(1);

            var draftRow =
                    jdbc.sql("SELECT status, completed_at FROM venfit.draft WHERE draft_id = ?")
                            .param(draft.draftId())
                            .query()
                            .singleRow();
            assertThat(draftRow.get("status")).isEqualTo("DONE");
            assertThat(draftRow.get("completed_at")).isNotNull();

            int receivedMatched =
                    jdbc.sql(
                                    "SELECT count(*) FROM venfit.handoff_receipt WHERE status = 'RECEIVED' AND matched = true AND receipt_no IS NOT NULL")
                            .query(Integer.class)
                            .single();
            assertThat(receivedMatched).isEqualTo(3);

            // 접수 확인은 쓰기 토큰(-write)을 쓰지 않는다.
            assertThat(submissionTokens).isNotEmpty();
            assertThat(submissionTokens)
                    .allSatisfy(tok -> assertThat(tok).doesNotContain("-write"));

            // 두 번 reconcile해도 ERP_TRANSFERRED는 1건만 남는다.
            reconciler.reconcile(draft.draftId());
            int transferredWork =
                    jdbc.sql(
                                    "SELECT count(*) FROM venfit.work_record WHERE kind = 'ERP_TRANSFERRED' AND target_id = ?")
                            .param(draft.draftId())
                            .query(Integer.class)
                            .single();
            assertThat(transferredWork).isEqualTo(1);

            for (ILoggingEvent ev : appender.list) {
                String msg = ev.getFormattedMessage();
                assertThat(msg)
                        .doesNotContain("196000")
                        .doesNotContain(secretReason)
                        .doesNotContain("token-");
            }
        } finally {
            handoffLogger.detachAppender(appender);
        }
    }

    @ParameterizedTest
    @CsvSource({
        "RECEIVED,SUCCEEDED,1",
        "REJECTED,FAILED,0",
        "QUOTE_REJECTED,REJECTED,0",
        "LOST,UNKNOWN,0"
    })
    void recordsAndLogsHaveNoTokenPriceOrAmount(
            String outcome, String status, int transferred, CapturedOutput output)
            throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        for (String table : List.of("quote", "quote_comparison_row")) {
            jdbc.sql("UPDATE venfit." + table + " SET unit_price = ?, final_amount = ?")
                    .params(ExposureTests.UNIT_PRICE, ExposureTests.AMOUNT)
                    .update();
        }
        var draft =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);
        rejectSend = outcome.equals("REJECTED");
        dropOnSend = outcome.equals("QUOTE_REJECTED") || outcome.equals("LOST");
        failSubmissions = outcome.equals("LOST");
        if (outcome.equals("QUOTE_REJECTED")) {
            for (String supplier : List.of("V14", "V01", "V16")) {
                submissionOverrides.put(
                        supplier,
                        Map.of("status", "REJECTED", "rejectReason", ExposureTests.ERP_TEXT));
            }
        }
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/erp-transfers",
                                        HandoffFixtures.LINE)
                                .header("Idempotency-Key", KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Handoffs.SelectRequest(
                                                        setup.finalReviewId(),
                                                        setup.rv14(),
                                                        "최저가 " + ExposureTests.AMOUNT,
                                                        draft.draftId(),
                                                        draft.versionNo(),
                                                        draft.payloadHash()))))
                .andExpect(status().isAccepted());

        assertThat(sentQuoteBodies.getFirst())
                .contains(String.valueOf(ExposureTests.AMOUNT))
                .contains(String.valueOf(ExposureTests.UNIT_PRICE));
        assertThat(jdbc.sql("SELECT status FROM venfit.execution").query(String.class).single())
                .isEqualTo(status);
        assertThat(
                        jdbc.sql(
                                        "SELECT count(*) FROM venfit.work_record WHERE kind = 'ERP_TRANSFERRED'")
                                .query(Integer.class)
                                .single())
                .isEqualTo(transferred);
        // 견적 전송은 작업 실행 기록을 남기지 않는다.
        ExposureTests.assertNotRecorded(jdbc, output, "work_record", "execution");
    }

    @Test
    void mixedReceivedRejectedNotFoundBecomesCorrectionWaitAndNotFoundStaysUnknown() {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var draft =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);

        dropOnSend = true;
        submissionOverrides.put(
                "V14", Map.of("status", "RECEIVED", "receiptNo", "8000000901", "revision", 1));
        submissionOverrides.put(
                "V01", Map.of("status", "REJECTED", "rejectReason", "SUPPLIER_UNAVAILABLE"));
        submissionOverrides.put("V16", Map.of("status", "NOT_FOUND"));

        var out =
                handoffs.selectAndApprove(
                        HandoffFixtures.LINE,
                        KEY_1,
                        new Handoffs.SelectRequest(
                                setup.finalReviewId(),
                                setup.rv14(),
                                "최저가",
                                draft.draftId(),
                                draft.versionNo(),
                                draft.payloadHash()));
        assertThat(out.status()).isEqualTo("CORRECTION_WAIT");

        var draftRow =
                jdbc.sql("SELECT status, completed_at FROM venfit.draft WHERE draft_id = ?")
                        .param(draft.draftId())
                        .query()
                        .singleRow();
        assertThat(draftRow.get("status")).isEqualTo("CORRECTION_WAIT");
        assertThat(draftRow.get("completed_at")).isNull();

        Map<UUID, Map<String, Object>> byVendor = new LinkedHashMap<>();
        jdbc.sql(
                        "SELECT rfq_vendor_id, status, receipt_no, reject_reason, matched FROM venfit.handoff_receipt")
                .query()
                .listOfRows()
                .forEach(r -> byVendor.put((UUID) r.get("rfq_vendor_id"), r));

        assertThat(byVendor.get(setup.rv14()).get("status")).isEqualTo("RECEIVED");
        assertThat(byVendor.get(setup.rv14()).get("receipt_no")).isEqualTo("8000000901");
        assertThat(byVendor.get(setup.rv14()).get("matched")).isEqualTo(true);

        assertThat(byVendor.get(setup.rv01()).get("status")).isEqualTo("REJECTED");
        assertThat(byVendor.get(setup.rv01()).get("reject_reason"))
                .isEqualTo("SUPPLIER_UNAVAILABLE");

        // NOT_FOUND는 UNKNOWN을 유지한다.
        assertThat(byVendor.get(setup.rv16()).get("status")).isEqualTo("UNKNOWN");

        // 실행 이력: 모르는 업체가 있으므로 UNKNOWN
        String execStatus =
                jdbc.sql("SELECT status FROM venfit.execution").query(String.class).single();
        assertThat(execStatus).isEqualTo("UNKNOWN");
        reconciler.reconcile(draft.draftId());
        assertThat(transferAlerts(draft.draftId())).hasSize(1);

        // 같은 판에서 정정할 업체가 늘면 다시 알리고, 같은 결과를 되풀이하면 알리지 않는다.
        submissionOverrides.put(
                "V16", Map.of("status", "REJECTED", "rejectReason", "SUPPLIER_UNAVAILABLE"));
        reconciler.reconcile(draft.draftId());
        assertThat(transferAlerts(draft.draftId())).hasSize(2);
        reconciler.reconcile(draft.draftId());
        handoffs.rollupStatuses(draft.draftId(), null, null, null, HandoffFixtures.TENANT);
        assertThat(transferAlerts(draft.draftId())).hasSize(2);
    }

    /** 이전 판의 대사가 재전송의 응답보다 먼저 끝나도, 응답을 기다리는 접수는 알리지 않는다. */
    @Test
    void transferDoesNotAlertWhileAReceiptWaitsForTheResponse() {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        dropOnSend = true;
        failSubmissions = true;
        UUID draftId = send(setup, "EXECUTING");
        jdbc.sql(
                        "UPDATE venfit.handoff_receipt SET status = CASE WHEN rfq_vendor_id = ? THEN 'PENDING' ELSE 'RECEIVED' END, matched = CASE WHEN rfq_vendor_id = ? THEN NULL ELSE true END")
                .params(setup.rv16(), setup.rv16())
                .update();
        handoffs.rollupStatuses(draftId, null, null, null, HandoffFixtures.TENANT);
        assertThat(bundleStatus(draftId)).isEqualTo("PARTIAL");
        assertThat(transferAlerts(draftId)).isEmpty();

        jdbc.sql("UPDATE venfit.handoff_receipt SET status = 'UNKNOWN' WHERE status = 'PENDING'")
                .update();
        handoffs.rollupStatuses(draftId, null, null, null, HandoffFixtures.TENANT);
        assertThat(transferAlerts(draftId)).hasSize(1);
    }

    /** 모두 접수되고 대조만 남아 잠깐 PARTIAL을 거쳐도 알리지 않는다. */
    @Test
    void transferDoesNotAlertWhenEveryVendorIsReceived() {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        assertThat(transferAlerts(send(setup, "DONE"))).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"true", "false"})
    void transferDoesNotAlertForMissingBuyerOrDeletedRequest(boolean unassigned) {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        dropOnSend = true;
        failSubmissions = true;
        UUID draftId = send(setup, "EXECUTING");
        jdbc.sql(
                        unassigned
                                ? "UPDATE venfit.purchase_request SET buyer_emp_no = NULL"
                                : "UPDATE venfit.purchase_request SET deleted_at = now()")
                .update();
        failSubmissions = false;
        submissionOverrides.put("V16", Map.of("status", "REJECTED"));
        reconciler.reconcile(draftId);
        assertThat(bundleStatus(draftId)).isEqualTo("CORRECTION_WAIT");
        assertThat(transferAlerts(draftId)).isEmpty();
    }

    @Test
    void mismatchedReceivedAmountSetsMatchedFalseAndNotDone() {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var draft =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);

        Map<String, Object> badContent = new LinkedHashMap<>();
        badContent.put("supplierCode", "V14");
        badContent.put("rfqNo", "7000000107");
        badContent.put("lineNo", "00001");
        badContent.put("uom", "EA");
        badContent.put("qty", "2.000");
        badContent.put("finalAmount", "999999.00"); // 금액 불일치!
        badContent.put("leadTimeDays", 10);
        submissionOverrides.put(
                "V14",
                Map.of(
                        "status",
                        "RECEIVED",
                        "receiptNo",
                        "8000000107",
                        "revision",
                        1,
                        "content",
                        badContent));

        var out =
                handoffs.selectAndApprove(
                        HandoffFixtures.LINE,
                        KEY_1,
                        new Handoffs.SelectRequest(
                                setup.finalReviewId(),
                                setup.rv14(),
                                "최저가",
                                draft.draftId(),
                                draft.versionNo(),
                                draft.payloadHash()));
        assertThat(out.status()).isEqualTo("CORRECTION_WAIT");

        Boolean v14Matched =
                jdbc.sql("SELECT matched FROM venfit.handoff_receipt WHERE rfq_vendor_id = ?")
                        .param(setup.rv14())
                        .query(Boolean.class)
                        .single();
        assertThat(v14Matched).isFalse();

        Object completedAt =
                jdbc.sql("SELECT completed_at FROM venfit.draft WHERE draft_id = ?")
                        .param(draft.draftId())
                        .query()
                        .singleRow()
                        .get("completed_at");
        assertThat(completedAt).isNull();
    }

    @Test
    void endToEndThreeQuotesT22U095U096U097ReachesDoneWithoutAdapterCallOnU097() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);

        // 1) T-22 전송 묶음 초안 준비
        String draftBody =
                mvc.perform(
                                post(
                                                "/tools/v1/purchase-request-lines/{id}/erp-transfer-drafts",
                                                HandoffFixtures.LINE)
                                        .header("X-Pr-Line-Id", HandoffFixtures.LINE))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.targets.length()").value(3))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        String draftId = json.readTree(draftBody).path("data").path("draftId").asString();
        int versionNo = json.readTree(draftBody).path("data").path("versionNo").asInt();
        String payloadHash = json.readTree(draftBody).path("data").path("payloadHash").asString();

        // 2) U-095 대상 및 ERP 조건 조회
        mvc.perform(
                        get(
                                "/api/v1/purchase-request-lines/{id}/erp-transfer-targets",
                                HandoffFixtures.LINE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.draftId").value(draftId))
                .andExpect(jsonPath("$.data.erpCondition.ready").value(true))
                .andExpect(jsonPath("$.data.targets.length()").value(3));

        // 3) U-096 선정·전송 승인 (내부적으로 A-07 + A-09 1회 실행 -> DONE)
        var selectReq =
                new Handoffs.SelectRequest(
                        setup.finalReviewId(),
                        setup.rv14(),
                        "최저가·납기 충족",
                        UUID.fromString(draftId),
                        versionNo,
                        payloadHash);
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/erp-transfers",
                                        HandoffFixtures.LINE)
                                .header("Idempotency-Key", KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(selectReq)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.draftId").value(draftId))
                .andExpect(jsonPath("$.data.status").value("DONE"));

        int sendBeforeU097 = sendCalls.get();
        int subBeforeU097 = submissionTokens.size();

        // 4) U-097 결과 조회: DB만 읽고 어댑터를 부르지 않는다.
        mvc.perform(get("/api/v1/erp-transfers/{draftId}", draftId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.draftId").value(draftId))
                .andExpect(jsonPath("$.data.status").value("DONE"))
                .andExpect(jsonPath("$.data.approvedBy").value("P20101"))
                .andExpect(jsonPath("$.data.approvedAt").exists())
                .andExpect(jsonPath("$.data.firstExecutedAt").exists())
                .andExpect(jsonPath("$.data.completedAt").exists())
                .andExpect(jsonPath("$.data.receipts.length()").value(3))
                .andExpect(jsonPath("$.data.receipts[0].status").value("RECEIVED"))
                .andExpect(jsonPath("$.data.receipts[0].receiptNo").isNotEmpty())
                .andExpect(jsonPath("$.data.receipts[0].matched").value(true))
                .andExpect(jsonPath("$.data.receipts[1].receiptNo").isNotEmpty())
                .andExpect(jsonPath("$.data.receipts[2].receiptNo").isNotEmpty());

        assertThat(sendCalls.get()).isEqualTo(sendBeforeU097);
        assertThat(submissionTokens.size()).isEqualTo(subBeforeU097);

        // U-097 권한 확인: 다른 담당자 404, 요청자·관리자 403
        TempCommon.user = new CurrentUser("P99999", Set.of(Role.BUYER));
        mvc.perform(get("/api/v1/erp-transfers/{draftId}", draftId))
                .andExpect(status().isNotFound());

        TempCommon.user = new CurrentUser("M20101", Set.of(Role.REQUESTER));
        mvc.perform(get("/api/v1/erp-transfers/{draftId}", draftId))
                .andExpect(status().isForbidden());

        TempCommon.user = new CurrentUser("A00001", Set.of(Role.ADMIN));
        mvc.perform(get("/api/v1/erp-transfers/{draftId}", draftId))
                .andExpect(status().isForbidden());
    }

    /** 구매 담당자가 시작한 조회와 도구 호출은 본인 토큰을 쓰고, ERP의 권한 거절을 장애로 바꾸지 않는다. */
    @Test
    void lookupsStartedByTheBuyerUseTheBuyersOwnToken() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var draft =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);
        assertThat(supplierAndPreflightTokens).containsOnly("token-P20101");

        supplierAndPreflightTokens.clear();
        var patched =
                transferDrafts.patchForBuyer(
                        draft.draftId(),
                        draft.payloadHash(),
                        new TransferDrafts.PatchDraftRequest(List.of()));
        assertThat(supplierAndPreflightTokens).containsOnly("token-P20101");

        forbidPreflight = true;
        mvc.perform(
                        patch("/api/v1/erp-transfers/{draftId}", draft.draftId())
                                .header("If-Match", patched.payloadHash())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"excluded\":[]}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("ERP_FORBIDDEN"));
        forbidLookups = true;
        mvc.perform(
                        patch("/api/v1/erp-transfers/{draftId}", draft.draftId())
                                .header("If-Match", patched.payloadHash())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"excluded\":[]}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("ERP_FORBIDDEN"));

        // 전송 직후의 접수 확인이 거절돼도 승인은 성공한다.
        dropOnSend = true;
        handoffs.selectAndApprove(
                HandoffFixtures.LINE,
                KEY_1,
                new Handoffs.SelectRequest(
                        setup.finalReviewId(),
                        setup.rv14(),
                        "최저가",
                        draft.draftId(),
                        patched.versionNo(),
                        patched.payloadHash()));
        assertThat(submissionTokens).containsExactly("token-P20101");
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/reconcile", draft.draftId())
                                .header("Idempotency-Key", "00000000000000000000000000000125"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("ERP_FORBIDDEN"));

        TempCommon.loginEnded = true;
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/reconcile", draft.draftId())
                                .header("Idempotency-Key", "00000000000000000000000000000126"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("AUTH_REQUIRED"));
    }

    @Test
    void u098ReconcilesUnknownUsesReadOnlyTokenHandles503NotFoundPreApprovalAndRoles()
            throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var draft =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);

        // 승인 전 묶음(APPROVAL_WAIT): ERP를 부르지 않고 현재 상태를 돌려준다.
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/reconcile", draft.draftId())
                                .header("Idempotency-Key", "00000000000000000000000000000119")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("APPROVAL_WAIT"))
                .andExpect(jsonPath("$.data.receipts.length()").value(0));
        assertThat(submissionTokens).isEmpty();

        // 전송 중 연결 끊김 -> UNKNOWN 3건
        dropOnSend = true;
        failSubmissions = true;
        handoffs.selectAndApprove(
                HandoffFixtures.LINE,
                KEY_1,
                new Handoffs.SelectRequest(
                        setup.finalReviewId(),
                        setup.rv14(),
                        "최저가",
                        draft.draftId(),
                        draft.versionNo(),
                        draft.payloadHash()));
        assertThat(sendCalls.get()).isEqualTo(1);
        submissionTokens.clear();

        // ERP 조회 실패 -> 503 ERP_UNAVAILABLE, 저장된 상태 변경 없음
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/reconcile", draft.draftId())
                                .header("Idempotency-Key", "00000000000000000000000000000120")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("ERP_UNAVAILABLE"));
        assertThat(
                        jdbc.sql("SELECT status FROM venfit.draft WHERE draft_id = ?")
                                .param(draft.draftId())
                                .query(String.class)
                                .single())
                .isEqualTo("EXECUTING");
        assertThat(
                        jdbc.sql(
                                        "SELECT count(*) FROM venfit.handoff_receipt WHERE status = 'UNKNOWN'")
                                .query(Integer.class)
                                .single())
                .isEqualTo(3);
        assertThat(transferAlerts(draft.draftId())).isEmpty();

        UUID otherLine =
                jdbc.sql(
                                """
                                INSERT INTO venfit.purchase_request_line (tenant_id, purchase_request_id, line_no, raw_text, line_status)
                                SELECT tenant_id, purchase_request_id, 2, raw_text, line_status FROM venfit.purchase_request_line
                                WHERE purchase_request_line_id = ? RETURNING purchase_request_line_id
                                """)
                        .param(HandoffFixtures.LINE)
                        .query(UUID.class)
                        .single();
        UUID otherRfq =
                jdbc.sql(
                                """
                                INSERT INTO venfit.rfq (tenant_id, purchase_request_line_id, rfq_type, snapshot, reply_deadline, created_by, status)
                                SELECT r.tenant_id, ?, r.rfq_type, r.snapshot, r.reply_deadline, r.created_by, r.status
                                FROM venfit.rfq r JOIN venfit.rfq_vendor v ON v.rfq_id = r.rfq_id
                                WHERE v.rfq_vendor_id = ? RETURNING rfq_id
                                """)
                        .params(otherLine, setup.rv16())
                        .query(UUID.class)
                        .single();
        jdbc.sql("UPDATE venfit.rfq_vendor SET rfq_id = ? WHERE rfq_vendor_id = ?")
                .params(otherRfq, setup.rv16())
                .update();

        // V16은 NOT_FOUND -> UNKNOWN 유지, 재전송(A-07) 절대 없음. ADMIN은 담당 아니어도 호출 가능.
        failSubmissions = false;
        submissionOverrides.put("V16", Map.of("status", "NOT_FOUND"));
        assertThat(submissionTokens).containsOnly("token-P20101"); // 구매 담당자는 본인 토큰
        submissionTokens.clear();
        TempCommon.user = new CurrentUser("A00001", Set.of(Role.ADMIN));
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/reconcile", draft.draftId())
                                .header("Idempotency-Key", "00000000000000000000000000000121")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PARTIAL"))
                .andExpect(jsonPath("$.data.receipts.length()").value(3));
        assertThat(sendCalls.get()).isEqualTo(1);
        assertThat(submissionTokens).containsOnly("token-VENFIT_COMM"); // 관리자는 조회 전용 계정
        var alert = transferAlerts(draft.draftId()).getFirst();
        assertThat(alert)
                .containsEntry("kind", "HUMAN_REVIEW")
                .containsEntry("recipient_emp_no", "P20101")
                .containsEntry("status", "PENDING");
        assertThat(
                        json.readTree(alert.get("target_ref").toString())
                                .path("purchaseRequestLineIds")
                                .valueStream()
                                .map(JsonNode::asString)
                                .toList())
                .containsExactlyInAnyOrder(HandoffFixtures.LINE.toString(), otherLine.toString());
        reconciler.reconcile(draft.draftId());
        assertThat(transferAlerts(draft.draftId())).hasSize(1);

        // V16 정상 접수 복구 -> OPERATOR가 호출해 DONE으로 전환
        submissionOverrides.clear();
        TempCommon.user = new CurrentUser("OP0001", Set.of(Role.OPERATOR));
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/reconcile", draft.draftId())
                                .header("Idempotency-Key", "00000000000000000000000000000122")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DONE"))
                .andExpect(jsonPath("$.data.receipts[0].matched").value(true))
                .andExpect(jsonPath("$.data.receipts[1].matched").value(true))
                .andExpect(jsonPath("$.data.receipts[2].matched").value(true));
        assertThat(sendCalls.get()).isEqualTo(1);

        // 확인할 것이 없으면 ERP를 부르지 않고 지금 상태를 준다(두 번 부르기)
        int callsBeforeRepeat = submissionTokens.size();
        TempCommon.user = new CurrentUser("P20101", Set.of(Role.BUYER));
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/reconcile", draft.draftId())
                                .header("Idempotency-Key", "00000000000000000000000000000123"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DONE"));
        assertThat(submissionTokens).hasSize(callsBeforeRepeat);
        assertThat(transferAlerts(draft.draftId())).hasSize(1);

        // Idempotency-Key 누락·공백 -> 422
        mvc.perform(post("/api/v1/erp-transfers/{draftId}/reconcile", draft.draftId()))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/reconcile", draft.draftId())
                                .header("Idempotency-Key", "   "))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));

        // 권한 확인: 다른 BUYER 404, REQUESTER 403, 없는 묶음 404
        TempCommon.user = new CurrentUser("P99999", Set.of(Role.BUYER));
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/reconcile", draft.draftId())
                                .header("Idempotency-Key", "00000000000000000000000000000124"))
                .andExpect(status().isNotFound());

        TempCommon.user = new CurrentUser("M20101", Set.of(Role.REQUESTER));
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/reconcile", draft.draftId())
                                .header("Idempotency-Key", "00000000000000000000000000000124"))
                .andExpect(status().isForbidden());

        TempCommon.user = new CurrentUser("A00001", Set.of(Role.ADMIN));
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/reconcile", UUID.randomUUID())
                                .header("Idempotency-Key", "00000000000000000000000000000124"))
                .andExpect(status().isNotFound());
    }

    @Test
    void correctionWaitU129SendsOnlyRejectedMismatchedAndChangedWithPreviousThenU131ReachesDone()
            throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var v1 =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);

        // 1차 전송: V14 정상 접수·일치, V01 접수됐으나 금액 불일치(matched=false), V16 ERP 거절(REJECTED)
        Map<String, Object> mismatchedV01 = new LinkedHashMap<>();
        mismatchedV01.put("supplierCode", "V01");
        mismatchedV01.put("rfqNo", "7000000108");
        mismatchedV01.put("lineNo", "00001");
        mismatchedV01.put("uom", "EA");
        mismatchedV01.put("qty", "2.000");
        mismatchedV01.put("finalAmount", "999999.00");
        mismatchedV01.put("leadTimeDays", 14);
        submissionOverrides.put(
                "V01",
                Map.of(
                        "status",
                        "RECEIVED",
                        "receiptNo",
                        "8000000801",
                        "revision",
                        1,
                        "content",
                        mismatchedV01));
        submissionOverrides.put(
                "V16", Map.of("status", "REJECTED", "rejectReason", "SUPPLIER_UNAVAILABLE"));

        var first =
                handoffs.selectAndApprove(
                        HandoffFixtures.LINE,
                        KEY_1,
                        new Handoffs.SelectRequest(
                                setup.finalReviewId(),
                                setup.rv14(),
                                "최저가",
                                v1.draftId(),
                                v1.versionNo(),
                                v1.payloadHash()));
        assertThat(first.status()).isEqualTo("CORRECTION_WAIT");
        assertThat(sendCalls.get()).isEqualTo(1);

        String v01FirstKey =
                jdbc.sql(
                                "SELECT handoff_receipt_id::text FROM venfit.handoff_receipt WHERE rfq_vendor_id = ?")
                        .param(setup.rv01())
                        .query(String.class)
                        .single();
        String v14FirstKey =
                jdbc.sql(
                                "SELECT handoff_receipt_id::text FROM venfit.handoff_receipt WHERE rfq_vendor_id = ?")
                        .param(setup.rv14())
                        .query(String.class)
                        .single();

        // UNKNOWN 접수가 하나라도 있으면 U-129는 409 TRANSFER_IN_PROGRESS
        jdbc.sql("UPDATE venfit.handoff_receipt SET status = 'UNKNOWN' WHERE rfq_vendor_id = ?")
                .param(setup.rv16())
                .update();
        mvc.perform(
                        patch("/api/v1/erp-transfers/{draftId}", v1.draftId())
                                .header("If-Match", v1.payloadHash())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"excluded\":[]}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("TRANSFER_IN_PROGRESS"));
        jdbc.sql("UPDATE venfit.handoff_receipt SET status = 'REJECTED' WHERE rfq_vendor_id = ?")
                .param(setup.rv16())
                .update();

        // U-129 정정 새 판(v2): V14는 이미 접수·일치·동일 견적이므로 대상에도 excluded에도 없다. V01(previous 있음) +
        // V16(previous 없음)만 대상.
        String v2Body =
                mvc.perform(
                                patch("/api/v1/erp-transfers/{draftId}", v1.draftId())
                                        .header("If-Match", v1.payloadHash())
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content("{\"excluded\":[]}"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.versionNo").value(2))
                        .andExpect(jsonPath("$.data.targets.length()").value(2))
                        .andExpect(jsonPath("$.data.excluded.length()").value(0))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        String hashV2 = json.readTree(v2Body).path("data").path("payloadHash").asString();

        // v2 승인 전 U-098 호출 시 APPROVAL_WAIT를 유지하고 v1의 접수 행 3건이 모두 보인다.
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/reconcile", v1.draftId())
                                .header("Idempotency-Key", "00000000000000000000000000000125"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("APPROVAL_WAIT"))
                .andExpect(jsonPath("$.data.receipts.length()").value(3));

        // U-131로 v2 승인 전송 -> V01(previous 포함)과 V16만 새 키로 전송(V14는 다시 나가지 않음) -> 전체 DONE
        submissionOverrides.clear();
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/approve", v1.draftId())
                                .header("Idempotency-Key", "22222222222222222222222222222222")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Handoffs.ReapproveRequest(2, hashV2))))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("DONE"));

        assertThat(sendCalls.get()).isEqualTo(2);
        JsonNode secondSend = json.readTree(sentQuoteBodies.get(1));
        assertThat(secondSend.path("quotes")).hasSize(2);
        JsonNode sentV01 = null;
        JsonNode sentV16 = null;
        for (JsonNode q : secondSend.path("quotes")) {
            assertThat(q.path("supplierCode").asString()).isNotEqualTo("V14");
            if ("V01".equals(q.path("supplierCode").asString())) {
                sentV01 = q;
            }
            if ("V16".equals(q.path("supplierCode").asString())) {
                sentV16 = q;
            }
        }
        assertThat(sentV01).isNotNull();
        assertThat(sentV01.path("transferKey").asString()).isNotEqualTo(v01FirstKey);
        assertThat(sentV01.path("previous").path("transferKey").asString()).isEqualTo(v01FirstKey);
        assertThat(sentV01.path("previous").path("receiptNo").asString()).isEqualTo("8000000801");
        assertThat(sentV01.path("previous").path("revision").asInt()).isEqualTo(1);
        assertThat(sentV16).isNotNull();
        assertThat(sentV16.path("previous").isMissingNode() || sentV16.path("previous").isNull())
                .isTrue();

        // U-097 결과 조회: 이전 판(v1)에서 접수된 V14를 포함해 업체별 최신 접수 3건이 모두 보이고 DONE·completedAt 기록됨.
        mvc.perform(get("/api/v1/erp-transfers/{draftId}", v1.draftId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DONE"))
                .andExpect(jsonPath("$.data.completedAt").isNotEmpty())
                .andExpect(jsonPath("$.data.receipts.length()").value(3))
                .andExpect(jsonPath("$.data.receipts[0].handoffReceiptId").value(v14FirstKey))
                .andExpect(jsonPath("$.data.receipts[0].matched").value(true))
                .andExpect(jsonPath("$.data.receipts[1].matched").value(true))
                .andExpect(jsonPath("$.data.receipts[2].matched").value(true));
    }

    @Test
    void correctionWaitU129IncludesChangedQuoteAfterReceiptWithPrevious() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var v1 =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);

        submissionOverrides.put("V16", Map.of("status", "REJECTED", "rejectReason", "RETRY"));
        handoffs.selectAndApprove(
                HandoffFixtures.LINE,
                KEY_1,
                new Handoffs.SelectRequest(
                        setup.finalReviewId(),
                        setup.rv14(),
                        "최저가",
                        v1.draftId(),
                        v1.versionNo(),
                        v1.payloadHash()));

        String v14FirstKey =
                jdbc.sql(
                                "SELECT handoff_receipt_id::text FROM venfit.handoff_receipt WHERE rfq_vendor_id = ?")
                        .param(setup.rv14())
                        .query(String.class)
                        .single();

        // 이미 접수·일치된 V14에 수정 견적 도착 -> U-129에서 previous를 담아 다시 대상에 포함된다.
        HandoffFixtures.insertValidQuote(
                jdbc,
                setup.rv14(),
                "<m-v14-revised@t>",
                "V14-Q2",
                new BigDecimal("190000.00"),
                new BigDecimal("95000.00"),
                8,
                OffsetDateTime.now(ZoneOffset.UTC));

        mvc.perform(
                        patch("/api/v1/erp-transfers/{draftId}", v1.draftId())
                                .header("If-Match", v1.payloadHash())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"excluded\":[]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.versionNo").value(2))
                .andExpect(jsonPath("$.data.targets.length()").value(2));

        String v2Content =
                jdbc.sql(
                                "SELECT content::text FROM venfit.draft_version WHERE draft_id = ? AND version_no = 2")
                        .param(v1.draftId())
                        .query(String.class)
                        .single();
        JsonNode quotes = json.readTree(v2Content).path("quotes");
        assertThat(quotes.get(0).path("supplierCode").asString()).isEqualTo("V14");
        assertThat(quotes.get(0).path("previous").path("transferKey").asString())
                .isEqualTo(v14FirstKey);
        assertThat(quotes.get(0).path("previous").path("receiptNo").asString()).isNotBlank();
    }

    @Test
    void patchTwiceBeforeApproveKeepsPreviousInA07AndU131BlocksMissingOrStalePrevious()
            throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var v1 =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);

        // 1차 전송: V14·V01 정상 접수·일치, V16 거절 -> CORRECTION_WAIT
        submissionOverrides.put(
                "V16", Map.of("status", "REJECTED", "rejectReason", "SUPPLIER_UNAVAILABLE"));
        handoffs.selectAndApprove(
                HandoffFixtures.LINE,
                KEY_1,
                new Handoffs.SelectRequest(
                        setup.finalReviewId(),
                        setup.rv14(),
                        "최저가",
                        v1.draftId(),
                        v1.versionNo(),
                        v1.payloadHash()));

        var v14Rec =
                jdbc.sql(
                                "SELECT handoff_receipt_id::text AS id, receipt_no, erp_revision FROM venfit.handoff_receipt WHERE rfq_vendor_id = ?")
                        .param(setup.rv14())
                        .query()
                        .singleRow();

        // V14 새 견적 도착
        HandoffFixtures.insertValidQuote(
                jdbc,
                setup.rv14(),
                "<m-v14-double-patch@t>",
                "V14-Q2",
                new BigDecimal("190000.00"),
                new BigDecimal("95000.00"),
                8,
                OffsetDateTime.now(ZoneOffset.UTC));

        // PATCH 1: {excluded:[]} -> v2(APPROVAL_WAIT), 대상 = V14(previous 있음) + V16
        String v2Res =
                mvc.perform(
                                patch("/api/v1/erp-transfers/{draftId}", v1.draftId())
                                        .header("If-Match", v1.payloadHash())
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content("{\"excluded\":[]}"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.versionNo").value(2))
                        .andExpect(jsonPath("$.data.targets.length()").value(2))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        String hashV2 = json.readTree(v2Res).path("data").path("payloadHash").asString();

        // PATCH 2 (APPROVAL_WAIT 상태에서 한 번 더 PATCH: V16·V01 제외) -> v3에도 V14 previous 유지, V01은 이미
        // 접수·일치이므로 대상에서 제외
        var patch2 =
                new TransferDrafts.PatchDraftRequest(
                        List.of(
                                new TransferDrafts.BuyerExclusion(setup.rv16(), "업체 제외"),
                                new TransferDrafts.BuyerExclusion(setup.rv01(), "재확인 제외")));
        String v3Res =
                mvc.perform(
                                patch("/api/v1/erp-transfers/{draftId}", v1.draftId())
                                        .header("If-Match", hashV2)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(json.writeValueAsString(patch2)))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.versionNo").value(3))
                        .andExpect(jsonPath("$.data.targets.length()").value(1))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        String hashV3 = json.readTree(v3Res).path("data").path("payloadHash").asString();

        // U-131로 v3 승인 -> A-07 본문에 V14의 previous(전송 키·접수번호·판)가 그대로 들어간다.
        submissionOverrides.clear();
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/approve", v1.draftId())
                                .header("Idempotency-Key", "33333333333333333333333333333333")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Handoffs.ReapproveRequest(3, hashV3))))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("DONE"));

        assertThat(sendCalls.get()).isEqualTo(2);
        JsonNode sentV3 = json.readTree(sentQuoteBodies.get(1)).path("quotes");
        assertThat(sentV3).hasSize(1);
        assertThat(sentV3.get(0).path("supplierCode").asString()).isEqualTo("V14");
        assertThat(sentV3.get(0).path("previous").path("transferKey").asString())
                .isEqualTo(v14Rec.get("id"));
        assertThat(sentV3.get(0).path("previous").path("receiptNo").asString())
                .isEqualTo(v14Rec.get("receipt_no"));
        assertThat(sentV3.get(0).path("previous").path("revision").asInt())
                .isEqualTo(((Number) v14Rec.get("erp_revision")).intValue());
    }

    @Test
    void lateReconcileOfOldVersionSavesReceiptButKeepsUnapprovedNewVersionApprovalWait() {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var v1 =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);

        // v1 전송 중 응답 유실 + 초기 reconcile 실패 -> v1 접수 3건 모두 UNKNOWN
        dropOnSend = true;
        failSubmissions = true;
        handoffs.selectAndApprove(
                HandoffFixtures.LINE,
                KEY_1,
                new Handoffs.SelectRequest(
                        setup.finalReviewId(),
                        setup.rv14(),
                        "최저가",
                        v1.draftId(),
                        v1.versionNo(),
                        v1.payloadHash()));

        // v1의 reconcile이 A-09를 부르는 도중에 승인 전 새 판(v2, APPROVAL_WAIT)이 생긴 상황을 재현한다.
        failSubmissions = false;
        onSubmissionsLookup =
                () -> {
                    jdbc.sql(
                                    """
                                    INSERT INTO venfit.draft_version (tenant_id, draft_id, version_no, content, payload_hash)
                                    VALUES (?, ?, 2, '{"prNo":"0010001046","quotes":[]}'::jsonb, 'hash-v2')\
                                    """)
                            .params(HandoffFixtures.TENANT, v1.draftId())
                            .update();
                    jdbc.sql(
                                    "UPDATE venfit.draft SET current_version_no = 2, status = 'APPROVAL_WAIT' WHERE draft_id = ?")
                            .param(v1.draftId())
                            .update();
                };

        reconciler.reconcile(v1.draftId());

        // v1 접수 결과 자체는 저장된다(RECEIVED, matched=true).
        int matchedCount =
                jdbc.sql(
                                "SELECT count(*) FROM venfit.handoff_receipt WHERE status = 'RECEIVED' AND matched = true")
                        .query(Integer.class)
                        .single();
        assertThat(matchedCount).isEqualTo(3);

        // 하지만 승인 전 새 판(v2)이 있으므로 묶음은 DONE이 아니라 APPROVAL_WAIT를 유지하고 completed_at은 비어 있다.
        var draftRow =
                jdbc.sql("SELECT status, completed_at FROM venfit.draft WHERE draft_id = ?")
                        .param(v1.draftId())
                        .query()
                        .singleRow();
        assertThat(draftRow.get("status")).isEqualTo("APPROVAL_WAIT");
        assertThat(draftRow.get("completed_at")).isNull();
    }

    @Test
    void u129ExcludingAllRejectedVendorsMarksDraftDoneAndAllowsLaterU130ForExcludedVendor()
            throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var v1 =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);

        // 승인 전(접수 0건)에 모두 제외하면 APPROVAL_WAIT를 유지한다.
        var excludeAll =
                new TransferDrafts.PatchDraftRequest(
                        List.of(
                                new TransferDrafts.BuyerExclusion(setup.rv14(), "제외1"),
                                new TransferDrafts.BuyerExclusion(setup.rv01(), "제외2"),
                                new TransferDrafts.BuyerExclusion(setup.rv16(), "제외3")));
        String v2AllExcl =
                mvc.perform(
                                patch("/api/v1/erp-transfers/{draftId}", v1.draftId())
                                        .header("If-Match", v1.payloadHash())
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(json.writeValueAsString(excludeAll)))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.targets.length()").value(0))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        String hashV2 = json.readTree(v2AllExcl).path("data").path("payloadHash").asString();
        assertThat(
                        jdbc.sql("SELECT status FROM venfit.draft WHERE draft_id = ?")
                                .param(v1.draftId())
                                .query(String.class)
                                .single())
                .isEqualTo("APPROVAL_WAIT");

        // 다시 모두 복원(v3) 후 1차 전송: V14·V01 정상 접수·일치, V16 거절 -> CORRECTION_WAIT
        String v3Restored =
                mvc.perform(
                                patch("/api/v1/erp-transfers/{draftId}", v1.draftId())
                                        .header("If-Match", hashV2)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content("{\"excluded\":[]}"))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        String hashV3 = json.readTree(v3Restored).path("data").path("payloadHash").asString();

        submissionOverrides.put(
                "V16", Map.of("status", "REJECTED", "rejectReason", "SUPPLIER_UNAVAILABLE"));
        handoffs.selectAndApprove(
                HandoffFixtures.LINE,
                KEY_1,
                new Handoffs.SelectRequest(
                        setup.finalReviewId(), setup.rv14(), "최저가", v1.draftId(), 3, hashV3));
        assertThat(
                        jdbc.sql("SELECT status FROM venfit.draft WHERE draft_id = ?")
                                .param(v1.draftId())
                                .query(String.class)
                                .single())
                .isEqualTo("CORRECTION_WAIT");

        // 거절된 V16을 제외하면 보낼 대상 0건 + 나머지(V14·V01) 모두 접수·일치 -> 같은 트랜잭션에서 DONE + completed_at
        mvc.perform(
                        patch("/api/v1/erp-transfers/{draftId}", v1.draftId())
                                .header("If-Match", hashV3)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new TransferDrafts.PatchDraftRequest(
                                                        List.of(
                                                                new TransferDrafts.BuyerExclusion(
                                                                        setup.rv16(),
                                                                        "추후 재전송 예정"))))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.versionNo").value(4))
                .andExpect(jsonPath("$.data.targets.length()").value(0));

        var doneRow =
                jdbc.sql("SELECT status, completed_at FROM venfit.draft WHERE draft_id = ?")
                        .param(v1.draftId())
                        .query()
                        .singleRow();
        assertThat(doneRow.get("status")).isEqualTo("DONE");
        assertThat(doneRow.get("completed_at")).isNotNull();

        supplierAndPreflightTokens.clear();
        // 뺀 V16은 나중에 U-130으로 추가 묶음을 만들어 보낼 수 있다.
        submissionOverrides.clear();
        String addRes =
                mvc.perform(
                                post(
                                                "/api/v1/purchase-request-lines/{id}/erp-transfer-drafts",
                                                HandoffFixtures.LINE)
                                        .header(
                                                "Idempotency-Key",
                                                "00000000000000000000000000000126")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                json.writeValueAsString(
                                                        new TransferDrafts
                                                                .CreateAdditionalDraftRequest(
                                                                List.of(setup.rv16())))))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.targets.length()").value(1))
                        .andExpect(
                                jsonPath("$.data.targets[0].rfqVendorId")
                                        .value(setup.rv16().toString()))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        assertThat(supplierAndPreflightTokens).containsOnly("token-P20101");
        String addDraftId = json.readTree(addRes).path("data").path("draftId").asString();
        String addHash = json.readTree(addRes).path("data").path("payloadHash").asString();

        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/approve", addDraftId)
                                .header("Idempotency-Key", "44444444444444444444444444444444")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Handoffs.ReapproveRequest(1, addHash))))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("DONE"));
    }

    /** ERP에 다르게 접수된 업체는 자동으로 빠졌거나 담당자가 뺐어도 끝난 것이 아니다. 새 견적이 확인되면 정정해 보낸다. */
    @Test
    void mismatchedReceiptKeepsTheBundleOpenUntilCorrected() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        submissionOverrides.put(
                "V01",
                Map.of(
                        "status",
                        "RECEIVED",
                        "receiptNo",
                        "80000001",
                        "revision",
                        1,
                        "content",
                        Map.of("finalAmount", "1")));
        submissionOverrides.put(
                "V16", Map.of("status", "REJECTED", "rejectReason", "SUPPLIER_UNAVAILABLE"));
        UUID draftId = send(setup, "CORRECTION_WAIT");

        UUID newer =
                jdbc.sql(
                                """
                                INSERT INTO venfit.quote (tenant_id, rfq_vendor_id, version_no, relation, mail_message_id, convert_status,
                                    source_locations, field_status, status, is_latest)
                                SELECT tenant_id, rfq_vendor_id, 2, 'REVISED', mail_message_id, 'CONVERTED', '{}'::jsonb, '{}'::jsonb, 'REVIEWING', false
                                FROM venfit.quote WHERE quote_id = ? RETURNING quote_id\
                                """)
                        .param(setup.q01())
                        .query(UUID.class)
                        .single();
        assertThat(exclude(draftId, setup.rv16())).isEmpty();
        assertThat(bundleStatus(draftId)).isEqualTo("APPROVAL_WAIT");

        assertThat(exclude(draftId, setup.rv16(), setup.rv01())).isEmpty();
        assertThat(bundleStatus(draftId)).isEqualTo("APPROVAL_WAIT");

        jdbc.sql("DELETE FROM venfit.quote WHERE quote_id = ?").param(newer).update();
        var targets = exclude(draftId, setup.rv16());
        assertThat(targets.valueStream().map(t -> t.path("rfqVendorId").asString()))
                .containsExactly(setup.rv01().toString());
        submissionOverrides.clear();
        assertThat(approve(draftId, "55555555555555555555555555555555")).isEqualTo("DONE");
    }

    /** 다르게 접수된 업체의 새 회신에 값이 빠졌으면 선정한 뒤에도 채워서 정정할 수 있다. 맞게 접수된 업체의 견적은 바꾸지 못한다. */
    @Test
    void anIncompleteReplyCanBeCompletedToCorrectAMismatchedReceipt() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        submissionOverrides.put(
                "V01",
                Map.of(
                        "status",
                        "RECEIVED",
                        "receiptNo",
                        "80000001",
                        "revision",
                        1,
                        "content",
                        Map.of("finalAmount", "1")));
        UUID draftId = send(setup, "CORRECTION_WAIT");
        UUID newer = newerQuote(setup.q01(), "INCOMPLETE");
        assertThat(exclude(draftId)).isEmpty();
        assertThat(complete(setup.q14())).isEqualTo(409);
        assertThat(complete(newer)).isEqualTo(200);
        var targets = exclude(draftId);
        assertThat(targets.valueStream().map(t -> t.path("quoteId").asString()))
                .containsExactly(newer.toString());
        submissionOverrides.clear();
        assertThat(approve(draftId, "55555555555555555555555555555555")).isEqualTo("DONE");
        assertThat(complete(newer)).isEqualTo(409);
    }

    /** 맞게 접수된 업체라도 새 회신을 확인하는 동안에는 끝내지 않는다. 담당자가 그 업체를 빼면 기다리지 않는다. */
    @Test
    void aNewReplyOfAReceivedVendorKeepsTheBundleOpen() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        submissionOverrides.put(
                "V16", Map.of("status", "REJECTED", "rejectReason", "SUPPLIER_UNAVAILABLE"));
        UUID draftId = send(setup, "CORRECTION_WAIT");
        newerQuote(setup.q01(), "REVIEWING");
        assertThat(exclude(draftId, setup.rv16())).isEmpty();
        assertThat(bundleStatus(draftId)).isEqualTo("REPLY_REVIEW_WAIT");
        // 검토하는 동안에는 승인할 수 없고 다른 묶음도 만들 수 없다
        var version = version(draftId);
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/approve", draftId)
                                .header("Idempotency-Key", "55555555555555555555555555555555")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                Map.of(
                                                        "versionNo",
                                                        version.get("version_no"),
                                                        "approvedPayloadHash",
                                                        version.get("payload_hash")))))
                .andExpect(status().isConflict());
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{lineId}/erp-transfer-drafts",
                                        HandoffFixtures.LINE)
                                .header("Idempotency-Key", "00000000000000000000000000000201")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                Map.of("rfqVendorIds", List.of(setup.rv16())))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("TRANSFER_IN_PROGRESS"));
        assertThat(exclude(draftId, setup.rv16(), setup.rv01())).isEmpty();
        assertThat(bundleStatus(draftId)).isEqualTo("DONE");
    }

    /** 새 회신을 반영하지 않기로 하면 앞서 접수된 결과로 끝난다. 끝난 뒤에 온 회신은 묶음을 다시 열지 않는다. */
    @Test
    void finishesWithTheReceiptsWhenTheReplyIsNotUsed() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        submissionOverrides.put(
                "V16", Map.of("status", "REJECTED", "rejectReason", "SUPPLIER_UNAVAILABLE"));
        UUID draftId = send(setup, "CORRECTION_WAIT");
        UUID newer = newerQuote(setup.q01(), "REVIEWING");
        exclude(draftId, setup.rv16());
        assertThat(bundleStatus(draftId)).isEqualTo("REPLY_REVIEW_WAIT");
        jdbc.sql("UPDATE venfit.quote SET late_decision = 'DECLINED' WHERE quote_id = ?")
                .param(newer)
                .update();
        assertThat(exclude(draftId, setup.rv16())).isEmpty();
        assertThat(bundleStatus(draftId)).isEqualTo("DONE");

        jdbc.sql("UPDATE venfit.quote SET late_decision = NULL WHERE quote_id = ?")
                .param(newer)
                .update();
        handoffs.rollupStatuses(draftId, null, null, null, HandoffFixtures.TENANT);
        assertThat(bundleStatus(draftId)).isEqualTo("DONE");
    }

    /** 새 판을 만든 뒤 견적의 값을 고치면 옛 값으로 승인할 수 없다. ERP에 접수된 견적의 값은 고칠 수 없다. */
    @Test
    void valuesChangedAfterTheVersionWasMadeAreNotSent() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        submissionOverrides.put(
                "V01",
                Map.of(
                        "status",
                        "RECEIVED",
                        "receiptNo",
                        "80000001",
                        "revision",
                        1,
                        "content",
                        Map.of("finalAmount", "1")));
        UUID draftId = send(setup, "CORRECTION_WAIT");
        assertThat(complete(setup.q01())).isEqualTo(409);
        UUID newer = newerQuote(setup.q01(), "INCOMPLETE");
        assertThat(complete(newer)).isEqualTo(200);
        assertThat(exclude(draftId)).hasSize(1);
        assertThat(patchAmount(newer, 555000)).isEqualTo(200);
        var old = version(draftId);
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/approve", draftId)
                                .header("Idempotency-Key", "55555555555555555555555555555555")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                Map.of(
                                                        "versionNo",
                                                        old.get("version_no"),
                                                        "approvedPayloadHash",
                                                        old.get("payload_hash")))))
                .andExpect(status().isConflict());
        assertThat(bundleStatus(draftId)).isEqualTo("APPROVAL_WAIT");
        assertThat(exclude(draftId).get(0).path("finalAmount").asString()).isEqualTo("555000.00");
        submissionOverrides.clear();
        assertThat(approve(draftId, "66666666666666666666666666666666")).isEqualTo("DONE");
    }

    private int patchAmount(UUID quoteId, int amount) throws Exception {
        return mvc.perform(
                        patch("/api/v1/quotes/{id}/fields", quoteId)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {"fields": [{"name": "finalAmount", "status": "BUYER_CONFIRMED", "value": "%d", "evidence": "회신 본문"}]}\
                                        """
                                                .formatted(amount)))
                .andReturn()
                .getResponse()
                .getStatus();
    }

    /** 다시 보낸 업체가 모두 접수돼도, 다른 업체의 새 회신을 확인하는 중이면 끝내지 않고 그 견적으로 정정할 수 있다. */
    @Test
    void anUnreadReplyKeepsTheBundleOpenWhenEveryReceiptMatches() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        submissionOverrides.put(
                "V16", Map.of("status", "REJECTED", "rejectReason", "SUPPLIER_UNAVAILABLE"));
        UUID draftId = send(setup, "CORRECTION_WAIT");
        UUID newer = newerQuote(setup.q01(), "REVIEWING");
        submissionOverrides.clear();
        assertThat(exclude(draftId)).hasSize(1);
        assertThat(approve(draftId, "55555555555555555555555555555555"))
                .isEqualTo("REPLY_REVIEW_WAIT");
        jdbc.sql(
                        "UPDATE venfit.quote SET is_latest = false, status = 'SUPERSEDED' WHERE quote_id = ?")
                .param(setup.q01())
                .update();
        jdbc.sql(
                        "UPDATE venfit.quote SET is_latest = true, status = 'VALID', lead_time_days = 9, lead_time_basis = 'CALENDAR_DAYS' WHERE quote_id = ?")
                .param(newer)
                .update();
        jdbc.sql("UPDATE venfit.rfq_vendor SET latest_quote_id = ? WHERE rfq_vendor_id = ?")
                .params(newer, setup.rv01())
                .update();
        assertThat(exclude(draftId).get(0).path("quoteId").asString()).isEqualTo(newer.toString());
        assertThat(approve(draftId, "66666666666666666666666666666666")).isEqualTo("DONE");
    }

    /** 다르게 접수된 업체의 새 회신을 읽지 못하면 담당자가 앞 견적을 확정해 정정한다. */
    @Test
    void anUnreadableReplyOfAMismatchedVendorCanBeSettled() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        submissionOverrides.put(
                "V01",
                Map.of(
                        "status",
                        "RECEIVED",
                        "receiptNo",
                        "80000001",
                        "revision",
                        1,
                        "content",
                        Map.of("finalAmount", "1")));
        UUID draftId = send(setup, "CORRECTION_WAIT");
        newerQuote(setup.q01(), "EXTRACT_FAILED");
        assertThat(exclude(draftId)).isEmpty();
        mvc.perform(
                        put("/api/v1/rfq-vendors/{id}/latest-quote", setup.rv01())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"quoteId\":\"" + setup.q01() + "\"}"))
                .andExpect(status().isOk());
        assertThat(exclude(draftId)).hasSize(1);
        submissionOverrides.clear();
        assertThat(approve(draftId, "55555555555555555555555555555555")).isEqualTo("DONE");
    }

    /** 접수 집계와 U-129가 겹쳐도 품목행, 묶음 순서로 잠가 서로를 기다리지 않는다. */
    @Test
    void settlingWaitsForTheLineBeforeTheBundle() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        failSubmissions = true;
        dropOnSend = true;
        UUID draftId = send(setup, "EXECUTING");
        failSubmissions = false;
        try (var other = dataSource.getConnection()) {
            other.setAutoCommit(false);
            try (var statement = other.createStatement()) {
                statement.execute(
                        "SELECT 1 FROM venfit.purchase_request_line WHERE purchase_request_line_id = '"
                                + HandoffFixtures.LINE
                                + "' FOR UPDATE");
                var settling = CompletableFuture.runAsync(() -> reconciler.reconcile(draftId));
                for (int i = 0;
                        i < 100
                                && jdbc.sql(
                                                        "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND datname = current_database()")
                                                .query(Integer.class)
                                                .single()
                                        == 0;
                        i++) {
                    Thread.sleep(50);
                }
                statement.execute(
                        "SELECT 1 FROM venfit.draft WHERE draft_id = '"
                                + draftId
                                + "' FOR UPDATE NOWAIT");
                other.commit();
                settling.get(10, TimeUnit.SECONDS);
            }
        }
        assertThat(bundleStatus(draftId)).isEqualTo("DONE");
    }

    /** 앞 견적보다 나중에 온 같은 값의 견적. 납기 일수가 비어 있다. */
    private UUID newerQuote(UUID quoteId, String status) {
        return jdbc.sql(
                        """
                        WITH m AS (
                            INSERT INTO venfit.mail_message (tenant_id, direction, mailbox_id, message_id, rfq_vendor_id, received_at, process_status, reply_type)
                            SELECT m.tenant_id, 'IN', m.mailbox_id, gen_random_uuid()::text, m.rfq_vendor_id, m.received_at + interval '1 minute', 'LINKED', 'QUOTE'
                            FROM venfit.mail_message m JOIN venfit.quote q ON q.mail_message_id = m.mail_message_id WHERE q.quote_id = ? RETURNING mail_message_id)
                        INSERT INTO venfit.quote (tenant_id, rfq_vendor_id, version_no, relation, mail_message_id, convert_status, item_match, quoted_qty, uom, final_amount, unit_price,
                            source_locations, field_status, status, is_latest, missing_fields)
                        SELECT q.tenant_id, q.rfq_vendor_id, 2, 'REVISED', m.mail_message_id, 'CONVERTED', '{"matched": true}', q.quoted_qty, q.uom, q.final_amount, q.unit_price,
                            '{}'::jsonb, '{}'::jsonb, ?, false, ARRAY['delivery']
                        FROM venfit.quote q, m WHERE q.quote_id = ? RETURNING quote_id\
                        """)
                .params(quoteId, status, quoteId)
                .query(UUID.class)
                .single();
    }

    /** U-127로 납기 일수를 채운다. */
    private int complete(UUID quoteId) throws Exception {
        return mvc.perform(
                        patch("/api/v1/quotes/{id}/fields", quoteId)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {"fields": [{"name": "leadTimeDays", "status": "BUYER_CONFIRMED", "value": 9, "evidence": "회신 본문"},
                                                    {"name": "leadTimeBasis", "status": "BUYER_CONFIRMED", "value": "CALENDAR_DAYS", "evidence": "회신 본문"}]}\
                                        """))
                .andReturn()
                .getResponse()
                .getStatus();
    }

    /** 정정이 거절된 뒤 그 업체를 빼도, ERP에 다르게 접수된 앞 견적이 남아 있으면 묶음은 열려 있다. */
    @Test
    void rejectedCorrectionOfAMismatchedReceiptKeepsTheBundleOpen() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        submissionOverrides.put(
                "V01",
                Map.of(
                        "status",
                        "RECEIVED",
                        "receiptNo",
                        "80000001",
                        "revision",
                        1,
                        "content",
                        Map.of("finalAmount", "1")));
        submissionOverrides.put(
                "V16", Map.of("status", "REJECTED", "rejectReason", "SUPPLIER_UNAVAILABLE"));
        UUID draftId = send(setup, "CORRECTION_WAIT");
        assertThat(transferAlerts(draftId))
                .filteredOn(alert -> "CORRECTION_WAIT".equals(alert.get("result_status")))
                .hasSize(1);
        submissionOverrides.put(
                "V01", Map.of("status", "REJECTED", "rejectReason", "SUPPLIER_UNAVAILABLE"));
        assertThat(exclude(draftId, setup.rv16())).hasSize(1);
        assertThat(approve(draftId, "55555555555555555555555555555555"))
                .isEqualTo("CORRECTION_WAIT");
        assertThat(transferAlerts(draftId))
                .filteredOn(alert -> "CORRECTION_WAIT".equals(alert.get("result_status")))
                .hasSize(2);

        assertThat(exclude(draftId, setup.rv16(), setup.rv01())).isEmpty();
        assertThat(bundleStatus(draftId)).isEqualTo("APPROVAL_WAIT");
        submissionOverrides.clear();
        assertThat(exclude(draftId, setup.rv01())).hasSize(1);
        assertThat(approve(draftId, "66666666666666666666666666666666"))
                .isEqualTo("CORRECTION_WAIT");
        assertThat(exclude(draftId)).hasSize(1);
        assertThat(approve(draftId, "77777777777777777777777777777777")).isEqualTo("DONE");
    }

    /** 추가 묶음의 업체가 새 회신 확인 때문에 자동으로 빠졌으면 닫지 않는다. */
    @Test
    void additionalBundleWaitsForAnAutomaticallyExcludedVendor() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        for (String supplier : List.of("V01", "V16")) {
            submissionOverrides.put(
                    supplier, Map.of("status", "REJECTED", "rejectReason", "SUPPLIER_UNAVAILABLE"));
        }
        exclude(send(setup, "CORRECTION_WAIT"), setup.rv01(), setup.rv16());
        UUID extra = additional("00000000000000000000000000000201", setup.rv01(), setup.rv16());
        UUID newer =
                jdbc.sql(
                                """
                                INSERT INTO venfit.quote (tenant_id, rfq_vendor_id, version_no, relation, mail_message_id, convert_status,
                                    source_locations, field_status, status, is_latest)
                                SELECT tenant_id, rfq_vendor_id, 2, 'REVISED', mail_message_id, 'CONVERTED', '{}'::jsonb, '{}'::jsonb, 'REVIEWING', false
                                FROM venfit.quote WHERE quote_id = ? RETURNING quote_id\
                                """)
                        .param(setup.q01())
                        .query(UUID.class)
                        .single();
        assertThat(exclude(extra, setup.rv16())).isEmpty();
        assertThat(bundleStatus(extra)).isEqualTo("APPROVAL_WAIT");
        jdbc.sql("DELETE FROM venfit.quote WHERE quote_id = ?").param(newer).update();
        assertThat(exclude(extra, setup.rv16())).hasSize(1);
        assertThat(exclude(extra, setup.rv16(), setup.rv01())).isEmpty();
        assertThat(bundleStatus(extra)).isEqualTo("CLOSED");
    }

    /** 추가 묶음의 업체가 앞 묶음에서 늦게 접수됐고 새 회신을 확인하는 중이면, 다른 업체가 모두 접수돼도 끝내지 않는다. */
    @Test
    void additionalBundleWaitsForTheReplyOfAVendorReceivedEarlier() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        for (String supplier : List.of("V01", "V16")) {
            submissionOverrides.put(
                    supplier, Map.of("status", "REJECTED", "rejectReason", "SUPPLIER_UNAVAILABLE"));
        }
        UUID first = send(setup, "CORRECTION_WAIT");
        exclude(first, setup.rv01(), setup.rv16());
        submissionOverrides.clear();
        UUID extra = additional("00000000000000000000000000000201", setup.rv01(), setup.rv16());
        jdbc.sql(
                        """
                        UPDATE venfit.handoff_receipt SET status = 'RECEIVED', reject_reason = NULL, receipt_no = 'LATE-1', erp_revision = 1, matched = true
                        WHERE rfq_vendor_id = ?\
                        """)
                .param(setup.rv01())
                .update();
        newerQuote(setup.q01(), "REVIEWING");

        assertThat(exclude(extra)).hasSize(1);
        assertThat(approve(extra, "55555555555555555555555555555555"))
                .isEqualTo("REPLY_REVIEW_WAIT");
        assertThat(exclude(extra)).isEmpty();
        assertThat(bundleStatus(extra)).isEqualTo("REPLY_REVIEW_WAIT");
        assertThat(exclude(extra, setup.rv01())).isEmpty();
        assertThat(bundleStatus(extra)).isEqualTo("DONE");
    }

    /** 접수된 업체가 하나도 없는 묶음은 모두 빼면 CLOSED로 끝나고, 뺀 업체는 추가 묶음으로 다시 보낸다. */
    @Test
    void excludingEveryVendorWithoutAnyReceiptClosesTheBundle() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        for (String supplier : List.of("V14", "V01", "V16")) {
            submissionOverrides.put(
                    supplier, Map.of("status", "REJECTED", "rejectReason", "SUPPLIER_UNAVAILABLE"));
        }
        UUID first = send(setup, "CORRECTION_WAIT");
        assertThat(exclude(first, setup.rv14(), setup.rv01(), setup.rv16())).isEmpty();
        assertThat(bundleStatus(first)).isEqualTo("CLOSED");
        // 끝난 묶음은 늦은 집계가 다시 열지 않는다
        handoffs.rollupStatuses(first, null, null, null, HandoffFixtures.TENANT);
        assertThat(bundleStatus(first)).isEqualTo("CLOSED");

        // 보내기 전에 모두 뺀 추가 묶음도 끝난다
        UUID second = additional("00000000000000000000000000000201", setup.rv16());
        assertThat(exclude(second, setup.rv16())).isEmpty();
        assertThat(bundleStatus(second)).isEqualTo("CLOSED");

        // 보냈다가 거절된 추가 묶음도 끝나고 다른 업체를 보낼 수 있다
        UUID third = additional("00000000000000000000000000000202", setup.rv16());
        assertThat(approve(third, "66666666666666666666666666666666")).isEqualTo("CORRECTION_WAIT");
        assertThat(exclude(third, setup.rv16())).isEmpty();
        assertThat(bundleStatus(third)).isEqualTo("CLOSED");
        submissionOverrides.clear();
        assertThat(
                        approve(
                                additional("00000000000000000000000000000203", setup.rv01()),
                                "77777777777777777777777777777777"))
                .isEqualTo("DONE");
    }

    @Test
    void contentMatchesIgnoresOmittedOptionalFieldsAndCatchesActualMismatches() {
        Map<String, Object> approved = new LinkedHashMap<>();
        approved.put("supplierCode", "V14");
        approved.put("lineNo", "00001");
        approved.put("rfqNo", "7000000107");
        approved.put("qty", "2.000");
        approved.put("uom", "EA");
        approved.put("finalAmount", "196000.00");
        approved.put("leadTimeDays", 10);
        approved.put("unitPrice", "98000.00");
        approved.put("vendorQuoteNo", "LONG-QUOTE-12345");
        approved.put("validUntil", "2027-01-31");

        // ERP가 10자 초과 vendorQuoteNo·unitPrice·validUntil 선택 필드를 생략해도 일치(true)한다.
        Map<String, Object> omitted = new LinkedHashMap<>();
        omitted.put("supplierCode", "V14");
        omitted.put("lineNo", "00001");
        omitted.put("rfqNo", "7000000107");
        omitted.put("qty", "2");
        omitted.put("uom", "ea");
        omitted.put("finalAmount", "196000");
        omitted.put("leadTimeDays", 10);
        assertThat(TransferReconciler.contentMatches(approved, omitted)).isTrue();

        // 양쪽 모두 값이 있고 일치(단가 소수점 정규화 포함)하면 true.
        Map<String, Object> matched = new LinkedHashMap<>(omitted);
        matched.put("unitPrice", "98000");
        matched.put("vendorQuoteNo", "LONG-QUOTE-12345");
        matched.put("validUntil", "2027-01-31");
        assertThat(TransferReconciler.contentMatches(approved, matched)).isTrue();

        // 양쪽 모두 값이 있는데 서로 다르면 불일치(false)를 잡아낸다.
        Map<String, Object> badQuoteNo = new LinkedHashMap<>(matched);
        badQuoteNo.put("vendorQuoteNo", "OTHER-999");
        assertThat(TransferReconciler.contentMatches(approved, badQuoteNo)).isFalse();

        Map<String, Object> badUnitPrice = new LinkedHashMap<>(matched);
        badUnitPrice.put("unitPrice", "99000.00");
        assertThat(TransferReconciler.contentMatches(approved, badUnitPrice)).isFalse();

        Map<String, Object> badValidUntil = new LinkedHashMap<>(matched);
        badValidUntil.put("validUntil", "2027-02-28");
        assertThat(TransferReconciler.contentMatches(approved, badValidUntil)).isFalse();
    }

    @Test
    void reconcilePendingLeasesRowsFor30SecondsUsingSkipLocked() {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        dropOnSend = true;
        failSubmissions = true;
        send(setup, "EXECUTING");
        failSubmissions = false;
        submissionOverrides.put("V14", Map.of("status", "NOT_FOUND"));
        submissionOverrides.put("V01", Map.of("status", "NOT_FOUND"));
        submissionOverrides.put("V16", Map.of("status", "NOT_FOUND"));
        submissionTokens.clear();

        // 방금 고친 행은 30초 동안 배경 폴링이 건너뛴다.
        reconciler.reconcilePending();
        assertThat(submissionTokens).isEmpty();

        // A-09가 실패하면 마지막 확인 시각을 바꾸지 않는다.
        String age =
                "UPDATE venfit.handoff_receipt SET last_checked_at = NULL, updated_at = now() - interval '31 seconds'";
        jdbc.sql(age).update();
        failSubmissions = true;
        reconciler.reconcilePending();
        assertThat(
                        jdbc.sql(
                                        "SELECT count(*) FROM venfit.handoff_receipt WHERE last_checked_at IS NOT NULL")
                                .query(Integer.class)
                                .single())
                .isZero();
        failSubmissions = false;
        submissionTokens.clear();

        // 30초가 지났으면 선점해 A-09를 1회 부른다.
        jdbc.sql(age).update();
        reconciler.reconcilePending();
        assertThat(submissionTokens).hasSize(1);

        // 30초 안에 다시 폴링하면 리스 때문에 중복 A-09를 부르지 않는다.
        reconciler.reconcilePending();
        assertThat(submissionTokens).hasSize(1);

        // 30초가 지나면 다시 선점해 정상 복구(DONE)한다.
        jdbc.sql(age).update();
        submissionOverrides.clear();
        reconciler.reconcilePending();
        assertThat(submissionTokens).hasSize(2);
        assertThat(
                        jdbc.sql("SELECT status FROM venfit.draft WHERE kind = 'ERP_TRANSFER'")
                                .query(String.class)
                                .single())
                .isEqualTo("DONE");
    }

    /** 일부 업체만 확인돼 실행이 UNKNOWN이 돼도, 응답을 저장하지 못한 업체를 다시 확인하고 결과를 알린다. */
    @ParameterizedTest
    @CsvSource({"true", "false"})
    void pendingReceiptOfAnUnknownExecutionIsReconciled(boolean background) {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        dropOnSend = true;
        failSubmissions = true;
        UUID draftId = send(setup, "EXECUTING");
        failSubmissions = false;
        jdbc.sql(
                        "UPDATE venfit.handoff_receipt SET status = CASE WHEN rfq_vendor_id = ? THEN 'PENDING' ELSE 'REJECTED' END, updated_at = now() - interval '31 seconds'")
                .param(setup.rv16())
                .update();
        jdbc.sql(
                        "UPDATE venfit.execution SET status = 'UNKNOWN', started_at = now() - interval '6 minutes'")
                .update();
        handoffs.rollupStatuses(draftId, null, null, null, HandoffFixtures.TENANT);
        assertThat(transferAlerts(draftId)).isEmpty();

        if (background) {
            reconciler.reconcilePending();
        } else {
            reconciler.reconcile(draftId);
        }
        assertThat(
                        jdbc.sql(
                                        "SELECT status FROM venfit.handoff_receipt WHERE rfq_vendor_id = ?")
                                .param(setup.rv16())
                                .query(String.class)
                                .single())
                .isEqualTo("RECEIVED");
        assertThat(transferAlerts(draftId)).hasSize(1);
    }

    private UUID send(HandoffFixtures.ReadySetup setup, String expected) {
        var v1 =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);
        handoffs.selectAndApprove(
                HandoffFixtures.LINE,
                KEY_1,
                new Handoffs.SelectRequest(
                        setup.finalReviewId(),
                        setup.rv14(),
                        "최저가",
                        v1.draftId(),
                        v1.versionNo(),
                        v1.payloadHash()));
        assertThat(bundleStatus(v1.draftId())).isEqualTo(expected);
        return v1.draftId();
    }

    private JsonNode exclude(UUID draftId, UUID... vendors) throws Exception {
        var body =
                new TransferDrafts.PatchDraftRequest(
                        java.util.Arrays.stream(vendors)
                                .map(v -> new TransferDrafts.BuyerExclusion(v, "담당자 제외"))
                                .toList());
        return json.readTree(
                        mvc.perform(
                                        patch("/api/v1/erp-transfers/{draftId}", draftId)
                                                .header(
                                                        "If-Match",
                                                        version(draftId).get("payload_hash"))
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .content(json.writeValueAsString(body)))
                                .andExpect(status().isOk())
                                .andReturn()
                                .getResponse()
                                .getContentAsString())
                .path("data")
                .path("targets");
    }

    /** 전송이 끝난 뒤 온 견적은 담당자가 재반영을 정하고 새로 승인해야 이전 접수를 정정해 나간다. */
    @Test
    void quoteAfterHandoffIsSentOnlyAfterReapplyAndApproval() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        UUID done = send(setup, "DONE");
        String sentBefore = receipts(done);
        UUID quote = reply(setup.rv01(), 0);
        confirm(quote, setup.rv01(), 199000);

        JsonNode item = postHandoff().get(0);
        assertThat(postHandoff()).hasSize(1);
        assertThat(item.path("quoteId").asString()).isEqualTo(quote.toString());
        assertThat(item.path("prevQuoteId").asString()).isEqualTo(setup.q01().toString());
        assertThat(item.path("priorHandoffReceiptId").asString()).isNotEmpty();
        assertThat(item.path("rehandoffDecision").isNull()).isTrue();
        JsonNode amount = null;
        for (JsonNode c : item.path("changes")) {
            if ("finalAmount".equals(c.path("name").asString())) {
                amount = c;
            }
        }
        assertThat(amount.path("previousValue").asString()).isEqualTo("208000.00");
        assertThat(amount.path("value").asString()).isEqualTo("199000.00");

        int sends = sendCalls.get();
        assertThat(rehandoff(quote, "a1".repeat(16), "KEEP", " ").code())
                .isEqualTo("REASON_REQUIRED");
        assertThat(rehandoff(setup.q14(), "a2".repeat(16), "REAPPLY", "사유").code())
                .isEqualTo("NOT_POST_HANDOFF");
        var kept = rehandoff(quote, "a3".repeat(16), "KEEP", "차이가 작음");
        assertThat(kept.data().path("rehandoffDecision").asString()).isEqualTo("KEEP");
        assertThat(kept.data().path("draftId").isNull()).isTrue();
        assertThat(postHandoff().get(0).path("rehandoffDecision").asString()).isEqualTo("KEEP");
        assertThat(bundleStatus(done)).isEqualTo("DONE");

        var applied = rehandoff(quote, "a4".repeat(16), "REAPPLY", "단가 인하");
        UUID draftId = UUID.fromString(applied.data().path("draftId").asString());
        assertThat(rehandoff(quote, "a4".repeat(16), "REAPPLY", "단가 인하").data())
                .isEqualTo(applied.data());
        assertThat(rehandoff(quote, "a3".repeat(16), "KEEP", "차이가 작음").data())
                .isEqualTo(kept.data());
        assertThat(rehandoff(quote, "a4".repeat(16), "REAPPLY", "다른 사유").code())
                .isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(rehandoff(quote, "a5".repeat(16), "KEEP", "취소").code())
                .isEqualTo("TRANSFER_IN_PROGRESS");
        assertThat(bundles()).isEqualTo(2);
        assertThat(sendCalls.get()).isEqualTo(sends);

        assertThat(approve(draftId, "a6".repeat(16))).isEqualTo("DONE");
        assertThat(sendCalls.get()).isEqualTo(sends + 1);
        assertThat(sentQuoteBodies.getLast())
                .contains("199000.00", "previous", item.path("priorHandoffReceiptId").asString());
        assertThat(bundleStatus(done)).isEqualTo("DONE");
        assertThat(receipts(done)).isEqualTo(sentBefore);
        JsonNode after = postHandoff().get(0);
        assertThat(after.path("rehandoffDecision").asString()).isEqualTo("REAPPLY");
        assertThat(after.path("priorHandoffReceiptId"))
                .isEqualTo(item.path("priorHandoffReceiptId"));
    }

    /** 전송이 끝나기 전에 연결된 회신은 열린 묶음에서 정정하므로 재반영 대상이 아니다. */
    @Test
    void quoteLinkedBeforeTheBundleIsDoneIsNotPostHandoff() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        submissionOverrides.put(
                "V16", Map.of("status", "REJECTED", "rejectReason", "단위 오류", "revision", 1));
        UUID draftId = send(setup, "CORRECTION_WAIT");
        UUID quote = reply(setup.rv01(), 0);
        confirm(quote, setup.rv01(), 199000);
        assertThat(postHandoff()).isEmpty();
        assertThat(rehandoff(quote, "b1".repeat(16), "REAPPLY", "사유").code())
                .isEqualTo("NOT_POST_HANDOFF");
        submissionOverrides.clear();
        exclude(draftId);
        assertThat(approve(draftId, "b2".repeat(16))).isEqualTo("DONE");
        assertThat(postHandoff()).isEmpty();
    }

    /** 기한도 지난 견적은 선정한 뒤에도 반영(U-064)을 정할 수 있어야 재반영할 수 있다. */
    @Test
    void lateQuoteAfterHandoffIsAcceptedBeforeReapply() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        send(setup, "DONE");
        UUID quote = reply(setup.rv01(), 10);
        jdbc.sql(FILL + " WHERE n.quote_id = ? AND o.quote_id = ?")
                .params(199000, quote, setup.q01())
                .update();
        assertThat(rehandoff(quote, "c1".repeat(16), "REAPPLY", "사유").code())
                .isEqualTo("NO_VALID_QUOTE");
        assertThat(decision(quote, "late-decision", "c2".repeat(16), "ACCEPTED", "반영").status())
                .isEqualTo(200);
        assertThat(
                        jdbc.sql(
                                        "SELECT count(*) FROM venfit.task_run WHERE task = 'QUOTE_COMPARE'")
                                .query(Integer.class)
                                .single())
                .isZero();
        var applied = rehandoff(quote, "c3".repeat(16), "REAPPLY", "사유");
        assertThat(applied.status()).isEqualTo(200);
        assertThat(
                        approve(
                                UUID.fromString(applied.data().path("draftId").asString()),
                                "c4".repeat(16)))
                .isEqualTo("DONE");
        assertThat(decision(quote, "late-decision", "c5".repeat(16), "DECLINED", "취소").code())
                .isEqualTo("ALREADY_SELECTED");
        UUID other = reply(setup.rv14(), 0);
        jdbc.sql("UPDATE venfit.purchase_request_line SET closed_at = now()").update();
        assertThat(rehandoff(other, "c6".repeat(16), "KEEP", "사유").code()).isEqualTo("LINE_CLOSED");
    }

    /** 재반영 묶음이 열려 있는 동안 또 온 기한 지난 견적도 반영을 정해 그 묶음에 담을 수 있다. 거절되면 다시 결정한다. */
    @Test
    void anotherLateQuoteDuringReapplyCanStillBeSent() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        send(setup, "DONE");
        UUID first = reply(setup.rv01(), 0);
        confirm(first, setup.rv01(), 199000);
        UUID draftId = draftOf(rehandoff(first, "e1".repeat(16), "REAPPLY", "사유"));
        UUID second = reply(setup.rv01(), 10);
        jdbc.sql(FILL + " WHERE n.quote_id = ? AND o.quote_id = ?")
                .params(190000, second, first)
                .update();
        jdbc.sql("UPDATE venfit.quote SET payment_terms = '선금 30%' WHERE quote_id = ?")
                .param(second)
                .update();
        assertThat(postHandoff()).hasSize(2);
        assertThat(postHandoff().get(0).path("changes").toString())
                .contains("paymentTerms", "선금 30%");
        assertThat(decision(second, "late-decision", "e2".repeat(16), "ACCEPTED", "반영").status())
                .isEqualTo(200);
        assertThat(rehandoff(second, "e3".repeat(16), "REAPPLY", "사유").code())
                .isEqualTo("TRANSFER_IN_PROGRESS");
        submissionOverrides.put(
                "V01", Map.of("status", "REJECTED", "rejectReason", "단위 오류", "revision", 1));
        assertThat(exclude(draftId)).hasSize(1);
        assertThat(approve(draftId, "e4".repeat(16))).isEqualTo("CORRECTION_WAIT");
        // 거절된 견적은 ERP에 없으므로 여전히 결정할 수 있다.
        assertThat(postHandoff()).hasSize(2);
        submissionOverrides.clear();
        assertThat(exclude(draftId)).hasSize(1);
        assertThat(approve(draftId, "e5".repeat(16))).isEqualTo("DONE");
        assertThat(sentQuoteBodies.getLast()).contains("190000.00", "previous");
        assertThat(postHandoff()).hasSize(1);
    }

    /** 담당자가 업체를 빼 닫은 재반영은 없던 것으로 보고 다시 정한다. 그사이 연결된 견적도 정할 수 있다. */
    @Test
    void closedReapplyCanBeDecidedAgain() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        send(setup, "DONE");
        UUID first = reply(setup.rv01(), 0);
        confirm(first, setup.rv01(), 199000);
        UUID draftId = draftOf(rehandoff(first, "f1".repeat(16), "REAPPLY", "사유"));
        UUID second = reply(setup.rv01(), 1);
        confirm(second, setup.rv01(), 190000);
        exclude(draftId, setup.rv01());
        assertThat(bundleStatus(draftId)).isEqualTo("CLOSED");
        assertThat(postHandoff()).hasSize(2).allMatch(q -> q.path("rehandoffDecision").isNull());
        assertThat(rehandoff(first, "f2".repeat(16), "KEEP", "새 견적으로 대신함").status()).isEqualTo(200);
        assertThat(
                        approve(
                                draftOf(rehandoff(second, "f3".repeat(16), "REAPPLY", "사유")),
                                "f4".repeat(16)))
                .isEqualTo("DONE");

        TempCommon.user = new CurrentUser("P99999", Set.of(Role.BUYER));
        assertThat(rehandoff(second, "f5".repeat(16), "KEEP", "사유").status()).isEqualTo(404);
        mvc.perform(
                        get(
                                "/api/v1/purchase-request-lines/{id}/post-handoff-quotes",
                                HandoffFixtures.LINE))
                .andExpect(status().isNotFound());
    }

    /** 유지하기로 한 견적은 이미 열린 묶음을 고치거나 승인해도 나가지 않는다. 재반영으로 바꿔야 보낸다. */
    @Test
    void keptQuoteIsNotSentThroughAnOpenBundle() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        send(setup, "DONE");
        int sends = sendCalls.get();
        UUID first = reply(setup.rv01(), 0);
        confirm(first, setup.rv01(), 199000);
        UUID draftId = draftOf(rehandoff(first, "a1".repeat(16), "REAPPLY", "사유"));
        UUID second = reply(setup.rv01(), 1);
        confirm(second, setup.rv01(), 190000);

        // 묶음에 담은 뒤 승인하기 전에 유지로 정한 경우
        assertThat(exclude(draftId)).hasSize(1);
        assertThat(rehandoff(second, "a2".repeat(16), "KEEP", "납기 확인 필요").status()).isEqualTo(200);
        var version = version(draftId);
        assertThat(
                        mvc.perform(
                                        post("/api/v1/erp-transfers/{draftId}/approve", draftId)
                                                .header("Idempotency-Key", "a3".repeat(16))
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .content(
                                                        json.writeValueAsString(
                                                                new Handoffs.ReapproveRequest(
                                                                        (Integer)
                                                                                version.get(
                                                                                        "version_no"),
                                                                        (String)
                                                                                version.get(
                                                                                        "payload_hash")))))
                                .andExpect(status().isConflict())
                                .andReturn()
                                .getResponse()
                                .getContentAsString())
                .contains("VERSION_MISMATCH");

        // 유지로 정한 뒤 묶음을 고친 경우
        assertThat(exclude(draftId)).isEmpty();
        assertThat(bundleStatus(draftId)).isEqualTo("CLOSED");
        assertThat(sendCalls.get()).isEqualTo(sends);
        assertThat(postHandoff().get(0).path("quoteId").asString()).isEqualTo(second.toString());
        assertThat(postHandoff().get(0).path("rehandoffDecision").asString()).isEqualTo("KEEP");

        assertThat(
                        approve(
                                draftOf(rehandoff(second, "a4".repeat(16), "REAPPLY", "확인함")),
                                "a5".repeat(16)))
                .isEqualTo("DONE");
        assertThat(sentQuoteBodies.getLast()).contains("190000.00");
    }

    /** ERP 접수가 다르거나 아직 모르는 업체의 새 견적은 유지할 수 없고, 열린 묶음에서 그 견적으로 정정해 끝낸다. */
    @Test
    void quoteOfAMismatchedVendorCannotBeKept() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        send(setup, "DONE");
        UUID first = reply(setup.rv01(), 0);
        confirm(first, setup.rv01(), 199000);
        UUID draftId = draftOf(rehandoff(first, "d1".repeat(16), "REAPPLY", "사유"));
        submissionOverrides.put(
                "V01",
                Map.of(
                        "status",
                        "RECEIVED",
                        "receiptNo",
                        "80000001",
                        "revision",
                        2,
                        "content",
                        Map.of("finalAmount", "1")));
        assertThat(approve(draftId, "d2".repeat(16))).isEqualTo("CORRECTION_WAIT");
        UUID second = reply(setup.rv01(), 1);
        confirm(second, setup.rv01(), 190000);

        assertThat(rehandoff(second, "d3".repeat(16), "KEEP", "사유").code())
                .isEqualTo("TRANSFER_IN_PROGRESS");
        String receipt = " WHERE quote_id = '" + first + "'";
        jdbc.sql("UPDATE venfit.handoff_receipt SET status = 'UNKNOWN', matched = NULL" + receipt)
                .update();
        assertThat(rehandoff(second, "d4".repeat(16), "KEEP", "사유").code())
                .isEqualTo("TRANSFER_IN_PROGRESS");
        jdbc.sql("UPDATE venfit.handoff_receipt SET status = 'RECEIVED', matched = false" + receipt)
                .update();
        assertThat(postHandoff())
                .allMatch(q -> !"KEEP".equals(q.path("rehandoffDecision").asString()));

        submissionOverrides.clear();
        assertThat(exclude(draftId)).hasSize(1);
        assertThat(approve(draftId, "d5".repeat(16))).isEqualTo("DONE");
        assertThat(sentQuoteBodies.getLast()).contains("190000.00", "previous");
    }

    /** 유지하기로 한 견적은 그 업체만 빠지고 다른 업체는 그대로 나간다. 추가 묶음으로도 보낼 수 없다. */
    @Test
    void keptQuoteOnlyDropsItsOwnVendor() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        for (String supplier : List.of("V01", "V16")) {
            submissionOverrides.put(
                    supplier, Map.of("status", "REJECTED", "rejectReason", "SUPPLIER_UNAVAILABLE"));
        }
        exclude(send(setup, "CORRECTION_WAIT"), setup.rv01(), setup.rv16());
        submissionOverrides.clear();
        UUID extra = additional("c1".repeat(16), setup.rv01(), setup.rv16());
        UUID quote = reply(setup.rv01(), 0);
        confirm(quote, setup.rv01(), 199000);
        assertThat(rehandoff(quote, "c2".repeat(16), "KEEP", "사유").status()).isEqualTo(200);

        assertThat(exclude(extra).valueStream().map(t -> t.path("rfqVendorId").asString()))
                .containsExactly(setup.rv16().toString());
        assertThat(approve(extra, "c3".repeat(16))).isEqualTo("DONE");
        assertThat(sentQuoteBodies.getLast()).doesNotContain("199000.00");
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{lineId}/erp-transfer-drafts",
                                        HandoffFixtures.LINE)
                                .header("Idempotency-Key", "c4".repeat(16))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                Map.of("rfqVendorIds", List.of(setup.rv01())))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("NO_VALID_QUOTE"));
        assertThat(
                        approve(
                                draftOf(rehandoff(quote, "c5".repeat(16), "REAPPLY", "확인함")),
                                "c6".repeat(16)))
                .isEqualTo("DONE");
        assertThat(sentQuoteBodies.getLast()).contains("199000.00");
    }

    /** 새 회신을 기다리던 묶음은 그 견적을 유지하기로 하면 끝난다. 아직 확인하지 않은 회신이 더 있으면 계속 기다린다. */
    @Test
    void keepingTheLastNewQuoteFinishesTheWaitingBundle() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        for (String supplier : List.of("V01", "V16")) {
            submissionOverrides.put(
                    supplier, Map.of("status", "REJECTED", "rejectReason", "SUPPLIER_UNAVAILABLE"));
        }
        exclude(send(setup, "CORRECTION_WAIT"), setup.rv01(), setup.rv16());
        submissionOverrides.remove("V01");
        UUID extra = additional("c1".repeat(16), setup.rv01(), setup.rv16());
        assertThat(approve(extra, "c2".repeat(16))).isEqualTo("CORRECTION_WAIT");
        UUID first = reply(setup.rv01(), 0);
        assertThat(exclude(extra, setup.rv16())).isEmpty();
        assertThat(bundleStatus(extra)).isEqualTo("REPLY_REVIEW_WAIT");
        int sends = sendCalls.get();

        confirm(first, setup.rv01(), 199000);
        UUID second = reply(setup.rv01(), 1);
        assertThat(rehandoff(first, "c3".repeat(16), "KEEP", "차이가 작음").status()).isEqualTo(200);
        assertThat(bundleStatus(extra)).isEqualTo("REPLY_REVIEW_WAIT");

        confirm(second, setup.rv01(), 198000);
        assertThat(rehandoff(second, "c4".repeat(16), "KEEP", "차이가 작음").status()).isEqualTo(200);
        assertThat(bundleStatus(extra)).isEqualTo("DONE");
        assertThat(sendCalls.get()).isEqualTo(sends);
    }

    /** 값을 확정하지 못한 새 견적도 유지하기로 정하면 더 볼 것이 없어 묶음이 끝난다. */
    @ParameterizedTest
    @ValueSource(strings = {"REVIEWING", "INCOMPLETE", "EXTRACT_FAILED", "VERSION_CONFIRM_WAIT"})
    void keepingAnUnconfirmedQuoteFinishesTheWaitingBundle(String quoteStatus) throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        for (String supplier : List.of("V01", "V16")) {
            submissionOverrides.put(
                    supplier, Map.of("status", "REJECTED", "rejectReason", "SUPPLIER_UNAVAILABLE"));
        }
        exclude(send(setup, "CORRECTION_WAIT"), setup.rv01(), setup.rv16());
        submissionOverrides.remove("V01");
        UUID extra = additional("d1".repeat(16), setup.rv01(), setup.rv16());
        assertThat(approve(extra, "d2".repeat(16))).isEqualTo("CORRECTION_WAIT");
        UUID quote = reply(setup.rv01(), 0);
        jdbc.sql("UPDATE venfit.quote SET status = ? WHERE quote_id = ?")
                .params(quoteStatus, quote)
                .update();
        exclude(extra, setup.rv16());
        assertThat(bundleStatus(extra)).isEqualTo("REPLY_REVIEW_WAIT");

        assertThat(rehandoff(quote, "d3".repeat(16), "KEEP", "차이가 작음").status()).isEqualTo(200);
        assertThat(bundleStatus(extra)).isEqualTo("DONE");
    }

    /** 메일 한 통을 두 품목행에 연결하면 전송이 끝난 품목행의 견적만 전송 뒤의 견적이다. */
    @Test
    void sharedReplyIsPostHandoffOnlyWhereTheTransferIsDone() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        send(setup, "DONE");
        UUID otherVendor =
                jdbc.sql(
                                """
                                WITH line AS (INSERT INTO venfit.purchase_request_line (tenant_id, purchase_request_id, line_no, raw_text, item_name, line_status, requested_qty, requested_uom, erp_qty, erp_uom, erp_line_ref)
                                              SELECT tenant_id, purchase_request_id, 99, raw_text, item_name, line_status, requested_qty, requested_uom, erp_qty, erp_uom, '00099' FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?
                                              RETURNING purchase_request_line_id),
                                     rfq AS (INSERT INTO venfit.rfq (tenant_id, purchase_request_line_id, rfq_type, snapshot, reply_deadline, created_by, status)
                                             SELECT r.tenant_id, line.purchase_request_line_id, r.rfq_type, r.snapshot, r.reply_deadline, r.created_by, 'OPEN'
                                             FROM line, venfit.rfq_vendor v JOIN venfit.rfq r ON r.rfq_id = v.rfq_id WHERE v.rfq_vendor_id = ? RETURNING rfq_id)
                                INSERT INTO venfit.rfq_vendor (tenant_id, rfq_id, vendor_id, selected_by, selected_at, sent_at, recipient, reply_deadline, status)
                                SELECT v.tenant_id, rfq.rfq_id, v.vendor_id, v.selected_by, v.selected_at, v.selected_at, v.recipient, v.reply_deadline, 'REPLY_WAIT'
                                FROM rfq, venfit.rfq_vendor v WHERE v.rfq_vendor_id = ? RETURNING rfq_vendor_id\
                                """)
                        .params(HandoffFixtures.LINE, setup.rv01(), setup.rv01())
                        .query(UUID.class)
                        .single();
        UUID mail = linkedReply(10, setup.rv01(), otherVendor);
        UUID other = quoteOf(mail, otherVendor);
        UUID otherLine =
                jdbc.sql(
                                "SELECT r.purchase_request_line_id FROM venfit.rfq_vendor v JOIN venfit.rfq r ON r.rfq_id = v.rfq_id WHERE v.rfq_vendor_id = ?")
                        .param(otherVendor)
                        .query(UUID.class)
                        .single();

        assertThat(postHandoff()).hasSize(1);
        assertThat(postHandoff(otherLine)).isEmpty();
        for (UUID vendor : List.of(setup.rv01(), otherVendor)) {
            mvc.perform(
                            get(
                                    "/api/v1/rfqs/{id}/replies",
                                    jdbc.sql(
                                                    "SELECT rfq_id FROM venfit.rfq_vendor WHERE rfq_vendor_id = ?")
                                            .param(vendor)
                                            .query(UUID.class)
                                            .single()))
                    .andExpect(
                            jsonPath("$.data[0].afterHandoff").value(!vendor.equals(otherVendor)));
        }
        assertThat(rehandoff(other, "b1".repeat(16), "KEEP", "사유").code())
                .isEqualTo("NOT_POST_HANDOFF");
        assertThat(rehandoff(quoteOf(mail, setup.rv01()), "b2".repeat(16), "KEEP", "사유").status())
                .isEqualTo(200);
        // 선정하기 전의 품목행은 기한 후 반영을 정하면 보통처럼 견적 비교로 이어진다.
        assertThat(decision(other, "late-decision", "b3".repeat(16), "ACCEPTED", "반영").status())
                .isEqualTo(200);
        assertThat(
                        jdbc.sql(
                                        "SELECT count(*) FROM venfit.task_run WHERE task = 'QUOTE_COMPARE' AND purchase_request_line_id = ?")
                                .param(otherLine)
                                .query(Integer.class)
                                .single())
                .isEqualTo(1);
    }

    /** 끝난 묶음이 그 업체를 담지 않은 추가 묶음뿐이면 전송 뒤의 회신이 아니다. */
    @Test
    void anotherVendorsBundleDoesNotCount() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        UUID done = send(setup, "DONE");
        jdbc.sql(
                        "UPDATE venfit.draft SET context = COALESCE(context, '{}') || jsonb_build_object('scopeVendorIds', jsonb_build_array(?::text)) WHERE draft_id = ?")
                .params(setup.rv14().toString(), done)
                .update();
        reply(setup.rv01(), 0);
        assertThat(postHandoff()).isEmpty();
        reply(setup.rv14(), 0);
        assertThat(postHandoff()).hasSize(1);
    }

    private static UUID draftOf(Answer answer) {
        return UUID.fromString(answer.data().path("draftId").asString());
    }

    @Test
    void simultaneousReappliesMakeOneBundle() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        send(setup, "DONE");
        UUID quote = reply(setup.rv01(), 0);
        confirm(quote, setup.rv01(), 199000);
        var results =
                List.of("d1".repeat(16), "d2".repeat(16)).stream()
                        .map(k ->
                                CompletableFuture.supplyAsync(
                                        () -> rehandoff(quote, k, "REAPPLY", "사유")))
                        .toList()
                        .stream()
                        .map(CompletableFuture::join)
                        .toList();
        assertThat(results).allMatch(r -> r.status() == 200);
        assertThat(results.get(0).data()).isEqualTo(results.get(1).data());
        assertThat(bundles()).isEqualTo(2);
    }

    /** 추출이 끝난 것처럼 이전 견적의 값에 새 금액을 넣는다. */
    private static final String FILL =
            """
            UPDATE venfit.quote n SET convert_status = 'CONVERTED', item_match = o.item_match, quoted_qty = o.quoted_qty, uom = o.uom, final_amount = ?, unit_price = o.unit_price,
                   lead_time_days = o.lead_time_days, lead_time_basis = o.lead_time_basis, valid_until = o.valid_until, status = 'VALID', missing_fields = NULL
            FROM venfit.quote o\
            """;

    private void confirm(UUID quoteId, UUID rfqVendorId, int amount) {
        jdbc.sql(
                        FILL
                                + " WHERE n.quote_id = ? AND o.quote_id = (SELECT latest_quote_id FROM venfit.rfq_vendor WHERE rfq_vendor_id = ?)")
                .params(amount, quoteId, rfqVendorId)
                .update();
        jdbc.sql(
                        "UPDATE venfit.quote SET is_latest = false, status = 'SUPERSEDED' WHERE rfq_vendor_id = ? AND is_latest")
                .param(rfqVendorId)
                .update();
        jdbc.sql("UPDATE venfit.quote SET is_latest = true WHERE quote_id = ?")
                .param(quoteId)
                .update();
        jdbc.sql("UPDATE venfit.rfq_vendor SET latest_quote_id = ? WHERE rfq_vendor_id = ?")
                .params(quoteId, rfqVendorId)
                .update();
    }

    /** 담당자가 U-062로 연결한 회신의 견적. */
    private UUID reply(UUID rfqVendorId, int days) throws Exception {
        return quoteOf(linkedReply(days, rfqVendorId), rfqVendorId);
    }

    private UUID quoteOf(UUID mail, UUID rfqVendorId) {
        return jdbc.sql(
                        "SELECT quote_id FROM venfit.quote WHERE mail_message_id = ? AND rfq_vendor_id = ?")
                .params(mail, rfqVendorId)
                .query(UUID.class)
                .single();
    }

    private UUID linkedReply(int days, UUID... vendors) throws Exception {
        UUID rfqVendorId = vendors[0];
        jdbc.sql("UPDATE venfit.rfq_vendor SET sent_at = selected_at WHERE rfq_vendor_id = ?")
                .param(rfqVendorId)
                .update();
        UUID mail =
                jdbc.sql(
                                """
                                WITH doc AS (INSERT INTO venfit.raw_doc (tenant_id, document_key, storage_ref, captured_at)
                                             SELECT tenant_id, gen_random_uuid()::text, 'test', now() FROM venfit.rfq_vendor WHERE rfq_vendor_id = ? RETURNING raw_doc_id)
                                INSERT INTO venfit.mail_message (raw_doc_id, tenant_id, direction, mailbox_id, message_id, sender, subject, received_at, process_status, candidate_bindings)
                                SELECT (SELECT raw_doc_id FROM doc), tenant_id, 'IN', 'purchase', gen_random_uuid()::text, 's@test', 'RE', selected_at + interval '1 hour' + ? * interval '1 day', 'LINK_WAIT',
                                       (SELECT jsonb_agg(jsonb_build_object('rfqVendorId', id)) FROM unnest(?::uuid[]) id)
                                FROM venfit.rfq_vendor WHERE rfq_vendor_id = ? RETURNING mail_message_id\
                                """)
                        .params(rfqVendorId, days, vendors, rfqVendorId)
                        .query(UUID.class)
                        .single();
        mvc.perform(
                        post("/api/v1/received-messages/{id}/links", mail)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                Map.of(
                                                        "rfqVendorIds",
                                                        List.of(vendors),
                                                        "replyType",
                                                        "QUOTE"))))
                .andExpect(status().isOk());
        return mail;
    }

    private JsonNode postHandoff() throws Exception {
        return postHandoff(HandoffFixtures.LINE);
    }

    private JsonNode postHandoff(UUID lineId) throws Exception {
        return json.readTree(
                        mvc.perform(
                                        get(
                                                "/api/v1/purchase-request-lines/{id}/post-handoff-quotes",
                                                lineId))
                                .andExpect(status().isOk())
                                .andReturn()
                                .getResponse()
                                .getContentAsString(StandardCharsets.UTF_8))
                .path("data");
    }

    private record Answer(int status, JsonNode body) {

        JsonNode data() {
            return body.path("data");
        }

        String code() {
            return body.path("error").path("code").asString();
        }
    }

    private Answer rehandoff(UUID quoteId, String key, String decision, String reason) {
        return decision(quoteId, "rehandoff-decision", key, decision, reason);
    }

    private Answer decision(UUID quoteId, String api, String key, String decision, String reason) {
        try {
            var response =
                    mvc.perform(
                                    post("/api/v1/quotes/{id}/" + api, quoteId)
                                            .header("Idempotency-Key", key)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(
                                                    json.writeValueAsString(
                                                            Map.of(
                                                                    "decision",
                                                                    decision,
                                                                    "reason",
                                                                    reason))))
                            .andReturn()
                            .getResponse();
            return new Answer(
                    response.getStatus(),
                    json.readTree(response.getContentAsString(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private int bundles() {
        return jdbc.sql("SELECT count(*) FROM venfit.draft WHERE kind = 'ERP_TRANSFER'")
                .query(Integer.class)
                .single();
    }

    private String receipts(UUID draftId) {
        return jdbc.sql(
                        "SELECT string_agg(r.handoff_receipt_id || r.status || r.receipt_no, ',' ORDER BY r.handoff_receipt_id) FROM venfit.handoff_receipt r JOIN venfit.draft_version v ON v.draft_version_id = r.draft_version_id WHERE v.draft_id = ?")
                .param(draftId)
                .query(String.class)
                .single();
    }

    private UUID additional(String key, UUID... vendors) throws Exception {
        return UUID.fromString(
                json.readTree(
                                mvc.perform(
                                                post(
                                                                "/api/v1/purchase-request-lines/{id}/erp-transfer-drafts",
                                                                HandoffFixtures.LINE)
                                                        .header("Idempotency-Key", key)
                                                        .contentType(MediaType.APPLICATION_JSON)
                                                        .content(
                                                                json.writeValueAsString(
                                                                        new TransferDrafts
                                                                                .CreateAdditionalDraftRequest(
                                                                                List.of(vendors)))))
                                        .andExpect(status().isOk())
                                        .andReturn()
                                        .getResponse()
                                        .getContentAsString())
                        .path("data")
                        .path("draftId")
                        .asString());
    }

    private String approve(UUID draftId, String key) throws Exception {
        var version = version(draftId);
        return json.readTree(
                        mvc.perform(
                                        post("/api/v1/erp-transfers/{draftId}/approve", draftId)
                                                .header("Idempotency-Key", key)
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .content(
                                                        json.writeValueAsString(
                                                                new Handoffs.ReapproveRequest(
                                                                        (Integer)
                                                                                version.get(
                                                                                        "version_no"),
                                                                        (String)
                                                                                version.get(
                                                                                        "payload_hash")))))
                                .andExpect(status().isAccepted())
                                .andReturn()
                                .getResponse()
                                .getContentAsString())
                .path("data")
                .path("status")
                .asString();
    }

    private Map<String, Object> version(UUID draftId) {
        return jdbc.sql(
                        "SELECT version_no, payload_hash FROM venfit.draft_version WHERE draft_id = ? ORDER BY version_no DESC LIMIT 1")
                .param(draftId)
                .query()
                .singleRow();
    }

    private List<Map<String, Object>> transferAlerts(UUID draftId) {
        return jdbc.sql(
                        """
                        SELECT kind, recipient_emp_no, status, target_ref::text AS target_ref,
                               split_part(event_id, '/', 3) AS result_status
                        FROM venfit.notification
                        WHERE event_id LIKE 'E-10/%' AND target_ref ->> 'draftId' = ?
                        """)
                .param(draftId.toString())
                .query()
                .listOfRows();
    }

    private String bundleStatus(UUID draftId) {
        return jdbc.sql("SELECT status FROM venfit.draft WHERE draft_id = ?")
                .param(draftId)
                .query(String.class)
                .single();
    }
}
