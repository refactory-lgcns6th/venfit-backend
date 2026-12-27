package com.venfit.backend.mirror;

import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.temp.TempCommon;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

@IntegrationTest
@Transactional
class MirrorControllerTests {

    private static final String STATUS = "/api/v1/data/mirror/status";
    private static final String SYNCS = "/api/v1/admin/mirror/syncs";
    private static final String FIRST = "2026-12-25T01:00:00Z";
    private static final String SECOND = "2026-12-25T02:00:00Z";
    private static final String DONE =
            """
            {"distributionVersion":7,"signatureValid":true,"type":"FULL","status":"DONE",
             "stages":[{"stage":"AURORA_UPSERT","status":"DONE","finishedAt":"2026-12-25T01:00:08Z","appliedVersion":7}],
             "applied":{"insert":10,"update":2,"delete":1},"tables":{"vendor":{}}}
            """;
    private static final String FAILED =
            """
            {"distributionVersion":8,"signatureValid":true,"type":"DELTA","failedSide":"CENTRAL","error":"sha256 불일치",
             "stages":[{"stage":"AURORA_UPSERT","status":"FAILED","error":"sha256 불일치","finishedAt":"2026-12-25T02:00:08Z"}]}
            """;

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired Access access;

    private CurrentUser previous;

    @BeforeEach
    void login() {
        previous = TempCommon.user;
        TempCommon.user = new CurrentUser("P20101", Set.of(Role.OPERATOR));
    }

    @AfterEach
    void restore() {
        TempCommon.user = previous;
    }

    @Test
    void unprefixedQueriesAreNotExposed() throws Exception {
        mvc.perform(get("/data/mirror/status")).andExpect(status().isNotFound());
        mvc.perform(get("/admin/mirror/syncs")).andExpect(status().isNotFound());
    }

    @Test
    void beforeFirstInstallation() throws Exception {
        mvc.perform(get(STATUS))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.distributionVersion").value(nullValue()))
                .andExpect(jsonPath("$.data.dataAsOf").value(nullValue()))
                .andExpect(jsonPath("$.data.lastSuccessAt").value(nullValue()))
                .andExpect(jsonPath("$.data.lastAttemptAt").value(nullValue()))
                .andExpect(jsonPath("$.data.stores.aurora.appliedVersion").value(nullValue()));
        mvc.perform(get(SYNCS)).andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
    }

    @Test
    void failureBeforeReceivingManifestHasNoVersionOrSuccess() throws Exception {
        run(
                FIRST,
                "FAILED",
                """
                {"signatureValid":false,"failedSide":"LOCAL","error":"공개 키 파일을 읽을 수 없다"}
                """);
        mvc.perform(get(STATUS))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.lastSuccessAt").value(nullValue()))
                .andExpect(jsonPath("$.data.lastAttemptAt").value(FIRST))
                .andExpect(jsonPath("$.data.failedSide").value("LOCAL"));
        mvc.perform(get(SYNCS))
                .andExpect(jsonPath("$.data[0].distributionVersion").value(nullValue()))
                .andExpect(jsonPath("$.data[0].signatureValid").value(false));
    }

