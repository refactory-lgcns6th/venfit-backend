package com.venfit.backend.vendor;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.erpclient.ErpClient;
import com.venfit.backend.erpclient.ErpClient.CompletedReceipt;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** E-13. ERP 조회를 모두 마친 뒤 입고 기록과 실행 이력을 함께 저장한다. */
@Service
class ReceiptReflection {

    private static final Logger log = LoggerFactory.getLogger(ReceiptReflection.class);
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private final JdbcClient jdbc;
    private final Access access;
    private final ErpClient erp;
    private final TransactionTemplate tx;
    private final int overlapDays;

    ReceiptReflection(
            JdbcClient jdbc,
            Access access,
            ErpClient erp,
            TransactionTemplate tx,
            @Value("${venfit.receipts.overlap-days}") int overlapDays) {
        if (overlapDays < 1) {
            throw new IllegalArgumentException("입고 조회의 겹치는 기간은 1일 이상이어야 합니다.");
        }
        this.jdbc = jdbc;
        this.access = access;
        this.erp = erp;
        this.tx = tx;
        this.overlapDays = overlapDays;
    }

    void run(OffsetDateTime startedAt) {
        LocalDate today = startedAt.atZoneSameInstant(SEOUL).toLocalDate();
        UUID tenant = access.tenantId();
        Optional<SuccessfulRun> previous = lastSuccess(tenant);
        if (alreadyDone(previous, today)) {
            return;
        }
        String eventId = "schedule.receipt-reflect.daily/" + today;
        LocalDate since =
                previous.map(run -> run.date().minusDays(overlapDays))
                        .orElseGet(() -> initialSince(tenant, today, startedAt));
        LocalDate earliestMissing =
                previous.map(SuccessfulRun::earliestMissingItemCode).orElse(null);
        if (earliestMissing != null && earliestMissing.isBefore(since)) {
            since = earliestMissing;
        }
        List<CompletedReceipt> receipts;
        List<CompletedReceipt> missingCodes;
        LocalDate retryFrom;
        Map<String, String> itemNames;
        try {
            String token = access.erpReadToken();
            receipts = readReceipts(since, token);
            missingCodes = receipts.stream().filter(r -> !hasItemCode(r)).toList();
            retryFrom =
                    missingCodes.stream()
                            .map(CompletedReceipt::completedOn)
                            .min(LocalDate::compareTo)
                            .orElse(null);
            itemNames = readItemNames(tenant, receipts, token);
        } catch (RuntimeException e) {
            if (previous.isEmpty()) {
                markInitialAttemptFailed(tenant, eventId, e);
            }
            throw e;
        }

        LocalDate queriedSince = since;
        boolean saved =
                Boolean.TRUE.equals(
                        tx.execute(status -> {
                            if (!tryLock(tenant) || alreadyDone(lastSuccess(tenant), today)) {
                                return false;
                            }
                            receipts.stream()
                                    .filter(ReceiptReflection::hasItemCode)
                                    .forEach(r -> save(tenant, r));
                            itemNames.forEach((code, name) -> fillItemName(tenant, code, name));
                            confirmReceipts(tenant);
                            jdbc.sql(
                                            """
                                            INSERT INTO venfit.task_run
                                                (tenant_id, start_kind, event_id, task, status, actor, payload, started_at, ended_at, result)
                                            VALUES (?, 'SCHEDULE', ?, 'TXN_ITEM_REFLECT', 'DONE', 'SYSTEM',
                                                    jsonb_build_object('since', ?::text), ?, clock_timestamp(),
                                                    jsonb_build_object('missingItemCode',
                                                        jsonb_build_object('count', ?::int, 'earliestCompletedOn', ?::date)))
                                            ON CONFLICT (tenant_id, event_id, task) DO UPDATE
                                            SET status = 'DONE',
                                                started_at = EXCLUDED.started_at,
                                                ended_at = clock_timestamp(),
                                                result = EXCLUDED.result,
                                                updated_at = clock_timestamp()
                                            WHERE venfit.task_run.status <> 'DONE'
                                            """)
                                    .params(
                                            tenant,
                                            eventId,
                                            queriedSince.toString(),
                                            startedAt,
                                            missingCodes.size(),
                                            retryFrom)
                                    .update();
                            jdbc.sql(
                                            """
                                            UPDATE venfit.task_run
                                            SET status = 'FAILED',
                                                ended_at = COALESCE(ended_at, clock_timestamp()),
                                                updated_at = clock_timestamp()
                                            WHERE tenant_id = ? AND task = 'TXN_ITEM_REFLECT'
                                              AND status = 'RUNNING' AND event_id <> ?
                                            """)
                                    .params(tenant, eventId)
                                    .update();
                            return true;
                        }));
        if (saved && !missingCodes.isEmpty()) {
            log.warn("ERP 품목코드가 없어 입고 기록을 보류함. count={}", missingCodes.size());
        }
    }

