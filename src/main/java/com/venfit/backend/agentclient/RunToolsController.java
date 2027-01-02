package com.venfit.backend.agentclient;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.Data;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.ToolCallers;
import com.venfit.backend.common.ToolCallers.Agent;
import com.venfit.backend.common.ToolRun;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 실행 자체를 다루는 도구 API. */
@RestController
@RequestMapping("/tools/v1/runs")
class RunToolsController {

    private final RunFinishes finishes;
    private final ModelUsage usage;

    RunToolsController(RunFinishes finishes, ModelUsage usage) {
        this.finishes = finishes;
        this.usage = usage;
    }

    record Finish(RunFinishes.Status status, @Pattern(regexp = "[^\\x00]*") String reason) {}

    /** T-34 */
    @ToolCallers(
            value = {Agent.RECOMMENDATION, Agent.QUOTATION, Agent.NEGOTIATION, Agent.HANDOFF},
            systemTasks = {"VENDOR_RECOMMEND", "REMINDER_DRAFT", "QUOTE_COMPARE"},
            endedRuns = true)
    @PostMapping("/{taskRunId}/finish")
    Data<RunFinishes.Finished> finish(
            @RequestAttribute(ToolRun.NAME) ToolRun run,
            @PathVariable UUID taskRunId,
            @Valid @RequestBody Finish request) {
        requireOwn(run, taskRunId);
        return new Data<>(finishes.finish(taskRunId, request.status(), request.reason()));
    }

    /** T-24 */
    @ToolCallers(
            value = {
                Agent.REQUESTER,
                Agent.BUYER,
                Agent.INTAKE,
                Agent.RECOMMENDATION,
                Agent.METADATA,
                Agent.QUOTATION,
                Agent.NEGOTIATION,
                Agent.HANDOFF,
                Agent.EVENT
            },
            systemTasks = {"VENDOR_RECOMMEND", "REMINDER_DRAFT", "QUOTE_COMPARE", "QUOTE_EXTRACT"},
            everyRun = true)
    @GetMapping("/{taskRunId}/budget")
    Data<ModelUsage.Budget> budget(
            @RequestAttribute(ToolRun.NAME) ToolRun run,
            @PathVariable UUID taskRunId,
            @RequestHeader(name = "X-Pr-Id", required = false) UUID requestId,
            @RequestAttribute(name = ToolRun.LINE_ID, required = false) UUID lineId) {
        requireOwn(run, taskRunId);
        return new Data<>(usage.budget(run, requestId, lineId));
    }

    /** T-33 */
    @ToolCallers(
            value = {
                Agent.REQUESTER,
                Agent.BUYER,
                Agent.INTAKE,
                Agent.RECOMMENDATION,
                Agent.METADATA,
                Agent.QUOTATION,
                Agent.NEGOTIATION,
                Agent.HANDOFF,
                Agent.EVENT
            },
            systemTasks = {"VENDOR_RECOMMEND", "REMINDER_DRAFT", "QUOTE_COMPARE", "QUOTE_EXTRACT"},
            everyRun = true,
            endedRuns = true) // 다른 예약이 한도에 걸려 실행이 멈춰도 진행 중이던 호출의 결과는 적는다
    @PostMapping("/{taskRunId}/usage")
    Data<ModelUsage.Recorded> usage(
            @RequestAttribute(ToolRun.NAME) ToolRun run,
            @PathVariable UUID taskRunId,
            @RequestHeader(name = "X-Pr-Id", required = false) UUID requestId,
            @RequestAttribute(name = ToolRun.LINE_ID, required = false) UUID lineId,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody ModelUsage.Entry request) {
        requireOwn(run, taskRunId);
        return new Data<>(usage.record(run, requestId, lineId, idempotencyKey, request));
    }

    private static void requireOwn(ToolRun run, UUID taskRunId) {
        if (!run.taskRunId().equals(taskRunId)) {
            throw new ApiException(ErrorCode.NOT_FOUND, "대상을 찾을 수 없습니다.");
        }
    }
}
