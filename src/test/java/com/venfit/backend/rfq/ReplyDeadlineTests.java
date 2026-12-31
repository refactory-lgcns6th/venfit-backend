package com.venfit.backend.rfq;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.rfq.FakeAdapter.Mail;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;

/** 회신 기한이 지난 업체(RFQ-06, E-06) */
class ReplyDeadlineTests extends RfqApiTest {

    private static final String REPLY_ALERTS = "notification WHERE kind = 'REPLY_STATUS'";

    @Autowired ReplyCollector collector;

    /** 보낸 순서대로 메일 번호가 1, 2다. */
    List<String> vendors;

    @BeforeEach
    void sendRequest() {
        vendors = request(1014L, 1001L);
        vendors.forEach(v -> approve(draft(v, "견적 요청"), key()));
    }

    @Test
    void onlyAVendorWhoseDeadlinePassedBecomesNoReply() {
        vendors.forEach(v -> prepare("REMINDER_MAIL", v));
        collector.collect();
        assertThat(statuses()).containsExactly("REPLY_WAIT", "REPLY_WAIT");
        pass(vendors.get(0));
        collector.collect();
        collector.collect();
        assertThat(statuses()).containsExactly("NO_REPLY", "REPLY_WAIT");
        assertThat(
                        count(
                                "work_record WHERE target_id = '"
                                        + vendors.get(0)
                                        + "' AND kind = 'STATUS_CHANGED' AND from_status = 'REPLY_WAIT' AND to_status = 'NO_REPLY'"))
                .isEqualTo(1);
        assertThat(
                        count(
                                "draft WHERE kind = 'REMINDER_MAIL' AND status = 'CLOSED' AND rfq_vendor_id = '"
                                        + vendors.get(0)
                                        + "'"))
                .isEqualTo(1);
        assertThat(
                        count(
                                "draft WHERE kind = 'REMINDER_MAIL' AND status = 'WRITING' AND rfq_vendor_id = '"
                                        + vendors.get(1)
                                        + "'"))
                .isEqualTo(1);
    }

    @Test
    void aFailedCollectionIsNotNoReply() {
        pass(vendors.get(0));
        ADAPTER.inboxDown = true;
        collector.collect();
        assertThat(statuses()).containsExactly("REPLY_WAIT", "REPLY_WAIT");
        ADAPTER.inboxDown = false;
        // 앞의 메일만 받고 뒤의 메일을 받지 못했으면 아직 다 확인한 것이 아니다.
        reply("7", "stranger@x.example", null);
        reply("8", "sales@v14.example", "1");
        ADAPTER.failRaw = "8";
        collector.collect();
        assertThat(statuses()).containsExactly("REPLY_WAIT", "REPLY_WAIT");
        ADAPTER.failRaw = null;
        collector.collect();
        assertThat(statuses()).containsExactly("REPLIED_NO_QUOTE", "REPLY_WAIT");
        assertThat(count(REPLY_ALERTS)).isZero();
    }

