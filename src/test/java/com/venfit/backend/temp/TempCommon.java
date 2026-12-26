package com.venfit.backend.temp;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.Executions;
import com.venfit.backend.common.Tasks;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

/** 임시: 공통 코드(로그인, 토큰 교환, 실행 이력, 작업 등록)를 대신한다. 공통 코드 PR이 오면 temp 패키지를 통째로 지운다. */
@TestConfiguration
public class TempCommon {

    /** 시험이 바꾸는 로그인 사용자. null이면 로그인하지 않은 상태다. */
    public static volatile CurrentUser user = new CurrentUser("P20101", Set.of(Role.BUYER));

    @Bean
    Access access(
            @Value("${venfit.tenant-id}") UUID tenant,
            @Value("${venfit.temp.token-url:}") String tokenUrl,
            @Value("${venfit.temp.reader:VENFIT_COMM}") String reader) {
        return new Access() {
            @Override
            public CurrentUser currentUser() {
                if (user == null) {
                    throw new ApiException(ErrorCode.AUTH_REQUIRED, "로그인이 필요합니다.");
                }
                return user;
            }

            @Override
            public UUID tenantId() {
                return tenant;
            }

            @Override
            public String erpToken(boolean write) {
                CurrentUser who = currentUser();
                if (write
                        && !who.roles().contains(Role.BUYER)
                        && !who.roles().contains(Role.REQUESTER)) {
                    throw new ApiException(ErrorCode.ERP_FORBIDDEN, "ERP 쓰기 권한이 없습니다.");
                }
                return token(who.empNo(), write);
            }

            @Override
            public String erpReadToken() {
                return token(reader, false);
            }

            private String token(String emp, boolean write) {
                return tokenUrl.isEmpty()
                        ? "token-" + emp + (write ? "-write" : "")
                        : RestClient.create(tokenUrl)
                                .get()
                                .uri("?emp={e}&write={w}", emp, write ? "1" : "")
                                .retrieve()
                                .body(Map.class)
                                .get("token")
                                .toString();
            }
        };
    }

    @Bean
    Executions executions(JdbcClient jdbc, Access access, JsonMapper json) {
        return new Executions() {
            @Override
            public ExecutionResult start(ExecutionCommand c) {
                int n =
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
                                    n == 1);
                        })
                        .single();
            }

            @Override
            public ExecutionResult finish(
                    UUID id,
                    ExecutionStatus status,
                    String externalRef,
                    Map<String, Object> result) {
                jdbc.sql(
                                """
                                UPDATE venfit.execution SET status = ?, external_ref = COALESCE(?, external_ref), result = COALESCE(?::jsonb, result),
                                       last_checked_at = now(), updated_at = now()
                                WHERE execution_id = ? AND status NOT IN ('SUCCEEDED', 'REJECTED')\
                                """)
                        .params(
                                status.name(),
                                externalRef,
                                result == null ? null : json.writeValueAsString(result),
                                id)
                        .update();
                return jdbc.sql(
                                "SELECT status, external_ref FROM venfit.execution WHERE execution_id = ?")
                        .param(id)
                        .query((rs, i) ->
                                new ExecutionResult(
                                        id,
                                        ExecutionStatus.valueOf(rs.getString(1)),
                                        rs.getString(2),
                                        false))
                        .single();
            }
        };
    }

    @Bean
    Tasks tasks(JdbcClient jdbc, Access access, JsonMapper json) {
        return c -> {
            jdbc.sql(
                            """
                            INSERT INTO venfit.task_run (tenant_id, start_kind, event_id, task, status, purchase_request_id, purchase_request_line_id, actor, payload)
                            VALUES (?, ?, ?, ?, 'PENDING', (SELECT purchase_request_id FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?), ?, ?, ?::jsonb)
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
                            json.writeValueAsString(c.payload()))
                    .update();
            return jdbc.sql(
                            "SELECT task_run_id FROM venfit.task_run WHERE tenant_id = ? AND event_id = ? AND task = ?")
                    .params(access.tenantId(), c.eventId(), c.task())
                    .query(UUID.class)
                    .single();
        };
    }
}
