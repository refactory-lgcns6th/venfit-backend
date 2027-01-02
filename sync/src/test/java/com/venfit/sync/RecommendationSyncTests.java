package com.venfit.sync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.venfit.sync.RecommendationPlan.Applied;
import com.venfit.sync.RecommendationPlan.Step;
import com.venfit.sync.RecommendationSync.Expressions;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

class RecommendationSyncTests {
    private static final String BASE = "graph/base-v2.dump";
    private static final String DELTA = "graph/delta-v3.cypher";
    private static final String SCHEMA = "schema/sample.json";
    private static final String VECTORS = "term_embedding/full-v7.parquet";
    private static final Applied VENDOR = new Applied(9, 4);
    private static final Applied GRAPH = new Applied(9, 3);
    private static final Applied INDEX = new Applied(9, 7);
    private static final Applied OLD_INDEX = new Applied(8, 6);

    @TempDir Path directory;
    private final UUID term = UUID.randomUUID();
    private final Map<String, Path> files = new HashMap<>();
    private final FakeStores stores = new FakeStores();
    private byte[] payload;

    @BeforeEach
    void prepare() throws Exception {
        // 덤프 복원은 Neo4j 초기화 컨테이너의 역할이다. 여기서는 불투명한 전송 바이트만 비교한다.
        files.put(BASE, Files.write(directory.resolve("base-v2.dump"), new byte[] {0, 1, 2}));
        files.put(
                DELTA,
                Files.writeString(directory.resolve("delta-v3.cypher"), "CREATE (:Fixture);\n"));
        files.put(
                SCHEMA,
                Files.writeString(
                        directory.resolve("sample.json"),
                        """
                        {"specType":"sample","graphSchemaVersionId":42,"nodes":[],"relations":[],"properties":[],"units":[]}
                        """));
        parquet("SELECT '" + term + "' term_id, [1,-2]::FLOAT[] vector");
    }

    private void parquet(String select) throws Exception {
        Path path = Files.createTempFile(directory, "vectors", ".parquet");
        try (var db = VendorTables.duckdb(directory);
                var copy = db.prepareStatement("COPY (" + select + ") TO ? (FORMAT parquet)")) {
            copy.setString(1, path.toString());
            copy.execute();
        }
        files.put(VECTORS, path);
        refreshHashes();
    }

    private void refreshHashes() {
        String json = RecommendationTests.PAYLOAD;
        for (var entry : files.entrySet()) {
            String prefix = "\"" + entry.getKey() + "\",\"sha256\":\"";
            json =
                    json.replace(
                            prefix + "b".repeat(64), prefix + CentralApi.sha256(entry.getValue()));
        }
        payload = json.getBytes(StandardCharsets.UTF_8);
    }

    private Step apply() {
        return RecommendationSync.apply(payload, files, stores, "fixture", 2);
    }

    @Test
    void appliesInOrderThenSkipsAllFiles() {
        assertThat(apply()).isEqualTo(Step.CURRENT);
        assertThat(stores.calls).containsExactly(BASE, DELTA, "schemas", "restart", "index");
        assertThat(stores.graph).isEqualTo(GRAPH);
        assertThat(stores.search).isEqualTo(INDEX);
        stores.calls.clear();
        files.clear();
        assertThat(apply()).isEqualTo(Step.CURRENT);
        assertThat(stores.calls).isEmpty();
    }

    @Test
    void appliesSchemaFromItsContentHashPathAndRejectsChangedBytes() throws Exception {
        Path schema = files.remove(SCHEMA);
        String key = "schema/sample/" + CentralApi.sha256(schema) + ".json";
        files.put(key, schema);
        payload =
                new String(payload, StandardCharsets.UTF_8)
                        .replace(SCHEMA, key)
                        .getBytes(StandardCharsets.UTF_8);

        String original = Files.readString(schema);
        Files.writeString(schema, "damaged");
        assertThatThrownBy(this::apply).hasMessageContaining("sha256");
        assertThat(stores.calls).isEmpty();

        Files.writeString(schema, original);
        assertThat(apply()).isEqualTo(Step.CURRENT);
        assertThat(stores.calls).containsExactly(BASE, DELTA, "schemas", "restart", "index");
    }

    @ParameterizedTest
    @ValueSource(strings = {DELTA, "schemas", "restart", "index"})
    void retriesFromFailure(String failure) {
        stores.fail = failure;
        assertThatThrownBy(this::apply).hasMessage("실패");
        assertThat(stores.search).isEqualTo(OLD_INDEX);
        assertThat(stores.graph).isEqualTo(failure.equals("index") ? GRAPH : new Applied(0, 0));
        stores.fail = null;
        stores.calls.clear();
        stores.hashes.keySet().forEach(files::remove);
        if (stores.schemaBundle == 9) {
            files.remove(SCHEMA);
        }
        assertThat(apply()).isEqualTo(Step.CURRENT);
        var order = List.of(BASE, DELTA, "schemas", "restart", "index");
        assertThat(stores.calls).isEqualTo(order.subList(order.indexOf(failure), order.size()));
        assertThat(stores.search).isEqualTo(INDEX);
    }

