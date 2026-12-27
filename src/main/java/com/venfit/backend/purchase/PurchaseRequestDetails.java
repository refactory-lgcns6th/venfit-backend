package com.venfit.backend.purchase;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.rfq.RfqLines;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** U-021 구매요청 상세의 열람 권한과 진행 단계. */
@Service
class PurchaseRequestDetails {

    private final Access access;
    private final JdbcClient jdbc;

    PurchaseRequestDetails(Access access, JdbcClient jdbc) {
        this.access = access;
        this.jdbc = jdbc;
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

    /** stage는 추천이 끝나기 전이면 null이다. */
    record LineStage(UUID purchaseRequestLineId, int lineNo, boolean closed, Stage stage) {}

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
     * 묶음을 DONE으로 바꿀 때 이미 따졌다.
     */
    List<LineStage> lineStages(UUID purchaseRequestId) {
        return jdbc.sql(
                        """
                        SELECT l.purchase_request_line_id, l.line_no, l.closed_at IS NOT NULL AS closed,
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
                .query(LineStage.class)
                .list();
    }

    /** 가장 늦은 품목행의 단계. 삭제로 끝난 행은 더 나아가지 않으므로 빼고, 모두 끝났으면 전체로 본다. */
    static Stage slowest(List<LineStage> lines) {
        var open = lines.stream().filter(l -> !l.closed()).toList();
        return (open.isEmpty() ? lines : open)
                .stream()
                        .min(
                                Comparator.comparing(
                                        LineStage::stage,
                                        Comparator.nullsFirst(Comparator.naturalOrder())))
                        .map(LineStage::stage)
                        .orElse(null);
    }
}
