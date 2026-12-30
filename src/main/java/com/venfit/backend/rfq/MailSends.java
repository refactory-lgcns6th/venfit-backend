package com.venfit.backend.rfq;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.Executions;
import com.venfit.backend.common.Executions.ExecutionAction;
import com.venfit.backend.common.Executions.ExecutionCommand;
import com.venfit.backend.common.Executions.ExecutionStatus;
import com.venfit.backend.common.Executions.ExecutionTargetType;
import com.venfit.backend.erpclient.ErpClient;
import com.venfit.backend.erpclient.ErpClient.MailResult;
import com.venfit.backend.erpclient.ErpClient.MailRfq;
import com.venfit.backend.erpclient.ErpClient.MailSend;
import com.venfit.backend.rfq.MailDrafts.Version;
import com.venfit.backend.rfq.RfqLines.Line;
import com.venfit.backend.rfq.RfqSuppliers.RecipientCheck;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 메일 승인·발송(U-054), 결과 조회(U-057), 확인·복구(U-058), 수동 해소. 어댑터는 트랜잭션 밖에서 부른다. */
@Service
class MailSends {

    private static final Logger log = LoggerFactory.getLogger(MailSends.class);

    private static final String REMINDER = "REMINDER_MAIL";

    private final RfqLines lines;
    private final RfqSuppliers suppliers;
    private final MailDrafts drafts;
    private final MailDecisions decisions;
    private final NegotiationMailRules negotiation;
    private final ReplyCollector replies;
    private final Executions executions;
    private final WorkRecords records;
    private final Access access;
    private final ErpClient erp;
    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final TransactionTemplate tx;
    private final String mailboxId;

    MailSends(
            RfqLines lines,
            RfqSuppliers suppliers,
            MailDrafts drafts,
            MailDecisions decisions,
            NegotiationMailRules negotiation,
            ReplyCollector replies,
            Executions executions,
            WorkRecords records,
            Access access,
            ErpClient erp,
            JdbcClient jdbc,
            JsonMapper json,
            TransactionTemplate tx,
            @Value("${venfit.mail.mailbox-id:purchase}") String mailboxId) {
        this.lines = lines;
        this.suppliers = suppliers;
        this.drafts = drafts;
        this.decisions = decisions;
        this.negotiation = negotiation;
        this.replies = replies;
        this.executions = executions;
        this.records = records;
        this.access = access;
        this.erp = erp;
        this.jdbc = jdbc;
        this.json = json;
        this.tx = tx;
        this.mailboxId = mailboxId;
    }

    record Approve(@NotNull Integer versionNo, @NotBlank String approvedPayloadHash) {}

    record Approved(UUID approvalId, UUID executionId, ExecutionStatus status) {}

    record SendView(
            UUID executionId,
            UUID approvalId,
            ExecutionStatus status,
            String externalRef,
            OffsetDateTime startedAt,
            OffsetDateTime lastCheckedAt) {}

    record Reconciled(ExecutionStatus status, JsonNode result, OffsetDateTime lastCheckedAt) {}

    enum Resolution {
        CONFIRMED_SENT,
        CONFIRMED_NOT_SENT
    }

    /** documentClosed는 ERP에 남은 메일 문서가 없거나 닫은 것을 확인했다는 뜻이다. 남은 문서가 나중에 나가면 두 번 발송된다. */
    record Resolve(
            @NotNull Resolution resolution,
            String messageId,
            OffsetDateTime sentAt,
            Boolean documentClosed,
            String evidenceNote) {}

    /** status는 ERP에서 확인된 결과가 있으면 담당자의 입력이 아니라 그 결과다. */
    record Resolved(
            UUID executionId,
            ExecutionStatus status,
            String messageId,
            String erpLookupStatus,
            String resolvedBy,
            OffsetDateTime resolvedAt) {}

    /** 실행 한 건과 승인된 판. context에는 승인할 때 확인한 A-10의 rfq 값이 있다. */
    private record Send(
            UUID executionId,
            UUID approvalId,
            String requestKey,
            String payloadHash,
            String approvedPayloadHash,
            String approvalEffect,
            ExecutionStatus status,
            String externalRef,
            String result,
            OffsetDateTime startedAt,
            OffsetDateTime lastCheckedAt,
            UUID draftId,
            UUID draftVersionId,
            int versionNo,
            String kind,
            String content,
            String context,
            String actor,
            UUID rfqVendorId,
            String erpRfqNo,
            UUID purchaseRequestLineId) {

        /** 서버가 꺼져 STARTED로 남은 건은 UNKNOWN과 같다. */
        boolean unsettled() {
            return status == ExecutionStatus.STARTED || status == ExecutionStatus.UNKNOWN;
        }

        boolean rfq() {
            return "RFQ_MAIL".equals(kind);
        }

        String mailKind() {
            return MailSends.mailKind(kind);
        }
    }

    /** A-10과 mail_message가 쓰는 종류. */
    private static String mailKind(String kind) {
        return kind.substring(0, kind.length() - "_MAIL".length());
    }

    /** 업체마다 보낼 수 있는 횟수가 정해진 메일. */
    private static boolean limited(String kind) {
        return !List.of("RFQ_MAIL", "NOTICE_MAIL").contains(kind);
    }

    /** U-054 */
    Approved approve(UUID draftId, String key, Approve request) {
        String buyer = lines.buyer();
        Version version = drafts.version(draftId, null);
        var before = previous(version, key, request);
        if (before.isPresent()) {
            return before.get();
        }
        List<String> to = version.mail(json).to();
        try {
            return approve(version, key, buyer, request, to);
        } catch (ApiException e) {
            // 검사하던 트랜잭션이 끝난 뒤라 기록이 되돌려지지 않는다.
            if (e.code() == ErrorCode.RECIPIENT_NOT_ALLOWED) {
                blocked(version, buyer, to);
            }
            throw e;
        }
    }

