package com.venfit.erp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@EnabledIfEnvironmentVariable(named = "VDF_URL", matches = ".+")
class VdfLiveTests {

    private static final String PURCHASE_REQUESTS = "/purchase-requests";
    private static final String HELPER =
            System.getenv().getOrDefault("VDF_TEST_HELPER_URL", "http://127.0.0.1:8189");

    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    @LocalServerPort int port;
    @Autowired ObjectMapper json;

    @DynamicPropertySource
    static void target(DynamicPropertyRegistry registry) {
        registry.add("spring.http.serviceclient.vdf.base-url", () -> System.getenv("VDF_URL"));
    }

    @Test
    void matchesExampleResponsesAcrossA01ToA06() throws Exception {
        String reader = token("VENFIT_COMM");
        String requester = token("M20101&write=1");
        String buyer = token("P20101&write=1");
        String key = UUID.randomUUID().toString().replace("-", "");
        LocalDate sampleDate = LocalDate.of(2027, 1, 20);
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        LocalDate due = sampleDate.isAfter(today) ? sampleDate : today.plusDays(14);

        matches(
                "A-01 단일",
                get("/items?code=MAT-100110", reader),
                """
                {"result":"SINGLE","items":[{"itemCode":"MAT-100110","standardName":"글라스 리프트 핀",
                "spec":"알루미나 세라믹, φ6 x 120mm, CVD 서셉터용","orderUnit":"EA","packageRule":null}]}
                """);
        matches(
                "A-01 없음",
                get(
                        "/items?name=DN30%20%EB%B2%84%ED%84%B0%ED%94%8C%EB%9D%BC%EC%9D%B4%20%EB%B0%B8%EB%B8%8C",
                        reader),
                "{\"result\":\"NONE\",\"items\":[]}");
        matches(
                "A-01 포장 단위",
                get("/items?code=MAT-400111", reader),
                """
                {"result":"SINGLE","items":[{"itemCode":"MAT-400111","standardName":"냉각수 스트레이너 스크린",
                "spec":"40A, SUS316, 80mesh","orderUnit":"EA","packageRule":{"unit":"BOX","qty":"5.000"}}]}
                """);
        assertEquals("MULTIPLE", get("/items?spec=%CF%86", reader).path("result").stringValue());

        String supplier =
                """
                {"supplierCode":"V01","registered":true,"tradable":true,"contactDirectorySupported":true,"contacts":[
                {"contactCode":"S1","name":"한결세라믹 영업","email":"sales@hangyeol.example"}]}
                """;
        matches("A-05 사업자등록번호", get("/suppliers/0000001001", reader), supplier);
        matches("A-05 거래처 코드", get("/suppliers?supplierCode=V01", reader), supplier);
        matches(
                "A-05 거래 제한",
                get("/suppliers/0000001020", reader),
                """
                {"supplierCode":"V20","registered":true,"tradable":false,"restriction":"PURCHASING_BLOCKED",
                "contactDirectorySupported":true,
                "contacts":[{"contactCode":"S1","name":"종합상사 영업","email":"sales@v20.example"}]}
                """);
        matches(
                "A-05 미등록",
                get("/suppliers/9999999999", reader),
                "{\"registered\":false,\"tradable\":false,\"contactDirectorySupported\":true,\"contacts\":[]}");
        String transactions = "/transactions?itemCode=MAT-100110";
        matches(
                "A-06 거래 실적",
                get("/suppliers/0000001016" + transactions, reader),
                """
                {"status":"FOUND","records":[{"date":"2026-07-28","itemCode":"MAT-100110","itemName":"글라스 리프트 핀",
                "qty":"24.000","unitPrice":"102200.00","leadTimeDays":11,"appliedAt":"2026-07-28"}]}
                """);
        matches(
                "A-06 실적 없음",
                get("/suppliers/0000001001" + transactions, reader),
                "{\"status\":\"NONE\",\"records\":[]}");
        matches(
                "A-06 거래 제한",
                get("/suppliers/0000001020" + transactions, reader),
                "{\"status\":\"RESTRICTED\",\"records\":[]}");

        String request =
                """
                {"requester":"M20101","lines":[{"lineNo":"1","itemCode":"MAT-100110","itemName":"글라스 리프트 핀",
                "spec":"알루미나 세라믹, φ6 x 120mm, CVD 서셉터용","qty":"2.000","unit":"EA","desiredDate":"%s"}]}
                """
                        .formatted(due);
        matches(
                "A-04 미등록",
                get(PURCHASE_REQUESTS + "?requestKey=" + key, requester),
                "{\"found\":false}");
        JsonNode created = body(post(requester, key, request), 201, "A-02 등록").path("data");
        String number = created.path("prNo").stringValue("");
        assertTrue(number.matches("[0-9]{10}"), "A-02 구매요청 번호 형식");
        String receipt =
                """
                {"prNo":"%s","lines":[{"lineNo":"00001","itemCode":"MAT-100110"}]}
                """
                        .formatted(number);
        matches("A-02 등록", created, receipt);
        matches(
                "A-02 같은 키",
                body(post(requester, key, request), 200, "A-02 같은 키").path("data"),
                receipt);
        assertEquals(
                "IDEMPOTENCY_CONFLICT",
                body(post(requester, key, request.replace("2.000", "3.000")), 409, "A-02 다른 내용")
                        .path("error")
                        .path("code")
                        .stringValue());
        String buyerKey = UUID.randomUUID().toString().replace("-", "");
        assertEquals(
                "ERP_FORBIDDEN",
                body(post(buyer, buyerKey, request), 403, "A-02 구매 담당자")
                        .path("error")
                        .path("code")
                        .stringValue());
        matches(
                "A-04 등록 확인",
                get(PURCHASE_REQUESTS + "?requestKey=" + key, requester),
                "{\"found\":true," + receipt.substring(1));
        matches(
                "A-04 구매 담당자 등록 없음",
                get(PURCHASE_REQUESTS + "?requestKey=" + buyerKey, buyer),
                "{\"found\":false}");
        String detail =
                """
                {"prNo":"%s","buyerEmpNo":"P20101","lines":[{"lineNo":"00001","itemCode":"MAT-100110","itemName":"글라스 리프트 핀",
                "qty":"2.000","unit":"EA","desiredDate":"%s","status":"%%s"}],"updatedAt":null,"erpCondition":%%s}
                """
                        .formatted(number, due);
        matches(
                "A-03 승인 전",
                get(PURCHASE_REQUESTS + "/" + number, requester),
                detail.formatted(
                        "Awaiting Approval", "{\"ready\":false,\"reason\":\"NOT_APPROVED\"}"));
        assertEquals(
                200,
                http.send(
                                request(HELPER + "/approve?pr=" + number).GET().build(),
                                HttpResponse.BodyHandlers.discarding())
                        .statusCode(),
                "VDF 구매요청 승인");
        matches(
                "A-03 승인 후",
                get(PURCHASE_REQUESTS + "/" + number, requester),
                detail.formatted("Approved", "{\"ready\":true}"));

        // preflight 배치 검증
        var preflightResp =
                http.send(
                        adapter("/quotations/preflight", reader)
                                .header("Content-Type", "application/json")
                                .POST(
                                        HttpRequest.BodyPublishers.ofString(
                                                """
                                                {"prNo":"%s","quotes":[{"supplierCode":"V01","lineNo":"00001"},{"supplierCode":"V14","lineNo":"00001","rfqNo":"7000000107"}]}
                                                """
                                                        .formatted(number)))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
        JsonNode preflight = body(preflightResp, 200, "VDF preflight").path("data").path("results");
        assertEquals(false, preflight.path(0).path("eligible").booleanValue());
        assertEquals("RFQ_NOT_PUBLISHED", preflight.path(0).path("reason").stringValue());
        assertEquals(true, preflight.path(1).path("eligible").booleanValue());

        // A-14 완료 입고 조회
        JsonNode completed = get("/completed-receipts", reader).path("receipts");
        assertTrue(completed.isArray() && completed.size() > 0, "A-14 VDF 완료 입고 1건 이상");
        assertTrue(
                completed
                        .path(0)
                        .path("completedOn")
                        .stringValue("")
                        .matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"));
        System.out.printf("VDF 구매요청 검증 번호 %s, A-14=%d건%n", number, completed.size());
    }

    private void matches(String label, JsonNode actual, String expected) {
        assertTrue(json.readTree(expected).equals(actual), label);
    }

    private String token(String employeeQuery) throws Exception {
        var response =
                http.send(
                        request(HELPER + "/token?emp=" + employeeQuery).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
        String token = body(response, 200, "VDF 시험 토큰 발급").path("token").stringValue("");
        assertTrue(!token.isBlank(), "VDF 시험 토큰 존재");
        return token;
    }

    private JsonNode get(String path, String token) throws Exception {
        var response =
                http.send(adapter(path, token).GET().build(), HttpResponse.BodyHandlers.ofString());
        return body(response, 200, path.split("\\?", 2)[0]).path("data");
    }

    private HttpResponse<String> post(String token, String key, String content) throws Exception {
        return http.send(
                adapter(PURCHASE_REQUESTS, token)
                        .header("Idempotency-Key", key)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(content))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode body(HttpResponse<String> response, int expected, String label) {
        assertEquals(expected, response.statusCode(), label);
        return json.readTree(response.body());
    }

    private HttpRequest.Builder adapter(String path, String token) {
        return request("http://127.0.0.1:" + port + "/erp/v1" + path)
                .header("X-ERP-Access-Token", token);
    }

    private static HttpRequest.Builder request(String url) {
        return HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(45));
    }
}
