package com.venfit.backend.handoff;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.Executions;
import com.venfit.backend.common.Page;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 외부 실행 이력 조회(U-117). result는 노출하지 않는다. */
@Service
public class ExecutionQueries {

    private static final Set<String> TARGET_TYPES =
            Arrays.stream(Executions.ExecutionTargetType.values())
                    .map(Enum::name)
                    .collect(Collectors.toUnmodifiableSet());
    private static final Set<String> STATUSES =
            Arrays.stream(Executions.ExecutionStatus.values())
                    .map(Enum::name)
                    .collect(Collectors.toUnmodifiableSet());

    private final JdbcClient jdbc;
    private final HandoffSupport support;
    private final TransactionTemplate readTx;

    ExecutionQueries(
            JdbcClient jdbc, HandoffSupport support, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.support = support;
        this.readTx = new TransactionTemplate(txManager);
        this.readTx.setReadOnly(true);
    }

    /** U-117: BUYER는 담당 구매요청의 실행만, ADMIN·OPERATOR는 고객사 전체 실행을 최신순으로 조회한다. */
    public Page<ExecutionItem> list(
            String targetType, UUID targetId, String status, UUID cursor, Integer limit) {
        CurrentUser user =
                support.requireAnyRole(
                        CurrentUser.Role.BUYER, CurrentUser.Role.ADMIN, CurrentUser.Role.OPERATOR);
        int pageSize = Page.limit(limit);

        String resolvedTargetType =
                (targetType == null || targetType.isBlank()) ? null : targetType.trim();
        if (resolvedTargetType != null && !TARGET_TYPES.contains(resolvedTargetType)) {
            throw new ApiException(
                    ErrorCode.INVALID_QUERY, "지원하지 않는 targetType입니다.", List.of("targetType"));
        }
        String resolvedStatus = (status == null || status.isBlank()) ? null : status.trim();
        if (resolvedStatus != null && !STATUSES.contains(resolvedStatus)) {
            throw new ApiException(
                    ErrorCode.INVALID_QUERY, "지원하지 않는 status입니다.", List.of("status"));
        }

        String buyerFilter = HandoffSupport.isOperatorOrAdmin(user) ? null : user.empNo();
        UUID tenantId = support.tenantId();

        return readTx.execute(s -> {
            List<ExecutionItem> rows =
                    jdbc.sql(
                                    """
                                    SELECT e.execution_id, e.action, e.request_key, e.target_type, e.target_id,
                                           e.status, e.approval_id, e.actor, e.external_ref, e.started_at, e.last_checked_at
                                    FROM venfit.execution e
                                    LEFT JOIN venfit.draft_version dv
                                           ON e.target_type = 'DRAFT_VERSION' AND dv.draft_version_id = e.target_id
                                    LEFT JOIN venfit.draft d ON d.draft_id = dv.draft_id
                                    LEFT JOIN venfit.rfq_vendor rv ON rv.rfq_vendor_id = d.rfq_vendor_id
                                    LEFT JOIN venfit.rfq r ON r.rfq_id = rv.rfq_id
                                    LEFT JOIN venfit.purchase_request_line prl
                                           ON prl.purchase_request_line_id = COALESCE(d.purchase_request_line_id, r.purchase_request_line_id)
                                    LEFT JOIN venfit.purchase_request pr
                                           ON pr.purchase_request_id = CASE
                                               WHEN e.target_type = 'PURCHASE_REQUEST' THEN e.target_id
                                               ELSE prl.purchase_request_id
                                           END
                                    WHERE e.tenant_id = ?
                                      AND (?::text IS NULL OR pr.buyer_emp_no = ?)
                                      AND (?::text IS NULL OR e.target_type = ?)
                                      AND (?::uuid IS NULL OR e.target_id = ?)
                                      AND (?::text IS NULL OR e.status = ?)
                                      AND (?::uuid IS NULL OR (e.created_at, e.execution_id) < (
                                          SELECT created_at, execution_id
                                          FROM venfit.execution
                                          WHERE execution_id = ? AND tenant_id = ?
                                      ))
                                    ORDER BY e.created_at DESC, e.execution_id DESC
                                    LIMIT ?\
                                    """)
                            .params(
                                    tenantId,
                                    buyerFilter,
                                    buyerFilter,
                                    resolvedTargetType,
                                    resolvedTargetType,
                                    targetId,
                                    targetId,
                                    resolvedStatus,
                                    resolvedStatus,
                                    cursor,
                                    cursor,
                                    tenantId,
                                    pageSize + 1)
                            .query((rs, i) ->
                                    new ExecutionItem(
                                            rs.getObject("execution_id", UUID.class),
                                            rs.getString("action"),
                                            rs.getString("request_key"),
                                            rs.getString("target_type"),
                                            rs.getObject("target_id", UUID.class),
                                            rs.getString("status"),
                                            rs.getObject("approval_id", UUID.class),
                                            rs.getString("actor"),
                                            rs.getString("external_ref"),
                                            rs.getObject("started_at", OffsetDateTime.class),
                                            rs.getObject("last_checked_at", OffsetDateTime.class)))
                            .list();
            return Page.of(rows, pageSize, ExecutionItem::executionId);
        });
    }

    public record ExecutionItem(
            UUID executionId,
            String action,
            String requestKey,
            String targetType,
            UUID targetId,
            String status,
            UUID approvalId,
            String actor,
            String externalRef,
            OffsetDateTime startedAt,
            OffsetDateTime lastCheckedAt) {}
}
