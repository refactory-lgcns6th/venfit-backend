package com.venfit.backend.purchase;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.rfq.RfqLines;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** U-021 구매요청 상세. 저장된 내용만 읽고 아무것도 바꾸지 않는다. */
@Service
class PurchaseRequestDetails {

    private final Access access;
    private final JdbcClient jdbc;
    private final JsonMapper json;

    PurchaseRequestDetails(Access access, JdbcClient jdbc, JsonMapper json) {
        this.access = access;
        this.jdbc = jdbc;
        this.json = json;
    }

    /** 등록 뒤 진행 단계. 늦은 단계부터 적는다. */
    enum Stage {
        RECOMMEND,
        RFQ,
        REPLY,
        COMPARE,
        ERP_TRANSFER
    }

    /** 현재 사용자가 어느 자격으로 볼 수 있는지. 둘 다일 수 있다. */
    record Viewer(boolean requester, boolean buyer) {}

    /** 요청자에게 보이는 상세. 담당자에게만 보이는 값은 넣지 않는다. */
    record RequesterDetail(
            String erpPrNo,
            String status,
            String erpDocStatus,
            Stage stage,
            List<Line> lines,
            Instant asOf) {}

    /** stage는 추천이 끝나기 전이면 null이다. */
    record Line(
            int lineNo,
            String itemName,
            JsonNode specs,
            String requestedQty,
            String requestedUom,
            String erpQty,
            String erpUom,
            JsonNode conversionEvidence,
            LocalDate requestedDeliveryDate,
            Stage stage,
            boolean onHold,
            @JsonInclude(JsonInclude.Include.NON_NULL) String closedReason,
            @JsonInclude(JsonInclude.Include.NON_NULL) Instant closedAt) {}

    private record Header(String erpPrNo, String status) {}

    /** erpDocStatus는 A-03으로 확인한 값이다. 확인하지 못했으면 null을 받는다. */
    RequesterDetail requesterDetail(UUID purchaseRequestId, String erpDocStatus) {
        if (!viewer(purchaseRequestId).requester()) {
            throw RfqLines.notFound();
        }
        Instant asOf = Instant.now();
        Header header =
                jdbc.sql(
                                "SELECT erp_pr_no, status FROM venfit.purchase_request WHERE purchase_request_id = ? AND tenant_id = ?")
                        .params(purchaseRequestId, access.tenantId())
                        .query(Header.class)
                        .single();
        List<Line> lines = lines(purchaseRequestId);
        return new RequesterDetail(
                header.erpPrNo(), header.status(), erpDocStatus, slowest(lines), lines, asOf);
    }

    /** 본인 요청도 담당 요청도 아니면 없는 것으로 답한다. */
    Viewer viewer(UUID purchaseRequestId) {
        var user = access.currentUser();
        boolean requester = user.roles().contains(Role.REQUESTER);
        boolean buyer = user.roles().contains(Role.BUYER);
        if (!requester && !buyer) {
            throw new ApiException(ErrorCode.FORBIDDEN, "구매 요청자와 구매 담당자만 볼 수 있습니다.");
        }
        return jdbc.sql(
                        """
                        SELECT ? AND requester_emp_no = ? AS requester, ? AND COALESCE(buyer_emp_no = ?, false) AS buyer
                        FROM venfit.purchase_request WHERE purchase_request_id = ? AND tenant_id = ?\
                        """)
                .params(
                        requester,
                        user.empNo(),
                        buyer,
                        user.empNo(),
                        purchaseRequestId,
                        access.tenantId())
                .query(Viewer.class)
                .optional()
                .filter(v -> v.requester() || v.buyer())
                .orElseThrow(RfqLines::notFound);
    }

