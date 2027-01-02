package com.venfit.backend.agentclient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.sun.net.httpserver.HttpServer;
import com.venfit.backend.common.Access;
import com.venfit.backend.rfq.RfqApiTest;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@ExtendWith(OutputCaptureExtension.class)
class AgentTasksTests extends RfqApiTest {

    @Autowired Access access;
    @Autowired PlatformTransactionManager transactions;
    @Autowired StaleRecommendationRuns staleRuns;
    @TempDir Path directory;

    private final AgentRuns agent = mock(AgentRuns.class);

    private AgentTasks agentTasks;

    record Call(String bearer, String trace, JsonNode body) {}

    @BeforeEach
    void tasks() {
        jdbc.sql("DELETE FROM venfit.task_run").update();
        agentTasks = tasksFor(agent);
    }

    /** 명세 R-02의 input. payload에 더 있는 값은 보내지 않는다. */
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            quoteCharacter = '`',
            value = {
                "VENDOR_RECOMMEND|{\"evalRunId\":\"a\"}",
                "RECOMMEND_RERUN|{\"evalRunId\":\"a\"}",
                "RECOMMEND_MORE|{\"evalRunId\":\"a\",\"shownRound\":2}",
                "EVIDENCE_COLLECT|{\"evalRunId\":\"a\",\"targets\":[]}",
                "RFQ_DRAFT|{\"rfqId\":\"a\",\"rfqVendorIds\":[\"b\",\"c\"]}",
                "REMINDER_DRAFT|{\"rfqVendorIds\":[\"b\"]}",
                "REINQUIRY_DRAFT|{\"draftId\":\"a\",\"rfqVendorId\":\"b\",\"missingFields\":[\"납기\"]}",
                "NOTICE_DRAFT|{\"draftIds\":[\"a\"],\"rfqVendorIds\":[\"b\"],\"reason\":\"삭제\"}",
                "QUOTE_COMPARE|{\"quoteId\":\"a\"}",
                "NEGO_TARGET|{\"rfqVendorIds\":[\"b\"],\"quoteComparisonId\":\"a\"}",
                "NEGOTIATION_DRAFT|{\"draftId\":\"a\",\"draftVersionId\":\"b\"}",
                "LEGAL_REVIEW|{\"draftId\":\"a\",\"versionNo\":2,\"payloadHash\":\"b\"}",
                "FINAL_REVIEW|{\"quoteComparisonId\":\"a\"}"
            })
    void sendsTheInputOfTheSpecification(String task, String input) {
        UUID run = enqueue(task, input.replaceFirst("\\{", "{\"extra\":\"x\","));
        var expected = (ObjectNode) json.readTree(input);
        if (task.contains("RECOMMEND")) {
            expected.put("itemName", itemName());
        }
        agentTasks = tasksFor(agent, task);
        agentTasks.startNext();
        verify(agent)
                .start(
                        run,
                        task,
                        requestId(),
                        UUID.fromString(LINE),
                        expected,
                        false,
                        value("SELECT trace_id FROM venfit.task_run"));
        assertThat(count("task_run WHERE status = 'RUNNING' AND started_at IS NOT NULL"))
                .isEqualTo(1);
        agentTasks.startNext();
        verifyNoMoreInteractions(agent);
    }

    /** 실제로 등록되는 작업의 payload에도 필요한 값이 모두 있는지. */
    @Test
    void startsWhatTheScreenRegistered() {
        select(1001);
        request(1001L);
        agentTasks.startNext();
        verify(agent)
                .start(any(), eq("RFQ_DRAFT"), eq(requestId()), any(), any(), eq(false), any());
        assertThat(count("task_run WHERE status = 'FAILED'")).isZero();
    }

    @Test
    void leavesOtherTasksAlone() {
        enqueue("QUOTE_EXTRACT", "{}");
        enqueue("PUBLISH", "{}");
        agentTasks.startNext();
        verifyNoMoreInteractions(agent);
        assertThat(count("task_run WHERE status = 'PENDING'")).isEqualTo(2);
    }

    /** R-02의 자동 전달 대상이 아니라 설정에 적기 전에는 넘기지 않는다. */
    @Test
    void leavesMoreCandidatesPendingUntilConfigured() {
        enqueue("RECOMMEND_MORE", "{\"evalRunId\":\"a\",\"shownRound\":2}");
        agentTasks.startNext();
        verifyNoMoreInteractions(agent);
        assertThat(count("task_run WHERE status = 'PENDING'")).isEqualTo(1);
    }

    @Test
    void startsOnlyConfiguredTasksAndLeavesOthersPending() {
        enqueue("RFQ_DRAFT", "{\"rfqId\":\"a\",\"rfqVendorIds\":[\"b\"]}");
        UUID quoteCompare = enqueue("QUOTE_COMPARE", "{\"quoteId\":\"a\"}");
        UUID legalReview =
                enqueue(
                        "LEGAL_REVIEW",
                        "{\"draftId\":\"a\",\"versionNo\":1,\"payloadHash\":\"b\"}");
        AgentTasks selected = tasksFor(agent, " QUOTE_COMPARE , LEGAL_REVIEW ");

        selected.startNext();
        selected.startNext();
        selected.startNext();

        verify(agent)
                .start(
                        eq(quoteCompare),
                        eq("QUOTE_COMPARE"),
                        any(),
                        any(),
                        any(),
                        eq(false),
                        any());
        verify(agent)
                .start(eq(legalReview), eq("LEGAL_REVIEW"), any(), any(), any(), eq(false), any());
        verifyNoMoreInteractions(agent);
        assertThat(
                        count(
                                "task_run WHERE task = 'RFQ_DRAFT' AND status = 'PENDING' AND attempt_count = 0"))
                .isEqualTo(1);

        // 목록에 없던 작업은 나중에 목록에 넣으면 그때 넘어간다
        tasksFor(agent, "RFQ_DRAFT").startNext();
        verify(agent).start(any(), eq("RFQ_DRAFT"), any(), any(), any(), eq(false), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void startsAllTasksWhenConfiguredTasksAreBlank(String configured) {
        enqueue("RFQ_DRAFT", "{\"rfqId\":\"a\",\"rfqVendorIds\":[\"b\"]}");
        enqueue("FINAL_REVIEW", "{\"quoteComparisonId\":\"a\"}");
        AgentTasks all = tasksFor(agent, configured);

        all.startNext();
        all.startNext();

        verify(agent).start(any(), eq("RFQ_DRAFT"), any(), any(), any(), eq(false), any());
        verify(agent).start(any(), eq("FINAL_REVIEW"), any(), any(), any(), eq(false), any());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"rfqId\":\"a\"}",
                "{\"rfqId\":null,\"rfqVendorIds\":[\"b\"]}",
                "null",
                "[]"
            })
    void failsWhenTheInputIsIncomplete(String payload) {
        enqueue("RFQ_DRAFT", payload);
        agentTasks.startNext();
        verifyNoMoreInteractions(agent);
        assertThat(value("SELECT result ->> 'reason' FROM venfit.task_run"))
                .isEqualTo("INPUT_MISSING");
    }

    @Test
    void retriesALostAnswerWithTheSameRunIdAndTheNewToken() throws IOException {
        UUID run = recommendation();
        var calls = new CopyOnWriteArrayList<Call>();
        Path token = Files.writeString(directory.resolve("token"), "service-first\n");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/agent/v1/runs",
                ex -> {
                    try (ex) {
                        var body = json.readTree(ex.getRequestBody());
                        calls.add(
                                new Call(
                                        ex.getRequestHeaders().getFirst("Authorization"),
                                        ex.getRequestHeaders().getFirst("X-Trace-Id"),
                                        body));
                        if (calls.size() == 1) {
                            ex.sendResponseHeaders(503, -1);
                            return;
                        }
                        byte[] response =
                                json.writeValueAsBytes(
                                        Map.of("taskRunId", body.path("taskRunId").asString()));
                        ex.getResponseHeaders().set("Content-Type", "application/json");
                        ex.sendResponseHeaders(202, response.length);
                        ex.getResponseBody().write(response);
                    }
                });
        server.start();
        try {
            var real =
                    tasksFor(
                            new AgentRuns(
                                    "http://127.0.0.1:" + server.getAddress().getPort(), token));
            real.startNext();
            real.startNext();
            assertThat(calls).hasSize(1);
            Files.writeString(token, "service-rotated\n");
            expireStart();
            real.startNext();
            real.startNext();
        } finally {
            server.stop(0);
        }
        assertThat(calls)
                .extracting(Call::bearer)
                .containsExactly("Bearer service-first", "Bearer service-rotated");
        assertThat(calls)
                .extracting(Call::trace)
                .containsOnly(value("SELECT trace_id FROM venfit.task_run"));
        assertThat(calls.getFirst().trace()).matches("[0-9a-f]{32}");
        assertThat(calls.get(0).body()).isEqualTo(calls.get(1).body());
        assertThat(calls.get(0).body())
                .isEqualTo(
                        json.valueToTree(
                                Map.of(
                                        "taskRunId",
                                        run,
                                        "task",
                                        "VENDOR_RECOMMEND",
                                        "purchaseRequestId",
                                        requestId(),
                                        "purchaseRequestLineId",
                                        LINE,
                                        "input",
                                        Map.of(
                                                "evalRunId",
                                                value(
                                                        "SELECT payload ->> 'evalRunId' FROM venfit.task_run"),
                                                "itemName",
                                                itemName()),
                                        "resume",
                                        false)));
    }

    @Test
    void twoPodsStartARunOnce() throws Exception {
        enqueue("QUOTE_COMPARE", "{\"quoteId\":\"a\"}");
        var calling = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(
                        x -> {
                            calling.countDown();
                            release.await(10, TimeUnit.SECONDS);
                            return null;
                        })
                .when(agent)
                .start(any(), any(), any(), any(), any(), anyBoolean(), any());
        var first = CompletableFuture.runAsync(agentTasks::startNext);
        assertThat(calling.await(10, TimeUnit.SECONDS)).isTrue();
        var other = mock(AgentRuns.class);
        tasksFor(other).startNext();
        release.countDown();
        first.get(10, TimeUnit.SECONDS);
        verifyNoMoreInteractions(other);
        verify(agent, times(1)).start(any(), any(), any(), any(), any(), anyBoolean(), any());
    }

    @Test
    void waitsWhileTheRequestOrTheLineIsOnHold() {
        recommendation();
        record("HOLD", null);
        record("HOLD", LINE);
        assertNotStarted();
        record("RESUME", LINE);
        assertNotStarted();
        record("HOLD", LINE);
        record("RESUME", null);
        assertNotStarted();

        record("RESUME", LINE);
        agentTasks.startNext();
        verify(agent, times(1)).start(any(), any(), any(), any(), any(), anyBoolean(), any());
    }

    @Test
    void onlyTheNoticeStartsAfterTheRequestIsDeleted() {
        jdbc.sql("UPDATE venfit.purchase_request SET deleted_at = now()").update();
        enqueue("RFQ_DRAFT", "{\"rfqId\":\"a\",\"rfqVendorIds\":[]}");
        assertNotStarted();
        enqueue("NOTICE_DRAFT", "{\"draftIds\":[],\"rfqVendorIds\":[],\"reason\":\"삭제\"}");
        record("HOLD", LINE);
        agentTasks.startNext();
        agentTasks.startNext();
        verify(agent, times(1))
                .start(any(), eq("NOTICE_DRAFT"), any(), any(), any(), eq(false), any());
        verifyNoMoreInteractions(agent);
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 403, 404, 409, 422})
    void stopsAtOnceWhenAgentRejectsTheRequest(int status) {
        recommendation();
        doThrow(new HttpClientErrorException(HttpStatus.valueOf(status)))
                .when(agent)
                .start(any(), any(), any(), any(), any(), anyBoolean(), any());
        agentTasks.startNext();
        assertStartFailed();
        expireStart();
        agentTasks.startNext();
        verify(agent, times(1)).start(any(), any(), any(), any(), any(), anyBoolean(), any());
    }

    @Test
    void stopsAfterFiveTemporaryFailures() {
        recommendation();
        doThrow(
                        new ResourceAccessException("연결 실패"),
                        new HttpClientErrorException(HttpStatus.UNAUTHORIZED),
                        new HttpClientErrorException(HttpStatus.TOO_MANY_REQUESTS),
                        new HttpServerErrorException(HttpStatus.SERVICE_UNAVAILABLE),
                        new ResourceAccessException("시간 초과"))
                .when(agent)
                .start(any(), any(), any(), any(), any(), anyBoolean(), any());
        for (int i = 1; i <= 5; i++) {
            assertThat(count("task_run WHERE status = 'FAILED'")).isZero();
            agentTasks.startNext();
            verify(agent, times(i)).start(any(), any(), any(), any(), any(), anyBoolean(), any());
            expireStart();
        }
        assertStartFailed();
        agentTasks.startNext();
        verify(agent, times(5)).start(any(), any(), any(), any(), any(), anyBoolean(), any());
    }

    @Test
    void closesRunLeftBehindDuringTheLastAttempt() {
        recommendation();
        jdbc.sql("UPDATE venfit.task_run SET status = 'RUNNING', attempt_count = 5").update();
        expireStart();
        agentTasks.startNext();
        assertStartFailed();
        verifyNoMoreInteractions(agent);
    }

    @ParameterizedTest
    @ValueSource(strings = {"VENDOR_RECOMMEND", "RECOMMEND_RERUN", "EVIDENCE_COLLECT"})
    void expiresAStartedRecommendationAndReleasesItsVendor(String task) throws Exception {
        UUID run = recommendation();
        jdbc.sql("DELETE FROM venfit.notification").update();
        jdbc.sql("UPDATE venfit.purchase_request SET buyer_emp_no = 'P20101'").update();
        jdbc.sql(
                        """
                        UPDATE venfit.task_run SET task = ?, status = 'RUNNING', started_at = now() - interval '31 minutes'
                        WHERE task_run_id = ?
                        """)
                .params(task, run)
                .update();
        UUID owner =
                jdbc.sql(
                                """
                                INSERT INTO venfit.collection_call (tenant_id, purchase_request_line_id, eval_run_id, request_id, request_body, call_no, calls_remaining)
                                SELECT tenant_id, purchase_request_line_id, eval_run_id, gen_random_uuid(), '{}', 1, 2
                                FROM venfit.eval_run RETURNING request_id
                                """)
                        .query(UUID.class)
                        .single();
        jdbc.sql(
                        """
                        INSERT INTO venfit.vendor_refresh_lock (vendor_id, tenant_id, is_updating, owner_token, owner_run_id, started_at, lease_until)
                        SELECT 1001, tenant_id, true, ?, eval_run_id, now(), now() + interval '10 minutes'
                        FROM venfit.eval_run
                        """)
                .param(owner)
                .update();

        var firstPod = CompletableFuture.runAsync(staleRuns::expire);
        var otherPod = new StaleRecommendationRuns(access, jdbc, transactions, "30");
        var secondPod = CompletableFuture.runAsync(otherPod::expire);
        CompletableFuture.allOf(firstPod, secondPod).get(10, TimeUnit.SECONDS);

        assertStartFailed();
        assertThat(value("SELECT result ->> 'reason' FROM venfit.task_run"))
                .isEqualTo("FINISH_TIMEOUT");
        assertThat(
                        count(
                                "vendor_refresh_lock WHERE NOT is_updating AND owner_token IS NULL AND lease_until IS NULL"))
                .isEqualTo(1);
        assertThat(
                        count(
                                "notification WHERE kind = 'RECOMMEND_DONE' AND recipient_emp_no = 'P20101'"))
                .isEqualTo(1);
        assertThat(
                        write(
                                        "/api/v1/purchase-request-lines/"
                                                + LINE
                                                + "/recommendation/rerun",
                                        key(),
                                        Map.of(
                                                "conditions",
                                                List.of(
                                                        Map.of(
                                                                "text",
                                                                "당일 출고",
                                                                "isRequired",
                                                                true))))
                                .status())
                .isEqualTo(202);
    }

    @ParameterizedTest
    @CsvSource(
            value = {
                "VENDOR_RECOMMEND, RUNNING, now() - interval '29 minutes', -",
                "RECOMMEND_RERUN, RUNNING, NULL, -",
                "EVIDENCE_COLLECT, STOPPED, now() - interval '31 minutes', BUYER_HOLD",
                "QUOTE_COMPARE, RUNNING, now() - interval '31 minutes', -"
            },
            nullValues = "-")
    void leavesOtherRunsAlone(String task, String status, String started, String stopReason) {
        recommendation();
        jdbc.sql(
                        "UPDATE venfit.task_run SET task = ?, status = ?, started_at = "
                                + started
                                + ", stop_reason = ?, ended_at = CASE WHEN ? = 'STOPPED' THEN now() END")
                .params(task, status, stopReason, status)
                .update();

        staleRuns.expire();

        assertThat(value("SELECT status FROM venfit.task_run")).isEqualTo(status);
        assertThat(count("eval_run WHERE status = 'CANDIDATE_LOOKUP'")).isEqualTo(1);
    }

    @Test
    void aCleanupErrorRollsBackOnlyThatRun() {
        recommendation();
        recommendation();
        jdbc.sql(
                        "UPDATE venfit.task_run SET status = 'RUNNING', started_at = now() - interval '31 minutes'")
                .update();
        var failingJdbc = spy(jdbc);
        doThrow(new IllegalStateException())
                .doCallRealMethod()
                .when(failingJdbc)
                .sql(startsWith("WITH ended AS ("));

        new StaleRecommendationRuns(access, failingJdbc, transactions, "30").expire();

        assertThat(count("task_run WHERE status = 'FAILED'")).isEqualTo(1);
        assertThat(
                        count(
                                "task_run WHERE status = 'RUNNING' AND ended_at IS NULL AND result IS NULL"))
                .isEqualTo(1);
        assertThat(count("eval_run WHERE status = 'FAILED'")).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "invalid"})
    void rejectsInvalidTimeoutAtStartup(String minutes) {
        new ApplicationContextRunner()
                .withUserConfiguration(StaleRecommendationRuns.class)
                .withBean(Access.class, () -> access)
                .withBean(JdbcClient.class, () -> jdbc)
                .withBean(PlatformTransactionManager.class, () -> transactions)
                .withPropertyValues("venfit.agent.recommendation-timeout-minutes=" + minutes)
                .run(c -> assertThat(c).hasFailed());
    }

    /** 빈 독촉 초안이 남으면 다음 날 독촉을 만들지 못한다. 내용이 있는 초안은 둔다. */
    @ParameterizedTest
    @CsvSource({"0, CLOSED", "1, WRITING"})
    void failedReminderClosesOnlyTheEmptyDraft(int version, String expected) {
        select(1001);
        String vendor = request(1001L).getFirst();
        jdbc.sql("DELETE FROM venfit.task_run").update();
        prepare("REMINDER_MAIL", vendor);
        jdbc.sql("UPDATE venfit.draft SET current_version_no = ? WHERE kind = 'REMINDER_MAIL'")
                .param(version)
                .update();
        enqueue("REMINDER_DRAFT", "{\"rfqVendorIds\":[\"" + vendor + "\"]}");
        doThrow(new HttpClientErrorException(HttpStatus.UNPROCESSABLE_CONTENT))
                .when(agent)
                .start(any(), any(), any(), any(), any(), anyBoolean(), any());
        agentTasks.startNext();
        assertThat(value("SELECT status FROM venfit.draft WHERE kind = 'REMINDER_MAIL'"))
                .isEqualTo(expected);
    }

    /** E-03. 추천이 끝난 품목행마다 담당자에게 한 번만 알리고, 결과를 문구로 구분한다. */
    @ParameterizedTest
    @CsvSource({
        "false, DONE, true, 업체 추천이 끝났습니다.",
        "false, DONE, false, 업체 추천이 끝났지만 추천할 업체가 없습니다.",
        "false, FAILED, false, 업체 추천에 실패했습니다.",
        "false, STOPPED, false, 업체 추천이 중단됐습니다.",
        "true, DONE, true, 업체 추천이 끝났습니다.",
        "true, DONE, false, 업체 추천이 끝났지만 추천할 업체가 없습니다.",
        "true, FAILED, false, 업체 추천에 실패했습니다.",
        "true, STOPPED, false, 업체 추천이 중단됐습니다."
    })
    void notifiesTheBuyerOnceWhenRecommendationEnds(
            boolean rerun, RunFinishes.Status status, boolean recommended, String message) {
        jdbc.sql("DELETE FROM venfit.notification").update();
        jdbc.sql("UPDATE venfit.purchase_request SET buyer_emp_no = 'P20101'").update();
        jdbc.sql("UPDATE venfit.purchase_request_line SET recommended_at = NULL").update();
        if (!rerun && !recommended) {
            jdbc.sql("UPDATE venfit.eval_candidate SET status = 'EXCLUDED', rank = NULL").update();
        }
        var finishes = new RunFinishes(jdbc, access);
        UUID run = recommendation();
        jdbc.sql("UPDATE venfit.task_run SET status = 'RUNNING'").update();
        if (rerun) {
            finishes.finish(run, RunFinishes.Status.DONE, null);
            UUID eval = rerunEvaluation(recommended);
            run = enqueue("RECOMMEND_RERUN", "{\"evalRunId\":\"" + eval + "\"}");
            jdbc.sql("UPDATE venfit.task_run SET status = 'RUNNING' WHERE task_run_id = ?")
                    .param(run)
                    .update();
        }
        finishes.finish(run, status, "TOKEN_LIMIT");
        finishes.finish(run, status, "TOKEN_LIMIT");
        assertThat(
                        jdbc.sql(
                                        """
                                        SELECT n.recipient_emp_no || ' ' || n.kind || ' ' || (n.target_ref -> 'purchaseRequestLineIds' ->> 0) || ' ' || n.message
                                        FROM venfit.notification n JOIN venfit.task_run t ON n.event_id = 'RECOMMEND_DONE/' || (t.payload ->> 'evalRunId')
                                        WHERE t.task_run_id = ?
                                        """)
                                .param(run)
                                .query(String.class)
                                .list())
                .containsExactly("P20101 RECOMMEND_DONE " + LINE + " " + message);
        assertThat(count("notification")).isEqualTo(rerun ? 2 : 1);
        int done = status == RunFinishes.Status.DONE ? 1 : 0;
        assertThat(
                        jdbc.sql(
                                        "SELECT count(*) FROM venfit.work_record WHERE kind = 'RECOMMEND_DONE' AND task_run_id = ?")
                                .param(run)
                                .query(Integer.class)
                                .single())
                .isEqualTo(done);
        assertThat(count("work_record WHERE kind = 'RECOMMEND_DONE'"))
                .isEqualTo(rerun ? done + 1 : done);
        assertThat(count("purchase_request_line WHERE recommended_at IS NOT NULL"))
                .isEqualTo(rerun ? 1 : done);
    }

    /** 알림을 받을 담당자가 없거나 품목행이 끝났어도 기록은 남는다. */
    @Test
    void recordsTheRecommendationEvenWithoutANotification() {
        jdbc.sql("DELETE FROM venfit.notification").update();
        jdbc.sql("UPDATE venfit.purchase_request SET buyer_emp_no = NULL").update();
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET closed_at = now(), closed_reason = 'LINE_DELETED'")
                .update();
        UUID run = recommendation();
        jdbc.sql("UPDATE venfit.task_run SET status = 'RUNNING'").update();
        new RunFinishes(jdbc, access).finish(run, RunFinishes.Status.DONE, null);
        assertThat(count("work_record WHERE kind = 'RECOMMEND_DONE'")).isEqualTo(1);
        assertThat(count("notification")).isZero();
    }

    /** 에이전트가 202보다 먼저 T-34를 부를 수 있다. */
    @Test
    void keepsARunThatFinishedBeforeTheAnswer() {
        enqueue("QUOTE_COMPARE", "{\"quoteId\":\"a\"}");
        doAnswer(
                        x -> {
                            new RunFinishes(jdbc, access)
                                    .finish(x.getArgument(0), RunFinishes.Status.DONE, null);
                            return null;
                        })
                .when(agent)
                .start(any(), any(), any(), any(), any(), anyBoolean(), any());
        agentTasks.startNext();
        assertThat(count("task_run WHERE status = 'DONE' AND ended_at IS NOT NULL")).isEqualTo(1);
    }

    @Test
    void logsStartedTaskAndRunIdOnlyOnSuccess(CapturedOutput output) {
        UUID run = enqueue("QUOTE_COMPARE", "{\"quoteId\":\"a\"}");
        agentTasks.startNext();
        assertThat(output.getAll()).contains("에이전트 작업 시작 task=QUOTE_COMPARE task_run_id=" + run);
        assertThat(MDC.get("trace_id")).isNull();

        UUID failed = enqueue("QUOTE_COMPARE", "{\"quoteId\":\"b\"}");
        doThrow(new HttpClientErrorException(HttpStatus.BAD_REQUEST))
                .when(agent)
                .start(any(), any(), any(), any(), any(), anyBoolean(), any());
        agentTasks.startNext();
        assertThat(output.getAll())
                .doesNotContain("에이전트 작업 시작 task=QUOTE_COMPARE task_run_id=" + failed);
        assertThat(MDC.get("trace_id")).isNull();
    }

    @Test
    void runsOnlyWhenTurnedOnAndWithoutTheQueue() {
        enqueue("QUOTE_COMPARE", "{\"quoteId\":\"a\"}");
        var context =
                new ApplicationContextRunner()
                        .withUserConfiguration(AgentTasksConfiguration.class)
                        .withBean(Access.class, () -> access)
                        .withBean(JdbcClient.class, () -> jdbc)
                        .withBean(PlatformTransactionManager.class, () -> transactions)
                        .withBean(JsonMapper.class, () -> json)
                        .withPropertyValues(
                                "AGENT_API_URL=http://127.0.0.1:1",
                                "AGENT_API_TOKEN_FILE=" + directory.resolve("token"));
        context.run(c -> assertThat(c).doesNotHaveBean(AgentTasks.class));
        context.withPropertyValues("venfit.agent.runs-enabled=true")
                .run(c -> {
                    assertThat(c).hasSingleBean(AgentTasks.class);
                    // 저절로 시작을 시도하는지. 연결할 에이전트가 없어 시도 횟수만 오른다
                    await().atMost(Duration.ofSeconds(20))
                            .untilAsserted(() ->
                                    assertThat(count("task_run WHERE attempt_count = 1"))
                                            .isEqualTo(1));
                });
        context.withPropertyValues(
                        "venfit.agent.runs-enabled=true",
                        "venfit.agent.run-tasks=QUOTE_COMPARE, UNKNOWN_TASK")
                .run(c -> {
                    assertThat(c).hasFailed();
                    assertThat(c.getStartupFailure())
                            .rootCause()
                            .isInstanceOf(IllegalArgumentException.class)
                            .hasMessageContaining("UNKNOWN_TASK");
                });
    }

    /** 빈 이름은 오타로 본다. 모두 허용하면 빼려던 작업까지 넘어간다. */
    @ParameterizedTest
    @ValueSource(strings = {",", " , , ", "QUOTE_COMPARE,"})
    void refusesAnEmptyTaskName(String configured) {
        assertThatThrownBy(() -> tasksFor(agent, configured))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private AgentTasks tasksFor(AgentRuns runs) {
        return tasksFor(runs, "");
    }

    private AgentTasks tasksFor(AgentRuns runs, String runTasks) {
        return new AgentTasks(access, jdbc, transactions, json, runs, runTasks);
    }

    private String itemName() {
        return value(
                "SELECT item_name FROM venfit.purchase_request_line WHERE purchase_request_line_id = '"
                        + LINE
                        + "'");
    }

    /** 품목행이 속한 구매요청 */
    private UUID requestId() {
        return UUID.fromString(
                value(
                        "SELECT purchase_request_id FROM venfit.purchase_request_line WHERE purchase_request_line_id = '"
                                + LINE
                                + "'"));
    }

    private UUID recommendation() {
        return enqueue(
                "VENDOR_RECOMMEND",
                "{\"evalRunId\":\""
                        + value(
                                "UPDATE venfit.eval_run SET status = 'CANDIDATE_LOOKUP', completed_at = NULL RETURNING eval_run_id")
                        + "\"}");
    }

    private UUID rerunEvaluation(boolean recommended) {
        UUID eval =
                jdbc.sql(
                                """
                                INSERT INTO venfit.eval_run (tenant_id, purchase_request_line_id, trigger, parent_run_id, request_key, status, criteria)
                                SELECT tenant_id, purchase_request_line_id, 'ADDED_CONDITION', eval_run_id, 'rerun', 'RANKING', criteria
                                FROM venfit.eval_run
                                RETURNING eval_run_id
                                """)
                        .query(UUID.class)
                        .single();
        if (recommended) {
            jdbc.sql(
                            """
                            INSERT INTO venfit.eval_candidate (tenant_id, eval_run_id, vendor_id, spec_match, is_existing_supplier, status, rank, shown_round)
                            SELECT tenant_id, ?, vendor_id, spec_match, is_existing_supplier, status, rank, shown_round
                            FROM venfit.eval_candidate WHERE rank = 1
                            """)
                    .param(eval)
                    .update();
        }
        return eval;
    }

    private UUID enqueue(String task, String payload) {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.task_run (tenant_id, start_kind, event_id, task, status, purchase_request_id, purchase_request_line_id, actor, payload)
                        SELECT tenant_id, 'USER_ACTION', gen_random_uuid()::text, ?, 'PENDING', purchase_request_id, purchase_request_line_id, 'P20101', ?::jsonb
                        FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?::uuid
                        RETURNING task_run_id
                        """)
                .params(List.of(task, payload, LINE))
                .query(UUID.class)
                .single();
    }

    private void assertNotStarted() {
        agentTasks.startNext();
        verifyNoMoreInteractions(agent);
        assertThat(count("task_run WHERE status = 'PENDING' AND attempt_count = 0")).isEqualTo(1);
    }

    private void record(String kind, String lineId) {
        jdbc.sql(
                        """
                        INSERT INTO venfit.work_record (tenant_id, purchase_request_id, purchase_request_line_id, kind, actor_kind)
                        SELECT tenant_id, purchase_request_id, ?::uuid, ?, 'USER' FROM venfit.purchase_request
                        """)
                .params(lineId, kind)
                .update();
    }

    private void expireStart() {
        jdbc.sql("UPDATE venfit.task_run SET updated_at = now() - interval '301 seconds'").update();
    }

    private void assertStartFailed() {
        assertThat(
                        count(
                                "task_run WHERE status = 'FAILED' AND ended_at IS NOT NULL AND result ->> 'reason' IS NOT NULL"))
                .isEqualTo(1);
        assertThat(count("eval_run WHERE status = 'FAILED' AND completed_at IS NOT NULL"))
                .isEqualTo(1);
    }
}
