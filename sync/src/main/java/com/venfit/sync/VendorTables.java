package com.venfit.sync;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.postgresql.PGConnection;

/**
 * 업체 18표 또는 19표(common_mirror)를 묶음 파일대로 바꾼다. 부른 쪽의 트랜잭션 안에서 돈다.
 *
 * <p>새 내용을 임시 표에 모두 만들고 지금 표와 견주어 달라진 행만 고친다. FK와 UNIQUE는 행마다 바로 검사돼 두 행이 키를 맞바꾼 묶음은 이렇게 넣지 못한다.
 * 그때만 모두 지우고 다시 넣는다.
 */
class VendorTables {

    static final String FACTS = "metadata_fact";

    /** 기존 18표. 신규 전체본은 부모 표 뒤에 추가 정보 표를 붙인다. */
    static final List<String> NAMES =
            List.of(
                    "source",
                    "listing",
                    "product",
                    "listing_item",
                    "evidence",
                    "graph_schema_version",
                    "product_spec",
                    "vendor",
                    "business_registration",
                    "business_status",
                    "source_vendor",
                    "site",
                    "supply_relation",
                    "site_capability",
                    "certification",
                    "financial_record",
                    "expression",
                    "supply_summary");

    /** 여기까지는 표가 비지 않는 한 대량 삭제로 보지 않는다. 작은 표는 몇 줄만 지워도 비율이 크다. */
    private static final int SMALL_DELETE = 100;

    record Counts(long insert, long update, long delete) {

        Counts plus(Counts other) {
            return new Counts(insert + other.insert, update + other.update, delete + other.delete);
        }
    }

    private final List<String> names = new ArrayList<>(NAMES);

    private final Connection db;

    private final Path directory;

    private final Map<String, List<String>> columns = new LinkedHashMap<>();

    private final Map<String, String> keys = new LinkedHashMap<>();

    VendorTables(Connection db, Path directory) {
        this.db = db;
        this.directory = directory;
    }

    private void readSchema() throws SQLException {
        for (String table : names) {
            columns.put(
                    table,
                    strings(
                            """
                            SELECT attname FROM pg_attribute WHERE attrelid = 'common_mirror.%s'::regclass AND attnum > 0 AND NOT attisdropped ORDER BY attnum
                            """
                                    .formatted(table)));
            keys.put(
                    table,
                    strings(
                                    """
                                    SELECT a.attname FROM pg_index i JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0]
                                    WHERE i.indisprimary AND i.indrelid = 'common_mirror.%s'::regclass
                                    """
                                            .formatted(table))
                            .getFirst());
        }
    }

    /** files는 버전 순서. 첫 파일이 전체본이면 거기서, 아니면 지금 DB에서 시작한다. */
    Map<String, Counts> apply(
            List<Path> files, boolean startsWithFull, int maxDeletePercent, boolean hadFacts)
            throws SQLException, IOException {
        Set<String> full = startsWithFull ? extractFull(files.getFirst()) : Set.of();
        boolean withFacts = startsWithFull ? full.contains(FACTS + ".parquet") : hadFacts;
        if (hadFacts && !withFacts) {
            throw SyncException.central("19표 적용 후에는 더 높은 판본의 19표 전체본이 필요하다");
        }
        if (withFacts) {
            names.add(FACTS);
        }
        readSchema();
        execute("SET LOCAL TIME ZONE 'UTC'");
        for (String table : names) {
            execute(
                    "CREATE TEMP TABLE new_%1$s (LIKE common_mirror.%1$s) ON COMMIT DROP"
                            .formatted(table));
            if (!startsWithFull) {
                execute("INSERT INTO new_%1$s SELECT * FROM common_mirror.%1$s".formatted(table));
                addPrimaryKey("new_" + table, table);
            }
        }
        try (Connection duckdb = duckdb(directory)) {
            for (int i = 0; i < files.size(); i++) {
                boolean firstFull = startsWithFull && i == 0;
                Set<String> found = firstFull ? full : extractDelta(files.get(i));
                load(duckdb, found, firstFull, maxDeletePercent);
            }
        }
        Map<String, Counts> counts = new LinkedHashMap<>();
        for (String table : names) {
            execute("ANALYZE new_" + table); // 임시 표는 통계가 없어 느린 계획이 나올 수 있다
            counts.put(table, compare(table));
        }
        if (counts.values().stream().anyMatch(c -> c.insert() + c.update() + c.delete() > 0)) {
            Savepoint before = db.setSavepoint();
            try {
                change(counts);
            } catch (SQLException e) {
                if (!"23505".equals(e.getSQLState()) && !"23503".equals(e.getSQLState())) {
                    throw e;
                }
                db.rollback(before);
                replace();
            }
        }
        return counts;
    }

