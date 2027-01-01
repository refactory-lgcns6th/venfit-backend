package com.venfit.backend.agentclient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

import com.venfit.backend.agentclient.ModelUsage.Entry;
import com.venfit.backend.agentclient.ModelUsage.Status;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.rfq.RfqApiTest;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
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

/** T-24, T-33, U-112. 한도 값은 시험용으로 정한 임의의 값이다. */
class ModelUsageTests extends RfqApiTest {

    private static final UUID REQUEST = UUID.fromString("10000000-0000-4000-8000-000000000001");

    private static final String LIMITS =
            """
            {"perModel": {"sonnet": {"calls": 10, "tokens": 1000, "costUsd": "1.00"}, "haiku": {"calls": 4, "tokens": 5000, "costUsd": "2.00"}},
             "totalCostUsd": "1.50", "recommendationTimeSec": 900, "concurrentCalls": 3, "maxInputTokensPerCall": 16000, "metadataCalls": 3}\
            """;

    @Autowired ModelUsage usage;
    @Autowired Access access;
    @Autowired PlatformTransactionManager transactions;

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

    /** 예약은 구매요청 전체를 합산해 막고, 한도에 걸린 실행은 사유와 함께 멈춘다. */
    @ParameterizedTest
    @CsvSource({
        "'\"calls\": 10', '\"calls\": 1', MODEL_CALL_LIMIT",
        "'\"tokens\": 1000', '\"tokens\": 100', TOKEN_LIMIT",
        "'\"costUsd\": \"1.00\"', '\"costUsd\": \"0.59\"', COST_LIMIT",
        "'\"totalCostUsd\": \"1.50\"', '\"totalCostUsd\": \"0.59\"', PR_BUDGET",
        "'\"recommendationTimeSec\": 900', '\"recommendationTimeSec\": 0', TIME_LIMIT"
    })
    void stopsTheRunAtEachLimit(String from, String to, String reason) {
        ToolRun first = run("RFQ_DRAFT");
        UUID id = reserve(first, "sonnet", "0.10");
        settle(first, id, 40, 30, 20, 10, "0.50");
        ToolRun next = run("VENDOR_RECOMMEND");
        limits(LIMITS.replace(from, to));

        assertThat(refused(next, "sonnet", "0.10")).isEqualTo(ErrorCode.USAGE_LIMIT_REACHED);
        assertThat(state(next)).isEqualTo("STOPPED/" + reason);
        assertThat(state(first)).isEqualTo("RUNNING/-");
        assertThat(rows()).isEqualTo(1);
        var summary = read(path()).data();
        assertThat(summary.path("stopped").asBoolean()).isTrue();
        assertThat(summary.path("stopReason").asString()).isEqualTo(reason);
    }

    @ParameterizedTest
    @CsvSource({"sonnet, 1.00, COST_LIMIT", "haiku, 1.50, PR_BUDGET"})
    void blocksZeroEstimateAfterSpendingTheExactBudget(String model, String cost, String reason) {
        reserve(run("RFQ_DRAFT"), model, cost);
        ToolRun next = run("VENDOR_RECOMMEND");
        assertThat(refused(next, "sonnet", "0")).isEqualTo(ErrorCode.USAGE_LIMIT_REACHED);
        assertThat(state(next)).isEqualTo("STOPPED/" + reason);
        assertThat(rows()).isEqualTo(1);
    }

    /** 추천 시간은 추천 작업에만 적용한다. */
    @Test
    void recommendationTimeDoesNotStopOtherTasks() {
        limits(LIMITS.replace("\"recommendationTimeSec\": 900", "\"recommendationTimeSec\": 0"));
        reserve(run("RFQ_DRAFT"), "sonnet", "0.10");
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

        assertThat(refused(active, "sonnet", "0.10")).isEqualTo(ErrorCode.USAGE_LIMIT_REACHED);
        assertThat(state(active)).isEqualTo("STOPPED/TIME_LIMIT");
    }

    @Test
    void simultaneousReservationsDoNotPassTheLimit() throws Exception {
        limits(
                LIMITS.replace("\"calls\": 10", "\"calls\": 3")
                        .replace("\"concurrentCalls\": 3", "\"concurrentCalls\": 100"));
        List<Callable<Boolean>> calls =
                IntStream.range(0, 8)
                        .mapToObj(i -> run("RFQ_DRAFT"))
                        .<Callable<Boolean>>map(r ->
                                () -> {
                                    try {
                                        reserve(r, "sonnet", "0.01");
                                        return true;
                                    } catch (ApiException e) {
                                        return false;
                                    }
                                })
                        .toList();
        int accepted = 0;
        try (var pool = Executors.newFixedThreadPool(8)) {
            for (var result : pool.invokeAll(calls)) {
                accepted += result.get() ? 1 : 0;
            }
        }
        assertThat(accepted).isEqualTo(3);
        assertThat(rows()).isEqualTo(3);
    }

