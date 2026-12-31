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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/** T-10의 횟수, 요청 키, 거절, 재조사 방지, 업체별 조사 중 표시. */
class MetadataCollectTests extends RfqApiTest {

    private static final String OTHER_LINE = "10000000-0000-4000-8000-000000000012";
    private static final String TENANT = "00000000-0000-4000-8000-0000000000c1";

    @Autowired TransactionTemplate tx;
    @Autowired MetadataCollections collections;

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
        call(LINE, run, key(), 1001).get();
        String before = state();

        var again = collect(dashed(key));
        assertThat(again.status()).isEqualTo(202);
        assertThat(again.data()).isEqualTo(first.data());
        var other = collect(run, LINE, key, body("AUTO", target(1001, "product_spec")));
        assertThat(other.status() + other.code()).isEqualTo("409IDEMPOTENCY_CONFLICT");
        assertThat(state()).isEqualTo(before);
    }

    @Test
    void replayWaitingForTheFinishIsRefused() {
        String key = key();
        collect(key);
        var replies =
                overlap(
                        "UPDATE venfit.purchase_request_line SET updated_at = updated_at",
                        List.of(() -> collect(key)),
                        () -> finish("{\"status\":\"DONE\"}"));
        assertThat(replies)
                .extracting(r -> r.status() + r.code())
                .containsExactly("403ACTION_NOT_ALLOWED");
        assertThat(calls(LINE)).isEqualTo("1");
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
                                        body("AUTO", target(1001, "product_spec")))))
                .isEqualTo(second + "/2/1");
        String third = evalRun(LINE);
        var evidence = run("EVIDENCE_COLLECT", "P20101", LINE, third);
        var request = body("BUYER_REQUEST", target(1016, "product_spec"));
        assertThat(result(collect(evidence, LINE, key(), request))).isEqualTo(third + "/3/0");
        assertThat(
                        value(
                                "SELECT trigger || '/' || requested_by FROM venfit.eval_collect_item WHERE call_no = 3"))
                .isEqualTo("BUYER_REQUEST/P20101");

        // 넘치면 업체 표시도 새로 잡지 않는다
        expire();
        String before = state();
        var fourth = collect(evidence, LINE, key(), request);
        assertThat(fourth.status() + fourth.code()).isEqualTo("429METADATA_LIMIT_REACHED");
        assertThat(state()).isEqualTo(before);
    }

    @Test
    void concurrentCallsNeverPassThree() {
        jdbc.sql("UPDATE venfit.purchase_request_line SET meta_agent_calls = 1").update();
        var replies =
                together(Stream.of(1001, 1014, 1016).map(v -> call(LINE, run, key(), v)).toList());
        assertThat(replies).extracting(Reply::status).containsExactlyInAnyOrder(202, 202, 429);
        assertThat(calls(LINE)).isEqualTo("3");
        assertThat(count("collection_call")).isEqualTo(2);
        assertThat(count("vendor_refresh_lock WHERE is_updating")).isEqualTo(2);
    }

    @Test
    void concurrentSameKeyIsCountedOnce() {
        String key = key();
        var replies = together(List.of(call(LINE, run, key, 1014), call(LINE, run, key, 1014)));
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
                        List.of(call(LINE, run, key, 1014), call(OTHER_LINE, otherRun, key, 1014)));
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
        jdbc.sql("UPDATE venfit.eval_run SET status = 'EVALUATING'").update();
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
                "[{'vendorId':1014,'metaCodes':['a'],'productModelRef':''}]",
                "[{'vendorId':1014,'metaCodes':['a'],'productModelRef':'7200'}]",
                "[{'vendorId':1014,'metaCodes':['a'],'productModelRef':'product:1|2'}]",
                "[{'vendorId':1014,'metaCodes':['a'],'siteRef':'x'}]",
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

    @Test
    void refsAreReturnedAndRecordedAsSent() {
        var reply =
                collect(
                        run,
                        LINE,
                        key(),
                        body(
                                "AUTO",
                                scoped("product:1", "7", "a"),
                                scoped("listing_item:2", null, "a"),
                                scoped(null, "7", "a"),
                                target(1014, "a")));
        assertThat(items(reply, "targets"))
                .containsExactly(
                        "1014/a/product:1/7",
                        "1014/a/listing_item:2/-",
                        "1014/a/-/7",
                        "1014/a/-/-");
        assertThat(items(reply, "waitingTargets")).isEmpty();
        var recorded =
                jdbc.sql("SELECT COALESCE(subject_ref, '-') FROM venfit.eval_collect_item")
                        .query(String.class)
                        .list();
        assertThat(recorded).containsExactlyInAnyOrder("product:1|7", "listing_item:2|", "|7", "-");
        assertThat(recorded.stream().filter(s -> !s.equals("-")))
                .allSatisfy(s -> assertThat(CollectScope.parse(s).subjectRef()).isEqualTo(s));
        assertThat(CollectScope.parse(null).subjectRef()).isNull();
    }

    /** 같은 평가의 앞선 호출이 조사 중이어도 기다린다. */
    @Test
    void vendorBeingCollectedWaitsAndTheRestIsCountedOnce() {
        String firstKey = key();
        collect(firstKey);
        String key = key();
        var request =
                body(
                        "AUTO",
                        target(1014, "other"),
                        scoped("product:1", null, "a"),
                        target(1001, "a"));
        var reply = collect(run, LINE, key, request);
        assertThat(result(reply)).isEqualTo(eval + "/2/1");
        assertThat(items(reply, "targets")).containsExactly("1001/a/-/-");
        assertThat(items(reply, "waitingTargets"))
                .containsExactly("1014/other/-/-", "1014/a/product:1/-");
        assertThat(owner(1014)).isEqualTo(dashed(firstKey));
        assertThat(owner(1001)).isEqualTo(dashed(key));

        expire();
        String before = state();
        assertThat(collect(run, LINE, key, request).data()).isEqualTo(reply.data());
        assertThat(state()).isEqualTo(before);
    }

    @Test
    void allWaitingIsNotCountedAndTheSameKeyMayStartLater() {
        otherLine();
        String other = evalRun(OTHER_LINE);
        call(OTHER_LINE, run("VENDOR_RECOMMEND", "SYSTEM", OTHER_LINE, other), key(), 1014).get();
        String before = state();
        String key = key();
        var reply = collect(key);
        assertThat(reply.status()).isEqualTo(202);
        assertThat(reply.data().path("callNo").isNull()).isTrue();
        assertThat(reply.data().path("callsRemaining").asInt()).isEqualTo(3);
        assertThat(items(reply, "targets")).isEmpty();
        assertThat(items(reply, "waitingTargets")).containsExactly("1014/product_spec/-/-");
        assertThat(state()).isEqualTo(before);

        // 10분이 지나면 이어받는다
        assertThat(
                        value(
                                "SELECT lease_until - started_at BETWEEN interval '9 minutes 59 seconds' AND interval '10 minutes 1 second' FROM venfit.vendor_refresh_lock"))
                .isEqualTo("t");
        expire();
        assertThat(result(collect(key))).isEqualTo(eval + "/1/2");
        assertThat(owner(1014)).isEqualTo(dashed(key));
    }

    @Test
    void leaseExpiredWhileWaitingForTheLockIsTakenOver() {
        collect(key());
        String key = key();
        var replies =
                overlap(
                        "UPDATE venfit.vendor_refresh_lock SET lease_until = clock_timestamp() + interval '2 seconds'",
                        List.of(() -> collect(key)),
                        () -> value("SELECT pg_sleep(2)::text"));
        assertThat(replies).extracting(this::result).containsExactly(eval + "/2/1");
        assertThat(owner(1014)).isEqualTo(dashed(key));
        // updated_at은 트랜잭션 시작 시각이라, 기다린 시간이 10분에서 빠지지 않았는지 보인다
        assertThat(
                        value(
                                "SELECT started_at - updated_at >= interval '2 seconds' AND lease_until - started_at > interval '9 minutes 59 seconds' FROM venfit.vendor_refresh_lock"))
                .isEqualTo("t");
    }

    @Test
    void validResultOfTheSameScopeIsNotCollectedAgain() {
        collect(key());
        found("NULL, 1, 'CUSTOMER', NULL, NULL");
        expire();
        String before = state();
        var reply = collect(key());
        assertThat(reply.status()).isEqualTo(202);
        assertThat(reply.data().path("callNo").isNull()).isTrue();
        assertThat(reply.data().path("callsRemaining").asInt()).isEqualTo(2);
        assertThat(items(reply, "targets")).isEmpty();
        assertThat(items(reply, "waitingTargets")).isEmpty();
        assertThat(state()).isEqualTo(before);

        // 걸러진 항목은 어느 배열에도 없고, 범위가 다르면 조사한다
        var some =
                collect(
                        run,
                        LINE,
                        key(),
                        body(
                                "AUTO",
                                target(1014, "product_spec", "a"),
                                scoped("product:1", null, "product_spec")));
        assertThat(items(some, "targets"))
                .containsExactly("1014/a/-/-", "1014/product_spec/product:1/-");
        assertThat(items(some, "waitingTargets")).isEmpty();
        assertThat(result(some)).isEqualTo(eval + "/2/1");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "'2020-01-01', 1, 'CUSTOMER', NULL, NULL",
                "NULL, NULL, 'CUSTOMER', NULL, NULL",
                "NULL, 1, 'CUSTOMER', NULL, now()"
            })
    void unusableResultIsCollectedAgain(String terms) {
        collect(key());
        found(terms);
        expire();
        assertThat(result(collect(key()))).isEqualTo(eval + "/2/1");
    }

    @Test
    void anotherEvaluationCollectsAgain() {
        collect(key());
        found("NULL, 1, 'CUSTOMER', NULL, NULL");
        expire();
        String second = evalRun(LINE);
        var rerun = run("RECOMMEND_RERUN", "P20101", LINE, second);
        assertThat(result(call(LINE, rerun, key(), 1014).get())).isEqualTo(second + "/2/1");
    }

    @Test
    void listingItemIsTheSameModelOnlyWhenLinkedToTheProduct() {
        jdbc.sql(
                        """
                        INSERT INTO common_mirror.product (product_id) VALUES (900000001);
                        INSERT INTO common_mirror.listing (listing_id, source_id, source_listing_key) VALUES (900000001, 900000001, 'T-10');
                        INSERT INTO common_mirror.listing_item (listing_item_id, listing_id, product_id)
                        VALUES (900000001, 900000001, 900000001), (900000002, 900000001, NULL);
                        """)
                .update();
        var reply =
                collect(
                        run,
                        LINE,
                        key(),
                        body(
                                "AUTO",
                                scoped("listing_item:900000001", "7", "product_spec"),
                                scoped("product:900000001", "7", "product_spec")));
        assertThat(items(reply, "targets"))
                .containsExactly("1014/product_spec/listing_item:900000001/7");
        found("NULL, 1, 'CUSTOMER', NULL, NULL");
        expire();
        var again =
                collect(
                        run,
                        LINE,
                        key(),
                        body(
                                "AUTO",
                                scoped("product:900000001", "7", "product_spec"),
                                scoped("product:900000001", "8", "product_spec"),
                                scoped("listing_item:900000002", "7", "product_spec")));
        assertThat(items(again, "targets"))
                .containsExactly(
                        "1014/product_spec/product:900000001/8",
                        "1014/product_spec/listing_item:900000002/7");
    }

    @Test
    void leadingZerosAreTheSameModelAndSite() {
        jdbc.sql(
                        """
                        INSERT INTO common_mirror.product (product_id) VALUES (900000001);
                        INSERT INTO common_mirror.listing (listing_id, source_id, source_listing_key) VALUES (900000001, 900000001, 'T-10');
                        INSERT INTO common_mirror.listing_item (listing_item_id, listing_id, product_id) VALUES (900000001, 900000001, 900000001);
                        """)
                .update();
        var reply =
                collect(
                        run,
                        LINE,
                        key(),
                        body(
                                "AUTO",
                                scoped("product:0900000001", "007", "a"),
                                scoped("listing_item:900000001", "7", "a"),
                                scoped("listing_item:00900000001", "07", "a"),
                                scoped("product:900000001", "70", "a"),
                                scoped("product:0", "00", "a"),
                                scoped("product:000", "0", "a")));
        // 응답과 기록은 받은 그대로 둔다
        assertThat(items(reply, "targets"))
                .containsExactly(
                        "1014/a/product:0900000001/007",
                        "1014/a/product:900000001/70",
                        "1014/a/product:0/00");
        assertThat(
                        jdbc.sql("SELECT subject_ref FROM venfit.eval_collect_item")
                                .query(String.class)
                                .list())
                .containsExactlyInAnyOrder(
                        "product:0900000001|007", "product:900000001|70", "product:0|00");
    }

    @Test
    void overlappingVendorsInOppositeOrderDoNotDeadlock() {
        otherLine();
        var otherRun = run("VENDOR_RECOMMEND", "SYSTEM", OTHER_LINE, evalRun(OTHER_LINE));
        var reversed = new HashMap<>(body("AUTO", target(1014, "product_spec"), target(1001, "a")));
        reversed.put("purchaseRequestLineId", OTHER_LINE);
        var replies =
                overlap(
                        "LOCK TABLE venfit.vendor_refresh_lock IN SHARE MODE",
                        List.of(
                                () ->
                                        collect(
                                                run,
                                                LINE,
                                                key(),
                                                body(
                                                        "AUTO",
                                                        target(1001, "a"),
                                                        target(1014, "product_spec"))),
                                () -> collect(otherRun, OTHER_LINE, key(), reversed)));
        assertThat(replies).extracting(Reply::status).containsOnly(202);
        assertThat(replies)
                .extracting(
                        r -> items(r, "targets").size() + "/" + items(r, "waitingTargets").size())
                .containsExactlyInAnyOrder("2/0", "0/2");
        assertThat(count("collection_call")).isEqualTo(1);
    }

    @Test
    void releaseWaitsForEveryItemOfTheVendor() {
        String key = key();
        collect(run, LINE, key, body("AUTO", target(1014, "a", "b"), target(1001, "a")));
        jdbc.sql("UPDATE venfit.eval_collect_item SET status = 'FOUND' WHERE meta_code = 'a'")
                .update();
        release(1);
        assertThat(owner(1014)).isEqualTo(dashed(key));
        jdbc.sql("UPDATE venfit.eval_collect_item SET status = 'UNRESOLVED' WHERE meta_code = 'b'")
                .update();
        release(1);
        assertThat(owner(1014)).isEqualTo("-");
        assertThat(owner(1001)).isEqualTo(dashed(key));
    }

    @Test
    void lateReleaseKeepsTheNextOwner() {
        collect(key());
        jdbc.sql("UPDATE venfit.eval_collect_item SET status = 'UNRESOLVED'").update();
        expire();
        String next = key();
        collect(next);
        release(1);
        assertThat(owner(1014)).isEqualTo(dashed(next));
    }

    @Test
    void finishingReleasesOnlyItsOwnVendors() {
        otherLine();
        String other = key();
        call(
                        OTHER_LINE,
                        run("VENDOR_RECOMMEND", "SYSTEM", OTHER_LINE, evalRun(OTHER_LINE)),
                        other,
                        1001)
                .get();
        collect(key());
        finish("{\"status\":\"FAILED\",\"reason\":\"TOOL_ERROR\"}");
        assertThat(owner(1014)).isEqualTo("-");
        assertThat(owner(1001)).isEqualTo(dashed(other));
        // 끝난 실행은 다시 선점하지 못한다
        refused("403ACTION_NOT_ALLOWED", run, LINE, body("AUTO", target(1014, "a")));
    }

    @AfterEach
    void removeListings() {
        jdbc.sql(
                        """
                        DELETE FROM common_mirror.listing_item WHERE listing_id = 900000001;
                        DELETE FROM common_mirror.listing WHERE listing_id = 900000001;
                        DELETE FROM common_mirror.product WHERE product_id = 900000001;
                        """)
                .update();
    }

    private void finish(String body) {
        var reply =
                call(
                        post("/tools/v1/runs/" + run.taskRunId() + "/finish")
                                .header("X-Pr-Line-Id", LINE)
                                .requestAttr(ToolRun.NAME, run)
                                .contentType("application/json")
                                .content(body));
        assertThat(reply.status()).as(reply.body().toString()).isEqualTo(200);
    }

    private void release(int callNo) {
        collections.release(UUID.fromString(eval), callNo, 1014);
    }

    private void expire() {
        jdbc.sql("UPDATE venfit.vendor_refresh_lock SET lease_until = now()").update();
    }

    /** 조사 중인 요청 키. 없으면 "-" */
    private String owner(long vendorId) {
        return value(
                "SELECT COALESCE(CASE WHEN is_updating THEN owner_token::text END, '-') FROM venfit.vendor_refresh_lock WHERE vendor_id = "
                        + vendorId);
    }

    /** T-30처럼 1014의 product_spec 결과를 남긴다. terms는 "기한, 정의 판본, 수집 출처, 재사용할 구매요청, 철회 시각"이다. */
    private void found(String terms) {
        jdbc.sql(
                        """
                        WITH e AS (INSERT INTO venfit.local_evidence (tenant_id, source_url, snippet, checked_at)
                                   VALUES (?::uuid, 'https://example.invalid', '발췌', now()) RETURNING tenant_id, evidence_id),
                        m AS (INSERT INTO venfit.vendor_meta (tenant_id, vendor_id, meta_code, value, evidence_id,
                                  valid_until, meta_version, collection_origin, reuse_pr_id, revoked_at)
                              SELECT tenant_id, 1014, 'product_spec', '{}', evidence_id, %s FROM e RETURNING vendor_meta_id)
                        UPDATE venfit.eval_collect_item SET status = 'FOUND', vendor_meta_id = (SELECT vendor_meta_id FROM m)
                        WHERE vendor_id = 1014 AND meta_code = 'product_spec'
                        """
                                .formatted(terms))
                .param(TENANT)
                .update();
    }

    /** "업체/항목/모델/사업장" */
    private static List<String> items(Reply reply, String name) {
        return reply.data()
                .path(name)
                .valueStream()
                .flatMap(t ->
                        t.path("metaCodes")
                                .valueStream()
                                .map(code ->
                                        String.join(
                                                "/",
                                                t.path("vendorId").asString(),
                                                code.asString(),
                                                t.path("productModelRef").asString("-"),
                                                t.path("siteRef").asString("-"))))
                .toList();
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
        return call(LINE, run, key, 1014).get();
    }

    private Supplier<Reply> call(String line, ToolRun run, String key, long vendorId) {
        var body = new HashMap<>(body("AUTO", target(vendorId, "product_spec")));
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

    private static Map<String, Object> scoped(String model, String site, String... metaCodes) {
        var target = new HashMap<>(target(1014, metaCodes));
        target.put("productModelRef", model);
        target.put("siteRef", site);
        return target;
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

    /** 횟수, 호출 기록, 수집 대상, 업체 표시 전부. */
    private String state() {
        return value(
                """
                SELECT concat_ws('|',
                    (SELECT string_agg(l::text, ',' ORDER BY l::text) FROM venfit.purchase_request_line l),
                    (SELECT string_agg(c::text, ',' ORDER BY c::text) FROM venfit.collection_call c),
                    (SELECT string_agg(i::text, ',' ORDER BY i::text) FROM venfit.eval_collect_item i),
                    (SELECT string_agg(v::text, ',' ORDER BY v::text) FROM venfit.vendor_refresh_lock v))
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
        return overlap(lock, calls, () -> {});
    }

    /** 모두 기다리는 것을 확인한 뒤 beforeRelease를 하고 푼다. */
    private List<Reply> overlap(String lock, List<Supplier<Reply>> calls, Runnable beforeRelease) {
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
                    beforeRelease.run();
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
