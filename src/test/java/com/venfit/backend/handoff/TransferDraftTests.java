package com.venfit.backend.handoff;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.net.httpserver.HttpServer;
import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.temp.TempCommon;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
class TransferDraftTests {

    static HttpServer server;
    static final Map<String, Boolean> REGISTERED = new ConcurrentHashMap<>();
    static final Map<String, String> SUPPLIERS_BY_NUMBER = new ConcurrentHashMap<>();
    static volatile boolean failSupplierLookup;
    static volatile boolean failPrLookup;
    static volatile boolean prReady = true;
    static volatile boolean lineDeleted;
    static volatile boolean requireRfqNo = true;
    static volatile String omitPreflight;
    static final AtomicInteger preflightCalls = new AtomicInteger();
    static final AtomicInteger supplierCalls = new AtomicInteger();
    static volatile Runnable onSupplierLookup;

    @DynamicPropertySource
    static void adapter(DynamicPropertyRegistry registry) throws Exception {
        JsonMapper mapper = JsonMapper.builder().build();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(
                Executors.newCachedThreadPool(r -> {
                    Thread t = new Thread(r);
                    t.setDaemon(true);
                    return t;
                }));
        server.createContext(
                "/erp/v1/suppliers",
                ex -> {
                    supplierCalls.incrementAndGet();
                    Runnable hook = onSupplierLookup;
                    if (hook != null) {
                        onSupplierLookup = null;
                        hook.run();
                    }
                    if (failSupplierLookup) {
                        byte[] err =
                                "{\"error\":{\"code\":\"ERP_UNAVAILABLE\",\"message\":\"ERP 장애\",\"details\":[],\"traceId\":\"\"}}"
                                        .getBytes(StandardCharsets.UTF_8);
                        ex.getResponseHeaders().add("Content-Type", "application/json");
                        ex.sendResponseHeaders(503, err.length);
                        ex.getResponseBody().write(err);
                        ex.close();
                        return;
                    }
                    String q = ex.getRequestURI().getRawQuery();
                    String path = ex.getRequestURI().getPath();
                    String code =
                            path.startsWith("/erp/v1/suppliers/")
                                    ? SUPPLIERS_BY_NUMBER.getOrDefault(
                                            path.substring("/erp/v1/suppliers/".length()), "")
                                    : q != null && q.startsWith("supplierCode=")
                                            ? q.substring("supplierCode=".length())
                                            : "";
                    boolean reg = !code.isEmpty() && REGISTERED.getOrDefault(code, true);
                    String body =
                            "{\"data\":{\"supplierCode\":\""
                                    + code
                                    + "\",\"registered\":"
                                    + reg
                                    + ",\"tradable\":"
                                    + reg
                                    + ",\"contactDirectorySupported\":true,\"contacts\":[]}}";
                    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().add("Content-Type", "application/json");
                    ex.sendResponseHeaders(200, bytes.length);
                    ex.getResponseBody().write(bytes);
                    ex.close();
                });
        server.createContext(
                "/erp/v1/quotations/preflight",
                ex -> {
                    preflightCalls.incrementAndGet();
                    String reqBody =
                            new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    JsonNode root = mapper.readTree(reqBody);
                    List<Map<String, Object>> results = new ArrayList<>();
                    for (JsonNode q : root.path("quotes")) {
                        String code = q.path("supplierCode").asString();
                        if (code.equals(omitPreflight)) {
                            continue;
                        }
                        String rfqNo =
                                q.path("rfqNo").isNull() || q.path("rfqNo").isMissingNode()
                                        ? null
                                        : q.path("rfqNo").asString();
                        boolean eligible = !requireRfqNo || (rfqNo != null && !rfqNo.isBlank());
                        results.add(
                                eligible
                                        ? Map.of("supplierCode", code, "eligible", true)
                                        : Map.of(
                                                "supplierCode",
                                                code,
                                                "eligible",
                                                false,
                                                "reason",
                                                "RFQ_NOT_PUBLISHED"));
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
                    if (failPrLookup) {
                        byte[] err =
                                "{\"error\":{\"code\":\"ERP_UNAVAILABLE\",\"message\":\"ERP 장애\",\"details\":[],\"traceId\":\"\"}}"
                                        .getBytes(StandardCharsets.UTF_8);
                        ex.getResponseHeaders().add("Content-Type", "application/json");
                        ex.sendResponseHeaders(503, err.length);
                        ex.getResponseBody().write(err);
                        ex.close();
                        return;
                    }
                    String status = prReady ? "Approved" : "Awaiting Approval";
                    String cond =
                            prReady
                                    ? "{\"ready\":true}"
                                    : "{\"ready\":false,\"reason\":\"NOT_APPROVED\"}";
                    String body =
                            "{\"data\":{\"prNo\":\"0010001046\",\"lines\":[{\"lineNo\":\"00001\",\"status\":\""
                                    + status
                                    + "\",\"deleted\":"
                                    + lineDeleted
                                    + "}],\"erpCondition\":"
                                    + cond
                                    + "}}";
                    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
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
    @Autowired JdbcClient jdbc;
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;

    @BeforeEach
    void reset() {
        REGISTERED.clear();
        SUPPLIERS_BY_NUMBER.clear();
        failSupplierLookup = false;
        failPrLookup = false;
        prReady = true;
        lineDeleted = false;
        requireRfqNo = true;
        omitPreflight = null;
        preflightCalls.set(0);
        supplierCalls.set(0);
        onSupplierLookup = null;
        TempCommon.user = new CurrentUser("P20101", Set.of(Role.BUYER));
    }

    @Test
    void t22BuildsDraftWithCanonicalHashExclusionsOptionalFiltersAndVersioning() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        // V14: 견적번호 15자(원문 그대로 어댑터로 전달) + 단가 원 단위 미만(98000.50 -> 제외)
        jdbc.sql(
                        "UPDATE venfit.quote SET vendor_quote_no = 'LONG-QUOTE-1234', unit_price = ? WHERE quote_id = ?")
                .params(new BigDecimal("98000.50"), setup.q14())
                .update();
        // V01: A-05 미등록 -> excluded(ERP_UNREGISTERED)
        REGISTERED.put("V01", false);
        // V16: erp_rfq_no 없음 -> preflight 판정 excluded(RFQ_NOT_PUBLISHED)
        jdbc.sql("UPDATE venfit.rfq_vendor SET erp_rfq_no = NULL WHERE rfq_vendor_id = ?")
                .param(setup.rv16())
                .update();

        String res1 =
                mvc.perform(
                                post(
                                                "/tools/v1/purchase-request-lines/{id}/erp-transfer-drafts",
                                                HandoffFixtures.LINE)
                                        .header("X-Pr-Line-Id", HandoffFixtures.LINE.toString()))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.versionNo").value(1))
                        .andExpect(jsonPath("$.data.targets.length()").value(1))
                        .andExpect(jsonPath("$.data.targets[0].erpVendorCode").value("V14"))
                        .andExpect(jsonPath("$.data.excluded.length()").value(2))
                        .andExpect(jsonPath("$.data.excluded[0].reason").value("ERP_UNREGISTERED"))
                        .andExpect(jsonPath("$.data.excluded[1].reason").value("RFQ_NOT_PUBLISHED"))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        // 후보 견적 전체에 대해 preflight는 단 1회 배치 호출한다(N+1 금지).
        assertThat(preflightCalls.get()).isEqualTo(1);

        String draftId = json.readTree(res1).path("data").path("draftId").asString();
        String hash1 = json.readTree(res1).path("data").path("payloadHash").asString();
        assertThat(hash1).hasSize(64);

        // draft_version.content에 긴 견적번호는 원문 유지되고, 순위·선정·사유·원 미만 단가는 없다.
        String contentText =
                jdbc.sql(
                                "SELECT content::text FROM venfit.draft_version WHERE draft_id = ? AND version_no = 1")
                        .param(UUID.fromString(draftId))
                        .query(String.class)
                        .single();
        assertThat(contentText)
                .contains("LONG-QUOTE-1234")
                .doesNotContain("98000.50")
                .doesNotContain("rank")
                .doesNotContain("selectionReason");

        // 같은 내용으로 다시 부르면 같은 버전(v1) 반환
        mvc.perform(
                        post(
                                        "/tools/v1/purchase-request-lines/{id}/erp-transfer-drafts",
                                        HandoffFixtures.LINE)
                                .header("X-Pr-Line-Id", HandoffFixtures.LINE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.draftId").value(draftId))
                .andExpect(jsonPath("$.data.versionNo").value(1))
                .andExpect(jsonPath("$.data.payloadHash").value(hash1));

        // V16에 erp_rfq_no가 채워지면 새 버전(v2) 생성
        jdbc.sql("UPDATE venfit.rfq_vendor SET erp_rfq_no = '7000000109' WHERE rfq_vendor_id = ?")
                .param(setup.rv16())
                .update();
        mvc.perform(
                        post(
                                        "/tools/v1/purchase-request-lines/{id}/erp-transfer-drafts",
                                        HandoffFixtures.LINE)
                                .header("X-Pr-Line-Id", HandoffFixtures.LINE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.draftId").value(draftId))
                .andExpect(jsonPath("$.data.versionNo").value(2))
                .andExpect(jsonPath("$.data.targets.length()").value(2));

        // 이미 전송을 시작한 상태(EXECUTING)면 409 TRANSFER_IN_PROGRESS
        jdbc.sql("UPDATE venfit.draft SET status = 'EXECUTING' WHERE draft_id = ?")
                .param(UUID.fromString(draftId))
                .update();
        mvc.perform(
                        post(
                                        "/tools/v1/purchase-request-lines/{id}/erp-transfer-drafts",
                                        HandoffFixtures.LINE)
                                .header("X-Pr-Line-Id", HandoffFixtures.LINE))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("TRANSFER_IN_PROGRESS"));
    }

    @Test
    void supplierLookupFailureReturns503InsteadOfUnregistered() throws Exception {
        HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        failSupplierLookup = true;

        mvc.perform(
                        post(
                                        "/tools/v1/purchase-request-lines/{id}/erp-transfer-drafts",
                                        HandoffFixtures.LINE)
                                .header("X-Pr-Line-Id", HandoffFixtures.LINE))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("ERP_UNAVAILABLE"));
    }

    @Test
    void u095ReturnsTargetsErpConditionAndHandles404And503AndAuth() throws Exception {
        HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);

        // 묶음이 없으면 404
        mvc.perform(
                        get(
                                "/api/v1/purchase-request-lines/{id}/erp-transfer-targets",
                                HandoffFixtures.LINE))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));

        mvc.perform(
                        post(
                                        "/tools/v1/purchase-request-lines/{id}/erp-transfer-drafts",
                                        HandoffFixtures.LINE)
                                .header("X-Pr-Line-Id", HandoffFixtures.LINE))
                .andExpect(status().isOk());

        prReady = false;
        mvc.perform(
                        get(
                                "/api/v1/purchase-request-lines/{id}/erp-transfer-targets",
                                HandoffFixtures.LINE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.erpCondition.ready").value(false))
                .andExpect(jsonPath("$.data.erpCondition.reason").value("NOT_APPROVED"))
                .andExpect(jsonPath("$.data.erpCondition.erpStatus").value("Awaiting Approval"))
                .andExpect(jsonPath("$.data.targets.length()").value(3));

        // 구매요청은 준비됐어도 이 행이 ERP에서 삭제됐으면 보낼 수 없다.
        prReady = true;
        lineDeleted = true;
        mvc.perform(
                        get(
                                "/api/v1/purchase-request-lines/{id}/erp-transfer-targets",
                                HandoffFixtures.LINE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.erpCondition.ready").value(false))
                .andExpect(jsonPath("$.data.erpCondition.reason").value("DELETED"));

        // A-03 실패 -> 503
        failPrLookup = true;
        mvc.perform(
                        get(
                                "/api/v1/purchase-request-lines/{id}/erp-transfer-targets",
                                HandoffFixtures.LINE))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("ERP_UNAVAILABLE"));
        failPrLookup = false;

        // 권한 확인: 다른 담당자 404, 요청자·관리자 403
        TempCommon.user = new CurrentUser("P99999", Set.of(Role.BUYER));
        mvc.perform(
                        get(
                                "/api/v1/purchase-request-lines/{id}/erp-transfer-targets",
                                HandoffFixtures.LINE))
                .andExpect(status().isNotFound());

        TempCommon.user = new CurrentUser("M20101", Set.of(Role.REQUESTER));
        mvc.perform(
                        get(
                                "/api/v1/purchase-request-lines/{id}/erp-transfer-targets",
                                HandoffFixtures.LINE))
                .andExpect(status().isForbidden());

        TempCommon.user = new CurrentUser("A00001", Set.of(Role.ADMIN));
        mvc.perform(
                        get(
                                "/api/v1/purchase-request-lines/{id}/erp-transfer-targets",
                                HandoffFixtures.LINE))
                .andExpect(status().isForbidden());
    }

    @Test
    void u129PatchesExclusionsPreservesAcrossT22RestoresOnEmptyChecksErrorsAuthAndConcurrency()
            throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var v1 =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);

        // If-Match 불일치 -> 409 VERSION_MISMATCH
        var excludeV01 =
                new TransferDrafts.PatchDraftRequest(
                        List.of(new TransferDrafts.BuyerExclusion(setup.rv01(), "거래 조건 재검토")));
        mvc.perform(
                        patch("/api/v1/erp-transfers/{draftId}", v1.draftId())
                                .header("If-Match", "wrong-hash")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(excludeV01)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("VERSION_MISMATCH"));

        // 사유 공백 -> 422 REASON_REQUIRED
        mvc.perform(
                        patch("/api/v1/erp-transfers/{draftId}", v1.draftId())
                                .header("If-Match", v1.payloadHash())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new TransferDrafts.PatchDraftRequest(
                                                        List.of(
                                                                new TransferDrafts.BuyerExclusion(
                                                                        setup.rv01(), "   "))))))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("REASON_REQUIRED"));

        // 중복 업체 / 이 RFQ에 없는 업체 -> 422 VALIDATION_FAILED
        mvc.perform(
                        patch("/api/v1/erp-transfers/{draftId}", v1.draftId())
                                .header("If-Match", v1.payloadHash())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new TransferDrafts.PatchDraftRequest(
                                                        List.of(
                                                                new TransferDrafts.BuyerExclusion(
                                                                        setup.rv01(), "사유1"),
                                                                new TransferDrafts.BuyerExclusion(
                                                                        setup.rv01(), "사유2"))))))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));

        mvc.perform(
                        patch("/api/v1/erp-transfers/{draftId}", v1.draftId())
                                .header("If-Match", v1.payloadHash())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new TransferDrafts.PatchDraftRequest(
                                                        List.of(
                                                                new TransferDrafts.BuyerExclusion(
                                                                        UUID.randomUUID(),
                                                                        "사유"))))))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));

        // 따옴표가 있는 If-Match로 V01 제외 -> v2 생성, byBuyer는 응답에 노출되지 않는다.
        String resV2 =
                mvc.perform(
                                patch("/api/v1/erp-transfers/{draftId}", v1.draftId())
                                        .header("If-Match", "\"" + v1.payloadHash() + "\"")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(json.writeValueAsString(excludeV01)))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.draftId").value(v1.draftId().toString()))
                        .andExpect(jsonPath("$.data.versionNo").value(2))
                        .andExpect(jsonPath("$.data.targets.length()").value(2))
                        .andExpect(jsonPath("$.data.excluded.length()").value(1))
                        .andExpect(
                                jsonPath("$.data.excluded[0].rfqVendorId")
                                        .value(setup.rv01().toString()))
                        .andExpect(jsonPath("$.data.excluded[0].reason").value("거래 조건 재검토"))
                        .andExpect(jsonPath("$.data.excluded[0].byBuyer").doesNotExist())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        String hashV2 = json.readTree(resV2).path("data").path("payloadHash").asString();
        assertThat(hashV2).isNotEqualTo(v1.payloadHash());

        // T-22를 다시 불러도 담당자가 뺀 V01을 되살리지 않는다.
        var afterT22 =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);
        assertThat(afterT22.versionNo()).isEqualTo(2);
        assertThat(afterT22.targets()).hasSize(2);
        assertThat(afterT22.excluded())
                .extracting(
                        TransferDrafts.ExcludedItem::rfqVendorId,
                        TransferDrafts.ExcludedItem::reason)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(setup.rv01(), "거래 조건 재검토"));

        // 동시 PATCH 두 번(같은 If-Match): 하나만 성공하고 하나는 VERSION_MISMATCH
        var restoreReq = new TransferDrafts.PatchDraftRequest(List.of());
        List<CompletableFuture<String>> calls =
                List.of(
                        CompletableFuture.supplyAsync(
                                () -> patchOrCode(v1.draftId(), hashV2, restoreReq)),
                        CompletableFuture.supplyAsync(
                                () -> patchOrCode(v1.draftId(), hashV2, restoreReq)));
        List<String> outcomes = calls.stream().map(CompletableFuture::join).toList();
        assertThat(outcomes).containsExactlyInAnyOrder("OK", "VERSION_MISMATCH");

        // 빈 배열로 되돌렸으므로 3개 업체가 모두 대상에 복원된다(v3).
        String hashV3 =
                jdbc.sql(
                                "SELECT payload_hash FROM venfit.draft_version WHERE draft_id = ? AND version_no = 3")
                        .param(v1.draftId())
                        .query(String.class)
                        .single();
        assertThat(hashV3).isEqualTo(v1.payloadHash());

        // DONE / CLOSED -> 409 ALREADY_COMPLETED, EXECUTING -> 409 TRANSFER_IN_PROGRESS
        jdbc.sql("UPDATE venfit.draft SET status = 'DONE' WHERE draft_id = ?")
                .param(v1.draftId())
                .update();
        mvc.perform(
                        patch("/api/v1/erp-transfers/{draftId}", v1.draftId())
                                .header("If-Match", hashV3)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(restoreReq)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ALREADY_COMPLETED"));

        jdbc.sql("UPDATE venfit.draft SET status = 'EXECUTING' WHERE draft_id = ?")
                .param(v1.draftId())
                .update();
        mvc.perform(
                        patch("/api/v1/erp-transfers/{draftId}", v1.draftId())
                                .header("If-Match", hashV3)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(restoreReq)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("TRANSFER_IN_PROGRESS"));

        // 권한 확인: 다른 BUYER 404, REQUESTER 403
        TempCommon.user = new CurrentUser("P99999", Set.of(Role.BUYER));
        mvc.perform(
                        patch("/api/v1/erp-transfers/{draftId}", v1.draftId())
                                .header("If-Match", hashV3)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(restoreReq)))
                .andExpect(status().isNotFound());

        TempCommon.user = new CurrentUser("M20101", Set.of(Role.REQUESTER));
        mvc.perform(
                        patch("/api/v1/erp-transfers/{draftId}", v1.draftId())
                                .header("If-Match", hashV3)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(restoreReq)))
                .andExpect(status().isForbidden());
    }

    /** ERP를 부르는 사이에 닫힌 행도 막는다. 보류는 수정을 허용하고 U-131에서 막는다. */
    @Test
    void u129RefusesClosedOrDeletedLineWithoutNewVersionButAllowsHold() {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var v1 =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);
        var req =
                new TransferDrafts.PatchDraftRequest(
                        List.of(new TransferDrafts.BuyerExclusion(setup.rv01(), "거래 조건 재검토")));
        String close = "UPDATE venfit.purchase_request_line SET closed_at = now()";

        for (String[] change :
                List.of(
                        new String[] {
                            close, "UPDATE venfit.purchase_request_line SET closed_at = NULL"
                        },
                        new String[] {
                            "UPDATE venfit.purchase_request SET deleted_at = now()",
                            "UPDATE venfit.purchase_request SET deleted_at = NULL"
                        })) {
            jdbc.sql(change[0]).update();
            assertThat(patchOrCode(v1.draftId(), v1.payloadHash(), req)).isEqualTo("LINE_CLOSED");
            jdbc.sql(change[1]).update();
        }
        // ERP 삭제를 반영할 때처럼 묶음도 함께 닫는다. 읽는 사이에 닫힌 경우와 이미 닫힌 경우 모두 LINE_CLOSED가 먼저다
        onSupplierLookup =
                () -> {
                    jdbc.sql(close).update();
                    jdbc.sql("UPDATE venfit.draft SET status = 'CLOSED'").update();
                };
        assertThat(patchOrCode(v1.draftId(), v1.payloadHash(), req)).isEqualTo("LINE_CLOSED");
        assertThat(patchOrCode(v1.draftId(), v1.payloadHash(), req)).isEqualTo("LINE_CLOSED");
        assertThat(versions(v1.draftId())).isOne();

        jdbc.sql("UPDATE venfit.purchase_request_line SET closed_at = NULL").update();
        jdbc.sql("UPDATE venfit.draft SET status = 'APPROVAL_WAIT'").update();
        jdbc.sql(HandoffTests.HOLD_LINE).update();
        assertThat(patchOrCode(v1.draftId(), v1.payloadHash(), req)).isEqualTo("OK");
        assertThat(versions(v1.draftId())).isEqualTo(2);
    }

    private int versions(UUID draftId) {
        return jdbc.sql("SELECT count(*) FROM venfit.draft_version WHERE draft_id = ?")
                .param(draftId)
                .query(Integer.class)
                .single();
    }

    private String patchOrCode(UUID draftId, String ifMatch, TransferDrafts.PatchDraftRequest req) {
        try {
            transferDrafts.patchForBuyer(draftId, ifMatch, req);
            return "OK";
        } catch (ApiException e) {
            return e.code().name();
        }
    }

    @Test
    void
            u130CreatesAdditionalDraftValidatesAllErrorsHandlesReplayConflictConcurrencyAndUpdatesU095()
                    throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        // V01 미등록으로 1차 묶음 생성(V14, V16만 대상)
        REGISTERED.put("V01", false);
        var firstDraft =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);

        // 선정 전 -> 409 NOT_SELECTED
        var addV01 = new TransferDrafts.CreateAdditionalDraftRequest(List.of(setup.rv01()));
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/erp-transfer-drafts",
                                        HandoffFixtures.LINE)
                                .header("Idempotency-Key", "00000000000000000000000000000110")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(addV01)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("NOT_SELECTED"));

        // 선정 확정 + 활성 묶음(APPROVAL_WAIT)이 남아 있으면 409 TRANSFER_IN_PROGRESS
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
                        post(
                                        "/api/v1/purchase-request-lines/{id}/erp-transfer-drafts",
                                        HandoffFixtures.LINE)
                                .header("Idempotency-Key", "00000000000000000000000000000110")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(addV01)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("TRANSFER_IN_PROGRESS"));

        // 1차 묶음을 DONE으로 완료시키고 V14 접수 기록 생성
        jdbc.sql("UPDATE venfit.draft SET status = 'DONE', completed_at = now() WHERE draft_id = ?")
                .param(firstDraft.draftId())
                .update();
        UUID firstDvId =
                jdbc.sql(
                                "SELECT draft_version_id FROM venfit.draft_version WHERE draft_id = ? AND version_no = 1")
                        .param(firstDraft.draftId())
                        .query(UUID.class)
                        .single();
        UUID firstExecId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.execution (tenant_id, action, target_type, target_id, request_key, payload_hash, status, started_at, actor)
                                VALUES (?, 'ERP_QUOTE_TRANSFER', 'DRAFT_VERSION', ?, 'k-first', ?, 'SUCCEEDED', now(), 'P20101')
                                RETURNING execution_id\
                                """)
                        .params(HandoffFixtures.TENANT, firstDvId, firstDraft.payloadHash())
                        .query(UUID.class)
                        .single();
        jdbc.sql(
                        """
                        INSERT INTO venfit.handoff_receipt (tenant_id, draft_version_id, rfq_vendor_id, quote_id, execution_id, status, receipt_no, matched)
                        VALUES (?, ?, ?, ?, ?, 'RECEIVED', 'R-14', true)\
                        """)
                .params(HandoffFixtures.TENANT, firstDvId, setup.rv14(), setup.q14(), firstExecId)
                .update();

        // 없는 업체 -> 404
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/erp-transfer-drafts",
                                        HandoffFixtures.LINE)
                                .header("Idempotency-Key", "00000000000000000000000000000111")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new TransferDrafts.CreateAdditionalDraftRequest(
                                                        List.of(UUID.randomUUID())))))
                .andExpect(status().isNotFound());

        // 이미 접수된 업체(V14) -> 409 ALREADY_COMPLETED
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/erp-transfer-drafts",
                                        HandoffFixtures.LINE)
                                .header("Idempotency-Key", "00000000000000000000000000000112")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new TransferDrafts.CreateAdditionalDraftRequest(
                                                        List.of(setup.rv14())))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ALREADY_COMPLETED"));

        // A-05 미등록(V01) -> 409 VENDOR_NOT_REGISTERED, 생성 0건
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/erp-transfer-drafts",
                                        HandoffFixtures.LINE)
                                .header("Idempotency-Key", "00000000000000000000000000000113")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(addV01)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("VENDOR_NOT_REGISTERED"));

        // A-05 조회 실패 -> 503 ERP_UNAVAILABLE
        failSupplierLookup = true;
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/erp-transfer-drafts",
                                        HandoffFixtures.LINE)
                                .header("Idempotency-Key", "00000000000000000000000000000114")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(addV01)))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("ERP_UNAVAILABLE"));
        failSupplierLookup = false;

        // V01 등록 완료, 그러나 erp_rfq_no 없음 -> 409 ERP_NOT_READY, details=[RFQ_NOT_PUBLISHED]
        REGISTERED.put("V01", true);
        jdbc.sql("UPDATE venfit.rfq_vendor SET erp_rfq_no = NULL WHERE rfq_vendor_id = ?")
                .param(setup.rv01())
                .update();
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/erp-transfer-drafts",
                                        HandoffFixtures.LINE)
                                .header("Idempotency-Key", "00000000000000000000000000000115")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(addV01)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ERP_NOT_READY"))
                .andExpect(jsonPath("$.error.details[0]").value("RFQ_NOT_PUBLISHED"));
        jdbc.sql("UPDATE venfit.rfq_vendor SET erp_rfq_no = '7000000108' WHERE rfq_vendor_id = ?")
                .param(setup.rv01())
                .update();

        // 유효 견적 없음 -> 409 NO_VALID_QUOTE
        jdbc.sql("UPDATE venfit.rfq_vendor SET latest_quote_id = NULL WHERE rfq_vendor_id = ?")
                .param(setup.rv01())
                .update();
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/erp-transfer-drafts",
                                        HandoffFixtures.LINE)
                                .header("Idempotency-Key", "00000000000000000000000000000116")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(addV01)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("NO_VALID_QUOTE"));
        jdbc.sql("UPDATE venfit.rfq_vendor SET latest_quote_id = ? WHERE rfq_vendor_id = ?")
                .params(setup.q01(), setup.rv01())
                .update();

        // 실패한 검증들 동안 새 묶음이 하나도 만들어지지 않았다.
        assertThat(
                        jdbc.sql("SELECT count(*) FROM venfit.draft WHERE kind = 'ERP_TRANSFER'")
                                .query(Integer.class)
                                .single())
                .isEqualTo(1);

        // 동시 호출: 같은 키 2번 + 다른 키 1번 -> 새 묶음은 딱 1개만 생성된다.
        List<CompletableFuture<String>> calls =
                List.of(
                        CompletableFuture.supplyAsync(() ->
                                createAdditionalOrCode("00000000000000000000000000000201", addV01)),
                        CompletableFuture.supplyAsync(() ->
                                createAdditionalOrCode("00000000000000000000000000000201", addV01)),
                        CompletableFuture.supplyAsync(() ->
                                createAdditionalOrCode(
                                        "00000000000000000000000000000202", addV01)));
        List<String> outcomes = calls.stream().map(CompletableFuture::join).toList();
        assertThat(outcomes.stream().filter("OK"::equals).count()).isGreaterThanOrEqualTo(1);
        assertThat(outcomes).contains("TRANSFER_IN_PROGRESS");
        assertThat(
                        jdbc.sql("SELECT count(*) FROM venfit.draft WHERE kind = 'ERP_TRANSFER'")
                                .query(Integer.class)
                                .single())
                .isEqualTo(2);

        String winningKey =
                jdbc.sql(
                                "SELECT context->>'createKey' FROM venfit.draft WHERE kind = 'ERP_TRANSFER' AND draft_id <> ?")
                        .param(firstDraft.draftId())
                        .query(String.class)
                        .single();

        // 같은 키·같은 내용 재호출 -> 처음 결과 반환
        String replayRes =
                mvc.perform(
                                post(
                                                "/api/v1/purchase-request-lines/{id}/erp-transfer-drafts",
                                                HandoffFixtures.LINE)
                                        .header("Idempotency-Key", winningKey)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(json.writeValueAsString(addV01)))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.versionNo").value(1))
                        .andExpect(jsonPath("$.data.targets.length()").value(1))
                        .andExpect(
                                jsonPath("$.data.targets[0].rfqVendorId")
                                        .value(setup.rv01().toString()))
                        .andExpect(jsonPath("$.data.excluded.length()").value(0))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        UUID newDraftId =
                UUID.fromString(json.readTree(replayRes).path("data").path("draftId").asString());
        assertThat(newDraftId).isNotEqualTo(firstDraft.draftId());

        // supersedes_draft_id = 직전 묶음, quote_comparison_id = 확정 검토판
        var meta =
                jdbc.sql(
                                "SELECT supersedes_draft_id, quote_comparison_id FROM venfit.draft WHERE draft_id = ?")
                        .param(newDraftId)
                        .query()
                        .singleRow();
        assertThat(meta.get("supersedes_draft_id")).isEqualTo(firstDraft.draftId());
        assertThat(meta.get("quote_comparison_id")).isEqualTo(setup.finalReviewId());

        // 같은 키·다른 내용 -> 409 IDEMPOTENCY_CONFLICT
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/erp-transfer-drafts",
                                        HandoffFixtures.LINE)
                                .header("Idempotency-Key", winningKey)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new TransferDrafts.CreateAdditionalDraftRequest(
                                                        List.of(setup.rv16())))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("IDEMPOTENCY_CONFLICT"));

        // U-095는 새로 만든 묶음을 보여 준다.
        mvc.perform(
                        get(
                                "/api/v1/purchase-request-lines/{id}/erp-transfer-targets",
                                HandoffFixtures.LINE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.draftId").value(newDraftId.toString()))
                .andExpect(jsonPath("$.data.targets.length()").value(1))
                .andExpect(
                        jsonPath("$.data.targets[0].rfqVendorId").value(setup.rv01().toString()));

        // 권한: 다른 BUYER 404, REQUESTER 403
        TempCommon.user = new CurrentUser("P99999", Set.of(Role.BUYER));
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/erp-transfer-drafts",
                                        HandoffFixtures.LINE)
                                .header("Idempotency-Key", "00000000000000000000000000000117")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(addV01)))
                .andExpect(status().isNotFound());

        TempCommon.user = new CurrentUser("M20101", Set.of(Role.REQUESTER));
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/erp-transfer-drafts",
                                        HandoffFixtures.LINE)
                                .header("Idempotency-Key", "00000000000000000000000000000117")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(addV01)))
                .andExpect(status().isForbidden());
    }

    private String createAdditionalOrCode(
            String key, TransferDrafts.CreateAdditionalDraftRequest req) {
        try {
            transferDrafts.createAdditionalForBuyer(HandoffFixtures.LINE, key, req);
            return "OK";
        } catch (ApiException e) {
            return e.code().name();
        }
    }

    @Test
    void t22AfterSelectionReturns409AlreadySelectedEvenWhenDraftIsApprovalWait() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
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
                        post(
                                        "/tools/v1/purchase-request-lines/{id}/erp-transfer-drafts",
                                        HandoffFixtures.LINE)
                                .header("X-Pr-Line-Id", HandoffFixtures.LINE))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ALREADY_SELECTED"));
    }

    @Test
    void overlappingT22AndU129FailsWithVersionMismatchAndNeverRevivesBuyerExclusion() {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var v1 =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);

        // 1) T-22가 v1을 읽고 A-05 조회 중일 때 U-129가 V01을 제외해 v2로 올리면 T-22는 409 VERSION_MISMATCH
        onSupplierLookup =
                () ->
                        transferDrafts.patchForBuyer(
                                v1.draftId(),
                                v1.payloadHash(),
                                new TransferDrafts.PatchDraftRequest(
                                        List.of(
                                                new TransferDrafts.BuyerExclusion(
                                                        setup.rv01(), "제외"))));
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        transferDrafts.prepareForTool(
                                HandoffFixtures.TOOL_RUN,
                                HandoffFixtures.LINE,
                                HandoffFixtures.LINE))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        e ->
                                assertThat(e.code())
                                        .isEqualTo(
                                                com.venfit.backend.common.ErrorCode
                                                        .VERSION_MISMATCH));

        // 담당자가 뺀 V01은 살아나지 않았다(v2 유지).
        assertThat(
                        jdbc.sql("SELECT current_version_no FROM venfit.draft WHERE draft_id = ?")
                                .param(v1.draftId())
                                .query(Integer.class)
                                .single())
                .isEqualTo(2);
        String ctx =
                jdbc.sql("SELECT context::text FROM venfit.draft WHERE draft_id = ?")
                        .param(v1.draftId())
                        .query(String.class)
                        .single();
        assertThat(ctx).contains(setup.rv01().toString()).contains("제외");

        // 2) U-129가 v2를 읽고 A-05 조회 중일 때 T-22가 v3으로 바꾸면 U-129는 409 VERSION_MISMATCH
        String hashV2 =
                jdbc.sql(
                                "SELECT payload_hash FROM venfit.draft_version WHERE draft_id = ? AND version_no = 2")
                        .param(v1.draftId())
                        .query(String.class)
                        .single();
        jdbc.sql("UPDATE venfit.rfq_vendor SET erp_rfq_no = '7000009999' WHERE rfq_vendor_id = ?")
                .param(setup.rv16())
                .update();
        onSupplierLookup =
                () ->
                        transferDrafts.prepareForTool(
                                HandoffFixtures.TOOL_RUN,
                                HandoffFixtures.LINE,
                                HandoffFixtures.LINE);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        transferDrafts.patchForBuyer(
                                v1.draftId(),
                                hashV2,
                                new TransferDrafts.PatchDraftRequest(List.of())))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        e ->
                                assertThat(e.code())
                                        .isEqualTo(
                                                com.venfit.backend.common.ErrorCode
                                                        .VERSION_MISMATCH));
    }

    @Test
    void u130RetriesSameKeyAfterErpRegistrationAndReplaysWithoutErp() throws Exception {
        var setup = selectWithUnmappedVendors();
        String key = UUID.randomUUID().toString();

        createAdditional(key, setup.rv01())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("VENDOR_NOT_REGISTERED"));
        assertThat(codeMappings("V01")).isEmpty();
        assertThat(additionalDraftCount()).isZero();
        assertThat(supplierCalls.get()).isEqualTo(1);
        assertThat(preflightCalls.get()).isZero();

        SUPPLIERS_BY_NUMBER.put("0000001001", "V01");
        String response =
                createAdditional(key, setup.rv01())
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.targets[0].erpVendorCode").value("V01"))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        assertThat(codeMappings("V01"))
                .containsExactly(
                        Map.of(
                                "status",
                                "CONFIRMED",
                                "confirmed_by",
                                "SYSTEM",
                                "vendor_id",
                                1001L));
        assertThat(additionalDraftCount()).isEqualTo(1);
        assertThat(supplierCalls.get()).isEqualTo(2);
        assertThat(preflightCalls.get()).isEqualTo(1);

        createAdditional(key, setup.rv01())
                .andExpect(status().isOk())
                .andExpect(
                        jsonPath("$.data.draftId")
                                .value(
                                        json.readTree(response)
                                                .path("data")
                                                .path("draftId")
                                                .asString()));
        assertThat(supplierCalls.get()).isEqualTo(2);
        assertThat(preflightCalls.get()).isEqualTo(1);
        assertThat(additionalDraftCount()).isEqualTo(1);
    }

    @Test
    void u130BusinessNumberLookupFailureLeavesNoMappingOrDraft() throws Exception {
        var setup = selectWithUnmappedVendors();
        failSupplierLookup = true;

        createAdditional(UUID.randomUUID().toString(), setup.rv01())
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("ERP_UNAVAILABLE"));
        assertThat(codeMappings("V01")).isEmpty();
        assertThat(additionalDraftCount()).isZero();
        assertThat(preflightCalls.get()).isZero();
    }

    @Test
    void u130MissingBusinessNumberSkipsErpAndLeavesNoMappingOrDraft() throws Exception {
        var setup = selectWithUnmappedVendors();
        jdbc.sql("DELETE FROM common_mirror.business_registration WHERE vendor_id = 1001").update();

        createAdditional(UUID.randomUUID().toString(), setup.rv01())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("VENDOR_NOT_REGISTERED"));
        assertThat(codeMappings("V01")).isEmpty();
        assertThat(additionalDraftCount()).isZero();
        assertThat(supplierCalls.get()).isZero();
        assertThat(preflightCalls.get()).isZero();
    }

    @Test
    void u130UnverifiedBusinessNumberLeavesCandidateWithoutDraft() throws Exception {
        var setup = selectWithUnmappedVendors();
        jdbc.sql(
                        """
                        UPDATE venfit.rfq_vendor
                        SET eval_candidate_id = (SELECT eval_candidate_id FROM venfit.eval_candidate WHERE vendor_id = 1014)
                        WHERE rfq_vendor_id = ?\
                        """)
                .param(setup.rv01())
                .update();
        SUPPLIERS_BY_NUMBER.put("0000001014", "ERP-NEW");

        createAdditional(UUID.randomUUID().toString(), setup.rv01())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("VENDOR_NOT_REGISTERED"));
        assertThat(codeMappings("ERP-NEW"))
                .singleElement()
                .satisfies(mapping -> {
                    assertThat(mapping.get("status")).isEqualTo("CANDIDATE");
                    assertThat(mapping.get("confirmed_by")).isNull();
                    assertThat(mapping.get("vendor_id")).isNull();
                });
        assertThat(additionalDraftCount()).isZero();
        assertThat(preflightCalls.get()).isZero();
    }

    @Test
    void u130CodeConfirmedForAnotherVendorRollsBackOtherRegistration() throws Exception {
        var setup = selectWithUnmappedVendors();
        jdbc.sql(
                        """
                        INSERT INTO venfit.tenant_code_map (tenant_id, map_kind, source_key, vendor_id, status, confirmed_by, confirmed_at)
                        VALUES (?, 'ERP_VENDOR_CODE', 'V16', 1014, 'CONFIRMED', 'P20101', now())\
                        """)
                .param(HandoffFixtures.TENANT)
                .update();
        SUPPLIERS_BY_NUMBER.put("0000001001", "V01");
        SUPPLIERS_BY_NUMBER.put("0000001016", "V16");

        createAdditional(UUID.randomUUID().toString(), setup.rv01(), setup.rv16())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("VENDOR_NOT_REGISTERED"));
        assertThat(codeMappings("V16"))
                .containsExactly(
                        Map.of(
                                "status",
                                "CONFIRMED",
                                "confirmed_by",
                                "P20101",
                                "vendor_id",
                                1014L));
        assertThat(codeMappings("V01")).isEmpty();
        assertThat(additionalDraftCount()).isZero();
        assertThat(preflightCalls.get()).isEqualTo(1);
    }

    @Test
    void u130KeepsTheCodeTheBuyerConfirmedDuringTheLookup() throws Exception {
        var setup = selectWithUnmappedVendors();
        SUPPLIERS_BY_NUMBER.put("0000001001", "V01");
        String key = UUID.randomUUID().toString();
        onSupplierLookup =
                () ->
                        jdbc.sql(
                                        """
                                        INSERT INTO venfit.tenant_code_map (tenant_id, map_kind, source_key, vendor_id, status, confirmed_by, confirmed_at)
                                        VALUES (?, 'ERP_VENDOR_CODE', 'BUYER-CODE', 1001, 'CONFIRMED', 'P20101', now())\
                                        """)
                                .param(HandoffFixtures.TENANT)
                                .update();

        createAdditional(key, setup.rv01())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("VENDOR_NOT_REGISTERED"));
        assertThat(codeMappings("V01")).isEmpty();
        assertThat(additionalDraftCount()).isZero();

        createAdditional(key, setup.rv01())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.targets[0].erpVendorCode").value("BUYER-CODE"));
        assertThat(codeMappings("V01")).isEmpty();
    }

    @Test
    void u130RejectedPreflightLeavesBothVendorsUnmapped() throws Exception {
        var setup = selectWithUnmappedVendors();
        SUPPLIERS_BY_NUMBER.put("0000001001", "V01");
        SUPPLIERS_BY_NUMBER.put("0000001016", "V16");
        jdbc.sql("UPDATE venfit.rfq_vendor SET erp_rfq_no = NULL WHERE rfq_vendor_id = ?")
                .param(setup.rv16())
                .update();

        createAdditional(UUID.randomUUID().toString(), setup.rv01(), setup.rv16())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ERP_NOT_READY"))
                .andExpect(jsonPath("$.error.details[0]").value("RFQ_NOT_PUBLISHED"));
        assertThat(codeMappings("V01")).isEmpty();
        assertThat(codeMappings("V16")).isEmpty();
        assertThat(additionalDraftCount()).isZero();
        assertThat(supplierCalls.get()).isEqualTo(2);
        assertThat(preflightCalls.get()).isEqualTo(1);
    }

    private HandoffFixtures.ReadySetup selectWithUnmappedVendors() {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        jdbc.sql("DELETE FROM venfit.tenant_code_map WHERE source_key IN ('V01', 'V16')").update();
        jdbc.sql(
                        """
                        UPDATE venfit.quote_comparison
                        SET status = 'CONFIRMED', selected_rfq_vendor_id = ?, selected_quote_id = ?,
                            selection_reason = '선정', selected_by = 'P20101', selected_at = now()
                        WHERE quote_comparison_id = ?\
                        """)
                .params(setup.rv14(), setup.q14(), setup.finalReviewId())
                .update();
        return setup;
    }

    private ResultActions createAdditional(String key, UUID... vendors) throws Exception {
        return mvc.perform(
                post(
                                "/api/v1/purchase-request-lines/{id}/erp-transfer-drafts",
                                HandoffFixtures.LINE)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                                json.writeValueAsString(
                                        new TransferDrafts.CreateAdditionalDraftRequest(
                                                List.of(vendors)))));
    }

    private List<Map<String, Object>> codeMappings(String code) {
        return jdbc.sql(
                        "SELECT status, confirmed_by, vendor_id FROM venfit.tenant_code_map WHERE source_key = ?")
                .param(code)
                .query()
                .listOfRows();
    }

    private long additionalDraftCount() {
        return jdbc.sql("SELECT count(*) FROM venfit.draft WHERE kind = 'ERP_TRANSFER'")
                .query(Long.class)
                .single();
    }

    @Test
    void u130SameKeyWithDifferentVendorOrderReturnsFirstResult() throws Exception {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        REGISTERED.put("V01", false);
        REGISTERED.put("V16", false);
        var firstDraft =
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
        jdbc.sql("UPDATE venfit.draft SET status = 'DONE', completed_at = now() WHERE draft_id = ?")
                .param(firstDraft.draftId())
                .update();

        REGISTERED.put("V01", true);
        REGISTERED.put("V16", true);

        String firstRes =
                mvc.perform(
                                post(
                                                "/api/v1/purchase-request-lines/{id}/erp-transfer-drafts",
                                                HandoffFixtures.LINE)
                                        .header(
                                                "Idempotency-Key",
                                                "00000000000000000000000000000118")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                json.writeValueAsString(
                                                        new TransferDrafts
                                                                .CreateAdditionalDraftRequest(
                                                                List.of(
                                                                        setup.rv01(),
                                                                        setup.rv16())))))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsString();
        String firstId = json.readTree(firstRes).path("data").path("draftId").asString();
        String firstHash = json.readTree(firstRes).path("data").path("payloadHash").asString();

        // 같은 키에 업체 순서만 바꿈 -> 처음 결과 반환
        mvc.perform(
                        post(
                                        "/api/v1/purchase-request-lines/{id}/erp-transfer-drafts",
                                        HandoffFixtures.LINE)
                                .header("Idempotency-Key", "00000000000000000000000000000118")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        json.writeValueAsString(
                                                new TransferDrafts.CreateAdditionalDraftRequest(
                                                        List.of(setup.rv16(), setup.rv01())))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.draftId").value(firstId))
                .andExpect(jsonPath("$.data.payloadHash").value(firstHash));
    }

    /** 사전 확인 결과에 빠진 업체는 보낼 수 있는 것으로 보지 않는다. */
    @Test
    void aVendorMissingFromThePreflightResultStopsTheDraft() {
        HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        omitPreflight = "V16";
        assertThatThrownBy(() ->
                        transferDrafts.prepareForTool(
                                HandoffFixtures.TOOL_RUN,
                                HandoffFixtures.LINE,
                                HandoffFixtures.LINE))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.ERP_UNAVAILABLE));
        assertThat(
                        jdbc.sql("SELECT count(*) FROM venfit.draft WHERE kind = 'ERP_TRANSFER'")
                                .query(Long.class)
                                .single())
                .isZero();
    }

    @Test
    void preflightQuotationsIsCalledExactlyOncePerBatchForT22U129AndU130() {
        var setup = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        // T-22: 후보 3건 모두에 대해 preflight 배치 1회 호출(N+1 없음)
        preflightCalls.set(0);
        var v1 =
                transferDrafts.prepareForTool(
                        HandoffFixtures.TOOL_RUN, HandoffFixtures.LINE, HandoffFixtures.LINE);
        assertThat(v1.targets()).hasSize(3);
        assertThat(preflightCalls.get()).isEqualTo(1);

        // U-129: 남은 후보 2건에 대해 preflight 배치 1회 호출
        preflightCalls.set(0);
        var v2 =
                transferDrafts.patchForBuyer(
                        v1.draftId(),
                        v1.payloadHash(),
                        new TransferDrafts.PatchDraftRequest(
                                List.of(new TransferDrafts.BuyerExclusion(setup.rv01(), "보류"))));
        assertThat(v2.targets()).hasSize(2);
        assertThat(preflightCalls.get()).isEqualTo(1);

        // U-130: 선정 완료 후 2개 업체 추가 묶음 생성 시에도 preflight 배치 1회 호출
        jdbc.sql(
                        """
                        UPDATE venfit.quote_comparison
                        SET status = 'CONFIRMED', selected_rfq_vendor_id = ?, selected_quote_id = ?,
                            selection_reason = '선정', selected_by = 'P20101', selected_at = now()
                        WHERE quote_comparison_id = ?\
                        """)
                .params(setup.rv14(), setup.q14(), setup.finalReviewId())
                .update();
        jdbc.sql("UPDATE venfit.draft SET status = 'DONE', completed_at = now() WHERE draft_id = ?")
                .param(v1.draftId())
                .update();

        preflightCalls.set(0);
        var extra =
                transferDrafts.createAdditionalForBuyer(
                        HandoffFixtures.LINE,
                        "00000000000000000000000000000301",
                        new TransferDrafts.CreateAdditionalDraftRequest(
                                List.of(setup.rv01(), setup.rv16())));
        assertThat(extra.targets()).hasSize(2);
        assertThat(preflightCalls.get()).isEqualTo(1);
    }
}
