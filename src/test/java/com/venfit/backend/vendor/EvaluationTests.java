package com.venfit.backend.vendor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.rfq.RfqApiTest;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** 업체별 추천 평가 저장(T-13)과 저장한 평가의 상세(U-041). */
class EvaluationTests extends RfqApiTest {

    private static final String EVAL = "10000000-0000-4000-8000-000000000021";

    private static final String NEXT =
            "/api/v1/purchase-request-lines/" + LINE + "/recommendation/next-page";

    /** 공동 시험 업체 1014에 더해 7201~7207. 근거 번호는 업체 번호와 같다. */
    private static final String VENDORS = "(1014, 7201, 7202, 7203, 7204, 7205, 7206, 7207)";

    @Autowired TransactionTemplate tx;

    private ToolRun run;

    /** saveJudgment가 보내는 적용 범위. null이면 업체 전체다. */
    private Object appliesTo;

    @BeforeEach
    void openEvaluation() {
        clearMirror();
        jdbc.sql(
                        """
                        INSERT INTO common_mirror.listing (listing_id, source_id, source_listing_key) VALUES (900000001, 900000001, 'T-13');
                        INSERT INTO common_mirror.listing_item (listing_item_id, listing_id) SELECT id, 900000001 FROM generate_series(7200, 7207) id;
                        INSERT INTO common_mirror.evidence (evidence_id, source_id, captured_at, locator, listing_item_id)
                            SELECT id, 900000001, now(), 'test', id FROM generate_series(7200, 7207) id;
                        INSERT INTO common_mirror.vendor SELECT id, '업체' || id, 900000001 FROM generate_series(7201, 7207) id;
                        INSERT INTO common_mirror.business_registration SELECT '00000' || no, no / 10, 900000001 FROM unnest(ARRAY[72014, 72028, 72033, 72047, 72052, 72066, 72071]) no;
                        INSERT INTO common_mirror.business_status SELECT vendor_id, 900000001, registration_no, '계속사업자', '2026-12-01T00:00:00Z'
                            FROM common_mirror.business_registration WHERE vendor_id IN %1$s;
                        INSERT INTO common_mirror.source_vendor SELECT vendor_id, 900000001, vendor_id, vendor_name FROM common_mirror.vendor WHERE vendor_id IN %1$s;
                        INSERT INTO common_mirror.supply_relation (supply_relation_id, evidence_id, source_id, listing_id, listing_item_id, source_vendor_id, role_code, vendor_id)
                            SELECT id, id, 900000001, 900000001, id, v, 'SELLER', v
                            FROM (SELECT vendor_id AS v, CASE vendor_id WHEN 1014 THEN 7200 ELSE vendor_id END AS id FROM common_mirror.vendor WHERE vendor_id IN %1$s) x;
                        DELETE FROM venfit.eval_evidence; DELETE FROM venfit.eval_candidate;
                        UPDATE venfit.eval_run SET status = 'RANKING', result = NULL, completed_at = NULL, criteria = '[]', fallback_ack_by = 'P20101', fallback_ack_at = now();
                        """
                                .formatted(VENDORS))
                .update();
        bundle(101);
        run = start("VENDOR_RECOMMEND", EVAL);
    }

    /** 백엔드에 적용된 공통 자료의 배포 판본을 바꾼다. */
    private void bundle(long version) {
        jdbc.sql(
                        """
                        INSERT INTO venfit.app_config (config_key, tenant_id, value, updated_by)
                        SELECT 'mirror/applied/aurora', tenant_id, jsonb_build_object('bundle_version', ?::bigint), 'A00001'
                        FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?::uuid
                        ON CONFLICT (config_key) DO UPDATE SET tenant_id = excluded.tenant_id, value = excluded.value
                        """)
                .params(version, LINE)
                .update();
    }

    @AfterEach
    void clearMirror() {
        jdbc.sql(
                        """
                        DELETE FROM common_mirror.metadata_fact WHERE fact_id = 7208;
                        DELETE FROM common_mirror.certification WHERE certification_id IN (7208, 7209);
                        DELETE FROM common_mirror.site_capability WHERE site_capability_id = 7208;
                        DELETE FROM common_mirror.financial_record WHERE financial_record_id = 7208;
                        DELETE FROM common_mirror.product_spec WHERE product_spec_id = 900000001;
                        DELETE FROM common_mirror.graph_schema_version WHERE graph_schema_version_id = 900000001;
                        DELETE FROM common_mirror.supply_relation WHERE source_id = 900000001;
                        DELETE FROM common_mirror.source_vendor WHERE source_id = 900000001;
                        DELETE FROM common_mirror.site WHERE site_id IN (7208, 7209);
                        DELETE FROM common_mirror.business_status WHERE evidence_id = 900000001 OR business_status_id BETWEEN 9014 AND 9016;
                        DELETE FROM common_mirror.business_registration WHERE evidence_id = 900000001 AND vendor_id BETWEEN 7201 AND 7207 OR registration_no = '0000009016';
                        DELETE FROM common_mirror.vendor WHERE vendor_id BETWEEN 7201 AND 7207;
                        DELETE FROM common_mirror.evidence WHERE evidence_id BETWEEN 7200 AND 7208;
                        DELETE FROM common_mirror.listing_item WHERE listing_id = 900000001;
                        DELETE FROM common_mirror.listing WHERE listing_id = 900000001;
                        DELETE FROM common_mirror.product WHERE product_id IN (7201, 7208);
                        DELETE FROM venfit.vendor_meta; DELETE FROM venfit.local_evidence; DELETE FROM venfit.eval_evidence;
                        DELETE FROM venfit.app_config WHERE config_key = 'mirror/applied/aurora';
                        """)
                .update();
    }

    private ToolRun start(String task, String evalRunId) {
        UUID id =
                jdbc.sql(
                                """
                                INSERT INTO venfit.task_run (tenant_id, start_kind, event_id, task, status, purchase_request_line_id, actor, started_at, payload)
                                SELECT tenant_id, 'ERP_EVENT', gen_random_uuid()::text, ?, 'RUNNING', purchase_request_line_id, 'SYSTEM', now(), jsonb_build_object('evalRunId', ?::text)
                                FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?::uuid RETURNING task_run_id
                                """)
                        .params(task, evalRunId, LINE)
                        .query(UUID.class)
                        .single();
        return new ToolRun(id, task, "SYSTEM");
    }

    private static Map<String, Object> judgment(String key, String verdict, boolean required) {
        var j = new HashMap<String, Object>();
        j.put("criterionKey", key);
        j.put("round", "FIRST");
        j.put("isRequired", required);
        j.put("verdict", verdict);
        j.put("judgedBy", "LLM");
        j.put("reason", "판정 사유");
        j.put("evidenceIds", "UNKNOWN".equals(verdict) ? List.of() : List.of("900000001"));
        if ("UNKNOWN".equals(verdict)) {
            j.put("unknownReason", "NO_RESULT");
        }
        return j;
    }

    private static Map<String, Object> body(int rank) {
        var body = new HashMap<String, Object>();
        body.put("status", "RECOMMENDABLE");
        body.put("erpTradingStatus", "TRADABLE");
        body.put("bizStatus", "계속사업자");
        body.put("rank", rank);
        body.put("reason", "추천 사유");
        body.put("reasonEvidenceIds", List.of("900000001"));
        body.put("specMatch", "VERIFIED");
        body.put(
                "itemMatch",
                Map.of("matchedSpecCount", 2, "totalSpecCount", 3, "matches", List.of()));
        body.put("judgments", List.of(judgment("cert", "MET", true)));
        return body;
    }

    private static Map<String, Object> with(String field, Object value) {
        var body = body(1);
        body.put(field, value);
        return body;
    }

    private Reply save(ToolRun by, String evalRunId, long vendorId, Object body) {
        return call(
                put("/tools/v1/eval-runs/" + evalRunId + "/vendors/" + vendorId)
                        .header("X-Pr-Line-Id", toolLine)
                        .requestAttr(ToolRun.NAME, by)
                        .contentType("application/json")
                        .content(json.writeValueAsString(body)));
    }

    private Reply save(long vendorId, Object body) {
        return save(run, EVAL, vendorId, body);
    }

    private void rerunCriteria(String criteria) {
        jdbc.sql("UPDATE venfit.eval_run SET criteria = ?::jsonb WHERE eval_run_id = ?::uuid")
                .params(criteria, EVAL)
                .update();
        run = start("RECOMMEND_RERUN", EVAL);
    }

    private String certSnapshot() {
        return value(
                """
                SELECT jsonb_build_array(to_jsonb(j), to_jsonb(e))::text
                FROM venfit.eval_candidate c
                JOIN venfit.eval_judgment j USING (tenant_id, eval_candidate_id)
                JOIN venfit.eval_evidence e ON e.eval_candidate_id = c.eval_candidate_id AND e.evidence_ref = ANY (j.evidence_ids)
                WHERE c.vendor_id = 1014 AND j.criterion_key = 'cert' AND j.is_final
                """);
    }

