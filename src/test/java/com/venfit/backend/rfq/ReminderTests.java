package com.venfit.backend.rfq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

import com.venfit.backend.rfq.FakeAdapter.Mail;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** 일일 회신 확인과 독촉(RFQ-05, E-05) */
class ReminderTests extends RfqApiTest {

    private static final String KIND = "REMINDER_MAIL";
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final LocalDate MONDAY =
            LocalDate.now(KST).with(TemporalAdjusters.next(DayOfWeek.MONDAY));

    @Autowired Reminders reminders;
    @Autowired ReplyCollector collector;

    /** 보낸 순서대로 메일 번호가 1, 2다. */
    List<String> vendors;

    @BeforeEach
    void sendRequest() {
        vendors = request(1014L, 1001L);
        vendors.forEach(v -> approve(draft(v, "견적 요청"), key()));
        jdbc.sql("UPDATE venfit.rfq_vendor SET reply_deadline = now() + interval '30 days'")
                .update();
        ADAPTER.calls.clear();
    }

    @Test
    void runsOnlyOnWeekdaysFromNineToSix() {
        run(MONDAY, "08:59");
        run(MONDAY, "18:00");
        run(MONDAY.plusDays(5), "10:00");
        run(MONDAY.plusDays(6), "10:00");
        assertThat(ADAPTER.calls).isEmpty();
        assertThat(drafts()).isZero();
        run(MONDAY.plusDays(4), "17:59");
        assertThat(drafts()).isEqualTo(2);
        new ApplicationContextRunner()
                .withBean(Reminders.class, () -> mock())
                .withUserConfiguration(ReminderPolling.class)
                .run(c -> assertThat(c).doesNotHaveBean(ReminderPolling.class));
    }

    @Test
    void makesOneEmptyDraftADayAndNeverSendsIt() {
        Stream.of(1, 2)
                .map(i -> CompletableFuture.runAsync(() -> run(MONDAY, "10:00")))
                .toList()
                .forEach(CompletableFuture::join);
        run(MONDAY, "11:00");
        run(MONDAY.plusDays(1), "10:00");
        assertThat(
                        count(
                                "draft WHERE kind = 'REMINDER_MAIL' AND status = 'WRITING' AND current_version_no = 0"))
                .isEqualTo(2);
        assertThat(count("task_run WHERE task = 'REMINDER_DRAFT' AND start_kind = 'SCHEDULE'"))
                .isEqualTo(2);
        assertThat(
                        count(
                                "task_run WHERE event_id = 'daily-reply/"
                                        + MONDAY
                                        + "/"
                                        + vendors.getFirst()
                                        + "' AND payload -> 'rfqVendorIds' ->> 0 = '"
                                        + vendors.getFirst()
                                        + "'"))
                .isEqualTo(1);
        followup(KIND, vendors.getFirst());
        run(MONDAY.plusDays(2), "10:00");
        assertThat(drafts()).isEqualTo(2);
        assertThat(ADAPTER.sends()).isEmpty();
    }

    @Test
    void stopsAfterThreeRemindersToThatVendor() {
        for (int day = 0; day < 3; day++) {
            run(MONDAY.plusDays(day), "10:00");
            assertThat(
                            approve(followup(KIND, vendors.getFirst()), key())
                                    .data()
                                    .path("status")
                                    .asString())
                    .isEqualTo("SUCCEEDED");
            run(MONDAY.plusDays(day), "11:00");
            assertThat(
                            count(
                                    "draft WHERE kind = 'REMINDER_MAIL' AND status = 'WRITING' AND rfq_vendor_id = '"
                                            + vendors.getFirst()
                                            + "'"))
                    .isZero();
        }
        run(MONDAY.plusDays(3), "10:00");
        assertThat(
                        count(
                                "draft WHERE kind = 'REMINDER_MAIL' AND rfq_vendor_id = '"
                                        + vendors.getFirst()
                                        + "'"))
                .isEqualTo(3);
        assertThat(
                        count(
                                "draft WHERE kind = 'REMINDER_MAIL' AND rfq_vendor_id = '"
                                        + vendors.get(1)
                                        + "'"))
                .isEqualTo(1);
        prepare(KIND, vendors.getFirst());
        assertThat(approve(followup(KIND, vendors.getFirst()), key()).code())
                .isEqualTo("SEND_LIMIT_REACHED");
        assertThat(ADAPTER.sends()).hasSize(3);
    }

