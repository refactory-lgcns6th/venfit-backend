package com.venfit.backend.quote;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.venfit.backend.IntegrationTest;
import com.venfit.backend.agentclient.AgentQuoteExtractor;
import com.venfit.backend.agentclient.AgentQuoteExtractorConfiguration;
import com.venfit.backend.agentclient.PdfQuoteConverter;
import com.venfit.backend.agentclient.PdfQuoteConverterConfiguration;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

/** 견적 추출을 끄면 에이전트 주소가 있어도 추출기 없이 앱이 뜨고, T-16은 REVIEWING을 유지하며 503을 준다. */
@IntegrationTest
@TestPropertySource(
        properties = {
            "QUOTE_EXTRACT_ENABLED=false",
            "AGENT_API_URL=http://127.0.0.1:1",
            "AGENT_API_TOKEN_FILE=unused",
            "PDF_CONVERTER_URL=http://127.0.0.1:1",
            "PDF_CONVERTER_TOKEN_FILE=unused"
        })
class QuoteNoSeamBootTests {

    static final UUID TENANT = UUID.fromString("00000000-0000-4000-8000-0000000000c1");
    static final UUID LINE = UUID.fromString("10000000-0000-4000-8000-000000000011");

    @Autowired Quotes quotes;
    @Autowired JdbcClient jdbc;
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired ObjectProvider<QuoteConverter> converter;
    @Autowired ObjectProvider<QuoteExtractor> extractor;
    @Autowired ObjectProvider<QuoteExtractions> extractions;

    @Test
    void missingExtractorKeepsReviewingAndReturns503() throws Exception {
        assertThat(converter.getIfAvailable()).isNull();
        assertThat(extractor.getIfAvailable()).as("채팅용 에이전트 주소가 있어도 꺼짐").isNull();
        assertThat(extractions.getIfAvailable()).isNull();
        UUID rfqId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.rfq (tenant_id, purchase_request_line_id, rfq_type, snapshot, reply_deadline, created_by, status)
                                VALUES (?, ?, 'STANDARD', '{}'::jsonb, now() + interval '7 days', 'P20101', 'OPEN') RETURNING rfq_id\
                                """)
                        .params(TENANT, LINE)
                        .query(UUID.class)
                        .single();
        UUID rvId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.rfq_vendor (tenant_id, rfq_id, vendor_id, selected_by, selected_at, reply_deadline, status)
                                VALUES (?, ?, 1014, 'P20101', now(), now() + interval '7 days', 'REPLY_WAIT') RETURNING rfq_vendor_id\
                                """)
                        .params(TENANT, rfqId)
                        .query(UUID.class)
                        .single();
        UUID mailId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.mail_message (tenant_id, direction, mailbox_id, message_id, rfq_vendor_id,
                                    sender, subject, received_at, process_status, reply_type)
                                VALUES (?, 'IN', 'IC', '<no-seam@test>', ?, 'sales@v14.example', 'RE: test', now(), 'LINKED', 'QUOTE')
                                RETURNING mail_message_id\
                                """)
                        .params(TENANT, rvId)
                        .query(UUID.class)
                        .single();

        UUID quoteId = quotes.open(mailId);

        mvc.perform(
                        post("/tools/v1/quotes/{id}/extract", quoteId)
                                .header("X-Pr-Line-Id", QuoteFixtures.LINE)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"mailMessageId\":\""
                                                + mailId
                                                + "\",\"mdStorageRef\":\"수량: 2 EA\\n합계: 196,000원\"}"))
                .andExpect(status().isServiceUnavailable());

        String status =
                jdbc.sql("SELECT status FROM venfit.quote WHERE quote_id = ?")
                        .param(quoteId)
                        .query(String.class)
                        .single();
        assertThat(status).isEqualTo("REVIEWING");
    }

    /** 추출을 켜고 에이전트 주소도 있어야 R-04 추출기를 등록한다. */
    @Test
    void agentExtractorRegistersOnlyWhenEnabledAndConfigured(@TempDir Path dir) {
        var runner =
                new ApplicationContextRunner()
                        .withUserConfiguration(AgentQuoteExtractorConfiguration.class)
                        .withBean(JsonMapper.class, () -> json);
        String enabled = "venfit.quote.extract-enabled=true";
        runner.withPropertyValues(enabled)
                .run(c -> assertThat(c).doesNotHaveBean(QuoteExtractor.class));
        var configured =
                runner.withPropertyValues(
                        "AGENT_API_URL=http://127.0.0.1:1",
                        "AGENT_API_TOKEN_FILE=" + dir.resolve("token"));
        configured.run(c -> assertThat(c).doesNotHaveBean(QuoteExtractor.class));
        configured
                .withPropertyValues(enabled)
                .run(c -> assertThat(c).hasSingleBean(AgentQuoteExtractor.class));
    }

    /** 추출을 켜고 PDF 변환 주소와 전용 토큰 경로가 모두 있어야 R-05 변환기를 등록한다. */
    @Test
    void pdfConverterRegistersOnlyWhenEnabledAndConfigured(@TempDir Path dir) {
        var runner =
                new ApplicationContextRunner()
                        .withUserConfiguration(PdfQuoteConverterConfiguration.class)
                        .withBean(JsonMapper.class, () -> json);
        String enabled = "venfit.quote.extract-enabled=true";
        String url = "PDF_CONVERTER_URL=http://127.0.0.1:1";
        String token = "PDF_CONVERTER_TOKEN_FILE=" + dir.resolve("pdf.token");

        runner.withPropertyValues(enabled)
                .run(c -> assertThat(c).doesNotHaveBean(QuoteConverter.class));
        runner.withPropertyValues(enabled, url)
                .run(c -> assertThat(c).doesNotHaveBean(QuoteConverter.class));
        runner.withPropertyValues(enabled, token)
                .run(c -> assertThat(c).doesNotHaveBean(QuoteConverter.class));
        runner.withPropertyValues(
                        enabled,
                        "AGENT_API_URL=http://127.0.0.1:1",
                        "AGENT_API_TOKEN_FILE=" + dir.resolve("agent.token"))
                .run(c -> assertThat(c).doesNotHaveBean(QuoteConverter.class));
        runner.withPropertyValues(url, token)
                .run(c -> assertThat(c).doesNotHaveBean(QuoteConverter.class));
        runner.withPropertyValues(enabled, url, token)
                .run(c -> assertThat(c).hasSingleBean(PdfQuoteConverter.class));
    }
}