    @Test
    void waitsForGraphThenRetriesOnlyIndex() {
        stores.afterGraph = () -> stores.graph = new Applied(0, 0);
        assertThat(apply()).isEqualTo(Step.WAIT_FOR_GRAPH);
        assertThat(stores.calls).containsExactly(BASE, DELTA, "schemas", "restart");
        assertThat(stores.search).isEqualTo(OLD_INDEX);

        stores.calls.clear();
        stores.graph = GRAPH;
        stores.fail = "index";
        assertThatThrownBy(this::apply).hasMessage("실패");
        assertThat(stores.search).isEqualTo(OLD_INDEX);
        stores.fail = null;
        assertThat(apply()).isEqualTo(Step.CURRENT);
        assertThat(apply()).isEqualTo(Step.CURRENT);
        assertThat(stores.calls).containsExactly("index", "index");
    }

    @ParameterizedTest
    @ValueSource(strings = {"graph", "bundle", "schema", "vendor"})
    void rejectsMismatchedCheckpointsAfterGraphRequest(String changed) {
        stores.afterGraph =
                switch (changed) {
                    case "graph" -> () -> stores.graph = new Applied(9, 2);
                    case "bundle" -> () -> stores.graph = new Applied(10, 3);
                    case "schema" -> () -> stores.schemaBundle = 8;
                    case "vendor" -> () -> stores.vendor = new Applied(10, 5);
                    default -> throw new AssertionError(changed);
                };
        assertThatThrownBy(this::apply)
                .isInstanceOf(SyncException.class)
                .hasMessageContaining("판본");
        assertThat(stores.search).isEqualTo(OLD_INDEX);
        assertThat(stores.calls).doesNotContain("index");
    }

    @Test
    void unchangedGraphNeedsNoRestartAndCachedVectorStillGetsChecked() {
        stores.graph = new Applied(8, 3);
        stores.search = new Applied(8, 7);
        for (String key : List.of(BASE, DELTA)) {
            stores.hashes.put(key, CentralApi.sha256(files.remove(key)));
        }
        assertThat(apply()).isEqualTo(Step.CURRENT);
        assertThat(stores.calls).containsExactly("schemas", "graph", "index");
    }

    @ParameterizedTest
    @ValueSource(strings = {BASE, DELTA, SCHEMA, VECTORS})
    void hashMismatchPreventsAnyWrite(String key) throws Exception {
        Files.writeString(files.get(key), "damaged");
        assertThatThrownBy(this::apply).hasMessageContaining("sha256");
        assertThat(stores.calls).isEmpty();
    }

