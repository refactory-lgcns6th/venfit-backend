package com.venfit.backend.purchase;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonRawValue;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.Page;
import com.venfit.backend.common.ToolCallers;
import com.venfit.backend.common.ToolCallers.Agent;
import com.venfit.backend.rfq.RfqLines;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 구매요청의 업무 기록(U-023, T-26). */
@RestController
class AuditTrail {

    /** 구매요청에 남는 work_record.kind. CONFIG_CHANGED는 구매요청의 기록이 아니다. */
    private static final Set<String> KINDS =
            Set.of(
                    "PR_REGISTERED",
                    "RECOMMEND_DONE",
                    "RFQ_TARGET_CONFIRMED",
                    "DRAFT_CREATED",
                    "APPROVED",
                    "MAIL_SENT",
                    "REPLY_RECEIVED",
                    "QUOTE_EXTRACTED",
                    "COMPARISON_CREATED",
                    "VENDOR_SELECTED",
                    "ERP_TRANSFERRED",
                    "HOLD",
                    "RESUME",
                    "STATUS_CHANGED");

    /** 내보내는 detail 항목. 요청 키, 해시, 저장된 응답이 섞여 있어 여기 없는 것은 내보내지 않는다. */
    private static final List<String> DETAIL =
            List.of(
                    // 대상과 판
                    "erp_pr_no",
                    "vendor_id",
                    "vendor_ids",
                    "rfq_vendor_id",
                    "draft_id",
                    "draft_version_id",
                    "version_no",
                    "quote_id",
                    "prev_quote_id",
                    "new_quote_id",
                    "quote_comparison_id",
                    "eval_run_id",
                    "round",
                    "raw_doc_id",
                    "previous_raw_doc_id",
                    "prev_approval_id",
                    "withdrawn_approval_id",
                    "reapproval_draft_ids",
                    // 담당자의 결정과 사유
                    "action",
                    "decision",
                    "reason",
                    "end_reason",
                    "code",
                    "decided_at",
                    "approver_emp_no",
                    "revoke_requested",
                    "needs_buyer_reply",
                    "legal_ack",
                    "review_rating",
                    "late_decision",
                    "previous_late_decision",
                    "deadline_action",
                    "previous_deadline",
                    "new_deadline",
                    "extended_at",
                    // 견적과 비교
                    "fields",
                    "missing_fields",
                    "valid",
                    "status",
                    "has_final_amount",
                    "quoted_qty",
                    "uom",
                    "delivery_date",
                    "lead_time_days",
                    "lead_time_basis",
                    "basis_qty",
                    "basis_uom",
                    "assumed_order_date",
                    // 발송과 ERP 접수의 결과
                    "resolution",
                    "evidence_note",
                    "resolved_at",
                    "receipts",
                    "receipt_no",
                    "erp_revision",
                    "entered_revision",
                    "matched",
                    "content_confirmed",
                    "erp_lookup_status",
                    "draft_status");

    private final Access access;
    private final JdbcClient jdbc;
    private final RfqLines lines;
    private final PurchaseRequestDetails details;

    AuditTrail(Access access, JdbcClient jdbc, RfqLines lines, PurchaseRequestDetails details) {
        this.access = access;
        this.jdbc = jdbc;
        this.lines = lines;
        this.details = details;
    }

    private record Row(
            long id,
            OffsetDateTime createdAt,
            UUID purchaseRequestLineId,
            String kind,
            String actorKind,
            String actor,
            UUID taskRunId,
            String targetType,
            UUID targetId,
            String fromStatus,
            String toStatus,
            String detail) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Entry(
            OffsetDateTime createdAt,
            UUID purchaseRequestLineId,
            String kind,
            String actorKind,
            String actor,
            UUID taskRunId,
            String targetType,
            UUID targetId,
            String fromStatus,
            String toStatus,
            @JsonRawValue String detail) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record ToolEntry(
            OffsetDateTime createdAt,
            String kind,
            String actorKind,
            String actor,
            String targetType,
            UUID targetId,
            @JsonRawValue String detail) {}

    /** stage는 추천이 끝나기 전이면 null이다. */
    record LineRecords(
            PurchaseRequestDetails.Stage stage, boolean onHold, List<ToolEntry> records) {}

    /** 품목행 하나를 주지만 기록은 쪽으로 나눈다. */
    record ToolPage(LineRecords data, Page.Meta meta) {}

    /** T-26. 요청자 오케스트레이터는 도구 앞단이 요청자 권한을 확인할 수 있게 되면 연다. */
    @ToolCallers({Agent.BUYER, Agent.QUOTATION, Agent.NEGOTIATION})
    @GetMapping("/tools/v1/purchase-request-lines/{purchaseRequestLineId}/work-records")
    ToolPage forAgent(
            @RequestHeader("X-Pr-Line-Id") UUID headerLineId,
            @PathVariable UUID purchaseRequestLineId,
            @RequestParam(required = false) String kind,
            @RequestParam(required = false) Long cursor,
            @RequestParam(required = false) Integer limit) {
        RfqLines.requireSameLine(headerLineId, purchaseRequestLineId);
        boolean held = lines.get(purchaseRequestLineId).held();
        UUID request =
                jdbc.sql(
                                "SELECT purchase_request_id FROM venfit.purchase_request_line WHERE tenant_id = ? AND purchase_request_line_id = ?")
                        .params(access.tenantId(), purchaseRequestLineId)
                        .query(UUID.class)
                        .single();
        var page = rows(request, purchaseRequestLineId, kind, cursor, limit);
        var records =
                page.data().stream()
                        .map(r ->
                                new ToolEntry(
                                        r.createdAt(),
                                        r.kind(),
                                        r.actorKind(),
                                        r.actor(),
                                        r.targetType(),
                                        r.targetId(),
                                        r.detail()))
                        .toList();
        return new ToolPage(
                new LineRecords(details.stage(purchaseRequestLineId), held, records), page.meta());
    }

