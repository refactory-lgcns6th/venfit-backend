package com.venfit.backend.chat;

import com.venfit.backend.agentclient.AgentChat;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.Tasks;
import com.venfit.backend.common.Tasks.TaskCommand;
import com.venfit.backend.purchase.PrDrafts;
import com.venfit.backend.purchase.PrDrafts.Draft;
import com.venfit.backend.rfq.RfqLines;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** 대화와 턴의 저장. 한 턴은 질문과 답변(chat_message)과 실행(task_run) 하나다. */
@Service
class ChatTurns {

    // shortcut: 명세의 기본 보존 기간이다, app_config의 retention 형식이 정해지면 거기서 읽는다
    static final int RETENTION_DAYS = 90;

    private static final TypeReference<List<AgentChat.Event>> EVENTS = new TypeReference<>() {};

    private final Access access;
    private final JdbcClient jdbc;
    private final Tasks tasks;
    private final PrDrafts drafts;
    private final JsonMapper json;
    private final Duration turnTimeout;

    ChatTurns(
            Access access,
            JdbcClient jdbc,
            Tasks tasks,
            PrDrafts drafts,
            JsonMapper json,
            @Value("${venfit.chat.turn-timeout}") Duration turnTimeout) {
        this.access = access;
        this.jdbc = jdbc;
        this.tasks = tasks;
        this.drafts = drafts;
        this.json = json;
        this.turnTimeout = turnTimeout;
    }

    enum Channel {
        REQUESTER(Role.REQUESTER),
        BUYER(Role.BUYER);

        final Role role;

        Channel(Role role) {
            this.role = role;
        }
    }

    /** 보존 기간은 마지막 메시지부터 센다. expiresAt은 메시지를 보내지 않았을 때의 만료 시각이고, 보낼 때마다 늦춰진다. */
    record Session(UUID conversationId, Channel channel, Instant expiresAt) {}

    /** attempt가 0이면 이 요청이 시작한 실행이 아니다. draft는 요청자 채팅에만 있다. */
    record Turn(
            UUID turnId,
            UUID taskRunId,
            String channel,
            int attempt,
            Draft draft,
            UUID purchaseRequestId,
            UUID purchaseRequestLineId) {

        boolean mine() {
            return attempt > 0;
        }
    }

    /** 끝난 답변. events는 message.delta와 시작·종료를 뺀 나머지다. */
    record Answer(String text, List<AgentChat.Event> events) {}

    /** 동의를 물은 턴. event는 scope.consent.required의 내용이다. */
    record ConsentAsked(UUID purchaseRequestId, String event) {}

    private record Conversation(
            String channel,
            String status,
            boolean expired,
            UUID purchaseRequestId,
            UUID purchaseRequestLineId) {}

    private record Run(
            UUID taskRunId, String status, String question, int attemptCount, boolean overdue) {}

    Session open(Channel channel) {
        CurrentUser user = access.currentUser();
        if (!user.roles().contains(channel.role)) {
            throw new ApiException(ErrorCode.FORBIDDEN, "이 대화를 시작할 권한이 없습니다.");
        }
        UUID id =
                jdbc.sql(
                                "INSERT INTO venfit.conversation (tenant_id, emp_no, channel, status) VALUES (?, ?, ?, 'OPEN') RETURNING conversation_id")
                        .params(access.tenantId(), user.empNo(), channel.name())
                        .query(UUID.class)
                        .single();
        return new Session(id, channel, Instant.now().plus(RETENTION_DAYS, ChronoUnit.DAYS));
    }

