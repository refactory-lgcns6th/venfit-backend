package com.venfit.backend.ops;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.rfq.RfqApiTest;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/** U-110, U-111 */
@TestPropertySource(properties = "venfit.ops.trace-url=https://phoenix.example/traces/")
class RunTests extends RfqApiTest {

    private static final String PATH = "/api/v1/ops/runs";

    @BeforeEach
    void operator() {
        jdbc.sql("DELETE FROM venfit.task_run").update();
        login("A00001", Role.OPERATOR);
    }

    @Test
    void filtersAndPagesNewestFirst() {
        String old = run("SCHEDULE", "DONE", "2026-12-27T14:59:59Z");
        String morning = run("USER_ACTION", "FAILED", "2026-12-27T15:00:00Z");
        String night = run("USER_ACTION", "RUNNING", "2026-12-28T14:59:59Z");
        assertThat(ids("")).containsExactly(night, morning, old);
        assertThat(ids("?from=2026-12-28&to=2026-12-28")).containsExactly(night, morning);
        assertThat(ids("?startKind=USER_ACTION&status=FAILED")).containsExactly(morning);
        assertThat(ids("?purchaseRequestLineId=" + LINE)).hasSize(3);
        for (String name :
                List.of(
                        "purchaseRequestId",
                        "purchaseRequestLineId",
                        "mailMessageId",
                        "chatMessageId",
                        "conversationId",
                        "turnId")) {
            assertThat(ids("?" + name + "=" + UUID.randomUUID())).as(name).isEmpty();
        }
        var seen = new ArrayList<String>();
        String cursor = "";
        do {
            var page = read(PATH + "?limit=1" + cursor);
            page.data().forEach(r -> seen.add(r.path("taskRunId").asString()));
            var next = page.body().path("meta").path("nextCursor");
            cursor = next.isNull() ? null : "&cursor=" + next.asString();
        } while (cursor != null);
        assertThat(seen).containsExactly(night, morning, old);
        assertThat(read(PATH).body().toString()).doesNotContain("비밀본문");
        // 시작 전이라 값이 없어도 명세의 필수 항목은 null로 나온다
        jdbc.sql("UPDATE venfit.task_run SET trace_id = NULL").update();
        var waiting = read(PATH).data().get(0);
        assertThat(waiting.path("startedAt").isNull()).isTrue();
        assertThat(waiting.path("traceId").isNull()).isTrue();
        assertThat(waiting.has("endedAt")).isFalse();
        assertThat(waiting.has("stopReason")).isFalse();
        for (String query :
                List.of("status=X", "startKind=X", "from=x", "to=%2B999999999-12-31", "limit=0")) {
            assertThat(read(PATH + "?" + query).code()).as(query).isEqualTo("INVALID_QUERY");
        }
    }

    @Test
    void findsTheRunOfAChatTurn() {
        String run = run("CHAT_TURN", "DONE", "2026-12-28T00:00:00Z");
        var turn =
                jdbc.sql(
                                """
                                WITH c AS (INSERT INTO venfit.conversation (tenant_id, emp_no, channel, status) SELECT tenant_id, 'P20101', 'BUYER', 'OPEN' FROM venfit.task_run RETURNING *),
                                m AS (INSERT INTO venfit.chat_message (tenant_id, conversation_id, turn_id, role, content)
                                      SELECT tenant_id, conversation_id, gen_random_uuid(), 'USER', '비밀본문' FROM c RETURNING *)
                                UPDATE venfit.task_run SET chat_message_id = m.chat_message_id FROM m RETURNING m.conversation_id::text || '/' || m.turn_id
                                """)
                        .query(String.class)
                        .single()
                        .split("/");
        var found = read(PATH + "?conversationId=" + turn[0] + "&turnId=" + turn[1]);
        assertThat(found.data().get(0).path("taskRunId").asString()).isEqualTo(run);
        assertThat(found.data().get(0).path("turnId").asString()).isEqualTo(turn[1]);
        assertThat(found.body().toString()).doesNotContain("비밀본문");
    }

