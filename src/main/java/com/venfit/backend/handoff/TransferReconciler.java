package com.venfit.backend.handoff;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.erpclient.ErpClient;
import com.venfit.backend.handoff.HandoffSupport.LineInfo;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** ERP 견적 접수 확인(A-09 대사) 및 선택적 배경 폴링. 쓰기 토큰은 절대 쓰지 않는다. */
@Service
public class TransferReconciler {

    private static final Logger log = LoggerFactory.getLogger(TransferReconciler.class);

    private final JdbcClient jdbc;
    private final Access access;
    private final ErpClient erp;
    private final HandoffSupport support;
    private final Handoffs handoffs;
    private final TransactionTemplate tx;

    TransferReconciler(
            JdbcClient jdbc,
            Access access,
            ErpClient erp,
            HandoffSupport support,
            Handoffs handoffs,
            PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.access = access;
        this.erp = erp;
        this.support = support;
        this.handoffs = handoffs;
        this.tx = new TransactionTemplate(txManager);
    }

    /** 대상 행(UNKNOWN, matched 미확인 RECEIVED, 5분 경과 STARTED의 PENDING)을 A-09로 대조한다. */
    public void reconcile(UUID draftId) {
        UUID tenantId = support.tenantId();
        ReconcileScope scope = tx.execute(s -> loadScope(draftId, tenantId));
        if (scope == null || scope.targets().isEmpty()) {
            return;
        }

        // 사람이 없는 조회이므로 조회 전용 토큰만 쓴다. 쓰기 토큰은 절대 쓰지 않는다.
        String readToken = access.erpReadToken();
        List<String> keys = scope.targets().stream().map(t -> t.receiptId().toString()).toList();
        List<ErpClient.Submission> submissions = fetchSubmissions(readToken, keys);

        tx.executeWithoutResult(s -> applySubmissions(scope, submissions, tenantId));
    }

    private List<ErpClient.Submission> fetchSubmissions(String readToken, List<String> keys) {
        try {
            var res = erp.submissions(readToken, keys);
            return (res == null || res.data() == null || res.data().results() == null)
                    ? List.of()
                    : res.data().results();
        } catch (ApiException e) {
            if (e.code() == ErrorCode.ERP_UNAVAILABLE) {
                throw e;
            }
            throw new ApiException(ErrorCode.ERP_UNAVAILABLE, "ERP 접수 상태 조회에 실패했습니다.");
        } catch (RuntimeException e) {
            throw new ApiException(ErrorCode.ERP_UNAVAILABLE, "ERP 접수 상태 조회에 실패했습니다.");
        }
    }

    /** 배경 실행 대상 행을 SKIP LOCKED + 30초 리스로 선점해 트랜잭션 밖에서 A-09를 부르고 결과를 반영한다. */
    void reconcilePending() {
        UUID tenantId = support.tenantId();
        List<ReconcileScope> scopes = tx.execute(s -> claimPendingScopes(tenantId));
        if (scopes == null || scopes.isEmpty()) {
            return;
        }
        String readToken = access.erpReadToken();
        for (ReconcileScope scope : scopes) {
            try {
                List<String> keys =
                        scope.targets().stream().map(t -> t.receiptId().toString()).toList();
                List<ErpClient.Submission> submissions = fetchSubmissions(readToken, keys);
                tx.executeWithoutResult(s -> applySubmissions(scope, submissions, tenantId));
            } catch (RuntimeException e) {
                log.warn(
                        "ERP 접수 확인을 못 했다. draftId={} 원인={}",
                        scope.meta().draftId(),
                        e.getClass().getSimpleName());
            }
        }
    }