    private void blocked(Version version, String buyer, List<String> to) {
        records.add(
                "STATUS_CHANGED",
                "USER",
                buyer,
                version.purchaseRequestLineId(),
                "DRAFT",
                version.draftId(),
                Map.of(
                        "draft_version_id",
                        version.draftVersionId(),
                        "code",
                        ErrorCode.RECIPIENT_NOT_ALLOWED,
                        "reason",
                        to.isEmpty()
                                ? "NO_RECIPIENT"
                                : to.stream().anyMatch(drafts::internal)
                                        ? "INTERNAL_ADDRESS"
                                        : "NOT_IN_ERP"));
    }

    private Approved approve(
            Version version, String key, String buyer, Approve request, List<String> to) {
        requireSendable(
                lines.get(version.purchaseRequestLineId()),
                version.kind(),
                version.rfqVendorId(),
                to,
                version.draftVersionId());
        if (version.isFallbackModel() && version.fallbackAckAt() == null) {
            throw new ApiException(ErrorCode.FALLBACK_ACK_REQUIRED, "대체 모델이 쓴 메일입니다. 먼저 재확인해 주세요.");
        }
        String token = access.erpToken(true);
        // 회신 수집이 오래 걸릴 수 있어 ERP는 그 뒤에 확인한다.
        collectReplies(version.kind(), version.purchaseRequestLineId(), version.rfqVendorId());
        MailRfq rfq =
                requireErpReady(
                        token,
                        version.kind(),
                        version.purchaseRequestLineId(),
                        version.rfqVendorId(),
                        to);

        var started =
                tx.execute(status -> {
                    lines.serialize("MAIL_SEND/" + key);
                    Line line = lines.lock(version.purchaseRequestLineId());
                    jdbc.sql("SELECT 1 FROM venfit.draft WHERE draft_id = ? FOR UPDATE")
                            .param(version.draftId())
                            .query(Integer.class)
                            .single();
                    var raced = previous(drafts.version(version.draftId(), null), key, request);
                    if (raced.isPresent()) {
                        return new Start(raced.get(), false);
                    }
                    requireSendable(
                            line,
                            version.kind(),
                            version.rfqVendorId(),
                            to,
                            version.draftVersionId());
                    requireSettled(version.kind(), version.rfqVendorId());
                    return new Start(start(version, key, buyer, rfq), true);
                });
        if (!started.created()) {
            return started.approved();
        }
        UUID executionId = started.approved().executionId();
        send(token, executionId);
        return new Approved(
                started.approved().approvalId(), executionId, load(executionId).status());
    }

    private record Start(Approved approved, boolean created) {}

    private record Previous(
            UUID executionId,
            UUID approvalId,
            UUID targetId,
            String requestKey,
            UUID draftId,
            ExecutionStatus status) {}

    /** 판을 대조하고, 같은 키의 처음 결과가 있으면 돌려준다. 이미 보냈거나 결과를 모르는 메일은 새 키라도 막는다. */
    private Optional<Approved> previous(Version version, String key, Approve request) {
        if (version.versionNo() != request.versionNo()
                || !request.approvedPayloadHash().equals(version.payloadHash())) {
            throw new ApiException(ErrorCode.VERSION_MISMATCH, "초안이 바뀌었습니다. 다시 확인해 주세요.");
        }
        var sends =
                jdbc.sql(
                                """
                                SELECT e.execution_id, e.approval_id, e.target_id, e.request_key, n.draft_id, e.status
                                FROM venfit.execution e JOIN venfit.draft_version n ON n.draft_version_id = e.target_id
                                WHERE e.tenant_id = ? AND e.action = 'MAIL_SEND' AND (e.request_key = ? OR n.draft_id = ?)\
                                """)
                        .params(access.tenantId(), key, version.draftId())
                        .query(Previous.class)
                        .list();
        for (Previous send : sends) {
            if (send.requestKey().equals(key)) {
                if (!send.targetId().equals(version.draftVersionId())) {
                    throw new ApiException(
                            ErrorCode.IDEMPOTENCY_CONFLICT, "같은 요청 키로 다른 메일을 보냈습니다.");
                }
                return Optional.of(
                        new Approved(send.approvalId(), send.executionId(), send.status()));
            }
        }
        if ("WRITING".equals(version.status())) {
            throw new ApiException(ErrorCode.VERSION_MISMATCH, "거절했거나 아직 쓰고 있는 초안입니다. 다시 확인해 주세요.");
        }
        // 삭제로 닫힌 초안은 메일 종류별 이유보다 품목행이 끝난 것을 먼저 알린다.
        if ("CLOSED".equals(version.status())
                && !"NOTICE_MAIL".equals(version.kind())
                && lines.get(version.purchaseRequestLineId()).closed()) {
            throw new ApiException(ErrorCode.LINE_CLOSED, "종료된 품목행입니다.");
        }
        if ("RFQ_MAIL".equals(version.kind()) && "CLOSED".equals(version.status())) {
            throw new ApiException(ErrorCode.VENDOR_NOT_ELIGIBLE, "업체를 해제해 닫힌 초안입니다.");
        }
        if (REMINDER.equals(version.kind()) && "CLOSED".equals(version.status())) {
            requireAwaitingReply(version.rfqVendorId());
            throw new ApiException(ErrorCode.VERSION_MISMATCH, "종료된 독촉 초안입니다. 다시 확인해 주세요.");
        }
        if (MailDrafts.NEGOTIATION.equals(version.kind())
                && List.of("LEGAL_REVIEW", "ACK_WAIT", "SUPERSEDED", "CLOSED")
                        .contains(version.status())) {
            negotiation.requireSendable(version.draftVersionId());
        }
        if (!"APPROVAL_WAIT".equals(version.status())
                || sends.stream()
                        .anyMatch(s ->
                                List.of(
                                                ExecutionStatus.STARTED,
                                                ExecutionStatus.UNKNOWN,
                                                ExecutionStatus.SUCCEEDED)
                                        .contains(s.status()))) {
            throw new ApiException(ErrorCode.ALREADY_SENT, "이미 보냈거나 발송 결과를 확인하고 있는 메일입니다.");
        }
        return Optional.empty();
    }

