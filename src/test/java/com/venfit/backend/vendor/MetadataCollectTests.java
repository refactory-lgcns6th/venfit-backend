package com.venfit.backend.vendor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.venfit.backend.common.ToolRun;
import com.venfit.backend.rfq.RfqApiTest;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/** T-10의 횟수, 요청 키, 거절. */
class MetadataCollectTests extends RfqApiTest {

    private static final String OTHER_LINE = "10000000-0000-4000-8000-000000000012";
    private static final String TENANT = "00000000-0000-4000-8000-0000000000c1";

    @Autowired TransactionTemplate tx;

    private String eval;
    private ToolRun run;

    @BeforeEach
    void evaluation() {
        eval = evalRun(LINE);
        run = run("VENDOR_RECOMMEND", "SYSTEM", LINE, eval);
    }

    @Test
    void newCallIsCountedOnceAndRecorded() {
        String before = state();
        var reply =
                collect(
                        run,
                        LINE,
                        key(),
                        body(
                                "AUTO",
                                target(1014, "product_spec", "product_spec"),
                                target(1014, "product_spec"),
                                target(1001, "product_name")));
        assertThat(reply.status()).isEqualTo(202);
        assertThat(result(reply)).isEqualTo(eval + "/1/2");
        assertThat(state()).isNotEqualTo(before);
        assertThat(calls(LINE)).isEqualTo("1");
        assertThat(
                        value(
                                "SELECT string_agg(concat_ws('/', eval_run_id, vendor_id, meta_code, trigger, call_no, status, criterion_key, requested_by), ',' ORDER BY vendor_id) FROM venfit.eval_collect_item"))
                .isEqualTo(
                        "%1$s/1001/product_name/AUTO/1/QUEUED,%1$s/1014/product_spec/AUTO/1/QUEUED"
                                .formatted(eval));
    }

    @Test
    void sameKeyReturnsTheFirstResultAndOtherContentConflicts() {
        String key = key();
        var first = collect(key);
        collect(key());
        String before = state();
        // 처음 결과는 평가가 끝난 뒤에도 돌려준다
        jdbc.sql("UPDATE venfit.eval_run SET status = 'DONE'").update();

        var again = collect(dashed(key));
        assertThat(again.status()).isEqualTo(202);
        assertThat(again.data()).isEqualTo(first.data());
        var other = collect(run, LINE, key, body("AUTO", target(1001, "product_spec")));
        assertThat(other.status() + other.code()).isEqualTo("409IDEMPOTENCY_CONFLICT");
        assertThat(state()).isEqualTo(before);
    }

    /** 자동과 담당자 요청, 새 평가 실행을 합쳐 센다. */
    @Test
    void countContinuesAcrossEvaluationsAndStopsAtThree() {
        assertThat(result(collect(key()))).isEqualTo(eval + "/1/2");
        String second = evalRun(LINE);
        assertThat(
                        result(
                                collect(
                                        run("RECOMMEND_RERUN", "P20101", LINE, second),
                                        LINE,
                                        key(),
                                        body("AUTO", target(1014, "product_spec")))))
                .isEqualTo(second + "/2/1");
        String third = evalRun(LINE);
        var evidence = run("EVIDENCE_COLLECT", "P20101", LINE, third);
        var request = body("BUYER_REQUEST", target(1014, "product_spec"));
        assertThat(result(collect(evidence, LINE, key(), request))).isEqualTo(third + "/3/0");
        assertThat(
                        value(
                                "SELECT trigger || '/' || requested_by FROM venfit.eval_collect_item WHERE call_no = 3"))
                .isEqualTo("BUYER_REQUEST/P20101");

        String before = state();
        var fourth = collect(evidence, LINE, key(), request);
        assertThat(fourth.status() + fourth.code()).isEqualTo("429METADATA_LIMIT_REACHED");
        assertThat(state()).isEqualTo(before);
    }

    @Test
    void concurrentCallsNeverPassThree() {
        var replies = together(Stream.generate(() -> call(LINE, run, key())).limit(5).toList());
        assertThat(replies)
                .extracting(Reply::status)
                .containsExactlyInAnyOrder(202, 202, 202, 429, 429);
        assertThat(replies)
                .filteredOn(r -> r.status() == 202)
                .extracting(r -> r.data().path("callNo").asInt())
                .containsExactlyInAnyOrder(1, 2, 3);
        assertThat(calls(LINE)).isEqualTo("3");
        assertThat(count("collection_call")).isEqualTo(3);
    }

    @Test
    void concurrentSameKeyIsCountedOnce() {
        String key = key();
        var replies = together(List.of(call(LINE, run, key), call(LINE, run, key)));
        assertThat(replies).extracting(this::result).containsOnly(eval + "/1/2");
        assertThat(calls(LINE)).isEqualTo("1");
    }

