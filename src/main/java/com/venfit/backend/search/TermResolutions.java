package com.venfit.backend.search;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** T-01: 입력 표현과 문맥을 임베딩해 유사도순으로 중앙 표현 후보를 조회한다. 원문은 로그에 남기지 않는다. */
@Service
class TermResolutions {

    private static final Logger log = LoggerFactory.getLogger(TermResolutions.class);
    private static final int DEFAULT_LIMIT = 10;
    private static final int MAX_LIMIT = 50;
    private static final int MAX_TEXT_LENGTH = 4000;
    private static final Set<String> EXPRESSION_TYPES =
            Set.of("category", "item", "spec_name", "spec_value");
    static final String TERM_ID = "term_id";
    static final String VECTOR = "vector";

    record Request(String text, String context, String expressionType, Integer limit) {}

    record Candidate(
            UUID termId, String rawText, String expressionType, String definition, double score) {}

    record Resolved(Long bundleVersion, List<Candidate> candidates) {}

    private record MirrorMeta(Long bundleVersion, String modelId, Integer dimension) {}

    private record ExpressionRow(
            UUID termId, String rawText, String expressionType, String definition) {}

    private final TermEmbeddings embeddings;
    private final SearchClient search;
    private final JdbcClient jdbc;
    private final Access access;
    private final JsonMapper json;
    private final String index;

    TermResolutions(
            TermEmbeddings embeddings,
            SearchClient search,
            JdbcClient jdbc,
            Access access,
            JsonMapper json,
            @Value("${venfit.term.search-index:venfit-term-embedding}") String index) {
        this.embeddings = embeddings;
        this.search = search;
        this.jdbc = jdbc;
        this.access = access;
        this.json = json;
        this.index = index;
    }

    Resolved resolve(Request req) {
        if (req == null
                || !StringUtils.hasText(req.text())
                || req.text().indexOf('\0') >= 0
                || req.text().length() > MAX_TEXT_LENGTH) {
            throw invalid("text");
        }
        if (req.context() != null
                && (req.context().indexOf('\0') >= 0 || req.context().length() > MAX_TEXT_LENGTH)) {
            throw invalid("context");
        }
        String type = null;
        if (req.expressionType() != null) {
            type = req.expressionType().trim();
            if (!EXPRESSION_TYPES.contains(type)) {
                throw invalid("expressionType");
            }
        }
        int limit = req.limit() == null ? DEFAULT_LIMIT : req.limit();
        if (limit < 1 || limit > MAX_LIMIT) {
            throw invalid("limit");
        }

        if (!embeddings.configured()) {
            throw unavailable("임베딩 모델 미설정");
        }
        MirrorMeta meta = mirrorMeta();
        if (meta.modelId() != null && !meta.modelId().equals(embeddings.modelId())
                || meta.dimension() != null && meta.dimension() != embeddings.dimension()) {
            throw new ApiException(
                    ErrorCode.EMBEDDING_MODEL_MISMATCH, "임베딩 모델 또는 차원이 중앙 기준과 다릅니다.");
        }

        String input =
                StringUtils.hasText(req.context())
                        ? req.text().trim() + "\n" + req.context().trim()
                        : req.text().trim();
        double[] vector = embeddings.embed(input);
        if (vector == null || vector.length != embeddings.dimension()) {
            throw new ApiException(ErrorCode.EMBEDDING_MODEL_MISMATCH, "임베딩 차원이 일치하지 않습니다.");
        }
        int fetchK = type == null ? limit : Math.min(limit * 4, 200);
        Map<UUID, Double> scores = searchKnn(vector, fetchK);
        if (scores.isEmpty()) {
            return new Resolved(meta.bundleVersion(), List.of());
        }
        List<Candidate> candidates =
                loadExpressions(scores.keySet().toArray(UUID[]::new), type).stream()
                        .map(row ->
                                new Candidate(
                                        row.termId(),
                                        row.rawText(),
                                        row.expressionType(),
                                        row.definition(),
                                        scores.get(row.termId())))
                        .sorted(
                                Comparator.comparingDouble(Candidate::score)
                                        .reversed()
                                        .thenComparing(Candidate::termId))
                        .limit(limit)
                        .toList();
        return new Resolved(meta.bundleVersion(), candidates);
    }

