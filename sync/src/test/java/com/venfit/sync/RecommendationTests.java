package com.venfit.sync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.venfit.sync.RecommendationChecks.Vector;
import com.venfit.sync.RecommendationPlan.Applied;
import com.venfit.sync.RecommendationPlan.Step;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

class RecommendationTests {
    static final String PAYLOAD =
            """
            {"bundle_version":9,"created_at":"2026-12-26T00:00:00Z",
             "schemas":[{"spec_type":"sample","key":"schema/sample.json","sha256":"HASH"}],
             "datasets":{
               "vendor":{"full":{"version":4,"key":"vendor/full-v4.tar","sha256":"HASH"},"deltas":[]},
               "graph":{"full":{"version":2,"key":"graph/base-v2.dump","sha256":"HASH",
                         "labels":["Fixture"],"relationship_types":[],"node_count":2,"relationship_count":0},
                        "deltas":[{"version":3,"key":"graph/delta-v3.cypher","sha256":"HASH",
                                   "node_count":3,"relationship_count":0}]},
               "term_embedding":{"model_id":"fixture","dimension":2,
                         "full":{"version":7,"key":"term_embedding/full-v7.parquet","sha256":"HASH"},
                         "deltas":[]}}}
            """
                    .replace("HASH", "b".repeat(64));

    private static final Applied EMPTY = new Applied(0, 0);
    private static final Applied AURORA = new Applied(9, 4);
    private static final Applied GRAPH = new Applied(9, 3);
    private static final Applied SEARCH = new Applied(9, 7);

    private static Manifest parse(String body) {
        return Manifest.parse(body.getBytes(StandardCharsets.UTF_8));
    }

    private static RecommendationPlan next(Manifest m, Applied graph, Applied es) {
        return RecommendationPlan.next(m, AURORA, graph, es, "fixture", 2);
    }

    @Test
    void rejectsBadSchemaPathsAndDuplicateTypesWhenReadingTheManifest() {
        String digest = "b".repeat(64);
        String versioned = "schema/sample/" + digest + ".json";
        for (String bad :
                List.of(
                        PAYLOAD.replace(
                                "schema/sample.json", "schema/sample/" + "a".repeat(64) + ".json"),
                        PAYLOAD.replace("schema/sample.json", "schema/other/" + digest + ".json"),
                        PAYLOAD.replace("\"sample\"", "\"..\"")
                                .replace("schema/sample.json", "schema/../" + digest + ".json"),
                        PAYLOAD.replace(
                                "\"schemas\":[",
                                "\"schemas\":[{\"spec_type\":\"sample\",\"key\":\""
                                        + versioned
                                        + "\",\"sha256\":\""
                                        + digest
                                        + "\"},"))) {
            assertThatThrownBy(() -> parse(bad)).hasMessageContaining("규격 파일 키");
        }
    }

    @Test
    void waitsForAurora() {
        assertThat(
                        RecommendationPlan.next(parse(PAYLOAD), EMPTY, EMPTY, EMPTY, "fixture", 2)
                                .next())
                .isEqualTo(Step.WAIT_FOR_AURORA);
    }

    @Test
    void vendorOnlyDoesNotDeclareSuccessForAbsentAssets() {
        Manifest m = parse(PAYLOAD);
        var justVendor = Map.of("vendor", m.datasets().get("vendor"));
        var current = new Manifest(9, m.createdAt(), justVendor, List.of());
        assertThat(next(current, EMPTY, EMPTY).next()).isEqualTo(Step.NO_INPUT);
        var partial = new Manifest(9, m.createdAt(), m.datasets(), List.of());
        assertThat(next(partial, EMPTY, EMPTY).next()).isEqualTo(Step.INCOMPLETE);
    }

    @Test
    void selectsFullAndOrderedDeltasOrOnlyMissingDelta() {
        Manifest m = parse(PAYLOAD);
        var first = next(m, EMPTY, EMPTY);
        assertThat(first.next()).isEqualTo(Step.GRAPH_SYNC);
        assertThat(first.datasetFiles())
                .extracting(Manifest.Entry::version)
                .containsExactly(2L, 3L);
        assertThat(next(m, new Applied(8, 2), EMPTY).datasetFiles())
                .extracting(Manifest.Entry::key)
                .containsExactly("graph/delta-v3.cypher");
    }

    @Test
    void aNewVolumeNeedsTheWholeChainEvenAfterSuccessfulRollout() {
        Manifest.Dataset graph = parse(PAYLOAD).datasets().get("graph");
        var delta = graph.deltas().getFirst();
        assertThat(
                        RecommendationChecks.missingGraphFiles(
                                graph, Map.of(delta.key(), delta.sha256())))
                .containsExactly(graph.full());
        assertThat(RecommendationChecks.missingGraphFiles(graph, Map.of()))
                .containsExactly(graph.full(), delta);
    }

    @Test
    void neverOverwritesConflictingGraphFiles() {
        Manifest.Dataset graph = parse(PAYLOAD).datasets().get("graph");
        assertThatThrownBy(() ->
                        RecommendationChecks.missingGraphFiles(
                                graph, Map.of(graph.full().key(), "c".repeat(64))))
                .hasMessageContaining("해시");
    }