    /** 동시 호출 수에 걸리면 이번 예약만 막는다. 앞선 호출이 끝나면 다시 예약할 수 있다. */
    @Test
    void waitingForOtherCallsDoesNotStopTheRun() {
        limits(LIMITS.replace("\"concurrentCalls\": 3", "\"concurrentCalls\": 1"));
        ToolRun run = run("RFQ_DRAFT");
        UUID id = reserve(run, "sonnet", "0.10");
        assertThat(refused(run, "haiku", "0.10")).isEqualTo(ErrorCode.USAGE_LIMIT_REACHED);
        assertThat(state(run)).isEqualTo("RUNNING/-");
        settle(run, id, 1, 0, 0, 1, "0.01");
        reserve(run, "haiku", "0.10");
    }

    /** 병렬 예약에서도 예상 입력·최대 출력 토큰을 합산해 토큰 상한을 넘기지 않는다. */
    @Test
    void simultaneousReservationsDoNotPassTheTokenLimit() throws Exception {
        limits(LIMITS.replace("\"concurrentCalls\": 3", "\"concurrentCalls\": 100"));
        List<Callable<Boolean>> calls =
                IntStream.range(0, 4)
                        .mapToObj(i -> run("RFQ_DRAFT"))
                        .<Callable<Boolean>>map(r ->
                                () -> {
                                    try {
                                        reserve(r, "sonnet", "0.01", 400, 200);
                                        return true;
                                    } catch (ApiException e) {
                                        return false;
                                    }
                                })
                        .toList();
        int accepted = 0;
        try (var pool = Executors.newFixedThreadPool(4)) {
            for (var result : pool.invokeAll(calls)) {
                accepted += result.get() ? 1 : 0;
            }
        }
        assertThat(accepted).isEqualTo(1);
        assertThat(rows()).isEqualTo(1);
    }

    /** 답변을 저장해야 하므로 채팅은 실행을 RUNNING으로 두되 같은 실행의 후속 호출은 다른 모델까지 모두 막는다. */
    @Test
    void aChatIsRefusedButNotStopped() {
        limits(LIMITS.replace("\"calls\": 10", "\"calls\": 0"));
        ToolRun chat = run("CHAT");
        assertThat(refused(chat, "sonnet", "0.10")).isEqualTo(ErrorCode.USAGE_LIMIT_REACHED);
        assertThat(state(chat)).isEqualTo("RUNNING/-");
        assertThat(refused(chat, "haiku", "0.10")).isEqualTo(ErrorCode.USAGE_LIMIT_REACHED);
    }

    @Test
    void limitsOnlyInputPerCall() {
        limits(LIMITS.replace("16000", "100"));
        ToolRun run = run("RFQ_DRAFT");
        reserve(run, "sonnet", "0.10", 100, 200);
        assertThat(code(() -> reserve(run, "sonnet", "0.10", 101, 0)))
                .isEqualTo(ErrorCode.USAGE_LIMIT_REACHED);
        assertThat(state(run)).isEqualTo("STOPPED/TOKEN_LIMIT");
        assertThat(rows()).isEqualTo(1);
    }

    @Test
    void replacesReservedTokensWithActualUsage() {
        ToolRun run = run("RFQ_DRAFT");
        settle(run, reserve(run, "sonnet", "0.10"), 10, 0, 0, 5, "0.01");
        UUID id = reserve(run, "sonnet", "0.10", 400, 200);
        assertThat(usage.budget(run, null, null).remaining().tokens()).isEqualTo(385);
        var pending = read(path()).data().path("perModel").get(0);
        assertThat(pending.path("inputTokens").asInt()).isEqualTo(10);
        assertThat(pending.path("outputTokens").asInt()).isEqualTo(5);

        settle(run, id, 40, 30, 20, 10, "0.05");
        assertThat(usage.budget(run, null, null).remaining().tokens()).isEqualTo(885);
        var actual = read(path()).data().path("perModel").get(0);
        assertThat(actual.path("inputTokens").asInt()).isEqualTo(100);
        assertThat(actual.path("outputTokens").asInt()).isEqualTo(15);
    }

