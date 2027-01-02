package com.venfit.backend.purchase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.rfq.RfqApiTest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

/** 추가 조건 재추천(U-044)과 조건 문구·모호함 조회(U-040). */
class RecommendationRerunTests extends RfqApiTest {

    private static final String SEEDED = "10000000-0000-4000-8000-000000000021";
    private static final UUID REQUEST = UUID.fromString("10000000-0000-4000-8000-000000000001");
    private static final String LIMITS =
            """
            {"perModel": {"sonnet": {"calls": 1, "tokens": 1000, "costUsd": "5.00"},
                          "haiku": {"calls": 10, "tokens": 50, "costUsd": "5.00"},
                          "opus": {"calls": 10, "tokens": 1000, "costUsd": "0.50"}},
             "totalCostUsd": "1.50", "recommendationTimeSec": 60,
             "concurrentCalls": 3, "maxInputTokensPerCall": 16000, "metadataCalls": 3}
            """;
    private static final String PATH = "/api/v1/purchase-request-lines/" + LINE + "/recommendation";
    private static final String RERUN = PATH + "/rerun";
    private static final String TOOL =
            "/tools/v1/purchase-request-lines/" + LINE + "/recommendation";

    @BeforeEach
    void firstCriteria() {
        jdbc.sql("UPDATE venfit.eval_run SET criteria = ?::jsonb")
                .param(
                        """
                        [{"key": "SPEC_1", "source": "PR_EXTRA", "meta_code": "product_spec", "importance": "REQUIRED",
                          "value": {"specName": "구경", "unit": "mm", "value": 30}},
                         {"key": "STABILITY", "source": "BASE", "text": "기업 안정성", "importance": "REFERENCE"}]
                        """)
                .update();
    }

    @Test
    void refusesRerunWhenTotalCostIsExhausted() {
        limits(LIMITS);
        recordUsage(REQUEST, "sonnet", 1, "0.75", 0);
        recordUsage(REQUEST, "haiku", 1, "0.75", 0);
        assertUsageLimit(write(RERUN, key(), add("당일 출고", true)), 1, 0);
    }

    @Test
    void refusesRerunWhenRecommendationTimeIsExhausted() {
        limits(LIMITS);
        recordUsage(REQUEST, "haiku", 1, "0.10", 60);
        assertUsageLimit(write(RERUN, key(), add("당일 출고", true)), 1, 0);
    }

    @Test
    void refusesRerunWhenEveryConfiguredModelIsExhausted() {
        limits(LIMITS);
        recordUsage(REQUEST, "sonnet", 1, "0.10", 0);
        recordUsage(REQUEST, "haiku", 50, "0.10", 0);
        recordUsage(REQUEST, "opus", 1, "0.50", 0);
        assertUsageLimit(write(RERUN, key(), add("당일 출고", true)), 1, 0);
    }

    @Test
    void acceptsRerunWhenOnlyOneModelIsExhausted() {
        limits(LIMITS);
        recordUsage(REQUEST, "sonnet", 1, "0.10", 0);
        assertThat(write(RERUN, key(), add("당일 출고", true)).status()).isEqualTo(202);
    }

    @Test
    void acceptsRerunWithoutLimits() {
        recordUsage(REQUEST, "sonnet", 1000, "5.00", 60);
        assertThat(write(RERUN, key(), add("당일 출고", true)).status()).isEqualTo(202);
    }

    @Test
    void acceptsRerunWithMalformedLimits() {
        limits(LIMITS.replace("\"1.50\"", "1.50"));
        recordUsage(REQUEST, "sonnet", 1000, "5.00", 60);
        assertThat(write(RERUN, key(), add("당일 출고", true)).status()).isEqualTo(202);
    }

    @Test
    void replaysAcceptedKeyAfterExhaustionButRefusesNewKey() {
        limits(LIMITS);
        String key = key();
        var body = add("당일 출고", true);
        var first = write(RERUN, key, body);
        assertThat(first.status()).isEqualTo(202);
        finish(first.data().path("evalRunId").asString(), "DONE", "NONE");
        recordUsage(REQUEST, "haiku", 1, "1.50", 0);

        var replay = write(RERUN, key, body);
        assertThat(replay.status()).isEqualTo(202);
        assertThat(replay.data()).isEqualTo(first.data());
        assertUsageLimit(write(RERUN, key(), body), 2, 1);
    }