    @Test
    void oneAlertPerRfqDeadlineEvenWhenBothVendorsExpire() {
        jdbc.sql("UPDATE venfit.rfq_vendor SET reply_deadline = now() - interval '2 minutes'")
                .update();
        assertThat(collector.collect()).isTrue();
        assertThat(collector.collect()).isTrue();
        assertThat(statuses()).containsExactly("NO_REPLY", "NO_REPLY");
        assertThat(count(REPLY_ALERTS)).isEqualTo(1);
        assertThat(
                        count(
                                """
                                notification n JOIN venfit.rfq r ON n.event_id LIKE 'REPLY_STATUS/' || r.rfq_id || '/%'
                                JOIN venfit.purchase_request_line l ON l.purchase_request_line_id = r.purchase_request_line_id
                                WHERE n.kind = 'REPLY_STATUS' AND n.status = 'PENDING' AND n.recipient_emp_no = 'P20101'
                                  AND n.purchase_request_id = l.purchase_request_id
                                  AND n.target_ref = jsonb_build_object('purchaseRequestLineIds', jsonb_build_array(l.purchase_request_line_id))
                                  AND n.message = '회신 기한까지 답이 없는 업체가 있습니다.'
                                """))
                .isEqualTo(1);

        assertThat(
                        write(
                                        "/api/v1/rfqs/"
                                                + value("SELECT rfq_id FROM venfit.rfq")
                                                + "/deadline-decisions",
                                        key(),
                                        Map.of(
                                                "action",
                                                "EXTEND",
                                                "reason",
                                                "연휴",
                                                "rfqVendorIds",
                                                vendors,
                                                "newDeadlineAt",
                                                OffsetDateTime.now().plusDays(3).toString()))
                                .status())
                .isEqualTo(200);
        assertThat(collector.collect()).isTrue();
        assertThat(statuses()).containsExactly("REPLY_WAIT", "REPLY_WAIT");
        assertThat(count(REPLY_ALERTS)).isEqualTo(1);

        // 연장된 기한이 지날 때까지 기다리는 대신 두 업체의 기한을 함께 앞당긴다.
        jdbc.sql("UPDATE venfit.rfq_vendor SET reply_deadline = now() - interval '1 minute'")
                .update();
        assertThat(collector.collect()).isTrue();
        assertThat(statuses()).containsExactly("NO_REPLY", "NO_REPLY");
        assertThat(count(REPLY_ALERTS)).isEqualTo(2);
    }

    @Test
    void aBuyerChangeDoesNotCreateAnotherAlertForTheSameDeadline() {
        reply("7", "sales@v14.example", null);
        jdbc.sql("UPDATE venfit.rfq_vendor SET reply_deadline = now() - interval '1 minute'")
                .update();
        assertThat(collector.collect()).isTrue();
        assertThat(statuses()).containsExactly("REPLY_CHECK_WAIT", "NO_REPLY");
        assertThat(count(REPLY_ALERTS)).isEqualTo(1);

        jdbc.sql("UPDATE venfit.purchase_request SET buyer_emp_no = 'P20102'").update();
        jdbc.sql("UPDATE venfit.mail_message SET process_status = 'IGNORED' WHERE direction = 'IN'")
                .update();
        assertThat(collector.collect()).isTrue();
        assertThat(statuses()).containsExactly("NO_REPLY", "NO_REPLY");
        assertThat(count(REPLY_ALERTS)).isEqualTo(1);
    }

    @Test
    void noAlertWithoutABuyerOrForADeletedRequest() {
        jdbc.sql("UPDATE venfit.purchase_request SET deleted_at = now()").update();
        pass(vendors.get(0));
        assertThat(collector.collect()).isTrue();
        assertThat(statuses()).containsExactly("REPLY_WAIT", "REPLY_WAIT");
        assertThat(count(REPLY_ALERTS)).isZero();

        jdbc.sql("UPDATE venfit.purchase_request SET deleted_at = NULL, buyer_emp_no = NULL")
                .update();
        assertThat(collector.collect()).isTrue();
        assertThat(statuses()).containsExactly("NO_REPLY", "REPLY_WAIT");
        assertThat(count(REPLY_ALERTS)).isZero();
    }

    @Test
    void notificationFailureRollsBackTheTransitionAndAllowsRetry() {
        pass(vendors.get(0));
        jdbc.sql(
                        "ALTER TABLE venfit.notification ADD CONSTRAINT test_reply_alert CHECK (kind <> 'REPLY_STATUS')")
                .update();
        try {
            assertThat(collector.collect()).isFalse();
            assertThat(statuses()).containsExactly("REPLY_WAIT", "REPLY_WAIT");
            assertThat(count(REPLY_ALERTS)).isZero();
        } finally {
            jdbc.sql("ALTER TABLE venfit.notification DROP CONSTRAINT test_reply_alert").update();
        }
        assertThat(collector.collect()).isTrue();
        assertThat(statuses()).containsExactly("NO_REPLY", "REPLY_WAIT");
        assertThat(count(REPLY_ALERTS)).isEqualTo(1);
    }