    @Test
    void nothingIsMadeOrSentWhileRepliesCannotBeChecked() {
        ADAPTER.inboxDown = true;
        run(MONDAY, "10:00");
        assertThat(drafts()).isZero();
        ADAPTER.inboxDown = false;
        run(MONDAY, "11:00");
        Draft draft = followup(KIND, vendors.getFirst());
        ADAPTER.inboxDown = true;
        var refused = approve(draft, key());
        assertThat(refused.status()).isEqualTo(503);
        assertThat(refused.code()).isEqualTo("MAIL_UNAVAILABLE");
        assertThat(statuses()).containsExactly("REPLY_CHECK_WAIT", "REPLY_WAIT");
        assertThat(
                        count(
                                "approval WHERE draft_version_id IN (SELECT draft_version_id FROM venfit.draft_version WHERE draft_id = '"
                                        + draft.draftId()
                                        + "')"))
                .isZero();
        assertThat(ADAPTER.sends()).isEmpty();
        ADAPTER.inboxDown = false;
        collector.collect();
        assertThat(statuses()).containsExactly("REPLY_WAIT", "REPLY_WAIT");
        assertThat(
                        count(
                                "work_record WHERE target_type = 'RFQ_VENDOR' AND from_status = 'REPLY_CHECK_WAIT' AND to_status = 'REPLY_WAIT'"))
                .isEqualTo(1);
        assertThat(approve(draft, key()).status()).isEqualTo(202);
        assertThat(ADAPTER.sends()).hasSize(1);
    }

    @Test
    void aReminderIsRefusedWhenTheErpRequestIsClosed() {
        run(MONDAY, "10:00");
        Draft draft = followup(KIND, vendors.getFirst());
        ADAPTER.pr = "CLOSED";
        var refused = approve(draft, key());
        assertThat(refused.status()).isEqualTo(409);
        assertThat(refused.code()).isEqualTo("ERP_NOT_READY");
        assertThat(refused.body().path("error").path("details").get(0).asString())
                .isEqualTo("CLOSED");
        assertThat(ADAPTER.sends()).isEmpty();
    }

    /** 회신을 수집하는 동안 종결돼도 처음 승인과 멈춘 발송의 재개 모두 메일을 보내지 않는다. */
    @Test
    void aRequestClosedWhileCollectingRepliesGetsNoReminder() {
        run(MONDAY, "10:00");
        Draft draft = followup(KIND, vendors.getFirst());
        ADAPTER.duringRaw = () -> ADAPTER.pr = "CLOSED";
        reply("7", "someone@elsewhere.example", null);
        assertThat(approve(draft, key()).code()).isEqualTo("ERP_NOT_READY");
        assertThat(ADAPTER.pr).isEqualTo("CLOSED");
        assertThat(ADAPTER.sends()).isEmpty();

        ADAPTER.pr = "APPROVED";
        ADAPTER.send = "QUEUED";
        ADAPTER.result = "QUEUED";
        String execution = approve(draft, key()).data().path("executionId").asString();
        assertThat(ADAPTER.sends()).hasSize(1);
        ADAPTER.send = "SENT";
        reply("8", "someone@elsewhere.example", null);
        assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("UNKNOWN");
        assertThat(ADAPTER.pr).isEqualTo("CLOSED");
        assertThat(ADAPTER.sends()).hasSize(1);
    }

    @Test
    void vendorsThatNeedNoReminderAreLeftOut() {
        hold("HOLD");
        run(MONDAY, "10:00");
        assertThat(drafts()).isZero();
        hold("RESUME");
        jdbc.sql("UPDATE venfit.rfq_vendor SET reply_deadline = ?::timestamptz")
                .param(MONDAY + "T10:00:00+09:00")
                .update();
        run(MONDAY, "10:00");
        assertThat(drafts()).isZero();
        jdbc.sql("UPDATE venfit.rfq_vendor SET reply_deadline = now() + interval '30 days'")
                .update();
        // 첫 업체는 회신이 왔고, 둘째 업체는 누구의 것인지 모르는 회신이 있다.
        reply("7", "sales@v14.example", "1");
        reply("8", "sales@hangyeol.example", null);
        run(MONDAY, "10:00");
        assertThat(drafts()).isZero();
        jdbc.sql(
                        "UPDATE venfit.mail_message SET process_status = 'IGNORED' WHERE message_id = 'IN:8'")
                .update();
        selectVendor();
        run(MONDAY, "10:00");
        assertThat(drafts()).isZero();
        jdbc.sql("DELETE FROM venfit.quote_comparison").update();
        run(MONDAY, "10:00");
        assertThat(value("SELECT rfq_vendor_id FROM venfit.draft WHERE kind = 'REMINDER_MAIL'"))
                .isEqualTo(vendors.get(1));
    }

    @Test
    void aNewReplyEndsOnlyThatVendorsReminder() {
        run(MONDAY, "10:00");
        Draft replied = followup(KIND, vendors.get(0));
        Draft waiting = followup(KIND, vendors.get(1));
        reply("7", "sales@v14.example", "1");
        String key = key();
        assertThat(approve(replied, key).code()).isEqualTo("ALREADY_REPLIED");
        assertThat(approve(replied, key).code()).isEqualTo("ALREADY_REPLIED");
        assertThat(ADAPTER.sends()).isEmpty();
        assertThat(status(replied)).isEqualTo("CLOSED");
        assertThat(status(waiting)).isEqualTo("APPROVAL_WAIT");
        assertThat(tool(KIND, vendors.get(0)).status()).isEqualTo(404);
    }

