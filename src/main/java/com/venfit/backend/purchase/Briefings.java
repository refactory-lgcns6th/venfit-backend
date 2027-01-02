package com.venfit.backend.purchase;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.Data;
import com.venfit.backend.quote.QuoteComparisons;
import com.venfit.backend.rfq.RfqLines;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** U-030·T-06 구매 업무 브리핑. 종류마다 따로 읽어, 하나를 읽지 못해도 나머지는 준다. */
@Service
class Briefings {

    private static final Logger log = LoggerFactory.getLogger(Briefings.class);

    /** 담당자의 품목행. 끝난 행은 통지 메일 승인에만 쓰고 보류로 보지 않는다. */
    private static final String LINE =
            """
            SELECT l.purchase_request_id, l.purchase_request_line_id AS id, l.line_no, p.created_at AS requested_at,
                   l.closed_at IS NULL AND p.deleted_at IS NULL AND p.status = 'REGISTERED' AS open,
                   EXISTS (SELECT 1 FROM venfit.quote_comparison c
                           WHERE c.purchase_request_line_id = l.purchase_request_line_id AND c.status = 'CONFIRMED') AS selected,
                   l.closed_at IS NULL AND\s\
            """
                    + PurchaseRequestDetails.ON_HOLD
                    + """
                     AS on_hold
                    FROM venfit.purchase_request_line l JOIN venfit.purchase_request p
                        ON p.purchase_request_id = l.purchase_request_id AND p.tenant_id = l.tenant_id
                    WHERE l.tenant_id = ? AND p.buyer_emp_no = ?\
                    """;

    private static final String LATEST_RUN =
            """
            FROM line l JOIN LATERAL (
                SELECT e.status FROM venfit.eval_run e WHERE e.purchase_request_line_id = l.id
                ORDER BY e.created_at DESC, e.eval_run_id DESC LIMIT 1) run ON true
            WHERE l.open AND\s\
            """;

    /** 업체를 선정하기 전의 업체별 업무. */
    private static final String VENDOR =
            """
            FROM line l JOIN venfit.rfq r ON r.purchase_request_line_id = l.id AND r.status = 'OPEN'
            JOIN venfit.rfq_vendor v ON v.rfq_id = r.rfq_id AND v.status NOT IN ('REMOVED', 'ENDED')
            """;

