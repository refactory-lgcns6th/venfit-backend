package com.venfit.backend.handoff;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.handoff.HandoffFixtures.ReadySetup;
import com.venfit.backend.rfq.RfqApiTest;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** U-022. 각 부분은 그 조회 API와 같은 값이어야 한다. */
class LineDetailTests extends RfqApiTest {

    private static final String LINES = "/api/v1/purchase-request-lines/";
    private static final OffsetDateTime LATER = OffsetDateTime.parse("2026-12-26T01:00:00Z");

    @Test
    void eachPartIsTheSameAsItsOwnApi() {
        ReadySetup s = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        UUID transfer = transfer("APPROVAL_WAIT", 0);
        jdbc.sql("UPDATE venfit.draft SET quote_comparison_id = ? WHERE draft_id = ?")
                .params(s.finalReviewId(), transfer)
                .update();
        var request = read("/api/v1/purchase-requests/10000000-0000-4000-8000-000000000001").data();
        var line = request.path("lines").path(0);

        var detail = detail();
        assertThat(detail.propertyNames())
                .containsExactlyInAnyOrder(
                        "purchaseRequestLineId",
                        "lineStatus",
                        "stage",
                        "onHold",
                        "recommendation",
                        "rfq",
                        "quotes",
                        "latestComparison",
                        "finalReview",
                        "selection",
                        "erpTransfers",
                        "nextActions");
        for (String field : List.of("purchaseRequestLineId", "lineStatus", "stage", "onHold")) {
            assertThat(detail.path(field)).as(field).isEqualTo(line.path(field));
        }
        assertThat(detail.path("nextActions")).isEqualTo(request.path("nextActions"));
        assertThat(detail.path("nextActions").findValuesAsString("type")).contains("SELECT_VENDOR");
        assertThat(detail.path("recommendation"))
                .isEqualTo(read(LINES + LINE + "/recommendation").data());
        assertThat(detail.path("rfq")).isEqualTo(read("/api/v1/rfqs/" + s.rfqId()).data());
        assertThat(quoteIds(detail)).containsExactly(id(s.q14()), id(s.q01()), id(s.q16()));
        assertThat(detail.path("quotes").path(0))
                .isEqualTo(read("/api/v1/quotes/" + s.q14()).data());
        assertThat(detail.path("latestComparison"))
                .isEqualTo(read("/api/v1/comparisons/" + s.comparisonId()).data());
        assertThat(detail.path("finalReview"))
                .isEqualTo(read("/api/v1/final-reviews/" + s.finalReviewId()).data());
        assertThat(detail.path("selection").isNull()).isTrue();

        selectVendor();
        assertThat(detail().path("selection").path("rfqVendorId").isString()).isTrue();
        assertThat(detail().path("finalReview").path("status").asString()).isEqualTo("CONFIRMED");
    }

    @Test
    void othersGetTheSameAnswerAsMissing() {
        var missing = read(LINES + UUID.randomUUID());
        login("P99999", Role.BUYER);
        var hidden = read(LINES + LINE);
        login("P20101", Role.REQUESTER, Role.ADMIN);
        assertThat(read(LINES + LINE).status()).isEqualTo(403);
        login("P20101", Role.BUYER);
        jdbc.sql("UPDATE venfit.purchase_request_line SET tenant_id = gen_random_uuid()").update();
        var otherTenant = read(LINES + LINE);
        for (var reply : List.of(missing, hidden, otherTenant)) {
            assertThat(reply.status()).isEqualTo(404);
            assertThat(reply.code()).isEqualTo("NOT_FOUND");
            assertThat(reply.body().path("error").path("message"))
                    .isEqualTo(missing.body().path("error").path("message"));
        }
    }

