package com.venfit.crawler;

import com.venfit.crawler.ReadFailure.Reason;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.SystemDefaultDnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.util.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** 공개 웹 페이지 하나를 읽는다. 넘어갈 때마다 주소를 다시 확인하고, 쿠키와 인증 정보는 보내지도 받지도 않는다. */
@Component
class PageReader implements AutoCloseable {

    /** content는 압축을 푼 원문, text는 원문에서 뽑은 글, url은 마지막으로 읽은 주소. */
    record Page(String url, byte[] content, String text, Instant fetchedAt) {}

    static final int MAX_BYTES = 5 * 1024 * 1024;
    static final int MAX_REDIRECTS = 5;

    /** 동시에 읽는 페이지 수. 원문과 글을 메모리에 두므로 묶어 둔다. */
    private static final int READERS = 8;

    private static final Set<Integer> REDIRECTS = Set.of(301, 302, 303, 307, 308);
    private static final Set<Integer> PORTS = Set.of(-1, 80, 443);
    private static final Set<String> HTML = Set.of("text/html", "application/xhtml+xml");

    private static final Logger log = LoggerFactory.getLogger(PageReader.class);

    private final ExecutorService readers = Executors.newFixedThreadPool(READERS);
    private final CloseableHttpClient client;
    private final Duration limit;

    @Autowired
    PageReader() {
        this(
                SystemDefaultDnsResolver.INSTANCE,
                PoolingHttpClientConnectionManagerBuilder.create(),
                Duration.ofSeconds(20));
    }

    PageReader(
            DnsResolver names,
            PoolingHttpClientConnectionManagerBuilder connections,
            Duration limit) {
        this.limit = limit;
        client =
                HttpClients.custom()
                        .setConnectionManager(
                                connections
                                        .setDnsResolver(new PublicAddresses(names))
                                        .setMaxConnPerRoute(READERS)
                                        .setDefaultConnectionConfig(
                                                ConnectionConfig.custom()
                                                        .setConnectTimeout(Timeout.ofSeconds(3))
                                                        .setSocketTimeout(Timeout.ofSeconds(10))
                                                        .build())
                                        .build())
                        .setDefaultRequestConfig(
                                RequestConfig.custom().setProtocolUpgradeEnabled(false).build())
                        .setUserAgent("venfit-crawler")
                        // 남은 연결을 다시 쓰면 이름을 다시 확인하지 않으므로 읽을 때마다 새로 연결한다
                        .setConnectionReuseStrategy((request, response, context) -> false)
                        .disableRedirectHandling()
                        .disableAutomaticRetries()
                        .disableCookieManagement()
                        .disableAuthCaching()
                        .build();
    }

    Page read(String url) {
        var current = new AtomicReference<HttpGet>();
        String result = "OK";
        // 한 바이트씩 늦게 주는 사이트와 늦은 이름 풀이까지 전체 시간으로 끊는다
        Future<Page> page = readers.submit(() -> follow(url, current));
        try {
            return page.get(limit.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            result = e.getCause() instanceof ReadFailure f ? f.reason.name() : "ERROR";
            throw e.getCause() instanceof ReadFailure f
                    ? f
                    : new IllegalStateException(e.getCause());
        } catch (TimeoutException e) {
            result = Reason.TIMEOUT.name();
            throw new ReadFailure(Reason.TIMEOUT);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            result = Reason.TIMEOUT.name();
            throw new ReadFailure(Reason.TIMEOUT);
        } finally {
            page.cancel(true);
            HttpGet last = current.get();
            if (last != null) {
                last.cancel();
            }
            log.info("웹 페이지 읽기: host={}, result={}", host(last), result);
        }
    }

    private static String host(HttpGet request) {
        return request == null ? "-" : request.getAuthority().getHostName();
    }

    private Page follow(String url, AtomicReference<HttpGet> current) {
        URI at = allowed(URI.create(""), url);
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            var request = new HttpGet(at);
            request.setHeader("Accept", "text/html,application/xhtml+xml,text/plain");
            request.setHeader("Accept-Language", "ko,en");
            current.set(request);
            if (Thread.currentThread().isInterrupted()) {
                throw new ReadFailure(Reason.TIMEOUT);
            }
            try {
                ClassicHttpResponse response = client.executeOpen(null, request, null);
                int status = response.getCode();
                if (REDIRECTS.contains(status) && response.containsHeader("Location")) {
                    at = allowed(at, response.getFirstHeader("Location").getValue());
                    continue;
                }
                if (status == 404 || status == 410) {
                    throw new ReadFailure(Reason.PAGE_NOT_FOUND);
                }
                if (status != 200) {
                    throw new ReadFailure(Reason.SITE_ERROR);
                }
                return page(at, response.getEntity());
            } catch (PublicAddresses.Blocked e) {
                throw new ReadFailure(Reason.ADDRESS_BLOCKED);
            } catch (SocketTimeoutException e) {
                throw new ReadFailure(Reason.TIMEOUT);
            } catch (IOException e) {
                throw new ReadFailure(Reason.CONNECTION_FAILED);
            } finally {
                request.cancel(); // 남은 본문을 받지 않고 연결을 끊는다
            }
        }
        throw new ReadFailure(Reason.TOO_MANY_REDIRECTS);
    }

    private static URI allowed(URI base, String url) {
        try {
            URI uri = base.resolve(new URI(url.strip()));
            String scheme = String.valueOf(uri.getScheme()).toLowerCase(Locale.ROOT);
            if (!Set.of("http", "https").contains(scheme)
                    || uri.getHost() == null
                    || uri.getRawAuthority().contains("@")
                    || !PORTS.contains(uri.getPort())) {
                throw new ReadFailure(Reason.URL_NOT_ALLOWED);
            }
            // # 뒤를 떼고 한글 경로는 %로 바꾼다
            return new URI(uri.toASCIIString().split("#", 2)[0]);
        } catch (URISyntaxException e) {
            throw new ReadFailure(Reason.URL_NOT_ALLOWED);
        }
    }

    private static Page page(URI at, HttpEntity body) throws IOException {
        ContentType type = body == null ? null : ContentType.parseLenient(body.getContentType());
        String mime = type == null ? "" : type.getMimeType().toLowerCase(Locale.ROOT);
        if (!HTML.contains(mime) && !mime.equals("text/plain")) {
            throw new ReadFailure(Reason.UNSUPPORTED_TYPE);
        }
        // Content-Length를 믿지 않고 압축을 푼 크기로 센다
        byte[] content = body.getContent().readNBytes(MAX_BYTES + 1);
        if (content.length > MAX_BYTES) {
            throw new ReadFailure(Reason.TOO_LARGE);
        }
        return new Page(
                at.toString(),
                content,
                PageText.of(content, HTML.contains(mime), type.getCharset()),
                Instant.now());
    }

    @Override
    public void close() throws IOException {
        readers.shutdownNow();
        client.close();
    }
}
