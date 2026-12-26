package com.venfit.sync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.venfit.sync.VendorTables.Counts;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** 열은 실행할 때 DB에서 읽으므로 표마다 열을 줄인 가짜 스키마로 본다. 실제 스키마와의 대조는 중앙 묶음으로 따로 한다. */
@Testcontainers
class VendorTablesTests {

	@Container
	static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16.16-alpine");

	static final String ROWS = "SELECT i::BIGINT AS id, 'k' || i AS code, i::BIGINT AS parent FROM range(1, 201) t(i)";

	private Connection db;

	@TempDir
	Path directory;

	@BeforeEach
	void createTables() throws Exception {
		db = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
		createMirror(db);
		db.setAutoCommit(false);
		apply(List.of(full(directory, Map.of())), true);
		execute("INSERT INTO common_mirror.graph_spec_schema VALUES (1)");
		db.commit();
	}

	static void createMirror(Connection db) throws SQLException {
		execute(db, "DROP SCHEMA IF EXISTS common_mirror CASCADE; CREATE SCHEMA common_mirror");
		String parent = null;
		for (String table : VendorTables.NAMES) {
			if (table.equals("graph_schema_version")) {
				execute(db, "CREATE TABLE common_mirror.graph_schema_version (graph_schema_version_id bigint PRIMARY KEY, version_tag text UNIQUE)");
				execute(db, "CREATE TABLE common_mirror.graph_spec_schema (graph_schema_version_id bigint REFERENCES common_mirror.graph_schema_version)");
				continue;
			}
			execute(db, "CREATE TABLE common_mirror.%s (id bigint PRIMARY KEY, code text UNIQUE, parent bigint %s)".formatted(table,
					parent == null ? "" : "NOT NULL REFERENCES common_mirror." + parent));
			parent = table;
		}
	}

	@AfterEach
	void close() throws SQLException {
		db.close();
	}

	@Test
	void appliesDeltasInOrder() throws Exception {
		Path first = tar(directory, Map.of("vendor.upsert.parquet", """
				SELECT * FROM (VALUES (1::BIGINT, 'k2', 1::BIGINT), (2, 'k1', 2), (201, NULL, 1), (202, '', 1), (203, 'a,"b"\\N' || chr(10) || '\\.', 1)) t(id, code, parent)
				""", "supply_summary.delete.parquet", "SELECT i::BIGINT AS id FROM range(1, 201) t(i)"));
		Path second = tar(directory, Map.of("vendor.upsert.parquet", "SELECT 201::BIGINT AS id, 'k201' AS code, 1::BIGINT AS parent", "vendor.delete.parquet",
				"SELECT 202::BIGINT AS id"));

		Map<String, Counts> counts = apply(List.of(first, second), false);
		db.commit();

		assertThat(counts.get("vendor")).isEqualTo(new Counts(2, 2, 0));
		assertThat(counts.get("supply_summary")).isEqualTo(new Counts(0, 0, 200));
		assertThat(query("SELECT string_agg(id || '=' || code, ' ' ORDER BY id) FROM common_mirror.vendor WHERE id < 3 OR id > 200"))
			.isEqualTo("1=k2 2=k1 201=k201 203=a,\"b\"\\N\n\\.");
	}

	@Test
	void keepsNullAndEmptyTextApart() throws Exception {
		apply(List.of(tar(directory, Map.of("vendor.upsert.parquet",
				"SELECT * FROM (VALUES (1::BIGINT, NULL, 1::BIGINT), (2, '', 2)) t(id, code, parent)"))), false);
		assertThat(query("SELECT id FROM common_mirror.vendor WHERE code IS NULL")).isEqualTo("1");
		assertThat(query("SELECT id FROM common_mirror.vendor WHERE code = ''")).isEqualTo("2");
	}

	@Test
	void keepsEmoji() throws Exception {
		// 드라이버가 끊어 읽는 자리(64K 글자마다)에 이모지가 여러 번 걸릴 만큼 넣는다
		apply(List.of(tar(directory, Map.of("supply_summary.upsert.parquet",
				"SELECT 1000 + i::BIGINT AS id, i || repeat('😀', 300) AS code, 1::BIGINT AS parent FROM range(2000) t(i)"))), false);
		assertThat(query("SELECT count(*) FROM common_mirror.supply_summary WHERE code = (id - 1000) || repeat('😀', 300)")).isEqualTo("2000");
	}

