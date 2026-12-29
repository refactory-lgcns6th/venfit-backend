package com.venfit.backend.ops;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.rfq.RfqApiTest;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** U-116 */
class OperationTests extends RfqApiTest {

    private static final String PATH = "/api/v1/operations/";

    @Test
    void showsMySendingUntilItIsKnown() {
        ADAPTER.send = "UNKNOWN";
        String id = approve(draft(), key()).data().path("executionId").asString();
        var data = read(PATH + id).data();
        assertThat(data.path("operationId").asString()).isEqualTo(id);
        assertThat(data.path("kind").asString()).isEqualTo("EXECUTION");
        assertThat(data.path("status").asString()).isEqualTo("UNKNOWN");
        assertThat(data.path("updatedAt").asString()).endsWith("Z");
        jdbc.sql(
                        "UPDATE venfit.execution SET status = 'REJECTED', result = '{\"code\": \"ERP_FORBIDDEN\"}'")
                .update();
        assertThat(read(PATH + id).data().path("error").asString()).isEqualTo("ERP_FORBIDDEN");
        login("P30101", Role.BUYER);
        assertThat(read(PATH + id).status()).isEqualTo(404);
    }

    @Test
    void showsMyRunWithoutItsStoredContent() {
        String running = run("RUNNING", null, null);
        assertThat(read(PATH + running).data().path("status").asString()).isEqualTo("RUNNING");
        assertThat(read(PATH + running).data().has("error")).isFalse();
        String failed = run("FAILED", null, "{\"reason\": \"내부 오류 문장\"}");
        assertThat(read(PATH + failed).body().toString()).contains("FAILED").doesNotContain("내부");
        String stopped = run("STOPPED", "COST_LIMIT", null);
        assertThat(read(PATH + stopped).data().path("kind").asString()).isEqualTo("TASK_RUN");
        assertThat(read(PATH + stopped).data().path("error").asString()).isEqualTo("COST_LIMIT");
        login("P30101", Role.BUYER, Role.ADMIN);
        assertThat(read(PATH + running).status()).isEqualTo(404);
        assertThat(read(PATH + UUID.randomUUID()).status()).isEqualTo(404);
        assertThat(read(PATH + "x").status()).isEqualTo(404);
    }

    private String run(String status, String stopReason, String result) {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.task_run (tenant_id, start_kind, event_id, task, status, stop_reason, result, actor)
                        SELECT tenant_id, 'USER_ACTION', gen_random_uuid()::text, 'QUOTE_COMPARE', ?, ?, ?::jsonb, 'P20101' FROM venfit.purchase_request LIMIT 1
                        RETURNING task_run_id::text
                        """)
                .param(1, status)
                .param(2, stopReason)
                .param(3, result)
                .query(String.class)
                .single();
    }
}
