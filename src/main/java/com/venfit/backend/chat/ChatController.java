package com.venfit.backend.chat;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.Data;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.Page;
import com.venfit.backend.purchase.ScopeConsents;
import com.venfit.backend.rfq.RfqLines;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.io.IOException;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.format.annotation.DateTimeFormat.ISO;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/chat/sessions")
class ChatController {

    private final ChatTurns turns;
    private final ChatStreams streams;
    private final ChatHistory history;
    private final ScopeConsents consents;
    private final Access access;

    ChatController(
            ChatTurns turns,
            ChatStreams streams,
            ChatHistory history,
            ScopeConsents consents,
            Access access) {
        this.turns = turns;
        this.streams = streams;
        this.history = history;
        this.consents = consents;
        this.access = access;
    }

    record Open(@NotNull ChatTurns.Channel channel) {}

    record Message(@NotBlank String clientMessageId, @NotBlank String text) {}

    record Consent(@NotNull UUID turnId, @NotNull ScopeConsents.Consent consent) {}

    /** U-001 */
    @PostMapping
    Data<ChatTurns.Session> open(@Valid @RequestBody Open request) {
        return new Data<>(turns.open(request.channel()));
    }

    /** U-003 */
    @GetMapping
    Page<ChatHistory.Summary> list(
            @RequestParam(required = false) String itemCode,
            @RequestParam(required = false) String itemName,
            @RequestParam(required = false) String prNo,
            @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        return history.list(
                access.currentUser(),
                new ChatHistory.Filter(itemCode, itemName, prNo, from, to),
                cursor,
                limit);
    }

    /** U-004 */
    @GetMapping("/{conversationId}")
    Data<ChatHistory.Detail> detail(@PathVariable UUID conversationId) {
        return new Data<>(history.detail(conversationId));
    }

    /** U-005 */
    @PostMapping("/{conversationId}/resume")
    Data<ChatHistory.Resumed> resume(@PathVariable UUID conversationId) {
        return new Data<>(history.resume(conversationId));
    }

    /**
     * U-002. 답변이 끝날 때까지 요청 스레드에서 바로 쓴다. shortcut: 동시에 답하는 대화가 Tomcat 스레드 수(200)까지다, 넘으면 비동기로 바꾼다.
     */
    @PostMapping("/{conversationId}/messages")
    void send(
            @PathVariable UUID conversationId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody Message message,
            HttpServletResponse response)
            throws IOException {
        String key = RfqLines.key(idempotencyKey);
        if (!key.equals(RfqLines.key(message.clientMessageId(), "clientMessageId"))) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED, "Idempotency-Key가 clientMessageId와 다릅니다.");
        }
        response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Accel-Buffering", "no");
        streams.answer(conversationId, key, message.text(), response.getOutputStream());
    }

    /** U-015. 품목은 요청으로 받지 않고 그 턴에 저장된 것만 쓴다. */
    @PostMapping("/{conversationId}/scope-consent")
    Data<ScopeConsents.Result> consent(
            @PathVariable UUID conversationId, @Valid @RequestBody Consent request) {
        var asked = turns.consentAsked(conversationId, request.turnId());
        return new Data<>(
                consents.answer(
                        asked.purchaseRequestId(),
                        request.turnId(),
                        request.consent(),
                        asked.event()));
    }
}