    private Set<String> extractFull(Path tar) throws IOException {
        Set<String> allowed = new HashSet<>();
        for (String table : NAMES) {
            allowed.add(table + ".parquet");
        }
        allowed.add(FACTS + ".parquet");
        Set<String> found = extract(tar, allowed);
        allowed.remove(FACTS + ".parquet");
        allowed.removeAll(found);
        if (!allowed.isEmpty()) {
            throw SyncException.central("전체본에 빠진 표가 있다: " + String.join(", ", allowed));
        }
        return found;
    }

    private Set<String> extractDelta(Path tar) throws IOException {
        Set<String> allowed = new HashSet<>();
        for (String table : names) {
            allowed.add(table + ".upsert.parquet");
            allowed.add(table + ".delete.parquet");
        }
        return extract(tar, allowed);
    }

    /** 기존 파일에서만 빠지는 네 열은 COPY 대상에서 제외하면 NULL로 들어간다. */
    private List<String> wireColumns(String table) {
        List<String> all = columns.get(table);
        if (names.contains(FACTS)) {
            return all;
        }
        return switch (table) {
            case "listing_item" ->
                    all.stream()
                            .filter(c ->
                                    !c.equals("name_evidence_id") && !c.equals("model_evidence_id"))
                            .toList();
            case "certification" ->
                    all.stream()
                            .filter(c -> !c.equals("valid_from") && !c.equals("valid_until"))
                            .toList();
            default -> all;
        };
    }

    private void load(Connection duckdb, Set<String> found, boolean full, int maxDeletePercent)
            throws SQLException, IOException {
        for (String table : names) {
            String key = keys.get(table);
            if (full) {
                copy(duckdb, table + ".parquet", "new_" + table, wireColumns(table));
                addPrimaryKey("new_" + table, table);
                checkDeletes(
                        table,
                        count("common_mirror." + table),
                        count(
                                "common_mirror.%1$s o WHERE NOT EXISTS (SELECT FROM new_%1$s n WHERE n.%2$s = o.%2$s)"
                                        .formatted(table, key)),
                        maxDeletePercent);
                continue;
            }
            long before = count("new_" + table);
            long deleted = 0;
            if (found.contains(table + ".delete.parquet")) {
                execute(
                        "CREATE TEMP TABLE part ON COMMIT DROP AS SELECT %s FROM common_mirror.%s WHERE false"
                                .formatted(key, table));
                copy(duckdb, table + ".delete.parquet", "part", List.of(key));
                deleted =
                        execute(
                                "DELETE FROM new_%1$s n USING part p WHERE n.%2$s = p.%2$s"
                                        .formatted(table, key));
                execute("DROP TABLE part");
            }
            if (found.contains(table + ".upsert.parquet")) {
                execute(
                        "CREATE TEMP TABLE part (LIKE common_mirror.%s) ON COMMIT DROP"
                                .formatted(table));
                addPrimaryKey("part", table);
                copy(duckdb, table + ".upsert.parquet", "part", wireColumns(table));
                execute(
                        "DELETE FROM new_%1$s n USING part p WHERE n.%2$s = p.%2$s"
                                .formatted(table, key));
                execute("INSERT INTO new_%s SELECT * FROM part".formatted(table));
                execute("DROP TABLE part");
            }
            checkDeletes(table, before, deleted, maxDeletePercent);
        }
    }

    /** 같은 키가 두 번 든 파일을 막는다. 합친 뒤에 보면 다음 변경분이 같은 키를 덮어 가려진다. */
    private void addPrimaryKey(String target, String table) throws SQLException {
        execute("ALTER TABLE %s ADD PRIMARY KEY (%s)".formatted(target, keys.get(table)));
    }

