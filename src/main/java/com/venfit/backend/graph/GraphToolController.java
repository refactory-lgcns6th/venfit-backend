package com.venfit.backend.graph;

import com.venfit.backend.common.Data;
import com.venfit.backend.common.ToolCallers;
import com.venfit.backend.common.ToolCallers.Agent;
import com.venfit.backend.common.ToolRun;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 스펙 그래프를 읽는 도구 API. */
@RestController
@RequestMapping("/tools/v1/graph")
class GraphToolController {

    private final GraphQueries queries;

    GraphToolController(GraphQueries queries) {
        this.queries = queries;
    }

    record Query(@NotNull String query, @NotNull Map<String, Object> parameters) {}

    /** T-25 */
    @ToolCallers(value = Agent.RECOMMENDATION, systemTasks = "VENDOR_RECOMMEND")
    @PostMapping("/query")
    Data<GraphQueries.Found> query(
            @RequestAttribute(ToolRun.NAME) ToolRun run,
            @RequestHeader("X-Pr-Line-Id") UUID lineId,
            @RequestBody @Valid Query body) {
        return new Data<>(queries.read(run.taskRunId(), body.query(), body.parameters()));
    }
}
