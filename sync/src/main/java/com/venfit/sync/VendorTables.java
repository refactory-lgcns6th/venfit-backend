package com.venfit.sync;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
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
 * 업체 18표(common_mirror)를 묶음 파일대로 바꾼다. 부른 쪽의 트랜잭션 안에서 돈다.
 *
 * 새 내용을 임시 표에 모두 만든 뒤 한 번에 바꾼다. 행마다 고치면 FK와 UNIQUE가 바로 검사돼, 키가 옮겨 간 묶음을 어떤 순서로도 넣지 못할 수 있다.
 */
class VendorTables {

	/** 부모가 앞, 자식이 뒤(FK 순서). C-02의 18표. */
	static final List<String> NAMES = List.of("source", "listing", "product", "listing_item", "evidence", "graph_schema_version", "product_spec",
			"vendor", "business_registration", "business_status", "source_vendor", "site", "supply_relation", "site_capability", "certification",
			"financial_record", "expression", "supply_summary");

	/** 이보다 적게 지우면 대량 삭제로 보지 않는다. 작은 표는 몇 줄만 지워도 비율이 크다. */
	private static final int SMALL_DELETE = 100;

	record Counts(long insert, long update, long delete) {

		Counts plus(Counts other) {
			return new Counts(insert + other.insert, update + other.update, delete + other.delete);
		}

	}

	private final Connection db;

	private final Path directory;

	private final Map<String, List<String>> columns = new LinkedHashMap<>();

	private final Map<String, String> keys = new LinkedHashMap<>();

	VendorTables(Connection db, Path directory) throws SQLException {
		this.db = db;
		this.directory = directory;
		for (String table : NAMES) {
			columns.put(table, strings("""
					SELECT attname FROM pg_attribute WHERE attrelid = 'common_mirror.%s'::regclass AND attnum > 0 AND NOT attisdropped ORDER BY attnum
					""".formatted(table)));
			keys.put(table, strings("""
					SELECT a.attname FROM pg_index i JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = i.indkey[0]
					WHERE i.indisprimary AND i.indrelid = 'common_mirror.%s'::regclass
					""".formatted(table)).getFirst());
		}
	}

	/** files는 버전 순서. 첫 파일이 전체본이면 거기서, 아니면 지금 DB에서 시작한다. */
	Map<String, Counts> apply(List<Path> files, boolean startsWithFull, int maxDeletePercent) throws SQLException, IOException {
		execute("SET LOCAL TIME ZONE 'UTC'");
		for (String table : NAMES) {
			execute("CREATE TEMP TABLE new_%1$s (LIKE common_mirror.%1$s) ON COMMIT DROP".formatted(table));
			if (!startsWithFull) {
				execute("INSERT INTO new_%1$s SELECT * FROM common_mirror.%1$s".formatted(table));
			}
		}
		try (Connection duckdb = duckdb()) {
			for (int i = 0; i < files.size(); i++) {
				load(duckdb, files.get(i), startsWithFull && i == 0);
			}
		}
		Map<String, Counts> counts = new LinkedHashMap<>();
		for (String table : NAMES) {
			counts.put(table, compare(table, maxDeletePercent));
		}
		if (counts.values().stream().anyMatch(c -> c.insert() + c.update() + c.delete() > 0)) {
			replace();
		}
		return counts;
	}

	private void load(Connection duckdb, Path tar, boolean full) throws SQLException, IOException {
		Set<String> allowed = new HashSet<>();
		for (String table : NAMES) {
			allowed.addAll(full ? List.of(table + ".parquet") : List.of(table + ".upsert.parquet", table + ".delete.parquet"));
		}
		Set<String> found = extract(tar, allowed);
		if (full && !found.equals(allowed)) {
			allowed.removeAll(found);
			throw SyncException.central("전체본에 빠진 표가 있다: " + String.join(", ", allowed));
		}
		for (String table : NAMES) {
			String key = keys.get(table);
			if (full) {
				copy(duckdb, table + ".parquet", "new_" + table, columns.get(table));
				continue;
			}
			if (found.contains(table + ".delete.parquet")) {
				execute("CREATE TEMP TABLE part ON COMMIT DROP AS SELECT %s FROM common_mirror.%s WHERE false".formatted(key, table));
				copy(duckdb, table + ".delete.parquet", "part", List.of(key));
				execute("DELETE FROM new_%1$s n USING part p WHERE n.%2$s = p.%2$s".formatted(table, key));
				execute("DROP TABLE part");
			}
			if (found.contains(table + ".upsert.parquet")) {
				execute("CREATE TEMP TABLE part (LIKE common_mirror.%s) ON COMMIT DROP".formatted(table));
				copy(duckdb, table + ".upsert.parquet", "part", columns.get(table));
				execute("DELETE FROM new_%1$s n USING part p WHERE n.%2$s = p.%2$s".formatted(table, key));
				execute("INSERT INTO new_%s SELECT * FROM part".formatted(table));
				execute("DROP TABLE part");
			}
		}
	}

