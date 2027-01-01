package com.venfit.backend.ops;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.Data;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.Page;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 관리자와 운영 담당자가 보는 업무 실행(U-110, U-111). 작업 내용과 결과 원문은 주지 않는다. */
@RestController
@RequestMapping("/api/v1/ops/runs")
class Runs {

    enum StartKind {
        CHAT_TURN,
        USER_ACTION,
        ERP_EVENT,
        MAIL_RECEIVED,
        SCHEDULE,
        APPROVAL,
        OUTBOX
    }

    enum Status {
        PENDING,
        RUNNING,
        DONE,
        FAILED,
        STOPPED,
        HELD,
        UNROUTED
    }

    private final Access access;
    private final JdbcClient jdbc;
    private final String traceUrl;

    Runs(Access access, JdbcClient jdbc, @Value("${venfit.ops.trace-url:}") String traceUrl) {
        this.access = access;
        this.jdbc = jdbc;
        this.traceUrl = traceUrl;
    }

    record Run(
            UUID taskRunId,
            String startKind,
            String eventId,
            @JsonInclude(JsonInclude.Include.NON_NULL) UUID purchaseRequestId,
            @JsonInclude(JsonInclude.Include.NON_NULL) UUID purchaseRequestLineId,
            @JsonInclude(JsonInclude.Include.NON_NULL) UUID mailMessageId,
            @JsonInclude(JsonInclude.Include.NON_NULL) UUID chatMessageId,
            @JsonInclude(JsonInclude.Include.NON_NULL) UUID conversationId,
            @JsonInclude(JsonInclude.Include.NON_NULL) UUID turnId,
            String task,
            String status,
            @JsonInclude(JsonInclude.Include.NON_NULL) String stopReason,
            String traceId,
            OffsetDateTime startedAt,
            @JsonInclude(JsonInclude.Include.NON_NULL) OffsetDateTime endedAt) {}

    record Usage(
            String agent,
            String judgmentName,
            String modelId,
            String region,
            boolean isFallbackModel,
            int failoverStage,
            long callCount,
            Long inputTokens,
            Long outputTokens,
            BigDecimal costUsd) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Detail(
            UUID taskRunId, String status, String stopReason, List<Usage> usage, String traceUrl) {}

    private record Ended(String status, String stopReason, String traceId) {}

    /** U-110. 최신순. 기간은 실행이 등록된 한국 날짜다. */
    @GetMapping
    Page<Run> list(
            @RequestParam(required = false) UUID purchaseRequestId,
            @RequestParam(required = false) UUID purchaseRequestLineId,
            @RequestParam(required = false) UUID mailMessageId,
            @RequestParam(required = false) UUID chatMessageId,
            @RequestParam(required = false) UUID conversationId,
            @RequestParam(required = false) UUID turnId,
            @RequestParam(required = false) StartKind startKind,
            @RequestParam(required = false) Status status,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
                    LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
                    LocalDate to,
            @RequestParam(required = false) UUID cursor,
            @RequestParam(required = false) Integer limit) {
        requireOperator();
        int size = Page.limit(limit);
        var rows =
                jdbc.sql(
                                """
                                SELECT t.task_run_id, t.start_kind, t.event_id, t.purchase_request_id, t.purchase_request_line_id, t.mail_message_id, t.chat_message_id,
                                       m.conversation_id, m.turn_id, t.task, t.status, t.stop_reason, t.trace_id, t.started_at, t.ended_at
                                FROM venfit.task_run t LEFT JOIN venfit.chat_message m ON m.chat_message_id = t.chat_message_id
                                WHERE t.tenant_id = :tenant
                                  AND (:request::uuid IS NULL OR t.purchase_request_id = :request::uuid)
                                  AND (:line::uuid IS NULL OR t.purchase_request_line_id = :line::uuid)
                                  AND (:mail::uuid IS NULL OR t.mail_message_id = :mail::uuid)
                                  AND (:message::uuid IS NULL OR t.chat_message_id = :message::uuid)
                                  AND (:conversation::uuid IS NULL OR m.conversation_id = :conversation::uuid)
                                  AND (:turn::uuid IS NULL OR m.turn_id = :turn::uuid)
                                  AND (:startKind::text IS NULL OR t.start_kind = :startKind::text)
                                  AND (:status::text IS NULL OR t.status = :status::text)
                                  AND (:from::text IS NULL OR t.created_at >= :from::date::timestamp AT TIME ZONE 'Asia/Seoul')
                                  AND (:to::text IS NULL OR t.created_at < (:to::date + 1)::timestamp AT TIME ZONE 'Asia/Seoul')
                                  AND (:cursor::uuid IS NULL OR (t.created_at, t.task_run_id) <
                                       (SELECT c.created_at, c.task_run_id FROM venfit.task_run c WHERE c.tenant_id = :tenant AND c.task_run_id = :cursor::uuid))
                                ORDER BY t.created_at DESC, t.task_run_id DESC LIMIT :limit
                                """)
                        .param("tenant", access.tenantId())
                        .param("request", purchaseRequestId)
                        .param("line", purchaseRequestLineId)
                        .param("mail", mailMessageId)
                        .param("message", chatMessageId)
                        .param("conversation", conversationId)
                        .param("turn", turnId)
                        .param("startKind", startKind == null ? null : startKind.name())
                        .param("status", status == null ? null : status.name())
                        .param("from", date("from", from))
                        .param("to", date("to", to))
                        .param("cursor", cursor)
                        .param("limit", size + 1)
                        .query(Run.class)
                        .list();
        return Page.of(rows, size, Run::taskRunId);
    }

