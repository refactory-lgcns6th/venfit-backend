package com.venfit.crawler;

import static com.venfit.crawler.ReadFailure.Reason.SEARCH_FAILED;

import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.IDN;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
class TavilySearch {

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Hit(String url, String title, String snippet) {}

    record Results(List<Hit> results) {}

    static final int MAX_BYTES = 1024 * 1024;
    // java.net.URI는 공백이나 |가 든 정상 주소를 읽지 못해 백엔드(WebSearches)와 같은 식으로 호스트와 포트만 확인한다
    private static final Pattern ADDRESS =
            Pattern.compile(
                    "https?://([\\p{L}\\p{M}\\p{N}._-]+|\\[[0-9a-f:.]+])(?::(\\d{0,5}))?(?:[/?#].*)?",
                    Pattern.CASE_INSENSITIVE);
    private static final Logger log = LoggerFactory.getLogger(TavilySearch.class);

    private final JsonMapper json;
    private final String endpoint;
    private final String key;
    private final String country;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final CloseableHttpClient client =
            HttpClients.custom()
                    .setConnectionManager(
                            PoolingHttpClientConnectionManagerBuilder.create()
                                    .setMaxConnPerRoute(FetchLimit.MAX_ACTIVE)
                                    .build())
                    .setDefaultRequestConfig(
                            RequestConfig.custom().setAuthenticationEnabled(false).build())
                    .disableRedirectHandling()
                    .disableAutomaticRetries()
                    .disableCookieManagement()
                    .build();

    TavilySearch(
            JsonMapper json,
            @Value("${TAVILY_URL:https://api.tavily.com}") String baseUrl,
            @Value("${TAVILY_API_KEY:}") String key,
            @Value("${TAVILY_COUNTRY:south korea}") String country) {
        this.json = json;
        this.endpoint = baseUrl.replaceFirst("/+$", "") + "/search";
        this.key = key;
        this.country = country;
    }

    Results search(String query, List<String> domains, FetchLimit.Slot slot) {
        try {
            if (key.isBlank() || slot.remainingNanos() <= 0) {
                throw new ReadFailure(SEARCH_FAILED);
            }
            var request = new HttpPost(endpoint);
            List<Hit> hits = await(request, query, domains, slot);
            log.info("웹 검색 result=OK count={}", hits.size());
            return new Results(hits);
        } catch (ReadFailure | IllegalArgumentException e) {
            log.warn("웹 검색 result=POLICY_UNAVAILABLE count=0");
            throw new ReadFailure(SEARCH_FAILED);
        }
    }

    private List<Hit> await(
            HttpPost request, String query, List<String> domains, FetchLimit.Slot slot) {
        var task =
                new FutureTask<>(() -> send(request, query, domains)) {
                    @Override
                    public void run() {
                        try {
                            super.run();
                        } finally {
                            // 취소된 작업에서도 연결 처리가 끝난 뒤 요청 자리를 돌려준다.
                            slot.release();
                        }
                    }
                };
        slot.retain();
        try {
            workers.execute(task);
        } catch (RejectedExecutionException e) {
            slot.release();
            throw new ReadFailure(SEARCH_FAILED);
        }
        try {
            List<Hit> hits = task.get(slot.remainingNanos(), TimeUnit.NANOSECONDS);
            if (slot.remainingNanos() <= 0) {
                throw new ReadFailure(SEARCH_FAILED);
            }
            return hits;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ReadFailure(SEARCH_FAILED);
        } catch (ExecutionException | TimeoutException e) {
            throw new ReadFailure(SEARCH_FAILED);
        } finally {
            task.cancel(true);
            request.cancel();
        }
    }

    private List<Hit> send(HttpPost request, String query, List<String> domains)
            throws IOException {
        var body = json.createObjectNode();
        body.put("query", query);
        body.put("max_results", 10);
        body.put("search_depth", "basic");
        if (!country.isBlank()) {
            body.put("country", country);
        }
        if (!domains.isEmpty()) {
            var included = body.putArray("include_domains");
            domains.forEach(included::add);
        }
        request.setHeader("Authorization", "Bearer " + key);
        request.setEntity(
                new StringEntity(json.writeValueAsString(body), ContentType.APPLICATION_JSON));
        try {
            var response = client.executeOpen(null, request, null);
            var entity = response.getEntity();
            if (response.getCode() != 200 || entity == null) {
                throw new ReadFailure(SEARCH_FAILED);
            }
            byte[] bytes = entity.getContent().readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) {
                throw new ReadFailure(SEARCH_FAILED);
            }
            JsonNode results =
                    json.reader()
                            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                            .readTree(bytes)
                            .path("results");
            if (!results.isArray()) {
                throw new ReadFailure(SEARCH_FAILED);
            }
            var hits = new ArrayList<Hit>();
            for (JsonNode result : results) {
                String url = result.path("url").stringValue(null);
                String host = host(url);
                if (host == null
                        || (!domains.isEmpty()
                                && domains.stream()
                                        .noneMatch(domain ->
                                                host.equals(domain)
                                                        || host.endsWith("." + domain)))) {
                    continue;
                }
                String title = result.path("title").stringValue(null);
                String snippet = result.path("content").stringValue(null);
                hits.add(
                        new Hit(
                                url,
                                title == null || title.isBlank() ? null : title,
                                snippet == null ? "" : snippet));
            }
            return hits;
        } finally {
            request.cancel();
        }
    }

    static String asciiDomain(String host) {
        if (host == null || host.length() > 1000) {
            return null;
        }
        try {
            String ascii = IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
            if (ascii.endsWith(".")) {
                ascii = ascii.substring(0, ascii.length() - 1);
            }
            return ascii.isEmpty() || ascii.length() > 253 ? null : ascii;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** 쓸 수 없는 주소면 null. */
    private static String host(String url) {
        var address = ADDRESS.matcher(url == null ? "" : url);
        if (!address.matches()) {
            return null;
        }
        String host = address.group(1);
        String port = address.group(2);
        if (port != null && !port.isEmpty() && Integer.parseInt(port) > 65535) {
            return null;
        }
        try {
            return host.startsWith("[")
                    ? URI.create("http://" + host).getHost()
                    : asciiDomain(host);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    @PreDestroy
    void shutdown() throws IOException {
        workers.shutdown();
        client.close();
    }
}
