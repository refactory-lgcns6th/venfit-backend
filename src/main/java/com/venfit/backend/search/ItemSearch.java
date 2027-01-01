package com.venfit.backend.search;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 검색어로 게시 상품을 찾는다. 검색어는 로그에 남기지 않는다. */
@Service
public class ItemSearch {

    private static final Logger log = LoggerFactory.getLogger(ItemSearch.class);

    // 임시 이름. 색인이 정해지면(이슈 #20) 여기만 맞춘다. 문서 하나가 상품 하나이고 ITEM_ID는 숫자다.
    static final String INDEX = "venfit-listing-item";
    static final String ITEM_ID = "listing_item_id";
    static final String TERM_ID = "term_id";
    static final String NAME = "raw_item_name";
    static final String DEFINITION = "definition";

    /** termId는 상품에 연결된 표현이 없으면 null이다. */
    public record Hit(long itemId, UUID termId, double score) {}

    private final SearchClient client;
    private final JsonMapper json;
    private final int size;

    ItemSearch(
            SearchClient client, JsonMapper json, @Value("${venfit.vendor.search-size}") int size) {
        this.client = client;
        this.json = json;
        this.size = size;
    }

    /** 검색어마다 품목명과 정의에서 글자 점수가 높은 상품을 따로 찾아 합친다. 겹치는 상품은 가장 높은 점수 하나만 남긴다. */
    public List<Hit> find(List<String> texts) {
        var lines = new StringBuilder();
        for (String text : texts) {
            for (String field : List.of(NAME, DEFINITION)) {
                lines.append("{}\n").append(json.writeValueAsString(query(field, text)));
                lines.append('\n');
            }
        }
        try {
            return merge(search(lines.toString(), texts.size() * 2));
        } catch (RestClientResponseException e) {
            throw unavailable("HTTP " + e.getStatusCode().value());
        } catch (RestClientException | JacksonException | IllegalArgumentException e) {
            // 색인의 값이 숫자나 UUID가 아닐 때도 여기로 온다. 예외 메시지에는 그 값이 있어 종류만 남긴다
            throw unavailable(e.getClass().getSimpleName());
        }
    }

    private static List<Hit> merge(List<JsonNode> responses) {
        var best = new HashMap<Long, Hit>();
        for (JsonNode found : responses) {
            for (JsonNode row : found.path("hits").path("hits")) {
                JsonNode source = row.path("_source");
                JsonNode term = source.path(TERM_ID);
                var hit =
                        new Hit(
                                source.required(ITEM_ID).longValue(),
                                term.isNull() || term.isMissingNode()
                                        ? null
                                        : UUID.fromString(term.stringValue()),
                                row.required("_score").doubleValue());
                best.merge(hit.itemId(), hit, (a, b) -> a.score() >= b.score() ? a : b);
            }
        }
        return List.copyOf(best.values());
    }

    private Map<String, Object> query(String field, String text) {
        return Map.of(
                "size",
                size,
                "query",
                Map.of("match", Map.of(field, text)),
                "sort",
                List.of(Map.of("_score", "desc"), Map.of(ITEM_ID, "asc")),
                "_source",
                List.of(ITEM_ID, TERM_ID));
    }

    /** 검색 하나라도 실패하거나 일부만 찾았으면 후보가 없는 것처럼 보이지 않게 전체를 실패로 본다. */
    private List<JsonNode> search(String lines, int expected) {
        JsonNode answer = client.search(INDEX, lines.getBytes(StandardCharsets.UTF_8));
        var found = new ArrayList<JsonNode>();
        if (answer != null) {
            answer.path("responses").forEach(found::add);
        }
        if (found.size() != expected) {
            throw unavailable("응답 수가 다름");
        }
        for (JsonNode one : found) {
            if (one.has("error")) {
                throw unavailable(one.path("error").path("type").asString("error"));
            }
            if (!one.path("hits").path("hits").isArray()
                    || one.path("timed_out").asBoolean(true)
                    || one.path("_shards").path("failed").asInt(1) > 0) {
                throw unavailable("일부만 찾음");
            }
        }
        return found;
    }

    private static ApiException unavailable(String reason) {
        log.warn("상품 검색 실패: {}", reason);
        return new ApiException(ErrorCode.POLICY_UNAVAILABLE, "상품 검색 결과를 확인하지 못했습니다.");
    }
}
