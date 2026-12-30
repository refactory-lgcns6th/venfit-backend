package com.venfit.sync;

import com.venfit.sync.RecommendationPlan.Applied;
import com.venfit.sync.RecommendationPlan.Step;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** E-11의 업체 반영 이후 단계. 실행 주체와 저장 방식은 정하지 않는다. */
final class RecommendationSync {
    private static final JsonMapper JSON =
            JsonMapper.builder()
                    .enable(
                            DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                            DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .build();

    private RecommendationSync() {}

    // 표현을 읽은 업체 판본과 대조가 끝난 임베딩 판본. 두 데이터셋의 번호는 서로 독립이다.
    record Expressions(Applied vendor, long embeddingVersion, Set<UUID> terms) {}

    // 단계별 전환과 성공 판본 기록은 함께 끝나야 한다. 실패 시 기존 정상본을 유지한다.
    interface Stores {
        Applied aurora();

        // 재시작 요청이 아니라 실제 복원이 끝난 판본만 반환한다.
        Applied neo4j();

        Applied search();

        long schemaBundle();

        Set<Long> publishedSchemaIds(Applied vendor);

        Map<String, String> graphHashes();

        Expressions expressions();

        void copy(Manifest.Entry entry, Path path);

        void schemas(long bundle, Map<String, JsonNode> documents);

        // 같은 대상의 진행 중인 요청은 중복 실행하지 않는다.
        void graph(Applied target, byte[] verifiedPayload, boolean restart);

        void index(Applied target, Path parquet);
    }

    // Manifest.verify가 돌려준 원문과 실행 전용 디렉터리의 로컬 파일만 받는다.
    static Step apply(
            byte[] verifiedPayload,
            Map<String, Path> files,
            Stores stores,
            String model,
            int dimension) {
        Manifest manifest = Manifest.parse(verifiedPayload);
        long bundle = manifest.bundleVersion();
        Applied vendor = stores.aurora();
        Applied graph = stores.neo4j();
        Applied search = stores.search();
        var plan = RecommendationPlan.next(manifest, vendor, graph, search, model, dimension);
        long schemaBundle = stores.schemaBundle();
        if (schemaBundle > bundle || (graph.bundle() == bundle && schemaBundle != bundle)) {
            throw new SyncException(SyncException.Side.LOCAL, "규격 스키마와 그래프의 적용 판본이 맞지 않는다");
        }
        if (plan.next() != Step.GRAPH_SYNC && plan.next() != Step.ES_REINDEX) {
            return plan.next();
        }

        // 파일 무결성과 표현 대조는 쓰기 전에 마친다. 재시도 때 이미 끝난 파일은 요구하지 않는다.
        var graphData = manifest.datasets().get("graph");
        Applied graphTarget = new Applied(bundle, graphData.latest());
        var embedding = manifest.datasets().get("term_embedding").full();
        Path parquet = null;
        if (search.bundle() != bundle) {
            Expressions expressions = stores.expressions();
            if (!vendor.equals(expressions.vendor())
                    || expressions.embeddingVersion() != embedding.version()) {
                throw new SyncException(SyncException.Side.LOCAL, "표현과 벡터의 판본이 다르다");
            }
            parquet = checked(files, embedding.key(), embedding.sha256());
            EmbeddingParquet.check(parquet, expressions.terms(), dimension);
        }
        if (plan.next() == Step.GRAPH_SYNC) {
            var missing = RecommendationChecks.missingGraphFiles(graphData, stores.graphHashes());
            for (var entry : missing) {
                checked(files, entry.key(), entry.sha256());
            }
            Map<String, JsonNode> documents = new LinkedHashMap<>();
            if (schemaBundle != bundle) {
                Set<Long> publishedIds = stores.publishedSchemaIds(vendor);
                for (var schema : manifest.schemas()) {
                    Path file = checked(files, schema.key(), schema.sha256());
                    try {
                        JsonNode doc = JSON.readTree(file.toFile());
                        RecommendationChecks.schema(schema, doc, publishedIds);
                        documents.put(schema.specType(), doc);
                    } catch (JacksonException e) {
                        throw SyncException.central("규격 스키마 JSON을 읽을 수 없다");
                    }
                }
            }
            for (var entry : missing) {
                stores.copy(entry, files.get(entry.key()));
            }
            if (!documents.isEmpty()) {
                stores.schemas(bundle, documents);
            }
            stores.graph(graphTarget, verifiedPayload, !plan.datasetFiles().isEmpty());
        }
        // graph-sync가 요청만 접수하고 돌아올 수 있어 색인 전환 직전에 판본을 다시 확인한다.
        if (!vendor.equals(stores.aurora()) || stores.schemaBundle() != bundle) {
            throw new SyncException(SyncException.Side.LOCAL, "업체 또는 규격 스키마의 적용 판본이 바뀌었다");
        }
        Applied confirmed = stores.neo4j();
        if (!graphTarget.equals(confirmed)) {
            if (graph.equals(confirmed)) {
                return Step.WAIT_FOR_GRAPH;
            }
            throw new SyncException(SyncException.Side.LOCAL, "Neo4j 적용 판본이 목표와 다르다");
        }
        if (parquet != null) {
            stores.index(new Applied(bundle, embedding.version()), parquet);
        }
        return Step.CURRENT;
    }

    private static Path checked(Map<String, Path> files, String key, String hash) {
        Path file = files.get(key);
        if (file == null || !Files.isRegularFile(file)) {
            throw new SyncException(SyncException.Side.LOCAL, "동기화 파일이 없다");
        }
        if (!hash.equals(CentralApi.sha256(file))) {
            throw SyncException.central("동기화 파일의 sha256이 배포 목록과 다르다");
        }
        return file;
    }
}