    /**
     * 질문을 저장하고 실행을 시작 상태로 만든다. 같은 메시지를 다시 받으면 저장한 것을 돌려주고, 실패했거나 제한 시간이 지나도록 끝나지 않은 실행만 같은
     * taskRunId로 다시 시작한다.
     */
    @Transactional
    Turn begin(UUID conversationId, String key, String text, String traceId) {
        CurrentUser user = access.currentUser();
        // 같은 대화의 요청을 한 줄로 세운다. 같은 메시지가 동시에 와도 실행은 하나다.
        Conversation conversation =
                jdbc.sql(
                                """
                                SELECT c.channel, c.status, l.purchase_request_id, l.purchase_request_line_id,
                                       c.purchase_request_line_id IS NULL AND COALESCE(c.last_turn_at, c.created_at) <= now() - make_interval(days => ?) AS expired
                                FROM venfit.conversation c LEFT JOIN venfit.purchase_request_line l
                                  ON c.channel = 'BUYER' AND l.tenant_id = c.tenant_id AND l.purchase_request_line_id = c.purchase_request_line_id
                                WHERE c.conversation_id = ? AND c.tenant_id = ? AND c.emp_no = ? FOR UPDATE OF c\
                                """)
                        .params(RETENTION_DAYS, conversationId, access.tenantId(), user.empNo())
                        .query(Conversation.class)
                        .optional()
                        .filter(c -> user.roles().contains(Channel.valueOf(c.channel()).role))
                        .orElseThrow(RfqLines::notFound);
        // 품목별 대화는 만료하지 않는다. 등록할 때 한 번만 만들어져 사용자가 새로 열 수 없다.
        if (conversation.expired()) {
            throw new ApiException(ErrorCode.RETENTION_EXPIRED, "보존 기간이 지난 대화입니다. 새 대화를 시작해 주세요.");
        }
        // clientMessageId를 둘 칸이 없어 언제나 같은 턴 번호가 나오게 한다.
        UUID turnId =
                UUID.nameUUIDFromBytes(
                        (conversationId + "/" + key).getBytes(StandardCharsets.UTF_8));
        Run run =
                jdbc.sql(
                                """
                                SELECT t.task_run_id, t.status, m.content AS question, t.attempt_count,
                                       t.started_at < now() - make_interval(secs => ?) AS overdue
                                FROM venfit.task_run t JOIN venfit.chat_message m ON m.chat_message_id = t.chat_message_id
                                WHERE t.tenant_id = ? AND t.event_id = ? AND t.task = 'CHAT'\
                                """)
                        .params(
                                turnTimeout.plusMinutes(1).toSeconds(),
                                access.tenantId(),
                                turnId.toString())
                        .query(Run.class)
                        .optional()
                        .orElse(null);
        if (run != null && !run.question().equals(text)) {
            throw new ApiException(ErrorCode.IDEMPOTENCY_CONFLICT, "같은 키로 다른 메시지를 보냈습니다.");
        }
        if (run != null
                && ("DONE".equals(run.status())
                        || "RUNNING".equals(run.status()) && !run.overdue())) {
            return new Turn(turnId, run.taskRunId(), conversation.channel(), 0, null, null, null);
        }
        if (!"OPEN".equals(conversation.status())) {
            throw new ApiException(ErrorCode.SESSION_READ_ONLY, "끝난 대화입니다. 새 대화를 시작해 주세요.");
        }
        UUID taskRunId =
                run != null ? run.taskRunId() : create(conversationId, turnId, text, user.empNo());
        int attempt = run == null ? 1 : run.attemptCount() + 1;
        jdbc.sql(
                        """
                        UPDATE venfit.task_run SET status = 'RUNNING', trace_id = ?, attempt_count = ?, started_at = now(), ended_at = NULL, updated_at = now()
                        WHERE task_run_id = ?\
                        """)
                .params(traceId, attempt, taskRunId)
                .update();
        jdbc.sql(
                        "UPDATE venfit.conversation SET last_turn_at = now(), updated_at = now() WHERE conversation_id = ?")
                .param(conversationId)
                .update();
        Draft draft =
                Channel.REQUESTER.name().equals(conversation.channel())
                        ? drafts.open(conversationId, taskRunId, user.empNo())
                        : null;
        return new Turn(
                turnId,
                taskRunId,
                conversation.channel(),
                attempt,
                draft,
                conversation.purchaseRequestId(),
                conversation.purchaseRequestLineId());
    }

    private UUID create(UUID conversationId, UUID turnId, String text, String empNo) {
        UUID question = message(conversationId, turnId, "USER", text, null);
        UUID taskRunId =
                tasks.enqueue(
                        new TaskCommand(
                                "CHAT_TURN",
                                turnId.toString(),
                                "CHAT",
                                null,
                                empNo,
                                Map.of("conversationId", conversationId)));
        jdbc.sql("UPDATE venfit.task_run SET chat_message_id = ? WHERE task_run_id = ?")
                .params(question, taskRunId)
                .update();
        return taskRunId;
    }

