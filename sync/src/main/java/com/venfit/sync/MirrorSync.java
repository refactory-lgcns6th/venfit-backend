package com.venfit.sync;

import com.venfit.sync.VendorTables.Counts;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PublicKey;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.FileSystemUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 중앙 업체 데이터 반영과 동의·입고 신호 전송(E-11의 ①~③, ⑥). 실행 결과는 task_run에 남긴다. */
@Component
class MirrorSync {

    private static final Logger log = LoggerFactory.getLogger(MirrorSync.class);

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final String APPLIED_KEY = "mirror/applied/aurora";

    private final CentralApi central;

    private final SyncProperties properties;

    private final DataSource dataSource;

    private final JdbcTemplate jdbc;

    private final TransactionTemplate transaction;

    MirrorSync(
            CentralApi central,
            SyncProperties properties,
            DataSource dataSource,
            JdbcTemplate jdbc,
            TransactionTemplate transaction) {
        this.central = central;
        this.properties = properties;
        this.dataSource = dataSource;
        this.jdbc = jdbc;
        this.transaction = transaction;
    }

    /** 저장소에 마지막으로 반영한 묶음과 데이터셋 버전. */
    private record Applied(
            long bundleVersion,
            long vendorVersion,
            long fullVersion,
            String fullHash,
            boolean withFacts) {}

    boolean run() {
        String traceId = UUID.randomUUID().toString().replace("-", "");
        MDC.put("trace_id", traceId);
        // 잠금은 이 연결이 살아 있는 동안만 유효하다. 작업이 죽으면 저절로 풀린다
        try (Connection lock = dataSource.getConnection();
                var statement = lock.createStatement()) {
            try (var row =
                    statement.executeQuery(
                            "SELECT pg_try_advisory_lock(hashtext('venfit.mirror-sync'))")) {
                row.next();
                if (!row.getBoolean(1)) {
                    log.info("다른 동기화가 돌고 있어 이번에는 건너뛴다");
                    return true;
                }
            }
            try {
                return record(traceId);
            } finally {
                statement.execute("SELECT pg_advisory_unlock(hashtext('venfit.mirror-sync'))");
            }
        } catch (SQLException | DataAccessException | TransactionException e) {
            log.error("고객사 DB에 기록할 수 없다: {}", reason(e));
            return false;
        } finally {
            MDC.remove("trace_id");
        }
    }

    private UUID start(UUID tenantId, String traceId) {
        // U-102의 RfqLines.serialize("mirror-sync.start")와 같은 키. 다운로드 전에 트랜잭션을 끝낸다.
        jdbc.queryForObject(
                "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
                Object.class,
                tenantId + "/mirror-sync.start");
        // 잠금을 얻었으므로 RUNNING으로 남은 것은 도중에 죽은 실행이다
        jdbc.update(
                """
                UPDATE venfit.task_run SET status = 'FAILED', ended_at = now(), updated_at = now(),
                       result = COALESCE(result, '{}') || '{"status": "FAILED", "error": "실행이 도중에 끊겼다", "failedSide": "LOCAL"}'
                WHERE tenant_id = ? AND task = 'MIRROR_SYNC' AND status = 'RUNNING'
                """,
                tenantId);
        // 정기 Job의 재시도는 새 대기 요청보다 먼저 자기 행을 찾는다. 수동 요청의 event_id는 요청 키로 유지한다.
        String job =
                properties.pendingOnly() || properties.jobName().isBlank()
                        ? null
                        : properties.jobName();
        record Candidate(UUID id, String kind, String status) {}
        Candidate candidate =
                jdbc.query(
                        """
                        SELECT task_run_id, start_kind, status FROM venfit.task_run
                        WHERE tenant_id = ? AND task = 'MIRROR_SYNC'
                          AND (status = 'PENDING' OR (start_kind = 'SCHEDULE' AND event_id = ?)
                               OR (start_kind = 'USER_ACTION' AND payload ->> 'jobName' = ?))
                        ORDER BY status = 'PENDING', created_at, task_run_id LIMIT 1 FOR UPDATE
                        """,
                        rows ->
                                rows.next()
                                        ? new Candidate(
                                                rows.getObject(1, UUID.class),
                                                rows.getString(2),
                                                rows.getString(3))
                                        : null,
                        tenantId,
                        job,
                        job);
        if (candidate != null && !"SCHEDULE".equals(candidate.kind())) {
            if (!"PENDING".equals(candidate.status()) && !"FAILED".equals(candidate.status())) {
                return null;
            }
            jdbc.update(
                    """
                    UPDATE venfit.task_run SET status = 'RUNNING', trace_id = ?, attempt_count = attempt_count + 1,
                           payload = CASE WHEN ?::text IS NULL THEN payload
                                          ELSE coalesce(payload, '{}') || jsonb_build_object('jobName', ?::text) END,
                           started_at = now(), updated_at = now(), ended_at = NULL, result = NULL
                    WHERE task_run_id = ?
                    """,
                    traceId,
                    job,
                    job,
                    candidate.id());
            return candidate.id();
        }
        if (properties.pendingOnly()) {
            return null;
        }
        // CronJob이 만든 Job 이름은 일정 이름과 실행 예정 시각이다. 같은 Job의 재시도는 같은 행에 횟수만 늘린다
        String eventId =
                properties.jobName().isBlank() ? "manual-" + traceId : properties.jobName();
        List<UUID> started =
                jdbc.queryForList(
                        """
                        INSERT INTO venfit.task_run (tenant_id, start_kind, event_id, task, status, actor, trace_id, attempt_count, started_at)
                        VALUES (?, 'SCHEDULE', ?, 'MIRROR_SYNC', 'RUNNING', 'mirror', ?, 1, now())
                        ON CONFLICT (tenant_id, event_id, task) DO UPDATE SET status = 'RUNNING', result = NULL, ended_at = NULL,
                            trace_id = excluded.trace_id, attempt_count = task_run.attempt_count + 1, started_at = now(), updated_at = now()
                            WHERE task_run.start_kind = 'SCHEDULE' AND task_run.status <> 'DONE'
                        RETURNING task_run_id
                        """,
                        UUID.class,
                        tenantId,
                        eventId,
                        traceId);
        return started.isEmpty() ? null : started.getFirst();
    }