    @Test
    void ignoresUsageFromAnotherPurchaseRequest() {
        limits(LIMITS);
        var other =
                jdbc.sql(
                                """
                                WITH c AS (
                                    INSERT INTO venfit.conversation (tenant_id, emp_no, channel, status)
                                    SELECT tenant_id, 'M20101', 'REQUESTER', 'OPEN' FROM venfit.purchase_request
                                    WHERE purchase_request_id = ? RETURNING tenant_id, conversation_id
                                )
                                INSERT INTO venfit.purchase_request
                                    (tenant_id, conversation_id, requester_emp_no, buyer_emp_no, status, request_key)
                                SELECT tenant_id, conversation_id, 'M20101', 'P20101', 'REGISTERED', 'other-request'
                                FROM c RETURNING purchase_request_id
                                """)
                        .param(REQUEST)
                        .query(UUID.class)
                        .single();
        recordUsage(other, "haiku", 50, "1.50", 60);
        assertThat(write(RERUN, key(), add("당일 출고", true)).status()).isEqualTo(202);
    }

    @Test
    void addsAndRemovesConditionsOfTheLastRunThatProducedAResult() {
        jdbc.sql("UPDATE venfit.purchase_request_line SET meta_agent_calls = 1").update();
        var first = write(RERUN, key(), add(" 당일 출고 ", true));
        assertThat(first.status()).isEqualTo(202);
        assertThat(first.data().path("metadataCallsRemaining").asInt()).isEqualTo(2);
        String run = first.data().path("evalRunId").asString();
        assertThat(
                        value(
                                "SELECT concat_ws('/', trigger, status, parent_run_id) FROM venfit.eval_run WHERE eval_run_id = '"
                                        + run
                                        + "'"))
                .isEqualTo("ADDED_CONDITION/CANDIDATE_LOOKUP/" + SEEDED);
        assertThat(
                        value(
                                "SELECT concat_ws('/', start_kind, task, status, actor, payload ->> 'evalRunId') FROM venfit.task_run WHERE task_run_id = '"
                                        + first.data().path("taskRunId").asString()
                                        + "'"))
                .isEqualTo("USER_ACTION/RECOMMEND_RERUN/PENDING/P20101/" + run);
        JsonNode added = criterion(run, "당일 출고");
        assertThat(added.path("criterionSource").asString()).isEqualTo("BUYER_ADDED");
        assertThat(added.path("isRequired").asBoolean()).isTrue();
        assertThat(added.has("metaCode")).isFalse();
        assertThat(texts(run)).containsExactlyInAnyOrder("구경 30 mm", "기업 안정성", "당일 출고");

        finish(run, "DONE", "NONE");
        judge(run, 1014, "STABILITY", "NO_RESULT");
        String removedKey = added.path("criterionKey").asString();
        judge(run, 1014, removedKey, "AMBIGUOUS");
        // 빼기만 해도 되고, 지정하지 않은 조건은 남는다
        var second = write(RERUN, key(), remove(removedKey));
        assertThat(second.status()).isEqualTo(202);
        String nextRun = second.data().path("evalRunId").asString();
        assertThat(texts(nextRun)).containsExactlyInAnyOrder("구경 30 mm", "기업 안정성");
        assertThat(judgmentKeys(nextRun)).containsExactly("STABILITY");
        assertThat(judgmentKeys(run)).containsExactlyInAnyOrder("STABILITY", removedKey);
    }

