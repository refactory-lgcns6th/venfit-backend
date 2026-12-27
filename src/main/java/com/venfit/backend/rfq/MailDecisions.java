package com.venfit.backend.rfq;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.rfq.MailDrafts.Version;
import jakarta.validation.constraints.Pattern;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** 발송 거절(U-055)과 승인 철회(U-056). 사유는 approval.note에만 둔다. */
@Service
class MailDecisions {

    private final RfqLines lines;
    private final MailDrafts drafts;
    private final WorkRecords records;
    private final Access access;
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;

    MailDecisions(
            RfqLines lines,
            MailDrafts drafts,
            WorkRecords records,
            Access access,
            JdbcClient jdbc,
            TransactionTemplate tx) {
        this.lines = lines;
        this.drafts = drafts;
        this.records = records;
        this.access = access;
        this.jdbc = jdbc;
        this.tx = tx;
    }

    record Reason(@Pattern(regexp = "[^\\x00]*") String reason) {

        void require() {
            if (reason == null || reason.isBlank()) {
                throw new ApiException(ErrorCode.REASON_REQUIRED, "사유를 입력해 주세요.");
            }
        }
    }

    record Decided(UUID approvalId, String decision) {}

    /** U-055. 거절한 초안은 고치거나 다시 써야 승인할 수 있다. */
    @Transactional
    Decided reject(UUID draftId, Reason request) {
        String buyer = lines.buyer();
        lines.lock(drafts.version(draftId, null).purchaseRequestLineId());
        Version version = drafts.version(draftId, null);
        request.require();
        if ("WRITING".equals(version.status())) {
            return jdbc.sql(
                            """
                            SELECT approval_id, decision FROM venfit.approval WHERE draft_version_id = ? AND decision = 'REJECTED' ORDER BY decided_at DESC LIMIT 1\
                            """)
                    .param(version.draftVersionId())
                    .query(Decided.class)
                    .optional()
                    .orElseThrow(RfqLines::notFound);
        }
        if (!MailDrafts.UNSENT.contains(version.status())) {
            throw alreadySent();
        }
        Decided rejected =
                decide(
                        "REJECTED",
                        version.draftVersionId(),
                        version.payloadHash(),
                        buyer,
                        null,
                        request);
        jdbc.sql(
                        "UPDATE venfit.draft SET status = 'WRITING', updated_at = now() WHERE draft_id = ?")
                .param(draftId)
                .update();
        return rejected;
    }

    private record Approved(UUID draftId, UUID draftVersionId, String approvedPayloadHash) {}

