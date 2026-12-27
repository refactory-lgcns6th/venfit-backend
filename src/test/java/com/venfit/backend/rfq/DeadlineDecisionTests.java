package com.venfit.backend.rfq;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.common.CurrentUser.Role;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** U-063 */
class DeadlineDecisionTests extends RfqApiTest {

    private static final String LATER = OffsetDateTime.now().plusDays(20).toString();

    @Autowired ReplyCollector collector;
    @Autowired PlatformTransactionManager transactions;

    List<String> vendors;
    String path;

    /** 두 업체 모두 기한이 지났고 첫 업체는 무응답이다. 셋째 업체에는 보내지 않았다. */
    @BeforeEach
    void passDeadline() {
        vendors = request(1014L, 1001L, 1016L);
        vendors.subList(0, 2).forEach(v -> approve(draft(v, "견적 요청"), key()));
        path = "/api/v1/rfqs/" + value("SELECT rfq_id FROM venfit.rfq") + "/deadline-decisions";
        jdbc.sql(
                        "UPDATE venfit.rfq_vendor SET reply_deadline = '2026-01-02T03:04:05Z' WHERE sent_at IS NOT NULL")
                .update();
        set(vendors.get(0), "NO_REPLY");
        ADAPTER.calls.clear();
    }

    @Test
    void extendsOnlyTheChosenVendor() {
        String others = others();
        String key = key();
        var decided = decide(key, "EXTEND", LATER, "연휴", vendors.get(0));
        assertThat(decided.status()).isEqualTo(200);
        var vendor = decided.data().path("vendors");
        assertThat(vendor.size()).isEqualTo(1);
        assertThat(vendor.get(0).path("status").asString()).isEqualTo("REPLY_WAIT");
        assertThat(
                        OffsetDateTime.parse(vendor.get(0).path("replyDeadline").asString())
                                .toEpochSecond())
                .isEqualTo(OffsetDateTime.parse(LATER).toEpochSecond());
        assertThat(others()).isEqualTo(others);
        assertThat(
                        count(
                                "work_record WHERE target_id = '"
                                        + vendors.get(0)
                                        + "' AND from_status = 'NO_REPLY' AND to_status = 'REPLY_WAIT' AND detail ->> 'reason' = '연휴'"
                                        + " AND (detail ->> 'previous_deadline')::timestamptz = '2026-01-02T03:04:05Z' AND (detail ->> 'new_deadline')::timestamptz > now()"))
                .isEqualTo(1);
        assertThat(ADAPTER.calls).isEmpty();

        set(vendors.get(0), "QUOTE_REVIEW");
        assertThat(decide(key, "EXTEND", LATER, "연휴", vendors.get(0)).data())
                .isEqualTo(decided.data());
        assertThat(decide(key, "EXTEND", LATER, "다른 사유", vendors.get(0)).code())
                .isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(decide(key(), "EXTEND", LATER, "연휴", vendors.get(0)).code())
                .isEqualTo("INVALID_DUE_DATE");
        // 회신이 온 업체는 기한만 바뀐다.
        assertThat(
                        decide(
                                        key(),
                                        "EXTEND",
                                        OffsetDateTime.now().plusDays(30).toString(),
                                        "연휴",
                                        vendors.get(0))
                                .data()
                                .path("vendors")
                                .get(0)
                                .path("status")
                                .asString())
                .isEqualTo("QUOTE_REVIEW");
    }

