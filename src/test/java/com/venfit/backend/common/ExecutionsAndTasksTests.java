package com.venfit.backend.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.Executions.ExecutionAction;
import com.venfit.backend.common.Executions.ExecutionCommand;
import com.venfit.backend.common.Executions.ExecutionResult;
import com.venfit.backend.common.Executions.ExecutionStatus;
import com.venfit.backend.common.Executions.ExecutionTargetType;
import com.venfit.backend.common.Tasks.TaskCommand;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class ExecutionsAndTasksTests {

    @Autowired Executions executions;

    @Autowired Tasks tasks;

    @Autowired JdbcClient jdbc;

    @Autowired TransactionTemplate tx;

    private final UUID target = UUID.randomUUID();

    @Test
    void sameKeyAndContentReturnsTheFirstExecution() {
        ExecutionResult first = executions.start(command("hash"));
        executions.finish(first.executionId(), ExecutionStatus.UNKNOWN, "ref-1", null);
        assertThat(first.created()).isTrue();
        assertThat(executions.start(command("hash")))
                .isEqualTo(
                        new ExecutionResult(
                                first.executionId(), ExecutionStatus.UNKNOWN, "ref-1", false));
        assertThat(rows()).isOne();
    }

    @Test
    void sameKeyWithOtherContentConflictsAndKeepsTheFirst() {
        ExecutionResult first = executions.start(command("hash"));
        assertThatThrownBy(() -> executions.start(command("other")))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.IDEMPOTENCY_CONFLICT));
        assertThat(
                        jdbc.sql("SELECT payload_hash FROM venfit.execution WHERE execution_id = ?")
                                .param(first.executionId())
                                .query(String.class)
                                .single())
                .isEqualTo("hash");
        assertThat(rows()).isOne();
    }

    @ParameterizedTest
    @EnumSource(names = {"SUCCEEDED", "REJECTED"})
    void finishedExecutionDoesNotChange(ExecutionStatus done) {
        UUID id = executions.start(command("hash")).executionId();
        executions.finish(id, done, "ref-1", Map.of("n", 1));
        assertThat(executions.finish(id, ExecutionStatus.FAILED, "ref-2", Map.of("n", 2)))
                .isEqualTo(new ExecutionResult(id, done, "ref-1", false));
        assertThat(
                        jdbc.sql(
                                        "SELECT result ->> 'n' FROM venfit.execution WHERE execution_id = ?")
                                .param(id)
                                .query(String.class)
                                .single())
                .isEqualTo("1");
    }

    /** 담당자가 접수로 확정한 뒤 ERP의 거절이 온 경우. */
    @ParameterizedTest
    @EnumSource(names = {"SUCCEEDED", "REJECTED"})
    void finishedExecutionCanBeCorrected(ExecutionStatus done) {
        UUID id = executions.start(command("hash")).executionId();
        executions.finish(id, done, "ref-1", Map.of("n", 1));
        assertThat(executions.correct(id, ExecutionStatus.FAILED, null, Map.of("n", 2)))
                .isEqualTo(new ExecutionResult(id, ExecutionStatus.FAILED, "ref-1", false));
        assertThat(
                        jdbc.sql(
                                        "SELECT result ->> 'n' FROM venfit.execution WHERE execution_id = ?")
                                .param(id)
                                .query(String.class)
                                .single())
                .isEqualTo("2");
    }

    @Test
    void otherTenantsExecutionIsNotTouched() {
        UUID id = executions.start(command("hash")).executionId();
        jdbc.sql("UPDATE venfit.execution SET tenant_id = gen_random_uuid() WHERE execution_id = ?")
                .param(id)
                .update();
        assertThatThrownBy(() -> executions.finish(id, ExecutionStatus.SUCCEEDED, null, null))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> executions.correct(id, ExecutionStatus.SUCCEEDED, null, null))
                .isInstanceOf(RuntimeException.class);
        assertThat(
                        jdbc.sql("SELECT status FROM venfit.execution WHERE execution_id = ?")
                                .param(id)
                                .query(String.class)
                                .single())
                .isEqualTo("STARTED");
    }

    @Test
    void concurrentStartsCreateOneExecution() throws Exception {
        List<ExecutionResult> results = together(() -> executions.start(command("hash")));
        assertThat(results)
                .extracting(ExecutionResult::executionId)
                .containsOnly(results.getFirst().executionId());
        assertThat(results).filteredOn(ExecutionResult::created).hasSize(1);
        assertThat(rows()).isOne();
    }

    @Test
    void concurrentEnqueuesCreateOneTask() throws Exception {
        List<UUID> ids =
                together(() ->
                        tasks.enqueue(
                                new TaskCommand(
                                        "USER_ACTION",
                                        target.toString(),
                                        "RFQ_DRAFT",
                                        null,
                                        "P20101",
                                        Map.of())));
        assertThat(ids).containsOnly(ids.getFirst());
    }

    @Test
    void sameEventMayStartDifferentTasks() {
        assertThat(
                        tasks.enqueue(
                                new TaskCommand(
                                        "USER_ACTION",
                                        target.toString(),
                                        "RFQ_DRAFT",
                                        null,
                                        "P20101",
                                        Map.of())))
                .isNotEqualTo(
                        tasks.enqueue(
                                new TaskCommand(
                                        "USER_ACTION",
                                        target.toString(),
                                        "NOTICE_DRAFT",
                                        null,
                                        "P20101",
                                        Map.of())));
    }

    /** 업무가 실패하면 실행 기록과 작업도 남지 않아야 한다. */
    @Test
    void joinsTheCallersTransaction() {
        tx.executeWithoutResult(status -> {
            executions.start(command("hash"));
            tasks.enqueue(
                    new TaskCommand(
                            "USER_ACTION",
                            target.toString(),
                            "RFQ_DRAFT",
                            null,
                            "P20101",
                            Map.of()));
            status.setRollbackOnly();
        });
        assertThat(rows()).isZero();
        assertThat(
                        jdbc.sql("SELECT count(*) FROM venfit.task_run WHERE event_id = ?")
                                .param(target.toString())
                                .query(Integer.class)
                                .single())
                .isZero();
    }

    private ExecutionCommand command(String hash) {
        return new ExecutionCommand(
                ExecutionAction.MAIL_SEND,
                ExecutionTargetType.DRAFT_VERSION,
                target,
                "key",
                hash,
                null,
                "P20101");
    }

    private int rows() {
        return jdbc.sql("SELECT count(*) FROM venfit.execution WHERE target_id = ?")
                .param(target)
                .query(Integer.class)
                .single();
    }

    /** 네 요청을 같은 순간에 시작하고, 트랜잭션이 겹치도록 커밋 전에 잠깐 기다린다. */
    private <T> List<T> together(Callable<T> call) throws Exception {
        var barrier = new CyclicBarrier(4);
        Callable<T> inTx =
                () -> {
                    barrier.await();
                    return tx.execute(status -> {
                        try {
                            T result = call.call();
                            Thread.sleep(100);
                            return result;
                        } catch (Exception e) {
                            throw new IllegalStateException(e);
                        }
                    });
                };
        try (var pool = Executors.newFixedThreadPool(4)) {
            var futures = pool.invokeAll(List.of(inTx, inTx, inTx, inTx));
            var results = new ArrayList<T>();
            for (var f : futures) {
                results.add(f.get());
            }
            return results;
        }
    }
}
