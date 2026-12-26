package com.venfit.backend.rfq;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.Tasks;
import com.venfit.backend.common.Tasks.TaskCommand;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** 일일 회신 확인과 독촉 초안(RFQ-05, E-05). 글은 에이전트가 T-14로 쓰고, 담당자가 승인해야만 나간다. */
@Service
class Reminders {

    private static final Logger log = LoggerFactory.getLogger(Reminders.class);
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    private final RfqLines lines;
    private final MailDrafts drafts;
    private final ReplyCollector replies;
    private final Tasks tasks;
    private final Access access;
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;

    Reminders(
            RfqLines lines,
            MailDrafts drafts,
            ReplyCollector replies,
            Tasks tasks,
            Access access,
            JdbcClient jdbc,
            TransactionTemplate tx) {
        this.lines = lines;
        this.drafts = drafts;
        this.replies = replies;
        this.tasks = tasks;
        this.access = access;
        this.jdbc = jdbc;
        this.tx = tx;
    }

    private record Target(UUID rfqVendorId, UUID purchaseRequestLineId) {}

    /** 평일 09~18시(한국 시각)에만 일한다. 업체마다 하루 한 번이라 여러 번 불러도 된다. 회신을 확인하지 못했으면 만들지 않는다. */
    void run(Clock clock) {
        ZonedDateTime now = ZonedDateTime.now(clock.withZone(KST));
        if (now.getDayOfWeek().compareTo(DayOfWeek.FRIDAY) > 0
                || now.getHour() < 9
                || now.getHour() >= 18
                || !replies.collect()) {
            return;
        }
        for (Target target : targets(null, now)) {
            try {
                tx.executeWithoutResult(t -> draft(target, now));
            } catch (RuntimeException e) {
                log.warn("독촉 초안을 만들지 못했습니다. 다음 실행에서 다시 합니다. ({})", e.getClass().getSimpleName());
            }
        }
    }

    private void draft(Target target, ZonedDateTime now) {
        var line = lines.lock(target.purchaseRequestLineId());
        if (line.closed()
                || line.held()
                || lines.selected(target.purchaseRequestLineId())
                || targets(target.rfqVendorId(), now).isEmpty()
                || drafts.remaining(target.rfqVendorId(), "REMINDER") <= 0) {
            return;
        }
        drafts.openOrCreate(target.rfqVendorId(), "REMINDER_MAIL");
        tasks.enqueue(
                new TaskCommand(
                        "SCHEDULE",
                        eventId(now) + target.rfqVendorId(),
                        "REMINDER_DRAFT",
                        target.purchaseRequestLineId(),
                        "SYSTEM",
                        Map.of("rfqVendorIds", List.of(target.rfqVendorId()))));
    }

    private static String eventId(ZonedDateTime now) {
        return "daily-reply/" + now.toLocalDate() + "/";
    }

    /** 기한 전이고 마지막으로 보낸 뒤 회신이 없는 업체. 끝나지 않은 독촉이 있거나 오늘 이미 만들었으면 뺀다. rfqVendorId가 있으면 그 업체만 본다. */
    private List<Target> targets(UUID rfqVendorId, ZonedDateTime now) {
        return jdbc.sql(
                        """
                        SELECT v.rfq_vendor_id, r.purchase_request_line_id FROM venfit.rfq_vendor v JOIN venfit.rfq r ON r.rfq_id = v.rfq_id
                        WHERE v.tenant_id = :tenant AND (CAST(:id AS uuid) IS NULL OR v.rfq_vendor_id = :id) AND r.status = 'OPEN' AND v.status = 'REPLY_WAIT' AND v.sent_at IS NOT NULL
                          AND v.reply_deadline > :now
                          AND (v.last_reply_at IS NULL OR v.last_reply_at < (SELECT max(s.completed_at) FROM venfit.draft s WHERE s.rfq_vendor_id = v.rfq_vendor_id AND s.status = 'DONE'))
                          AND NOT EXISTS (SELECT 1 FROM venfit.draft d WHERE d.rfq_vendor_id = v.rfq_vendor_id AND d.kind = 'REMINDER_MAIL'
                                          AND d.status IN ('WRITING', 'APPROVAL_WAIT', 'EXECUTING'))
                          AND NOT EXISTS (SELECT 1 FROM venfit.task_run k WHERE k.tenant_id = v.tenant_id AND k.task = 'REMINDER_DRAFT' AND k.event_id = :event || v.rfq_vendor_id)
                          AND NOT\
                        """
                                + ReplyCollector.UNLINKED
                                + "ORDER BY v.rfq_vendor_id")
                .param("tenant", access.tenantId())
                .param("id", rfqVendorId)
                .param("now", now.toOffsetDateTime())
                .param("event", eventId(now))
                .query(Target.class)
                .list();
    }
}