    enum Type {
        NEW_PR(
                """
                SELECT l.purchase_request_id, NULL::uuid AS line_id, NULL::bigint AS vendor_id, NULL::timestamptz AS due_at, NULL::text AS next_action,
                       bool_or(l.on_hold) AS on_hold, min(l.requested_at) AS requested_at, min(l.line_no) AS line_no
                FROM line l WHERE l.open
                  AND NOT EXISTS (SELECT 1 FROM venfit.eval_run e JOIN venfit.purchase_request_line o ON o.purchase_request_line_id = e.purchase_request_line_id
                                  WHERE o.purchase_request_id = l.purchase_request_id)
                GROUP BY l.purchase_request_id\
                """),
        RECOMMENDATION_IN_PROGRESS(
                item("NULL::bigint", "NULL::timestamptz", "NULL")
                        + LATEST_RUN
                        + "run.status NOT IN ('DONE', 'FAILED', 'STOPPED')"),
        RECOMMENDATION_DONE(
                item(
                                "NULL::bigint",
                                "NULL::timestamptz",
                                "CASE WHEN "
                                        + PurchaseRequestDetails.SELECTABLE
                                        + " THEN 'SELECT_RFQ_TARGET' END")
                        + LATEST_RUN
                        + "run.status = 'DONE' AND NOT l.selected AND NOT "
                        + PurchaseRequestDetails.TARGET_CONFIRMED),
        RECOMMENDATION_FAILED(
                item("NULL::bigint", "NULL::timestamptz", "NULL")
                        + LATEST_RUN
                        + "run.status = 'FAILED'"),
        RECOMMENDATION_STOPPED(
                item("NULL::bigint", "NULL::timestamptz", "NULL")
                        + LATEST_RUN
                        + "run.status = 'STOPPED'"),
        /**
         * 비교표가 쓰는 회신과 같은 것을 본다. 견적이나 아직 분류하지 않은 회신이 있으면 그중 최신이고, 견적 아닌 회신은 견적이 없을 때만 본다. 반영하지 않기로
         * 했거나 대체된 견적과 기한 뒤에 온 회신 중 견적이 아니라고 분류한 것은 비교표에 들어가지 않으므로 건너뛴다. 같은 비교표를 다시 쓰는 경우가 있어 시각만으로
         * 가리지 않고 비교표의 업체 행과 맞춰 본다.
         */
        REPLY_ARRIVED(
                item("v.vendor_id", "NULL::timestamptz", "NULL")
                        + VENDOR
                        + """
                        JOIN LATERAL (
                            SELECT m.received_at, m.reply_type, q.quote_id, q.updated_at FROM venfit.mail_message m
                            LEFT JOIN venfit.quote q ON q.mail_message_id = m.mail_message_id AND q.rfq_vendor_id = v.rfq_vendor_id AND NOT\s\
                        """
                        + QuoteComparisons.replaced("q")
                        + """
                        WHERE m.tenant_id = v.tenant_id AND m.direction = 'IN' AND m.process_status = 'LINKED' AND\s\
                        """
                        + QuoteComparisons.mailLinkedTo("m", "v.rfq_vendor_id")
                        + """
                          AND (q.quote_id IS NOT NULL OR m.reply_type IS DISTINCT FROM 'QUESTION' OR NOT v.needs_buyer_reply)
                          AND CASE WHEN q.quote_id IS NULL THEN m.reply_type IS NULL OR m.received_at <= v.reply_deadline
                                   ELSE q.late_decision IS DISTINCT FROM 'DECLINED' AND q.status <> 'SUPERSEDED' END
                            ORDER BY (q.quote_id IS NOT NULL OR m.reply_type IS NULL) DESC, m.received_at DESC, m.mail_message_id DESC LIMIT 1) reply ON true
                        WHERE l.open AND NOT l.selected AND NOT EXISTS (
                            SELECT 1 FROM venfit.quote_comparison_row w JOIN venfit.quote_comparison c ON c.quote_comparison_id = w.quote_comparison_id
                            WHERE w.rfq_vendor_id = v.rfq_vendor_id
                              AND c.quote_comparison_id = (SELECT x.quote_comparison_id FROM venfit.quote_comparison x
                                                           WHERE x.purchase_request_line_id = l.id AND x.kind = 'COMPARISON' ORDER BY x.version_no DESC LIMIT 1)
                              AND CASE WHEN reply.quote_id IS NOT NULL THEN w.quote_id = reply.quote_id AND reply.updated_at < c.created_at
                                       ELSE w.inclusion <> 'NO_REPLY' AND w.quote_id IS NULL AND reply.received_at <= v.reply_deadline
                                            AND (reply.reply_type IS NOT NULL OR w.inclusion_reason IS DISTINCT FROM '\
                        """
                        + QuoteComparisons.REPLIED_WITHOUT_QUOTE
                        + "') END)"),
        VENDOR_SELECTION_PENDING(
                item(
                                "NULL::bigint",
                                "NULL::timestamptz",
                                "CASE WHEN "
                                        + PurchaseRequestDetails.TRANSFER_DRAFT_READY
                                        + " THEN 'SELECT_VENDOR' END")
                        + ", c.quote_comparison_id, c.created_at "
                        + PurchaseRequestDetails.VENDOR_SELECTION_PENDING),
        VENDOR_QUESTION(
                item("v.vendor_id", "v.reply_deadline", "NULL")
                        + VENDOR
                        + "WHERE l.open AND NOT l.selected AND v.needs_buyer_reply"),
        /** U-034와 같은 조건이되 보류한 것도 보여 준다. */
        APPROVAL_PENDING(
                "SELECT l.purchase_request_id, l.id AS line_id, w.vendor_id, w.due_at, "
                        + Approvals.ACTION
                        + " AS next_action, l.on_hold, l.requested_at, l.line_no FROM ("
                        + Approvals.WAITING
                        + ") w JOIN line l ON l.id = w.id"),
        /** 기한이 지나 담당자가 연장이나 진행을 정해야 하는 업체도 넣는다. 지금 기한 뒤에 받은 견적으로 진행하기로 정한 업체는 뺀다. */
        DEADLINE(
                item("v.vendor_id", "v.reply_deadline", "NULL")
                        + VENDOR
                        + """
                        WHERE l.open AND NOT l.selected AND v.status IN ('REPLY_WAIT', 'REPLY_CHECK_WAIT', 'NO_REPLY', 'DEADLINE_DECISION_WAIT')
                          AND NOT EXISTS (
                              SELECT 1 FROM venfit.work_record w
                              WHERE w.tenant_id = v.tenant_id AND w.purchase_request_line_id = l.id
                                AND w.kind = 'STATUS_CHANGED' AND w.target_type = 'PURCHASE_REQUEST_LINE'
                                AND w.detail ->> 'deadline_action' = 'REVIEW_RECEIVED'
                                AND w.created_at >= v.reply_deadline
                                AND EXISTS (SELECT 1 FROM jsonb_array_elements(COALESCE(w.detail -> 'response' -> 'vendors', '[]'::jsonb)) e
                                            WHERE e ->> 'rfqVendorId' = v.rfq_vendor_id::text))\
                        """),
        HANDOFF_RESULT(
                item("NULL::bigint", "NULL::timestamptz", "NULL")
                        + """
                        FROM line l JOIN venfit.draft d ON d.purchase_request_line_id = l.id
                        WHERE l.open AND d.kind = 'ERP_TRANSFER' AND d.status IN ('CORRECTION_WAIT', 'REPLY_REVIEW_WAIT')\
                        """);

