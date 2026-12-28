package com.venfit.backend.purchase;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.HeldRuns;
import com.venfit.backend.handoff.Handoffs;
import com.venfit.backend.rfq.RfqLines;
import com.venfit.backend.rfq.WorkRecords;
import jakarta.validation.constraints.Pattern;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** 구매 업무의 보류와 재개(U-121~U-124). 발송, 전송, 새 작업은 저마다 보류 기록을 보고 멈춘다. */
@Service
class Holds {

    private final RfqLines lines;
    private final WorkRecords records;
    private final Handoffs handoffs;
    private final HeldRuns runs;
    private final Access access;
    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final TransactionTemplate tx;

    Holds(
            RfqLines lines,
            WorkRecords records,
            Handoffs handoffs,
            HeldRuns runs,
            Access access,
            JdbcClient jdbc,
            JsonMapper json,
            TransactionTemplate tx) {
        this.lines = lines;
        this.records = records;
        this.handoffs = handoffs;
        this.runs = runs;
        this.access = access;
        this.jdbc = jdbc;
        this.json = json;
        this.tx = tx;
    }

    enum Kind {
        HOLD,
        RESUME
    }

    enum Scope {
        LINE,
        PR
    }

    record Reason(@Pattern(regexp = "[^\\x00]*") String reason) {}

    /** reapprovalDraftIds는 재개에만 있다. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Held(
            UUID purchaseRequestId,
            UUID purchaseRequestLineId,
            Kind kind,
            Scope scope,
            OffsetDateTime createdAt,
            List<UUID> reapprovalDraftIds) {}

    private record Target(UUID purchaseRequestId, UUID purchaseRequestLineId) {}

    private record Saved(
            UUID purchaseRequestId,
            UUID purchaseRequestLineId,
            Kind kind,
            String reason,
            OffsetDateTime createdAt,
            String reapprovalDraftIds) {}

    private record Applied(Held held, List<UUID> stopped) {}

    private record RequestLine(UUID id, boolean closed) {}

    Held line(Kind kind, UUID lineId, String key, String reason) {
        lines.owned(lineId);
        UUID requestId =
                jdbc.sql(
                                "SELECT purchase_request_id FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?")
                        .param(lineId)
                        .query(UUID.class)
                        .single();
        return apply(kind, new Target(requestId, lineId), key, reason);
    }

    Held request(Kind kind, UUID requestId, String key, String reason) {
        jdbc.sql(
                        "SELECT 1 FROM venfit.purchase_request WHERE purchase_request_id = ? AND tenant_id = ? AND buyer_emp_no = ?")
                .params(requestId, access.tenantId(), lines.buyer())
                .query(Integer.class)
                .optional()
                .orElseThrow(RfqLines::notFound);
        return apply(kind, new Target(requestId, null), key, reason);
    }

    private Held apply(Kind kind, Target target, String key, String reason) {
        if (reason == null || reason.isBlank()) {
            throw new ApiException(ErrorCode.REASON_REQUIRED, "사유를 입력해 주세요.");
        }
        Applied applied = tx.execute(status -> record(kind, target, key, reason.strip()));
        if (!applied.stopped().isEmpty()) {
            runs.notifyHeld(applied.stopped());
        }
        return applied.held();
    }

    private Applied record(Kind kind, Target target, String key, String reason) {
        lines.serialize("HOLD/" + key);
        var before = previous(kind, target, key, reason);
        if (before != null) {
            return new Applied(before, List.of());
        }
        List<UUID> open = lockOpenLines(target);
        boolean resume = kind == Kind.RESUME;
        if (open.isEmpty()) {
            // 끝난 품목행의 보류는 풀 수 없어 삭제 통지 메일까지 막힌다
            throw resume
                    ? notResumable("끝났거나 삭제된 업무라 재개할 수 없습니다.")
                    : new ApiException(ErrorCode.LINE_CLOSED, "끝났거나 삭제된 업무라 보류할 수 없습니다.");
        }
        if (resume && !held(target)) {
            throw notResumable("보류 중인 업무가 아닙니다.");
        }
        List<UUID> reapprovals = resume ? handoffs.changedSinceApproval(open) : null;
        OffsetDateTime createdAt =
                records.hold(
                        kind.name(),
                        lines.buyer(),
                        target.purchaseRequestId(),
                        target.purchaseRequestLineId(),
                        reason,
                        key,
                        reapprovals);
        List<UUID> stopped = List.of();
        if (resume) {
            runs.resume(target.purchaseRequestId(), target.purchaseRequestLineId());
        } else {
            stopped = runs.hold(target.purchaseRequestId(), target.purchaseRequestLineId());
        }
        return new Applied(held(kind, target, createdAt, reapprovals), stopped);
    }

    /** 등록 이벤트 처리와 같이 구매요청을 먼저 잠근다. 발송과 전송은 품목행을 잠그므로 품목행까지 잠가야 보류와 엇갈리지 않는다. */
    private List<UUID> lockOpenLines(Target target) {
        boolean deleted =
                jdbc.sql(
                                "SELECT deleted_at IS NOT NULL FROM venfit.purchase_request WHERE purchase_request_id = ? FOR NO KEY UPDATE")
                        .param(target.purchaseRequestId())
                        .query(Boolean.class)
                        .single();
        var locked =
                jdbc.sql(
                                """
                                SELECT purchase_request_line_id AS id, closed_at IS NOT NULL AS closed FROM venfit.purchase_request_line
                                WHERE purchase_request_id = ? AND purchase_request_line_id = COALESCE(?::uuid, purchase_request_line_id)
                                ORDER BY purchase_request_line_id FOR UPDATE\
                                """)
                        .params(target.purchaseRequestId(), target.purchaseRequestLineId())
                        .query(RequestLine.class)
                        .list();
        return deleted
                ? List.of()
                : locked.stream().filter(line -> !line.closed()).map(RequestLine::id).toList();
    }

