package com.venfit.crawler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

class SearchControllerTests {

    private static final String KEY = "fake-test-secret";
    private static final String REQUEST = "{\"query\":\"볼 밸브\"}";
    private static final String EMPTY = "{\"results\":[]}";

    private final JsonMapper json = new JsonMapper();
    private final AtomicInteger calls = new AtomicInteger();
    private HttpServer server;
    private String url;
    private final ExecutorService threads = Executors.newCachedThreadPool();
    private TavilySearch tavily;
    private MockMvc mvc;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(threads);
        server.start();
        url = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() throws IOException {
        if (tavily != null) {
            tavily.shutdown();
        }
        if (server != null) {
            server.stop(0);
        }
        threads.shutdownNow();
    }

    @Test
    void requestsTavilyAndReturnsOnlyUsableResults() throws Exception {
        var authorization = new AtomicReference<String>();
        var verb = new AtomicReference<String>();
        var type = new AtomicReference<String>();
        var actualBody = new AtomicReference<String>();
        replyWith(exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            type.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            verb.set(exchange.getRequestMethod());
            actualBody.set(
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            reply(
                    exchange,
                    200,
                    """
                    {"results":[
                      {"url":"https://a.com/item","title":"밸브","content":"요약"},
                      {"url":"http://sub.a.com/item","title":" "},
                      {"url":"https://부품.한국/item","content":""},
                      {"url":"https://sub.xn--or3b643b.xn--3e0b707e/item"},
                      {"url":"https://evil-a.com"},
                      {"url":"https://a.com.example"},
                      {"url":"https://a.com@evil.example"},
                      {"url":"https:///a.com"},
                      {"url":"ftp://a.com"},
                      {"title":"주소 없음"}
                    ]}
                    """);
        });
        start(KEY, "south korea", Duration.ofSeconds(5));

        search(
                        """
                        {"query":"볼 밸브","domainHints":["A.COM.","부품.한국"]}
                        """)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.results.length()").value(4))
                .andExpect(jsonPath("$.data.results[0].url").value("https://a.com/item"))
                .andExpect(jsonPath("$.data.results[0].title").value("밸브"))
                .andExpect(jsonPath("$.data.results[0].snippet").value("요약"))
                .andExpect(jsonPath("$.data.results[1].url").value("http://sub.a.com/item"))
                .andExpect(jsonPath("$.data.results[1].title").doesNotHaveJsonPath())
                .andExpect(jsonPath("$.data.results[1].snippet").value(""))
                .andExpect(jsonPath("$.data.results[2].url").value("https://부품.한국/item"))
                .andExpect(jsonPath("$.data.results[2].snippet").value(""))
                .andExpect(
                        jsonPath("$.data.results[3].url")
                                .value("https://sub.xn--or3b643b.xn--3e0b707e/item"));

        assertThat(calls.get()).isEqualTo(1);
        assertThat(authorization.get()).isEqualTo("Bearer " + KEY);
        assertThat(verb.get()).isEqualTo("POST");
        assertThat(type.get()).startsWith("application/json");
        assertThat(json.readTree(actualBody.get()))
                .isEqualTo(
                        json.readTree(
                                """
                                {"query":"볼 밸브","max_results":10,"search_depth":"basic",
                                 "country":"south korea","include_domains":["a.com","xn--or3b643b.xn--3e0b707e"]}
                                """));
    }

    @Test
    void addressesThatJavaUriCannotReadAreKept() throws Exception {
        var usable =
                List.of(
                        "https://a.com/list?f=a|b",
                        "https://a.com/p[1].html",
                        "https://a.com/제품 소개",
                        "https://a.com/x?q=100%",
                        "HTTP://한글회사.한국:8080",
                        "http://[2001:db8::1]/a");
        var unusable =
                List.of(
                        "https://a b.com/",
                        "https://id:pw@a.com/",
                        "https://[1:2]/",
                        "https://a.com:65536/",
                        "https://a..com/");
        var results =
                Stream.concat(usable.stream(), unusable.stream())
                        .map(address -> Map.of("url", address))
                        .toList();
        replyWith(exchange ->
                reply(exchange, 200, json.writeValueAsString(Map.of("results", results))));
        start(KEY, "", Duration.ofSeconds(5));

        search(REQUEST)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.results[*].url").value(equalTo(usable)));
    }

