package com.venfit.backend.auth;

import static java.util.Map.entry;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.RequestTrace;
import com.venfit.backend.common.ToolCallers;
import com.venfit.backend.common.ToolCallers.Agent;
import com.venfit.backend.common.ToolRun;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 도구를 부른 실행이 진행 중인지, 품목행과 작업에 맞는 에이전트인지, 시작한 직원에게 지금 권한이 있는지(자동 작업이면 그 작업에 허용된 도구인지) 확인한다. 요청자 도구와
 * lineOptional인 도구는 대상 없이도 부를 수 있지만, 헤더로 왔거나 실행에 연결된 대상은 모두 확인한다.
 */
@Component
class ToolGuard implements HandlerInterceptor {

    private static final String SYSTEM = "SYSTEM";

    /** 백엔드가 이벤트나 예약으로 시작한 실행의 start_kind. */
    private static final Set<String> AUTOMATIC = Set.of("ERP_EVENT", "MAIL_RECEIVED", "SCHEDULE");

    private static final Set<Agent> RECOMMENDATION = Set.of(Agent.RECOMMENDATION, Agent.METADATA);

    private static final Set<Agent> QUOTATION = Set.of(Agent.QUOTATION);

    private static final Set<Agent> NEGOTIATION = Set.of(Agent.NEGOTIATION);

    /** 작업을 맡는 에이전트(API 명세 R-02의 작업별 설명). 여기 없는 작업은 도구를 쓸 수 없다. */
    private static final Map<String, Set<Agent>> TASK_AGENTS =
            Map.ofEntries(
                    // 채팅은 오케스트레이터가 업무 에이전트와 ERP 전송 준비에 맡길 수 있다
                    entry("CHAT", EnumSet.complementOf(EnumSet.of(Agent.EVENT))),
                    entry("VENDOR_RECOMMEND", RECOMMENDATION),
                    entry("RECOMMEND_MORE", RECOMMENDATION),
                    entry("RECOMMEND_RERUN", RECOMMENDATION),
                    entry("EVIDENCE_COLLECT", RECOMMENDATION),
                    entry("RFQ_DRAFT", QUOTATION),
                    entry("REMINDER_DRAFT", QUOTATION),
                    entry("REINQUIRY_DRAFT", QUOTATION),
                    entry("NOTICE_DRAFT", QUOTATION),
                    entry("QUOTE_EXTRACT", Set.of(Agent.QUOTATION, Agent.EVENT)),
                    entry("QUOTE_COMPARE", QUOTATION),
                    entry("NEGO_TARGET", NEGOTIATION),
                    entry("NEGOTIATION_DRAFT", NEGOTIATION),
                    entry("LEGAL_REVIEW", NEGOTIATION),
                    entry("FINAL_REVIEW", Set.of(Agent.HANDOFF)));

    private final JdbcClient jdbc;

    private final LiveLogins logins;

    private final UUID tenantId;

    ToolGuard(JdbcClient jdbc, LiveLogins logins, @Value("${venfit.tenant-id}") UUID tenantId) {
        this.jdbc = jdbc;
        this.logins = logins;
        this.tenantId = tenantId;
    }