    private List<ReconcileScope> claimPendingScopes(UUID tenantId) {
        List<ClaimedRow> rows =
                jdbc.sql(
                                """
                                SELECT d.draft_id, d.purchase_request_line_id, dv.draft_version_id, dv.content::text AS content,
                                       r.handoff_receipt_id, r.rfq_vendor_id, r.execution_id, r.status, r.matched
                                FROM venfit.handoff_receipt r
                                JOIN venfit.draft_version dv ON dv.draft_version_id = r.draft_version_id
                                JOIN venfit.draft d ON d.draft_id = dv.draft_id AND d.current_version_no = dv.version_no
                                JOIN venfit.execution e ON e.execution_id = r.execution_id
                                WHERE d.tenant_id = ? AND d.kind = 'ERP_TRANSFER'
                                  AND d.status IN ('EXECUTING', 'PARTIAL', 'CORRECTION_WAIT')
                                  AND (
                                      r.status = 'UNKNOWN'
                                      OR (r.status = 'RECEIVED' AND r.matched IS NULL)
                                      OR (r.status = 'PENDING' AND e.status = 'STARTED' AND e.started_at <= now() - interval '5 minutes')
                                  )
                                  AND r.updated_at <= now() - interval '30 seconds'
                                ORDER BY d.draft_id, r.handoff_receipt_id
                                FOR UPDATE OF r SKIP LOCKED\
                                """)
                        .param(tenantId)
                        .query((rs, i) ->
                                new ClaimedRow(
                                        rs.getObject("draft_id", UUID.class),
                                        rs.getObject("purchase_request_line_id", UUID.class),
                                        rs.getObject("draft_version_id", UUID.class),
                                        rs.getString("content"),
                                        rs.getObject("handoff_receipt_id", UUID.class),
                                        rs.getObject("rfq_vendor_id", UUID.class),
                                        rs.getObject("execution_id", UUID.class),
                                        rs.getString("status"),
                                        rs.getObject("matched", Boolean.class)))
                        .list();
        if (rows.isEmpty()) {
            return List.of();
        }
        UUID[] claimedIds = rows.stream().map(ClaimedRow::receiptId).toArray(UUID[]::new);
        // 화면에 보이는 마지막 확인 시각은 조회에 성공했을 때만 쓴다.
        jdbc.sql(
                        "UPDATE venfit.handoff_receipt SET updated_at = now() WHERE handoff_receipt_id = ANY(?)")
                .param(claimedIds)
                .update();

        Map<UUID, DraftMeta> metas = new LinkedHashMap<>();
        Map<UUID, List<TargetReceipt>> grouped = new LinkedHashMap<>();
        for (ClaimedRow row : rows) {
            metas.computeIfAbsent(
                    row.draftId(),
                    id ->
                            new DraftMeta(
                                    row.draftId(),
                                    row.lineId(),
                                    row.draftVersionId(),
                                    row.contentJson()));
            grouped.computeIfAbsent(row.draftId(), id -> new ArrayList<>())
                    .add(
                            new TargetReceipt(
                                    row.receiptId(),
                                    row.rfqVendorId(),
                                    row.executionId(),
                                    row.status(),
                                    row.matched()));
        }
        List<ReconcileScope> scopes = new ArrayList<>(grouped.size());
        for (Map.Entry<UUID, List<TargetReceipt>> entry : grouped.entrySet()) {
            scopes.add(new ReconcileScope(metas.get(entry.getKey()), entry.getValue()));
        }
        return scopes;
    }

    private ReconcileScope loadScope(UUID draftId, UUID tenantId) {
        DraftMeta meta =
                jdbc.sql(
                                """
                                SELECT d.draft_id, d.purchase_request_line_id, dv.draft_version_id, dv.content::text AS content
                                FROM venfit.draft d
                                JOIN venfit.draft_version dv ON dv.draft_id = d.draft_id AND dv.version_no = d.current_version_no
                                WHERE d.draft_id = ? AND d.tenant_id = ? AND d.kind = 'ERP_TRANSFER'\
                                """)
                        .params(draftId, tenantId)
                        .query((rs, i) ->
                                new DraftMeta(
                                        rs.getObject("draft_id", UUID.class),
                                        rs.getObject("purchase_request_line_id", UUID.class),
                                        rs.getObject("draft_version_id", UUID.class),
                                        rs.getString("content")))
                        .optional()
                        .orElse(null);
        if (meta == null) {
            return null;
        }

        List<TargetReceipt> targets =
                jdbc.sql(
                                """
                                SELECT r.handoff_receipt_id, r.rfq_vendor_id, r.execution_id, r.status, r.matched
                                FROM venfit.handoff_receipt r
                                JOIN venfit.execution e ON e.execution_id = r.execution_id
                                WHERE r.draft_version_id = ?
                                  AND (
                                      r.status = 'UNKNOWN'
                                      OR (r.status = 'RECEIVED' AND r.matched IS NULL)
                                      OR (r.status = 'PENDING' AND e.status = 'STARTED' AND e.started_at <= now() - interval '5 minutes')
                                  )\
                                """)
                        .param(meta.draftVersionId())
                        .query((rs, i) ->
                                new TargetReceipt(
                                        rs.getObject("handoff_receipt_id", UUID.class),
                                        rs.getObject("rfq_vendor_id", UUID.class),
                                        rs.getObject("execution_id", UUID.class),
                                        rs.getString("status"),
                                        rs.getObject("matched", Boolean.class)))
                        .list();

        return new ReconcileScope(meta, targets);
    }