    @Test
    void aReplyWithoutAnOwnerKeepsTheVendorInCheck() {
        reply("7", "sales@v14.example", null);
        collector.collect();
        assertThat(statuses()).containsExactly("REPLY_CHECK_WAIT", "REPLY_WAIT");
        assertThat(count(REPLY_ALERTS)).isZero();
        jdbc.sql("UPDATE venfit.mail_message SET process_status = 'IGNORED' WHERE direction = 'IN'")
                .update();
        collector.collect();
        assertThat(statuses()).containsExactly("REPLY_WAIT", "REPLY_WAIT");
        assertThat(count(REPLY_ALERTS)).isZero();
        jdbc.sql(
                        "UPDATE venfit.mail_message SET process_status = 'LINK_WAIT' WHERE direction = 'IN'")
                .update();
        collector.collect();
        pass(vendors.get(0));
        collector.collect();
        collector.collect();
        assertThat(statuses()).containsExactly("REPLY_CHECK_WAIT", "REPLY_WAIT");
        assertThat(
                        count(
                                "work_record WHERE target_id = '"
                                        + vendors.get(0)
                                        + "' AND kind = 'STATUS_CHANGED'"))
                .isEqualTo(3);
        assertThat(count(REPLY_ALERTS)).isZero();
        jdbc.sql("UPDATE venfit.mail_message SET process_status = 'IGNORED' WHERE direction = 'IN'")
                .update();
        collector.collect();
        assertThat(statuses()).containsExactly("NO_REPLY", "REPLY_WAIT");
    }

    @Test
    void heldOrClosedLinesAreLeftAlone() {
        vendors.forEach(this::pass);
        hold("HOLD");
        collector.collect();
        assertThat(statuses()).containsExactly("REPLY_WAIT", "REPLY_WAIT");
        assertThat(count(REPLY_ALERTS)).isZero();
        hold("RESUME");
        jdbc.sql("UPDATE venfit.purchase_request_line SET closed_at = now()").update();
        collector.collect();
        assertThat(statuses()).containsExactly("REPLY_WAIT", "REPLY_WAIT");
        assertThat(count(REPLY_ALERTS)).isZero();
        jdbc.sql("UPDATE venfit.purchase_request_line SET closed_at = NULL").update();
        collector.collect();
        assertThat(statuses()).containsExactly("NO_REPLY", "NO_REPLY");
    }

    @Test
    void aLateReplyAfterNoReplyIsStillHandled() {
        pass(vendors.get(0));
        collector.collect();
        reply("7", "sales@v14.example", "1");
        collector.collect();
        assertThat(statuses()).containsExactly("REPLIED_NO_QUOTE", "REPLY_WAIT");
        String mail =
                value(
                        "SELECT mail_message_id FROM venfit.mail_message WHERE direction = 'IN' AND is_late AND process_status = 'LINKED'");
        assertThat(
                        write("/tools/v1/received-messages/" + mail + "/classify", null, Map.of())
                                .data()
                                .path("replyType")
                                .asString())
                .isEqualTo("QUOTE");
        assertThat(count("quote WHERE late_decision = 'PENDING'")).isEqualTo(1);
    }