    @Override
    public boolean preHandle(
            HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!(handler instanceof HandlerMethod method)) {
            return true; // 없는 주소라 404로 끝난다
        }
        ToolCallers callers = method.getMethodAnnotation(ToolCallers.class);
        boolean everyRun = callers != null && callers.everyRun();
        boolean requester = callers != null && callers.role() == Role.REQUESTER;
        UUID runId = id(request, "X-Run-Id");
        boolean lineOptional = requester || callers != null && callers.lineOptional();
        UUID lineId =
                lineOptional || everyRun
                        ? optionalId(request, "X-Pr-Line-Id")
                        : id(request, "X-Pr-Line-Id");
        UUID requestId = requester || everyRun ? optionalId(request, "X-Pr-Id") : null;
        Run run =
                jdbc.sql(
                                """
                                SELECT t.start_kind, t.task, t.actor, t.status,
                                       COALESCE(t.purchase_request_line_id, CASE WHEN ? AND c.channel = 'BUYER' THEN c.purchase_request_line_id END) AS line_id,
                                       t.purchase_request_id AS request_id, c.channel, t.trace_id
                                FROM venfit.task_run t
                                LEFT JOIN venfit.chat_message m ON m.chat_message_id = t.chat_message_id
                                LEFT JOIN venfit.conversation c ON c.conversation_id = m.conversation_id AND c.tenant_id = t.tenant_id AND c.emp_no = t.actor
                                WHERE t.task_run_id = ? AND t.tenant_id = ?\
                                """)
                        .params(everyRun, runId, tenantId)
                        .query(Run.class)
                        .optional()
                        .orElseThrow(ToolGuard::notFound);
        if (everyRun) {
            requester = Role.REQUESTER.name().equals(run.channel());
            lineOptional = run.channel() != null;
            if (!lineOptional) {
                id(request, "X-Pr-Line-Id"); // 채팅이 아니면 품목행이 있어야 한다
            }
        }
        Role role = requester ? Role.REQUESTER : Role.BUYER;
        // 헤더를 빼도 실행에 연결된 대상은 확인한다
        if (lineOptional && lineId == null) {
            lineId = run.lineId();
        }
        if (requester || everyRun) {
            requestId = requestId == null ? run.requestId() : requestId;
        }
        if (!"RUNNING".equals(run.status()) && (callers == null || !callers.endedRuns())) {
            throw notAllowed("진행 중인 실행이 아닙니다.");
        }
        if (run.lineId() != null && !run.lineId().equals(lineId)
                || (requester || everyRun)
                        && run.requestId() != null
                        && !run.requestId().equals(requestId)) {
            throw notFound();
        }
        String agent = request.getHeader("X-Agent-Id");
        if (callers == null
                || Arrays.stream(callers.value())
                        .noneMatch(a -> a.name().toLowerCase(Locale.ROOT).equals(agent))) {
            throw notAllowed("이 에이전트가 쓸 수 없는 도구입니다.");
        }
        if (TASK_AGENTS.getOrDefault(run.task(), Set.of()).stream()
                .noneMatch(a -> a.name().toLowerCase(Locale.ROOT).equals(agent))) {
            throw notAllowed("이 작업을 맡은 에이전트가 아닙니다.");
        }
        // 두 역할을 모두 가진 직원도 다른 역할의 채팅에서는 쓸 수 없다
        if (lineOptional && !role.name().equals(run.channel())) {
            throw notAllowed((requester ? "요청자" : "구매 담당자") + " 채팅에서만 쓸 수 있는 도구입니다.");
        }
        if (SYSTEM.equals(run.actor())) {
            // 직원이 시작한 실행은 사번이 SYSTEM이어도 자동 작업이 되지 않는다
            if (!AUTOMATIC.contains(run.startKind())
                    || !List.of(callers.systemTasks()).contains(run.task())) {
                throw notAllowed("이 자동 작업이 쓸 수 없는 도구입니다.");
            }
            if (run.lineId() == null) {
                throw notFound();
            }
        } else if (run.actor() == null
                || !logins.roles(run.actor()).contains(role)
                || !owns(
                        run,
                        requester || everyRun ? requestId : run.requestId(),
                        lineId,
                        requester,
                        lineOptional)) {
            throw notFound();
        }
        if (run.traceId() != null && !run.traceId().isBlank()) {
            MDC.put(RequestTrace.KEY, run.traceId());
            response.setHeader(RequestTrace.HEADER, run.traceId());
        }
        if (everyRun && lineId != null) {
            request.setAttribute(ToolRun.LINE_ID, lineId);
        }
        request.setAttribute(ToolRun.NAME, new ToolRun(runId, run.task(), run.actor()));
        return true;
    }

    private boolean owns(
            Run run, UUID requestId, UUID lineId, boolean requester, boolean lineOptional) {
        if (requestId == null && lineId == null) {
            return lineOptional; // 아직 대상이 없는 채팅
        }
        return jdbc.sql(
                        """
                        SELECT EXISTS (
                            SELECT 1 FROM venfit.purchase_request p
                            LEFT JOIN venfit.purchase_request_line l
                                ON l.purchase_request_id = p.purchase_request_id AND l.tenant_id = p.tenant_id AND l.purchase_request_line_id = :line::uuid
                            WHERE p.tenant_id = :tenant
                              AND CASE WHEN :requester THEN p.requester_emp_no ELSE p.buyer_emp_no END = :actor
                              AND p.purchase_request_id = COALESCE(:request::uuid, l.purchase_request_id)
                              AND (:line::uuid IS NULL OR l.purchase_request_line_id IS NOT NULL))\
                        """)
                .param("line", lineId)
                .param("tenant", tenantId)
                .param("requester", requester)
                .param("actor", run.actor())
                .param("request", requestId)
                .query(Boolean.class)
                .single();
    }

    private static UUID optionalId(HttpServletRequest request, String name) {
        return request.getHeader(name) == null ? null : id(request, name);
    }

    private static UUID id(HttpServletRequest request, String name) {
        String value = request.getHeader(name);
        try {
            return UUID.fromString(value == null ? "" : value);
        } catch (IllegalArgumentException e) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED, "필수 헤더가 없거나 형식이 잘못됐습니다.", List.of(name));
        }
    }

    private static ApiException notAllowed(String message) {
        return new ApiException(ErrorCode.ACTION_NOT_ALLOWED, message);
    }

    private static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "대상을 찾을 수 없습니다.");
    }

    private record Run(
            String startKind,
            String task,
            String actor,
            String status,
            UUID lineId,
            UUID requestId,
            String channel,
            String traceId) {}
}