    /** 독촉은 보내기 직전에 회신을 다시 받는다. 받지 못하면 회신이 없는지 알 수 없어 보내지 않는다. */
    private void collectReplies(String kind, UUID lineId, UUID rfqVendorId) {
        if (REMINDER.equals(kind) && !replies.collect()) {
            replies.changeStatus(rfqVendorId, lineId, "REPLY_WAIT", "REPLY_CHECK_WAIT");
            throw new ApiException(ErrorCode.MAIL_UNAVAILABLE, "회신이 왔는지 확인하지 못해 독촉을 보내지 않았습니다.");
        }
    }

    private record Waiting(boolean awaiting, boolean unlinked, boolean replied) {}

    /** 어느 업체의 것인지 아직 모르는 회신이 있어도 독촉하지 않는다. */
    private void requireAwaitingReply(UUID rfqVendorId) {
        var vendor =
                jdbc.sql(
                                "SELECT v.status IN ('REPLY_WAIT', 'REPLY_CHECK_WAIT') AND v.reply_deadline > now() AS awaiting,"
                                        + ReplyCollector.UNLINKED
                                        + "AS unlinked, v.last_reply_at IS NOT NULL AS replied FROM venfit.rfq_vendor v WHERE v.rfq_vendor_id = ?")
                        .param(rfqVendorId)
                        .query(Waiting.class)
                        .single();
        if (!vendor.awaiting() && vendor.replied()) {
            throw new ApiException(ErrorCode.ALREADY_REPLIED, "이미 회신이 온 업체입니다.");
        }
        if (vendor.unlinked()) {
            throw new ApiException(
                    ErrorCode.ALREADY_REPLIED, "이 업체의 것일 수 있는 연결되지 않은 회신이 있습니다. 그 회신을 먼저 확인해 주세요.");
        }
        if (!vendor.awaiting()) {
            throw new ApiException(ErrorCode.VERSION_MISMATCH, "회신을 기다리는 업체가 아닙니다. 다시 확인해 주세요.");
        }
    }

    /** 앞 발송이 성공으로 확인되면 횟수를 넘길 수 있어, 결과를 모르는 동안에는 같은 업체에 같은 종류를 보내지 않는다. */
    private void requireSettled(String kind, UUID rfqVendorId) {
        if (limited(kind) && drafts.unsettled(rfqVendorId, kind)) {
            throw new ApiException(ErrorCode.ALREADY_SENT, "발송 결과를 확인하고 있는 같은 종류의 메일이 있습니다.");
        }
    }

    /** 품목행·견적요청의 종료와 선정, 보류, 수신자, 남은 횟수. 협상 메일은 목표 승인과 법률 검토도 본다. */
    private void requireSendable(
            Line line, String kind, UUID rfqVendorId, List<String> to, UUID draftVersionId) {
        lines.requireMailable(line, kind, rfqVendorId);
        // 통지는 끝난 품목행에서만 쓰므로 보류를 보지 않는다.
        if (line.held() && !"NOTICE_MAIL".equals(kind)) {
            throw new ApiException(ErrorCode.BUYER_HOLD, "보류 중인 품목행입니다.");
        }
        if (to.isEmpty() || to.stream().anyMatch(drafts::internal)) {
            throw MailDrafts.notAllowed();
        }
        if (REMINDER.equals(kind)) {
            requireAwaitingReply(rfqVendorId);
        }
        if (limited(kind) && drafts.remaining(rfqVendorId, mailKind(kind)) <= 0) {
            throw new ApiException(ErrorCode.SEND_LIMIT_REACHED, "이 업체에 보낼 수 있는 횟수를 모두 썼습니다.");
        }
        if (MailDrafts.NEGOTIATION.equals(kind)) {
            negotiation.requireSendable(draftVersionId);
        }
    }

