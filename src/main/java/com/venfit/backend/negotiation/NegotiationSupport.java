package com.venfit.backend.negotiation;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.quote.QuoteComparisons;
import com.venfit.backend.rfq.RfqLines;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 재문의·협상이 함께 쓰는 조회. */
@Component
class NegotiationSupport {

    private final Access access;
    private final JdbcClient jdbc;
    private final JsonMapper json;

    NegotiationSupport(Access access, JdbcClient jdbc, JsonMapper json) {
        this.access = access;
        this.jdbc = jdbc;
        this.json = json;
    }

    record Vendor(
            UUID rfqVendorId,
            String vendorName,
            UUID purchaseRequestLineId,
            String status,
            OffsetDateTime lastReplyAt,
            OffsetDateTime negoClosedAt,
            String negoClosedBy) {

        boolean negotiating() {
            return "NEGOTIATING".equals(status);
        }
    }

    Vendor vendor(UUID rfqVendorId) {
        return jdbc.sql(
                        """
                        SELECT v.rfq_vendor_id, COALESCE(c.vendor_name, v.vendor_id::text) AS vendor_name, r.purchase_request_line_id, v.status, v.last_reply_at,
                               v.nego_closed_at, v.nego_closed_by
                        FROM venfit.rfq_vendor v JOIN venfit.rfq r ON r.rfq_id = v.rfq_id LEFT JOIN common_mirror.vendor c ON c.vendor_id = v.vendor_id
                        WHERE v.rfq_vendor_id = ? AND v.tenant_id = ?\
                        """)
                .params(rfqVendorId, access.tenantId())
                .query(Vendor.class)
                .optional()
                .orElseThrow(RfqLines::notFound);
    }

    record Quote(
            UUID quoteId,
            BigDecimal finalAmount,
            BigDecimal unitPrice,
            BigDecimal quotedQty,
            String uom,
            LocalDate deliveryDate,
            Integer leadTimeDays,
            String paymentTerms) {}

    /** 최신 유효 견적. 확인이 끝나지 않은 더 새 회신이 있으면 없는 것으로 본다. */
    Optional<Quote> validQuote(UUID rfqVendorId) {
        return jdbc.sql(
                        """
                        SELECT q.quote_id, q.final_amount, q.unit_price, q.quoted_qty, q.uom, q.delivery_date, q.lead_time_days, q.payment_terms
                        FROM venfit.rfq_vendor v JOIN venfit.quote q ON q.quote_id = v.latest_quote_id
                        WHERE v.rfq_vendor_id = ? AND q.status = 'VALID' AND q.is_latest AND\s\
                        """
                                + QuoteComparisons.LATEST_SETTLED)
                .param(rfqVendorId)
                .query(Quote.class)
                .optional();
    }

    record Requested(UUID taskRunId, JsonNode payload) {}

    /** 같은 키로 이미 등록한 작업. 품목행이나 요청 내용이 다르면 거절한다. */
    Optional<Requested> before(
            String key, String task, UUID purchaseRequestLineId, Map<String, Object> request) {
        return jdbc.sql(
                        "SELECT task_run_id, purchase_request_line_id, payload FROM venfit.task_run WHERE tenant_id = ? AND event_id = ? AND task = ?")
                .params(access.tenantId(), key, task)
                .query((rs, i) -> {
                    JsonNode payload = json.readTree(rs.getString("payload"));
                    if (!purchaseRequestLineId.equals(
                                    rs.getObject("purchase_request_line_id", UUID.class))
                            || !request.entrySet().stream()
                                    .allMatch(e ->
                                            json.readTree(json.writeValueAsString(e.getValue()))
                                                    .equals(payload.get(e.getKey())))) {
                        throw new ApiException(
                                ErrorCode.IDEMPOTENCY_CONFLICT, "같은 요청 키로 다른 요청을 했습니다.");
                    }
                    return new Requested(rs.getObject("task_run_id", UUID.class), payload);
                })
                .optional();
    }

    /** 응답의 원화 금액. 원 단위 아래는 버린다. */
    static String won(BigDecimal amount) {
        return amount == null
                ? null
                : amount.setScale(0, RoundingMode.DOWN).setScale(2).toPlainString();
    }
}