    @Test
    void oneWrongVendorChangesNothing() {
        String before =
                value(
                        "SELECT string_agg(status || reply_deadline, ',' ORDER BY rfq_vendor_id) FROM venfit.rfq_vendor");
        assertThat(decide(key(), "EXTEND", LATER, "연휴", vendors.get(0), vendors.get(2)).code())
                .isEqualTo("VENDOR_NOT_ELIGIBLE");
        assertThat(
                        decide(
                                        key(),
                                        "EXTEND",
                                        LATER,
                                        "연휴",
                                        vendors.get(0),
                                        UUID.randomUUID().toString())
                                .status())
                .isEqualTo(404);
        assertThat(decide(key(), "EXTEND", null, "연휴", vendors.get(0)).code())
                .isEqualTo("INVALID_DUE_DATE");
        assertThat(
                        decide(
                                        key(),
                                        "EXTEND",
                                        OffsetDateTime.now().minusMinutes(1).toString(),
                                        "연휴",
                                        vendors.get(0))
                                .code())
                .isEqualTo("INVALID_DUE_DATE");
        assertThat(
                        value(
                                "SELECT string_agg(status || reply_deadline, ',' ORDER BY rfq_vendor_id) FROM venfit.rfq_vendor"))
                .isEqualTo(before);
        set(vendors.get(1), "REMOVED");
        assertThat(decide(key(), "EXTEND", LATER, "연휴", vendors.get(0), vendors.get(1)).code())
                .isEqualTo("VENDOR_NOT_ELIGIBLE");
        assertThat(records()).isZero();
    }

    @Test
    void otherDecisionsAreOnlyRecorded() {
        String before =
                value(
                        "SELECT string_agg(status || reply_deadline, ',' ORDER BY rfq_vendor_id) FROM venfit.rfq_vendor");
        assertThat(
                        decide(
                                        key(),
                                        "REVIEW_RECEIVED",
                                        null,
                                        "충분함",
                                        vendors.get(0),
                                        vendors.get(1))
                                .data()
                                .path("vendors")
                                .size())
                .isEqualTo(2);
        assertThat(decide(key(), "SEARCH_MORE", null, "부족함", vendors.get(2)).status())
                .isEqualTo(200);
        assertThat(records()).isEqualTo(2);
        assertThat(
                        decide(
                                        key(),
                                        "REVIEW_RECEIVED",
                                        null,
                                        "충분함",
                                        vendors.get(0),
                                        vendors.get(2))
                                .code())
                .isEqualTo("VALIDATION_FAILED");
        assertThat(decide(key(), "SEARCH_MORE", LATER, "부족함", vendors.get(0)).code())
                .isEqualTo("VALIDATION_FAILED");
        assertThat(
                        value(
                                "SELECT string_agg(status || reply_deadline, ',' ORDER BY rfq_vendor_id) FROM venfit.rfq_vendor"))
                .isEqualTo(before);
        assertThat(count("task_run WHERE task <> 'RFQ_DRAFT'")).isZero();
    }

    @Test
    void refusesWrongRequests() {
        assertThat(decide("not-hex", "EXTEND", LATER, "연휴", vendors.get(0)).code())
                .isEqualTo("VALIDATION_FAILED");
        assertThat(decide(key(), "OTHER", LATER, "연휴", vendors.get(0)).code())
                .isEqualTo("VALIDATION_FAILED");
        assertThat(decide(key(), "EXTEND", LATER, " ", vendors.get(0)).code())
                .isEqualTo("REASON_REQUIRED");
        assertThat(decide(key(), "EXTEND", LATER, "연휴").code()).isEqualTo("NO_TARGET_SELECTED");
        login("P99999", Role.BUYER);
        assertThat(decide(key(), "EXTEND", LATER, "연휴", vendors.get(0)).status()).isEqualTo(404);
        login("P20101", Role.ADMIN);
        assertThat(decide(key(), "EXTEND", LATER, "연휴", vendors.get(0)).code())
                .isEqualTo("FORBIDDEN");
        login("P20101", Role.BUYER);
        selectVendor();
        assertThat(decide(key(), "EXTEND", LATER, "연휴", vendors.get(0)).code())
                .isEqualTo("ALREADY_SELECTED");
        jdbc.sql("UPDATE venfit.purchase_request_line SET closed_at = now()").update();
        assertThat(decide(key(), "EXTEND", LATER, "연휴", vendors.get(0)).code())
                .isEqualTo("LINE_CLOSED");
        assertThat(records()).isZero();
    }

    @Test
    void simultaneousCallsWithOneKeyDecideOnce() {
        String key = key();
        var replies =
                Stream.of(1, 2)
                        .map(i ->
                                CompletableFuture.supplyAsync(
                                        () -> decide(key, "EXTEND", LATER, "연휴", vendors.get(0))))
                        .toList()
                        .stream()
                        .map(CompletableFuture::join)
                        .toList();
        assertThat(replies).allMatch(r -> r.status() == 200);
        assertThat(replies.get(0).data()).isEqualTo(replies.get(1).data());
        assertThat(records()).isEqualTo(1);
    }

