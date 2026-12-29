package com.venfit.sync;

import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Set;
import java.util.UUID;

/** C-02 정의 임베딩 전체본. DuckDB의 자동 형 변환 전에 실제 열 형식을 검사한다. */
final class EmbeddingParquet {
    private EmbeddingParquet() {}

    static void check(Path file, Set<UUID> terms, int dimension) {
        var checks = new RecommendationChecks.Vectors(terms, dimension);
        try (var db = VendorTables.duckdb(file.toAbsolutePath().getParent());
                var settings = db.createStatement();
                var query =
                        db.prepareStatement(
                                "SELECT * FROM read_parquet(?, hive_partitioning=false)")) {
            // 큰 행 그룹의 선읽기와 JDBC 결과 전체 적재를 각각 막는다.
            settings.execute("SET disable_parquet_prefetching = true");
            settings.execute("SET jdbc_stream_results = true");
            // 1024차원 벡터를 풀 때 읽기 버퍼와 변환 버퍼가 함께 필요하다.
            settings.execute("SET memory_limit = '160MB'");
            query.setString(1, file.toAbsolutePath().toString());
            try (ResultSet rows = query.executeQuery()) {
                var meta = rows.getMetaData();
                int id = rows.findColumn("term_id");
                int vector = rows.findColumn("vector");
                if (meta.getColumnCount() != 2
                        || !"term_id".equals(meta.getColumnName(id))
                        || !"vector".equals(meta.getColumnName(vector))
                        || !Set.of("VARCHAR", "UUID").contains(meta.getColumnTypeName(id))
                        || !"FLOAT[]".equals(meta.getColumnTypeName(vector))) {
                    throw SyncException.central("정의 임베딩 열 형식이 다르다");
                }
                while (rows.next()) {
                    String raw = rows.getString(id);
                    UUID term = raw == null ? null : UUID.fromString(raw);
                    if (term == null || !term.toString().equalsIgnoreCase(raw)) {
                        throw SyncException.central("정의 임베딩 term_id 형식이 다르다");
                    }
                    var array = rows.getArray(vector);
                    if (array == null
                            || !(array.getArray() instanceof Object[] values)
                            || values.length != dimension) {
                        throw SyncException.central("정의 벡터가 없거나 실제 차원이 다르다");
                    }
                    float[] floats = new float[dimension];
                    for (int i = 0; i < dimension; i++) {
                        if (!(values[i] instanceof Float value)) {
                            throw SyncException.central("정의 벡터에 잘못된 값이 있다");
                        }
                        floats[i] = value;
                    }
                    checks.accept(new RecommendationChecks.Vector(term, floats));
                }
                checks.finish();
            } catch (SQLException | IllegalArgumentException e) {
                throw SyncException.central("정의 임베딩 Parquet을 읽을 수 없다");
            }
        } catch (SQLException e) {
            throw new SyncException(SyncException.Side.LOCAL, "Parquet 검사를 시작할 수 없다");
        }
    }
}