    /** 품목행이 달라 서로 기다리지 않아도 한쪽만 남는다. */
    @Test
    void sameKeyOnTwoLinesIsCountedOnce() {
        otherLine();
        var otherRun = run("VENDOR_RECOMMEND", "SYSTEM", OTHER_LINE, evalRun(OTHER_LINE));
        String key = key();
        var replies =
                overlap(
                        "LOCK TABLE venfit.collection_call IN SHARE MODE",
                        List.of(call(LINE, run, key), call(OTHER_LINE, otherRun, key)));
        assertThat(replies).extracting(Reply::status).containsExactlyInAnyOrder(202, 409);
        assertThat(value("SELECT sum(meta_agent_calls) FROM venfit.purchase_request_line"))
                .isEqualTo("1");
        assertThat(count("collection_call")).isEqualTo(1);
        assertThat(count("eval_collect_item")).isEqualTo(1);
    }

    @Test
    void failureWhileRecordingLeavesNothing() {
        String before = state();
        String key = key();
        jdbc.sql(
                        "ALTER TABLE venfit.eval_collect_item ADD CONSTRAINT test_failure CHECK (vendor_id <> 1014)")
                .update();
        try {
            assertThatThrownBy(() -> collect(key)).hasStackTraceContaining("test_failure");
        } finally {
            jdbc.sql("ALTER TABLE venfit.eval_collect_item DROP CONSTRAINT test_failure").update();
        }
        assertThat(state()).isEqualTo(before);
        assertThat(result(collect(key))).isEqualTo(eval + "/1/2");
    }

    @ParameterizedTest
    @CsvSource({
        "CHAT, AUTO, 403ACTION_NOT_ALLOWED",
        "RECOMMEND_MORE, AUTO, 403ACTION_NOT_ALLOWED",
        "VENDOR_RECOMMEND, BUYER_REQUEST, 422VALIDATION_FAILED",
        "RECOMMEND_RERUN, BUYER_REQUEST, 422VALIDATION_FAILED",
        "EVIDENCE_COLLECT, AUTO, 422VALIDATION_FAILED"
    })
    void otherTasksAndTriggersAreRefused(String task, String trigger, String expected) {
        refused(
                expected,
                run(task, "P20101", LINE, eval),
                LINE,
                body(trigger, target(1014, "product_spec")));
    }

