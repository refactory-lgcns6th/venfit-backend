package com.venfit.backend.purchase;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.erpclient.ErpClient;
import com.venfit.backend.erpclient.ErpClient.PrDetail;
import com.venfit.backend.erpclient.ErpClient.PrDetailLine;
import com.venfit.backend.rfq.RfqLines;
import com.venfit.backend.rfq.WorkRecords;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** E-02. ERP가 삭제됐다고 알려 준 품목행의 남은 업무를 끝낸다. 이미 시작한 발송과 전송은 건드리지 않는다. */
@Service
public class PrDeletions {

    private static final Logger log = LoggerFactory.getLogger(PrDeletions.class);
    private static final String ACTOR = "SYSTEM";

    private final JdbcClient jdbc;
    private final Access access;
    private final ErpClient erp;
    private final RfqLines rfqLines;
    private final WorkRecords records;
    private final TransactionTemplate tx;
    private final JsonMapper json;

    PrDeletions(
            JdbcClient jdbc,
            Access access,
            ErpClient erp,
            RfqLines rfqLines,
            WorkRecords records,
            TransactionTemplate tx,
            JsonMapper json) {
        this.jdbc = jdbc;
        this.access = access;
        this.erp = erp;
        this.rfqLines = rfqLines;
        this.records = records;
        this.tx = tx;
        this.json = json;
    }

    private record Request(UUID purchaseRequestId, String erpPrNo) {}

    private record Line(UUID id, String erpLineRef, boolean closed, boolean gone) {}

    private record Vendor(UUID id, String status) {}

    public void run() {
        List<Request> requests =
                jdbc.sql(
                                """
                                SELECT p.purchase_request_id, p.erp_pr_no FROM venfit.purchase_request p
                                WHERE p.tenant_id = ? AND p.status = 'REGISTERED' AND p.erp_pr_no IS NOT NULL
                                  AND EXISTS (SELECT 1 FROM venfit.purchase_request_line l WHERE l.purchase_request_id = p.purchase_request_id AND l.closed_at IS NULL)
                                ORDER BY random()
                                """)
                        .param(access.tenantId())
                        .query(Request.class)
                        .list();
        int down = 0;
        for (Request request : requests) {
            try {
                check(request);
                down = 0;
            } catch (RuntimeException e) {
                // 조회 실패와 404는 삭제가 아니다. 다음 차례에 다시 본다.
                Object cause =
                        e instanceof ApiException api ? api.code() : e.getClass().getSimpleName();
                log.warn(
                        "ERP 구매요청 삭제 확인을 못 했다. purchaseRequestId={} 원인={}",
                        request.purchaseRequestId(),
                        cause);
                // ERP가 멈췄으면 이번 차례를 끝낸다. 예약 작업이 스레드 하나를 함께 쓴다. 몇 건만 계속 실패해도 나머지를 볼 수 있게 연속 횟수로 정하고
                // 순서를 섞는다.
                down = cause == ErrorCode.ERP_UNAVAILABLE ? down + 1 : 0;
                if (down == 3) {
                    return;
                }
            }
        }
    }

    private void check(Request request) {
        PrDetail pr = erp.pr(access.erpReadToken(), request.erpPrNo()).data();
        if (!request.erpPrNo().equals(pr.prNo())) {
            throw new IllegalStateException("다른 구매요청의 응답");
        }
        Map<String, Boolean> deleted =
                pr.lines().stream()
                        .collect(
                                Collectors.toMap(
                                        PrDetailLine::lineNo,
                                        l -> Boolean.TRUE.equals(l.deleted())));
        if (deleted.containsValue(true)) {
            tx.executeWithoutResult(s -> close(request.purchaseRequestId(), deleted));
        }
        // 삭제를 먼저 확정하고, 남은 품목행이 있을 때만 비어 있는 담당 구매자를 채운다.
        String buyer = PrSubmissions.buyer(pr, request.erpPrNo());
        if (buyer != null && deleted.containsValue(false)) {
            tx.executeWithoutResult(s ->
                    PrSubmissions.fillBuyer(
                            jdbc, access.tenantId(), request.purchaseRequestId(), buyer));
        }
    }

    private void close(UUID requestId, Map<String, Boolean> deleted) {
        // 품목행을 잡은 쪽이 구매요청을 참조하는 행을 넣을 수 있게 키는 잠그지 않는다.
        String buyer =
                jdbc.sql(
                                "SELECT COALESCE(buyer_emp_no, '') FROM venfit.purchase_request WHERE purchase_request_id = ? FOR NO KEY UPDATE")
                        .param(requestId)
                        .query(String.class)
                        .single();
        for (UUID id :
                jdbc.sql(
                                "SELECT purchase_request_line_id FROM venfit.purchase_request_line WHERE purchase_request_id = ? ORDER BY purchase_request_line_id")
                        .param(requestId)
                        .query(UUID.class)
                        .list()) {
            rfqLines.lock(id);
        }
        List<Line> lines =
                jdbc.sql(
                                "SELECT purchase_request_line_id AS id, erp_line_ref, closed_at IS NOT NULL AS closed, COALESCE(closed_reason = 'LINE_DELETED', false) AS gone FROM venfit.purchase_request_line WHERE purchase_request_id = ? ORDER BY line_no")
                        .param(requestId)
                        .query(Line.class)
                        .list();
        List<UUID> closing =
                lines.stream()
                        .filter(l -> !l.closed() && deleted.getOrDefault(l.erpLineRef(), false))
                        .map(Line::id)
                        .toList();
        if (closing.isEmpty()) {
            return;
        }
        // 응답에 없는 품목행이 있으면 전체 삭제로 보지 않는다. 전에 삭제로 닫은 품목행은 응답에서 빠져도 삭제된 것이다.
        boolean whole =
                !deleted.containsValue(false)
                        && lines.stream()
                                .allMatch(l -> deleted.getOrDefault(l.erpLineRef(), l.gone()));
        String reason = whole ? "PR_DELETED" : "LINE_DELETED";
        for (UUID id : closing) {
            closeLine(id, reason);
        }
        if (whole) {
            jdbc.sql(
                            "UPDATE venfit.purchase_request SET status = 'DELETED', deleted_at = now(), updated_at = now() WHERE purchase_request_id = ?")
                    .param(requestId)
                    .update();
        }
        if (!buyer.isEmpty()) {
            notify(requestId, buyer, closing, whole);
        }
    }

