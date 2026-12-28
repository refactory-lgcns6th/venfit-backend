package com.venfit.backend.rfq;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.rfq.RfqLines.Line;
import com.venfit.backend.rfq.RfqSuppliers.RecipientCheck;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** 메일 초안 저장(T-14), 수정(U-053), 조회(U-052, T-36). */
@Service
public class MailDrafts {

    /** 글을 다 썼고 아직 승인받지 않은 상태. 단가 인하 요청은 법률 검토와 사유 확인을 거친다. */
    static final List<String> UNSENT = List.of("APPROVAL_WAIT", "LEGAL_REVIEW", "ACK_WAIT");

    /** 이름이나 다른 주소를 덧붙일 수 없는 메일 주소 하나. */
    private static final String ADDRESS =
            "[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)+";

    static final String NEGOTIATION = "NEGOTIATION_MAIL";

    /** 아직 보내지 않았고 끝나지도 않은 초안의 상태. */
    public static final String LIVE =
            " IN ('WRITING', 'APPROVAL_WAIT', 'LEGAL_REVIEW', 'ACK_WAIT') ";

    private final RfqLines lines;
    private final RfqSuppliers suppliers;
    private final WorkRecords records;
    private final NegotiationMailRules negotiation;
    private final Access access;
    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final List<String> internalDomains;

    MailDrafts(
            RfqLines lines,
            RfqSuppliers suppliers,
            WorkRecords records,
            NegotiationMailRules negotiation,
            Access access,
            JdbcClient jdbc,
            JsonMapper json,
            @Value("${venfit.mail.internal-domains:}") List<String> internalDomains) {
        this.lines = lines;
        this.suppliers = suppliers;
        this.records = records;
        this.negotiation = negotiation;
        this.access = access;
        this.jdbc = jdbc;
        this.json = json;
        this.internalDomains =
                internalDomains.stream()
                        .filter(d -> !d.isBlank())
                        .map(d -> d.toLowerCase(Locale.ROOT))
                        .toList();
        if (this.internalDomains.isEmpty()) {
            throw new IllegalStateException(
                    "사내 주소로 견적 메일이 나가지 않게 막으려면 MAIL_INTERNAL_DOMAINS가 필요합니다.");
        }
    }

    /** 업체마다 독촉·재문의·협상을 종류별로 보낼 수 있는 횟수. */
    private static final int MAX_SENDS = 3;

    // shortcut: 첨부는 빈 배열만 받는다. 첨부의 이름·형식과 붙여도 되는 원문의 범위가 정해지면 연다.
    record DraftCreate(
            @NotNull @Pattern(regexp = "(RFQ|REMINDER|REINQUIRY|NEGOTIATION|NOTICE)_MAIL")
                    String kind,
            @NotNull UUID rfqVendorId,
            UUID basisDraftVersionId,
            @NotBlank @Pattern(regexp = "\\P{Cntrl}*") String subject,
            @NotBlank @Pattern(regexp = "[^\\x00]*") String body,
            @Size(max = 0) List<Object> attachments) {}

    record DraftCreated(UUID draftId, int versionNo, String payloadHash) {}

    private record Target(
            UUID purchaseRequestLineId,
            String rfqStatus,
            String status,
            String recipient,
            boolean confirmed) {}

    /** 없는 항목은 그대로 둔다. */
    record DraftEdit(
            List<String> to,
            @Pattern(regexp = "(?=.*\\S)\\P{Cntrl}*") String subject,
            @Pattern(regexp = "(?s)(?=.*\\S)[^\\x00]*") String body,
            @Size(max = 0) List<Object> attachments) {}

    private record Saved(UUID draftVersionId, int versionNo, String payloadHash) {}

    /** 자동 작업은 자기 작업에 적힌 업체의 독촉 메일만 쓴다. */
    void requireOwnReminder(ToolRun run, DraftCreate request) {
        if (run.automatic()
                && !("REMINDER_MAIL".equals(request.kind())
                        && jdbc.sql(
                                        """
                                        SELECT EXISTS (SELECT 1 FROM venfit.task_run WHERE tenant_id = ? AND task_run_id = ? AND task = 'REMINDER_DRAFT'
                                                       AND jsonb_exists(payload -> 'rfqVendorIds', ?))\
                                        """)
                                .params(
                                        access.tenantId(),
                                        run.taskRunId(),
                                        request.rfqVendorId().toString())
                                .query(Boolean.class)
                                .single())) {
            throw new ApiException(ErrorCode.ACTION_NOT_ALLOWED, "이 자동 작업이 쓸 수 없는 초안입니다.");
        }
    }

