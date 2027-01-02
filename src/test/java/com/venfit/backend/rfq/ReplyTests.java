package com.venfit.backend.rfq;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.rfq.FakeAdapter.Mail;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;

/** 회신 수집, U-059, U-060, T-31과 견적요청에서 회신까지의 흐름 */
@RecordApplicationEvents
@ExtendWith(OutputCaptureExtension.class)
class ReplyTests extends RfqApiTest {

    static final String QUOTE = "견적을 보내 드립니다.\n합계: 196,000원\n납기: 발주 후 10일";

    @Autowired ReplyCollector collector;
    @Autowired Replies replies;
    @Autowired AttachmentStore files;

    @Test
    void requestToReplies(CapturedOutput output, ApplicationEvents events) {
        var ids = request(1014L, 1001L, 1016L);
        var drafts = ids.stream().map(id -> draft(id, "견적 요청")).toList();
        var executions =
                drafts.stream()
                        .map(d -> approve(d, key()).data().path("executionId").asString())
                        .toList();
        assertThat(executions)
                .allSatisfy(e ->
                        assertThat(read("/api/v1/mail-sends/" + e).data().path("status").asString())
                                .isEqualTo("SUCCEEDED"));
        // 받은 메일의 번호는 보낸 메일의 번호(1~3)와 겹친다.
        reply("1", "sales@v14.example", "1", mime(QUOTE));
        reply("2", "sales@hangyeol.example", "2", mime(QUOTE));
        reply("3", "sales@v16.example", "3", mime("확인했습니다."));
        collector.collect();

        String rfq = "/api/v1/rfqs/" + value("SELECT rfq_id FROM venfit.rfq");
        var list = read(rfq + "/replies").data();
        assertThat(list.valueStream().map(r -> r.path("rfqVendorId").asString()).toList())
                .containsExactlyInAnyOrderElementsOf(ids);
        assertThat(
                        list.valueStream()
                                .map(r -> r.path("processStatus").asString())
                                .distinct()
                                .toList())
                .containsExactly("LINKED");
        assertThat(read(rfq + "/replies?rfqVendorId=" + ids.getFirst()).data().size()).isEqualTo(1);
        assertThat(
                        count(
                                "rfq_vendor WHERE status = 'REPLIED_NO_QUOTE' AND last_reply_at IS NOT NULL"))
                .isEqualTo(3);
        assertThat(count("mail_message_link")).isEqualTo(3);
        var types = new ArrayList<String>();
        list.forEach(r ->
                types.add(
                        classify(r.path("mailMessageId").asString())
                                .data()
                                .path("replyType")
                                .asString()));
        assertThat(types).containsExactlyInAnyOrder("QUOTE", "QUOTE", "OTHER");
        list.forEach(r -> classify(r.path("mailMessageId").asString()));
        assertThat(
                        events.stream(QuoteReplyClassified.class)
                                .map(e -> e.mailMessageId().toString())
                                .toList())
                .containsExactlyInAnyOrderElementsOf(
                        jdbc.sql(
                                        "SELECT mail_message_id::text FROM venfit.mail_message WHERE reply_type = 'QUOTE'")
                                .query(String.class)
                                .list());
        assertThat(count("task_run WHERE task = 'QUOTE_EXTRACT'"))
                .as("첨부 없이 본문에만 적은 견적도 추출한다(#328)")
                .isEqualTo(2);
        assertThat(ADAPTER.calls)
                .filteredOn(c -> c.path().contains("mailboxes"))
                .allMatch(c -> c.token().equals("token-VENFIT_COMM"));
        assertThat(output.getAll()).doesNotContain("token-", "비밀본문", "196,000", "sales@");
    }

    @Test
    void sameReplyIsStoredOnce() {
        approve(draft(), key());
        reply("7", "sales@v14.example", "1", mime(QUOTE));
        collector.collect();
        collector.collect();
        jdbc.sql("UPDATE venfit.app_config SET value = '{\"cursor\": null}'").update();
        collector.collect();
        assertThat(count("mail_message WHERE direction = 'IN'")).isEqualTo(1);
        assertThat(ADAPTER.count("GET", "/raw")).isEqualTo(1);
        assertThat(cursor()).isEqualTo("7");
        assertThat(
                        count(
                                "work_record w JOIN venfit.mail_message m ON m.mail_message_id = w.target_id WHERE w.kind = 'REPLY_RECEIVED'"
                                        + " AND w.detail ->> 'raw_doc_id' = m.raw_doc_id::text AND w.detail ->> 'vendor_id' = '1014'"))
                .isEqualTo(1);
    }

