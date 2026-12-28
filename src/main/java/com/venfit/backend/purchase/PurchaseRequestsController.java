package com.venfit.backend.purchase;

import com.venfit.backend.common.Data;
import com.venfit.backend.common.Page;
import com.venfit.backend.rfq.RfqLines;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
class PurchaseRequestsController {

    private final PrSubmissions submissions;
    private final Recommendations recommendations;
    private final Approvals approvals;

    PurchaseRequestsController(
            PrSubmissions submissions, Recommendations recommendations, Approvals approvals) {
        this.submissions = submissions;
        this.recommendations = recommendations;
        this.approvals = approvals;
    }

    record Submit(@NotNull @Positive Integer confirmedVersionNo) {}

    /** U-017 */
    @PostMapping("/purchase-requests/{purchaseRequestId}/submit")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Data<PrSubmissions.Submitted> submit(
            @PathVariable UUID purchaseRequestId,
            @RequestHeader("Idempotency-Key") String key,
            @Valid @RequestBody Submit request) {
        return new Data<>(
                submissions.submit(
                        purchaseRequestId, RfqLines.key(key), request.confirmedVersionNo()));
    }

    /** U-018 */
    @GetMapping("/purchase-requests/{purchaseRequestId}/submission")
    Data<PrSubmissions.Submission> submission(@PathVariable UUID purchaseRequestId) {
        return new Data<>(submissions.submission(purchaseRequestId));
    }

    /** U-034 */
    @GetMapping("/approvals")
    Page<Approvals.Approval> approvals(
            @RequestParam(required = false) Approvals.Type type,
            @RequestParam(required = false) UUID cursor,
            @RequestParam(required = false) Integer limit) {
        return approvals.list(type, cursor, limit);
    }

    /** U-040 */
    @GetMapping("/purchase-request-lines/{purchaseRequestLineId}/recommendation")
    Data<Recommendations.Recommendation> recommendation(
            @PathVariable UUID purchaseRequestLineId,
            @RequestParam(required = false) UUID evalRunId) {
        return new Data<>(recommendations.read(purchaseRequestLineId, evalRunId));
    }

    /** U-141 */
    @PostMapping("/eval-runs/{evalRunId}/fallback-review/acknowledge")
    Data<Recommendations.FallbackAcked> acknowledgeFallback(@PathVariable UUID evalRunId) {
        return new Data<>(recommendations.acknowledgeFallback(evalRunId));
    }
}