    /** U-056. 이미 시작한 발송은 되돌리지 못하므로 철회 요청만 남긴다. 그 기록이 되돌려지지 않게 오류는 커밋한 뒤에 낸다. */
    Decided revoke(UUID approvalId, Reason request) {
        String buyer = lines.buyer();
        Approved approved =
                jdbc.sql(
                                """
                                SELECT n.draft_id, a.draft_version_id, a.approved_payload_hash
                                FROM venfit.approval a JOIN venfit.draft_version n ON n.draft_version_id = a.draft_version_id
                                WHERE a.approval_id = ? AND a.tenant_id = ? AND a.decision = 'APPROVED'\
                                """)
                        .params(approvalId, access.tenantId())
                        .query(Approved.class)
                        .optional()
                        .orElseThrow(RfqLines::notFound);
        UUID lineId = drafts.version(approved.draftId(), null).purchaseRequestLineId();
        request.require();
        Decided withdrawn =
                tx.execute(status -> {
                    lines.lock(lineId);
                    var before =
                            jdbc.sql(
                                            "SELECT approval_id, decision FROM venfit.approval WHERE prev_approval_id = ? AND decision = 'WITHDRAWN'")
                                    .param(approvalId)
                                    .query(Decided.class)
                                    .optional();
                    if (before.isPresent()) {
                        return before.get();
                    }
                    var sends =
                            jdbc.sql("SELECT status FROM venfit.execution WHERE approval_id = ?")
                                    .param(approvalId)
                                    .query(String.class)
                                    .list();
                    if (sends.contains("STARTED") || sends.contains("UNKNOWN")) {
                        request(approvalId, lineId, buyer, request);
                        return null;
                    }
                    if (sends.contains("SUCCEEDED")) {
                        return null;
                    }
                    Decided made =
                            decide(
                                    "WITHDRAWN",
                                    approved.draftVersionId(),
                                    approved.approvedPayloadHash(),
                                    buyer,
                                    approvalId,
                                    request);
                    jdbc.sql(
                                    "UPDATE venfit.approval SET effect_status = 'VOID', updated_at = now() WHERE approval_id = ?")
                            .param(approvalId)
                            .update();
                    // 실패한 뒤 다시 승인해 보냈거나 거절한 초안은 그 상태로 둔다.
                    jdbc.sql(
                                    """
                                    UPDATE venfit.draft d SET status = 'APPROVAL_WAIT', updated_at = now() WHERE d.draft_id = ? AND d.status = 'EXECUTING'
                                      AND NOT EXISTS (SELECT 1 FROM venfit.execution e JOIN venfit.draft_version n ON n.draft_version_id = e.target_id
                                                      WHERE n.draft_id = d.draft_id AND e.action = 'MAIL_SEND' AND e.status IN ('STARTED', 'UNKNOWN', 'SUCCEEDED'))\
                                    """)
                            .param(approved.draftId())
                            .update();
                    records.add(
                            "STATUS_CHANGED",
                            "USER",
                            buyer,
                            lineId,
                            "APPROVAL",
                            approvalId,
                            Map.of(
                                    "decision",
                                    "WITHDRAWN",
                                    "withdrawn_approval_id",
                                    made.approvalId()));
                    return made;
                });
        if (withdrawn == null) {
            throw alreadySent();
        }
        return withdrawn;
    }

    private void request(UUID approvalId, UUID lineId, String buyer, Reason request) {
        if (!revokeRequested(approvalId)) {
            jdbc.sql(
                            "UPDATE venfit.approval SET note = ?, updated_at = now() WHERE approval_id = ?")
                    .params(request.reason(), approvalId)
                    .update();
            records.add(
                    "STATUS_CHANGED",
                    "USER",
                    buyer,
                    lineId,
                    "APPROVAL",
                    approvalId,
                    Map.of("revoke_requested", true));
        }
    }

    /** 발송을 시작한 뒤에 철회를 요청했는지. */
    boolean revokeRequested(UUID approvalId) {
        return jdbc.sql(
                        """
                        SELECT EXISTS (SELECT 1 FROM venfit.work_record WHERE tenant_id = ? AND target_type = 'APPROVAL' AND target_id = ?
                                       AND detail ->> 'revoke_requested' = 'true')\
                        """)
                .params(access.tenantId(), approvalId)
                .query(Boolean.class)
                .single();
    }

    private Decided decide(
            String decision,
            UUID draftVersionId,
            String payloadHash,
            String buyer,
            UUID prevApprovalId,
            Reason request) {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.approval (tenant_id, draft_version_id, decision, effect_status, approved_payload_hash, approver_emp_no, decided_at, prev_approval_id, note)
                        VALUES (?, ?, ?, 'VOID', ?, ?, now(), ?, ?) RETURNING approval_id, decision\
                        """)
                .params(
                        Arrays.asList(
                                access.tenantId(),
                                draftVersionId,
                                decision,
                                payloadHash,
                                buyer,
                                prevApprovalId,
                                request.reason()))
                .query(Decided.class)
                .single();
    }

    private static ApiException alreadySent() {
        return new ApiException(ErrorCode.ALREADY_SENT, "이미 발송을 시작한 메일입니다. 발송 결과를 확인해 주세요.");
    }
}