    /** 수집한 때가 아니라 받은 시각으로 본다. 정각까지 받은 회신은 기한이 지난 뒤에 수집해도 늦지 않다. */
    @ParameterizedTest
    @CsvSource({"-1, null", "0, null", "1, PENDING"})
    void onlyAReplyReceivedAfterTheDeadlineIsLate(int millisAfterDeadline, String lateDecision) {
        Instant deadline = Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.MILLIS);
        jdbc.sql(
                        "UPDATE venfit.rfq_vendor SET reply_deadline = ?::timestamptz WHERE rfq_vendor_id = ?::uuid")
                .params(deadline.toString(), vendors.get(0))
                .update();
        reply("7", "sales@v14.example", "1", deadline.plusMillis(millisAfterDeadline));
        collector.collect();
        assertThat(statuses()).containsExactly("REPLIED_NO_QUOTE", "REPLY_WAIT");
        write(
                "/tools/v1/received-messages/"
                        + value(
                                "SELECT mail_message_id FROM venfit.mail_message WHERE message_id = 'IN:7'")
                        + "/classify",
                null,
                Map.of());
        assertThat(value("SELECT is_late::text FROM venfit.mail_message WHERE message_id = 'IN:7'"))
                .isEqualTo(String.valueOf(millisAfterDeadline > 0));
        assertThat(value("SELECT late_decision FROM venfit.quote")).isEqualTo(lateDecision);
    }

    /** 늦게 온 회신을 연결한 뒤 기한을 늘려도 그 견적은 늦은 것이고, 늘린 뒤에 온 회신은 늦지 않다. */
    @Test
    void extendingTheDeadlineDoesNotMakeALateReplyOnTime() {
        vendors.forEach(this::pass);
        reply("7", "sales@v14.example", "1");
        collector.collect();
        assertThat(
                        write(
                                        "/api/v1/rfqs/"
                                                + value("SELECT rfq_id FROM venfit.rfq")
                                                + "/deadline-decisions",
                                        key(),
                                        Map.of(
                                                "action",
                                                "EXTEND",
                                                "reason",
                                                "연휴",
                                                "rfqVendorIds",
                                                vendors,
                                                "newDeadlineAt",
                                                OffsetDateTime.now().plusDays(3).toString()))
                                .status())
                .isEqualTo(200);
        reply("8", "sales@hangyeol.example", "2");
        collector.collect();
        for (String id : List.of("IN:7", "IN:8")) {
            write(
                    "/tools/v1/received-messages/"
                            + value(
                                    "SELECT mail_message_id FROM venfit.mail_message WHERE message_id = '"
                                            + id
                                            + "'")
                            + "/classify",
                    null,
                    Map.of());
        }
        assertThat(
                        vendors.stream()
                                .map(v ->
                                        value(
                                                "SELECT late_decision FROM venfit.quote WHERE rfq_vendor_id = '"
                                                        + v
                                                        + "'")))
                .containsExactly("PENDING", "null");
    }

    @Test
    void aReminderIsNotSentAfterTheDeadline() {
        prepare("REMINDER_MAIL", vendors.get(0));
        Draft draft = followup("REMINDER_MAIL", vendors.get(0));
        pass(vendors.get(0));
        int sends = ADAPTER.sends().size();
        collector.collect();
        assertThat(
                        value(
                                "SELECT status FROM venfit.draft WHERE draft_id = '"
                                        + draft.draftId()
                                        + "'"))
                .isEqualTo("CLOSED");
        assertThat(approve(draft, key()).code()).isEqualTo("VERSION_MISMATCH");
        assertThat(ADAPTER.sends()).hasSize(sends);
    }

    private void pass(String rfqVendorId) {
        jdbc.sql(
                        "UPDATE venfit.rfq_vendor SET reply_deadline = now() - interval '1 minute' WHERE rfq_vendor_id = ?::uuid")
                .param(rfqVendorId)
                .update();
    }

    static void reply(String id, String from, String inReplyTo) {
        reply(id, from, inReplyTo, Instant.now());
    }

    private static void reply(String id, String from, String inReplyTo, Instant receivedAt) {
        ADAPTER.inbox.add(
                new Mail(
                        id,
                        from,
                        inReplyTo,
                        "Subject: RE\nContent-Type: text/plain; charset=UTF-8\nContent-Transfer-Encoding: 8bit\n\n견적 합계 100원"
                                .getBytes(StandardCharsets.UTF_8),
                        receivedAt.toString()));
    }

    private List<String> statuses() {
        return vendors.stream()
                .map(v ->
                        value(
                                "SELECT status FROM venfit.rfq_vendor WHERE rfq_vendor_id = '"
                                        + v
                                        + "'"))
                .toList();
    }
}