    /**
     * 품목행마다 도달한 가장 앞선 단계. ERP 전송은 접수를 모두 확인해 끝난 묶음이 있고, 보낸 뒤 아직 끝나지 않은 묶음이 없을 때다. 담당자가 뺀 업체와 견적 일치는
     * 묶음을 DONE으로 바꿀 때 이미 따졌다. 보류는 같은 범위(품목행 또는 구매요청 전체)의 HOLD 뒤에 RESUME이 없는 것이다.
     */
    List<Line> lines(UUID purchaseRequestId) {
        return jdbc.sql(
                        """
                        SELECT l.line_no, l.item_name, l.specs, l.requested_qty, l.requested_uom, l.erp_qty, l.erp_uom, l.conversion_evidence,
                               l.requested_delivery_date, l.closed_reason, l.closed_at,
                               EXISTS (SELECT 1 FROM venfit.work_record h
                                       WHERE h.kind = 'HOLD' AND h.purchase_request_id = l.purchase_request_id
                                         AND (h.purchase_request_line_id = l.purchase_request_line_id OR h.purchase_request_line_id IS NULL)
                                         AND NOT EXISTS (SELECT 1 FROM venfit.work_record r
                                                         WHERE r.kind = 'RESUME' AND r.purchase_request_id = h.purchase_request_id
                                                           AND r.purchase_request_line_id IS NOT DISTINCT FROM h.purchase_request_line_id
                                                           AND r.work_record_id > h.work_record_id)) AS on_hold,
                               CASE WHEN t.done AND NOT t.unfinished THEN 'ERP_TRANSFER'
                                    WHEN w.compared THEN 'COMPARE'
                                    WHEN w.replied THEN 'REPLY'
                                    WHEN w.sent THEN 'RFQ'
                                    WHEN w.recommended THEN 'RECOMMEND' END AS stage
                        FROM venfit.purchase_request_line l
                        CROSS JOIN LATERAL (
                            SELECT bool_or(kind = 'COMPARISON_CREATED') AS compared, bool_or(kind = 'REPLY_RECEIVED') AS replied,
                                   bool_or(kind = 'MAIL_SENT') AS sent, bool_or(kind = 'RECOMMEND_DONE') AS recommended
                            FROM venfit.work_record WHERE tenant_id = l.tenant_id AND purchase_request_line_id = l.purchase_request_line_id) w
                        CROSS JOIN LATERAL (
                            SELECT bool_or(d.status = 'DONE') AS done,
                                   bool_or(d.status NOT IN ('DONE', 'CLOSED') AND EXISTS (
                                       SELECT 1 FROM venfit.handoff_receipt r JOIN venfit.draft_version dv ON dv.draft_version_id = r.draft_version_id
                                       WHERE dv.draft_id = d.draft_id)) AS unfinished
                            FROM venfit.draft d WHERE d.purchase_request_line_id = l.purchase_request_line_id AND d.kind = 'ERP_TRANSFER') t
                        WHERE l.purchase_request_id = ? AND l.tenant_id = ? ORDER BY l.line_no\
                        """)
                .params(purchaseRequestId, access.tenantId())
                .query(this::line)
                .list();
    }

    private Line line(ResultSet rs, int row) throws SQLException {
        String stage = rs.getString("stage");
        var closedAt = rs.getObject("closed_at", OffsetDateTime.class);
        return new Line(
                rs.getInt("line_no"),
                rs.getString("item_name"),
                tree(rs.getString("specs")),
                rs.getString("requested_qty"),
                rs.getString("requested_uom"),
                rs.getString("erp_qty"),
                rs.getString("erp_uom"),
                tree(rs.getString("conversion_evidence")),
                rs.getObject("requested_delivery_date", LocalDate.class),
                stage == null ? null : Stage.valueOf(stage),
                rs.getBoolean("on_hold"),
                rs.getString("closed_reason"),
                closedAt == null ? null : closedAt.toInstant());
    }

    private JsonNode tree(String value) {
        return value == null ? null : json.readTree(value);
    }

    /** 가장 늦은 품목행의 단계. 삭제로 끝난 행은 더 나아가지 않으므로 빼고, 모두 끝났으면 전체로 본다. */
    static Stage slowest(List<Line> lines) {
        var open = lines.stream().filter(l -> l.closedAt() == null).toList();
        return (open.isEmpty() ? lines : open)
                .stream()
                        .min(
                                Comparator.comparing(
                                        Line::stage,
                                        Comparator.nullsFirst(Comparator.naturalOrder())))
                        .map(Line::stage)
                        .orElse(null);
    }
}