    /** 답변을 저장하고 끝낸다. 그사이 다른 요청이 이 실행을 다시 시작했으면 저장하지 않고 false를 준다. */
    @Transactional
    boolean complete(UUID conversationId, Turn turn, Answer answer) {
        if (!end(turn, "DONE")) {
            return false;
        }
        message(
                conversationId,
                turn.turnId(),
                "ASSISTANT",
                answer.text(),
                answer.events().isEmpty() ? null : json.writeValueAsString(answer.events()));
        return true;
    }

    void fail(Turn turn) {
        end(turn, "FAILED");
    }

    private boolean end(Turn turn, String status) {
        return jdbc.sql(
                                "UPDATE venfit.task_run SET status = ?, ended_at = now(), updated_at = now() WHERE task_run_id = ? AND status = 'RUNNING' AND attempt_count = ?")
                        .params(status, turn.taskRunId(), turn.attempt())
                        .update()
                == 1;
    }

    boolean running(Turn turn) {
        return "RUNNING"
                .equals(
                        jdbc.sql("SELECT status FROM venfit.task_run WHERE task_run_id = ?")
                                .param(turn.taskRunId())
                                .query(String.class)
                                .single());
    }

    /** 저장한 답변. 실패한 턴이면 null이다. */
    Answer answer(Turn turn) {
        return jdbc.sql(
                        "SELECT content, ui_payload FROM venfit.chat_message WHERE turn_id = ? AND role = 'ASSISTANT'")
                .param(turn.turnId())
                .query((rs, i) -> {
                    String events = rs.getString("ui_payload");
                    return new Answer(
                            rs.getString("content"),
                            events == null ? List.of() : json.readValue(events, EVENTS));
                })
                .optional()
                .orElse(null);
    }

    /** 본인의 요청 대화에서 용역 제외 동의를 물은 턴을 찾는다. */
    ConsentAsked consentAsked(UUID conversationId, UUID turnId) {
        record Asked(UUID purchaseRequestId, String uiPayload, boolean expired) {}
        CurrentUser user = access.currentUser();
        if (!user.roles().contains(Role.REQUESTER)) {
            throw new ApiException(ErrorCode.FORBIDDEN, "구매 요청자만 할 수 있습니다.");
        }
        Asked asked =
                jdbc.sql(
                                """
                                SELECT t.purchase_request_id, m.ui_payload::text AS ui_payload,
                                       COALESCE(c.last_turn_at, c.created_at) <= now() - make_interval(days => ?) AS expired
                                FROM venfit.conversation c
                                JOIN venfit.chat_message m ON m.conversation_id = c.conversation_id AND m.role = 'ASSISTANT' AND m.ui_payload IS NOT NULL
                                JOIN venfit.task_run t ON t.tenant_id = c.tenant_id AND t.event_id = m.turn_id::text AND t.task = 'CHAT' AND t.purchase_request_id IS NOT NULL
                                WHERE c.conversation_id = ? AND c.tenant_id = ? AND c.emp_no = ? AND c.channel = 'REQUESTER' AND m.turn_id = ?\
                                """)
                        .params(
                                RETENTION_DAYS,
                                conversationId,
                                access.tenantId(),
                                user.empNo(),
                                turnId)
                        .query(Asked.class)
                        .optional()
                        .orElseThrow(RfqLines::notFound);
        String event =
                json.readValue(asked.uiPayload(), EVENTS).stream()
                        .filter(e -> "scope.consent.required".equals(e.type()))
                        .map(AgentChat.Event::data)
                        .findFirst()
                        .orElseThrow(RfqLines::notFound);
        if (asked.expired()) {
            throw new ApiException(ErrorCode.RETENTION_EXPIRED, "보존 기간이 지난 대화입니다. 새 대화를 시작해 주세요.");
        }
        return new ConsentAsked(asked.purchaseRequestId(), event);
    }

    private UUID message(
            UUID conversationId, UUID turnId, String role, String content, String uiPayload) {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.chat_message (tenant_id, conversation_id, turn_id, role, content, ui_payload)
                        VALUES (?, ?, ?, ?, ?, ?::jsonb) RETURNING chat_message_id\
                        """)
                .params(access.tenantId(), conversationId, turnId, role, content, uiPayload)
                .query(UUID.class)
                .single();
    }
}
