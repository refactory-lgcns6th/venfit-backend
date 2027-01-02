package com.venfit.backend.rfq;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** 견적요청이 걸린 품목행의 담당자 확인, 상태, 잠금. 견적요청·초안·발송의 상태는 모두 품목행을 잠근 뒤 바꾼다. */
@Component
public class RfqLines {

    private final JdbcClient jdbc;
    private final Access access;

    RfqLines(JdbcClient jdbc, Access access) {
        this.jdbc = jdbc;
        this.access = access;
    }

    public record Line(
            UUID purchaseRequestLineId,
            UUID purchaseRequestId,
            String buyerEmpNo,
            String erpPrNo,
            String erpLineRef,
            boolean closed,
            boolean held,
            String holdReason) {

        public void requireOpen() {
            if (closed) {
                throw new ApiException(ErrorCode.LINE_CLOSED, "종료된 품목행입니다.");
            }
        }
    }

    /** 구매 담당자의 사번. */
    public String buyer() {
        var user = access.currentUser();
        if (!user.roles().contains(Role.BUYER)) {
            throw new ApiException(ErrorCode.FORBIDDEN, "구매 담당자만 할 수 있습니다.");
        }
        return user.empNo();
    }

    /** 담당이 아니면 없는 것으로 답한다. */
    public Line owned(UUID purchaseRequestLineId) {
        String buyer = buyer();
        Line line = get(purchaseRequestLineId);
        if (!buyer.equals(line.buyerEmpNo)) {
            throw notFound();
        }
        return line;
    }

    UUID ofRfq(UUID rfqId) {
        return jdbc.sql(
                        "SELECT purchase_request_line_id FROM venfit.rfq WHERE rfq_id = ? AND tenant_id = ?")
                .params(rfqId, access.tenantId())
                .query(UUID.class)
                .optional()
                .orElseThrow(RfqLines::notFound);
    }

    /** 보류는 같은 범위(품목행 또는 구매요청 전체)의 HOLD 뒤에 RESUME이 없는 것이다. */
    public Line get(UUID purchaseRequestLineId) {
        return jdbc.sql(
                        """
                        SELECT l.purchase_request_line_id, l.purchase_request_id, p.buyer_emp_no, p.erp_pr_no, l.erp_line_ref,
                               l.closed_at IS NOT NULL OR p.deleted_at IS NOT NULL AS closed, h.work_record_id IS NOT NULL AS held, h.detail ->> 'reason' AS hold_reason
                        FROM venfit.purchase_request_line l
                        JOIN venfit.purchase_request p ON p.purchase_request_id = l.purchase_request_id
                        LEFT JOIN LATERAL (
                            SELECT w.work_record_id, w.detail FROM venfit.work_record w
                            WHERE w.kind = 'HOLD' AND w.purchase_request_id = p.purchase_request_id
                              AND (w.purchase_request_line_id = l.purchase_request_line_id OR w.purchase_request_line_id IS NULL)
                              AND NOT EXISTS (SELECT 1 FROM venfit.work_record r WHERE r.kind = 'RESUME' AND r.purchase_request_id = w.purchase_request_id
                                  AND r.purchase_request_line_id IS NOT DISTINCT FROM w.purchase_request_line_id AND r.work_record_id > w.work_record_id)
                            ORDER BY w.work_record_id DESC LIMIT 1) h ON true
                        WHERE l.purchase_request_line_id = ? AND l.tenant_id = ?\
                        """)
                .params(purchaseRequestLineId, access.tenantId())
                .query(Line.class)
                .optional()
                .orElseThrow(RfqLines::notFound);
    }

    /** 잠근 뒤에 다시 읽어야 기다리는 동안 바뀐 상태가 보인다. */
    public Line lock(UUID purchaseRequestLineId) {
        jdbc.sql(
                        "SELECT 1 FROM venfit.purchase_request_line WHERE purchase_request_line_id = ? AND tenant_id = ? FOR UPDATE")
                .params(purchaseRequestLineId, access.tenantId())
                .query(Integer.class)
                .optional()
                .orElseThrow(RfqLines::notFound);
        return get(purchaseRequestLineId);
    }

    /** 품목행이나 견적요청이 끝났으면 막는다. */
    void requireOpen(Line line, UUID rfqVendorId) {
        line.requireOpen();
        if (!rfqOpen(rfqVendorId)) {
            throw new ApiException(ErrorCode.LINE_CLOSED, "종료된 견적요청입니다.");
        }
    }

    /** 메일을 쓰거나 보낼 수 있는 품목행인지. 통지는 끝난 품목행에서도 쓰고, 독촉·재문의·협상은 업체를 선정하기 전까지만 쓴다. */
    public void requireMailable(Line line, String kind, UUID rfqVendorId) {
        if ("NOTICE_MAIL".equals(kind)) {
            return;
        }
        requireOpen(line, rfqVendorId);
        if (!"RFQ_MAIL".equals(kind) && selected(line.purchaseRequestLineId())) {
            throw new ApiException(ErrorCode.ALREADY_SELECTED, "이미 업체 선정이 끝난 품목행입니다.");
        }
    }

    /** 업체 선정이 끝났는지. */
    boolean selected(UUID purchaseRequestLineId) {
        return jdbc.sql(
                        "SELECT EXISTS (SELECT 1 FROM venfit.quote_comparison WHERE purchase_request_line_id = ? AND status = 'CONFIRMED')")
                .param(purchaseRequestLineId)
                .query(Boolean.class)
                .single();
    }

    boolean rfqOpen(UUID rfqVendorId) {
        return "OPEN"
                .equals(
                        jdbc.sql(
                                        "SELECT r.status FROM venfit.rfq r JOIN venfit.rfq_vendor v ON v.rfq_id = r.rfq_id WHERE v.rfq_vendor_id = ?")
                                .param(rfqVendorId)
                                .query(String.class)
                                .single());
    }

    /** 같은 이름의 트랜잭션을 한 줄로 세운다. 커밋하거나 되돌리면 풀린다. 품목행보다 먼저 잡는다. */
    public void serialize(String name) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")
                .param(access.tenantId() + "/" + name)
                .query((rs, i) -> 1)
                .single();
    }

    /** 요청 키는 UUID다. 붙임표가 있든 없든 같은 키로 보고, ERP로 넘기는 모양(16진수 32자)으로 맞춘다. */
    public static String key(String idempotencyKey) {
        return key(idempotencyKey, "Idempotency-Key");
    }

    /** field는 이 키를 받은 헤더나 필드의 이름이다. */
    public static String key(String idempotencyKey, String field) {
        String key = idempotencyKey.strip().replace("-", "").toLowerCase(Locale.ROOT);
        if (!key.matches("[0-9a-f]{32}")) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED, "Idempotency-Key는 UUID입니다.", List.of(field));
        }
        return key;
    }

    /** 도구는 실행 중인 품목행의 것만 다룬다. */
    public static void requireSameLine(UUID headerLineId, UUID lineId) {
        if (!lineId.equals(headerLineId)) {
            throw notFound();
        }
    }

    public static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "대상을 찾을 수 없습니다.");
    }
}