    private void applySubmissions(
            ReconcileScope scope, List<ErpClient.Submission> submissions, UUID tenantId) {
        UUID draftId = scope.meta().draftId();
        support.serialize("erp-transfer-reconcile/" + draftId);
        support.lockLineOf(draftId, null);
        jdbc.sql("SELECT 1 FROM venfit.draft WHERE draft_id = ? AND tenant_id = ? FOR UPDATE")
                .params(draftId, tenantId)
                .query(Integer.class)
                .single();

        Map<String, ErpClient.Submission> byKey = new LinkedHashMap<>();
        for (ErpClient.Submission sub : submissions) {
            byKey.put(HandoffSupport.normalizeKey(sub.transferKey()), sub);
        }

        Map<UUID, Map<String, Object>> approvedByVendor =
                indexApprovedQuotes(scope.meta().contentJson());
        UUID executionId = null;

        for (TargetReceipt target : scope.targets()) {
            executionId = target.executionId();
            CurrentReceipt cur =
                    jdbc.sql(
                                    """
                                    SELECT status, matched FROM venfit.handoff_receipt WHERE handoff_receipt_id = ? FOR UPDATE\
                                    """)
                            .param(target.receiptId())
                            .query((rs, i) ->
                                    new CurrentReceipt(
                                            rs.getString("status"),
                                            rs.getObject("matched", Boolean.class)))
                            .single();

            // 이미 확정된 행(검증 완료 RECEIVED, REJECTED, FAILED)은 되돌리지 않는다.
            if ("REJECTED".equals(cur.status())
                    || "FAILED".equals(cur.status())
                    || ("RECEIVED".equals(cur.status()) && cur.matched() != null)) {
                continue;
            }

            ErpClient.Submission sub =
                    byKey.get(HandoffSupport.normalizeKey(target.receiptId().toString()));
            if (sub == null || "NOT_FOUND".equals(sub.status())) {
                // NOT_FOUND만으로 성공·거절·미처리를 단정하지 않고 UNKNOWN 유지(이미 RECEIVED면 유지).
                if ("PENDING".equals(cur.status()) || "UNKNOWN".equals(cur.status())) {
                    jdbc.sql(
                                    """
                                    UPDATE venfit.handoff_receipt
                                    SET status = 'UNKNOWN', last_checked_at = now(), updated_at = now()
                                    WHERE handoff_receipt_id = ?\
                                    """)
                            .param(target.receiptId())
                            .update();
                } else {
                    jdbc.sql(
                                    "UPDATE venfit.handoff_receipt SET last_checked_at = now(), updated_at = now() WHERE handoff_receipt_id = ?")
                            .param(target.receiptId())
                            .update();
                }
                continue;
            }

            if ("RECEIVED".equals(sub.status())) {
                Map<String, Object> approved = approvedByVendor.get(target.rfqVendorId());
                boolean matched = contentMatches(approved, sub.content());
                jdbc.sql(
                                """
                                UPDATE venfit.handoff_receipt
                                SET status = 'RECEIVED',
                                    receipt_no = COALESCE(?, receipt_no),
                                    erp_revision = COALESCE(?, erp_revision),
                                    matched = ?,
                                    last_checked_at = now(),
                                    updated_at = now()
                                WHERE handoff_receipt_id = ?\
                                """)
                        .params(sub.receiptNo(), sub.revision(), matched, target.receiptId())
                        .update();
            } else if ("REJECTED".equals(sub.status())) {
                jdbc.sql(
                                """
                                UPDATE venfit.handoff_receipt
                                SET status = 'REJECTED',
                                    reject_reason = ?,
                                    last_checked_at = now(),
                                    updated_at = now()
                                WHERE handoff_receipt_id = ?\
                                """)
                        .params(sub.rejectReason(), target.receiptId())
                        .update();
            }
        }

        LineInfo line = support.findLine(scope.meta().lineId(), null);
        handoffs.rollupStatuses(
                draftId, scope.meta().draftVersionId(), executionId, line, tenantId);
    }