    @Test
    void copiesPriorCandidatesEvidenceAndFinalJudgmentsWithoutRecommendingThem() {
        jdbc.sql(
                        """
                        UPDATE venfit.eval_run SET shown_rounds = 1, mirror_version = 42, mirror_synced_at = now();
                        UPDATE venfit.eval_candidate SET status = 'NOT_RECOMMENDED', rank = NULL, shown_round = NULL WHERE vendor_id = 1001;
                        UPDATE venfit.eval_candidate SET business_reg_no = NULL, item_match = '{"matches":[{"oldItemId":11}]}' WHERE vendor_id = 1001;
                        UPDATE venfit.eval_candidate SET status = 'EXCLUDED', exclusion_reason = 'REQUIRED_UNMET',
                            rank = NULL, shown_round = NULL WHERE vendor_id = 1016;
                        INSERT INTO venfit.eval_candidate (tenant_id, eval_run_id, vendor_id, is_existing_supplier, spec_match, status, exclusion_reason)
                        SELECT tenant_id, eval_run_id, v.vendor_id, false, 'PENDING', 'EXCLUDED', v.reason
                        FROM venfit.eval_run CROSS JOIN (VALUES (2001, 'REQUIRED_UNKNOWN'), (2002, 'ITEM_NOT_HANDLED')) v(vendor_id, reason);
                        UPDATE venfit.eval_candidate SET reason_evidence_ids = ARRAY['ref'] WHERE vendor_id = 1014;
                        INSERT INTO venfit.eval_evidence (tenant_id, eval_candidate_id, evidence_ref, source_kind, source_versions, snapshot, saved_at)
                        SELECT tenant_id, eval_candidate_id, 'ref', 'TEST', '{"v": 1}', '{"vendor": 1014}', '2026-12-01'
                        FROM venfit.eval_candidate WHERE vendor_id = 1014;
                        INSERT INTO venfit.eval_judgment (tenant_id, eval_candidate_id, criterion_key, round, verdict, judged_by, evidence_ids, is_final)
                        SELECT tenant_id, eval_candidate_id, 'STABILITY', 'FIRST', 'MET', 'LLM', ARRAY['ref'], false
                        FROM venfit.eval_candidate WHERE vendor_id = 1014;
                        """)
                .update();
        judge(SEEDED, 1014, "SPEC_1", "NO_RESULT");
        String original = candidateSnapshot(SEEDED);
        var started = write(RERUN, key(), add("당일 출고", true)).data();
        String run = started.path("evalRunId").asString();

        assertThat(candidateSnapshot(SEEDED)).isEqualTo(original);
        assertThat(judgmentKeys(SEEDED)).containsExactlyInAnyOrder("SPEC_1", "STABILITY");
        assertThat(judgmentKeys(run)).containsExactly("SPEC_1");
        assertThat(
                        jdbc.sql(
                                        """
                                        SELECT concat_ws('/', vendor_id, status, exclusion_reason, rank, shown_round)
                                        FROM venfit.eval_candidate WHERE eval_run_id = ?::uuid ORDER BY vendor_id
                                        """)
                                .param(run)
                                .query(String.class)
                                .list())
                .containsExactly(
                        "1001/ELIGIBLE",
                        "1014/ELIGIBLE",
                        "1016/ELIGIBLE",
                        "2001/ELIGIBLE",
                        "2002/EXCLUDED/ITEM_NOT_HANDLED");
        var evidence =
                jdbc.sql(
                                """
                                SELECT (to_jsonb(e) - 'eval_candidate_id' - 'eval_evidence_id')::text
                                FROM venfit.eval_evidence e JOIN venfit.eval_candidate c USING (tenant_id, eval_candidate_id)
                                WHERE c.eval_run_id IN (?::uuid, ?::uuid) AND c.reason_evidence_ids = ARRAY[e.evidence_ref]
                                """)
                        .params(SEEDED, run)
                        .query(String.class)
                        .list();
        assertThat(evidence).hasSize(2);
        assertThat(evidence.getFirst()).isEqualTo(evidence.getLast());

        var response = read(PATH + "?evalRunId=" + run);
        assertThat(response.status()).isEqualTo(200);
        assertThat(response.data().path("mirrorVersion").asLong()).isEqualTo(42);
        assertThat(
                        jdbc.sql(
                                        "SELECT count(DISTINCT mirror_synced_at) = 1 AND count(mirror_synced_at) = 2 FROM venfit.eval_run")
                                .query(Boolean.class)
                                .single())
                .isTrue();
        JsonNode current = response.data().path("runs").get(0);
        assertThat(current.path("shownRounds").asInt()).isZero();
        assertThat(current.path("vendors")).isEmpty();
        var tool =
                toolRead(
                        TOOL,
                        new ToolRun(
                                UUID.fromString(started.path("taskRunId").asString()),
                                "RECOMMEND_RERUN",
                                "P20101"),
                        LINE);
        assertThat(tool.status()).isEqualTo(200);
        assertThat(tool.data().path("runs").findValuesAsString("evalRunId")).containsExactly(run);
        var vendors = tool.data().path("runs").get(0).path("vendors");
        assertThat(vendors.findValuesAsString("vendorId"))
                .containsExactly("1001", "1014", "1016", "2001");
        assertThat(vendors.get(0).has("businessRegNo")).isFalse();
        assertThat(vendors.get(0).path("itemMatch").path("matches")).isEqualTo(json.readTree("[]"));
        var copied = vendors.get(1);
        assertThat(copied.path("businessRegNo").asString()).isEqualTo("0000001014");
        assertThat(copied.path("status").asString()).isEqualTo("ELIGIBLE");
        assertThat(copied.path("rank").isNull()).isTrue();
        assertThat(copied.path("judgments").findValuesAsString("criterionKey"))
                .containsExactly("SPEC_1");
        assertThat(copied.path("itemMatch").path("matches")).isEqualTo(json.readTree("[]"));
        assertThat(current.path("hasMore").asBoolean()).isFalse();
        assertThat(current.path("exclusions"))
                .isEqualTo(
                        json.readTree(
                                """
                                [{"reason":"ITEM_NOT_HANDLED","count":1}]
                                """));
        assertThat(criterion(run, "당일 출고").path("isAmbiguous").asBoolean()).isFalse();
    }

