package com.venfit.backend.purchase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpServer;
import com.venfit.backend.agentclient.AgentRuns;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.Tasks;
import com.venfit.backend.rfq.RfqApiTest;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageResponse;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class PrRegisteredWorkflowTests extends RfqApiTest {

    private static final String PR =
            "/api/v1/purchase-requests/10000000-0000-4000-8000-000000000001";

    @Autowired Access access;
    @Autowired Tasks tasks;
    @Autowired PlatformTransactionManager transactions;
    @TempDir Path directory;

    record Call(String bearer, JsonNode body) {}

    @Test
    void registrationPublishesAndStartsRecommendationWithStableRunId() throws IOException {
        submitDraft();
        String envelope = value("SELECT payload::text FROM venfit.task_run WHERE task = 'PUBLISH'");
        String eventId = json.readTree(envelope).path("eventId").asString();
        assertThat(eventId).isNotBlank();

        var calls = new CopyOnWriteArrayList<Call>();
        Path token = Files.writeString(directory.resolve("token"), "service-first\n");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (SqsClient sqs = queue()) {
            server.createContext(
                    "/agent/v1/runs",
                    ex -> {
                        try (ex) {
                            var body = json.readTree(ex.getRequestBody());
                            calls.add(
                                    new Call(
                                            ex.getRequestHeaders().getFirst("Authorization"),
                                            body));
                            if (calls.size() == 1) {
                                ex.sendResponseHeaders(503, -1);
                            } else {
                                byte[] response =
                                        json.writeValueAsBytes(
                                                Map.of(
                                                        "taskRunId",
                                                        body.path("taskRunId").asString()));
                                ex.getResponseHeaders().set("Content-Type", "application/json");
                                ex.sendResponseHeaders(202, response.length);
                                ex.getResponseBody().write(response);
                            }
                        }
                    });
            server.start();
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            withQueue(
                    sqs,
                    url -> {
                        var workflow =
                                new PrRegisteredWorkflow(
                                        access,
                                        jdbc,
                                        tasks,
                                        transactions,
                                        json,
                                        sqs,
                                        url,
                                        new AgentRuns(base, token),
                                        "VDF");
                        workflow.publish();
                        assertThat(count("task_run WHERE task = 'PUBLISH' AND status = 'DONE'"))
                                .isEqualTo(1);
                        workflow.consume();
                        assertThat(count("eval_run WHERE trigger = 'PR_REGISTERED'")).isEqualTo(1);
                        assertThat(
                                        count(
                                                "conversation WHERE session_key = '0010001046-00001' AND emp_no = 'P20101'"))
                                .isEqualTo(1);
                        assertThat(
                                        count(
                                                "task_run WHERE task = 'VENDOR_RECOMMEND' AND status = 'PENDING'"))
                                .isEqualTo(1);
                        assertThat(calls).isEmpty();

                        workflow.startRecommendations();
                        assertThat(
                                        count(
                                                "task_run WHERE task = 'VENDOR_RECOMMEND' AND status = 'RUNNING' AND started_at IS NULL"))
                                .isEqualTo(1);
                        workflow.startRecommendations();
                        assertThat(calls).hasSize(1);
                        rotate(token);
                        jdbc.sql(
                                        "UPDATE venfit.task_run SET updated_at = now() - interval '301 seconds' WHERE task = 'VENDOR_RECOMMEND'")
                                .update();

                        workflow.startRecommendations();
                        assertThat(calls).hasSize(2);
                        assertThat(calls.get(0).bearer()).isEqualTo("Bearer service-first");
                        assertThat(calls.get(1).bearer()).isEqualTo("Bearer service-rotated");
                        assertThat(calls.get(0).body()).isEqualTo(calls.get(1).body());
                        var run = calls.get(1).body();
                        assertThat(run.path("task").asString()).isEqualTo("VENDOR_RECOMMEND");
                        assertThat(run.path("purchaseRequestLineId").asString()).isEqualTo(LINE);
                        assertThat(run.path("input").path("evalRunId").asString())
                                .isEqualTo(value("SELECT eval_run_id FROM venfit.eval_run"));
                        assertThat(
                                        count(
                                                "task_run WHERE task = 'VENDOR_RECOMMEND' AND status = 'RUNNING' AND started_at IS NOT NULL"))
                                .isEqualTo(1);

                        sqs.sendMessage(
                                SendMessageRequest.builder()
                                        .queueUrl(url)
                                        .messageBody(envelope)
                                        .build());
                        workflow.consume();
                        workflow.publish();
                        workflow.startRecommendations();
                        assertThat(count("task_run WHERE task = 'VENDOR_RECOMMEND'")).isEqualTo(1);
                        assertThat(count("eval_run")).isEqualTo(1);
                        assertThat(calls).hasSize(2);
                    });
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "P20101")
    void startsOneRunPerLineAsSystemWithOrWithoutABuyer(String buyer) {
        jdbc.sql("DELETE FROM venfit.eval_candidate").update();
        jdbc.sql("DELETE FROM venfit.eval_run").update();
        jdbc.sql("UPDATE venfit.purchase_request SET buyer_emp_no = ?").param(buyer).update();
        UUID other =
                jdbc.sql(
                                """
                                INSERT INTO venfit.purchase_request_line (tenant_id, purchase_request_id, line_no, raw_text,
                                    erp_item_code, line_status, erp_line_ref)
                                SELECT tenant_id, purchase_request_id, 2, raw_text, erp_item_code, 'REGISTERED', '00002'
                                FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?::uuid
                                RETURNING purchase_request_line_id
                                """)
                        .param(LINE)
                        .query(UUID.class)
                        .single();
        var payload =
                Map.of(
                        "purchaseRequestId",
                        "10000000-0000-4000-8000-000000000001",
                        "erpPrNo",
                        "0010001046",
                        "erpSystem",
                        "VDF",
                        "purchaseRequestLineIds",
                        List.of(LINE, other));
        try (SqsClient sqs = queue()) {
            withQueue(
                    sqs,
                    url -> {
                        var agent = mock(AgentRuns.class);
                        var workflow =
                                new PrRegisteredWorkflow(
                                        access,
                                        jdbc,
                                        tasks,
                                        transactions,
                                        json,
                                        sqs,
                                        url,
                                        agent,
                                        "VDF");
                        for (int i = 0; i < 2; i++) {
                            String body =
                                    json.writeValueAsString(
                                            Map.of(
                                                    "eventId",
                                                    UUID.randomUUID(),
                                                    "type",
                                                    "pr.registered",
                                                    "payload",
                                                    payload));
                            sqs.sendMessage(
                                    SendMessageRequest.builder()
                                            .queueUrl(url)
                                            .messageBody(body)
                                            .build());
                            workflow.consume();
                        }
                        workflow.startRecommendations();
                        workflow.startRecommendations();
                        workflow.startRecommendations();
                        verify(agent, times(2)).recommend(any(), any(), any());
                        assertThat(count("eval_run")).isEqualTo(2);
                        assertThat(count("conversation WHERE channel = 'BUYER'"))
                                .isEqualTo(buyer == null ? 0 : 2);
                        assertThat(
                                        count(
                                                "task_run WHERE task = 'VENDOR_RECOMMEND' AND actor = 'SYSTEM' AND started_at IS NOT NULL"))
                                .isEqualTo(2);
                    });
        }
    }

    @Test
    void waitsWhileTheRequestOrTheLineIsOnHold() {
        var agent = mock(AgentRuns.class);
        withPendingRun(
                agent,
                workflow -> {
                    record("HOLD", null);
                    record("HOLD", LINE);
                    assertNotStarted(agent, workflow);
                    record("RESUME", LINE);
                    assertNotStarted(agent, workflow);
                    record("HOLD", LINE);
                    record("RESUME", null);
                    assertNotStarted(agent, workflow);

                    record("RESUME", LINE);
                    workflow.startRecommendations();
                    verify(agent, times(1)).recommend(any(), any(), any());
                });
    }

    private void assertNotStarted(AgentRuns agent, PrRegisteredWorkflow workflow) {
        workflow.startRecommendations();
        verify(agent, times(0)).recommend(any(), any(), any());
        assertThat(
                        count(
                                "task_run WHERE task = 'VENDOR_RECOMMEND' AND status = 'PENDING' AND attempt_count = 0"))
                .isEqualTo(1);
    }

    private void record(String kind, String lineId) {
        jdbc.sql(
                        """
                        INSERT INTO venfit.work_record (tenant_id, purchase_request_id, purchase_request_line_id, kind, actor_kind)
                        SELECT tenant_id, purchase_request_id, ?::uuid, ?, 'USER' FROM venfit.purchase_request
                        """)
                .params(lineId, kind)
                .update();
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 403, 404, 409, 422})
    void stopsAtOnceWhenAgentRejectsTheRequest(int status) {
        var agent = mock(AgentRuns.class);
        doThrow(new HttpClientErrorException(HttpStatus.valueOf(status)))
                .when(agent)
                .recommend(any(), any(), any());
        withPendingRun(
                agent,
                workflow -> {
                    workflow.startRecommendations();
                    assertStartFailed();
                    expireStart();
                    workflow.startRecommendations();
                    verify(agent, times(1)).recommend(any(), any(), any());
                });
    }

    @Test
    void stopsAfterFiveTemporaryFailures() {
        var agent = mock(AgentRuns.class);
        doThrow(
                        new ResourceAccessException("연결 실패"),
                        new HttpClientErrorException(HttpStatus.UNAUTHORIZED),
                        new HttpClientErrorException(HttpStatus.TOO_MANY_REQUESTS),
                        new HttpServerErrorException(HttpStatus.SERVICE_UNAVAILABLE),
                        new ResourceAccessException("시간 초과"))
                .when(agent)
                .recommend(any(), any(), any());
        withPendingRun(
                agent,
                workflow -> {
                    for (int i = 1; i <= 5; i++) {
                        assertThat(count("task_run WHERE status = 'FAILED'")).isZero();
                        workflow.startRecommendations();
                        verify(agent, times(i)).recommend(any(), any(), any());
                        expireStart();
                    }
                    assertStartFailed();
                    workflow.startRecommendations();
                    verify(agent, times(5)).recommend(any(), any(), any());
                });
    }

    @Test
    void closesRunLeftBehindDuringTheLastAttempt() {
        var agent = mock(AgentRuns.class);
        withPendingRun(
                agent,
                workflow -> {
                    jdbc.sql(
                                    """
                                    UPDATE venfit.task_run SET status = 'RUNNING', attempt_count = 5
                                    WHERE task = 'VENDOR_RECOMMEND'
                                    """)
                            .update();
                    expireStart();
                    workflow.startRecommendations();
                    assertStartFailed();
                    verify(agent, times(0)).recommend(any(), any(), any());
                });
    }

    private void withPendingRun(AgentRuns agent, Consumer<PrRegisteredWorkflow> test) {
        submitDraft();
        try (SqsClient sqs = queue()) {
            withQueue(
                    sqs,
                    url -> {
                        var workflow =
                                new PrRegisteredWorkflow(
                                        access,
                                        jdbc,
                                        tasks,
                                        transactions,
                                        json,
                                        sqs,
                                        url,
                                        agent,
                                        "VDF");
                        workflow.publish();
                        workflow.consume();
                        test.accept(workflow);
                    });
        }
    }

    private void expireStart() {
        jdbc.sql(
                        "UPDATE venfit.task_run SET updated_at = now() - interval '301 seconds' WHERE task = 'VENDOR_RECOMMEND'")
                .update();
    }

    private void assertStartFailed() {
        assertThat(
                        count(
                                "task_run WHERE task = 'VENDOR_RECOMMEND' AND status = 'FAILED' AND ended_at IS NOT NULL"))
                .isEqualTo(1);
        assertThat(count("eval_run WHERE status = 'FAILED' AND completed_at IS NOT NULL"))
                .isEqualTo(1);
    }

    @Test
    @EnabledIfEnvironmentVariable(
            named = "AWS_ENDPOINT_URL_SQS",
            matches = "http://127\\.0\\.0\\.1:[0-9]+")
    void schedulerPublishesAndStartsRecommendationAfterRegistration() throws IOException {
        Path token = Files.writeString(directory.resolve("token"), "service-scheduler");
        var calls = new CopyOnWriteArrayList<Call>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/agent/v1/runs",
                ex -> {
                    try (ex) {
                        var body = json.readTree(ex.getRequestBody());
                        calls.add(new Call(ex.getRequestHeaders().getFirst("Authorization"), body));
                        var response =
                                json.writeValueAsBytes(
                                        Map.of("taskRunId", body.path("taskRunId").asString()));
                        ex.getResponseHeaders().set("Content-Type", "application/json");
                        ex.sendResponseHeaders(202, response.length);
                        ex.getResponseBody().write(response);
                    }
                });
        server.start();
        try (SqsClient sqs = queue()) {
            withQueue(
                    sqs,
                    url -> {
                        try (var context = new AnnotationConfigApplicationContext()) {
                            context.getEnvironment()
                                    .getPropertySources()
                                    .addFirst(
                                            new MapPropertySource(
                                                    "demo",
                                                    Map.of(
                                                            "PR_EVENTS_QUEUE_URL",
                                                            url,
                                                            "AGENT_API_URL",
                                                            "http://127.0.0.1:"
                                                                    + server.getAddress().getPort(),
                                                            "AGENT_API_TOKEN_FILE",
                                                            token.toString(),
                                                            "venfit.auth.erp",
                                                            "VDF")));
                            context.registerBean(Access.class, () -> access);
                            context.registerBean(JdbcClient.class, () -> jdbc);
                            context.registerBean(Tasks.class, () -> tasks);
                            context.registerBean(
                                    PlatformTransactionManager.class, () -> transactions);
                            context.registerBean(JsonMapper.class, () -> json);
                            context.register(PrEventsConfiguration.class);
                            context.refresh();
                            submitDraft();
                            await().atMost(Duration.ofSeconds(20))
                                    .untilAsserted(() -> {
                                        assertThat(
                                                        count(
                                                                "task_run WHERE task = 'PUBLISH' AND status = 'DONE'"))
                                                .isEqualTo(1);
                                        assertThat(
                                                        count(
                                                                "task_run WHERE task = 'VENDOR_RECOMMEND' AND started_at IS NOT NULL"))
                                                .isEqualTo(1);
                                    });
                            assertThat(calls).hasSize(1);
                            assertThat(calls.getFirst().bearer())
                                    .isEqualTo("Bearer service-scheduler");
                            assertThat(
                                            calls.getFirst()
                                                    .body()
                                                    .path("purchaseRequestLineId")
                                                    .asString())
                                    .isEqualTo(LINE);
                        }
                    });
        } finally {
            server.stop(0);
        }
    }

    private void submitDraft() {
        jdbc.sql("DELETE FROM venfit.eval_candidate").update();
        jdbc.sql("DELETE FROM venfit.eval_run").update();
        jdbc.sql(
                        """
                        UPDATE venfit.purchase_request SET status = 'CONFIRM_WAIT', request_key = NULL, erp_pr_no = NULL,
                            registered_at = NULL
                        """)
                .update();
        jdbc.sql(
                        """
                        UPDATE venfit.purchase_request_line SET line_status = 'READY', erp_line_ref = NULL, recommended_at = NULL
                        """)
                .update();
        login("M20101", Role.REQUESTER);
        assertThat(write(PR + "/submit", key(), Map.of("confirmedVersionNo", 1)).status())
                .isEqualTo(202);
    }

    private static void rotate(Path token) {
        try {
            Files.writeString(token, "service-rotated\n", StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static SqsClient queue() {
        String endpoint = System.getenv("VENFIT_TEST_SQS_ENDPOINT");
        if (endpoint != null) {
            URI local = URI.create(endpoint);
            if (!"127.0.0.1".equals(local.getHost())) {
                throw new IllegalArgumentException("시연 SQS 주소는 127.0.0.1이어야 합니다.");
            }
            return SqsClient.builder()
                    .endpointOverride(local)
                    .region(Region.AP_NORTHEAST_2)
                    .build();
        }
        // CI에서 외부 큐 없이도 발행한 본문을 같은 소비·DB 경로에 전달한다.
        SqsClient sqs = mock(SqsClient.class);
        var messages = new ArrayDeque<Message>();
        when(sqs.sendMessage(any(SendMessageRequest.class)))
                .thenAnswer(invocation -> {
                    SendMessageRequest request = invocation.getArgument(0);
                    String id = UUID.randomUUID().toString();
                    messages.add(
                            Message.builder()
                                    .messageId(id)
                                    .receiptHandle(id)
                                    .body(request.messageBody())
                                    .build());
                    return SendMessageResponse.builder().messageId(id).build();
                });
        when(sqs.receiveMessage(any(ReceiveMessageRequest.class)))
                .thenAnswer(invocation ->
                        ReceiveMessageResponse.builder()
                                .messages(
                                        messages.isEmpty() ? List.of() : List.of(messages.remove()))
                                .build());
        return sqs;
    }

    private static void withQueue(SqsClient sqs, Consumer<String> test) {
        if (System.getenv("VENFIT_TEST_SQS_ENDPOINT") == null) {
            test.accept("http://127.0.0.1/pr-events");
            return;
        }
        String name = "pr-events-test-" + key();
        String url = sqs.createQueue(request -> request.queueName(name)).queueUrl();
        try {
            test.accept(url);
        } finally {
            sqs.deleteQueue(request -> request.queueUrl(url));
        }
    }
}