    @Test
    void rerunReplacesAllRoundsOfOnlyTheSubmittedCondition() {
        saved(1014, body(1));
        String before = certSnapshot();
        rerunCriteria(
                """
                [{"criterionKey":"cert","isRequired":true},{"criterionKey":"size","isRequired":false}]
                """);
        bundle(102);
        var first = judgment("size", "MET", false);
        var rejudge = judgment("size", "MET", false);
        rejudge.put("round", "REJUDGE");
        assertThat(saved(1014, with("judgments", List.of(first, rejudge))))
                .startsWith("RECOMMENDABLE");
        assertThat(count("eval_judgment WHERE criterion_key = 'size'")).isEqualTo(2);
        assertThat(certSnapshot()).isEqualTo(before);

        var unproven = judgment("size", "UNMET", false);
        unproven.put("evidenceIds", List.of());
        assertThat(save(1014, with("judgments", List.of(unproven))).code())
                .isEqualTo("EVIDENCE_REQUIRED");
        assertThat(count("eval_judgment WHERE criterion_key = 'size'")).isEqualTo(2);

        saved(1014, with("judgments", List.of(judgment("size", "UNKNOWN", false))));
        assertThat(
                        value(
                                "SELECT concat_ws('/', round, verdict, is_final) FROM venfit.eval_judgment WHERE criterion_key = 'size'"))
                .isEqualTo("FIRST/UNKNOWN/t");
        assertThat(certSnapshot()).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"UNMET", "UNKNOWN"})
    void rerunUsesRetainedRequiredVerdictToValidateExcludedStatus(String verdict) {
        saved(1014, with("judgments", List.of(judgment("cert", verdict, true))));
        rerunCriteria(
                """
                [{"criterionKey":"cert","isRequired":true},{"criterionKey":"size","isRequired":true}]
                """);
        var body = with("judgments", List.of(judgment("size", "MET", true)));
        body.put("status", "EXCLUDED");
        assertThat(saved(1014, body)).startsWith("EXCLUDED/REQUIRED_" + verdict);
    }

    @Test
    void rerunWithNoNewJudgmentsKeepsTheRemainingCondition() {
        saved(1014, body(1));
        String before = certSnapshot();
        rerunCriteria(
                """
                [{"criterionKey":"cert","isRequired":true}]
                """);
        assertThat(saved(1014, with("judgments", List.of()))).startsWith("RECOMMENDABLE");
        assertThat(certSnapshot()).isEqualTo(before);

        assertThat(saved(7201, with("judgments", List.of())))
                .startsWith("EXCLUDED/REQUIRED_UNKNOWN");
        assertThat(saved(7201, body(1))).startsWith("RECOMMENDABLE");
    }

    @Test
    void rerunStillExcludesWhenANewRequiredConditionHasNoVerdict() {
        saved(1014, body(1));
        rerunCriteria(
                """
                [{"criterionKey":"cert","isRequired":true},{"criterionKey":"size","isRequired":true}]
                """);
        assertThat(saved(1014, with("judgments", List.of())))
                .startsWith("EXCLUDED/REQUIRED_UNKNOWN");
    }

    @Test
    void vendorRecommendStillReplacesJudgmentsOutsideTheSubmittedConditions() {
        saved(1014, body(1));
        saved(1014, with("judgments", List.of(judgment("size", "MET", true))));
        assertThat(value("SELECT criterion_key FROM venfit.eval_judgment")).isEqualTo("size");
        assertThat(saved(1014, with("judgments", List.of()))).startsWith("RECOMMENDABLE");
        assertThat(count("eval_judgment")).isZero();
    }

    @Test
    void rerunRestoresJudgmentsAndEvidenceWhenSavingFailsAfterReplacement() {
        saved(1014, body(6));
        for (int rank = 1; rank <= 5; rank++) {
            saved(7200 + rank, body(rank));
        }
        String before = certSnapshot();
        rerunCriteria(
                """
                [{"criterionKey":"cert","isRequired":true}]
                """);
        bundle(102);
        assertThat(save(1014, body(1)).code()).isEqualTo("VALIDATION_FAILED");
        assertThat(certSnapshot()).isEqualTo(before);
        assertThat(count("eval_evidence WHERE evidence_ref LIKE '%@102'")).isZero();
    }

    private Reply finish() {
        return finish("{\"status\":\"DONE\"}");
    }

    private Reply finish(String body) {
        return call(
                post("/tools/v1/runs/" + run.taskRunId() + "/finish")
                        .header("X-Pr-Line-Id", LINE)
                        .requestAttr(ToolRun.NAME, run)
                        .contentType("application/json")
                        .content(body));
    }

    /** "상태/제외 사유/등록번호" */
    private String saved(long vendorId, Object body) {
        var reply = save(vendorId, body);
        assertThat(reply.status()).as(reply.body().toString()).isEqualTo(200);
        return value(
                "SELECT concat_ws('/', status, COALESCE(exclusion_reason, '-'), COALESCE(business_reg_no, '-')) FROM venfit.eval_candidate WHERE vendor_id = "
                        + vendorId);
    }

    private void assertAcked(boolean acked) {
        assertThat(count("eval_run WHERE fallback_ack_at IS NOT NULL")).isEqualTo(acked ? 1 : 0);
    }

    private Reply choose(String candidateId) {
        return write(
                "/api/v1/purchase-request-lines/" + LINE + "/rfq-target-choices",
                null,
                Map.of("vendorId", 1014, "action", "SELECTED", "evalCandidateId", candidateId));
    }

    @Test
    void savedResultIsShownAndSelectableAfterTheRunFinishes() {
        jdbc.sql(
                        "UPDATE venfit.eval_run SET criteria = '[{\"key\": \"cert\", \"source\": \"BASE\", \"importance\": \"REQUIRED\"}]'")
                .update();
        String candidate = save(1014, body(1)).data().path("evalCandidateId").asString();
        assertAcked(false);
        // 업체 하나를 저장해도 평가는 끝나지 않는다
        assertThat(
                        value(
                                "SELECT concat_ws('/', status, shown_rounds, result) FROM venfit.eval_run"))
                .isEqualTo("RANKING/1");
        assertThat(choose(candidate).code()).isEqualTo("VENDOR_NOT_ELIGIBLE");

        jdbc.sql(
                        """
                        INSERT INTO venfit.llm_usage (tenant_id, task_run_id, judgment_name, agent, model_id, model_tier,
                            model_policy_version, region, is_fallback_model, prompt_version, input_hash, status, estimated_cost_usd)
                        SELECT tenant_id, task_run_id, 'vendor_rank', 'test', 'test', 'MID', 1, 'test', true, 'test', 'test', 'PASS', 0 FROM venfit.task_run
                        """)
                .update();
        assertThat(finish().status()).isEqualTo(200);
        assertThat(choose(candidate).code()).isEqualTo("FALLBACK_ACK_REQUIRED");
        jdbc.sql("UPDATE venfit.eval_run SET fallback_ack_by = 'P20101', fallback_ack_at = now()")
                .update();
        assertThat(choose(candidate).status()).isEqualTo(200);

        var shown =
                read("/api/v1/purchase-request-lines/" + LINE + "/recommendation")
                        .data()
                        .path("runs")
                        .path(0);
        assertThat(shown.path("result").asString()).isEqualTo("RECOMMENDED");
        var vendor = shown.path("vendors").path(0);
        assertThat(vendor.path("evalCandidateId").asString()).isEqualTo(candidate);
        assertThat(vendor.path("rank").asInt()).isEqualTo(1);
        assertThat(vendor.path("matchedSpecCount").asInt()).isEqualTo(2);
        assertThat(vendor.path("isExistingSupplier").asBoolean()).isTrue();
        assertThat(vendor.path("judgments").path(0).path("verdict").asString()).isEqualTo("MET");

        assertThat(finish().status()).isEqualTo(200);
        assertThat(stage()).isEqualTo("RECOMMEND");
        var records =
                read("/api/v1/purchase-requests/" + prId() + "/audit-trail?kind=RECOMMEND_DONE")
                        .data();
        assertThat(records.size()).isEqualTo(1);
        var detail = records.path(0).path("detail");
        assertThat(detail.path("eval_run_id").asString())
                .isEqualTo(value("SELECT eval_run_id FROM venfit.eval_run"));
        assertThat(detail.path("vendor_ids").toString()).isEqualTo("[1014]");
        assertThat(detail.path("round").asString()).isEqualTo("FIRST");
    }

    @Test
    void failedEvaluationHasNoStage() {
        assertThat(finish("{\"status\":\"FAILED\",\"reason\":\"TOOL_ERROR\"}").status())
                .isEqualTo(200);
        assertThat(stage()).isEqualTo("null");
    }

    private String prId() {
        return value("SELECT purchase_request_id FROM venfit.purchase_request");
    }

    private String stage() {
        return read("/api/v1/purchase-requests/" + prId())
                .data()
                .path("lines")
                .path(0)
                .path("stage")
                .toString()
                .replace("\"", "");
    }

    @Test
    void savingAgainReplacesTheResultWithoutAddingACandidate() {
        String first = save(1014, body(1)).data().path("evalCandidateId").asString();
        var again = body(2);
        again.put("judgments", List.of(judgment("size", "MET", false)));
        assertThat(save(1014, again).data().path("evalCandidateId").asString()).isEqualTo(first);
        assertThat(count("eval_candidate")).isEqualTo(1);
        assertThat(value("SELECT rank FROM venfit.eval_candidate")).isEqualTo("2");
        assertThat(value("SELECT string_agg(criterion_key, ',') FROM venfit.eval_judgment"))
                .isEqualTo("size");
    }

    @Test
    void aBackslashFollowedByU0000IsOrdinaryText() {
        assertThat(save(1014, with("reason", "a\\u0000b")).status()).isEqualTo(200);
        assertThat(value("SELECT reason FROM venfit.eval_candidate")).isEqualTo("a\\u0000b");
    }

    @Test
    void failedSaveKeepsThePreviousResultAndReview() {
        save(1014, body(1));
        jdbc.sql("UPDATE venfit.eval_run SET fallback_ack_by = 'P20101', fallback_ack_at = now()")
                .update();
        var unproven = judgment("cert", "MET", true);
        unproven.put("evidenceIds", List.of());
        assertThat(save(1014, with("judgments", List.of(unproven))).code())
                .isEqualTo("EVIDENCE_REQUIRED");
        assertThat(save(1014, with("reasonEvidenceIds", List.of())).code())
                .isEqualTo("EVIDENCE_REQUIRED");
        var nulReason = save(1014, with("reason", "a\u0000b"));
        assertThat(nulReason.code()).isEqualTo("VALIDATION_FAILED");
        assertThat(nulReason.body().at("/error/details").toString())
                .isEqualTo("[{\"field\":\"reason\"}]");
        unproven.put("evidenceIds", List.of("a\u0000b"));
        var nulEvidence = save(1014, with("judgments", List.of(unproven)));
        assertThat(nulEvidence.code()).isEqualTo("VALIDATION_FAILED");
        assertThat(nulEvidence.body().at("/error/details").toString())
                .isEqualTo("[{\"field\":\"evidenceIds\"}]");
        assertThat(save(1014, with("rank", null)).code()).isEqualTo("VALIDATION_FAILED");

        // 후보와 근거를 바꾼 뒤 판정을 넣다가 실패해도 모두 되돌린다
        String evidence =
                "SELECT string_agg(e::text, ';' ORDER BY evidence_ref) FROM venfit.eval_evidence e";
        String evidenceBefore = value(evidence);
        String refsBefore = savedRefs();
        assertThat(refsBefore).isEqualTo("BASE:900000001@101/BASE:900000001@101");
        bundle(102);
        jdbc.sql(
                        "ALTER TABLE venfit.eval_judgment ADD CONSTRAINT test_t13 CHECK (criterion_key <> 'broken')")
                .update();
        try {
            var broken = body(3);
            broken.put("reasonEvidenceIds", List.of("7200", "900000001"));
            broken.put("judgments", List.of(judgment("broken", "MET", true)));
            try {
                assertThat(save(1014, broken).status()).isGreaterThanOrEqualTo(400);
            } catch (IllegalStateException e) {
                assertThat(e).hasStackTraceContaining("test_t13");
            }
        } finally {
            jdbc.sql("ALTER TABLE venfit.eval_judgment DROP CONSTRAINT test_t13").update();
        }
        assertThat(value(evidence)).isEqualTo(evidenceBefore);
        assertThat(savedRefs()).isEqualTo(refsBefore);
        assertAcked(true);
        assertThat(value("SELECT rank FROM venfit.eval_candidate")).isEqualTo("1");
        assertThat(value("SELECT string_agg(criterion_key, ',') FROM venfit.eval_judgment"))
                .isEqualTo("cert");
    }

    @Test
    void registrationNumberIsNeverGuessed() {
        assertThat(saved(1014, body(1))).isEqualTo("RECOMMENDABLE/-/0000001014");
        jdbc.sql(
                        """
                        INSERT INTO common_mirror.business_registration VALUES ('0000009016', 1014, 900000001);
                        INSERT INTO common_mirror.business_status VALUES (9014, 900000001, '0000009016', '폐업자', now());
                        """)
                .update();
        assertThat(saved(1014, body(1))).isEqualTo("EXCLUDED/STATUS_UNKNOWN/-");
        assertThat(saved(1014, with("businessRegNo", "000-00-01014")))
                .isEqualTo("RECOMMENDABLE/-/0000001014");
        assertThat(saved(1014, with("businessRegNo", "0000009016")))
                .isEqualTo("EXCLUDED/CLOSED/0000009016");
        assertThat(save(1014, with("businessRegNo", "0000072014")).code())
                .isEqualTo("VALIDATION_FAILED");
        assertThat(save(9999999, body(1)).status()).isEqualTo(404);
    }

    /**
     * 1014에 두 번째 번호를 더한다. 근거 7205는 두 번째 번호, 7206은 첫 번호의 이전 상태, 7207은 첫 번호의 최신 상태(시각이 같으면 뒤의 행)에만
     * 쓰인다.
     */
    private void addSecondNumber() {
        jdbc.sql(
                        """
                        INSERT INTO common_mirror.business_registration VALUES ('0000009016', 1014, 7204);
                        INSERT INTO common_mirror.business_status VALUES (9014, 7205, '0000009016', '계속사업자', '2026-12-03T00:00:00Z'),
                            (9015, 7206, '0000001014', '휴업자', '2026-12-02T00:00:00Z'), (9016, 7207, '0000001014', '계속사업자', '2026-12-02T00:00:00Z');
                        """)
                .update();
    }

    @Test
    void onlyTheLatestStatusOfTheEvaluatedNumberIsEvidence() {
        addSecondNumber();
        Map.of(
                        "business_status/7207", 200, // 고른 번호의 최신 상태
                        "business_status/7206", 422, // 같은 번호의 이전 상태
                        "business_status/7205", 422, // 다른 번호의 최신 상태
                        "business_no/7204", 422) // 다른 번호
                .forEach((item, expected) -> {
                    String key = item.split("/")[0];
                    String id = item.split("/")[1];
                    var body = with("businessRegNo", "0000001014");
                    var judgment = judgment(key, "MET", true);
                    judgment.put("evidenceIds", List.of(id));
                    body.put("judgments", List.of(judgment));
                    assertThat(save(1014, body).status()).as(item).isEqualTo(expected);
                    body = with("businessRegNo", "0000001014");
                    body.put("reasonEvidenceIds", List.of(id));
                    assertThat(save(1014, body).status()).as(item + " 추천 이유").isEqualTo(expected);
                });
        var other = with("businessRegNo", "0000009016");
        other.put("reasonEvidenceIds", List.of("7204", "7205"));
        assertThat(saved(1014, other)).isEqualTo("RECOMMENDABLE/-/0000009016");
    }

    @Test
    void undecidedNumberIsSavedAsUnknownWithTheStatusOfEachNumber() {
        addSecondNumber();
        for (String id : List.of("7204", "7205", "7207")) {
            assertThat(saved(1014, with("reasonEvidenceIds", List.of(id))))
                    .isEqualTo("EXCLUDED/STATUS_UNKNOWN/-");
        }
        assertThat(save(1014, with("reasonEvidenceIds", List.of("7206"))).code())
                .isEqualTo("EVIDENCE_REQUIRED");
    }

    /** 어느 번호의 것인지 모르므로 미확인 판정에만 쓴다. */
    @ParameterizedTest
    @CsvSource({
        "business_no, 7204, MET",
        "business_no, 7204, UNMET",
        "business_status, 7207, MET",
        "business_status, 7207, UNMET"
    })
    void undecidedNumberIsEvidenceOnlyForUnknown(String key, String id, String verdict) {
        addSecondNumber();
        assertThat(saveJudgment(key, "UNKNOWN", id).status()).isEqualTo(200);
        assertThat(saveJudgment(key, verdict, id).code()).isEqualTo("EVIDENCE_REQUIRED");
    }

    @Test
    void savedStatusAndEvidenceAreFromTheSameMoment() throws Exception {
        CompletableFuture<Reply> late =
                tx.execute(status -> {
                    // 인증은 근거를 읽을 때만 쓰므로, 상태를 따로 먼저 읽으면 갱신 전 값이 남는다
                    jdbc.sql("LOCK TABLE common_mirror.certification IN ACCESS EXCLUSIVE MODE")
                            .update();
                    var saving = saveUntilBlocked(body(1));
                    jdbc.sql(
                                    "UPDATE common_mirror.business_status SET status_name = '폐업자', checked_at = now() WHERE registration_no = '0000001014'")
                            .update();
                    bundle(102);
                    return saving;
                });
        assertThat(late.get(10, TimeUnit.SECONDS).status()).isEqualTo(200);
        assertThat(
                        value(
                                """
                                SELECT concat_ws('/', c.biz_status, i ->> 'value', (i ->> 'checkedAt')::timestamptz = c.biz_status_as_of, e.source_versions ->> 'bundleVersion', c.exclusion_reason)
                                FROM venfit.eval_candidate c JOIN venfit.eval_evidence e USING (eval_candidate_id) CROSS JOIN LATERAL jsonb_array_elements(e.snapshot -> 'items') i
                                WHERE i ->> 'code' = 'business_status'
                                """))
                .isEqualTo("폐업자/폐업자/t/102/CLOSED");
    }

    @ParameterizedTest
    @CsvSource({"계속사업자, RECOMMENDABLE/-", "휴업자, EXCLUDED/SUSPENDED", "폐업자, EXCLUDED/CLOSED"})
    void backendJudgesTheBusinessStatusFromTheLatestMirrorValue(String status, String expected) {
        jdbc.sql(
                        "INSERT INTO common_mirror.business_status VALUES (9014, 900000001, '0000001014', ?, '2026-12-02T00:00:00Z')")
                .param(status)
                .update();
        assertThat(saved(1014, body(1))).isEqualTo(expected + "/0000001014");
        assertThat(value("SELECT biz_status FROM venfit.eval_candidate")).isEqualTo(status);
    }

    @Test
    void missingStatusWrongNumberAndUnhandledItemAreSeparated() {
        jdbc.sql("DELETE FROM common_mirror.business_status WHERE evidence_id = 900000001")
                .update();
        assertThat(Evaluations.validRegNo("0000001014")).isTrue();
        assertThat(Evaluations.validRegNo("0000007202")).isFalse();
        jdbc.sql(
                        "UPDATE common_mirror.business_registration SET registration_no = '0000007202' WHERE vendor_id = 7202")
                .update();
        assertThat(saved(1014, body(1))).isEqualTo("EXCLUDED/STATUS_UNKNOWN/0000001014");
        assertThat(saved(7202, body(1))).isEqualTo("EXCLUDED/BIZ_NO_INVALID/0000007202");
        assertThat(saved(1014, with("specMatch", "NOT_MATCHED")))
                .isEqualTo("EXCLUDED/ITEM_NOT_HANDLED/0000001014");
        jdbc.sql("DELETE FROM common_mirror.supply_relation WHERE vendor_id = 7202").update();
        assertThat(saved(7202, body(1))).isEqualTo("EXCLUDED/ITEM_NOT_HANDLED/0000007202");
    }

    @ParameterizedTest
    @ValueSource(strings = {"계속사업자", "휴업자", "폐업자"})
    void wrongNumberIsExcludedWhateverItsStatus(String status) {
        jdbc.sql(
                        """
                        DELETE FROM common_mirror.business_status WHERE registration_no = '0000072028';
                        UPDATE common_mirror.business_registration SET registration_no = '0000007202' WHERE vendor_id = 7202;
                        INSERT INTO common_mirror.business_status VALUES (7202, 900000001, '0000007202', '%s', now());
                        """
                                .formatted(status))
                .update();
        assertThat(saved(7202, body(1))).isEqualTo("EXCLUDED/BIZ_NO_INVALID/0000007202");
        assertThat(value("SELECT biz_status FROM venfit.eval_candidate")).isEqualTo(status);
        assertThat(saved(7203, body(1))).isEqualTo("RECOMMENDABLE/-/0000072033");
    }

    @ParameterizedTest
    @CsvSource({
        "TRADABLE, RECOMMENDABLE/-, true",
        "UNREGISTERED, RECOMMENDABLE/-, false",
        "RESTRICTED, EXCLUDED/ERP_RESTRICTED, true",
        "LOOKUP_FAILED, EXCLUDED/ERP_LOOKUP_FAILED, true"
    })
    void onlyErpRestrictionAndFailureExclude(String trading, String expected, boolean existing) {
        assertThat(saved(1014, with("erpTradingStatus", trading)))
                .isEqualTo(expected + "/0000001014");
        assertThat(count("eval_candidate WHERE is_existing_supplier")).isEqualTo(existing ? 1 : 0);
    }

    @Test
    void unmetOrUnknownRequiredConditionIsNotRecommended() {
        assertThat(saved(1014, with("judgments", List.of(judgment("cert", "UNMET", true)))))
                .startsWith("EXCLUDED/REQUIRED_UNMET");
        assertThat(saved(1014, with("judgments", List.of(judgment("cert", "UNKNOWN", true)))))
                .startsWith("EXCLUDED/REQUIRED_UNKNOWN");
        assertThat(count("eval_candidate WHERE rank IS NULL AND shown_round IS NULL")).isEqualTo(1);
        assertThat(saved(1014, with("judgments", List.of(judgment("cert", "UNKNOWN", false)))))
                .startsWith("RECOMMENDABLE");
        // 에이전트가 필수가 아니라고 하거나 판정을 빠뜨려도 평가 조건을 따른다
        jdbc.sql(
                        "UPDATE venfit.eval_run SET criteria = '[{\"key\": \"cert\", \"importance\": \"REQUIRED\"}]'")
                .update();
        assertThat(saved(1014, with("judgments", List.of(judgment("cert", "UNMET", false)))))
                .startsWith("EXCLUDED/REQUIRED_UNMET");
        assertThat(saved(1014, with("judgments", List.of())))
                .startsWith("EXCLUDED/REQUIRED_UNKNOWN");
        var excluded = save(1014, with("status", "EXCLUDED"));
        assertThat(excluded.code()).isEqualTo("VALIDATION_FAILED");
        assertThat(excluded.body().at("/error/details").toString())
                .isEqualTo("[{\"field\":\"status\"}]");
    }

    /** 품목 7200과 7201은 서로 다른 모델이다. 두 번째 필수 판정의 모델과 필수 여부만 바꾼다. */
    @ParameterizedTest
    @CsvSource(
            nullValues = "-",
            value = {
                "7201, 7208, true, EXCLUDED/REQUIRED_UNKNOWN",
                "7200, 7200, true, RECOMMENDABLE/-",
                "-, 900000001, true, RECOMMENDABLE/-",
                "7201, 7208, false, RECOMMENDABLE/-"
            })
    void requiredConditionsMustBeMetByOneModel(
            String item, String evidenceId, boolean required, String expected) {
        jdbc.sql(
                        """
                        INSERT INTO common_mirror.evidence (evidence_id, source_id, captured_at, locator, listing_item_id) VALUES (7208, 900000001, now(), 'test', 7201);
                        INSERT INTO common_mirror.metadata_fact (fact_id, vendor_id, listing_item_id, meta_code, meta_version, subject_type, value, checked_at, evidence_id)
                            VALUES (7208, 1014, 7201, 'x', 1, 'item', '1', now(), 7208);
                        """)
                .update();
        var size = judgment("size", "MET", true);
        size.put("evidenceIds", List.of("7200"));
        size.put("appliesTo", Map.of("productModelRef", "listing_item:7200"));
        var material = judgment("material", "MET", required);
        material.put("evidenceIds", List.of(evidenceId));
        material.put(
                "appliesTo",
                item == null ? null : Map.of("productModelRef", "listing_item:" + item));
        assertThat(saved(1014, with("judgments", List.of(size, material)))).startsWith(expected);
    }

    @Test
    void languageModelCannotOverturnTheCodeJudgment() {
        var code = judgment("size", "UNMET", true);
        code.put("round", "CODE");
        code.put("judgedBy", "CODE");
        assertThat(saved(1014, with("judgments", List.of(code, judgment("size", "MET", true)))))
                .startsWith("EXCLUDED/REQUIRED_UNMET");
        assertThat(value("SELECT string_agg(round, ',') FROM venfit.eval_judgment WHERE is_final"))
                .isEqualTo("CODE");
        assertThat(
                        save(
                                        1014,
                                        with(
                                                "judgments",
                                                List.of(
                                                        judgment("size", "MET", true),
                                                        judgment("size", "MET", true))))
                                .code())
                .isEqualTo("VALIDATION_FAILED");
    }

    @Test
    void evidenceMustBelongToTheVendorAndTheCustomer() {
        assertThat(save(1014, with("reasonEvidenceIds", List.of("7200"))).status()).isEqualTo(200);
        for (String other : List.of("7201", "999999999", "근거", UUID.randomUUID().toString())) {
            assertThat(save(1014, with("reasonEvidenceIds", List.of(other))).code())
                    .isEqualTo("EVIDENCE_REQUIRED");
        }
        String tenant = value("SELECT tenant_id FROM venfit.eval_run");
        assertThat(local(tenant, 1014, "2999-01-01")).isEqualTo(200);
        assertThat(local(tenant, 1014, "2020-01-01")).isEqualTo(422);
        assertThat(local(tenant, 7201, "2999-01-01")).isEqualTo(422);
        assertThat(local(UUID.randomUUID().toString(), 1014, "2999-01-01")).isEqualTo(422);
    }

    @Test
    void sharedListingItemDoesNotShareTheOtherVendorsSupplyEvidence() {
        jdbc.sql(
                        """
                        INSERT INTO common_mirror.supply_relation (supply_relation_id, evidence_id, source_id, listing_id, listing_item_id, source_vendor_id, role_code, vendor_id)
                            VALUES (7208, 7201, 900000001, 900000001, 7201, 1014, 'SELLER', 1014);
                        INSERT INTO common_mirror.evidence (evidence_id, source_id, captured_at, locator, listing_item_id) VALUES (7208, 900000001, now(), 'test', 7201);
                        UPDATE common_mirror.supply_relation SET evidence_id = 7208 WHERE supply_relation_id = 7201;
                        """)
                .update();
        assertThat(save(1014, with("reasonEvidenceIds", List.of("7208"))).code())
                .isEqualTo("EVIDENCE_REQUIRED");
        assertThat(save(7201, with("reasonEvidenceIds", List.of("7208"))).status()).isEqualTo(200);
        jdbc.sql(
                        """
                        INSERT INTO common_mirror.graph_schema_version VALUES (900000001, 'T-13');
                        INSERT INTO common_mirror.product_spec VALUES (900000001, 7201, 900000001, '규격', '값', '범주', '{}', 7208);
                        """)
                .update();
        assertThat(save(1014, with("reasonEvidenceIds", List.of("7208"))).status()).isEqualTo(200);
    }

    /** 정의 판본을 아는 고객사 공통 관측 */
    private int local(String tenant, long vendorId, String validUntil) {
        return local(tenant, vendorId, validUntil, "1, 'CUSTOMER', NULL, NULL");
    }

    /** terms는 "정의 판본, 수집 출처, 재사용할 구매요청, 철회 시각"이다. */
    private int local(String tenant, long vendorId, String validUntil, String terms) {
        String id =
                jdbc.sql(
                                """
                                WITH e AS (INSERT INTO venfit.local_evidence (tenant_id, source_url, snippet, checked_at)
                                           VALUES (?::uuid, 'https://example.invalid', '발췌', now()) RETURNING tenant_id, evidence_id)
                                INSERT INTO venfit.vendor_meta (tenant_id, vendor_id, meta_code, value, site_ref, valid_until, evidence_id,
                                    meta_version, collection_origin, reuse_pr_id, revoked_at)
                                SELECT tenant_id, ?, 'cert', '{}', '7208', ?::date, evidence_id, %s FROM e RETURNING evidence_id::text
                                """
                                        .formatted(terms))
                        .params(tenant, vendorId, validUntil)
                        .query(String.class)
                        .single();
        var reply = save(1014, with("reasonEvidenceIds", List.of(id)));
        if (reply.status() != 200) {
            assertThat(reply.code()).isEqualTo("EVIDENCE_REQUIRED");
        }
        return reply.status();
    }

    @Test
    void onlyObservationsReusableForThisRequestAreEvidence() {
        String tenant = value("SELECT tenant_id FROM venfit.eval_run");
        String here =
                "(SELECT purchase_request_id FROM venfit.purchase_request_line WHERE purchase_request_line_id = '"
                        + LINE
                        + "')";
        String elsewhere = UUID.randomUUID().toString();
        jdbc.sql(
                        """
                        INSERT INTO venfit.purchase_request (purchase_request_id, tenant_id, conversation_id, requester_emp_no, buyer_emp_no, status, request_key)
                        SELECT ?::uuid, tenant_id, conversation_id, requester_emp_no, buyer_emp_no, status, 'T-13-other'
                        FROM venfit.purchase_request WHERE purchase_request_id = %s
                        """
                                .formatted(here))
                .param(elsewhere)
                .update();

        assertThat(local(tenant, 1014, null, "1, 'CUSTOMER', NULL, NULL")).isEqualTo(200);
        assertThat(local(tenant, 1014, null, "1, 'REQUEST', " + here + ", NULL")).isEqualTo(200);
        String before =
                value(
                        "SELECT array_to_string(reason_evidence_ids, ',') FROM venfit.eval_candidate");
        assertThat(local(tenant, 1014, null, "1, 'CUSTOMER', NULL, now()")).isEqualTo(422);
        assertThat(local(tenant, 1014, null, "NULL, 'CUSTOMER', NULL, NULL")).isEqualTo(422);
        assertThat(local(tenant, 1014, null, "1, NULL, NULL, NULL")).isEqualTo(422);
        assertThat(local(tenant, 1014, null, "1, 'REQUEST', '" + elsewhere + "', NULL"))
                .isEqualTo(422);
        assertThat(
                        value(
                                "SELECT array_to_string(reason_evidence_ids, ',') FROM venfit.eval_candidate"))
                .isEqualTo(before);
    }

    @ParameterizedTest
    @CsvSource(
            nullValues = "-",
            value = {
                "1014, -, -, 200",
                "1014, 2999-01-01, 2999-01-01, 200",
                "7201, -, -, 422",
                "1014, 2020-01-01, -, 422",
                "1014, -, 2020-01-01, 422"
            })
    void newVendorFactIsEvidenceOnlyForItsVendorWhileReusable(
            long owner, String validUntil, String reuseUntil, int expected) {
        jdbc.sql(
                        """
                        INSERT INTO common_mirror.evidence (evidence_id, source_id, captured_at, locator, listing_item_id) VALUES (7208, 900000001, now(), 'test', 7201);
                        INSERT INTO common_mirror.metadata_fact (fact_id, vendor_id, listing_item_id, meta_code, meta_version, subject_type, value, checked_at, evidence_id)
                            VALUES (7208, 1014, 7201, 'official_homepage', 1, 'VENDOR', '"https://example.invalid"', now(), 7208);
                        """)
                .update();
        jdbc.sql(
                        "UPDATE common_mirror.metadata_fact SET vendor_id = ?, valid_until = ?::date, reuse_until = ?::timestamptz WHERE fact_id = 7208")
                .params(owner, validUntil, reuseUntil)
                .update();
        var reply = save(1014, with("reasonEvidenceIds", List.of("7208")));
        assertThat(reply.status()).isEqualTo(expected);
        if (expected == 422) {
            assertThat(reply.code()).isEqualTo("EVIDENCE_REQUIRED");
            assertThat(count("eval_candidate")).isZero();
        }
    }

    /** 숫자는 오늘(한국 시간)부터의 날수다. 시작일과 종료일 당일은 유효하다. */
    @ParameterizedTest
    @CsvSource(
            nullValues = "-",
            value = {"-, -, 200", "0, 0, 200", "1, -, 422", "-, -1, 422"})
    void certificationAndFactAreEvidenceOnlyWhileValid(Integer from, Integer until, int expected) {
        jdbc.sql(
                        """
                        INSERT INTO common_mirror.evidence (evidence_id, source_id, captured_at, locator, listing_item_id)
                            VALUES (7208, 900000001, now(), 'test', 7201)
                        """)
                .update();
        String today = "(now() AT TIME ZONE 'Asia/Seoul')::date";
        for (String insert :
                List.of(
                        "certification (certification_id, vendor_id, certification_type, certification_name, evidence_id, valid_from, valid_until) VALUES (7208, 1014, 'ISO', 'ISO 9001', 7208, ",
                        "metadata_fact (fact_id, vendor_id, meta_code, meta_version, subject_type, value, checked_at, evidence_id, valid_from, valid_until) VALUES (7208, 1014, 'official_homepage', 1, 'VENDOR', '1', now(), 7208, ")) {
            jdbc.sql(
                            "DELETE FROM common_mirror.certification WHERE certification_id = 7208; INSERT INTO common_mirror."
                                    + insert
                                    + "%1$s + %2$s::int, %1$s + %3$s::int)"
                                            .formatted(today, from, until))
                    .update();
            var reply = saveJudgment("UNKNOWN", "7208");
            // 범위를 모르는 인증은 만료돼도 미확인 판정에는 받는다
            boolean expiredCertificate =
                    insert.startsWith("certification") && Integer.valueOf(-1).equals(until);
            int status = expiredCertificate ? 200 : expected;
            assertThat(reply.status()).as(insert).isEqualTo(status);
            if (status == 422) {
                assertThat(reply.code()).isEqualTo("EVIDENCE_REQUIRED");
            }
        }
    }

    /** 사업장 7208의 경영시스템 인증. 이어지는 saveJudgment도 같은 사업장에 적용한다. */
    private void insertCertificate(String validUntil) {
        appliesTo = Map.of("siteRef", "7208");
        jdbc.sql(
                        """
                        INSERT INTO common_mirror.evidence (evidence_id, source_id, captured_at, locator, listing_item_id) VALUES (7208, 900000001, now(), 'test', 7201);
                        INSERT INTO common_mirror.site (site_id, vendor_id, evidence_id) VALUES (7208, 1014, 900000001);
                        INSERT INTO common_mirror.certification (certification_id, vendor_id, site_id, certification_type, certification_name, evidence_id, valid_until)
                            VALUES (7208, 1014, 7208, 'ISO', 'ISO 9001', 7208, %s);
                        """
                                .formatted(validUntil == null ? "NULL" : "'" + validUntil + "'"))
                .update();
    }

    private Reply saveJudgment(String verdict, String evidenceId) {
        return saveJudgment("cert", verdict, evidenceId);
    }

    private Reply saveJudgment(String key, String verdict, String evidenceId) {
        var judgment = judgment(key, verdict, false);
        judgment.put("evidenceIds", List.of(evidenceId));
        judgment.put("appliesTo", appliesTo);
        return save(1014, with("judgments", List.of(judgment)));
    }

    @Test
    void expiredCertificateIsEvidenceOnlyForUnmet() {
        insertCertificate("2020-01-01");
        for (String verdict : List.of("MET", "UNKNOWN")) {
            assertThat(saveJudgment(verdict, "7208").code())
                    .as(verdict)
                    .isEqualTo("EVIDENCE_REQUIRED");
        }
        assertThat(save(1014, with("reasonEvidenceIds", List.of("7208"))).code())
                .isEqualTo("EVIDENCE_REQUIRED");
        assertThat(count("eval_evidence")).isZero();

        assertThat(saveJudgment("UNMET", "7208").status()).isEqualTo(200);
        assertThat(
                        value(
                                "SELECT snapshot #>> '{items,0,validUntil}' FROM venfit.eval_evidence WHERE evidence_ref = 'BASE:7208@101'"))
                .isEqualTo("2020-01-01");
    }

    /** 기한이 남았거나 종료일을 모르는 인증은 지금 효력을 알 수 없다. */
    @ParameterizedTest
    @CsvSource(
            nullValues = "-",
            value = {
                "2999-01-01, cert",
                "2999-01-01, management_certification",
                "-, cert",
                "-, management_certification"
            })
    void certificateNotKnownToBeExpiredIsEvidenceOnlyForUnknown(String validUntil, String key) {
        insertCertificate(validUntil);
        for (String verdict : List.of("MET", "UNMET")) {
            assertThat(saveJudgment(key, verdict, "7208").code())
                    .as(verdict)
                    .isEqualTo("EVIDENCE_REQUIRED");
        }
        assertThat(save(1014, with("reasonEvidenceIds", List.of("7208"))).code())
                .isEqualTo("EVIDENCE_REQUIRED");
        assertThat(count("eval_evidence")).isZero();
        assertThat(saveJudgment(key, "UNKNOWN", "7208").status()).isEqualTo(200);
    }

    @ParameterizedTest
    @CsvSource(
            nullValues = "-",
            value = {
                "management_certification, 2999-01-01",
                "management_certification, -",
                "product_certification, 2999-01-01",
                "product_certification, -"
            })
    void customersCertificateObservationIsEvidenceOnlyForUnknown(String code, String validUntil) {
        appliesTo = Map.of("siteRef", "7208");
        assertThat(local(value("SELECT tenant_id FROM venfit.eval_run"), 1014, validUntil))
                .isEqualTo(200);
        jdbc.sql("UPDATE venfit.vendor_meta SET meta_code = ?").param(code).update();
        String id = value("SELECT evidence_id FROM venfit.vendor_meta");
        for (String key : List.of(code, "cert")) {
            for (String verdict : List.of("MET", "UNMET")) {
                assertThat(saveJudgment(key, verdict, id).code())
                        .as(key + verdict)
                        .isEqualTo("EVIDENCE_REQUIRED");
            }
            assertThat(saveJudgment(key, "UNKNOWN", id).status()).isEqualTo(200);
        }
        assertThat(save(1014, with("reasonEvidenceIds", List.of(id))).code())
                .isEqualTo("EVIDENCE_REQUIRED");
    }

    /** 한 근거에 경영시스템 인증과 홈페이지가 함께 있다. 조건 키가 항목 코드이면 그 항목만 본다. */
    @ParameterizedTest
    @CsvSource({
        "2020-01-01, cert, 422, 422",
        "2020-01-01, management_certification, 422, 200",
        "2020-01-01, official_homepage, 200, 200",
        "2020-01-01, product_certification, 422, 422",
        "2999-01-01, cert, 422, 422",
        "2999-01-01, management_certification, 422, 422",
        "2999-01-01, official_homepage, 200, 200"
    })
    void mixedEvidenceIsJudgedByTheItemOfTheCriterion(
            String validUntil, String key, int met, int unmet) {
        insertCertificate(validUntil);
        jdbc.sql(
                        """
                        INSERT INTO common_mirror.metadata_fact (fact_id, vendor_id, site_id, meta_code, meta_version, subject_type, value, checked_at, evidence_id)
                            VALUES (7208, 1014, 7208, 'official_homepage', 1, 'VENDOR', '1', now(), 7208)
                        """)
                .update();
        assertThat(saveJudgment(key, "MET", "7208").status()).isEqualTo(met);
        assertThat(saveJudgment(key, "UNMET", "7208").status()).isEqualTo(unmet);
        assertThat(save(1014, with("reasonEvidenceIds", List.of("7208"))).status()).isEqualTo(200);
    }

    private void criteria(String criteria) {
        jdbc.sql("UPDATE venfit.eval_run SET criteria = ?::jsonb").param(criteria).update();
    }

    /** "충족/미충족/미확인"의 응답 상태. 거절은 모두 근거 오류다. */
    private String verdicts(String key, String evidenceId) {
        return Stream.of("MET", "UNMET", "UNKNOWN")
                .map(verdict -> {
                    var reply = saveJudgment(key, verdict, evidenceId);
                    if (reply.status() != 200) {
                        assertThat(reply.code()).isEqualTo("EVIDENCE_REQUIRED");
                    }
                    return "" + reply.status();
                })
                .collect(Collectors.joining("/"));
    }

    @Test
    void evidenceOfAnotherItemThanTheCriterionIsRefused() {
        criteria(
                """
                [{"criterionKey": "iso9001", "metaCode": "management_certification"}, {"key": "iatf", "meta_code": "management_certification"},
                 {"criterionKey": "sales", "metaCode": "revenue"}, {"criterionKey": "size"}]
                """);
        insertCertificate("2020-01-01");
        // 항목 코드가 같은 조건 둘을 한 번에 저장한다
        var both =
                Stream.of("iso9001", "iatf")
                        .map(key -> {
                            var j = judgment(key, "UNMET", false);
                            j.put("evidenceIds", List.of("7208"));
                            j.put("appliesTo", appliesTo);
                            return j;
                        })
                        .toList();
        assertThat(save(1014, with("judgments", both)).status()).isEqualTo(200);
        assertThat(count("eval_judgment")).isEqualTo(2);
        assertThat(verdicts("sales", "7208")).isEqualTo("422/422/422");
        assertThat(verdicts("size", "7208")).isEqualTo("422/200/422"); // 항목 코드가 없는 조건
        appliesTo = null;
        assertThat(verdicts("iso9001", "900000001")).isEqualTo("422/422/422");
        assertThat(verdicts("iatf", "900000001")).isEqualTo("422/422/422");
        assertThat(verdicts("size", "900000001")).isEqualTo("200/200/200");
    }

    @Test
    void criterionKeyMustBeInTheCriteriaOnceTheyAreFilled() {
        assertThat(saveJudgment("typo", "MET", "900000001").status()).isEqualTo(200);
        criteria("[{\"criterionKey\": \"size\"}]");
        for (String verdict : List.of("MET", "UNKNOWN")) {
            var reply = saveJudgment("typo", verdict, "900000001");
            assertThat(reply.status()).isEqualTo(422);
            assertThat(reply.code()).isEqualTo("VALIDATION_FAILED");
        }
        assertThat(saveJudgment("size", "MET", "900000001").status()).isEqualTo(200);
    }

    /** 업체 전체의 자료인지 알 수 없는 관측이다. */
    @Test
    void observationOfUnknownScopeIsEvidenceOnlyForUnknown() {
        jdbc.sql(
                        """
                        INSERT INTO common_mirror.evidence (evidence_id, source_id, captured_at, locator, listing_item_id) VALUES (7208, 900000001, now(), 'test', 7201);
                        INSERT INTO common_mirror.metadata_fact (fact_id, vendor_id, meta_code, meta_version, subject_type, value, checked_at, evidence_id)
                            VALUES (7208, 1014, 'official_homepage', 1, 'VENDOR', '1', now(), 7208);
                        """)
                .update();
        assertThat(verdicts("size", "7208")).isEqualTo("422/422/200");
        assertThat(save(1014, with("reasonEvidenceIds", List.of("7208"))).code())
                .isEqualTo("EVIDENCE_REQUIRED");

        assertThat(local(value("SELECT tenant_id FROM venfit.eval_run"), 1014, null))
                .isEqualTo(200);
        jdbc.sql("UPDATE venfit.vendor_meta SET site_ref = NULL").update();
        String customer = value("SELECT evidence_id FROM venfit.vendor_meta");
        assertThat(verdicts("size", customer)).isEqualTo("422/422/200");
        assertThat(save(1014, with("reasonEvidenceIds", List.of(customer))).code())
                .isEqualTo("EVIDENCE_REQUIRED");
    }

    /** subject_type이 가리키는 대상을 확인할 수 있어야 충족·미충족과 추천 이유에 쓴다. 번호를 비우면 등록번호를 정하지 못한 평가다. */
    @ParameterizedTest
    @CsvSource(
            nullValues = "-",
            value = {
                "vendor, -, -, -, 0000001014, 200/200/200, 200",
                "vendor, -, 7208, -, 0000001014, 422/422/422, 200",
                "registered_business, 0000001014, -, -, 0000001014, 200/200/200, 200",
                "registered_business, 0000009016, -, -, 0000001014, 422/422/422, 422",
                "registered_business, 0000001014, -, -, -, 422/422/200, 200",
                "registered_business, -, -, -, 0000001014, 422/422/200, 422",
                "corporation, 0000001014, -, -, 0000001014, 422/422/200, 422",
                "corporation, -, 7208, -, 0000001014, 422/422/200, 422",
                "site, -, -, -, 0000001014, 422/422/200, 422",
                "site, -, -, 7201, 0000001014, 422/422/200, 422",
                "item, -, -, -, 0000001014, 422/422/200, 422",
                "item, -, 7208, -, 0000001014, 422/422/200, 422"
            })
    void factIsUsedOnlyWhenItsSubjectIsKnown(
            String subject,
            String registrationNo,
            Long siteId,
            Long itemId,
            String evaluated,
            String verdicts,
            int reason) {
        prepareScopes(7201);
        addSecondNumber();
        jdbc.sql(
                        """
                        INSERT INTO common_mirror.metadata_fact (fact_id, vendor_id, meta_code, meta_version, subject_type, value, checked_at, evidence_id, registration_no, site_id, listing_item_id)
                            VALUES (7208, 1014, 'official_homepage', 1, ?, '1', now(), 7208, ?, ?, ?)
                        """)
                .params(subject, registrationNo, siteId, itemId)
                .update();
        var statuses =
                Stream.of("MET", "UNMET", "UNKNOWN")
                        .map(verdict -> {
                            var judgment = judgment("official_homepage", verdict, false);
                            judgment.put("evidenceIds", List.of("7208"));
                            var body = with("businessRegNo", evaluated);
                            body.put("judgments", List.of(judgment));
                            return "" + save(1014, body).status();
                        })
                        .collect(Collectors.joining("/"));
        assertThat(statuses).isEqualTo(verdicts);
        var body = with("businessRegNo", evaluated);
        body.put("reasonEvidenceIds", List.of("7208"));
        assertThat(save(1014, body).status()).isEqualTo(reason);
        if (siteId != null && "vendor".equals(subject)) {
            appliesTo = Map.of("siteRef", "7208");
            var judgment = judgment("official_homepage", "MET", false);
            judgment.put("evidenceIds", List.of("7208"));
            judgment.put("appliesTo", appliesTo);
            body.put("judgments", List.of(judgment));
            assertThat(save(1014, body).status()).isEqualTo(200);
        }
    }

    /** 근거 7208에 자료 종류마다 모델·사업장이 적힌 행을 하나 두고, 그 범위와 같은 appliesTo만 받는지 본다. */
    @ParameterizedTest
    @CsvSource(
            nullValues = "-",
            delimiter = '|',
            value = {
                "site (site_id, vendor_id, address, evidence_id) VALUES (7209, 1014, '주소', 7208) | - | 7209",
                "site_capability (site_capability_id, evidence_id, site_id, process_name) VALUES (7208, 7208, 7208, '절삭') | - | 7208",
                "metadata_fact (fact_id, vendor_id, site_id, meta_code, meta_version, subject_type, value, checked_at, evidence_id) VALUES (7208, 1014, 7208, 'x', 1, 'x', '1', now(), 7208) | - | 7208",
                "metadata_fact (fact_id, vendor_id, listing_item_id, meta_code, meta_version, subject_type, value, checked_at, evidence_id) VALUES (7208, 1014, 7201, 'x', 1, 'x', '1', now(), 7208) | listing_item:7201 | -",
                "metadata_fact (fact_id, vendor_id, product_id, meta_code, meta_version, subject_type, value, checked_at, evidence_id) VALUES (7208, 1014, 7201, 'x', 1, 'x', '1', now(), 7208) | product:7201 | -",
                "supply_relation (supply_relation_id, evidence_id, source_id, listing_id, listing_item_id, source_vendor_id, role_code, vendor_id) VALUES (7208, 7208, 900000001, 900000001, 7201, 1014, 'SELLER', 1014) | listing_item:7201 | -",
                "supply_relation (supply_relation_id, evidence_id, source_id, listing_id, listing_item_id, source_vendor_id, role_code, vendor_id, site_id) VALUES (7208, 7208, 900000001, 900000001, 7201, 1014, 'SELLER', 1014, 7208) | listing_item:7201 | 7208",
                "product_spec VALUES (900000001, 7200, 900000001, '규격', '값', '범주', '{}', 7208) | listing_item:7200 | -"
            })
    void eachKindOfRecordAppliesOnlyToItsOwnModelAndSite(
            String insert, String product, String site) {
        prepareScopes(insert.startsWith("product_spec") ? 7200 : 7201);
        jdbc.sql("INSERT INTO common_mirror." + insert).update();
        assertScope("7208", product, site, "200/200/200");
        if (product != null && product.startsWith("listing_item:")) {
            // 게시 품목이 공통 제품에 연결되면 제품으로만 가리킨다. 번호가 같아도 접두어가 다르면 다른 대상이다
            String id = product.substring("listing_item:".length());
            jdbc.sql(
                            "UPDATE common_mirror.listing_item SET product_id = 7201 WHERE listing_item_id = ?::bigint")
                    .param(id)
                    .update();
            assertScope("7208", "product:7201", site, "200/200/200");
        }
    }

    @ParameterizedTest
    @CsvSource(
            nullValues = "-",
            value = {
                "7208, -, -, -, 7208",
                "-, 7201, -, listing_item:7201, -",
                "-, -, 7201, product:7201, -",
                "7208, -, 7201, product:7201, 7208"
            })
    void expiredCertificateAppliesOnlyToItsOwnModelAndSite(
            Long siteId, Long listingItemId, Long productId, String product, String site) {
        prepareScopes(7201);
        jdbc.sql(
                        """
                        INSERT INTO common_mirror.certification (certification_id, vendor_id, certification_type, certification_name, evidence_id, valid_until, site_id, listing_item_id, product_id)
                            VALUES (7208, 1014, 'ISO', 'ISO 9001', 7208, '2020-01-01', ?, ?, ?)
                        """)
                .params(siteId, listingItemId, productId)
                .update();
        assertScope("7208", product, site, "422/200/422");
    }

    @Test
    void customersObservationAppliesOnlyToItsOwnModelAndSite() {
        assertThat(local(value("SELECT tenant_id FROM venfit.eval_run"), 1014, null))
                .isEqualTo(200);
        jdbc.sql("UPDATE venfit.vendor_meta SET product_model_ref = 'product:7201'").update();
        assertScope(
                value("SELECT evidence_id FROM venfit.vendor_meta"),
                "product:7201",
                "7208",
                "200/200/200");
    }

    /** 범위가 빈 인증은 업체 전체의 인증이 아니라 범위를 모르는 인증이다. */
    @ParameterizedTest
    @ValueSource(strings = {"2020-01-01", "2999-01-01"})
    void certificateOfUnknownScopeIsEvidenceOnlyForUnknown(String validUntil) {
        insertCertificate(validUntil);
        jdbc.sql(
                        "UPDATE common_mirror.certification SET site_id = NULL WHERE certification_id = 7208")
                .update();
        assertThat(verdicts("cert", "7208")).isEqualTo("422/422/200");
        appliesTo = null;
        assertThat(verdicts("cert", "7208")).isEqualTo("422/422/200");
    }

    /** T-09. 값마다 "값/상태/모델/사업장/출처"로 줄인다. */
    private List<String> meta(String query) {
        var reply = read("/tools/v1/vendors/1014/meta?" + query);
        assertThat(reply.status()).as(reply.body().toString()).isEqualTo(200);
        return reply.data()
                .path("values")
                .valueStream()
                .map(v ->
                        Stream.of(
                                        "value",
                                        "status",
                                        "productModelRef",
                                        "siteRef",
                                        "collectionOrigin")
                                .map(f -> v.path(f).asString("-"))
                                .collect(Collectors.joining("/")))
                .toList();
    }

    /** 고객사 관측 하나. terms는 "기한, 정의 판본, 수집 출처, 재사용할 구매요청, 철회 시각"이다. */
    private void observe(String name, String model, String site, String terms) {
        jdbc.sql(
                        """
                        WITH e AS (INSERT INTO venfit.local_evidence (tenant_id, source_url, snippet, checked_at)
                                   SELECT tenant_id, 'https://example.invalid', '발췌', now() FROM venfit.eval_run RETURNING tenant_id, evidence_id)
                        INSERT INTO venfit.vendor_meta (tenant_id, vendor_id, meta_code, value, product_model_ref, site_ref, evidence_id,
                            valid_until, meta_version, collection_origin, reuse_pr_id, revoked_at)
                        SELECT tenant_id, 1014, 'cert', to_jsonb(?::text), ?, ?, evidence_id, %s FROM e
                        """
                                .formatted(terms))
                .params(name, model, site)
                .update();
    }

    private void observe(String name, String model, String site) {
        observe(name, model, site, "NULL, 1, 'CUSTOMER', NULL, NULL");
    }

    @Test
    void metaLeavesOutOtherModelsAndSitesAndMarksUnknownScope() {
        observe("A", "product:1", null);
        observe("B", "product:2", null);
        observe("게시", "listing_item:1", null);
        observe("사업장", null, "7208");
        observe("다른 사업장", "product:1", "7209");
        observe("모름", null, null);
        String a = "A/CONFIRMED/product:1/-/CUSTOMER";
        String b = "B/CONFIRMED/product:2/-/CUSTOMER";
        String listed = "게시/CONFIRMED/listing_item:1/-/CUSTOMER";
        String site = "사업장/CONFIRMED/-/7208/CUSTOMER";
        String otherSite = "다른 사업장/CONFIRMED/product:1/7209/CUSTOMER";
        String unknown = "모름/SCOPE_UNKNOWN/-/-/CUSTOMER";
        assertThat(meta("metaCodes=cert"))
                .containsExactlyInAnyOrder(a, b, listed, site, otherSite, unknown);
        assertThat(meta("metaCodes=cert&productModelRef=product:1"))
                .containsExactlyInAnyOrder(a, site, otherSite, unknown);
        assertThat(meta("metaCodes=cert&productModelRef=listing_item:1"))
                .containsExactlyInAnyOrder(listed, site, unknown);
        assertThat(meta("metaCodes=cert&productModelRef=product:1&siteRef=7208"))
                .containsExactlyInAnyOrder(a, site, unknown);
    }

    /** 공통 제품에 연결된 게시 품목은 T-13처럼 제품으로 적고, 게시 품목으로 물어도 찾는다. */
    @Test
    void metaFindsTheProductOfAListingItem() {
        assertThat(meta("metaCodes=supply_kind&productModelRef=listing_item:7200"))
                .containsExactly("SELLER/CONFIRMED/listing_item:7200/-/BASE");
        prepareScopes(7201);
        jdbc.sql(
                        "UPDATE common_mirror.listing_item SET product_id = 7201 WHERE listing_item_id = 7200")
                .update();
        for (String model : List.of("listing_item:7200", "product:7201")) {
            assertThat(meta("metaCodes=supply_kind&productModelRef=" + model))
                    .containsExactly("SELLER/CONFIRMED/product:7201/-/BASE");
        }
        assertThat(meta("metaCodes=supply_kind&productModelRef=product:7200")).isEmpty();
    }

    @Test
    void metaReturnsOnlyObservationsReusableForThisRequest() {
        String here =
                "(SELECT purchase_request_id FROM venfit.purchase_request_line WHERE purchase_request_line_id = '"
                        + LINE
                        + "')";
        String elsewhere = UUID.randomUUID().toString();
        jdbc.sql(
                        """
                        INSERT INTO venfit.purchase_request (purchase_request_id, tenant_id, conversation_id, requester_emp_no, buyer_emp_no, status, request_key)
                        SELECT ?::uuid, tenant_id, conversation_id, requester_emp_no, buyer_emp_no, status, 'T-09-other'
                        FROM venfit.purchase_request WHERE purchase_request_id = %s
                        """
                                .formatted(here))
                .param(elsewhere)
                .update();
        String today = "(now() AT TIME ZONE 'Asia/Seoul')::date";
        observe("오늘까지", "product:1", null, today + ", 1, 'CUSTOMER', NULL, NULL");
        observe("이 요청", "product:1", null, "NULL, 1, 'REQUEST', " + here + ", NULL");
        observe("다른 요청", "product:1", null, "NULL, 1, 'REQUEST', '" + elsewhere + "', NULL");
        observe("만료", "product:1", null, today + " - 1, 1, 'CUSTOMER', NULL, NULL");
        observe("철회", "product:1", null, "NULL, 1, 'CUSTOMER', NULL, now()");
        observe("판본 없음", "product:1", null, "NULL, NULL, 'CUSTOMER', NULL, NULL");
        observe("다른 고객사", "product:1", null);
        jdbc.sql(
                        "UPDATE venfit.vendor_meta SET tenant_id = gen_random_uuid() WHERE value = '\"다른 고객사\"'")
                .update();
        assertThat(meta("metaCodes=cert"))
                .containsExactlyInAnyOrder(
                        "오늘까지/CONFIRMED/product:1/-/CUSTOMER",
                        "이 요청/CONFIRMED/product:1/-/REQUEST");
    }

    @Test
    void metaWithoutAValueIsLeftOut() {
        jdbc.sql(
                        """
                        INSERT INTO common_mirror.evidence (evidence_id, source_id, captured_at, locator, listing_item_id) VALUES (7208, 900000001, now(), 'test', 7201);
                        INSERT INTO common_mirror.financial_record (financial_record_id, evidence_id, vendor_id, period_start, period_end, amount_unit, revenue)
                            VALUES (7208, 7208, 1014, '2025-01-01', '2025-12-31', 'KRW', 0);
                        """)
                .update();
        var values =
                read("/tools/v1/vendors/1014/meta?metaCodes=revenue&metaCodes=total_assets&metaCodes=no_such_code")
                        .data()
                        .path("values");
        assertThat(values.size()).isEqualTo(1);
        assertThat(values.at("/0/metaCode").asString()).isEqualTo("revenue");
        assertThat(values.at("/0/value/amount").asInt()).isZero();
    }

    @ParameterizedTest
    @CsvSource(
            nullValues = "-",
            value = {
                "1014, '', metaCodes",
                "1014, metaCodes=, metaCodes",
                "1014, metaCodes=cert&productModelRef=1, productModelRef",
                "1014, metaCodes=cert&productModelRef=, productModelRef",
                "1014, metaCodes=cert&siteRef=site:1, siteRef",
                "1014, metaCodes=cert&productModelRef=product:042, productModelRef",
                "1014, metaCodes=cert&productModelRef=listing_item:00, productModelRef",
                "1014, metaCodes=cert&siteRef=007, siteRef",
                "7299, metaCodes=cert, -"
            })
    void metaRefusesWrongInput(long vendorId, String query, String field) {
        var reply = read("/tools/v1/vendors/" + vendorId + "/meta?" + query);
        assertThat(reply.code()).isEqualTo(field == null ? "NOT_FOUND" : "INVALID_QUERY");
        if (field != null) {
            assertThat(reply.body().at("/error/details/0").asString()).isEqualTo(field);
        }
    }

    @ParameterizedTest
    @CsvSource({
        "listing_item, 1000000000000000000",
        "listing_item, 9223372036854775807",
        "product, 1000000000000000000",
        "product, 9223372036854775807"
    })
    void bigintRefsCanBeUsedForMetaAndEvaluation(String kind, String id) {
        String model = kind + ":" + id;
        observe("모델", model, id);
        var reply =
                read(
                        "/tools/v1/vendors/1014/meta?metaCodes=cert&productModelRef="
                                + model
                                + "&siteRef="
                                + id);
        assertThat(reply.status()).isEqualTo(200);
        var values = reply.data().path("values");
        assertThat(values.size()).isEqualTo(1);
        var item = values.get(0);
        assertThat(item.path("productModelRef").asString()).isEqualTo(model);
        assertThat(item.path("siteRef").asString()).isEqualTo(id);

        appliesTo = Map.of("productModelRef", model, "siteRef", id);
        assertThat(saveJudgment("MET", item.at("/evidenceRefs/0/id").asString()).status())
                .isEqualTo(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"9223372036854775808", "10000000000000000000"})
    void refsOutsideBigintAreInputErrors(String id) {
        var refs = Map.of("productModelRef", "listing_item:" + id, "siteRef", id);
        for (var ref : refs.entrySet()) {
            var meta =
                    read(
                            "/tools/v1/vendors/1014/meta?metaCodes=cert&"
                                    + ref.getKey()
                                    + "="
                                    + ref.getValue());
            assertThat(meta.status()).isEqualTo(400);
            assertThat(meta.code()).isEqualTo("INVALID_QUERY");
            assertThat(meta.body().at("/error/details/0").asString()).isEqualTo(ref.getKey());

            appliesTo = Map.of(ref.getKey(), ref.getValue());
            var evaluation = saveJudgment("MET", "900000001");
            assertThat(evaluation.status()).isEqualTo(422);
            assertThat(evaluation.code()).isEqualTo("VALIDATION_FAILED");
        }
        assertThat(count("eval_candidate")).isZero();
    }

    /** T-09가 준 참조와 근거를 그대로 T-13에 넣는다. 범위를 모르는 값은 미확인 판정에만 받는다. */
    @Test
    void evidenceFromMetaIsAcceptedByTheEvaluation() {
        insertCertificate(value("SELECT (now() AT TIME ZONE 'Asia/Seoul')::date - 1"));
        addSecondNumber();
        observe("모델", "product:1", "7208");
        observe("모름", null, null);
        // 순서는 충족/미충족/미확인
        var expected =
                Map.of(
                        "company_name CONFIRMED", "200/200/200",
                        "supply_kind CONFIRMED", "200/200/200",
                        "management_certification CONFIRMED", "422/200/422",
                        "business_status SCOPE_UNKNOWN", "422/422/200",
                        "cert CONFIRMED", "200/200/200",
                        "cert SCOPE_UNKNOWN", "422/422/200");
        var values =
                read("/tools/v1/vendors/1014/meta?metaCodes=company_name,supply_kind,management_certification,business_status,cert")
                        .data()
                        .path("values");
        var actual = new HashMap<String, String>();
        for (var v : values) {
            var scope = new HashMap<String, Object>();
            for (String ref : List.of("productModelRef", "siteRef")) {
                if (v.hasNonNull(ref)) {
                    scope.put(ref, v.path(ref).asString());
                }
            }
            appliesTo = scope.isEmpty() ? null : scope;
            String code = v.path("metaCode").asString();
            for (var evidence : v.path("evidenceRefs")) {
                assertThat(evidence.path("origin").asString())
                        .isEqualTo("cert".equals(code) ? "CUSTOMER" : "BASE");
                actual.put(
                        code + " " + v.path("status").asString(),
                        verdicts(code, evidence.path("id").asString()));
            }
            if ("management_certification".equals(code)) {
                assertThat(v.path("validUntil").asString())
                        .isEqualTo(value("SELECT (now() AT TIME ZONE 'Asia/Seoul')::date - 1"));
            }
        }
        assertThat(actual).isEqualTo(expected);
    }

    private void prepareScopes(long listingItemId) {
        jdbc.sql(
                        """
                        INSERT INTO common_mirror.product VALUES (7201), (7208);
                        INSERT INTO common_mirror.graph_schema_version VALUES (900000001, 'T-13');
                        INSERT INTO common_mirror.site (site_id, vendor_id, evidence_id) VALUES (7208, 1014, 900000001);
                        INSERT INTO common_mirror.evidence (evidence_id, source_id, captured_at, locator, listing_item_id) VALUES (7208, 900000001, now(), 'test', %d);
                        """
                                .formatted(listingItemId))
                .update();
    }

    /** 근거의 범위 그대로이면 expected이고, 생략·다른 제품·다른 사업장·일부만 적은 범위는 미확인 판정까지 거절한다. */
    private void assertScope(String evidenceId, String product, String site, String expected) {
        for (String p :
                Arrays.asList(
                        null,
                        "product:7201",
                        "listing_item:7201",
                        "listing_item:7200",
                        "product:7208")) {
            for (String s : Arrays.asList(null, "7208", "7209")) {
                var scope = new HashMap<String, Object>();
                scope.put("productModelRef", p);
                scope.put("siteRef", s);
                appliesTo = p == null && s == null ? null : scope;
                boolean same = Objects.equals(p, product) && Objects.equals(s, site);
                assertThat(verdicts("cert", evidenceId))
                        .as(p + "/" + s)
                        .isEqualTo(same ? expected : "422/422/422");
            }
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{}",
                "[]",
                "\"product:1\"",
                "{\"productModelRef\":null}",
                "{\"productModelRef\":\"1\"}",
                "{\"productModelRef\":\"item:1\"}",
                "{\"productModelRef\":\"product:\"}",
                "{\"productModelRef\":\"product:1 \"}",
                "{\"siteRef\":1}",
                "{\"siteRef\":\"site:1\"}",
                "{\"siteRef\":\"\"}",
                "{\"siteRef\":\"1\",\"product\":\"product:1\"}"
            })
    void malformedScopeIsAnInputError(String scope) {
        appliesTo = json.readTree(scope);
        var reply = saveJudgment("MET", "900000001");
        assertThat(reply.status()).isEqualTo(422);
        assertThat(reply.code()).isEqualTo("VALIDATION_FAILED");
        assertThat(count("eval_candidate")).isZero();
    }

    @Test
    void savedScopeIsShownInTheRecommendation() {
        appliesTo = Map.of("productModelRef", "listing_item:7200");
        assertThat(saveJudgment("MET", "7200").status()).isEqualTo(200);
        assertThat(
                        read("/api/v1/purchase-request-lines/" + LINE + "/recommendation")
                                .data()
                                .at("/runs/0/vendors/0/judgments/0/appliesTo"))
                .isEqualTo(json.valueToTree(appliesTo));
        appliesTo = null;
        assertThat(saveJudgment("MET", "900000001").status()).isEqualTo(200);
        assertThat(count("eval_judgment WHERE applies_to IS NULL")).isEqualTo(1);
    }

    private void assertOnlyForUnknown(String evidenceId) {
        for (String key : List.of("cert", "revenue")) {
            for (String verdict : List.of("MET", "UNMET")) {
                assertThat(saveJudgment(key, verdict, evidenceId).code())
                        .as(key + verdict)
                        .isEqualTo("EVIDENCE_REQUIRED");
            }
        }
        assertThat(save(1014, with("reasonEvidenceIds", List.of(evidenceId))).code())
                .isEqualTo("EVIDENCE_REQUIRED");
        assertThat(saveJudgment("UNKNOWN", evidenceId).status()).isEqualTo(200);
    }

    @Test
    void recordWithoutAnyValueSupportsNeitherReasonNorVerdict() {
        jdbc.sql(
                        """
                        INSERT INTO common_mirror.evidence (evidence_id, source_id, captured_at, locator, listing_item_id) VALUES (7208, 900000001, now(), 'test', 7201);
                        INSERT INTO common_mirror.financial_record (financial_record_id, evidence_id, vendor_id, period_start, period_end, amount_unit) VALUES (7208, 7208, 1014, '2025-01-01', '2025-12-31', 'KRW');
                        """)
                .update();
        assertOnlyForUnknown("7208");
        jdbc.sql(
                        "UPDATE common_mirror.financial_record SET revenue = 0 WHERE financial_record_id = 7208")
                .update();
        assertThat(save(1014, with("reasonEvidenceIds", List.of("7208"))).status()).isEqualTo(200);
        assertThat(saveJudgment("cert", "MET", "7208").status()).isEqualTo(200);
        assertThat(saveJudgment("revenue", "UNMET", "7208").status()).isEqualTo(200);
        assertThat(saveJudgment("total_assets", "MET", "7208").code())
                .isEqualTo("EVIDENCE_REQUIRED");

        assertThat(local(value("SELECT tenant_id FROM venfit.eval_run"), 1014, null))
                .isEqualTo(200);
        appliesTo = Map.of("siteRef", "7208");
        jdbc.sql("UPDATE venfit.vendor_meta SET value = 'null'").update();
        assertOnlyForUnknown(value("SELECT evidence_id FROM venfit.vendor_meta"));
    }

    @Test
    void expiredCertificateDoesNotSpeakForAnotherCertificateOfTheSameEvidence() {
        insertCertificate("2020-01-01");
        assertThat(saveJudgment("management_certification", "UNMET", "7208").status())
                .isEqualTo(200);
        jdbc.sql(
                        """
                        INSERT INTO common_mirror.certification (certification_id, vendor_id, site_id, certification_type, certification_name, evidence_id, valid_until)
                            VALUES (7209, 1014, 7208, 'ISO', 'ISO 14001', 7208, '2999-01-01')
                        """)
                .update();
        for (String verdict : List.of("MET", "UNMET")) {
            assertThat(saveJudgment("management_certification", verdict, "7208").code())
                    .isEqualTo("EVIDENCE_REQUIRED");
        }
    }

    /** 관측의 기한이 지난 것은 지금 효력을 모른다는 뜻일 뿐 미충족의 근거가 아니다. */
    @ParameterizedTest
    @ValueSource(strings = {"valid_until", "reuse_until"})
    void expiredObservationIsNotEvidenceEvenForUnmet(String deadline) {
        jdbc.sql(
                        """
                        INSERT INTO common_mirror.evidence (evidence_id, source_id, captured_at, locator, listing_item_id) VALUES (7208, 900000001, now(), 'test', 7201);
                        INSERT INTO common_mirror.metadata_fact (fact_id, vendor_id, meta_code, meta_version, subject_type, value, checked_at, evidence_id, %s)
                            VALUES (7208, 1014, 'official_homepage', 1, 'VENDOR', '1', now(), 7208, '2020-01-01');
                        """
                                .formatted(deadline))
                .update();
        assertThat(saveJudgment("UNMET", "7208").code()).isEqualTo("EVIDENCE_REQUIRED");

        String tenant = value("SELECT tenant_id FROM venfit.eval_run");
        assertThat(local(tenant, 1014, "2020-01-01")).isEqualTo(422);
        assertThat(
                        saveJudgment("UNMET", value("SELECT evidence_id FROM venfit.vendor_meta"))
                                .code())
                .isEqualTo("EVIDENCE_REQUIRED");
        assertThat(count("eval_evidence")).isZero();
    }

    @Test
    void evidenceIsSavedWithItsVersionAndSnapshot() {
        jdbc.sql(
                        """
                        INSERT INTO common_mirror.evidence (evidence_id, source_id, captured_at, locator, listing_item_id) VALUES (7208, 900000001, now(), 'test', 7201);
                        INSERT INTO common_mirror.metadata_fact (fact_id, vendor_id, listing_item_id, meta_code, meta_version, subject_type, value, checked_at, evidence_id)
                            VALUES (7208, 1014, 7201, 'official_homepage', 3, 'VENDOR', '"https://example.invalid"', now(), 7208);
                        """)
                .update();
        saved(1014, with("reasonEvidenceIds", List.of("7200", "7208")));
        assertThat(
                        value(
                                "SELECT string_agg(concat_ws(' ', evidence_ref, source_kind, source_versions), ', ' ORDER BY evidence_ref) FROM venfit.eval_evidence WHERE evidence_ref LIKE 'BASE:720%'"))
                .isEqualTo(
                        "BASE:7200@101 BASE {\"bundleVersion\": \"101\"}, BASE:7208@101 BASE {\"metaVersion\": \"3\", \"bundleVersion\": \"101\"}");
        assertThat(
                        value(
                                """
                                SELECT concat_ws('/', snapshot ->> 'vendorName' = (SELECT vendor_name FROM common_mirror.vendor WHERE vendor_id = 1014),
                                    snapshot #>> '{items,0,code}', snapshot #>> '{items,0,value}', snapshot ->> 'locator', snapshot ->> 'capturedAt' IS NOT NULL, snapshot ?? 'snippet')
                                FROM venfit.eval_evidence WHERE evidence_ref = 'BASE:7208@101'
                                """))
                .isEqualTo("t/official_homepage/https://example.invalid/test/t/f");

        assertThat(local(value("SELECT tenant_id FROM venfit.eval_run"), 1014, null))
                .isEqualTo(200);
        assertThat(
                        value(
                                """
                                SELECT concat_ws('/', evidence_ref = 'CUSTOMER:' || m.evidence_id || '@1', source_versions ->> 'metaVersion', source_versions ->> 'checkedAt' IS NOT NULL,
                                    source_versions ?? 'bundleVersion', snapshot #>> '{items,0,code}', snapshot ->> 'sourceUrl', snapshot ->> 'snippet')
                                FROM venfit.eval_evidence, venfit.vendor_meta m WHERE source_kind = 'CUSTOMER'
                                """))
                .isEqualTo("t/1/t/f/cert/https://example.invalid/발췌");
    }

    @Test
    void snapshotKeepsTheScopeOfEachValue() {
        prepareScopes(7200);
        jdbc.sql(
                        """
                        INSERT INTO common_mirror.product_spec VALUES (900000001, 7200, 900000001, '규격', 'X값', '범주', '{}', 7208);
                        INSERT INTO common_mirror.metadata_fact (fact_id, vendor_id, product_id, site_id, meta_code, meta_version, subject_type, value, checked_at, evidence_id)
                            VALUES (7208, 1014, 7201, 7208, 'x', 1, 'item', '"Y값"', now(), 7208);
                        INSERT INTO common_mirror.certification (certification_id, vendor_id, certification_type, certification_name, evidence_id) VALUES (7208, 1014, 'ISO', 'ISO 9001', 7208);
                        """)
                .update();
        appliesTo = Map.of("productModelRef", "listing_item:7200");
        assertThat(saveJudgment("product_spec", "MET", "7208").status()).isEqualTo(200);
        assertThat(
                        value(
                                """
                                SELECT string_agg(concat_ws(' ', i ->> 'code', COALESCE(i ->> 'productModelRef', '-'), COALESCE(i ->> 'siteRef', '-'), i ->> 'scopeKnown'), ', ' ORDER BY i ->> 'code')
                                FROM venfit.eval_evidence CROSS JOIN LATERAL jsonb_array_elements(snapshot -> 'items') i WHERE evidence_ref = 'BASE:7208@101'
                                """))
                .isEqualTo(
                        "management_certification - - false, product_spec listing_item:7200 - true, x product:7201 7208 true");
        // 다시 저장해도 같은 내용이면 참조가 늘지 않고, 대상이 달라지면 따로 남는다
        assertThat(saveJudgment("product_spec", "MET", "7208").status()).isEqualTo(200);
        assertThat(count("eval_evidence WHERE evidence_ref LIKE 'BASE:7208@%'")).isEqualTo(1);
        jdbc.sql("UPDATE common_mirror.metadata_fact SET product_id = 7208 WHERE fact_id = 7208")
                .update();
        assertThat(saveJudgment("product_spec", "MET", "7208").status()).isEqualTo(200);
        assertThat(count("eval_evidence WHERE evidence_ref LIKE 'BASE:7208@%'")).isEqualTo(2);
    }

    /** "추천 이유의 참조/판정의 참조". 참조는 모두 저장된 근거를 가리켜야 한다. */
    private String savedRefs() {
        assertThat(
                        count(
                                """
                                eval_candidate c JOIN venfit.eval_judgment j USING (eval_candidate_id) CROSS JOIN LATERAL unnest(c.reason_evidence_ids || j.evidence_ids) ref
                                WHERE NOT EXISTS (SELECT 1 FROM venfit.eval_evidence e WHERE e.eval_candidate_id = c.eval_candidate_id AND e.evidence_ref = ref)\
                                """))
                .isZero();
        return value(
                "SELECT concat_ws('/', array_to_string(c.reason_evidence_ids, ','), array_to_string(j.evidence_ids, ',')) FROM venfit.eval_candidate c JOIN venfit.eval_judgment j USING (eval_candidate_id)");
    }

    @Test
    void reasonAndJudgmentPointToTheVersionUsed() {
        var body = with("reasonEvidenceIds", List.of("7200", "900000001"));
        saved(1014, body);
        assertThat(savedRefs()).isEqualTo("BASE:7200@101,BASE:900000001@101/BASE:900000001@101");
        bundle(102);
        saved(1014, body);
        assertThat(savedRefs()).isEqualTo("BASE:7200@102,BASE:900000001@102/BASE:900000001@102");
    }

    @Test
    void savingAgainKeepsTheEvidenceOfTheEarlierEvaluation() {
        insertCertificate("2999-01-01");
        assertThat(saveJudgment("UNKNOWN", "7208").status()).isEqualTo(200);
        String all =
                "SELECT string_agg(e::text, ';' ORDER BY evidence_ref) FROM venfit.eval_evidence e WHERE evidence_ref LIKE '%@101'";
        String before = value(all);
        assertThat(before).contains("BASE:7208@101", "2999-01-01");

        bundle(102);
        jdbc.sql(
                        "UPDATE common_mirror.certification SET valid_until = '2020-01-01' WHERE certification_id = 7208")
                .update();
        for (int i = 0; i < 2; i++) {
            assertThat(saveJudgment("UNMET", "7208").status()).isEqualTo(200);
        }
        assertThat(save(1014, body(1)).status()).isEqualTo(200); // 이번에는 쓰지 않은 근거도 남는다

        assertThat(value(all)).isEqualTo(before);
        assertThat(count("eval_evidence WHERE evidence_ref = 'BASE:7208@102'")).isEqualTo(1);
        assertThat(count("eval_candidate")).isEqualTo(1);
    }

    @Test
    void changedContentOfTheSameVersionIsSavedSeparately() {
        insertCertificate("2999-01-01");
        jdbc.sql(
                        """
                        INSERT INTO common_mirror.metadata_fact (fact_id, vendor_id, meta_code, meta_version, subject_type, value, checked_at, evidence_id)
                            VALUES (7208, 1014, 'official_homepage', 1, 'VENDOR', '1', now(), 7208)
                        """)
                .update();
        String key = "management_certification";
        assertThat(saveJudgment(key, "UNKNOWN", "7208").status()).isEqualTo(200);
        assertThat(savedRefs()).endsWith("/BASE:7208@101");
        String first =
                "SELECT e::text FROM venfit.eval_evidence e WHERE evidence_ref = 'BASE:7208@101'";
        String before = value(first);

        // 확인·수집 시각만 바뀌면 같은 내용이다
        jdbc.sql(
                        """
                        UPDATE common_mirror.evidence SET captured_at = captured_at + interval '1 day' WHERE evidence_id = 7208;
                        UPDATE common_mirror.metadata_fact SET checked_at = checked_at + interval '1 day' WHERE fact_id = 7208;
                        """)
                .update();
        assertThat(saveJudgment(key, "UNKNOWN", "7208").status()).isEqualTo(200);
        assertThat(savedRefs()).endsWith("/BASE:7208@101");

        String until =
                "UPDATE common_mirror.certification SET valid_until = ?::date WHERE certification_id = 7208";
        for (int i = 0; i < 2; i++) {
            jdbc.sql(until).param("2020-01-01").update();
            assertThat(saveJudgment(key, "UNMET", "7208").status()).isEqualTo(200);
            assertThat(savedRefs()).matches(".*/BASE:7208@101#[0-9a-f]{64}");
            // 처음 내용으로 돌아오면 처음 참조를 다시 쓴다
            jdbc.sql(until).param("2999-01-01").update();
            assertThat(saveJudgment(key, "UNKNOWN", "7208").status()).isEqualTo(200);
            assertThat(savedRefs()).endsWith("/BASE:7208@101");
        }
        assertThat(value(first)).isEqualTo(before);
        assertThat(
                        value(
                                "SELECT string_agg(snapshot ->> 'items', '') FROM venfit.eval_evidence WHERE evidence_ref LIKE 'BASE:7208@101#%'"))
                .containsOnlyOnce("2020-01-01")
                .doesNotContain("2999-01-01");
    }

    @Test
    void changedCustomerObservationIsSavedSeparately() {
        assertThat(local(value("SELECT tenant_id FROM venfit.eval_run"), 1014, null))
                .isEqualTo(200);
        String id = value("SELECT evidence_id FROM venfit.vendor_meta");
        jdbc.sql("UPDATE venfit.local_evidence SET checked_at = checked_at + interval '1 day'")
                .update();
        saved(1014, with("reasonEvidenceIds", List.of(id)));
        assertThat(savedRefs()).startsWith("CUSTOMER:" + id + "@1/");
        jdbc.sql("UPDATE venfit.vendor_meta SET value = '\"새 값\"'").update();
        saved(1014, with("reasonEvidenceIds", List.of(id)));
        assertThat(savedRefs()).startsWith("CUSTOMER:" + id + "@1#");
        assertThat(count("eval_evidence WHERE source_kind = 'CUSTOMER'")).isEqualTo(2);
    }

    @Test
    void rerunRecommendationReturnsEvidenceIdsThatCanBeSavedAgain() {
        assertThat(local(value("SELECT tenant_id FROM venfit.eval_run"), 1014, null))
                .isEqualTo(200);
        String localId = value("SELECT evidence_id FROM venfit.vendor_meta");
        var matches = List.of(Map.of("itemId", 7200, "rawName", "시험 상품"));
        var body = with("reasonEvidenceIds", List.of(localId, "7200"));
        body.put(
                "itemMatch",
                Map.of("matchedSpecCount", 2, "totalSpecCount", 3, "matches", matches));
        saved(1014, body);
        jdbc.sql("UPDATE venfit.vendor_meta SET value = '\"새 값\"'").update();
        saved(1014, body);
        assertThat(savedRefs())
                .startsWith("CUSTOMER:" + localId + "@1#")
                .contains(",BASE:7200@101/");

        String line = "/purchase-request-lines/" + LINE;
        String recommendation = line + "/recommendation";
        assertThat(toolRecommendation(recommendation, run, null))
                .isEqualTo(read("/api/v1" + recommendation + "?evalRunId=" + EVAL).data());
        assertThat(finish().status()).isEqualTo(200);
        var started =
                write(
                        "/api/v1" + recommendation + "/rerun",
                        key(),
                        Map.of(
                                "conditions",
                                List.of(Map.of("text", "추가 조건", "isRequired", false))));
        assertThat(started.status()).isEqualTo(202);
        String eval = started.data().path("evalRunId").asString();
        UUID task = UUID.fromString(started.data().path("taskRunId").asString());
        var rerun = new ToolRun(task, "RECOMMEND_RERUN", "P20101");
        jdbc.sql(
                        "UPDATE venfit.task_run SET status = 'RUNNING', started_at = now() WHERE task_run_id = ?")
                .param(task)
                .update();
        jdbc.sql(
                        """
                        INSERT INTO venfit.eval_candidate (tenant_id, eval_run_id, vendor_id, status, spec_match, is_existing_supplier)
                        SELECT tenant_id, eval_run_id, 7201, 'ELIGIBLE', 'PENDING', false FROM venfit.eval_run WHERE eval_run_id = ?::uuid
                        """)
                .param(eval)
                .update();

        var copied =
                toolRecommendation(recommendation, rerun, null).path("runs").get(0).path("vendors");
        assertThat(copied).hasSize(1);
        assertThat(copied.get(0).path("status").asString()).isEqualTo("ELIGIBLE");
        assertThat(copied.get(0).path("bizStatus").asString()).isEqualTo("계속사업자");
        assertThat(copied.get(0).path("itemMatch").path("matches"))
                .isEqualTo(json.readTree(json.writeValueAsString(matches)));
        var ids = copied.get(0).path("reasonEvidenceIds");
        assertThat(ids.valueStream().map(JsonNode::asString)).containsExactly(localId, "7200");
        body.put("reasonEvidenceIds", ids);
        body.put("judgments", List.of());
        var saved = save(rerun, eval, 1014, body);
        assertThat(saved.status()).as(saved.body().toString()).isEqualTo(200);
        assertThat(saved.data().path("evalCandidateId"))
                .isEqualTo(copied.get(0).path("evalCandidateId"));

        var shown =
                toolRecommendation(recommendation, rerun, eval).path("runs").get(0).path("vendors");
        assertThat(shown).hasSize(1);
        assertThat(shown.get(0).path("rank").asInt()).isEqualTo(1);
        assertThat(shown.get(0).path("reasonEvidenceIds")).isEqualTo(ids);
        var screen = read("/api/v1" + recommendation + "?evalRunId=" + eval).data();
        assertThat(toolRecommendation(recommendation, new ToolRun(task, "CHAT", "P20101"), eval))
                .isEqualTo(screen);
        assertThat(read("/api/v1" + line).data().path("recommendation")).isEqualTo(screen);
        var ordinaryVendor = screen.path("runs").get(0).path("vendors").get(0);
        for (String field :
                List.of("businessRegNo", "bizStatus", "itemMatch", "reasonEvidenceIds")) {
            assertThat(ordinaryVendor.has(field)).as(field).isFalse();
        }

        // 순위 없이 저장한 업체는 재개한 뒤에도 다시 받는다
        body.remove("rank");
        for (var status : List.of("ELIGIBLE", "CANDIDATE")) {
            body.put("status", status);
            assertThat(save(rerun, eval, 1014, body).status()).isEqualTo(200);
            var unranked =
                    toolRecommendation(recommendation, rerun, eval)
                            .path("runs")
                            .get(0)
                            .path("vendors");
            assertThat(unranked.findValuesAsString("vendorId")).containsExactly("1014");
        }
    }

    private JsonNode toolRecommendation(String path, ToolRun by, String evalRunId) {
        var request =
                get("/tools/v1" + path).header("X-Pr-Line-Id", LINE).requestAttr(ToolRun.NAME, by);
        var response =
                call(evalRunId == null ? request : request.queryParam("evalRunId", evalRunId));
        assertThat(response.status()).as(response.body().toString()).isEqualTo(200);
        return response.data();
    }

    @Test
    void anotherCustomersEvidenceIsNeitherUsedNorSaved() {
        assertThat(local(UUID.randomUUID().toString(), 1014, null)).isEqualTo(422);
        String other = value("SELECT evidence_id FROM venfit.vendor_meta");
        assertThat(saveJudgment("UNMET", other).code()).isEqualTo("EVIDENCE_REQUIRED");
        assertThat(count("eval_evidence")).isZero();
        assertThat(count("eval_candidate")).isZero();
    }

    @Test
    void evidenceWithoutAnAppliedBundleIsNotSaved() {
        jdbc.sql("DELETE FROM venfit.app_config WHERE config_key = 'mirror/applied/aurora'")
                .update();
        assertThatThrownBy(() -> save(1014, body(1)))
                .hasRootCauseInstanceOf(IllegalStateException.class)
                .hasRootCauseMessage("적용한 공통 자료의 배포 판본이 없습니다.");
        assertThat(count("eval_evidence")).isZero();
        assertThat(count("eval_candidate")).isZero();
    }

    @Test
    void showsAtMostFiveVendorsEvenWhenSavedTogether() {
        var statuses =
                LongStream.rangeClosed(7201, 7207)
                        .mapToObj(
                                v -> CompletableFuture.supplyAsync(() -> save(v, body(5)).status()))
                        .toList()
                        .stream()
                        .map(CompletableFuture::join)
                        .toList();
        assertThat(statuses).containsOnly(200, 422);
        assertThat(count("eval_candidate WHERE shown_round = 1")).isEqualTo(5);
        assertThat(count("eval_candidate")).isEqualTo(5);
        assertThat(save(1014, body(5)).body().toString()).contains("6 이상");
        // 6위부터는 다음에 보여 줄 후보로 남긴다
        assertThat(save(1014, body(6)).status()).isEqualTo(200);
        assertThat(count("eval_candidate WHERE status = 'RECOMMENDABLE' AND shown_round IS NULL"))
                .isEqualTo(1);
    }

    private String shownVendors() {
        return value(
                "SELECT string_agg(vendor_id::text, ',' ORDER BY rank, vendor_id) FROM venfit.eval_candidate WHERE shown_round = 1");
    }

    @Test
    void lowerRankIsShownWhenTheTopFiveAreExcluded() {
        for (int rank = 1; rank <= 5; rank++) {
            var restricted = body(rank);
            restricted.put("erpTradingStatus", "RESTRICTED");
            assertThat(saved(7200 + rank, restricted)).startsWith("EXCLUDED/ERP_RESTRICTED");
        }
        saved(7206, body(6));
        assertThat(shownVendors()).isEqualTo("7206");
        assertThat(finish().status()).isEqualTo(200);
        assertThat(value("SELECT concat_ws('/', result, shown_rounds) FROM venfit.eval_run"))
                .isEqualTo("RECOMMENDED/1");
    }

    @Test
    void nextRankMovesUpWhenAShownVendorIsExcludedLater() {
        saved(7207, body(6)); // 순위가 같으면 업체 번호순이다
        saved(7206, body(6));
        for (int rank = 1; rank <= 5; rank++) {
            saved(7200 + rank, body(rank));
        }
        assertThat(shownVendors()).isEqualTo("7201,7202,7203,7204,7205");
        saved(7202, with("erpTradingStatus", "RESTRICTED"));
        assertThat(shownVendors()).isEqualTo("7201,7203,7204,7205,7206");
        saved(7202, body(2));
        assertThat(shownVendors()).isEqualTo("7201,7202,7203,7204,7205");
    }

    @Test
    void anotherRunLineOrCustomerCannotSave() {
        assertThat(save(start("CHAT", UUID.randomUUID().toString()), EVAL, 1014, body(1)).status())
                .isEqualTo(404);
        String missing = UUID.randomUUID().toString();
        assertThat(save(start("VENDOR_RECOMMEND", missing), missing, 1014, body(1)).status())
                .isEqualTo(404);
        toolLine = UUID.randomUUID().toString();
        assertThat(save(1014, body(1)).status()).isEqualTo(404);
        toolLine = LINE;
        jdbc.sql("UPDATE venfit.eval_run SET tenant_id = gen_random_uuid()").update();
        assertThat(save(1014, body(1)).status()).isEqualTo(404);
        assertThat(count("eval_candidate")).isZero();
        assertAcked(true);
    }

    @Test
    void finishedEvaluationIsNotChanged() {
        assertThat(finish().status()).isEqualTo(200);
        assertThat(value("SELECT concat_ws('/', status, result, none_reason) FROM venfit.eval_run"))
                .isEqualTo("DONE/NONE/NO_CANDIDATE");
        assertThat(save(1014, body(1)).code()).isEqualTo("ACTION_NOT_ALLOWED");
        assertThat(save(start("RECOMMEND_MORE", EVAL), EVAL, 1014, body(1)).code())
                .isEqualTo("ACTION_NOT_ALLOWED");
        assertThat(count("eval_candidate")).isZero();
    }

    @Test
    void evaluationWithOnlyExcludedVendorsFinishesWithNone() {
        saved(1014, with("erpTradingStatus", "RESTRICTED"));
        assertThat(finish().status()).isEqualTo(200);
        assertThat(value("SELECT concat_ws('/', status, result, none_reason) FROM venfit.eval_run"))
                .isEqualTo("DONE/NONE");
        assertThat(
                        value(
                                "SELECT detail -> 'vendor_ids' FROM venfit.work_record WHERE kind = 'RECOMMEND_DONE'"))
                .isEqualTo("[]");
    }

    @Test
    void saveWaitsForTheFinishingRunAndIsRefused() throws Exception {
        CompletableFuture<Reply> late =
                tx.execute(status -> {
                    assertThat(finish().status()).isEqualTo(200);
                    return saveUntilBlocked(body(1));
                });
        assertThat(late.get(10, TimeUnit.SECONDS).code()).isEqualTo("ACTION_NOT_ALLOWED");
        assertThat(count("eval_candidate")).isZero();
    }

    /** 7201~7207과 1014를 1~8위로 저장하고 평가를 끝낸다. 1~5위는 첫 회차로 보인다. */
    private void finishWithEightVendors() {
        for (int rank = 1; rank <= 7; rank++) {
            saved(7200 + rank, body(rank));
        }
        saved(1014, body(8));
        assertThat(finish().status()).isEqualTo(200);
    }

    /** U-043 */
    private Reply next(String key, String evalRunId) {
        return write(NEXT, key, Map.of("evalRunId", evalRunId));
    }

    private Reply next() {
        return next(key(), EVAL);
    }

    private Reply endNext(Reply started, String body) {
        run =
                new ToolRun(
                        UUID.fromString(started.data().path("taskRunId").asString()),
                        "RECOMMEND_MORE",
                        "P20101");
        jdbc.sql(
                        "UPDATE venfit.task_run SET status = 'RUNNING', started_at = now() WHERE task_run_id = ?")
                .param(run.taskRunId())
                .update();
        return finish(body);
    }

    private void businessStatus(int id, String regNo, String status) {
        jdbc.sql("INSERT INTO common_mirror.business_status VALUES (?, 900000001, ?, ?, now())")
                .params(id, regNo, status)
                .update();
    }

    private String rounds() {
        return value(
                "SELECT string_agg(vendor_id || ':' || shown_round, ',' ORDER BY shown_round, rank, vendor_id) FROM venfit.eval_candidate WHERE shown_round IS NOT NULL");
    }

    private JsonNode shownRun() {
        return read(NEXT.replace("/next-page", "")).data().path("runs").get(0);
    }

    private void assertNoMore(Reply reply) {
        assertThat(reply.status()).isEqualTo(422);
        assertThat(reply.code()).isEqualTo("VALIDATION_FAILED");
        assertThat(reply.body().path("error").path("details"))
                .isEqualTo(json.readTree("[{\"field\":\"evalRunId\"}]"));
    }

    @Test
    void nextPageShowsTheNextFiveAndKeepsEarlierRoundsAndChoices() {
        finishWithEightVendors();
        jdbc.sql("UPDATE venfit.eval_candidate SET shown_round = NULL WHERE rank > 1").update();
        jdbc.sql("UPDATE venfit.eval_run SET fallback_ack_by = 'P20101', fallback_ack_at = now()")
                .update();
        select(7201);
        String earlier =
                "SELECT to_jsonb(c)::text || (SELECT jsonb_agg(to_jsonb(t))::text FROM venfit.rfq_vendor t) FROM venfit.eval_candidate c WHERE vendor_id = 7201";
        String before = value(earlier);

        var second = next();
        assertThat(second.status()).as(second.body().toString()).isEqualTo(202);
        assertThat(second.data().path("shownRound").asInt()).isEqualTo(2);
        assertThat(rounds()).isEqualTo("7201:1,7202:2,7203:2,7204:2,7205:2,7206:2");
        assertThat(value(earlier)).isEqualTo(before);
        assertAcked(true);
        assertThat(count("eval_run")).isEqualTo(1);
        assertThat(
                        value(
                                "SELECT concat_ws('/', start_kind, status, actor, payload) FROM venfit.task_run WHERE task = 'RECOMMEND_MORE'"))
                .isEqualTo(
                        "USER_ACTION/PENDING/P20101/{\"evalRunId\": \"%s\", \"shownRound\": 2}"
                                .formatted(EVAL));
        assertThat(shownRun().path("shownRounds").asInt()).isEqualTo(2);
        assertThat(shownRun().path("hasMore").asBoolean()).isTrue();

        assertThat(endNext(second, "{\"status\":\"DONE\"}").status()).isEqualTo(200);
        var third = next();
        assertThat(third.data().path("shownRound").asInt()).isEqualTo(3);
        assertThat(rounds()).endsWith("7206:2,7207:3,1014:3");
        assertThat(shownRun().path("hasMore").asBoolean()).isFalse();
        String last =
                value("SELECT eval_candidate_id FROM venfit.eval_candidate WHERE vendor_id = 1014");
        assertThat(choose(last).status()).isEqualTo(200);

        assertThat(endNext(third, "{\"status\":\"DONE\"}").status()).isEqualTo(200);
        assertNoMore(next());
        assertThat(shownRun().path("shownRounds").asInt()).isEqualTo(3);
        assertThat(count("task_run WHERE task = 'RECOMMEND_MORE'")).isEqualTo(2);
    }

    @Test
    void theSameKeyShowsOneNextPage() {
        finishWithEightVendors();
        String key = key();
        var both =
                Stream.of(1, 2)
                        .map(i -> CompletableFuture.supplyAsync(() -> next(key, EVAL)))
                        .toList();
        var first = both.getFirst().join();
        assertThat(first.status()).isEqualTo(202);
        assertThat(both.getLast().join().data()).isEqualTo(first.data());
        // 끝나고 품목행이 닫힌 뒤에 다시 보내도 처음 결과를 준다
        endNext(first, "{\"status\":\"DONE\"}");
        jdbc.sql("UPDATE venfit.purchase_request_line SET closed_at = now()").update();
        assertThat(next(key, EVAL).data()).isEqualTo(first.data());
        assertThat(next(key, UUID.randomUUID().toString()).code())
                .isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(next().code()).isEqualTo("LINE_CLOSED");
        assertThat(value("SELECT shown_rounds FROM venfit.eval_run")).isEqualTo("2");
        assertThat(count("task_run WHERE task = 'RECOMMEND_MORE'")).isEqualTo(1);
    }

    /** 에이전트에 넘기지 않아 앞선 작업이 대기나 보류로 남아도 다음 업체를 볼 수 있다. 동시에 눌러도 회차가 겹치지 않는다. */
    @Test
    void waitingNextPageTasksDoNotBlockTheNextRound() {
        finishWithEightVendors();
        jdbc.sql("UPDATE venfit.eval_candidate SET shown_round = NULL WHERE rank > 1").update();
        assertThat(next().status()).isEqualTo(202);
        jdbc.sql(
                        "UPDATE venfit.task_run SET status = 'STOPPED', stop_reason = 'BUYER_HOLD' WHERE task = 'RECOMMEND_MORE'")
                .update();
        assertThat(next().data().path("shownRound").asInt()).isEqualTo(3);
        assertThat(rounds()).isEqualTo("7201:1,7202:2,7203:2,7204:2,7205:2,7206:2,7207:3,1014:3");

        jdbc.sql("UPDATE venfit.eval_candidate SET shown_round = NULL WHERE rank > 1").update();
        jdbc.sql("UPDATE venfit.eval_run SET shown_rounds = 1").update();
        var both = Stream.of(1, 2).map(i -> CompletableFuture.supplyAsync(() -> next())).toList();
        assertThat(both.stream().map(f -> f.join().data().path("shownRound").asInt()).toList())
                .containsExactlyInAnyOrder(2, 3);
        assertThat(rounds()).isEqualTo("7201:1,7202:2,7203:2,7204:2,7205:2,7206:2,7207:3,1014:3");
    }

    @Test
    void nextPageSkipsVendorsWhoseBusinessStatusGotWorse() {
        finishWithEightVendors();
        businessStatus(9014, "0000072066", "폐업자");
        businessStatus(9015, "0000072014", "폐업자"); // 이미 보여 준 업체는 그대로 둔다
        jdbc.sql(
                        "DELETE FROM common_mirror.business_status WHERE registration_no = '0000072071'; DELETE FROM common_mirror.business_registration WHERE vendor_id = 7207")
                .update();
        assertThat(next().status()).isEqualTo(202);
        assertThat(rounds()).isEqualTo("7201:1,7202:1,7203:1,7204:1,7205:1,1014:2");
        assertThat(
                        value(
                                "SELECT string_agg(concat_ws('/', vendor_id, status, exclusion_reason, biz_status, rank), ',' ORDER BY vendor_id) FROM venfit.eval_candidate WHERE vendor_id IN (7206, 7207)"))
                .isEqualTo("7206/EXCLUDED/CLOSED/폐업자,7207/EXCLUDED/STATUS_UNKNOWN");
    }

    /** 거절해도 제외한 결과는 남아 더 볼 업체가 있다고 계속 안내하지 않는다. */
    @Test
    void nextPageIsRefusedWhenOnlyWorseVendorsAreLeft() {
        finishWithEightVendors();
        businessStatus(9014, "0000072066", "폐업자");
        businessStatus(9015, "0000072071", "휴업자");
        businessStatus(9016, "0000001014", "폐업자");
        assertThat(shownRun().path("hasMore").asBoolean()).isTrue();
        assertNoMore(next());
        assertThat(shownRun().path("hasMore").asBoolean()).isFalse();
        assertThat(shownRun().path("shownRounds").asInt()).isEqualTo(1);
        assertThat(shownRun().path("vendors")).hasSize(5);
        assertThat(count("task_run WHERE task = 'RECOMMEND_MORE'")).isZero();
    }

    /** 에이전트가 작업을 못 끝내도 보여 준 업체와 끝난 평가는 그대로고, 추천 실패로 알리지 않는다. */
    @ParameterizedTest
    @ValueSource(strings = {"FAILED", "STOPPED"})
    void unfinishedNextPageTaskKeepsTheShownVendors(String status) {
        finishWithEightVendors();
        var started = next();
        String evaluation = value("SELECT to_jsonb(e)::text FROM venfit.eval_run e");
        String shown = rounds();
        int notified = count("notification");
        int recorded = count("work_record WHERE kind = 'RECOMMEND_DONE'");
        var ended =
                endNext(
                        started,
                        "{\"status\":\"%s\",\"reason\":\"%s\"}"
                                .formatted(status, "STOPPED".equals(status) ? "TIME_LIMIT" : "오류"));
        assertThat(ended.status()).as(ended.body().toString()).isEqualTo(200);
        assertThat(value("SELECT status FROM venfit.task_run WHERE task = 'RECOMMEND_MORE'"))
                .isEqualTo(status);
        assertThat(value("SELECT to_jsonb(e)::text FROM venfit.eval_run e")).isEqualTo(evaluation);
        assertThat(rounds()).isEqualTo(shown).endsWith("7206:2,7207:2,1014:2");
        assertThat(count("notification")).isEqualTo(notified);
        assertThat(count("work_record WHERE kind = 'RECOMMEND_DONE'")).isEqualTo(recorded);
    }

    @Test
    void nextPageIsOnlyForTheBuyersOwnFinishedRecommendation() {
        finishWithEightVendors();
        assertThat(next(key(), UUID.randomUUID().toString()).status()).isEqualTo(404);
        assertThat(write(NEXT, key(), Map.of()).code()).isEqualTo("VALIDATION_FAILED");
        login("P99999", Role.BUYER);
        assertThat(next().status()).isEqualTo(404);
        login("P20101", Role.BUYER);
        assertThat(shownRun().path("hasMore").asBoolean()).isTrue();
        jdbc.sql("UPDATE venfit.eval_run SET status = 'RANKING'").update();
        assertThat(next().code()).isEqualTo("RECOMMENDATION_IN_PROGRESS");
        for (String status : List.of("FAILED", "STOPPED")) {
            jdbc.sql("UPDATE venfit.eval_run SET status = ?").param(status).update();
            assertNoMore(next());
            assertThat(shownRun().path("hasMore").asBoolean()).isFalse();
        }
        assertThat(count("eval_candidate WHERE shown_round = 1")).isEqualTo(5);
        assertThat(count("eval_candidate WHERE shown_round IS NULL AND status = 'RECOMMENDABLE'"))
                .isEqualTo(3);
        assertThat(count("task_run WHERE task = 'RECOMMEND_MORE'")).isZero();
    }

    /** 지금 트랜잭션이 잡은 잠금을 기다릴 때까지 다른 연결에서 저장한다. */
    private CompletableFuture<Reply> saveUntilBlocked(Object body) {
        var saving = CompletableFuture.supplyAsync(() -> save(1014, body));
        // 이 트랜잭션이 막고 있는 연결은 위의 저장뿐이다
        Instant deadline = Instant.now().plusSeconds(10);
        while (!jdbc.sql(
                        "SELECT EXISTS (SELECT 1 FROM pg_locks WHERE NOT granted AND pg_backend_pid() = ANY (pg_blocking_pids(pid)))")
                .query(Boolean.class)
                .single()) {
            assertThat(saving).isNotDone();
            assertThat(Instant.now()).isBefore(deadline);
            Thread.onSpinWait();
        }
        return saving;
    }

    private static final String DETAIL =
            "/api/v1/purchase-request-lines/" + LINE + "/recommendation/vendors/";

    /** U-041 */
    private JsonNode detail() {
        var reply = read(DETAIL + 1014);
        assertThat(reply.status()).as(reply.body().toString()).isEqualTo(200);
        return reply.data();
    }

    @Test
    void savedEvaluationIsReadBackAfterItsSourcesChange() {
        prepareScopes(7200);
        jdbc.sql(
                        "INSERT INTO common_mirror.product_spec VALUES (900000001, 7200, 900000001, '호칭', '8 mm', '범주', '{}', 7208)")
                .update();
        criteria(
                """
                [{"key": "SPEC_1", "source": "PR_EXTRA", "meta_code": "product_spec", "importance": "REQUIRED", "value": {"specName": "호칭", "value": 8, "unit": "mm"}},
                 {"key": "SPEC_2", "source": "PR_EXTRA", "metaCode": "", "meta_code": "product_spec", "importance": "REFERENCE", "value": {"specName": "재질", "categorical": "황동"}},
                 {"key": "CAPABILITY", "source": "BASE", "importance": "REFERENCE"},
                 {"key": "ZERO", "source": "BASE", "metaCode": "", "meta_code": "", "importance": "REFERENCE"}]
                """);
        var spec = judgment("SPEC_1", "MET", true);
        spec.put("evidenceIds", List.of("7208"));
        spec.put("appliesTo", Map.of("productModelRef", "listing_item:7200"));
        var body = with("judgments", List.of(spec, judgment("CAPABILITY", "UNKNOWN", false)));
        var match =
                json.readTree(
                        """
                        {"matchedSpecCount": 2, "totalSpecCount": 3, "matches": [
                          {"itemId": 7200, "rawName": " 핀 <A> & \\"B\\" ", "termId": "10000000-0000-4000-8000-000000000123"}
                        ]}
                        """);
        body.put("itemMatch", match);
        var reply = save(1014, body);
        assertThat(reply.status()).as(reply.body().toString()).isEqualTo(200);
        String candidate = reply.data().path("evalCandidateId").asString();
        assertThat(json.readTree(value("SELECT item_match::text FROM venfit.eval_candidate")))
                .isEqualTo(match);

        var saved = detail();
        assertThat(saved.path("evalCandidateId").asString()).isEqualTo(candidate);
        assertThat(saved.path("vendorNameAtEvaluation").asString())
                .isEqualTo(
                        value(
                                "SELECT vendor_name FROM common_mirror.vendor WHERE vendor_id = 1014"));
        assertThat(saved.path("bizStatus").asString()).isEqualTo("계속사업자");
        assertThat(saved.path("bizStatusAsOf").asString()).endsWith("Z");
        assertThat(saved.path("erpTradingStatus").asString()).isEqualTo("TRADABLE");
        assertThat(saved.path("isRefreshing").asBoolean()).isFalse();
        assertThat(saved.path("itemMatch"))
                .isEqualTo(
                        json.readTree(
                                """
                                {"internalName": "글라스 리프트 핀", "vendorRaw": " 핀 <A> & \\"B\\" ",
                                 "listingItemId": 7200, "termId": "10000000-0000-4000-8000-000000000123"}
                                """));
        assertThat(saved.path("specMatches"))
                .isEqualTo(
                        json.readTree(
                                """
                                [{"specName": "호칭", "requested": {"specName": "호칭", "value": 8, "unit": "mm"}, "vendorValue": {"rawValue": "8 mm"}, "result": "MATCH", "reviewRequired": false},
                                 {"specName": "재질", "requested": {"specName": "재질", "categorical": "황동"}, "vendorValue": null, "result": "UNKNOWN", "reviewRequired": true}]
                                """));
        assertThat(saved.path("unknownItems"))
                .isEqualTo(
                        json.readTree(
                                """
                                [{"criterionKey": "CAPABILITY", "reason": "NO_RESULT"}, {"criterionKey": "SPEC_2", "reason": "NOT_TRIED", "needed": "product_spec"}, {"criterionKey": "ZERO", "reason": "NOT_TRIED"}]
                                """));
        var judged = saved.at("/judgments/1");
        assertThat(judged.path("criterionKey").asString()).isEqualTo("SPEC_1");
        assertThat(judged.path("criterionSource").asString()).isEqualTo("PR_EXTRA");
        assertThat(judged.path("reason").asString()).isEqualTo("판정 사유");
        assertThat(judged.at("/appliesTo/productModelRef").asString())
                .isEqualTo("listing_item:7200");
        assertThat(judged.at("/evidences/0/evidenceId").asString()).isEqualTo("BASE:7208@101");
        assertThat(judged.at("/evidences/0/locator").asString()).isEqualTo("test");
        assertThat(judged.at("/evidences/0/capturedAt").asString()).endsWith("Z");
        assertThat(judged.at("/evidences/0").has("snippet")).isFalse();
        assertThat(saved.path("pastVsRfq"))
                .isEqualTo(
                        json.readTree(
                                "{\"past\": [], \"toConfirmByRfq\": [\"UNIT_PRICE\", \"DELIVERY_DATE\", \"AVAILABLE_QTY\"]}"));

        jdbc.sql(
                        """
                        UPDATE common_mirror.product_spec SET raw_value = '9 mm' WHERE product_spec_id = 900000001;
                        UPDATE common_mirror.evidence SET locator = '바뀐 위치', captured_at = now() + interval '1 day' WHERE evidence_id = 7208;
                        UPDATE common_mirror.business_status SET status_name = '폐업자' WHERE registration_no = '0000001014' AND evidence_id = 900000001;
                        UPDATE common_mirror.vendor SET vendor_name = '바뀐 업체명' WHERE vendor_id = 1014;
                        UPDATE common_mirror.listing_item SET raw_item_name = '바뀐 품목명' WHERE listing_item_id = 7200;
                        """)
                .update();
        bundle(102);
        assertThat(detail()).isEqualTo(saved);
    }

    @Test
    void savedItemWithoutATermOmitsTheTermId() {
        var items =
                Map.of(
                        "matchedSpecCount", 2,
                        "totalSpecCount", 3,
                        "matches", List.of(Map.of("itemId", 7200, "rawName", "핀")));
        saved(1014, with("itemMatch", items));
        assertThat(json.readTree(value("SELECT item_match::text FROM venfit.eval_candidate")))
                .isEqualTo(json.valueToTree(items));
        assertThat(detail().path("itemMatch"))
                .isEqualTo(
                        json.readTree(
                                "{\"internalName\": \"글라스 리프트 핀\", \"vendorRaw\": \"핀\", \"listingItemId\": 7200}"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{}",
                "{\"matches\":[]}",
                "{\"matches\":{\"0\":{\"itemId\":7200,\"rawName\":\"핀\"}}}",
                "{\"matches\":[7200]}",
                "{\"matches\":[{\"itemId\":7200}]}",
                "{\"matches\":[{\"itemId\":7200,\"rawName\":\"\"}]}",
                "{\"matches\":[{\"itemId\":7200,\"rawName\":\" \\t \"}]}"
            })
    void missingOrInvalidSavedItemIsOmitted(String snapshot) {
        saved(1014, body(1));
        jdbc.sql("UPDATE venfit.eval_candidate SET item_match = ?::jsonb").param(snapshot).update();
        assertThat(detail().path("itemMatch"))
                .isEqualTo(json.readTree("{\"internalName\": \"글라스 리프트 핀\"}"));
    }

    @Test
    void customersSnippetIsShownUntilTheObservationIsRevoked() {
        String until = LocalDate.now().plusDays(30).toString();
        assertThat(local(value("SELECT tenant_id FROM venfit.eval_run"), 1014, until))
                .isEqualTo(200);
        appliesTo = Map.of("siteRef", "7208");
        assertThat(
                        saveJudgment("MET", value("SELECT evidence_id FROM venfit.vendor_meta"))
                                .status())
                .isEqualTo(200);
        var saved = detail();
        assertThat(saved.at("/judgments/0/validUntil").asString()).isEqualTo(until);
        var evidence = saved.at("/judgments/0/evidences/0");
        assertThat(evidence.path("snippet").asString()).isEqualTo("발췌");
        assertThat(evidence.path("checkedAt").asString()).endsWith("Z");

        jdbc.sql(
                        "UPDATE venfit.vendor_meta SET value = '\"새 값\"', valid_until = NULL; UPDATE venfit.local_evidence SET snippet = '새 발췌'")
                .update();
        assertThat(detail()).isEqualTo(saved);

        jdbc.sql("UPDATE venfit.vendor_meta SET revoked_at = now()").update();
        ((ObjectNode) evidence).remove("snippet");
        assertThat(detail()).isEqualTo(saved);
    }

    /** metaCode가 없는 조건은 T-13이 근거로 인정한 자료의 유효기간을 보여 준다. 근거 하나에 30일 남은 cert와 10일 남은 other가 있다. */
    @ParameterizedTest
    @CsvSource({
        // 조건 키가 항목 코드가 아니면 자료 전부, 근거에 있는 항목 코드면 그 항목만
        "CAPABILITY, MET, 10",
        "cert, MET, 30",
        "cert, UNKNOWN, 30",
        // 미확인 판정은 같은 항목이 없으면 자료를 전부 본다
        "revenue, UNKNOWN, 10"
    })
    void validUntilFollowsTheItemsOfACriterionWithoutMetaCode(
            String key, String verdict, int days) {
        LocalDate today = LocalDate.now();
        local(value("SELECT tenant_id FROM venfit.eval_run"), 1014, today.plusDays(30).toString());
        jdbc.sql(
                        """
                        INSERT INTO venfit.vendor_meta (tenant_id, vendor_id, meta_code, value, site_ref, valid_until, evidence_id, meta_version, collection_origin)
                        SELECT tenant_id, vendor_id, 'other', value, site_ref, ?::date, evidence_id, meta_version, collection_origin FROM venfit.vendor_meta
                        """)
                .param(today.plusDays(10).toString())
                .update();
        appliesTo = Map.of("siteRef", "7208");
        var reply =
                saveJudgment(
                        key, verdict, value("SELECT DISTINCT evidence_id FROM venfit.vendor_meta"));
        assertThat(reply.status()).as(reply.body().toString()).isEqualTo(200);

        assertThat(detail().at("/judgments/0/validUntil").asString())
                .isEqualTo(today.plusDays(days).toString());
    }

    @Test
    void vendorNameIsTheOneOfTheEvidenceTheCurrentEvaluationUses() {
        String name = "SELECT vendor_name FROM common_mirror.vendor WHERE vendor_id = 1014";
        String first = value(name);
        saved(1014, body(1));
        assertThat(detail().path("vendorNameAtEvaluation").asString()).isEqualTo(first);

        String rename = "UPDATE common_mirror.vendor SET vendor_name = ? WHERE vendor_id = 1014";
        jdbc.sql(rename).param("바뀐 업체명").update();
        saved(1014, body(1));
        assertThat(detail().path("vendorNameAtEvaluation").asString()).isEqualTo("바뀐 업체명");

        // 처음 이름의 근거를 다시 쓰면, 더 나중에 저장했어도 지금 참조하지 않는 근거의 이름은 쓰지 않는다
        jdbc.sql(rename).param(first).update();
        saved(1014, body(1));
        assertThat(detail().path("vendorNameAtEvaluation").asString()).isEqualTo(first);
    }

    /** 근거 내용과 조건을 저장하지 않던 때의 평가. */
    @Test
    void olderEvaluationIsShownWithoutFillingInCurrentValues() {
        jdbc.sql(
                        """
                        WITH c AS (INSERT INTO venfit.eval_candidate (tenant_id, eval_run_id, vendor_id, is_existing_supplier, spec_match, status)
                                   SELECT tenant_id, eval_run_id, 1014, true, 'PENDING', 'ELIGIBLE' FROM venfit.eval_run RETURNING tenant_id, eval_candidate_id)
                        INSERT INTO venfit.eval_judgment (tenant_id, eval_candidate_id, criterion_key, round, verdict, judged_by, evidence_ids, is_final)
                        SELECT tenant_id, eval_candidate_id, 'cert', 'FIRST', 'MET', 'LLM', '{900000001}', true FROM c
                        """)
                .update();
        var old = detail();
        assertThat(old.at("/judgments/0/evidences"))
                .isEqualTo(json.readTree("[{\"evidenceId\": \"900000001\"}]"));
        assertThat(old.at("/judgments/0").has("validUntil")).isFalse();
        assertThat(old.path("bizStatus").isNull()).isTrue();
        assertThat(old.path("bizStatusAsOf").isNull()).isTrue();
        assertThat(old.path("specMatches").isEmpty()).isTrue();
        assertThat(old.path("unknownItems").isEmpty()).isTrue();
        assertThat(old.has("vendorNameAtEvaluation")).isFalse();
    }

    @Test
    void detailUsesTheLatestRunOfTheLineUnlessOneIsGiven() {
        saved(1014, body(1));
        String first = "?evalRunId=" + EVAL;
        assertThat(read(DETAIL + 1014 + first).data()).isEqualTo(detail());
        assertThat(read(DETAIL + 7201).status()).isEqualTo(404);
        assertThat(read(DETAIL + 1014 + "?evalRunId=" + UUID.randomUUID()).status()).isEqualTo(404);

        // 더 늦은 실행에서 평가하지 않은 업체는 앞 실행을 지정해야 보인다
        jdbc.sql(
                        """
                        INSERT INTO venfit.eval_run (tenant_id, purchase_request_line_id, trigger, request_key, status, criteria, created_at)
                        SELECT tenant_id, purchase_request_line_id, trigger, 'later', 'RANKING', '[]', created_at + interval '1 minute' FROM venfit.eval_run
                        """)
                .update();
        assertThat(read(DETAIL + 1014).status()).isEqualTo(404);
        assertThat(read(DETAIL + 1014 + first).status()).isEqualTo(200);

        // 다른 품목행의 실행
        jdbc.sql(
                        """
                        WITH o AS (INSERT INTO venfit.purchase_request_line (tenant_id, purchase_request_id, line_no, raw_text, line_status)
                                   SELECT tenant_id, purchase_request_id, 99, '다른 품목', 'REGISTERED' FROM venfit.purchase_request_line LIMIT 1 RETURNING purchase_request_line_id)
                        UPDATE venfit.eval_run SET purchase_request_line_id = o.purchase_request_line_id FROM o WHERE eval_run_id = ?::uuid
                        """)
                .param(EVAL)
                .update();
        assertThat(read(DETAIL + 1014 + first).status()).isEqualTo(404);
    }

    @Test
    void refreshingFollowsTheUnexpiredLockOfThisVendor() {
        saved(1014, body(1));
        try {
            jdbc.sql(
                            """
                            INSERT INTO venfit.vendor_refresh_lock (vendor_id, tenant_id, is_updating, lease_until)
                            SELECT 1014, tenant_id, true, now() + interval '5 minutes' FROM venfit.eval_run
                            """)
                    .update();
            assertThat(detail().path("isRefreshing").asBoolean()).isTrue();
            jdbc.sql(
                            "UPDATE venfit.vendor_refresh_lock SET lease_until = now() - interval '1 second'")
                    .update();
            assertThat(detail().path("isRefreshing").asBoolean()).isFalse();
        } finally {
            jdbc.sql("DELETE FROM venfit.vendor_refresh_lock").update();
        }
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "{\"status\": \"FOUND\", \"records\": [%s]} | 1",
                "[%s] | 1",
                "{\"status\": \"NONE\", \"records\": []} | 0",
                "{\"status\": \"LOOKUP_FAILED\"} | 0",
                "[%s, {\"date\": \"DAY\"}] | 0",
                "[%s, {\"other\": 1}] | 0",
                "[null] | 0",
                "\"text\" | 0"
            })
    void onlySavedTradesShapedLikeTheTradeHistoryAreShown(String snapshot, int expected) {
        saved(1014, body(1));
        String day = LocalDate.now().minusDays(30).toString();
        String trade =
                "{\"date\": \"DAY\", \"itemCode\": \"M1\", \"itemName\": \"핀\", \"qty\": \"2\", \"unitPrice\": \"10.00\", \"leadTimeDays\": 7, \"appliedAt\": \"DAY\"}";
        jdbc.sql("UPDATE venfit.eval_candidate SET trade_snapshot = ?::jsonb")
                .param(snapshot.replace("%s", trade).replace("DAY", day))
                .update();
        var past = detail().at("/pastVsRfq/past");
        assertThat(past).hasSize(expected);
        if (expected == 1) {
            assertThat(past.path(0)).isEqualTo(json.readTree(trade.replace("DAY", day)));
        }
    }
}
