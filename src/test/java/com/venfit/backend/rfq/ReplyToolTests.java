package com.venfit.backend.rfq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.venfit.backend.rfq.FakeAdapter.Mail;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** T-15 */
class ReplyToolTests extends RfqApiTest {

    @Autowired ReplyCollector collector;

    List<String> vendors;
    String path;

    @BeforeEach
    void receive() {
        vendors = request(1014L, 1001L);
        vendors.forEach(v -> approve(draft(v, "견적 요청"), key()));
        path = "/tools/v1/rfqs/" + value("SELECT rfq_id FROM venfit.rfq") + "/replies";
        reply("7", "sales@v14.example", "1", "먼저 온 회신");
        reply("8", "sales@hangyeol.example", "2", "가".repeat(19_999) + "😀끝");
        reply("9", "stranger@x.example", null, "연결 안 된 회신");
        collector.collect();
        jdbc.sql(
                        "UPDATE venfit.mail_message SET received_at = '2026-12-26T01:00:00Z' WHERE message_id = 'IN:8'")
                .update();
    }

    @Test
    void givesLinkedRepliesInOrder() {
        var all = read(path);
        assertThat(all.data().size()).isEqualTo(2);
        assertThat(all.data().get(0).propertyNames())
                .containsExactlyInAnyOrder("mailMessageId", "replyType", "receivedAt", "safeText");
        assertThat(all.data().get(0).path("safeText").asString()).isEqualTo("가".repeat(19_999));
        assertThat(all.data().get(1).path("safeText").asString()).contains("먼저 온 회신");
        assertThat(all.body().toString()).doesNotContain("sales@", "연결 안 된");
        assertThat(read(path)).isEqualTo(all);

        assertThat(read(path + "?rfqVendorId=" + vendors.get(0)).data().size()).isEqualTo(1);
        assertThat(read(path + "?rfqVendorId=" + UUID.randomUUID()).data().size()).isZero();
        assertThat(read(path + "?since=2026-12-26T01:00:00Z").data().size()).isEqualTo(1);
        assertThat(read(path + "?since=2026-12-26T03:00:00Z").data().size()).isZero();
    }

    @Test
    void refusesWrongTargetsAndTimes() {
        assertThat(read(path + "?since=yesterday").code()).isEqualTo("INVALID_QUERY");
        assertThat(read("/tools/v1/rfqs/" + UUID.randomUUID() + "/replies").status())
                .isEqualTo(404);
        assertThat(call(get(path).header("X-Pr-Line-Id", UUID.randomUUID())).status())
                .isEqualTo(404);
        assertThat(call(get(path).header("X-Pr-Line-Id", LINE)).status()).isEqualTo(200);
    }

    private static void reply(String id, String from, String inReplyTo, String text) {
        ADAPTER.inbox.add(
                new Mail(
                        id,
                        from,
                        inReplyTo,
                        ("Subject: RE\nContent-Type: text/plain; charset=UTF-8\nContent-Transfer-Encoding: 8bit\n\n"
                                        + text)
                                .getBytes(StandardCharsets.UTF_8)));
    }
}
