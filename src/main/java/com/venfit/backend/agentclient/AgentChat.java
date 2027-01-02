package com.venfit.backend.agentclient;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** R-01. 호출할 때마다 마운트된 서비스 계정 토큰을 다시 읽는다. */
@Component
public class AgentChat {

    private final RestClient client;
    private final Path tokenFile;

    AgentChat(
            @Value("${AGENT_API_URL:}") String baseUrl,
            @Value("${AGENT_API_TOKEN_FILE:}") Path tokenFile,
            @Value("${venfit.chat.turn-timeout}") Duration timeout) {
        // 기본값은 HTTP/2로 바꾸자고 먼저 묻는데 에이전트 서버(uvicorn)가 받지 않는다.
        var http =
                HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(Duration.ofSeconds(3))
                        .build();
        var factory = new JdkClientHttpRequestFactory(http);
        // 응답을 다 읽을 때까지의 시간이다. 조각 사이의 시간이 아니다.
        factory.setReadTimeout(timeout);
        this.client = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
        this.tokenFile = tokenFile;
    }

    /**
     * 없는 값은 본문에서 빠진다. purchaseRequestLineId는 담당자의 품목별 채팅에만, draftVersionNo는 초안이 연결된 요청자 채팅에만 있다.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Turn(
            UUID taskRunId,
            UUID conversationId,
            UUID turnId,
            String channel,
            String text,
            UUID purchaseRequestId,
            UUID purchaseRequestLineId,
            Integer draftVersionNo) {}

    public record Event(String type, String data) {}

    /** 이벤트를 받는 대로 넘긴다. 스트림이 끝나면 돌아온다. */
    public void send(Turn turn, String traceId, Consumer<Event> events) throws IOException {
        String token = Files.readString(tokenFile).strip();
        client.post()
                .uri("/agent/v1/chat")
                .headers(h -> h.setBearerAuth(token))
                .header("X-Trace-Id", traceId)
                .accept(MediaType.TEXT_EVENT_STREAM)
                .contentType(MediaType.APPLICATION_JSON)
                .body(turn)
                .exchange((request, response) -> {
                    int status = response.getStatusCode().value();
                    if (status == 403) {
                        throw new ApiException(ErrorCode.FORBIDDEN, "이 요청을 실행할 권한이 없습니다.");
                    }
                    if (status != 200) {
                        throw new IllegalStateException("R-01 응답 " + status);
                    }
                    read(
                            new BufferedReader(
                                    new InputStreamReader(
                                            response.getBody(), StandardCharsets.UTF_8)),
                            events);
                    return null;
                });
    }

    /** 빈 줄로 끝나지 않은 마지막 이벤트는 SSE 표준대로 버린다. */
    private static void read(BufferedReader lines, Consumer<Event> events) throws IOException {
        String type = null;
        var data = new StringBuilder();
        for (String line = lines.readLine(); line != null; line = lines.readLine()) {
            if (line.isEmpty()) {
                if (type != null) {
                    events.accept(new Event(type, data.toString()));
                }
                type = null;
                data.setLength(0);
            } else if (line.startsWith("event:")) {
                type = line.substring(6).strip();
            } else if (line.startsWith("data:")) {
                data.append(data.isEmpty() ? "" : "\n").append(line.substring(5).strip());
            }
        }
    }
}
