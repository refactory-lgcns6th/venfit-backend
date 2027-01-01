package com.venfit.backend.agentclient;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 에이전트가 끝낸 실행의 결과를 남긴다. 이미 끝난 실행의 상태는 바꾸지 않는다. */
@Service
class RunFinishes {

    /** task_run.stop_reason의 값. */
    private static final Set<String> STOP_REASONS =
            Set.of(
                    "MODEL_CALL_LIMIT",
                    "TOKEN_LIMIT",
                    "COST_LIMIT",
                    "PR_BUDGET",
                    "TIME_LIMIT",
                    "REPEATED_CALL",
                    "VALIDATION_FAILED",
                    "TOOL_NOT_ALLOWED",
                    "BUYER_HOLD");

    private final JdbcClient jdbc;

    private final Access access;

    RunFinishes(JdbcClient jdbc, Access access) {
        this.jdbc = jdbc;
        this.access = access;
    }

    enum Status {
        DONE,
        FAILED,
        STOPPED
    }

    record Finished(UUID taskRunId, Status status) {}

    private record Ended(String status, String reason) {}

    @Transactional
    Finished finish(UUID taskRunId, Status status, String reason) {
        if (status == null) {
            throw invalid("status");
        }
        if (status == Status.DONE) {
            reason = null;
        } else if (reason == null
                || reason.isBlank()
                || status == Status.STOPPED && !STOP_REASONS.contains(reason)) {
            throw invalid("reason");
        } else {
            // 긴 오류 문장 때문에 실행이 RUNNING으로 남지 않게 거절하지 않고 자른다
            int length = reason.codePointCount(0, reason.length());
            reason = reason.substring(0, reason.offsetByCodePoints(0, Math.min(length, 500)));
        }
        if ("BUYER_HOLD".equals(reason) && status == Status.STOPPED) {
            return held(taskRunId);
        }
        if (status == Status.DONE) {
            // 아래에서 추천 완료를 품목행에 남긴다. 보류처럼 품목행, 실행 순서로 잠가야 서로 기다리지 않는다
            lockLine(jdbc, access.tenantId(), taskRunId);
        }
        int changed =
                jdbc.sql(
                                """
                                UPDATE venfit.task_run t SET status = :status,
                                    stop_reason = CASE WHEN :status = 'STOPPED' THEN :reason::text END,
                                    result = CASE WHEN :status = 'FAILED' THEN jsonb_build_object('reason', :reason::text) ELSE result END,
                                    started_at = COALESCE(started_at, now()), ended_at = now(), updated_at = now()
                                WHERE t.tenant_id = :tenant AND t.task_run_id = :id AND t.start_kind <> 'CHAT_TURN' -- 채팅은 R-01의 응답으로 끝난다
                                  -- 보류와 엇갈려 완료한 실행은 여기서 끝낸다. 실패는 보류로 도구가 막혀 난 것일 수 있어 받지 않고 재개를 기다린다
                                  AND (t.status = 'RUNNING' OR (:status = 'DONE' AND ((t.status = 'STOPPED' AND t.stop_reason = 'BUYER_HOLD') OR (t.status = 'PENDING' AND t.payload -> 'resume' = 'true'))))
                                  AND NOT \
                                """
                                        + AgentTasks.RESTARTED)
                        .param("status", status.name())
                        .param("reason", reason)
                        .param("tenant", access.tenantId())
                        .param("id", taskRunId)
                        .update();
        if (changed == 1) {
            cleanUp(jdbc, taskRunId);
        } else if (!new Ended(status.name(), reason).equals(ended(taskRunId))) {
            throw notEnded();
        }
        return new Finished(taskRunId, status);
    }

    /** 보류로 멈췄다는 알림. 이어서 할 실행이라 정리하지 않고, 이미 재개했으면 다시 대기시킨다. R-02는 실행 중인 것을 새로 시작하지 않는다. */
    private Finished held(UUID taskRunId) {
        int changed =
                jdbc.sql(
                                """
                                UPDATE venfit.task_run t SET status = CASE WHEN h.held THEN 'STOPPED' ELSE 'PENDING' END, stop_reason = CASE WHEN h.held THEN 'BUYER_HOLD' END,
                                    ended_at = CASE WHEN h.held THEN now() END, started_at = CASE WHEN h.held THEN COALESCE(t.started_at, now()) END,
                                    payload = CASE WHEN h.held THEN t.payload ELSE t.payload || '{"resume": true}' END, updated_at = now()
                                FROM (SELECT l.purchase_request_line_id, \
                                """
                                        + AgentTasks.HELD
                                        + """
                                         AS held FROM venfit.purchase_request_line l JOIN venfit.purchase_request p USING (purchase_request_id)) h
                                        WHERE t.tenant_id = :tenant AND t.task_run_id = :id AND t.status = 'RUNNING' AND t.task IN (:tasks)
                                          AND h.purchase_request_line_id = t.purchase_request_line_id
                                          AND NOT \
                                        """
                                        + AgentTasks.RESTARTED)
                        .param("tenant", access.tenantId())
                        .param("id", taskRunId)
                        .param("tasks", AgentTasks.HOLDABLE)
                        .update();
        if (changed == 0 && !alreadyHeld(taskRunId)) {
            throw notEnded();
        }
        return new Finished(taskRunId, Status.STOPPED);
    }

