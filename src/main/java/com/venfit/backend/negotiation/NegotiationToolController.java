package com.venfit.backend.negotiation;

import com.venfit.backend.common.Data;
import com.venfit.backend.common.ToolCallers;
import com.venfit.backend.common.ToolCallers.Agent;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.negotiation.LegalReviews.ReviewSave;
import com.venfit.backend.negotiation.LegalReviews.ReviewSaved;
import com.venfit.backend.negotiation.NegotiationTargets.Proposal;
import com.venfit.backend.negotiation.NegotiationTargets.Saved;
import com.venfit.backend.negotiation.TargetRanges.Range;
import com.venfit.backend.negotiation.TargetRanges.RangeRequest;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** 협상 에이전트 도구 API. 대상 품목행만 대조한다. */
@RestController
@RequestMapping("/tools/v1")
class NegotiationToolController {

    private static final String LINE = "X-Pr-Line-Id";

    private final TargetRanges ranges;
    private final NegotiationTargets targets;
    private final LegalReviews reviews;

    NegotiationToolController(
            TargetRanges ranges, NegotiationTargets targets, LegalReviews reviews) {
        this.ranges = ranges;
        this.targets = targets;
        this.reviews = reviews;
    }

    /** T-29 */
    @ToolCallers(Agent.NEGOTIATION)
    @PostMapping("/rfq-vendors/{rfqVendorId}/negotiation-target-range")
    Data<Range> range(
            @RequestAttribute(ToolRun.NAME) ToolRun run,
            @RequestHeader(LINE) UUID lineId,
            @PathVariable UUID rfqVendorId,
            @Valid @RequestBody RangeRequest request) {
        return new Data<>(ranges.range(run, lineId, rfqVendorId, request.quoteComparisonId()));
    }

    /** T-18 */
    @ToolCallers(Agent.NEGOTIATION)
    @PostMapping("/rfq-vendors/{rfqVendorId}/negotiation-targets")
    Data<Saved> propose(
            @RequestAttribute(ToolRun.NAME) ToolRun run,
            @RequestHeader(LINE) UUID lineId,
            @PathVariable UUID rfqVendorId,
            @Valid @RequestBody Proposal request) {
        return new Data<>(targets.propose(run, lineId, rfqVendorId, request));
    }

    /** T-37 */
    @ToolCallers(Agent.NEGOTIATION)
    @GetMapping("/rfq-vendors/{rfqVendorId}/negotiation-targets")
    Data<JsonNode> targets(@RequestHeader(LINE) UUID lineId, @PathVariable UUID rfqVendorId) {
        return new Data<>(targets.forAgent(lineId, rfqVendorId));
    }

    /** T-20 */
    @ToolCallers(Agent.NEGOTIATION)
    @PostMapping("/mail-drafts/{draftId}/legal-reviews")
    Data<ReviewSaved> saveReview(
            @RequestAttribute(ToolRun.NAME) ToolRun run,
            @RequestHeader(LINE) UUID lineId,
            @PathVariable UUID draftId,
            @Valid @RequestBody ReviewSave request) {
        return new Data<>(reviews.save(run.taskRunId(), lineId, draftId, request));
    }
}