    /** T-14. 받는 사람은 서버가 정한다. 견적요청이 아닌 메일은 서버가 먼저 만들어 둔 초안에만 쓴다. */
    @Transactional
    DraftCreated create(UUID headerLineId, DraftCreate request) {
        UUID vendorId = request.rfqVendorId();
        UUID lineId = target(vendorId).purchaseRequestLineId();
        RfqLines.requireSameLine(headerLineId, lineId);
        Line line = lines.lock(lineId);
        Target target = target(vendorId);
        boolean rfq = "RFQ_MAIL".equals(request.kind());
        if (rfq) {
            requireRequestable(line, target);
        } else {
            lines.requireMailable(line, request.kind(), vendorId);
            UUID open = open(vendorId, request.kind()).orElseThrow(RfqLines::notFound);
            if (NEGOTIATION.equals(request.kind())
                    && !basis(open).equals(Optional.ofNullable(request.basisDraftVersionId()))) {
                throw new ApiException(ErrorCode.TARGET_NOT_APPROVED, "승인된 최신 협상 목표가 아닙니다.");
            }
        }
        var content =
                new MailContent(
                        target.recipient() == null ? List.of() : List.of(target.recipient()),
                        request.subject(),
                        request.body(),
                        List.of());
        UUID draftId = openOrCreate(vendorId, request.kind());
        Saved saved =
                addVersion(
                        draftId,
                        content,
                        null,
                        priceCut(request.kind(), vendorId, request.basisDraftVersionId(), content));
        if (rfq) {
            jdbc.sql(
                            "UPDATE venfit.rfq_vendor SET status = 'DRAFT_APPROVAL_WAIT', updated_at = now() WHERE rfq_vendor_id = ?")
                    .param(vendorId)
                    .update();
        }
        records.add(
                "DRAFT_CREATED",
                "AGENT",
                "mail.draft.create",
                lineId,
                "DRAFT_VERSION",
                saved.draftVersionId(),
                Map.of("draft_id", draftId, "version_no", saved.versionNo()));
        return new DraftCreated(draftId, saved.versionNo(), saved.payloadHash());
    }

    private Optional<UUID> basis(UUID draftId) {
        return jdbc.sql(
                        "SELECT basis_draft_version_id FROM venfit.draft WHERE draft_id = ? AND basis_draft_version_id IS NOT NULL")
                .param(draftId)
                .query(UUID.class)
                .optional();
    }

    private boolean priceCut(
            String kind, UUID rfqVendorId, UUID basisDraftVersionId, MailContent content) {
        return NEGOTIATION.equals(kind)
                && negotiation.check(
                        rfqVendorId, basisDraftVersionId, content.subject(), content.body());
    }

    /** 견적요청 메일을 새로 쓸 수 있는 품목행과 업체인지. */
    private static void requireRequestable(Line line, Target target) {
        line.requireOpen();
        if (!"OPEN".equals(target.rfqStatus())) {
            throw new ApiException(ErrorCode.LINE_CLOSED, "종료된 견적요청입니다.");
        }
        if (List.of("REMOVED", "ENDED").contains(target.status()) || !target.confirmed()) {
            throw new ApiException(ErrorCode.VENDOR_NOT_ELIGIBLE, "견적요청 대상이 아닌 업체입니다.");
        }
        if (!List.of("SELECTED", "DRAFT_APPROVAL_WAIT").contains(target.status())) {
            throw new ApiException(ErrorCode.RFQ_ALREADY_SENT, "이미 보냈거나 보내는 중인 견적요청입니다.");
        }
    }

    private Optional<UUID> open(UUID rfqVendorId, String kind) {
        return jdbc.sql(
                        "SELECT draft_id FROM venfit.draft WHERE rfq_vendor_id = ? AND kind = ? AND status"
                                + LIVE)
                .params(rfqVendorId, kind)
                .query(UUID.class)
                .optional();
    }

