package com.venfit.backend.chat;

import com.venfit.backend.agentclient.AgentChat;
import com.venfit.backend.agentclient.AgentChat.Event;
import com.venfit.backend.chat.ChatTurns.Answer;
import com.venfit.backend.chat.ChatTurns.Turn;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.purchase.PrDrafts.Draft;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/** R-01의 이벤트를 화면에 그대로 넘기면서 답변을 모은다. 대화 내용은 로그에 남기지 않는다. */
@Service
class ChatStreams {

    private static final Logger log = LoggerFactory.getLogger(ChatStreams.class);

    private final ChatTurns turns;
    private final AgentChat agent;
    private final JsonMapper json;
    private final Duration turnTimeout;

    ChatStreams(
            ChatTurns turns,
            AgentChat agent,
            JsonMapper json,
            @Value("${venfit.chat.turn-timeout}") Duration turnTimeout) {
        this.turns = turns;
        this.agent = agent;
        this.json = json;
        this.turnTimeout = turnTimeout;
    }

    /**
     * 첫 이벤트를 보내기 전의 실패는 예외로 알린다. 그 뒤의 실패는 알릴 이벤트가 명세에 없어 turn.completed 없이 끝낸다. 화면은 이를 끊긴 답변으로 본다.
     */
    void answer(UUID conversationId, String key, String text, OutputStream out) {
        String trace = MDC.get("trace_id");
        Turn turn = turns.begin(conversationId, key, text, trace);
        var browser = new Browser(out);
        if (!turn.mine()) {
            replay(turn, browser);
            return;
        }
        var relay = new Relay(conversationId, turn, browser);
        Draft draft = turn.draft();
        try {
            agent.send(
                    new AgentChat.Turn(
                            turn.taskRunId(),
                            conversationId,
                            turn.turnId(),
                            turn.channel(),
                            text,
                            draft == null ? turn.purchaseRequestId() : draft.purchaseRequestId(),
                            turn.purchaseRequestLineId(),
                            draft == null ? null : draft.versionNo()),
                    trace,
                    relay::accept);
            if (relay.completed) {
                return;
            }
            log.warn("에이전트가 답변을 끝내지 않고 연결을 닫음. taskRunId={}", turn.taskRunId());
        } catch (IOException | RuntimeException e) {
            if (relay.completed) {
                return; // 답변은 이미 저장했다
            }
            // 메시지에 요청 본문이 섞일 수 있어 종류만 남긴다. IllegalStateException은 AgentChat이 상태 코드만 적는다.
            log.warn(
                    "에이전트 채팅 호출 실패. taskRunId={} 원인={}",
                    turn.taskRunId(),
                    e.getClass() == IllegalStateException.class
                            ? e.getMessage()
                            : e.getClass().getSimpleName());
            if (e instanceof ApiException refused && !browser.started) {
                turns.fail(turn);
                throw refused;
            }
        }
        turns.fail(turn);
        if (!browser.started) {
            throw new ApiException(
                    ErrorCode.POLICY_UNAVAILABLE, "벤핏이 지금 답할 수 없습니다. 잠시 후 다시 시도해 주세요.");
        }
    }

    /** 이미 받은 메시지. 답변 중이면 끝날 때까지 기다렸다가 저장한 답변을 보낸다. */
    private void replay(Turn turn, Browser browser) {
        browser.send(
                new Event(
                        "turn.started", json.writeValueAsString(Map.of("turnId", turn.turnId()))));
        Instant until = Instant.now().plus(turnTimeout);
        try {
            while (turns.running(turn) && Instant.now().isBefore(until)) {
                Thread.sleep(500);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        Answer answer = turns.answer(turn);
        if (answer == null) {
            return;
        }
        answer.events().forEach(browser::send);
        browser.send(
                new Event("message.delta", json.writeValueAsString(Map.of("text", answer.text()))));
        browser.send(new Event("turn.completed", "{}"));
    }

    private class Relay {

        private final UUID conversationId;
        private final Turn turn;
        private final Browser browser;
        private final StringBuilder text = new StringBuilder();
        private final ArrayList<Event> events = new ArrayList<>();
        private boolean completed;

        Relay(UUID conversationId, Turn turn, Browser browser) {
            this.conversationId = conversationId;
            this.turn = turn;
            this.browser = browser;
        }

        void accept(Event event) {
            if (completed) {
                return;
            }
            switch (event.type()) {
                case "turn.started" -> {}
                case "message.delta" ->
                        text.append(json.readTree(event.data()).path("text").asString(""));
                case "turn.completed" -> {
                    // 화면이 끝났다고 보기 전에 저장한다.
                    if (!turns.complete(
                            conversationId, turn, new Answer(text.toString(), events))) {
                        throw new IllegalStateException("다시 시작된 실행");
                    }
                    completed = true;
                }
                default -> events.add(event);
            }
            browser.send(event);
        }
    }

    /** 화면이 연결을 끊어도 예외를 내지 않는다. 에이전트의 답변은 끝까지 받아 저장한다. */
    private static class Browser {

        private final OutputStream out;
        private boolean started;
        private boolean gone;

        Browser(OutputStream out) {
            this.out = out;
        }

        void send(Event event) {
            if (gone) {
                return;
            }
            started = true;
            try {
                out.write(
                        ("event: "
                                        + event.type()
                                        + "\ndata: "
                                        + event.data().replace("\n", "\ndata: ")
                                        + "\n\n")
                                .getBytes(StandardCharsets.UTF_8));
                out.flush();
            } catch (IOException e) {
                gone = true;
            }
        }
    }
}
