package com.venfit.backend.rfq;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.rfq.FakeAdapter.Mail;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/** U-135 */
class UnlinkedReplyTests extends RfqApiTest {

    static final String LIST = "/api/v1/received-messages";

    @Autowired ReplyCollector collector;

    @BeforeEach
    void receive() {
        approve(draft(), key());
        jdbc.sql("UPDATE venfit.rfq_vendor SET sent_at = '2026-12-26T02:00:00Z'").update();
        reply("7", "sales@v14.example", null);
        reply("8", "stranger@x.example", null);
        reply("9", "sales@v14.example", "1");
        reply("10", "stranger@x.example", "99");
        collector.collect();
    }

    @Test
    void showsWaitingRepliesNewestFirst() {
        var all = read(LIST);
        assertThat(ids(all)).containsExactly(id("10"), id("8"), id("7"));
        assertThat(all.body().path("meta").path("nextCursor").isNull()).isTrue();
        var known = all.data().get(2);
        assertThat(known.propertyNames())
                .containsExactlyInAnyOrder(
                        "mailMessageId",
                        "sender",
                        "subject",
                        "receivedAt",
                        "processStatus",
                        "candidateBindings");
        assertThat(known.path("processStatus").asString()).isEqualTo("LINK_WAIT");
        assertThat(known.path("candidateBindings").get(0).path("vendorName").asString())
                .isEqualTo("유니진공");
        assertThat(all.data().get(0).path("candidateBindings").size()).isZero();
        assertThat(all.body().toString()).doesNotContain("비밀본문");

        var first = read(LIST + "?processStatus=LINK_WAIT&limit=2");
        assertThat(ids(first)).containsExactly(id("10"), id("8"));
        String cursor = first.body().path("meta").path("nextCursor").asString();
        assertThat(cursor).isEqualTo(id("8"));
        assertThat(ids(read(LIST + "?limit=2&cursor=" + cursor))).containsExactly(id("7"));
        assertThat(ids(read(LIST + "?cursor=" + LINE))).isEmpty();
    }

    @Test
    void candidatesOfOtherBuyersAreHidden() {
        login("P99999", Role.BUYER);
        assertThat(ids(read(LIST))).containsExactly(id("10"), id("8"));
        login("P20101", Role.REQUESTER);
        assertThat(read(LIST).code()).isEqualTo("FORBIDDEN");
    }

    /** 후보가 없는 회신은 ERP가 그 담당자에게 보여 주는 것만 보인다(NFR-CR-001). */
    @Test
    void repliesOfAnotherPlantAreHidden() {
        ADAPTER.hidden.add("P99999/8");
        String mail = LIST + "/" + id("8");
        var body =
                Map.of(
                        "rfqVendorIds",
                        List.of(value("SELECT rfq_vendor_id FROM venfit.rfq_vendor")),
                        "replyType",
                        "ACK");
        login("P99999", Role.BUYER);
        assertThat(ids(read(LIST))).containsExactly(id("10"));
        assertThat(ids(read(LIST + "?limit=1"))).containsExactly(id("10"));
        assertThat(read(LIST + "?limit=1").body().path("meta").path("nextCursor").isNull())
                .isTrue();
        assertThat(read(mail).status()).isEqualTo(404);
        assertThat(read(mail + "/attachments/0").status()).isEqualTo(404);
        assertThat(write(mail + "/links", null, body).status()).isEqualTo(404);
        assertThat(read(LIST + "/" + id("10")).status()).isEqualTo(200);
        login("P20101", Role.BUYER);
        assertThat(ids(read(LIST))).containsExactly(id("10"), id("8"), id("7"));
        assertThat(read(mail).status()).isEqualTo(200);
        assertThat(write(mail + "/links", null, body).status()).isEqualTo(200);
        assertThat(ids(read(LIST))).containsExactly(id("10"), id("7"));
    }

    /** 메일 서버가 ERP 권한을 보지 않아도, 사업장 권한이 없는 담당자에게는 보이지 않는다. */
    @Test
    void repliesAreHiddenWithoutErpPermission() {
        ADAPTER.forbidden.add("P99999");
        String mail = LIST + "/" + id("8");
        var body =
                Map.of(
                        "rfqVendorIds",
                        List.of(value("SELECT rfq_vendor_id FROM venfit.rfq_vendor")),
                        "replyType",
                        "ACK");
        login("P99999", Role.BUYER);
        assertThat(ids(read(LIST))).isEmpty();
        assertThat(read(mail).status()).isEqualTo(404);
        assertThat(write(mail + "/links", null, body).status()).isEqualTo(404);
        login("P20101", Role.BUYER);
        assertThat(ids(read(LIST))).containsExactly(id("10"), id("8"), id("7"));
    }

    /** ERP에 물어보지 못하면 빼고 보여 주지 않고 실패로 답한다. 후보가 있는 회신은 묻지 않는다. */
    @Test
    void asksTheErpOnlyForRepliesWithoutCandidates() {
        ADAPTER.inboxDown = true;
        assertThat(read(LIST).code()).isEqualTo("MAIL_UNAVAILABLE");
        assertThat(read(LIST + "/" + id("8")).code()).isEqualTo("MAIL_UNAVAILABLE");
        assertThat(read(LIST + "/" + id("7")).status()).isEqualTo(200);
        assertThat(read(LIST + "/" + id("9")).status()).isEqualTo(200);
        jdbc.sql(
                        "UPDATE venfit.mail_message SET process_status = 'IGNORED' WHERE message_id IN ('IN:8', 'IN:10')")
                .update();
        assertThat(ids(read(LIST))).containsExactly(id("7"));
    }

    @Test
    void refusesOtherConditions() {
        for (String query : List.of("processStatus=LINKED", "cursor=x", "limit=0", "limit=101")) {
            var reply = read(LIST + "?" + query);
            assertThat(reply.status()).as(query).isEqualTo(400);
            assertThat(reply.code()).as(query).isEqualTo("INVALID_QUERY");
        }
    }

    private String id(String messageId) {
        return value(
                "SELECT mail_message_id FROM venfit.mail_message WHERE message_id = 'IN:"
                        + messageId
                        + "'");
    }

    private static List<String> ids(Reply reply) {
        return reply.data()
                .valueStream()
                .map((JsonNode m) -> m.path("mailMessageId").asString())
                .toList();
    }

    private static void reply(String id, String from, String inReplyTo) {
        ADAPTER.inbox.add(
                new Mail(
                        id,
                        from,
                        inReplyTo,
                        "Subject: RE\n\n비밀본문".getBytes(StandardCharsets.UTF_8)));
    }
}
