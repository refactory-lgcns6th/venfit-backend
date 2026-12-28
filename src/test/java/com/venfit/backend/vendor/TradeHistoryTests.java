package com.venfit.backend.vendor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.rfq.RfqApiTest;
import com.venfit.backend.temp.TempCommon;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** 과거 거래 실적 조회(U-042, T-08). */
@ExtendWith(OutputCaptureExtension.class)
class TradeHistoryTests extends RfqApiTest {

    private static final String TRADE =
            """
            {"date":"2026-10-02","itemCode":"MAT-100110","itemName":"글라스 리프트 핀","qty":"2.000","unitPrice":"98765.00","leadTimeDays":10,"appliedAt":"2026-10-02"}\
            """;

    private Reply screen(long vendorId, String query) {
        return read(
                "/api/v1/purchase-request-lines/"
                        + LINE
                        + "/vendors/"
                        + vendorId
                        + "/trade-history"
                        + query);
    }

    private Reply tool(String query) {
        return read("/tools/v1/erp/suppliers/0000001014/transactions" + query);
    }

    private Reply toolAs(ToolRun run, String query) {
        return call(
                get("/tools/v1/erp/suppliers/0000001014/transactions" + query)
                        .header("X-Pr-Line-Id", toolLine)
                        .requestAttr(ToolRun.NAME, run));
    }

    /** "거래 상태/실적 상태/건수" */
    private String toolResult() {
        var reply = tool("");
        assertThat(reply.status()).isEqualTo(200);
        return reply.data().path("tradingStatus").asString()
                + "/"
                + reply.data().path("status").asString()
                + "/"
                + reply.data().path("records").size();
    }

    @AfterEach
    void restoreLogin() {
        TempCommon.loginEnded = false;
        jdbc.sql(
                        "DELETE FROM common_mirror.business_registration WHERE registration_no = '0000009014'")
                .update();
    }

