package com.venfit.backend.agentclient;

import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/** R-02. 호출할 때마다 마운트된 서비스 계정 토큰을 다시 읽는다. */
public final class AgentRuns {

    private final RestClient client;
    private final Path tokenFile;

    public AgentRuns(String baseUrl, Path tokenFile) {
        // 기본값(HTTP/2 전환 요청)이면 uvicorn 설정에 따라 POST 본문이 사라진다.
        var http =
                HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(Duration.ofSeconds(3))
                        .build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(8));
        this.client = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
        this.tokenFile = tokenFile;
    }

    public void recommend(UUID taskRunId, UUID lineId, UUID evalRunId) {
        String token;
        try {
            token = Files.readString(tokenFile).strip();
        } catch (IOException e) {
            throw new IllegalStateException("에이전트 서비스 토큰을 읽을 수 없습니다.", e);
        }
        if (token.isEmpty()) {
            throw new IllegalStateException("에이전트 서비스 토큰이 비어 있습니다.");
        }
        var response =
                client.post()
                        .uri("/agent/v1/runs")
                        .headers(headers -> headers.setBearerAuth(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(
                                new Start(
                                        taskRunId,
                                        "VENDOR_RECOMMEND",
                                        lineId,
                                        new Input(evalRunId),
                                        false))
                        .retrieve()
                        .toEntity(Accepted.class);
        if (response.getStatusCode() != HttpStatus.ACCEPTED
                || response.getBody() == null
                || !taskRunId.equals(response.getBody().taskRunId())) {
            throw new IllegalStateException("에이전트가 요청한 실행 ID를 반환하지 않았습니다.");
        }
    }

    private record Start(
            UUID taskRunId, String task, UUID purchaseRequestLineId, Input input, boolean resume) {}

    private record Input(UUID evalRunId) {}

    private record Accepted(UUID taskRunId) {}
}
