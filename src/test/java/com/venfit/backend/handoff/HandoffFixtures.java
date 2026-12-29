package com.venfit.backend.handoff;

import com.venfit.backend.common.ToolRun;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** handoff 통합 시험용 SQL 픽스처(앞 단계 견적·비교표·최종 검토판 적재). */
final class HandoffFixtures {

    static final UUID TENANT = UUID.fromString("00000000-0000-4000-8000-0000000000c1");
    static final UUID PR = UUID.fromString("10000000-0000-4000-8000-000000000001");
    static final UUID LINE = UUID.fromString("10000000-0000-4000-8000-000000000011");
    static final ToolRun TOOL_RUN =
            new ToolRun(
                    UUID.fromString("10000000-0000-4000-8000-000000000099"),
                    "FINAL_REVIEW",
                    "P20101");

    private HandoffFixtures() {}

    record ReadySetup(
            UUID rfqId,
            UUID rv14,
            UUID q14,
            UUID rv01,
            UUID q01,
            UUID rv16,
            UUID q16,
            UUID comparisonId,
            UUID finalReviewId) {}

    /** 3개 업체(V14, V01, V16) 유효 견적 + 비교표 + 최종 검토판을 SQL로 직접 적재한다. */
    static ReadySetup insertThreeQuotedAndReviewed(JdbcClient jdbc) {
        OffsetDateTime t = OffsetDateTime.of(2026, 12, 25, 1, 0, 0, 0, ZoneOffset.UTC);
        UUID rfqId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.rfq (tenant_id, purchase_request_line_id, rfq_type, snapshot, reply_deadline, created_by, status)
                                VALUES (?, ?, 'STANDARD', '{}'::jsonb, ?, 'P20101', 'OPEN') RETURNING rfq_id\
                                """)
                        .params(TENANT, LINE, t.plusDays(5))
                        .query(UUID.class)
                        .single();

        UUID rv14 = insertVendor(jdbc, rfqId, 1014L, "sales@v14.example", "7000000107", t);
        UUID rv01 =
                insertVendor(
                        jdbc,
                        rfqId,
                        1001L,
                        "sales@hangyeol.example",
                        "7000000108",
                        t.plusSeconds(1));
        UUID rv16 =
                insertVendor(
                        jdbc, rfqId, 1016L, "sales@v16.example", "7000000109", t.plusSeconds(2));

        UUID q14 =
                insertValidQuote(
                        jdbc,
                        rv14,
                        "<m-v14@t>",
                        "V14-Q1",
                        new BigDecimal("196000.00"),
                        new BigDecimal("98000.00"),
                        10,
                        t);
        UUID q01 =
                insertValidQuote(
                        jdbc,
                        rv01,
                        "<m-v01@t>",
                        "V01-Q1",
                        new BigDecimal("208000.00"),
                        new BigDecimal("104000.00"),
                        14,
                        t);
        UUID q16 =
                insertValidQuote(
                        jdbc,
                        rv16,
                        "<m-v16@t>",
                        "V16-Q1",
                        new BigDecimal("202000.00"),
                        new BigDecimal("101000.00"),
                        12,
                        t);

        UUID compId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.quote_comparison (
                                    tenant_id, purchase_request_line_id, version_no, kind, basis_qty, basis_uom,
                                    assumed_order_date, calendar_key, status, requested_by
                                ) VALUES (?, ?, 1, 'COMPARISON', 2, 'EA', '2026-12-25', 'KR_DEFAULT:v1', 'READY', 'P20101')
                                RETURNING quote_comparison_id\
                                """)
                        .params(TENANT, LINE)
                        .query(UUID.class)
                        .single();

        insertCompRow(
                jdbc,
                compId,
                rv14,
                q14,
                new BigDecimal("196000.00"),
                new BigDecimal("98000.00"),
                LocalDate.of(2027, 1, 4),
                null,
                null);
        insertCompRow(
                jdbc,
                compId,
                rv01,
                q01,
                new BigDecimal("208000.00"),
                new BigDecimal("104000.00"),
                LocalDate.of(2027, 1, 8),
                null,
                null);
        insertCompRow(
                jdbc,
                compId,
                rv16,
                q16,
                new BigDecimal("202000.00"),
                new BigDecimal("101000.00"),
                LocalDate.of(2027, 1, 6),
                null,
                null);