    @Test
    void recommendationStatesAreDistinguished() {
        assertThat(run().path("result").asString()).isEqualTo("RECOMMENDED");
        jdbc.sql("UPDATE venfit.eval_run SET result = 'NONE', none_reason = 'NO_CANDIDATE'")
                .update();
        assertThat(run().path("result").asString()).isEqualTo("NONE");
        jdbc.sql(
                        "UPDATE venfit.eval_run SET status = 'RANKING', result = NULL, none_reason = NULL, completed_at = NULL")
                .update();
        assertThat(run().path("status").asString()).isEqualTo("RANKING");
        assertThat(detail().path("stage").isNull()).isTrue();
        jdbc.sql("UPDATE venfit.eval_run SET status = 'FAILED'").update();
        assertThat(run().path("status").asString()).isEqualTo("FAILED");
        jdbc.sql("UPDATE venfit.eval_run SET status = 'DONE', result = 'LOOKUP_FAILED'").update();
        assertThat(run().path("result").asString()).isEqualTo("LOOKUP_FAILED");
    }

    @Test
    void nothingYetIsNullOrEmpty() {
        jdbc.sql("DELETE FROM venfit.eval_candidate").update();
        jdbc.sql("DELETE FROM venfit.eval_run").update();
        var detail = detail();
        for (String field :
                List.of(
                        "stage",
                        "recommendation",
                        "rfq",
                        "latestComparison",
                        "finalReview",
                        "selection")) {
            assertThat(detail.has(field)).as(field).isTrue();
            assertThat(detail.path(field).isNull()).as(field).isTrue();
        }
        for (String field : List.of("quotes", "erpTransfers", "nextActions")) {
            assertThat(detail.path(field).toString()).as(field).isEqualTo("[]");
        }
    }

    @Test
    void onlyTheLatestQuoteOfEachVendorAndTheCurrentReview() {
        ReadySetup s = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        UUID revised = quote(s.rv14(), "<second>");
        assertThat(quoteIds(detail())).containsExactly(id(revised), id(s.q01()), id(s.q16()));

        // 아직 읽는 중인 새 회신도 최신이다. 기한 뒤 견적은 반영하기로 해야 앞 견적을 대신한다.
        UUID reading = quote(s.rv14(), "<third>");
        jdbc.sql(
                        "UPDATE venfit.quote SET status = 'REVIEWING', is_latest = false, late_decision = 'PENDING' WHERE quote_id = ?")
                .param(reading)
                .update();
        jdbc.sql("UPDATE venfit.quote SET status = 'VALID', is_latest = true WHERE quote_id = ?")
                .param(revised)
                .update();
        assertThat(quoteIds(detail())).startsWith(id(revised));
        jdbc.sql("UPDATE venfit.quote SET late_decision = 'ACCEPTED' WHERE quote_id = ?")
                .param(reading)
                .update();
        assertThat(quoteIds(detail())).containsExactly(id(reading), id(s.q01()), id(s.q16()));

        jdbc.sql("UPDATE venfit.quote_comparison SET status = 'SUPERSEDED'").update();
        assertThat(detail().path("finalReview").isNull()).isTrue();
        assertThat(detail().path("latestComparison").path("status").asString())
                .isEqualTo("SUPERSEDED");
    }

    @Test
    void replacedQuoteDoesNotReturnWhenItsReplacementIsDeclined() {
        ReadySetup s = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        // 유일한 기한 뒤 견적을 반영하고 PDF를 바꾼 다음 새 판을 거절한 상태
        jdbc.sql(
                        "UPDATE venfit.quote SET status = 'SUPERSEDED', is_latest = false, late_decision = 'ACCEPTED' WHERE quote_id = ?")
                .param(s.q14())
                .update();
        UUID declined =
                jdbc.sql(
                                """
                                INSERT INTO venfit.quote (tenant_id, rfq_vendor_id, version_no, prev_quote_id, relation, mail_message_id, convert_status, source_locations, field_status, status, late_decision)
                                SELECT tenant_id, rfq_vendor_id, 2, quote_id, relation, mail_message_id, 'CONVERTED', '{}', '{}', 'INCOMPLETE', 'DECLINED' FROM venfit.quote WHERE quote_id = ?
                                RETURNING quote_id\
                                """)
                        .param(s.q14())
                        .query(UUID.class)
                        .single();
        assertThat(quoteIds(detail())).containsExactly(id(declined), id(s.q01()), id(s.q16()));
    }