    @Test
    void failedSearchRetriesOnlySearchAndNeverRepeatsCompletedWork() {
        Manifest m = parse(PAYLOAD);
        var retry = next(m, GRAPH, new Applied(8, 6));
        assertThat(retry.next()).isEqualTo(Step.ES_REINDEX);
        assertThat(retry.datasetFiles()).extracting(Manifest.Entry::version).containsExactly(7L);
        assertThat(next(m, GRAPH, SEARCH).next()).isEqualTo(Step.CURRENT);
    }

    @Test
    void unchangedEmbeddingStillRequiresCheckingNewVendorBundle() {
        var plan = next(parse(PAYLOAD), GRAPH, new Applied(8, 7));
        assertThat(plan.next()).isEqualTo(Step.ES_REINDEX);
        assertThat(plan.datasetFiles()).isEmpty();
    }

    @Test
    void rejectsOldBundleDatasetAndSameBundleConflict() {
        for (Applied state : List.of(new Applied(10, 3), new Applied(8, 4), new Applied(9, 2))) {
            assertThatThrownBy(() -> next(parse(PAYLOAD), state, EMPTY))
                    .isInstanceOf(SyncException.class);
        }
    }

    @Test
    void rejectsWrongModelOrDimensionBeforeSelectingSearchFiles() {
        Manifest m = parse(PAYLOAD);
        assertThatThrownBy(() -> RecommendationPlan.next(m, AURORA, GRAPH, EMPTY, "other", 2))
                .hasMessageContaining("모델");
        assertThatThrownBy(() -> RecommendationPlan.next(m, AURORA, GRAPH, EMPTY, "fixture", 3))
                .hasMessageContaining("차원");
    }

    @Test
    void rejectsBadGraphSequenceCountsAndFileMetadata() {
        for (String broken :
                List.of(
                        PAYLOAD.replace("\"version\":3", "\"version\":5"),
                        PAYLOAD.replace("\"node_count\":3", "\"node_count\":-1"),
                        PAYLOAD.replace("base-v2", "base-v9"),
                        PAYLOAD.replace("b".repeat(64), "bad"))) {
            assertThatThrownBy(() -> next(parse(broken), EMPTY, EMPTY))
                    .isInstanceOf(SyncException.class);
        }
    }

    @Test
    void rejectsCoercedAndDuplicateNumbers() {
        for (String broken :
                List.of(
                        PAYLOAD.replace("\"dimension\":2", "\"dimension\":2.9"),
                        PAYLOAD.replace("\"version\":7", "\"version\":7.9"),
                        PAYLOAD.replace("\"node_count\":2", "\"node_count\":-0.2"),
                        PAYLOAD.replace("\"dimension\":2", "\"dimension\":\"2\""),
                        PAYLOAD.replace("\"dimension\":2", "\"dimension\":9,\"dimension\":2"))) {
            assertThatThrownBy(() -> parse(broken)).isInstanceOf(SyncException.class);
        }
    }

    @Test
    void rejectsEmbeddingDeltas() {
        String bad = PAYLOAD.replace("\"deltas\":[]}}}", "\"deltas\":[{\"version\":8}]}}}");
        assertThatThrownBy(() -> next(parse(bad), GRAPH, EMPTY)).hasMessageContaining("전체본");
    }

    @ParameterizedTest
    @ValueSource(strings = {"nodes", "relations", "properties", "units"})
    void checksSchemaFields(String field) {
        var schema = parse(PAYLOAD).schemas().getFirst();
        var doc = JsonMapper.builder().build().createObjectNode();
        doc.put("specType", "sample");
        doc.put("graphSchemaVersionId", 42);
        var published = Set.of(42L);
        for (String name : List.of("nodes", "relations", "properties", "units")) {
            doc.putArray(name);
        }
        RecommendationChecks.schema(schema, doc, published);
        doc.put("specType", "different");
        assertThatThrownBy(() -> RecommendationChecks.schema(schema, doc, published))
                .hasMessageContaining("종류");
        doc.put("specType", "sample");
        doc.remove(field);
        assertThatThrownBy(() -> RecommendationChecks.schema(schema, doc, published))
                .hasMessageContaining(field);
    }

    @Test
    void matchesEveryTermOnceAndChecksActualVectors() {
        UUID id = UUID.randomUUID();
        var ids = Set.of(id);
        Vector good = new Vector(id, new float[] {1, 2});
        checkVectors(ids, List.of(good));
        for (List<Vector> bad :
                List.of(
                        List.<Vector>of(),
                        List.of(good, good),
                        List.of(new Vector(UUID.randomUUID(), good.values())),
                        List.of(new Vector(id, new float[] {1})),
                        List.of(new Vector(id, new float[] {1, Float.NaN})))) {
            assertThatThrownBy(() -> checkVectors(ids, bad)).isInstanceOf(SyncException.class);
        }
    }

    private static void checkVectors(Set<UUID> ids, List<Vector> rows) {
        var checks = new RecommendationChecks.Vectors(ids, 2);
        rows.forEach(checks::accept);
        checks.finish();
    }
}
