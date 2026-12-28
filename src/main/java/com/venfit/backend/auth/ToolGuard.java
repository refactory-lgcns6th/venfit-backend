package com.venfit.backend.auth;

import static java.util.Map.entry;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 도구를 부른 실행이 진행 중인지, 품목행과 작업에 맞는 에이전트인지, 시작한 직원에게 지금 권한이 있는지(자동 작업이면 그 작업에 허용된 도구인지) 확인한다.
 * shortcut: 지금 도구는 모두 구매 담당자의 품목행을 다룬다. 요청자용이나 품목행이 없는 도구를 더할 때 ToolCallers에 역할과 범위를 더한다.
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
        UUID runId = id(request, "X-Run-Id");
        UUID lineId = id(request, "X-Pr-Line-Id");
        Run run =
                jdbc.sql(
                                "SELECT start_kind, task, actor, status, purchase_request_line_id AS line_id, purchase_request_id AS request_id FROM venfit.task_run WHERE task_run_id = ? AND tenant_id = ?")
                        .params(runId, tenantId)
                        .query(Run.class)
                        .optional()
                        .orElseThrow(ToolGuard::notFound);
        ToolCallers callers = method.getMethodAnnotation(ToolCallers.class);
        if (!"RUNNING".equals(run.status()) && (callers == null || !callers.endedRuns())) {
            throw notAllowed("진행 중인 실행이 아닙니다.");
        }
        if (run.lineId() != null && !run.lineId().equals(lineId)) {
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
                || !logins.roles(run.actor()).contains(Role.BUYER)
                || !owns(run, lineId)) {
            throw notFound();
        }
        request.setAttribute(ToolRun.NAME, new ToolRun(runId, run.task(), run.actor()));
        return true;
    }

    private boolean owns(Run run, UUID lineId) {
        return jdbc.sql(
                        """
                        SELECT EXISTS (
                            SELECT 1 FROM venfit.purchase_request_line l
                            JOIN venfit.purchase_request p ON p.purchase_request_id = l.purchase_request_id
                            WHERE l.purchase_request_line_id = :line AND l.tenant_id = :tenant AND p.buyer_emp_no = :actor
                              AND p.purchase_request_id = COALESCE(:request::uuid, p.purchase_request_id))\
                        """)
                .param("line", lineId)
                .param("tenant", tenantId)
                .param("actor", run.actor())
                .param("request", run.requestId())
                .query(Boolean.class)
                .single();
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
            UUID requestId) {}
}