    @Test
    void actionsOfOtherLinesAreLeftOut() {
        UUID other =
                jdbc.sql(
                                """
                                WITH l AS (INSERT INTO venfit.purchase_request_line (tenant_id, purchase_request_id, line_no, raw_text, line_status)
                                           SELECT tenant_id, purchase_request_id, 2, '둘째 행', 'REGISTERED' FROM venfit.purchase_request_line RETURNING tenant_id, purchase_request_line_id),
                                     e AS (INSERT INTO venfit.eval_run (tenant_id, purchase_request_line_id, trigger, request_key, status, criteria, result)
                                           SELECT tenant_id, purchase_request_line_id, 'PR_REGISTERED', 'other', 'DONE', '{}', 'RECOMMENDED' FROM l RETURNING tenant_id, eval_run_id),
                                     c AS (INSERT INTO venfit.eval_candidate (tenant_id, eval_run_id, vendor_id, business_reg_no, is_existing_supplier, erp_vendor_code, erp_trading_status, spec_match, status, rank, shown_round)
                                           SELECT e.tenant_id, e.eval_run_id, s.vendor_id, s.business_reg_no, s.is_existing_supplier, s.erp_vendor_code, s.erp_trading_status, s.spec_match, s.status, s.rank, s.shown_round
                                           FROM e, venfit.eval_candidate s WHERE s.rank = 1)
                                SELECT purchase_request_line_id FROM l\
                                """)
                        .query(UUID.class)
                        .single();
        var all =
                read("/api/v1/purchase-requests/10000000-0000-4000-8000-000000000001")
                        .data()
                        .path("nextActions");
        assertThat(all.valueStream().map(a -> a.path("purchaseRequestLineId").asString()).toList())
                .containsExactly(LINE, id(other));
        var own = detail().path("nextActions");
        assertThat(own.size()).isEqualTo(1);
        assertThat(own.path(0)).isEqualTo(all.path(0));
        var others = read(LINES + other).data().path("nextActions");
        assertThat(others.size()).isEqualTo(1);
        assertThat(others.path(0)).isEqualTo(all.path(1));
    }

    @Test
    void oneVendorsReplyLeavesTheOthersWaiting() {
        ReadySetup s = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        jdbc.sql("DELETE FROM venfit.quote_comparison_row").update();
        jdbc.sql(
                        "UPDATE venfit.rfq_vendor SET status = 'REPLY_WAIT', latest_quote_id = NULL, first_valid_quote_id = NULL WHERE rfq_vendor_id <> ?")
                .param(s.rv14())
                .update();
        jdbc.sql("DELETE FROM venfit.quote WHERE rfq_vendor_id <> ?").param(s.rv14()).update();
        var detail = detail();
        assertThat(detail.path("rfq").path("vendors").findValuesAsString("status"))
                .containsExactly("QUOTED", "REPLY_WAIT", "REPLY_WAIT");
        assertThat(quoteIds(detail)).containsExactly(id(s.q14()));
    }

    @Test
    void deletedLineStillOpensWithItsHistory() {
        ReadySetup s = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        UUID transfer = transfer("CLOSED", 0);
        jdbc.sql(
                        """
                        WITH d AS (INSERT INTO venfit.draft (tenant_id, kind, rfq_vendor_id, status, current_version_no)
                                   SELECT tenant_id, k, rfq_vendor_id, 'APPROVAL_WAIT', 1 FROM venfit.rfq_vendor, (VALUES ('RFQ_MAIL'), ('NOTICE_MAIL')) v(k)
                                   WHERE rfq_vendor_id = ? RETURNING tenant_id, draft_id)
                        INSERT INTO venfit.draft_version (tenant_id, draft_id, version_no, content, payload_hash) SELECT tenant_id, draft_id, 1, '{}', 'h' FROM d\
                        """)
                .param(s.rv14())
                .update();
        assertThat(detail().path("nextActions").size()).isGreaterThan(1);
        hold("HOLD");
        assertThat(detail().path("onHold").asBoolean()).isTrue();
        assertThat(detail().path("nextActions").size()).isZero();

        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET closed_at = '2026-12-28T00:00:00Z', closed_reason = 'LINE_DELETED'")
                .update();
        jdbc.sql("UPDATE venfit.rfq SET status = 'CLOSED'").update();
        var closed = detail();
        assertThat(closed.path("closedReason").asString()).isEqualTo("LINE_DELETED");
        assertThat(closed.path("closedAt").asString()).isEqualTo("2026-12-28T00:00:00Z");
        assertThat(closed.path("rfq").path("status").asString()).isEqualTo("CLOSED");
        assertThat(closed.path("quotes").size()).isEqualTo(3);
        assertThat(closed.path("finalReview").isObject()).isTrue();
        assertThat(closed.path("erpTransfers").path(0).path("draftId").asString())
                .isEqualTo(id(transfer));
        assertThat(closed.path("nextActions").size()).isEqualTo(1);
        assertThat(closed.path("nextActions").path(0).path("target").asString())
                .isEqualTo(value("SELECT draft_id FROM venfit.draft WHERE kind = 'NOTICE_MAIL'"));
    }

