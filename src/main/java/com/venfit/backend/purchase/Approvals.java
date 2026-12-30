package com.venfit.backend.purchase;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.Page;
import com.venfit.backend.rfq.ReplyCollector;
import com.venfit.backend.rfq.RfqLines;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/** U-034 승인 대기 목록. 무엇을 승인할 수 있는지는 U-021의 nextActions와 같은 조건을 쓴다. */
@Service
class Approvals {

    /** 보류하지 않았거나 끝난 품목행. 끝난 행의 통지 메일은 보류와 관계없이 승인한다. 부르는 쪽이 어느 품목행인지 이어 쓴다. */
    static final String LINE =
            """
            SELECT l.purchase_request_line_id AS id, l.line_no,
                   l.closed_at IS NULL AND p.deleted_at IS NULL AND p.status NOT IN ('DELETED', 'CANCELLED') AS open,
                   EXISTS (SELECT 1 FROM venfit.quote_comparison c
                           WHERE c.purchase_request_line_id = l.purchase_request_line_id AND c.status = 'CONFIRMED') AS selected
            FROM venfit.purchase_request_line l JOIN venfit.purchase_request p ON p.purchase_request_id = l.purchase_request_id
            WHERE l.tenant_id = ? AND (l.closed_at IS NOT NULL OR NOT\s\
            """
                    + PurchaseRequestDetails.ON_HOLD
                    + ") AND ";

    /** 회신을 받아야 하는 메일만 업체의 회신 기한을 기한으로 본다. */
    private static final String DUE =
            " CASE WHEN d.kind IN ('RFQ_MAIL', 'REMINDER_MAIL') THEN v.reply_deadline END ";

    /** LINE의 품목행에서 상태로 보아 지금 승인할 수 있는 최신 판. 수신자, 대체 모델 재확인, 견적의 최신 여부, ERP 확인은 각 승인 API가 한다. */
    static final String WAITING =
            "SELECT d.kind, d.draft_id, n.draft_version_id, n.version_no, n.payload_hash, l.id, l.line_no, v.vendor_id, d.created_at,"
                    + DUE
                    + """
                    AS due_at
                    FROM line l JOIN venfit.rfq r ON r.purchase_request_line_id = l.id JOIN venfit.rfq_vendor v ON v.rfq_id = r.rfq_id
                    JOIN venfit.draft d ON d.rfq_vendor_id = v.rfq_vendor_id AND d.status = 'APPROVAL_WAIT'
                    JOIN venfit.draft_version n ON n.draft_id = d.draft_id AND n.version_no = d.current_version_no
                    WHERE CASE WHEN d.kind = 'NOTICE_MAIL' THEN true
                               WHEN NOT l.open OR r.status <> 'OPEN' THEN false
                               WHEN d.kind = 'RFQ_MAIL' THEN true
                               WHEN l.selected THEN false
                               WHEN d.kind = 'NEGO_TARGET' THEN v.status = 'NEGOTIATING'
                               WHEN d.kind = 'NEGOTIATION_MAIL' THEN NOT (n.price_cut_requested AND n.legal_review IS NULL)
                               WHEN d.kind = 'REMINDER_MAIL' THEN v.status IN ('REPLY_WAIT', 'REPLY_CHECK_WAIT') AND v.reply_deadline > now() AND NOT\s\
                    """
                    + ReplyCollector.UNLINKED
                    + """
                    ELSE true END
                      AND NOT EXISTS (SELECT 1 FROM venfit.execution e JOIN venfit.draft_version s ON s.draft_version_id = e.target_id
                                      WHERE s.draft_id = d.draft_id AND e.action = 'MAIL_SEND' AND e.status IN ('STARTED', 'UNKNOWN', 'SUCCEEDED'))
                    UNION ALL
                    SELECT d.kind, d.draft_id, n.draft_version_id, n.version_no, n.payload_hash, l.id, l.line_no, NULL, d.created_at, NULL
                    FROM line l JOIN venfit.draft d ON d.purchase_request_line_id = l.id
                    JOIN venfit.draft_version n ON n.draft_id = d.draft_id AND n.version_no = d.current_version_no
                    WHERE l.open AND l.selected AND d.kind = 'ERP_TRANSFER' AND d.status = 'APPROVAL_WAIT'
                      AND jsonb_array_length(n.content -> 'quotes') > 0\
                    """;

