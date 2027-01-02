package com.venfit.backend.graph;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.graph.GraphQueries.Found;
import com.venfit.backend.graph.GraphQueries.Verification;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.neo4j.driver.Config;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** T-25. 실제 Neo4j가 필요한 시험은 TEST_NEO4J_URI가 있을 때만 돈다(README '스펙 그래프 조회'). */
class GraphQueryTests {

    private static final String READ_ONLY = "MATCH (n:T25) RETURN n.name AS name ORDER BY name";

    @ParameterizedTest
    @ValueSource(
            strings = {
                READ_ONLY,
                " optional\n match (n) return n LIMIT 100;",
                "MATCH (n:`CREATE`) WHERE n.name = 'DELETE; it\\'s' AND n.x = \"CALL\" RETURN n",
                "MATCH (n) // SET 1\n /* MERGE; */ RETURN n.offset, n.created_at, $setting",
                "MATCH (n) RETURN 'http://a' AS url"
            })
    void readQueriesPass(String query) {
        assertThat(GraphQueries.rejection(query)).isNull();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "RETURN 1",
                "MATCH (n)",
                "PROFILE MATCH (n) RETURN n",
                "MATCHED (n) RETURN n",
                "MATCH (n) CREATE (m) RETURN m",
                "MATCH (n) MERGE (m) RETURN m",
                "MATCH (n) set n.x = 1 RETURN n",
                "MATCH (n) DETACH DELETE n RETURN 1",
                "MATCH (n) REMOVE n.x RETURN n",
                "MATCH (n) RETURN n; DROP INDEX a",
                "MATCH (n) CALL db.labels() YIELD label RETURN label",
                "MATCH (n) WITH n LIMIT 1CALL db.labels() YIELD label RETURN label",
                "MATCH (n) CALL { RETURN 1 AS x } RETURN x",
                "MATCH (n) LOAD/**/CSV FROM $url AS line RETURN line",
                "MATCH (n) LOAD\u00a0CSV FROM $url AS line RETURN line",
                "MATCH (n) WITH n // x\rCALL db.info() YIELD name\nRETURN name",
                "MATCH (n) WHERE n.x = '\\\\' CALL db.labels() YIELD label RETURN '1'",
                "MATCH (n) WHERE n.x = '\\u0027 CALL db.info() YIELD name WITH name //'\nRETURN 1",
                "MATCH (n) RETURN n; MATCH (m) RETURN m"
            })
    void otherQueriesAreRejected(String query) {
        assertThat(GraphQueries.rejection(query)).isNotNull();
    }

    @Test
    void longQueriesAreChecked() {
        String text = "a".repeat(200_000);
        assertThat(GraphQueries.rejection("MATCH (n) RETURN '" + text + "', \"" + text + "\""))
                .isNull();
    }

    @Test
    void unreachableGraphIsPending() throws Exception {
        int port;
        try (ServerSocket closed = new ServerSocket(0)) {
            port = closed.getLocalPort();
        }
        assertPending(port, Duration.ofSeconds(12));
    }

    @Test
    void replyFollowsTheContract() throws Exception {
        try (ServerSocket silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
                Driver driver = driver(silent.getLocalPort())) {
            GraphQueries queries = new GraphQueries(driver, Duration.ofMillis(300));
            ToolRun run = new ToolRun(UUID.randomUUID(), "VENDOR_RECOMMEND", "SYSTEM");
            MockMvcBuilders.standaloneSetup(new GraphToolController(queries))
                    .build()
                    .perform(
                            post("/tools/v1/graph/query")
                                    .requestAttr(ToolRun.NAME, run)
                                    .header("X-Pr-Line-Id", UUID.randomUUID())
                                    .contentType("application/json")
                                    .content(
                                            """
                                            {"query":"MATCH (n) RETURN n","parameters":{"ids":[1]}}\
                                            """))
                    .andExpect(status().isOk())
                    .andExpect(
                            content()
                                    .json(
                                            """
                                            {"data":{"verification":"PENDING","rows":[],"rowCount":0}}\
                                            """,
                                            JsonCompareMode.STRICT));
        }
    }

    /** 연결은 되지만 답이 없다. */
    @Test
    void silentGraphIsPendingWithinTheLimit() throws Exception {
        try (ServerSocket silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            long start = System.nanoTime();
            assertPending(silent.getLocalPort(), Duration.ofMillis(300));
            assertThat(Duration.ofNanos(System.nanoTime() - start))
                    .isLessThan(Duration.ofSeconds(3));
        }
    }

    /** 쿼리 글자, 파라미터 이름과 값 어느 것도 로그에 남지 않는다. */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void queriesAndParametersStayOutOfTheLog(CapturedOutput output) throws Exception {
        UUID run = UUID.randomUUID();
        String query = "MATCH (n) WHERE n.x = '비공개규격' AND n.y = $secretName ";
        Map<String, Object> parameters = Map.of("secretName", "비공개값");
        try (ServerSocket silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
                Driver driver = driver(silent.getLocalPort())) {
            GraphQueries queries = new GraphQueries(driver, Duration.ofMillis(300));
            queries.read(run, query + "RETURN n", parameters);
            assertThat(output)
                    .contains("그래프 조회 task_run_id=" + run + " verification=PENDING rows=0");

            assertThatThrownBy(() -> queries.read(run, query + "DELETE n RETURN 1", parameters))
                    .isInstanceOf(ApiException.class);
            assertThat(output)
                    .contains("그래프 조회 거절 task_run_id=" + run + " reason=읽기 쿼리에 쓸 수 없는 절이 있습니다.");

            Map<String, Object> unsupported =
                    Map.of("secretName", List.of("비공개값", new BigInteger("98765432109876543210")));
            assertThatThrownBy(() -> queries.read(run, query + "RETURN n", unsupported))
                    .isInstanceOf(ApiException.class);
            assertThat(output).contains("reason=Neo4j가 받을 수 없는 파라미터가 있습니다.");
        }
        assertThat(output)
                .doesNotContain("MATCH", "비공개규격", "secretName", "비공개값", "98765432109876543210");
    }

    private static Driver driver(int port) {
        return GraphDatabase.driver(
                "bolt://127.0.0.1:" + port,
                Config.builder().withMaxTransactionRetryTime(0, TimeUnit.SECONDS).build());
    }

    private static void assertPending(int port, Duration limit) {
        try (Driver driver = driver(port)) {
            assertThat(read(new GraphQueries(driver, limit), READ_ONLY, Map.of()))
                    .isEqualTo(new Found(Verification.PENDING, List.of(), 0));
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "TEST_NEO4J_URI", matches = ".+")
    @ExtendWith(OutputCaptureExtension.class)
    void readsTheRealGraph(CapturedOutput output) {
        try (Driver driver = GraphDatabase.driver(System.getenv("TEST_NEO4J_URI"))) {
            GraphQueries queries = new GraphQueries(driver);
            driver.executableQuery("MATCH (n:T25) DETACH DELETE n").execute();
            driver.executableQuery(
                            "UNWIND range(1, 120) AS i CREATE (:T25 {name: i, day: date('2026-01-02')})")
                    .execute();

            Found all = read(queries, READ_ONLY, Map.of());
            assertThat(all.verification()).isEqualTo(Verification.DONE);
            assertThat(all.rowCount()).isEqualTo(100);
            assertThat(all.rows()).hasSize(100).startsWith(Map.of("name", 1L));

            Found one =
                    read(
                            queries,
                            "MATCH (n:T25) WHERE n.name IN $names RETURN n, collect({x: n.name, y: null}) AS xs;",
                            Map.of("names", List.of(7)));
            assertThat(one.rows()).hasSize(1);
            assertThat(one.rows().getFirst().get("n"))
                    .isEqualTo(Map.of("name", 7L, "day", "2026-01-02"));
            assertThat(one.rows().getFirst().get("xs").toString()).isEqualTo("[{x=7, y=null}]");

            // 글자 검사를 지나도 Neo4j가 쓰기나 틀린 쿼리로 보면 거절한다
            for (String query :
                    List.of(
                            "MATCH (n:T25) INSERT (:T25 {name: 0}) RETURN n",
                            "MATCH (n:T25) RETURN m",
                            "MATCH (n:T25) WHERE n.name = $missing RETURN n",
                            "MATCH (n:T25) RETURN n.name / 0")) {
                assertThatThrownBy(() -> read(queries, query, Map.of()))
                        .as(query)
                        .isInstanceOfSatisfying(
                                ApiException.class,
                                e ->
                                        assertThat(e.code())
                                                .isEqualTo(ErrorCode.GRAPH_QUERY_REJECTED));
            }
            assertThat(read(queries, "MATCH (n:T25) RETURN count(n) AS n", Map.of()).rows())
                    .containsExactly(Map.of("n", 120L));

            long start = System.nanoTime();
            Found slow =
                    read(
                            queries,
                            "MATCH (a:T25), (b:T25), (c:T25), (d:T25), (e:T25) RETURN sum(a.name * b.name + c.name * d.name + e.name)",
                            Map.of());
            assertThat(slow.verification()).isEqualTo(Verification.PENDING);
            assertThat(Duration.ofNanos(System.nanoTime() - start))
                    .isLessThan(Duration.ofSeconds(13));
            driver.executableQuery("MATCH (n:T25) DETACH DELETE n").execute();
        }
        // Neo4j의 오류 문구에는 쿼리가 들어 있다
        assertThat(output).contains("verification=DONE rows=100").doesNotContain("T25", "missing");
    }

    private static Found read(GraphQueries queries, String query, Map<String, Object> parameters) {
        return queries.read(UUID.randomUUID(), query, parameters);
    }
}
