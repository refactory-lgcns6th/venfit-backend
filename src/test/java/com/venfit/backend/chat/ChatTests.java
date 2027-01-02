package com.venfit.backend.chat;

import static org.assertj.core.api.Assertions.assertThat;

import com.venfit.backend.IntegrationTest;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.temp.MockAgent;
import com.venfit.backend.temp.TempCommon;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
@ExtendWith(OutputCaptureExtension.class)
class ChatTests {

    static final MockAgent AGENT = new MockAgent();
    static final String TEXT = "비밀 M8 볼트 200개";

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired JsonMapper json;
    @Autowired ChatStreams streams;
    @Autowired ChatTurns turns;

    @DynamicPropertySource
    static void agent(DynamicPropertyRegistry registry) {
        registry.add("AGENT_API_URL", AGENT::url);
        registry.add("AGENT_API_TOKEN_FILE", () -> MockAgent.tokenFile().toString());
        registry.add("venfit.chat.turn-timeout", () -> "3s");
    }

    @BeforeEach
    void requester() {
        AGENT.reset();
        login("M20101", Role.REQUESTER);
    }

    @AfterEach
    void restoreUser() {
        login("P20101", Role.BUYER);
        MDC.clear();
    }

    @Test
    void sessionNeedsTheRoleOfItsChannel() throws Exception {
        var opened = post("/api/v1/chat/sessions", Map.of("channel", "REQUESTER"), null);
        assertThat(opened.getStatus()).isEqualTo(200);
        JsonNode data = json.readTree(opened.getContentAsString()).path("data");
        assertThat(data.propertyNames())
                .containsExactlyInAnyOrder("conversationId", "channel", "expiresAt");
        assertThat(data.path("expiresAt").asString()).endsWith("Z");
        assertThat(
                        jdbc.sql(
                                        "SELECT emp_no || channel || status FROM venfit.conversation WHERE conversation_id = ?::uuid")
                                .param(data.path("conversationId").asString())
                                .query(String.class)
                                .single())
                .isEqualTo("M20101REQUESTEROPEN");

        assertThat(code(post("/api/v1/chat/sessions", Map.of("channel", "BUYER"), null)))
                .isEqualTo("403 FORBIDDEN");
        assertThat(code(post("/api/v1/chat/sessions", Map.of("channel", "ADMIN"), null)))
                .isEqualTo("422 VALIDATION_FAILED");
    }

