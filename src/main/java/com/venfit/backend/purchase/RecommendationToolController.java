package com.venfit.backend.purchase;

import com.venfit.backend.common.Data;
import com.venfit.backend.common.ToolCallers;
import com.venfit.backend.common.ToolCallers.Agent;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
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

    /** T-28. 자동으로 시작한 첫 추천은 읽을 이전 추천이 없어 직원이 시작한 실행에만 연다. */
    @ToolCallers({Agent.BUYER, Agent.RECOMMENDATION, Agent.HANDOFF})
    @GetMapping("/purchase-request-lines/{purchaseRequestLineId}/recommendation")
    Data<Recommendations.Recommendation> recommendation(
            @PathVariable UUID purchaseRequestLineId,
            @RequestHeader("X-Pr-Line-Id") UUID headerLineId,
            @RequestParam(required = false) UUID evalRunId) {
        return new Data<>(
                recommendations.readForTool(purchaseRequestLineId, evalRunId, headerLineId));
    }
}