    @Test
    void rerunToolCannotReadAnotherTenantsRun() {
        var task = UUID.randomUUID();
        String otherLine =
                jdbc.sql(
                                """
                                WITH ids AS (SELECT gen_random_uuid() AS tenant),
                                c AS (INSERT INTO venfit.conversation (tenant_id, emp_no, channel, status)
                                    SELECT tenant, 'M20101', 'REQUESTER', 'OPEN' FROM ids RETURNING tenant_id, conversation_id),
                                p AS (INSERT INTO venfit.purchase_request (tenant_id, conversation_id, requester_emp_no, buyer_emp_no, status, request_key)
                                    SELECT tenant_id, conversation_id, 'M20101', 'P20101', 'REGISTERED', 'other-tenant' FROM c
                                    RETURNING tenant_id, purchase_request_id),
                                l AS (INSERT INTO venfit.purchase_request_line (tenant_id, purchase_request_id, line_no, raw_text, line_status)
                                    SELECT tenant_id, purchase_request_id, 1, '다른 고객사', 'REGISTERED' FROM p
                                    RETURNING tenant_id, purchase_request_line_id),
                                r AS (INSERT INTO venfit.eval_run (tenant_id, purchase_request_line_id, trigger, request_key, status, criteria)
                                    SELECT tenant_id, purchase_request_line_id, 'ADDED_CONDITION', 'other-run', 'CANDIDATE_LOOKUP', '[]' FROM l
                                    RETURNING tenant_id, purchase_request_line_id, eval_run_id)
                                INSERT INTO venfit.task_run (task_run_id, tenant_id, start_kind, event_id, task, status, purchase_request_line_id, actor, payload)
                                SELECT ?, tenant_id, 'USER_ACTION', 'other-task', 'RECOMMEND_RERUN', 'PENDING', purchase_request_line_id, 'P20101',
                                    jsonb_build_object('evalRunId', eval_run_id) FROM r RETURNING purchase_request_line_id::text
                                """)
                        .param(task)
                        .query(String.class)
                        .single();
        assertThat(
                        toolRead(
                                        TOOL.replace(LINE, otherLine),
                                        new ToolRun(task, "RECOMMEND_RERUN", "P20101"),
                                        otherLine)
                                .status())
                .isEqualTo(404);
    }

    @Test
    void finishesWithoutAnyRecommendationsWhenNoEvaluationWasSaved() {
        String requestKey = key();
        var reply = write(RERUN, requestKey, add("당일 출고", true));
        assertThat(reply.status()).isEqualTo(202);
        assertThat(write(RERUN, requestKey, add("당일 출고", true)).data()).isEqualTo(reply.data());
        String run = reply.data().path("evalRunId").asString();
        assertThat(count("eval_candidate WHERE eval_run_id = '" + run + "'")).isEqualTo(3);

        jdbc.sql("UPDATE venfit.task_run SET status = 'RUNNING', started_at = now()").update();
        var ended =
                endTask(
                        reply.data().path("taskRunId").asString(),
                        "RECOMMEND_RERUN",
                        Map.of("status", "DONE"));
        assertThat(ended.status()).as(ended.body().toString()).isEqualTo(200);
        var runs = read(PATH).data().path("runs");
        assertThat(runs.get(0).path("evalRunId").asString()).isEqualTo(run);
        assertThat(runs.get(0).path("status").asString()).isEqualTo("DONE");
        assertThat(runs.get(0).path("result").asString()).isEqualTo("NONE");
        assertThat(runs.get(0).path("vendors")).isEmpty();
        assertThat(runs.get(1).path("vendors")).hasSize(3);
        assertThat(
                        value(
                                "SELECT detail ->> 'vendor_ids' FROM venfit.work_record WHERE kind = 'RECOMMEND_DONE'"))
                .isEqualTo("[]");
    }

