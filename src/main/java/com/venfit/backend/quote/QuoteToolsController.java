package com.venfit.backend.quote;

import com.venfit.backend.common.Data;
import com.venfit.backend.common.ToolCallers;
import com.venfit.backend.common.ToolCallers.Agent;
import com.venfit.backend.common.ToolRun;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 견적 에이전트 도구 API (/tools/v1). */
@RestController
@RequestMapping("/tools/v1")
class QuoteToolsController {

    private final Quotes quotes;
    private final QuoteComparisons comparisons;
    private final FinalReviews finalReviews;

    QuoteToolsController(Quotes quotes, QuoteComparisons comparisons, FinalReviews finalReviews) {
        this.quotes = quotes;
        this.comparisons = comparisons;
        this.finalReviews = finalReviews;
    }

    @ToolCallers(
            value = {Agent.QUOTATION, Agent.EVENT},
            systemTasks = "QUOTE_EXTRACT")
    @PostMapping("/quotes/{quoteId}/extract")
    Data<Quotes.ExtractResponse> extract(
            @PathVariable UUID quoteId,
            @RequestHeader("X-Pr-Line-Id") UUID headerLineId,
            @RequestAttribute(name = ToolRun.NAME, required = false) ToolRun run,
            @RequestBody(required = false) Quotes.ExtractRequest body) {
        return new Data<>(
                quotes.extract(
                        quoteId,
                        body,
                        headerLineId,
                        run == null ? null : run.taskRunId(),
                        MDC.get("trace_id"),
                        true));
    }

    @ToolCallers(value = Agent.QUOTATION, systemTasks = "QUOTE_COMPARE")
    @PostMapping("/purchase-request-lines/{purchaseRequestLineId}/comparisons")
    Data<QuoteComparisons.ComparisonResponse> compare(
            @PathVariable UUID purchaseRequestLineId,
            @RequestHeader("X-Pr-Line-Id") UUID headerLineId,
            @RequestBody(required = false) QuoteComparisons.CompareRequest body) {
        return new Data<>(comparisons.compareForTool(purchaseRequestLineId, body, headerLineId));
    }

    @ToolCallers(
            value = {Agent.QUOTATION, Agent.NEGOTIATION, Agent.HANDOFF},
            systemTasks = "QUOTE_COMPARE")
    @GetMapping("/purchase-request-lines/{purchaseRequestLineId}/comparisons")
    Data<QuoteComparisons.ComparisonResponse> latestComparison(
            @PathVariable UUID purchaseRequestLineId,
            @RequestHeader("X-Pr-Line-Id") UUID headerLineId) {
        return new Data<>(comparisons.latestForTool(purchaseRequestLineId, headerLineId));
    }

    @ToolCallers(Agent.HANDOFF)
    @PostMapping("/purchase-request-lines/{purchaseRequestLineId}/final-reviews")
    Data<FinalReviews.PrepareResponse> prepareFinalReview(
            @PathVariable UUID purchaseRequestLineId,
            @RequestHeader("X-Pr-Line-Id") UUID headerLineId,
            @RequestAttribute(ToolRun.NAME) ToolRun run,
            @RequestBody FinalReviews.PrepareRequest body) {
        return new Data<>(
                finalReviews.prepareForTool(
                        purchaseRequestLineId, body, headerLineId, run.taskRunId()));
    }
}
