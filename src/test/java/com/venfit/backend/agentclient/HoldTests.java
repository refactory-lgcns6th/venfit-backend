package com.venfit.backend.agentclient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.sun.net.httpserver.HttpServer;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.rfq.RfqApiTest;
import com.venfit.backend.rfq.WorkRecords;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import tools.jackson.databind.JsonNode;

/** 업무 보류와 재개(U-121~U-124). */
class HoldTests extends RfqApiTest {

    private static final String LINE_PATH = "/api/v1/purchase-request-lines/" + LINE;
    private static final String REQUEST = "10000000-0000-4000-8000-000000000001";
    private static final String REQUEST_PATH = "/api/v1/purchase-requests/" + REQUEST;

    @Autowired Access access;
    @Autowired PlatformTransactionManager transactions;
    @Autowired StaleRecommendationRuns staleRuns;
    @MockitoBean AgentTasks running;
    @MockitoSpyBean WorkRecords records;
    @TempDir Path directory;

    private final AgentRuns agent = mock(AgentRuns.class);
    private AgentTasks tasks;
    private RunFinishes finishes;

    @BeforeEach
    void prepare() {
        tasks = new AgentTasks(access, jdbc, transactions, json, agent, "");
        finishes = new RunFinishes(jdbc, access);
    }

    /** 멈춘 추천은 닫히지 않고, 재개하면 같은 실행으로 이어 간다. */
    @Test
    void resumesTheSameRunFromWhereItStopped() {
        UUID run = recommendation();
        tasks.startNext();
        verify(agent).start(any(), any(), any(), any(), any(), eq(false), any());
        jdbc.sql(
                        "UPDATE venfit.task_run SET started_at = now() - interval '31 minutes' WHERE task_run_id = ?")
                .param(run)
                .update();

        var held = write(LINE_PATH + "/hold", key(), Map.of("reason", "규격 확인"));
        assertThat(held.status()).isEqualTo(200);
        assertThat(held.data().path("purchaseRequestId").asString()).isEqualTo(REQUEST);
        assertThat(held.data().path("purchaseRequestLineId").asString()).isEqualTo(LINE);
        assertThat(held.data().path("kind").asString()).isEqualTo("HOLD");
        assertThat(held.data().path("scope").asString()).isEqualTo("LINE");
        assertThat(held.data().has("createdAt")).isTrue();
        assertThat(held.data().has("reapprovalDraftIds")).isFalse();
        assertThat(state()).isEqualTo("STOPPED/BUYER_HOLD");
        staleRuns.expire();
        assertThat(state()).isEqualTo("STOPPED/BUYER_HOLD");
        // 에이전트가 같은 종료를 알려도 추천과 상태를 닫지 않는다
        finishes.finish(run, RunFinishes.Status.STOPPED, "BUYER_HOLD");
        assertThat(count("eval_run WHERE status = 'CANDIDATE_LOOKUP'")).isEqualTo(1);

        var resumed = write(LINE_PATH + "/resume", key(), Map.of("reason", "확인함"));
        assertThat(resumed.data().path("kind").asString()).isEqualTo("RESUME");
        assertThat(resumed.data().path("reapprovalDraftIds").isArray()).isTrue();
        assertThat(state()).isEqualTo("PENDING/null");
        assertThat(count("task_run WHERE status = 'PENDING' AND started_at IS NULL")).isEqualTo(1);
        // 시작 응답을 잃어도 다시 재개로 보낸다
        doThrow(new ResourceAccessException("시간 초과"))
                .doNothing()
                .when(agent)
                .start(any(), any(), any(), any(), any(), eq(true), any());
        tasks.startNext();
        jdbc.sql("UPDATE venfit.task_run SET updated_at = now() - interval '301 seconds'").update();
        tasks.startNext();
        staleRuns.expire();
        assertThat(
                        count(
                                "task_run WHERE status = 'RUNNING' AND started_at > now() - interval '30 minutes'"))
                .isEqualTo(1);
        var input =
                json.valueToTree(
                        Map.of(
                                "evalRunId",
                                value("SELECT eval_run_id FROM venfit.eval_run"),
                                "itemName",
                                value(
                                        "SELECT item_name FROM venfit.purchase_request_line WHERE purchase_request_line_id = '"
                                                + LINE
                                                + "'")));
        verify(agent, times(2))
                .start(
                        run,
                        "VENDOR_RECOMMEND",
                        UUID.fromString(REQUEST),
                        UUID.fromString(LINE),
                        input,
                        true,
                        value("SELECT trace_id FROM venfit.task_run"));

        // 재개한 뒤에 멈췄다는 알림이 늦게 와도 다시 이어 간다
        String elapsed = "SELECT payload ->> 'elapsedSeconds' FROM venfit.task_run";
        double before = Double.parseDouble(value(elapsed));
        jdbc.sql(
                        "UPDATE venfit.task_run SET started_at = now() - interval '60 seconds' WHERE task_run_id = ?")
                .param(run)
                .update();
        String first = null;
        for (int i = 0; i < 2; i++) { // 응답을 잃고 다시 알려도 같다
            finishes.finish(run, RunFinishes.Status.STOPPED, "BUYER_HOLD");
            assertThat(state()).isEqualTo("PENDING/null");
            if (i == 0) {
                first = value(elapsed);
                assertThat(Double.parseDouble(first)).isGreaterThanOrEqualTo(before + 60);
            } else {
                assertThat(value(elapsed)).isEqualTo(first);
            }
        }
        tasks.startNext();
        verify(agent, times(3))
                .start(
                        run,
                        "VENDOR_RECOMMEND",
                        UUID.fromString(REQUEST),
                        UUID.fromString(LINE),
                        input,
                        true,
                        value("SELECT trace_id FROM venfit.task_run"));
        finishes.finish(run, RunFinishes.Status.DONE, null);
        assertThat(count("eval_run WHERE status = 'DONE'")).isEqualTo(1);
    }