    @Test
    void everyActiveSearchGetsItsOwnConnection() throws Exception {
        var together = new CountDownLatch(FetchLimit.MAX_ACTIVE);
        replyWith(exchange -> {
            together.countDown();
            try {
                // 8건이 함께 도착해야만 답한다
                boolean all = together.await(3, TimeUnit.SECONDS);
                reply(exchange, all ? 200 : 500, EMPTY);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        start(KEY, "", Duration.ofSeconds(5));
        var searches = new ArrayList<Future<Integer>>();
        for (int i = 0; i < FetchLimit.MAX_ACTIVE; i++) {
            searches.add(
                    threads.submit(() -> search(REQUEST).andReturn().getResponse().getStatus()));
        }
        for (var search : searches) {
            assertThat(search.get(10, TimeUnit.SECONDS)).isEqualTo(200);
        }
    }

    @Test
    void emptyResultsAndOptionalParameters() throws Exception {
        var actualBody = new AtomicReference<String>();
        replyWith(exchange -> {
            actualBody.set(
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            reply(exchange, 200, EMPTY);
        });
        start(KEY, " ", Duration.ofSeconds(5));

        for (String query :
                new String[] {
                    REQUEST, "{\"query\":\"" + "가".repeat(200) + "\",\"domainHints\":[]}"
                }) {
            search(query)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.results").isEmpty());
            var body = json.readTree(actualBody.get());
            assertThat(body.has("country")).isFalse();
            assertThat(body.has("include_domains")).isFalse();
        }
    }

    @Test
    void validatesTheActualFieldsBeforeCallingTavily() throws Exception {
        replyWith(exchange -> reply(exchange, 200, EMPTY));
        start(KEY, "", Duration.ofSeconds(5));
        for (String body :
                new String[] {
                    "",
                    "{",
                    "{}",
                    "{\"query\":42}",
                    "{\"query\":\" \"}",
                    "{\"query\":\"" + "가".repeat(201) + "\"}"
                }) {
            invalid(body).andExpect(jsonPath("$.error.details[0]").value("query"));
        }
        for (String hints :
                new String[] {
                    "\"a.com\"",
                    "[null]",
                    "[42]",
                    "[\"\"]",
                    "[\"https://a.com\"]",
                    "[\"a..com\"]",
                    "[\"a.com:443\"]"
                }) {
            invalid("{\"query\":\"볼 밸브\",\"domainHints\":" + hints + "}")
                    .andExpect(jsonPath("$.error.details[0]").value("domainHints"));
        }
        invalid("{\"query\":\"\",\"domainHints\":[\".\"]}")
                .andExpect(jsonPath("$.error.details[0]").value("query"))
                .andExpect(jsonPath("$.error.details[1]").value("domainHints"));
        assertThat(calls.get()).isZero();
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 401, 429, 500, 503})
    void upstreamErrorsAreUnavailableAndAreNotRetried(int status) throws Exception {
        replyWith(exchange -> reply(exchange, status, "upstream details " + KEY));
        start(KEY, "", Duration.ofSeconds(5));
        unavailable();
        assertThat(calls.get()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "{}", "{\"results\":null}", "{\"results\":{}}", EMPTY + " {}"})
    void invalidResponsesAreUnavailable(String body) throws Exception {
        replyWith(exchange -> reply(exchange, 200, body));
        start(KEY, "", Duration.ofSeconds(5));
        unavailable();
    }

    @Test
    void oversizedResponseIsUnavailable() throws Exception {
        replyWith(exchange -> reply(exchange, 200, EMPTY + " ".repeat(TavilySearch.MAX_BYTES)));
        start(KEY, "", Duration.ofSeconds(5));
        unavailable();
    }

    @Test
    void doesNotFollowRedirect() throws Exception {
        var redirected = new AtomicInteger();
        server.createContext(
                "/redirected",
                exchange -> {
                    redirected.incrementAndGet();
                    reply(exchange, 200, EMPTY);
                });
        replyWith(exchange -> {
            exchange.getResponseHeaders().set("Location", url + "/redirected");
            reply(exchange, 307, "");
        });
        start(KEY, "", Duration.ofSeconds(5));
        unavailable();
        assertThat(calls.get()).isEqualTo(1);
        assertThat(redirected.get()).isZero();
    }

    @Test
    void closedConnectionIsUnavailableWithoutRetry() throws Exception {
        replyWith(HttpExchange::close);
        start(KEY, "", Duration.ofSeconds(5));
        unavailable();
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void refusedConnectionIsUnavailable() throws Exception {
        server.stop(0);
        server = null;
        start(KEY, "", Duration.ofSeconds(5));
        unavailable();
    }

    @Test
    void missingKeyDoesNotCallTavily() throws Exception {
        replyWith(exchange -> reply(exchange, 200, EMPTY));
        start(" ", "south korea", Duration.ofSeconds(5));
        unavailable();
        assertThat(calls.get()).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deadlineCutsOffSlowHeadersOrTricklingBody(boolean trickle) throws Exception {
        var release = new CountDownLatch(1);
        var disconnected = new CountDownLatch(1);
        replyWith(exchange -> {
            try {
                if (!trickle) {
                    release.await(5, TimeUnit.SECONDS);
                    return;
                }
                exchange.sendResponseHeaders(200, 0);
                byte[] spaces = " ".repeat(1024).getBytes(StandardCharsets.UTF_8);
                while (!release.await(50, TimeUnit.MILLISECONDS)) {
                    exchange.getResponseBody().write(spaces);
                    exchange.getResponseBody().flush();
                }
            } catch (IOException e) {
                disconnected.countDown();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        start(KEY, "", Duration.ofSeconds(1));
        try {
            assertTimeout(Duration.ofSeconds(3), this::unavailable);
            assertThat(calls.get()).isEqualTo(1);
            if (trickle) {
                assertThat(disconnected.await(2, TimeUnit.SECONDS)).isTrue();
            }
        } finally {
            release.countDown();
        }
    }

    private void start(String key, String country, Duration budget) {
        tavily = new TavilySearch(json, url + "/", key, country);
        mvc =
                MockMvcBuilders.standaloneSetup(new SearchController(tavily))
                        .setControllerAdvice(new ApiErrors())
                        .addFilters(
                                new TraceFilter(),
                                new FetchLimit((request, response, handler, e) -> null, budget))
                        .build();
    }

    private ResultActions search(String body) throws Exception {
        return mvc.perform(
                post("/crawler/v1/search").contentType("application/json").content(body));
    }

    private ResultActions invalid(String body) throws Exception {
        return search(body)
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
    }

    private void unavailable() throws Exception {
        search(REQUEST)
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("POLICY_UNAVAILABLE"))
                .andExpect(jsonPath("$.error.details").isEmpty())
                .andExpect(result ->
                        assertThat(result.getResponse().getContentAsString())
                                .doesNotContain(KEY, "upstream details"));
    }

    private void replyWith(HttpHandler handler) {
        server.createContext(
                "/search",
                exchange -> {
                    try (exchange) {
                        calls.incrementAndGet();
                        handler.handle(exchange);
                    }
                });
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
