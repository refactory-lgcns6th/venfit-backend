package com.venfit.backend.purchase;

import com.venfit.backend.common.Data;
import com.venfit.backend.common.ToolCallers;
import com.venfit.backend.common.ToolCallers.Agent;
import com.venfit.backend.common.ToolRun;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 저장된 추천을 읽는 도구 API. */
@RestController
@RequestMapping("/tools/v1")
class RecommendationToolController {

    private final Recommendations recommendations;

    RecommendationToolController(Recommendations recommendations) {
        this.recommendations = recommendations;
    }

    /** T-28 */
    @ToolCallers(
            value = {Agent.BUYER, Agent.RECOMMENDATION, Agent.HANDOFF},
            systemTasks = "VENDOR_RECOMMEND")
    @GetMapping("/purchase-request-lines/{purchaseRequestLineId}/recommendation")
    Data<Recommendations.Recommendation> recommendation(
            @PathVariable UUID purchaseRequestLineId,
            @RequestHeader("X-Pr-Line-Id") UUID headerLineId,
            @RequestAttribute(ToolRun.NAME) ToolRun run,
            @RequestParam(required = false) UUID evalRunId) {
        return new Data<>(
                recommendations.readForTool(purchaseRequestLineId, evalRunId, headerLineId, run));
    }
}