    /** 쓰고 있거나 승인을 기다리는 초안. 없으면 판이 없는 초안을 만든다. 품목행을 잠근 뒤 부른다. */
    public UUID openOrCreate(UUID rfqVendorId, String kind) {
        return open(rfqVendorId, kind)
                .orElseGet(() -> {
                    // 앞 발송이 실패로 끝나면 그 초안이 다시 승인 대기가 되므로, 결과를 알기 전에는 새 초안을 만들지 않는다.
                    if (unsettled(rfqVendorId, kind)) {
                        throw new ApiException(
                                ErrorCode.ALREADY_SENT, "발송 결과를 확인하고 있는 같은 종류의 메일이 있습니다.");
                    }
                    return jdbc.sql(
                                    """
                                    INSERT INTO venfit.draft (tenant_id, kind, rfq_vendor_id, status, current_version_no) VALUES (?, ?, ?, 'WRITING', 0)
                                    RETURNING draft_id\
                                    """)
                            .params(access.tenantId(), kind, rfqVendorId)
                            .query(UUID.class)
                            .single();
                });
    }

    /** 앞에 쓴 글을 승인하지 못하게 하고 새 글을 기다린다. */
    public UUID rewrite(UUID rfqVendorId, String kind) {
        UUID draftId = openOrCreate(rfqVendorId, kind);
        jdbc.sql(
                        "UPDATE venfit.draft SET status = 'WRITING', updated_at = now() WHERE draft_id = ?")
                .param(draftId)
                .update();
        return draftId;
    }

    /** U-053. ERP에 등록된 주소와 달라도 저장하고 U-052의 recipientCheck로 알린다. */
    @Transactional
    DraftCreated edit(UUID draftId, String ifMatch, DraftEdit request) {
        String buyer = lines.buyer();
        Line line = lines.lock(version(draftId, null).purchaseRequestLineId());
        Version now = version(draftId, null);
        if (!ifMatch.replace("\"", "").equals(now.payloadHash())) {
            throw new ApiException(ErrorCode.VERSION_MISMATCH, "초안이 바뀌었습니다. 다시 확인해 주세요.");
        }
        if (!"WRITING".equals(now.status()) && !UNSENT.contains(now.status())) {
            throw new ApiException(ErrorCode.ALREADY_SENT, "이미 보냈거나 발송 결과를 확인하고 있는 메일입니다.");
        }
        lines.requireMailable(line, now.kind(), now.rfqVendorId());
        if (request.to() != null
                && (request.to().size() != 1
                        || request.to().getFirst() == null
                        || !request.to().getFirst().matches(ADDRESS)
                        || internal(request.to().getFirst()))) {
            throw notAllowed();
        }
        MailContent before = now.mail(json);
        var content =
                new MailContent(
                        request.to() == null ? before.to() : request.to(),
                        request.subject() == null ? before.subject() : request.subject(),
                        request.body() == null ? before.body() : request.body(),
                        before.attachments());
        if (content.equals(before)) {
            // 거절했다가 그대로 쓰기로 해도 확인하지 않은 법률 위험은 남아 있다.
            jdbc.sql(
                            """
                            UPDATE venfit.draft d SET updated_at = now(),
                                   status = CASE WHEN CAST(n.legal_review ->> 'requiresRiskAck' AS boolean) AND n.legal_ack_at IS NULL THEN 'ACK_WAIT' ELSE 'APPROVAL_WAIT' END
                            FROM venfit.draft_version n WHERE n.draft_version_id = ? AND d.draft_id = n.draft_id AND d.status = 'WRITING'\
                            """)
                    .param(now.draftVersionId())
                    .update();
            return new DraftCreated(draftId, now.versionNo(), now.payloadHash());
        }
        if (!content.to().equals(before.to())) {
            jdbc.sql(
                            "UPDATE venfit.rfq_vendor SET recipient = ?, updated_at = now() WHERE rfq_vendor_id = ?")
                    .params(content.to().getFirst(), now.rfqVendorId())
                    .update();
        }
        Saved saved =
                addVersion(
                        draftId,
                        content,
                        buyer,
                        priceCut(
                                now.kind(), now.rfqVendorId(), now.basisDraftVersionId(), content));
        return new DraftCreated(draftId, saved.versionNo(), saved.payloadHash());
    }