    /** ERP의 거래 상태와 담당자 이메일(A-05), 구매요청(A-03)을 확인하고 A-10에 넣을 값을 만든다. 후속 메일은 저장된 rfqNo를 어댑터로 전달한다. */
    private MailRfq requireErpReady(
            String token, String kind, UUID lineId, UUID rfqVendorId, List<String> to) {
        Line line = lines.get(lineId);
        try {
            if (suppliers.bizNo(rfqVendorId).isEmpty()) {
                throw new ApiException(
                        ErrorCode.VENDOR_NOT_ELIGIBLE,
                        "사업자등록번호를 정하지 못해 ERP 거래 상태를 확인할 수 없는 업체입니다.");
            }
            var supplier = suppliers.find(token, rfqVendorId);
            if (supplier.registered() && !supplier.tradable()) {
                throw new ApiException(ErrorCode.VENDOR_NOT_ELIGIBLE, "ERP에서 거래가 중지된 업체입니다.");
            }
            if (!List.of(RecipientCheck.MATCHED, RecipientCheck.NOT_APPLICABLE)
                    .contains(suppliers.check(supplier, to))) {
                throw MailDrafts.notAllowed();
            }
            suppliers.register(rfqVendorId, supplier);
            // 통지는 삭제된 품목행의 업체에도 보낸다.
            if ("NOTICE_MAIL".equals(kind)) {
                return null;
            }
            if (line.erpPrNo() == null) {
                throw notReady();
            }
            var pr = erp.pr(token, line.erpPrNo()).data();
            var erpLine =
                    pr.lines().stream()
                            .filter(l -> l.lineNo().equals(line.erpLineRef()))
                            .findFirst()
                            .orElseThrow(MailSends::unavailable);
            if (Boolean.TRUE.equals(erpLine.deleted())) {
                throw new ApiException(ErrorCode.LINE_CLOSED, "ERP에서 삭제된 품목행입니다.");
            }
            var condition = pr.erpCondition();
            if (condition != null && "CLOSED".equals(condition.reason())) {
                throw new ApiException(
                        ErrorCode.ERP_NOT_READY, "ERP에서 종결된 구매요청입니다.", List.of("CLOSED"));
            }
            if (!"RFQ_MAIL".equals(kind)) {
                return null;
            }
            if (!condition.ready()) {
                throw notReady();
            }
            var deadline =
                    jdbc.sql("SELECT reply_deadline FROM venfit.rfq_vendor WHERE rfq_vendor_id = ?")
                            .param(rfqVendorId)
                            .query(OffsetDateTime.class)
                            .single();
            var contact = RfqSuppliers.contact(supplier, to.getFirst());
            return new MailRfq(
                    line.erpPrNo(),
                    line.erpLineRef(),
                    supplier.supplierCode(),
                    contact != null ? contact.contactCode() : null,
                    "KRW",
                    deadline);
        } catch (ApiException e) {
            // 어댑터의 404와 422는 조회 실패다. 구매요청이 삭제된 것으로 보지 않는다.
            throw e.code() == ErrorCode.NOT_FOUND || e.code() == ErrorCode.VALIDATION_FAILED
                    ? unavailable()
                    : e;
        } catch (RestClientException e) {
            throw unavailable();
        }
    }

    private static ApiException notReady() {
        return new ApiException(ErrorCode.ERP_NOT_READY, "ERP에서 구매요청이 최종 승인되지 않았습니다.");
    }

    private static ApiException unavailable() {
        return new ApiException(ErrorCode.ERP_UNAVAILABLE, "ERP에서 발송 조건을 확인하지 못했습니다.");
    }

