package com.venfit.backend.handoff;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.net.httpserver.HttpServer;
import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.Executions;
import com.venfit.backend.temp.TempCommon;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
class HandoffTests {

    static final String KEY_1 = "00000000000000000000000000000001";
    static final String KEY_2 = "00000000000000000000000000000002";
    static final String KEY_3 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

    static final String HOLD_LINE =
            """
            INSERT INTO venfit.work_record (tenant_id, purchase_request_id, purchase_request_line_id, kind, actor_kind)
            SELECT tenant_id, purchase_request_id, purchase_request_line_id, 'HOLD', 'USER' FROM venfit.purchase_request_line LIMIT 1\
            """;
    private static final String HOLD_REQUEST =
            """
            INSERT INTO venfit.work_record (tenant_id, purchase_request_id, kind, actor_kind)
            SELECT tenant_id, purchase_request_id, 'HOLD', 'USER' FROM venfit.purchase_request LIMIT 1\
            """;

    private static final String LINE_1 = "{\"lineNo\":\"00001\",\"status\":\"Approved\"}";
    private static final String LINE_2 = "{\"lineNo\":\"00002\",\"status\":\"Approved\"}";

    static HttpServer server;
    static final Map<String, Boolean> REGISTERED = new ConcurrentHashMap<>();
    static volatile boolean prReady = true;
    static volatile String prLines;
    static volatile boolean dropOnSend;
    static volatile boolean refuseToken;
    static final AtomicInteger sendCalls = new AtomicInteger();
    static final List<String> sentPayloads = new CopyOnWriteArrayList<>();

    @DynamicPropertySource
    static void adapter(DynamicPropertyRegistry registry) throws Exception {
        JsonMapper mapper = JsonMapper.builder().build();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/erp/v1/suppliers",
                ex -> {
                    String q = ex.getRequestURI().getRawQuery();
                    String code =
                            q != null && q.startsWith("supplierCode=")
                                    ? q.substring("supplierCode=".length())
                                    : "";
                    boolean reg = REGISTERED.getOrDefault(code, true);
                    byte[] bytes =
                            ("{\"data\":{\"supplierCode\":\""
                                            + code
                                            + "\",\"registered\":"
                                            + reg
                                            + ",\"tradable\":"
                                            + reg
                                            + ",\"contactDirectorySupported\":true,\"contacts\":[]}}")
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
                    String cond =
                            prReady
                                    ? "{\"ready\":true}"
                                    : "{\"ready\":false,\"reason\":\"NOT_APPROVED\"}";
                    byte[] bytes =
                            ("{\"data\":{\"prNo\":\"0010001046\",\"status\":\"Approved\",\"lines\":["
                                            + prLines
                                            + "],\"erpCondition\":"
                                            + cond
                                            + "}}")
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
                    sentPayloads.add(reqBody);
                    if (dropOnSend) {
                        ex.close();
                        return;
                    }
                    if (refuseToken) {
                        byte[] refused =
                                "{\"error\":{\"code\":\"AUTH_REQUIRED\"}}"
                                        .getBytes(StandardCharsets.UTF_8);
                        ex.sendResponseHeaders(401, refused.length);
                        ex.getResponseBody().write(refused);
                        ex.close();
                        return;
                    }
                    JsonNode root = mapper.readTree(reqBody);
                    List<Map<String, Object>> results = new ArrayList<>();
                    int seq = 107;
                    for (JsonNode q : root.path("quotes")) {
                        results.add(
                                Map.of(
                                        "transferKey",
                                        q.path("transferKey").asString(),
                                        "supplierCode",
                                        q.path("supplierCode").asString(),
                                        "status",
                                        "RECEIVED",
                                        "receiptNo",
                                        "8000000" + (seq++),
                                        "revision",
                                        1));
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
    @MockitoSpyBean Executions executions;
    @Autowired JdbcClient jdbc;
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;

    @BeforeEach
    void reset() {
        REGISTERED.clear();
        prReady = true;
        prLines = LINE_1;
        dropOnSend = false;
        refuseToken = false;
        sendCalls.set(0);
        sentPayloads.clear();
        TempCommon.user = new CurrentUser("P20101", Set.of(Role.BUYER));
    }

    @AfterEach
    void restore() {
        TempCommon.user = new CurrentUser("P20101", Set.of(Role.BUYER));
    }

    /** 승인이 커밋된 직후, ERP로 보내기 전에 다른 곳에서 바꾼 상황을 만든다. */
    private void afterApproval(Runnable change) {
        doAnswer(
                        call -> {
                            TransactionSynchronizationManager.registerSynchronization(
                                    new TransactionSynchronization() {
                                        @Override
                                        public void afterCommit() {
                                            CompletableFuture.runAsync(change).join();
                                        }
                                    });
                            return call.callRealMethod();
                        })
                .when(executions)
                .start(any());
    }

    @Test
    void a07PayloadNeverContainsSelectionReasonOrRankAndRecordsWorkHistory() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var draft =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);

        String secretReason = "UNIQUE_SELECTION_REASON_MARKER_9981";
        var req =
                new Handoffs.SelectRequest(
                        setup.finalReviewId(),
                        setup.rv14(),
                        secretReason,
                        draft.draftId(),
                        draft.versionNo(),
                        draft.payloadHash());

        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/erp-transfers",
                                        HandoffFixtures.LINE)
                                .header("Idempotency-Key", KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(req)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.approvalId").exists())
                .andExpect(jsonPath("$.data.draftId").value(draft.draftId().toString()))
                .andExpect(jsonPath("$.data.executionId").exists());

        assertThat(sendCalls.get()).isEqualTo(1);
        String sentJson = sentPayloads.getFirst();
        assertThat(sentJson)
                .doesNotContain(secretReason)
                .doesNotContain("selectionReason")
                .doesNotContain("selected")
                .doesNotContain("\"rank\"");

        // 업무 기록 APPROVED, VENDOR_SELECTED가 남고 사유·금액은 detail에 없다.
        var works =
                jdbc.sql(
                                "SELECT kind, detail::text AS detail FROM venfit.work_record WHERE purchase_request_line_id = ?")
                        .param(HandoffFixtures.LINE)
                        .query()
                        .listOfRows();
        assertThat(works)
                .extracting(r -> r.get("kind"))
                .containsExactlyInAnyOrder("VENDOR_SELECTED", "APPROVED");
        for (var w : works) {
            assertThat(w.get("detail").toString())
                    .doesNotContain(secretReason)
                    .doesNotContain("196000");
        }
    }

    @Test
    void concurrentSameKeyNewKeyAndDifferentVendorsSendA07OnceAndSelectOnce() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var draft =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);

        var req1 =
                new Handoffs.SelectRequest(
                        setup.finalReviewId(),
                        setup.rv14(),
                        "최저가 선정",
                        draft.draftId(),
                        draft.versionNo(),
                        draft.payloadHash());
        var reqOtherVendor =
                new Handoffs.SelectRequest(
                        setup.finalReviewId(),
                        setup.rv16(),
                        "다른 업체 선정",
                        draft.draftId(),
                        draft.versionNo(),
                        draft.payloadHash());