    private record SuccessfulRun(LocalDate date, LocalDate earliestMissingItemCode) {}

    private boolean tryLock(UUID tenant) {
        return Boolean.TRUE.equals(
                jdbc.sql("SELECT pg_try_advisory_xact_lock(hashtextextended(?, 0))")
                        .param("schedule.receipt-reflect.daily/" + tenant)
                        .query(Boolean.class)
                        .single());
    }

    private LocalDate initialSince(UUID tenant, LocalDate today, OffsetDateTime startedAt) {
        LocalDate defaultSince = today.minusDays(overlapDays);
        LocalDate recorded =
                tx.execute(status -> {
                    LocalDate existing = earliestAttemptSince(tenant);
                    if (existing != null) {
                        return existing;
                    }
                    if (!tryLock(tenant) || lastSuccess(tenant).isPresent()) {
                        return defaultSince;
                    }
                    existing = earliestAttemptSince(tenant);
                    if (existing != null) {
                        return existing;
                    }
                    jdbc.sql(
                                    """
                                    INSERT INTO venfit.task_run
                                        (tenant_id, start_kind, event_id, task, status, actor, payload, started_at)
                                    VALUES (?, 'SCHEDULE', ?, 'TXN_ITEM_REFLECT', 'RUNNING', 'SYSTEM',
                                            jsonb_build_object('since', ?::text), ?)
                                    ON CONFLICT (tenant_id, event_id, task) DO NOTHING
                                    """)
                            .params(
                                    tenant,
                                    "schedule.receipt-reflect.daily/" + today,
                                    defaultSince.toString(),
                                    startedAt)
                            .update();
                    return defaultSince;
                });
        return recorded != null && recorded.isBefore(defaultSince) ? recorded : defaultSince;
    }

    private LocalDate earliestAttemptSince(UUID tenant) {
        return jdbc.sql(
                        """
                        SELECT min((payload ->> 'since')::date)
                        FROM venfit.task_run
                        WHERE tenant_id = ? AND task = 'TXN_ITEM_REFLECT'
                          AND payload ->> 'since' IS NOT NULL
                        """)
                .param(tenant)
                .query(LocalDate.class)
                .optional()
                .orElse(null);
    }

    private void markInitialAttemptFailed(UUID tenant, String eventId, RuntimeException cause) {
        try {
            jdbc.sql(
                            """
                            UPDATE venfit.task_run
                            SET status = 'FAILED', ended_at = clock_timestamp(), updated_at = clock_timestamp()
                            WHERE tenant_id = ? AND event_id = ? AND task = 'TXN_ITEM_REFLECT'
                              AND status = 'RUNNING'
                            """)
                    .params(tenant, eventId)
                    .update();
        } catch (RuntimeException suppressed) {
            cause.addSuppressed(suppressed);
        }
    }

    private Optional<SuccessfulRun> lastSuccess(UUID tenant) {
        return jdbc.sql(
                        """
                        SELECT (started_at AT TIME ZONE 'Asia/Seoul')::date AS run_date,
                               (result #>> '{missingItemCode,earliestCompletedOn}')::date AS retry_from
                        FROM venfit.task_run
                        WHERE tenant_id = ? AND task = 'TXN_ITEM_REFLECT' AND status = 'DONE'
                        ORDER BY started_at DESC LIMIT 1
                        """)
                .param(tenant)
                .query((rs, i) ->
                        new SuccessfulRun(
                                rs.getObject("run_date", LocalDate.class),
                                rs.getObject("retry_from", LocalDate.class)))
                .optional();
    }

    private static boolean alreadyDone(Optional<SuccessfulRun> lastSuccess, LocalDate today) {
        return lastSuccess.filter(run -> !run.date().isBefore(today)).isPresent();
    }

    private static boolean hasItemCode(CompletedReceipt receipt) {
        return receipt.itemCode() != null && !receipt.itemCode().isBlank();
    }

