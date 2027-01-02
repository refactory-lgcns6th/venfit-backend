package com.venfit.backend.quote;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/** 견적 통합 시험 공통 SQL·회신 데이터 도우미. */
final class QuoteFixtures {

    static final UUID TENANT = UUID.fromString("00000000-0000-4000-8000-0000000000c1");
    static final UUID LINE = UUID.fromString("10000000-0000-4000-8000-000000000011");

    private QuoteFixtures() {}

    static List<String> validationAlerts(JdbcClient jdbc, UUID quoteId) {
        return jdbc.sql(
                        "SELECT kind FROM venfit.notification WHERE event_id LIKE 'E-07/%' AND target_ref ->> 'quoteId' = ?")
                .param(quoteId.toString())
                .query(String.class)
                .list();
    }

    record RfqSetup(UUID rfqId, UUID v14, UUID v01, UUID v16) {}

    static RfqSetup insertRfqAndThreeVendors(JdbcClient jdbc, OffsetDateTime deadline) {
        return insertRfqAndThreeVendors(jdbc, LINE, deadline);
    }

    static RfqSetup insertRfqAndThreeVendors(
            JdbcClient jdbc, UUID lineId, OffsetDateTime deadline) {
        UUID rfqId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.rfq (tenant_id, purchase_request_line_id, rfq_type, snapshot, reply_deadline, created_by, status)
                                VALUES (?, ?, 'STANDARD', '{}'::jsonb, ?, 'P20101', 'OPEN') RETURNING rfq_id\
                                """)
                        .params(TENANT, lineId, deadline)
                        .query(UUID.class)
                        .single();
        UUID v14 = insertVendor(jdbc, rfqId, 1014L, "sales@v14.example", deadline);
        UUID v01 = insertVendor(jdbc, rfqId, 1001L, "sales@hangyeol.example", deadline);
        UUID v16 = insertVendor(jdbc, rfqId, 1016L, "sales@v16.example", deadline);
        return new RfqSetup(rfqId, v14, v01, v16);
    }

    static UUID insertVendor(
            JdbcClient jdbc, UUID rfqId, long vendorId, String recipient, OffsetDateTime deadline) {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.rfq_vendor (tenant_id, rfq_id, vendor_id, selected_by, selected_at, recipient, status, reply_deadline, sent_at)
                        VALUES (?, ?, ?, 'P20101', now(), ?, 'REPLY_WAIT', ?, now()) RETURNING rfq_vendor_id\
                        """)
                .params(TENANT, rfqId, vendorId, recipient, deadline)
                .query(UUID.class)
                .single();
    }

    static UUID insertReplyFromResource(
            JdbcClient jdbc,
            JsonMapper json,
            UUID rfqVendorId,
            String resourceName,
            String replyType,
            OffsetDateTime receivedAt,
            boolean isLate)
            throws Exception {
        Map<?, ?> parsed = readReplyJson(json, resourceName);
        String messageId = parsed.get("message_id").toString() + "-" + UUID.randomUUID();
        return insertReply(
                jdbc,
                rfqVendorId,
                messageId,
                parsed.get("sender").toString(),
                parsed.get("subject").toString(),
                parsed.get("body").toString(),
                replyType,
                receivedAt,
                isLate,
                null);
    }

    static UUID insertReply(
            JdbcClient jdbc,
            UUID rfqVendorId,
            String messageId,
            String sender,
            String subject,
            String body,
            String replyType,
            OffsetDateTime receivedAt,
            boolean isLate,
            String attachmentsJson) {
        UUID mailId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.mail_message (
                                    tenant_id, direction, mailbox_id, message_id, rfq_vendor_id,
                                    sender, subject, received_at, attachments, process_status, reply_type, is_late
                                ) VALUES (?, 'IN', 'IC', ?, ?, ?, ?, ?, ?::jsonb, 'LINKED', ?, ?)
                                RETURNING mail_message_id\
                                """)
                        .params(
                                TENANT,
                                messageId,
                                rfqVendorId,
                                sender,
                                subject,
                                receivedAt,
                                attachmentsJson,
                                replyType,
                                isLate)
                        .query(UUID.class)
                        .single();
        TestQuoteSupport.MAIL_BODIES.put(mailId, body);
        return mailId;
    }

    /** 선정을 마친 품목행으로 만든다. */
    static void confirmSelection(JdbcClient jdbc, UUID rfqVendorId) {
        jdbc.sql(
                        """
                        INSERT INTO venfit.quote_comparison (tenant_id, purchase_request_line_id, version_no, kind, basis_qty, basis_uom, assumed_order_date, calendar_key, status,
                            selected_rfq_vendor_id, selected_quote_id, selection_reason, selected_by, selected_at)
                        SELECT tenant_id, ?, 99, 'FINAL_REVIEW', 2, 'EA', '2027-01-01', 'KR_DEFAULT:v1', 'CONFIRMED', rfq_vendor_id, latest_quote_id, '시험', 'P20101', now()
                        FROM venfit.rfq_vendor WHERE rfq_vendor_id = ?\
                        """)
                .params(LINE, rfqVendorId)
                .update();
    }

    static Map<?, ?> readReplyJson(JsonMapper json, String resourceName) throws Exception {
        try (InputStream in = QuoteFixtures.class.getResourceAsStream("/quote/" + resourceName)) {
            if (in == null) {
                throw new IllegalStateException("Missing test resource: /quote/" + resourceName);
            }
            return json.readValue(new String(in.readAllBytes(), StandardCharsets.UTF_8), Map.class);
        }
    }
}
