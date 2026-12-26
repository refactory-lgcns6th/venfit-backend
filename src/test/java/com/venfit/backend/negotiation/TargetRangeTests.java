package com.venfit.backend.negotiation;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** T-29 */
class TargetRangeTests extends NegotiationApiTest {

    @Test
    void usesSameQuantityQuotesAndTheLatestErpPrice() {
        ADAPTER.trades =
                "{\"date\":\"2026-03-01\",\"itemCode\":\"MAT-100110\",\"unitPrice\":\"90000\"},{\"date\":\"2026-09-01\",\"itemCode\":\"MAT-100110\",\"unitPrice\":\"95000.50\"}";
        String comparison = compare();
        var data = range(vendors.get(1), comparison).data();
        // 평균은 (196000 + 208000 + 202000) / 3, 과거 단가는 95000.50 × 2
        assertThat(amounts(data)).isEqualTo("190001.00~202000.00");
        assertThat(basis(data, "MIN_QUOTE")).isEqualTo("196000.00");
        assertThat(basis(data, "AVG_QUOTE")).isEqualTo("202000.00");
        assertThat(basis(data, "PAST_PRICE")).isEqualTo("95000.50");
        assertThat(basis(data, "LEAD_TIME")).isNotNull();
        assertThat(data.toString()).doesNotContain("유니진공", "진공그립텍", "Q-SECRET");
        assertThat(ADAPTER.calls).allMatch(c -> c.token().equals("token-VENFIT_COMM"));
        // 평균보다 싼 업체는 지금 금액이 위쪽 끝이다.
        assertThat(amounts(range(vendor, comparison).data())).isEqualTo("190001.00~196000.00");

        ADAPTER.orderUnit = "BOX";
        var unit = range(vendor, comparison).data();
        assertThat(amounts(unit)).isEqualTo("196000.00~196000.00");
        assertThat(basis(unit, "PAST_PRICE")).isNull();
        ADAPTER.orderUnit = "EA";
        ADAPTER.trades = "DOWN";
        assertThat(basis(range(vendor, comparison).data(), "PAST_PRICE")).isNull();
        assertThat(count("draft WHERE kind = 'NEGO_TARGET'")).isZero();
    }

    @Test
    void givesNoRangeForASingleQuoteWithoutAPastPrice() {
        jdbc.sql(
                        "UPDATE venfit.quote SET is_latest = false, status = 'INCOMPLETE' WHERE rfq_vendor_id <> ?::uuid")
                .param(vendor)
                .update();
        jdbc.sql(
                        "UPDATE venfit.rfq_vendor SET latest_quote_id = NULL WHERE rfq_vendor_id <> ?::uuid")
                .param(vendor)
                .update();
        String comparison = compare();
        var data = range(vendor, comparison).data();
        assertThat(data.path("targetRange").isNull()).isTrue();
        assertThat(basis(data, "MIN_QUOTE")).isEqualTo("196000.00");
        ADAPTER.trades =
                "{\"date\":\"2026-09-01\",\"itemCode\":\"MAT-100110\",\"unitPrice\":\"90000\"}";
        assertThat(amounts(range(vendor, comparison).data())).isEqualTo("180000.00~196000.00");
    }

    @Test
    void refusesAnOldComparison() {
        String comparison = compare();
        quote(vendors.get(1), 150000, 5);
        assertThat(range(vendor, comparison).code()).isEqualTo("REVIEW_VERSION_STALE");
        String next = compare();
        assertThat(range(vendor, comparison).code()).isEqualTo("REVIEW_VERSION_STALE");
        assertThat(range(vendor, next).status()).isEqualTo(200);
        assertThat(range(LINE, next).status()).isEqualTo(404);
    }

    private Reply range(String rfqVendorId, String comparison) {
        return write(
                "/tools/v1/rfq-vendors/" + rfqVendorId + "/negotiation-target-range",
                null,
                Map.of("quoteComparisonId", comparison));
    }

    private static String amounts(JsonNode data) {
        return data.path("targetRange").path("minAmount").asString()
                + "~"
                + data.path("targetRange").path("maxAmount").asString();
    }

    private static String basis(JsonNode data, String type) {
        return data.path("basis")
                .valueStream()
                .filter(b -> type.equals(b.path("type").asString()))
                .map(b -> b.path("value").asString())
                .findFirst()
                .orElse(null);
    }
}
