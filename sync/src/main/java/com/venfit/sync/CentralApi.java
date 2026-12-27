package com.venfit.sync;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandler;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/** 중앙 배포 API(C-01, C-02). S3 서명 주소는 로그와 오류에 남기지 않는다. */
@Component
class CentralApi {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    private final SyncProperties properties;

    CentralApi(SyncProperties properties) {
        this.properties = properties;
    }

    /** 서명을 확인하기 전의 manifest.json. */
    byte[] manifest() {
        return get(
                signedUrl("/manifest", "manifest_url"),
                Duration.ofMinutes(1),
                BodyHandlers.ofByteArray(),
                "manifest.json 받기");
    }

    /** 주소는 5분만 쓸 수 있어 파일마다 받기 직전에 부른다. sha256이 다르면 쓰지 않는다. */
    void download(Manifest.Entry entry, Path target) {
        URI url =
                signedUrl(
                        "/files?key=" + URLEncoder.encode(entry.key(), StandardCharsets.UTF_8),
                        "file_url");
        get(url, Duration.ofMinutes(10), BodyHandlers.ofFile(target), entry.key() + " 받기");
        if (!sha256(target).equals(entry.sha256())) {
            throw SyncException.central(entry.key() + "의 sha256이 배포 목록과 다르다");
        }
    }

    private URI signedUrl(String path, String field) {
        HttpRequest request =
                HttpRequest.newBuilder(
                                URI.create(
                                        properties.apiUrl().toString().replaceAll("/+$", "")
                                                + path))
                        .header("x-customer-id", properties.customerId())
                        .header("x-customer-key", properties.customerKey())
                        .build();
        String what = "중앙 배포 API " + path;
        byte[] body = send(request, Duration.ofSeconds(30), BodyHandlers.ofByteArray(), what);
        try {
            return URI.create(JSON.readTree(body).required(field).stringValue());
        } catch (JacksonException | IllegalArgumentException e) {
            throw SyncException.central(what + "의 응답에 " + field + "이 없다");
        }
    }

    /** S3에는 고객사 헤더를 보내지 않는다. */
    private <T> T get(URI url, Duration timeout, BodyHandler<T> handler, String what) {
        return send(HttpRequest.newBuilder(url).build(), timeout, handler, what);
    }

    /** HttpRequest의 timeout은 응답 헤더까지만 잰다. 본문을 받다가 멈춰도 끝나게 전체 시간을 잰다. */
    private <T> T send(HttpRequest request, Duration timeout, BodyHandler<T> handler, String what) {
        CompletableFuture<HttpResponse<T>> sending = http.sendAsync(request, handler);
        try {
            HttpResponse<T> response = sending.get(timeout.toSeconds(), TimeUnit.SECONDS);
            if (response.statusCode() != 200) {
                throw SyncException.central(what + " 실패: HTTP " + response.statusCode());
            }
            return response.body();
        } catch (ExecutionException e) {
            throw SyncException.central(what + " 실패: " + e.getCause().getClass().getSimpleName());
        } catch (TimeoutException e) {
            sending.cancel(true);
            throw SyncException.central(what + " 실패: " + timeout.toSeconds() + "초 안에 끝나지 않았다");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw SyncException.central(what + " 중단");
        }
    }

    private static String sha256(Path file) {
        try (var in =
                new DigestInputStream(
                        Files.newInputStream(file), MessageDigest.getInstance("SHA-256"))) {
            in.transferTo(OutputStream.nullOutputStream());
            return HexFormat.of().formatHex(in.getMessageDigest().digest());
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("받은 파일을 읽을 수 없다", e);
        }
    }
}
