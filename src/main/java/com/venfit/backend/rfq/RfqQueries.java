package com.venfit.backend.rfq;

import com.venfit.backend.common.Access;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** U-051, T-35 견적요청 상세와 업체별 상태. U-050 전의 회신 기한은 기본값이라 보여 주지 않는다. */
@Service
public class RfqQueries {

    private final RfqLines lines;
    private final Access access;
    private final JdbcClient jdbc;
    private final JsonMapper json;

    RfqQueries(RfqLines lines, Access access, JdbcClient jdbc, JsonMapper json) {
        this.lines = lines;
        this.access = access;
        this.jdbc = jdbc;
        this.json = json;
    }

    public record RfqView(
            UUID rfqId,
            UUID purchaseRequestLineId,
            String erpPrNo,
            String rfqType,
            JsonNode conditions,
            OffsetDateTime replyDeadline,
            String status,
            JsonNode snapshot,
            List<VendorView> vendors) {}

    public record VendorView(
            UUID rfqVendorId,
            long vendorId,
            String vendorName,
            String status,
            OffsetDateTime replyDeadline,
            boolean needsBuyerReply,
            String exclusionReason,
            Map<String, Integer> sentCounts,
            List<DraftSummary> drafts) {}

    public record DraftSummary(UUID draftId, String kind, String status, OffsetDateTime sentAt) {}

    private record Row(
            UUID rfqId,
            UUID purchaseRequestLineId,
            String rfqType,
            String snapshot,
            OffsetDateTime replyDeadline,
            String status) {}

    /** 품목행의 가장 최근 견적요청. 없으면 null이다. */
    public RfqView latest(UUID purchaseRequestLineId) {
        lines.owned(purchaseRequestLineId);
        return jdbc.sql(
                        "SELECT rfq_id FROM venfit.rfq WHERE purchase_request_line_id = ? AND tenant_id = ? ORDER BY created_at DESC, rfq_id DESC LIMIT 1")
                .params(purchaseRequestLineId, access.tenantId())
                .query(UUID.class)
                .optional()
                .map(this::rfq)
                .orElse(null);
    }

    @Transactional(readOnly = true)
    RfqView rfq(UUID rfqId) {
        lines.buyer();
        Row rfq = row(rfqId);
        return view(rfq, lines.owned(rfq.purchaseRequestLineId()), null);
    }

    /** T-35. 다른 업체는 이름도 주지 않는다. */
    @Transactional(readOnly = true)
    RfqView forAgent(UUID headerLineId, UUID rfqVendorId) {
        UUID rfqId =
                jdbc.sql(
                                "SELECT rfq_id FROM venfit.rfq_vendor WHERE rfq_vendor_id = ? AND tenant_id = ?")
                        .params(rfqVendorId, access.tenantId())
                        .query(UUID.class)
                        .optional()
                        .orElseThrow(RfqLines::notFound);
        Row rfq = row(rfqId);
        RfqLines.requireSameLine(headerLineId, rfq.purchaseRequestLineId());
        return view(rfq, lines.get(rfq.purchaseRequestLineId()), rfqVendorId);
    }

    private Row row(UUID rfqId) {
        return jdbc.sql(
                        "SELECT rfq_id, purchase_request_line_id, rfq_type, snapshot, reply_deadline, status FROM venfit.rfq WHERE rfq_id = ? AND tenant_id = ?")
                .params(rfqId, access.tenantId())
                .query(Row.class)
                .optional()
                .orElseThrow(RfqLines::notFound);
    }

    private RfqView view(Row rfq, RfqLines.Line line, UUID onlyVendorId) {
        ObjectNode snapshot = (ObjectNode) json.readTree(rfq.snapshot());
        JsonNode conditions = snapshot.remove("conditions");
        var vendors = vendors(rfq.rfqId());
        return new RfqView(
                rfq.rfqId(),
                rfq.purchaseRequestLineId(),
                line.erpPrNo(),
                rfq.rfqType(),
                conditions,
                vendors.stream().anyMatch(v -> v.replyDeadline() != null)
                        ? rfq.replyDeadline()
                        : null,
                rfq.status(),
                snapshot,
                vendors.stream()
                        .filter(v -> onlyVendorId == null || onlyVendorId.equals(v.rfqVendorId()))
                        .toList());
    }

    private List<VendorView> vendors(UUID rfqId) {
        return jdbc.sql(
                        """
                        SELECT v.rfq_vendor_id, v.vendor_id, c.vendor_name, v.status, CASE WHEN\s\
                        """
                                + RfqTargets.CONFIRMED
                                + """
                                        THEN v.reply_deadline END AS reply_deadline, v.needs_buyer_reply, v.exclusion_reason,
                                       (SELECT count(*) FROM venfit.mail_message m WHERE m.rfq_vendor_id = v.rfq_vendor_id AND m.direction = 'OUT' AND m.mail_kind = 'REMINDER') AS reminder,
                                       (SELECT count(*) FROM venfit.mail_message m WHERE m.rfq_vendor_id = v.rfq_vendor_id AND m.direction = 'OUT' AND m.mail_kind = 'REINQUIRY') AS reinquiry,
                                       (SELECT count(*) FROM venfit.mail_message m WHERE m.rfq_vendor_id = v.rfq_vendor_id AND m.direction = 'OUT' AND m.mail_kind = 'NEGOTIATION') AS negotiation
                                FROM venfit.rfq_vendor v JOIN venfit.rfq r ON r.rfq_id = v.rfq_id LEFT JOIN common_mirror.vendor c ON c.vendor_id = v.vendor_id
                                WHERE v.rfq_id = ? ORDER BY v.selected_at, v.vendor_id\
                                """)
                .param(rfqId)
                .query((rs, i) -> {
                    UUID id = rs.getObject("rfq_vendor_id", UUID.class);
                    return new VendorView(
                            id,
                            rs.getLong("vendor_id"),
                            rs.getString("vendor_name"),
                            rs.getString("status"),
                            rs.getObject("reply_deadline", OffsetDateTime.class),
                            rs.getBoolean("needs_buyer_reply"),
                            rs.getString("exclusion_reason"),
                            Map.of(
                                    "REMINDER",
                                    rs.getInt("reminder"),
                                    "REINQUIRY",
                                    rs.getInt("reinquiry"),
                                    "NEGOTIATION",
                                    rs.getInt("negotiation")),
                            drafts(id));
                })
                .list();
    }

    private List<DraftSummary> drafts(UUID rfqVendorId) {
        return jdbc.sql(
                        """
                        SELECT draft_id, kind, status, completed_at AS sent_at FROM venfit.draft WHERE rfq_vendor_id = ? AND kind LIKE '%\\_MAIL' ORDER BY created_at\
                        """)
                .param(rfqVendorId)
                .query(DraftSummary.class)
                .list();
    }
}
