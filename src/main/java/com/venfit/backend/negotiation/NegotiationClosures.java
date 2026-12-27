package com.venfit.backend.negotiation;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.negotiation.NegotiationSupport.Vendor;
import com.venfit.backend.rfq.MailDrafts;
import com.venfit.backend.rfq.RfqLines;
import com.venfit.backend.rfq.WorkRecords;
import jakarta.validation.constraints.Pattern;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 협상 종료(U-081). 목표를 충족해도 담당자가 끝내야 최종 검토로 넘어간다. */
@Service
class NegotiationClosures {

    private final NegotiationSupport support;
    private final RfqLines lines;
    private final MailDrafts drafts;
    private final WorkRecords records;
    private final Access access;
    private final JdbcClient jdbc;

    NegotiationClosures(
            NegotiationSupport support,
            RfqLines lines,
            MailDrafts drafts,
            WorkRecords records,
            Access access,
            JdbcClient jdbc) {
        this.support = support;
        this.lines = lines;
        this.drafts = drafts;
        this.records = records;
        this.access = access;
        this.jdbc = jdbc;
    }

    record Closure(@Pattern(regexp = "[^\\x00]*") String endReason) {}

    record Closed(UUID rfqVendorId, OffsetDateTime negoClosedAt, String negoClosedBy) {}

    @Transactional
    Closed close(UUID rfqVendorId, String key, Closure request) {
        String buyer = lines.buyer();
        UUID lineId = support.vendor(rfqVendorId).purchaseRequestLineId();
        lines.owned(lineId);
        if (request.endReason() == null || request.endReason().isBlank()) {
            throw new ApiException(ErrorCode.REASON_REQUIRED, "협상을 끝내는 사유를 입력해 주세요.");
        }
        lines.serialize("NEGOTIATION_CLOSURE/" + key);
        var line = lines.lock(lineId);
        // 협상을 다시 시작한 뒤 앞 종료 요청이 되풀이돼도 새 협상을 끝내지 않는다.
        var before =
                jdbc.sql(
                                """
                                SELECT target_id AS rfq_vendor_id, created_at AS nego_closed_at, actor AS nego_closed_by FROM venfit.work_record
                                WHERE tenant_id = ? AND kind = 'STATUS_CHANGED' AND target_type = 'RFQ_VENDOR' AND from_status = 'NEGOTIATING' AND detail ->> 'request_key' = ?\
                                """)
                        .params(access.tenantId(), key)
                        .query(Closed.class)
                        .optional();
        if (before.isPresent()) {
            if (!before.get().rfqVendorId().equals(rfqVendorId)) {
                throw new ApiException(
                        ErrorCode.IDEMPOTENCY_CONFLICT, "같은 요청 키로 다른 업체의 협상을 끝냈습니다.");
            }
            return before.get();
        }
        Vendor vendor = support.vendor(rfqVendorId);
        if (vendor.negoClosedAt() != null) {
            return new Closed(rfqVendorId, vendor.negoClosedAt(), vendor.negoClosedBy());
        }
        if (!vendor.negotiating()) {
            throw new ApiException(ErrorCode.VENDOR_NOT_ELIGIBLE, "협상 중인 업체가 아닙니다.");
        }
        lines.requireMailable(line, "NEGOTIATION_MAIL", rfqVendorId);
        if (drafts.sending(rfqVendorId, "NEGOTIATION_MAIL", "REINQUIRY_MAIL")) {
            throw new ApiException(ErrorCode.SEND_IN_PROGRESS, "보내는 중이거나 결과를 확인하고 있는 메일이 있습니다.");
        }
        jdbc.sql(
                        "UPDATE venfit.draft SET status = 'CLOSED', updated_at = now() WHERE rfq_vendor_id = ? AND ((kind = 'NEGOTIATION_MAIL' AND status"
                                + MailDrafts.LIVE
                                + ") OR (kind = 'NEGO_TARGET' AND status IN ('CONDITION_WAIT', 'APPROVAL_WAIT')))")
                .param(rfqVendorId)
                .update();
        String status = support.validQuote(rfqVendorId).isPresent() ? "QUOTED" : "QUOTE_REVIEW";
        Closed closed =
                jdbc.sql(
                                """
                                UPDATE venfit.rfq_vendor SET status = ?, nego_closed_at = now(), nego_closed_by = ?, updated_at = now() WHERE rfq_vendor_id = ?
                                RETURNING rfq_vendor_id, nego_closed_at, nego_closed_by\
                                """)
                        .params(status, buyer, rfqVendorId)
                        .query(Closed.class)
                        .single();
        records.vendorStatus(
                "USER",
                buyer,
                lineId,
                rfqVendorId,
                "NEGOTIATING",
                status,
                Map.of("end_reason", request.endReason(), "request_key", key));
        return closed;
    }
}