    @Test
    void everyTransferIsListedWithItsOwnReceipts() {
        ReadySetup s = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        UUID first = transfer("CLOSED", 0);
        receipt(first, s.rv14(), s.q14(), "REJECTED");
        UUID resent = transfer("DONE", 1);
        receipt(resent, s.rv14(), s.q14(), "RECEIVED");
        // 열려 있는 묶음은 품목행마다 하나뿐이다.
        UUID added = transfer("PARTIAL", 2);
        approve(added);
        receipt(added, s.rv01(), s.q01(), "RECEIVED");
        receipt(added, s.rv16(), s.q16(), "UNKNOWN");

        var transfers = detail().path("erpTransfers");
        assertThat(transfers.valueStream().map(t -> t.path("draftId").asString()).toList())
                .containsExactly(id(first), id(resent), id(added));
        assertThat(transfers.path(0).path("receipts").findValuesAsString("status"))
                .containsExactly("REJECTED");
        assertThat(transfers.path(0).path("approvedBy").isNull()).isTrue();
        assertThat(transfers.path(0).path("approvedAt").isNull()).isTrue();
        assertThat(transfers.path(1).path("receipts").findValuesAsString("status"))
                .containsExactly("RECEIVED");
        assertThat(transfers.path(2).path("status").asString()).isEqualTo("PARTIAL");
        assertThat(transfers.path(2).path("receipts").findValuesAsString("status"))
                .containsExactly("RECEIVED", "UNKNOWN");

        var own = read("/api/v1/erp-transfers/" + added).data();
        assertThat(own.path("approvedBy").asString()).isEqualTo("P20101");
        assertThat(transfers.path(2).propertyNames())
                .containsExactlyInAnyOrder(
                        "draftId",
                        "status",
                        "approvedBy",
                        "approvedAt",
                        "firstExecutedAt",
                        "receipts");
        for (String field : transfers.path(2).propertyNames()) {
            assertThat(transfers.path(2).path(field)).as(field).isEqualTo(own.path(field));
        }
    }

    @Test
    void newVersionReplacesTheReceiptButKeepsOnlyItsOwnApproval() {
        ReadySetup s = HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        UUID draft = transfer("CORRECTION_WAIT", 0);
        approve(draft);
        receipt(draft, s.rv14(), s.q14(), "REJECTED");
        receipt(draft, s.rv01(), s.q01(), "RECEIVED");
        assertThat(detail().path("erpTransfers").path(0).path("approvedBy").asString())
                .isEqualTo("P20101");

        jdbc.sql(
                        "INSERT INTO venfit.draft_version (tenant_id, draft_id, version_no, content, payload_hash) VALUES (?, ?, 2, '{}', 'h2')")
                .params(HandoffFixtures.TENANT, draft)
                .update();
        jdbc.sql("UPDATE venfit.draft SET current_version_no = 2 WHERE draft_id = ?")
                .param(draft)
                .update();
        receipt(draft, s.rv14(), s.q14(), "RECEIVED");
        var transfers = detail().path("erpTransfers");
        assertThat(transfers.size()).isEqualTo(1);
        var transfer = transfers.path(0);
        assertThat(transfer.path("approvedBy").isNull()).isTrue();
        assertThat(transfer.path("approvedAt").isNull()).isTrue();
        assertThat(transfer.path("receipts").findValuesAsString("status"))
                .containsExactly("RECEIVED", "RECEIVED");
        assertThat(count("handoff_receipt")).isEqualTo(3);
    }

