package com.venfit.backend.agentclient;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.rfq.RfqApiTest;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;

class QuoteLimitStopTests extends RfqApiTest {
    @Autowired RunFinishes finishes;

    @ParameterizedTest
    @CsvSource({
        "true, true, false, EXTRACT_FAILED/CONVERTED",
        "true, false, false, EXTRACT_FAILED/FAILED",
        "false, true, false, REVIEWING/CONVERTED",
        "true, true, true, REVIEWING/CONVERTED"
    })
    void stoppingQuoteExtractOnlyFailsTheSamePdf(
            boolean samePdf, boolean converted, boolean reselected, String expected) {

        UUID[] ids =
                jdbc.sql(
                                """
                                WITH r AS (
                                    INSERT INTO venfit.rfq (tenant_id, purchase_request_line_id, rfq_type, snapshot, reply_deadline, created_by, status)
                                    SELECT tenant_id, purchase_request_line_id, 'STANDARD', '{}'::jsonb, now() + interval '5 days', 'P20101', 'OPEN'
                                    FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?::uuid RETURNING tenant_id, rfq_id
                                ), v AS (
                                    INSERT INTO venfit.rfq_vendor (tenant_id, rfq_id, vendor_id, selected_by, selected_at, recipient, status, reply_deadline, sent_at)
                                    SELECT tenant_id, rfq_id, 1014, 'P20101', now(), 'sales@v14.example', 'REPLY_WAIT', now() + interval '5 days', now()
                                    FROM r RETURNING tenant_id, rfq_vendor_id
                                ), m AS (
                                    INSERT INTO venfit.mail_message (tenant_id, direction, mailbox_id, message_id, rfq_vendor_id, sender, subject, received_at, process_status, reply_type, is_late)
                                    SELECT tenant_id, 'IN', 'IC', gen_random_uuid()::text, rfq_vendor_id, 'sales@v14.example', '견적서', now(), 'LINKED', 'QUOTE', false
                                    FROM v RETURNING tenant_id, rfq_vendor_id, mail_message_id
                                ), pdf AS (
                                    INSERT INTO venfit.raw_doc (tenant_id, document_key, storage_ref, sha256, captured_at)
                                    SELECT tenant_id, 'quote-pdf-' || gen_random_uuid(), 'quote.pdf', repeat('a', 64), now() FROM m RETURNING tenant_id, raw_doc_id
                                ), md AS (
                                    INSERT INTO venfit.raw_doc (tenant_id, document_key, storage_ref, sha256, captured_at)
                                    SELECT tenant_id, 'quote-md-' || gen_random_uuid(), 'quote.md', repeat('b', 64), now() FROM m RETURNING raw_doc_id
                                ), q AS (
                                    INSERT INTO venfit.quote (tenant_id, rfq_vendor_id, version_no, relation, mail_message_id, raw_doc_id, md_raw_doc_id, convert_status, source_locations, field_status, status, is_latest)
                                    SELECT m.tenant_id, m.rfq_vendor_id, 1, 'ORIGINAL', m.mail_message_id, pdf.raw_doc_id, md.raw_doc_id, 'CONVERTED', '{}'::jsonb, '{}'::jsonb, 'REVIEWING', false
                                    FROM m, pdf, md RETURNING quote_id, raw_doc_id
                                )
                                SELECT quote_id, raw_doc_id FROM q
                                """)
                        .param(LINE)
                        .query((rs, i) ->
                                new UUID[] {
                                    rs.getObject("quote_id", UUID.class),
                                    rs.getObject("raw_doc_id", UUID.class)
                                })
                        .single();
        if (!converted) {
            jdbc.sql("UPDATE venfit.quote SET md_raw_doc_id = NULL WHERE quote_id = ?")
                    .param(ids[0])
                    .update();
        }
        UUID extract = extraction();
        jdbc.sql(
                        "UPDATE venfit.task_run SET payload = jsonb_build_object('quoteId', ?::text, 'rawDocId', ?::text) WHERE task_run_id = ?")
                .params(ids[0], samePdf ? ids[1] : UUID.randomUUID(), extract)
                .update();

        if (reselected) {
            jdbc.sql(
                            """
                            INSERT INTO venfit.task_run (tenant_id, start_kind, event_id, task, status, purchase_request_id, purchase_request_line_id, actor, payload, created_at)
                            SELECT tenant_id, start_kind, gen_random_uuid()::text, task, 'PENDING', purchase_request_id, purchase_request_line_id, actor, payload, created_at + interval '1 second'
                            FROM venfit.task_run WHERE task_run_id = ?
                            """)
                    .param(extract)
                    .update();
        }
        finishes.finish(extract, RunFinishes.Status.STOPPED, "MODEL_CALL_LIMIT");
        assertThat(state(extract)).isEqualTo("STOPPED/MODEL_CALL_LIMIT");
        assertThat(
                        jdbc.sql(
                                        "SELECT status || '/' || convert_status FROM venfit.quote WHERE quote_id = ?")
                                .param(ids[0])
                                .query(String.class)
                                .single())
                .isEqualTo(expected);
        assertThat(
                        jdbc.sql(
                                        "SELECT count(*) FROM venfit.notification WHERE target_ref ->> 'quoteId' = ? AND kind = 'HUMAN_REVIEW'")
                                .param(ids[0].toString())
                                .query(Integer.class)
                                .single())
                .isEqualTo(samePdf && !reselected ? 1 : 0);
    }

    private UUID extraction() {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.task_run (tenant_id, start_kind, event_id, task, status, purchase_request_id, purchase_request_line_id, actor, started_at)
                        SELECT tenant_id, 'USER_ACTION', gen_random_uuid()::text, 'QUOTE_EXTRACT', 'RUNNING', purchase_request_id, purchase_request_line_id, 'P20101', now()
                        FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?::uuid RETURNING task_run_id
                        """)
                .param(LINE)
                .query(UUID.class)
                .single();
    }

    private String state(UUID run) {
        return jdbc.sql(
                        "SELECT status || '/' || COALESCE(stop_reason, '-') FROM venfit.task_run WHERE task_run_id = ?")
                .param(run)
                .query(String.class)
                .single();
    }
}
