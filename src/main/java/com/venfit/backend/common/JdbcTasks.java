package com.venfit.backend.common;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
class JdbcTasks implements Tasks {

    private final JdbcClient jdbc;

    private final Access access;

    private final JsonMapper json;

    JdbcTasks(JdbcClient jdbc, Access access, JsonMapper json) {
        this.jdbc = jdbc;
        this.access = access;
        this.json = json;
    }

    @Override
    public UUID enqueue(TaskCommand c) {
        jdbc.sql(
                        """
                        INSERT INTO venfit.task_run (tenant_id, start_kind, event_id, task, status, purchase_request_id, purchase_request_line_id, actor, payload, created_at, updated_at)
                        SELECT ?, ?, ?, ?, 'PENDING', (SELECT purchase_request_id FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?), ?, ?, ?::jsonb, registered, registered
                        -- PDF 선택 잠금을 얻은 뒤 실제로 등록한 순서로 추출 작업을 구별한다.
                        FROM (SELECT CASE WHEN ? = 'QUOTE_EXTRACT' THEN statement_timestamp() ELSE now() END AS registered) stamp
                        ON CONFLICT DO NOTHING\
                        """)
                .params(
                        access.tenantId(),
                        c.startKind(),
                        c.eventId(),
                        c.task(),
                        c.purchaseRequestLineId(),
                        c.purchaseRequestLineId(),
                        c.actor(),
                        json.writeValueAsString(c.payload()),
                        c.task())
                .update();
        return jdbc.sql(
                        "SELECT task_run_id FROM venfit.task_run WHERE tenant_id = ? AND event_id = ? AND task = ?")
                .params(access.tenantId(), c.eventId(), c.task())
                .query(UUID.class)
                .single();
    }
}
