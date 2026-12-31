package com.venfit.backend.purchase;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.ErrorField;
import com.venfit.backend.common.Executions;
import com.venfit.backend.common.Executions.ExecutionAction;
import com.venfit.backend.common.Executions.ExecutionCommand;
import com.venfit.backend.common.Executions.ExecutionResult;
import com.venfit.backend.common.Executions.ExecutionStatus;
import com.venfit.backend.common.Executions.ExecutionTargetType;
import com.venfit.backend.common.Tasks;
import com.venfit.backend.common.Tasks.TaskCommand;
import com.venfit.backend.erpclient.ErpClient;
import com.venfit.backend.erpclient.ErpClient.Pr;
import com.venfit.backend.erpclient.ErpClient.PrCreate;
import com.venfit.backend.erpclient.ErpClient.PrCreateLine;
import com.venfit.backend.erpclient.ErpClient.PrDetail;
import com.venfit.backend.erpclient.ErpClient.PrDetailLine;
import com.venfit.backend.erpclient.ErpClient.PrFound;
import com.venfit.backend.erpclient.ErpClient.PrLine;
import com.venfit.backend.rfq.Hashes;
import com.venfit.backend.rfq.RfqLines;
import com.venfit.backend.rfq.WorkRecords;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.Assert;
import tools.jackson.databind.json.JsonMapper;

@Service
class PrSubmissions {

    private static final Logger log = LoggerFactory.getLogger(PrSubmissions.class);

    private final Access access;
    private final JdbcClient jdbc;
    private final ErpClient erp;
    private final Executions executions;
    private final WorkRecords records;
    private final Tasks tasks;
    private final RfqLines locks;
    private final JsonMapper json;
    private final TransactionTemplate tx;
    private final String erpSystem;

    /** shortcut: 배포 하나가 사업장 하나만 맡음, 여러 사업장을 맡으면 ERP 어댑터 응답으로 받는다(#120). */
    private final String siteCode;

    PrSubmissions(
            Access access,
            JdbcClient jdbc,
            ErpClient erp,
            Executions executions,
            WorkRecords records,
            Tasks tasks,
            RfqLines locks,
            JsonMapper json,
            PlatformTransactionManager transactions,
            @Value("${venfit.auth.erp}") String erpSystem,
            @Value("${venfit.erp.site-code}") String siteCode) {
        Assert.hasText(siteCode, "ERP_SITE_CODE가 필요합니다.");
        this.access = access;
        this.jdbc = jdbc;
        this.erp = erp;
        this.executions = executions;
        this.records = records;
        this.tasks = tasks;
        this.locks = locks;
        this.json = json;
        this.tx = new TransactionTemplate(transactions);
        this.erpSystem = erpSystem;
        this.siteCode = siteCode.strip();
    }

    /** 사업장 없이 등록된 구매요청을 채운다. 비어 있으면 같은 PR 번호가 겹쳐도 DB가 막지 못한다. 이미 겹친 것은 사람이 봐야 하므로 둔다. */
    @EventListener(ApplicationReadyEvent.class)
    void fillErpScope() {
        jdbc.sql(
                        """
                        UPDATE venfit.purchase_request p SET erp_scope = :site, updated_at = now()
                        WHERE p.tenant_id = :tenant AND p.erp_pr_no IS NOT NULL AND p.erp_scope IS NULL
                          AND NOT EXISTS (SELECT 1 FROM venfit.purchase_request o
                                          WHERE o.tenant_id = p.tenant_id AND o.erp_pr_no = p.erp_pr_no AND o.purchase_request_id <> p.purchase_request_id
                                            AND COALESCE(o.erp_scope, :site) = :site)
                        """)
                .param("site", siteCode)
                .param("tenant", access.tenantId())
                .update();
        int left =
                jdbc.sql(
                                "SELECT count(*) FROM venfit.purchase_request WHERE tenant_id = ? AND erp_pr_no IS NOT NULL AND erp_scope IS NULL")
                        .param(access.tenantId())
                        .query(Integer.class)
                        .single();
        if (left > 0) {
            log.warn("같은 ERP PR 번호가 겹쳐 사업장을 채우지 못한 구매요청 count={}", left);
        }
    }