    @Test
    void rejectsWrongSnapshotOrConfiguration() {
        for (var snapshot :
                List.of(
                        new Expressions(new Applied(8, 4), 7, Set.of(term)),
                        new Expressions(VENDOR, 6, Set.of(term)))) {
            stores.expressions = snapshot;
            assertThatThrownBy(this::apply).hasMessageContaining("판본");
        }
        stores.expressions = new Expressions(VENDOR, 7, Set.of(term));
        assertThatThrownBy(() -> RecommendationSync.apply(payload, files, stores, "other", 2))
                .hasMessageContaining("모델");
        assertThatThrownBy(() -> RecommendationSync.apply(payload, files, stores, "fixture", 3))
                .hasMessageContaining("차원");
        assertThat(stores.calls).isEmpty();
        assertThat(stores.search).isEqualTo(OLD_INDEX);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "null", "{}", "{\"specType\":\"other\"}", "{} {}"})
    void rejectsInvalidSchemaEvenWithMatchingHash(String contents) throws Exception {
        Files.writeString(files.get(SCHEMA), contents);
        refreshHashes();
        assertThatThrownBy(this::apply)
                .isInstanceOf(SyncException.class)
                .hasMessageContaining("스키마");
        assertThat(stores.calls).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "null", "\"42\"", "42.0", "43", "18446744073709551658"})
    void rejectsUnlinkedSchemaBeforeWriting(String id) throws Exception {
        Path schema = files.get(SCHEMA);
        Files.writeString(
                schema,
                Files.readString(schema)
                        .replace(
                                "\"graphSchemaVersionId\":42,",
                                id.isEmpty() ? "" : "\"graphSchemaVersionId\":" + id + ","));
        refreshHashes();
        assertThatThrownBy(this::apply).hasMessageContaining("공개 판본");
        assertThat(stores.calls).isEmpty();
    }

    @Test
    void rejectsUnreadableParquetEvenWithMatchingHash() throws Exception {
        Files.writeString(files.get(VECTORS), "damaged");
        refreshHashes();
        assertThatThrownBy(this::apply)
                .isInstanceOf(SyncException.class)
                .hasMessageContaining("Parquet");
        assertThat(stores.calls).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "[1,2]::DOUBLE[] vector",
                "[1]::FLOAT[] vector",
                "[1,NULL]::FLOAT[] vector",
                "NULL::FLOAT[] vector",
                "[1,2]::INT[] vector",
                "[1,2]::FLOAT[] vector, 3 extra",
                "[1,2]::FLOAT[] other",
                "[1,2]::FLOAT[] vector FROM range(2)",
                "[1,2]::FLOAT[] vector WHERE false"
            })
    void rejectsInvalidParquetRows(String value) throws Exception {
        parquet("SELECT '" + term + "' term_id, " + value);
        assertThatThrownBy(this::apply).isInstanceOf(SyncException.class);
        assertThat(stores.calls).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"NaN", "Infinity", "-Infinity"})
    void rejectsNonFiniteFloats(String value) throws Exception {
        parquet("SELECT '" + term + "' term_id, ['" + value + "'::FLOAT,2::FLOAT] vector");
        assertThatThrownBy(this::apply).hasMessageContaining("유한");
        assertThat(stores.calls).isEmpty();
    }

    @Test
    void readsUuidColumnInReverseColumnOrder() throws Exception {
        parquet("SELECT [1,2]::FLOAT[] vector, '" + term + "'::UUID term_id");
        assertThat(apply()).isEqualTo(Step.CURRENT);
    }

    @Test
    void rejectsConflictingFileVersionsBeforeWrite() {
        for (String key : List.of(VECTORS, SCHEMA, BASE)) {
            String body = new String(payload, StandardCharsets.UTF_8).replace(key, key + ".wrong");
            assertThatThrownBy(() ->
                            RecommendationSync.apply(
                                    body.getBytes(StandardCharsets.UTF_8),
                                    files,
                                    stores,
                                    "fixture",
                                    2))
                    .hasMessageContaining("파일");
        }
        assertThat(stores.calls).isEmpty();
    }

    @Test
    void cannotClaimSuccessWhenSchemaCheckpointIsMissing() {
        stores.graph = GRAPH;
        stores.search = INDEX;
        assertThatThrownBy(this::apply).hasMessageContaining("스키마");
        assertThat(stores.calls).isEmpty();
    }

    @Test
    void rejectsUnknownAndMalformedIds() throws Exception {
        for (String raw : List.of(UUID.randomUUID().toString(), "a-b-c-d-e", "invalid")) {
            parquet("SELECT '" + raw + "' term_id, [1,2]::FLOAT[] vector");
            assertThatThrownBy(this::apply).isInstanceOf(SyncException.class);
        }
        assertThat(stores.calls).isEmpty();
    }

    private final class FakeStores implements RecommendationSync.Stores {
        final List<String> calls = new ArrayList<>();
        final Map<String, String> hashes = new HashMap<>();
        Applied vendor = VENDOR;
        Runnable afterGraph = () -> {};
        Applied graph = new Applied(0, 0);
        Applied search = OLD_INDEX;
        long schemaBundle;
        Expressions expressions = new Expressions(VENDOR, 7, Set.of(term));
        String fail;

        private void attempt(String name) {
            calls.add(name);
            if (name.equals(fail)) {
                throw new SyncException(SyncException.Side.LOCAL, "실패");
            }
        }

        public Applied aurora() {
            return vendor;
        }

        public Applied neo4j() {
            return graph;
        }

        public Applied search() {
            return search;
        }

        public long schemaBundle() {
            return schemaBundle;
        }

        public Set<Long> publishedSchemaIds(Applied vendor) {
            assertThat(vendor).isEqualTo(VENDOR);
            return Set.of(42L);
        }

        public Map<String, String> graphHashes() {
            return hashes;
        }

        public Expressions expressions() {
            return expressions;
        }

        public void copy(Manifest.Entry entry, Path path) {
            attempt(entry.key());
            hashes.put(entry.key(), CentralApi.sha256(path));
        }

        public void schemas(long bundle, Map<String, JsonNode> documents) {
            attempt("schemas");
            assertThat(documents).containsOnlyKeys("sample");
            schemaBundle = bundle;
        }

        public void graph(Applied target, byte[] bytes, boolean restart) {
            attempt(restart ? "restart" : "graph");
            assertThat(bytes).isEqualTo(payload);
            graph = target;
            afterGraph.run();
        }

        public void index(Applied target, Path path) {
            attempt("index");
            assertThat(path).isEqualTo(files.get(VECTORS));
            search = target;
        }
    }
}
