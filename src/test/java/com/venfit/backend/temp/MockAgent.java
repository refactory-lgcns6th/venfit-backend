package com.venfit.backend.temp;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** R-01 형식으로 답하는 가짜 에이전트. 시험과 bootTestRun에서만 쓴다. 도구를 부르지 않는다. */
public class MockAgent {

    public static final String TOKEN = "mock-service-token";

    /** 받은 요청. */
    public record Call(String authorization, String traceId, JsonNode body) {}

    /** 한 번의 답변. 시험이 바꿔 끊김과 오류를 흉내 낸다. */
    public interface Script {
        void answer(JsonNode turn, Stream stream) throws Exception;
    }

    public interface Stream {
        void event(String type, Object data) throws IOException;
    }

    public final List<Call> calls = new CopyOnWriteArrayList<>();
    public volatile int status = 200;
    public volatile Script script = MockAgent::echo;

    private final JsonMapper json = new JsonMapper();
    private final HttpServer server;

    public MockAgent() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.setExecutor(
                Executors.newCachedThreadPool(r -> {
                    var thread = new Thread(r, "mock-agent");
                    thread.setDaemon(true);
                    return thread;
                }));
        server.createContext("/agent/v1/chat", this::chat);
        server.start();
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public static Path tokenFile() {
        try {
            Path file = Files.createTempFile("mock-agent", ".token");
            file.toFile().deleteOnExit();
            return Files.writeString(file, TOKEN + "\n");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public void reset() {
        calls.clear();
        status = 200;
        script = MockAgent::echo;
    }

    private static void echo(JsonNode turn, Stream stream) throws Exception {
        stream.event("turn.started", Map.of("turnId", turn.path("turnId").asString()));
        stream.event(
                "intent", Map.of("intentKind", "GENERAL_QUESTION", "toolInvocationAllowed", false));
        for (String part :
                ("\"" + turn.path("text").asString() + "\"라고 하셨네요. 지금은 가짜 에이전트가 답하고 있습니다.")
                        .split("(?<= )")) {
            stream.event("message.delta", Map.of("text", part));
            Thread.sleep(20);
        }
        stream.event("turn.completed", Map.of());
    }

    private void chat(HttpExchange exchange) throws IOException {
        try (exchange) {
            JsonNode turn = json.readTree(exchange.getRequestBody());
            var headers = exchange.getRequestHeaders();
            calls.add(
                    new Call(
                            headers.getFirst("Authorization"),
                            headers.getFirst("X-Trace-Id"),
                            turn));
            if (status != 200) {
                exchange.sendResponseHeaders(status, -1);
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            OutputStream out = exchange.getResponseBody();
            script.answer(
                    turn,
                    (type, data) -> {
                        out.write(
                                ("event: "
                                                + type
                                                + "\ndata: "
                                                + json.writeValueAsString(data)
                                                + "\n\n")
                                        .getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    });
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
