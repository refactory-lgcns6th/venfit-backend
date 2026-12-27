package com.venfit.backend.rfq;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.temp.TempCommon;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** U-050 */
class RfqRequestTests extends RfqApiTest {

    static final String PATH = "/api/v1/purchase-request-lines/" + LINE + "/rfqs";

    @Test
    void fillsRfqAndRegistersOneTask() {
        select(1014, 1001, 1016);
        String key = key();
        var body = new HashMap<>(rfqBody(1014L, 1016L));
        body.put("replyDeadline", "2031-01-01T00:00:00Z");
        var first = write(PATH, key, body);
        assertThat(first.status()).isEqualTo(202);
        assertThat(first.data().path("rfqVendorIds").size()).isEqualTo(2);
        assertThat(write(PATH, key, body).data()).isEqualTo(first.data());
        assertThat(write(PATH, key, rfqBody(1014L)).code()).isEqualTo("IDEMPOTENCY_CONFLICT");
        for (var change :
                Map.of(
                                "replyDeadline",
                                "2030-01-01T00:00:00Z",
                                "conditions",
                                Map.of("deliveryPlace", "다른 곳"))
                        .entrySet()) {
            var changed = new HashMap<>(body);
            changed.put(change.getKey(), change.getValue());
            assertThat(write(PATH, key, changed).code()).isEqualTo("IDEMPOTENCY_CONFLICT");
        }
        assertThat(
                        count(
                                "work_record WHERE kind = 'RFQ_TARGET_CONFIRMED' AND actor = 'P20101' AND purchase_request_id IS NOT NULL AND target_id = purchase_request_line_id"
                                        + " AND detail -> 'vendor_ids' = '[1014, 1016]' AND detail ->> 'request_key' = '"
                                        + key
                                        + "'"))
                .isEqualTo(1);
        assertThat(count("work_record")).isEqualTo(1);
        assertThat(json.readTree(value("SELECT payload FROM venfit.task_run")).propertyNames())
                .containsExactlyInAnyOrder("rfqId", "rfqVendorIds");
        assertThat(
                        count(
                                "task_run WHERE task = 'RFQ_DRAFT' AND start_kind = 'USER_ACTION' AND payload ->> 'rfqId' IS NOT NULL"))
                .isEqualTo(1);
        assertThat(
                        count(
                                "rfq_vendor WHERE status = 'SELECTED' AND reply_deadline = '2031-01-01T00:00:00Z' AND recipient IN ('sales@v14.example', 'sales@v16.example')"))
                .isEqualTo(2);
        assertThat(
                        value(
                                "SELECT snapshot ->> 'qty' FROM venfit.rfq WHERE reply_deadline = '2031-01-01T00:00:00Z'"))
                .isEqualTo("2.000");
        assertThat(value("SELECT snapshot -> 'conditions' ->> 'deliveryPlace' FROM venfit.rfq"))
                .isEqualTo("파주 1공장");
    }

    @Test
    void sameKeyTwiceAtOnceMakesOneTask() {
        select(1014);
        String key = key();
        var body = rfqBody(1014L);
        var tasks =
                Stream.of(1, 2)
                        .map(i ->
                                CompletableFuture.supplyAsync(() ->
                                        write(PATH, key, body).data().path("taskRunId").asString()))
                        .toList()
                        .stream()
                        .map(CompletableFuture::join)
                        .distinct()
                        .toList();
        assertThat(tasks).hasSize(1).doesNotContain("");
        assertThat(count("task_run")).isEqualTo(1);
    }

    @Test
    void keepsDraftGoingWithoutRecipient() {
        select(1014, 1001);
        ADAPTER.supplierDown = true;
        assertThat(write(PATH, key(), rfqBody(1014L)).status()).isEqualTo(202);
        ADAPTER.supplierDown = false;
        ADAPTER.registered = false;
        assertThat(write(PATH, key(), rfqBody(1001L)).status()).isEqualTo(202);
        assertThat(count("rfq_vendor WHERE recipient IS NULL")).isEqualTo(2);
    }

    @Test
    void sentRfqKeepsItsConditions() {
        select(1014, 1001);
        write(PATH, key(), rfqBody(1014L));
        jdbc.sql(
                        "UPDATE venfit.rfq_vendor SET status = 'REPLY_WAIT', sent_at = now() WHERE vendor_id = 1014")
                .update();
        assertThat(write(PATH, key(), with("conditions", Map.of("deliveryPlace", "다른 곳"))).code())
                .isEqualTo("RFQ_ALREADY_SENT");
        assertThat(write(PATH, key(), rfqBody(1001L)).status()).isEqualTo(202);
    }

    @Test
    void rejectsBadRequests() {
        assertThat(write(PATH, key(), rfqBody(1014L)).code()).isEqualTo("NO_TARGET_SELECTED");
        select(1014, 1001);
        assertThat(write(PATH, key(), rfqBody()).code()).isEqualTo("NO_TARGET_SELECTED");
        assertThat(write(PATH, key(), rfqBody(1014L, 1016L)).code())
                .isEqualTo("VENDOR_NOT_ELIGIBLE");
        assertThat(write(PATH, key(), with("rfqType", "RATE")).code())
                .isEqualTo("VALIDATION_FAILED");
        assertThat(write(PATH, key(), with("replyDeadline", "2020-01-01T00:00:00Z")).code())
                .isEqualTo("VALIDATION_FAILED");
        assertThat(write(PATH, key(), with("replyDeadline", "2030-01-01T00:00:00")).code())
                .isEqualTo("VALIDATION_FAILED");
        assertThat(write(PATH, null, rfqBody(1014L)).code()).isEqualTo("VALIDATION_FAILED");
        login("P99999", Role.BUYER);
        assertThat(write(PATH, key(), rfqBody(1001L)).status()).isEqualTo(404);
        login("P20101", Role.REQUESTER);
        assertThat(write(PATH, key(), rfqBody(1001L)).code()).isEqualTo("FORBIDDEN");
        TempCommon.user = null;
        assertThat(write(PATH, key(), rfqBody(1001L)).status()).isEqualTo(401);
        login("P20101", Role.BUYER);
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET closed_at = now(), closed_reason = 'LINE_DELETED'")
                .update();
        assertThat(write(PATH, key(), rfqBody(1001L)).code()).isEqualTo("LINE_CLOSED");
        assertThat(count("task_run")).isZero();
    }

    private static Map<String, Object> with(String field, Object value) {
        var body = new HashMap<>(rfqBody(1001L));
        body.put(field, value);
        return body;
    }
}
