package com.venfit.erp;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class SkeletonTests {

    static final AtomicReference<String> seen = new AtomicReference<>();
    static HttpServer erp;

    @DynamicPropertySource
    static void erp(DynamicPropertyRegistry registry) throws IOException {
        erp = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        erp.createContext(
                "/",
                ex -> {
                    seen.set(
                            ex.getRequestHeaders().getFirst("Authorization")
                                    + " "
                                    + ex.getRequestURI().getQuery());
                    boolean ok =
                            !"Bearer bad".equals(ex.getRequestHeaders().getFirst("Authorization"));
                    String entity = ex.getRequestURI().getPath().replaceFirst(".*/", "");
                    String rows =
                            switch (entity) {
                                case "A_Product" ->
                                        """
                                        [{"Product":"MAT-100110","BaseUnit":"EA"},{"Product":"MAT-100111","BaseUnit":"EA"}]
                                        """;
                                case "A_ProductDescription" ->
                                        """
                                        [{"Product":"MAT-100110","ProductDescription":"글라스 리프트 핀"},
                                        {"Product":"MAT-100111","ProductDescription":"진공 흡착 패드"}]
                                        """;
                                case "A_ProductSpecification" ->
                                        """
                                        [{"Product":"MAT-100110","Specification":"CVD φ6 알루미나"},
                                        {"Product":"MAT-100111","Specification":"CVD 실리콘"}]
                                        """;
                                case "A_ProductUnitsOfMeasure" ->
                                        """
                                        [{"Product":"MAT-100111","AlternativeUnit":"BOX","QuantityNumerator":"10","QuantityDenominator":"1"}]
                                        """;
                                default -> "[]";
                            };
                    byte[] body =
                            (ok ? "{\"d\":{\"results\":" + rows + "}}" : "{}")
                                    .getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().add("Content-Type", "application/json");
                    ex.sendResponseHeaders(ok ? 200 : 401, body.length);
                    ex.getResponseBody().write(body);
                    ex.close();
                });
        erp.start();
        registry.add(
                "spring.http.serviceclient.vdf.base-url",
                () -> "http://127.0.0.1:" + erp.getAddress().getPort());
    }

    @AfterAll
    static void stop() {
        erp.stop(0);
    }

    @Autowired MockMvc mvc;

    @Test
    void callsErpWithBearerToken() throws Exception {
        mvc.perform(
                        get("/erp/v1/items")
                                .param("code", "MAT-100110")
                                .header("X-ERP-Access-Token", "t1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("SINGLE"))
                .andExpect(jsonPath("$.data.items[0].standardName").value("글라스 리프트 핀"));
        org.junit.jupiter.api.Assertions.assertEquals(
                "Bearer t1 $filter=Product eq 'MAT-100110'", seen.get());
    }

    @Test
    void matchesAllConditionsAndKeepsPackaging() throws Exception {
        mvc.perform(get("/erp/v1/items").param("spec", "CVD").header("X-ERP-Access-Token", "t1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("MULTIPLE"))
                .andExpect(jsonPath("$.data.items[1].packageRule.qty").value("10.000"));
        mvc.perform(
                        get("/erp/v1/items")
                                .param("name", "글라스리프트")
                                .param("spec", "CVD")
                                .param("model", "φ6")
                                .header("X-ERP-Access-Token", "t1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("SINGLE"));
        mvc.perform(
                        get("/erp/v1/items")
                                .param("name", "글라스리프트")
                                .param("spec", "실리콘")
                                .header("X-ERP-Access-Token", "t1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("NONE"));
    }

    @Test
    void validatesConditionsAndEscapesFilter() throws Exception {
        mvc.perform(get("/erp/v1/items").param("name", " ").header("X-ERP-Access-Token", "t1"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
        mvc.perform(get("/erp/v1/items").param("code", "A'B&+").header("X-ERP-Access-Token", "t1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("NONE"));
        org.junit.jupiter.api.Assertions.assertEquals(
                "Bearer t1 $filter=Product eq 'A''B&+'", seen.get());
    }

    @Test
    void mapsErp401() throws Exception {
        mvc.perform(get("/erp/v1/items").param("code", "X").header("X-ERP-Access-Token", "bad"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("AUTH_REQUIRED"))
                .andExpect(
                        jsonPath("$.error.traceId")
                                .value(org.hamcrest.Matchers.matchesPattern("[0-9a-f]{32}")));
    }

    @Test
    void health() throws Exception {
        mvc.perform(get("/healthz")).andExpect(status().isOk());
        mvc.perform(get("/readyz")).andExpect(status().isOk());
    }
}
