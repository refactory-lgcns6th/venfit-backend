package com.venfit.crawler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import com.venfit.crawler.ReadFailure.Reason;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.ssl.DefaultClientTlsStrategy;
import org.apache.hc.core5.concurrent.ComplexCancellable;
import org.jsoup.Jsoup;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** 이름 풀이와 소켓만 가짜다. 공개 주소로 가는 연결을 이 노트북의 서버로 돌리고, 연결하려던 주소를 적어 둔다. */
@Timeout(30)
class PageReaderTests {

    static final String PUBLIC = "93.184.215.14";

    final Map<String, ArrayDeque<String>> dns = new ConcurrentHashMap<>();
    final List<String> connected = new CopyOnWriteArrayList<>();
    final List<HttpExchange> requests = new CopyOnWriteArrayList<>();
    final ExecutorService threads = Executors.newCachedThreadPool();

    @TempDir Path dir;

    HttpServer site;
    PageReader pages;

    @BeforeEach
    void start() throws Exception {
        site = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        site.setExecutor(threads);
        site.start();
        names("shop.example", PUBLIC);
        pages = reader(site, null);
    }

    @AfterEach
    void stop() throws Exception {
        pages.close();
        site.stop(0);
        threads.shutdownNow();
    }

    @Test
    void readsTheTextAndKeepsTheOriginal() {
        String html =
                "<html><head><title>부품</title><script>var a = 1;</script></head>"
                        + "<body><!-- 숨김 --><p>알루미나 &amp; 핀</p><table><tr><td>φ6</td><td>99.5%</td></tr></table></body></html>";
        serve("/p", "text/html; charset=utf-8", html.getBytes(StandardCharsets.UTF_8));
        PageReader.Page page = read(pages, "http://shop.example/p?q=secret-query#part");
        assertThat(page.text()).isEqualTo("부품\n알루미나 & 핀\nφ6\t99.5%");
        assertThat(page.content()).isEqualTo(html.getBytes(StandardCharsets.UTF_8));
        assertThat(page.url()).isEqualTo("http://shop.example/p?q=secret-query");
        assertThat(connected).containsExactly(PUBLIC + ":80");
    }

    @Test
    void keepsLinesAndColumnsWithoutSourceIndentation() {
        String html =
                """
                <h1>규격</h1>
                <ul><li>알루미나
                    <a>핀</a><span>99.5%</span><br><br>연마</li><li>세라믹</li></ul>
                <p>   </p>
                <table>
                    <tr><th>재질</th><td> SUS304L  </td></tr>
                    <tr><td>호칭</td><td>DN25</td></tr>
                </table>
                <p>가<script>ignored()</script>나<style>body{}</style>다<!-- 주석 --><a>라</a><span>마</span><button>바</button>사</p>
                <pre>치수  10
                 mm</pre>
                """;
        assertThat(PageText.of(html.getBytes(StandardCharsets.UTF_8), true, null))
                .isEqualTo(
                        "규격\n알루미나 핀99.5%\n연마\n세라믹\n재질\tSUS304L\n호칭\tDN25\n가 나 다라마 바 사\n치수  10\n mm");
    }