    private Map<UUID, Map<String, Object>> indexApprovedQuotes(String contentJson) {
        Map<String, Object> content = support.parseMap(contentJson);
        Map<UUID, Map<String, Object>> map = new LinkedHashMap<>();
        if (content.get("quotes") instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> raw) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    for (Map.Entry<?, ?> e : raw.entrySet()) {
                        if (e.getKey() != null) {
                            copy.put(e.getKey().toString(), e.getValue());
                        }
                    }
                    map.put(UUID.fromString(copy.get("rfqVendorId").toString()), copy);
                }
            }
        }
        return map;
    }

    /** 승인본과 A-09 content를 대조한다(핵심 필드는 엄격 대조, 선택 메타 필드는 양쪽 모두 값이 있을 때만 대조). */
    static boolean contentMatches(Map<String, Object> approved, Object receivedObj) {
        if (approved == null || !(receivedObj instanceof Map<?, ?> received)) {
            return false;
        }
        if (!Objects.equals(
                HandoffSupport.str(approved.get("supplierCode")),
                HandoffSupport.str(received.get("supplierCode")))) {
            return false;
        }
        if (!Objects.equals(
                HandoffSupport.str(approved.get("lineNo")),
                HandoffSupport.str(received.get("lineNo")))) {
            return false;
        }
        String approvedRfq = HandoffSupport.str(approved.get("rfqNo"));
        if (approvedRfq != null
                && !Objects.equals(approvedRfq, HandoffSupport.str(received.get("rfqNo")))) {
            return false;
        }
        if (!sameDecimal(approved.get("qty"), received.get("qty"))) {
            return false;
        }
        String approvedUom = HandoffSupport.str(approved.get("uom"));
        String receivedUom = HandoffSupport.str(received.get("uom"));
        if (approvedUom == null
                || receivedUom == null
                || !approvedUom.equalsIgnoreCase(receivedUom)) {
            return false;
        }
        if (!sameDecimal(approved.get("finalAmount"), received.get("finalAmount"))) {
            return false;
        }
        LocalDate approvedDeliveryDate = HandoffSupport.parseDate(approved.get("deliveryDate"));
        if (approvedDeliveryDate != null) {
            try {
                if (!approvedDeliveryDate.equals(
                        HandoffSupport.parseDate(received.get("deliveryDate")))) {
                    return false;
                }
            } catch (RuntimeException e) {
                return false;
            }
        } else {
            Integer approvedLeadDays = HandoffSupport.parseInt(approved.get("leadTimeDays"));
            if (approvedLeadDays != null) {
                try {
                    if (!approvedLeadDays.equals(
                            HandoffSupport.parseInt(received.get("leadTimeDays")))) {
                        return false;
                    }
                } catch (RuntimeException e) {
                    return false;
                }
            }
        }
        if (!optionalDecimalMatches(approved.get("unitPrice"), received.get("unitPrice"))) {
            return false;
        }
        if (!optionalStringMatches(approved.get("vendorQuoteNo"), received.get("vendorQuoteNo"))) {
            return false;
        }
        return optionalDateMatches(approved.get("validUntil"), received.get("validUntil"));
    }

    private static boolean optionalDecimalMatches(Object a, Object b) {
        String sa = trimmed(a);
        String sb = trimmed(b);
        return sa == null || sb == null || sameDecimal(sa, sb);
    }

    private static boolean optionalStringMatches(Object a, Object b) {
        String sa = trimmed(a);
        String sb = trimmed(b);
        return sa == null || sb == null || sa.equals(sb);
    }

    private static boolean optionalDateMatches(Object a, Object b) {
        String sa = trimmed(a);
        String sb = trimmed(b);
        if (sa == null || sb == null) {
            return true;
        }
        try {
            return Objects.equals(HandoffSupport.parseDate(sa), HandoffSupport.parseDate(sb));
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static String trimmed(Object o) {
        String s = HandoffSupport.str(o);
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    private static boolean sameDecimal(Object a, Object b) {
        try {
            BigDecimal da = HandoffSupport.parseDecimal(a);
            BigDecimal db = HandoffSupport.parseDecimal(b);
            return da != null && db != null && da.compareTo(db) == 0;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private record ClaimedRow(
            UUID draftId,
            UUID lineId,
            UUID draftVersionId,
            String contentJson,
            UUID receiptId,
            UUID rfqVendorId,
            UUID executionId,
            String status,
            Boolean matched) {}

    private record DraftMeta(UUID draftId, UUID lineId, UUID draftVersionId, String contentJson) {}

    private record TargetReceipt(
            UUID receiptId, UUID rfqVendorId, UUID executionId, String status, Boolean matched) {}

    private record ReconcileScope(DraftMeta meta, List<TargetReceipt> targets) {}

    private record CurrentReceipt(String status, Boolean matched) {}

    @Configuration
    @EnableScheduling
    @ConditionalOnProperty(name = "venfit.handoff.poll-enabled", havingValue = "true")
    static class HandoffPollingConfig {

        private final TransferReconciler reconciler;

        HandoffPollingConfig(TransferReconciler reconciler) {
            this.reconciler = reconciler;
        }

        @Scheduled(fixedDelayString = "${venfit.handoff.poll-delay-ms:60000}")
        void poll() {
            reconciler.reconcilePending();
        }
    }
}