    /** 파일마다 바로 앞 버전과 견준다. before와 deleted는 이 파일을 넣기 전 행 수와 지운 행 수. */
    private void checkDeletes(String table, long before, long deleted, int maxDeletePercent)
            throws SQLException {
        // 공급 집계는 고객사가 동의를 철회하면 한꺼번에 빠지는 것이 정상이다
        if (deleted == 0 || maxDeletePercent >= 100 || table.equals("supply_summary")) {
            return;
        }
        if (count("new_" + table) == 0) {
            throw SyncException.central("%s의 %d행을 모두 지우는 묶음이라 거부한다".formatted(table, before));
        }
        if (deleted > SMALL_DELETE && deleted * 100 > before * maxDeletePercent) {
            throw SyncException.central(
                    "%s에서 %d행 중 %d행을 지우는 묶음이라 거부한다".formatted(table, before, deleted));
        }
    }

    /** 정해진 이름만 꺼낸다. 경로가 든 이름과 모르는 표는 여기서 막힌다. */
    private Set<String> extract(Path tar, Set<String> allowed) throws IOException {
        Set<String> found = new HashSet<>();
        try (var in = new TarArchiveInputStream(Files.newInputStream(tar))) {
            for (var entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
                if (!entry.isFile()
                        || !allowed.contains(entry.getName())
                        || !found.add(entry.getName())) {
                    throw SyncException.central("묶음에 모르는 파일이 있다: " + entry.getName());
                }
                Files.deleteIfExists(directory.resolve(entry.getName())); // 앞 변경분의 같은 이름 파일
                Files.copy(in, directory.resolve(entry.getName()));
            }
        }
        return found;
    }

    /** Parquet → CSV → COPY. CSV에서 NULL은 빈칸, 빈 글자는 ""라 서로 섞이지 않는다. */
    private void copy(Connection duckdb, String file, String target, List<String> expected)
            throws SQLException, IOException {
        Path parquet = directory.resolve(file);
        Path csv = directory.resolve("rows.csv");
        List<String> actual = new ArrayList<>();
        try (var header = duckdb.prepareStatement("SELECT * FROM read_parquet(?) LIMIT 0")) {
            header.setString(1, parquet.toString());
            try (ResultSet rows = header.executeQuery()) {
                for (int i = 1; i <= rows.getMetaData().getColumnCount(); i++) {
                    actual.add(rows.getMetaData().getColumnName(i));
                }
            }
        } catch (SQLException e) {
            throw SyncException.central(file + "을 Parquet으로 읽을 수 없다");
        }
        if (actual.size() != expected.size() || !actual.containsAll(expected)) {
            throw SyncException.central(file + "의 열이 고객사 DB와 다르다");
        }
        try (var export =
                duckdb.prepareStatement(
                        "COPY (SELECT * FROM read_parquet(?)) TO ? (FORMAT csv, HEADER false)")) {
            export.setString(1, parquet.toString());
            export.setString(2, csv.toString());
            export.execute();
        }
        // 열 순서는 Parquet을 따른다
        String sql =
                "COPY " + target + " (" + String.join(", ", actual) + ") FROM STDIN (FORMAT csv)";
        // Reader로 넘기면 드라이버가 끊어 읽는 자리에 걸린 이모지가 ?로 깨진다
        try (InputStream in = Files.newInputStream(csv)) {
            db.unwrap(PGConnection.class).getCopyAPI().copyIn(sql, in);
        }
        Files.delete(csv);
        Files.delete(parquet);
    }

    private Counts compare(String table) throws SQLException {
        String key = keys.get(table);
        try (Statement statement = db.createStatement();
                ResultSet row =
                        statement.executeQuery(
                                """
                                SELECT count(*) FILTER (WHERE o.%2$s IS NULL), count(*) FILTER (WHERE o.%2$s = n.%2$s AND o.* IS DISTINCT FROM n.*),
                                       count(*) FILTER (WHERE n.%2$s IS NULL)
                                FROM common_mirror.%1$s o FULL JOIN new_%1$s n ON n.%2$s = o.%2$s
                                """
                                        .formatted(table, key))) {
            row.next();
            return new Counts(row.getLong(1), row.getLong(2), row.getLong(3));
        }
    }