    @Test
    void buyerSeesTradesWithTheirOwnToken(CapturedOutput output) {
        ADAPTER.trades = TRADE;
        var reply = screen(1014, "?from=2026-01-01&to=2026-12-31");
        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.data().path("status").asString()).isEqualTo("FOUND");
        assertThat(reply.data().path("records").path(0)).isEqualTo(json.readTree(TRADE));
        assertThat(ADAPTER.calls)
                .singleElement()
                .satisfies(c -> {
                    assertThat(c.path()).isEqualTo("/erp/v1/suppliers/0000001014/transactions");
                    assertThat(c.token()).isEqualTo("token-P20101");
                });
        assertThat(ADAPTER.tradeQuery).isEqualTo("from=2026-01-01&to=2026-12-31");
        assertThat(output).doesNotContain("98765");
    }

    @Test
    void screenSeparatesNoTradeRestrictionAndFailure() {
        assertThat(screen(1014, "").data().path("status").asString()).isEqualTo("NONE");
        ADAPTER.trades = "RESTRICTED";
        assertThat(screen(1014, "").data().path("status").asString()).isEqualTo("RESTRICTED");
        ADAPTER.trades = "DOWN";
        assertThat(screen(1014, "").code()).isEqualTo("ERP_UNAVAILABLE");
        ADAPTER.trades = "404";
        assertThat(screen(1014, "").code()).isEqualTo("ERP_UNAVAILABLE");
        ADAPTER.forbidden.add("P20101");
        assertThat(screen(1014, "").code()).isEqualTo("ERP_FORBIDDEN");
        TempCommon.loginEnded = true;
        assertThat(screen(1014, "").code()).isEqualTo("AUTH_REQUIRED");
    }

    @Test
    void onlyTheBuyerOfTheLineSeesKnownVendors() {
        assertThat(screen(9999999, "").status()).isEqualTo(404);
        login("P99999", Role.BUYER);
        assertThat(screen(1014, "").status()).isEqualTo(404);
        login("M20101", Role.REQUESTER);
        assertThat(screen(1014, "").status()).isEqualTo(403);
        assertThat(ADAPTER.calls).isEmpty();
    }

    @Test
    void usesTheEvaluatedNumberAndNeverGuesses() {
        jdbc.sql(
                        "INSERT INTO common_mirror.business_registration VALUES ('0000009014', 1014, 900000001)")
                .update();
        assertThat(screen(1014, "").data().path("status").asString()).isEqualTo("NONE");
        assertThat(ADAPTER.calls.getFirst().path()).contains("/0000001014/");
        ADAPTER.calls.clear();
        jdbc.sql("UPDATE venfit.eval_candidate SET business_reg_no = NULL WHERE vendor_id = 1014")
                .update();
        assertThat(screen(1014, "").data().path("status").asString()).isEqualTo("LOOKUP_FAILED");
        assertThat(ADAPTER.calls).isEmpty();
    }

    @Test
    void usesTheLatestEvaluationThenTheOnlyRegistration() {
        jdbc.sql(
                        """
                        WITH run AS (
                          INSERT INTO venfit.eval_run (tenant_id, purchase_request_line_id, trigger, request_key, status, criteria, result, completed_at, created_at)
                          SELECT tenant_id, purchase_request_line_id, trigger, 'later', status, criteria, result, completed_at, created_at + interval '1 hour'
                          FROM venfit.eval_run RETURNING eval_run_id, tenant_id)
                        INSERT INTO venfit.eval_candidate (tenant_id, eval_run_id, vendor_id, business_reg_no, is_existing_supplier, spec_match, status)
                        SELECT tenant_id, eval_run_id, 1014, '0000009014', true, 'VERIFIED', 'RECOMMENDABLE' FROM run\
                        """)
                .update();
        screen(1014, "");
        assertThat(ADAPTER.calls.getLast().path()).contains("/0000009014/");
        jdbc.sql(
                        "UPDATE venfit.eval_candidate SET business_reg_no = CASE WHEN business_reg_no = '0000001014' THEN '0000009014' END WHERE vendor_id = 1014")
                .update();
        screen(1014, "");
        assertThat(ADAPTER.calls.getLast().path()).contains("/0000001014/");
    }

    @Test
    void findsAnEvaluatedVendorRemovedFromTheMirror() {
        jdbc.sql("UPDATE venfit.eval_candidate SET vendor_id = 9999999 WHERE vendor_id = 1014")
                .update();
        assertThat(screen(9999999, "").data().path("status").asString()).isEqualTo("NONE");
        assertThat(ADAPTER.calls.getFirst().path()).contains("/0000001014/");
    }

    @Test
    void agentUsesTheRunActorsTokenAndReadOnlyAccountForSystem(CapturedOutput output) {
        ADAPTER.trades = TRADE;
        TempCommon.user = null;
        assertThat(toolResult()).isEqualTo("TRADABLE/FOUND/1");
        assertThat(ADAPTER.calls).allMatch(c -> c.token().equals("token-P20101"));
        tool("?itemCode=MAT-100110&from=2026-01-01");
        assertThat(ADAPTER.tradeQuery).isEqualTo("itemCode=MAT-100110&from=2026-01-01");

        ADAPTER.calls.clear();
        TempCommon.loginEnded = true;
        var automatic = new ToolRun(UUID.randomUUID(), "VENDOR_RECOMMEND", "SYSTEM");
        assertThat(toolAs(automatic, "").status()).isEqualTo(200);
        assertThat(ADAPTER.calls).allMatch(c -> c.token().equals("token-VENFIT_COMM"));
        assertThat(tool("").code()).isEqualTo("AUTH_REQUIRED");
        TempCommon.loginEnded = false;

        ADAPTER.tradable = false;
        ADAPTER.trades = "RESTRICTED";
        assertThat(toolResult()).isEqualTo("RESTRICTED/RESTRICTED/0");
        assertThat(output).doesNotContain("98765");
    }

    @Test
    void agentGetsFailuresAsValues() {
        ADAPTER.trades = "DOWN";
        assertThat(toolResult()).isEqualTo("TRADABLE/LOOKUP_FAILED/0");
        ADAPTER.supplierDown = true;
        assertThat(toolResult()).isEqualTo("LOOKUP_FAILED/LOOKUP_FAILED/0");
        ADAPTER.supplierDown = false;
        ADAPTER.registered = false;
        ADAPTER.calls.clear();
        assertThat(toolResult()).isEqualTo("UNREGISTERED/NONE/0");
        assertThat(ADAPTER.count("GET", "/transactions")).isZero();
        ADAPTER.registered = true;
        ADAPTER.forbidden.add("P20101");
        assertThat(tool("").code()).isEqualTo("ERP_FORBIDDEN");
    }

    @Test
    void refusesWrongInputAndUnknownLines() {
        String reversed = "?from=2026-12-31&to=2026-01-01";
        assertThat(screen(1014, reversed).code()).isEqualTo("INVALID_QUERY");
        assertThat(screen(1014, "?from=20260101").code()).isEqualTo("INVALID_QUERY");
        assertThat(tool(reversed).code()).isEqualTo("INVALID_QUERY");
        assertThat(tool("?itemCode=").code()).isEqualTo("INVALID_QUERY");
        assertThat(read("/tools/v1/erp/suppliers/1014/transactions").code())
                .isEqualTo("INVALID_QUERY");
        toolLine = UUID.randomUUID().toString();
        assertThat(tool("").status()).isEqualTo(404);
        assertThat(ADAPTER.calls).isEmpty();
    }
}
