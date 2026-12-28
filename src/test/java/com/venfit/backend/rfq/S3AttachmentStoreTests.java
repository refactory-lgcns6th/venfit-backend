package com.venfit.backend.rfq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

class S3AttachmentStoreTests {

    private static final StaticCredentialsProvider KEYS =
            StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test"));

    private final Map<String, byte[]> objects = new ConcurrentHashMap<>();
    private volatile boolean down;
    private HttpServer server;
    private AttachmentStore store;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                ex -> {
                    try (ex) {
                        String path = ex.getRequestURI().getPath();
                        byte[] body = ex.getRequestBody().readAllBytes();
                        if (down) {
                            ex.sendResponseHeaders(403, -1);
                        } else if (ex.getRequestMethod().equals("PUT")) {
                            objects.put(
                                    path,
                                    content(
                                            body,
                                            ex.getRequestHeaders()
                                                    .getFirst("x-amz-decoded-content-length")));
                            ex.sendResponseHeaders(200, -1);
                        } else if (objects.containsKey(path)) {
                            ex.sendResponseHeaders(200, objects.get(path).length);
                            ex.getResponseBody().write(objects.get(path));
                        } else {
                            byte[] error =
                                    "<Error><Code>NoSuchKey</Code></Error>"
                                            .getBytes(StandardCharsets.UTF_8);
                            ex.sendResponseHeaders(404, error.length);
                            ex.getResponseBody().write(error);
                        }
                    }
                });
        server.start();
        store =
                store(
                        S3Client.builder()
                                .httpClientBuilder(UrlConnectionHttpClient.builder())
                                .endpointOverride(
                                        URI.create(
                                                "http://127.0.0.1:"
                                                        + server.getAddress().getPort()))
                                .forcePathStyle(true)
                                .region(Region.AP_NORTHEAST_2)
                                .credentialsProvider(KEYS)
                                .build());
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    /** SDK는 내용을 aws-chunked로 감싸 보낸다. 시험 파일은 한 조각이다. */
    private static byte[] content(byte[] body, String decodedLength) {
        if (decodedLength == null) {
            return body;
        }
        int start = new String(body, StandardCharsets.ISO_8859_1).indexOf("\r\n") + 2;
        return Arrays.copyOfRange(body, start, start + Integer.parseInt(decodedLength));
    }

    static AttachmentStore store(S3Client client) {
        return new S3AttachmentStore(
                client,
                S3Presigner.builder()
                        .region(Region.AP_NORTHEAST_2)
                        .credentialsProvider(KEYS)
                        .build(),
                "docs");
    }

    @Test
    void savesAndReadsTheSameKey() {
        byte[] pdf = "%PDF-1.7 견적".getBytes(StandardCharsets.UTF_8);
        store.save("mail-1", pdf);
        assertThat(objects).containsOnlyKeys("/docs/mail-1");
        assertThat(store.read("mail-1")).isEqualTo(pdf);
        assertThatThrownBy(() -> store.read("mail-2"))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND));
    }

    /** 실패를 숨기면 원문 없이 메일을 처리한 것으로 넘어간다. */
    @Test
    void aFailedSaveIsNotHidden() {
        down = true;
        assertThatThrownBy(() -> store.save("mail-1", new byte[] {1}))
                .isInstanceOf(SdkException.class);
    }

    /** 브라우저가 헤더를 더하지 않고 열 수 있어야 한다. */
    @Test
    void linksExpireInFiveMinutesAtTheRegionalAddress() {
        URI link =
                store.link("mail-1", "application/pdf", "attachment; filename=\"a.pdf\"")
                        .orElseThrow();
        assertThat(link.getHost()).isEqualTo("docs.s3.ap-northeast-2.amazonaws.com");
        assertThat(link.getScheme()).isEqualTo("https");
        assertThat(URLDecoder.decode(link.getRawQuery(), StandardCharsets.UTF_8))
                .contains("X-Amz-Expires=300")
                .contains("X-Amz-SignedHeaders=host&")
                .contains("response-content-type=application/pdf")
                .contains("response-content-disposition=attachment; filename=\"a.pdf\"");
    }

    @Test
    void theBucketNameChoosesTheStore() {
        var configuration = new AttachmentStoreConfiguration();
        assertThat(configuration.attachmentStore(" ", Path.of("build")))
                .isInstanceOf(FolderAttachmentStore.class);
        String before = System.getProperty("aws.region");
        System.setProperty("aws.region", "ap-northeast-2");
        try {
            assertThat(configuration.attachmentStore("docs", Path.of("build")))
                    .isInstanceOf(S3AttachmentStore.class);
        } finally {
            if (before == null) {
                System.clearProperty("aws.region");
            } else {
                System.setProperty("aws.region", before);
            }
        }
    }
}
