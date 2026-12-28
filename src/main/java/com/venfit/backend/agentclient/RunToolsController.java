package com.venfit.backend.agentclient;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.Data;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.ToolCallers;
import com.venfit.backend.common.ToolCallers.Agent;
import com.venfit.backend.common.ToolRun;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 실행 자체를 다루는 도구 API. */
@RestController
@RequestMapping("/tools/v1/runs")
class RunToolsController {

    private final RunFinishes finishes;

    RunToolsController(RunFinishes finishes) {
        this.finishes = finishes;
    }

    record Finish(
            RunFinishes.Status status,
            @Size(max = 500) @Pattern(regexp = "[^\\x00]*") String reason) {}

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
        if (!run.taskRunId().equals(taskRunId)) {
            throw new ApiException(ErrorCode.NOT_FOUND, "대상을 찾을 수 없습니다.");
        }
        return new Data<>(finishes.finish(taskRunId, request.status(), request.reason()));
    }
}
