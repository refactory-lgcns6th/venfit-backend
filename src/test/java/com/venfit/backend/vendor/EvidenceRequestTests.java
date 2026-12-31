package com.venfit.backend.vendor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.rfq.RfqApiTest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** 업체 평가 근거 보강 요청(U-045). */
class EvidenceRequestTests extends RfqApiTest {

    private static final String SEEDED = "10000000-0000-4000-8000-000000000021";
    private static final String LINE_PATH = "/api/v1/purchase-request-lines/" + LINE;
    private static final String PATH = LINE_PATH + "/evidence-requests";
    private static final Map<String, Object> ALL = Map.of("targets", List.of());

    @Test
    void acceptsTheChosenItemsWithoutUsingACall() {
        jdbc.sql("UPDATE venfit.purchase_request_line SET meta_agent_calls = 1").update();
        var accepted = write(PATH, key(), target(1014, "moq", "certification", "moq"));
        assertThat(accepted.status()).isEqualTo(202);
        assertThat(accepted.data().path("metadataCallsRemaining").asInt()).isEqualTo(2);
        String run = accepted.data().path("evalRunId").asString();
        assertThat(
                        value(
                                "SELECT concat_ws('/', trigger, status, parent_run_id) FROM venfit.eval_run WHERE eval_run_id = '"
                                        + run
                                        + "'"))
                .isEqualTo("EVIDENCE_REQUEST/COLLECTING/" + SEEDED);
        assertThat(
                        value(
                                "SELECT concat_ws('/', task_run_id, start_kind, status, actor, payload ->> 'evalRunId') FROM venfit.task_run WHERE task = 'EVIDENCE_COLLECT'"))
                .isEqualTo(
                        accepted.data().path("taskRunId").asString()
                                + "/USER_ACTION/PENDING/P20101/"
                                + run);
        assertThat(json.readTree(value("SELECT payload -> 'targets' FROM venfit.task_run")))
                .isEqualTo(
                        json.readTree(
                                "[{\"vendorId\":1014,\"metaCodes\":[\"certification\",\"moq\"]}]"));
        assertThat(value("SELECT meta_agent_calls FROM venfit.purchase_request_line"))
                .isEqualTo("1");
        assertThat(count("collection_call")).isZero();
    }

