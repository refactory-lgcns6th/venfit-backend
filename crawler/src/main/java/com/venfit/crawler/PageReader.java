package com.venfit.crawler;

import com.venfit.crawler.ReadFailure.Reason;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.IDN;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.Charset;
import java.time.Instant;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Semaphore;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.SchemePortResolver;
import org.apache.hc.client5.http.SystemDefaultDnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.DefaultHttpClientConnectionOperator;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.io.DetachedSocketFactory;
import org.apache.hc.client5.http.io.HttpClientConnectionOperator;
import org.apache.hc.client5.http.ssl.DefaultClientTlsStrategy;
import org.apache.hc.client5.http.ssl.TlsSocketStrategy;
import org.apache.hc.core5.concurrent.ComplexCancellable;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.config.RegistryBuilder;
import org.apache.hc.core5.util.Timeout;
import org.springframework.stereotype.Component;

/** 공개 웹 페이지 하나를 읽는다. 넘어갈 때마다 주소를 다시 확인하고, 쿠키와 인증 정보는 보내지도 받지도 않는다. */
@Component
class PageReader implements AutoCloseable {

    /** content는 압축을 푼 원문, text는 원문에서 뽑은 글, url은 마지막으로 읽은 주소. */
    record Page(String url, byte[] content, String text, Instant fetchedAt) {}

    static final int MAX_BYTES = 5 * 1024 * 1024;
    static final int MAX_REDIRECTS = 5;

    private static final Set<Integer> REDIRECTS = Set.of(301, 302, 303, 307, 308);
    private static final Set<Integer> PORTS = Set.of(-1, 80, 443);
    private static final Set<String> HTML = Set.of("text/html", "application/xhtml+xml");

    private final CloseableHttpClient client;

    /** 5MB 페이지 하나의 문서가 수백 MB를 쓰므로 한 번에 하나만 뽑는다. */
    final Semaphore extraction = new Semaphore(1, true);

    PageReader() {
        this(
                SystemDefaultDnsResolver.INSTANCE,
                // https는 이 소켓 위에 아래의 TLS 전략으로 암호화를 씌운다.
                proxy -> new Socket(), // nosemgrep: unencrypted-socket
                DefaultClientTlsStrategy.createDefault());
    }

    PageReader(DnsResolver names, DetachedSocketFactory sockets, TlsSocketStrategy tls) {
        var connections =
                new PoolingHttpClientConnectionManagerBuilder() {
                    @Override
                    protected HttpClientConnectionOperator createConnectionOperator(
                            SchemePortResolver ports,
                            DnsResolver resolver,
                            TlsSocketStrategy https) {
                        return new DefaultHttpClientConnectionOperator(
                                proxy -> open(sockets, proxy),
                                ports,
                                resolver,
                                RegistryBuilder.<TlsSocketStrategy>create()
                                        .register("https", https)
                                        .build());
                    }
                };
        client =
                HttpClients.custom()
                        .setConnectionManager(
                                connections
                                        .setDnsResolver(new PublicAddresses(names))
                                        .setTlsSocketStrategy(tls)
                                        .setMaxConnPerRoute(FetchLimit.MAX_ACTIVE)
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

    /** 주소마다 불린다. 취소가 소켓을 닫아도 HttpClient는 다음 주소로 넘어가므로 여기서 멈춘다. */
    private static Socket open(DetachedSocketFactory sockets, Proxy proxy) throws IOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException();
        }
        return sockets.create(proxy);
    }

    Page read(URI at, ComplexCancellable connection) {
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            var request = new HttpGet(at);
            request.setHeader("Accept", "text/html,application/xhtml+xml,text/plain");
            request.setHeader("Accept-Language", "ko,en");
            connection.setDependency(request);
            try {
                if (connection.isCancelled()) {
                    throw new ReadFailure(Reason.TIMEOUT);
                }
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

    static URI allowed(URI base, String url) {
        try {
            URI location = new URI(url.strip());
            URI uri =
                    location.getScheme() == null
                                    && location.getRawAuthority() == null
                                    && location.getRawPath().isEmpty()
                                    && location.getRawQuery() != null
                            ? new URI(base.toASCIIString().split("[?#]", 2)[0] + location)
                            : base.resolve(location);
            String scheme = String.valueOf(uri.getScheme()).toLowerCase(Locale.ROOT);
            String authority = uri.getRawAuthority();
            if (!Set.of("http", "https").contains(scheme)
                    || authority == null
                    || authority.contains("@")) {
                throw new ReadFailure(Reason.URL_NOT_ALLOWED);
            }
            if (uri.getHost() == null && authority.codePoints().anyMatch(c -> c > 127)) {
                int colon = authority.indexOf(':');
                String name = colon < 0 ? authority : authority.substring(0, colon);
                String port = colon < 0 ? "" : authority.substring(colon);
                uri =
                        new URI(
                                scheme
                                        + "://"
                                        + IDN.toASCII(name, IDN.USE_STD3_ASCII_RULES)
                                        + port
                                        + uri.getRawPath()
                                        + (uri.getRawQuery() == null
                                                ? ""
                                                : "?" + uri.getRawQuery()));
            }
            if (uri.getHost() == null || !PORTS.contains(uri.getPort())) {
                throw new ReadFailure(Reason.URL_NOT_ALLOWED);
            }
            // # 뒤를 떼고 한글 경로는 %로 바꾼다
            return new URI(uri.toASCIIString().split("#", 2)[0]);
        } catch (URISyntaxException | IllegalArgumentException e) {
            throw new ReadFailure(Reason.URL_NOT_ALLOWED);
        }
    }

    private Page page(URI at, HttpEntity body) throws IOException {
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
                text(content, HTML.contains(mime), type.getCharset()),
                Instant.now());
    }

    private String text(byte[] content, boolean html, Charset charset) {
        try {
            extraction.acquire(); // 시간이 다 되면 PageReads가 인터럽트한다
        } catch (InterruptedException e) {
            throw new ReadFailure(Reason.TIMEOUT);
        }
        try {
            return PageText.of(content, html, charset);
        } finally {
            extraction.release();
        }
    }

    @Override
    public void close() throws IOException {
        client.close();
    }
}
