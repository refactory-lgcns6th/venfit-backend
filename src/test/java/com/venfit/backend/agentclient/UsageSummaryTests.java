package com.venfit.backend.agentclient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.rfq.RfqApiTest;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.client.HttpClientErrorException;

class UsageSummaryTests extends RfqApiTest {
    @Autowired ModelUsage usage;
    @Autowired Access access;
    @Autowired PlatformTransactionManager transactions;

    private static final UUID REQUEST = UUID.fromString("10000000-0000-4000-8000-000000000001");

    private static final String LIMITS =
            """
            {"perModel": {"sonnet": {"calls": 10, "tokens": 1000, "costUsd": "1.00"}, "haiku": {"calls": 4, "tokens": 5000, "costUsd": "2.00"}},
             "totalCostUsd": "1.50", "recommendationTimeSec": 900, "concurrentCalls": 3, "maxInputTokensPerCall": 16000, "metadataCalls": 3}\
            """;

    @BeforeEach
    void ready() {
        jdbc.sql("DELETE FROM venfit.llm_usage").update();
        jdbc.sql("DELETE FROM venfit.task_run").update();
        limits(LIMITS);
    }

    @AfterEach
    void clear() {
        jdbc.sql("DELETE FROM venfit.app_config WHERE config_key = 'limits'").update();
    }

    @Test
    void metadataLimitMatchesCollectionWithoutConfiguration() {
        jdbc.sql("DELETE FROM venfit.app_config WHERE config_key='limits'").update();
        assertThat(read(path()).data().path("metadataCalls").get(0).path("limit").asInt())
                .isEqualTo(3);
    }

    @Test
    void separatesReservedAndActualUsage() {
        limits(LIMITS.replace("\"calls\": 10", "\"calls\": 2"));
        ToolRun run = run("RFQ_DRAFT");
        jdbc.sql(
                        """
                        INSERT INTO venfit.llm_usage (tenant_id, task_run_id, purchase_request_id, judgment_name, agent, model_id, model_tier, model_policy_version, region, prompt_version, input_hash, status,
                        input_tokens, cache_read_tokens, cache_write_tokens, output_tokens, estimated_cost_usd, cost_usd)
                        SELECT tenant_id, task_run_id, purchase_request_id, 'comparison', 'quotation', 'sonnet', 'MID', 1, 'local', '1', 'x', x.status,
                        x.input, x.cache_read, x.cache_write, x.output, 0.10, x.cost
                        FROM venfit.task_run CROSS JOIN (VALUES
                         ('PASS',10,20,30,40,0.05), ('STARTED',400,0,0,200,null), ('BLOCKED',5,0,0,1,null)
                        ) x(status,input,cache_read,cache_write,output,cost) WHERE task_run_id = ?
                        """)
                .param(run.taskRunId())
                .update();
        var budget = usage.budget(run, null, null);
        assertThat(budget.remaining().tokens()).isEqualTo(300);
        assertThat(budget.remaining().costUsd()).isEqualByComparingTo("1.35");
        assertThat(budget.remaining().calls()).isZero();
        assertThat(budget.metadataCalls().limit()).isEqualTo(3);
        var data = read(path()).data();
        var model = data.path("perModel").get(0);
        assertThat(model.path("callCount").asInt()).isEqualTo(2);
        assertThat(model.path("inputTokens").asInt()).isEqualTo(60);
        assertThat(model.path("outputTokens").asInt()).isEqualTo(40);
        assertThat(model.get("costUsd").isNull()).isTrue();
        assertThat(data.get("totalCostUsd").isNull()).isTrue();
        assertThat(data.path("limits").path("perModel").path("sonnet").path("calls").asInt())
                .isEqualTo(2);
        assertThat(data.path("metadataCalls").get(0).path("limit").asInt()).isEqualTo(3);
        jdbc.sql(
                        "UPDATE venfit.llm_usage SET status='PASS', input_tokens=5, output_tokens=10, cost_usd=0.02, updated_at=now() WHERE task_run_id=? AND status='STARTED'")
                .param(run.taskRunId())
                .update();
        var settled = read(path()).data();
        assertThat(model.hasNonNull("limitReachedAt")).isTrue();
        assertThat(settled.path("perModel").get(0).path("limitReachedAt"))
                .isEqualTo(model.path("limitReachedAt"));
        assertThat(settled.path("totalCostUsd").decimalValue()).isEqualByComparingTo("0.07");
        assertThat(settled.path("perModel").get(0).path("inputTokens").asInt()).isEqualTo(65);
    }