        List<CompletableFuture<String>> calls =
                List.of(
                        CompletableFuture.supplyAsync(() ->
                                callOrCode(() ->
                                        handoffs.selectAndApprove(
                                                HandoffFixtures.LINE, KEY_1, req1))),
                        CompletableFuture.supplyAsync(() ->
                                callOrCode(() ->
                                        handoffs.selectAndApprove(
                                                HandoffFixtures.LINE, KEY_1, req1))),
                        CompletableFuture.supplyAsync(() ->
                                callOrCode(() ->
                                        handoffs.selectAndApprove(
                                                HandoffFixtures.LINE, KEY_2, req1))),
                        CompletableFuture.supplyAsync(() ->
                                callOrCode(() ->
                                        handoffs.selectAndApprove(
                                                HandoffFixtures.LINE, KEY_3, reqOtherVendor))));
        List<String> outcomes = calls.stream().map(CompletableFuture::join).toList();

        assertThat(sendCalls.get()).isEqualTo(1);
        int confirmedCount =
                jdbc.sql(
                                "SELECT count(*) FROM venfit.quote_comparison WHERE purchase_request_line_id = ? AND status = 'CONFIRMED'")
                        .param(HandoffFixtures.LINE)
                        .query(Integer.class)
                        .single();
        assertThat(confirmedCount).isEqualTo(1);
        assertThat(outcomes.stream().filter(s -> s.equals("OK")).count()).isGreaterThanOrEqualTo(1);
        assertThat(outcomes.stream().filter(s -> s.equals("ALREADY_SELECTED")).count())
                .isGreaterThanOrEqualTo(2);
    }

    @Test
    void erpNotReadyReturns409AndSavesZeroRows() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var draft =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);
        prReady = false;

        var req =
                new Handoffs.SelectRequest(
                        setup.finalReviewId(),
                        setup.rv14(),
                        "선정 사유",
                        draft.draftId(),
                        draft.versionNo(),
                        draft.payloadHash());
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/erp-transfers",
                                        HandoffFixtures.LINE)
                                .header("Idempotency-Key", KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(req)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ERP_NOT_READY"));

        assertThat(count("quote_comparison WHERE status = 'CONFIRMED'")).isZero();
        assertThat(count("approval")).isZero();
        assertThat(count("execution")).isZero();
        assertThat(count("handoff_receipt")).isZero();
        assertThat(sendCalls.get()).isZero();
    }

    /** 구매요청에 남은 행이 있으면 ready는 true다. 삭제된 행의 견적은 행의 삭제 표시로 막는다. */
    @Test
    void lineDeletedInErpBlocksSelectionAndReapprovalButOtherLinesDoNot() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var draft =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);
        var req =
                new Handoffs.SelectRequest(
                        setup.finalReviewId(),
                        setup.rv14(),
                        "선정 사유",
                        draft.draftId(),
                        draft.versionNo(),
                        draft.payloadHash());

        prLines = LINE_1.replace("}", ",\"deleted\":true}") + "," + LINE_2;
        select(req)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("LINE_CLOSED"));
        prLines = LINE_2; // 응답에 이 행이 없으면 확인하지 못한 것이다.
        select(req)
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("ERP_UNAVAILABLE"));
        assertThat(count("quote_comparison WHERE status = 'CONFIRMED'")).isZero();
        assertThat(count("approval")).isZero();
        assertThat(count("handoff_receipt")).isZero();
        assertThat(sendCalls.get()).isZero();

        jdbc.sql(
                        """
                        UPDATE venfit.quote_comparison
                        SET status = 'CONFIRMED', selected_rfq_vendor_id = ?, selected_quote_id = ?,
                            selection_reason = '선정', selected_by = 'P20101', selected_at = now()
                        WHERE quote_comparison_id = ?\
                        """)
                .params(setup.rv14(), setup.q14(), setup.finalReviewId())
                .update();
        prLines = LINE_1.replace("}", ",\"deleted\":true}") + "," + LINE_2;
        var reapprove = new Handoffs.ReapproveRequest(draft.versionNo(), draft.payloadHash());
        reapprove(draft.draftId(), reapprove)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("LINE_CLOSED"));
        assertThat(count("approval")).isZero();
        assertThat(sendCalls.get()).isZero();

        prLines = LINE_1 + "," + LINE_2.replace("}", ",\"deleted\":true}");
        reapprove(draft.draftId(), reapprove).andExpect(status().isAccepted());
        assertThat(sendCalls.get()).isEqualTo(1);
    }

    /** U-142. 대체 모델이 쓴 비교 설명은 담당자가 재확인해야 선정할 수 있다. */
    @Test
    void fallbackReviewIsAcknowledgedOnceBeforeSelection() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var draft =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);
        jdbc.sql(
                        """
                        WITH t AS (
                            INSERT INTO venfit.task_run (tenant_id, start_kind, event_id, task, status) SELECT tenant_id, 'USER_ACTION', 'fallback', 'FINAL_REVIEW', 'DONE'
                            FROM venfit.quote_comparison WHERE quote_comparison_id = :review RETURNING tenant_id, task_run_id),
                        u AS (
                            INSERT INTO venfit.llm_usage (tenant_id, task_run_id, judgment_name, agent, model_id, model_tier, model_policy_version, region, is_fallback_model, prompt_version,
                                input_hash, status, estimated_cost_usd)
                            SELECT tenant_id, task_run_id, 'comparison', '비교', 'fallback', 'MID', 1, 'local', true, '1', 'x', 'PASS', 0 FROM t RETURNING llm_usage_id)
                        UPDATE venfit.quote_comparison SET llm_usage_id = u.llm_usage_id FROM u WHERE quote_comparison_id = :review\
                        """)
                .param("review", setup.finalReviewId())
                .update();
        var req =
                new Handoffs.SelectRequest(
                        setup.finalReviewId(),
                        setup.rv14(),
                        "최저가",
                        draft.draftId(),
                        draft.versionNo(),
                        draft.payloadHash());

        select(req).andExpect(jsonPath("$.error.code").value("FALLBACK_ACK_REQUIRED"));
        review(setup.finalReviewId())
                .andExpect(jsonPath("$.data.isFallbackModel").value(true))
                .andExpect(jsonPath("$.data.fallbackAckAt").doesNotExist());
        review(setup.comparisonId()).andExpect(status().isNotFound());

        TempCommon.user = new CurrentUser("P99999", Set.of(Role.BUYER));
        acknowledge(setup.finalReviewId()).andExpect(status().isNotFound());
        TempCommon.user = new CurrentUser("P20101", Set.of(Role.OPERATOR));
        acknowledge(setup.finalReviewId()).andExpect(status().isForbidden());
        TempCommon.user = new CurrentUser("P20101", Set.of(Role.BUYER));
        assertThat(count("quote_comparison WHERE fallback_ack_at IS NOT NULL")).isZero();

        String first =
                acknowledge(setup.finalReviewId())
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.fallbackAckBy").value("P20101"))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        assertThat(
                        acknowledge(setup.finalReviewId())
                                .andReturn()
                                .getResponse()
                                .getContentAsString())
                .isEqualTo(first);
        assertThat(count("quote_comparison WHERE fallback_ack_at IS NOT NULL")).isEqualTo(1);
        select(req).andExpect(status().isAccepted());
    }

    private ResultActions acknowledge(UUID quoteComparisonId) throws Exception {
        return mvc.perform(
                post("/api/v1/comparisons/{id}/fallback-review/acknowledge", quoteComparisonId));
    }

    private ResultActions review(UUID quoteComparisonId) throws Exception {
        return mvc.perform(get("/api/v1/final-reviews/{id}", quoteComparisonId));
    }

    private ResultActions select(Handoffs.SelectRequest req) throws Exception {
        return mvc.perform(
                post("/api/v1/purchase-request-lines/{id}/erp-transfers", HandoffFixtures.LINE)
                        .header("Idempotency-Key", KEY_1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(req)));
    }

    private ResultActions reapprove(UUID draftId, Handoffs.ReapproveRequest req) throws Exception {
        return mvc.perform(
                post("/api/v1/erp-transfers/{draftId}/approve", draftId)
                        .header("Idempotency-Key", KEY_1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(req)));
    }

    /** 뒤에 온 회신을 아직 읽지 못했으면 이전 견적을 보내지 않는다(QTE-01). */
    @ParameterizedTest
    @ValueSource(strings = {"REVIEWING", "INCOMPLETE", "분류 전"})
    void unreadNewerReplyBlocksSelectionAndDispatchAndIsExcludedFromDraft(String newerStatus)
            throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var draft =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);
        var body =
                json.writeValueAsString(
                        new Handoffs.SelectRequest(
                                setup.finalReviewId(),
                                setup.rv16(),
                                "사유",
                                draft.draftId(),
                                draft.versionNo(),
                                draft.payloadHash()));
        Runnable reply =
                "분류 전".equals(newerStatus)
                        ? () ->
                                jdbc.sql(
                                                """
                                                INSERT INTO venfit.mail_message (tenant_id, direction, mailbox_id, message_id, rfq_vendor_id, sender, received_at, process_status)
                                                SELECT tenant_id, 'IN', mailbox_id, ?, rfq_vendor_id, sender, received_at + interval '1 second', 'LINKED'
                                                FROM venfit.mail_message WHERE mail_message_id = (SELECT mail_message_id FROM venfit.quote WHERE quote_id = ?)\
                                                """)
                                        .params("<" + UUID.randomUUID() + "@t>", setup.q14())
                                        .update()
                        : () ->
                                jdbc.sql(
                                                """
                                                INSERT INTO venfit.quote (tenant_id, rfq_vendor_id, version_no, relation, mail_message_id, convert_status,
                                                    source_locations, field_status, status, is_latest)
                                                SELECT tenant_id, rfq_vendor_id, 2, 'REVISED', mail_message_id, 'CONVERTED', '{}'::jsonb, '{}'::jsonb, ?, false
                                                FROM venfit.quote WHERE quote_id = ?\
                                                """)
                                        .params(newerStatus, setup.q14())
                                        .update();

        reply.run();
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/erp-transfers",
                                        HandoffFixtures.LINE)
                                .header("Idempotency-Key", KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("REVIEW_VERSION_STALE"));
        assertThat(
                        transferDrafts
                                .prepareForTool(
                                        HandoffFixtures.TOOL_RUN,
                                        HandoffFixtures.LINE,
                                        HandoffFixtures.LINE)
                                .excluded())
                .extracting(
                        TransferDrafts.ExcludedItem::rfqVendorId,
                        TransferDrafts.ExcludedItem::reason)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(setup.rv14(), "NO_VALID_QUOTE"));

        // 승인한 바로 뒤에 회신이 와도 보내지 않는다
        jdbc.sql("DELETE FROM venfit.quote WHERE rfq_vendor_id = ? AND status = ?")
                .params(setup.rv14(), newerStatus)
                .update();
        jdbc.sql(
                        "DELETE FROM venfit.mail_message WHERE rfq_vendor_id = ? AND direction = 'IN' AND reply_type IS NULL")
                .param(setup.rv14())
                .update();
        var again =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);
        afterApproval(reply);
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/erp-transfers",
                                        HandoffFixtures.LINE)
                                .header("Idempotency-Key", KEY_2)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Handoffs.SelectRequest(
                                                        setup.finalReviewId(),
                                                        setup.rv16(),
                                                        "사유",
                                                        again.draftId(),
                                                        again.versionNo(),
                                                        again.payloadHash()))))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("CORRECTION_WAIT"));
        assertThat(sendCalls.get()).isZero();
    }

    @Test
    void newQuoteAfterT22Returns409AndTamperedContentAfterApprovalSendsZeroA07() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var draft =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);

        // 1) T-22 뒤에 V14 새 견적판 도착 -> U-096 409 REVIEW_VERSION_STALE
        UUID q14New =
                HandoffFixtures.insertValidQuote(
                        jdbc,
                        setup.rv14(),
                        "<m-v14-v2@t>",
                        "V14-Q2",
                        new BigDecimal("190000.00"),
                        new BigDecimal("95000.00"),
                        10,
                        OffsetDateTime.now(ZoneOffset.UTC));
        assertThat(q14New).isNotEqualTo(setup.q14());

        var staleReq =
                new Handoffs.SelectRequest(
                        setup.finalReviewId(),
                        setup.rv14(),
                        "사유",
                        draft.draftId(),
                        draft.versionNo(),
                        draft.payloadHash());
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/erp-transfers",
                                        HandoffFixtures.LINE)
                                .header("Idempotency-Key", KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(staleReq)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("REVIEW_VERSION_STALE"));
        assertThat(sendCalls.get()).isZero();

        // 원래 견적판으로 복원 후 승인 뒤 저장된 content 변조 시나리오 검증 -> A-07 0번, REJECTED
        jdbc.sql(
                        "UPDATE venfit.quote SET is_latest = false, status = 'SUPERSEDED' WHERE quote_id = ?")
                .param(q14New)
                .update();
        jdbc.sql("UPDATE venfit.quote SET is_latest = true, status = 'VALID' WHERE quote_id = ?")
                .param(setup.q14())
                .update();
        jdbc.sql("UPDATE venfit.rfq_vendor SET latest_quote_id = ? WHERE rfq_vendor_id = ?")
                .params(setup.q14(), setup.rv14())
                .update();
        jdbc.sql(
                        "UPDATE venfit.quote SET updated_at = created_at - interval '10 minutes' WHERE quote_id = ?")
                .param(setup.q14())
                .update();

        afterApproval(() ->
                jdbc.sql(
                                """
                                UPDATE venfit.draft_version
                                SET content = jsonb_set(content, '{prNo}', '"TAMPERED"')
                                WHERE draft_id = ?\
                                """)
                        .param(draft.draftId())
                        .update());

        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/erp-transfers",
                                        HandoffFixtures.LINE)
                                .header("Idempotency-Key", KEY_2)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(staleReq)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("CORRECTION_WAIT"));

        assertThat(sendCalls.get()).isZero();
        int rejectedCount =
                jdbc.sql("SELECT count(*) FROM venfit.handoff_receipt WHERE status = 'REJECTED'")
                        .query(Integer.class)
                        .single();
        assertThat(rejectedCount).isEqualTo(3);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "UPDATE venfit.purchase_request SET status = 'DELETED', deleted_at = now()",
                HOLD_LINE,
                HOLD_REQUEST
            })
    void requestDeletedOrHeldRightAfterApprovalIsNotSent(String change) throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var draft =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);
        afterApproval(() -> jdbc.sql(change).update());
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
                                                        "사유",
                                                        draft.draftId(),
                                                        draft.versionNo(),
                                                        draft.payloadHash()))))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("CORRECTION_WAIT"));
        assertThat(sendCalls.get()).isZero();
    }

    @Test
    void heldLineIsNotSelectedUntilResumedAndCommonWaitIsNotAHold() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var draft =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);
        var req =
                new Handoffs.SelectRequest(
                        setup.finalReviewId(),
                        setup.rv14(),
                        "사유",
                        draft.draftId(),
                        draft.versionNo(),
                        draft.payloadHash());
        jdbc.sql(HOLD_REQUEST).update();
        // 품목행 재개는 구매요청 전체 보류를 풀지 않는다.
        jdbc.sql(HOLD_LINE.replace("'HOLD'", "'RESUME'")).update();
        assertThat(callOrCode(() -> handoffs.selectAndApprove(HandoffFixtures.LINE, KEY_1, req)))
                .isEqualTo("BUYER_HOLD");
        assertThat(sendCalls.get()).isZero();

        jdbc.sql(HOLD_REQUEST.replace("'HOLD'", "'RESUME'")).update();
        jdbc.sql("UPDATE venfit.purchase_request SET wait_kind = 'RELOGIN'").update();
        assertThat(callOrCode(() -> handoffs.selectAndApprove(HandoffFixtures.LINE, KEY_1, req)))
                .isNotEqualTo("BUYER_HOLD");
        assertThat(sendCalls.get()).isEqualTo(1);
    }

    @Test
    void onlyTransfersChangedSinceTheApprovalNeedAnotherOne() {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var draft =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);
        var lines = List.of(HandoffFixtures.LINE);
        jdbc.sql("UPDATE venfit.quote SET final_amount = final_amount + 1").update();
        // 승인한 적이 없는 묶음
        assertThat(handoffs.changedSinceApproval(lines)).isEmpty();
        jdbc.sql("UPDATE venfit.quote SET final_amount = final_amount - 1").update();

        jdbc.sql(
                        """
                        INSERT INTO venfit.approval (tenant_id, draft_version_id, decision, effect_status, approved_payload_hash, approver_emp_no, decided_at)
                        SELECT tenant_id, draft_version_id, 'APPROVED', 'CONSUMED', payload_hash, 'P20101', now() FROM venfit.draft_version WHERE draft_id = ?\
                        """)
                .param(draft.draftId())
                .update();
        jdbc.sql("UPDATE venfit.draft SET status = 'CORRECTION_WAIT' WHERE draft_id = ?")
                .param(draft.draftId())
                .update();
        assertThat(handoffs.changedSinceApproval(lines)).isEmpty();
        jdbc.sql("UPDATE venfit.quote SET final_amount = final_amount + 1 WHERE rfq_vendor_id = ?")
                .param(setup.rv14())
                .update();
        assertThat(handoffs.changedSinceApproval(lines)).containsExactly(draft.draftId());
    }

    @Test
    void requestWithoutABuyerIsStillReadByTools() throws Exception {
        HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        jdbc.sql("UPDATE venfit.purchase_request SET buyer_emp_no = NULL").update();
        assertThat(
                        transferDrafts
                                .prepareForTool(
                                        HandoffFixtures.TOOL_RUN,
                                        HandoffFixtures.LINE,
                                        HandoffFixtures.LINE)
                                .targets())
                .hasSize(3);
    }

    @Test
    void keyUsedForAnotherLineIsAConflict() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var draft =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);
        jdbc.sql(
                        """
                        INSERT INTO venfit.purchase_request_line SELECT (jsonb_populate_record(l, '{"purchase_request_line_id":"00000000-0000-0000-0000-0000000000ff","line_no":99,"erp_line_ref":"00099"}')).*
                        FROM venfit.purchase_request_line l WHERE purchase_request_line_id = ?\
                        """)
                .param(HandoffFixtures.LINE)
                .update();
        jdbc.sql(
                        """
                        INSERT INTO venfit.draft (tenant_id, purchase_request_line_id, kind, status, current_version_no, context)
                        SELECT tenant_id, '00000000-0000-0000-0000-0000000000ff', kind, 'DONE', 1, jsonb_build_object('lastApproval', jsonb_build_object('requestKey', ?, 'requestHash', 'other'))
                        FROM venfit.draft WHERE draft_id = ?\
                        """)
                .params(KEY_1, draft.draftId())
                .update();
        var req =
                new Handoffs.SelectRequest(
                        setup.finalReviewId(),
                        setup.rv14(),
                        "사유",
                        draft.draftId(),
                        draft.versionNo(),
                        draft.payloadHash());
        assertThat(callOrCode(() -> handoffs.selectAndApprove(HandoffFixtures.LINE, KEY_1, req)))
                .isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(sendCalls.get()).isZero();
    }

    @Test
    void allUnregisteredVendorsCloseWith200AndZeroAdapterSendCalls() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        REGISTERED.put("V14", false);
        REGISTERED.put("V01", false);
        REGISTERED.put("V16", false);

        var draft =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);
        assertThat(draft.targets()).isEmpty();
        assertThat(draft.excluded()).hasSize(3);

        var req =
                new Handoffs.SelectRequest(
                        setup.finalReviewId(),
                        setup.rv14(),
                        "미등록 업체 선정",
                        draft.draftId(),
                        draft.versionNo(),
                        draft.payloadHash());
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/erp-transfers",
                                        HandoffFixtures.LINE)
                                .header("Idempotency-Key", KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(req)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.draftId").value(draft.draftId().toString()))
                .andExpect(jsonPath("$.data.status").value("CLOSED"));

        assertThat(sendCalls.get()).isZero();
        assertThat(count("quote_comparison WHERE status = 'CONFIRMED'")).isEqualTo(1);
        assertThat(count("execution")).isZero();
        assertThat(count("handoff_receipt")).isZero();
        // 끝난 묶음·선정 완료 뒤에 새 묶음을 만들지 않는다
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        transferDrafts.prepareForTool(
                                HandoffFixtures.TOOL_RUN,
                                HandoffFixtures.LINE,
                                HandoffFixtures.LINE))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.ALREADY_SELECTED));
    }

    @Test
    void connectionDropLeavesAllReceiptsUnknownWithoutResending() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var draft =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);
        dropOnSend = true;

        var req =
                new Handoffs.SelectRequest(
                        setup.finalReviewId(),
                        setup.rv14(),
                        "최저가",
                        draft.draftId(),
                        draft.versionNo(),
                        draft.payloadHash());
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/erp-transfers",
                                        HandoffFixtures.LINE)
                                .header("Idempotency-Key", KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(req)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("EXECUTING"));

        assertThat(sendCalls.get()).isEqualTo(1);
        assertThat(count("handoff_receipt WHERE status = 'UNKNOWN'")).isEqualTo(3);
        assertThat(count("execution WHERE status = 'UNKNOWN'")).isEqualTo(1);
    }

    @Test
    void refusedTokenLeavesReceiptsFailedNotUnknown() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var draft =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);
        refuseToken = true;

        var req =
                new Handoffs.SelectRequest(
                        setup.finalReviewId(),
                        setup.rv14(),
                        "최저가",
                        draft.draftId(),
                        draft.versionNo(),
                        draft.payloadHash());
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/erp-transfers",
                                        HandoffFixtures.LINE)
                                .header("Idempotency-Key", KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(req)))
                .andExpect(status().isAccepted());

        assertThat(sendCalls.get()).isEqualTo(2);
        assertThat(count("handoff_receipt WHERE status = 'FAILED'")).isEqualTo(3);
        assertThat(count("execution WHERE status = 'UNKNOWN'")).isZero();
    }

    @Test
    void authChecksForU096Return403ForRequesterAdminAnd404ForOtherBuyer() throws Exception {
        var req =
                new Handoffs.SelectRequest(
                        UUID.randomUUID(), UUID.randomUUID(), "사유", UUID.randomUUID(), 1, "hash");

        TempCommon.user = new CurrentUser("M20101", Set.of(Role.REQUESTER));
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/erp-transfers",
                                        HandoffFixtures.LINE)
                                .header("Idempotency-Key", KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(req)))
                .andExpect(status().isForbidden());

        TempCommon.user = new CurrentUser("A00001", Set.of(Role.ADMIN));
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/erp-transfers",
                                        HandoffFixtures.LINE)
                                .header("Idempotency-Key", KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(req)))
                .andExpect(status().isForbidden());

        TempCommon.user = new CurrentUser("P99999", Set.of(Role.BUYER));
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/erp-transfers",
                                        HandoffFixtures.LINE)
                                .header("Idempotency-Key", KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(req)))
                .andExpect(status().isNotFound());
    }

    @Test
    void u131ReapprovesSelectedDraftWithoutTouchingSelectionAndHandlesReplayConflictAndConcurrency()
            throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var draft =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);

        // 선정 전이면 409 NOT_SELECTED
        var req = new Handoffs.ReapproveRequest(draft.versionNo(), draft.payloadHash());
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/approve", draft.draftId())
                                .header("Idempotency-Key", KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(req)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("NOT_SELECTED"));
        assertThat(sendCalls.get()).isZero();

        // 선정을 확정된 상태로 만든다(선정 결과·VENDOR_SELECTED 1건).
        jdbc.sql(
                        """
                        UPDATE venfit.quote_comparison
                        SET status = 'CONFIRMED', selected_rfq_vendor_id = ?, selected_quote_id = ?,
                            selection_reason = '기존 선정 사유', selected_by = 'P20101', selected_at = now()
                        WHERE quote_comparison_id = ?\
                        """)
                .params(setup.rv14(), setup.q14(), setup.finalReviewId())
                .update();
        jdbc.sql(
                        """
                        INSERT INTO venfit.work_record (tenant_id, purchase_request_id, purchase_request_line_id, kind, actor_kind, actor, target_type, target_id)
                        VALUES (?, ?, ?, 'VENDOR_SELECTED', 'USER', 'P20101', 'QUOTE_COMPARISON', ?)\
                        """)
                .params(
                        HandoffFixtures.TENANT,
                        HandoffFixtures.PR,
                        HandoffFixtures.LINE,
                        setup.finalReviewId())
                .update();

        // 동시에 같은 키 2번 + 다른 키 2번 호출 -> A-07은 딱 1번만 나간다.
        List<CompletableFuture<String>> calls =
                List.of(
                        CompletableFuture.supplyAsync(
                                () -> callReapproveOrCode(draft.draftId(), KEY_1, req)),
                        CompletableFuture.supplyAsync(
                                () -> callReapproveOrCode(draft.draftId(), KEY_1, req)),
                        CompletableFuture.supplyAsync(
                                () -> callReapproveOrCode(draft.draftId(), KEY_2, req)),
                        CompletableFuture.supplyAsync(
                                () -> callReapproveOrCode(draft.draftId(), KEY_3, req)));
        List<String> outcomes = calls.stream().map(CompletableFuture::join).toList();

        assertThat(sendCalls.get()).isEqualTo(1);
        assertThat(outcomes.stream().filter("OK"::equals).count()).isGreaterThanOrEqualTo(1);
        assertThat(
                        outcomes.stream()
                                .filter(s ->
                                        s.equals("TRANSFER_IN_PROGRESS")
                                                || s.equals("ALREADY_COMPLETED"))
                                .count())
                .isGreaterThanOrEqualTo(2);

        // VENDOR_SELECTED는 늘어나지 않고 선정 사유도 그대로다.
        assertThat(count("work_record WHERE kind = 'VENDOR_SELECTED'")).isEqualTo(1);
        assertThat(
                        jdbc.sql(
                                        "SELECT selection_reason FROM venfit.quote_comparison WHERE quote_comparison_id = ?")
                                .param(setup.finalReviewId())
                                .query(String.class)
                                .single())
                .isEqualTo("기존 선정 사유");

        // 같은 키·같은 내용 재호출 -> 202 같은 결과, A-07 추가 호출 없음
        String winner = List.of(KEY_1, KEY_1, KEY_2, KEY_3).get(outcomes.indexOf("OK"));
        String replayBody =
                mvc.perform(
                                post("/api/v1/erp-transfers/{draftId}/approve", draft.draftId())
                                        .header("Idempotency-Key", winner)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(json.writeValueAsString(req)))
                        .andExpect(status().isAccepted())
                        .andExpect(jsonPath("$.data.approvalId").exists())
                        .andExpect(jsonPath("$.data.draftId").value(draft.draftId().toString()))
                        .andExpect(jsonPath("$.data.executionId").exists())
                        .andExpect(jsonPath("$.data.selectedAt").doesNotExist())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        assertThat(json.readTree(replayBody).path("data").path("status").asString()).isNotBlank();
        assertThat(sendCalls.get()).isEqualTo(1);

        // 같은 키·다른 내용 -> 409 IDEMPOTENCY_CONFLICT
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/approve", draft.draftId())
                                .header("Idempotency-Key", winner)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Handoffs.ReapproveRequest(
                                                        draft.versionNo(), "different-hash"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("IDEMPOTENCY_CONFLICT"));
        assertThat(sendCalls.get()).isEqualTo(1);
    }

    @Test
    void u131BlocksStatusErrorsStaleOrTamperedContentUnresolvedOrDuplicateQuoteAndChecksAuth()
            throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var draft =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);
        jdbc.sql(
                        """
                        UPDATE venfit.quote_comparison
                        SET status = 'CONFIRMED', selected_rfq_vendor_id = ?, selected_quote_id = ?,
                            selection_reason = '선정', selected_by = 'P20101', selected_at = now()
                        WHERE quote_comparison_id = ?\
                        """)
                .params(setup.rv14(), setup.q14(), setup.finalReviewId())
                .update();

        // 판·해시 불일치 -> 409 VERSION_MISMATCH
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/approve", draft.draftId())
                                .header("Idempotency-Key", KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Handoffs.ReapproveRequest(
                                                        draft.versionNo() + 1,
                                                        draft.payloadHash()))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("VERSION_MISMATCH"));

        // ERP_NOT_READY -> 409
        prReady = false;
        var validReq = new Handoffs.ReapproveRequest(draft.versionNo(), draft.payloadHash());
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/approve", draft.draftId())
                                .header("Idempotency-Key", KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(validReq)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ERP_NOT_READY"));
        prReady = true;

        // 묶음이 DONE / CLOSED -> 409 ALREADY_COMPLETED, EXECUTING -> 409 TRANSFER_IN_PROGRESS
        jdbc.sql("UPDATE venfit.draft SET status = 'DONE' WHERE draft_id = ?")
                .param(draft.draftId())
                .update();
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/approve", draft.draftId())
                                .header("Idempotency-Key", KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(validReq)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ALREADY_COMPLETED"));

        jdbc.sql("UPDATE venfit.draft SET status = 'EXECUTING' WHERE draft_id = ?")
                .param(draft.draftId())
                .update();
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/approve", draft.draftId())
                                .header("Idempotency-Key", KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(validReq)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("TRANSFER_IN_PROGRESS"));
        jdbc.sql("UPDATE venfit.draft SET status = 'APPROVAL_WAIT' WHERE draft_id = ?")
                .param(draft.draftId())
                .update();

        // 보류 중 -> 409 BUYER_HOLD
        jdbc.sql(HOLD_LINE).update();
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/approve", draft.draftId())
                                .header("Idempotency-Key", KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(validReq)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("BUYER_HOLD"));
        jdbc.sql(HOLD_LINE.replace("'HOLD'", "'RESUME'")).update();

        // 결과를 모르는 이전 접수(UNKNOWN)가 있으면 409 TRANSFER_IN_PROGRESS, A-07 0건
        UUID prevDraftId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.draft (tenant_id, kind, purchase_request_line_id, status, current_version_no, quote_comparison_id)
                                VALUES (?, 'ERP_TRANSFER', ?, 'CLOSED', 1, ?) RETURNING draft_id\
                                """)
                        .params(HandoffFixtures.TENANT, HandoffFixtures.LINE, setup.finalReviewId())
                        .query(UUID.class)
                        .single();
        UUID prevDvId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.draft_version (tenant_id, draft_id, version_no, content, payload_hash)
                                VALUES (?, ?, 1, '{}'::jsonb, 'h') RETURNING draft_version_id\
                                """)
                        .params(HandoffFixtures.TENANT, prevDraftId)
                        .query(UUID.class)
                        .single();
        UUID prevExecId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.execution (tenant_id, action, target_type, target_id, request_key, payload_hash, status, started_at, actor)
                                VALUES (?, 'ERP_QUOTE_TRANSFER', 'DRAFT_VERSION', ?, 'prev-k', 'h', 'UNKNOWN', now(), 'P20101') RETURNING execution_id\
                                """)
                        .params(HandoffFixtures.TENANT, prevDvId)
                        .query(UUID.class)
                        .single();
        UUID prevReceiptId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.handoff_receipt (tenant_id, draft_version_id, rfq_vendor_id, quote_id, execution_id, status)
                                VALUES (?, ?, ?, ?, ?, 'UNKNOWN') RETURNING handoff_receipt_id\
                                """)
                        .params(
                                HandoffFixtures.TENANT,
                                prevDvId,
                                setup.rv14(),
                                setup.q14(),
                                prevExecId)
                        .query(UUID.class)
                        .single();

        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/approve", draft.draftId())
                                .header("Idempotency-Key", KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(validReq)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("TRANSFER_IN_PROGRESS"));

        // 같은 견적이 이미 접수·일치(RECEIVED, matched=true)이면 409 ALREADY_COMPLETED, A-07 0건
        jdbc.sql(
                        "UPDATE venfit.handoff_receipt SET status = 'RECEIVED', matched = true, receipt_no = 'R-1' WHERE handoff_receipt_id = ?")
                .param(prevReceiptId)
                .update();
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/approve", draft.draftId())
                                .header("Idempotency-Key", KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(validReq)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ALREADY_COMPLETED"));
        jdbc.sql("DELETE FROM venfit.handoff_receipt WHERE handoff_receipt_id = ?")
                .param(prevReceiptId)
                .update();

        // 최신 유효 견적이 아니면 409 VERSION_MISMATCH
        UUID q14New =
                HandoffFixtures.insertValidQuote(
                        jdbc,
                        setup.rv14(),
                        "<m-v14-u131@t>",
                        "V14-Q2",
                        new BigDecimal("190000.00"),
                        new BigDecimal("95000.00"),
                        10,
                        OffsetDateTime.now(ZoneOffset.UTC));
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/approve", draft.draftId())
                                .header("Idempotency-Key", KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(validReq)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("VERSION_MISMATCH"));
        // 원래 견적으로 복원
        jdbc.sql(
                        "UPDATE venfit.quote SET is_latest = false, status = 'SUPERSEDED' WHERE quote_id = ?")
                .param(q14New)
                .update();
        jdbc.sql("UPDATE venfit.quote SET is_latest = true, status = 'VALID' WHERE quote_id = ?")
                .param(setup.q14())
                .update();
        jdbc.sql("UPDATE venfit.rfq_vendor SET latest_quote_id = ? WHERE rfq_vendor_id = ?")
                .params(setup.q14(), setup.rv14())
                .update();

        // 권한: REQUESTER 403, 다른 BUYER 404, 미로그인 401
        TempCommon.user = new CurrentUser("M20101", Set.of(Role.REQUESTER));
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/approve", draft.draftId())
                                .header("Idempotency-Key", KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(validReq)))
                .andExpect(status().isForbidden());

        TempCommon.user = new CurrentUser("P99999", Set.of(Role.BUYER));
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/approve", draft.draftId())
                                .header("Idempotency-Key", KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(validReq)))
                .andExpect(status().isNotFound());

        TempCommon.user = null;
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/approve", draft.draftId())
                                .header("Idempotency-Key", KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(validReq)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("AUTH_REQUIRED"));
        TempCommon.user = new CurrentUser("P20101", Set.of(Role.BUYER));

        // 승인 직후 저장 내용 변조 -> A-07 0건, CORRECTION_WAIT
        // 담당자가 뺀 업체도 있어, 거절된 접수와 집계할 접수가 다르다.
        afterApproval(() -> {
            jdbc.sql(
                            """
                            UPDATE venfit.draft_version
                            SET content = jsonb_set(content, '{prNo}', '"TAMPERED"')
                            WHERE draft_id = ?\
                            """)
                    .param(draft.draftId())
                    .update();
            jdbc.sql(
                            """
                            UPDATE venfit.draft
                            SET context = jsonb_set(context, '{excluded}', jsonb_build_array(
                                jsonb_build_object('rfqVendorId', ?::text, 'reason', '담당자 제외', 'byBuyer', true)))
                            WHERE draft_id = ?\
                            """)
                    .params(setup.rv01().toString(), draft.draftId())
                    .update();
        });
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/approve", draft.draftId())
                                .header("Idempotency-Key", KEY_2)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(validReq)))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("CORRECTION_WAIT"));
        assertThat(sendCalls.get()).isZero();
        // 뒤늦게 다시 집계해도 같은 결과는 한 번만 알린다.
        handoffs.rollupStatuses(draft.draftId(), null, null, null, HandoffFixtures.TENANT);
        assertThat(
                        jdbc.sql(
                                        """
                                        SELECT count(*) FROM venfit.notification
                                        WHERE event_id LIKE 'E-10/%' AND kind = 'HUMAN_REVIEW' AND target_ref ->> 'draftId' = ?
                                        """)
                                .param(draft.draftId().toString())
                                .query(Integer.class)
                                .single())
                .isEqualTo(1);
    }

    @Test
    void u131WithEmptyTargetsReturns422NoTargetSelected() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        REGISTERED.put("V14", false);
        REGISTERED.put("V01", false);
        REGISTERED.put("V16", false);
        var draft =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);
        jdbc.sql(
                        """
                        UPDATE venfit.quote_comparison
                        SET status = 'CONFIRMED', selected_rfq_vendor_id = ?, selected_quote_id = ?,
                            selection_reason = '선정', selected_by = 'P20101', selected_at = now()
                        WHERE quote_comparison_id = ?\
                        """)
                .params(setup.rv14(), setup.q14(), setup.finalReviewId())
                .update();

        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/approve", draft.draftId())
                                .header("Idempotency-Key", KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Handoffs.ReapproveRequest(
                                                        draft.versionNo(), draft.payloadHash()))))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("NO_TARGET_SELECTED"));
        assertThat(sendCalls.get()).isZero();
    }

    private String callReapproveOrCode(UUID draftId, String key, Handoffs.ReapproveRequest req) {
        try {
            handoffs.reapprove(draftId, key, req);
            return "OK";
        } catch (ApiException e) {
            return e.code().name();
        } catch (Exception e) {
            return e.getClass().getSimpleName();
        }
    }

    @Test
    void
            u099RevokesRejectedOrUnstartedApprovalRecordsRequestWhenInProgressAndHandlesErrorsAndConcurrency()
                    throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var draft =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);

        // 사유 누락 -> 422 REASON_REQUIRED
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/revoke", draft.draftId())
                                .header("Idempotency-Key", "00000000000000000000000000000101")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"reason\":\"   \"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("REASON_REQUIRED"));

        // 승인 전(APPROVAL_WAIT) -> 404
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/revoke", draft.draftId())
                                .header("Idempotency-Key", "00000000000000000000000000000102")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"reason\":\"사유\"}"))
                .andExpect(status().isNotFound());

        // 전송 중 응답 유실(UNKNOWN) -> 승인 note와 work_record(STATUS_CHANGED, revoke_requested=true)만 남기고
        // 409 TRANSFER_IN_PROGRESS
        dropOnSend = true;
        var sent =
                handoffs.selectAndApprove(
                        HandoffFixtures.LINE,
                        KEY_1,
                        new Handoffs.SelectRequest(
                                setup.finalReviewId(),
                                setup.rv14(),
                                "선정",
                                draft.draftId(),
                                draft.versionNo(),
                                draft.payloadHash()));
        assertThat(sent.status()).isEqualTo("EXECUTING");

        String inProgressReason = "긴급 단가 재검토 요청";
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/revoke", draft.draftId())
                                .header("Idempotency-Key", "00000000000000000000000000000103")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"reason\":\"" + inProgressReason + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("TRANSFER_IN_PROGRESS"));

        String noteSaved =
                jdbc.sql("SELECT note FROM venfit.approval WHERE approval_id = ?")
                        .param(sent.approvalId())
                        .query(String.class)
                        .single();
        assertThat(noteSaved).isEqualTo(inProgressReason);
        String detailSaved =
                jdbc.sql(
                                """
                                SELECT detail::text FROM venfit.work_record
                                WHERE kind = 'STATUS_CHANGED' AND target_type = 'APPROVAL' AND target_id = ?\
                                """)
                        .param(sent.approvalId())
                        .query(String.class)
                        .single();
        assertThat(detailSaved)
                .contains("\"revoke_requested\"")
                .contains("true")
                .doesNotContain(inProgressReason);

        // 실행이 SUCCEEDED이면 409 ALREADY_COMPLETED
        jdbc.sql("UPDATE venfit.execution SET status = 'SUCCEEDED' WHERE execution_id = ?")
                .param(sent.executionId())
                .update();
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/revoke", draft.draftId())
                                .header("Idempotency-Key", "00000000000000000000000000000104")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"reason\":\"취소\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ALREADY_COMPLETED"));

        // 실행이 REJECTED이고 묶음이 CORRECTION_WAIT면 철회 가능(동시 2번 호출 -> WITHDRAWN 1행만 생성, 같은 approvalId 반환)
        jdbc.sql("UPDATE venfit.handoff_receipt SET status = 'REJECTED' WHERE execution_id = ?")
                .param(sent.executionId())
                .update();
        jdbc.sql("UPDATE venfit.execution SET status = 'REJECTED' WHERE execution_id = ?")
                .param(sent.executionId())
                .update();
        jdbc.sql("UPDATE venfit.draft SET status = 'CORRECTION_WAIT' WHERE draft_id = ?")
                .param(draft.draftId())
                .update();

        var revReq = new Handoffs.RevokeRequest("재검토 후 재전송 예정");
        List<CompletableFuture<UUID>> concurrent =
                List.of(
                        CompletableFuture.supplyAsync(() ->
                                handoffs.revokeForBuyer(
                                                draft.draftId(),
                                                "00000000000000000000000000000108",
                                                revReq)
                                        .approvalId()),
                        CompletableFuture.supplyAsync(() ->
                                handoffs.revokeForBuyer(
                                                draft.draftId(),
                                                "00000000000000000000000000000109",
                                                revReq)
                                        .approvalId()));
        List<UUID> ids = concurrent.stream().map(CompletableFuture::join).toList();
        assertThat(ids.get(0)).isEqualTo(ids.get(1));
        assertThat(count("approval WHERE decision = 'WITHDRAWN'")).isEqualTo(1);

        // 원래 승인 effect_status=VOID, 새 행 WITHDRAWN/VOID/prev_approval_id/note, 묶음 상태는
        // CORRECTION_WAIT 유지
        assertThat(
                        jdbc.sql("SELECT effect_status FROM venfit.approval WHERE approval_id = ?")
                                .param(sent.approvalId())
                                .query(String.class)
                                .single())
                .isEqualTo("VOID");
        var withdrawnRow =
                jdbc.sql(
                                "SELECT decision, effect_status, prev_approval_id, note FROM venfit.approval WHERE approval_id = ?")
                        .param(ids.get(0))
                        .query()
                        .singleRow();
        assertThat(withdrawnRow.get("decision")).isEqualTo("WITHDRAWN");
        assertThat(withdrawnRow.get("effect_status")).isEqualTo("VOID");
        assertThat(withdrawnRow.get("prev_approval_id")).isEqualTo(sent.approvalId());
        assertThat(withdrawnRow.get("note")).isEqualTo("재검토 후 재전송 예정");
        assertThat(
                        jdbc.sql("SELECT status FROM venfit.draft WHERE draft_id = ?")
                                .param(draft.draftId())
                                .query(String.class)
                                .single())
                .isEqualTo("CORRECTION_WAIT");

        // 다시 불러도 처음 결과 반환
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/revoke", draft.draftId())
                                .header("Idempotency-Key", "00000000000000000000000000000105")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"reason\":\"다른 사유\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.approvalId").value(ids.get(0).toString()))
                .andExpect(jsonPath("$.data.decision").value("WITHDRAWN"));

        // DONE 묶음은 409 ALREADY_COMPLETED
        jdbc.sql("UPDATE venfit.draft SET status = 'DONE' WHERE draft_id = ?")
                .param(draft.draftId())
                .update();
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/revoke", draft.draftId())
                                .header("Idempotency-Key", "00000000000000000000000000000106")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"reason\":\"취소\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ALREADY_COMPLETED"));

        // 권한 확인: 다른 BUYER 404, REQUESTER/ADMIN 403
        TempCommon.user = new CurrentUser("P99999", Set.of(Role.BUYER));
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/revoke", draft.draftId())
                                .header("Idempotency-Key", "00000000000000000000000000000107")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"reason\":\"취소\"}"))
                .andExpect(status().isNotFound());

        TempCommon.user = new CurrentUser("M20101", Set.of(Role.REQUESTER));
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/revoke", draft.draftId())
                                .header("Idempotency-Key", "00000000000000000000000000000107")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"reason\":\"취소\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void u131BlocksMissingOrMismatchedPreviousAcrossDraftsBeforeSaveAndBeforeDispatch()
            throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var draft =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);
        jdbc.sql(
                        """
                        UPDATE venfit.quote_comparison
                        SET status = 'CONFIRMED', selected_rfq_vendor_id = ?, selected_quote_id = ?,
                            selection_reason = '선정', selected_by = 'P20101', selected_at = now()
                        WHERE quote_comparison_id = ?\
                        """)
                .params(setup.rv14(), setup.q14(), setup.finalReviewId())
                .update();

        // 이전 다른 묶음에 V14의 RECEIVED 접수가 있는데, 현재 묶음은 새 견적(q14v2)을 previous 없이 보내려 한다.
        UUID q14New =
                HandoffFixtures.insertValidQuote(
                        jdbc,
                        setup.rv14(),
                        "<m-v14-prev-guard@t>",
                        "V14-Q2",
                        new BigDecimal("190000.00"),
                        new BigDecimal("95000.00"),
                        9,
                        OffsetDateTime.now(ZoneOffset.UTC));
        // 새 판(v2)은 아직 접수 이력 없이 만들어졌다고 가정(previous 없음).
        var v2NoPrev =
                transferDrafts.patchForBuyer(
                        draft.draftId(),
                        draft.payloadHash(),
                        new TransferDrafts.PatchDraftRequest(List.of()));

        // 다른 묶음(이전 묶음)에 V14의 옛 견적(setup.q14()) RECEIVED 접수 이력을 넣는다.
        UUID otherDraft =
                jdbc.sql(
                                """
                                INSERT INTO venfit.draft (tenant_id, kind, purchase_request_line_id, status, current_version_no, quote_comparison_id)
                                VALUES (?, 'ERP_TRANSFER', ?, 'DONE', 1, ?) RETURNING draft_id\
                                """)
                        .params(HandoffFixtures.TENANT, HandoffFixtures.LINE, setup.finalReviewId())
                        .query(UUID.class)
                        .single();
        UUID otherDv =
                jdbc.sql(
                                """
                                INSERT INTO venfit.draft_version (tenant_id, draft_id, version_no, content, payload_hash)
                                VALUES (?, ?, 1, '{}'::jsonb, 'h-other') RETURNING draft_version_id\
                                """)
                        .params(HandoffFixtures.TENANT, otherDraft)
                        .query(UUID.class)
                        .single();
        UUID otherExec =
                jdbc.sql(
                                """
                                INSERT INTO venfit.execution (tenant_id, action, target_type, target_id, request_key, payload_hash, status, started_at, actor)
                                VALUES (?, 'ERP_QUOTE_TRANSFER', 'DRAFT_VERSION', ?, 'other-k', 'h-other', 'SUCCEEDED', now(), 'P20101')
                                RETURNING execution_id\
                                """)
                        .params(HandoffFixtures.TENANT, otherDv)
                        .query(UUID.class)
                        .single();
        UUID prevRecId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.handoff_receipt (tenant_id, draft_version_id, rfq_vendor_id, quote_id, execution_id, status, receipt_no, erp_revision, matched)
                                VALUES (?, ?, ?, ?, ?, 'RECEIVED', '8000000501', 1, true) RETURNING handoff_receipt_id\
                                """)
                        .params(
                                HandoffFixtures.TENANT,
                                otherDv,
                                setup.rv14(),
                                setup.q14(),
                                otherExec)
                        .query(UUID.class)
                        .single();

        // 1) 저장 전 검사: previous 누락 -> 409 REVIEW_VERSION_STALE, A-07 0건
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/approve", draft.draftId())
                                .header("Idempotency-Key", KEY_1)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Handoffs.ReapproveRequest(
                                                        v2NoPrev.versionNo(),
                                                        v2NoPrev.payloadHash()))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("REVIEW_VERSION_STALE"));
        assertThat(sendCalls.get()).isZero();

        // 2) A-07 직전 검사: 승인 시점에는 previous가 일치했으나 직후 더 최신 RECEIVED 접수가 생기면 A-07 0건 +
        // CORRECTION_WAIT(REVIEW_VERSION_STALE)
        var v3WithPrev =
                transferDrafts.patchForBuyer(
                        draft.draftId(),
                        v2NoPrev.payloadHash(),
                        new TransferDrafts.PatchDraftRequest(List.of()));
        afterApproval(() ->
                jdbc.sql(
                                """
                                UPDATE venfit.handoff_receipt SET erp_revision = 2 WHERE handoff_receipt_id = ?\
                                """)
                        .param(prevRecId)
                        .update());
        mvc.perform(
                        post("/api/v1/erp-transfers/{draftId}/approve", draft.draftId())
                                .header("Idempotency-Key", KEY_2)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new Handoffs.ReapproveRequest(
                                                        v3WithPrev.versionNo(),
                                                        v3WithPrev.payloadHash()))))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("CORRECTION_WAIT"));
        assertThat(sendCalls.get()).isZero();
        assertThat(q14New).isNotNull();
    }

    private String callOrCode(java.util.concurrent.Callable<Handoffs.SelectOutcome> fn) {
        try {
            fn.call();
            return "OK";
        } catch (ApiException e) {
            return e.code().name();
        } catch (Exception e) {
            return e.getClass().getSimpleName();
        }
    }

    private int count(String expr) {
        return jdbc.sql("SELECT count(*) FROM venfit." + expr).query(Integer.class).single();
    }
}