    /** 비용을 모르거나 예약(STARTED)만 남은 호출이 섞이면 0이나 예약값이 아니라 null이고, 부르지 않은 기록은 세지 않는다. */
    @Test
    void addsUpModelCalls() {
        String run = run("USER_ACTION", "STOPPED", "2026-12-28T00:00:00Z");
        usage(run, "sonnet", "PASS", "0.010000");
        usage(run, "sonnet", "ERROR", "0.020000");
        usage(run, "sonnet", "BLOCKED", null);
        usage(run, "haiku", "PASS", "0.010000");
        usage(run, "haiku", "STARTED", null);
        var data = read(PATH + "/" + run).data();
        assertThat(data.path("traceUrl").asString()).isEqualTo("https://phoenix.example/traces/t1");
        assertThat(data.path("usage")).hasSize(2);
        for (var usage : data.path("usage")) {
            boolean known = usage.path("modelId").asString().equals("sonnet");
            assertThat(usage.path("callCount").asInt()).isEqualTo(2);
            assertThat(usage.path("costUsd").isNull()).isEqualTo(!known);
            assertThat(usage.path("inputTokens").isNull()).isEqualTo(!known);
            assertThat(usage.path("outputTokens").isNull()).isEqualTo(!known);
            if (known) {
                assertThat(usage.path("costUsd").decimalValue()).isEqualByComparingTo("0.03");
                assertThat(usage.path("inputTokens").asInt()).isEqualTo(20);
                assertThat(usage.path("outputTokens").asInt()).isEqualTo(10);
            }
        }
    }

    @Test
    void onlyAdministratorsAndOperators() {
        String run = run("USER_ACTION", "DONE", "2026-12-28T00:00:00Z");
        for (Role role : List.of(Role.BUYER, Role.REQUESTER)) {
            login("P20101", role);
            assertThat(read(PATH).status()).isEqualTo(403);
            assertThat(read(PATH + "/" + run).status()).isEqualTo(403);
        }
        login("A00001", Role.ADMIN);
        assertThat(read(PATH).status()).isEqualTo(200);
        assertThat(read(PATH + "/" + UUID.randomUUID()).status()).isEqualTo(404);
        jdbc.sql("UPDATE venfit.task_run SET tenant_id = gen_random_uuid()").update();
        assertThat(ids("")).isEmpty();
        assertThat(read(PATH + "/" + run).status()).isEqualTo(404);
    }

    private List<String> ids(String query) {
        return read(PATH + query)
                .data()
                .valueStream()
                .map(r -> r.path("taskRunId").asString())
                .toList();
    }

    private String run(String startKind, String status, String createdAt) {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.task_run (tenant_id, start_kind, event_id, task, status, purchase_request_id, purchase_request_line_id, trace_id, payload, result, created_at)
                        SELECT tenant_id, ?, gen_random_uuid()::text, 'QUOTE_COMPARE', ?, purchase_request_id, purchase_request_line_id, 't1', '{"x": "비밀본문"}', '{"x": "비밀본문"}', ?::timestamptz
                        FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?::uuid RETURNING task_run_id::text
                        """)
                .params(startKind, status, createdAt, LINE)
                .query(String.class)
                .single();
    }

    private void usage(String run, String model, String status, String cost) {
        jdbc.sql(
                        """
                        INSERT INTO venfit.llm_usage (tenant_id, task_run_id, judgment_name, agent, model_id, model_tier, model_policy_version, region, prompt_version, input_hash, status,
                                                      input_tokens, output_tokens, estimated_cost_usd, cost_usd)
                        SELECT tenant_id, task_run_id, 'comparison', 'quotation', :model, 'MID', 1, 'local', '1', 'x', :status,
                               CASE WHEN :cost::text IS NOT NULL THEN 10 WHEN :status = 'STARTED' THEN 400 END,
                               CASE WHEN :cost::text IS NOT NULL THEN 5 WHEN :status = 'STARTED' THEN 200 END,
                               0.05, :cost::numeric FROM venfit.task_run WHERE task_run_id = :run::uuid
                        """)
                .param("model", model)
                .param("status", status)
                .param("cost", cost)
                .param("run", run)
                .update();
    }
}