    private boolean record(String traceId) {
        UUID tenantId =
                jdbc.query(
                        "SELECT (value ->> 'tenant_id')::uuid FROM venfit.app_config WHERE config_key = 'tenant'",
                        rows -> rows.next() ? rows.getObject(1, UUID.class) : null);
        if (tenantId == null) {
            log.error("app_config에 tenant 설정이 없다");
            return false;
        }
        UUID taskRunId = transaction.execute(status -> start(tenantId, traceId));
        if (taskRunId == null) {
            log.info("처리할 동기화가 없다");
            return true;
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("signatureValid", false);
        Map<String, Object> signals = upload(tenantId, result);
        Path directory = null;
        try {
            directory = Files.createTempDirectory("venfit-sync");
            sync(tenantId, taskRunId, traceId, directory, result, signals);
            log.info("동기화 완료: {}", JSON.writeValueAsString(result));
            return "DONE".equals(result.get("status"));
        } catch (IOException | RuntimeException e) {
            result.remove("applied");
            result.remove("tables");
            result.put("status", "FAILED");
            result.put(
                    "stages",
                    List.of(stage("FAILED", applied().bundleVersion(), reason(e)), signals));
            result.put("failedSide", side(e));
            result.put("error", reason(e));
            finish(taskRunId, traceId, "FAILED", result);
            log.error("동기화 실패. 이전 데이터를 그대로 둔다: {}", JSON.writeValueAsString(result));
            return false;
        } finally {
            try {
                FileSystemUtils.deleteRecursively(directory);
            } catch (IOException e) {
                log.warn("임시 폴더를 지우지 못했다: {}", e.getClass().getSimpleName());
            }
        }
    }

    private Map<String, Object> upload(UUID tenantId, Map<String, Object> result) {
        var upload = new SignalUpload(central, jdbc, tenantId);
        Map<String, Object> stage = new LinkedHashMap<>();
        stage.put("stage", "SIGNAL_UPLOAD");
        try {
            upload.run(transaction);
            stage.put("status", "DONE");
        } catch (RuntimeException e) {
            String error =
                    e instanceof SyncException
                            ? e.getMessage()
                            : "신호 전송 실패: " + e.getClass().getSimpleName();
            stage.put("status", "FAILED");
            stage.put("error", error);
            result.put("error", error);
            result.put(
                    "failedSide",
                    e instanceof SyncException known ? known.side : SyncException.Side.LOCAL);
        }
        result.put("sentCount", upload.sent());
        stage.put("finishedAt", Instant.now().toString());
        return stage;
    }

    private void sync(
            UUID tenantId,
            UUID taskRunId,
            String traceId,
            Path directory,
            Map<String, Object> result,
            Map<String, Object> signals)
            throws IOException {
        PublicKey key = Manifest.publicKey(Files.readString(properties.publicKeyFile()));
        byte[] payload =
                Manifest.verify(
                        central.manifest(),
                        properties.manifestAlg(),
                        properties.manifestKeyId(),
                        key);
        result.put("signatureValid", true);
        Manifest manifest = Manifest.parse(payload);
        result.put("distributionVersion", manifest.bundleVersion());

        Applied applied = applied();
        Manifest.Dataset vendor = manifest.datasets().get("vendor");
        if (vendor == null) {
            throw SyncException.central("배포 목록에 업체 데이터(vendor)가 없다");
        }
        if (manifest.bundleVersion() < applied.bundleVersion()
                || vendor.latest() < applied.vendorVersion()) {
            throw SyncException.central(
                    "이미 적용한 버전보다 옛 묶음이라 거부한다(적용 " + applied.bundleVersion() + ")");
        }
        // 전환 전의 기록은 기준 전체본이 없으므로 서명된 전체본부터 한 번 다시 확인한다.
        if (applied.fullVersion() != 0
                && vendor.full().version() <= applied.vendorVersion()
                && (vendor.full().version() != applied.fullVersion()
                        || !applied.fullHash().equals(vendor.full().sha256()))) {
            throw SyncException.central("변경분의 기준 전체본이 적용 기록과 다르다");
        }
        List<Manifest.Entry> entries =
                vendor.after(applied.fullVersion() == 0 ? 0 : applied.vendorVersion());
        boolean full = !entries.isEmpty() && entries.getFirst().equals(vendor.full());
        if (!entries.isEmpty()) {
            result.put("type", full ? "FULL" : "DELTA");
        }
        List<Path> files = new ArrayList<>();
        for (Manifest.Entry entry : entries) {
            Path file = directory.resolve(files.size() + ".tar");
            central.download(entry, file);
            files.add(file);
        }

        // 표, 적용 버전, 실행 결과를 함께 커밋한다. 하나라도 실패하면 모두 이전 상태로 남는다
        transaction.executeWithoutResult(status -> {
            // run()의 잠금은 그 연결만 끊겨도 풀린다. 그 사이 다른 실행이 반영한 새 버전을 옛 버전으로 덮지 않게 여기서 다시 확인한다
            jdbc.execute("SELECT pg_advisory_xact_lock(hashtext('venfit.mirror-sync.apply'))");
            if (!applied().equals(applied)) {
                throw new SyncException(SyncException.Side.LOCAL, "그 사이 다른 동기화가 먼저 반영해 그만둔다");
            }
            Map<String, Counts> tables =
                    files.isEmpty()
                            ? Map.of()
                            : jdbc.execute(
                                    (ConnectionCallback<Map<String, Counts>>)
                                            connection -> {
                                                try {
                                                    return new VendorTables(connection, directory)
                                                            .apply(
                                                                    files,
                                                                    full,
                                                                    properties.maxDeletePercent(),
                                                                    applied.withFacts());
                                                } catch (IOException e) {
                                                    throw new IllegalStateException(
                                                            "묶음 파일을 읽을 수 없다: "
                                                                    + e.getClass().getSimpleName());
                                                }
                                            });
            if (manifest.bundleVersion() > applied.bundleVersion() || !files.isEmpty()) {
                boolean withFacts =
                        files.isEmpty()
                                ? applied.withFacts()
                                : tables.containsKey(VendorTables.FACTS);
                saveApplied(tenantId, manifest, vendor, withFacts);
            }
            String outcome = result.containsKey("error") ? "FAILED" : "DONE";
            result.put("status", outcome);
            result.put("stages", List.of(stage("DONE", manifest.bundleVersion(), null), signals));
            result.put(
                    "applied", tables.values().stream().reduce(new Counts(0, 0, 0), Counts::plus));
            result.put("tables", tables);
            if (!finish(taskRunId, traceId, outcome, result)) {
                throw new SyncException(SyncException.Side.LOCAL, "다른 실행이 이 작업을 정리하거나 이어받아 그만둔다");
            }
        });
    }

    private Applied applied() {
        String value =
                jdbc.query(
                        "SELECT value FROM venfit.app_config WHERE config_key = ?",
                        rows -> rows.next() ? rows.getString(1) : null,
                        APPLIED_KEY);
        if (value == null) {
            return new Applied(0, 0, 0, "", false);
        }
        JsonNode json = JSON.readTree(value);
        return new Applied(
                json.path("bundle_version").asLong(0),
                json.path("datasets").path("vendor").asLong(0),
                json.path("vendor_full_version").asLong(0),
                json.path("vendor_full_sha256").asString(""),
                json.path("vendor_has_metadata").asBoolean(false));
    }

    private void saveApplied(
            UUID tenantId, Manifest manifest, Manifest.Dataset vendor, boolean withFacts) {
        String value =
                JSON.writeValueAsString(
                        Map.of(
                                "bundle_version",
                                manifest.bundleVersion(),
                                "data_as_of",
                                manifest.createdAt().toString(),
                                "applied_at",
                                Instant.now().toString(),
                                "datasets",
                                Map.of("vendor", vendor.latest()),
                                "vendor_full_version",
                                vendor.full().version(),
                                "vendor_full_sha256",
                                vendor.full().sha256(),
                                "vendor_has_metadata",
                                withFacts));
        jdbc.update(
                """
                INSERT INTO venfit.app_config (config_key, tenant_id, value, updated_by) VALUES (?, ?, ?::jsonb, 'mirror')
                ON CONFLICT (config_key) DO UPDATE SET value = excluded.value, version = app_config.version + 1, updated_by = 'mirror', updated_at = now()
                """,
                APPLIED_KEY,
                tenantId,
                value);
    }

    /** 같은 Job의 재시도는 같은 행을 이어받으며 trace_id를 바꾼다. 이어받은 뒤에는 앞 실행이 기록을 덮지 않고 false를 돌려준다. */
    private boolean finish(
            UUID taskRunId, String traceId, String status, Map<String, Object> result) {
        // now()는 트랜잭션을 시작한 시각이라 표를 바꾸는 데 걸린 시간이 빠진다
        // 잠금 연결이 끊겨 FAILED로 정리된 실행은 실패 사유만 보완한다. 신호 실패로 전체가 FAILED여도 표 반영은 막는다.
        return jdbc.update(
                        """
                        UPDATE venfit.task_run SET status = ?, result = ?::jsonb, ended_at = clock_timestamp(), updated_at = clock_timestamp()
                        WHERE task_run_id = ? AND trace_id = ? AND (status = 'RUNNING' OR (status = 'FAILED' AND ?))
                        """,
                        status,
                        JSON.writeValueAsString(result),
                        taskRunId,
                        traceId,
                        !result.containsKey("applied"))
                == 1;
    }

    /** appliedVersion은 실제로 반영을 마친 마지막 묶음이다. 한 번도 성공하지 못했으면 뺀다(E-12). */
    private static Map<String, Object> stage(String status, long appliedVersion, String error) {
        Map<String, Object> stage = new LinkedHashMap<>();
        stage.put("stage", "AURORA_UPSERT");
        stage.put("status", status);
        stage.put("finishedAt", Instant.now().toString());
        if (appliedVersion > 0) {
            stage.put("appliedVersion", appliedVersion);
        }
        if (error != null) {
            stage.put("error", error);
        }
        return stage;
    }

    /** DB 오류 메시지에는 행의 값이 들어 있을 수 있어 종류와 SQLSTATE만 남긴다. */
    private static String reason(Exception e) {
        if (e instanceof SyncException || e instanceof IllegalStateException) {
            return e.getMessage();
        }
        Throwable cause = cause(e);
        return cause.getClass().getSimpleName()
                + (cause instanceof SQLException sql ? " " + sql.getSQLState() : "");
    }

    /** 값이나 제약 위반(SQLSTATE 22, 23)은 묶음 내용이 틀린 것이라 중앙 쪽이다. */
    private static SyncException.Side side(Exception e) {
        if (e instanceof SyncException known) {
            return known.side;
        }
        boolean badData =
                cause(e) instanceof SQLException sql
                        && sql.getSQLState() != null
                        && sql.getSQLState().matches("2[23].*");
        return badData ? SyncException.Side.CENTRAL : SyncException.Side.LOCAL;
    }

    private static Throwable cause(Throwable e) {
        while (e.getCause() != null && !(e instanceof SQLException)) {
            e = e.getCause();
        }
        return e;
    }
}