    /** 같은 범위의 보류만 본다. 전체 보류는 전체 재개로만 풀린다. */
    private boolean held(Target target) {
        return jdbc.sql(
                        """
                        SELECT kind = 'HOLD' FROM venfit.work_record
                        WHERE purchase_request_id = ? AND purchase_request_line_id IS NOT DISTINCT FROM ?::uuid AND kind IN ('HOLD', 'RESUME')
                        ORDER BY work_record_id DESC LIMIT 1\
                        """)
                .params(target.purchaseRequestId(), target.purchaseRequestLineId())
                .query(Boolean.class)
                .optional()
                .orElse(false);
    }

    private Held previous(Kind kind, Target target, String key, String reason) {
        var saved =
                jdbc.sql(
                                """
                                SELECT purchase_request_id, purchase_request_line_id, kind, detail ->> 'reason' AS reason, created_at,
                                       detail ->> 'reapproval_draft_ids' AS reapproval_draft_ids
                                FROM venfit.work_record WHERE tenant_id = ? AND kind IN ('HOLD', 'RESUME') AND detail ->> 'request_key' = ?\
                                """)
                        .params(access.tenantId(), key)
                        .query(Saved.class)
                        .optional()
                        .orElse(null);
        if (saved == null) {
            return null;
        }
        if (saved.kind() != kind
                || !new Target(saved.purchaseRequestId(), saved.purchaseRequestLineId())
                        .equals(target)
                || !reason.equals(saved.reason())) {
            throw new ApiException(ErrorCode.IDEMPOTENCY_CONFLICT, "같은 요청 키로 다른 보류나 재개를 요청했습니다.");
        }
        return held(
                kind,
                target,
                saved.createdAt(),
                saved.reapprovalDraftIds() == null
                        ? null
                        : json.readValue(
                                saved.reapprovalDraftIds(), new TypeReference<List<UUID>>() {}));
    }

    private static Held held(
            Kind kind, Target target, OffsetDateTime createdAt, List<UUID> reapprovals) {
        return new Held(
                target.purchaseRequestId(),
                target.purchaseRequestLineId(),
                kind,
                target.purchaseRequestLineId() == null ? Scope.PR : Scope.LINE,
                createdAt,
                reapprovals);
    }

    private static ApiException notResumable(String message) {
        return new ApiException(ErrorCode.NOT_RESUMABLE, message);
    }
}
