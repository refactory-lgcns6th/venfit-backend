package com.venfit.backend.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.venfit.backend.common.ApiException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.support.RestClientAdapter;
import org.springframework.web.service.invoker.HttpServiceProxyFactory;
import tools.jackson.databind.json.JsonMapper;

/** 실제 Elasticsearch에 보내는 질의가 맞는지 본다. 띄우는 방법은 README "후보 업체 조회". 응답 처리는 VendorCandidateTests가 본다. */
@EnabledIfEnvironmentVariable(named = "TEST_ELASTICSEARCH_URL", matches = ".+")
class ItemSearchTests {

    private static final String TERM = "20000000-0000-4000-8000-000000000071";

    private static RestClient http;

    @BeforeAll
    static void index() {
        http = RestClient.create(System.getenv("TEST_ELASTICSEARCH_URL"));
        remove();
        send(
                "PUT",
                "/" + ItemSearch.INDEX,
                """
                {"mappings":{"properties":{"%s":{"type":"long"},"%s":{"type":"keyword"},"%s":{"type":"text"},"%s":{"type":"text"}}},
                 "settings":{"number_of_shards":1,"number_of_replicas":0}}\
                """
                        .formatted(
                                ItemSearch.ITEM_ID,
                                ItemSearch.TERM_ID,
                                ItemSearch.NAME,
                                ItemSearch.DEFINITION));
        var docs = new StringBuilder();
        // 이름이 같아 점수도 같은 상품을 번호가 큰 것부터 넣는다
        for (int id = 5; id >= 1; id--) {
            docs.append(doc(id, null, "솔레노이드 밸브", "공기 흐름을 여닫는 부품"));
        }
        docs.append(doc(6, TERM, "SOL VV", "솔레노이드 밸브 전자석으로 여닫음"));
        docs.append(doc(7, null, "베어링", "축을 받치는 부품"));
        send("POST", "/" + ItemSearch.INDEX + "/_bulk?refresh=true", docs.toString());
    }

    @AfterAll
    static void remove() {
        http.delete()
                .uri("/" + ItemSearch.INDEX + "?ignore_unavailable=true")
                .retrieve()
                .toBodilessEntity();
    }

    @Test
    void takesTheTopOfEachFieldAndBreaksTiesByItemId() {
        var hits = search(2).find(List.of("솔레노이드 밸브"));
        // 품목명에서 둘(1, 2), 정의에서 하나(6)
        assertThat(hits).extracting(ItemSearch.Hit::itemId).containsExactlyInAnyOrder(1L, 2L, 6L);
        assertThat(hits).allMatch(hit -> hit.score() > 0);
        assertThat(hits)
                .filteredOn(hit -> hit.itemId() == 6)
                .extracting(ItemSearch.Hit::termId)
                .containsExactly(UUID.fromString(TERM));
    }

    @Test
    void mergesTermsAndKeepsTheHighestScore() {
        var search = search(100);
        double one = score(search.find(List.of("솔레노이드")), 1);
        double both = score(search.find(List.of("솔레노이드 밸브")), 1);
        assertThat(both).isGreaterThan(one);
        var hits = search.find(List.of("솔레노이드", "솔레노이드 밸브", "베어링"));
        assertThat(hits).hasSize(7);
        assertThat(score(hits, 1)).isEqualTo(both);
    }

    @Test
    void nothingFoundIsEmptyButAMissingIndexIsAnError() {
        assertThat(search(100).find(List.of("없는품목\n\"}"))).isEmpty();
        remove();
        try {
            assertThatThrownBy(() -> search(100).find(List.of("베어링")))
                    .isInstanceOf(ApiException.class);
        } finally {
            index();
        }
    }

    private static double score(List<ItemSearch.Hit> hits, long id) {
        return hits.stream().filter(h -> h.itemId() == id).findFirst().orElseThrow().score();
    }

    private static ItemSearch search(int size) {
        var client =
                HttpServiceProxyFactory.builderFor(RestClientAdapter.create(http))
                        .build()
                        .createClient(SearchClient.class);
        return new ItemSearch(client, JsonMapper.shared(), size);
    }

    private static String doc(long id, String term, String name, String definition) {
        return "{\"index\":{}}\n{\"%s\":%d,\"%s\":%s,\"%s\":\"%s\",\"%s\":\"%s\"}\n"
                .formatted(
                        ItemSearch.ITEM_ID,
                        id,
                        ItemSearch.TERM_ID,
                        term == null ? "null" : "\"" + term + "\"",
                        ItemSearch.NAME,
                        name,
                        ItemSearch.DEFINITION,
                        definition);
    }

    private static void send(String method, String path, String body) {
        String answer =
                http.method(org.springframework.http.HttpMethod.valueOf(method))
                        .uri(path)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(body.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                        .retrieve()
                        .body(String.class);
        assertThat(answer).doesNotContain("\"errors\":true");
    }
}
