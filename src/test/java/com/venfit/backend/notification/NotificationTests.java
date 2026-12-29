package com.venfit.backend.notification;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.rfq.RfqApiTest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** U-031, U-033 */
class NotificationTests extends RfqApiTest {

    private static final String PATH = "/api/v1/notifications";

    @BeforeEach
    void empty() {
        jdbc.sql("DELETE FROM venfit.notification").update();
    }

    @Test
    void pagesMyNotificationsNewestFirst() {
        var made = new ArrayList<String>();
        for (int i = 0; i < 5; i++) {
            made.addFirst(add("P20101", "PENDING", i));
        }
        add("P30101", "PENDING", 6);
        add("P20101", "HELD", 7);
        add("P20101", "FAILED", 8);
        var first = read(PATH + "?limit=1").data().get(0);
        assertThat(first.path("kind").asString()).isEqualTo("PR_DELETED");
        assertThat(first.path("targetRef").path("eventScope").asString()).isEqualTo("PR");
        assertThat(first.path("purchaseRequestId").isString()).isTrue();
        assertThat(first.has("readAt")).isFalse();
        var seen = new ArrayList<String>();
        String cursor = "";
        do {
            var page = read(PATH + "?limit=2" + cursor);
            seen.addAll(ids(page));
            var next = page.body().path("meta").path("nextCursor");
            cursor = next.isNull() ? null : "&cursor=" + next.asString();
        } while (cursor != null);
        assertThat(seen).containsExactlyElementsOf(made);
    }

    @Test
    void keepsTheFirstReadTime() {
        String old = add("P20101", "PENDING", 0);
        String fresh = add("P20101", "PENDING", 1);
        var readAt = markRead(old).data().path("readAt");
        assertThat(readAt.asString()).endsWith("Z");
        assertThat(markRead(old).data().path("readAt")).isEqualTo(readAt);
        assertThat(ids(read(PATH + "?unreadOnly=true"))).containsExactly(fresh);
        assertThat(read(PATH).data().get(1).path("readAt")).isEqualTo(readAt);
        assertThat(count("notification WHERE status = 'READ'")).isEqualTo(1);
    }

    @Test
    void hidesWhatIsNotMine() {
        String mine = add("P20101", "PENDING", 0);
        String other = add("P30101", "PENDING", 1);
        assertThat(markRead(other).status()).isEqualTo(404);
        assertThat(markRead(UUID.randomUUID().toString()).status()).isEqualTo(404);
        login("P20101", Role.ADMIN);
        assertThat(read(PATH).status()).isEqualTo(403);
        assertThat(markRead(mine).status()).isEqualTo(403);
        login("P20101", Role.BUYER);
        jdbc.sql("UPDATE venfit.purchase_request SET buyer_emp_no = 'P30101'").update();
        assertThat(ids(read(PATH))).isEmpty();
        assertThat(markRead(mine).status()).isEqualTo(404);
        assertThat(count("notification WHERE read_at IS NOT NULL")).isZero();
        jdbc.sql("UPDATE venfit.notification SET purchase_request_id = NULL").update();
        assertThat(ids(read(PATH))).containsExactly(mine);
    }

    private Reply markRead(String id) {
        return write(PATH + "/" + id + "/read", null, Map.of());
    }

    private static List<String> ids(Reply reply) {
        return reply.data().valueStream().map(n -> n.path("notificationId").asString()).toList();
    }

    private String add(String recipient, String status, int minute) {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.notification (tenant_id, recipient_emp_no, kind, purchase_request_id, target_ref, message, status, created_at)
                        SELECT tenant_id, ?, 'PR_DELETED', purchase_request_id, '{"eventScope": "PR"}', '구매요청이 삭제됐습니다.', ?, '2026-12-28T00:00:00Z'::timestamptz + make_interval(mins => ?)
                        FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?::uuid RETURNING notification_id::text
                        """)
                .params(recipient, status, minute, LINE)
                .query(String.class)
                .single();
    }
}
