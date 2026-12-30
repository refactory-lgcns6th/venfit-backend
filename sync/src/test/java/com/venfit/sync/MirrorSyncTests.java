package com.venfit.sync;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** 중앙(가짜 HTTP 서버)에서 고객사 DB까지 한 흐름. */
@Testcontainers
class MirrorSyncTests {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16.16-alpine");

    private static final String LAST =
            "SELECT %s FROM venfit.task_run ORDER BY started_at DESC NULLS LAST LIMIT 1";

    private final Map<String, byte[]> s3 = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicInteger requests =
            new java.util.concurrent.atomic.AtomicInteger();

    private final DriverManagerDataSource dataSource =
            new DriverManagerDataSource(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());

    private final JdbcTemplate jdbc = new JdbcTemplate(dataSource);

    private volatile Callable<Void> whenDownloading;

    private HttpServer server;

    private KeyPair keys;

    @TempDir Path directory;

    @BeforeEach
    void start() throws Exception {
        try (var db = dataSource.getConnection()) {
            VendorTablesTests.createMirror(db);
        }
        jdbc.execute(
                """
                DROP SCHEMA IF EXISTS venfit CASCADE; CREATE SCHEMA venfit;
                CREATE TABLE venfit.app_config (config_key text PRIMARY KEY, tenant_id uuid NOT NULL, value jsonb NOT NULL,
                    version integer NOT NULL DEFAULT 1, updated_by text, updated_at timestamptz NOT NULL DEFAULT now());
                CREATE TABLE venfit.task_run (task_run_id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL, start_kind text NOT NULL,
                    event_id text NOT NULL, task text NOT NULL, status text NOT NULL, actor text, trace_id text, payload jsonb, result jsonb,
                    attempt_count integer NOT NULL DEFAULT 0, started_at timestamptz, ended_at timestamptz,
                    created_at timestamptz NOT NULL DEFAULT now(), updated_at timestamptz NOT NULL DEFAULT now(),
                    UNIQUE (tenant_id, event_id, task));
                INSERT INTO venfit.app_config (config_key, tenant_id, value) SELECT 'tenant', id, jsonb_build_object('tenant_id', id) FROM gen_random_uuid() id;
                """);
        keys = KeyPairGenerator.getInstance("EC").generateKeyPair();
        Files.writeString(
                directory.resolve("key.pem"),
                "-----BEGIN PUBLIC KEY-----\n"
                        + Base64.getEncoder().encodeToString(keys.getPublic().getEncoded())
                        + "\n-----END PUBLIC KEY-----\n");
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        server.setExecutor(Executors.newCachedThreadPool()); // 파일을 주는 도중에 다른 실행의 요청도 받는다
        server.createContext(
                "/",
                exchange -> {
                    requests.incrementAndGet();
                    var hook = whenDownloading;
                    if (hook != null && exchange.getRequestURI().getPath().equals("/files")) {
                        whenDownloading = null;
                        try {
                            hook.call();
                        } catch (Exception e) {
                            throw new IllegalStateException(e);
                        }
                    }
                    byte[] body =
                            switch (exchange.getRequestURI().getPath()) {
                                case "/manifest" ->
                                        ("{\"manifest_url\": \"" + url + "/s3/manifest.json\"}")
                                                .getBytes();
                                case "/files" ->
                                        ("{\"file_url\": \""
                                                        + url
                                                        + "/s3/"
                                                        + exchange.getRequestURI()
                                                                .getQuery()
                                                                .substring(4)
                                                        + "\"}")
                                                .getBytes();
                                default -> s3.get(exchange.getRequestURI().getPath().substring(4));
                            };
                    exchange.sendResponseHeaders(200, body.length);
                    try (var out = exchange.getResponseBody()) {
                        out.write(body);
                    }
                });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void appliesOnceAndKeepsDataWhenTheNextBundleIsBad() throws Exception {
        jdbc.update(
                "INSERT INTO venfit.task_run (tenant_id, start_kind, event_id, task, status) SELECT tenant_id, 'SCHEDULE', 'mirror-0', 'MIRROR_SYNC', 'RUNNING' FROM venfit.app_config");
        publish(1, Map.of(), null);
        assertThat(run("mirror-1")).isTrue();
        assertThat(
                        jdbc.queryForObject(
                                "SELECT status FROM venfit.task_run WHERE event_id = 'mirror-0'",
                                String.class))
                .isEqualTo("FAILED");
        assertThat(last("result ->> 'type'")).isEqualTo("FULL");
        assertThat(last("result -> 'applied' ->> 'insert'"))
                .isEqualTo(String.valueOf(17 * 200 + 1));

        // 같은 Job의 재시도는 끝난 기록을 건드리지 않고, 다음 일정은 바꿀 것이 없다
        assertThat(run("mirror-1")).isTrue();
        assertThat(last("event_id || attempt_count")).isEqualTo("mirror-11");
        assertThat(run("mirror-2")).isTrue();
        assertThat(last("result -> 'applied' ->> 'insert'")).isEqualTo("0");

        var changed = Map.of("vendor", VendorTablesTests.ROWS + " UNION ALL SELECT 201, 'new', 1");
        publish(2, changed, "0".repeat(64));
        assertFailed("mirror-3", "sha256");
        publish(
                2,
                Map.of("vendor", VendorTablesTests.ROWS + " UNION ALL SELECT 201, 'new', 999"),
                null); // 없는 부모
        assertFailed("mirror-4", "23503");

        publish(2, changed, null);
        assertThat(run("mirror-5")).isTrue();
        assertThat(applied()).isEqualTo("2 201");
        publish(1, Map.of(), null);
        assertThat(run("mirror-6")).isFalse();
        assertThat(last("result ->> 'error'")).contains("옛 묶음");
        assertThat(applied()).isEqualTo("2 201");
    }

    @Test
    void movesFromLegacyToExtendedAndRejectsDowngradeEvenWithEmptyFacts() throws Exception {
        publish(1, Map.of(), null);
        assertThat(run("before")).isTrue();
        assertThat(
                        jdbc.queryForObject(
                                "SELECT count(name_evidence_id) FROM common_mirror.listing_item",
                                Long.class))
                .isZero();
        var rows = VendorTablesTests.extended();
        rows.put("metadata_fact", VendorTablesTests.ROWS + " WHERE false");
        publish(2, rows, null);
        assertThat(run("switch")).isTrue();
        assertThat(last("result -> 'tables' -> 'metadata_fact' ->> 'insert'")).isEqualTo("0");
        publish(3, Map.of(), null);
        assertThat(run("downgrade")).isFalse();
        assertThat(last("result ->> 'error'")).contains("19표");
        assertThat(applied()).isEqualTo("2 200");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT count(valid_from) FROM common_mirror.certification",
                                Long.class))
                .isEqualTo(200);
        publish(4, VendorTablesTests.extended(), null);
        assertThat(run("recovery")).isTrue();
        assertThat(applied()).isEqualTo("4 200");
    }

    @Test
    void rejectsBadMetadataAndDeferredEvidenceWithoutAdvancingVersion() throws Exception {
        var rows = VendorTablesTests.extended();
        publish(1, rows, null);
        assertThat(run("initial")).isTrue();
        rows.put("metadata_fact", VendorTablesTests.ROWS + " UNION ALL SELECT 201, 'bad', 999");
        publish(2, rows, null);
        assertFailed("orphan", "23503");
        rows = VendorTablesTests.extended();
        rows.put(
                "listing_item",
                rows.get("listing_item")
                        .replace("id AS name_evidence_id", "999::BIGINT AS name_evidence_id"));
        publish(3, rows, null);
        assertFailed("deferred", "23503");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT count(*) FROM common_mirror.metadata_fact", Long.class))
                .isEqualTo(200);
    }

    @Test
    void acceptsOnlyDeltasForTheAppliedFullAndFormat() throws Exception {
        publish(1, VendorTablesTests.extended(), null);
        assertThat(run("initial")).isTrue();
        String hash = digest(s3.get("vendor/full-v1.tar"));
        var update =
                Map.of(
                        "metadata_fact.upsert.parquet",
                        "SELECT 201::BIGINT AS id, 'more' AS code, 1::BIGINT AS parent");
        publishDelta("0".repeat(64), update);
        assertThat(run("wrong-base")).isFalse();
        assertThat(last("result ->> 'error'")).contains("기준 전체본");
        publishDelta(hash, Map.of("certification.upsert.parquet", VendorTablesTests.ROWS));
        assertThat(run("wrong-shape")).isFalse();
        assertThat(applied()).isEqualTo("1 200");
        publishDelta(hash, update);
        assertThat(run("success")).isTrue();
        assertThat(last("result ->> 'type'")).isEqualTo("DELTA");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT count(*) FROM common_mirror.metadata_fact", Long.class))
                .isEqualTo(201);
        assertThat(applied()).isEqualTo("2 200");
        assertThat(run("no-op")).isTrue();
        assertThat(last("result ->> 'type'")).isNull();
    }

    @Test
    void rebuildsOlderRecordsOnceBeforeAcceptingLegacyDeltas() throws Exception {
        publish(1, Map.of(), null);
        assertThat(run("initial")).isTrue();
        jdbc.update(
                "UPDATE venfit.app_config SET value = value - 'vendor_full_version' - 'vendor_full_sha256' - 'vendor_has_metadata' WHERE config_key = 'mirror/applied/aurora'");
        assertThat(run("recheck")).isTrue();
        assertThat(last("result ->> 'type'")).isEqualTo("FULL");
        publishDelta(
                digest(s3.get("vendor/full-v1.tar")),
                Map.of("listing_item.upsert.parquet", VendorTablesTests.ROWS));
        assertThat(run("legacy-delta")).isTrue();
        assertThat(last("result ->> 'type'")).isEqualTo("DELTA");
        assertThat(applied()).isEqualTo("2 200");
    }

    @Test
    void recordsVendorVersionEvenWhenBundleVersionStays() throws Exception {
        publish(1, Map.of(), null);
        assertThat(run("mirror-1")).isTrue();
        publish(1, 2, Map.of(), null);
        assertThat(run("mirror-2")).isTrue();
        assertThat(last("result ->> 'type'")).isEqualTo("FULL");
        assertThat(run("mirror-3")).isTrue();
        assertThat(last("result ->> 'type'")).isNull(); // 받은 파일이 없다
    }

    @Test
    void skipsWhileAnotherRunHoldsTheLock() throws Exception {
        try (var other = dataSource.getConnection();
                var statement = other.createStatement()) {
            statement.execute("SELECT pg_advisory_lock(hashtext('venfit.mirror-sync'))");
            assertThat(run("mirror-1")).isTrue();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM venfit.task_run", Long.class))
                .isZero();
    }

    @Test
    void refusesABundleWithoutVendorData() throws Exception {
        publishPayload(
                "{\"bundle_version\": 1, \"created_at\": \"2026-12-26T00:00:00Z\", \"schemas\": [], \"datasets\": {}}");
        assertThat(run("mirror-1")).isFalse();
        assertThat(last("result ->> 'error'")).contains("vendor");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT count(*) FROM venfit.app_config WHERE config_key LIKE 'mirror/%'",
                                Long.class))
                .isZero();

        publish(1, Map.of(), null);
        assertThat(run("mirror-2")).isTrue();
        publishPayload(
                "{\"bundle_version\": 2, \"created_at\": \"2026-12-26T00:00:00Z\", \"schemas\": [], \"datasets\": {}}");
        assertThat(run("mirror-3")).isFalse();
        assertThat(applied()).isEqualTo("1 200");
    }

    @Test
    void doesNotOverwriteANewerVersionAppliedMeanwhile() throws Exception {
        publish(1, Map.of(), null);
        assertThat(run("mirror-1")).isTrue();
        publish(
                2,
                Map.of("vendor", VendorTablesTests.ROWS + " UNION ALL SELECT 201, 'old', 1"),
                null);
        // 버전 2 파일을 받는 사이 잠금 연결이 끊기고 다른 실행이 버전 3을 반영한다
        whenDownloading =
                () -> {
                    jdbc.execute(
                            "SELECT pg_terminate_backend(pid) FROM pg_locks WHERE locktype = 'advisory'");
                    publish(
                            3,
                            Map.of(
                                    "vendor",
                                    VendorTablesTests.ROWS
                                            + " UNION ALL SELECT i, 'new' || i, 1 FROM range(201, 203) t(i)"),
                            null);
                    assertThat(run("mirror-3")).isTrue();
                    return null;
                };
        assertThat(run("mirror-2")).isFalse();
        assertThat(applied()).isEqualTo("3 202");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT result ->> 'error' FROM venfit.task_run WHERE event_id = 'mirror-2'",
                                String.class))
                .contains("먼저 반영해");
    }

    @Test
    void keepsTheRecordOfARetryThatFinishedFirst() throws Exception {
        publish(1, Map.of(), null);
        assertThat(run("mirror-1")).isTrue();
        publish(
                2,
                Map.of("vendor", VendorTablesTests.ROWS + " UNION ALL SELECT 201, 'old', 1"),
                null);
        // 앞 실행의 잠금 연결이 끊긴 사이 같은 Job의 재시도가 버전 3을 반영한다
        whenDownloading =
                () -> {
                    jdbc.execute(
                            "SELECT pg_terminate_backend(pid) FROM pg_locks WHERE locktype = 'advisory'");
                    publish(
                            3,
                            Map.of(
                                    "vendor",
                                    VendorTablesTests.ROWS
                                            + " UNION ALL SELECT i, 'new' || i, 1 FROM range(201, 203) t(i)"),
                            null);
                    assertThat(run("mirror-2")).isTrue();
                    return null;
                };
        assertThat(run("mirror-2")).isFalse();
        assertThat(applied()).isEqualTo("3 202");
        assertThat(
                        last(
                                "event_id || ' ' || status || ' ' || attempt_count || ' ' || (result ->> 'status')"))
                .isEqualTo("mirror-2 DONE 2 DONE");
    }

    @Test
    void stopsWhenARetryHasTakenOverTheRecord() throws Exception {
        publish(1, Map.of(), null);
        assertThat(run("mirror-1")).isTrue();
        publish(
                2,
                Map.of("vendor", VendorTablesTests.ROWS + " UNION ALL SELECT 201, 'new', 1"),
                null);
        // 재시도가 같은 행을 이어받아 아직 돌고 있다
        whenDownloading =
                () -> {
                    jdbc.update(
                            "UPDATE venfit.task_run SET trace_id = 'retry', attempt_count = 2 WHERE event_id = 'mirror-2'");
                    return null;
                };
        assertThat(run("mirror-2")).isFalse();
        assertThat(applied()).isEqualTo("1 200");
        assertThat(last("status || ' ' || trace_id")).isEqualTo("RUNNING retry");
    }

    private void assertFailed(String job, String error) {
        assertThat(run(job)).isFalse();
        assertThat(last("status")).isEqualTo("FAILED");
        assertThat(last("result ->> 'error'")).contains(error);
        assertThat(last("(result ->> 'type') || (result ->> 'failedSide')"))
                .isEqualTo("FULLCENTRAL");
        assertThat(applied()).isEqualTo("1 200");
    }

    private String applied() {
        return jdbc.queryForObject(
                """
                SELECT (value ->> 'bundle_version') || ' ' || (SELECT count(*) FROM common_mirror.vendor)
                FROM venfit.app_config WHERE config_key = 'mirror/applied/aurora'
                """,
                String.class);
    }

    private String last(String column) {
        return jdbc.queryForObject(LAST.formatted(column), String.class);
    }

    private String enqueue(String key) {
        return jdbc.queryForObject(
                """
                INSERT INTO venfit.task_run (tenant_id, start_kind, event_id, task, actor, status)
                SELECT tenant_id, 'USER_ACTION', ?, 'MIRROR_SYNC', 'operator', 'PENDING'
                FROM venfit.app_config WHERE config_key = 'tenant' RETURNING task_run_id::text
                """,
                String.class,
                key);
    }

    @Test
    void scheduledJobUsesPendingRequestInsteadOfCreatingAnotherRow() throws Exception {
        String id = enqueue("request-key");
        publish(1, Map.of(), null);
        whenDownloading =
                () -> {
                    assertThat(last("status")).isEqualTo("RUNNING");
                    assertThat(last("trace_id")).isNotBlank();
                    return null;
                };
        assertThat(run("hourly")).isTrue();
        assertThat(last("task_run_id::text")).isEqualTo(id);
        assertThat(
                        last(
                                "event_id || ' ' || actor || ' ' || start_kind || ' ' || status || ' ' || attempt_count"))
                .isEqualTo("request-key operator USER_ACTION DONE 1");
        assertThat(applied()).isEqualTo("1 200");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM venfit.task_run", Integer.class))
                .isOne();
        int calls = requests.get();
        assertThat(run("hourly")).isTrue();
        assertThat(requests.get()).isEqualTo(calls);
        assertThat(jdbc.queryForObject("SELECT attempt_count FROM venfit.task_run", Integer.class))
                .isOne();
    }

    @Test
    void pollClosesInterruptedRequestEvenWithoutPendingWork() throws Exception {
        String id = enqueue("interrupted");
        jdbc.update(
                "UPDATE venfit.task_run SET status = 'RUNNING', started_at = now(), attempt_count = 1");
        assertThat(run("poll", true)).isTrue();
        assertThat(requests.get()).isZero();
        assertThat(last("task_run_id::text")).isEqualTo(id);
        assertThat(last("status")).isEqualTo("FAILED");
        assertThat(last("ended_at")).isNotNull();
        assertThat(last("result ->> 'failedSide'")).isEqualTo("LOCAL");
        String next = enqueue("next");
        publish(1, Map.of(), null);
        assertThat(run("poll-2", true)).isTrue();
        assertThat(last("task_run_id::text")).isEqualTo(next);
        assertThat(last("status")).isEqualTo("DONE");
    }

    @Test
    void interruptedWorkerCannotCommitAfterPollClosedItsRun() throws Exception {
        enqueue("interrupted");
        publish(1, Map.of(), null);
        whenDownloading =
                () -> {
                    jdbc.execute(
                            "SELECT pg_terminate_backend(pid) FROM pg_locks WHERE locktype = 'advisory'");
                    assertThat(run("poll-2", true)).isTrue();
                    assertThat(last("status")).isEqualTo("FAILED");
                    return null;
                };
        assertThat(run("poll", true)).isFalse();
        assertThat(last("status")).isEqualTo("FAILED");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT count(*) FROM venfit.app_config WHERE config_key = 'mirror/applied/aurora'",
                                Integer.class))
                .isZero();
    }

    @Test
    void scheduledRetryKeepsManualRowAndLeavesNewRequestPending() throws Exception {
        String id = enqueue("first");
        publish(1, Map.of(), "0".repeat(64));
        assertThat(run("hourly")).isFalse();
        assertThat(last("status")).isEqualTo("FAILED");
        enqueue("next");
        publish(1, Map.of(), null);
        assertThat(run("hourly")).isTrue();
        assertThat(last("task_run_id::text")).isEqualTo(id);
        assertThat(last("event_id || ' ' || status || ' ' || attempt_count"))
                .isEqualTo("first DONE 2");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT status FROM venfit.task_run WHERE event_id = 'next'",
                                String.class))
                .isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM venfit.task_run", Integer.class))
                .isEqualTo(2);
    }

    @Test
    void completedScheduledJobDoesNotClaimANewerRequestOnRetry() throws Exception {
        publish(1, Map.of(), null);
        assertThat(run("hourly")).isTrue();
        enqueue("next");
        int calls = requests.get();
        assertThat(run("hourly")).isTrue();
        assertThat(requests.get()).isEqualTo(calls);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT status FROM venfit.task_run WHERE event_id = 'next'",
                                String.class))
                .isEqualTo("PENDING");
    }

    @Test
    void pendingOnlySkipsOtherTenantsAndTasksWithoutCallingCentral() {
        jdbc.update(
                """
                INSERT INTO venfit.task_run (tenant_id, start_kind, event_id, task, status)
                SELECT tenant_id, 'USER_ACTION', 'other', 'CHAT', 'PENDING' FROM venfit.app_config
                UNION ALL SELECT gen_random_uuid(), 'USER_ACTION', 'other', 'MIRROR_SYNC', 'PENDING'
                """);
        assertThat(run("poll", true)).isTrue();
        assertThat(requests.get()).isZero();
        assertThat(jdbc.queryForList("SELECT status FROM venfit.task_run", String.class))
                .containsExactly("PENDING", "PENDING");
    }

    @Test
    void busyWorkerLeavesRequestForNextPollAndFailureUsesOriginalRow() throws Exception {
        String id = enqueue("request-key");
        try (var other = dataSource.getConnection();
                var statement = other.createStatement()) {
            statement.execute("SELECT pg_advisory_lock(hashtext('venfit.mirror-sync'))");
            assertThat(run("poll", true)).isTrue();
            assertThat(last("status")).isEqualTo("PENDING");
        }
        publish(1, Map.of(), "0".repeat(64));
        assertThat(run("poll-2", true)).isFalse();
        assertThat(last("task_run_id::text")).isEqualTo(id);
        assertThat(last("status")).isEqualTo("FAILED");
        int calls = requests.get();
        assertThat(calls).isPositive();
        assertThat(run("poll-3", true)).isTrue();
        assertThat(requests.get()).isEqualTo(calls);
    }

    private boolean run(String job) {
        return run(job, false);
    }

    private boolean run(String job, boolean pendingOnly) {
        var properties =
                new SyncProperties(
                        URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                        "customer-a",
                        "test-key",
                        "ECDSA_SHA_256",
                        "key-1",
                        directory.resolve("key.pem"),
                        30,
                        job,
                        pendingOnly);
        return new MirrorSync(
                        new CentralApi(properties),
                        properties,
                        dataSource,
                        jdbc,
                        new TransactionTemplate(new DataSourceTransactionManager(dataSource)))
                .run();
    }

    private void publish(int version, Map<String, String> changed, String sha256) throws Exception {
        publish(version, version, changed, sha256);
    }

    private void publish(int bundleVersion, int version, Map<String, String> changed, String sha256)
            throws Exception {
        byte[] tar = Files.readAllBytes(VendorTablesTests.full(directory, changed));
        String key = "vendor/full-v" + version + ".tar";
        s3.put(key, tar);
        publishPayload(
                """
                {"bundle_version": %4$d, "created_at": "2026-12-26T00:00:00Z", "schemas": [],
                 "datasets": {"vendor": {"full": {"version": %1$d, "key": "%2$s", "sha256": "%3$s"}, "deltas": []}}}
                """
                        .formatted(
                                version,
                                key,
                                sha256 != null ? sha256 : digest(tar),
                                bundleVersion));
    }

    private static String digest(byte[] tar) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(tar));
    }

    private void publishDelta(String fullHash, Map<String, String> files) throws Exception {
        byte[] tar = Files.readAllBytes(VendorTablesTests.tar(directory, files));
        s3.put("vendor/delta-v2.tar", tar);
        publishPayload(
                """
                {"bundle_version": 2, "created_at": "2026-12-29T00:00:00Z",
                 "datasets": {"vendor": {"full": {"version": 1, "key": "vendor/full-v1.tar", "sha256": "%s"},
                    "deltas": [{"version": 2, "key": "vendor/delta-v2.tar", "sha256": "%s"}]}}}
                """
                        .formatted(fullHash, digest(tar)));
    }

    private void publishPayload(String json) throws Exception {
        byte[] payload = json.getBytes();
        Signature signature = Signature.getInstance("SHA256withECDSA");
        signature.initSign(keys.getPrivate());
        signature.update(payload);
        var base64 = Base64.getEncoder();
        s3.put(
                "manifest.json",
                """
                {"payload": "%s", "signature": {"alg": "ECDSA_SHA_256", "key_id": "key-1", "value": "%s"}}
                """
                        .formatted(
                                base64.encodeToString(payload),
                                base64.encodeToString(signature.sign()))
                        .getBytes());
    }
}