    @Test
    void answersThroughTheAgentAndSaves(CapturedOutput logs) throws Exception {
        String conversation = open();
        var response = send(conversation, UUID.randomUUID().toString(), TEXT);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentType()).startsWith("text/event-stream");
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).startsWith("event: turn.started\n").contains("event: intent\n");
        assertThat(body).endsWith("event: turn.completed\ndata: {}\n\n");

        var call = AGENT.calls.getFirst();
        assertThat(call.authorization()).isEqualTo("Bearer " + MockAgent.TOKEN);
        assertThat(call.body().propertyNames())
                .containsExactlyInAnyOrder(
                        "taskRunId",
                        "conversationId",
                        "turnId",
                        "channel",
                        "text",
                        "purchaseRequestId",
                        "draftVersionNo");
        assertThat(call.body().path("channel").asString()).isEqualTo("REQUESTER");
        assertThat(call.body().path("conversationId").asString()).isEqualTo(conversation);
        assertThat(call.body().path("text").asString()).isEqualTo(TEXT);
        String trace = response.getHeader("X-Trace-Id");
        assertThat(trace).isNotBlank().isEqualTo(call.traceId());

        assertThat(
                        jdbc.sql(
                                        """
                                        SELECT t.start_kind || ' ' || t.status || ' ' || t.actor || ' ' || t.trace_id
                                        FROM venfit.task_run t WHERE t.task_run_id = ?::uuid AND t.event_id = ?\
                                        """)
                                .params(
                                        call.body().path("taskRunId").asString(),
                                        call.body().path("turnId").asString())
                                .query(String.class)
                                .single())
                .isEqualTo("CHAT_TURN DONE M20101 " + trace);
        assertThat(messages(conversation)).hasSize(2);
        assertThat(messages(conversation).getFirst()).isEqualTo("USER " + TEXT);
        assertThat(messages(conversation).getLast())
                .startsWith("ASSISTANT \"" + TEXT)
                .endsWith("답하고 있습니다.");
        assertThat(logs.getAll()).doesNotContain(TEXT).doesNotContain(MockAgent.TOKEN);
    }

    @Test
    void eachPieceArrivesBeforeTheAnswerEnds() throws Exception {
        UUID conversation = UUID.fromString(open());
        var goOn = new CountDownLatch(1);
        AGENT.script =
                (turn, stream) -> {
                    stream.event("turn.started", Map.of("turnId", "t"));
                    stream.event("message.delta", Map.of("text", "첫"));
                    goOn.await(2, TimeUnit.SECONDS);
                    stream.event("message.delta", Map.of("text", "둘"));
                    stream.event("turn.completed", Map.of());
                };
        var received = new StringBuffer();
        var first = new CountDownLatch(1);
        var answer =
                CompletableFuture.runAsync(() ->
                        streams.answer(
                                conversation,
                                key(),
                                TEXT,
                                new OutputStream() {
                                    @Override
                                    public void write(int b) {
                                        throw new UnsupportedOperationException();
                                    }

                                    @Override
                                    public void write(byte[] b, int from, int length) {
                                        received.append(
                                                new String(
                                                        b, from, length, StandardCharsets.UTF_8));
                                        if (received.indexOf("첫") >= 0) {
                                            first.countDown();
                                        }
                                    }
                                }));
        assertThat(first.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(received).doesNotContain("둘").doesNotContain("turn.completed");
        goOn.countDown();
        answer.get(3, TimeUnit.SECONDS);
        assertThat(received).containsSubsequence("첫", "둘", "turn.completed");
    }

    @Test
    void sameMessageIsAnsweredOnce() throws Exception {
        AGENT.script =
                (turn, stream) -> {
                    stream.event("turn.started", Map.of("turnId", turn.path("turnId").asString()));
                    stream.event("draft.updated", Map.of("purchaseRequestId", "p", "versionNo", 1));
                    stream.event("message.delta", Map.of("text", "초안을 "));
                    Thread.sleep(300);
                    stream.event("message.delta", Map.of("text", "만들었습니다."));
                    stream.event("turn.completed", Map.of());
                };
        String conversation = open();
        String id = UUID.randomUUID().toString();
        // 답변 중에 온 같은 메시지는 끝날 때까지 기다린다.
        var together =
                List.of(1, 2).stream()
                        .map(n -> CompletableFuture.supplyAsync(() -> send(conversation, id, TEXT)))
                        .toList();
        for (var response : together) {
            assertThat(response.get(5, TimeUnit.SECONDS).getContentAsString(StandardCharsets.UTF_8))
                    .contains("turn.completed");
        }
        String again = send(conversation, id, TEXT).getContentAsString(StandardCharsets.UTF_8);
        assertThat(again)
                .containsSubsequence(
                        "turn.started",
                        "draft.updated",
                        "\"versionNo\":1",
                        "초안을 만들었습니다.",
                        "turn.completed");
        assertThat(AGENT.calls).hasSize(1);
        assertThat(messages(conversation)).hasSize(2);

        assertThat(code(send(conversation, id, "다른 문장"))).isEqualTo("409 IDEMPOTENCY_CONFLICT");
        // 같은 번호라도 다른 대화면 다른 메시지다.
        send(open(), id, TEXT);
        assertThat(AGENT.calls).hasSize(2);
    }

    @Test
    void failureBeforeTheFirstEventIsAnErrorAndCanBeSentAgain() throws Exception {
        String conversation = open();
        String id = UUID.randomUUID().toString();
        AGENT.status = 503;
        var failed = send(conversation, id, TEXT);
        assertThat(code(failed)).isEqualTo("503 POLICY_UNAVAILABLE");
        assertThat(
                        json.readTree(failed.getContentAsString())
                                .path("error")
                                .path("traceId")
                                .asString())
                .isNotBlank()
                .isEqualTo(failed.getHeader("X-Trace-Id"));
        assertThat(statuses()).containsExactly("FAILED");

        AGENT.status = 403;
        assertThat(code(send(conversation, id, TEXT))).isEqualTo("403 FORBIDDEN");

        AGENT.status = 200;
        assertThat(send(conversation, id, TEXT).getContentAsString()).contains("turn.completed");
        assertThat(statuses()).containsExactly("DONE");
        assertThat(messages(conversation)).hasSize(2);
        assertThat(AGENT.calls)
                .extracting(c -> c.body().path("taskRunId").asString())
                .hasSize(3)
                .containsOnly(AGENT.calls.getFirst().body().path("taskRunId").asString());
    }

    @Test
    void cutAnswerEndsWithoutCompletion() throws Exception {
        String conversation = open();
        AGENT.script = (turn, stream) -> stream.event("message.delta", Map.of("text", "반쪽"));
        var response = send(conversation, UUID.randomUUID().toString(), TEXT);
        assertThat(response.getContentAsString(StandardCharsets.UTF_8))
                .contains("반쪽")
                .doesNotContain("turn.completed");
        assertThat(statuses()).containsExactly("FAILED");
        assertThat(messages(conversation)).containsExactly("USER " + TEXT);
    }

    @Test
    void stalledAnswerStopsAtTheTimeLimit() throws Exception {
        String conversation = open();
        AGENT.script =
                (turn, stream) -> {
                    stream.event("message.delta", Map.of("text", "반쪽"));
                    Thread.sleep(6000);
                };
        long start = System.nanoTime();
        var response = send(conversation, UUID.randomUUID().toString(), TEXT);
        assertThat(elapsed(start)).isLessThan(5000);
        assertThat(response.getContentAsString()).doesNotContain("turn.completed");
        assertThat(statuses()).containsExactly("FAILED");
    }

    @Test
    void answerIsSavedAfterTheBrowserLeaves() throws Exception {
        String conversation = open();
        streams.answer(
                UUID.fromString(conversation),
                key(),
                TEXT,
                new OutputStream() {
                    @Override
                    public void write(int b) throws IOException {
                        throw new IOException("끊김");
                    }
                });
        assertThat(statuses()).containsExactly("DONE");
        assertThat(messages(conversation)).hasSize(2);
    }

    @Test
    void abandonedRunIsTakenOver() throws Exception {
        String conversation = open();
        String id = UUID.randomUUID().toString();
        AGENT.status = 503;
        send(conversation, id, TEXT);
        AGENT.status = 200;
        // 파드가 꺼져 끝을 적지 못한 실행
        jdbc.sql(
                        "UPDATE venfit.task_run SET status = 'RUNNING', started_at = now() - interval '1 hour'")
                .update();
        assertThat(send(conversation, id, TEXT).getContentAsString()).contains("turn.completed");
        assertThat(statuses()).containsExactly("DONE");
    }

    @Test
    void lateEndOfTheEarlierAttemptChangesNothing() throws Exception {
        String conversation = open();
        UUID id = UUID.fromString(conversation);
        String key = key();
        var earlier = turns.begin(id, key, TEXT, "t1");
        jdbc.sql("UPDATE venfit.task_run SET started_at = now() - interval '1 hour'").update();
        var later = turns.begin(id, key, TEXT, "t2");
        assertThat(later.mine()).isTrue();

        assertThat(turns.complete(id, earlier, new ChatTurns.Answer("늦은 답", List.of()))).isFalse();
        turns.fail(earlier);
        assertThat(statuses()).containsExactly("RUNNING");

        assertThat(turns.complete(id, later, new ChatTurns.Answer("답", List.of()))).isTrue();
        turns.fail(earlier);
        assertThat(statuses()).containsExactly("DONE");
        assertThat(messages(conversation)).containsExactly("USER " + TEXT, "ASSISTANT 답");
    }

    @Test
    void onlyTheOwnerWritesToAnOpenConversation() throws Exception {
        String conversation = open();
        String id = UUID.randomUUID().toString();
        send(conversation, id, TEXT);

        login("M20102", Role.REQUESTER);
        String hidden = send(conversation, UUID.randomUUID().toString(), TEXT).getContentAsString();
        assertThat(code(send(conversation, UUID.randomUUID().toString(), TEXT)))
                .isEqualTo("404 NOT_FOUND");
        String missing =
                send(UUID.randomUUID().toString(), UUID.randomUUID().toString(), TEXT)
                        .getContentAsString();
        assertThat(json.readTree(hidden).path("error").path("message"))
                .isEqualTo(json.readTree(missing).path("error").path("message"));
        login("M20101", Role.BUYER);
        assertThat(code(send(conversation, UUID.randomUUID().toString(), TEXT)))
                .isEqualTo("404 NOT_FOUND");

        login("M20101", Role.REQUESTER);
        jdbc.sql("UPDATE venfit.conversation SET status = 'CLOSED'").update();
        assertThat(code(send(conversation, UUID.randomUUID().toString(), TEXT)))
                .isEqualTo("409 SESSION_READ_ONLY");
        // 끝난 대화라도 이미 받은 답변은 다시 준다.
        assertThat(send(conversation, id, TEXT).getContentAsString()).contains("turn.completed");
        assertThat(AGENT.calls).hasSize(1);
    }

    @Test
    void expiredConversationTakesNoMessage() throws Exception {
        String conversation = open();
        String id = UUID.randomUUID().toString();
        // 오래전에 만들었어도 마지막 메시지가 보존 기간 안이면 이어서 쓴다.
        age(
                "created_at = now() - interval '200 days', last_turn_at = now() - interval '89 days 23 hours'");
        assertThat(send(conversation, id, TEXT).getContentAsString()).contains("turn.completed");

        age("last_turn_at = now() - interval '90 days'");
        assertThat(code(send(conversation, UUID.randomUUID().toString(), TEXT)))
                .isEqualTo("410 RETENTION_EXPIRED");
        assertThat(code(send(conversation, id, TEXT))).isEqualTo("410 RETENTION_EXPIRED");
        assertThat(messages(conversation)).hasSize(2);
        assertThat(statuses()).containsExactly("DONE");
        assertThat(AGENT.calls).hasSize(1);
        login("M20102", Role.REQUESTER);
        assertThat(code(send(conversation, id, TEXT))).isEqualTo("404 NOT_FOUND");

        // 메시지를 보낸 적이 없으면 만든 때부터 센다.
        login("M20101", Role.REQUESTER);
        String unused = open();
        age("created_at = now() - interval '90 days', last_turn_at = NULL");
        assertThat(code(send(unused, UUID.randomUUID().toString(), TEXT)))
                .isEqualTo("410 RETENTION_EXPIRED");
        assertThat(messages(unused)).isEmpty();
    }

    @Test
    void lineConversationDoesNotExpire() throws Exception {
        login("P20101", Role.BUYER);
        String conversation =
                jdbc.sql(
                                """
                                INSERT INTO venfit.conversation (tenant_id, emp_no, channel, purchase_request_line_id, session_key, status, created_at)
                                SELECT tenant_id, 'P20101', 'BUYER', purchase_request_line_id, 'PR-1', 'OPEN', now() - interval '200 days'
                                FROM venfit.purchase_request_line LIMIT 1 RETURNING conversation_id::text\
                                """)
                        .query(String.class)
                        .single();
        String id = UUID.randomUUID().toString();
        assertThat(send(conversation, id, TEXT).getContentAsString()).contains("turn.completed");

        age("last_turn_at = now() - interval '90 days'");
        assertThat(send(conversation, id, TEXT).getContentAsString()).contains("turn.completed");
        assertThat(AGENT.calls).hasSize(1);
        age("status = 'CLOSED'");
        assertThat(code(send(conversation, UUID.randomUUID().toString(), TEXT)))
                .isEqualTo("409 SESSION_READ_ONLY");

        // 품목행에 연결되지 않은 구매 담당자 대화는 만료한다.
        age("status = 'OPEN', purchase_request_line_id = NULL");
        assertThat(code(send(conversation, id, TEXT))).isEqualTo("410 RETENTION_EXPIRED");
    }

    @Test
    void sendingAgainAfterFailureExtendsRetention() throws Exception {
        String conversation = open();
        String id = UUID.randomUUID().toString();
        AGENT.status = 503;
        send(conversation, id, TEXT);
        age("last_turn_at = now() - interval '89 days'");

        AGENT.status = 200;
        assertThat(send(conversation, id, TEXT).getContentAsString()).contains("turn.completed");
        assertThat(
                        jdbc.sql(
                                        "SELECT last_turn_at > now() - interval '1 minute' FROM venfit.conversation WHERE conversation_id = ?::uuid")
                                .param(conversation)
                                .query(Boolean.class)
                                .single())
                .isTrue();
    }

    @Test
    void badRequestsLeaveNothing() throws Exception {
        String conversation = open();
        String path = "/api/v1/chat/sessions/" + conversation + "/messages";
        var body = Map.of("clientMessageId", UUID.randomUUID().toString(), "text", TEXT);
        assertThat(code(post(path, body, UUID.randomUUID().toString())))
                .isEqualTo("422 VALIDATION_FAILED");
        assertThat(code(post(path, body, null))).isEqualTo("422 VALIDATION_FAILED");
        assertThat(code(send(conversation, UUID.randomUUID().toString(), " ")))
                .isEqualTo("422 VALIDATION_FAILED");
        assertThat(messages(conversation)).isEmpty();
        assertThat(AGENT.calls).isEmpty();
    }

    /** 초안은 대화마다 하나를 이어 쓰고, 끝난 구매요청 뒤에는 새로 만든다. */
    @Test
    void requesterTurnsCarryTheDraftOfTheConversation() throws Exception {
        String conversation = open();
        send(conversation, key(), TEXT);
        String draft = sentDraft();
        assertThat(sentVersion()).isEqualTo(1);
        assertThat(
                        jdbc.sql(
                                        """
                                        SELECT p.status || ' ' || p.requester_emp_no || ' ' || (p.conversation_id = ?::uuid) || ' ' || (p.tenant_id = t.tenant_id)
                                        FROM venfit.purchase_request p JOIN venfit.task_run t ON t.purchase_request_id = p.purchase_request_id
                                        WHERE p.purchase_request_id = ?::uuid\
                                        """)
                                .params(conversation, draft)
                                .query(String.class)
                                .single())
                .isEqualTo("DRAFTING M20101 true true");

        // 화면이나 도구가 올린 최신 버전을 보낸다. 제출해 결과를 기다리는 것도 이어 쓴다.
        change(draft, "version = 4, status = 'RESULT_WAIT'");
        send(conversation, key(), TEXT);
        assertThat(sentDraft()).isEqualTo(draft);
        assertThat(sentVersion()).isEqualTo(4);

        // 실패한 메시지는 그사이 끝났어도 처음 연결한 것으로 다시 보낸다.
        String failed = key();
        AGENT.status = 503;
        send(conversation, failed, TEXT);
        change(draft, "status = 'CANCELLED'");
        AGENT.status = 200;
        send(conversation, failed, TEXT);
        assertThat(sentDraft()).isEqualTo(draft);

        send(conversation, key(), TEXT);
        assertThat(sentDraft()).isNotEqualTo(draft);
        assertThat(sentVersion()).isEqualTo(1);
        String second = sentDraft();
        send(open(), key(), TEXT);
        assertThat(sentDraft()).isNotIn(draft, second);
    }

    @Test
    void buyerLineTurnsCarryRequestAndLineIdsWithoutDraftVersion() throws Exception {
        login("P20101", Role.BUYER);
        String conversation =
                jdbc.sql(
                                """
                                INSERT INTO venfit.conversation (tenant_id, emp_no, channel, purchase_request_line_id, session_key, status)
                                SELECT tenant_id, 'P20101', 'BUYER', purchase_request_line_id, 'PR-1', 'OPEN'
                                FROM venfit.purchase_request_line WHERE line_no = 1 RETURNING conversation_id::text\
                                """)
                        .query(String.class)
                        .single();

        assertThat(send(conversation, key(), TEXT).getContentAsString()).contains("turn.completed");
        JsonNode body = AGENT.calls.getFirst().body();
        assertThat(body.propertyNames())
                .containsExactlyInAnyOrder(
                        "taskRunId",
                        "conversationId",
                        "turnId",
                        "channel",
                        "text",
                        "purchaseRequestId",
                        "purchaseRequestLineId");
        assertThat(body.path("purchaseRequestId").asString())
                .isEqualTo("10000000-0000-4000-8000-000000000001");
        assertThat(body.path("purchaseRequestLineId").asString())
                .isEqualTo("10000000-0000-4000-8000-000000000011");
    }

    @Test
    void buyerTurnsWithoutLineCarryNoPurchaseRequestFields() throws Exception {
        login("P20101", Role.BUYER);
        String conversation =
                json.readTree(
                                post("/api/v1/chat/sessions", Map.of("channel", "BUYER"), null)
                                        .getContentAsString())
                        .path("data")
                        .path("conversationId")
                        .asString();
        assertThat(send(conversation, key(), TEXT).getContentAsString()).contains("turn.completed");
        JsonNode body = AGENT.calls.getFirst().body();
        assertThat(body.propertyNames())
                .containsExactlyInAnyOrder(
                        "taskRunId", "conversationId", "turnId", "channel", "text");
        assertThat(body.path("channel").asString()).isEqualTo("BUYER");
        assertThat(body.path("conversationId").asString()).isEqualTo(conversation);
        assertThat(body.path("text").asString()).isEqualTo(TEXT);
        assertThat(
                        jdbc.sql("SELECT count(*) FROM venfit.purchase_request")
                                .query(Integer.class)
                                .single())
                .isEqualTo(1);
    }

    @Test
    void emptyDraftIsNotShownOrSubmitted() throws Exception {
        send(open(), key(), TEXT);
        String path = "/api/v1/purchase-requests/" + sentDraft();
        assertThat(code(mvc.perform(MockMvcRequestBuilders.get(path)).andReturn().getResponse()))
                .isEqualTo("404 NOT_FOUND");
        assertThat(
                        mvc.perform(MockMvcRequestBuilders.get("/api/v1/purchase-requests"))
                                .andReturn()
                                .getResponse()
                                .getContentAsString())
                .contains("0010001046")
                .doesNotContain(sentDraft());
        assertThat(code(post(path + "/submit", Map.of("confirmedVersionNo", 1), key())))
                .isEqualTo("409 VERSION_MISMATCH");
    }

    private void change(String draft, String columns) {
        jdbc.sql(
                        "UPDATE venfit.purchase_request SET "
                                + columns
                                + " WHERE purchase_request_id = ?::uuid")
                .param(draft)
                .update();
    }

    private static String sentDraft() {
        return AGENT.calls.getLast().body().path("purchaseRequestId").asString();
    }

    private static int sentVersion() {
        return AGENT.calls.getLast().body().path("draftVersionNo").asInt();
    }

    private static long elapsed(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private static void login(String empNo, Role... roles) {
        TempCommon.user = new CurrentUser(empNo, Set.of(roles));
    }

    private void age(String columns) {
        jdbc.sql("UPDATE venfit.conversation SET " + columns).update();
    }

    private static String key() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private String open() throws Exception {
        return json.readTree(
                        post("/api/v1/chat/sessions", Map.of("channel", "REQUESTER"), null)
                                .getContentAsString())
                .path("data")
                .path("conversationId")
                .asString();
    }

    private MockHttpServletResponse send(String conversation, String id, String text) {
        return post(
                "/api/v1/chat/sessions/" + conversation + "/messages",
                Map.of("clientMessageId", id, "text", text),
                id);
    }

    private MockHttpServletResponse post(String path, Object body, String key) {
        try {
            var request =
                    MockMvcRequestBuilders.post(path)
                            .contentType(MediaType.APPLICATION_JSON)
                            .accept(MediaType.TEXT_EVENT_STREAM, MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(body));
            if (key != null) {
                request.header("Idempotency-Key", key);
            }
            return mvc.perform(request).andReturn().getResponse();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String code(MockHttpServletResponse response) throws Exception {
        return response.getStatus()
                + " "
                + json.readTree(response.getContentAsString())
                        .path("error")
                        .path("code")
                        .asString();
    }

    private List<String> messages(String conversation) {
        return jdbc.sql(
                        "SELECT role || ' ' || content FROM venfit.chat_message WHERE conversation_id = ?::uuid ORDER BY created_at")
                .param(conversation)
                .query(String.class)
                .list();
    }

    private List<String> statuses() {
        return jdbc.sql("SELECT status FROM venfit.task_run").query(String.class).list();
    }
}
