package com.venfit.backend.rfq;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.rfq.FakeAdapter.Mail;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;

/** U-062 */
@RecordApplicationEvents
class ReplyLinkTests extends RfqApiTest {

    @Autowired ReplyCollector collector;
    @Autowired ApplicationEvents events;

    List<String> vendors;

    /** 두 업체 중 유니진공(1014)에게만 보냈다. */
    @BeforeEach
    void send() {
        vendors = request(1014L, 1001L);
        approve(draft(vendors.get(0), "견적 요청"), key());
        jdbc.sql(
                        "UPDATE venfit.rfq_vendor SET sent_at = '2026-12-26T02:00:00Z' WHERE sent_at IS NOT NULL")
                .update();
    }

    @Test
    void linksTheCandidateLikeAnAutomaticLink() {
        String mail = receive("sales@v14.example");
        assertThat(link(mail, "QUOTE", vendors.get(1)).code()).isEqualTo("VALIDATION_FAILED");
        var linked = link(mail, "QUOTE", vendors.get(0), vendors.get(0));
        assertThat(linked.status()).isEqualTo(200);
        assertThat(linked.data().path("processStatus").asString()).isEqualTo("LINKED");
        assertThat(linked.data().path("rfqVendorIds").size()).isEqualTo(1);
        assertThat(
                        count(
                                "mail_message WHERE process_status = 'LINKED' AND linked_by = 'P20101' AND reply_type = 'QUOTE' AND NOT is_late AND rfq_vendor_id = '"
                                        + vendors.get(0)
                                        + "' AND candidate_bindings IS NULL"))
                .isEqualTo(1);
        assertThat(count("mail_message_link WHERE linked_by = 'P20101'")).isEqualTo(1);
        assertThat(
                        count(
                                "rfq_vendor WHERE status = 'REPLIED_NO_QUOTE' AND last_reply_at = '2026-12-26T03:00:00Z'"))
                .isEqualTo(1);
        assertThat(
                        count(
                                "work_record WHERE kind = 'REPLY_RECEIVED' AND actor_kind = 'USER' AND actor = 'P20101' AND detail ->> 'vendor_id' = '1014'"))
                .isEqualTo(1);
        assertThat(events.stream(QuoteReplyClassified.class).toList())
                .containsExactly(new QuoteReplyClassified(UUID.fromString(mail)));
        assertThat(count("quote")).isEqualTo(1);
        assertThat(link(mail, "QUOTE", vendors.get(0)).status()).isEqualTo(409);
        assertThat(link(mail, "QUOTE", vendors.get(0)).code()).isEqualTo("ALREADY_ATTRIBUTED");
        assertThat(count("quote")).isEqualTo(1);
    }

    @Test
    void withoutCandidatesChoosesFromSentRequests() {
        String mail = receive("stranger@x.example");
        assertThat(link(mail, "ACK").code()).isEqualTo("VALIDATION_FAILED");
        assertThat(link(mail, "NOPE", vendors.get(0)).code()).isEqualTo("VALIDATION_FAILED");
        assertThat(write(path(mail), null, Map.of("rfqVendorIds", vendors)).code())
                .isEqualTo("VALIDATION_FAILED");
        // 아직 보내지 않은 업체가 섞이면 하나도 연결하지 않는다.
        assertThat(link(mail, "ACK", vendors.get(0), vendors.get(1)).code())
                .isEqualTo("VALIDATION_FAILED");
        assertThat(count("mail_message_link")).isZero();
        login("P99999", Role.BUYER);
        assertThat(link(mail, "ACK", vendors.get(0)).code()).isEqualTo("VALIDATION_FAILED");
        login("P20101", Role.REQUESTER);
        assertThat(link(mail, "ACK", vendors.get(0)).code()).isEqualTo("FORBIDDEN");
        login("P20101", Role.BUYER);
        jdbc.sql(
                        "UPDATE venfit.rfq_vendor SET sent_at = '2026-12-26T02:00:00Z', reply_deadline = '2026-12-26T02:30:00Z', status = 'REPLY_WAIT' WHERE sent_at IS NULL")
                .update();
        assertThat(link(mail, "ACK", vendors.get(1), vendors.get(0)).status()).isEqualTo(200);
        assertThat(count("mail_message_link")).isEqualTo(2);
        assertThat(
                        count(
                                "mail_message WHERE is_late AND rfq_vendor_id IS NULL AND mail_message_id = '"
                                        + mail
                                        + "'"))
                .isEqualTo(1);
        assertThat(count("rfq_vendor WHERE status = 'REPLIED_NO_QUOTE' AND NOT needs_buyer_reply"))
                .isEqualTo(2);
        assertThat(events.stream(QuoteReplyClassified.class)).isEmpty();
    }