    @Test
    void failureKeepsPreviousBundleAndIndependentStoreVersions() throws Exception {
        store("aurora", 7);
        store("neo4j", 6);
        run(FIRST, "DONE", DONE);
        run(SECOND, "FAILED", FAILED);
        mvc.perform(get(STATUS))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.distributionVersion").value(7))
                .andExpect(jsonPath("$.data.dataAsOf").value("2026-12-24T23:00:00Z"))
                .andExpect(jsonPath("$.data.lastSuccessAt").value("2026-12-25T01:00:08Z"))
                .andExpect(jsonPath("$.data.lastAttemptAt").value(SECOND))
                .andExpect(jsonPath("$.data.stores.aurora.appliedVersion").value(7))
                .andExpect(jsonPath("$.data.stores.neo4j.appliedVersion").value(6))
                .andExpect(jsonPath("$.data.stores.elasticsearch.appliedAt").value(nullValue()))
                .andExpect(jsonPath("$.data.lastError").value("sha256 불일치"))
                .andExpect(jsonPath("$.data.failedSide").value("CENTRAL"));
        mvc.perform(get(SYNCS))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].type").value("DELTA"))
                .andExpect(jsonPath("$.data[0].distributionVersion").value(8))
                .andExpect(jsonPath("$.data[0].stages[0].error").value("sha256 불일치"))
                .andExpect(jsonPath("$.data[0].failedSide").value("CENTRAL"))
                .andExpect(jsonPath("$.data[0].applied").value(nullValue()))
                .andExpect(jsonPath("$.data[1].type").value("FULL"))
                .andExpect(jsonPath("$.data[1].applied.insert").value(10))
                .andExpect(jsonPath("$.data[1].signatureValid").value(true))
                .andExpect(jsonPath("$.data[1].tables").doesNotExist())
                .andExpect(jsonPath("$.data[1].stages[0].appliedVersion").doesNotExist());
    }

    @Test
    void successfulCheckWithoutNewFilesClearsPreviousError() throws Exception {
        store("aurora", 7);
        run(FIRST, "FAILED", FAILED);
        run(
                SECOND,
                "DONE",
                """
                {"distributionVersion":7,"signatureValid":true,"applied":{"insert":0,"update":0,"delete":0}}
                """);
        mvc.perform(get(STATUS))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.stores.aurora.appliedAt").value("2026-12-25T01:00:08Z"))
                .andExpect(jsonPath("$.data.lastSuccessAt").value("2026-12-25T02:00:08Z"))
                .andExpect(jsonPath("$.data.lastError").doesNotExist());
        mvc.perform(get(SYNCS))
                .andExpect(jsonPath("$.data[0].type").value(nullValue()))
                .andExpect(jsonPath("$.data[0].applied.update").value(0))
                .andExpect(jsonPath("$.data[0].sentCount").value(nullValue()));
    }

    @Test
    void excludesOtherTenantsAndTasks() throws Exception {
        store("aurora", 7);
        run(FIRST, "DONE", DONE);
        run(SECOND, "FAILED", FAILED);
        jdbc.sql(
                        "UPDATE venfit.app_config SET tenant_id = gen_random_uuid() WHERE config_key = 'mirror/applied/aurora'")
                .update();
        jdbc.sql("UPDATE venfit.task_run SET tenant_id = gen_random_uuid() WHERE status = 'DONE'")
                .update();
        jdbc.sql("UPDATE venfit.task_run SET task = 'CHAT' WHERE status = 'FAILED'").update();
        mvc.perform(get(STATUS))
                .andExpect(jsonPath("$.data.distributionVersion").value(nullValue()))
                .andExpect(jsonPath("$.data.lastAttemptAt").value(nullValue()))
                .andExpect(jsonPath("$.data.lastSuccessAt").value(nullValue()));
        mvc.perform(get(SYNCS)).andExpect(jsonPath("$.data").isEmpty());
    }

    @Test
    void filtersByStartTimeAndStatus() throws Exception {
        run(FIRST, "DONE", DONE);
        run(SECOND, "FAILED", FAILED);
        run("2026-12-25T03:00:00Z", "FAILED", FAILED);
        mvc.perform(get(SYNCS).param("from", FIRST).param("to", SECOND).param("status", "FAILED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].startedAt").value(SECOND));
        mvc.perform(get(SYNCS).param("from", SECOND).param("to", SECOND))
                .andExpect(jsonPath("$.data.length()").value(1));
    }

    @Test
    void pendingUsesCreationTimeForBothDateBounds() throws Exception {
        UUID id = run(null, "PENDING", null);
        jdbc.sql("UPDATE venfit.task_run SET created_at = ?::timestamptz WHERE task_run_id = ?")
                .params(FIRST, id)
                .update();
        mvc.perform(get(SYNCS).param("status", "PENDING").param("from", FIRST).param("to", FIRST))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].taskRunId").value(id.toString()))
                .andExpect(jsonPath("$.data[0].startedAt").value(nullValue()));
        mvc.perform(get(SYNCS).param("status", "PENDING").param("from", SECOND))
                .andExpect(jsonPath("$.data").isEmpty());
    }

    @Test
    void pagesTiedStartsAndHandlesUnfinishedRuns() throws Exception {
        UUID a = run(FIRST, "RUNNING", null);
        UUID b = run(FIRST, "RUNNING", null);
        String high = a.toString().compareTo(b.toString()) > 0 ? a.toString() : b.toString();
        String low = high.equals(a.toString()) ? b.toString() : a.toString();
        mvc.perform(get(SYNCS).param("limit", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.meta.nextCursor").value(high))
                .andExpect(jsonPath("$.data[0].endedAt").value(nullValue()))
                .andExpect(jsonPath("$.data[0].stages").isEmpty());
        mvc.perform(get(SYNCS).param("cursor", high))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].taskRunId").value(low));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "status=UNKNOWN",
                "from=bad",
                "from=2026-12-26T00:00:00Z&to=2026-12-25T00:00:00Z",
                "limit=101",
                "cursor=x"
            })
    void rejectsInvalidQueries(String query) throws Exception {
        mvc.perform(get(SYNCS + "?" + query))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_QUERY"));
    }

    @ParameterizedTest
    @EnumSource(Role.class)
    void checksRoles(Role role) throws Exception {
        TempCommon.user = new CurrentUser("P20101", Set.of(role));
        mvc.perform(get(STATUS)).andExpect(status().isOk());
        if (role == Role.ADMIN || role == Role.OPERATOR) {
            mvc.perform(get(SYNCS)).andExpect(status().isOk());
        } else {
            mvc.perform(get(SYNCS))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {STATUS, SYNCS})
    void requiresLogin(String path) throws Exception {
        TempCommon.user = null;
        mvc.perform(get(path))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("AUTH_REQUIRED"));
    }

    private void store(String name, int version) {
        jdbc.sql(
                        """
                        INSERT INTO venfit.app_config (tenant_id, config_key, value)
                        VALUES (?, ?, jsonb_build_object('bundle_version', ?, 'data_as_of', '2026-12-24T23:00:00Z', 'applied_at', '2026-12-25T01:00:08Z'))
                        """)
                .params(access.tenantId(), "mirror/applied/" + name, version)
                .update();
    }

    private UUID run(String startedAt, String status, String result) {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.task_run (tenant_id, start_kind, event_id, task, status, result, started_at, ended_at)
                        VALUES (?, 'SCHEDULE', gen_random_uuid()::text, 'MIRROR_SYNC', ?, ?::jsonb, ?::timestamptz,
                                CASE WHEN ? = 'RUNNING' THEN NULL ELSE ?::timestamptz + interval '8 seconds' END)
                        RETURNING task_run_id
                        """)
                .params(access.tenantId(), status, result, startedAt, status, startedAt)
                .query(UUID.class)
                .single();
    }
}