    /** 이미 보류로 멈췄거나 재개를 기다리는지. 재개를 기다리는 행을 고치면 동시에 온 재개가 놓칠 수 있어 읽기만 한다. */
    private boolean alreadyHeld(UUID taskRunId) {
        return jdbc.sql(
                        """
                        SELECT EXISTS (SELECT 1 FROM venfit.task_run WHERE tenant_id = ? AND task_run_id = ?
                                       AND ((status = 'STOPPED' AND stop_reason = 'BUYER_HOLD') OR (status = 'PENDING' AND payload -> 'resume' = 'true')))\
                        """)
                .params(access.tenantId(), taskRunId)
                .query(Boolean.class)
                .single();
    }

    private static ApiException notEnded() {
        return new ApiException(ErrorCode.ACTION_NOT_ALLOWED, "끝낼 수 있는 실행이 아닙니다.");
    }

    private Ended ended(UUID taskRunId) {
        // 백엔드가 마감한 실행은 사유가 같은 종료 알림도 재전송으로 보지 않는다.
        return jdbc.sql(
                        """
                        SELECT status, CASE status WHEN 'STOPPED' THEN stop_reason WHEN 'FAILED' THEN result ->> 'reason' END AS reason
                        FROM venfit.task_run WHERE tenant_id = ? AND task_run_id = ?
                          AND (result -> 'timedOut') IS DISTINCT FROM 'true'::jsonb
                        """)
                .params(access.tenantId(), taskRunId)
                .query(Ended.class)
                .optional()
                .orElseThrow(RunFinishes::notEnded);
    }

    static void lockLine(JdbcClient jdbc, UUID tenant, UUID taskRunId) {
        jdbc.sql(
                        "SELECT 1 FROM venfit.purchase_request_line l JOIN venfit.task_run t USING (tenant_id, purchase_request_line_id) WHERE t.tenant_id = ? AND t.task_run_id = ? FOR NO KEY UPDATE OF l")
                .params(tenant, taskRunId)
                .query(Integer.class)
                .list();
    }

