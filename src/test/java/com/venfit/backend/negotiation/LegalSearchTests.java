package com.venfit.backend.negotiation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.net.httpserver.HttpServer;
import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.negotiation.LegalSearch.Clause;
import com.venfit.backend.negotiation.LegalSearch.Search;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
@TestPropertySource(properties = "TERM_EMBEDDING_MODEL_ID=") // .env의 실제 모델을 부르지 않는다
class LegalSearchTests {

    private static final String TITLE = "법령 검색 시험";
    private static final UUID LINE = UUID.randomUUID();

    @Autowired JdbcClient jdbc;
    @Autowired JsonMapper json;
    @Autowired MockMvc mvc;

    private HttpServer server;
    private BedrockRuntimeClient bedrock;
    private LegalSearch search;
    private volatile int answerStatus = 200;
    private volatile int answerSize = 1024;
    private volatile String path;
    private volatile String asked;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                ex -> {
                    try (ex) {
                        path = ex.getRequestURI().getPath();
                        asked =
                                new String(
                                        ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                        byte[] body =
                                json.writeValueAsBytes(
                                        Map.of(
                                                "embedding",
                                                vector(1, 0, answerSize),
                                                "inputTextTokenCount",
                                                3));
                        ex.getResponseHeaders().add("Content-Type", "application/json");
                        ex.sendResponseHeaders(answerStatus, body.length);
                        ex.getResponseBody().write(body);
                    }
                });
        server.start();
        bedrock =
                BedrockRuntimeClient.builder()
                        .endpointOverride(
                                URI.create("http://127.0.0.1:" + server.getAddress().getPort()))
                        .region(Region.AP_NORTHEAST_2)
                        .credentialsProvider(
                                StaticCredentialsProvider.create(
                                        AwsBasicCredentials.create("test", "test")))
                        .httpClientBuilder(UrlConnectionHttpClient.builder())
                        .build();
        search = search(1024);
    }

    private LegalSearch search(int dimension) {
        return new LegalSearch(
                jdbc,
                new Embeddings(bedrock, "amazon.titan-embed-text-v2:0", dimension, json),
                json);
    }

    // 공통 시드는 이 표를 비우지 않는다.
    @AfterEach
    void stop() {
        bedrock.close();
        server.stop(0);
        jdbc.sql("DELETE FROM venfit.legal_chunk WHERE doc_title = ?").param(TITLE).update();
    }

    @Test
    void closestActiveClausesComeFirst() {
        chunk("제3조", true, 1, 1);
        chunk("제1조", true, 1, 0);
        chunk("제2조", true, 1, 0.2);
        chunk("옛 제1조", false, 1, 0);

        var clauses = find("단가 인하", Map.of("reason", "물량 증가"));
        assertThat(clauses).extracting(Clause::articleNo).containsExactly("제1조", "제2조", "제3조");
        assertThat(clauses.getFirst().excerpt()).isEqualTo("제1조 본문");
        assertThat(clauses.getFirst().effectiveDate()).hasToString("2026-01-01");
        assertThat(path).isEqualTo("/model/amazon.titan-embed-text-v2:0/invoke");
        assertThat(json.readTree(asked))
                .isEqualTo(
                        json.valueToTree(
                                Map.of(
                                        "inputText",
                                        "단가 인하\n{\"reason\":\"물량 증가\"}",
                                        "dimensions",
                                        1024)));

        for (int i = 4; i < 9; i++) {
            chunk("제" + i + "조", true, 1, 2);
        }
        assertThat(find("단가 인하", Map.of())).hasSize(5);
    }

    @Test
    void nothingStoredMeansNoClause() {
        assertThat(find("단가 인하", Map.of())).isEmpty();
    }

    /** 모델을 부르지 못한 것을 근거가 없는 것으로 답하지 않는다. */
    @Test
    void modelFailureIsNotAnEmptyResult() throws Exception {
        chunk("제1조", true, 1, 0);
        answerSize = 512;
        assertUnavailable();
        answerSize = 1024;
        answerStatus = 403;
        assertUnavailable();
        // 모델을 정하지 않은 설치본
        mvc.perform(
                        post("/tools/v1/legal/search")
                                .header("X-Pr-Line-Id", LINE)
                                .contentType("application/json")
                                .content("{\"query\":\"단가 인하\",\"facts\":{}}"))
                .andExpect(status().isServiceUnavailable());
        for (String wrong :
                List.of("{\"facts\":{}}", "{\"query\":\" \",\"facts\":{}}", "{\"query\":\"단가\"}")) {
            mvc.perform(
                            post("/tools/v1/legal/search")
                                    .header("X-Pr-Line-Id", LINE)
                                    .contentType("application/json")
                                    .content(wrong))
                    .andExpect(status().isUnprocessableContent());
        }
        asked = null;
        assertThatThrownBy(() -> find("가".repeat(50_001), Map.of()))
                .isInstanceOfSatisfying(
                        ApiException.class, e -> assertThat(e.details()).containsExactly("query"));
        assertThatThrownBy(() -> find("가", Map.of("text", "나".repeat(50_001))))
                .isInstanceOfSatisfying(
                        ApiException.class, e -> assertThat(e.details()).containsExactly("facts"));
        assertThatThrownBy(() -> find("가".repeat(30_000), Map.of("text", "나".repeat(30_000))))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.fields()).isEmpty());
        assertThat(asked).isNull();
    }

    /** 모델 응답이 설정과 같아도 저장된 벡터와 차원이 다르면 비교할 수 없다. */
    @Test
    void dimensionOtherThanStoredIsUnavailable() {
        chunk("제1조", true, 1, 0);
        search = search(512);
        answerSize = 512;
        assertUnavailable();
        assertThat(asked).isNull();
    }

    private void assertUnavailable() {
        assertThatThrownBy(() -> find("단가 인하", Map.of()))
                .isInstanceOfSatisfying(
                        ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode().value()).isEqualTo(503));
    }

    private List<Clause> find(String query, Map<String, Object> facts) {
        return search.search(LINE, new Search(query, facts)).data().clauses();
    }

    private void chunk(String article, boolean active, double x, double y) {
        jdbc.sql(
                        """
                        INSERT INTO venfit.legal_chunk (doc_type, doc_title, doc_version, effective_date, article_no, content, embedding, is_active)
                        VALUES ('STATUTE', ?, '1', '2026-01-01', ?, ?, ?::vector, ?)\
                        """)
                .params(
                        TITLE,
                        article,
                        article + " 본문",
                        json.writeValueAsString(vector(x, y, 1024)),
                        active)
                .update();
    }

    private static double[] vector(double x, double y, int size) {
        var vector = new double[size];
        vector[0] = x;
        vector[1] = y;
        return vector;
    }
}
