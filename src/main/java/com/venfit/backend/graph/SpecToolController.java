package com.venfit.backend.graph;

import com.venfit.backend.common.Data;
import com.venfit.backend.common.ToolCallers;
import com.venfit.backend.common.ToolCallers.Agent;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 스펙 스키마를 읽는 도구 API. */
@RestController
@RequestMapping("/tools/v1/specs")
class SpecToolController {

    private final SpecSchemas schemas;

    SpecToolController(SpecSchemas schemas) {
        this.schemas = schemas;
    }

    /** T-32 */
    @ToolCallers(value = Agent.RECOMMENDATION, systemTasks = "VENDOR_RECOMMEND")
    @GetMapping("/{specType}/schema")
    Data<SpecSchemas.Schema> schema(
            @RequestHeader("X-Pr-Line-Id") UUID lineId, @PathVariable String specType) {
        return new Data<>(schemas.read(specType));
    }
}