	@Test
	void refusesRepeatedKeys() {
		assertThatThrownBy(() -> apply(List.of(tar(directory, Map.of("vendor.upsert.parquet",
				"SELECT * FROM (VALUES (1::BIGINT, 'a', 1::BIGINT), (1, 'b', 1)) t(id, code, parent)"))), false))
			.isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("23505"));
	}

	@Test
	void keepsSpecSchemasWhenTheirVersionStays() throws Exception {
		apply(List.of(full(directory, Map.of("graph_schema_version", "SELECT 1::BIGINT AS graph_schema_version_id, 'v1-b' AS version_tag"))), true);
		assertThat(query("SELECT version_tag FROM common_mirror.graph_schema_version JOIN common_mirror.graph_spec_schema USING (graph_schema_version_id)"))
			.isEqualTo("v1-b");
	}

	@Test
	void refusesMassDeleteUnlessAllowed() throws Exception {
		var half = Map.of("expression", ROWS + " WHERE i <= 50", "supply_summary", ROWS + " WHERE i <= 50");
		assertThatThrownBy(() -> apply(List.of(full(directory, half)), true)).hasMessageContaining("expression에서 200행 중 150행");
		db.rollback();
		new VendorTables(db, directory).apply(List.of(full(directory, half)), true, 100);
		assertThat(query("SELECT count(*) FROM common_mirror.expression")).isEqualTo("50");
	}

	@Test
	void refusesUnexpectedFiles() throws Exception {
		assertThatThrownBy(() -> apply(List.of(tar(directory, Map.of("vendor.parquet", ROWS))), true)).hasMessageContaining("빠진 표");
		db.rollback();
		assertThatThrownBy(() -> apply(List.of(tar(directory, Map.of("../vendor.upsert.parquet", ROWS))), false)).hasMessageContaining("모르는 파일");
		db.rollback();
		assertThatThrownBy(() -> apply(List.of(full(directory, Map.of("vendor", "SELECT 1::BIGINT AS id"))), true)).hasMessageContaining("열이");
	}

	private Map<String, Counts> apply(List<Path> files, boolean full) throws Exception {
		return new VendorTables(db, directory).apply(files, full, 30);
	}

	static Path full(Path directory, Map<String, String> changed) {
		Map<String, String> files = new LinkedHashMap<>();
		for (String table : VendorTables.NAMES) {
			String rows = table.equals("graph_schema_version") ? "SELECT 1::BIGINT AS graph_schema_version_id, 'v1' AS version_tag" : ROWS;
			files.put(table + ".parquet", changed.getOrDefault(table, rows));
		}
		return tar(directory, files);
	}

	static Path tar(Path directory, Map<String, String> files) {
		try (var duckdb = DriverManager.getConnection("jdbc:duckdb:"); var statement = duckdb.createStatement()) {
			Path tar = Files.createTempFile(directory, "bundle", ".tar");
			try (var out = new TarArchiveOutputStream(Files.newOutputStream(tar))) {
				for (var file : files.entrySet()) {
					Path parquet = directory.resolve("source.tmp");
					statement.execute("COPY (" + file.getValue() + ") TO '" + parquet.toString().replace('\\', '/') + "' (FORMAT parquet)");
					out.putArchiveEntry(out.createArchiveEntry(parquet, file.getKey()));
					Files.copy(parquet, out);
					out.closeArchiveEntry();
				}
			}
			return tar;
		}
		catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	private void execute(String sql) throws SQLException {
		execute(db, sql);
	}

	static void execute(Connection db, String sql) throws SQLException {
		try (var statement = db.createStatement()) {
			statement.execute(sql);
		}
	}

	private String query(String sql) throws SQLException {
		try (var statement = db.createStatement(); var rows = statement.executeQuery(sql)) {
			rows.next();
			return rows.getString(1);
		}
	}

}