    /** 새 판은 다시 승인받아야 하므로 이전 판의 승인을 만료시킨다. 담당자가 고친 판에도 앞 판을 쓴 모델의 글이 남아 있어 호출 기록을 이어 둔다. */
    private Saved addVersion(
            UUID draftId, MailContent content, String editedBy, boolean priceCutRequested) {
        jdbc.sql(
                        """
                        UPDATE venfit.approval SET effect_status = 'EXPIRED', updated_at = now()
                        WHERE effect_status = 'VALID' AND draft_version_id IN (SELECT draft_version_id FROM venfit.draft_version WHERE draft_id = ?)\
                        """)
                .param(draftId)
                .update();
        int versionNo =
                jdbc.sql(
                                """
                                UPDATE venfit.draft SET current_version_no = current_version_no + 1, status = 'APPROVAL_WAIT', updated_at = now() WHERE draft_id = ?
                                RETURNING current_version_no\
                                """)
                        .param(draftId)
                        .query(Integer.class)
                        .single();
        return jdbc.sql(
                        """
                        INSERT INTO venfit.draft_version (tenant_id, draft_id, version_no, content, payload_hash, edited_by, price_cut_requested, llm_usage_id)
                        VALUES (?, ?, ?, ?::jsonb, ?, ?, ?, (SELECT llm_usage_id FROM venfit.draft_version WHERE CAST(? AS text) IS NOT NULL AND draft_id = ? AND version_no = ?))
                        RETURNING draft_version_id, version_no, payload_hash\
                        """)
                .params(
                        access.tenantId(),
                        draftId,
                        versionNo,
                        json.writeValueAsString(content),
                        content.hash(json),
                        editedBy,
                        priceCutRequested,
                        editedBy,
                        draftId,
                        versionNo - 1)
                .query(Saved.class)
                .single();
    }

    boolean internal(String address) {
        String domain = address.substring(address.lastIndexOf('@') + 1).toLowerCase(Locale.ROOT);
        return internalDomains.stream().anyMatch(d -> domain.equals(d) || domain.endsWith("." + d));
    }

    static ApiException notAllowed() {
        return new ApiException(ErrorCode.RECIPIENT_NOT_ALLOWED, "받는 사람을 확인해 주세요.");
    }

    private Target target(UUID rfqVendorId) {
        return jdbc.sql(
                        """
                        SELECT r.purchase_request_line_id, r.status AS rfq_status, v.status, v.recipient,\s\
                        """
                                + RfqTargets.CONFIRMED
                                + """
                                AS confirmed FROM venfit.rfq_vendor v JOIN venfit.rfq r ON r.rfq_id = v.rfq_id WHERE v.rfq_vendor_id = ? AND v.tenant_id = ?\
                                """)
                .params(rfqVendorId, access.tenantId())
                .query(Target.class)
                .optional()
                .orElseThrow(RfqLines::notFound);
    }

    /** 한 판의 저장된 내용과 품목행. 아직 아무것도 쓰지 않은 초안은 versionNo가 0이고 내용이 없다. */
    record Version(
            UUID draftId,
            UUID draftVersionId,
            String kind,
            UUID rfqVendorId,
            UUID purchaseRequestLineId,
            UUID basisDraftVersionId,
            int versionNo,
            int currentVersionNo,
            String payloadHash,
            String content,
            String status,
            boolean priceCutRequested,
            String legalReview,
            boolean isFallbackModel,
            OffsetDateTime fallbackAckAt) {

        MailContent mail(JsonMapper json) {
            return content == null
                    ? new MailContent(List.of(), "", "", List.of())
                    : json.readValue(content, MailContent.class);
        }

        /** 업체 상태를 바꾸고 ERP 견적요청을 만드는 메일. */
        boolean rfq() {
            return "RFQ_MAIL".equals(kind);
        }
    }

    /** versionNo가 없으면 최신 판. 담당이 아니면 없는 것으로 답한다. */
    Version version(UUID draftId, Integer versionNo) {
        lines.buyer();
        Version version = find(draftId, versionNo);
        lines.owned(version.purchaseRequestLineId());
        return version;
    }