    private Approved start(Version version, String key, String buyer, MailRfq rfq) {
        // DB는 마이크로초까지 저장한다. 업무 기록에 남기는 시각과 같게 한다.
        OffsetDateTime decidedAt =
                OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
        UUID approvalId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.approval (tenant_id, draft_version_id, decision, effect_status, approved_payload_hash, approver_emp_no, decided_at, request_key)
                                VALUES (?, ?, 'APPROVED', 'VALID', ?, ?, ?, ?) RETURNING approval_id\
                                """)
                        .params(
                                access.tenantId(),
                                version.draftVersionId(),
                                version.payloadHash(),
                                buyer,
                                decidedAt,
                                key)
                        .query(UUID.class)
                        .single();
        var execution =
                executions.start(
                        new ExecutionCommand(
                                ExecutionAction.MAIL_SEND,
                                ExecutionTargetType.DRAFT_VERSION,
                                version.draftVersionId(),
                                key,
                                version.payloadHash(),
                                approvalId,
                                buyer));
        jdbc.sql(
                        "UPDATE venfit.draft SET status = 'EXECUTING', updated_at = now() WHERE draft_id = ?")
                .param(version.draftId())
                .update();
        if (version.rfq()) {
            // 응답을 잃으면 같은 내용으로 다시 불러야 하므로 A-10의 rfq 값도 남긴다.
            jdbc.sql("UPDATE venfit.draft SET context = ?::jsonb WHERE draft_id = ?")
                    .params(json.writeValueAsString(rfq), version.draftId())
                    .update();
            jdbc.sql(
                            "UPDATE venfit.rfq_vendor SET status = 'SEND_RESULT_WAIT', updated_at = now() WHERE rfq_vendor_id = ?")
                    .param(version.rfqVendorId())
                    .update();
        }
        records.add(
                "APPROVED",
                "USER",
                buyer,
                version.purchaseRequestLineId(),
                "APPROVAL",
                approvalId,
                Map.of(
                        "draft_version_id",
                        version.draftVersionId(),
                        "decided_at",
                        decidedAt,
                        "approver_emp_no",
                        buyer));
        return new Approved(approvalId, execution.executionId(), execution.status());
    }

    /** 첫 발송. 거절이 분명할 때만 REJECTED이고 나머지 오류는 보냈는지 모르는 것이다. */
    private void send(String token, UUID executionId) {
        Send send = load(executionId);
        if (!matchesApproval(send)) {
            settle(executionId, ExecutionStatus.REJECTED, null, ErrorCode.VERSION_MISMATCH.name());
            return;
        }
        MailResult mail;
        try {
            if (MailDrafts.NEGOTIATION.equals(send.kind())) {
                negotiation.requireSendable(send.draftVersionId());
            }
            mail = deliver(token, send);
        } catch (ApiException e) {
            settle(
                    executionId,
                    e.code().status < 500 || e.details().contains(ErpClient.NOT_PROCESSED)
                            ? ExecutionStatus.REJECTED
                            : ExecutionStatus.UNKNOWN,
                    null,
                    e.code().name());
            return;
        } catch (RuntimeException e) {
            settle(executionId, ExecutionStatus.UNKNOWN, null, ErrorCode.MAIL_UNAVAILABLE.name());
            return;
        }
        settle(executionId, status(mail), mail, null);
    }

    private boolean matchesApproval(Send send) {
        String hash = json.readValue(send.content(), MailContent.class).hash(json);
        return hash.equals(send.approvedPayloadHash()) && hash.equals(send.payloadHash());
    }

    private MailResult deliver(String token, Send send) {
        MailContent mail = json.readValue(send.content(), MailContent.class);
        return erp.sendMail(
                        token,
                        send.requestKey(),
                        new MailSend(
                                send.mailKind(),
                                mailboxId,
                                mail.to(),
                                mail.subject(),
                                mail.body(),
                                List.of(),
                                send.rfq() ? json.readValue(send.context(), MailRfq.class) : null,
                                send.rfq() ? null : send.erpRfqNo()))
                .data();
    }

    private static ExecutionStatus status(MailResult mail) {
        return switch (mail == null || mail.status() == null || mail.messageId() == null
                ? "UNKNOWN"
                : mail.status()) {
            case "SENT" -> ExecutionStatus.SUCCEEDED;
            case "FAILED" -> ExecutionStatus.FAILED;
            default -> ExecutionStatus.UNKNOWN;
        };
    }

    /** 결과를 한 번만 저장한다. 이미 확정된 실행과 회신·견적 쪽으로 넘어간 업체 상태는 바꾸지 않는다. */
    private void settle(UUID executionId, ExecutionStatus status, MailResult mail, String code) {
        tx.executeWithoutResult(t -> {
            replies.lockMailbox();
            lines.lock(load(executionId).purchaseRequestLineId());
            Send send = load(executionId);
            if (!send.unsettled()) {
                return;
            }
            // 도담은 결과를 몰라도 요청 키를 메일 번호로 돌려준다. 저장하면 번호를 아는 메일로 보여 협상이 끝나지 않는다.
            boolean unknownId =
                    mail == null
                            || mail.messageId() == null
                            || status == ExecutionStatus.UNKNOWN
                                    && mail.messageId().equals(send.requestKey());
            String messageId = unknownId ? send.externalRef() : mail.messageId();
            Map<String, Object> result =
                    code != null
                            ? Map.of("code", code)
                            : mail == null
                                    ? null
                                    : Map.of("mailStatus", String.valueOf(mail.status()));
            executions.finish(executionId, status, messageId, result);
            if (status == ExecutionStatus.SUCCEEDED) {
                sent(send, messageId, mail);
            } else if (status != ExecutionStatus.UNKNOWN) {
                jdbc.sql(
                                "UPDATE venfit.approval SET effect_status = 'VOID', updated_at = now() WHERE approval_id = ?")
                        .param(send.approvalId())
                        .update();
                // 보내는 동안 품목행이 끝났거나, 회신이 왔거나 기한이 지난 업체의 독촉이거나, 목표가 바뀐 협상 메일이면 다시 보내지 않는다.
                jdbc.sql(
                                """
                                UPDATE venfit.draft d SET updated_at = now(),
                                       status = CASE WHEN d.kind <> 'NOTICE_MAIL' AND l.closed_at IS NOT NULL THEN 'CLOSED'
                                                     WHEN d.kind = 'REMINDER_MAIL' AND v.status NOT IN ('REPLY_WAIT', 'REPLY_CHECK_WAIT') THEN 'CLOSED'
                                                     WHEN d.kind = 'NEGOTIATION_MAIL' AND NOT EXISTS (SELECT 1 FROM venfit.approval a WHERE a.draft_version_id = d.basis_draft_version_id
                                                                                                      AND a.effect_status = 'VALID') THEN 'SUPERSEDED'
                                                     ELSE 'APPROVAL_WAIT' END
                                FROM venfit.rfq_vendor v JOIN venfit.rfq r ON r.rfq_id = v.rfq_id
                                JOIN venfit.purchase_request_line l ON l.purchase_request_line_id = r.purchase_request_line_id
                                WHERE v.rfq_vendor_id = d.rfq_vendor_id AND d.draft_id = ?\
                                """)
                        .param(send.draftId())
                        .update();
                if (send.rfq()) {
                    vendorStatus(send, "DRAFT_APPROVAL_WAIT");
                }
            }
        });
    }

    private void sent(Send send, String messageId, MailResult mail) {
        OffsetDateTime sentAt =
                mail.sentAt() == null ? OffsetDateTime.now(ZoneOffset.UTC) : mail.sentAt();
        UUID mailMessageId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.mail_message (tenant_id, direction, mailbox_id, message_id, rfq_vendor_id, mail_kind, draft_version_id, execution_id, subject, process_status)
                                VALUES (?, 'OUT', ?, ?, ?, ?, ?, ?, ?, 'LINKED') RETURNING mail_message_id\
                                """)
                        .params(
                                access.tenantId(),
                                mailboxId,
                                messageId,
                                send.rfqVendorId(),
                                send.mailKind(),
                                send.draftVersionId(),
                                send.executionId(),
                                json.readValue(send.content(), MailContent.class).subject())
                        .query(UUID.class)
                        .single();
        records.add(
                "MAIL_SENT",
                "TOOL",
                send.actor(),
                send.purchaseRequestLineId(),
                "MAIL_MESSAGE",
                mailMessageId,
                Map.of(
                        "mail_message_id",
                        mailMessageId,
                        "draft_id",
                        send.draftId(),
                        "version_no",
                        send.versionNo()));
        jdbc.sql(
                        "UPDATE venfit.draft SET status = 'DONE', completed_at = ?, updated_at = now() WHERE draft_id = ?")
                .params(sentAt, send.draftId())
                .update();
        // 업체의 상태와 보낸 시각은 견적요청 메일의 것이다.
        if (send.rfq()) {
            jdbc.sql(
                            "UPDATE venfit.rfq_vendor SET sent_at = ?, erp_rfq_no = COALESCE(?, erp_rfq_no), updated_at = now() WHERE rfq_vendor_id = ?")
                    .params(sentAt, mail.rfqNo(), send.rfqVendorId())
                    .update();
            vendorStatus(send, "REPLY_WAIT");
        }
        replies.linkWaiting(messageId);
    }

    /** 발송 결과를 확인하는 동안 품목행이나 견적요청이 끝났으면 회신이나 승인을 기다리지 않는다. */
    private void vendorStatus(Send send, String status) {
        jdbc.sql(
                        """
                        UPDATE venfit.rfq_vendor v SET status = CASE WHEN r.status = 'OPEN' AND NOT ? THEN ? ELSE 'ENDED' END, updated_at = now()
                        FROM venfit.rfq r WHERE r.rfq_id = v.rfq_id AND v.rfq_vendor_id = ? AND v.status = 'SEND_RESULT_WAIT'\
                        """)
                .params(
                        lines.get(send.purchaseRequestLineId()).closed(),
                        status,
                        send.rfqVendorId())
                .update();
    }

    /** U-057. 방금 쓴 값을 읽으므로 읽기 전용 트랜잭션을 쓰지 않는다. */
    SendView view(UUID executionId) {
        Send send = owned(executionId);
        return new SendView(
                executionId,
                send.approvalId(),
                send.status(),
                send.externalRef(),
                send.startedAt(),
                send.lastCheckedAt());
    }

    /** U-058. 관리자·운영자는 A-11 조회 결과만 반영하고, 아직 나가지 않은 메일을 이어서 보내는 것은 담당 구매 담당자만 한다. */
    Reconciled reconcile(UUID executionId) {
        var roles = access.currentUser().roles();
        boolean buyer = roles.contains(Role.BUYER);
        Send send =
                roles.contains(Role.ADMIN) || roles.contains(Role.OPERATOR)
                        ? load(executionId)
                        : owned(executionId);
        if (send.status() == ExecutionStatus.SUCCEEDED && send.rfq() && send.erpRfqNo() == null) {
            fillRfqNo(buyer ? access.erpToken(false) : access.erpReadToken(), send);
        } else if (send.unsettled()) {
            MailResult mail =
                    find(buyer ? access.erpToken(false) : access.erpReadToken(), buyer, send);
            if (mail != null || send.status() == ExecutionStatus.STARTED) {
                settle(executionId, status(mail), mail, null);
            }
            send = load(executionId);
        }
        return new Reconciled(
                send.status(),
                send.result() == null ? null : json.readTree(send.result()),
                send.lastCheckedAt());
    }

    /** 담당자가 발송됨으로 확인한 견적요청은 ERP 번호가 비어 있다. 조회만 하고, 확인하지 못하면 그대로 둔다. */
    private void fillRfqNo(String readToken, Send send) {
        MailResult mail;
        try {
            mail = erp.mail(readToken, send.externalRef()).data();
        } catch (ApiException | RestClientException e) {
            log.warn(
                    "견적요청 번호를 확인하지 못했다. executionId={} 원인={}",
                    send.executionId(),
                    e instanceof ApiException failure
                            ? failure.code()
                            : e.getClass().getSimpleName());
            return;
        }
        if (status(mail) == ExecutionStatus.SUCCEEDED
                && mail.rfqNo() != null
                && send.requestKey().equals(mail.requestKey())) {
            jdbc.sql(
                            "UPDATE venfit.rfq_vendor SET erp_rfq_no = ?, updated_at = now() WHERE rfq_vendor_id = ? AND erp_rfq_no IS NULL")
                    .params(mail.rfqNo(), send.rfqVendorId())
                    .update();
        }
    }

    /** 확인하지 못하면 null이다. 메일 번호를 모르면 요청 키로 찾는다. 도담은 요청 키가 메일 번호이고 VDF는 찾지 못한다. */
    private MailResult find(String readToken, boolean buyer, Send send) {
        try {
            MailResult mail =
                    erp.mail(
                                    readToken,
                                    send.externalRef() == null
                                            ? send.requestKey()
                                            : send.externalRef())
                            .data();
            // QUEUED만 아직 나가지 않은 것이 확인된 메일이다. 나머지는 다시 부르지 않는다.
            if (mail == null || !"QUEUED".equals(mail.status()) || !buyer || !stillApproved(send)) {
                return mail;
            }
            lines.owned(send.purchaseRequestLineId());
            String token = access.erpToken(true);
            // 이번이 첫 발송이 되므로 승인할 때의 조건을 다시 확인하고 같은 키로 부른다.
            List<String> to = json.readValue(send.content(), MailContent.class).to();
            collectReplies(send.kind(), send.purchaseRequestLineId(), send.rfqVendorId());
            requireErpReady(
                    token, send.kind(), send.purchaseRequestLineId(), send.rfqVendorId(), to);
            // ERP를 확인하는 동안 바뀌었을 수 있어 우리 쪽 조건은 부르기 직전에 읽는다.
            requireSendable(
                    lines.get(send.purchaseRequestLineId()),
                    send.kind(),
                    send.rfqVendorId(),
                    to,
                    send.draftVersionId());
            return stillApproved(send) && matchesApproval(send) ? deliver(token, send) : mail;
        } catch (ApiException e) {
            // 닫힌 메일은 한 번도 나가지 않은 메일이다. 다른 4xx는 이미 나간 뒤에도 올 수 있어 거절로 보지 않는다.
            if (e.details().contains("MAIL_CLOSED")) {
                settle(send.executionId(), ExecutionStatus.REJECTED, null, "MAIL_CLOSED");
            }
            return null;
        } catch (RestClientException e) {
            return null;
        }
    }

    /** A-11을 한 번 조회해 확인된 결과가 있으면 그것을, 없으면 담당자가 확인한 결과를 저장한다. A-10은 부르지 않는다. */
    Resolved resolve(UUID executionId, String key, Resolve input) {
        String buyer = lines.buyer();
        Resolve request = checked(input);
        String hash =
                Hashes.sha256(
                        json.writeValueAsString(List.of(executionId, request))
                                .getBytes(StandardCharsets.UTF_8));
        Send send = owned(executionId);
        var before = resolved(key, hash);
        if (before.isPresent()) {
            return before.get();
        }
        requireUnknown(send);

        String entered = send.externalRef() == null ? request.messageId() : null;
        // VDF의 메일 번호는 숫자이고, 도담은 요청 키가 메일 번호다.
        if (entered != null
                && !entered.matches("[1-9][0-9]{0,17}")
                && !entered.equals(send.requestKey())) {
            throw invalid("이 메일의 번호가 아닙니다. ERP나 메일함에서 확인한 번호를 입력해 주세요.", "messageId");
        }
        String knownId = send.externalRef() != null ? send.externalRef() : entered;
        MailResult found = null;
        String lookup;
        try {
            found =
                    erp.mail(access.erpToken(false), knownId != null ? knownId : send.requestKey())
                            .data();
            lookup = found == null || found.status() == null ? "UNKNOWN" : found.status();
        } catch (ApiException e) {
            if (e.code() == ErrorCode.AUTH_REQUIRED || e.code() == ErrorCode.ERP_FORBIDDEN) {
                throw e;
            }
            // VDF는 메일 번호가 아닌 요청 키로 물으면 422다.
            if (e.code() != ErrorCode.NOT_FOUND && e.code() != ErrorCode.VALIDATION_FAILED) {
                throw lookupFailed();
            }
            lookup = "NOT_FOUND";
        } catch (RestClientException e) {
            throw lookupFailed();
        }

        ExecutionStatus status = status(found);
        MailResult mail = found;
        // 담당자가 적은 번호는 다른 메일의 것일 수 있어, ERP가 준 요청 키가 이 발송의 것일 때만 믿는다.
        if (entered != null
                && !entered.equals(send.requestKey())
                && (found == null || !send.requestKey().equals(found.requestKey()))) {
            throw invalid("입력한 번호의 메일이 이 발송과 맞지 않습니다. 번호를 다시 확인해 주세요.", "messageId");
        }
        if (status == ExecutionStatus.SUCCEEDED && found.sentAt() == null) {
            mail = new MailResult(found.messageId(), "SENT", found.rfqNo(), request.sentAt(), null);
        } else if (status == ExecutionStatus.UNKNOWN) {
            if (request.resolution() == Resolution.CONFIRMED_SENT) {
                requireSentNumber(send, knownId, lookup);
                status = ExecutionStatus.SUCCEEDED;
                mail = new MailResult(knownId, "SENT", null, request.sentAt(), null);
            } else {
                status = ExecutionStatus.NOT_PROCESSED;
                mail = null;
            }
        }
        return commit(send, key, hash, request, buyer, status, mail, lookup, entered);
    }

    private static Resolve checked(Resolve input) {
        String note = input.evidenceNote() == null ? "" : input.evidenceNote().strip();
        if (note.length() < 10) {
            throw new ApiException(ErrorCode.EVIDENCE_REQUIRED, "확인한 근거를 10자 이상 입력해 주세요.");
        }
        if (note.length() > 500 || note.indexOf('\0') >= 0) {
            throw invalid("확인한 근거는 500자 이하이고 제어 문자를 넣을 수 없습니다.", "evidenceNote");
        }
        String messageId =
                input.messageId() == null || input.messageId().isBlank()
                        ? null
                        : input.messageId().strip().toLowerCase(Locale.ROOT);
        if (messageId != null && !messageId.matches("[0-9a-z]{1,64}")) {
            throw invalid("메일 번호의 형식이 맞지 않습니다.", "messageId");
        }
        if (input.resolution() == Resolution.CONFIRMED_SENT) {
            if (input.sentAt() == null || input.sentAt().isAfter(OffsetDateTime.now())) {
                throw invalid("확인한 발송 시각이 필요하고 지금보다 늦을 수 없습니다.", "sentAt");
            }
        } else if (messageId != null || input.sentAt() != null) {
            List<String> invalid = new ArrayList<>();
            if (messageId != null) {
                invalid.add("messageId");
            }
            if (input.sentAt() != null) {
                invalid.add("sentAt");
            }
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED, "발송되지 않은 메일에는 메일 번호와 발송 시각을 넣을 수 없습니다.", invalid);
        } else if (!Boolean.TRUE.equals(input.documentClosed())) {
            throw invalid("ERP에 남은 메일 문서를 닫았는지 확인해 주세요.", "documentClosed");
        }
        return new Resolve(
                input.resolution(), messageId, input.sentAt(), input.documentClosed(), note);
    }

    /** 확인하지 못한 채 풀면 나간 메일을 두 번 보내거나, ERP가 준 견적요청 번호를 잃는다. */
    private static ApiException lookupFailed() {
        return new ApiException(
                ErrorCode.MAIL_UNAVAILABLE, "ERP에서 발송 결과를 확인하지 못했습니다. 조회가 되면 다시 시도해 주세요.");
    }

    private static ApiException invalid(String message, String... fields) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, message, List.of(fields));
    }

    /** 번호가 없으면 발송 기록을 남기고 회신을 연결할 수 없어 UNKNOWN으로 둔다. */
    private static void requireSentNumber(Send send, String messageId, String lookup) {
        if (messageId == null) {
            throw invalid("메일 번호를 알 수 없습니다. ERP나 메일함에서 확인한 번호를 입력해 주세요.", "messageId");
        }
        if ("QUEUED".equals(lookup)) {
            throw invalid("ERP에서 아직 보내지 않은 메일입니다.");
        }
        if ("NOT_FOUND".equals(lookup) && send.externalRef() == null) {
            throw invalid("ERP에서 찾을 수 없는 메일 번호입니다.", "messageId");
        }
    }

    private static void requireUnknown(Send send) {
        if (send.status() != ExecutionStatus.UNKNOWN) {
            throw new ApiException(ErrorCode.ALREADY_COMPLETED, "결과를 확인할 수 없는 상태의 발송이 아닙니다.");
        }
    }

    private Resolved commit(
            Send before,
            String key,
            String hash,
            Resolve request,
            String buyer,
            ExecutionStatus status,
            MailResult mail,
            String lookup,
            String entered) {
        return tx.execute(t -> {
            lines.serialize("MAIL_RESOLVE/" + key);
            replies.lockMailbox();
            lines.lock(before.purchaseRequestLineId());
            var raced = resolved(key, hash);
            if (raced.isPresent()) {
                return raced.get();
            }
            requireUnknown(owned(before.executionId()));
            if (status == ExecutionStatus.SUCCEEDED
                    && usedElsewhere(mail.messageId(), before.executionId())) {
                throw new ApiException(
                        ErrorCode.VALIDATION_FAILED,
                        "다른 메일에 이미 쓰인 메일 번호입니다.",
                        entered != null && entered.equals(mail.messageId())
                                ? List.of("messageId")
                                : List.of());
            }
            settle(
                    before.executionId(),
                    status,
                    mail,
                    status == ExecutionStatus.NOT_PROCESSED ? "MANUAL_CONFIRMED_NOT_SENT" : null);
            Send send = load(before.executionId());
            var result =
                    new Resolved(
                            send.executionId(),
                            send.status(),
                            send.externalRef(),
                            lookup,
                            buyer,
                            OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS));
            var detail = new LinkedHashMap<String, Object>();
            detail.put("resolution", request.resolution());
            detail.put("evidence_note", request.evidenceNote());
            if (request.messageId() != null) {
                detail.put("entered_message_id", request.messageId());
            }
            detail.put("idempotency_key", key);
            detail.put("payload_hash", hash);
            detail.put("result", result);
            records.add(
                    "STATUS_CHANGED",
                    "USER",
                    buyer,
                    send.purchaseRequestLineId(),
                    "EXECUTION",
                    send.executionId(),
                    before.status().name(),
                    send.status().name(),
                    detail);
            return result;
        });
    }

    private boolean usedElsewhere(String messageId, UUID executionId) {
        return jdbc.sql(
                        """
                        SELECT EXISTS (SELECT 1 FROM venfit.mail_message WHERE tenant_id = :tenant AND mailbox_id = :mailbox AND message_id = :id)
                            OR EXISTS (SELECT 1 FROM venfit.execution WHERE tenant_id = :tenant AND action = 'MAIL_SEND' AND external_ref = :id AND execution_id <> :execution)\
                        """)
                .param("tenant", access.tenantId())
                .param("mailbox", mailboxId)
                .param("id", messageId)
                .param("execution", executionId)
                .query(Boolean.class)
                .single();
    }

    private record ResolvedRow(String hash, String result) {}

    private Optional<Resolved> resolved(String key, String hash) {
        return jdbc.sql(
                        """
                        SELECT detail ->> 'payload_hash' AS hash, detail ->> 'result' AS result FROM venfit.work_record
                        WHERE tenant_id = ? AND kind = 'STATUS_CHANGED' AND target_type = 'EXECUTION' AND detail ->> 'idempotency_key' = ?\
                        """)
                .params(access.tenantId(), key)
                .query(ResolvedRow.class)
                .optional()
                .map(row -> {
                    if (!row.hash().equals(hash)) {
                        throw new ApiException(
                                ErrorCode.IDEMPOTENCY_CONFLICT, "같은 요청 키로 다른 내용을 보냈습니다.");
                    }
                    return json.readValue(row.result(), Resolved.class);
                });
    }

    private boolean stillApproved(Send send) {
        return "VALID".equals(load(send.executionId()).approvalEffect())
                && !decisions.revokeRequested(send.approvalId());
    }

    private Send owned(UUID executionId) {
        lines.buyer();
        Send send = load(executionId);
        lines.owned(send.purchaseRequestLineId());
        return send;
    }

    private Send load(UUID executionId) {
        return jdbc.sql(
                        """
                        SELECT e.execution_id, e.approval_id, e.request_key, e.payload_hash, a.approved_payload_hash, a.effect_status AS approval_effect, e.status, e.external_ref, e.result, e.started_at,
                               e.last_checked_at, n.draft_id, n.draft_version_id, n.version_no, d.kind, n.content, d.context, e.actor, d.rfq_vendor_id, v.erp_rfq_no, r.purchase_request_line_id
                        FROM venfit.execution e
                        JOIN venfit.approval a ON a.approval_id = e.approval_id
                        JOIN venfit.draft_version n ON n.draft_version_id = e.target_id
                        JOIN venfit.draft d ON d.draft_id = n.draft_id
                        JOIN venfit.rfq_vendor v ON v.rfq_vendor_id = d.rfq_vendor_id
                        JOIN venfit.rfq r ON r.rfq_id = v.rfq_id
                        WHERE e.execution_id = ? AND e.tenant_id = ? AND e.action = 'MAIL_SEND'\
                        """)
                .params(executionId, access.tenantId())
                .query(Send.class)
                .optional()
                .orElseThrow(RfqLines::notFound);
    }
}