    @Test
    void keepsReservationTimeWhenActualCostIsUnknown() {
        var run = run("RFQ_DRAFT");
        jdbc.sql(
                        """
                        INSERT INTO venfit.llm_usage (tenant_id, task_run_id, purchase_request_id, judgment_name, agent, model_id, model_tier, model_policy_version, region, prompt_version, input_hash, status, estimated_cost_usd)
                        SELECT tenant_id, task_run_id, purchase_request_id, 'comparison', 'quotation', 'sonnet', 'MID', 1, 'local', '1', 'x', 'STARTED', 1.00
                        FROM venfit.task_run WHERE task_run_id = ?
                        """)
                .param(run.taskRunId())
                .update();
        var reached = read(path()).data().path("perModel").get(0).get("limitReachedAt");
        assertThat(reached).isNotNull();
        jdbc.sql("UPDATE venfit.llm_usage SET status='ERROR', updated_at=now() WHERE task_run_id=?")
                .param(run.taskRunId())
                .update();
        var model = read(path()).data().path("perModel").get(0);
        assertThat(model.get("limitReachedAt")).isEqualTo(reached);
        assertThat(model.get("costUsd").isNull()).isTrue();
    }

    @Test
    void onlyCompletionOfTheSameTaskClearsTheStop() {
        var stopped = run("RFQ_DRAFT");
        jdbc.sql(
                        "UPDATE venfit.task_run SET status='STOPPED', stop_reason='TOKEN_LIMIT', ended_at=now() - interval '1 minute' WHERE task_run_id=?")
                .param(stopped.taskRunId())
                .update();
        complete(run("VENDOR_RECOMMEND"));
        assertThat(read(path()).data().path("stopReason").asString()).isEqualTo("TOKEN_LIMIT");
        complete(run("RFQ_DRAFT"));
        assertThat(read(path()).data().path("stopped").asBoolean()).isFalse();
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "REMINDER_DRAFT | {\"rfqVendorIds\":[\"A\"]} | {\"rfqVendorIds\":[\"B\"]}",
                "NOTICE_DRAFT | {\"rfqVendorIds\":[\"A\",\"B\"]} | {\"rfqVendorIds\":[\"B\"]}",
                "REINQUIRY_DRAFT | {\"rfqVendorId\":\"A\"} | {\"rfqVendorId\":\"B\"}",
                "RFQ_DRAFT | {\"rfqVendorIds\":[\"A\"]} | {\"rfqVendorIds\":[\"B\"]}",
                "NEGO_TARGET | {\"rfqVendorIds\":[\"A\"]} | {\"rfqVendorIds\":[\"B\"]}",
                "NEGOTIATION_DRAFT | {\"draftId\":\"A\"} | {\"draftId\":\"B\"}",
                "LEGAL_REVIEW | {\"draftId\":\"A\",\"versionNo\":1} | {\"draftId\":\"B\",\"versionNo\":1}",
                "FINAL_REVIEW | {\"quoteComparisonId\":\"A\"} | {\"quoteComparisonId\":\"B\"}",
                "QUOTE_EXTRACT | {\"quoteId\":\"Q\",\"rawDocId\":\"A\"} | {\"quoteId\":\"Q\",\"rawDocId\":\"B\"}",
                "QUOTE_EXTRACT | {\"quoteId\":\"Q\",\"rawDocId\":\"A\"} | {\"quoteId\":\"R\",\"rawDocId\":\"A\"}"
            })
    void onlyCompletingTheSameTargetClearsTheStop(String task, String first, String other) {
        var stopped = run(task);
        jdbc.sql(
                        "UPDATE venfit.task_run SET payload=?::jsonb, status='STOPPED', stop_reason='TIME_LIMIT', ended_at=now() WHERE task_run_id=?")
                .params(first, stopped.taskRunId())
                .update();
        for (String target : new String[] {other, first}) {
            var done = run(task);
            jdbc.sql("UPDATE venfit.task_run SET payload=?::jsonb WHERE task_run_id=?")
                    .params(target, done.taskRunId())
                    .update();
            complete(done);
            assertThat(read(path()).data().path("stopped").asBoolean())
                    .isEqualTo(target.equals(other));
        }
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "QUOTE_COMPARE | {\"quoteId\":\"A\"} | {\"quoteId\":\"B\"}",
                "LEGAL_REVIEW | {\"draftId\":\"A\",\"versionNo\":1} | {\"draftId\":\"A\",\"versionNo\":2}"
            })
    void supersedingComparisonOrNewerLegalVersionClearsTheStop(
            String task, String first, String replacement) {
        var stopped = run(task);
        jdbc.sql(
                        "UPDATE venfit.task_run SET payload=?::jsonb, status='STOPPED', stop_reason='TIME_LIMIT', ended_at=now() WHERE task_run_id=?")
                .params(first, stopped.taskRunId())
                .update();
        var done = run(task);
        jdbc.sql("UPDATE venfit.task_run SET payload=?::jsonb WHERE task_run_id=?")
                .params(replacement, done.taskRunId())
                .update();
        complete(done);
        assertThat(read(path()).data().path("stopped").asBoolean()).isFalse();
    }

    @Test
    void hidesOtherBuyersAndOtherTenantsRequests() {
        login("P20102", Role.BUYER);
        assertThat(read(path()).status()).isEqualTo(404);
        login("P20101", Role.BUYER);
        jdbc.sql(
                        "UPDATE venfit.purchase_request SET tenant_id=gen_random_uuid() WHERE purchase_request_id=?")
                .param(REQUEST)
                .update();
        assertThat(read(path()).status()).isEqualTo(404);
    }

    private void complete(ToolRun run) {
        jdbc.sql("UPDATE venfit.task_run SET status='DONE', ended_at=now() WHERE task_run_id=?")
                .param(run.taskRunId())
                .update();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lateCompletionExcludesTimeOnHold(boolean resumed) {
        ToolRun run = run("VENDOR_RECOMMEND");
        String path = "/api/v1/purchase-request-lines/" + LINE;
        assertThat(write(path + "/hold", key(), Map.of("reason", "규격 확인")).status()).isEqualTo(200);
        jdbc.sql(
                        """
                        UPDATE venfit.task_run SET started_at = now() - interval '180 seconds',
                            ended_at = now() - interval '60 seconds' WHERE task_run_id = ?
                        """)
                .param(run.taskRunId())
                .update();
        if (resumed) {
            assertThat(write(path + "/resume", key(), Map.of("reason", "확인함")).status())
                    .isEqualTo(200);
        }
        new RunFinishes(jdbc, access).finish(run.taskRunId(), RunFinishes.Status.DONE, null);
        assertThat(usage.budget(run, null, null).remaining().timeSec()).isEqualTo(780);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void keepsRecommendationTimeAcrossResume(boolean restart) {
        ToolRun original = run("VENDOR_RECOMMEND");
        var agent = mock(AgentRuns.class);
        var tasks = new AgentTasks(access, jdbc, transactions, json, agent, "VENDOR_RECOMMEND");
        String linePath = "/api/v1/purchase-request-lines/" + LINE;

        assertThat(write(linePath + "/hold", key(), Map.of("reason", "규격 확인")).status())
                .isEqualTo(200);
        jdbc.sql(
                        """
                        UPDATE venfit.task_run
                        SET started_at = ended_at - interval '120 seconds',
                            payload = jsonb_build_object('evalRunId', (SELECT eval_run_id FROM venfit.eval_run))
                        WHERE task_run_id = ?
                        """)
                .param(original.taskRunId())
                .update();
        assertThat(usage.budget(original, null, null).remaining().timeSec()).isEqualTo(780);

        assertThat(write(linePath + "/resume", key(), Map.of("reason", "확인함")).status())
                .isEqualTo(200);
        assertThat(state(original)).isEqualTo("PENDING/-");
        assertThat(usage.budget(original, null, null).remaining().timeSec()).isEqualTo(780);

        ToolRun active = original;
        if (restart) {
            doThrow(
                            HttpClientErrorException.create(
                                    HttpStatus.CONFLICT,
                                    "Conflict",
                                    HttpHeaders.EMPTY,
                                    "{\"code\":\"NOT_RESUMABLE\"}".getBytes(StandardCharsets.UTF_8),
                                    StandardCharsets.UTF_8))
                    .when(agent)
                    .start(eq(original.taskRunId()), any(), any(), any(), any(), eq(true), any());
            tasks.startNext();
            UUID next =
                    jdbc.sql("SELECT task_run_id FROM venfit.task_run WHERE event_id = ?")
                            .param("resume:" + original.taskRunId())
                            .query(UUID.class)
                            .single();
            active = new ToolRun(next, original.task(), original.actor());
            assertThat(state(original)).isEqualTo("STOPPED/BUYER_HOLD");
            assertThat(state(active)).isEqualTo("PENDING/-");
            assertThat(usage.budget(active, null, null).remaining().timeSec()).isEqualTo(780);
        }

        tasks.startNext();
        assertThat(state(active)).isEqualTo("RUNNING/-");
        jdbc.sql(
                        "UPDATE venfit.task_run SET started_at = now() - interval '800 seconds' WHERE task_run_id = ?")
                .param(active.taskRunId())
                .update();
        assertThat(usage.budget(active, null, null).remaining().timeSec()).isZero();
    }

    @Test
    void refusesToGuessMissingLimits() {
        jdbc.sql("DELETE FROM venfit.app_config WHERE config_key='limits'").update();
        var work = run("RFQ_DRAFT");
        assertThat(
                        catchThrowableOfType(
                                        ApiException.class, () -> usage.budget(work, null, null))
                                .code())
                .isEqualTo(ErrorCode.POLICY_UNAVAILABLE);
    }

    private String state(ToolRun run) {
        return jdbc.sql(
                        "SELECT status || '/' || COALESCE(stop_reason, '-') FROM venfit.task_run WHERE task_run_id = ?")
                .param(run.taskRunId())
                .query(String.class)
                .single();
    }

    private static String path() {
        return "/api/v1/purchase-requests/" + REQUEST + "/usage";
    }

    private void limits(String value) {
        jdbc.sql(
                        "INSERT INTO venfit.app_config (config_key, tenant_id, value) VALUES ('limits', '00000000-0000-4000-8000-0000000000c1', ?::jsonb) ON CONFLICT (config_key) DO UPDATE SET value = EXCLUDED.value")
                .param(value)
                .update();
    }

    private ToolRun run(String task) {
        UUID id =
                jdbc.sql(
                                """
                                INSERT INTO venfit.task_run (tenant_id, start_kind, event_id, task, status, purchase_request_id, purchase_request_line_id, actor, started_at)
                                SELECT tenant_id, CASE WHEN ? = 'CHAT' THEN 'CHAT_TURN' ELSE 'USER_ACTION' END, gen_random_uuid()::text, ?, 'RUNNING', purchase_request_id, purchase_request_line_id, 'P20101', now()
                                FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?::uuid RETURNING task_run_id
                                """)
                        .params(task, task, LINE)
                        .query(UUID.class)
                        .single();
        return new ToolRun(id, task, "P20101");
    }
}
