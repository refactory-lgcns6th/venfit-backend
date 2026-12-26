package com.venfit.backend.quote;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.venfit.backend.IntegrationTest;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;

/** QuoteExtractor 빈 없이도 앱이 뜨고, T-16은 REVIEWING을 유지하며 503을 준다. */
@IntegrationTest
class QuoteNoSeamBootTests {

    static final UUID TENANT = UUID.fromString("00000000-0000-4000-8000-0000000000c1");
    static final UUID LINE = UUID.fromString("10000000-0000-4000-8000-000000000011");

    @Autowired Quotes quotes;
    @Autowired JdbcClient jdbc;
    @Autowired MockMvc mvc;

    @Test
    void missingExtractorKeepsReviewingAndReturns503() throws Exception {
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
                                .content("{\"mailMessageId\":\"" + mailId + "\"}"))
                .andExpect(status().isServiceUnavailable());

        String status =
                jdbc.sql("SELECT status FROM venfit.quote WHERE quote_id = ?")
                        .param(quoteId)
                        .query(String.class)
                        .single();
        assertThat(status).isEqualTo("REVIEWING");
    }
}