    /** WAITING의 항목을 승인하는 일의 이름. */
    static final String ACTION =
            "CASE kind WHEN 'NEGO_TARGET' THEN 'APPROVE_NEGOTIATION_TARGET' WHEN 'ERP_TRANSFER' THEN 'APPROVE_ERP_TRANSFER' ELSE 'APPROVE_MAIL' END";

    private final RfqLines lines;
    private final Access access;
    private final JdbcClient jdbc;

    Approvals(RfqLines lines, Access access, JdbcClient jdbc) {
        this.lines = lines;
        this.access = access;
        this.jdbc = jdbc;
    }

    /** draft.kind와 같다. */
    enum Type {
        RFQ_MAIL,
        REMINDER_MAIL,
        REINQUIRY_MAIL,
        NEGOTIATION_MAIL,
        NOTICE_MAIL,
        NEGO_TARGET,
        ERP_TRANSFER
    }

    record Approval(
            Type type,
            UUID draftId,
            UUID purchaseRequestLineId,
            Long vendorId,
            String vendorName,
            int versionNo,
            String payloadHash,
            Instant dueAt,
            Instant createdAt) {}

    /** 정렬에 쓰는 세 값. 쪽을 넘기는 사이 기한이 바뀌어도 빠지는 항목이 없게 조회한 때의 값을 담는다. 기한이 없으면 비워 둔다. */
    private record Cursor(String dueAt, String createdAt, UUID draftId) {

        static Cursor of(Approval last) {
            return new Cursor(
                    last.dueAt() == null ? "" : last.dueAt().toString(),
                    last.createdAt().toString(),
                    last.draftId());
        }

        static Cursor parse(String value) {
            try {
                String[] parts = value.split("_", 3);
                return new Cursor(
                        parts[0].isEmpty() ? null : time(parts[0]),
                        time(parts[1]),
                        UUID.fromString(parts[2]));
            } catch (DateTimeParseException
                    | IllegalArgumentException
                    | ArrayIndexOutOfBoundsException e) {
                throw PurchaseRequestDetails.invalid("cursor");
            }
        }

        private static String time(String value) {
            return PurchaseRequestDetails.timestamp("cursor", Instant.parse(value));
        }

        @Override
        public String toString() {
            return dueAt + "_" + createdAt + "_" + draftId;
        }
    }

    /** 담당자 본인의 것을 기한이 이른 순서로 준다. 기한이 없으면 뒤에 둔다. */
    Page<Approval> list(Type type, String cursor, Integer limit) {
        String buyer = lines.buyer();
        int size = Page.limit(limit);
        String kind = type == null ? null : type.name();
        Cursor after = StringUtils.hasText(cursor) ? Cursor.parse(cursor) : null;
        UUID afterId = after == null ? null : after.draftId();
        var rows =
                jdbc.sql(
                                "WITH line AS ("
                                        + LINE
                                        + "p.buyer_emp_no = ?), waiting AS ("
                                        + WAITING
                                        + """
                                        )
                                        SELECT w.*, CASE WHEN w.vendor_id IS NOT NULL THEN COALESCE(m.vendor_name, w.vendor_id::text) END AS vendor_name
                                        FROM waiting w LEFT JOIN common_mirror.vendor m ON m.vendor_id = w.vendor_id
                                        WHERE (?::text IS NULL OR w.kind = ?)
                                          AND (?::uuid IS NULL OR (COALESCE(w.due_at, 'infinity'), w.created_at, w.draft_id)
                                              > (COALESCE(?::timestamptz, 'infinity'), ?::timestamptz, ?::uuid))
                                        ORDER BY COALESCE(w.due_at, 'infinity'), w.created_at, w.draft_id LIMIT ?\
                                        """)
                        .params(
                                access.tenantId(),
                                buyer,
                                kind,
                                kind,
                                afterId,
                                after == null ? null : after.dueAt(),
                                after == null ? null : after.createdAt(),
                                afterId,
                                size + 1)
                        .query((rs, i) -> {
                            var due = rs.getObject("due_at", OffsetDateTime.class);
                            return new Approval(
                                    Type.valueOf(rs.getString("kind")),
                                    rs.getObject("draft_id", UUID.class),
                                    rs.getObject("id", UUID.class),
                                    rs.getObject("vendor_id", Long.class),
                                    rs.getString("vendor_name"),
                                    rs.getInt("version_no"),
                                    rs.getString("payload_hash"),
                                    due == null ? null : due.toInstant(),
                                    rs.getObject("created_at", OffsetDateTime.class).toInstant());
                        })
                        .list();
        return Page.of(rows, size, Cursor::of);
    }
}
