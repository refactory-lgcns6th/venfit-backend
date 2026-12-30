package com.venfit.backend.purchase;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.rfq.RfqApiTest;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

/** U-040·T-28의 앞선 실행과 조건의 metaCode, U-022의 최신 1건. */
class RecommendationRunsTests extends RfqApiTest {

    private static final String SEEDED = "10000000-0000-4000-8000-000000000021";
    private static final String PATH = "/api/v1/purchase-request-lines/" + LINE + "/recommendation";
    private static final String TOOL =
            "/tools/v1/purchase-request-lines/" + LINE + "/recommendation";

    @ParameterizedTest
    @CsvSource({"DONE, RECOMMENDED", "DONE, NONE", "RANKING,", "FAILED,"})
    void theLatestRunIsFollowedByTheLastRunThatProducedAResult(String status, String result) {
        String latest = insertRun(1, status, result);
        assertThat(ids(PATH)).containsExactly(latest, SEEDED);
        assertThat(ids(TOOL)).containsExactly(latest, SEEDED);
    }

    @ParameterizedTest
    @CsvSource({"FAILED,", "STOPPED,", "DONE, LOOKUP_FAILED", "RANKING,"})
    void earlierRunsWithoutAResultAreSkipped(String status, String result) {
        insertRun(1, status, result);
        String latest = insertRun(2, "DONE", "RECOMMENDED");
        assertThat(ids(PATH)).containsExactly(latest, SEEDED);

        jdbc.sql("UPDATE venfit.eval_run SET status = 'FAILED' WHERE eval_run_id = ?::uuid")
                .param(SEEDED)
                .update();
        assertThat(ids(PATH)).containsExactly(latest);
    }

    @Test
    void runsOfTheSameTimeAreOrderedById() {
        String same = insertRun(0, "DONE", "RECOMMENDED");
        var expected =
                List.of(same, SEEDED).stream().sorted(java.util.Comparator.reverseOrder()).toList();
        assertThat(ids(PATH)).isEqualTo(expected);
    }

    @Test
    void eachRunKeepsItsOwnValuesAndAChosenRunComesAlone() {
        jdbc.sql("UPDATE venfit.eval_run SET mirror_version = 3").update();
        String latest = insertRun(1, "DONE", "NONE");
        jdbc.sql(
                        "UPDATE venfit.eval_run SET mirror_version = 4, criteria = '[{\"criterionKey\": \"new\"}]' WHERE eval_run_id = ?::uuid")
                .param(latest)
                .update();

        var data = read(PATH).data();
        assertThat(data.path("mirrorVersion").asLong()).isEqualTo(4);
        JsonNode first = data.path("runs").get(0);
        JsonNode second = data.path("runs").get(1);
        assertThat(first.path("criteria").findValuesAsString("criterionKey"))
                .containsExactly("new");
        assertThat(first.path("vendors").isEmpty()).isTrue();
        assertThat(second.path("criteria").findValuesAsString("criterionKey"))
                .doesNotContain("new");
        assertThat(second.path("vendors").isEmpty()).isFalse();

        var chosen = read(PATH + "?evalRunId=" + SEEDED).data();
        assertThat(chosen.path("runs").findValuesAsString("evalRunId")).containsExactly(SEEDED);
        assertThat(chosen.path("mirrorVersion").asLong()).isEqualTo(3);
        assertThat(read(PATH + "?evalRunId=" + UUID.randomUUID()).status()).isEqualTo(404);

        var detail = read("/api/v1/purchase-request-lines/" + LINE).data();
        assertThat(detail.path("recommendation").path("runs").findValuesAsString("evalRunId"))
                .containsExactly(latest);
    }

    @Test
    void criteriaCarryTheMetaCodeOnlyWhenTheyHaveOne() {
        jdbc.sql("UPDATE venfit.eval_run SET criteria = ?::jsonb")
                .param(
                        """
                        [{"criterionKey": "a", "metaCode": "revenue"}, {"key": "b", "meta_code": "revenue"},
                         {"criterionKey": "c", "metaCode": ""}, {"criterionKey": "d"}]
                        """)
                .update();
        var criteria = read(PATH).data().path("runs").get(0).path("criteria");
        assertThat(criteria.get(0).path("metaCode").asString()).isEqualTo("revenue");
        assertThat(criteria.get(1).path("metaCode").asString()).isEqualTo("revenue");
        assertThat(criteria.get(2).has("metaCode")).isFalse();
        assertThat(criteria.get(3).has("metaCode")).isFalse();
    }

    /** 처음 실행에서 minutes분 뒤에 만든 같은 품목행의 실행. */
    private String insertRun(int minutes, String status, String result) {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.eval_run (tenant_id, purchase_request_line_id, trigger, request_key, status, criteria, result, created_at)
                        SELECT tenant_id, purchase_request_line_id, 'ADDED_CONDITION', gen_random_uuid()::text, ?, '[]', ?, created_at + make_interval(mins => ?)
                        FROM venfit.eval_run WHERE eval_run_id = ?::uuid
                        RETURNING eval_run_id::text
                        """)
                .params(status, result, minutes, SEEDED)
                .query(String.class)
                .single();
    }

    private List<String> ids(String path) {
        return read(path).data().path("runs").findValuesAsString("evalRunId");
    }
}
