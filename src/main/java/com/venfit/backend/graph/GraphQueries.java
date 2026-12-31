package com.venfit.backend.graph;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import org.neo4j.driver.Driver;
import org.neo4j.driver.Session;
import org.neo4j.driver.TransactionConfig;
import org.neo4j.driver.TransactionContext;
import org.neo4j.driver.Value;
import org.neo4j.driver.Values;
import org.neo4j.driver.exceptions.ClientException;
import org.neo4j.driver.exceptions.Neo4jException;
import org.neo4j.driver.summary.QueryType;
import org.neo4j.driver.types.Entity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** 스펙 그래프(Neo4j)에 읽기 쿼리만 보낸다. */
@Component
class GraphQueries {

    private static final Logger log = LoggerFactory.getLogger(GraphQueries.class);

    static final int MAX_ROWS = 100;

    /** Neo4j가 쿼리를 멈추는 시간. */
    private static final TransactionConfig TEN_SECONDS =
            TransactionConfig.builder().withTimeout(Duration.ofSeconds(10)).build();

    /** 주석과 문자열, 백틱으로 감싼 이름. 안에 든 낱말은 쿼리의 절이 아니다. */
    private static final Pattern QUOTED =
            Pattern.compile(
                    "'(?:[^'\\\\]|\\\\.)*+'|\"(?:[^\"\\\\]|\\\\.)*+\"|`[^`]*+`|//[^\\r\\n]*+|/\\*.*?\\*/",
                    Pattern.DOTALL);

    private static final Pattern READ_START =
            Pattern.compile(
                    "\\s*(OPTIONAL\\s+)?MATCH\\b.*", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);

    private static final Pattern RETURN = clause("RETURN");

    /** CALL과 LOAD CSV는 읽기 쿼리로도 실행되므로 EXPLAIN이 아니라 여기서만 막힌다. */
    private static final Pattern FORBIDDEN =
            clause("CREATE|MERGE|SET|DELETE|REMOVE|DROP|CALL|LOAD[^A-Za-z0-9_]+CSV");

    record Found(Verification verification, List<Map<String, Object>> rows, int rowCount) {}

    enum Verification {
        DONE,
        PENDING
    }

    private final Driver driver;
    private final Duration limit;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();

    /** 에이전트가 15초를 기다리므로 연결과 다시 시도까지 그 안에 끝낸다. */
    @Autowired
    GraphQueries(Driver driver) {
        this(driver, Duration.ofSeconds(12));
    }

    GraphQueries(Driver driver, Duration limit) {
        this.driver = driver;
        this.limit = limit;
    }

    @PreDestroy
    void stop() {
        workers.shutdownNow();
    }

    Found read(UUID taskRunId, String query, Map<String, Object> parameters) {
        try {
            String reason = rejection(query);
            if (reason != null) {
                throw rejected(reason);
            }
            Found found = run(query, values(parameters));
            log.info(
                    "그래프 조회 task_run_id={} verification={} rows={} query={} parameters={}",
                    taskRunId,
                    found.verification(),
                    found.rowCount(),
                    query,
                    parameters);
            return found;
        } catch (ApiException e) {
            log.warn(
                    "그래프 조회 거절 task_run_id={} reason={} query={} parameters={}",
                    taskRunId,
                    e.getMessage(),
                    query,
                    parameters);
            throw e;
        }
    }

    /** 거절할 이유. 받아도 되면 null이다. */
    static String rejection(String query) {
        // Neo4j는 \\u0027 같은 표기를 먼저 풀어 읽어, 문자열이 끝나는 곳을 다르게 볼 수 있다
        if (query.contains("\\u")) {
            return "유니코드 이스케이프는 쓸 수 없습니다.";
        }
        String clauses = QUOTED.matcher(query).replaceAll(" ").strip();
        if (!READ_START.matcher(clauses).matches()) {
            return "MATCH 또는 OPTIONAL MATCH로 시작해야 합니다.";
        }
        if (!RETURN.matcher(clauses).find()) {
            return "RETURN이 있어야 합니다.";
        }
        if (FORBIDDEN.matcher(clauses).find()) {
            return "읽기 쿼리에 쓸 수 없는 절이 있습니다.";
        }
        int end = clauses.indexOf(';');
        return end < 0 || end == clauses.length() - 1 ? null : "쿼리는 하나만 보낼 수 있습니다.";
    }

    private Found run(String query, Value parameters) {
        Future<List<Map<String, Object>>> rows =
                workers.submit(() -> {
                    try (Session session = driver.session()) {
                        return session.executeRead(tx -> rows(tx, query, parameters), TEN_SECONDS);
                    }
                });
        try {
            List<Map<String, Object>> found = rows.get(limit.toMillis(), TimeUnit.MILLISECONDS);
            return new Found(Verification.DONE, found, found.size());
        } catch (TimeoutException e) {
            return pending("TIMEOUT");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return pending("INTERRUPTED");
        } catch (ExecutionException e) {
            switch (e.getCause()) {
                case ApiException rejected -> throw rejected;
                case Neo4jException failure -> {
                    String code = String.valueOf(failure.code());
                    if (code.startsWith("Neo.ClientError.Statement.")) {
                        throw rejected("Neo4j가 쿼리를 거절했습니다. " + code);
                    }
                    return pending(failure.getClass().getSimpleName() + " " + code);
                }
                default -> throw new IllegalStateException("그래프 조회 실패", e.getCause());
            }
        } finally {
            rows.cancel(true); // 답이 없는 연결을 붙잡고 있지 않는다
        }
    }

    private static List<Map<String, Object>> rows(
            TransactionContext tx, String query, Value parameters) {
        if (tx.run("EXPLAIN " + query, parameters).consume().queryType() != QueryType.READ_ONLY) {
            throw rejected("읽기 쿼리가 아닙니다.");
        }
        var result = tx.run(query, parameters);
        List<Map<String, Object>> rows = new ArrayList<>();
        while (rows.size() < MAX_ROWS && result.hasNext()) {
            rows.add(result.next().asMap(value -> plain(value.asObject())));
        }
        return rows;
    }

    /** 노드와 관계는 속성만, 날짜처럼 JSON에 없는 값은 글자로 준다. */
    private static Object plain(Object value) {
        return switch (value) {
            case null -> null;
            case Entity entity -> plain(entity.asMap());
            case Map<?, ?> map -> {
                Map<Object, Object> copy = new LinkedHashMap<>();
                map.forEach((key, item) -> copy.put(key, plain(item)));
                yield copy;
            }
            case List<?> list -> list.stream().map(GraphQueries::plain).toList();
            case Number number -> number;
            case Boolean bool -> bool;
            default -> value.toString();
        };
    }

    private static Value values(Map<String, Object> parameters) {
        try {
            return Values.value(parameters);
        } catch (ClientException e) {
            throw rejected("Neo4j가 받을 수 없는 파라미터가 있습니다.");
        }
    }

    private static Found pending(String reason) {
        log.warn("그래프를 쓸 수 없음 reason={}", reason);
        return new Found(Verification.PENDING, List.of(), 0);
    }

    private static ApiException rejected(String reason) {
        return new ApiException(ErrorCode.GRAPH_QUERY_REJECTED, reason);
    }

    /** 숫자에 붙여 쓴 절(1CALL)도 찾는다. */
    private static Pattern clause(String words) {
        return Pattern.compile(
                "(?<![A-Za-z_])(" + words + ")(?![A-Za-z0-9_])", Pattern.CASE_INSENSITIVE);
    }
}
