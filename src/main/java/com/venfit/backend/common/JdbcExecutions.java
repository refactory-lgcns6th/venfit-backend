package com.venfit.backend.common;

import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
class JdbcExecutions implements Executions {

    private final JdbcClient jdbc;

    private final Access access;

    private final JsonMapper json;

    JdbcExecutions(JdbcClient jdbc, Access access, JsonMapper json) {
        this.jdbc = jdbc;
        this.access = access;
        this.json = json;
    }

    /** 같은 요청이 동시에 오면 INSERT가 먼저 온 쪽의 커밋을 기다리므로 한 건만 생기고, 늦은 쪽은 그 행을 읽는다. */
    @Override
    public ExecutionResult start(ExecutionCommand c) {
        int inserted =
                jdbc.sql(
                                """
                                INSERT INTO venfit.execution (tenant_id, action, target_type, target_id, request_key, payload_hash, approval_id, status, started_at, actor)
                                VALUES (?, ?, ?, ?, ?, ?, ?, 'STARTED', now(), ?) ON CONFLICT DO NOTHING\
                                """)
                        .params(
                                access.tenantId(),
                                c.action().name(),
                                c.targetType().name(),
                                c.targetId(),
                                c.requestKey(),
                                c.payloadHash(),
                                c.approvalId(),
                                c.actor())
                        .update();
        return jdbc.sql(
                        """
                        SELECT execution_id, status, external_ref, payload_hash FROM venfit.execution
                        WHERE tenant_id = ? AND action = ? AND target_type = ? AND target_id = ? AND request_key = ?\
                        """)
                .params(
                        access.tenantId(),
                        c.action().name(),
                        c.targetType().name(),
                        c.targetId(),
                        c.requestKey())
                .query((rs, i) -> {
                    if (!rs.getString("payload_hash").equals(c.payloadHash())) {
                        throw new ApiException(
                                ErrorCode.IDEMPOTENCY_CONFLICT, "같은 요청 키로 다른 내용이 실행되었습니다.");
                    }
                    return new ExecutionResult(
                            rs.getObject("execution_id", UUID.class),
                            ExecutionStatus.valueOf(rs.getString("status")),
                            rs.getString("external_ref"),
                            inserted == 1);
                })
                .single();
    }

    @Override
    public ExecutionResult finish(
            UUID executionId,
            ExecutionStatus status,
            String externalRef,
            Map<String, Object> result) {
        return save(executionId, status, externalRef, result, false);
    }

    @Override
    public ExecutionResult correct(
            UUID executionId,
            ExecutionStatus status,
            String externalRef,
            Map<String, Object> result) {
        return save(executionId, status, externalRef, result, true);
    }

    private ExecutionResult save(
            UUID executionId,
            ExecutionStatus status,
            String externalRef,
            Map<String, Object> result,
            boolean evenIfDone) {
        jdbc.sql(
                        """
                        UPDATE venfit.execution SET status = ?, external_ref = COALESCE(?, external_ref), result = COALESCE(?::jsonb, result),
                               last_checked_at = now(), updated_at = now()
                        WHERE execution_id = ? AND tenant_id = ? AND (? OR status NOT IN ('SUCCEEDED', 'REJECTED'))\
                        """)
                .params(
                        status.name(),
                        externalRef,
                        result == null ? null : json.writeValueAsString(result),
                        executionId,
                        access.tenantId(),
                        evenIfDone)
                .update();
        return jdbc.sql(
                        "SELECT status, external_ref FROM venfit.execution WHERE execution_id = ? AND tenant_id = ?")
                .params(executionId, access.tenantId())
                .query((rs, i) ->
                        new ExecutionResult(
                                executionId,
                                ExecutionStatus.valueOf(rs.getString(1)),
                                rs.getString(2),
                                false))
                .single();
    }
}