    private Version find(UUID draftId, Integer versionNo) {
        return jdbc.sql(
                        """
                        SELECT d.draft_id, n.draft_version_id, d.kind, d.rfq_vendor_id, r.purchase_request_line_id, d.basis_draft_version_id, COALESCE(n.version_no, 0) AS version_no,
                               d.current_version_no, n.payload_hash, n.content, d.status,
                               COALESCE(n.price_cut_requested, false) AS price_cut_requested, n.legal_review, COALESCE(u.is_fallback_model, false) AS is_fallback_model, n.fallback_ack_at
                        FROM venfit.draft d
                        LEFT JOIN venfit.draft_version n ON n.draft_id = d.draft_id AND n.version_no = COALESCE(CAST(:versionNo AS int), d.current_version_no)
                        LEFT JOIN venfit.llm_usage u ON u.llm_usage_id = n.llm_usage_id
                        JOIN venfit.rfq_vendor v ON v.rfq_vendor_id = d.rfq_vendor_id
                        JOIN venfit.rfq r ON r.rfq_id = v.rfq_id
                        WHERE d.draft_id = :draftId AND d.tenant_id = :tenant AND d.kind LIKE '%\\_MAIL'
                          AND (n.draft_version_id IS NOT NULL OR (CAST(:versionNo AS int) IS NULL AND d.current_version_no = 0))\
                        """)
                .param("versionNo", versionNo)
                .param("draftId", draftId)
                .param("tenant", access.tenantId())
                .query(Version.class)
                .optional()
                .orElseThrow(RfqLines::notFound);
    }

    record ApprovalView(
            UUID approvalId,
            String decision,
            String approvedPayloadHash,
            String decidedBy,
            OffsetDateTime decidedAt) {}

    record Quota(int REMINDER, int REINQUIRY, int NEGOTIATION) {}

    record DraftView(
            UUID draftId,
            UUID draftVersionId,
            String kind,
            UUID rfqVendorId,
            UUID basisDraftVersionId,
            int versionNo,
            String payloadHash,
            List<String> to,
            RecipientCheck recipientCheck,
            String subject,
            String body,
            List<Object> attachments,
            String status,
            String holdReason,
            boolean needsReapproval,
            boolean priceCutRequested,
            List<ApprovalView> approvals,
            List<String> changesFromLastApproved,
            Object legalReview,
            boolean isFallbackModel,
            OffsetDateTime fallbackAckAt,
            Quota quotaRemaining) {

        DraftView with(RecipientCheck check) {
            return new DraftView(
                    draftId,
                    draftVersionId,
                    kind,
                    rfqVendorId,
                    basisDraftVersionId,
                    versionNo,
                    payloadHash,
                    to,
                    check,
                    subject,
                    body,
                    attachments,
                    status,
                    holdReason,
                    needsReapproval,
                    priceCutRequested,
                    approvals,
                    changesFromLastApproved,
                    legalReview,
                    isFallbackModel,
                    fallbackAckAt,
                    quotaRemaining);
        }
    }

    /** U-052의 저장된 값. recipientCheck는 트랜잭션 밖에서 따로 확인한다. */
    @Transactional(readOnly = true)
    DraftView view(UUID draftId, Integer versionNo) {
        return view(version(draftId, versionNo));
    }

    /** T-36. 받는 사람과 승인 기록은 에이전트에 주지 않는다. */
    @Transactional(readOnly = true)
    JsonNode forAgent(UUID headerLineId, UUID draftId, Integer versionNo) {
        Version version = find(draftId, versionNo);
        RfqLines.requireSameLine(headerLineId, version.purchaseRequestLineId());
        ObjectNode draft = json.valueToTree(view(version));
        return draft.without(List.of("to", "recipientCheck", "approvals"));
    }

    private DraftView view(Version version) {
        UUID draftId = version.draftId();
        MailContent mail = version.mail(json);
        var approvals =
                jdbc.sql(
                                """
                                SELECT a.approval_id, a.decision, a.approved_payload_hash, a.approver_emp_no AS decided_by, a.decided_at
                                FROM venfit.approval a JOIN venfit.draft_version n ON n.draft_version_id = a.draft_version_id
                                WHERE n.draft_id = ? ORDER BY a.decided_at DESC\
                                """)
                        .param(draftId)
                        .query(ApprovalView.class)
                        .list();
        List<String> changes =
                jdbc.sql(
                                """
                                SELECT n.content FROM venfit.approval a JOIN venfit.draft_version n ON n.draft_version_id = a.draft_version_id
                                WHERE n.draft_id = ? AND a.decision = 'APPROVED' ORDER BY a.decided_at DESC LIMIT 1\
                                """)
                        .param(draftId)
                        .query(String.class)
                        .optional()
                        .map(approved -> changed(json.readValue(approved, MailContent.class), mail))
                        .orElse(null);
        UUID vendorId = version.rfqVendorId();
        var quota =
                new Quota(
                        remaining(vendorId, "REMINDER"),
                        remaining(vendorId, "REINQUIRY"),
                        remaining(vendorId, "NEGOTIATION"));
        boolean reapprove =
                UNSENT.contains(version.status()) && changes != null && !changes.isEmpty();
        return new DraftView(
                draftId,
                version.draftVersionId(),
                version.kind(),
                version.rfqVendorId(),
                version.basisDraftVersionId(),
                version.versionNo(),
                version.payloadHash(),
                mail.to(),
                null,
                mail.subject(),
                mail.body(),
                mail.attachments(),
                version.status(),
                lines.get(version.purchaseRequestLineId()).holdReason(),
                reapprove,
                version.priceCutRequested(),
                approvals,
                changes,
                legalReview(version),
                version.isFallbackModel(),
                version.fallbackAckAt(),
                quota);
    }