    /**
     * 실행이 끝난 뒤 함께 닫을 것. T-13은 업체마다 저장할 뿐이라 추천이 끝났다는 것은 여기서 남기고 담당 구매자에게 알린다(E-03). 업무 기록은 진행 단계의
     * 근거라서 알림을 보낼 수 없는 품목행에도 남긴다.
     */
    static void cleanUp(JdbcClient jdbc, UUID taskRunId) {
        jdbc.sql(
                        """
                        WITH ended AS (
                        UPDATE venfit.eval_run e SET status = t.status, stop_reason = t.stop_reason, completed_at = now(), updated_at = now(),
                            result = CASE WHEN t.status <> 'DONE' THEN e.result WHEN c.recommended THEN 'RECOMMENDED' ELSE 'NONE' END,
                            -- shortcut: 후보가 모두 제외된 이유는 정하지 않는다. 여러 이유가 섞일 때의 기준이 정해지면 채운다
                            none_reason = CASE WHEN t.status = 'DONE' AND c.total = 0 THEN 'NO_CANDIDATE' ELSE e.none_reason END
                        FROM venfit.task_run t CROSS JOIN LATERAL (
                            SELECT count(*) AS total, COALESCE(bool_or(k.status = 'RECOMMENDABLE'), false) AS recommended
                            FROM venfit.eval_candidate k WHERE k.eval_run_id = (t.payload ->> 'evalRunId')::uuid) c
                        WHERE t.task_run_id = ? AND t.task IN ('VENDOR_RECOMMEND', 'RECOMMEND_RERUN', 'EVIDENCE_COLLECT')
                          AND e.tenant_id = t.tenant_id AND e.eval_run_id = (t.payload ->> 'evalRunId')::uuid
                          AND e.status NOT IN ('DONE', 'FAILED', 'STOPPED')
                        RETURNING e.tenant_id, e.eval_run_id, e.purchase_request_line_id, e.status, e.result, t.task_run_id),
                        recorded AS (
                        INSERT INTO venfit.work_record (tenant_id, purchase_request_id, purchase_request_line_id, kind, actor_kind, actor, task_run_id,
                                                        target_type, target_id, detail)
                        SELECT e.tenant_id, l.purchase_request_id, e.purchase_request_line_id, 'RECOMMEND_DONE', 'AGENT', 'run.finish', e.task_run_id,
                            'EVAL_RUN', e.eval_run_id,
                            jsonb_strip_nulls(jsonb_build_object('eval_run_id', e.eval_run_id,
                                'vendor_ids', (SELECT COALESCE(jsonb_agg(k.vendor_id ORDER BY k.rank, k.vendor_id), '[]') FROM venfit.eval_candidate k
                                    WHERE k.eval_run_id = e.eval_run_id AND k.status = 'RECOMMENDABLE' AND k.shown_round IS NOT NULL),
                                'round', (SELECT j.round FROM venfit.eval_judgment j JOIN venfit.eval_candidate k ON k.eval_candidate_id = j.eval_candidate_id
                                    WHERE k.eval_run_id = e.eval_run_id ORDER BY array_position(ARRAY['CODE', 'FIRST', 'REJUDGE'], j.round) DESC LIMIT 1)))
                        FROM ended e
                        JOIN venfit.purchase_request_line l ON l.tenant_id = e.tenant_id AND l.purchase_request_line_id = e.purchase_request_line_id
                        WHERE e.status = 'DONE'),
                        recommended AS (
                        UPDATE venfit.purchase_request_line l SET recommended_at = now(), updated_at = now()
                        FROM ended e
                        WHERE e.status = 'DONE' AND l.tenant_id = e.tenant_id AND l.purchase_request_line_id = e.purchase_request_line_id
                          AND l.recommended_at IS NULL)
                        INSERT INTO venfit.notification (tenant_id, recipient_emp_no, kind, purchase_request_id, target_ref, message, status, event_id)
                        SELECT p.tenant_id, p.buyer_emp_no, 'RECOMMEND_DONE', p.purchase_request_id,
                            jsonb_build_object('purchaseRequestLineIds', jsonb_build_array(l.purchase_request_line_id)),
                            CASE WHEN e.status = 'FAILED' THEN '업체 추천에 실패했습니다.'
                                WHEN e.status = 'STOPPED' THEN '업체 추천이 중단됐습니다.'
                                WHEN e.result = 'NONE' THEN '업체 추천이 끝났지만 추천할 업체가 없습니다.'
                                ELSE '업체 추천이 끝났습니다.' END,
                            'PENDING', 'RECOMMEND_DONE/' || e.eval_run_id
                        FROM ended e
                        JOIN venfit.purchase_request_line l ON l.tenant_id = e.tenant_id AND l.purchase_request_line_id = e.purchase_request_line_id
                        JOIN venfit.purchase_request p ON p.tenant_id = l.tenant_id AND p.purchase_request_id = l.purchase_request_id
                        WHERE p.buyer_emp_no IS NOT NULL AND p.deleted_at IS NULL AND l.closed_at IS NULL
                        ON CONFLICT DO NOTHING
                        """)
                .param(taskRunId)
                .update();
        // 내용이 없는 독촉 초안이 남으면 다음 날 독촉을 만들지 못한다
        jdbc.sql(
                        """
                        UPDATE venfit.draft d SET status = 'CLOSED', updated_at = now()
                        FROM venfit.task_run t
                        WHERE t.task_run_id = ? AND t.task = 'REMINDER_DRAFT' AND d.tenant_id = t.tenant_id
                          AND jsonb_exists(t.payload -> 'rfqVendorIds', d.rfq_vendor_id::text)
                          AND d.kind = 'REMINDER_MAIL' AND d.status = 'WRITING' AND d.current_version_no = 0
                        """)
                .param(taskRunId)
                .update();
        // 한도 등으로 멈춘 견적 추출이 REVIEWING으로 남으면 같은 PDF를 다시 읽지 못한다
        jdbc.sql(
                        """
                        UPDATE venfit.quote q SET status = 'EXTRACT_FAILED',
                            convert_status = CASE WHEN q.md_raw_doc_id IS NULL THEN 'FAILED' ELSE q.convert_status END,
                            updated_at = clock_timestamp()
                        FROM venfit.task_run t
                        WHERE t.task_run_id = ? AND t.task = 'QUOTE_EXTRACT' AND t.status IN ('FAILED', 'STOPPED')
                          AND q.tenant_id = t.tenant_id AND q.quote_id = (t.payload ->> 'quoteId')::uuid
                          AND q.raw_doc_id = (t.payload ->> 'rawDocId')::uuid AND q.status = 'REVIEWING'
                        """)
                .param(taskRunId)
                .update();
        // 끝난 수집의 업체를 다른 실행이 10분을 기다리지 않고 조사하게 한다. T-10과 같은 순서로 잠근다
        jdbc.sql(
                        """
                        UPDATE venfit.vendor_refresh_lock v SET is_updating = false, owner_token = NULL, lease_until = NULL, updated_at = now()
                        WHERE v.vendor_id IN (
                            SELECT k.vendor_id FROM venfit.vendor_refresh_lock k
                            JOIN venfit.collection_call c ON c.tenant_id = k.tenant_id AND c.request_id = k.owner_token
                            JOIN venfit.task_run t ON t.tenant_id = c.tenant_id AND t.payload ->> 'evalRunId' = c.eval_run_id::text
                            WHERE t.task_run_id = ? AND t.task IN ('VENDOR_RECOMMEND', 'RECOMMEND_RERUN', 'EVIDENCE_COLLECT') AND k.lease_until > clock_timestamp()
                            ORDER BY k.vendor_id FOR UPDATE OF k)
                        """)
                .param(taskRunId)
                .update();
    }

    private static ApiException invalid(String field) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, "입력값을 확인해 주세요.", List.of(field));
    }
}