    /** 달라진 행만 고친다. 커밋할 때까지 다른 세션은 이전 내용을 그대로 읽는다. */
    private void change(Map<String, Counts> counts) throws SQLException {
        for (String table : names) {
            String key = keys.get(table);
            if (counts.get(table).update() > 0) {
                List<String> values =
                        columns.get(table).stream().filter(column -> !column.equals(key)).toList();
                execute(
                        "UPDATE common_mirror.%1$s o SET (%3$s) = ROW(%4$s) FROM new_%1$s n WHERE n.%2$s = o.%2$s AND o.* IS DISTINCT FROM n.*"
                                .formatted(
                                        table,
                                        key,
                                        String.join(", ", values),
                                        "n." + String.join(", n.", values)));
            }
            if (counts.get(table).insert() > 0) {
                execute(
                        "INSERT INTO common_mirror.%1$s SELECT n.* FROM new_%1$s n WHERE NOT EXISTS (SELECT FROM common_mirror.%1$s o WHERE o.%2$s = n.%2$s)"
                                .formatted(table, key));
            }
        }
        deleteOldSpecSchemas();
        for (String table : names.reversed()) {
            if (counts.get(table).delete() > 0) {
                execute(
                        "DELETE FROM common_mirror.%1$s o WHERE NOT EXISTS (SELECT FROM new_%1$s n WHERE n.%2$s = o.%2$s)"
                                .formatted(table, keys.get(table)));
            }
        }
    }

    // shortcut: FK 열에 색인이 없어 5.8만 행에 20~30초 걸리고 행 수의 제곱에 가깝게 는다. 자주 쓰이거나 행이 몇 배로 늘면 FK 색인을 더한다
    private void replace() throws SQLException {
        for (String table : names.reversed()) {
            if (!table.equals("graph_schema_version")) {
                execute("DELETE FROM common_mirror." + table);
            }
        }
        // graph_spec_schema(스펙 스키마)가 이 표를 가리켜 통째로 지우지 못한다
        deleteOldSpecSchemas();
        execute(
                "DELETE FROM common_mirror.graph_schema_version WHERE graph_schema_version_id NOT IN (SELECT graph_schema_version_id FROM new_graph_schema_version)");
        for (String table : names) {
            execute(
                    "INSERT INTO common_mirror.%1$s SELECT * FROM new_%1$s".formatted(table)
                            + (table.equals("graph_schema_version")
                                    ? " ON CONFLICT (graph_schema_version_id) DO UPDATE SET version_tag = excluded.version_tag"
                                    : ""));
        }
    }

    private void deleteOldSpecSchemas() throws SQLException {
        execute(
                "DELETE FROM common_mirror.graph_spec_schema WHERE graph_schema_version_id NOT IN (SELECT graph_schema_version_id FROM new_graph_schema_version)");
    }

    static Connection duckdb(Path directory) throws SQLException {
        Connection connection = DriverManager.getConnection("jdbc:duckdb:");
        try (Statement statement = connection.createStatement()) {
            // 확장을 인터넷에서 내려받지 않게 한다. Parquet은 드라이버에 들어 있다
            statement.execute("SET autoinstall_known_extensions = false");
            statement.execute("SET memory_limit = '128MB'");
            statement.execute("SET threads = 1");
            statement.execute("SET temp_directory = '" + sqlPath(directory) + "'");
        }
        return connection;
    }

    private static String sqlPath(Path path) {
        return path.toString().replace('\\', '/').replace("'", "''");
    }

    private int execute(String sql) throws SQLException {
        try (Statement statement = db.createStatement()) {
            statement.execute(sql);
            return statement.getUpdateCount();
        }
    }

    private long count(String from) throws SQLException {
        return Long.parseLong(strings("SELECT count(*) FROM " + from).getFirst());
    }

    private List<String> strings(String sql) throws SQLException {
        try (Statement statement = db.createStatement();
                ResultSet rows = statement.executeQuery(sql)) {
            var values = new ArrayList<String>();
            while (rows.next()) {
                values.add(rows.getString(1));
            }
            return values;
        }
    }
}