    @Test
    void readingChangesNothing() {
        HandoffFixtures.insertThreeQuotedAndReviewed(jdbc);
        String before = saved();
        detail();
        detail();
        assertThat(saved()).isEqualTo(before);
        assertThat(ADAPTER.calls).isEmpty();
    }

    private JsonNode detail() {
        var reply = read(LINES + LINE);
        assertThat(reply.status()).as(reply.body().toString()).isEqualTo(200);
        return reply.data();
    }

    private JsonNode run() {
        return detail().path("recommendation").path("runs").path(0);
    }

    private static List<String> quoteIds(JsonNode detail) {
        return detail.path("quotes").valueStream().map(q -> q.path("quoteId").asString()).toList();
    }

    private static String id(UUID id) {
        return id.toString();
    }

    private UUID quote(UUID rfqVendorId, String messageId) {
        return HandoffFixtures.insertValidQuote(
                jdbc,
                rfqVendorId,
                messageId,
                "Q",
                new BigDecimal("190000.00"),
                new BigDecimal("95000.00"),
                9,
                LATER);
    }

    /** minutes는 묶음을 만든 순서다. */
    private UUID transfer(String status, int minutes) {
        return jdbc.sql(
                        """
                        WITH d AS (INSERT INTO venfit.draft (tenant_id, kind, purchase_request_line_id, status, current_version_no, created_at)
                                   VALUES (?, 'ERP_TRANSFER', ?, ?, 1, now() + make_interval(mins => ?)) RETURNING tenant_id, draft_id)
                        INSERT INTO venfit.draft_version (tenant_id, draft_id, version_no, content, payload_hash)
                        SELECT tenant_id, draft_id, 1, '{}', 'h' FROM d RETURNING draft_id\
                        """)
                .params(HandoffFixtures.TENANT, HandoffFixtures.LINE, status, minutes)
                .query(UUID.class)
                .single();
    }

    /** 묶음의 지금 버전을 승인한다. */
    private void approve(UUID draftId) {
        jdbc.sql(
                        """
                        INSERT INTO venfit.approval (tenant_id, draft_version_id, decision, effect_status, approved_payload_hash, approver_emp_no, decided_at)
                        SELECT tenant_id, draft_version_id, 'APPROVED', 'VALID', 'h', 'P20101', now() FROM venfit.draft_version WHERE draft_id = ?\
                        """)
                .param(draftId)
                .update();
    }

    private void receipt(UUID draftId, UUID rfqVendorId, UUID quoteId, String status) {
        jdbc.sql(
                        """
                        WITH dv AS (SELECT tenant_id, draft_version_id FROM venfit.draft_version WHERE draft_id = ? ORDER BY version_no DESC LIMIT 1),
                             e AS (INSERT INTO venfit.execution (tenant_id, action, target_type, target_id, request_key, payload_hash, status, started_at)
                                   SELECT tenant_id, 'ERP_QUOTE_TRANSFER', 'DRAFT_VERSION', draft_version_id, gen_random_uuid()::text, 'h', 'STARTED', now() FROM dv
                                   RETURNING execution_id)
                        INSERT INTO venfit.handoff_receipt (tenant_id, draft_version_id, rfq_vendor_id, quote_id, execution_id, status)
                        SELECT dv.tenant_id, dv.draft_version_id, ?, ?, e.execution_id, ? FROM dv, e\
                        """)
                .params(draftId, rfqVendorId, quoteId, status)
                .update();
    }

    private String saved() {
        return value(
                """
                SELECT concat_ws('/', (SELECT l.xmin::text || l::text FROM venfit.purchase_request_line l), (SELECT string_agg(v.xmin::text, ',') FROM venfit.rfq_vendor v),
                    (SELECT string_agg(q.xmin::text, ',') FROM venfit.quote q), (SELECT string_agg(c.xmin::text, ',') FROM venfit.quote_comparison c),
                    (SELECT count(*) FROM venfit.draft), (SELECT count(*) FROM venfit.execution), (SELECT count(*) FROM venfit.task_run), (SELECT count(*) FROM venfit.work_record))\
                """);
    }
}
