package com.venfit.backend.ops;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.Data;
import com.venfit.backend.common.ErrorCode;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** 접수한 작업의 상태(U-116). */
@RestController
class Operations {

    private final Access access;
    private final JdbcClient jdbc;

    Operations(Access access, JdbcClient jdbc) {
        this.access = access;
        this.jdbc = jdbc;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Operation(
            UUID operationId, String kind, String status, String error, OffsetDateTime updatedAt) {}

    /** 본인이 시작한 작업만 준다. 실패한 실행의 사유는 에이전트가 쓴 문장이라 내보내지 않는다. */
    @GetMapping("/api/v1/operations/{operationId}")
    Data<Operation> read(@PathVariable UUID operationId) {
        return new Data<>(
                jdbc.sql(
                                """
                                SELECT execution_id AS operation_id, 'EXECUTION' AS kind, status, result ->> 'code' AS error, updated_at
                                FROM venfit.execution WHERE tenant_id = :tenant AND execution_id = :id AND actor = :actor
                                UNION ALL
                                SELECT task_run_id, 'TASK_RUN', status, stop_reason, updated_at
                                FROM venfit.task_run WHERE tenant_id = :tenant AND task_run_id = :id AND actor = :actor
                                """)
                        .param("tenant", access.tenantId())
                        .param("id", operationId)
                        .param("actor", access.currentUser().empNo())
                        .query(Operation.class)
                        .optional()
                        .orElseThrow(
                                () -> new ApiException(ErrorCode.NOT_FOUND, "대상을 찾을 수 없습니다.")));
    }
}