        private final String sql;

        Type(String sql) {
            this.sql = sql;
        }

        private static String item(String vendorId, String dueAt, String nextAction) {
            return "SELECT l.purchase_request_id, l.id AS line_id, %s AS vendor_id, %s AS due_at, %s AS next_action, l.on_hold, l.requested_at, l.line_no "
                    .formatted(vendorId, dueAt, nextAction);
        }
    }

    enum Group {
        OVERDUE,
        DUE_TODAY,
        UPCOMING,
        NO_DUE
    }

    /** nextAction은 U-021의 nextActions[].type과 같은 값이다. 보류 중이거나 해당하는 값이 없으면 null이다. */
    record Item(
            Type type,
            UUID purchaseRequestId,
            @JsonInclude(JsonInclude.Include.NON_NULL) UUID purchaseRequestLineId,
            @JsonInclude(JsonInclude.Include.NON_NULL) Long vendorId,
            @JsonInclude(JsonInclude.Include.NON_NULL) String vendorName,
            @JsonInclude(JsonInclude.Include.NON_NULL) Instant dueAt,
            String nextAction,
            boolean onHold) {}

    record Briefing(Map<Group, List<Item>> groups, Instant asOf) {}

    private final RfqLines lines;
    private final Access access;
    private final JdbcClient jdbc;
    private final QuoteComparisons comparisons;

    Briefings(RfqLines lines, Access access, JdbcClient jdbc, QuoteComparisons comparisons) {
        this.lines = lines;
        this.access = access;
        this.jdbc = jdbc;
        this.comparisons = comparisons;
    }

    /** 읽지 못한 종류가 있으면 meta에 적어, 업무가 없는 것과 구별하게 한다. */
    Data<Briefing> read() {
        return read(lines.buyer());
    }