    record Submitted(UUID executionId, String status) {}

    /** executionId는 제출한 뒤의 취소 접수에만 있다. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Cancelled(String status, UUID executionId) {}

    record RegisteredLine(UUID purchaseRequestLineId, String erpLineRef) {}

    record RejectedLine(UUID purchaseRequestLineId, String reason) {}

    record Submission(
            String status,
            UUID purchaseRequestId,
            String erpPrNo,
            String erpDocStatus,
            List<RegisteredLine> lines,
            String rejectReason,
            List<RejectedLine> rejectedLines,
            OffsetDateTime lastCheckedAt) {}

    private record Request(
            UUID purchaseRequestId,
            String status,
            int version,
            String requestKey,
            Integer confirmedVersion,
            String confirmedHash,
            String erpPrNo,
            OffsetDateTime registeredAt,
            boolean abandoned,
            boolean cancelRequested) {}

    private record Line(
            UUID id,
            int number,
            String state,
            String itemCode,
            String name,
            String specs,
            BigDecimal qty,
            String unit,
            LocalDate desiredDate,
            String unanswered) {

        boolean ready() {
            return "READY".equals(state) && missing().isEmpty();
        }

        /** 저장된 누락·재확인 항목과 비어 있는 등록 값. 등록할 수량과 단위는 품목코드가 정해져야 생긴다. */
        private Set<String> missing() {
            var missing = new LinkedHashSet<String>();
            if (!unanswered.isEmpty()) {
                missing.addAll(List.of(unanswered.split(",")));
            }
            if (!present(name)) {
                missing.add("itemName");
            }
            if (!present(specs) || List.of("[]", "{}", "null", "\"\"").contains(specs.strip())) {
                missing.add("specs");
            }
            if (desiredDate == null) {
                missing.add("requestedDeliveryDate");
            }
            if (!present(itemCode)) {
                missing.add("erpItemCode");
                return missing;
            }
            if (qty == null || qty.signum() <= 0) {
                missing.add("requestedQty");
            }
            if (!present(unit)) {
                missing.add("requestedUom");
            }
            return missing;
        }

        /** 값은 모두 있는데 준비되지 않은 행은 품목을 다시 확정해야 한다. */
        Stream<ErrorField> errors() {
            var missing = missing();
            return (missing.isEmpty() ? Set.of("erpItemCode") : missing)
                    .stream().map(field -> new ErrorField(field, id));
        }