    /** 보류 재개가 409 NOT_RESUMABLE로 거절되면 새 실행 ID로 처음부터 다시 시작하고, 이전 실행의 늦은 알림은 막는다. */
    @Test
    void restartsWithANewRunWhenAgentSaysNotResumable() {
        UUID oldRun = recommendation();
        tasks.startNext();
        write(LINE_PATH + "/hold", key(), Map.of("reason", "규격 확인"));
        write(LINE_PATH + "/resume", key(), Map.of("reason", "확인함"));

        doThrow(
                        conflict(
                                "{\"error\":{\"code\":\"NOT_RESUMABLE\",\"message\":\"checkpoint missing\"}}"))
                .when(agent)
                .start(eq(oldRun), any(), any(), any(), any(), eq(true), any());
        tasks.startNext();

        assertThat(count("task_run")).isEqualTo(2);
        assertThat(state(oldRun)).isEqualTo("STOPPED/BUYER_HOLD");
        assertThat(count("eval_run WHERE status = 'CANDIDATE_LOOKUP'")).isEqualTo(1);

        UUID newRun =
                UUID.fromString(
                        value(
                                "SELECT task_run_id FROM venfit.task_run WHERE task_run_id <> '"
                                        + oldRun
                                        + "'"));
        assertThat(state(newRun)).isEqualTo("PENDING/null");
        assertThat(
                        value(
                                "SELECT payload ->> 'resumedFrom' FROM venfit.task_run WHERE task_run_id = '"
                                        + newRun
                                        + "'"))
                .isEqualTo(oldRun.toString());
        assertThat(
                        count(
                                "task_run WHERE task_run_id = '"
                                        + newRun
                                        + "' AND jsonb_exists(payload, 'resume')"))
                .isZero();

        // 새 실행이 생긴 뒤 이전 실행으로 늦은 T-34가 와도 새 실행과 추천 상태를 건드리지 않는다
        assertThatThrownBy(() -> finishes.finish(oldRun, RunFinishes.Status.DONE, null))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> finishes.finish(oldRun, RunFinishes.Status.FAILED, "TOOL_ERROR"))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() ->
                        finishes.finish(oldRun, RunFinishes.Status.STOPPED, "TOOL_NOT_ALLOWED"))
                .isInstanceOf(ApiException.class);
        finishes.finish(oldRun, RunFinishes.Status.STOPPED, "BUYER_HOLD");
        assertThat(state(oldRun)).isEqualTo("STOPPED/BUYER_HOLD");
        assertThat(state(newRun)).isEqualTo("PENDING/null");
        assertThat(count("eval_run WHERE status = 'CANDIDATE_LOOKUP'")).isEqualTo(1);

        // 새 실행은 resume=false로 시작하고, payload의 resumedFrom은 R-02 input에 포함하지 않는다
        var input =
                json.valueToTree(
                        Map.of(
                                "evalRunId",
                                value("SELECT eval_run_id FROM venfit.eval_run"),
                                "itemName",
                                value(
                                        "SELECT item_name FROM venfit.purchase_request_line WHERE purchase_request_line_id = '"
                                                + LINE
                                                + "'")));
        tasks.startNext();
        verify(agent)
                .start(
                        eq(newRun),
                        eq("VENDOR_RECOMMEND"),
                        eq(UUID.fromString(REQUEST)),
                        eq(UUID.fromString(LINE)),
                        eq(input),
                        eq(false),
                        any());
        assertThat(state(newRun)).isEqualTo("RUNNING/null");

        // 다시 보류하고 풀어도 이미 새 실행을 만든 기존 실행은 다시 PENDING으로 돌리지 않는다
        write(LINE_PATH + "/hold", key(), Map.of("reason", "재확인"));
        write(LINE_PATH + "/resume", key(), Map.of("reason", "재개"));
        assertThat(state(oldRun)).isEqualTo("STOPPED/BUYER_HOLD");
        assertThat(state(newRun)).isEqualTo("PENDING/null");
        assertThat(count("task_run")).isEqualTo(2);

        tasks.startNext();
        finishes.finish(newRun, RunFinishes.Status.DONE, null);
        assertThat(state(newRun)).isEqualTo("DONE/null");
        assertThat(count("eval_run WHERE status = 'DONE'")).isEqualTo(1);
    }

    /** 보류가 품목행을 잠근 사이에 재시작이 겹쳐도 서로 기다리지 않고, 멈춘 실행의 새 실행을 만들지 않는다. */
    @Test
    void restartWaitsForAHoldInProgress() throws Exception {
        UUID run = recommendation();
        tasks.startNext();
        write(LINE_PATH + "/hold", key(), Map.of("reason", "x"));
        write(LINE_PATH + "/resume", key(), Map.of("reason", "x"));
        doThrow(conflict("{\"code\":\"NOT_RESUMABLE\"}"))
                .when(agent)
                .start(eq(run), any(), any(), any(), any(), eq(true), any());
        var restarting = new AtomicReference<CompletableFuture<Void>>();
        doAnswer(
                        call -> {
                            restarting.set(CompletableFuture.runAsync(tasks::startNext));
                            // 재시작이 이 트랜잭션의 잠금을 기다릴 때까지 보류를 멈춰 둔다
                            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                            while (!jdbc.sql(
                                            "SELECT EXISTS (SELECT 1 FROM pg_locks WHERE NOT granted AND pg_backend_pid() = ANY (pg_blocking_pids(pid)))")
                                    .query(Boolean.class)
                                    .single()) {
                                assertThat(System.nanoTime()).isLessThan(deadline);
                                Thread.onSpinWait();
                            }
                            return call.callRealMethod();
                        })
                .when(records)
                .hold(any(), any(), any(), any(), any(), any(), any());

        var held = write(LINE_PATH + "/hold", key(), Map.of("reason", "x"));

        restarting.get().get(10, TimeUnit.SECONDS);
        assertThat(held.status()).isEqualTo(200);
        assertThat(count("task_run")).isEqualTo(1);
        assertThat(state()).isEqualTo("STOPPED/BUYER_HOLD");
    }

    /** NOT_RESUMABLE이 아닌 409나 resume=false에서의 409 NOT_RESUMABLE은 기존처럼 실패 처리한다. */
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "true|{\"error\":{\"code\":\"ALREADY_RUNNING\"}}",
                "true|",
                "false|{\"error\":{\"code\":\"NOT_RESUMABLE\"}}"
            })
    void failsOnOtherConflictOrNonResumeNotResumable(boolean resume, String body) {
        UUID run = recommendation();
        if (resume) {
            tasks.startNext();
            write(LINE_PATH + "/hold", key(), Map.of("reason", "규격 확인"));
            write(LINE_PATH + "/resume", key(), Map.of("reason", "확인함"));
        }
        doThrow(conflict(body == null ? "" : body))
                .when(agent)
                .start(eq(run), any(), any(), any(), any(), eq(resume), any());
        tasks.startNext();

        assertThat(count("task_run")).isEqualTo(1);
        assertThat(state(run)).isEqualTo("FAILED/null");
        assertThat(count("eval_run WHERE status = 'FAILED' AND completed_at IS NOT NULL"))
                .isEqualTo(1);
    }

    /** 멈추라는 알림보다 먼저 끝난 실행은 재개를 기다리지 않고 끝낸다. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void acceptsAResultThatCrossedTheHold(boolean resumed) {
        UUID run = recommendation();
        tasks.startNext();
        write(LINE_PATH + "/hold", key(), Map.of("reason", "x"));
        if (resumed) {
            write(LINE_PATH + "/resume", key(), Map.of("reason", "x"));
        }
        finishes.finish(run, RunFinishes.Status.DONE, null);
        assertThat(state()).isEqualTo("DONE/null");
        assertThat(count("eval_run WHERE status = 'DONE'")).isEqualTo(1);
    }

    /** 보류로 도구가 막혀 실패했다고 알려도 재개할 수 있게 남긴다. */
    @ParameterizedTest
    @CsvSource({"FAILED,TOOL_ERROR", "STOPPED,TOOL_NOT_ALLOWED"})
    void keepsTheRunResumableWhenTheHoldMadeItFail(RunFinishes.Status status, String reason) {
        UUID run = recommendation();
        tasks.startNext();
        write(LINE_PATH + "/hold", key(), Map.of("reason", "x"));
        assertThatThrownBy(() -> finishes.finish(run, status, reason))
                .isInstanceOf(ApiException.class);
        assertThat(state()).isEqualTo("STOPPED/BUYER_HOLD");
        write(LINE_PATH + "/resume", key(), Map.of("reason", "x"));
        assertThatThrownBy(() -> finishes.finish(run, status, reason))
                .isInstanceOf(ApiException.class);
        assertThat(state()).isEqualTo("PENDING/null");
        assertThat(count("eval_run WHERE status = 'CANDIDATE_LOOKUP'")).isEqualTo(1);
    }

    /** 재개를 기다리다 다시 보류한 실행은 늦은 알림으로 바꾸지 않는다. 바꾸는 중에 온 재개가 놓친다. */
    @Test
    void lateNoticeLeavesAWaitingRunAlone() {
        UUID run = recommendation();
        tasks.startNext();
        write(LINE_PATH + "/hold", key(), Map.of("reason", "x"));
        write(LINE_PATH + "/resume", key(), Map.of("reason", "x"));
        write(LINE_PATH + "/hold", key(), Map.of("reason", "x"));
        finishes.finish(run, RunFinishes.Status.STOPPED, "BUYER_HOLD");
        assertThat(state()).isEqualTo("PENDING/null");
        tasks.startNext();
        assertThat(state()).isEqualTo("PENDING/null");
        write(LINE_PATH + "/resume", key(), Map.of("reason", "x"));
        tasks.startNext();
        assertThat(state()).isEqualTo("RUNNING/null");
    }

    @Test
    void tellsTheAgentOncePerHold() {
        UUID run = recommendation();
        tasks.startNext();
        String key = key();
        write(LINE_PATH + "/hold", key, Map.of("reason", "x"));
        write(LINE_PATH + "/hold", key, Map.of("reason", "x"));
        verify(running, times(1)).stop(List.of(run));
    }

    @Test
    void approvedMailIsNotSentUntilResumed() {
        var draft = draft();
        write(REQUEST_PATH + "/hold", key(), Map.of("reason", "예산 확인"));
        assertThat(approve(draft, key()).code()).isEqualTo("BUYER_HOLD");
        write(REQUEST_PATH + "/resume", key(), Map.of("reason", "확인함"));
        assertThat(approve(draft, key()).status()).isEqualTo(202);
    }

    @Test
    void requestAndLineHoldsAreReleasedSeparately() {
        recommendation();
        tasks.startNext();
        var whole = write(REQUEST_PATH + "/hold", key(), Map.of("reason", "전체"));
        assertThat(whole.data().path("scope").asString()).isEqualTo("PR");
        assertThat(whole.data().has("purchaseRequestLineId")).isFalse();
        assertThat(count("work_record WHERE kind = 'HOLD' AND purchase_request_line_id IS NULL"))
                .isEqualTo(1);
        // 전체 보류는 품목행 재개로 풀리지 않는다
        assertThat(write(LINE_PATH + "/resume", key(), Map.of("reason", "x")).code())
                .isEqualTo("NOT_RESUMABLE");
        write(LINE_PATH + "/hold", key(), Map.of("reason", "품목"));
        write(REQUEST_PATH + "/resume", key(), Map.of("reason", "전체 재개"));
        assertThat(state()).isEqualTo("STOPPED/BUYER_HOLD");
        write(LINE_PATH + "/resume", key(), Map.of("reason", "품목 재개"));
        assertThat(state()).isEqualTo("PENDING/null");
        assertThat(write(LINE_PATH + "/resume", key(), Map.of("reason", "또")).code())
                .isEqualTo("NOT_RESUMABLE");
    }

    @Test
    void otherLinesKeepGoing() {
        UUID held = recommendation();
        UUID other = enqueue("QUOTE_COMPARE", "{\"quoteId\":\"a\"}");
        jdbc.sql(
                        """
                        WITH l AS (
                            INSERT INTO venfit.purchase_request_line (tenant_id, purchase_request_id, line_no, raw_text, item_name, requested_qty, requested_uom, line_status, erp_line_ref)
                            SELECT tenant_id, purchase_request_id, 2, raw_text, item_name, requested_qty, requested_uom, line_status, '00002' FROM venfit.purchase_request_line RETURNING purchase_request_line_id)
                        UPDATE venfit.task_run SET purchase_request_line_id = l.purchase_request_line_id FROM l WHERE task_run_id = ?
                        """)
                .param(other)
                .update();
        jdbc.sql("UPDATE venfit.task_run SET status = 'RUNNING'").update();
        write(LINE_PATH + "/hold", key(), Map.of("reason", "품목만"));
        assertThat(value("SELECT task_run_id FROM venfit.task_run WHERE status = 'STOPPED'"))
                .isEqualTo(held.toString());
        assertThat(value("SELECT task_run_id FROM venfit.task_run WHERE status = 'RUNNING'"))
                .isEqualTo(other.toString());
    }

    @Test
    void repeatedRequestIsAppliedOnce() {
        String key = key();
        var first = write(LINE_PATH + "/hold", key, Map.of("reason", "규격 확인"));
        write(LINE_PATH + "/resume", key(), Map.of("reason", "확인함"));
        // 늦게 되풀이된 보류가 재개한 업무를 다시 멈추지 않는다
        var again = write(LINE_PATH + "/hold", key, Map.of("reason", "규격 확인"));
        assertThat(again.data()).isEqualTo(first.data());
        assertThat(count("work_record WHERE kind = 'HOLD'")).isEqualTo(1);
        for (var other :
                List.of(
                        write(LINE_PATH + "/hold", key, Map.of("reason", "다른 사유")),
                        write(LINE_PATH + "/resume", key, Map.of("reason", "규격 확인")),
                        write(REQUEST_PATH + "/hold", key, Map.of("reason", "규격 확인")))) {
            assertThat(other.code()).isEqualTo("IDEMPOTENCY_CONFLICT");
        }
    }

    @Test
    void refusesOthersMissingReasonsAndEndedWork() {
        for (String path : List.of(LINE_PATH, REQUEST_PATH)) {
            assertThat(write(path + "/hold", key(), Map.of("reason", " ")).code())
                    .isEqualTo("REASON_REQUIRED");
            login("P30101", Role.BUYER);
            assertThat(write(path + "/hold", key(), Map.of("reason", "x")).status()).isEqualTo(404);
            login("M20101", Role.REQUESTER);
            assertThat(write(path + "/hold", key(), Map.of("reason", "x")).status()).isEqualTo(403);
            login("P20101", Role.BUYER);
        }
        write(LINE_PATH + "/hold", key(), Map.of("reason", "x"));
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET closed_at = now(), closed_reason = 'LINE_DELETED'")
                .update();
        assertThat(write(LINE_PATH + "/resume", key(), Map.of("reason", "x")).code())
                .isEqualTo("NOT_RESUMABLE");
        assertThat(write(REQUEST_PATH + "/hold", key(), Map.of("reason", "x")).code())
                .isEqualTo("LINE_CLOSED");
    }

    /** 채팅과 견적 추출은 보류로 멈추지 않는다. */
    @Test
    void leavesChatAndQuoteExtractionRunning() {
        enqueue("QUOTE_EXTRACT", "{}");
        enqueue("CHAT", "{}");
        jdbc.sql("UPDATE venfit.task_run SET status = 'RUNNING'").update();
        write(REQUEST_PATH + "/hold", key(), Map.of("reason", "x"));
        assertThat(count("task_run WHERE status = 'RUNNING'")).isEqualTo(2);
    }

    /** 시작하는 중인 실행과 발송 승인이 끝나기를 기다렸다가 멈춘다. */
    @Test
    void waitsForWorkInProgress() throws Exception {
        recommendation();
        var tx = new TransactionTemplate(transactions);
        var hold =
                tx.execute(status -> {
                    jdbc.sql("UPDATE venfit.task_run SET status = 'RUNNING'").update();
                    var waiting =
                            CompletableFuture.supplyAsync(
                                    () -> write(LINE_PATH + "/hold", key(), Map.of("reason", "x")));
                    assertThatThrownBy(() -> waiting.get(1, TimeUnit.SECONDS))
                            .isInstanceOf(TimeoutException.class);
                    return waiting;
                });
        assertThat(hold.get(10, TimeUnit.SECONDS).status()).isEqualTo(200);
        assertThat(state()).isEqualTo("STOPPED/BUYER_HOLD");
    }

    @Test
    void rechecksTimeoutAfterAnOverlappingHoldAndResume() throws Exception {
        UUID run = recommendation();
        tasks.startNext();
        jdbc.sql(
                        "UPDATE venfit.task_run SET started_at = now() - interval '31 minutes' WHERE task_run_id = ?")
                .param(run)
                .update();
        var tx = new TransactionTemplate(transactions);
        var timeout =
                tx.execute(status -> {
                    jdbc.sql(
                                    "SELECT 1 FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?::uuid FOR UPDATE")
                            .param(LINE)
                            .query(Integer.class)
                            .single();
                    var waiting = CompletableFuture.runAsync(staleRuns::expire);
                    assertThatThrownBy(() -> waiting.get(1, TimeUnit.SECONDS))
                            .isInstanceOf(TimeoutException.class);

                    assertThat(
                                    write(LINE_PATH + "/hold", key(), Map.of("reason", "규격 확인"))
                                            .status())
                            .isEqualTo(200);
                    assertThat(
                                    write(LINE_PATH + "/resume", key(), Map.of("reason", "확인함"))
                                            .status())
                            .isEqualTo(200);
                    return waiting;
                });
        timeout.get(10, TimeUnit.SECONDS);
        assertThat(state()).isEqualTo("PENDING/null");
        assertThat(count("eval_run WHERE status = 'CANDIDATE_LOOKUP'")).isEqualTo(1);
    }

    /** 대기 중인 실행을 고르는 사이에 커밋된 보류도 지킨다. */
    @Test
    void doesNotStartWhatWasHeldWhileChoosing() {
        recommendation();
        var spied = spy(jdbc);
        var once = new AtomicBoolean();
        doAnswer(
                        call -> {
                            String sql = call.getArgument(0);
                            if (sql.contains("SET status = 'RUNNING'")
                                    && once.compareAndSet(false, true)) {
                                CompletableFuture.runAsync(() -> hold("HOLD")).join();
                            }
                            return call.callRealMethod();
                        })
                .when(spied)
                .sql(anyString());
        new AgentTasks(access, spied, transactions, json, agent, "").startNext();
        assertThat(once).isTrue();
        assertThat(state()).isEqualTo("PENDING/null");
        verifyNoInteractions(agent);
    }

    @Test
    void tellsTheAgentAndGoesOnWhenItFails() throws Exception {
        var paths = new CopyOnWriteArrayList<String>();
        var bodies = new CopyOnWriteArrayList<JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/agent/v1/runs",
                ex -> {
                    try (ex) {
                        paths.add(ex.getRequestURI().getPath());
                        bodies.add(json.readTree(ex.getRequestBody()));
                        if (paths.size() == 1) {
                            ex.sendResponseHeaders(503, -1);
                            return;
                        }
                        String id = ex.getRequestURI().getPath().split("/")[4];
                        byte[] response = json.writeValueAsBytes(Map.of("taskRunId", id));
                        ex.getResponseHeaders().set("Content-Type", "application/json");
                        ex.sendResponseHeaders(202, response.length);
                        ex.getResponseBody().write(response);
                    }
                });
        server.start();
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        try {
            Path token = Files.writeString(directory.resolve("token"), "service");
            var real = new AgentRuns("http://127.0.0.1:" + server.getAddress().getPort(), token);
            new AgentTasks(access, jdbc, transactions, json, real, "").stop(List.of(a, b));
        } finally {
            server.stop(0);
        }
        assertThat(paths)
                .containsExactly("/agent/v1/runs/" + a + "/stop", "/agent/v1/runs/" + b + "/stop");
        assertThat(bodies).containsOnly(json.valueToTree(Map.of("reason", "BUYER_HOLD")));

        doThrow(new HttpServerErrorException(HttpStatus.BAD_GATEWAY))
                .when(agent)
                .stop(a, "BUYER_HOLD");
        doThrow(new ResourceAccessException("연결 실패")).when(agent).stop(b, "BUYER_HOLD");
        UUID c = UUID.randomUUID();
        tasks.stop(List.of(a, b, c));
        verify(agent, never()).stop(c, "BUYER_HOLD");
    }

    private String state() {
        return value("SELECT status || '/' || COALESCE(stop_reason, 'null') FROM venfit.task_run");
    }

    private String state(UUID taskRunId) {
        return value(
                "SELECT status || '/' || COALESCE(stop_reason, 'null') FROM venfit.task_run WHERE task_run_id = '"
                        + taskRunId
                        + "'");
    }

    private static HttpClientErrorException conflict(String body) {
        return HttpClientErrorException.create(
                HttpStatus.CONFLICT,
                "Conflict",
                HttpHeaders.EMPTY,
                body.getBytes(StandardCharsets.UTF_8),
                StandardCharsets.UTF_8);
    }

    private UUID recommendation() {
        jdbc.sql("DELETE FROM venfit.task_run").update();
        return enqueue(
                "VENDOR_RECOMMEND",
                "{\"evalRunId\":\""
                        + value(
                                "UPDATE venfit.eval_run SET status = 'CANDIDATE_LOOKUP', completed_at = NULL RETURNING eval_run_id")
                        + "\"}");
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
}