    private List<CompletedReceipt> readReceipts(LocalDate since, String token) {
        List<CompletedReceipt> receipts = new ArrayList<>();
        Set<String> seenCursors = new HashSet<>();
        String cursor = null;
        do {
            var page = erp.completedReceipts(token, since, cursor).data();
            receipts.addAll(page.receipts());
            cursor = page.nextCursor();
            if (cursor != null && (cursor.isBlank() || !seenCursors.add(cursor))) {
                throw new IllegalStateException("A-14의 다음 페이지를 확인할 수 없습니다.");
            }
        } while (cursor != null);
        return receipts;
    }

    private Map<String, String> readItemNames(
            UUID tenant, List<CompletedReceipt> receipts, String token) {
        var incoming = receipts.stream().filter(ReceiptReflection::hasItemCode).toList();
        List<String> codes =
                jdbc.sql(
                                """
                                SELECT item_code FROM venfit.receipt_record
                                WHERE tenant_id = ? AND confirmed_at IS NULL AND item_name IS NULL
                                UNION
                                SELECT i.item_code
                                FROM unnest(?::text[], ?::text[], ?::text[], ?::text[]) AS i(site_code, order_no, line_no, item_code)
                                WHERE NOT EXISTS (
                                    SELECT 1 FROM venfit.receipt_record r
                                    WHERE r.tenant_id = ? AND r.site_code = i.site_code AND r.order_no = i.order_no
                                      AND r.line_no = i.line_no AND r.item_name IS NOT NULL
                                )
                                """)
                        .params(
                                tenant,
                                new SqlArrayValue(
                                        "text",
                                        incoming.stream()
                                                .map(CompletedReceipt::siteCode)
                                                .toArray()),
                                new SqlArrayValue(
                                        "text",
                                        incoming.stream().map(CompletedReceipt::orderNo).toArray()),
                                new SqlArrayValue(
                                        "text",
                                        incoming.stream().map(CompletedReceipt::lineNo).toArray()),
                                new SqlArrayValue(
                                        "text",
                                        incoming.stream()
                                                .map(CompletedReceipt::itemCode)
                                                .toArray()),
                                tenant)
                        .query(String.class)
                        .list();
        Map<String, String> names = new HashMap<>();
        codes.forEach(code -> names.put(code, findItemName(token, code)));
        return names;
    }

    private String findItemName(String token, String code) {
        var data = erp.items(token, null, null, null, code).data();
        if (!"SINGLE".equals(data.result()) || data.items().size() != 1) {
            return null;
        }
        var item = data.items().getFirst();
        if (!code.equals(item.itemCode())) {
            throw new IllegalStateException("A-01의 품목코드가 일치하지 않습니다.");
        }
        return item.standardName();
    }

    private void save(UUID tenant, CompletedReceipt receipt) {
        // A-01 규격은 미확인으로 두며 속성명 없는 원문의 전달 방식은 #465에서 정함.
        var pending =
                jdbc.sql(
                                """
                                INSERT INTO venfit.receipt_record AS r
                                    (tenant_id, site_code, order_no, line_no, supplier_code, item_code, completed_on,
                                     base_month, business_no, checked_at)
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, now())
                                ON CONFLICT (tenant_id, site_code, order_no, line_no) DO UPDATE
                                SET business_no = COALESCE(EXCLUDED.business_no, r.business_no),
                                    checked_at = now()
                                WHERE r.confirmed_at IS NULL AND r.item_code = EXCLUDED.item_code
                                  AND r.supplier_code = EXCLUDED.supplier_code
                                RETURNING business_no
                                """)
                        .params(
                                tenant,
                                required(receipt.siteCode()),
                                required(receipt.orderNo()),
                                required(receipt.lineNo()),
                                required(receipt.supplierCode()),
                                receipt.itemCode(),
                                receipt.completedOn(),
                                receipt.completedOn().withDayOfMonth(1),
                                businessNo(receipt.businessRegNo()))
                        .query((rs, i) -> new Pending(rs.getString("business_no")))
                        .optional();
        pending.ifPresent(row -> registerVendor(tenant, receipt.supplierCode(), row.businessNo()));
    }

