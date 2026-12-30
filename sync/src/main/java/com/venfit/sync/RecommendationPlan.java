package com.venfit.sync;

import java.util.List;

/** 서명 확인과 Manifest.parse 이후에 호출한다. 호출자는 저장소 적용 성공 후에만 판본을 기록한다. */
record RecommendationPlan(Step next, List<Manifest.Entry> datasetFiles) {

    // 내부 판단용이다. task_run이나 API 상태값으로 저장하지 않는다.
    enum Step {
        NO_INPUT,
        INCOMPLETE,
        WAIT_FOR_AURORA,
        GRAPH_SYNC,
        WAIT_FOR_GRAPH,
        ES_REINDEX,
        CURRENT
    }

    record Applied(long bundle, long dataset) {
        Applied {
            if (bundle < 0 || dataset < 0) {
                throw new IllegalArgumentException("음수 판본");
            }
        }
    }

    static RecommendationPlan next(
            Manifest manifest,
            Applied aurora,
            Applied neo4j,
            Applied elasticsearch,
            String modelId,
            int dimension) {
        long target = manifest.bundleVersion();
        Manifest.Dataset vendor = manifest.datasets().get("vendor");
        Manifest.Dataset graph = manifest.datasets().get("graph");
        Manifest.Dataset embedding = manifest.datasets().get("term_embedding");
        if (vendor == null) {
            throw SyncException.central("업체 데이터가 없다");
        }
        checkVersion(target, vendor, aurora);
        checkVersion(target, graph, neo4j);
        checkVersion(target, embedding, elasticsearch);
        if (aurora.bundle() != target) {
            return new RecommendationPlan(Step.WAIT_FOR_AURORA, List.of());
        }
        boolean noSchemas = manifest.schemas() == null || manifest.schemas().isEmpty();
        if (graph == null && embedding == null && noSchemas) {
            return new RecommendationPlan(Step.NO_INPUT, List.of());
        }
        // 일부 자산만 발행한 묶음의 처리는 합의 전까지 보류한다.
        if (graph == null || embedding == null || noSchemas) {
            return new RecommendationPlan(Step.INCOMPLETE, List.of());
        }
        if (elasticsearch.bundle() != target) {
            RecommendationChecks.model(embedding, modelId, dimension);
            if (!embedding.deltas().isEmpty()) {
                throw SyncException.central("정의 임베딩은 전체본만 지원한다");
            }
            Manifest.Entry full = embedding.full();
            RecommendationChecks.file(full.key(), full.sha256());
            if (!full.key().equals("term_embedding/full-v" + full.version() + ".parquet")) {
                throw SyncException.central("정의 임베딩 파일명과 판본이 다르다");
            }
        }
        if (neo4j.bundle() != target) {
            RecommendationChecks.graph(graph, manifest.schemas());
            return new RecommendationPlan(
                    Step.GRAPH_SYNC, List.copyOf(graph.after(neo4j.dataset())));
        }
        if (elasticsearch.bundle() != target) {
            return new RecommendationPlan(
                    Step.ES_REINDEX, List.copyOf(embedding.after(elasticsearch.dataset())));
        }
        return new RecommendationPlan(Step.CURRENT, List.of());
    }

    private static void checkVersion(long target, Manifest.Dataset dataset, Applied applied) {
        if (applied.bundle() > target
                || (dataset != null && dataset.latest() < applied.dataset())) {
            throw SyncException.central("이미 적용한 판본보다 이전이다");
        }
        if (dataset != null
                && applied.bundle() == target
                && applied.dataset() != dataset.latest()) {
            throw SyncException.central("같은 묶음의 데이터셋 판본이 다르다");
        }
    }
}
