package com.venfit.backend;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MockMvc;

/** 품목행을 다루는 도구 API는 실행 중인 품목행(X-Pr-Line-Id) 없이는 부를 수 없다. */
@IntegrationTest
class ToolLineHeaderTests {

    @Autowired MockMvc mvc;

    @ParameterizedTest
    @CsvSource({
        "POST, mail-drafts",
        "GET, rfqs/{id}/replies",
        "POST, received-messages/{id}/classify",
        "POST, quotes/{id}/extract",
        "POST, purchase-request-lines/{id}/comparisons",
        "GET, purchase-request-lines/{id}/comparisons",
        "GET, purchase-request-lines/{id}/recommendation",
        "POST, rfq-vendors/{id}/negotiation-targets",
        "POST, legal/search",
        "POST, web/search",
        "POST, web/fetch",
        "POST, mail-drafts/{id}/legal-reviews",
        "POST, purchase-request-lines/{id}/final-reviews",
        "POST, purchase-request-lines/{id}/erp-transfer-drafts",
        "POST, rfq-vendors/{id}/negotiation-target-range",
        "GET, rfq-vendors/{id}/rfq",
        "GET, mail-drafts/{id}",
        "GET, rfq-vendors/{id}/negotiation-targets",
        "GET, purchase-request-lines/{id}/work-records",
        "GET, erp/suppliers/{id}/transactions",
        "POST, metadata/collect",
        "POST, vendors/candidates",
        "POST, terms/resolve",
        "POST, graph/query",
        "GET, specs/bearing/schema",
        "GET, vendors/1014/meta",
        "POST, vendors/1014/observations",
        "PUT, eval-runs/{id}/vendors/1014"
    })
    void lineHeaderIsRequired(String method, String path) throws Exception {
        mvc.perform(
                        request(
                                        HttpMethod.valueOf(method),
                                        "/tools/v1/"
                                                + path.replace(
                                                        "{id}", UUID.randomUUID().toString()))
                                .contentType("application/json")
                                .content("{}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.details[0].field").value("X-Pr-Line-Id"));
    }
}
