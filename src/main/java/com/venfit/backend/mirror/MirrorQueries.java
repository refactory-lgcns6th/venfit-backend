package com.venfit.backend.mirror;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.Page;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

@Service
class MirrorQueries {

    private static final Set<String> STATUSES =
            Set.of("PENDING", "RUNNING", "DONE", "FAILED", "STOPPED", "HELD", "UNROUTED");

    private final JdbcClient jdbc;
    private final Access access;
    private final JsonMapper json;

    MirrorQueries(JdbcClient jdbc, Access access, JsonMapper json) {
        this.jdbc = jdbc;
        this.access = access;
        this.json = json;
    }

    record Store(Long appliedVersion, Instant appliedAt) {}

    record Stores(Store aurora, Store neo4j, Store elasticsearch) {}

    record Status(
            Long distributionVersion,
            Instant dataAsOf,
            Instant lastSuccessAt,
            Instant lastAttemptAt,
            Stores stores,
            @JsonInclude(JsonInclude.Include.NON_NULL) String lastError,
            @JsonInclude(JsonInclude.Include.NON_NULL) String failedSide) {}

    // U-100. 변경 없는 성공과 실패도 실행 시각은 바뀌지만, 자료 기준 시각은 Aurora에 적용한 값으로 유지한다.
    Status status() {
        requireRole(Role.REQUESTER, Role.BUYER, Role.ADMIN, Role.OPERATOR);
        return jdbc.sql(
                        """
                        WITH configs AS (
                            SELECT config_key, value FROM venfit.app_config
                            WHERE tenant_id = :tenant AND config_key IN ('mirror/applied/aurora', 'mirror/applied/neo4j', 'mirror/applied/elasticsearch')
                        ), latest AS (
                            SELECT started_at, status, result FROM venfit.task_run
                            WHERE tenant_id = :tenant AND task = 'MIRROR_SYNC' AND started_at IS NOT NULL
                            ORDER BY started_at DESC, task_run_id DESC LIMIT 1
                        )
                        SELECT a.value ->> 'data_as_of' AS data_as_of, a.value AS aurora, n.value AS neo4j, e.value AS elasticsearch,
                               s.last_success, l.started_at,
                               CASE WHEN l.status = 'FAILED' THEN l.result ->> 'error' END AS error,
                               CASE WHEN l.status = 'FAILED' THEN l.result ->> 'failedSide' END AS failed_side
                        FROM (SELECT max(ended_at) AS last_success FROM venfit.task_run
                              WHERE tenant_id = :tenant AND task = 'MIRROR_SYNC' AND status = 'DONE') s
                        LEFT JOIN latest l ON true
                        LEFT JOIN configs a ON a.config_key = 'mirror/applied/aurora'
                        LEFT JOIN configs n ON n.config_key = 'mirror/applied/neo4j'
                        LEFT JOIN configs e ON e.config_key = 'mirror/applied/elasticsearch'
                        """)
                .param("tenant", access.tenantId())
                .query((rs, i) -> {
                    Store aurora = store(rs.getString("aurora"));
                    String dataAsOf = rs.getString("data_as_of");
                    return new Status(
                            aurora.appliedVersion(),
                            dataAsOf == null ? null : Instant.parse(dataAsOf),
                            instant(rs.getTimestamp("last_success")),
                            instant(rs.getTimestamp("started_at")),
                            new Stores(
                                    aurora,
                                    store(rs.getString("neo4j")),
                                    store(rs.getString("elasticsearch"))),
                            rs.getString("error"),
                            rs.getString("failed_side"));
                })
                .single();
    }

    private Store store(String value) {
        if (value == null) {
            return new Store(null, null);
        }
        var node = json.readTree(value);
        return new Store(
                node.required("bundle_version").longValue(),
                Instant.parse(node.required("applied_at").stringValue()));
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Stage(
            String stage,
            String status,
            Instant finishedAt,
            @JsonInclude(JsonInclude.Include.NON_NULL) String error) {}

    record Counts(long insert, long update, long delete) {}

    record Run(
            UUID taskRunId,
            Long distributionVersion,
            String type,
            Boolean signatureValid,
            List<Stage> stages,
            Counts applied,
            Long sentCount,
            String status,
            @JsonInclude(JsonInclude.Include.NON_NULL) String failedSide,
            Instant startedAt,
            Instant endedAt) {}

    // result에는 표별 집계와 내부 진단 값도 들어 있어 명세에 있는 필드만 읽는다.
    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Result(
            Long distributionVersion,
            String type,
            Boolean signatureValid,
            List<Stage> stages,
            Counts applied,
            Long sentCount,
            String failedSide) {}

    Page<Run> syncs(Instant from, Instant to, String status, UUID cursor, Integer limit) {
        requireRole(Role.ADMIN, Role.OPERATOR);
        int size = Page.limit(limit);
        if (from != null && to != null && from.isAfter(to)) {
            throw new ApiException(
                    ErrorCode.INVALID_QUERY, "시작 시각이 종료 시각보다 늦습니다.", List.of("from", "to"));
        }
        if (status != null && !STATUSES.contains(status)) {
            throw new ApiException(
                    ErrorCode.INVALID_QUERY, "지원하지 않는 status입니다.", List.of("status"));
        }
        List<Run> rows =
                jdbc.sql(
                                """
                                SELECT task_run_id, status, started_at, ended_at, result
                                FROM venfit.task_run
                                WHERE tenant_id = :tenant AND task = 'MIRROR_SYNC'
                                  AND (CAST(:fromTime AS timestamptz) IS NULL OR coalesce(started_at, created_at) >= :fromTime)
                                  AND (CAST(:toTime AS timestamptz) IS NULL OR coalesce(started_at, created_at) <= :toTime)
                                  AND (CAST(:status AS text) IS NULL OR status = :status)
                                  AND (CAST(:cursor AS uuid) IS NULL OR (coalesce(started_at, created_at), task_run_id) < (
                                      SELECT coalesce(started_at, created_at), task_run_id FROM venfit.task_run
                                      WHERE task_run_id = :cursor AND tenant_id = :tenant AND task = 'MIRROR_SYNC'))
                                ORDER BY coalesce(started_at, created_at) DESC, task_run_id DESC LIMIT :rows
                                """)
                        .param("tenant", access.tenantId())
                        .param("fromTime", from == null ? null : from.atOffset(ZoneOffset.UTC))
                        .param("toTime", to == null ? null : to.atOffset(ZoneOffset.UTC))
                        .param("status", status)
                        .param("cursor", cursor)
                        .param("rows", size + 1)
                        .query((rs, i) -> {
                            String value = rs.getString("result");
                            Result result =
                                    json.readValue(value == null ? "{}" : value, Result.class);
                            return new Run(
                                    rs.getObject("task_run_id", UUID.class),
                                    result.distributionVersion(),
                                    result.type(),
                                    result.signatureValid(),
                                    result.stages() == null ? List.of() : result.stages(),
                                    result.applied(),
                                    result.sentCount(),
                                    rs.getString("status"),
                                    result.failedSide(),
                                    instant(rs.getTimestamp("started_at")),
                                    instant(rs.getTimestamp("ended_at")));
                        })
                        .list();
        return Page.of(rows, size, Run::taskRunId);
    }

    private static Instant instant(java.sql.Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    private void requireRole(Role... allowed) {
        Set<Role> roles = access.currentUser().roles();
        if (Arrays.stream(allowed).noneMatch(roles::contains)) {
            throw new ApiException(ErrorCode.FORBIDDEN, "접근 권한이 없습니다.");
        }
    }
}