    private void closeLine(UUID lineId, String reason) {
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET closed_at = now(), closed_reason = ?, updated_at = now() WHERE purchase_request_line_id = ?")
                .params(reason, lineId)
                .update();
        // 통지 메일은 끝난 품목행에서 보낸다. 실행을 시작한 초안(EXECUTING, PARTIAL, CORRECTION_WAIT, REPLY_REVIEW_WAIT)은
        // 결과를 계속 확인한다.
        List<UUID> drafts =
                jdbc.sql(
                                """
                                UPDATE venfit.draft d SET status = 'CLOSED', updated_at = now()
                                WHERE d.kind <> 'NOTICE_MAIL' AND d.status IN ('WRITING', 'CONDITION_WAIT', 'LEGAL_REVIEW', 'ACK_WAIT', 'APPROVAL_WAIT', 'HOLD')
                                  AND (d.purchase_request_line_id = :line OR d.rfq_vendor_id IN (
                                      SELECT v.rfq_vendor_id FROM venfit.rfq_vendor v JOIN venfit.rfq r ON r.rfq_id = v.rfq_id WHERE r.purchase_request_line_id = :line))
                                RETURNING d.draft_id
                                """)
                        .param("line", lineId)
                        .query(UUID.class)
                        .list();
        if (!drafts.isEmpty()) {
            jdbc.sql(
                            """
                            UPDATE venfit.approval SET effect_status = 'EXPIRED', updated_at = now()
                            WHERE effect_status = 'VALID' AND draft_version_id IN (SELECT draft_version_id FROM venfit.draft_version WHERE draft_id IN (:drafts))
                            """)
                    .param("drafts", drafts)
                    .update();
        }
        jdbc.sql(
                        "UPDATE venfit.rfq SET status = 'ENDED', updated_at = now() WHERE purchase_request_line_id = ? AND status = 'OPEN'")
                .param(lineId)
                .update();
        // 발송 결과를 확인하는 업체는 MailSends가 결과를 정할 때 끝낸다.
        List<Vendor> vendors =
                jdbc.sql(
                                """
                                SELECT v.rfq_vendor_id AS id, v.status FROM venfit.rfq_vendor v JOIN venfit.rfq r ON r.rfq_id = v.rfq_id
                                WHERE r.purchase_request_line_id = ? AND v.status NOT IN ('REMOVED', 'ENDED', 'SEND_RESULT_WAIT') ORDER BY v.rfq_vendor_id FOR UPDATE OF v
                                """)
                        .param(lineId)
                        .query(Vendor.class)
                        .list();
        for (Vendor vendor : vendors) {
            jdbc.sql(
                            "UPDATE venfit.rfq_vendor SET status = 'ENDED', updated_at = now() WHERE rfq_vendor_id = ?")
                    .param(vendor.id())
                    .update();
            records.vendorStatus(
                    "SCHEDULE",
                    ACTOR,
                    lineId,
                    vendor.id(),
                    vendor.status(),
                    "ENDED",
                    Map.of("reason", reason));
        }
        records.add(
                "STATUS_CHANGED",
                "SCHEDULE",
                ACTOR,
                lineId,
                "PURCHASE_REQUEST_LINE",
                lineId,
                null,
                reason,
                Map.of("reason", reason));
    }

    private void notify(UUID requestId, String buyer, List<UUID> lineIds, boolean whole) {
        // 품목행은 한 번만 닫히므로 닫힌 품목행으로 만든 번호는 같은 삭제에 하나뿐이다.
        jdbc.sql(
                        """
                        INSERT INTO venfit.notification (tenant_id, recipient_emp_no, kind, purchase_request_id, target_ref, message, status, event_id)
                        VALUES (?, ?, 'PR_DELETED', ?, ?::jsonb, ?, 'PENDING', ?) ON CONFLICT DO NOTHING
                        """)
                .params(
                        access.tenantId(),
                        buyer,
                        requestId,
                        json.writeValueAsString(
                                Map.of(
                                        "eventScope",
                                        whole ? "PR" : "LINE",
                                        "purchaseRequestLineIds",
                                        new ArrayList<>(lineIds))),
                        whole
                                ? "ERP에서 구매요청이 삭제돼 남은 업무를 끝냈습니다."
                                : "ERP에서 품목 " + lineIds.size() + "건이 삭제돼 그 품목의 업무를 끝냈습니다.",
                        "PR_DELETED/" + lineIds.getFirst())
                .update();
    }

    /** 평일 업무 시간에만 확인한다. 기본은 꺼져 있다. */
    @Configuration
    @EnableScheduling
    @ConditionalOnProperty("venfit.purchase.deletion-check-enabled")
    static class DeletionPolling {

        private final PrDeletions deletions;

        DeletionPolling(PrDeletions deletions) {
            this.deletions = deletions;
        }

        @Scheduled(
                cron = "${venfit.purchase.deletion-check-cron:0 0 9-17 * * MON-FRI}",
                zone = "Asia/Seoul")
        void poll() {
            deletions.run();
        }
    }
}