        UUID reviewId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.quote_comparison (
                                    tenant_id, purchase_request_line_id, version_no, kind, basis_qty, basis_uom,
                                    assumed_order_date, calendar_key, status, ranking_basis, requested_by
                                ) VALUES (?, ?, 2, 'FINAL_REVIEW', 2, 'EA', '2026-12-25', 'KR_DEFAULT:v1', 'READY',
                                          ?::jsonb, 'P20101')
                                RETURNING quote_comparison_id\
                                """)
                        .params(
                                TENANT,
                                LINE,
                                "{\"basis\":\"BASE\",\"basisQuoteComparisonId\":\""
                                        + compId
                                        + "\"}")
                        .query(UUID.class)
                        .single();

        insertCompRow(
                jdbc,
                reviewId,
                rv14,
                q14,
                new BigDecimal("196000.00"),
                new BigDecimal("98000.00"),
                LocalDate.of(2027, 1, 4),
                true,
                1);
        insertCompRow(
                jdbc,
                reviewId,
                rv16,
                q16,
                new BigDecimal("202000.00"),
                new BigDecimal("101000.00"),
                LocalDate.of(2027, 1, 6),
                true,
                2);
        insertCompRow(
                jdbc,
                reviewId,
                rv01,
                q01,
                new BigDecimal("208000.00"),
                new BigDecimal("104000.00"),
                LocalDate.of(2027, 1, 8),
                true,
                3);

        return new ReadySetup(rfqId, rv14, q14, rv01, q01, rv16, q16, compId, reviewId);
    }

    static UUID insertVendor(
            JdbcClient jdbc,
            UUID rfqId,
            long vendorId,
            String recipient,
            String erpRfqNo,
            OffsetDateTime selectedAt) {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.rfq_vendor (
                            tenant_id, rfq_id, vendor_id, selected_by, selected_at, recipient, reply_deadline, status, erp_rfq_no
                        ) VALUES (?, ?, ?, 'P20101', ?, ?, ?, 'QUOTED', ?) RETURNING rfq_vendor_id\
                        """)
                .params(
                        TENANT,
                        rfqId,
                        vendorId,
                        selectedAt,
                        recipient,
                        selectedAt.plusDays(5),
                        erpRfqNo)
                .query(UUID.class)
                .single();
    }

    static UUID insertValidQuote(
            JdbcClient jdbc,
            UUID rfqVendorId,
            String msgId,
            String quoteNo,
            BigDecimal finalAmount,
            BigDecimal unitPrice,
            int leadTimeDays,
            OffsetDateTime receivedAt) {
        UUID mailId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.mail_message (
                                    tenant_id, direction, mailbox_id, message_id, rfq_vendor_id,
                                    sender, subject, received_at, process_status, reply_type
                                ) VALUES (?, 'IN', 'IC', ?, ?, 's@test', 'RE', ?, 'LINKED', 'QUOTE') RETURNING mail_message_id\
                                """)
                        .params(TENANT, msgId, rfqVendorId, receivedAt)
                        .query(UUID.class)
                        .single();

        Integer maxVer =
                jdbc.sql(
                                "SELECT COALESCE(MAX(version_no), 0) FROM venfit.quote WHERE rfq_vendor_id = ?")
                        .param(rfqVendorId)
                        .query(Integer.class)
                        .single();
        if (maxVer > 0) {
            jdbc.sql(
                            "UPDATE venfit.quote SET is_latest = false, status = 'SUPERSEDED' WHERE rfq_vendor_id = ? AND is_latest = true")
                    .param(rfqVendorId)
                    .update();
        }

        UUID quoteId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.quote (
                                    tenant_id, rfq_vendor_id, version_no, relation, mail_message_id, convert_status,
                                    vendor_quote_no, raw_item_text, item_match, quoted_qty, uom,
                                    final_amount, unit_price, lead_time_days, lead_time_basis, valid_until,
                                    source_locations, field_status, status, is_latest
                                ) VALUES (?, ?, ?, ?, ?, 'CONVERTED', ?, '글라스 리프트 핀', '{"matched":true}'::jsonb, 2, 'EA',
                                          ?, ?, ?, 'CALENDAR_DAYS', '2027-01-31', '{}'::jsonb, '{}'::jsonb, 'VALID', true)
                                RETURNING quote_id\
                                """)
                        .params(
                                TENANT,
                                rfqVendorId,
                                maxVer + 1,
                                maxVer == 0 ? "ORIGINAL" : "REVISED",
                                mailId,
                                quoteNo,
                                finalAmount,
                                unitPrice,
                                leadTimeDays)
                        .query(UUID.class)
                        .single();

        jdbc.sql(
                        """
                        UPDATE venfit.rfq_vendor
                        SET latest_quote_id = ?, first_valid_quote_id = COALESCE(first_valid_quote_id, ?), status = 'QUOTED'
                        WHERE rfq_vendor_id = ?\
                        """)
                .params(quoteId, quoteId, rfqVendorId)
                .update();
        return quoteId;
    }

    private static void insertCompRow(
            JdbcClient jdbc,
            UUID compId,
            UUID rvId,
            UUID quoteId,
            BigDecimal finalAmount,
            BigDecimal unitPrice,
            LocalDate arrival,
            Boolean meetsRequired,
            Integer rank) {
        jdbc.sql(
                        """
                        INSERT INTO venfit.quote_comparison_row (
                            tenant_id, quote_comparison_id, rfq_vendor_id, quote_id, inclusion,
                            final_amount, unit_price, lead_time_kind, expected_arrival_date,
                            meets_requested_date, meets_required, rank
                        ) VALUES (?, ?, ?, ?, 'INCLUDED', ?, ?, 'LEAD_DAYS', ?, true, ?, ?)\
                        """)
                .params(
                        TENANT,
                        compId,
                        rvId,
                        quoteId,
                        finalAmount,
                        unitPrice,
                        arrival,
                        meetsRequired,
                        rank)
                .update();
    }
}
