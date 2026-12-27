package com.venfit.backend.handoff;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.venfit.backend.IntegrationTest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** preflight가 rfqNo 없이도 eligible=true를 돌려주면 백엔드 ERP 설정 없이 전송 대상이 된다. */
@IntegrationTest
class DodamTransferDraftTests {

    @DynamicPropertySource
    static void adapter(DynamicPropertyRegistry registry) throws Exception {
        TransferDraftTests.adapter(registry);
        registry.add("venfit.mail.internal-domains", () -> "dodam.example");
    }

    @BeforeEach
    void allowMissingRfqNo() {
        TransferDraftTests.requireRfqNo = false;
        TransferDraftTests.preflightCalls.set(0);
    }

    @AfterEach
    void restoreDefault() {
        TransferDraftTests.requireRfqNo = true;
    }

    @AfterAll
    static void stop() {
        TransferDraftTests.stop();
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;

    @Test
    void vendorsWithoutAnRfqNumberAreTargets() throws Exception {
        HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        jdbc.sql("UPDATE venfit.rfq_vendor SET erp_rfq_no = NULL").update();
        mvc.perform(
                        post(
                                        "/tools/v1/purchase-request-lines/{id}/erp-transfer-drafts",
                                        HandoffFixtures.LINE)
                                .header("X-Pr-Line-Id", HandoffFixtures.LINE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.targets.length()").value(3))
                .andExpect(jsonPath("$.data.excluded.length()").value(0));
        assertThat(
                        jdbc.sql(
                                        "SELECT content::text FROM venfit.draft_version WHERE content ? 'quotes'"
                                                .replace("?", "??"))
                                .query(String.class)
                                .single())
                .doesNotContain("rfqNo");
    }
}
