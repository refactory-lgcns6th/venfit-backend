package com.venfit.backend.vendor;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import com.venfit.backend.rfq.RfqApiTest;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** T-07. 검색 서버만 가짜다. 실제 Elasticsearch에 보내는 질의는 ItemSearchTests가 본다. */
@ExtendWith(OutputCaptureExtension.class)
class VendorCandidateTests extends RfqApiTest {

    private static final String PATH = "/tools/v1/vendors/candidates";
    private static final String TERM = "20000000-0000-4000-8000-000000000071";

    private static final String REGION = System.getProperty("aws.region");

    private static HttpServer server;
    private static volatile int status;
    private static volatile String answer;
    private static volatile String asked;
    private static volatile String authorization;

    @DynamicPropertySource
    static void search(DynamicPropertyRegistry registry) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                x -> {
                    asked = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    authorization = x.getRequestHeaders().getFirst("Authorization");
                    byte[] body = answer.getBytes(StandardCharsets.UTF_8);
                    x.getResponseHeaders().add("Content-Type", "application/json");
                    x.sendResponseHeaders(status, body.length);
                    x.getResponseBody().write(body);
                    x.close();
                });
        server.start();
        registry.add(
                "spring.http.serviceclient.search.base-url",
                () -> "http://127.0.0.1:" + server.getAddress().getPort());
        registry.add("ELASTICSEARCH_USERNAME", () -> "reader");
        registry.add("ELASTICSEARCH_PASSWORD", () -> "test-only");
        // 모델이 있으면 Bedrock 클라이언트도 만들어져 리전이 필요하다. 부르지는 않는다
        System.setProperty("aws.region", "ap-northeast-2");
        registry.add("TERM_EMBEDDING_MODEL_ID", () -> "test-model");
        registry.add("TERM_EMBEDDING_DIMENSION", () -> "2");
        registry.add("venfit.vendor.search-size", () -> "3");
    }

    @AfterAll
    static void stop() {
        server.stop(0);
        if (REGION == null) {
            System.clearProperty("aws.region");
        } else {
            System.setProperty("aws.region", REGION);
        }
    }

    /** 7101은 1014와 1016이, 7102는 1014가 공급한다. 7103은 이름이 없고 7104는 업체를 모른다. 7105는 폐업한 1001의 상품이다. */
    @BeforeEach
    void items() {
        clear();
        run(
                """
                INSERT INTO common_mirror.listing (listing_id, source_id, source_listing_key) VALUES (900000071, 900000001, 't07');
                INSERT INTO common_mirror.listing_item (listing_item_id, listing_id, raw_item_name)
                VALUES (7101, 900000071, '솔레노이드 밸브'), (7102, 900000071, 'SOL VV'), (7103, 900000071, U&' \\3000'), (7104, 900000071, '주인 없는 밸브'), (7105, 900000071, '밸브');
                INSERT INTO common_mirror.evidence (evidence_id, source_id, captured_at, locator, listing_item_id)
                SELECT id, 900000001, now(), 'test', id FROM generate_series(7101, 7105) id;
                INSERT INTO common_mirror.source_vendor VALUES (1014, 900000001, 1014, '유니진공'), (1001, 900000001, 1001, '한결세라믹'), (1016, 900000001, 1016, '진공그립텍'), (7199, 900000001, NULL, '미확인');
                INSERT INTO common_mirror.supply_relation (supply_relation_id, evidence_id, source_id, listing_id, listing_item_id, source_vendor_id, role_code, vendor_id)
                VALUES (7101, 7101, 900000001, 900000071, 7101, 1014, 'manufacturer', 1014), (7102, 7101, 900000001, 900000071, 7101, 1014, 'seller', 1014),
                       (7103, 7101, 900000001, 900000071, 7101, 1016, 'seller', 1016), (7104, 7102, 900000001, 900000071, 7102, 1014, 'seller', 1014),
                       (7105, 7103, 900000001, 900000071, 7103, 1014, 'seller', 1014), (7106, 7104, 900000001, 900000071, 7104, 7199, 'seller', NULL),
                       (7107, 7105, 900000001, 900000071, 7105, 1001, 'seller', 1001);
                INSERT INTO common_mirror.business_registration VALUES ('0000007101', 1016, 900000001);
                INSERT INTO common_mirror.business_status (business_status_id, evidence_id, registration_no, status_name, checked_at)
                VALUES (7101, 900000001, '0000001014', '휴업자', '2026-11-01T00:00:00Z'), (7102, 900000001, '0000001014', '계속사업자', '2026-12-01T00:00:00Z'),
                       (7103, 900000001, '0000001001', '폐업자', '2026-12-02T00:00:00Z'), (7104, 900000001, '0000001016', '계속사업자', '2026-12-01T00:00:00Z');
                INSERT INTO venfit.app_config (tenant_id, config_key, value)
                VALUES ('00000000-0000-4000-8000-0000000000c1', 'mirror/applied/aurora', '{"bundle_version": 47}');
                """);
        status = 200;
        asked = null;
    }

    @AfterEach
    void clear() {
        run(
                """
                DELETE FROM common_mirror.business_status WHERE business_status_id BETWEEN 7101 AND 7104;
                DELETE FROM common_mirror.business_registration WHERE registration_no = '0000007101';
                DELETE FROM common_mirror.supply_relation WHERE listing_id = 900000071;
                DELETE FROM common_mirror.source_vendor WHERE source_id = 900000001;
                DELETE FROM common_mirror.evidence WHERE listing_item_id BETWEEN 7101 AND 7105;
                DELETE FROM common_mirror.listing_item WHERE listing_id = 900000071;
                DELETE FROM common_mirror.listing WHERE listing_id = 900000071;
                """);
    }

    @Test
    void groupsItemsByVendorInScoreOrderWithoutDroppingAnyone(CapturedOutput output) {
        // 검색어 둘의 품목명, 정의 순서다. 7101은 세 번 나와 가장 높은 5점을 쓴다
        found(
                hits("7101:2.5,7105:5"),
                hits("7103:9"),
                hits("7101:5,7102:1"),
                hits("7104:8,7101:4"));
        var reply = search("솔레노이드 \"밸브\"", "비밀검색어");
        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.data())
                .isEqualTo(
                        json.readTree(
                                """
                                {"candidates":[
                                  {"vendorId":1014,"businessRegNo":"0000001014","bizStatus":"계속사업자","bizStatusAsOf":"2026-12-01T00:00:00Z",
                                   "matchedItems":[{"itemId":7101,"rawName":"솔레노이드 밸브","termId":"%1$s"},{"itemId":7102,"rawName":"SOL VV"}],"textScore":5.0},
                                  {"vendorId":1016,"businessRegNo":null,"bizStatus":null,"bizStatusAsOf":null,
                                   "matchedItems":[{"itemId":7101,"rawName":"솔레노이드 밸브","termId":"%1$s"}],"textScore":5.0},
                                  {"vendorId":1001,"businessRegNo":"0000001001","bizStatus":"폐업자","bizStatusAsOf":"2026-12-02T00:00:00Z",
                                   "matchedItems":[{"itemId":7105,"rawName":"밸브"}],"textScore":5.0}],
                                 "distributionVersion":47}\
                                """
                                        .formatted(TERM)));

        assertThat(authorization).startsWith("Basic ");
        var lines = asked.split("\n");
        assertThat(lines).hasSize(8);
        assertThat(json.readTree(lines[1]))
                .isEqualTo(
                        json.readTree(
                                """
                                {"size":3,"query":{"match":{"raw_item_name":"솔레노이드 \\"밸브\\""}},
                                 "sort":[{"_score":"desc"},{"listing_item_id":"asc"}],"_source":["listing_item_id","term_id"]}\
                                """));
        assertThat(lines[3]).contains("\"definition\"");
        assertThat(output).doesNotContain("비밀검색어", "test-only");
    }

    @Test
    void ordersByScoreThenItemId() {
        assertThat(order("7101:1,7102:3,7105:2"))
                .isEqualTo("1014[7102, 7101] 1001[7105] 1016[7101]");
        assertThat(order("7105:2,7102:2,7101:2"))
                .isEqualTo("1014[7101, 7102] 1016[7101] 1001[7105]");
    }

    private String order(String items) {
        found(hits(items), hits(""));
        return search("밸브")
                .data()
                .path("candidates")
                .valueStream()
                .map(c ->
                        c.path("vendorId").asInt()
                                + c.path("matchedItems")
                                        .valueStream()
                                        .map(i -> i.path("itemId").asInt())
                                        .toList()
                                        .toString())
                .collect(Collectors.joining(" "));
    }

    @Test
    void nothingFoundIsAnEmptyList() {
        jdbc.sql("DELETE FROM venfit.app_config").update();
        found(hits(""), hits(""));
        assertThat(search("밸브").data())
                .isEqualTo(json.readTree("{\"candidates\":[],\"distributionVersion\":null}"));
    }

    @ParameterizedTest
    @CsvSource({"other-model, 2", "test-model, 1", "test-model, 3", "test-model, 0"})
    void otherModelOrDimensionIsRefusedBeforeSearching(String model, int dimension) {
        var body = body("밸브");
        body.put("embeddingModelId", model);
        var vector = IntStream.range(0, dimension).mapToObj(i -> 0.5).toList();
        body.put("terms", List.of(term("밸브", List.of(0.1, 0.2)), term("VV", vector)));
        var reply = write(PATH, null, body);
        assertThat(reply.status() + reply.code()).isEqualTo("422EMBEDDING_MODEL_MISMATCH");
        assertThat(asked).isNull();
    }

    /** 색인이 없거나 일부만 답한 것을 후보가 없는 것으로 보면 추천이 "맞는 업체 없음"으로 끝난다. */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"error\":{\"type\":\"index_not_found_exception\",\"reason\":\"비밀검색어\"},\"status\":404}",
                "{\"timed_out\":true,\"_shards\":{\"failed\":0},\"hits\":{\"hits\":[]}}",
                "{\"timed_out\":false,\"_shards\":{\"failed\":1},\"hits\":{\"hits\":[]}}",
                "{\"timed_out\":false,\"_shards\":{\"failed\":0}}"
            })
    void incompleteSearchIsNotAnEmptyResult(String second, CapturedOutput output) {
        found(hits("7101:1"), second);
        unavailable();
        assertThat(output).contains("상품 검색 실패").doesNotContain("비밀검색어");
    }

    /** 색인의 값이 약속한 형식이 아니다. */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"_score\":1,\"_source\":{\"listing_item_id\":\"비밀값\"}}",
                "{\"_score\":1,\"_source\":{\"listing_item_id\":7101.5}}",
                "{\"_score\":1,\"_source\":{\"listing_item_id\":null}}",
                "{\"_score\":1,\"_source\":{}}",
                "{\"_score\":1,\"_source\":{\"listing_item_id\":7101,\"term_id\":\"비밀값\"}}",
                "{\"_score\":1,\"_source\":{\"listing_item_id\":7101,\"term_id\":{}}}",
                "{\"_score\":\"비밀값\",\"_source\":{\"listing_item_id\":7101}}",
                "{\"_score\":null,\"_source\":{\"listing_item_id\":7101}}",
                "{\"_source\":{\"listing_item_id\":7101}}"
            })
    void malformedHitsAreUnavailable(String row, CapturedOutput output) {
        found(hits("7101:1"), hits("").replace("\"hits\":[]", "\"hits\":[" + row + "]"));
        unavailable();
        assertThat(output).contains("상품 검색 실패").doesNotContain("비밀값");
    }

    @Test
    void brokenAnswersAreUnavailable() {
        found(hits("7101:1"));
        unavailable();
        answer = "not json";
        unavailable();
        status = 401;
        unavailable();
    }

    @Test
    void requestIsCheckedBeforeSearching() {
        for (String field :
                List.of("purchaseRequestLineId", "specs", "terms", "embeddingModelId")) {
            var body = body("밸브");
            body.remove(field);
            assertThat(write(PATH, null, body).code()).as(field).isEqualTo("VALIDATION_FAILED");
        }
        assertThat(search().code()).isEqualTo("VALIDATION_FAILED");
        assertThat(search(" ").code()).isEqualTo("VALIDATION_FAILED");
        var other = body("밸브");
        other.put("purchaseRequestLineId", UUID.randomUUID());
        assertThat(write(PATH, null, other).status()).isEqualTo(404);
        assertThat(asked).isNull();
    }

    private void unavailable() {
        var reply = search("밸브");
        assertThat(reply.status() + reply.code()).isEqualTo("503POLICY_UNAVAILABLE");
    }

    private Reply search(String... texts) {
        return write(PATH, null, body(texts));
    }

    private static Map<String, Object> body(String... texts) {
        return new HashMap<>(
                Map.of(
                        "purchaseRequestLineId",
                        LINE,
                        "specs",
                        Map.of(
                                "category",
                                List.of("밸브"),
                                "specList",
                                List.of(Map.of("axis", "길이"))),
                        "terms",
                        Arrays.stream(texts).map(t -> term(t, List.of(0.1, 0.2))).toList(),
                        "embeddingModelId",
                        "test-model"));
    }

    private static Map<String, Object> term(String text, List<Double> embedding) {
        return Map.of("text", text, "embedding", embedding);
    }

    private static void found(String... responses) {
        answer = "{\"responses\":[" + String.join(",", responses) + "]}";
    }

    /** "상품:점수"를 쉼표로 이은 것. 7101에만 연결된 표현이 있다. */
    private static String hits(String items) {
        var rows =
                Arrays.stream(items.split(","))
                        .filter(item -> !item.isEmpty())
                        .map(item -> item.split(":"))
                        .map(item ->
                                "{\"_score\":%s,\"_source\":{\"listing_item_id\":%s,\"term_id\":%s}}"
                                        .formatted(
                                                item[1],
                                                item[0],
                                                "7101".equals(item[0])
                                                        ? "\"" + TERM + "\""
                                                        : "null"))
                        .toList();
        return "{\"timed_out\":false,\"_shards\":{\"failed\":0},\"hits\":{\"hits\":["
                + String.join(",", rows)
                + "]}}";
    }

    private void run(String statements) {
        for (String statement : statements.split(";\\s*\n")) {
            if (!statement.isBlank()) {
                jdbc.sql(statement).update();
            }
        }
    }
}
