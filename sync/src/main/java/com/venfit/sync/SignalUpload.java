package com.venfit.sync;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** E-11 ⑥. 한 실행 안에서만 조회 위치를 유지하고 재시도 때는 미전송 건을 다시 찾는다. */
final class SignalUpload {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int LIMIT = 256 * 1024;
    private static final Set<String> SPEC_KEYS = Set.of("axis", "value", "unit");
    private static final Pattern EDGE_SPACE = Pattern.compile("(?U)^\\s+|(?<!\\s)\\s+$");

    private final CentralApi central;
    private final JdbcTemplate jdbc;
    private final UUID tenant;
    private UUID after;
    private boolean invalid;
    private int sent;

    SignalUpload(CentralApi central, JdbcTemplate jdbc, UUID tenant) {
        this.central = central;
        this.jdbc = jdbc;
        this.tenant = tenant;
    }

    int sent() {
        return sent;
    }

    private record Consent(int version, String status, int notified, String notifiedStatus) {}

    void run(TransactionTemplate transaction) {
        // 각 통지와 신호 묶음은 다음 요청 전에 커밋한다.
        while (true) {
            Consent consent =
                    jdbc.query(
                            """
                            SELECT version, value->>'status', coalesce((value->>'notified_version')::int, 0),
                                   value->>'notified_status'
                            FROM venfit.app_config WHERE tenant_id = ? AND config_key = 'signal/consent'
                            """,
                            rows ->
                                    rows.next()
                                            ? new Consent(
                                                    rows.getInt(1),
                                                    rows.getString(2),
                                                    rows.getInt(3),
                                                    rows.getString(4))
                                            : null,
                            tenant);
            if (consent == null) {
                break;
            }
            if (consent.version() < 1 || consent.notified() < 0 || consent.status() == null) {
                throw new SyncException(SyncException.Side.LOCAL, "동의 설정이 잘못됐다");
            }
            if (consent.notified() < consent.version()) {
                notifyChange(consent);
                continue;
            }
            if (consent.notified() != consent.version()
                    || !consent.status().equals(consent.notifiedStatus())) {
                throw new SyncException(SyncException.Side.LOCAL, "동의 버전과 통지 결과가 다르다");
            }
            if (!"APPROVED".equals(consent.status())) {
                break;
            }
            int count = transaction.execute(status -> batch(consent.version()));
            if (count < 0) {
                break;
            }
            sent += count;
        }
        if (invalid) {
            throw new SyncException(SyncException.Side.LOCAL, "형식 또는 크기 제한으로 보내지 못한 입고 신호가 있다");
        }
    }

    private record Change(String status, UUID requestId, String decidedAt) {}

    private record Notice(UUID request_id, String action, String requested_at) {}

    private void notifyChange(Consent consent) {
        int next = consent.notified() + 1;
        List<Change> changes =
                jdbc.query(
                        """
                        SELECT detail->>'status', (detail->>'request_id')::uuid, detail->>'decidedAt'
                        FROM venfit.work_record
                        WHERE tenant_id = ? AND kind = 'CONFIG_CHANGED' AND target_type = 'APP_CONFIG'
                          AND detail->>'config_key' = 'signal/consent' AND detail->>'version' = ?
                        """,
                        (row, i) ->
                                new Change(
                                        row.getString(1),
                                        row.getObject(2, UUID.class),
                                        row.getString(3)),
                        tenant,
                        Integer.toString(next));
        if (changes.size() != 1) {
            throw new SyncException(SyncException.Side.LOCAL, "동의 변경 기록이 없거나 중복됐다");
        }
        Change change = changes.getFirst();
        boolean grant = "APPROVED".equals(change.status());
        if ((!grant && !"WITHDRAWN".equals(change.status()))
                || change.requestId() == null
                || (next == consent.version() && !change.status().equals(consent.status()))) {
            throw new SyncException(SyncException.Side.LOCAL, "동의 변경 기록이 잘못됐다");
        }
        Instant.parse(change.decidedAt());
        Notice notice =
                new Notice(change.requestId(), grant ? "GRANT" : "REVOKE", change.decidedAt());
        JsonNode response = central.post("/signals/consent", JSON.writeValueAsBytes(notice));
        if (!(grant ? "GRANTED" : "REVOKED").equals(response.path("status").stringValue())) {
            throw SyncException.central("동의 통지 결과가 요청과 다르다");
        }
        // 통지 중 U-104가 바꾼 최신 결정과 버전은 유지한다.
        if (jdbc.update(
                        """
                        UPDATE venfit.app_config
                        SET value = value || jsonb_build_object('notified_version', ?::int, 'notified_status', ?::text),
                            updated_at = clock_timestamp()
                        WHERE tenant_id = ? AND config_key = 'signal/consent' AND version >= ?
                          AND coalesce((value->>'notified_version')::int, 0) = ?
                        """,
                        next,
                        change.status(),
                        tenant,
                        next,
                        consent.notified())
                != 1) {
            throw new SyncException(SyncException.Side.LOCAL, "통지 중 동의 기록이 바뀌었다");
        }
    }