    private void fillItemName(UUID tenant, String code, String name) {
        if (name != null && !name.isBlank()) {
            jdbc.sql(
                            """
                            UPDATE venfit.receipt_record SET item_name = ?, checked_at = now()
                            WHERE tenant_id = ? AND item_code = ? AND confirmed_at IS NULL AND item_name IS NULL
                            """)
                    .params(name, tenant, code)
                    .update();
            return;
        }
        jdbc.sql(
                        """
                        INSERT INTO venfit.tenant_code_map (tenant_id, map_kind, source_key, status)
                        SELECT :tenant, 'ERP_ITEM_CODE', :code, 'CANDIDATE'
                        WHERE EXISTS (
                            SELECT 1 FROM venfit.receipt_record
                            WHERE tenant_id = :tenant AND item_code = :code AND confirmed_at IS NULL AND item_name IS NULL
                        )
                        ON CONFLICT (tenant_id, map_kind, source_scope, source_key) DO NOTHING
                        """)
                .param("tenant", tenant)
                .param("code", code)
                .update();
    }

    private record Pending(String businessNo) {}

    private static String required(String value) {
        if (Objects.requireNonNull(value).isBlank()) {
            throw new IllegalStateException("A-14의 거래 식별값이 비어 있습니다.");
        }
        return value;
    }

    private static String businessNo(String value) {
        if (value == null) {
            return null;
        }
        String digits = value.replace("-", "");
        return digits.matches("[0-9]{10}") ? digits : null;
    }

    private void registerVendor(UUID tenant, String supplierCode, String businessNo) {
        jdbc.sql(
                        """
                        INSERT INTO venfit.tenant_code_map AS m
                            (tenant_id, map_kind, source_key, source_text, vendor_id, status, confirmed_by, confirmed_at)
                        SELECT :tenant, 'ERP_VENDOR_CODE', :code,
                               v.vendor_name, v.vendor_id, CASE WHEN v.vendor_id IS NULL THEN 'CANDIDATE' ELSE 'CONFIRMED' END,
                               CASE WHEN v.vendor_id IS NOT NULL THEN 'SYSTEM' END,
                               CASE WHEN v.vendor_id IS NOT NULL THEN now() END
                        FROM (VALUES (CAST(:business AS text))) AS erp(business_no)
                        LEFT JOIN common_mirror.business_registration b ON b.registration_no = erp.business_no
                        LEFT JOIN common_mirror.vendor v ON v.vendor_id = b.vendor_id
                        ON CONFLICT (tenant_id, map_kind, source_scope, source_key) DO UPDATE
                        SET vendor_id = EXCLUDED.vendor_id, source_text = EXCLUDED.source_text,
                            status = EXCLUDED.status, confirmed_by = EXCLUDED.confirmed_by,
                            confirmed_at = EXCLUDED.confirmed_at, updated_at = now()
                        WHERE m.status IN ('CANDIDATE', 'NOT_FOUND') AND m.deleted_at IS NULL
                          AND EXCLUDED.status = 'CONFIRMED'
                        """)
                .param("tenant", tenant)
                .param("code", supplierCode)
                .param("business", businessNo)
                .update();
    }

    private void confirmReceipts(UUID tenant) {
        // U-133에서 늦게 확정한 대응도 조회 기간과 무관하게 반영한다.
        jdbc.sql(
                        """
                        UPDATE venfit.receipt_record r
                        SET vendor_id = m.vendor_id, confirmed_at = now(), checked_at = now()
                        FROM venfit.tenant_code_map m
                        WHERE r.tenant_id = ? AND r.confirmed_at IS NULL
                          AND r.business_no IS NOT NULL AND r.item_name IS NOT NULL AND r.spec IS NOT NULL
                          AND m.tenant_id = r.tenant_id AND m.map_kind = 'ERP_VENDOR_CODE'
                          AND m.source_key = r.supplier_code AND m.source_scope = ''
                          AND m.status = 'CONFIRMED' AND m.deleted_at IS NULL
                          AND NOT EXISTS (
                              SELECT 1 FROM common_mirror.business_registration b
                              WHERE b.registration_no = r.business_no AND b.vendor_id <> m.vendor_id
                          )
                        """)
                .param(tenant)
                .update();
    }

    @Configuration
    @EnableScheduling
    @ConditionalOnProperty("venfit.receipts.enabled")
    static class ReceiptPolling {

        private final ReceiptReflection reflection;

        ReceiptPolling(ReceiptReflection reflection) {
            this.reflection = reflection;
        }

        @Scheduled(cron = "${venfit.receipts.cron}", zone = "Asia/Seoul")
        void poll() {
            try {
                reflection.run(OffsetDateTime.now());
            } catch (RuntimeException e) {
                Object cause =
                        e instanceof ApiException api ? api.code() : e.getClass().getSimpleName();
                log.warn("ERP 입고 기록 반영을 완료하지 못함. 원인={}", cause);
            }
        }
    }
}