    @Test
    void mailReceivedBeforeSendingIsNotACandidate() {
        approve(draft(), key());
        jdbc.sql("UPDATE venfit.rfq_vendor SET sent_at = '2026-12-26T04:00:00Z'").update();
        reply("7", "sales@v14.example", null, mime(QUOTE));
        collector.collect();
        assertThat(
                        value(
                                "SELECT candidate_bindings::text FROM venfit.mail_message WHERE message_id = 'IN:7'"))
                .isEqualTo("[]");
        assertThat(
                        read("/api/v1/rfqs/" + value("SELECT rfq_id FROM venfit.rfq") + "/replies")
                                .data()
                                .size())
                .isZero();
    }

    @Test
    void unlinkedReplyWaitsWithCandidatesOfItsBuyer() {
        approve(draft(), key());
        jdbc.sql("UPDATE venfit.rfq_vendor SET sent_at = '2026-12-26T02:00:00Z'").update();
        reply("7", "유니진공 <Sales@V14.example>", null, mime(QUOTE));
        reply("8", "stranger@x.example", "99", mime(QUOTE));
        collector.collect();
        assertThat(count("mail_message WHERE process_status = 'LINK_WAIT'")).isEqualTo(2);
        assertThat(count("work_record WHERE kind = 'REPLY_RECEIVED'")).isZero();
        assertThat(value("SELECT status FROM venfit.rfq_vendor")).isEqualTo("REPLY_CHECK_WAIT");
        var list =
                read("/api/v1/rfqs/" + value("SELECT rfq_id FROM venfit.rfq") + "/replies").data();
        assertThat(list.size()).isEqualTo(1);
        assertThat(list.get(0).path("rfqVendorId").isNull()).isTrue();
        String known = list.get(0).path("mailMessageId").asString();
        assertThat(
                        read("/api/v1/received-messages/" + known)
                                .data()
                                .path("candidateBindings")
                                .get(0)
                                .path("vendorName")
                                .asString())
                .isEqualTo("유니진공");
        // 후보가 하나도 없는 회신은 ERP가 보여 주는 구매 담당자 모두에게 보인다.
        String unknown =
                "/api/v1/received-messages/"
                        + value(
                                "SELECT mail_message_id FROM venfit.mail_message WHERE message_id = 'IN:8'");
        assertThat(read(unknown).status()).isEqualTo(200);
        assertThat(classify(known).status()).isEqualTo(404);
        login("P99999", Role.BUYER);
        assertThat(read("/api/v1/received-messages/" + known).status()).isEqualTo(404);
        assertThat(read(unknown).status()).isEqualTo(200);
        login("P99999", Role.REQUESTER);
        assertThat(read(unknown).code()).isEqualTo("FORBIDDEN");
    }

    @Test
    void cursorStopsBeforeTheFailedMail(CapturedOutput output) {
        approve(draft(), key());
        reply("7", "sales@v14.example", "1", mime(QUOTE));
        reply("8", "sales@v14.example", "1", mime(QUOTE));
        ADAPTER.failRaw = "8";
        collector.collect();
        assertThat(cursor()).isEqualTo("7");
        assertThat(count("mail_message WHERE direction = 'IN'")).isEqualTo(1);
        assertThat(output.getAll()).contains("회신 수집을 멈췄습니다");
        ADAPTER.failRaw = null;
        collector.collect();
        assertThat(cursor()).isEqualTo("8");
        assertThat(count("mail_message WHERE direction = 'IN'")).isEqualTo(2);
    }

