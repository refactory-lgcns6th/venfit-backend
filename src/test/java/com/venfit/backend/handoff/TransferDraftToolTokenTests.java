package com.venfit.backend.handoff;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.net.httpserver.HttpServer;
import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.temp.TempCommon;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** T-22가 실행을 시작한 직원의 ERP 토큰을 쓰는지 확인한다. */
@IntegrationTest
class TransferDraftToolTokenTests {

    private static HttpServer server;
    private static final List<String> SUPPLIER_TOKENS = new CopyOnWriteArrayList<>();
    private static final List<String> PREFLIGHT_TOKENS = new CopyOnWriteArrayList<>();
    private static final Set<String> FORBIDDEN = ConcurrentHashMap.newKeySet();

    @DynamicPropertySource
    static void adapter(DynamicPropertyRegistry registry) throws IOException {
        JsonMapper mapper = JsonMapper.builder().build();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(
                Executors.newCachedThreadPool(r -> {
                    Thread t = new Thread(r);
                    t.setDaemon(true);
                    return t;
                }));
        server.createContext(
                "/erp/v1/suppliers",
                ex -> {
                    String token = ex.getRequestHeaders().getFirst("X-ERP-Access-Token");
                    SUPPLIER_TOKENS.add(token);
                    if (FORBIDDEN.contains(token)) {
                        reply(
                                ex,
                                403,
                                "{\"error\":{\"code\":\"ERP_FORBIDDEN\",\"message\":\"권한 없음\",\"details\":[],\"traceId\":\"\"}}");
                        return;
                    }
                    String q = ex.getRequestURI().getRawQuery();
                    String code =
                            q != null && q.startsWith("supplierCode=")
                                    ? q.substring("supplierCode=".length())
                                    : "";
                    reply(
                            ex,
                            200,
                            "{\"data\":{\"supplierCode\":\""
                                    + code
                                    + "\",\"registered\":true,\"tradable\":true,\"contactDirectorySupported\":true,\"contacts\":[]}}");
                });
        server.createContext(
                "/erp/v1/quotations/preflight",
                ex -> {
                    String token = ex.getRequestHeaders().getFirst("X-ERP-Access-Token");
                    PREFLIGHT_TOKENS.add(token);
                    if (FORBIDDEN.contains(token)) {
                        reply(
                                ex,
                                403,
                                "{\"error\":{\"code\":\"ERP_FORBIDDEN\",\"message\":\"권한 없음\",\"details\":[],\"traceId\":\"\"}}");
                        return;
                    }
                    String reqBody =
                            new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    JsonNode root = mapper.readTree(reqBody);
                    List<Map<String, Object>> results = new ArrayList<>();
                    for (JsonNode q : root.path("quotes")) {
                        results.add(
                                Map.of(
                                        "supplierCode",
                                        q.path("supplierCode").asString(),
                                        "eligible",
                                        true));
                    }
                    reply(
                            ex,
                            200,
                            mapper.writeValueAsString(Map.of("data", Map.of("results", results))));
                });
        server.start();
        registry.add(
                "spring.http.serviceclient.erp.base-url",
                () -> "http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterAll
    static void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Autowired JdbcClient jdbc;
    @Autowired MockMvc mvc;

    @BeforeEach
    void reset() {
        SUPPLIER_TOKENS.clear();
        PREFLIGHT_TOKENS.clear();
        FORBIDDEN.clear();
        TempCommon.loginEnded = false;
        TempCommon.user = null;
    }

    @AfterEach
    void restore() {
        TempCommon.loginEnded = false;
        TempCommon.user = new CurrentUser("P20101", Set.of(Role.BUYER));
    }

    @Test
    void t22UsesEmployeeTokenForSupplierAndPreflight() throws Exception {
        HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        var run = new ToolRun(UUID.randomUUID(), "FINAL_REVIEW", "P20101");

        mvc.perform(
                        post(
                                        "/tools/v1/purchase-request-lines/{id}/erp-transfer-drafts",
                                        HandoffFixtures.LINE)
                                .header("X-Pr-Line-Id", HandoffFixtures.LINE)
                                .requestAttr(ToolRun.NAME, run))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.targets.length()").value(3));

        assertThat(SUPPLIER_TOKENS).isNotEmpty().containsOnly("token-P20101");
        assertThat(PREFLIGHT_TOKENS).isNotEmpty().containsOnly("token-P20101");
    }

    @Test
    void t22ReturnsErpForbiddenWhenEmployeeHasNoErpPermission() throws Exception {
        HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        FORBIDDEN.add("token-P20101");
        var run = new ToolRun(UUID.randomUUID(), "FINAL_REVIEW", "P20101");

        mvc.perform(
                        post(
                                        "/tools/v1/purchase-request-lines/{id}/erp-transfer-drafts",
                                        HandoffFixtures.LINE)
                                .header("X-Pr-Line-Id", HandoffFixtures.LINE)
                                .requestAttr(ToolRun.NAME, run))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("ERP_FORBIDDEN"));

        assertThat(SUPPLIER_TOKENS).containsOnly("token-P20101");
    }

    @Test
    void t22ReturnsAuthRequiredWhenEmployeeLoginEnded() throws Exception {
        HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        TempCommon.loginEnded = true;
        var run = new ToolRun(UUID.randomUUID(), "FINAL_REVIEW", "P20101");

        mvc.perform(
                        post(
                                        "/tools/v1/purchase-request-lines/{id}/erp-transfer-drafts",
                                        HandoffFixtures.LINE)
                                .header("X-Pr-Line-Id", HandoffFixtures.LINE)
                                .requestAttr(ToolRun.NAME, run))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("AUTH_REQUIRED"));

        assertThat(SUPPLIER_TOKENS).isEmpty();
        assertThat(PREFLIGHT_TOKENS).isEmpty();
    }

    private static void reply(com.sun.net.httpserver.HttpExchange ex, int status, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }
}