        PrCreateLine erpLine() {
            return new PrCreateLine(
                    Integer.toString(number),
                    itemCode,
                    name,
                    specs,
                    qty.toPlainString(),
                    unit,
                    desiredDate);
        }
    }

    private record Dispatch(ExecutionResult execution, PrCreate body, List<Line> lines) {}

    /** detail은 등록을 확정하며 조회한 A-03이다. 조회하지 못했으면 null이다. */
    private record Confirmation(boolean registered, PrDetail detail) {}

    /** absent는 ERP가 등록된 것이 없다고 답했을 때만 true다. */
    private record Verification(boolean absent, PrDetail detail) {}

    private record Check(
            UUID executionId,
            String status,
            String rejectReason,
            OffsetDateTime lastCheckedAt,
            int retryCount) {}

    Submitted submit(UUID id, String key, int version) {
        String requester = requester();
        Request current = owned(id, requester, false);
        String token =
                !key.equals(current.requestKey()) && submittable(current)
                        ? access.erpToken(true)
                        : null;
        Dispatch dispatch =
                tx.execute(status -> prepare(id, requester, key, version, token != null));
        if (dispatch.execution().created()) {
            dispatch(id, requester, key, token, dispatch);
        } else if ("RESULT_WAIT".equals(current.status()) || current.abandoned()) {
            UUID executionId = dispatch.execution().executionId();
            if (current.abandoned()) {
                resultUnknown(id, requester, executionId);
            }
            resend(current, requester, executionId);
        }
        return new Submitted(dispatch.execution().executionId(), "STARTED");
    }

    /**
     * 결과를 모르는 등록을 처음 키와 같은 내용으로 다시 보낸다. 처음 요청이 늦게 처리돼도 같은 키라 두 번 등록되지 않는다. 이번 요청이 거절돼도 처음 요청의 결과는
     * 여전히 모르므로 RESULT_WAIT로 둔다.
     */
    private void resend(Request request, String requester, UUID executionId) {
        if (!verifyLostResponse(request, requester, executionId).absent()) {
            return;
        }
        UUID id = request.purchaseRequestId();
        String token = access.erpToken(true);
        List<Line> lines = lines(id, false);
        boolean started =
                Boolean.TRUE.equals(
                        tx.execute(status -> {
                            Request current = owned(id, requester, true);
                            refuseCancelled(current);
                            if (!"RESULT_WAIT".equals(current.status())
                                    || pending(current, executionId) == null) {
                                return false;
                            }
                            jdbc.sql(
                                            """
                                            UPDATE venfit.execution SET retry_count = retry_count + 1, updated_at = now()
                                            WHERE tenant_id = ? AND execution_id = ?
                                            """)
                                    .params(access.tenantId(), executionId)
                                    .update();
                            return true;
                        }));
        if (!started) {
            return;
        }
        try {
            Pr receipt = erp.createPr(token, request.requestKey(), body(requester, lines)).data();
            if (receipt != null) {
                confirm(id, requester, executionId, lines, receipt.prNo(), receipt.lines());
            }
        } catch (RuntimeException e) {
            logFailure("A-02", id, e);
        }
    }

    private void dispatch(UUID id, String requester, String key, String token, Dispatch dispatch) {
        UUID executionId = dispatch.execution().executionId();
        Pr receipt;
        try {
            receipt = erp.createPr(token, key, dispatch.body()).data();
        } catch (ApiException e) {
            logFailure("A-02", id, e);
            if (e.code() == ErrorCode.AUTH_REQUIRED) {
                notRegistered(
                        id, requester, executionId, ExecutionStatus.NOT_PROCESSED, "RELOGIN", e);
            } else if (e.details().contains(ErpClient.NOT_PROCESSED)) {
                notRegistered(
                        id, requester, executionId, ExecutionStatus.NOT_PROCESSED, "RETRY", e);
            } else if (e.code() == ErrorCode.VALIDATION_FAILED
                    || e.code() == ErrorCode.ERP_FORBIDDEN) {
                notRegistered(
                        id, requester, executionId, ExecutionStatus.REJECTED, "HUMAN_REVIEW", e);
            } else {
                resultUnknown(id, requester, executionId);
            }
            // 명세의 U-017 오류다. 기록은 남기고 알린다.
            if (e.code() == ErrorCode.AUTH_REQUIRED || e.code() == ErrorCode.ERP_FORBIDDEN) {
                throw e;
            }
            return;
        } catch (RuntimeException e) {
            // 응답을 읽지 못했을 뿐 ERP에는 등록됐을 수 있다.
            logFailure("A-02", id, e);
            resultUnknown(id, requester, executionId);
            return;
        }
        if (receipt == null
                || !confirm(
                                id,
                                requester,
                                executionId,
                                dispatch.lines(),
                                receipt.prNo(),
                                receipt.lines())
                        .registered()) {
            resultUnknown(id, requester, executionId);
        }
    }

    private Dispatch prepare(
            UUID id, String requester, String key, int version, boolean authorized) {
        locks.serialize("ERP_PR_CREATE/" + key);
        Request request = owned(id, requester, true);
        refuseCancelled(request);
        if (key.equals(request.requestKey())) {
            if (!Integer.valueOf(version).equals(request.confirmedVersion())) {
                throw new ApiException(ErrorCode.IDEMPOTENCY_CONFLICT, "같은 요청 키로 다른 버전을 제출했습니다.");
            }
            return new Dispatch(
                    executions.start(command(id, key, request.confirmedHash(), requester)),
                    null,
                    List.of());
        }
        if ("REGISTERED".equals(request.status())) {
            throw new ApiException(ErrorCode.ALREADY_REGISTERED, "이미 등록된 구매요청입니다.");
        }
        List<Line> lines = lines(id, true);
        // 답변을 기다리는 초안은 버전이 아니라 등록 정보가 모자란 것이다
        boolean waiting = "ANSWER_WAIT".equals(request.status());
        if (version != request.version() || !waiting && (!submittable(request) || !authorized)) {
            throw new ApiException(
                    ErrorCode.VERSION_MISMATCH,
                    "최신 구매요청 초안을 다시 확인해 주세요.",
                    lines.stream().map(line -> line.id().toString()).toList());
        }
        var missing = lines.stream().filter(line -> !line.ready()).flatMap(Line::errors).toList();
        if (waiting || lines.isEmpty() || !missing.isEmpty()) {
            throw new ApiException(
                    ErrorCode.MISSING_REQUIRED, "품목행의 필수 등록 정보를 확인해 주세요.", List.of(), missing);
        }
        boolean keyUsed =
                jdbc.sql(
                                """
                                SELECT EXISTS (SELECT 1 FROM venfit.execution WHERE tenant_id = ? AND action = 'ERP_PR_CREATE' AND request_key = ?)
                                """)
                        .params(access.tenantId(), key)
                        .query(Boolean.class)
                        .single();
        if (keyUsed) {
            throw new ApiException(ErrorCode.IDEMPOTENCY_CONFLICT, "이미 사용한 구매요청 키입니다.");
        }
        var body = body(requester, lines);
        String hash = Hashes.sha256(json.writeValueAsBytes(body));
        var execution = executions.start(command(id, key, hash, requester));
        jdbc.sql(
                        """
                        UPDATE venfit.purchase_request SET request_key = ?, confirmed_version = ?, confirmed_hash = ?,
                            confirmed_at = now(), status = 'SUBMITTING', wait_kind = NULL, wait_reason = NULL, updated_at = now()
                        WHERE tenant_id = ? AND purchase_request_id = ?
                        """)
                .params(key, version, hash, access.tenantId(), id)
                .update();
        return new Dispatch(execution, body, lines);
    }

    /** 취소를 접수했으면 새 제출도 같은 키의 재전송도 받지 않는다. 늦게 등록이 확인된 것은 등록이 남는다. */
    private static void refuseCancelled(Request request) {
        if ("CANCELLED".equals(request.status())
                || request.cancelRequested() && !"REGISTERED".equals(request.status())) {
            throw new ApiException(ErrorCode.DRAFT_NOT_EDITABLE, "취소했거나 취소를 접수한 구매요청입니다.");
        }
    }

    /** U-016. 제출한 뒤에는 접수만 하고, ERP가 등록 전에 거절한 것이 확인될 때 settle이 취소를 확정한다. */
    Cancelled cancel(UUID id, String reason) {
        String requester = requester();
        return tx.execute(status -> {
            Request request = owned(id, requester, true);
            switch (request.status()) {
                case "CANCELLED" -> {
                    return new Cancelled("CANCELLED", null);
                }
                case "REGISTERED" ->
                        throw new ApiException(ErrorCode.ALREADY_REGISTERED, "이미 등록된 구매요청입니다.");
                case "DELETED" ->
                        throw new ApiException(ErrorCode.DRAFT_NOT_EDITABLE, "취소할 수 없는 구매요청입니다.");
                default -> {}
            }
            boolean submitted = List.of("SUBMITTING", "RESULT_WAIT").contains(request.status());
            if (!request.cancelRequested()) {
                jdbc.sql(
                                """
                                UPDATE venfit.purchase_request SET cancel_requested_at = now(), status = ?, wait_kind = ?, wait_reason = NULL,
                                    cancelled_at = CASE WHEN ? THEN NULL ELSE now() END, updated_at = now()
                                WHERE tenant_id = ? AND purchase_request_id = ?
                                """)
                        .params(
                                submitted ? "RESULT_WAIT" : "CANCELLED",
                                submitted ? "EXTERNAL_RESULT" : null,
                                submitted,
                                access.tenantId(),
                                id)
                        .update();
                recordCancel(
                        request,
                        requester,
                        submitted ? "RESULT_WAIT" : "CANCELLED",
                        submitted ? "CANCEL_REQUESTED" : "CANCELLED",
                        reason);
            }
            return submitted
                    ? new Cancelled("RESULT_WAIT", check(request).executionId())
                    : new Cancelled("CANCELLED", null);
        });
    }

    private void recordCancel(
            Request request, String requester, String to, String action, String reason) {
        var detail = new LinkedHashMap<String, Object>();
        detail.put("action", action);
        if (present(reason)) {
            detail.put("reason", reason);
        }
        UUID id = request.purchaseRequestId();
        List<Line> activeLines = lines(id, false);
        if (activeLines.isEmpty()) {
            records.requestStatus(requester, id, request.status(), to, detail);
        }
        for (Line line : activeLines) {
            records.add(
                    "STATUS_CHANGED",
                    "USER",
                    requester,
                    line.id(),
                    "PURCHASE_REQUEST",
                    id,
                    request.status(),
                    to,
                    detail);
        }
    }

    Submission submission(UUID id) {
        String requester = requester();
        Request request = owned(id, requester, false);
        if (!List.of("SUBMITTING", "RESULT_WAIT", "CORRECTION_WAIT", "REGISTERED", "CANCELLED")
                .contains(request.status())) {
            throw RfqLines.notFound();
        }
        PrDetail detail = null;
        if ("RESULT_WAIT".equals(request.status()) || "SUBMITTING".equals(request.status())) {
            Check check = check(request);
            if (check != null) {
                detail = verifyLostResponse(request, requester, check.executionId()).detail();
            }
            request = owned(id, requester, false);
        }
        // 등록을 확정하며 조회하지 못했으면 다시 불러 인증 오류를 알린다.
        if ("REGISTERED".equals(request.status()) && detail == null) {
            try {
                detail = erp.pr(access.erpToken(false), request.erpPrNo()).data();
            } catch (ApiException e) {
                if (e.code() == ErrorCode.AUTH_REQUIRED || e.code() == ErrorCode.ERP_FORBIDDEN) {
                    throw e;
                }
                logFailure("A-03", id, e);
            } catch (RuntimeException e) {
                logFailure("A-03", id, e);
            }
        }
        Request observed = request;
        String docStatus =
                detail != null && detail.prNo() != null && detail.prNo().equals(request.erpPrNo())
                        ? documentStatus(detail)
                        : null;
        String buyer = buyer(detail, request.erpPrNo());
        return tx.execute(status -> {
            Request snapshot = owned(id, requester, true);
            if (buyer != null) {
                fillBuyer(jdbc, access.tenantId(), id, buyer);
            }
            Check check = check(snapshot);
            var registered =
                    jdbc.sql(
                                    """
                                    SELECT purchase_request_line_id, erp_line_ref FROM venfit.purchase_request_line
                                    WHERE tenant_id = ? AND purchase_request_id = ? AND erp_line_ref IS NOT NULL ORDER BY line_no
                                    """)
                            .params(access.tenantId(), id)
                            .query(RegisteredLine.class)
                            .list();
            return new Submission(
                    snapshot.status(),
                    id,
                    snapshot.erpPrNo(),
                    snapshot.status().equals(observed.status()) ? docStatus : null,
                    registered,
                    check == null ? null : check.rejectReason(),
                    List.of(),
                    check == null ? null : check.lastCheckedAt());
        });
    }

    /** 등록할 때 알지 못한 담당 구매자만 채운다. 등록 이벤트가 이미 처리됐을 수 있어 빠진 품목별 대화와 알림도 만든다. 트랜잭션에서 부른다. */
    static void fillBuyer(JdbcClient jdbc, UUID tenant, UUID purchaseRequestId, String buyer) {
        int filled =
                jdbc.sql(
                                """
                                UPDATE venfit.purchase_request SET buyer_emp_no = ?, updated_at = now()
                                WHERE tenant_id = ? AND purchase_request_id = ? AND status = 'REGISTERED' AND buyer_emp_no IS NULL
                                """)
                        .params(buyer, tenant, purchaseRequestId)
                        .update();
        if (filled == 1) {
            PrRegisteredWorkflow.openBuyerConversations(jdbc, tenant, purchaseRequestId);
        }
    }

    /** A-04로 확인한다. */
    private Verification verifyLostResponse(Request request, String requester, UUID executionId) {
        var expected = lines(request.purchaseRequestId(), false);
        if (expected.isEmpty()
                || !Hashes.sha256(json.writeValueAsBytes(body(requester, expected)))
                        .equals(request.confirmedHash())) {
            return new Verification(false, null);
        }
        PrFound found = null;
        try {
            found = erp.findPr(access.erpToken(false), request.requestKey()).data();
        } catch (ApiException e) {
            if (e.code() == ErrorCode.AUTH_REQUIRED || e.code() == ErrorCode.ERP_FORBIDDEN) {
                throw e;
            }
            logFailure("A-04", request.purchaseRequestId(), e);
        } catch (RuntimeException e) {
            logFailure("A-04", request.purchaseRequestId(), e);
        }
        if (found != null && found.found()) {
            Confirmation confirmed =
                    confirm(
                            request.purchaseRequestId(),
                            requester,
                            executionId,
                            expected,
                            found.prNo(),
                            found.lines());
            if (confirmed.registered()) {
                return new Verification(false, confirmed.detail());
            }
        }
        jdbc.sql(
                        """
                        UPDATE venfit.execution SET last_checked_at = now(), updated_at = now()
                        WHERE tenant_id = ? AND execution_id = ? AND status IN ('STARTED', 'UNKNOWN')
                        """)
                .params(access.tenantId(), executionId)
                .update();
        return new Verification(found != null && !found.found(), null);
    }

    private static PrCreate body(String requester, List<Line> lines) {
        return new PrCreate(requester, lines.stream().map(Line::erpLine).toList());
    }

    /** ERP가 돌려준 품목행이 모두 맞고 다른 구매요청의 PR 번호가 아닐 때만 등록을 확정한다. */
    private Confirmation confirm(
            UUID id,
            String requester,
            UUID executionId,
            List<Line> lines,
            String prNo,
            List<PrLine> actual) {
        Map<Integer, String> refs = references(lines, actual);
        if (!present(prNo) || refs.size() != lines.size()) {
            return new Confirmation(false, null);
        }
        PrDetail detail = detail(id, prNo);
        try {
            registered(id, requester, executionId, prNo, buyer(detail, prNo), lines, refs);
        } catch (DuplicateKeyException e) {
            log.error("다른 구매요청에 저장된 ERP PR 번호를 받음 purchaseRequestId={}", id);
            return new Confirmation(false, null);
        }
        return new Confirmation(true, detail);
    }

    /** 담당 구매자를 몰라도 등록은 끝나야 하므로 조회에 실패하면 null이다. */
    private PrDetail detail(UUID id, String prNo) {
        try {
            return erp.pr(access.erpToken(false), prNo).data();
        } catch (RuntimeException e) {
            logFailure("A-03", id, e);
            return null;
        }
    }

    static String buyer(PrDetail detail, String prNo) {
        return detail != null
                        && detail.prNo() != null
                        && detail.prNo().equals(prNo)
                        && present(detail.buyerEmpNo())
                ? detail.buyerEmpNo()
                : null;
    }

    private void registered(
            UUID id,
            String requester,
            UUID executionId,
            String prNo,
            String buyerEmpNo,
            List<Line> lines,
            Map<Integer, String> refs) {
        tx.executeWithoutResult(status -> {
            Request request = owned(id, requester, true);
            if (pending(request, executionId) == null) {
                return;
            }
            jdbc.sql(
                            """
                            UPDATE venfit.purchase_request SET erp_pr_no = ?, erp_scope = ?, status = 'REGISTERED',
                                buyer_emp_no = COALESCE(?, buyer_emp_no),
                                wait_kind = NULL, wait_reason = NULL, updated_at = now()
                            WHERE tenant_id = ? AND purchase_request_id = ?
                            """)
                    .params(prNo, siteCode, buyerEmpNo, access.tenantId(), id)
                    .update();
            for (Line line : lines) {
                jdbc.sql(
                                """
                                UPDATE venfit.purchase_request_line SET erp_line_ref = ?, line_status = 'REGISTERED', updated_at = now()
                                WHERE tenant_id = ? AND purchase_request_id = ? AND purchase_request_line_id = ?
                                """)
                        .params(refs.get(line.number()), access.tenantId(), id, line.id())
                        .update();
                records.add(
                        "PR_REGISTERED",
                        "USER",
                        requester,
                        line.id(),
                        "PURCHASE_REQUEST",
                        id,
                        Map.of("erp_pr_no", prNo));
            }
            queueRegistered(request, prNo, lines, executionId, requester);
            executions.finish(executionId, ExecutionStatus.SUCCEEDED, prNo, null);
        });
    }

    private void queueRegistered(
            Request request, String prNo, List<Line> lines, UUID executionId, String requester) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("purchaseRequestId", request.purchaseRequestId());
        payload.put("erpPrNo", prNo);
        payload.put("erpSystem", erpSystem);
        payload.put("purchaseRequestLineIds", lines.stream().map(Line::id).toList());
        // VDF 어댑터 응답에는 ERP 등록 시각이 없어 확인 시각과 구분한다.
        payload.put("registeredAt", request.registeredAt());
        var event = new LinkedHashMap<String, Object>();
        event.put("eventId", executionId);
        event.put("type", "pr.registered");
        event.put("occurredAt", OffsetDateTime.now(ZoneOffset.UTC));
        event.put("source", "backend");
        event.put("traceId", MDC.get("trace_id"));
        event.put("payload", payload);
        tasks.enqueue(
                new TaskCommand(
                        "OUTBOX",
                        executionId.toString(),
                        "PUBLISH",
                        lines.getFirst().id(),
                        requester,
                        event));
    }

    private void resultUnknown(UUID id, String requester, UUID executionId) {
        settle(
                id,
                requester,
                executionId,
                "RESULT_WAIT",
                "EXTERNAL_RESULT",
                ExecutionStatus.UNKNOWN,
                null);
    }

    private void notRegistered(
            UUID id,
            String requester,
            UUID executionId,
            ExecutionStatus result,
            String waitKind,
            ApiException e) {
        settle(
                id,
                requester,
                executionId,
                "CORRECTION_WAIT",
                waitKind,
                result,
                Map.of("rejectReason", e.getMessage()));
    }

    private void settle(
            UUID id,
            String requester,
            UUID executionId,
            String state,
            String waitKind,
            ExecutionStatus result,
            Map<String, Object> detail) {
        tx.executeWithoutResult(status -> {
            Request request = owned(id, requester, true);
            Check pending = pending(request, executionId);
            // 재전송을 시작한 뒤에는 원 제출의 거절만으로 미처리를 확정할 수 없다.
            if (pending == null || pending.retryCount() > 0) {
                return;
            }
            boolean cancelled = request.cancelRequested() && "CORRECTION_WAIT".equals(state);
            jdbc.sql(
                            """
                            UPDATE venfit.purchase_request SET status = ?, wait_kind = ?,
                                cancelled_at = CASE WHEN ? THEN now() ELSE cancelled_at END, updated_at = now()
                            WHERE tenant_id = ? AND purchase_request_id = ?
                            """)
                    .params(
                            cancelled ? "CANCELLED" : state,
                            cancelled ? null : waitKind,
                            cancelled,
                            access.tenantId(),
                            id)
                    .update();
            if (cancelled) {
                recordCancel(request, requester, "CANCELLED", "CANCELLED", null);
            }
            executions.finish(executionId, result, null, detail);
        });
    }

    /** ERP가 인증에서 거절해 처리하지 않은 제출은 고칠 내용이 없으므로 새 요청 키로 다시 받는다. */
    private boolean submittable(Request request) {
        if ("CONFIRM_WAIT".equals(request.status())) {
            return true;
        }
        Check check = "CORRECTION_WAIT".equals(request.status()) ? check(request) : null;
        return check != null && ExecutionStatus.NOT_PROCESSED.name().equals(check.status());
    }

    private Check pending(Request request, UUID executionId) {
        if (!List.of("SUBMITTING", "RESULT_WAIT").contains(request.status())) {
            return null;
        }
        Check check = check(request);
        return check != null
                        && executionId.equals(check.executionId())
                        && List.of("STARTED", "UNKNOWN").contains(check.status())
                ? check
                : null;
    }

    private Check check(Request request) {
        return jdbc.sql(
                        """
                        SELECT execution_id, status, result ->> 'rejectReason' AS reject_reason, last_checked_at, retry_count
                        FROM venfit.execution WHERE tenant_id = ? AND action = 'ERP_PR_CREATE'
                          AND target_type = 'PURCHASE_REQUEST' AND target_id = ? AND request_key = ?
                        """)
                .params(access.tenantId(), request.purchaseRequestId(), request.requestKey())
                .query(Check.class)
                .optional()
                .orElse(null);
    }

    /** abandoned는 서버가 꺼져 결과를 적지 못한 등록이다. ERP 호출은 5분 안에 끝난다. */
    private Request owned(UUID id, String requester, boolean lock) {
        return jdbc.sql(
                        """
                        SELECT purchase_request_id, status, version, request_key, confirmed_version, confirmed_hash, erp_pr_no, registered_at,
                            status = 'SUBMITTING' AND COALESCE(confirmed_at < now() - interval '5 minutes', false) AS abandoned,
                            cancel_requested_at IS NOT NULL AS cancel_requested
                        FROM venfit.purchase_request WHERE tenant_id = ? AND purchase_request_id = ? AND requester_emp_no = ?
                        """
                                + (lock ? " FOR UPDATE" : ""))
                .params(access.tenantId(), id, requester)
                .query(Request.class)
                .optional()
                .orElseThrow(RfqLines::notFound);
    }

    private List<Line> lines(UUID id, boolean lock) {
        return jdbc.sql(
                        """
                        SELECT purchase_request_line_id AS id, line_no AS number, line_status AS state, erp_item_code AS item_code,
                            item_name AS name, specs::text, erp_qty AS qty, erp_uom AS unit, requested_delivery_date AS desired_date,
                            array_to_string(COALESCE(missing_fields, '{}') || COALESCE(reconfirm_fields, '{}'), ',') AS unanswered
                        FROM venfit.purchase_request_line WHERE tenant_id = ? AND purchase_request_id = ? AND closed_at IS NULL ORDER BY line_no
                        """
                                + (lock ? " FOR UPDATE" : ""))
                .params(access.tenantId(), id)
                .query(Line.class)
                .list();
    }

    private String requester() {
        var user = access.currentUser();
        if (!user.roles().contains(Role.REQUESTER)) {
            throw new ApiException(ErrorCode.FORBIDDEN, "구매 요청자만 할 수 있습니다.");
        }
        return user.empNo();
    }

    private static ExecutionCommand command(UUID id, String key, String hash, String requester) {
        return new ExecutionCommand(
                ExecutionAction.ERP_PR_CREATE,
                ExecutionTargetType.PURCHASE_REQUEST,
                id,
                key,
                hash,
                null,
                requester);
    }

    private static Map<Integer, String> references(List<Line> expected, List<PrLine> actual) {
        if (actual == null || actual.size() != expected.size()) {
            return Map.of();
        }
        var refs = new HashMap<Integer, String>();
        for (PrLine line : actual) {
            if (line.lineNo() == null || !line.lineNo().matches("[0-9]{1,9}")) {
                return Map.of();
            }
            int number = Integer.parseInt(line.lineNo());
            if (refs.put(number, line.lineNo()) != null
                    || expected.stream()
                            .noneMatch(l ->
                                    l.number() == number && l.itemCode().equals(line.itemCode()))) {
                return Map.of();
            }
        }
        return refs;
    }

    /** 도담은 문서 상태를, VDF는 품목행 상태를 준다. VDF에서 행마다 다르면 하나로 말할 수 없어 null이다. */
    static String documentStatus(PrDetail detail) {
        if (present(detail.status())) {
            return detail.status();
        }
        if (detail.lines() == null) {
            return null;
        }
        var statuses =
                detail.lines().stream()
                        .filter(line -> !Boolean.TRUE.equals(line.deleted()))
                        .map(PrDetailLine::status)
                        .filter(PrSubmissions::present)
                        .distinct()
                        .toList();
        return statuses.size() == 1 ? statuses.getFirst() : null;
    }

    private static void logFailure(String api, UUID id, RuntimeException e) {
        log.warn(
                "ERP 구매요청 호출 실패 api={} purchaseRequestId={} error={}",
                api,
                id,
                e instanceof ApiException failure ? failure.code() : e.getClass().getSimpleName());
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }
}
