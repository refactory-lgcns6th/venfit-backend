package com.venfit.sync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CentralApiTests {

    private static final String HELLO_SHA256 =
            "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824";

    private HttpServer server;

    private String url;

    private CentralApi api;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        url = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext(
                "/manifest",
                exchange ->
                        answer(
                                exchange,
                                true,
                                "{\"manifest_url\": \"" + url + "/s3\", \"expires_in\": 300}"));
        server.createContext(
                "/files",
                exchange -> {
                    assertThat(exchange.getRequestURI().getRawQuery())
                            .isEqualTo("key=vendor%2Ffull-v1.tar");
                    answer(
                            exchange,
                            true,
                            "{\"file_url\": \"" + url + "/s3\", \"expires_in\": 300}");
                });
        server.createContext("/s3", exchange -> answer(exchange, false, "hello"));
        server.start();
        api =
                new CentralApi(
                        new SyncProperties(
                                URI.create(url),
                                "customer-a",
                                "test-key",
                                "",
                                "",
                                Path.of(""),
                                30,
                                "",
                                false));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void sendsCustomerKeyOnlyToTheApi() {
        assertThat(api.manifest()).isEqualTo("hello".getBytes());
    }

    @Test
    void refusesFileWithDifferentSha256(@TempDir Path directory) {
        Path target = directory.resolve("0.tar");
        api.download(new Manifest.Entry(1, "vendor/full-v1.tar", HELLO_SHA256), target);
        assertThat(target).hasContent("hello");
        assertThatThrownBy(() ->
                        api.download(
                                new Manifest.Entry(1, "vendor/full-v1.tar", "0".repeat(64)),
                                target))
                .hasMessageContaining("sha256");
    }

    @Test
    void requiresAcceptedEvenWithMatchingBody() {
        server.createContext("/signals", exchange -> answer(exchange, true, "{\"received\":1}"));
        assertThatThrownBy(() -> api.post("/signals", "{}".getBytes()))
                .isInstanceOf(SyncException.class)
                .hasMessageContaining("HTTP 200");
    }

    @Test
    void refusesPlainHttp() {
        assertThatThrownBy(() ->
                        new SyncProperties(
                                URI.create("http://central.example"),
                                "",
                                "",
                                "",
                                "",
                                Path.of(""),
                                30,
                                "",
                                false))
                .hasMessageContaining("https");
    }

    /** 고객사 헤더가 있어야 할 곳에 없거나, 없어야 할 곳(S3)에 있으면 403. */
    private static void answer(HttpExchange exchange, boolean customer, String body)
            throws IOException {
        boolean sent = "test-key".equals(exchange.getRequestHeaders().getFirst("x-customer-key"));
        exchange.sendResponseHeaders(sent == customer ? 200 : 403, body.length());
        try (var out = exchange.getResponseBody()) {
            out.write(body.getBytes());
        }
    }
}