    /** 연결이 메일함을 기다리는 동안 기한을 늘렸으면 늘린 기한이 연결보다 먼저다. */
    @Test
    void anExtensionMadeWhileTheReplyWaitsComesBeforeTheLink() {
        ReplyDeadlineTests.reply("8", "sales@v14.example", "1");
        var collecting =
                new TransactionTemplate(transactions)
                        .execute(s -> {
                            collector.lockMailbox();
                            var started = CompletableFuture.runAsync(collector::collect);
                            for (int i = 0;
                                    i < 100
                                            && count("mail_message WHERE direction = 'IN'") == 0
                                            && jdbc.sql(
                                                                    "SELECT count(*) FROM pg_locks WHERE NOT granted AND locktype = 'advisory'")
                                                            .query(Integer.class)
                                                            .single()
                                                    == 0;
                                    i++) {
                                LockSupport.parkNanos(50_000_000);
                            }
                            assertThat(
                                            CompletableFuture.supplyAsync(() ->
                                                            decide(
                                                                            key(),
                                                                            "EXTEND",
                                                                            LATER,
                                                                            "연휴",
                                                                            vendors.get(0))
                                                                    .status())
                                                    .join())
                                    .isEqualTo(200);
                            return started;
                        });
        collecting.join();
        assertThat(
                        count(
                                "mail_message WHERE direction = 'IN' AND process_status = 'LINKED' AND NOT is_late"))
                .isEqualTo(1);
        assertThat(
                        count(
                                "mail_message_link k JOIN venfit.work_record w ON w.target_id = k.rfq_vendor_id WHERE (w.detail ->> 'extended_at')::timestamptz < k.created_at"))
                .isEqualTo(1);
    }

    private Reply decide(
            String key,
            String action,
            String newDeadlineAt,
            String reason,
            String... rfqVendorIds) {
        var body =
                new HashMap<String, Object>(
                        Map.of(
                                "action",
                                action,
                                "reason",
                                reason,
                                "rfqVendorIds",
                                List.of(rfqVendorIds)));
        if (newDeadlineAt != null) {
            body.put("newDeadlineAt", newDeadlineAt);
        }
        return write(path, key, body);
    }

    private int records() {
        return count(
                "work_record WHERE detail ->> 'request_hash' IS NOT NULL AND detail ->> 'deadline_action' IS NOT NULL");
    }

    private void set(String rfqVendorId, String status) {
        jdbc.sql("UPDATE venfit.rfq_vendor SET status = ? WHERE rfq_vendor_id = ?::uuid")
                .params(status, rfqVendorId)
                .update();
    }

    private String others() {
        return value(
                "SELECT string_agg(status || reply_deadline, ',' ORDER BY rfq_vendor_id) FROM venfit.rfq_vendor WHERE rfq_vendor_id <> '"
                        + vendors.get(0)
                        + "'");
    }

    /** 견적요청을 보내지 않은 업체는 기한이 지났어도 받은 견적으로 진행하는 대상이 아니다. */
    @Test
    void unsentVendorCannotBeReviewed() {
        select(1003);
        jdbc.sql("UPDATE venfit.rfq_vendor SET reply_deadline = '2026-01-02T03:04:05Z'").update();
        String unconfirmed =
                value("SELECT rfq_vendor_id FROM venfit.rfq_vendor WHERE vendor_id = 1003");
        for (String unsent : List.of(vendors.get(2), unconfirmed)) {
            assertThat(decide(key(), "REVIEW_RECEIVED", null, "충분함", vendors.get(0), unsent).code())
                    .isEqualTo("VALIDATION_FAILED");
        }
        assertThat(records()).isZero();
        // U-050을 거치지 않은 업체의 기본 기한은 보여 주지 않는다.
        assertThat(
                        decide(key(), "SEARCH_MORE", null, "부족함", unconfirmed)
                                .data()
                                .path("vendors")
                                .get(0)
                                .path("replyDeadline")
                                .isNull())
                .isTrue();
    }
}