    @Test
    void oneReplyForTwoVendorsMakesAQuoteEachWithItsOwnDeadline() {
        jdbc.sql(
                        "UPDATE venfit.rfq_vendor SET sent_at = '2026-12-26T02:00:00Z', reply_deadline = '2026-12-26T02:30:00Z', status = 'REPLY_WAIT' WHERE sent_at IS NULL")
                .update();
        String mail = receive("stranger@x.example");
        assertThat(link(mail, "QUOTE", vendors.get(0), vendors.get(1)).status()).isEqualTo(200);
        assertThat(count("quote WHERE mail_message_id = '" + mail + "'")).isEqualTo(2);
        assertThat(
                        count(
                                "quote WHERE rfq_vendor_id = '"
                                        + vendors.get(0)
                                        + "' AND late_decision IS NULL"))
                .isEqualTo(1);
        assertThat(
                        count(
                                "quote WHERE rfq_vendor_id = '"
                                        + vendors.get(1)
                                        + "' AND late_decision = 'PENDING'"))
                .isEqualTo(1);
        assertThat(link(mail, "QUOTE", vendors.get(0)).code()).isEqualTo("ALREADY_ATTRIBUTED");
        assertThat(count("quote")).isEqualTo(2);
    }

    @Test
    void hiddenOrClosedTargetsAreRefused() {
        String mail = receive("sales@v14.example");
        login("P99999", Role.BUYER);
        assertThat(link(mail, "ACK", vendors.get(0)).status()).isEqualTo(404);
        login("P20101", Role.BUYER);
        jdbc.sql("UPDATE venfit.rfq SET status = 'CLOSED'").update();
        assertThat(link(mail, "ACK", vendors.get(0)).code()).isEqualTo("LINE_CLOSED");
        jdbc.sql("UPDATE venfit.rfq SET status = 'OPEN'").update();
        jdbc.sql("UPDATE venfit.purchase_request SET deleted_at = now()").update();
        assertThat(link(mail, "ACK", vendors.get(0)).code()).isEqualTo("LINE_CLOSED");
        assertThat(count("mail_message WHERE process_status = 'LINK_WAIT'")).isEqualTo(1);
    }

    @Test
    void questionNeedsAnAnswer() {
        assertThat(link(receive("sales@v14.example"), "QUESTION", vendors.get(0)).status())
                .isEqualTo(200);
        assertThat(
                        value(
                                "SELECT needs_buyer_reply FROM venfit.rfq_vendor WHERE rfq_vendor_id = '"
                                        + vendors.get(0)
                                        + "'"))
                .isEqualTo("t");
        assertThat(count("rfq_vendor WHERE needs_buyer_reply")).isEqualTo(1);
    }

    @Test
    void simultaneousLinksKeepOne() {
        String mail = receive("stranger@x.example");
        var replies =
                Stream.of("QUOTE", "QUOTE")
                        .map(t ->
                                CompletableFuture.supplyAsync(() -> link(mail, t, vendors.get(0))))
                        .toList()
                        .stream()
                        .map(CompletableFuture::join)
                        .toList();
        assertThat(replies).extracting(Reply::status).containsExactlyInAnyOrder(200, 409);
        assertThat(count("mail_message_link")).isEqualTo(1);
        assertThat(count("work_record WHERE kind = 'REPLY_RECEIVED'")).isEqualTo(1);
        assertThat(count("quote")).isEqualTo(1);
    }