    @Test
    void theNewRunShowsTheSameVendorsRanksAndJudgments() {
        jdbc.sql(
                        """
                        UPDATE venfit.eval_run SET shown_rounds = 2, mirror_version = 7, mirror_synced_at = now(), criteria =
                            '[{"key": "STABILITY", "source": "BASE", "importance": "REFERENCE", "value": "안정성"}]'
                        """)
                .update();
        jdbc.sql(
                        """
                        UPDATE venfit.eval_candidate SET reason = '사유 ' || rank, reason_evidence_ids = ARRAY['ref'], biz_status = 'ACTIVE', biz_status_as_of = now(),
                            trade_snapshot = '{"count": 1}', item_match = '{"matchedSpecCount": 1, "totalSpecCount": 2}',
                            shown_round = CASE rank WHEN 3 THEN 2 ELSE 1 END
                        """)
                .update();
        // 제외된 업체와, 추천됐지만 아직 보여 주지 않은 업체도 함께 이어받는다
        jdbc.sql(
                        """
                        INSERT INTO venfit.eval_candidate (tenant_id, eval_run_id, vendor_id, is_existing_supplier, spec_match, status, exclusion_reason, rank)
                        SELECT tenant_id, eval_run_id, v.id, false, 'PENDING', v.status, v.reason, v.rank FROM venfit.eval_run,
                            (VALUES (2001, 'EXCLUDED', 'REQUIRED_UNKNOWN', NULL::int), (2002, 'RECOMMENDABLE', NULL, 6)) v (id, status, reason, rank)
                        """)
                .update();
        jdbc.sql(
                        """
                        INSERT INTO venfit.eval_evidence (tenant_id, eval_candidate_id, evidence_ref, source_kind, source_versions, snapshot, saved_at)
                        SELECT tenant_id, eval_candidate_id, 'ref', 'TEST', '{"v": 1}', jsonb_build_object('vendor', vendor_id), '2026-12-01' FROM venfit.eval_candidate
                        """)
                .update();
        jdbc.sql(
                        """
                        INSERT INTO venfit.eval_judgment (tenant_id, eval_candidate_id, criterion_key, round, verdict, judged_by, evidence_ids, applies_to, valid_until,
                            unknown_reason, reason, is_final)
                        SELECT tenant_id, eval_candidate_id, 'STABILITY', v.round, v.verdict, 'LLM', ARRAY['ref'], '{"siteRef": "a"}', '2027-06-30', v.unknown, '판정 ' || vendor_id, v.final
                        FROM venfit.eval_candidate, (VALUES ('FIRST', 'UNKNOWN', 'NO_RESULT', false), ('REJUDGE', 'MET', NULL, true)) v (round, verdict, unknown, final)
                        """)
                .update();
        String before = stored(SEEDED, true);

        String run = accept();

        JsonNode runs = read(LINE_PATH + "/recommendation").data().path("runs");
        assertThat(runs.findValuesAsString("evalRunId")).containsExactly(run, SEEDED);
        assertThat(runs.get(0).path("vendors")).hasSize(3);
        assertThat(comparable(runs.get(0))).isEqualTo(comparable(runs.get(1)));
        assertThat(stored(run, false)).isEqualTo(stored(SEEDED, false));
        assertThat(stored(SEEDED, true)).isEqualTo(before);
        assertThat(
                        count(
                                "eval_judgment JOIN venfit.eval_candidate USING (eval_candidate_id) WHERE NOT is_final AND eval_run_id = '"
                                        + run
                                        + "'"))
                .isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"targets\":null}", "{\"targets\":[]}"})
    void anEmptyRequestIsAcceptedEvenWhenNoVendorWasRecommended(String body) {
        jdbc.sql(
                        "UPDATE venfit.eval_candidate SET status = 'EXCLUDED', exclusion_reason = 'REQUIRED_UNKNOWN', rank = NULL, shown_round = NULL")
                .update();
        jdbc.sql("UPDATE venfit.eval_run SET result = 'NONE'").update();
        assertThat(write(PATH, key(), json.readTree(body)).status()).isEqualTo(202);
        assertThat(value("SELECT payload ->> 'targets' FROM venfit.task_run")).isEqualTo("[]");
    }

    @ParameterizedTest
    @CsvSource({
        "REQUIRED_UNKNOWN, 202",
        "REQUIRED_UNMET, 202",
        "ERP_RESTRICTED, 422",
        "CLOSED, 422",
        "ITEM_NOT_HANDLED, 422"
    })
    void onlyVendorsThatEvidenceCanHelpAreAccepted(String exclusion, int status) {
        jdbc.sql(
                        "UPDATE venfit.eval_candidate SET status = 'EXCLUDED', exclusion_reason = ? WHERE vendor_id = 1014")
                .param(exclusion)
                .update();
        assertThat(write(PATH, key(), target(1014, "moq")).status()).isEqualTo(status);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"targets\":[{\"vendorId\":9999,\"metaCodes\":[\"moq\"]}]}",
                "{\"targets\":[{\"vendorId\":1014,\"metaCodes\":[\"moq\"]},{\"vendorId\":9999,\"metaCodes\":[\"moq\"]}]}",
                "{\"targets\":[{\"vendorId\":1014,\"metaCodes\":[]}]}",
                "{\"targets\":[{\"vendorId\":1014}]}",
                "{\"targets\":[{\"metaCodes\":[\"moq\"]}]}",
                "{\"targets\":[null]}",
                "{\"targets\":[{\"vendorId\":1014,\"metaCodes\":[\"business_status\"]}]}",
                "{\"targets\":[{\"vendorId\":1014,\"metaCodes\":[\"a b\"]}]}"
            })
    void refusesTargetsThatCannotBeCollected(String body) {
        var refused = write(PATH, key(), json.readTree(body));
        assertThat(refused.status()).isEqualTo(422);
        assertThat(refused.code()).isEqualTo("VALIDATION_FAILED");
        assertNothingAccepted();
    }

    @ParameterizedTest
    @CsvSource({
        "FAILED,, 404, NOT_FOUND",
        "STOPPED,, 404, NOT_FOUND",
        "DONE, LOOKUP_FAILED, 404, NOT_FOUND",
        "CANDIDATE_LOOKUP,, 409, RECOMMENDATION_IN_PROGRESS",
        "COLLECTING,, 409, RECOMMENDATION_IN_PROGRESS"
    })
    void needsAFinishedRecommendation(String status, String result, int http, String code) {
        jdbc.sql("UPDATE venfit.eval_run SET status = ?, result = ?")
                .params(status, result)
                .update();
        var refused = write(PATH, key(), ALL);
        assertThat(refused.status()).isEqualTo(http);
        assertThat(refused.code()).isEqualTo(code);
        assertNothingAccepted();
    }

    @Test
    void refusesALineThatUsedEveryCall() {
        jdbc.sql("UPDATE venfit.purchase_request_line SET meta_agent_calls = 3").update();
        var refused = write(PATH, key(), ALL);
        assertThat(refused.status()).isEqualTo(429);
        assertThat(refused.code()).isEqualTo("METADATA_LIMIT_REACHED");
        assertNothingAccepted();
    }

    @Test
    void onlyTheBuyerOfAnOpenLineMayRequest() {
        login("P99999", Role.BUYER);
        assertThat(write(PATH, key(), ALL).status()).isEqualTo(404);
        login("P20101", Role.REQUESTER);
        assertThat(write(PATH, key(), ALL).status()).isEqualTo(403);
        login("P20101", Role.BUYER);
        hold("HOLD");
        assertThat(write(PATH, key(), ALL).code()).isEqualTo("BUYER_HOLD");
        hold("RESUME");
        jdbc.sql("UPDATE venfit.purchase_request_line SET closed_at = now()").update();
        assertThat(write(PATH, key(), ALL).code()).isEqualTo("LINE_CLOSED");
        assertNothingAccepted();
    }

    @Test
    void theSameKeyKeepsTheFirstAnswer() {
        String key = key();
        var body = target(1014, "moq", "certification");
        var first = write(PATH, key, body);
        assertThat(first.status()).isEqualTo(202);
        jdbc.sql("UPDATE venfit.purchase_request_line SET meta_agent_calls = 3, closed_at = now()")
                .update();
        var again = write(PATH, key, target(1014, "certification", "moq"));
        assertThat(again.status()).isEqualTo(202);
        assertThat(again.data()).isEqualTo(first.data());
        assertThat(write(PATH, key, ALL).code()).isEqualTo("IDEMPOTENCY_CONFLICT");

        String other =
                value(
                        "INSERT INTO venfit.purchase_request_line (tenant_id, purchase_request_id, line_no, raw_text, line_status) SELECT tenant_id, purchase_request_id, 2, '둘째 행', 'REGISTERED' FROM venfit.purchase_request_line RETURNING purchase_request_line_id");
        assertThat(write(PATH.replace(LINE, other), key, body).code())
                .isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(count("eval_run")).isEqualTo(2);
        assertThat(count("task_run")).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void requestsAtTheSameTimeStartOneTask(boolean sameKey) {
        String key = key();
        var replies =
                Stream.of(key, sameKey ? key : key())
                        .map(k -> CompletableFuture.supplyAsync(() -> write(PATH, k, ALL)))
                        .toList()
                        .stream()
                        .map(CompletableFuture::join)
                        .toList();
        assertThat(replies)
                .extracting(Reply::status)
                .containsExactlyInAnyOrder(202, sameKey ? 202 : 409);
        if (sameKey) {
            assertThat(replies.get(0).data()).isEqualTo(replies.get(1).data());
        }
        assertThat(count("eval_run")).isEqualTo(2);
        assertThat(count("task_run")).isEqualTo(1);
    }

    @Test
    void finishingClosesTheRunAndLetsTheBuyerAskAgain() {
        String run = accept();
        assertThat(write(PATH, key(), ALL).code()).isEqualTo("RECOMMENDATION_IN_PROGRESS");
        finish("DONE");
        assertThat(
                        value(
                                "SELECT status || '/' || result FROM venfit.eval_run WHERE eval_run_id = '"
                                        + run
                                        + "'"))
                .isEqualTo("DONE/RECOMMENDED");
        assertThat(
                        count(
                                "work_record WHERE kind = 'RECOMMEND_DONE' AND detail ->> 'eval_run_id' = '"
                                        + run
                                        + "'"))
                .isEqualTo(1);
        assertThat(count("notification WHERE event_id = 'RECOMMEND_DONE/" + run + "'"))
                .isEqualTo(1);

        String next = accept();
        assertThat(
                        value(
                                "SELECT parent_run_id FROM venfit.eval_run WHERE eval_run_id = '"
                                        + next
                                        + "'"))
                .isEqualTo(run);
    }

    @Test
    void aFailedCollectionLeavesTheEarlierRecommendation() {
        String run = accept();
        finish("FAILED");
        JsonNode runs = read(LINE_PATH + "/recommendation").data().path("runs");
        assertThat(runs.findValuesAsString("evalRunId")).containsExactly(run, SEEDED);
        assertThat(runs.get(0).path("status").asString()).isEqualTo("FAILED");
        assertThat(runs.get(1).path("vendors")).hasSize(3);
        assertThat(choose(SEEDED).status()).isEqualTo(200);
        // 실패한 실행이 아니라 결과를 낸 실행에서 다시 시작한다
        assertThat(
                        value(
                                "SELECT parent_run_id FROM venfit.eval_run WHERE eval_run_id = '"
                                        + accept()
                                        + "'"))
                .isEqualTo(SEEDED);
    }

    /** 순위를 이어받은 실행은 몇 번을 거쳐도 대체 모델의 추천이고, 이전 실행의 재확인으로 넘어가지 않는다. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aRankingInheritedFromAFallbackModelNeedsItsOwnReview(boolean fallback) {
        jdbc.sql(
                        """
                        WITH recommendation AS (
                            INSERT INTO venfit.task_run (tenant_id, purchase_request_line_id, event_id, start_kind, task, status, payload)
                            SELECT tenant_id, purchase_request_line_id, 'test', 'ERP_EVENT', 'VENDOR_RECOMMEND', 'DONE', jsonb_build_object('evalRunId', eval_run_id)
                            FROM venfit.eval_run RETURNING task_run_id, tenant_id
                        )
                        INSERT INTO venfit.llm_usage (tenant_id, task_run_id, judgment_name, agent, model_id, model_tier,
                            model_policy_version, region, is_fallback_model, prompt_version, input_hash, status, estimated_cost_usd)
                        SELECT tenant_id, task_run_id, 'vendor_rank', 'test', 'test', 'MID', 1, 'test', ?, 'test', 'test', 'PASS', 0 FROM recommendation
                        """)
                .param(fallback)
                .update();
        acknowledge(SEEDED);
        accept();
        finish("DONE");
        String run = accept();
        finish("DONE");

        JsonNode latest = read(LINE_PATH + "/recommendation").data().path("runs").get(0);
        assertThat(latest.path("evalRunId").asString()).isEqualTo(run);
        assertThat(latest.path("isFallbackModel").asBoolean()).isEqualTo(fallback);
        assertThat(latest.path("fallbackAckAt").isNull()).isTrue();
        if (fallback) {
            assertThat(choose(run).code()).isEqualTo("FALLBACK_ACK_REQUIRED");
            acknowledge(run);
        }
        assertThat(choose(run).status()).isEqualTo(200);
    }

    private static Map<String, Object> target(long vendorId, String... metaCodes) {
        return Map.of(
                "targets", List.of(Map.of("vendorId", vendorId, "metaCodes", List.of(metaCodes))));
    }

    private String accept() {
        var accepted = write(PATH, key(), ALL);
        assertThat(accepted.status()).as(accepted.body().toString()).isEqualTo(202);
        return accepted.data().path("evalRunId").asString();
    }

    private void assertNothingAccepted() {
        assertThat(count("eval_run")).isEqualTo(1);
        assertThat(count("task_run")).isZero();
    }

    /** 대기 중인 보강 작업을 T-34로 끝낸다. */
    private void finish(String status) {
        String task =
                value(
                        "UPDATE venfit.task_run SET status = 'RUNNING', started_at = now() WHERE task = 'EVIDENCE_COLLECT' AND status = 'PENDING' RETURNING task_run_id");
        Map<String, String> body =
                "DONE".equals(status)
                        ? Map.of("status", status)
                        : Map.of("status", status, "reason", "오류");
        var ended =
                call(
                        post("/tools/v1/runs/" + task + "/finish")
                                .header("X-Pr-Line-Id", LINE)
                                .requestAttr(
                                        ToolRun.NAME,
                                        new ToolRun(
                                                UUID.fromString(task),
                                                "EVIDENCE_COLLECT",
                                                "P20101"))
                                .contentType("application/json")
                                .content(json.writeValueAsString(body)));
        assertThat(ended.status()).as(ended.body().toString()).isEqualTo(200);
    }

    private void acknowledge(String run) {
        assertThat(
                        write(
                                        "/api/v1/eval-runs/" + run + "/fallback-review/acknowledge",
                                        null,
                                        Map.of())
                                .status())
                .isEqualTo(200);
    }

    private Reply choose(String run) {
        String candidate =
                value(
                        "SELECT eval_candidate_id FROM venfit.eval_candidate WHERE vendor_id = 1014 AND eval_run_id = '"
                                + run
                                + "'");
        return write(
                LINE_PATH + "/rfq-target-choices",
                null,
                Map.of("vendorId", 1014, "action", "SELECTED", "evalCandidateId", candidate));
    }

    /** 실행마다 다른 값을 뺀 U-040의 실행. */
    private static JsonNode comparable(JsonNode run) {
        ObjectNode copy = (ObjectNode) run.deepCopy();
        copy.remove(List.of("evalRunId", "trigger", "status", "result"));
        copy.path("vendors").forEach(v -> ((ObjectNode) v).remove("evalCandidateId"));
        return copy;
    }

    /** 저장된 실행의 조건, 후보, 근거, 최종 판정. exact면 ID와 시각, 최종이 아닌 판정까지 본다. */
    private String stored(String run, boolean exact) {
        return jdbc.sql(
                        """
                        WITH ignored (keys) AS (SELECT CASE WHEN :exact THEN '{}' ELSE ARRAY['eval_run_id', 'eval_candidate_id', 'eval_evidence_id', 'eval_judgment_id',
                            'trigger', 'parent_run_id', 'request_key', 'completed_at', 'created_at', 'updated_at'] END)
                        SELECT jsonb_build_object(
                            'run', (SELECT CASE WHEN :exact THEN to_jsonb(r) ELSE jsonb_build_array(r.criteria, r.mirror_version, r.mirror_synced_at, r.shown_rounds) END
                                    FROM venfit.eval_run r WHERE r.eval_run_id = :run::uuid),
                            'vendors', (SELECT jsonb_agg(jsonb_build_array(to_jsonb(c) - i.keys,
                                    (SELECT jsonb_agg(to_jsonb(e) - i.keys) FROM venfit.eval_evidence e WHERE e.eval_candidate_id = c.eval_candidate_id),
                                    (SELECT jsonb_agg(to_jsonb(j) - i.keys ORDER BY j.round) FROM venfit.eval_judgment j
                                     WHERE j.eval_candidate_id = c.eval_candidate_id AND (:exact OR j.is_final))) ORDER BY c.vendor_id)
                                FROM venfit.eval_candidate c, ignored i WHERE c.eval_run_id = :run::uuid))::text
                        """)
                .param("exact", exact)
                .param("run", run)
                .query(String.class)
                .single();
    }
}