    /** 결과를 내지 못한 실행에서 더한 조건은 이어받지 않는다. */
    @ParameterizedTest
    @CsvSource({"FAILED,", "STOPPED,", "DONE, LOOKUP_FAILED"})
    void startsFromTheFirstCriteriaWhenNoRunProducedAResult(String status, String result) {
        finish(SEEDED, "FAILED", null);
        String run = rerun(add("당일 출고", false));
        finish(run, status, result);
        String nextRun = rerun(add("국내 생산", false));
        assertThat(texts(nextRun)).containsExactlyInAnyOrder("구경 30 mm", "기업 안정성", "국내 생산");
        assertThat(count("eval_candidate WHERE eval_run_id = '" + nextRun + "'")).isZero();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"conditions\":[]}",
                "{\"conditions\":[],\"removeCriterionKeys\":[]}",
                "{\"removeCriterionKeys\":[\"SPEC_1\"]}",
                "{\"conditions\":[],\"removeCriterionKeys\":[\"SPEC_1\"]}",
                "{\"conditions\":[],\"removeCriterionKeys\":[\"STABILITY\"]}",
                "{\"conditions\":[],\"removeCriterionKeys\":[\"없는 키\"]}",
                "{\"conditions\":[null]}",
                "{\"conditions\":[{\"text\":\"a\\u0000b\",\"isRequired\":true}]}",
                "{\"conditions\":[{\"text\":\" \",\"isRequired\":true}]}",
                "{\"conditions\":[{\"text\":\"당일 출고\"}]}"
            })
    void refusesWhatChangesNothingOrIsNotTheBuyers(String body) {
        var refused = write(RERUN, key(), json.readTree(body));
        assertThat(refused.status()).isEqualTo(422);
        assertThat(refused.code()).isEqualTo("VALIDATION_FAILED");
        assertThat(count("eval_run")).isEqualTo(1);
        assertThat(count("task_run WHERE task = 'RECOMMEND_RERUN'")).isZero();
    }

    @Test
    void textIsUpTo200Characters() {
        assertThat(write(RERUN, key(), add("가".repeat(201), true)).status()).isEqualTo(422);
        assertThat(write(RERUN, key(), add("가".repeat(200), true)).status()).isEqualTo(202);
    }

    @Test
    void theSameKeyStartsOneRun() {
        String key = key();
        var both =
                List.of(
                        CompletableFuture.supplyAsync(() -> write(RERUN, key, add("a", true))),
                        CompletableFuture.supplyAsync(() -> write(RERUN, key, add("a", true))));
        var first = both.get(0).join();
        assertThat(first.status()).isEqualTo(202);
        assertThat(both.get(1).join().data()).isEqualTo(first.data());
        // 끝난 뒤나 근거 수집 횟수가 바뀐 뒤에 다시 보내도 처음 결과를 준다
        finish(first.data().path("evalRunId").asString(), "DONE", "NONE");
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET closed_at = now(), meta_agent_calls = meta_agent_calls + 1")
                .update();
        assertThat(write(RERUN, key, add("a", true)).data()).isEqualTo(first.data());
        assertThat(write(RERUN, key, add("b", true)).code()).isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(count("eval_run")).isEqualTo(2);
        assertThat(count("task_run WHERE task = 'RECOMMEND_RERUN'")).isEqualTo(1);
    }

    /** 최초 추천이든 재추천이든 끝나기 전에는 새 요청을 받지 않고, 이미 받은 키에는 처음 결과를 준다. */
    @ParameterizedTest
    @ValueSource(
            strings = {"CANDIDATE_LOOKUP", "ELIGIBILITY", "EVALUATING", "COLLECTING", "RANKING"})
    void refusesANewRequestWhileARecommendationIsInProgress(String status) {
        finish(SEEDED, status, null);
        assertInProgress(write(RERUN, key(), add("a", true)));
        assertThat(count("eval_run")).isEqualTo(1);
        assertThat(count("task_run WHERE task = 'RECOMMEND_RERUN'")).isZero();

        finish(SEEDED, "DONE", "RECOMMENDED");
        String key = key();
        var first = write(RERUN, key, add("a", true));
        finish(first.data().path("evalRunId").asString(), status, null);
        assertInProgress(write(RERUN, key(), add("b", true)));
        var again = write(RERUN, key, add("a", true));
        assertThat(again.status()).isEqualTo(202);
        assertThat(again.data()).isEqualTo(first.data());
        assertThat(write(RERUN, key, add("b", true)).code()).isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(count("eval_run")).isEqualTo(2);
        assertThat(count("task_run WHERE task = 'RECOMMEND_RERUN'")).isEqualTo(1);
    }

    /** 보류로 멈춘 추천은 이어서 할 것이라 진행 중이고, 실패나 중단으로 끝나면 다시 받는다. */
    @ParameterizedTest
    @CsvSource({
        "VENDOR_RECOMMEND, FAILED, 오류",
        "VENDOR_RECOMMEND, STOPPED, TIME_LIMIT",
        "RECOMMEND_RERUN, FAILED, 오류",
        "RECOMMEND_RERUN, STOPPED, TIME_LIMIT"
    })
    void aHeldRecommendationIsInProgressUntilItEnds(String task, String status, String reason) {
        String run;
        if ("RECOMMEND_RERUN".equals(task)) {
            run = write(RERUN, key(), add("a", true)).data().path("taskRunId").asString();
        } else {
            finish(SEEDED, "RANKING", null);
            run =
                    value(
                            "INSERT INTO venfit.task_run (tenant_id, start_kind, event_id, task, status, purchase_request_line_id, actor, payload) SELECT tenant_id, 'ERP_EVENT', 'first', 'VENDOR_RECOMMEND', 'PENDING', purchase_request_line_id, 'SYSTEM', jsonb_build_object('evalRunId', eval_run_id) FROM venfit.eval_run RETURNING task_run_id");
        }
        jdbc.sql("UPDATE venfit.task_run SET status = 'RUNNING', started_at = now()").update();
        String line = "/api/v1/purchase-request-lines/" + LINE;
        assertThat(write(line + "/hold", key(), Map.of("reason", "규격 확인")).status()).isEqualTo(200);
        assertThat(value("SELECT status || '/' || stop_reason FROM venfit.task_run"))
                .isEqualTo("STOPPED/BUYER_HOLD");
        assertInProgress(write(RERUN, key(), add("b", true)));

        // 재개를 기다리는 동안에도 진행 중이다
        assertThat(write(line + "/resume", key(), Map.of("reason", "확인함")).status()).isEqualTo(200);
        assertThat(value("SELECT status FROM venfit.task_run")).isEqualTo("PENDING");
        assertInProgress(write(RERUN, key(), add("b", true)));

        jdbc.sql("UPDATE venfit.task_run SET status = 'RUNNING', started_at = now()").update();
        var ended = endTask(run, task, Map.of("status", status, "reason", reason));
        assertThat(ended.status()).as(ended.body().toString()).isEqualTo(200);
        assertThat(write(RERUN, key(), add("b", true)).status()).isEqualTo(202);
    }

    @Test
    void differentKeysAtTheSameTimeStartOneRun() {
        var both =
                Stream.of("a", "b")
                        .map(text ->
                                CompletableFuture.supplyAsync(
                                        () -> write(RERUN, key(), add(text, true))))
                        .toList();
        var replies = both.stream().map(CompletableFuture::join).toList();
        assertThat(replies).extracting(Reply::status).containsExactlyInAnyOrder(202, 409);
        assertInProgress(replies.stream().filter(r -> r.status() == 409).findFirst().orElseThrow());
        assertThat(count("eval_run")).isEqualTo(2);
        assertThat(count("task_run WHERE task = 'RECOMMEND_RERUN'")).isEqualTo(1);
    }

    @Test
    void theSameKeyOnAnotherLineConflicts() {
        String other =
                value(
                        "INSERT INTO venfit.purchase_request_line (tenant_id, purchase_request_id, line_no, raw_text, line_status) SELECT tenant_id, purchase_request_id, 2, '둘째 행', 'REGISTERED' FROM venfit.purchase_request_line RETURNING purchase_request_line_id");
        String key = key();
        assertThat(write(RERUN, key, add("a", true)).status()).isEqualTo(202);
        var refused = write(RERUN.replace(LINE, other), key, add("a", true));
        assertThat(refused.status()).isEqualTo(409);
        assertThat(refused.code()).isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(count("eval_run")).isEqualTo(2);
    }

    @Test
    void onlyTheBuyerOfAnOpenLineMayRerun() {
        login("P99999", Role.BUYER);
        assertThat(write(RERUN, key(), add("a", true)).status()).isEqualTo(404);
        login("P20101", Role.REQUESTER);
        assertThat(write(RERUN, key(), add("a", true)).status()).isEqualTo(403);
        login("P20101", Role.BUYER);
        jdbc.sql("UPDATE venfit.purchase_request_line SET closed_at = now()").update();
        assertThat(write(RERUN, key(), add("a", true)).code()).isEqualTo("LINE_CLOSED");
        assertThat(count("eval_run")).isEqualTo(1);
    }

    /** 담당자가 쓴 조건을 평가한 업체가 모두 모호하다고 했을 때만 모호하다. 추천되지 않은 업체의 판정도 본다. */
    @Test
    void aConditionIsAmbiguousOnlyWhenEveryEvaluatedVendorSaysSo() {
        String key = "BUYER_x";
        jdbc.sql(
                        "UPDATE venfit.eval_run SET criteria = criteria || '[{\"key\": \"BUYER_x\", \"source\": \"BUYER_ADDED\", \"text\": \"빠른 곳\", \"importance\": \"REFERENCE\"}]'")
                .update();
        assertThat(ambiguous("빠른 곳")).isFalse();
        judge(SEEDED, 1014, key, "AMBIGUOUS");
        judge(SEEDED, 1014, "STABILITY", "AMBIGUOUS");
        assertThat(ambiguous("빠른 곳")).isTrue();
        assertThat(ambiguous("기업 안정성")).isFalse();
        jdbc.sql(
                        "UPDATE venfit.eval_candidate SET status = 'EXCLUDED', exclusion_reason = 'REQUIRED_UNKNOWN', rank = NULL, shown_round = NULL WHERE vendor_id = 1001")
                .update();
        judge(SEEDED, 1001, key, "NO_RESULT");
        assertThat(ambiguous("빠른 곳")).isFalse();
    }

    /** 값의 모양마다 규격 조건의 문구가 있다. */
    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "{\"specName\":\"재질\",\"categorical\":\"황동\"}|재질 황동",
                "{\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":1,\"maxValue\":20}|압력 1~20 bar",
                "{\"specName\":\"압력\",\"unit\":\"bar\",\"minValue\":5}|압력 5 bar 이상",
                "{\"specName\":\"압력\",\"unit\":\"bar\",\"maxValue\":30}|압력 30 bar 이하",
                "\"φ6\"|φ6"
            })
    void specConditionsHaveAText(String value, String text) {
        jdbc.sql(
                        "UPDATE venfit.eval_run SET criteria = jsonb_build_array(jsonb_build_object('key', 'SPEC_1', 'source', 'PR_EXTRA', 'value', ?::jsonb))")
                .param(value)
                .update();
        assertThat(texts(SEEDED)).containsExactly(text);
    }

    private void assertUsageLimit(Reply refused, int evaluations, int reruns) {
        assertThat(refused.status()).isEqualTo(429);
        assertThat(refused.code()).isEqualTo("USAGE_LIMIT_REACHED");
        assertThat(count("eval_run")).isEqualTo(evaluations);
        assertThat(count("task_run WHERE task = 'RECOMMEND_RERUN'")).isEqualTo(reruns);
    }

    private void limits(String value) {
        jdbc.sql(
                        "INSERT INTO venfit.app_config (config_key, tenant_id, value) SELECT 'limits', tenant_id, ?::jsonb FROM venfit.purchase_request WHERE purchase_request_id = ?")
                .params(value, REQUEST)
                .update();
    }

    private void recordUsage(UUID request, String model, int tokens, String cost, int seconds) {
        jdbc.sql(
                        """
                        WITH t AS (
                            INSERT INTO venfit.task_run
                                (tenant_id, start_kind, event_id, task, status, purchase_request_id, payload, started_at, ended_at)
                            SELECT tenant_id, 'USER_ACTION', gen_random_uuid()::text, 'VENDOR_RECOMMEND', 'DONE',
                                   purchase_request_id, jsonb_build_object('elapsedSeconds', ?::int), now(), now()
                            FROM venfit.purchase_request WHERE purchase_request_id = ?
                            RETURNING tenant_id, task_run_id, purchase_request_id
                        )
                        INSERT INTO venfit.llm_usage
                            (tenant_id, task_run_id, purchase_request_id, judgment_name, agent, model_id, model_tier,
                             model_policy_version, region, prompt_version, input_hash, status, estimated_cost_usd, input_tokens, cost_usd)
                        SELECT tenant_id, task_run_id, purchase_request_id, 'comparison', 'buyer', ?, 'MID', 1,
                               'local', '1', 'x', 'PASS', ?::numeric, ?, ?::numeric FROM t
                        """)
                .params(seconds, request, model, cost, tokens, cost)
                .update();
    }

    private static void assertInProgress(Reply refused) {
        assertThat(refused.status()).isEqualTo(409);
        assertThat(refused.code()).isEqualTo("RECOMMENDATION_IN_PROGRESS");
    }

    private static Map<String, Object> add(String text, boolean required) {
        return Map.of("conditions", List.of(Map.of("text", text, "isRequired", required)));
    }

    private static Map<String, Object> remove(String key) {
        return Map.of("conditions", List.of(), "removeCriterionKeys", List.of(key));
    }

    private String rerun(Map<String, Object> body) {
        return write(RERUN, key(), body).data().path("evalRunId").asString();
    }

    private void finish(String run, String status, String result) {
        jdbc.sql("UPDATE venfit.eval_run SET status = ?, result = ? WHERE eval_run_id = ?::uuid")
                .params(status, result, run)
                .update();
    }

    private Reply endTask(String run, String task, Map<String, String> body) {
        return call(
                post("/tools/v1/runs/" + run + "/finish")
                        .header("X-Pr-Line-Id", LINE)
                        .requestAttr(
                                ToolRun.NAME, new ToolRun(UUID.fromString(run), task, "SYSTEM"))
                        .contentType("application/json")
                        .content(json.writeValueAsString(body)));
    }

    private Reply toolRead(String path, ToolRun run, String line) {
        return call(get(path).header("X-Pr-Line-Id", line).requestAttr(ToolRun.NAME, run));
    }

    private String candidateSnapshot(String run) {
        return jdbc.sql(
                        "SELECT jsonb_agg(to_jsonb(c) ORDER BY vendor_id)::text FROM venfit.eval_candidate c WHERE eval_run_id = ?::uuid")
                .param(run)
                .query(String.class)
                .single();
    }

    private List<String> judgmentKeys(String run) {
        return jdbc.sql(
                        """
                        SELECT criterion_key FROM venfit.eval_judgment j
                        JOIN venfit.eval_candidate c USING (tenant_id, eval_candidate_id)
                        WHERE c.eval_run_id = ?::uuid
                        """)
                .param(run)
                .query(String.class)
                .list();
    }

    private void judge(String run, long vendorId, String key, String unknownReason) {
        jdbc.sql(
                        """
                        INSERT INTO venfit.eval_judgment (tenant_id, eval_candidate_id, criterion_key, round, verdict, judged_by, unknown_reason, reason, is_final)
                        SELECT tenant_id, eval_candidate_id, ?, 'FIRST', 'UNKNOWN', 'LLM', ?, '사유', true
                        FROM venfit.eval_candidate WHERE eval_run_id = ?::uuid AND vendor_id = ?
                        """)
                .params(key, unknownReason, run, vendorId)
                .update();
    }

    private JsonNode criteria(String run) {
        return read(PATH + "?evalRunId=" + UUID.fromString(run))
                .data()
                .path("runs")
                .get(0)
                .path("criteria");
    }

    private List<String> texts(String run) {
        return criteria(run).findValuesAsString("text");
    }

    private JsonNode criterion(String run, String text) {
        return criteria(run)
                .valueStream()
                .filter(c -> text.equals(c.path("text").asString()))
                .findFirst()
                .orElseThrow();
    }

    private boolean ambiguous(String text) {
        return criterion(SEEDED, text).get("isAmbiguous").asBoolean();
    }
}