    /** 사유를 확인하며 남긴 메모는 명세의 응답에 없어 뺀다. */
    private Object legalReview(Version version) {
        return version.legalReview() == null
                ? null
                : ((ObjectNode) json.readTree(version.legalReview()))
                        .put("draftVersionId", version.draftVersionId().toString())
                        .without("ackNote");
    }

    /** 보냈는지 아직 모르는 메일이 있는지. */
    public boolean unsettled(UUID rfqVendorId, String kind) {
        return jdbc.sql(
                        """
                        SELECT EXISTS (SELECT 1 FROM venfit.execution e JOIN venfit.draft_version n ON n.draft_version_id = e.target_id
                            JOIN venfit.draft d ON d.draft_id = n.draft_id
                            WHERE e.action = 'MAIL_SEND' AND e.status IN ('STARTED', 'UNKNOWN') AND d.rfq_vendor_id = ? AND d.kind = ?)\
                        """)
                .params(rfqVendorId, kind)
                .query(Boolean.class)
                .single();
    }

    /**
     * 결과가 나올 때까지 협상을 바꾸거나 끝낼 수 없는 메일이 있는지. 철회를 요청했고 메일 번호도 없으면 다시 보내지 않고 결과도 알 수 없으므로 기다리지 않는다. 방금
     * 보내기 시작한 것은 곧 결과가 나오므로 기다린다.
     */
    public boolean sending(UUID rfqVendorId, String... kinds) {
        return jdbc.sql(
                        """
                        SELECT EXISTS (SELECT 1 FROM venfit.execution e JOIN venfit.draft_version n ON n.draft_version_id = e.target_id
                            JOIN venfit.draft d ON d.draft_id = n.draft_id
                            WHERE e.action = 'MAIL_SEND' AND e.status IN ('STARTED', 'UNKNOWN') AND d.rfq_vendor_id = ? AND d.kind = ANY(?)
                              AND (e.external_ref IS NOT NULL OR (e.status = 'STARTED' AND e.started_at > now() - interval '10 minutes')
                                   OR NOT EXISTS (SELECT 1 FROM venfit.work_record w WHERE w.tenant_id = e.tenant_id AND w.target_type = 'APPROVAL'
                                                                             AND w.target_id = e.approval_id AND w.detail ->> 'revoke_requested' = 'true')))\
                        """)
                .params(rfqVendorId, kinds)
                .query(Boolean.class)
                .single();
    }

    /** 남은 발송 횟수. 성공한 발송만 mail_message에 남는다. */
    public int remaining(UUID rfqVendorId, String mailKind) {
        return MAX_SENDS
                - jdbc.sql(
                                "SELECT count(*) FROM venfit.mail_message WHERE rfq_vendor_id = ? AND direction = 'OUT' AND mail_kind = ?")
                        .params(rfqVendorId, mailKind)
                        .query(Integer.class)
                        .single();
    }

    RecipientCheck recipientCheck(DraftView draft) {
        try {
            return suppliers.check(
                    suppliers.find(access.erpToken(false), draft.rfqVendorId()), draft.to());
        } catch (ApiException e) {
            return RecipientCheck.CHECK_FAILED;
        }
    }

    private static List<String> changed(MailContent before, MailContent after) {
        var fields = new ArrayList<String>();
        if (!Objects.equals(before.to(), after.to())) {
            fields.add("to");
        }
        if (!Objects.equals(before.subject(), after.subject())) {
            fields.add("subject");
        }
        if (!Objects.equals(before.body(), after.body())) {
            fields.add("body");
        }
        if (!Objects.equals(before.attachments(), after.attachments())) {
            fields.add("attachments");
        }
        return fields;
    }
}