    /** 첨부 저장만 실패해도 메일을 처리한 것으로 넘기지 않고, 쓰이지 않을 원문도 남기지 않는다. */
    @Test
    void aMailIsReceivedAgainWhenItsAttachmentCannotBeStored() throws IOException {
        String mail =
                "Content-Type: multipart/mixed; boundary=b\n\n--b\nContent-Type: application/pdf\n"
                        + "Content-Disposition: attachment; filename=\"a.pdf\"\n\n%PDF-1.7\n--b--\n";
        byte[] raw = mail.getBytes(StandardCharsets.UTF_8);
        reply("7", "sales@v14.example", null, raw);
        String key = AttachmentStore.key("purchase", "7");
        Path stored = Path.of("build/test-files").resolve(key + "-" + Hashes.sha256(raw));
        Path blocked = Path.of("build/test-files").resolve(key + "-0");
        Files.deleteIfExists(stored);
        Files.deleteIfExists(blocked);
        Files.createDirectories(blocked);
        try {
            assertThat(collector.collect()).isFalse();
            assertThat(cursor()).isEqualTo("null");
            assertThat(count("mail_message") + count("raw_doc")).isZero();
            assertThat(stored).doesNotExist();
        } finally {
            Files.delete(blocked);
        }
        assertThat(collector.collect()).isTrue();
        assertThat(cursor()).isEqualTo("7");
        assertThat(count("mail_message")).isEqualTo(1);
        assertThat(count("raw_doc")).isEqualTo(2);
    }

    @Test
    void receivingAgainOverwritesTheSameFile() {
        reply("7", "sales@v14.example", null, mime(QUOTE));
        collector.collect();
        String file = value("SELECT storage_ref FROM venfit.raw_doc");
        jdbc.sql("TRUNCATE venfit.mail_message, venfit.raw_doc, venfit.app_config CASCADE")
                .update();
        collector.collect();
        assertThat(value("SELECT storage_ref FROM venfit.raw_doc")).isEqualTo(file);
    }

    /** VDF의 원문은 받을 때마다 바이트가 다르다. 늦은 수집이 먼저 저장한 원문을 바꾸면 안 된다. */
    @Test
    void aSlowerCollectionDoesNotReplaceTheStoredMail() {
        reply("7", "sales@v14.example", null, mime(QUOTE));
        ADAPTER.duringRaw =
                () -> {
                    ADAPTER.duringRaw = null;
                    collector.collect();
                    ADAPTER.inbox.clear();
                    reply("7", "sales@v14.example", null, mime(QUOTE + " "));
                };
        collector.collect();
        assertThat(count("raw_doc")).isEqualTo(1);
        assertThat(Hashes.sha256(files.read(value("SELECT storage_ref FROM venfit.raw_doc"))))
                .isEqualTo(value("SELECT sha256 FROM venfit.raw_doc"));
    }

    @Test
    void slowCollectionDoesNotMoveTheCursorBack() {
        reply("7", "sales@v14.example", null, mime(QUOTE));
        ADAPTER.duringRaw =
                () ->
                        jdbc.sql("UPDATE venfit.app_config SET value = '{\"cursor\": \"20\"}'")
                                .update();
        collector.collect();
        assertThat(cursor()).isEqualTo("20");
        assertThat(count("mail_message")).isZero();
    }

    @Test
    void replyThatCameBeforeTheSendResultIsLinkedLater() {
        ADAPTER.send = "UNKNOWN";
        String execution = approve(draft(), key()).data().path("executionId").asString();
        reply("7", "sales@v14.example", "1", mime(QUOTE));
        collector.collect();
        assertThat(value("SELECT process_status FROM venfit.mail_message")).isEqualTo("LINK_WAIT");
        ADAPTER.send = "SENT";
        reconcile(execution);
        assertThat(value("SELECT process_status FROM venfit.mail_message WHERE direction = 'IN'"))
                .isEqualTo("LINKED");
        assertThat(value("SELECT status FROM venfit.rfq_vendor")).isEqualTo("REPLIED_NO_QUOTE");
    }

    @Test
    void lateReplyAndClosedLine() {
        approve(draft(), key());
        jdbc.sql(
                        "UPDATE venfit.rfq_vendor SET reply_deadline = '2026-12-26T02:00:00Z', status = 'QUOTE_REVIEW'")
                .update();
        reply("7", "sales@v14.example", "1", mime(QUOTE));
        collector.collect();
        assertThat(count("mail_message WHERE is_late AND process_status = 'LINKED'")).isEqualTo(1);
        assertThat(value("SELECT status FROM venfit.rfq_vendor")).isEqualTo("QUOTE_REVIEW");
        jdbc.sql("UPDATE venfit.purchase_request_line SET closed_at = now()").update();
        reply("8", "sales@v14.example", "1", mime(QUOTE));
        collector.collect();
        assertThat(
                        value(
                                "SELECT candidate_bindings -> 0 ->> 'conflict' FROM venfit.mail_message WHERE message_id = 'IN:8'"))
                .isEqualTo("종료된 견적요청");
    }