    private Map<UUID, Double> searchKnn(double[] vector, int k) {
        Map<String, Object> query =
                Map.of(
                        "size",
                        k,
                        "knn",
                        Map.of(
                                "field",
                                VECTOR,
                                "query_vector",
                                vector,
                                "k",
                                k,
                                "num_candidates",
                                Math.max(k * 4, 100)),
                        "_source",
                        List.of(TERM_ID));
        String lines = "{}\n" + json.writeValueAsString(query) + "\n";
        JsonNode answer;
        try {
            answer = search.search(index, lines.getBytes(StandardCharsets.UTF_8));
        } catch (RestClientResponseException e) {
            throw unavailable("HTTP " + e.getStatusCode().value());
        } catch (RestClientException | JacksonException e) {
            throw unavailable(e.getClass().getSimpleName());
        }
        JsonNode responses = answer == null ? json.missingNode() : answer.path("responses");
        if (!responses.isArray() || responses.size() != 1) {
            throw unavailable("응답 수가 다름");
        }
        JsonNode one = responses.get(0);
        if (one.has("error")) {
            throw unavailable(one.path("error").path("type").asString("error"));
        }
        if (!one.path("hits").path("hits").isArray()
                || one.path("timed_out").asBoolean(true)
                || one.path("_shards").path("failed").asInt(1) > 0) {
            throw unavailable("일부만 찾음");
        }
        var scores = new HashMap<UUID, Double>();
        try {
            for (JsonNode hit : one.path("hits").path("hits")) {
                UUID termId = UUID.fromString(hit.path("_source").required(TERM_ID).stringValue());
                double score = hit.required("_score").doubleValue();
                scores.merge(termId, score, Math::max);
            }
        } catch (IllegalArgumentException | JacksonException e) {
            throw unavailable(e.getClass().getSimpleName());
        }
        return scores;
    }

    private List<ExpressionRow> loadExpressions(UUID[] ids, String expressionType) {
        if (expressionType == null) {
            return jdbc.sql(
                            """
                            SELECT term_id, raw_text, expression_type, definition
                            FROM common_mirror.expression
                            WHERE term_id = ANY (:ids)\
                            """)
                    .param("ids", ids)
                    .query(ExpressionRow.class)
                    .list();
        }
        return jdbc.sql(
                        """
                        SELECT term_id, raw_text, expression_type, definition
                        FROM common_mirror.expression
                        WHERE term_id = ANY (:ids) AND expression_type = :type\
                        """)
                .param("ids", ids)
                .param("type", expressionType)
                .query(ExpressionRow.class)
                .list();
    }

    private MirrorMeta mirrorMeta() {
        var rows =
                jdbc.sql(
                                """
                                SELECT config_key, value::text AS value
                                FROM venfit.app_config
                                WHERE tenant_id = ? AND config_key IN ('mirror/applied/elasticsearch', 'mirror/applied/aurora')\
                                """)
                        .param(access.tenantId())
                        .query((rs, i) ->
                                Map.entry(rs.getString("config_key"), rs.getString("value")))
                        .list();
        JsonNode es = null;
        JsonNode aurora = null;
        for (var entry : rows) {
            JsonNode node = json.readTree(entry.getValue());
            if ("mirror/applied/elasticsearch".equals(entry.getKey())) {
                es = node;
            } else {
                aurora = node;
            }
        }
        Long version = longValue(es, "bundle_version");
        if (version == null) {
            version = longValue(aurora, "bundle_version");
        }
        String modelId = textValue(es, "model_id");
        if (modelId == null) {
            modelId = textValue(es, "embedding_model");
        }
        Integer dimension = intValue(es, "dimension");
        if (dimension == null) {
            dimension = intValue(es, "embedding_dimension");
        }
        return new MirrorMeta(version, modelId, dimension);
    }

    private static Long longValue(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        return node.path(field).longValue();
    }

    private static Integer intValue(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        return node.path(field).intValue();
    }

    private static String textValue(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        String text = node.path(field).asString();
        return StringUtils.hasText(text) ? text.trim() : null;
    }

    private static ApiException invalid(String field) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, "요청 값을 확인해 주세요.", List.of(field));
    }

    private static ApiException unavailable(String reason) {
        log.warn("표현 검색 실패: {}", reason);
        return new ApiException(ErrorCode.SEARCH_UNAVAILABLE, "표현 검색 결과를 확인하지 못했습니다.");
    }
}