    @Test
    void keepsEmptyCellsAndFitsNestedTablesOnTheirOuterRow() {
        String html =
                """
                <table>
                  <tr><td></td><td>
                    <p>가</p><div>나<br>다</div>
                    <table><tr><td>라</td><td>마</td></tr><tr><td>바</td></tr></table>
                  </td><td> </td><td>사</td><td></td></tr>
                  <tr><td></td><td></td></tr>
                  <tr><td>아</td><td></td></tr>
                </table>
                """;
        assertThat(PageText.of(html.getBytes(StandardCharsets.UTF_8), true, null))
                .isEqualTo("\t가 나 다 라 마 바\t\t사\t\n\t\n아\t");
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "<a href='/p'><div>재질</div>SUS304</a><span>10 mm</span> | 재질\\nSUS304 10 mm",
                "<table><tr><td><a><div>호칭</div>DN25</a><span>10 MPa</span></td></tr></table> | 호칭 DN25 10 MPa",
                "<span><section>A</section><div>B</div>C</span>D | A\\nB\\nC D",
                "<x-spec><div>A</div>B</x-spec><em>C</em> | A\\nB C",
                "<a><div>A</div>B</a><p>C</p> | A\\nB\\nC",
                "<a><div>A</div>B</a><!-- note -->C | A\\nBC",
                "<a><span><div>A</div>B</span></a>C | A\\nBC",
                "<a>A<br>B</a><span>C</span> | A\\nBC",
                "<a>A</a><span>B</span> | AB"
            })
    void keepsJsoupWordBoundariesAroundInlineElements(String html, String expected) {
        String text = PageText.of(html.getBytes(StandardCharsets.UTF_8), true, null);
        assertThat(text).isEqualTo(expected.replace("\\n", "\n"));
        assertThat(text.replace('\n', ' ')).isEqualTo(Jsoup.parse(html).text());
    }

    @Test
    void readsDeeplyNestedBlocks() {
        String html = "<div>".repeat(30_000) + "안쪽<br>다음" + "</div>".repeat(30_000);
        assertThat(PageText.of(html.getBytes(StandardCharsets.UTF_8), true, null))
                .isEqualTo("안쪽\n다음");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "file:///etc/passwd",
                "ftp://shop.example/a",
                "jar:http://shop.example/a!/b",
                "//shop.example/a",
                "/a",
                "",
                "http://",
                "http://user@shop.example/",
                "http://user:pw@shop.example/",
                "http://@shop.example/",
                "http://shop.example:8080/",
                "http://bücher.example:8080/",
                "http://user@bücher.example/",
                "https://shop.example:22/",
                "http://shop.example:0/",
                "http://127.1/",
                "http://shop.example\\@10.0.0.1/",
                "http://shop.example/a b"
            })
    void refusesOtherSchemesPortsAndUserInfo(String url) {
        assertThat(failure(url)).isEqualTo(Reason.URL_NOT_ALLOWED);
        assertThat(connected).isEmpty();
    }

    /** 숫자 주소는 실제 이름 풀이를 거쳐 다른 표기(10진수)까지 본다. */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "http://127.0.0.1/",
                "http://2130706433/",
                "http://169.254.169.254/latest/meta-data/",
                "http://[::1]/",
                "http://[::ffff:10.0.0.1]/",
                "https://[fd00:ec2::254]/"
            })
    void refusesInternalAddresses(String url) {
        assertThat(failure(url)).isEqualTo(Reason.ADDRESS_BLOCKED);
        assertThat(connected).isEmpty();
    }

    @Test
    void refusesANameWithBothPublicAndInternalAddresses() {
        names("mixed.example", PUBLIC + ",10.0.0.5");
        assertThat(failure("http://mixed.example/")).isEqualTo(Reason.ADDRESS_BLOCKED);
        assertThat(connected).isEmpty();
    }

    /** 앞의 몇 개로만 연결하지만 뒤에 있는 내부 주소도 확인한다. */
    @Test
    void refusesAnInternalAddressBehindManyPublicOnes() {
        names("many.example", (PUBLIC + ",").repeat(20) + "10.0.0.5");
        assertThat(failure("http://many.example/")).isEqualTo(Reason.ADDRESS_BLOCKED);
        assertThat(connected).isEmpty();
    }

    /** 확인할 때 한 번만 풀고 그 주소로 연결한다. 두 번째부터 내부 주소를 주는 이름도 내부로 가지 않는다. */
    @Test
    void connectsToTheCheckedAddressEvenIfTheNameChanges() {
        names("rebind.example", PUBLIC, "127.0.0.1");
        serve("/a", "text/plain", "ok".getBytes(StandardCharsets.UTF_8));
        assertThat(read(pages, "http://rebind.example/a").text()).isEqualTo("ok");
        assertThat(connected).containsExactly(PUBLIC + ":80");
        assertThat(failure("http://rebind.example/a")).isEqualTo(Reason.ADDRESS_BLOCKED);
        assertThat(connected).hasSize(1);
    }

    @ParameterizedTest
    @CsvSource({
        "http://10.0.0.1/, ADDRESS_BLOCKED",
        "http://inside.example/, ADDRESS_BLOCKED",
        "//169.254.169.254/latest, ADDRESS_BLOCKED",
        "http://shop.example:8080/, URL_NOT_ALLOWED",
        "file:///etc/passwd, URL_NOT_ALLOWED",
        "http://user@shop.example/, URL_NOT_ALLOWED",
        "http://bad host/, URL_NOT_ALLOWED"
    })
    void checksEveryRedirect(String location, Reason reason) {
        names("inside.example", "192.168.0.10");
        redirect("/go", location);
        assertThat(failure("http://shop.example/go")).isEqualTo(reason);
        assertThat(connected).containsExactly(PUBLIC + ":80");
    }

    @Test
    void preservesThePathForAQueryOnlyRedirect() {
        site.createContext(
                "/catalog/item",
                x -> {
                    if ("version=1".equals(x.getRequestURI().getRawQuery())) {
                        x.getResponseHeaders().add("Location", "?version=2");
                        answer(x, 302, "text/plain", new byte[0]);
                    } else {
                        answer(x, 200, "text/plain", new byte[] {'a'});
                    }
                });
        assertThat(read(pages, "http://shop.example/catalog/item?version=1").url())
                .isEqualTo("http://shop.example/catalog/item?version=2");
        assertThat(connected).hasSize(2);
    }

    @Test
    void connectsUsingTheNormalizedDomain() {
        names("xn--bcher-kva.example", PUBLIC);
        serve("/catalog", "text/plain", new byte[] {'a'});
        assertThat(read(pages, "http://bücher.example/catalog").url())
                .isEqualTo("http://xn--bcher-kva.example/catalog");
        assertThat(connected).containsExactly(PUBLIC + ":80");
        assertThat(requests.getFirst().getRequestHeaders().getFirst("Host"))
                .isEqualTo("xn--bcher-kva.example");
    }

    @Test
    void checksAddressesOfTheNormalizedDomain() {
        names("xn--bcher-kva.example", PUBLIC + ",10.0.0.5");
        assertThat(failure("http://bücher.example/")).isEqualTo(Reason.ADDRESS_BLOCKED);
        assertThat(connected).isEmpty();
    }

    /** 이름이 그대로여도 넘어간 뒤 다시 풀어 확인한다. */
    @Test
    void checksTheSameNameAgainAfterARedirect() {
        names("rebind.example", PUBLIC, "10.0.0.1");
        redirect("/go", "/next");
        assertThat(failure("http://rebind.example/go")).isEqualTo(Reason.ADDRESS_BLOCKED);
        assertThat(connected).hasSize(1);
    }

    @Test
    void followsAFewRedirectsWithoutCookies() {
        for (int i = 1; i <= 6; i++) {
            redirect("/r" + i, i == 6 ? "/end" : "/r" + (i + 1));
        }
        serve("/end", "text/plain", "끝".getBytes(StandardCharsets.UTF_8));
        assertThat(read(pages, "http://shop.example/r2").url())
                .isEqualTo("http://shop.example/end");
        assertThat(requests).hasSize(6);
        assertThat(failure("http://shop.example/r1")).isEqualTo(Reason.TOO_MANY_REDIRECTS);
        assertThat(requests)
                .allSatisfy(x ->
                        assertThat(x.getRequestHeaders())
                                .doesNotContainKeys(
                                        "Cookie", "Authorization", "Upgrade", "Referer"));
    }

    @Test
    void acceptsAPageOfExactlyTheLimit() {
        serve("/max", "text/plain", new byte[PageReader.MAX_BYTES]);
        assertThat(read(pages, "http://shop.example/max").content()).hasSize(PageReader.MAX_BYTES);
    }

    /** 길이를 알 수 없고 끝나지 않는 응답. 남은 것을 받으려고 기다리지 않는다. */
    @Test
    @Timeout(8)
    void stopsAnEndlessResponse() {
        site.createContext(
                "/endless",
                x -> {
                    x.getResponseHeaders().add("Content-Type", "text/plain");
                    x.sendResponseHeaders(200, 0);
                    try (OutputStream out = x.getResponseBody()) {
                        while (true) {
                            out.write(new byte[8192]);
                        }
                    }
                });
        assertThat(failure("http://shop.example/endless")).isEqualTo(Reason.TOO_LARGE);
    }

    /** 다른 페이지의 본문 추출이 끝나지 않아도 기다리는 요청은 제한 시간에 끝나고 자리를 돌려준다. */
    @Test
    void waitingForTextExtractionKeepsTheDeadline() throws Exception {
        serve("/a", "text/plain", new byte[] {'a'});
        var slots = new Semaphore(0);
        var reads = new PageReads(pages);
        pages.extraction.acquire();
        try {
            var slot = new FetchLimit.Slot(slots, System.nanoTime() + 1_000_000_000L);
            assertThat(
                            catchThrowableOfType(
                                            ReadFailure.class,
                                            () -> reads.read("http://shop.example/a", slot))
                                    .reason)
                    .isEqualTo(Reason.TIMEOUT);
            slot.release();
            assertThat(slots.tryAcquire(1, TimeUnit.SECONDS)).isTrue();
        } finally {
            pages.extraction.release();
            reads.shutdown();
        }
        assertThat(read(pages, "http://shop.example/a").text()).isEqualTo("a");
    }

    /** 5MB보다 작지만 문서로 만들면 수백 MB에서 수 GB가 되는 페이지. */
    @ParameterizedTest
    @CsvSource({
        "'', <b><p>",
        "<p><b id=1><b id=2><b id=3><b id=4><b id=5><b id=6>, <p>x",
        "'', <br a b c d e f g h>"
    })
    void refusesAPageWithTooManyElements(String start, String unit) {
        serve(
                "/tags",
                "text/html",
                (start + unit.repeat(400_000)).getBytes(StandardCharsets.UTF_8));
        assertThat(failure("http://shop.example/tags")).isEqualTo(Reason.TOO_LARGE);
    }

    @Test
    void readsALargeOrdinaryPage() {
        String row = "<div class='item'><a href='/p/1'>알루미나 핀</a><span>99.5%</span></div>";
        serve("/list", "text/html", row.repeat(60_000).getBytes(StandardCharsets.UTF_8));
        assertThat(read(pages, "http://shop.example/list").text())
                .startsWith("알루미나 핀99.5%\n알루미나 핀99.5%")
                .hasSizeGreaterThan(700_000);
    }

    @ParameterizedTest
    @ValueSource(strings = {"text/html", "text/html; charset=euc-kr"})
    void readsAPageWithAByteOrderMark(String type) {
        serve("/bom", type, "\uFEFF<p>세라믹</p>".getBytes(StandardCharsets.UTF_8));
        assertThat(read(pages, "http://shop.example/bom").text()).isEqualTo("세라믹");
    }

    @Test
    void countsTheSizeAfterDecompression() throws IOException {
        var small = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(small)) {
            gzip.write(new byte[PageReader.MAX_BYTES + 1]);
        }
        assertThat(small.size()).isLessThan(100_000);
        site.createContext(
                "/bomb",
                x -> {
                    x.getResponseHeaders().add("Content-Encoding", "gzip");
                    answer(x, 200, "text/html", small.toByteArray());
                });
        assertThat(failure("http://shop.example/bomb")).isEqualTo(Reason.TOO_LARGE);
    }

    /** 적은 길이보다 짧게 주고 끊으면 읽은 만큼을 원문으로 삼지 않는다. */
    @Test
    void refusesAResponseShorterThanItsLength() {
        site.createContext(
                "/short",
                x -> {
                    x.getResponseHeaders().add("Content-Type", "text/plain");
                    x.sendResponseHeaders(200, 1000);
                    x.getResponseBody().write(new byte[10]);
                    x.getResponseBody().flush();
                    x.close();
                });
        assertThat(failure("http://shop.example/short")).isEqualTo(Reason.CONNECTION_FAILED);
    }

    @ParameterizedTest
    @CsvSource({
        "200, application/pdf, UNSUPPORTED_TYPE",
        "200, image/png, UNSUPPORTED_TYPE",
        "200, '', UNSUPPORTED_TYPE",
        "404, text/html, PAGE_NOT_FOUND",
        "410, text/html, PAGE_NOT_FOUND",
        "401, text/html, SITE_ERROR",
        "403, text/html, SITE_ERROR",
        "429, text/html, SITE_ERROR",
        "500, text/html, SITE_ERROR",
        "302, text/html, SITE_ERROR"
    })
    void reportsWhyAPageCannotBeRead(int status, String type, Reason reason) {
        site.createContext(
                "/x", x -> answer(x, status, type, "<p>x</p>".getBytes(StandardCharsets.UTF_8)));
        assertThat(failure("http://shop.example/x")).isEqualTo(reason);
    }

    @Test
    void reportsANameThatDoesNotExist() {
        assertThat(failure("http://nowhere.example/")).isEqualTo(Reason.CONNECTION_FAILED);
    }

    /** '똠'은 EUC-KR에 없고 CP949에만 있다. */
    @ParameterizedTest
    @CsvSource({
        "text/html; charset=euc-kr, ''",
        "text/html; charset=ks_c_5601-1987, ''",
        "text/html, <meta charset='euc-kr'>",
        "text/html, '<meta http-equiv=\"Content-Type\" content=\"text/html; charset=euc-kr\">'",
        "text/html, ''",
        "text/html; charset=utf-8, ''",
        "text/plain; charset=euc-kr, ''",
        "text/plain, ''"
    })
    void readsKoreanPagesInOldCharsets(String type, String meta) {
        serve("/ko", type, (meta + "똠 알루미나 세라믹").getBytes(Charset.forName("x-windows-949")));
        assertThat(read(pages, "http://shop.example/ko").text()).isEqualTo("똠 알루미나 세라믹");
    }

    /** 확인한 주소로 연결하면서 인증서는 원래 이름으로 확인한다. */
    @ParameterizedTest
    @CsvSource({"shop.example, shop.example", "bücher.example, xn--bcher-kva.example"})
    void checksTheCertificateAgainstTheName(String host, String ascii) throws Exception {
        SSLContext tls = certificate(ascii);
        HttpsServer secure =
                HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        secure.setHttpsConfigurator(new HttpsConfigurator(tls));
        secure.setExecutor(threads);
        secure.createContext(
                "/", x -> answer(x, 200, "text/plain", "ok".getBytes(StandardCharsets.UTF_8)));
        secure.start();
        names("other.example", PUBLIC);
        names(ascii, PUBLIC);
        try (var trusting = reader(secure, tls);
                var normal = reader(secure, null)) {
            assertThat(read(trusting, "https://" + host + "/").text()).isEqualTo("ok");
            assertThat(connected).containsExactly(PUBLIC + ":443");
            assertThat(failure(trusting, "https://other.example/"))
                    .isEqualTo(Reason.CONNECTION_FAILED);
            assertThat(failure(normal, "https://" + host + "/"))
                    .isEqualTo(Reason.CONNECTION_FAILED);
        } finally {
            secure.stop(0);
        }
    }

    private Reason failure(String url) {
        return failure(pages, url);
    }

    private static Reason failure(PageReader pages, String url) {
        return catchThrowableOfType(ReadFailure.class, () -> read(pages, url)).reason;
    }

    private static PageReader.Page read(PageReader pages, String url) {
        return pages.read(PageReader.allowed(URI.create(""), url), new ComplexCancellable());
    }

    /** 부를 때마다 다음 답(쉼표로 나눈 주소)을 주고 마지막 답은 되풀이한다. */
    private void names(String host, String... answers) {
        dns.put(host, new ArrayDeque<>(List.of(answers)));
    }

    private InetAddress[] lookup(String host) throws UnknownHostException {
        if (!host.endsWith(".example")) {
            return InetAddress.getAllByName(host); // 숫자 주소만 온다
        }
        ArrayDeque<String> answers = dns.get(host);
        if (answers == null) {
            throw new UnknownHostException();
        }
        String[] ips = (answers.size() > 1 ? answers.poll() : answers.peek()).split(",");
        var addresses = new InetAddress[ips.length];
        for (int i = 0; i < addresses.length; i++) {
            addresses[i] =
                    InetAddress.getByAddress(host, InetAddress.getByName(ips[i]).getAddress());
        }
        return addresses;
    }

    private PageReader reader(HttpServer server, SSLContext trust) {
        var names =
                new DnsResolver() {
                    @Override
                    public InetAddress[] resolve(String host) throws UnknownHostException {
                        return lookup(host);
                    }

                    @Override
                    public String resolveCanonicalHostname(String host) {
                        return host;
                    }
                };
        return new PageReader(
                names,
                proxy -> new RecordingSocket(server.getAddress()),
                trust == null
                        ? DefaultClientTlsStrategy.createDefault()
                        : new DefaultClientTlsStrategy(trust));
    }

    private class RecordingSocket extends Socket {

        private final SocketAddress server;

        RecordingSocket(SocketAddress server) {
            this.server = server;
        }

        @Override
        public void connect(SocketAddress address, int timeout) throws IOException {
            var asked = (InetSocketAddress) address;
            connected.add(asked.getAddress().getHostAddress() + ":" + asked.getPort());
            super.connect(server, timeout);
        }
    }

    private void serve(String path, String type, byte[] body) {
        site.createContext(path, x -> answer(x, 200, type, body));
    }

    private void redirect(String path, String location) {
        site.createContext(
                path,
                x -> {
                    x.getResponseHeaders().add("Location", location);
                    x.getResponseHeaders().add("Set-Cookie", "id=1; Path=/");
                    answer(x, 302, "text/html", new byte[0]);
                });
    }

    private void answer(HttpExchange x, int status, String type, byte[] body) throws IOException {
        requests.add(x);
        if (!type.isEmpty()) {
            x.getResponseHeaders().add("Content-Type", type);
        }
        x.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        x.getResponseBody().write(body);
        x.close();
    }

    private SSLContext certificate(String host) throws Exception {
        Path file = dir.resolve("site.p12");
        int exit =
                new ProcessBuilder(
                                Path.of(System.getProperty("java.home"), "bin", "keytool")
                                        .toString(),
                                "-genkeypair",
                                "-alias",
                                "site",
                                "-keyalg",
                                "EC",
                                "-dname",
                                "CN=" + host,
                                "-ext",
                                "san=dns:" + host,
                                "-storetype",
                                "PKCS12",
                                "-storepass",
                                "test-only",
                                "-keystore",
                                file.toString())
                        .inheritIO()
                        .start()
                        .waitFor();
        assertThat(exit).isZero();
        char[] password = "test-only".toCharArray();
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(file)) {
            store.load(in, password);
        }
        KeyStore trusted = KeyStore.getInstance("PKCS12");
        trusted.load(null, null);
        trusted.setCertificateEntry("site", store.getCertificate("site"));
        var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, password);
        var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(trusted);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), trust.getTrustManagers(), null);
        return context;
    }
}