    @Test
    void originalIsReadAsTextAndFileNamesStayOutOfPaths() {
        approve(draft(), key());
        reply(
                "7",
                "sales@v14.example",
                "1",
                """
                Subject: =?UTF-8?B?6rKs7KCB?=
                MIME-Version: 1.0
                Content-Type: multipart/mixed; boundary=b

                --b
                Content-Type: text/html; charset=UTF-8
                Content-Transfer-Encoding: 8bit

                <style>p{}</style><p>첨부를 <b>보세요</b> &lt;끝&gt;</p><script>alert(1)</script>
                --b
                Content-Type: application/pdf
                Content-Disposition: attachment; filename="../../x.pdf"

                %PDF-1.7 test
                --b
                Content-Type: application/octet-stream
                Content-Disposition: attachment; filename="run.exe"

                MZ
                --b--
                """
                        .getBytes(StandardCharsets.UTF_8));
        collector.collect();
        String id = value("SELECT mail_message_id FROM venfit.mail_message WHERE direction = 'IN'");
        var mail = read("/api/v1/received-messages/" + id).data();
        assertThat(mail.path("bodyText").asString())
                .contains("첨부를", "보세요", "<끝>")
                .doesNotContain("<p>", "alert", "p{}");
        assertThat(replies.bodyText(UUID.fromString(id)))
                .isEqualTo(mail.path("bodyText").asString());
        var files = mail.path("attachments");
        assertThat(files.get(0).path("name").asString()).isEqualTo("x.pdf");
        assertThat(files.get(0).path("allowed").asBoolean()).isTrue();
        assertThat(files.get(1).path("scanStatus").asString()).isEqualTo("BLOCKED");
        assertThat(files.get(1).path("blockedReason").asString()).isNotEmpty();
        assertThat(
                        value(
                                "SELECT storage_ref FROM venfit.raw_doc d JOIN venfit.mail_message m ON m.raw_doc_id = d.raw_doc_id"))
                .matches("mail-[0-9a-f]{64}-[0-9a-f]{64}");
        assertThat(classify(id).data().path("replyType").asString()).isEqualTo("QUOTE");
        jdbc.sql("UPDATE venfit.mail_message SET reply_type = 'DECLINE' WHERE direction = 'IN'")
                .update();
        assertThat(classify(id).data().path("replyType").asString()).isEqualTo("DECLINE");
    }

    @Test
    void brokenMailDoesNotStopTheMailbox() {
        reply("7", "not an address", null, new byte[] {0, 1, (byte) 0xff, 10});
        reply(
                "8",
                "a@x.example",
                null,
                "Content-Type: multipart/mixed\n\nno boundary".getBytes(StandardCharsets.UTF_8));
        reply(
                "9",
                "a@x.example",
                null,
                "Content-Type: text/plain; charset=nope\n\n글자".getBytes(StandardCharsets.UTF_8));
        collector.collect();
        assertThat(cursor()).isEqualTo("9");
        assertThat(
                        replies.bodyText(
                                UUID.fromString(
                                        value(
                                                "SELECT mail_message_id FROM venfit.mail_message WHERE message_id = 'IN:9'"))))
                .contains("글자");
    }

    private static void reply(String id, String from, String inReplyTo, byte[] raw) {
        ADAPTER.inbox.add(new Mail(id, from, inReplyTo, raw));
    }

    private static byte[] mime(String text) {
        return ("Subject: RE\nContent-Type: text/plain; charset=UTF-8\nContent-Transfer-Encoding: 8bit\n\n"
                        + text)
                .getBytes(StandardCharsets.UTF_8);
    }

    private Reply classify(String id) {
        return write("/tools/v1/received-messages/" + id + "/classify", null, Map.of());
    }

    private String cursor() {
        return value("SELECT value ->> 'cursor' FROM venfit.app_config");
    }
}
