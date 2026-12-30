package com.venfit.backend.notification;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonRawValue;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.Data;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.Page;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 구매 담당자가 받은 알림(U-031, U-033). */
@RestController
@RequestMapping("/api/v1/notifications")
class Notifications {

    /** 본인이 받았고 지금도 담당인 구매요청의 알림. 담당자를 확인하지 못했거나 만들지 못한 알림은 뺀다. */
    private static final String MINE =
            """
            n.tenant_id = :tenant AND n.recipient_emp_no = :buyer AND n.status NOT IN ('HELD', 'FAILED')
              AND (n.purchase_request_id IS NULL OR EXISTS (SELECT 1 FROM venfit.purchase_request p
                   WHERE p.purchase_request_id = n.purchase_request_id AND p.tenant_id = n.tenant_id AND p.buyer_emp_no = :buyer))
            """;

    private static final String SELECT =
            "SELECT n.notification_id, n.kind, n.message, n.target_ref::text AS target_ref, n.purchase_request_id, n.created_at, n.read_at FROM venfit.notification n WHERE ";

    private final Access access;
    private final JdbcClient jdbc;

    Notifications(Access access, JdbcClient jdbc) {
        this.access = access;
        this.jdbc = jdbc;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Notification(
            UUID notificationId,
            String kind,
            String message,
            @JsonRawValue String targetRef,
            UUID purchaseRequestId,
            OffsetDateTime createdAt,
            OffsetDateTime readAt) {}

    record Read(OffsetDateTime readAt) {}

    /** U-031. 최신순. */
    @GetMapping
    Page<Notification> list(
            @RequestParam(defaultValue = "false") boolean unreadOnly,
            @RequestParam(required = false) UUID cursor,
            @RequestParam(required = false) Integer limit) {
        String buyer = buyer(access.currentUser());
        int size = Page.limit(limit);
        var rows =
                jdbc.sql(
                                SELECT
                                        + MINE
                                        + """
                                          AND (NOT :unreadOnly OR n.read_at IS NULL)
                                          AND (:cursor::uuid IS NULL OR (n.created_at, n.notification_id) <
                                               (SELECT c.created_at, c.notification_id FROM venfit.notification c
                                                WHERE c.tenant_id = :tenant AND c.recipient_emp_no = :buyer AND c.notification_id = :cursor::uuid))
                                        ORDER BY n.created_at DESC, n.notification_id DESC LIMIT :limit
                                        """)
                        .param("tenant", access.tenantId())
                        .param("buyer", buyer)
                        .param("unreadOnly", unreadOnly)
                        .param("cursor", cursor)
                        .param("limit", size + 1)
                        .query(Notification.class)
                        .list();
        return Page.of(rows, size, Notification::notificationId);
    }

    /** U-033. 다시 눌러도 처음 읽은 시각을 돌려준다. */
    @PostMapping("/{notificationId}/read")
    Data<Read> read(@PathVariable UUID notificationId) {
        return new Data<>(
                jdbc.sql(
                                "UPDATE venfit.notification n SET read_at = COALESCE(n.read_at, now()), status = 'READ', updated_at = now() WHERE n.notification_id = :id AND "
                                        + MINE
                                        + " RETURNING n.read_at")
                        .param("id", notificationId)
                        .param("tenant", access.tenantId())
                        .param("buyer", buyer(access.currentUser()))
                        .query(Read.class)
                        .optional()
                        .orElseThrow(
                                () -> new ApiException(ErrorCode.NOT_FOUND, "대상을 찾을 수 없습니다.")));
    }

    /** U-032가 되풀이해 읽는 최근 알림. 늦게 커밋된 것도 잡히게 조금 지난 것까지 준다. */
    List<Notification> recent(String buyer) {
        return jdbc.sql(
                        SELECT
                                + MINE
                                + " AND n.created_at > now() - interval '5 minutes' ORDER BY n.created_at, n.notification_id")
                .param("tenant", access.tenantId())
                .param("buyer", buyer)
                .query(Notification.class)
                .list();
    }

    static String buyer(CurrentUser user) {
        if (!user.roles().contains(Role.BUYER)) {
            throw new ApiException(ErrorCode.FORBIDDEN, "구매 담당자만 할 수 있습니다.");
        }
        return user.empNo();
    }
}
