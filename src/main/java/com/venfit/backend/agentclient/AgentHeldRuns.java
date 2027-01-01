package com.venfit.backend.agentclient;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.HeldRuns;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** 멈춘 실행의 도구 호출은 ToolGuard가 막으므로 에이전트 연동이 꺼져 있거나 R-03이 실패해도 보류는 지켜진다. */
@Component
class AgentHeldRuns implements HeldRuns {

    // 보류 해제와 뒤늦은 보류 알림 모두 시작 시각을 지우기 전에 실행 시간을 합산한다.
    static final String RESUME_PAYLOAD =
            """
            COALESCE(t.payload, '{}'::jsonb) || '{"resume": true}' ||
                CASE WHEN t.started_at IS NOT NULL THEN jsonb_build_object(
                    'elapsedSeconds', COALESCE((t.payload ->> 'elapsedSeconds')::double precision, 0) +
                        GREATEST(0, extract(epoch FROM COALESCE(t.ended_at, now()) - t.started_at)))
                ELSE '{}'::jsonb END
            """;

    private final JdbcClient jdbc;
    private final Access access;
    private final ObjectProvider<AgentTasks> agent;

    AgentHeldRuns(JdbcClient jdbc, Access access, ObjectProvider<AgentTasks> agent) {
        this.jdbc = jdbc;
        this.access = access;
        this.agent = agent;
    }

    @Override
    public List<UUID> hold(UUID purchaseRequestId, UUID purchaseRequestLineId) {
        // 시작하는 중인 실행이 커밋될 때까지 기다려야 RUNNING으로 보인다
        jdbc.sql(
                        "SELECT t.task_run_id "
                                + inScope("'PENDING', 'RUNNING'")
                                + " FOR NO KEY UPDATE OF t")
                .param("tenant", access.tenantId())
                .param("request", purchaseRequestId)
                .param("line", purchaseRequestLineId)
                .param("tasks", AgentTasks.HOLDABLE)
                .query(UUID.class)
                .list();
        return jdbc.sql(
                        """
                        UPDATE venfit.task_run SET status = 'STOPPED', stop_reason = 'BUYER_HOLD', ended_at = now(), updated_at = now()
                        WHERE task_run_id IN (SELECT t.task_run_id \
                        """
                                + inScope("'RUNNING'")
                                + ") RETURNING task_run_id")
                .param("tenant", access.tenantId())
                .param("request", purchaseRequestId)
                .param("line", purchaseRequestLineId)
                .param("tasks", AgentTasks.HOLDABLE)
                .query(UUID.class)
                .list();
    }

    @Override
    public void resume(UUID purchaseRequestId, UUID purchaseRequestLineId) {
        jdbc.sql(
                        """
                        UPDATE venfit.task_run t SET status = 'PENDING',
                            payload = %s,
                            attempt_count = 0,
                            stop_reason = NULL, started_at = NULL, ended_at = NULL, updated_at = now()
                        WHERE task_run_id IN (SELECT t.task_run_id \
                        """
                                        .formatted(RESUME_PAYLOAD)
                                + inScope("'STOPPED'")
                                + " AND t.stop_reason = 'BUYER_HOLD' AND l.closed_at IS NULL AND NOT "
                                + AgentTasks.HELD
                                + " AND NOT "
                                + AgentTasks.RESTARTED
                                + ")")
                .param("tenant", access.tenantId())
                .param("request", purchaseRequestId)
                .param("line", purchaseRequestLineId)
                .param("tasks", AgentTasks.HOLDABLE)
                .update();
    }

    @Override
    public void notifyHeld(List<UUID> taskRunIds) {
        agent.ifAvailable(tasks -> tasks.stop(taskRunIds));
    }

    private static String inScope(String statuses) {
        return """
        FROM venfit.task_run t
        JOIN venfit.purchase_request_line l USING (tenant_id, purchase_request_line_id)
        JOIN venfit.purchase_request p ON p.tenant_id = t.tenant_id AND p.purchase_request_id = l.purchase_request_id
        WHERE t.tenant_id = :tenant AND p.purchase_request_id = :request AND l.purchase_request_line_id = COALESCE(:line::uuid, l.purchase_request_line_id)
          AND t.task IN (:tasks) AND t.status IN (\
        """
                + statuses
                + ")";
    }
}
