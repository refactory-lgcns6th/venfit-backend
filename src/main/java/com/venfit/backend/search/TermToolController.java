package com.venfit.backend.search;

import com.venfit.backend.common.Data;
import com.venfit.backend.common.ToolCallers;
import com.venfit.backend.common.ToolCallers.Agent;
import java.util.UUID;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 표현 검색 도구 API. */
@RestController
@RequestMapping("/tools/v1/terms")
class TermToolController {

    private final TermResolutions resolutions;

    TermToolController(TermResolutions resolutions) {
        this.resolutions = resolutions;
    }

    /** T-01 */
    @ToolCallers(
            value = {Agent.RECOMMENDATION, Agent.QUOTATION},
            systemTasks = {"VENDOR_RECOMMEND", "QUOTE_EXTRACT"})
    @PostMapping("/resolve")
    Data<TermResolutions.Resolved> resolve(
            @RequestHeader("X-Pr-Line-Id") UUID lineId,
            @RequestBody(required = false) TermResolutions.Request body) {
        return new Data<>(resolutions.resolve(body));
    }
}
