package com.venfit.backend.agentclient;

import com.venfit.backend.quote.QuoteCallException;
import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/** R-04·R-05 견적 외부 호출에서 함께 쓰는 HTTP/1.1 클라이언트·토큰 읽기·추적 번호 유틸. */
final class QuoteClients {

    private QuoteClients() {}

    static RestClient http11Client(String baseUrl, Duration timeout) {
        // 기본값(HTTP/2 전환 요청)이면 uvicorn 설정에 따라 POST 본문이 사라진다.
        var http =
                HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(Duration.ofSeconds(3))
                        .build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(timeout);
        return RestClient.builder()
                .baseUrl(stripTrailingSlashes(baseUrl))
                .requestFactory(factory)
                .build();
    }

    static String readToken(Path tokenFile) {
        String token;
        try {
            token = Files.readString(tokenFile).strip();
        } catch (IOException e) {
            throw QuoteCallException.tokenUnavailable();
        }
        if (token.isEmpty()) {
            throw QuoteCallException.tokenUnavailable();
        }
        return token;
    }

    static String resolveTraceId(String traceId) {
        if (traceId != null && !traceId.isBlank()) {
            return traceId;
        }
        String fromMdc = MDC.get("trace_id");
        if (fromMdc != null && !fromMdc.isBlank()) {
            return fromMdc;
        }
        return UUID.randomUUID().toString().replace("-", "");
    }

    private static String stripTrailingSlashes(String baseUrl) {
        String normalized = baseUrl == null ? "" : baseUrl.strip();
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }
}
