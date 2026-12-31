package com.venfit.backend.handoff;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.Executions;
import com.venfit.backend.erpclient.ErpClient;
import com.venfit.backend.handoff.HandoffSupport.LineInfo;
import com.venfit.backend.quote.QuoteComparisons;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 업체 선정·ERP 전송 승인(U-096) 및 결과 조회(U-097). */
@Service
public class Handoffs {

    private static final Logger log = LoggerFactory.getLogger(Handoffs.class);

    private final JdbcClient jdbc;
    private final Access access;
    private final ErpClient erp;
    private final Executions executions;
    private final HandoffSupport support;
    private final QuoteComparisons comparisons;
    private final ObjectProvider<TransferReconciler> reconcilerProvider;
    private final TransactionTemplate tx;

    Handoffs(
            JdbcClient jdbc,
            Access access,
            ErpClient erp,
            Executions executions,
            HandoffSupport support,
            QuoteComparisons comparisons,
            ObjectProvider<TransferReconciler> reconcilerProvider,
            PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.access = access;
        this.erp = erp;
        this.executions = executions;
        this.support = support;
        this.comparisons = comparisons;
        this.reconcilerProvider = reconcilerProvider;
        this.tx = new TransactionTemplate(txManager);
    }

    /** U-096: 업체 선정과 ERP 전송을 한 번에 승인하고 실행한다. */
    public SelectOutcome selectAndApprove(UUID lineId, String key, SelectRequest req) {
        CurrentUser buyer = support.requireBuyer();
        if (req == null) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "필수 요청 항목이 누락되었습니다.");
        }
        List<String> missing = new ArrayList<>();
        if (req.quoteComparisonId() == null) {
            missing.add("quoteComparisonId");
        }
        if (req.rfqVendorId() == null) {
            missing.add("rfqVendorId");
        }
        if (req.draftId() == null) {
            missing.add("draftId");
        }
        if (req.versionNo() == null) {
            missing.add("versionNo");
        }
        if (req.approvedPayloadHash() == null || req.approvedPayloadHash().isBlank()) {
            missing.add("approvedPayloadHash");
        }
        if (!missing.isEmpty()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "필수 요청 항목이 누락되었습니다.", missing);
        }
        if (req.selectionReason() == null || req.selectionReason().isBlank()) {
            throw new ApiException(ErrorCode.REASON_REQUIRED, "업체 선정 사유가 필요합니다.");
        }

        String reqHash = requestFingerprint(req);
        UUID tenantId = support.tenantId();

        // 1~2단계: 멱등 확인 및 사전 검증(승인 직전 확인은 readOnly를 쓰지 않는다). 아직 아무것도 저장하지 않는다.
        PreCheckResult pre =
                tx.execute(
                        s -> preCheck(lineId, tenantId, buyer.empNo(), key, reqHash, req, false));
        if (pre.replay() != null) {
            return pre.replay();
        }

        // 3단계: ERP 쓰기 토큰 확인 및 A-03 erpCondition.ready 확인(트랜잭션 밖). 여기까지 저장 없음.
        String erpWriteToken = access.erpToken(true);
        if (!pre.targets().isEmpty()) {
            ensureErpReadyForSend(erpWriteToken, pre.line());
        }

        // 4~5단계: 한 트랜잭션에서 품목행과 묶음을 잠그고 재검증 뒤 선정·승인·실행·접수행·업무기록을 저장한다.
        CommitResult committed =
                tx.execute(s ->
                        commitSelectionAndApproval(
                                lineId, tenantId, buyer.empNo(), key, reqHash, req));
        if (committed.replay() != null) {
            return committed.replay();
        }
        if (committed.closedOnly()) {
            return new SelectOutcome(
                    true, null, committed.draftId(), committed.selectedAt(), null, "CLOSED");
        }

        // 6~8단계: 커밋 뒤 대조 -> A-07 -> 결과 저장 -> 접수 확인(공통 실행 파이프라인).
        String finalStatus = dispatchAndReconcile(committed, tenantId, erpWriteToken, key);
        return new SelectOutcome(
                false,
                committed.approvalId(),
                committed.draftId(),
                committed.selectedAt(),
                committed.executionId(),
                finalStatus);
    }

    /** U-131: 이미 업체를 선정한 품목행의 전송 묶음을 다시 승인해 보낸다(선정 결과·VENDOR_SELECTED 미변경). */
    public ReapproveResponse reapprove(UUID draftId, String key, ReapproveRequest req) {
        CurrentUser buyer = support.requireBuyer();
        if (req == null) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "필수 요청 항목이 누락되었습니다.");
        }
        List<String> missing = new ArrayList<>();
        if (req.versionNo() == null) {
            missing.add("versionNo");
        }
        if (req.approvedPayloadHash() == null || req.approvedPayloadHash().isBlank()) {
            missing.add("approvedPayloadHash");
        }
        if (!missing.isEmpty()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "필수 요청 항목이 누락되었습니다.", missing);
        }

        String reqHash = reapproveFingerprint(draftId, req);
        UUID tenantId = support.tenantId();

        // 1~2단계: 멱등 확인 및 사전 검증(저장 없음).
        ReapproveCheckResult pre =
                tx.execute(s ->
                        preCheckReapprove(
                                draftId, tenantId, buyer.empNo(), key, reqHash, req, false));
        if (pre.replay() != null) {
            SelectOutcome r = pre.replay();
            return new ReapproveResponse(r.approvalId(), r.draftId(), r.executionId(), r.status());
        }

        // 3단계: ERP 쓰기 토큰 확인 및 A-03 erpCondition.ready 확인(트랜잭션 밖).
        String erpWriteToken = access.erpToken(true);
        ensureErpReadyForSend(erpWriteToken, pre.line());
        // 미접수로 푼 뒤 ERP가 늦게 접수했으면 접수로 되돌리고 보내지 않는다. 다시 보내면 두 번 접수된다.
        if (reconcilerProvider
                .getObject()
                .restoreLateReceipts(
                        pre.line().lineId(),
                        pre.targets().stream()
                                .map(q -> UUID.fromString(q.get("rfqVendorId").toString()))
                                .toList())) {
            throw new ApiException(
                    ErrorCode.ALREADY_COMPLETED,
                    "미접수로 풀었던 견적이 ERP에 접수돼 있어 접수로 되돌렸습니다. 전송 대상을 다시 확인해 주세요.");
        }

        // 4~5단계: 잠금·재검증 후 승인·실행·접수행 저장(선정 결과는 바꾸지 않는다).
        CommitResult committed =
                tx.execute(
                        s -> commitReapproval(draftId, tenantId, buyer.empNo(), key, reqHash, req));
        if (committed.replay() != null) {
            SelectOutcome r = committed.replay();
            return new ReapproveResponse(r.approvalId(), r.draftId(), r.executionId(), r.status());
        }

        // 6~8단계: 커밋 뒤 대조 -> A-07 -> 결과 저장 -> 접수 확인(U-096과 공통).
        String finalStatus = dispatchAndReconcile(committed, tenantId, erpWriteToken, key);
        return new ReapproveResponse(
                committed.approvalId(), committed.draftId(), committed.executionId(), finalStatus);
    }

    private void ensureErpReadyForSend(String erpWriteToken, LineInfo line) {
        ErpClient.PrDetail prDetail = fetchPrForApproval(erpWriteToken, line.erpPrNo());
        // ready는 구매요청 단위라 이 행이 ERP에서 삭제됐는지는 따로 본다.
        if (Boolean.TRUE.equals(HandoffSupport.erpLine(prDetail, line).deleted())) {
            throw new ApiException(ErrorCode.LINE_CLOSED, "ERP에서 삭제된 품목행입니다.");
        }
        if (prDetail.erpCondition() == null || !prDetail.erpCondition().ready()) {
            String reason =
                    prDetail.erpCondition() == null ? null : prDetail.erpCondition().reason();
            throw new ApiException(
                    ErrorCode.ERP_NOT_READY,
                    "ERP 승인 조건이 충족되지 않았습니다.",
                    reason == null ? List.of() : List.of(reason));
        }
    }

    /** 6~8단계 공통: 커밋 뒤 내용·견적·중복 재대조 -> A-07 -> 결과 저장 -> 접수 확인 -> 최종 상태 반환. */
    private String dispatchAndReconcile(
            CommitResult committed, UUID tenantId, String erpWriteToken, String key) {
        DispatchCheck check = tx.execute(s -> verifyBeforeDispatch(committed, tenantId));
        if (!check.ok()) {
            tx.executeWithoutResult(
                    s -> markPreDispatchRejected(committed, tenantId, check.reason()));
            return "CORRECTION_WAIT";
        }

        // A-07 호출(트랜잭션 밖). 스스로 재전송하지 않는다.
        SendOutcome sendOutcome =
                callA07(
                        erpWriteToken,
                        key,
                        committed.approvalId(),
                        check.prNo(),
                        check.quoteLines());

        // 결과 저장.
        tx.executeWithoutResult(s -> applyA07Results(committed, tenantId, sendOutcome));

        // A-07 뒤 접수 확인을 한 번 부른다. 실패해도 승인 응답은 실패하지 않는다.
        TransferReconciler reconciler = reconcilerProvider.getIfAvailable();
        if (reconciler != null) {
            try {
                reconciler.reconcile(committed.draftId());
            } catch (RuntimeException e) {
                log.warn(
                        "ERP 접수 확인을 못 했다. draftId={} 원인={}",
                        committed.draftId(),
                        e.getClass().getSimpleName());
            }
        }

        return tx.execute(s ->
                jdbc.sql("SELECT status FROM venfit.draft WHERE draft_id = ?")
                        .param(committed.draftId())
                        .query(String.class)
                        .single());
    }

    /** U-097: DB에 저장된 ERP 전송 결과만 조회한다. 어댑터를 부르지 않고 readOnly를 쓰지 않는다. */
    public TransferResultResponse resultForBuyer(UUID draftId) {
        CurrentUser buyer = support.requireBuyer();
        UUID tenantId = support.tenantId();
        return tx.execute(s -> loadTransferResult(draftId, tenantId, buyer.empNo()));
    }

    /** 품목행의 첫 전송, 재전송, 추가 전송 묶음을 만든 순서로 준다. 묶음마다 U-097과 같다. */
    public List<TransferResultResponse> resultsForBuyer(UUID lineId) {
        CurrentUser buyer = support.requireBuyer();
        UUID tenantId = support.tenantId();
        return tx.execute(s ->
                jdbc
                        .sql(
                                "SELECT draft_id FROM venfit.draft WHERE purchase_request_line_id = ? AND tenant_id = ? AND kind = 'ERP_TRANSFER' ORDER BY created_at, draft_id")
                        .params(lineId, tenantId)
                        .query(UUID.class)
                        .list()
                        .stream()
                        .map(id -> loadTransferResult(id, tenantId, buyer.empNo()))
                        .toList());
    }

    /** U-098: 미확인 접수만 조회 토큰으로 대사하고 현재 상태와 업체별 최신 접수를 반환한다. */
    public ReconcileResponse reconcileForUser(UUID draftId) {
        CurrentUser user =
                support.requireAnyRole(
                        CurrentUser.Role.BUYER, CurrentUser.Role.ADMIN, CurrentUser.Role.OPERATOR);
        UUID tenantId = support.tenantId();
        String buyerFilter = HandoffSupport.isOperatorOrAdmin(user) ? null : user.empNo();

        // 권한·존재 확인(readOnly 미사용)
        tx.executeWithoutResult(s -> verifyDraftAccess(draftId, tenantId, buyerFilter));

        TransferReconciler reconciler = reconcilerProvider.getIfAvailable();
        if (reconciler != null) {
            reconciler.reconcile(draftId);
        }

        return tx.execute(s -> {
            String status =
                    jdbc.sql("SELECT status FROM venfit.draft WHERE draft_id = ? AND tenant_id = ?")
                            .params(draftId, tenantId)
                            .query(String.class)
                            .single();
            return new ReconcileResponse(status, loadLatestReceipts(draftId));
        });
    }

    /** Issue #17: 확인 불가(UNKNOWN) 접수 행을 담당 구매 담당자의 확인 근거와 함께 수동 해소한다. */
    public ManualResolveResponse resolveUnknown(
            UUID draftId, UUID handoffReceiptId, String key, ManualResolveRequest req) {
        CurrentUser buyer = support.requireBuyer();
        ValidatedManualResolve validated = validateManualResolve(req);
        UUID tenantId = support.tenantId();
        String reqHash = manualResolveFingerprint(draftId, handoffReceiptId, validated);

        // 1단계: 권한·소속·멱등·UNKNOWN 사전 확인(트랜잭션 내 저장 없음).
        ManualResolvePreCheck pre =
                tx.execute(s ->
                        preCheckManualResolve(
                                draftId, handoffReceiptId, tenantId, buyer.empNo(), key, reqHash));
        if (pre.replay() != null) {
            return pre.replay();
        }

        // 2단계: 트랜잭션 밖에서 A-09를 1회 조회해 ERP가 아는 결과와 어긋나는 해소를 막는다.
        boolean confirmedReceived = "CONFIRMED_RECEIVED".equals(validated.resolution());
        String finalReceiptStatus;
        String finalReceiptNo;
        Integer finalRevision;
        Boolean finalMatched;

        ErpLookupOutcome lookup = lookupSubmissionBestEffort(handoffReceiptId);
        if (confirmedReceived) {
            if ("REJECTED".equals(lookup.status())) {
                String rejectReason =
                        lookup.submission() == null ? null : lookup.submission().rejectReason();
                List<String> details =
                        (rejectReason == null || rejectReason.isBlank())
                                ? List.of()
                                : List.of(rejectReason);
                throw new ApiException(
                        ErrorCode.ALREADY_COMPLETED, "ERP에서 거절된 접수입니다. 대사 후 정정해 주세요.", details);
            }
            finalReceiptStatus = "RECEIVED";
            if ("RECEIVED".equals(lookup.status()) && lookup.submission() != null) {
                ErpClient.Submission sub = lookup.submission();
                finalReceiptNo =
                        (sub.receiptNo() != null && !sub.receiptNo().isBlank())
                                ? sub.receiptNo().trim()
                                : validated.receiptNo();
                finalRevision = sub.revision();
                finalMatched =
                        TransferReconciler.contentMatches(
                                findApprovedQuote(
                                        pre.target().contentJson(), pre.target().rfqVendorId()),
                                sub.content());
            } else {
                finalReceiptNo = validated.receiptNo();
                // ERP가 확인해 주지 않은 판 번호는 저장하지 않는다. 비워 두면 정정할 때 접수번호와 함께 ERP 값으로 채운다.
                finalRevision = null;
                finalMatched = Boolean.TRUE;
            }
        } else {
            if ("UNAVAILABLE".equals(lookup.status())) {
                // 접수된 건을 미접수로 풀면 다시 보낼 때 두 번 접수된다.
                throw new ApiException(
                        ErrorCode.ERP_UNAVAILABLE, "ERP에서 접수 여부를 확인하지 못했습니다. 조회가 되면 다시 시도해 주세요.");
            }
            if (!"NOT_FOUND".equals(lookup.status())) {
                throw new ApiException(
                        ErrorCode.ALREADY_COMPLETED, "ERP에 결과가 있는 접수입니다. 대사로 확인해 주세요.");
            }
            finalReceiptStatus = "FAILED";
            finalReceiptNo = null;
            finalRevision = null;
            finalMatched = null;
        }

        // 3단계: 잠금·조건부 UNKNOWN 전이·묶음/실행 집계·감사 기록을 한 트랜잭션으로 커밋한다.
        ResolvedValues values =
                new ResolvedValues(
                        confirmedReceived,
                        finalReceiptStatus,
                        finalReceiptNo,
                        finalRevision,
                        finalMatched,
                        lookup.status(),
                        validated.revision());
        return tx.execute(s ->
                commitManualResolve(
                        draftId,
                        handoffReceiptId,
                        tenantId,
                        buyer.empNo(),
                        key,
                        reqHash,
                        validated.evidenceNote(),
                        values));
    }

    private static ValidatedManualResolve validateManualResolve(ManualResolveRequest req) {
        if (req == null || req.resolution() == null) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "해소 결과(resolution)가 필요합니다.",
                    List.of("resolution"));
        }
        String resolution = req.resolution().trim();
        boolean confirmedReceived = "CONFIRMED_RECEIVED".equals(resolution);
        boolean confirmedNotReceived = "CONFIRMED_NOT_RECEIVED".equals(resolution);
        if (!confirmedReceived && !confirmedNotReceived) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED, "올바르지 않은 resolution 값입니다.", List.of("resolution"));
        }

        List<String> invalid = new ArrayList<>();
        if (req.evidenceNote() != null && req.evidenceNote().indexOf('\0') >= 0) {
            invalid.add("evidenceNote");
        }
        if (req.receiptNo() != null && req.receiptNo().indexOf('\0') >= 0) {
            invalid.add("receiptNo");
        }
        if (!invalid.isEmpty()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "허용되지 않는 문자가 포함되어 있습니다.", invalid);
        }

        String evidenceNote = req.evidenceNote() == null ? "" : req.evidenceNote().trim();
        if (evidenceNote.length() < 10) {
            throw new ApiException(ErrorCode.EVIDENCE_REQUIRED, "수동 해소 근거는 10자 이상 입력해야 합니다.");
        }
        if (evidenceNote.length() > 500) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "수동 해소 근거는 500자 이하여야 합니다.",
                    List.of("evidenceNote"));
        }

        if (confirmedReceived) {
            String receiptNo = req.receiptNo() == null ? "" : req.receiptNo().trim();
            if (receiptNo.isEmpty() || receiptNo.length() > 64) {
                throw new ApiException(
                        ErrorCode.VALIDATION_FAILED,
                        "CONFIRMED_RECEIVED에는 1~64자 접수번호(receiptNo)가 필요합니다.",
                        List.of("receiptNo"));
            }
            if (req.revision() != null && req.revision() < 1) {
                throw new ApiException(
                        ErrorCode.VALIDATION_FAILED,
                        "revision은 1 이상의 정수여야 합니다.",
                        List.of("revision"));
            }
            if (!Boolean.TRUE.equals(req.contentConfirmed())) {
                throw new ApiException(
                        ErrorCode.VALIDATION_FAILED,
                        "승인한 견적과 ERP 접수 내용이 같은지 확인(contentConfirmed)해야 합니다.",
                        List.of("contentConfirmed"));
            }
            return new ValidatedManualResolve(resolution, receiptNo, req.revision(), evidenceNote);
        }

        if (req.receiptNo() != null && !req.receiptNo().isBlank()) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "CONFIRMED_NOT_RECEIVED에는 receiptNo를 지정할 수 없습니다.",
                    List.of("receiptNo"));
        }
        if (req.revision() != null) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "CONFIRMED_NOT_RECEIVED에는 revision을 지정할 수 없습니다.",
                    List.of("revision"));
        }
        if (req.contentConfirmed() != null) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "CONFIRMED_NOT_RECEIVED에는 contentConfirmed를 지정할 수 없습니다.",
                    List.of("contentConfirmed"));
        }
        return new ValidatedManualResolve(resolution, null, null, evidenceNote);
    }

    private ManualResolvePreCheck preCheckManualResolve(
            UUID draftId,
            UUID handoffReceiptId,
            UUID tenantId,
            String buyerEmpNo,
            String key,
            String reqHash) {
        verifyDraftAccess(draftId, tenantId, buyerEmpNo);
        ManualResolveResponse replay = findManualResolveReplay(tenantId, key, reqHash);
        if (replay != null) {
            return new ManualResolvePreCheck(replay, null);
        }
        ManualResolveTarget target =
                loadManualResolveTarget(draftId, handoffReceiptId, tenantId, buyerEmpNo);
        if (!"UNKNOWN".equals(target.status())) {
            throw new ApiException(ErrorCode.ALREADY_COMPLETED, "이미 확정된 접수 건입니다.");
        }
        return new ManualResolvePreCheck(null, target);
    }

    private ManualResolveResponse commitManualResolve(
            UUID draftId,
            UUID handoffReceiptId,
            UUID tenantId,
            String buyerEmpNo,
            String key,
            String reqHash,
            String evidenceNote,
            ResolvedValues values) {
        support.serialize("erp-transfer-reconcile/" + draftId);
        support.lockLineOf(draftId, buyerEmpNo);
        jdbc.sql(
                        "SELECT 1 FROM venfit.draft WHERE draft_id = ? AND tenant_id = ? AND kind = 'ERP_TRANSFER' FOR UPDATE")
                .params(draftId, tenantId)
                .query(Integer.class)
                .optional()
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "전송 묶음을 찾을 수 없습니다."));

        ManualResolveResponse replay = findManualResolveReplay(tenantId, key, reqHash);
        if (replay != null) {
            return replay;
        }

        ManualResolveTarget target =
                loadManualResolveTarget(draftId, handoffReceiptId, tenantId, buyerEmpNo);
        OffsetDateTime resolvedAt = OffsetDateTime.now(ZoneOffset.UTC);
        int updated;
        if (values.confirmedReceived()) {
            updated =
                    jdbc.sql(
                                    """
                                    UPDATE venfit.handoff_receipt
                                    SET status = 'RECEIVED',
                                        receipt_no = ?,
                                        erp_revision = ?,
                                        matched = ?,
                                        last_checked_at = ?,
                                        updated_at = ?
                                    WHERE handoff_receipt_id = ? AND status = 'UNKNOWN'\
                                    """)
                            .params(
                                    values.receiptNo(),
                                    values.erpRevision(),
                                    values.matched(),
                                    resolvedAt,
                                    resolvedAt,
                                    handoffReceiptId)
                            .update();
        } else {
            updated =
                    jdbc.sql(
                                    """
                                    UPDATE venfit.handoff_receipt
                                    SET status = 'FAILED',
                                        reject_reason = 'MANUAL_CONFIRMED_NOT_RECEIVED',
                                        last_checked_at = ?,
                                        updated_at = ?
                                    WHERE handoff_receipt_id = ? AND status = 'UNKNOWN'\
                                    """)
                            .params(resolvedAt, resolvedAt, handoffReceiptId)
                            .update();
        }
        if (updated == 0) {
            throw new ApiException(ErrorCode.ALREADY_COMPLETED, "이미 확정된 접수 건입니다.");
        }

        LineInfo line = support.findLine(target.lineId(), null);
        rollupStatuses(draftId, target.draftVersionId(), target.executionId(), line, tenantId);

        String draftStatus =
                jdbc.sql("SELECT status FROM venfit.draft WHERE draft_id = ?")
                        .param(draftId)
                        .query(String.class)
                        .single();

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put(
                "action",
                values.confirmedReceived()
                        ? "MANUAL_RESOLVE_RECEIVED"
                        : "MANUAL_RESOLVE_NOT_RECEIVED");
        detail.put("actor", buyerEmpNo);
        detail.put("idempotency_key", key);
        detail.put("payload_hash", reqHash);
        if (values.receiptNo() != null) {
            detail.put("receipt_no", values.receiptNo());
        }
        if (values.erpRevision() != null) {
            detail.put("erp_revision", values.erpRevision());
        }
        if (values.enteredRevision() != null) {
            detail.put("entered_revision", values.enteredRevision());
        }
        if (values.matched() != null) {
            detail.put("matched", values.matched());
        }
        if (values.confirmedReceived()) {
            detail.put("content_confirmed", true);
        }
        detail.put("evidence_note", evidenceNote);
        detail.put("erp_lookup_status", values.erpLookupStatus());
        detail.put("draft_id", draftId.toString());
        detail.put("draft_status", draftStatus);
        detail.put("resolved_at", resolvedAt.toString());

        support.recordWork(
                line.purchaseRequestId(),
                line.lineId(),
                "STATUS_CHANGED",
                "USER",
                buyerEmpNo,
                "HANDOFF_RECEIPT",
                handoffReceiptId,
                "UNKNOWN",
                values.receiptStatus(),
                detail);

        return new ManualResolveResponse(
                draftId,
                handoffReceiptId,
                values.receiptStatus(),
                values.receiptNo(),
                values.erpRevision(),
                values.matched(),
                draftStatus,
                values.erpLookupStatus(),
                buyerEmpNo,
                resolvedAt);
    }

    private ManualResolveTarget loadManualResolveTarget(
            UUID draftId, UUID handoffReceiptId, UUID tenantId, String buyerEmpNo) {
        return jdbc.sql(
                        """
                        SELECT d.purchase_request_line_id, dv.draft_version_id, dv.content::text AS content,
                               r.rfq_vendor_id, r.execution_id, r.status
                        FROM venfit.draft d
                        JOIN venfit.draft_version dv ON dv.draft_id = d.draft_id AND dv.version_no = d.current_version_no
                        JOIN venfit.handoff_receipt r ON r.draft_version_id = dv.draft_version_id
                        JOIN venfit.purchase_request_line l ON l.purchase_request_line_id = d.purchase_request_line_id
                        JOIN venfit.purchase_request pr ON pr.purchase_request_id = l.purchase_request_id
                        WHERE d.draft_id = ? AND r.handoff_receipt_id = ?
                          AND d.tenant_id = ? AND d.kind = 'ERP_TRANSFER'
                          AND pr.buyer_emp_no = ?\
                        """)
                .params(draftId, handoffReceiptId, tenantId, buyerEmpNo)
                .query((rs, i) ->
                        new ManualResolveTarget(
                                rs.getObject("purchase_request_line_id", UUID.class),
                                rs.getObject("draft_version_id", UUID.class),
                                rs.getString("content"),
                                rs.getObject("rfq_vendor_id", UUID.class),
                                rs.getObject("execution_id", UUID.class),
                                rs.getString("status")))
                .optional()
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "접수 대상을 찾을 수 없습니다."));
    }

    private ManualResolveResponse findManualResolveReplay(
            UUID tenantId, String key, String reqHash) {
        ManualResolveWorkRow row =
                jdbc.sql(
                                """
                                SELECT target_id, actor, to_status, detail::text AS detail, created_at
                                FROM venfit.work_record
                                WHERE tenant_id = ?
                                  AND kind = 'STATUS_CHANGED'
                                  AND target_type = 'HANDOFF_RECEIPT'
                                  AND detail->>'idempotency_key' = ?
                                ORDER BY work_record_id DESC
                                LIMIT 1\
                                """)
                        .params(tenantId, key)
                        .query((rs, i) ->
                                new ManualResolveWorkRow(
                                        rs.getObject("target_id", UUID.class),
                                        rs.getString("actor"),
                                        rs.getString("to_status"),
                                        rs.getString("detail"),
                                        rs.getObject("created_at", OffsetDateTime.class)))
                        .optional()
                        .orElse(null);
        if (row == null) {
            return null;
        }
        Map<String, Object> detail = support.parseMap(row.detailJson());
        if (!Objects.equals(HandoffSupport.str(detail.get("payload_hash")), reqHash)) {
            throw new ApiException(ErrorCode.IDEMPOTENCY_CONFLICT, "같은 멱등 키로 다른 내용이 요청되었습니다.");
        }
        String draftIdStr = HandoffSupport.str(detail.get("draft_id"));
        String resolvedAtStr = HandoffSupport.str(detail.get("resolved_at"));
        Boolean matched = detail.get("matched") instanceof Boolean b ? b : null;
        return new ManualResolveResponse(
                draftIdStr == null ? null : UUID.fromString(draftIdStr),
                row.targetId(),
                row.toStatus(),
                HandoffSupport.str(detail.get("receipt_no")),
                HandoffSupport.parseInt(detail.get("erp_revision")),
                matched,
                HandoffSupport.str(detail.get("draft_status")),
                HandoffSupport.str(detail.get("erp_lookup_status")),
                row.actor(),
                resolvedAtStr == null ? row.createdAt() : OffsetDateTime.parse(resolvedAtStr));
    }

    /** 어댑터는 접수가 없는 건도 NOT_FOUND로 돌려준다. 응답에 그 건이 없거나 모르는 상태면 확인하지 못한 것이다. */
    private ErpLookupOutcome lookupSubmissionBestEffort(UUID handoffReceiptId) {
        try {
            var res = erp.submissions(access.erpToken(false), List.of(handoffReceiptId.toString()));
            List<ErpClient.Submission> results =
                    (res == null || res.data() == null || res.data().results() == null)
                            ? List.of()
                            : res.data().results();
            String normalizedKey = HandoffSupport.normalizeKey(handoffReceiptId.toString());
            for (ErpClient.Submission sub : results) {
                if (sub != null
                        && normalizedKey.equals(HandoffSupport.normalizeKey(sub.transferKey()))) {
                    boolean known =
                            List.of("RECEIVED", "REJECTED", "NOT_FOUND")
                                    .contains(String.valueOf(sub.status()));
                    return known
                            ? new ErpLookupOutcome(sub.status(), sub)
                            : new ErpLookupOutcome("UNAVAILABLE", null);
                }
            }
            return new ErpLookupOutcome("UNAVAILABLE", null);
        } catch (RuntimeException e) {
            if (HandoffSupport.refused(e)) {
                throw e;
            }
            log.warn(
                    "수동 해소 전 ERP 접수 조회에 실패했습니다. receiptId={} 원인={}",
                    handoffReceiptId,
                    e.getClass().getSimpleName());
            return new ErpLookupOutcome("UNAVAILABLE", null);
        }
    }

    private Map<String, Object> findApprovedQuote(String contentJson, UUID rfqVendorId) {
        String targetVendor = rfqVendorId.toString();
        for (Map<String, Object> q : parseQuoteMaps(contentJson)) {
            if (targetVendor.equals(HandoffSupport.str(q.get("rfqVendorId")))) {
                return q;
            }
        }
        return null;
    }

    private String manualResolveFingerprint(
            UUID draftId, UUID handoffReceiptId, ValidatedManualResolve validated) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("op", "MANUAL_RESOLVE");
        m.put("draftId", draftId.toString());
        m.put("handoffReceiptId", handoffReceiptId.toString());
        m.put("resolution", validated.resolution());
        if (validated.receiptNo() != null) {
            m.put("receiptNo", validated.receiptNo());
        }
        if (validated.revision() != null) {
            m.put("revision", validated.revision());
        }
        m.put("evidenceNote", validated.evidenceNote());
        return support.canonicalHash(m);
    }

    /** U-099: ERP 전송 승인을 철회한다. 이미 시작했거나 결과를 모르는 접수가 있으면 요청만 기록하고 409를 돌려준다. */
    public RevokeResponse revokeForBuyer(UUID draftId, String key, RevokeRequest req) {
        CurrentUser buyer = support.requireBuyer();
        if (req == null || req.reason() == null || req.reason().isBlank()) {
            throw new ApiException(ErrorCode.REASON_REQUIRED, "승인 철회 사유가 필요합니다.");
        }
        String reason = req.reason().trim();
        UUID tenantId = support.tenantId();

        // 진행 중 철회 요청 기록(approval.note, work_record)은 409를 던지기 전에 커밋되어야 한다.
        RevokeOutcome outcome =
                tx.execute(s -> executeRevoke(draftId, tenantId, buyer.empNo(), key, reason));
        if (outcome.inProgress()) {
            throw new ApiException(
                    ErrorCode.TRANSFER_IN_PROGRESS, "진행 중이거나 결과를 모르는 전송이 있어 철회 요청만 남겼습니다.");
        }
        return outcome.response();
    }

    private RevokeOutcome executeRevoke(
            UUID draftId, UUID tenantId, String buyerEmpNo, String key, String reason) {
        support.lockLineOf(draftId, buyerEmpNo);
        RevokeDraftRow draft =
                jdbc.sql(
                                """
                                SELECT d.draft_id, d.status, l.purchase_request_line_id, l.purchase_request_id
                                FROM venfit.draft d
                                JOIN venfit.purchase_request_line l ON l.purchase_request_line_id = d.purchase_request_line_id
                                JOIN venfit.purchase_request pr ON pr.purchase_request_id = l.purchase_request_id
                                WHERE d.draft_id = ? AND d.tenant_id = ? AND d.kind = 'ERP_TRANSFER' AND pr.buyer_emp_no = ?
                                FOR UPDATE OF d\
                                """)
                        .params(draftId, tenantId, buyerEmpNo)
                        .query((rs, i) ->
                                new RevokeDraftRow(
                                        rs.getObject("draft_id", UUID.class),
                                        rs.getString("status"),
                                        rs.getObject("purchase_request_line_id", UUID.class),
                                        rs.getObject("purchase_request_id", UUID.class)))
                        .optional()
                        .orElseThrow(
                                () -> new ApiException(ErrorCode.NOT_FOUND, "전송 묶음을 찾을 수 없습니다."));

        if ("DONE".equals(draft.status()) || "CLOSED".equals(draft.status())) {
            throw new ApiException(ErrorCode.ALREADY_COMPLETED, "이미 완료된 전송 묶음입니다.");
        }

        ApprovalRow latestApproved =
                jdbc.sql(
                                """
                                SELECT a.approval_id, a.draft_version_id, a.approved_payload_hash, a.request_key
                                FROM venfit.approval a
                                JOIN venfit.draft_version dv ON dv.draft_version_id = a.draft_version_id
                                WHERE dv.draft_id = ? AND a.tenant_id = ? AND a.decision = 'APPROVED'
                                ORDER BY dv.version_no DESC, a.decided_at DESC, a.created_at DESC, a.approval_id DESC
                                LIMIT 1\
                                """)
                        .params(draftId, tenantId)
                        .query((rs, i) ->
                                new ApprovalRow(
                                        rs.getObject("approval_id", UUID.class),
                                        rs.getObject("draft_version_id", UUID.class),
                                        rs.getString("approved_payload_hash"),
                                        rs.getString("request_key")))
                        .optional()
                        .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "철회할 승인이 없습니다."));

        // 이미 철회된 승인에 다시 부르면 처음 결과를 반환한다.
        UUID existingWithdrawn =
                jdbc.sql(
                                """
                                SELECT approval_id FROM venfit.approval
                                WHERE tenant_id = ? AND prev_approval_id = ? AND decision = 'WITHDRAWN'
                                ORDER BY decided_at ASC, approval_id ASC
                                LIMIT 1\
                                """)
                        .params(tenantId, latestApproved.approvalId())
                        .query(UUID.class)
                        .optional()
                        .orElse(null);
        if (existingWithdrawn != null) {
            return new RevokeOutcome(false, new RevokeResponse(existingWithdrawn, "WITHDRAWN"));
        }

        // 예전에는 접수로 푼 뒤 ERP가 거절한 것으로 밝혀져도 실행이 SUCCEEDED로 남았다. 그런 행이 있으므로 접수된 업체가 남았는지 보고 판단한다.
        String execStatus =
                jdbc.sql(
                                """
                                SELECT CASE WHEN (SELECT bool_and(r.status IN ('REJECTED', 'FAILED')) FROM venfit.handoff_receipt r WHERE r.execution_id = e.execution_id)
                                            THEN 'FAILED' ELSE e.status END
                                FROM venfit.execution e
                                WHERE e.tenant_id = ? AND e.approval_id = ?
                                ORDER BY e.started_at DESC, e.execution_id DESC
                                LIMIT 1\
                                """)
                        .params(tenantId, latestApproved.approvalId())
                        .query(String.class)
                        .optional()
                        .orElse(null);
        if ("SUCCEEDED".equals(execStatus)) {
            throw new ApiException(ErrorCode.ALREADY_COMPLETED, "이미 성공한 실행의 승인은 철회할 수 없습니다.");
        }

        Integer unresolved =
                jdbc.sql(
                                """
                                SELECT count(*)
                                FROM venfit.handoff_receipt r
                                JOIN venfit.draft_version dv ON dv.draft_version_id = r.draft_version_id
                                WHERE dv.draft_id = ?
                                  AND (r.status IN ('PENDING', 'UNKNOWN') OR (r.status = 'RECEIVED' AND r.matched IS NULL))\
                                """)
                        .param(draftId)
                        .query(Integer.class)
                        .single();

        boolean inProgress =
                "STARTED".equals(execStatus)
                        || "UNKNOWN".equals(execStatus)
                        || "EXECUTING".equals(draft.status())
                        || "PARTIAL".equals(draft.status())
                        || (unresolved != null && unresolved > 0);
        if (inProgress) {
            jdbc.sql(
                            "UPDATE venfit.approval SET note = ?, updated_at = now() WHERE approval_id = ?")
                    .params(reason, latestApproved.approvalId())
                    .update();
            support.recordWork(
                    draft.purchaseRequestId(),
                    draft.lineId(),
                    "STATUS_CHANGED",
                    "USER",
                    buyerEmpNo,
                    "APPROVAL",
                    latestApproved.approvalId(),
                    draft.status(),
                    draft.status(),
                    Map.of("revoke_requested", true));
            return new RevokeOutcome(true, null);
        }

        // 실행이 FAILED·REJECTED·NOT_PROCESSED이거나 없으면 새 WITHDRAWN 행을 넣고 원래 승인을 VOID로 바꾼다. 묶음 상태는 그대로
        // 둔다.
        String storedKey = key;
        Integer keyExists =
                jdbc.sql(
                                """
                                SELECT count(*) FROM venfit.approval
                                WHERE tenant_id = ? AND draft_version_id = ? AND request_key = ?\
                                """)
                        .params(tenantId, latestApproved.draftVersionId(), storedKey)
                        .query(Integer.class)
                        .single();
        if (keyExists != null && keyExists > 0) {
            storedKey = "revoke:" + key;
        }

        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        UUID withdrawnId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.approval (
                                    tenant_id, draft_version_id, decision, effect_status,
                                    approved_payload_hash, approver_emp_no, decided_at,
                                    prev_approval_id, request_key, note
                                ) VALUES (?, ?, 'WITHDRAWN', 'VOID', ?, ?, ?, ?, ?, ?)
                                RETURNING approval_id\
                                """)
                        .params(
                                tenantId,
                                latestApproved.draftVersionId(),
                                latestApproved.approvedPayloadHash(),
                                buyerEmpNo,
                                now,
                                latestApproved.approvalId(),
                                storedKey,
                                reason)
                        .query(UUID.class)
                        .single();

        jdbc.sql(
                        "UPDATE venfit.approval SET effect_status = 'VOID', updated_at = now() WHERE approval_id = ?")
                .param(latestApproved.approvalId())
                .update();

        support.recordWork(
                draft.purchaseRequestId(),
                draft.lineId(),
                "STATUS_CHANGED",
                "USER",
                buyerEmpNo,
                "APPROVAL",
                withdrawnId,
                "APPROVED",
                "WITHDRAWN",
                Map.of("prev_approval_id", latestApproved.approvalId().toString()));

        return new RevokeOutcome(false, new RevokeResponse(withdrawnId, "WITHDRAWN"));
    }

    private void verifyDraftAccess(UUID draftId, UUID tenantId, String buyerFilter) {
        Integer found =
                jdbc.sql(
                                """
                                SELECT 1
                                FROM venfit.draft d
                                JOIN venfit.purchase_request_line l ON l.purchase_request_line_id = d.purchase_request_line_id
                                JOIN venfit.purchase_request pr ON pr.purchase_request_id = l.purchase_request_id
                                WHERE d.draft_id = ? AND d.tenant_id = ? AND d.kind = 'ERP_TRANSFER'
                                  AND (?::text IS NULL OR pr.buyer_emp_no = ?)\
                                """)
                        .params(draftId, tenantId, buyerFilter, buyerFilter)
                        .query(Integer.class)
                        .optional()
                        .orElse(null);
        if (found == null) {
            throw new ApiException(ErrorCode.NOT_FOUND, "전송 묶음을 찾을 수 없습니다.");
        }
    }

    private TransferResultResponse loadTransferResult(
            UUID draftId, UUID tenantId, String buyerEmpNo) {
        TransferHeader header =
                jdbc.sql(
                                """
                                SELECT d.draft_id, d.status, d.completed_at, d.context::text AS context,
                                       dv.draft_version_id,
                                       (SELECT a.approver_emp_no FROM venfit.approval a
                                        WHERE a.draft_version_id = dv.draft_version_id AND a.decision = 'APPROVED'
                                        ORDER BY a.decided_at DESC LIMIT 1) AS approved_by,
                                       (SELECT a.decided_at FROM venfit.approval a
                                        WHERE a.draft_version_id = dv.draft_version_id AND a.decision = 'APPROVED'
                                        ORDER BY a.decided_at DESC LIMIT 1) AS approved_at,
                                       (SELECT MIN(e.started_at) FROM venfit.execution e
                                        JOIN venfit.draft_version dv2 ON dv2.draft_version_id = e.target_id
                                        WHERE e.target_type = 'DRAFT_VERSION' AND dv2.draft_id = d.draft_id
                                          AND e.action = 'ERP_QUOTE_TRANSFER') AS first_executed_at
                                FROM venfit.draft d
                                JOIN venfit.draft_version dv ON dv.draft_id = d.draft_id AND dv.version_no = d.current_version_no
                                JOIN venfit.purchase_request_line l ON l.purchase_request_line_id = d.purchase_request_line_id
                                JOIN venfit.purchase_request pr ON pr.purchase_request_id = l.purchase_request_id
                                WHERE d.draft_id = ? AND d.tenant_id = ? AND d.kind = 'ERP_TRANSFER' AND pr.buyer_emp_no = ?\
                                """)
                        .params(draftId, tenantId, buyerEmpNo)
                        .query((rs, i) ->
                                new TransferHeader(
                                        rs.getObject("draft_id", UUID.class),
                                        rs.getString("status"),
                                        rs.getObject("completed_at", OffsetDateTime.class),
                                        rs.getString("context"),
                                        rs.getObject("draft_version_id", UUID.class),
                                        rs.getString("approved_by"),
                                        rs.getObject("approved_at", OffsetDateTime.class),
                                        rs.getObject("first_executed_at", OffsetDateTime.class)))
                        .optional()
                        .orElseThrow(
                                () -> new ApiException(ErrorCode.NOT_FOUND, "전송 묶음을 찾을 수 없습니다."));

        List<ReceiptItem> receipts = loadLatestReceipts(draftId);

        List<ExcludedSummary> excluded =
                TransferDrafts.parseExcluded(support.parseMap(header.contextJson())).stream()
                        .map(e -> new ExcludedSummary(e.rfqVendorId(), e.vendorName(), e.reason()))
                        .toList();

        return new TransferResultResponse(
                header.draftId(),
                header.status(),
                header.approvedBy(),
                header.approvedAt(),
                header.firstExecutedAt(),
                header.completedAt(),
                receipts,
                excluded);
    }

    /** 묶음의 모든 버전을 통틀어 업체별 가장 최근 접수 행을 돌려준다. */
    private List<ReceiptItem> loadLatestReceipts(UUID draftId) {
        return jdbc.sql(
                        """
                        SELECT handoff_receipt_id, rfq_vendor_id, vendor_name, quote_id, status,
                               receipt_no, erp_revision, reject_reason, matched, last_checked_at
                        FROM (
                            SELECT DISTINCT ON (r.rfq_vendor_id)
                                   r.handoff_receipt_id, r.rfq_vendor_id,
                                   COALESCE(v.vendor_name, rv.vendor_id::text) AS vendor_name,
                                   r.quote_id, r.status, r.receipt_no, r.erp_revision,
                                   r.reject_reason, r.matched, r.last_checked_at,
                                   rv.selected_at
                            FROM venfit.handoff_receipt r
                            JOIN venfit.draft_version dv ON dv.draft_version_id = r.draft_version_id
                            JOIN venfit.rfq_vendor rv ON rv.rfq_vendor_id = r.rfq_vendor_id
                            LEFT JOIN common_mirror.vendor v ON v.vendor_id = rv.vendor_id
                            WHERE dv.draft_id = ?
                            ORDER BY r.rfq_vendor_id, dv.version_no DESC, r.created_at DESC, r.handoff_receipt_id DESC
                        ) latest
                        ORDER BY selected_at ASC, rfq_vendor_id ASC\
                        """)
                .param(draftId)
                .query((rs, i) ->
                        new ReceiptItem(
                                rs.getObject("handoff_receipt_id", UUID.class),
                                rs.getObject("rfq_vendor_id", UUID.class),
                                rs.getString("vendor_name"),
                                rs.getObject("quote_id", UUID.class),
                                rs.getString("status"),
                                rs.getString("receipt_no"),
                                rs.getObject("erp_revision", Integer.class),
                                rs.getString("reject_reason"),
                                rs.getObject("matched", Boolean.class),
                                rs.getObject("last_checked_at", OffsetDateTime.class)))
                .list();
    }

    private ErpClient.PrDetail fetchPrForApproval(String token, String erpPrNo) {
        try {
            var res = erp.pr(token, erpPrNo);
            if (res == null || res.data() == null) {
                throw new ApiException(ErrorCode.ERP_UNAVAILABLE, "ERP 구매요청 상태를 확인할 수 없습니다.");
            }
            return res.data();
        } catch (ApiException e) {
            if (e.code().status == 503
                    || e.code() == ErrorCode.ERP_FORBIDDEN
                    || e.code() == ErrorCode.AUTH_REQUIRED) {
                throw e;
            }
            throw new ApiException(ErrorCode.ERP_UNAVAILABLE, "ERP 구매요청 상태 조회에 실패했습니다.");
        } catch (RuntimeException e) {
            throw new ApiException(ErrorCode.ERP_UNAVAILABLE, "ERP 구매요청 상태 조회에 실패했습니다.");
        }
    }

    private PreCheckResult preCheck(
            UUID lineId,
            UUID tenantId,
            String buyerEmpNo,
            String key,
            String reqHash,
            SelectRequest req,
            boolean locked) {
        if (locked) {
            support.serialize("erp-transfer/" + key);
        }
        LineInfo line =
                locked
                        ? support.lockLine(lineId, buyerEmpNo)
                        : support.findLine(lineId, buyerEmpNo);

        // 1) 같은 멱등 키 검사
        SelectOutcome replay = findReplayByKey(tenantId, key, reqHash);
        if (replay != null) {
            return new PreCheckResult(replay, line, null, null, null, List.of());
        }

        // 2) 품목행 닫힘·보류 확인
        ErrorCode blocked = blockedBy(line);
        if (blocked != null) {
            throw new ApiException(
                    blocked,
                    blocked == ErrorCode.BUYER_HOLD ? "보류 중인 구매요청입니다." : "닫히거나 삭제된 품목행입니다.");
        }

        // 이미 선정 완료 여부 확인
        int confirmedCount =
                jdbc.sql(
                                """
                                SELECT count(*) FROM venfit.quote_comparison
                                WHERE purchase_request_line_id = ? AND tenant_id = ? AND status = 'CONFIRMED'\
                                """)
                        .params(lineId, tenantId)
                        .query(Integer.class)
                        .single();
        if (confirmedCount > 0) {
            throw new ApiException(ErrorCode.ALREADY_SELECTED, "이미 업체 선정이 완료된 품목행입니다.");
        }

        // 검토판 검증
        ReviewRow review =
                jdbc.sql(
                                """
                                SELECT qc.quote_comparison_id, qc.version_no, qc.status, qc.created_at,
                                       qc.ranking_basis::text AS ranking_basis, qc.fallback_ack_at,
                                       (SELECT lu.is_fallback_model FROM venfit.llm_usage lu WHERE lu.llm_usage_id = qc.llm_usage_id) AS llm_fallback
                                FROM venfit.quote_comparison qc
                                WHERE qc.quote_comparison_id = ? AND qc.purchase_request_line_id = ?
                                  AND qc.tenant_id = ? AND qc.kind = 'FINAL_REVIEW'\
                                """)
                        .params(req.quoteComparisonId(), lineId, tenantId)
                        .query((rs, i) ->
                                new ReviewRow(
                                        rs.getObject("quote_comparison_id", UUID.class),
                                        rs.getInt("version_no"),
                                        rs.getString("status"),
                                        rs.getObject("created_at", OffsetDateTime.class),
                                        rs.getString("ranking_basis"),
                                        rs.getObject("fallback_ack_at", OffsetDateTime.class),
                                        Boolean.TRUE.equals(
                                                rs.getObject("llm_fallback", Boolean.class))))
                        .optional()
                        .orElseThrow(
                                () -> new ApiException(ErrorCode.NOT_FOUND, "최종 검토판을 찾을 수 없습니다."));

        if ("CONFIRMED".equals(review.status())) {
            throw new ApiException(ErrorCode.ALREADY_SELECTED, "이미 확정된 검토판입니다.");
        }
        UUID latestReviewId =
                jdbc.sql(
                                """
                                SELECT quote_comparison_id FROM venfit.quote_comparison
                                WHERE purchase_request_line_id = ? AND tenant_id = ? AND kind = 'FINAL_REVIEW'
                                ORDER BY version_no DESC LIMIT 1\
                                """)
                        .params(lineId, tenantId)
                        .query(UUID.class)
                        .optional()
                        .orElse(null);
        if (!"READY".equals(review.status())
                || !review.quoteComparisonId().equals(latestReviewId)) {
            throw new ApiException(ErrorCode.REVIEW_VERSION_STALE, "최신 최종 검토판이 아닙니다.");
        }

        Map<String, Object> rb = support.parseMap(review.rankingBasisJson());
        boolean isFallback = review.llmFallback() || Boolean.TRUE.equals(rb.get("isFallbackModel"));
        if (isFallback && review.fallbackAckAt() == null) {
            throw new ApiException(ErrorCode.FALLBACK_ACK_REQUIRED, "대체 모델 결과 재확인이 필요합니다.");
        }

        // 선정 업체 자격 검증(INCLUDED + meets_required)
        SelectedVendorRow picked =
                jdbc.sql(
                                """
                                SELECT qcr.rfq_vendor_id, rv.vendor_id, qcr.quote_id, qcr.inclusion, qcr.meets_required
                                FROM venfit.quote_comparison_row qcr
                                JOIN venfit.rfq_vendor rv ON rv.rfq_vendor_id = qcr.rfq_vendor_id
                                WHERE qcr.quote_comparison_id = ? AND qcr.rfq_vendor_id = ?\
                                """)
                        .params(review.quoteComparisonId(), req.rfqVendorId())
                        .query((rs, i) ->
                                new SelectedVendorRow(
                                        rs.getObject("rfq_vendor_id", UUID.class),
                                        rs.getLong("vendor_id"),
                                        rs.getObject("quote_id", UUID.class),
                                        rs.getString("inclusion"),
                                        Boolean.TRUE.equals(
                                                rs.getObject("meets_required", Boolean.class))))
                        .optional()
                        .orElseThrow(() ->
                                new ApiException(ErrorCode.VENDOR_NOT_ELIGIBLE, "검토판에 없는 업체입니다."));
        if (!"INCLUDED".equals(picked.inclusion())
                || !picked.meetsRequired()
                || picked.quoteId() == null) {
            throw new ApiException(ErrorCode.VENDOR_NOT_ELIGIBLE, "선정 가능한 유효 견적 업체가 아닙니다.");
        }

        // 검토판 이후 견적판 변경 여부 확인
        verifyReviewQuotesFresh(lineId, tenantId, review);

        // 전송 묶음(draft) 및 판·해시 검증
        String draftSql =
                """
                SELECT d.draft_id, d.status, d.current_version_no, d.quote_comparison_id, d.context::text AS context,
                       dv.draft_version_id, dv.payload_hash, dv.content::text AS content
                FROM venfit.draft d
                JOIN venfit.draft_version dv ON dv.draft_id = d.draft_id AND dv.version_no = d.current_version_no
                WHERE d.draft_id = ? AND d.purchase_request_line_id = ? AND d.tenant_id = ? AND d.kind = 'ERP_TRANSFER'\
                """
                        + (locked ? " FOR UPDATE OF d" : "");
        DraftRow draft =
                jdbc.sql(draftSql)
                        .params(req.draftId(), lineId, tenantId)
                        .query((rs, i) ->
                                new DraftRow(
                                        rs.getObject("draft_id", UUID.class),
                                        rs.getString("status"),
                                        rs.getInt("current_version_no"),
                                        rs.getObject("quote_comparison_id", UUID.class),
                                        rs.getString("context"),
                                        rs.getObject("draft_version_id", UUID.class),
                                        rs.getString("payload_hash"),
                                        rs.getString("content")))
                        .optional()
                        .orElseThrow(
                                () -> new ApiException(ErrorCode.NOT_FOUND, "전송 묶음을 찾을 수 없습니다."));

        if ("HOLD".equals(draft.status())) {
            throw new ApiException(ErrorCode.BUYER_HOLD, "보류 중인 전송 묶음입니다.");
        }
        if ("CLOSED".equals(draft.status()) || "DONE".equals(draft.status())) {
            throw new ApiException(ErrorCode.ALREADY_SELECTED, "이미 완료된 전송 묶음입니다.");
        }
        if (!"APPROVAL_WAIT".equals(draft.status()) && !"WRITING".equals(draft.status())) {
            throw new ApiException(ErrorCode.TRANSFER_IN_PROGRESS, "이미 전송이 진행 중인 묶음입니다.");
        }
        if (draft.currentVersionNo() != req.versionNo()
                || !Objects.equals(draft.payloadHash(), req.approvedPayloadHash())) {
            throw new ApiException(ErrorCode.VERSION_MISMATCH, "전송 묶음 버전 또는 해시가 일치하지 않습니다.");
        }
        if (!Objects.equals(draft.quoteComparisonId(), req.quoteComparisonId())) {
            throw new ApiException(ErrorCode.REVIEW_VERSION_STALE, "전송 묶음의 기준 검토판이 일치하지 않습니다.");
        }

        // 전송 대상 견적이 여전히 최신 유효 판인지 확인(T-22 이후 새 견적판 도착 시 409)
        List<Map<String, Object>> targets = parseQuoteMaps(draft.contentJson());
        for (Map<String, Object> q : targets) {
            if (!isStillLatestValid(q, tenantId, lineId)) {
                throw new ApiException(ErrorCode.REVIEW_VERSION_STALE, "전송 대상 견적이 최신 유효 판이 아닙니다.");
            }
        }

        return new PreCheckResult(null, line, review, picked, draft, targets);
    }

    private void verifyReviewQuotesFresh(UUID lineId, UUID tenantId, ReviewRow review) {
        Map<UUID, UUID> reviewQuotes = new LinkedHashMap<>();
        List<UUID> quoteIds = new ArrayList<>();
        jdbc.sql(
                        "SELECT rfq_vendor_id, quote_id FROM venfit.quote_comparison_row WHERE quote_comparison_id = ?")
                .param(review.quoteComparisonId())
                .query((rs, i) -> {
                    UUID rvId = rs.getObject("rfq_vendor_id", UUID.class);
                    UUID qId = rs.getObject("quote_id", UUID.class);
                    reviewQuotes.put(rvId, qId);
                    if (qId != null) {
                        quoteIds.add(qId);
                    }
                    return 0;
                })
                .list();

        if (!reviewQuotes.equals(comparisons.activeQuoteByVendor(lineId))) {
            throw new ApiException(ErrorCode.REVIEW_VERSION_STALE, "검토판 생성 이후 견적이 변경되었습니다.");
        }
        if (!quoteIds.isEmpty()) {
            // 비교표와 같은 규칙: 같은 시각이면 바뀐 것으로 본다.
            int changed =
                    jdbc.sql(
                                    "SELECT count(*) FROM venfit.quote WHERE quote_id = ANY(?) AND updated_at >= ?")
                            .params(quoteIds.toArray(UUID[]::new), review.createdAt())
                            .query(Integer.class)
                            .single();
            if (changed > 0) {
                throw new ApiException(ErrorCode.REVIEW_VERSION_STALE, "검토판 생성 이후 견적 내용이 갱신되었습니다.");
            }
        }
    }

    static ErrorCode blockedBy(LineInfo line) {
        if (line.lineClosed()
                || line.prDeleted()
                || "DELETED".equals(line.prStatus())
                || "CANCELLED".equals(line.prStatus())) {
            return ErrorCode.LINE_CLOSED;
        }
        return line.held() ? ErrorCode.BUYER_HOLD : null;
    }

    private ReapproveCheckResult preCheckReapprove(
            UUID draftId,
            UUID tenantId,
            String buyerEmpNo,
            String key,
            String reqHash,
            ReapproveRequest req,
            boolean locked) {
        if (locked) {
            support.serialize("erp-transfer/" + key);
        }
        UUID lineId =
                jdbc.sql(
                                """
                                SELECT d.purchase_request_line_id
                                FROM venfit.draft d
                                JOIN venfit.purchase_request_line l ON l.purchase_request_line_id = d.purchase_request_line_id
                                JOIN venfit.purchase_request pr ON pr.purchase_request_id = l.purchase_request_id
                                WHERE d.draft_id = ? AND d.tenant_id = ? AND d.kind = 'ERP_TRANSFER' AND pr.buyer_emp_no = ?\
                                """)
                        .params(draftId, tenantId, buyerEmpNo)
                        .query(UUID.class)
                        .optional()
                        .orElseThrow(
                                () -> new ApiException(ErrorCode.NOT_FOUND, "전송 묶음을 찾을 수 없습니다."));

        LineInfo line =
                locked
                        ? support.lockLine(lineId, buyerEmpNo)
                        : support.findLine(lineId, buyerEmpNo);

        // 1) 같은 멱등 키 검사
        SelectOutcome replay = findReplayByKey(tenantId, key, reqHash);
        if (replay != null) {
            return new ReapproveCheckResult(replay, line, null, List.of());
        }

        // 2) 품목행 닫힘·보류 확인
        ErrorCode blocked = blockedBy(line);
        if (blocked != null) {
            throw new ApiException(
                    blocked,
                    blocked == ErrorCode.BUYER_HOLD ? "보류 중인 구매요청입니다." : "닫히거나 삭제된 품목행입니다.");
        }

        // 3) 확정된 검토판 확인
        int confirmedCount =
                jdbc.sql(
                                """
                                SELECT count(*) FROM venfit.quote_comparison
                                WHERE purchase_request_line_id = ? AND tenant_id = ? AND status = 'CONFIRMED'\
                                """)
                        .params(lineId, tenantId)
                        .query(Integer.class)
                        .single();
        if (confirmedCount == 0) {
            throw new ApiException(ErrorCode.NOT_SELECTED, "업체 선정이 완료되지 않았습니다.");
        }

        // 4) 전송 묶음 상태·판·해시 확인
        String draftSql =
                """
                SELECT d.draft_id, d.status, d.current_version_no, d.quote_comparison_id, d.context::text AS context,
                       dv.draft_version_id, dv.payload_hash, dv.content::text AS content
                FROM venfit.draft d
                JOIN venfit.draft_version dv ON dv.draft_id = d.draft_id AND dv.version_no = d.current_version_no
                WHERE d.draft_id = ? AND d.purchase_request_line_id = ? AND d.tenant_id = ? AND d.kind = 'ERP_TRANSFER'\
                """
                        + (locked ? " FOR UPDATE OF d" : "");
        DraftRow draft =
                jdbc.sql(draftSql)
                        .params(draftId, lineId, tenantId)
                        .query((rs, i) ->
                                new DraftRow(
                                        rs.getObject("draft_id", UUID.class),
                                        rs.getString("status"),
                                        rs.getInt("current_version_no"),
                                        rs.getObject("quote_comparison_id", UUID.class),
                                        rs.getString("context"),
                                        rs.getObject("draft_version_id", UUID.class),
                                        rs.getString("payload_hash"),
                                        rs.getString("content")))
                        .optional()
                        .orElseThrow(
                                () -> new ApiException(ErrorCode.NOT_FOUND, "전송 묶음을 찾을 수 없습니다."));

        if ("HOLD".equals(draft.status())) {
            throw new ApiException(ErrorCode.BUYER_HOLD, "보류 중인 전송 묶음입니다.");
        }
        if ("DONE".equals(draft.status()) || "CLOSED".equals(draft.status())) {
            throw new ApiException(ErrorCode.ALREADY_COMPLETED, "이미 완료된 전송 묶음입니다.");
        }
        if (!"APPROVAL_WAIT".equals(draft.status())) {
            throw new ApiException(ErrorCode.TRANSFER_IN_PROGRESS, "이미 전송이 진행 중인 묶음입니다.");
        }
        if (draft.currentVersionNo() != req.versionNo()
                || !Objects.equals(draft.payloadHash(), req.approvedPayloadHash())) {
            throw new ApiException(ErrorCode.VERSION_MISMATCH, "전송 묶음 버전 또는 해시가 일치하지 않습니다.");
        }

        // 5) 전송 대상 존재·최신 유효 견적·미확인/중복 접수 여부 확인
        List<Map<String, Object>> targets = parseQuoteMaps(draft.contentJson());
        if (targets.isEmpty()) {
            throw new ApiException(ErrorCode.NO_TARGET_SELECTED, "전송할 견적 대상이 없습니다.");
        }
        for (Map<String, Object> q : targets) {
            UUID rvId = UUID.fromString(q.get("rfqVendorId").toString());
            UUID qId = UUID.fromString(q.get("quoteId").toString());
            if (!isStillLatestValid(q, tenantId, lineId)) {
                throw new ApiException(
                        ErrorCode.VERSION_MISMATCH, "전송 대상 견적이 최신 유효 판이 아니거나 유지하기로 정한 견적입니다.");
            }
            if (hasUnresolvedReceipt(lineId, tenantId, rvId, null)) {
                throw new ApiException(ErrorCode.TRANSFER_IN_PROGRESS, "결과를 확인하지 못한 이전 접수가 있습니다.");
            }
            if (hasAlreadyReceivedSameQuote(lineId, tenantId, rvId, qId, null)) {
                throw new ApiException(
                        ErrorCode.ALREADY_COMPLETED,
                        "이미 같은 견적이 ERP에 접수되었습니다. 그 업체를 전송 대상에서 빼 주세요.");
            }
            LatestReceived latestRec = latestReceivedReceipt(lineId, tenantId, rvId, null);
            if (!matchesPrevious(latestRec, parsePrevious(q.get("previous")))) {
                throw new ApiException(
                        ErrorCode.REVIEW_VERSION_STALE,
                        "이전 ERP 접수 정보(previous)가 최신 접수와 일치하지 않습니다.");
            }
        }

        return new ReapproveCheckResult(null, line, draft, targets);
    }

    private CommitResult commitReapproval(
            UUID draftId,
            UUID tenantId,
            String buyerEmpNo,
            String key,
            String reqHash,
            ReapproveRequest req) {
        ReapproveCheckResult checked =
                preCheckReapprove(draftId, tenantId, buyerEmpNo, key, reqHash, req, true);
        if (checked.replay() != null) {
            return CommitResult.replayOf(checked.replay());
        }
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        return saveApprovalExecutionAndReceipts(
                tenantId,
                buyerEmpNo,
                key,
                reqHash,
                checked.draft(),
                checked.targets(),
                checked.line(),
                now,
                null);
    }

    private boolean hasUnresolvedReceipt(
            UUID lineId, UUID tenantId, UUID rfqVendorId, UUID excludeReceiptId) {
        Integer cnt =
                jdbc.sql(
                                """
                                SELECT count(*)
                                FROM venfit.handoff_receipt r
                                JOIN venfit.draft_version dv ON dv.draft_version_id = r.draft_version_id
                                JOIN venfit.draft d ON d.draft_id = dv.draft_id
                                WHERE d.purchase_request_line_id = ? AND d.tenant_id = ? AND d.kind = 'ERP_TRANSFER'
                                  AND r.rfq_vendor_id = ?
                                  AND (?::uuid IS NULL OR r.handoff_receipt_id <> ?)
                                  AND (r.status IN ('PENDING', 'UNKNOWN') OR (r.status = 'RECEIVED' AND r.matched IS NULL))\
                                """)
                        .params(lineId, tenantId, rfqVendorId, excludeReceiptId, excludeReceiptId)
                        .query(Integer.class)
                        .single();
        return cnt != null && cnt > 0;
    }

    private boolean hasAlreadyReceivedSameQuote(
            UUID lineId, UUID tenantId, UUID rfqVendorId, UUID quoteId, UUID excludeReceiptId) {
        Integer cnt =
                jdbc.sql(
                                """
                                SELECT count(*)
                                FROM venfit.handoff_receipt r
                                JOIN venfit.draft_version dv ON dv.draft_version_id = r.draft_version_id
                                JOIN venfit.draft d ON d.draft_id = dv.draft_id
                                WHERE d.purchase_request_line_id = ? AND d.tenant_id = ? AND d.kind = 'ERP_TRANSFER'
                                  AND r.rfq_vendor_id = ? AND r.quote_id = ?
                                  AND (?::uuid IS NULL OR r.handoff_receipt_id <> ?)
                                  AND r.status = 'RECEIVED' AND r.matched = true\
                                """)
                        .params(
                                lineId,
                                tenantId,
                                rfqVendorId,
                                quoteId,
                                excludeReceiptId,
                                excludeReceiptId)
                        .query(Integer.class)
                        .single();
        return cnt != null && cnt > 0;
    }

    /** 이 품목행의 모든 전송 묶음에서 해당 업체의 가장 최근 RECEIVED 접수를 찾는다. */
    private LatestReceived latestReceivedReceipt(
            UUID lineId, UUID tenantId, UUID rfqVendorId, UUID excludeReceiptId) {
        return jdbc.sql(
                        """
                        SELECT r.handoff_receipt_id, r.receipt_no, r.erp_revision
                        FROM venfit.handoff_receipt r
                        JOIN venfit.draft_version dv ON dv.draft_version_id = r.draft_version_id
                        JOIN venfit.draft d ON d.draft_id = dv.draft_id
                        WHERE d.purchase_request_line_id = ? AND d.tenant_id = ? AND d.kind = 'ERP_TRANSFER'
                          AND r.rfq_vendor_id = ?
                          AND (?::uuid IS NULL OR r.handoff_receipt_id <> ?)
                          AND r.status = 'RECEIVED'
                        ORDER BY d.created_at DESC, dv.version_no DESC, r.created_at DESC, r.handoff_receipt_id DESC
                        LIMIT 1\
                        """)
                .params(lineId, tenantId, rfqVendorId, excludeReceiptId, excludeReceiptId)
                .query((rs, i) ->
                        new LatestReceived(
                                rs.getObject("handoff_receipt_id", UUID.class),
                                rs.getString("receipt_no"),
                                rs.getObject("erp_revision", Integer.class)))
                .optional()
                .orElse(null);
    }

    private static boolean matchesPrevious(LatestReceived rec, ErpClient.Previous prev) {
        if (rec == null) {
            return true;
        }
        return prev != null
                && Objects.equals(rec.receiptId().toString(), prev.transferKey())
                && Objects.equals(rec.receiptNo(), prev.receiptNo())
                && Objects.equals(rec.erpRevision(), prev.revision());
    }

    private record ApprovedDraft(UUID draftId, UUID lineId, boolean edited, String content) {}

    /** 승인한 뒤 전송하지 못했고 판이나 견적이 달라져 다시 승인해야 하는 전송 묶음. 유효기간이 지난 것만으로는 달라졌다고 보지 않는다. */
    public List<UUID> changedSinceApproval(List<UUID> lineIds) {
        UUID tenantId = support.tenantId();
        return jdbc
                .sql(
                        """
                        SELECT d.draft_id, d.purchase_request_line_id AS line_id, a.version_no <> d.current_version_no AS edited, a.content::text AS content
                        FROM venfit.draft d CROSS JOIN LATERAL (
                            SELECT v.version_no, v.content FROM venfit.approval p JOIN venfit.draft_version v USING (draft_version_id)
                            WHERE v.draft_id = d.draft_id AND p.decision = 'APPROVED' AND p.effect_status <> 'VOID'
                            ORDER BY p.decided_at DESC LIMIT 1) a
                        WHERE d.tenant_id = :tenant AND d.kind = 'ERP_TRANSFER' AND d.purchase_request_line_id IN (:lines)
                          AND d.status IN ('APPROVAL_WAIT', 'CORRECTION_WAIT', 'PARTIAL')
                        ORDER BY d.created_at, d.draft_id\
                        """)
                .param("tenant", tenantId)
                .param("lines", lineIds)
                .query(ApprovedDraft.class)
                .list()
                .stream()
                .filter(draft ->
                        draft.edited()
                                || parseQuoteMaps(draft.content()).stream()
                                        .anyMatch(quote ->
                                                !isStillLatestValid(
                                                        quote, tenantId, draft.lineId())))
                .map(ApprovedDraft::draftId)
                .toList();
    }

    /** 보낼 견적이 아직 최신 유효 견적이고 값도 그대로이며 유지(U-066)하기로 하지 않았는지. 선정한 뒤에도 정정할 견적의 값은 바뀔 수 있다. */
    private boolean isStillLatestValid(Map<String, Object> quote, UUID tenantId, UUID lineId) {
        UUID quoteId = UUID.fromString(quote.get("quoteId").toString());
        return PostHandoffQuotes.keptReason(jdbc, tenantId, lineId, quoteId) == null
                && jdbc.sql(
                                """
                                SELECT q.final_amount, q.unit_price, q.delivery_date, q.lead_time_days, q.vendor_quote_no, q.valid_until
                                FROM venfit.rfq_vendor rv
                                JOIN venfit.quote q ON q.quote_id = rv.latest_quote_id
                                WHERE rv.rfq_vendor_id = ? AND rv.tenant_id = ?
                                  AND rv.latest_quote_id = ?
                                  AND q.status = 'VALID' AND q.is_latest = true AND\s\
                                """
                                        + QuoteComparisons.LATEST_SETTLED)
                        .params(
                                UUID.fromString(quote.get("rfqVendorId").toString()),
                                tenantId,
                                quoteId)
                        .query(TransferDrafts.QuoteValues.class)
                        .optional()
                        .filter(now -> now.sameAs(quote))
                        .isPresent();
    }

    private CommitResult commitSelectionAndApproval(
            UUID lineId,
            UUID tenantId,
            String buyerEmpNo,
            String key,
            String reqHash,
            SelectRequest req) {
        PreCheckResult checked = preCheck(lineId, tenantId, buyerEmpNo, key, reqHash, req, true);
        if (checked.replay() != null) {
            return CommitResult.replayOf(checked.replay());
        }

        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        ReviewRow review = checked.review();
        SelectedVendorRow picked = checked.picked();
        DraftRow draft = checked.draft();
        LineInfo line = checked.line();

        // 1) 검토판 확정(CONFIRMED) + 선정 업체 저장
        jdbc.sql(
                        """
                        UPDATE venfit.quote_comparison
                        SET status = 'CONFIRMED',
                            selected_rfq_vendor_id = ?,
                            selected_quote_id = ?,
                            selection_reason = ?,
                            selected_by = ?,
                            selected_at = ?,
                            updated_at = now()
                        WHERE quote_comparison_id = ?\
                        """)
                .params(
                        picked.rfqVendorId(),
                        picked.quoteId(),
                        req.selectionReason().trim(),
                        buyerEmpNo,
                        now,
                        review.quoteComparisonId())
                .update();

        // 업무 기록: VENDOR_SELECTED (금액·선정 사유 미포함)
        Map<String, Object> selectedDetail = new LinkedHashMap<>();
        selectedDetail.put("rfq_vendor_id", picked.rfqVendorId().toString());
        selectedDetail.put("vendor_id", picked.vendorId());
        selectedDetail.put("quote_id", picked.quoteId().toString());
        selectedDetail.put("version_no", review.versionNo());
        support.recordWork(
                line.purchaseRequestId(),
                line.lineId(),
                "VENDOR_SELECTED",
                "USER",
                buyerEmpNo,
                "QUOTE_COMPARISON",
                review.quoteComparisonId(),
                "READY",
                "CONFIRMED",
                selectedDetail);

        // 5단계: 전송 대상이 하나도 없으면 선정만 저장하고 묶음을 CLOSED로 끝낸다(실행 이력·어댑터 호출 없음).
        if (checked.targets().isEmpty()) {
            Map<String, Object> updatedContext = support.parseMap(draft.contextJson());
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("requestKey", key);
            entry.put("requestHash", reqHash);
            entry.put("selectedAt", now.toString());
            entry.put("closedOnly", true);
            recordApprovalMeta(updatedContext, key, entry);
            jdbc.sql(
                            "UPDATE venfit.draft SET status = 'CLOSED', context = ?::jsonb, updated_at = now() WHERE draft_id = ?")
                    .params(support.toJson(updatedContext), draft.draftId())
                    .update();
            return new CommitResult(
                    null,
                    true,
                    null,
                    draft.draftId(),
                    draft.draftVersionId(),
                    req.approvedPayloadHash(),
                    now,
                    null,
                    List.of(),
                    line);
        }

        return saveApprovalExecutionAndReceipts(
                tenantId, buyerEmpNo, key, reqHash, draft, checked.targets(), line, now, now);
    }

    /** U-096·U-131 공통: 승인, 업무기록(APPROVED), 실행, 업체별 접수행(PENDING), 묶음 상태(EXECUTING)를 한 트랜잭션에 저장한다. */
    private CommitResult saveApprovalExecutionAndReceipts(
            UUID tenantId,
            String buyerEmpNo,
            String key,
            String reqHash,
            DraftRow draft,
            List<Map<String, Object>> targets,
            LineInfo line,
            OffsetDateTime now,
            OffsetDateTime selectedAt) {
        UUID approvalId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.approval (
                                    tenant_id, draft_version_id, decision, effect_status,
                                    approved_payload_hash, approver_emp_no, decided_at, request_key
                                ) VALUES (?, ?, 'APPROVED', 'CONSUMED', ?, ?, ?, ?)
                                RETURNING approval_id\
                                """)
                        .params(
                                tenantId,
                                draft.draftVersionId(),
                                draft.payloadHash(),
                                buyerEmpNo,
                                now,
                                key)
                        .query(UUID.class)
                        .single();

        Map<String, Object> approvedDetail = new LinkedHashMap<>();
        approvedDetail.put("draft_version_id", draft.draftVersionId().toString());
        approvedDetail.put("decided_at", now.toString());
        approvedDetail.put("approver_emp_no", buyerEmpNo);
        support.recordWork(
                line.purchaseRequestId(),
                line.lineId(),
                "APPROVED",
                "USER",
                buyerEmpNo,
                "APPROVAL",
                approvalId,
                null,
                "APPROVED",
                approvedDetail);

        Executions.ExecutionResult exec =
                executions.start(
                        new Executions.ExecutionCommand(
                                Executions.ExecutionAction.ERP_QUOTE_TRANSFER,
                                Executions.ExecutionTargetType.DRAFT_VERSION,
                                draft.draftVersionId(),
                                key,
                                draft.payloadHash(),
                                approvalId,
                                buyerEmpNo));

        List<ReceiptSlot> slots = new ArrayList<>();
        for (Map<String, Object> target : targets) {
            UUID rvId = UUID.fromString(target.get("rfqVendorId").toString());
            UUID qId = UUID.fromString(target.get("quoteId").toString());
            UUID receiptId =
                    jdbc.sql(
                                    """
                                    INSERT INTO venfit.handoff_receipt (
                                        tenant_id, draft_version_id, rfq_vendor_id, quote_id, execution_id, status
                                    ) VALUES (?, ?, ?, ?, ?, 'PENDING')
                                    RETURNING handoff_receipt_id\
                                    """)
                            .params(tenantId, draft.draftVersionId(), rvId, qId, exec.executionId())
                            .query(UUID.class)
                            .single();
            slots.add(new ReceiptSlot(receiptId, rvId, qId));
        }

        Map<String, Object> updatedContext = support.parseMap(draft.contextJson());
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("requestKey", key);
        entry.put("requestHash", reqHash);
        if (selectedAt != null) {
            entry.put("selectedAt", selectedAt.toString());
        }
        entry.put("closedOnly", false);
        entry.put("approvalId", approvalId.toString());
        entry.put("executionId", exec.executionId().toString());
        recordApprovalMeta(updatedContext, key, entry);

        jdbc.sql(
                        "UPDATE venfit.draft SET status = 'EXECUTING', context = ?::jsonb, updated_at = now() WHERE draft_id = ?")
                .params(support.toJson(updatedContext), draft.draftId())
                .update();

        return new CommitResult(
                null,
                false,
                approvalId,
                draft.draftId(),
                draft.draftVersionId(),
                draft.payloadHash(),
                selectedAt,
                exec.executionId(),
                slots,
                line);
    }

    @SuppressWarnings("unchecked")
    private static void recordApprovalMeta(
            Map<String, Object> context, String key, Map<String, Object> entry) {
        context.put("lastApproval", entry);
        Map<String, Object> approvals = new LinkedHashMap<>();
        if (context.get("approvals") instanceof Map<?, ?> existing) {
            for (Map.Entry<?, ?> e : existing.entrySet()) {
                if (e.getKey() != null) {
                    approvals.put(e.getKey().toString(), e.getValue());
                }
            }
        }
        approvals.put(key, entry);
        context.put("approvals", approvals);
    }

    /** 6단계: 커밋 후 저장된 content 해시 재계산 및 최신 유효 견적 재확인(readOnly 미사용). */
    private DispatchCheck verifyBeforeDispatch(CommitResult committed, UUID tenantId) {
        String dbContent =
                jdbc.sql(
                                "SELECT content::text FROM venfit.draft_version WHERE draft_version_id = ?")
                        .param(committed.draftVersionId())
                        .query(String.class)
                        .single();
        String recomputedHash = support.canonicalHashFromJson(dbContent);
        if (!recomputedHash.equals(committed.approvedPayloadHash())) {
            return DispatchCheck.fail("PAYLOAD_HASH_MISMATCH");
        }

        ErrorCode blocked = blockedBy(support.findLine(committed.line().lineId(), null));
        if (blocked != null) {
            return DispatchCheck.fail(blocked.name());
        }

        Map<String, Object> content = support.parseMap(dbContent);
        String prNo = HandoffSupport.str(content.get("prNo"));
        Map<UUID, Map<String, Object>> byVendor = new LinkedHashMap<>();
        for (Map<String, Object> q : parseQuoteMaps(dbContent)) {
            byVendor.put(UUID.fromString(q.get("rfqVendorId").toString()), q);
        }

        List<ErpClient.QuoteLine> quoteLines = new ArrayList<>();
        for (ReceiptSlot slot : committed.slots()) {
            Map<String, Object> q = byVendor.get(slot.rfqVendorId());
            if (q == null || !isStillLatestValid(q, tenantId, committed.line().lineId())) {
                return DispatchCheck.fail("QUOTE_VERSION_CHANGED");
            }
            if (hasUnresolvedReceipt(
                    committed.line().lineId(), tenantId, slot.rfqVendorId(), slot.receiptId())) {
                return DispatchCheck.fail("UNRESOLVED_RECEIPT_EXISTS");
            }
            if (hasAlreadyReceivedSameQuote(
                    committed.line().lineId(),
                    tenantId,
                    slot.rfqVendorId(),
                    slot.quoteId(),
                    slot.receiptId())) {
                return DispatchCheck.fail("ALREADY_RECEIVED_SAME_QUOTE");
            }
            ErpClient.Previous previous = parsePrevious(q.get("previous"));
            LatestReceived latestRec =
                    latestReceivedReceipt(
                            committed.line().lineId(),
                            tenantId,
                            slot.rfqVendorId(),
                            slot.receiptId());
            if (!matchesPrevious(latestRec, previous)) {
                return DispatchCheck.fail("REVIEW_VERSION_STALE");
            }
            quoteLines.add(
                    new ErpClient.QuoteLine(
                            slot.receiptId().toString(),
                            HandoffSupport.str(q.get("lineNo")),
                            HandoffSupport.str(q.get("supplierCode")),
                            HandoffSupport.str(q.get("rfqNo")),
                            HandoffSupport.parseDate(q.get("quotedOn")),
                            HandoffSupport.str(q.get("qty")),
                            HandoffSupport.str(q.get("uom")),
                            HandoffSupport.str(q.get("finalAmount")),
                            HandoffSupport.parseDate(q.get("deliveryDate")),
                            HandoffSupport.parseInt(q.get("leadTimeDays")),
                            HandoffSupport.str(q.get("unitPrice")),
                            HandoffSupport.str(q.get("vendorQuoteNo")),
                            HandoffSupport.parseDate(q.get("validUntil")),
                            previous));
        }
        return new DispatchCheck(true, null, prNo, quoteLines);
    }

    private static ErpClient.Previous parsePrevious(Object raw) {
        if (!(raw instanceof Map<?, ?> m)) {
            return null;
        }
        String transferKey = HandoffSupport.str(m.get("transferKey"));
        String receiptNo = HandoffSupport.str(m.get("receiptNo"));
        Integer revision = HandoffSupport.parseInt(m.get("revision"));
        if (transferKey == null && receiptNo == null && revision == null) {
            return null;
        }
        return new ErpClient.Previous(transferKey, receiptNo, revision);
    }

    private void markPreDispatchRejected(CommitResult committed, UUID tenantId, String reason) {
        jdbc.sql(
                        """
                        UPDATE venfit.handoff_receipt
                        SET status = 'REJECTED', reject_reason = ?, last_checked_at = now(), updated_at = now()
                        WHERE execution_id = ? AND status = 'PENDING'\
                        """)
                .params(reason, committed.executionId())
                .update();
        executions.finish(
                committed.executionId(),
                Executions.ExecutionStatus.REJECTED,
                null,
                Map.of("reason", reason));
        jdbc.sql(
                        "UPDATE venfit.draft SET status = 'CORRECTION_WAIT', updated_at = now() WHERE draft_id = ?")
                .param(committed.draftId())
                .update();
        // 재집계(rollupStatuses)와 같은 접수로 알려야 뒤늦은 이전 판 대사가 같은 결과를 다시 알리지 않는다.
        String context =
                jdbc.sql("SELECT context::text FROM venfit.draft WHERE draft_id = ?")
                        .param(committed.draftId())
                        .query(String.class)
                        .single();
        notifyTransferResult(
                committed.draftId(),
                tenantId,
                TransferDrafts.receiptsToSettle(
                                jdbc, committed.draftId(), support.parseMap(context))
                        .stream()
                        .map(TransferDrafts.ReceiptState::receiptId)
                        .toArray(UUID[]::new));
    }

    // 이전 접수 건을 대사할 때도 실제로 전송을 시도한 최신 버전으로 묶음 결과를 식별한다. 같은 버전에서 정정할 업체가 바뀌면 새 결과다.
    private void notifyTransferResult(UUID draftId, UUID tenantId, UUID[] receiptIds) {
        jdbc.sql(
                        """
                        INSERT INTO venfit.notification (tenant_id, recipient_emp_no, kind, purchase_request_id, target_ref, message, status, event_id)
                        SELECT p.tenant_id, p.buyer_emp_no, 'HUMAN_REVIEW', p.purchase_request_id,
                               jsonb_build_object('purchaseRequestLineIds', lines.ids, 'draftId', d.draft_id),
                               'ERP 전송 결과를 확인해 주세요.', 'PENDING', e.event_id
                        FROM venfit.draft d
                        JOIN venfit.purchase_request_line l ON l.purchase_request_line_id = d.purchase_request_line_id
                        JOIN venfit.purchase_request p ON p.purchase_request_id = l.purchase_request_id
                        CROSS JOIN LATERAL (
                            SELECT 'E-10/' || d.draft_id || '/' || d.status || '/' || dv.draft_version_id || '/' || (
                                       SELECT COALESCE(md5(string_agg(h.handoff_receipt_id || h.status, ',' ORDER BY h.handoff_receipt_id)), '0')
                                       FROM venfit.handoff_receipt h
                                       WHERE h.handoff_receipt_id = ANY(?) AND (h.status IN ('REJECTED', 'FAILED') OR h.matched = false)
                                   ) AS event_id
                            FROM venfit.draft_version dv
                            WHERE dv.draft_id = d.draft_id
                              AND EXISTS (SELECT 1 FROM venfit.handoff_receipt h WHERE h.draft_version_id = dv.draft_version_id)
                            ORDER BY dv.version_no DESC LIMIT 1
                        ) e
                        CROSS JOIN LATERAL (
                            SELECT jsonb_agg(DISTINCT r.purchase_request_line_id ORDER BY r.purchase_request_line_id) AS ids
                            FROM venfit.handoff_receipt h
                            JOIN venfit.rfq_vendor v ON v.rfq_vendor_id = h.rfq_vendor_id
                            JOIN venfit.rfq r ON r.rfq_id = v.rfq_id
                            WHERE h.handoff_receipt_id = ANY(?) AND h.tenant_id = d.tenant_id
                        ) lines
                        WHERE d.draft_id = ? AND d.tenant_id = ? AND p.tenant_id = d.tenant_id
                          AND p.buyer_emp_no IS NOT NULL AND p.deleted_at IS NULL AND p.status <> 'DELETED'
                          AND NOT EXISTS (SELECT 1 FROM venfit.notification n WHERE n.tenant_id = p.tenant_id AND n.event_id = e.event_id)
                        ON CONFLICT DO NOTHING\
                        """)
                .params(receiptIds, receiptIds, draftId, tenantId)
                .update();
    }

    private SendOutcome callA07(
            String erpWriteToken,
            String key,
            UUID approvalId,
            String prNo,
            List<ErpClient.QuoteLine> quoteLines) {
        try {
            var res =
                    erp.sendQuotes(
                            erpWriteToken,
                            key,
                            new ErpClient.QuoteSend(approvalId.toString(), prNo, quoteLines));
            List<ErpClient.Submission> results =
                    (res == null || res.data() == null || res.data().results() == null)
                            ? List.of()
                            : res.data().results();
            return new SendOutcome(results, null, false);
        } catch (ApiException e) {
            int st = e.code().status;
            if (st == 401
                    || st == 403
                    || st == 422
                    || e.details().contains(ErpClient.NOT_PROCESSED)) {
                return new SendOutcome(List.of(), e.code().name(), true);
            }
            return new SendOutcome(List.of(), e.code().name(), false);
        } catch (RuntimeException e) {
            return new SendOutcome(List.of(), "ERP_UNAVAILABLE", false);
        }
    }

    private void applyA07Results(CommitResult committed, UUID tenantId, SendOutcome outcome) {
        support.lockLineOf(committed.draftId(), null);
        if (outcome.clientRejected()) {
            jdbc.sql(
                            """
                            UPDATE venfit.handoff_receipt
                            SET status = 'FAILED', reject_reason = ?, last_checked_at = now(), updated_at = now()
                            WHERE execution_id = ? AND status = 'PENDING'\
                            """)
                    .params(outcome.errorCode(), committed.executionId())
                    .update();
        } else if (outcome.errorCode() != null) {
            jdbc.sql(
                            """
                            UPDATE venfit.handoff_receipt
                            SET status = 'UNKNOWN', last_checked_at = now(), updated_at = now()
                            WHERE execution_id = ? AND status = 'PENDING'\
                            """)
                    .param(committed.executionId())
                    .update();
        } else {
            Map<String, ErpClient.Submission> byKey = new LinkedHashMap<>();
            for (ErpClient.Submission sub : outcome.results()) {
                byKey.put(HandoffSupport.normalizeKey(sub.transferKey()), sub);
            }
            for (ReceiptSlot slot : committed.slots()) {
                ErpClient.Submission sub =
                        byKey.get(HandoffSupport.normalizeKey(slot.receiptId().toString()));
                if (sub == null) {
                    jdbc.sql(
                                    """
                                    UPDATE venfit.handoff_receipt
                                    SET status = 'UNKNOWN', last_checked_at = now(), updated_at = now()
                                    WHERE handoff_receipt_id = ? AND status = 'PENDING'\
                                    """)
                            .param(slot.receiptId())
                            .update();
                    continue;
                }
                String st = sub.status() == null ? "UNKNOWN" : sub.status();
                switch (st) {
                    case "RECEIVED" ->
                            jdbc.sql(
                                            """
                                            UPDATE venfit.handoff_receipt
                                            SET status = 'RECEIVED', receipt_no = ?, erp_revision = ?, last_checked_at = now(), updated_at = now()
                                            WHERE handoff_receipt_id = ?\
                                            """)
                                    .params(sub.receiptNo(), sub.revision(), slot.receiptId())
                                    .update();
                    case "REJECTED" ->
                            jdbc.sql(
                                            """
                                            UPDATE venfit.handoff_receipt
                                            SET status = 'REJECTED', reject_reason = ?, last_checked_at = now(), updated_at = now()
                                            WHERE handoff_receipt_id = ?\
                                            """)
                                    .params(sub.rejectReason(), slot.receiptId())
                                    .update();
                    case "FAILED" ->
                            jdbc.sql(
                                            """
                                            UPDATE venfit.handoff_receipt
                                            SET status = 'FAILED', reject_reason = ?, last_checked_at = now(), updated_at = now()
                                            WHERE handoff_receipt_id = ?\
                                            """)
                                    .params(sub.rejectReason(), slot.receiptId())
                                    .update();
                    default ->
                            jdbc.sql(
                                            """
                                            UPDATE venfit.handoff_receipt
                                            SET status = 'UNKNOWN', last_checked_at = now(), updated_at = now()
                                            WHERE handoff_receipt_id = ? AND status = 'PENDING'\
                                            """)
                                    .param(slot.receiptId())
                                    .update();
                }
            }
        }
        rollupStatuses(
                committed.draftId(),
                committed.draftVersionId(),
                committed.executionId(),
                committed.line(),
                tenantId);
    }

    /** 묶음 상태와 실행 이력 상태를 접수 행 기준으로 집계한다. */
    void rollupStatuses(
            UUID draftId, UUID draftVersionId, UUID executionId, LineInfo line, UUID tenantId) {
        List<TransferDrafts.ReceiptState> latestRows =
                TransferDrafts.receiptsToSettle(jdbc, draftId, Map.of());

        if (latestRows.isEmpty()) {
            return;
        }

        DraftStatusContext draftState =
                jdbc.sql(
                                """
                                SELECT d.status, d.context::text AS context, dv.draft_version_id AS current_draft_version_id
                                FROM venfit.draft d
                                JOIN venfit.draft_version dv ON dv.draft_id = d.draft_id AND dv.version_no = d.current_version_no
                                WHERE d.draft_id = ?
                                FOR UPDATE OF d\
                                """)
                        .param(draftId)
                        .query((rs, i) ->
                                new DraftStatusContext(
                                        rs.getString("status"),
                                        rs.getString("context"),
                                        rs.getObject("current_draft_version_id", UUID.class)))
                        .single();
        String prevDraftStatus = draftState.status();

        // 잠근 뒤 현재 current_version_no 판의 접수 수로 판단한다. 승인 전 새 판이 있으면 APPROVAL_WAIT를 유지한다.
        int currentVersionReceipts =
                jdbc.sql("SELECT count(*) FROM venfit.handoff_receipt WHERE draft_version_id = ?")
                        .param(draftState.currentDraftVersionId())
                        .query(Integer.class)
                        .single();

        String newDraftStatus = prevDraftStatus;
        if (!"CLOSED".equals(prevDraftStatus)
                && !("APPROVAL_WAIT".equals(prevDraftStatus) && currentVersionReceipts == 0)) {
            Map<String, Object> context = support.parseMap(draftState.contextJson());
            List<TransferDrafts.ReceiptState> activeRows =
                    TransferDrafts.receiptsToSettle(jdbc, draftId, context);
            List<TransferDrafts.ReceiptState> evalRows =
                    activeRows.isEmpty() ? latestRows : activeRows;

            boolean allReceivedAndMatched =
                    evalRows.stream()
                            .allMatch(r ->
                                    "RECEIVED".equals(r.status())
                                            && Boolean.TRUE.equals(r.matched()));
            boolean anyCorrection =
                    evalRows.stream()
                            .anyMatch(r ->
                                    "REJECTED".equals(r.status())
                                            || "FAILED".equals(r.status())
                                            || ("RECEIVED".equals(r.status())
                                                    && Boolean.FALSE.equals(r.matched())));
            boolean anyReceived = evalRows.stream().anyMatch(r -> "RECEIVED".equals(r.status()));

            if (allReceivedAndMatched
                    && TransferDrafts.settled(
                            jdbc, evalRows, TransferDrafts.parseBuyerExcluded(context).keySet())
                    && TransferDrafts.settled(
                            jdbc,
                            TransferDrafts.lastReceivedInScope(jdbc, draftId, context),
                            TransferDrafts.parseBuyerExcluded(context).keySet())
                    && !TransferDrafts.wrongInErp(jdbc, draftId, context)) {
                newDraftStatus = "DONE";
            }
            // 앞 묶음에서 다르게 접수된 업체가 남았으면 모두 접수됐어도 정정해야 한다.
            else if (anyCorrection
                    || (allReceivedAndMatched
                            && TransferDrafts.wrongInErp(jdbc, draftId, context))) {
                newDraftStatus = "CORRECTION_WAIT";
            }
            // 그사이 새 회신이 왔으면 담당자가 반영하거나 그 업체를 뺄 때까지 열어 둔다. 끝난 뒤에 온 회신은 묶음을 다시 열지 않는다.
            else if (allReceivedAndMatched) {
                newDraftStatus = "DONE".equals(prevDraftStatus) ? "DONE" : "REPLY_REVIEW_WAIT";
            } else if (anyReceived) {
                newDraftStatus = "PARTIAL";
            } else {
                newDraftStatus = "EXECUTING";
            }
            // 진행 중 묶음은 품목행에 하나뿐이다(uq_draft_2). 추가 묶음이 열려 있으면 끝난 묶음은 그대로 두고, 정정은 열린 묶음에서 한다.
            if ("DONE".equals(prevDraftStatus)
                    && jdbc.sql(
                                    """
                                    SELECT EXISTS (SELECT 1 FROM venfit.draft
                                    WHERE purchase_request_line_id = (SELECT purchase_request_line_id FROM venfit.draft WHERE draft_id = ?) AND kind = 'ERP_TRANSFER'
                                      AND draft_id <> ? AND status IN ('WRITING', 'APPROVAL_WAIT', 'EXECUTING', 'PARTIAL', 'CORRECTION_WAIT', 'REPLY_REVIEW_WAIT'))\
                                    """)
                            .params(draftId, draftId)
                            .query(Boolean.class)
                            .single()) {
                newDraftStatus = "DONE";
            }

            if ("DONE".equals(newDraftStatus)) {
                jdbc.sql(
                                """
                                UPDATE venfit.draft
                                SET status = 'DONE', completed_at = COALESCE(completed_at, now()), updated_at = now()
                                WHERE draft_id = ?\
                                """)
                        .param(draftId)
                        .update();
                if (!"DONE".equals(prevDraftStatus) && line != null) {
                    List<Map<String, Object>> receiptSummary = new ArrayList<>();
                    for (TransferDrafts.ReceiptState r : evalRows) {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("rfq_vendor_id", r.rfqVendorId().toString());
                        item.put("status", r.status());
                        if (r.receiptNo() != null) {
                            item.put("receipt_no", r.receiptNo());
                        }
                        receiptSummary.add(item);
                    }
                    support.recordWork(
                            line.purchaseRequestId(),
                            line.lineId(),
                            "ERP_TRANSFERRED",
                            "TOOL",
                            "erp.transfer",
                            "DRAFT",
                            draftId,
                            prevDraftStatus,
                            "DONE",
                            Map.of("receipts", receiptSummary));
                }
            } else {
                jdbc.sql(
                                "UPDATE venfit.draft SET status = ?, completed_at = NULL, updated_at = now() WHERE draft_id = ?")
                        .params(newDraftStatus, draftId)
                        .update();
                // 응답을 기다리는 접수가 있거나, 모두 접수되고 대조만 남은 PARTIAL이면 곧 다시 집계하므로 알리지 않는다. 같은 결과의 중복은
                // event_id가 막는다.
                if (evalRows.stream().noneMatch(r -> "PENDING".equals(r.status()))
                        && ("CORRECTION_WAIT".equals(newDraftStatus)
                                || ("PARTIAL".equals(newDraftStatus)
                                        && evalRows.stream()
                                                .anyMatch(r -> !"RECEIVED".equals(r.status()))))) {
                    notifyTransferResult(
                            draftId,
                            tenantId,
                            evalRows.stream()
                                    .map(TransferDrafts.ReceiptState::receiptId)
                                    .toArray(UUID[]::new));
                }
            }
        }

        if (executionId != null) {
            List<TransferDrafts.ReceiptState> execRows =
                    jdbc.sql(
                                    """
                                    SELECT handoff_receipt_id, rfq_vendor_id, status, receipt_no, matched
                                    FROM venfit.handoff_receipt
                                    WHERE execution_id = ?\
                                    """)
                            .param(executionId)
                            .query((rs, i) ->
                                    new TransferDrafts.ReceiptState(
                                            rs.getObject("handoff_receipt_id", UUID.class),
                                            rs.getObject("rfq_vendor_id", UUID.class),
                                            rs.getString("status"),
                                            rs.getString("receipt_no"),
                                            rs.getObject("matched", Boolean.class)))
                            .list();
            if (!execRows.isEmpty()) {
                boolean execUnknownOrPending =
                        execRows.stream()
                                .anyMatch(r ->
                                        "UNKNOWN".equals(r.status())
                                                || "PENDING".equals(r.status())
                                                || ("RECEIVED".equals(r.status())
                                                        && r.matched() == null));
                boolean execAnyReceived =
                        execRows.stream().anyMatch(r -> "RECEIVED".equals(r.status()));
                boolean execAllRejected =
                        execRows.stream().allMatch(r -> "REJECTED".equals(r.status()));

                Executions.ExecutionStatus execStatus;
                if (execUnknownOrPending) {
                    execStatus = Executions.ExecutionStatus.UNKNOWN;
                } else if (execAnyReceived) {
                    execStatus = Executions.ExecutionStatus.SUCCEEDED;
                } else if (execAllRejected) {
                    execStatus = Executions.ExecutionStatus.REJECTED;
                } else {
                    execStatus = Executions.ExecutionStatus.FAILED;
                }
                // 담당자가 접수로 풀어 끝난 실행도 ERP의 답에 맞춘다.
                executions.correct(
                        executionId, execStatus, null, Map.of("draftStatus", newDraftStatus));
            }
        }
    }

    /** 멱등 키는 고객사 전체에서 하나다. 다른 품목행·다른 요청에 쓴 키면 내용이 달라 IDEMPOTENCY_CONFLICT가 된다. */
    private SelectOutcome findReplayByKey(UUID tenantId, String key, String reqHash) {
        ReplayRow row =
                jdbc.sql(
                                """
                                SELECT draft_id, status, context::text AS context
                                FROM venfit.draft
                                WHERE tenant_id = ? AND kind = 'ERP_TRANSFER'
                                  AND (context->'lastApproval'->>'requestKey' = ? OR (context->'approvals'->?) IS NOT NULL)
                                LIMIT 1\
                                """)
                        .params(tenantId, key, key)
                        .query((rs, i) ->
                                new ReplayRow(
                                        rs.getObject("draft_id", UUID.class),
                                        rs.getString("status"),
                                        rs.getString("context")))
                        .optional()
                        .orElse(null);
        if (row == null) {
            return null;
        }
        Map<String, Object> ctx = support.parseMap(row.contextJson());
        Map<?, ?> la = null;
        if (ctx.get("approvals") instanceof Map<?, ?> approvals
                && approvals.get(key) instanceof Map<?, ?> found) {
            la = found;
        } else if (ctx.get("lastApproval") instanceof Map<?, ?> last
                && key.equals(HandoffSupport.str(last.get("requestKey")))) {
            la = last;
        }
        if (la == null) {
            return null;
        }
        if (!Objects.equals(HandoffSupport.str(la.get("requestHash")), reqHash)) {
            throw new ApiException(ErrorCode.IDEMPOTENCY_CONFLICT, "같은 멱등 키로 다른 내용이 요청되었습니다.");
        }
        boolean closedOnly = Boolean.TRUE.equals(la.get("closedOnly"));
        String selectedAtStr = HandoffSupport.str(la.get("selectedAt"));
        OffsetDateTime selectedAt =
                selectedAtStr == null ? null : OffsetDateTime.parse(selectedAtStr);
        String approvalStr = HandoffSupport.str(la.get("approvalId"));
        String execStr = HandoffSupport.str(la.get("executionId"));
        return new SelectOutcome(
                closedOnly,
                approvalStr == null ? null : UUID.fromString(approvalStr),
                row.draftId(),
                selectedAt,
                execStr == null ? null : UUID.fromString(execStr),
                row.status());
    }

    private List<Map<String, Object>> parseQuoteMaps(String contentJson) {
        Map<String, Object> content = support.parseMap(contentJson);
        List<Map<String, Object>> out = new ArrayList<>();
        if (content.get("quotes") instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    for (Map.Entry<?, ?> e : m.entrySet()) {
                        if (e.getKey() != null) {
                            copy.put(e.getKey().toString(), e.getValue());
                        }
                    }
                    out.add(copy);
                }
            }
        }
        return out;
    }

    private String requestFingerprint(SelectRequest req) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("op", "SELECT_AND_APPROVE");
        m.put("quoteComparisonId", req.quoteComparisonId().toString());
        m.put("rfqVendorId", req.rfqVendorId().toString());
        m.put("selectionReason", req.selectionReason().trim());
        m.put("draftId", req.draftId().toString());
        m.put("versionNo", req.versionNo());
        m.put("approvedPayloadHash", req.approvedPayloadHash());
        return support.canonicalHash(m);
    }

    private String reapproveFingerprint(UUID draftId, ReapproveRequest req) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("op", "APPROVE");
        m.put("draftId", draftId.toString());
        m.put("versionNo", req.versionNo());
        m.put("approvedPayloadHash", req.approvedPayloadHash());
        return support.canonicalHash(m);
    }

    public record ReapproveRequest(Integer versionNo, String approvedPayloadHash) {}

    public record ReapproveResponse(
            UUID approvalId, UUID draftId, UUID executionId, String status) {}

    public record SelectRequest(
            UUID quoteComparisonId,
            UUID rfqVendorId,
            String selectionReason,
            UUID draftId,
            Integer versionNo,
            String approvedPayloadHash) {}

    public record SelectOutcome(
            boolean closedOnly,
            UUID approvalId,
            UUID draftId,
            OffsetDateTime selectedAt,
            UUID executionId,
            String status) {}

    public record TransferApprovalResponse(
            UUID approvalId,
            UUID draftId,
            OffsetDateTime selectedAt,
            UUID executionId,
            String status) {}

    public record ClosedSelectionResponse(UUID draftId, OffsetDateTime selectedAt, String status) {}

    public record TransferResultResponse(
            UUID draftId,
            String status,
            String approvedBy,
            OffsetDateTime approvedAt,
            OffsetDateTime firstExecutedAt,
            OffsetDateTime completedAt,
            List<ReceiptItem> receipts,
            List<ExcludedSummary> excluded) {}

    public record ReceiptItem(
            UUID handoffReceiptId,
            UUID rfqVendorId,
            String vendorName,
            UUID quoteId,
            String status,
            String receiptNo,
            Integer revision,
            String rejectReason,
            Boolean matched,
            OffsetDateTime lastCheckedAt) {}

    public record ExcludedSummary(UUID rfqVendorId, String vendorName, String reason) {}

    public record ReconcileResponse(String status, List<ReceiptItem> receipts) {}

    public record ManualResolveRequest(
            String resolution,
            String receiptNo,
            Integer revision,
            Boolean contentConfirmed,
            String evidenceNote) {}

    public record ManualResolveResponse(
            UUID draftId,
            UUID handoffReceiptId,
            String receiptStatus,
            String receiptNo,
            Integer erpRevision,
            Boolean matched,
            String draftStatus,
            String erpLookupStatus,
            String resolvedBy,
            OffsetDateTime resolvedAt) {}

    public record RevokeRequest(String reason) {}

    public record RevokeResponse(UUID approvalId, String decision) {}

    private record RevokeDraftRow(
            UUID draftId, String status, UUID lineId, UUID purchaseRequestId) {}

    private record ApprovalRow(
            UUID approvalId, UUID draftVersionId, String approvedPayloadHash, String requestKey) {}

    private record RevokeOutcome(boolean inProgress, RevokeResponse response) {}

    private record TransferHeader(
            UUID draftId,
            String status,
            OffsetDateTime completedAt,
            String contextJson,
            UUID draftVersionId,
            String approvedBy,
            OffsetDateTime approvedAt,
            OffsetDateTime firstExecutedAt) {}

    private record ReviewRow(
            UUID quoteComparisonId,
            int versionNo,
            String status,
            OffsetDateTime createdAt,
            String rankingBasisJson,
            OffsetDateTime fallbackAckAt,
            boolean llmFallback) {}

    private record SelectedVendorRow(
            UUID rfqVendorId,
            long vendorId,
            UUID quoteId,
            String inclusion,
            boolean meetsRequired) {}

    private record DraftRow(
            UUID draftId,
            String status,
            int currentVersionNo,
            UUID quoteComparisonId,
            String contextJson,
            UUID draftVersionId,
            String payloadHash,
            String contentJson) {}

    private record PreCheckResult(
            SelectOutcome replay,
            LineInfo line,
            ReviewRow review,
            SelectedVendorRow picked,
            DraftRow draft,
            List<Map<String, Object>> targets) {}

    private record ReapproveCheckResult(
            SelectOutcome replay,
            LineInfo line,
            DraftRow draft,
            List<Map<String, Object>> targets) {}

    private record DraftStatusContext(
            String status, String contextJson, UUID currentDraftVersionId) {}

    private record LatestReceived(UUID receiptId, String receiptNo, Integer erpRevision) {}

    private record ReceiptSlot(UUID receiptId, UUID rfqVendorId, UUID quoteId) {}

    private record CommitResult(
            SelectOutcome replay,
            boolean closedOnly,
            UUID approvalId,
            UUID draftId,
            UUID draftVersionId,
            String approvedPayloadHash,
            OffsetDateTime selectedAt,
            UUID executionId,
            List<ReceiptSlot> slots,
            LineInfo line) {
        static CommitResult replayOf(SelectOutcome r) {
            return new CommitResult(
                    r,
                    r.closedOnly(),
                    r.approvalId(),
                    r.draftId(),
                    null,
                    null,
                    r.selectedAt(),
                    r.executionId(),
                    List.of(),
                    null);
        }
    }

    private record DispatchCheck(
            boolean ok, String reason, String prNo, List<ErpClient.QuoteLine> quoteLines) {
        static DispatchCheck fail(String reason) {
            return new DispatchCheck(false, reason, null, List.of());
        }
    }

    private record SendOutcome(
            List<ErpClient.Submission> results, String errorCode, boolean clientRejected) {}

    private record ReplayRow(UUID draftId, String status, String contextJson) {}

    private record ValidatedManualResolve(
            String resolution, String receiptNo, Integer revision, String evidenceNote) {}

    private record ManualResolveTarget(
            UUID lineId,
            UUID draftVersionId,
            String contentJson,
            UUID rfqVendorId,
            UUID executionId,
            String status) {}

    private record ManualResolvePreCheck(
            ManualResolveResponse replay, ManualResolveTarget target) {}

    private record ManualResolveWorkRow(
            UUID targetId,
            String actor,
            String toStatus,
            String detailJson,
            OffsetDateTime createdAt) {}

    private record ErpLookupOutcome(String status, ErpClient.Submission submission) {}

    private record ResolvedValues(
            boolean confirmedReceived,
            String receiptStatus,
            String receiptNo,
            Integer erpRevision,
            Boolean matched,
            String erpLookupStatus,
            Integer enteredRevision) {}
}