    /** 누구의 것인지 모르는 회신이 있으면 초안은 두고 보내지만 않는다. 다른 업체의 것이면 그 초안을 다시 승인할 수 있다. */
    @Test
    void anUnlinkedReplyOnlyHoldsTheReminder() {
        run(MONDAY, "10:00");
        followup(KIND, vendors.get(0));
        Draft waiting = followup(KIND, vendors.get(1));
        jdbc.sql("UPDATE venfit.rfq_vendor SET recipient = 'sales@hangyeol.example'").update();
        reply("8", "sales@hangyeol.example", null);
        var refused = approve(waiting, key());
        assertThat(refused.code()).isEqualTo("ALREADY_REPLIED");
        assertThat(refused.body().path("error").path("message").asString()).contains("연결되지 않은 회신");
        assertThat(status(waiting)).isEqualTo("APPROVAL_WAIT");
        assertThat(ADAPTER.sends()).isEmpty();
        assertThat(
                        write(
                                        "/api/v1/received-messages/"
                                                + value(
                                                        "SELECT mail_message_id FROM venfit.mail_message WHERE message_id = 'IN:8'")
                                                + "/links",
                                        null,
                                        Map.of(
                                                "rfqVendorIds",
                                                List.of(vendors.get(0)),
                                                "replyType",
                                                "ACK"))
                                .status())
                .isEqualTo(200);
        assertThat(
                        count(
                                "draft WHERE kind = 'REMINDER_MAIL' AND status = 'CLOSED' AND rfq_vendor_id = '"
                                        + vendors.get(0)
                                        + "'"))
                .isEqualTo(1);
        assertThat(approve(waiting, key()).data().path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(ADAPTER.sends()).hasSize(1);
    }

    /** 독촉의 받는 주소를 바꿔도 처음 보낸 주소에서 온 회신을 놓치지 않는다. */
    @Test
    void aReplyFromTheFirstAddressIsStillACandidate() {
        run(MONDAY, "10:00");
        Draft draft = followup(KIND, vendors.getFirst());
        var edited =
                call(patch("/api/v1/mail-drafts/" + draft.draftId())
                                .header("If-Match", draft.hash())
                                .contentType("application/json")
                                .content(
                                        json.writeValueAsString(
                                                Map.of("to", List.of("other@v14.example")))))
                        .data();
        reply("8", "SALES@v14.example", null);
        collector.collect();
        assertThat(
                        value(
                                "SELECT candidate_bindings -> 0 ->> 'rfqVendorId' FROM venfit.mail_message WHERE message_id = 'IN:8'"))
                .isEqualTo(vendors.getFirst());
        assertThat(statuses()).containsExactly("REPLY_CHECK_WAIT", "REPLY_WAIT");
        Draft next =
                new Draft(
                        vendors.getFirst(),
                        draft.draftId(),
                        edited.path("versionNo").asInt(),
                        edited.path("payloadHash").asString());
        assertThat(approve(next, key()).code()).isEqualTo("ALREADY_REPLIED");
        assertThat(ADAPTER.sends()).isEmpty();
    }

    @Test
    void aReminderBeingSentIsSettledBeforeAnythingElse() {
        run(MONDAY, "10:00");
        Draft draft = followup(KIND, vendors.getFirst());
        ADAPTER.send = "QUEUED";
        ADAPTER.result = "QUEUED";
        String execution = approve(draft, key()).data().path("executionId").asString();
        run(MONDAY.plusDays(1), "10:00");
        assertThat(
                        count(
                                "draft WHERE kind = 'REMINDER_MAIL' AND rfq_vendor_id = '"
                                        + vendors.getFirst()
                                        + "'"))
                .isEqualTo(1);
        reply("7", "sales@v14.example", "1");
        collector.collect();
        assertThat(status(draft)).isEqualTo("EXECUTING");
        // 회신이 온 뒤에는 결과를 확인하면서도 새로 보내지 않는다.
        ADAPTER.send = "SENT";
        int sends = ADAPTER.sends().size();
        assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("UNKNOWN");
        assertThat(ADAPTER.sends()).hasSize(sends);
        jdbc.sql("UPDATE venfit.execution SET external_ref = '99' WHERE execution_id = ?::uuid")
                .param(execution)
                .update();
        ADAPTER.result = "FAILED";
        assertThat(reconcile(execution).data().path("status").asString()).isEqualTo("FAILED");
        assertThat(status(draft)).isEqualTo("CLOSED");
    }

    private void run(LocalDate date, String time) {
        reminders.run(
                Clock.fixed(
                        date.atTime(LocalTime.parse(time)).atZone(KST).toInstant(),
                        ZoneId.of("UTC")));
    }

    private static void reply(String id, String from, String inReplyTo) {
        ADAPTER.inbox.add(
                new Mail(
                        id,
                        from,
                        inReplyTo,
                        "Subject: RE\n\nok".getBytes(StandardCharsets.UTF_8),
                        Instant.now().toString()));
    }

    private int drafts() {
        return count("draft WHERE kind = 'REMINDER_MAIL'");
    }

    private String status(Draft draft) {
        return value("SELECT status FROM venfit.draft WHERE draft_id = '" + draft.draftId() + "'");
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