    private record Receipt(UUID id, String signal) {}

    private int batch(int version) {
        List<Receipt> rows =
                jdbc.query(
                        """
                        SELECT receipt_record_id, jsonb_build_object(
                            'business_no', business_no, 'item_name', item_name, 'spec', spec,
                            'evidence', evidence, 'base_month', to_char(base_month, 'YYYY-MM'))
                        FROM venfit.receipt_record
                        WHERE tenant_id = ? AND confirmed_at IS NOT NULL AND sent_at IS NULL
                          AND (?::uuid IS NULL OR receipt_record_id > ?)
                        ORDER BY receipt_record_id LIMIT 500 FOR UPDATE
                        """,
                        (row, i) -> new Receipt(row.getObject(1, UUID.class), row.getString(2)),
                        tenant,
                        after,
                        after);
        if (rows.isEmpty()) {
            return -1;
        }
        var ids = new ArrayList<UUID>();
        var body = new StringJoiner(",", "{\"signals\":[", "]}");
        int envelope = body.length();
        int size = envelope;
        for (Receipt row : rows) {
            int bytes = row.signal().getBytes(StandardCharsets.UTF_8).length;
            if (bytes + envelope > LIMIT || !valid(JSON.readTree(row.signal()))) {
                invalid = true;
                after = row.id();
                continue;
            }
            int extra = bytes + (ids.isEmpty() ? 0 : 1);
            if (size + extra > LIMIT) {
                break;
            }
            size += extra;
            ids.add(row.id());
            body.add(row.signal());
            after = row.id();
        }
        if (ids.isEmpty()) {
            return 0;
        }
        // 전송 직전에 다시 확인하고 이 묶음의 수신 확인까지 U-104와 직렬화한다.
        boolean approved =
                jdbc.query(
                        """
                        SELECT 1 FROM venfit.app_config
                        WHERE tenant_id = ? AND config_key = 'signal/consent' AND version = ?
                          AND value->>'status' = 'APPROVED' AND value->>'notified_status' = 'APPROVED'
                          AND (value->>'notified_version')::int = version FOR UPDATE
                        """,
                        rowsResult -> {
                            return rowsResult.next();
                        },
                        tenant,
                        version);
        if (!approved) {
            after = null;
            return 0;
        }
        JsonNode received =
                central.post("/signals", body.toString().getBytes(StandardCharsets.UTF_8))
                        .path("received");
        if (!received.isIntegralNumber()
                || !received.canConvertToInt()
                || received.intValue() != ids.size()) {
            throw SyncException.central("입고 신호 수신 건수가 다르다");
        }
        if (jdbc.update(
                                """
                                UPDATE venfit.receipt_record SET sent_at = statement_timestamp()
                                WHERE tenant_id = ? AND receipt_record_id = ANY (?) AND sent_at IS NULL
                                """,
                                tenant,
                                ids.toArray(UUID[]::new))
                        != ids.size()
                || jdbc.update(
                                """
                                INSERT INTO venfit.app_config AS c (config_key, tenant_id, value, updated_by)
                                VALUES ('signal/last_sent', ?, jsonb_build_object('receipt_record_id', ?::uuid), 'mirror')
                                ON CONFLICT (config_key) DO UPDATE SET value = excluded.value, version = c.version + 1,
                                    updated_by = 'mirror', updated_at = clock_timestamp() WHERE c.tenant_id = excluded.tenant_id
                                """,
                                tenant,
                                ids.getLast())
                        != 1) {
            throw new SyncException(SyncException.Side.LOCAL, "입고 신호 전송 이력을 저장할 수 없다");
        }
        return ids.size();
    }

    private static boolean valid(JsonNode signal) {
        JsonNode spec = signal.path("spec");
        String month = signal.path("base_month").asString("");
        if (!signal.path("business_no").asString("").matches("[0-9]{10}")
                || !text(signal.path("item_name"))
                || !"goods_received".equals(signal.path("evidence").stringValue())
                || !month.matches("(?!0000)[0-9]{4}-(0[1-9]|1[0-2])")
                || month.compareTo(YearMonth.now(ZoneId.of("Asia/Seoul")).toString()) > 0
                || !spec.isArray()
                || spec.size() > 10) {
            return false;
        }
        var axes = new HashSet<String>();
        for (JsonNode entry : spec) {
            JsonNode axis = entry.path("axis");
            JsonNode value = entry.path("value");
            JsonNode unit = entry.path("unit");
            if (!entry.isObject()
                    || !SPEC_KEYS.containsAll(entry.propertyNames())
                    || !text(axis)
                    || !axes.add(EDGE_SPACE.matcher(axis.stringValue()).replaceAll(""))
                    || !(value.isNumber() || value.isBoolean() || text(value))
                    || !(unit.isMissingNode() || unit.isNull() || text(unit))) {
                return false;
            }
        }
        return true;
    }

    private static boolean text(JsonNode node) {
        return node.isString()
                && !node.stringValue().isEmpty()
                && !EDGE_SPACE.matcher(node.stringValue()).matches();
    }
}