    @Test
    void otherLinesAndEndedWorkAreRefused() {
        otherLine();
        var body = body("AUTO", target(1014, "product_spec"));
        refused("404NOT_FOUND", run, OTHER_LINE, body);
        // 실행이 가리키는 평가가 다른 품목행의 것
        refused(
                "403ACTION_NOT_ALLOWED",
                run("VENDOR_RECOMMEND", "SYSTEM", LINE, evalRun(OTHER_LINE)),
                LINE,
                body);
        jdbc.sql("UPDATE venfit.eval_run SET status = 'DONE'").update();
        refused("403ACTION_NOT_ALLOWED", run, LINE, body);
        jdbc.sql("UPDATE venfit.purchase_request SET deleted_at = now()").update();
        refused("409LINE_CLOSED", run, LINE, body);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "[]",
                "[null]",
                "[{'metaCodes':['product_spec']}]",
                "[{'vendorId':1014}]",
                "[{'vendorId':1014,'metaCodes':[]}]",
                "[{'vendorId':1014,'metaCodes':[null]}]",
                "[{'vendorId':1014,'metaCodes':[' ']}]",
                "[{'vendorId':1014,'metaCodes':['product_spec','business_status']}]",
                "[{'vendorId':1014,'metaCodes':['product_spec']},{'vendorId':999999999,'metaCodes':['product_spec']}]"
            })
    void badTargetsAreRefused(String targets) {
        refused(
                "422VALIDATION_FAILED",
                run,
                LINE,
                Map.of(
                        "purchaseRequestLineId",
                        LINE,
                        "targets",
                        json.readTree(targets.replace('\'', '"')),
                        "triggerKind",
                        "AUTO"));
    }

    @Test
    void keyMustBeUuid() {
        assertThat(collect("not-a-uuid").code()).isEqualTo("VALIDATION_FAILED");
    }

    private void refused(String expected, ToolRun run, String bodyLine, Map<String, ?> body) {
        String before = state();
        var sent = new HashMap<String, Object>(body);
        sent.put("purchaseRequestLineId", bodyLine);
        var reply = collect(run, LINE, key(), sent);
        assertThat(reply.status() + reply.code()).isEqualTo(expected);
        assertThat(state()).isEqualTo(before);
    }

    private Reply collect(String key) {
        return call(LINE, run, key).get();
    }

    private Supplier<Reply> call(String line, ToolRun run, String key) {
        var body = new HashMap<>(body("AUTO", target(1014, "product_spec")));
        body.put("purchaseRequestLineId", line);
        return () -> collect(run, line, key, body);
    }

    private Reply collect(ToolRun run, String headerLine, String key, Map<String, ?> body) {
        return call(
                post("/tools/v1/metadata/collect")
                        .header("X-Pr-Line-Id", headerLine)
                        .header("Idempotency-Key", key)
                        .requestAttr(ToolRun.NAME, run)
                        .contentType("application/json")
                        .content(json.writeValueAsString(body)));
    }

    @SafeVarargs
    @SuppressWarnings("varargs")
    private static Map<String, Object> body(String trigger, Map<String, Object>... targets) {
        return Map.of(
                "purchaseRequestLineId", LINE, "targets", List.of(targets), "triggerKind", trigger);
    }

    private static Map<String, Object> target(long vendorId, String... metaCodes) {
        return Map.of("vendorId", vendorId, "metaCodes", List.of(metaCodes));
    }

    private String result(Reply reply) {
        return Stream.of("evalRunId", "callNo", "callsRemaining")
                .map(name -> reply.data().path(name).asString())
                .collect(Collectors.joining("/"));
    }

    private String calls(String line) {
        return value(
                "SELECT meta_agent_calls FROM venfit.purchase_request_line WHERE purchase_request_line_id = '"
                        + line
                        + "'");
    }

    /** 횟수, 호출 기록, 수집 대상 전부. */
    private String state() {
        return value(
                """
                SELECT concat_ws('|',
                    (SELECT string_agg(l::text, ',' ORDER BY l::text) FROM venfit.purchase_request_line l),
                    (SELECT string_agg(c::text, ',' ORDER BY c::text) FROM venfit.collection_call c),
                    (SELECT string_agg(i::text, ',' ORDER BY i::text) FROM venfit.eval_collect_item i))
                """);
    }

    private static String dashed(String key) {
        return key.replaceFirst("(.{8})(.{4})(.{4})(.{4})(.{12})", "$1-$2-$3-$4-$5");
    }

    private String evalRun(String line) {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.eval_run (tenant_id, purchase_request_line_id, trigger, request_key, status, criteria)
                        VALUES (?::uuid, ?::uuid, 'PR_REGISTERED', gen_random_uuid()::text, 'EVALUATING', '[]') RETURNING eval_run_id::text
                        """)
                .params(TENANT, line)
                .query(String.class)
                .single();
    }

    private ToolRun run(String task, String actor, String line, String evalRunId) {
        UUID id =
                jdbc.sql(
                                """
                                INSERT INTO venfit.task_run (tenant_id, start_kind, event_id, task, status, purchase_request_line_id, actor, payload)
                                VALUES (?::uuid, 'USER_ACTION', gen_random_uuid()::text, ?, 'RUNNING', ?::uuid, ?, jsonb_build_object('evalRunId', ?::text))
                                RETURNING task_run_id
                                """)
                        .params(TENANT, task, line, actor, evalRunId)
                        .query(UUID.class)
                        .single();
        return new ToolRun(id, task, actor);
    }

    private void otherLine() {
        jdbc.sql(
                        """
                        INSERT INTO venfit.purchase_request_line (purchase_request_line_id, tenant_id, purchase_request_id, line_no, raw_text, item_name, erp_item_code,
                                requested_qty, requested_uom, line_status, erp_line_ref)
                        SELECT ?::uuid, tenant_id, purchase_request_id, 2, raw_text, item_name, erp_item_code, requested_qty, requested_uom, line_status, '00002'
                        FROM venfit.purchase_request_line
                        """)
                .param(OTHER_LINE)
                .update();
    }

    /** 품목행을 잠가 모두 기다리게 한 뒤 함께 풀어 준다. */
    private List<Reply> together(List<Supplier<Reply>> calls) {
        return overlap(
                "UPDATE venfit.purchase_request_line SET updated_at = updated_at WHERE purchase_request_line_id = '"
                        + LINE
                        + "'",
                calls);
    }

    private List<Reply> overlap(String lock, List<Supplier<Reply>> calls) {
        return tx
                .execute(status -> {
                    jdbc.sql(lock).update();
                    // 공용 풀은 코어 수만큼만 돌아 CI에서 모두 겹치지 않는다
                    var running =
                            calls.stream()
                                    .map(c ->
                                            CompletableFuture.supplyAsync(
                                                    c, r -> new Thread(r).start()))
                                    .toList();
                    Instant end = Instant.now().plus(Duration.ofSeconds(10));
                    while (waiting() < calls.size()) {
                        assertThat(Instant.now()).as("10초 안에 겹치지 않았다").isBefore(end);
                        Thread.onSpinWait();
                    }
                    return running;
                })
                .stream()
                .map(CompletableFuture::join)
                .toList();
    }

    private int waiting() {
        return jdbc.sql("SELECT count(DISTINCT pid) FROM pg_locks WHERE NOT granted")
                .query(Integer.class)
                .single();
    }
}