    /** U-111. 하나라도 사용량을 모르면 합계도 모르는 것(null)이다. 부르지 않은 기록(BLOCKED)은 세지 않는다. */
    @GetMapping("/{taskRunId}")
    Data<Detail> read(@PathVariable UUID taskRunId) {
        requireOperator();
        var run =
                jdbc.sql(
                                "SELECT status, stop_reason, trace_id FROM venfit.task_run WHERE tenant_id = ? AND task_run_id = ?")
                        .params(access.tenantId(), taskRunId)
                        .query(Ended.class)
                        .optional()
                        .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "대상을 찾을 수 없습니다."));
        var usage =
                jdbc.sql(
                                """
                                SELECT agent, judgment_name, model_id, region, is_fallback_model, failover_stage, count(*) AS call_count,
                                       CASE WHEN count(*) = count(input_tokens) FILTER (WHERE status <> 'STARTED') THEN sum(input_tokens) END AS input_tokens,
                                       CASE WHEN count(*) = count(output_tokens) FILTER (WHERE status <> 'STARTED') THEN sum(output_tokens) END AS output_tokens,
                                       CASE WHEN count(*) = count(cost_usd) FILTER (WHERE status <> 'STARTED') THEN sum(cost_usd) END AS cost_usd
                                FROM venfit.llm_usage WHERE tenant_id = ? AND task_run_id = ? AND status <> 'BLOCKED'
                                GROUP BY agent, judgment_name, model_id, region, is_fallback_model, failover_stage
                                ORDER BY min(created_at), agent, judgment_name, model_id, region, is_fallback_model, failover_stage
                                """)
                        .params(access.tenantId(), taskRunId)
                        .query(Usage.class)
                        .list();
        return new Data<>(
                new Detail(
                        taskRunId,
                        run.status(),
                        run.stopReason(),
                        usage,
                        traceUrl.isBlank() || run.traceId() == null
                                ? null
                                : traceUrl + run.traceId()));
    }

    private void requireOperator() {
        var roles = access.currentUser().roles();
        if (!roles.contains(Role.ADMIN) && !roles.contains(Role.OPERATOR)) {
            throw new ApiException(ErrorCode.FORBIDDEN, "접근 권한이 없습니다.");
        }
    }

    /** 1~9999년 밖은 PostgreSQL이 다르게 읽는다. */
    private static String date(String field, LocalDate date) {
        if (date != null && (date.getYear() < 1 || date.getYear() > 9999)) {
            throw new ApiException(ErrorCode.INVALID_QUERY, "검색 조건을 확인해 주세요.", List.of(field));
        }
        return date == null ? null : date.toString();
    }
}