    @Test
    void countsEveryTokenOnceAndUnknownCostAsTheEstimate() {
        ToolRun run = run("RFQ_DRAFT");
        settle(run, reserve(run, "sonnet", "0.10"), 40, 30, 20, 10, "0.05");
        usage.record(
                run,
                REQUEST,
                UUID.fromString(LINE),
                result(reserve(run, "sonnet", "0.10"), Status.ERROR, null, null, null, null, null));
        settle(run, reserve(run, "haiku", "0.20"), 5, 0, 0, 5, "0.30");
        UUID blocked = reserve(run, "sonnet", "0.40");
        jdbc.sql("UPDATE venfit.llm_usage SET status = 'BLOCKED' WHERE llm_usage_id = ?")
                .param(blocked)
                .update();

        var budget = usage.budget(run, null, null);
        assertThat(budget.perModel())
                .extracting(m -> m.modelId() + "/" + m.calls() + "/" + m.tokens())
                .containsExactlyInAnyOrder("sonnet/8/900", "haiku/3/4990");
        assertThat(budget.remaining().calls()).isEqualTo(3);
        assertThat(budget.remaining().tokens()).isEqualTo(900);
        assertThat(budget.remaining().costUsd()).isEqualByComparingTo("1.05");
        assertThat(budget.metadataCalls().limit()).isEqualTo(3);

        var summary = read(path()).data();
        var sonnet = summary.path("perModel").get(0);
        assertThat(sonnet.path("modelId").asString()).isEqualTo("sonnet");
        assertThat(sonnet.path("callCount").asInt()).isEqualTo(2);
        assertThat(sonnet.path("inputTokens").asInt()).isEqualTo(90);
        assertThat(sonnet.path("outputTokens").asInt()).isEqualTo(10);
        assertThat(sonnet.get("costUsd").isNull()).isTrue();
        assertThat(summary.path("perModel").get(1).path("costUsd").decimalValue())
                .isEqualByComparingTo("0.30");
        assertThat(sonnet.has("limitReachedAt")).isFalse();
        assertThat(summary.get("totalCostUsd").isNull()).isTrue();
        assertThat(summary.path("limits").path("perModel").path("sonnet").path("calls").asInt())
                .isEqualTo(10);
        assertThat(summary.path("stopped").asBoolean()).isFalse();
        assertThat(
                        jdbc.sql(
                                        "SELECT estimated_cost_usd FROM venfit.llm_usage WHERE cost_usd = 0.05")
                                .query(BigDecimal.class)
                                .single())
                .isEqualByComparingTo("0.10");
    }

