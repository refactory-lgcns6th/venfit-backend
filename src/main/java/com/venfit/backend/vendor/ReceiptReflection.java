package com.venfit.backend.vendor;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.erpclient.ErpClient;
import com.venfit.backend.erpclient.ErpClient.CompletedReceipt;
import com.venfit.backend.erpclient.ErpClient.Item;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.HashSet;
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
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** E-13. 모든 페이지를 처리한 트랜잭션에서만 마지막 성공일을 남긴다. */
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
        tx.executeWithoutResult(status -> {
            if (!jdbc.sql("SELECT pg_try_advisory_xact_lock(hashtextextended(?, 0))")
                    .param("schedule.receipt-reflect.daily/" + tenant)
                    .query(Boolean.class)
                    .single()) {
                return;
            }
            LocalDate lastDone =
                    jdbc.sql(
                                    """
                                    SELECT max((started_at AT TIME ZONE 'Asia/Seoul')::date)
                                    FROM venfit.task_run
                                    WHERE tenant_id = ? AND task = 'TXN_ITEM_REFLECT' AND status = 'DONE'
                                    """)
                            .param(tenant)
                            .query(LocalDate.class)
                            .optional()
                            .orElse(null);
            if (lastDone != null && !lastDone.isBefore(today)) {
                return;
            }
            LocalDate since = (lastDone == null ? today : lastDone).minusDays(overlapDays);
            int skipped = importReceipts(tenant, since, access.erpReadToken());
            confirmReceipts(tenant);
            jdbc.sql(
                            """
                            INSERT INTO venfit.task_run
                                (tenant_id, start_kind, event_id, task, status, actor, started_at, ended_at)
                            VALUES (?, 'SCHEDULE', ?, 'TXN_ITEM_REFLECT', 'DONE', 'SYSTEM', ?, now())
                            """)
                    .params(tenant, "schedule.receipt-reflect.daily/" + today, startedAt)
                    .update();
            if (skipped > 0) {
                log.warn("ERP 품목코드가 없어 입고 기록을 보류함. count={}", skipped);
            }
        });
    }

    private int importReceipts(UUID tenant, LocalDate since, String token) {
        Map<String, Optional<Item>> items = new HashMap<>();
        Set<String> seenCursors = new HashSet<>();
        int skipped = 0;
        String cursor = null;
        do {
            var page = erp.completedReceipts(token, since, cursor).data();
            for (CompletedReceipt receipt : page.receipts()) {
                if (receipt.itemCode() == null || receipt.itemCode().isBlank()) {
                    skipped++;
                    continue;
                }
                Item item =
                        items.computeIfAbsent(receipt.itemCode(), code -> findItem(token, code))
                                .orElse(null);
                save(tenant, receipt, item);
            }
            cursor = page.nextCursor();
            if (cursor != null && (cursor.isBlank() || !seenCursors.add(cursor))) {
                throw new IllegalStateException("A-14의 다음 페이지를 확인할 수 없습니다.");
            }
        } while (cursor != null);
        return skipped;
    }

    private Optional<Item> findItem(String token, String code) {
        var data = erp.items(token, null, null, null, code).data();
        if (!"SINGLE".equals(data.result()) || data.items().size() != 1) {
            return Optional.empty();
        }
        Item item = data.items().getFirst();
        if (!code.equals(item.itemCode())) {
            throw new IllegalStateException("A-01의 품목코드가 일치하지 않습니다.");
        }
        return Optional.of(item);
    }

    private void save(UUID tenant, CompletedReceipt receipt, Item item) {
        String name =
                item == null || item.standardName() == null || item.standardName().isBlank()
                        ? null
                        : item.standardName();
        var pending =
                jdbc.sql(
                                """
                                INSERT INTO venfit.receipt_record AS r
                                    (tenant_id, site_code, order_no, line_no, supplier_code, item_code, completed_on,
                                     base_month, business_no, item_name, spec, checked_at)
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, now())
                                ON CONFLICT (tenant_id, site_code, order_no, line_no) DO UPDATE
                                SET business_no = COALESCE(r.business_no, EXCLUDED.business_no),
                                    item_name = COALESCE(r.item_name, EXCLUDED.item_name),
                                    spec = COALESCE(r.spec, EXCLUDED.spec), checked_at = now()
                                WHERE r.confirmed_at IS NULL AND r.item_code = EXCLUDED.item_code
                                  AND r.supplier_code = EXCLUDED.supplier_code
                                RETURNING business_no, item_name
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
                                businessNo(receipt.businessRegNo()),
                                name,
                                receiptSpec(item))
                        .query((rs, i) ->
                                new Pending(rs.getString("business_no"), rs.getString("item_name")))
                        .optional();
        pending.ifPresent(row -> {
            registerVendor(tenant, receipt, row.businessNo());
            if (row.itemName() == null) {
                jdbc.sql(
                                """
                                INSERT INTO venfit.tenant_code_map (tenant_id, map_kind, source_key, status)
                                VALUES (?, 'ERP_ITEM_CODE', ?, 'CANDIDATE')
                                ON CONFLICT (tenant_id, map_kind, source_scope, source_key) DO NOTHING
                                """)
                        .params(tenant, receipt.itemCode())
                        .update();
            }
        });
    }

    private record Pending(String businessNo, String itemName) {}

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

    // shortcut: 규격 미확인으로 보류함, A-01에서 C-04로 옮길 규칙이 확인되면 적용함(#459)
    private static String receiptSpec(Item item) {
        return null;
    }

    private void registerVendor(UUID tenant, CompletedReceipt receipt, String businessNo) {
        jdbc.sql(
                        """
                        INSERT INTO venfit.tenant_code_map AS m
                            (tenant_id, map_kind, source_scope, source_key, source_text, vendor_id, status, confirmed_by, confirmed_at)
                        SELECT :tenant, 'ERP_VENDOR_CODE', :site, :code,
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
                .param("site", receipt.siteCode())
                .param("code", receipt.supplierCode())
                .param("business", businessNo)
                .update();
    }

    private void confirmReceipts(UUID tenant) {
        // U-133에서 늦게 확정한 대응도 조회 기간과 무관하게 반영한다.
        jdbc.sql(
                        """
                        UPDATE venfit.receipt_record r
                        SET vendor_id = b.vendor_id, confirmed_at = now(), checked_at = now()
                        FROM common_mirror.business_registration b
                        WHERE r.tenant_id = ? AND r.confirmed_at IS NULL
                          AND r.item_name IS NOT NULL AND r.spec IS NOT NULL
                          AND b.registration_no = r.business_no
                          AND b.vendor_id = (
                              SELECT CASE WHEN m.status = 'CONFIRMED' THEN m.vendor_id END
                              FROM venfit.tenant_code_map m
                              WHERE m.tenant_id = r.tenant_id AND m.map_kind = 'ERP_VENDOR_CODE'
                                AND m.source_key = r.supplier_code AND m.source_scope IN ('', r.site_code)
                                AND m.deleted_at IS NULL
                              ORDER BY (m.source_scope = r.site_code) DESC LIMIT 1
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
