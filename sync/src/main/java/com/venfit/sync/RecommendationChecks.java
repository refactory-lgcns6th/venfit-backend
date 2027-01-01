package com.venfit.sync;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** 검증에 실패하면 외부 저장소 전환과 성공 판본 갱신 전에 중단한다. */
final class RecommendationChecks {

    private RecommendationChecks() {}

    static void file(String key, String digest) {
        if (key == null || key.isBlank() || digest == null || !digest.matches("[0-9a-f]{64}")) {
            throw SyncException.central("파일 키 또는 sha256 형식이 잘못됐다");
        }
    }

    static void schemas(List<Manifest.Schema> schemas) {
        Set<String> types = new HashSet<>();
        for (Manifest.Schema schema : schemas) {
            if (schema == null || schema.specType() == null || schema.specType().isBlank()) {
                throw SyncException.central("규격 종류가 없다");
            }
            file(schema.key(), schema.sha256());
            String type = schema.specType();
            String prefix = "schema/" + type;
            boolean legacy = schema.key().equals(prefix + ".json");
            boolean versioned =
                    !type.equals(".")
                            && !type.equals("..")
                            && schema.key().equals(prefix + "/" + schema.sha256() + ".json");
            if (type.contains("/")
                    || type.contains("\\")
                    || (!legacy && !versioned)
                    || !types.add(type)) {
                throw SyncException.central("규격 파일 키가 잘못됐거나 중복됐다");
            }
        }
    }

    static void graph(Manifest.Dataset graph) {
        Set<String> keys = new HashSet<>();
        Manifest.Entry full = graph.full();
        if (full.labels() == null || full.relationshipTypes() == null) {
            throw SyncException.central("그래프 라벨 또는 관계 종류 목록이 없다");
        }
        for (List<String> names : List.of(full.labels(), full.relationshipTypes())) {
            if (names.stream().anyMatch(name -> name == null || name.isBlank())) {
                throw SyncException.central("빈 그래프 라벨 또는 관계 종류가 있다");
            }
        }
        for (Manifest.Entry entry : graph.after(0)) {
            file(entry.key(), entry.sha256());
            String expected =
                    entry == full
                            ? "graph/base-v" + entry.version() + ".dump"
                            : "graph/delta-v" + entry.version() + ".cypher";
            if (!expected.equals(entry.key())
                    || !keys.add(entry.key())
                    || entry.nodeCount() == null
                    || entry.nodeCount() < 0
                    || entry.relationshipCount() == null
                    || entry.relationshipCount() < 0) {
                throw SyncException.central("그래프 파일명 또는 적용 후 건수가 잘못됐다");
            }
        }
    }

    // 새 파드가 빈 볼륨에서도 복원할 수 있게 적용 판본과 별도로 버킷 전체 체인을 확인한다.
    static List<Manifest.Entry> missingGraphFiles(
            Manifest.Dataset graph, Map<String, String> verifiedHashes) {
        List<Manifest.Entry> missing = new ArrayList<>();
        for (Manifest.Entry entry : graph.after(0)) {
            if (!verifiedHashes.containsKey(entry.key())) {
                missing.add(entry);
            } else if (!entry.sha256().equals(verifiedHashes.get(entry.key()))) {
                throw new SyncException(SyncException.Side.LOCAL, "기존 그래프 파일 해시가 다르다");
            }
        }
        return List.copyOf(missing);
    }

    static void schema(Manifest.Schema schema, JsonNode doc, Set<Long> publishedIds) {
        if (doc == null
                || !doc.isObject()
                || !doc.path("specType").isString()
                || !doc.path("specType").stringValue().equals(schema.specType())
                || schema.specType().isBlank()) {
            throw SyncException.central("스키마 문서의 규격 종류가 목록과 다르다");
        }
        JsonNode version = doc.path("graphSchemaVersionId");
        if (!version.isIntegralNumber()
                || !version.canConvertToLong()
                || !publishedIds.contains(version.longValue())) {
            throw SyncException.central("스키마가 공개 판본에 연결되지 않았다");
        }
        for (String field : List.of("nodes", "relations", "properties", "units")) {
            if (!doc.path(field).isArray()) {
                throw SyncException.central("스키마 배열이 없거나 형식이 다르다: " + field);
            }
        }
    }

    static void model(Manifest.Dataset embedding, String modelId, int dimension) {
        if (modelId == null || modelId.isBlank() || dimension <= 0) {
            throw new SyncException(SyncException.Side.LOCAL, "고객사 임베딩 설정이 없다");
        }
        if (!modelId.equals(embedding.modelId())
                || embedding.dimension() == null
                || embedding.dimension() != dimension) {
            throw SyncException.central("정의 임베딩 모델 또는 차원이 고객사 설정과 다르다");
        }
    }

    record Vector(UUID termId, float[] values) {}

    // 행마다 확인하고 벡터 전체를 메모리에 쌓지 않는다.
    static final class Vectors {
        private final Set<UUID> missing;
        private final int dimension;

        Vectors(Set<UUID> expected, int dimension) {
            if (dimension <= 0 || expected.isEmpty()) {
                throw new SyncException(SyncException.Side.LOCAL, "비교할 표현 또는 차원이 없다");
            }
            missing = new HashSet<>(expected);
            this.dimension = dimension;
        }

        void accept(Vector row) {
            if (row == null || row.termId() == null || !missing.remove(row.termId())) {
                throw SyncException.central("정의 벡터의 term_id가 중복되거나 표현과 다르다");
            }
            if (row.values() == null || row.values().length != dimension) {
                throw SyncException.central("정의 벡터의 실제 차원이 다르다");
            }
            for (float value : row.values()) {
                if (!Float.isFinite(value)) {
                    throw SyncException.central("정의 벡터에 유한하지 않은 값이 있다");
                }
            }
        }

        void finish() {
            if (!missing.isEmpty()) {
                throw SyncException.central("정의 벡터가 누락됐다");
            }
        }
    }
}