	/** 정해진 이름만 꺼낸다. 경로가 든 이름과 모르는 표는 여기서 막힌다. */
	private Set<String> extract(Path tar, Set<String> allowed) throws IOException {
		Set<String> found = new HashSet<>();
		try (var in = new TarArchiveInputStream(Files.newInputStream(tar))) {
			for (var entry = in.getNextEntry(); entry != null; entry = in.getNextEntry()) {
				if (!entry.isFile() || !allowed.contains(entry.getName()) || !found.add(entry.getName())) {
					throw SyncException.central("묶음에 모르는 파일이 있다: " + entry.getName());
				}
				Files.deleteIfExists(directory.resolve(entry.getName())); // 앞 변경분의 같은 이름 파일
				Files.copy(in, directory.resolve(entry.getName()));
			}
		}
		return found;
	}

	/** Parquet → CSV → COPY. CSV에서 NULL은 빈칸, 빈 글자는 ""라 서로 섞이지 않는다. */
	private void copy(Connection duckdb, String file, String target, List<String> expected) throws SQLException, IOException {
		String parquet = "read_parquet('" + sqlPath(directory.resolve(file)) + "')";
		Path csv = directory.resolve("rows.csv");
		String list = String.join(", ", expected);
		try (Statement statement = duckdb.createStatement()) {
			Set<String> actual = new HashSet<>();
			try (ResultSet rows = statement.executeQuery("DESCRIBE SELECT * FROM " + parquet)) {
				while (rows.next()) {
					actual.add(rows.getString(1));
				}
			}
			if (!actual.equals(Set.copyOf(expected))) {
				throw SyncException.central(file + "의 열이 고객사 DB와 다르다");
			}
			statement.execute("COPY (SELECT " + list + " FROM " + parquet + ") TO '" + sqlPath(csv) + "' (FORMAT csv, HEADER false)");
		}
		try (Reader reader = Files.newBufferedReader(csv)) {
			db.unwrap(PGConnection.class).getCopyAPI().copyIn("COPY " + target + " (" + list + ") FROM STDIN (FORMAT csv)", reader);
		}
		Files.delete(csv);
		Files.delete(directory.resolve(file));
	}

	private Counts compare(String table, int maxDeletePercent) throws SQLException {
		String key = keys.get(table);
		try (Statement statement = db.createStatement(); ResultSet row = statement.executeQuery("""
				SELECT count(*) FILTER (WHERE o.%2$s IS NULL), count(*) FILTER (WHERE o.%2$s = n.%2$s AND o.* IS DISTINCT FROM n.*),
				       count(*) FILTER (WHERE n.%2$s IS NULL), count(o.%2$s)
				FROM common_mirror.%1$s o FULL JOIN new_%1$s n ON n.%2$s = o.%2$s
				""".formatted(table, key))) {
			row.next();
			var counts = new Counts(row.getLong(1), row.getLong(2), row.getLong(3));
			// 공급 집계는 고객사가 동의를 철회하면 한꺼번에 빠지는 것이 정상이다
			if (!table.equals("supply_summary") && counts.delete() > SMALL_DELETE && counts.delete() * 100 > row.getLong(4) * maxDeletePercent) {
				throw SyncException.central("%s에서 %d행 중 %d행을 지우는 묶음이라 거부한다".formatted(table, row.getLong(4), counts.delete()));
			}
			return counts;
		}
	}

	/** 커밋할 때까지 다른 세션은 이전 내용을 그대로 읽는다. */
	private void replace() throws SQLException {
		for (String table : NAMES.reversed()) {
			if (!table.equals("graph_schema_version")) {
				execute("DELETE FROM common_mirror." + table);
			}
		}
		// graph_spec_schema(스펙 스키마)가 이 표를 가리켜 통째로 지우지 못한다
		for (String table : List.of("graph_spec_schema", "graph_schema_version")) {
			execute("""
					DELETE FROM common_mirror.%s WHERE graph_schema_version_id NOT IN (SELECT graph_schema_version_id FROM new_graph_schema_version)
					""".formatted(table));
		}
		for (String table : NAMES) {
			execute("INSERT INTO common_mirror.%1$s SELECT * FROM new_%1$s".formatted(table) + (table.equals("graph_schema_version")
					? " ON CONFLICT (graph_schema_version_id) DO UPDATE SET version_tag = excluded.version_tag" : ""));
		}
	}

	private Connection duckdb() throws SQLException {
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

	private void execute(String sql) throws SQLException {
		try (Statement statement = db.createStatement()) {
			statement.execute(sql);
		}
	}

	private List<String> strings(String sql) throws SQLException {
		try (Statement statement = db.createStatement(); ResultSet rows = statement.executeQuery(sql)) {
			var values = new ArrayList<String>();
			while (rows.next()) {
				values.add(rows.getString(1));
			}
			return values;
		}
	}

}