    /** 유니진공에게 보낸 메일의 회신인데 다른 업체의 주소에서 왔다. */
    @Test
    void aReplyFromAnotherVendorsAddressWaitsForTheBuyer() {
        approve(draft(vendors.get(1), "견적 요청"), key());
        jdbc.sql("UPDATE venfit.rfq_vendor SET sent_at = '2026-12-26T02:00:00Z'").update();
        String mail = receive("sales@hangyeol.example", "1");
        assertThat(count("mail_message WHERE process_status = 'LINK_WAIT' AND direction = 'IN'"))
                .isEqualTo(1);
        assertThat(
                        count("mail_message_link")
                                + count("quote")
                                + count("rfq_vendor WHERE last_reply_at IS NOT NULL"))
                .isZero();
        assertThat(count("work_record WHERE kind = 'REPLY_RECEIVED'")).isZero();
        var candidates = read("/api/v1/received-messages/" + mail).data().path("candidateBindings");
        assertThat(
                        candidates
                                .valueStream()
                                .map(c ->
                                        c.path("rfqVendorId").asString()
                                                + c.path("conflict").asString(""))
                                .toList())
                .containsExactlyInAnyOrder(vendors.get(0) + "발신자가 다른 업체", vendors.get(1));
        assertThat(link(mail, "QUOTE", vendors.get(1)).status()).isEqualTo(200);
        assertThat(
                        count(
                                "rfq_vendor WHERE last_reply_at IS NOT NULL AND rfq_vendor_id = '"
                                        + vendors.get(1)
                                        + "'"))
                .isEqualTo(1);
    }

    /** 회신을 보낸 업체가 후보에 없어도 가리킨 업체의 상태를 막지 않는다. */
    @Test
    void aConflictingReplyDoesNotHoldTheReferencedVendor() {
        String status =
                "SELECT status FROM venfit.rfq_vendor WHERE rfq_vendor_id = '"
                        + vendors.get(0)
                        + "'";
        jdbc.sql(
                        "UPDATE venfit.rfq_vendor SET recipient = 'sales@hangyeol.example' WHERE sent_at IS NULL")
                .update();
        String mail = receive("sales@hangyeol.example", "1");
        var candidates = read("/api/v1/received-messages/" + mail).data().path("candidateBindings");
        assertThat(
                        candidates
                                .valueStream()
                                .map(c ->
                                        c.path("rfqVendorId").asString()
                                                + c.path("conflict").asString(""))
                                .toList())
                .containsExactly(vendors.get(0) + "발신자가 다른 업체");
        assertThat(value(status)).isEqualTo("REPLY_WAIT");
        jdbc.sql(
                        "UPDATE venfit.rfq_vendor SET reply_deadline = now() - interval '1 hour' WHERE sent_at IS NOT NULL")
                .update();
        collector.collect();
        assertThat(value(status)).isEqualTo("NO_REPLY");
        assertThat(link(mail, "ACK", vendors.get(0)).status()).isEqualTo(200);
    }

    @Test
    void anUnknownAddressDoesNotBlockTheReferencedReply() {
        receive("new-contact@v14.example", "1");
        assertThat(
                        count(
                                "mail_message WHERE process_status = 'LINKED' AND direction = 'IN' AND rfq_vendor_id = '"
                                        + vendors.get(0)
                                        + "'"))
                .isEqualTo(1);
    }

    /** 두 업체가 같은 주소를 쓰면 보낸 메일의 회신이라는 단서와 충돌하지 않는다. */
    @Test
    void anAddressSharedByBothVendorsIsNotAConflict() {
        jdbc.sql("UPDATE venfit.rfq_vendor SET recipient = 'sales@v14.example'").update();
        receive("sales@v14.example", "1");
        assertThat(
                        count(
                                "mail_message WHERE process_status = 'LINKED' AND direction = 'IN' AND rfq_vendor_id = '"
                                        + vendors.get(0)
                                        + "'"))
                .isEqualTo(1);
    }

    private String receive(String from) {
        return receive(from, null);
    }

    private String receive(String from, String inReplyTo) {
        ADAPTER.inbox.add(
                new Mail(
                        "7",
                        from,
                        inReplyTo,
                        "Subject: RE\n\n견적".getBytes(StandardCharsets.UTF_8)));
        collector.collect();
        return value("SELECT mail_message_id FROM venfit.mail_message WHERE direction = 'IN'");
    }

    private Reply link(String mail, String type, String... rfqVendorIds) {
        return write(
                path(mail), null, Map.of("rfqVendorIds", List.of(rfqVendorIds), "replyType", type));
    }

    private static String path(String mail) {
        return "/api/v1/received-messages/" + mail + "/links";
    }
}
