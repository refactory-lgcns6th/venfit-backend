package com.venfit.backend.negotiation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.venfit.backend.common.ToolRun;
import com.venfit.backend.rfq.FakeAdapter;
import com.venfit.backend.temp.TempCommon;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** T-18·T-29가 실행을 시작한 직원의 ERP 토큰을 쓰는지 확인한다. */
class NegotiationToolTokenTests extends NegotiationApiTest {

    @AfterEach
    void restoreLogin() {
        TempCommon.loginEnded = false;
    }

    @Test
    void t29UsesEmployeeTokenForItemAndTransactionLookup() {
        ADAPTER.trades =
                "{\"date\":\"2026-09-01\",\"itemCode\":\"MAT-100110\",\"unitPrice\":\"95000.50\"}";
        String comparison = compare();
        ADAPTER.calls.clear();
        TempCommon.user = null;
        var run = new ToolRun(UUID.randomUUID(), "NEGO_TARGET", "P20101");

        var reply =
                postTool(
                        "/tools/v1/rfq-vendors/" + vendor + "/negotiation-target-range",
                        run,
                        Map.of("quoteComparisonId", comparison));

        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.data().path("targetRange").path("minAmount").asString())
                .isEqualTo("190001.00");
        assertThat(ADAPTER.calls)
                .extracting(FakeAdapter.Call::path)
                .contains("/erp/v1/items", "/erp/v1/suppliers/0000001014/transactions");
        assertThat(ADAPTER.calls).allMatch(c -> "token-P20101".equals(c.token()));
    }

    @Test
    void t18UsesEmployeeTokenForItemAndTransactionLookup() {
        ADAPTER.trades =
                "{\"date\":\"2026-09-01\",\"itemCode\":\"MAT-100110\",\"unitPrice\":\"95000\"}";
        String comparison = compare();
        negotiate(key(), comparison, vendor);
        ADAPTER.calls.clear();
        TempCommon.user = null;
        var run = new ToolRun(UUID.randomUUID(), "NEGO_TARGET", "P20101");

        var reply =
                postTool(
                        "/tools/v1/rfq-vendors/" + vendor + "/negotiation-targets",
                        run,
                        Map.of(
                                "quoteComparisonId",
                                comparison,
                                "targetAmount",
                                190000,
                                "targetLeadDays",
                                7,
                                "basis",
                                List.of()));

        assertThat(reply.status()).isEqualTo(200);
        assertThat(ADAPTER.calls)
                .extracting(FakeAdapter.Call::path)
                .contains("/erp/v1/items", "/erp/v1/suppliers/0000001014/transactions");
        assertThat(ADAPTER.calls).allMatch(c -> "token-P20101".equals(c.token()));
    }

    @Test
    void t29AndT18RefuseWhenEmployeeHasNoErpPermission() {
        String comparison = compare();
        negotiate(key(), comparison, vendor);
        ADAPTER.forbidden.add("P20101");

        assertBothRefuse(comparison, 403, "ERP_FORBIDDEN");
    }

    @Test
    void t29AndT18RefuseWhenLoginEnded() {
        String comparison = compare();
        negotiate(key(), comparison, vendor);
        TempCommon.loginEnded = true;

        assertBothRefuse(comparison, 401, "AUTH_REQUIRED");
    }

    private void assertBothRefuse(String comparison, int status, String code) {
        TempCommon.user = null;
        var run = new ToolRun(UUID.randomUUID(), "NEGO_TARGET", "P20101");
        var range =
                postTool(
                        "/tools/v1/rfq-vendors/" + vendor + "/negotiation-target-range",
                        run,
                        Map.of("quoteComparisonId", comparison));
        var target =
                postTool(
                        "/tools/v1/rfq-vendors/" + vendor + "/negotiation-targets",
                        run,
                        Map.of(
                                "quoteComparisonId",
                                comparison,
                                "targetAmount",
                                196000,
                                "targetLeadDays",
                                7,
                                "basis",
                                List.of()));

        assertThat(List.of(range, target))
                .allSatisfy(r -> {
                    assertThat(r.status()).isEqualTo(status);
                    assertThat(r.code()).isEqualTo(code);
                });
    }

    private Reply postTool(String path, ToolRun run, Map<String, Object> body) {
        return call(
                post(path)
                        .header("X-Pr-Line-Id", toolLine)
                        .requestAttr(ToolRun.NAME, run)
                        .contentType("application/json")
                        .content(json.writeValueAsString(body)));
    }
}