    /** U-023. 최신순. 품목행으로 걸러도 구매요청 전체의 기록은 그 품목행에도 적용되므로 함께 준다. */
    @GetMapping("/api/v1/purchase-requests/{purchaseRequestId}/audit-trail")
    Page<Entry> list(
            @PathVariable UUID purchaseRequestId,
            @RequestParam(required = false) UUID purchaseRequestLineId,
            @RequestParam(required = false) String kind,
            @RequestParam(required = false) Long cursor,
            @RequestParam(required = false) Integer limit) {
        requireReadable(purchaseRequestId, purchaseRequestLineId);
        var page = rows(purchaseRequestId, purchaseRequestLineId, kind, cursor, limit);
        return new Page<>(page.data().stream().map(AuditTrail::entry).toList(), page.meta());
    }

    private Page<Row> rows(
            UUID purchaseRequestId,
            UUID purchaseRequestLineId,
            String kind,
            Long cursor,
            Integer limit) {
        String wanted = kind == null || kind.isBlank() ? null : kind.strip();
        if (wanted != null && !KINDS.contains(wanted)) {
            throw new ApiException(ErrorCode.INVALID_QUERY, "지원하지 않는 kind입니다.", List.of("kind"));
        }
        int size = Page.limit(limit);
        var rows =
                jdbc.sql(
                                """
                                SELECT work_record_id AS id, created_at, purchase_request_line_id, kind, actor_kind, actor, task_run_id,
                                       -- 보류와 재개는 대상을 따로 남기지 않아 품목행이 있는지로 범위를 알린다
                                       COALESCE(target_type, CASE WHEN purchase_request_line_id IS NULL THEN 'PURCHASE_REQUEST' ELSE 'PURCHASE_REQUEST_LINE' END) AS target_type,
                                       COALESCE(target_id, purchase_request_line_id, purchase_request_id) AS target_id, from_status, to_status,
                                       (SELECT jsonb_object_agg(d.key, d.value) FROM jsonb_each(detail) d WHERE d.key IN (:detail))::text AS detail
                                FROM venfit.work_record
                                WHERE tenant_id = :tenant AND purchase_request_id = :request
                                  AND (:line::uuid IS NULL OR purchase_request_line_id = :line::uuid OR purchase_request_line_id IS NULL)
                                  AND (:kind::text IS NULL OR kind = :kind::text)
                                  AND (:cursor::bigint IS NULL OR work_record_id < :cursor::bigint)
                                ORDER BY work_record_id DESC LIMIT :limit
                                """)
                        .param("detail", DETAIL)
                        .param("tenant", access.tenantId())
                        .param("request", purchaseRequestId)
                        .param("line", purchaseRequestLineId)
                        .param("kind", wanted)
                        .param("cursor", cursor)
                        .param("limit", size + 1)
                        .query(Row.class)
                        .list();
        return Page.of(rows, size, Row::id);
    }

    private static Entry entry(Row row) {
        return new Entry(
                row.createdAt(),
                row.purchaseRequestLineId(),
                row.kind(),
                row.actorKind(),
                row.actor(),
                row.taskRunId(),
                row.targetType(),
                row.targetId(),
                row.fromStatus(),
                row.toStatus(),
                row.detail());
    }

    /** 담당자는 담당 구매요청만, 관리자와 운영자는 고객사 전체를 본다. */
    private void requireReadable(UUID purchaseRequestId, UUID purchaseRequestLineId) {
        var user = access.currentUser();
        boolean all = user.roles().contains(Role.ADMIN) || user.roles().contains(Role.OPERATOR);
        if (!all && !user.roles().contains(Role.BUYER)) {
            throw new ApiException(ErrorCode.FORBIDDEN, "접근 권한이 없습니다.");
        }
        boolean readable =
                jdbc.sql(
                                """
                                SELECT EXISTS (SELECT 1 FROM venfit.purchase_request p
                                WHERE p.tenant_id = :tenant AND p.purchase_request_id = :request AND (:all OR p.buyer_emp_no = :buyer)
                                  AND (:line::uuid IS NULL OR EXISTS (SELECT 1 FROM venfit.purchase_request_line l
                                      WHERE l.purchase_request_id = p.purchase_request_id AND l.purchase_request_line_id = :line::uuid)))
                                """)
                        .param("tenant", access.tenantId())
                        .param("request", purchaseRequestId)
                        .param("all", all)
                        .param("buyer", user.empNo())
                        .param("line", purchaseRequestLineId)
                        .query(Boolean.class)
                        .single();
        if (!readable) {
            throw RfqLines.notFound();
        }
    }
}