    /** 한도가 없거나 형식이 다르면 무제한이 아니라 막는다. */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "{}",
                "\"sonnet\"=>\"other\"",
                "\"tokens\": 1000, =>",
                "\"maxInputTokensPerCall\": 16000, =>",
                "\"calls\": 10=>\"calls\": \"10\"",
                "\"costUsd\": \"1.00\"=>\"costUsd\": 1.0",
                "\"totalCostUsd\": \"1.50\", =>"
            })
    void missingLimitsBlockTheCall(String change) {
        jdbc.sql("DELETE FROM venfit.app_config WHERE config_key = 'limits'").update();
        if (change.contains("=>")) {
            String[] parts = change.split("=>", -1);
            limits(LIMITS.replace(parts[0], parts[1]));
        } else if (!change.isEmpty()) {
            limits(change);
        }
        ToolRun run = run("RFQ_DRAFT");
        assertThat(refused(run, "sonnet", "0.10")).isEqualTo(ErrorCode.POLICY_UNAVAILABLE);
        assertThat(rows()).isZero();
        assertThat(state(run)).isEqualTo("RUNNING/-");
        assertThat(read(path()).status()).isEqualTo(200);
    }

    @Test
    void aResultIsRecordedOnceByItsOwnRun() {
        ToolRun run = run("RFQ_DRAFT");
        UUID id = reserve(run, "sonnet", "0.10");
        assertThat(code(() -> settle(run("RFQ_DRAFT"), id, 1, 0, 0, 1, "0.01")))
                .isEqualTo(ErrorCode.NOT_FOUND);
        settle(run, id, 1, 0, 0, 1, "0.01");
        settle(run, id, 1, 0, 0, 1, "0.01");
        assertThat(read(path()).data().path("totalCostUsd").decimalValue())
                .isEqualByComparingTo("0.01");
        assertThat(code(() -> settle(run, id, 2, 0, 0, 1, "0.01")))
                .isEqualTo(ErrorCode.ACTION_NOT_ALLOWED);
        assertThat(code(() -> usage.record(run, null, null, entry("sonnet", null))))
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    /** 다른 구매요청과 구매요청이 없는 질문은 따로 센다. */
    @Test
    void otherRequestsAreCountedSeparately() {
        limits(LIMITS.replace("\"calls\": 10", "\"calls\": 1"));
        reserve(run("RFQ_DRAFT"), "sonnet", "0.10");
        UUID other =
                jdbc.sql(
                                "INSERT INTO venfit.purchase_request (tenant_id, conversation_id, requester_emp_no, buyer_emp_no, status) SELECT tenant_id, conversation_id, requester_emp_no, 'P99999', 'DRAFTING' FROM venfit.purchase_request RETURNING purchase_request_id")
                        .query(UUID.class)
                        .single();
        ToolRun chat = run("CHAT");
        jdbc.sql(
                        "UPDATE venfit.task_run SET purchase_request_id = NULL, purchase_request_line_id = NULL WHERE task_run_id = ?")
                .param(chat.taskRunId())
                .update();
        usage.record(chat, other, null, entry("sonnet", "0.10"));
        usage.record(chat, null, null, entry("sonnet", "0.10"));
        assertThat(rows()).isEqualTo(3);

        assertThat(read(path()).data().path("perModel").get(0).path("callCount").asInt())
                .isEqualTo(1);
        assertThat(read(path().replace(REQUEST.toString(), other.toString())).status())
                .isEqualTo(404);
        login("A00001", Role.OPERATOR);
        assertThat(read(path().replace(REQUEST.toString(), other.toString())).status())
                .isEqualTo(200);
        login("M20101", Role.REQUESTER);
        assertThat(read(path()).status()).isEqualTo(403);
        login("A00001", Role.ADMIN);
        jdbc.sql("UPDATE venfit.purchase_request SET tenant_id = gen_random_uuid()").update();
        assertThat(read(path()).status()).isEqualTo(404);
    }

    /** 한도에 걸린 작업은 다른 작업이 끝나도 멈춘 것으로 남고, 같은 작업을 다시 끝마쳐야 풀린다. */
    @Test
    void onlyTheSameTaskClearsTheStop() {
        limits(LIMITS.replace("\"calls\": 10", "\"calls\": 0"));
        refused(run("VENDOR_RECOMMEND"), "sonnet", "0.10");
        ToolRun other = run("QUOTE_COMPARE");
        reserve(other, "haiku", "0.10");
        done(other);
        assertThat(read(path()).data().path("stopReason").asString()).isEqualTo("MODEL_CALL_LIMIT");
        done(run("RECOMMEND_RERUN"));
        assertThat(read(path()).data().path("stopped").asBoolean()).isFalse();
    }

    /** 한도 초과로 QUOTE_EXTRACT가 멈추면 REVIEWING 견적도 추출 실패로 바꿔 같은 PDF를 다시 읽을 수 있게 한다. */
    @Test
    void stoppingQuoteExtractMarksTheQuoteFailed() {
        limits(LIMITS.replace("\"calls\": 10", "\"calls\": 0"));
        UUID[] ids =
                jdbc.sql(
                                """
                                WITH r AS (
                                    INSERT INTO venfit.rfq (tenant_id, purchase_request_line_id, rfq_type, snapshot, reply_deadline, created_by, status)
                                    SELECT tenant_id, purchase_request_line_id, 'STANDARD', '{}'::jsonb, now() + interval '5 days', 'P20101', 'OPEN'
                                    FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?::uuid RETURNING tenant_id, rfq_id
                                ), v AS (
                                    INSERT INTO venfit.rfq_vendor (tenant_id, rfq_id, vendor_id, selected_by, selected_at, recipient, status, reply_deadline, sent_at)
                                    SELECT tenant_id, rfq_id, 1014, 'P20101', now(), 'sales@v14.example', 'REPLY_WAIT', now() + interval '5 days', now()
                                    FROM r RETURNING tenant_id, rfq_vendor_id
                                ), m AS (
                                    INSERT INTO venfit.mail_message (tenant_id, direction, mailbox_id, message_id, rfq_vendor_id, sender, subject, received_at, process_status, reply_type, is_late)
                                    SELECT tenant_id, 'IN', 'IC', gen_random_uuid()::text, rfq_vendor_id, 'sales@v14.example', '견적서', now(), 'LINKED', 'QUOTE', false
                                    FROM v RETURNING tenant_id, rfq_vendor_id, mail_message_id
                                ), pdf AS (
                                    INSERT INTO venfit.raw_doc (tenant_id, document_key, storage_ref, sha256, captured_at)
                                    SELECT tenant_id, 'quote-pdf-' || gen_random_uuid(), 'quote.pdf', repeat('a', 64), now() FROM m RETURNING tenant_id, raw_doc_id
                                ), md AS (
                                    INSERT INTO venfit.raw_doc (tenant_id, document_key, storage_ref, sha256, captured_at)
                                    SELECT tenant_id, 'quote-md-' || gen_random_uuid(), 'quote.md', repeat('b', 64), now() FROM m RETURNING raw_doc_id
                                ), q AS (
                                    INSERT INTO venfit.quote (tenant_id, rfq_vendor_id, version_no, relation, mail_message_id, raw_doc_id, md_raw_doc_id, convert_status, source_locations, field_status, status, is_latest)
                                    SELECT m.tenant_id, m.rfq_vendor_id, 1, 'ORIGINAL', m.mail_message_id, pdf.raw_doc_id, md.raw_doc_id, 'CONVERTED', '{}'::jsonb, '{}'::jsonb, 'REVIEWING', false
                                    FROM m, pdf, md RETURNING quote_id, raw_doc_id
                                )
                                SELECT quote_id, raw_doc_id FROM q
                                """)
                        .param(LINE)
                        .query((rs, i) ->
                                new UUID[] {
                                    rs.getObject("quote_id", UUID.class),
                                    rs.getObject("raw_doc_id", UUID.class)
                                })
                        .single();
        ToolRun extract = run("QUOTE_EXTRACT");
        jdbc.sql(
                        "UPDATE venfit.task_run SET payload = jsonb_build_object('quoteId', ?::text, 'rawDocId', ?::text) WHERE task_run_id = ?")
                .params(ids[0], ids[1], extract.taskRunId())
                .update();

        assertThat(refused(extract, "sonnet", "0.10")).isEqualTo(ErrorCode.USAGE_LIMIT_REACHED);
        assertThat(state(extract)).isEqualTo("STOPPED/MODEL_CALL_LIMIT");
        assertThat(
                        jdbc.sql(
                                        "SELECT status || '/' || convert_status FROM venfit.quote WHERE quote_id = ?")
                                .param(ids[0])
                                .query(String.class)
                                .single())
                .isEqualTo("EXTRACT_FAILED/CONVERTED");
    }

    private void done(ToolRun run) {
        jdbc.sql(
                        "UPDATE venfit.task_run SET status = 'DONE', ended_at = now() WHERE task_run_id = ?")
                .param(run.taskRunId())
                .update();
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

    private UUID reserve(ToolRun run, String model, String cost) {
        return reserve(run, model, cost, 0, 0);
    }

    private UUID reserve(ToolRun run, String model, String cost, int input, int maxOutput) {
        return usage.record(run, null, null, entry(model, cost, input, maxOutput)).llmUsageId();
    }

    private void settle(
            ToolRun run, UUID id, int input, int read, int write, int output, String cost) {
        usage.record(run, null, null, result(id, Status.PASS, input, output, read, write, cost));
    }

    private ErrorCode refused(ToolRun run, String model, String cost) {
        return code(() -> reserve(run, model, cost));
    }

    private static ErrorCode code(ThrowingCallable call) {
        return catchThrowableOfType(ApiException.class, call).code();
    }

    private String state(ToolRun run) {
        return jdbc.sql(
                        "SELECT status || '/' || COALESCE(stop_reason, '-') FROM venfit.task_run WHERE task_run_id = ?")
                .param(run.taskRunId())
                .query(String.class)
                .single();
    }

    private int rows() {
        return jdbc.sql("SELECT count(*) FROM venfit.llm_usage").query(Integer.class).single();
    }

    private static Entry entry(String model, String cost) {
        return entry(model, cost, 0, 0);
    }

    private static Entry entry(String model, String cost, int estimatedInput, int maxOutput) {
        return new Entry(
                Status.STARTED,
                null,
                "quotation",
                "mail_draft",
                model,
                "MID",
                1,
                "ap-northeast-2/global",
                null,
                null,
                "1",
                "hash",
                List.of("quoteId", "unitPrice"),
                null,
                cost == null ? null : new BigDecimal(cost),
                estimatedInput,
                maxOutput,
                null,
                null,
                null,
                null,
                null,
                null,
                null);
    }

    private static Entry result(
            UUID id,
            Status status,
            Integer input,
            Integer output,
            Integer read,
            Integer write,
            String cost) {
        return new Entry(
                status,
                id,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                input,
                output,
                read,
                write,
                cost == null ? null : new BigDecimal(cost),
                100,
                null);
    }
}
