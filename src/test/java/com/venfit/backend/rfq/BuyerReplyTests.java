package com.venfit.backend.rfq;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.common.CurrentUser.Role;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** U-134 */
class BuyerReplyTests extends RfqApiTest {

    @Test
    void turnsTheMarkOffOnce() {
        String vendor = request(1014L).getFirst();
        var never = complete(vendor);
        assertThat(never.status()).isEqualTo(200);
        assertThat(never.data().path("completedAt").isNull()).isTrue();

        jdbc.sql("UPDATE venfit.rfq_vendor SET needs_buyer_reply = true").update();
        var replies =
                Stream.of(1, 2)
                        .map(i -> CompletableFuture.supplyAsync(() -> complete(vendor)))
                        .toList()
                        .stream()
                        .map(CompletableFuture::join)
                        .toList();
        assertThat(replies.get(0).data()).isEqualTo(replies.get(1).data());
        assertThat(replies.get(0).data().path("needsBuyerReply").asBoolean(true)).isFalse();
        assertThat(replies.get(0).data().path("completedAt").asString()).endsWith("Z");
        assertThat(
                        count(
                                "work_record WHERE kind = 'STATUS_CHANGED' AND target_type = 'RFQ_VENDOR' AND target_id = '"
                                        + vendor
                                        + "'"))
                .isEqualTo(1);

        // 새 질문이 와서 다시 켜졌으면 새로 끈 시각을 준다.
        jdbc.sql("UPDATE venfit.rfq_vendor SET needs_buyer_reply = true").update();
        assertThat(complete(vendor).data().path("completedAt"))
                .isNotEqualTo(replies.get(0).data().path("completedAt"));
    }

    @Test
    void onlyTheBuyer() {
        String vendor = request(1014L).getFirst();
        jdbc.sql("UPDATE venfit.rfq_vendor SET needs_buyer_reply = true").update();
        assertThat(complete(UUID.randomUUID().toString()).status()).isEqualTo(404);
        login("P99999", Role.BUYER);
        assertThat(complete(vendor).status()).isEqualTo(404);
        login("P20101", Role.OPERATOR);
        assertThat(complete(vendor).code()).isEqualTo("FORBIDDEN");
        assertThat(count("rfq_vendor WHERE needs_buyer_reply")).isEqualTo(1);
    }

    private Reply complete(String rfqVendorId) {
        return write(
                "/api/v1/rfq-vendors/" + rfqVendorId + "/buyer-reply/complete", null, Map.of());
    }
}