    Data<Briefing> read(String buyer) {
        UUID tenant = access.tenantId();
        Instant asOf = Instant.now();
        var items = new ArrayList<Item>();
        var failed = new ArrayList<String>();
        for (Type type : Type.values()) {
            try {
                items.addAll(items(type, tenant, buyer));
            } catch (DataAccessException e) {
                log.warn("브리핑 조회 실패 type={} error={}", type, e.getClass().getSimpleName());
                failed.add(type.name());
            }
        }
        items.sort(
                Comparator.comparing(Item::dueAt, Comparator.nullsLast(Comparator.naturalOrder())));
        var groups = new EnumMap<Group, List<Item>>(Group.class);
        for (Group group : Group.values()) {
            groups.put(group, new ArrayList<>());
        }
        items.forEach(item -> groups.get(group(item.dueAt(), asOf)).add(item));
        return new Data<>(
                new Briefing(groups, asOf), failed.isEmpty() ? null : new Data.Meta(true, failed));
    }

    /** 오늘은 한국 날짜로 가린다. 오늘 안이라도 이미 지났으면 기한 초과다. */
    static Group group(Instant dueAt, Instant now) {
        if (dueAt == null) {
            return Group.NO_DUE;
        }
        if (dueAt.isBefore(now)) {
            return Group.OVERDUE;
        }
        Instant tomorrow =
                now.atZone(ZoneId.of("Asia/Seoul"))
                        .truncatedTo(ChronoUnit.DAYS)
                        .plusDays(1)
                        .toInstant();
        return dueAt.isBefore(tomorrow) ? Group.DUE_TODAY : Group.UPCOMING;
    }

    private List<Item> items(Type type, UUID tenant, String buyer) {
        record Row(
                UUID purchaseRequestId,
                UUID lineId,
                Long vendorId,
                String vendorName,
                Instant dueAt,
                boolean onHold,
                String nextAction,
                UUID reviewId,
                OffsetDateTime reviewCreatedAt) {}

        return jdbc
                .sql(
                        "WITH line AS ("
                                + LINE
                                + "), item AS ("
                                + type.sql
                                + """
                                )
                                SELECT i.*, CASE WHEN i.vendor_id IS NOT NULL THEN COALESCE(m.vendor_name, i.vendor_id::text) END AS vendor_name
                                FROM item i LEFT JOIN common_mirror.vendor m ON m.vendor_id = i.vendor_id
                                ORDER BY i.requested_at, i.purchase_request_id, i.line_no, i.vendor_id\
                                """)
                .params(tenant, buyer)
                .query((rs, n) -> {
                    var due = rs.getObject("due_at", OffsetDateTime.class);
                    boolean onHold = rs.getBoolean("on_hold");
                    String nextAction = onHold ? null : rs.getString("next_action");
                    boolean checkReview =
                            type == Type.VENDOR_SELECTION_PENDING
                                    && "SELECT_VENDOR".equals(nextAction);
                    return new Row(
                            rs.getObject("purchase_request_id", UUID.class),
                            rs.getObject("line_id", UUID.class),
                            rs.getObject("vendor_id", Long.class),
                            rs.getString("vendor_name"),
                            due == null ? null : due.toInstant(),
                            onHold,
                            nextAction,
                            checkReview ? rs.getObject("quote_comparison_id", UUID.class) : null,
                            checkReview ? rs.getObject("created_at", OffsetDateTime.class) : null);
                })
                .list()
                .stream()
                .map(row ->
                        new Item(
                                type,
                                row.purchaseRequestId(),
                                row.lineId(),
                                row.vendorId(),
                                row.vendorName(),
                                row.dueAt(),
                                row.reviewId() == null
                                                || comparisons.areReviewQuotesFresh(
                                                        row.lineId(),
                                                        row.reviewId(),
                                                        row.reviewCreatedAt())
                                        ? row.nextAction()
                                        : null,
                                row.onHold()))
                .toList();
    }
}
