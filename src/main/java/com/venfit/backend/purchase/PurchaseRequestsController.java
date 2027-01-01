package com.venfit.backend.purchase;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.Data;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.Page;
import com.venfit.backend.rfq.RfqLines;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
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
    private final PurchaseRequestDetails details;
    private final Briefings briefings;
    private final PrDrafts drafts;
    private final ItemSelections selections;

    PurchaseRequestsController(
            PrSubmissions submissions,
            Recommendations recommendations,
            Approvals approvals,
            PurchaseRequestDetails details,
            Briefings briefings,
            PrDrafts drafts,
            ItemSelections selections) {
        this.submissions = submissions;
        this.recommendations = recommendations;
        this.approvals = approvals;
        this.details = details;
        this.briefings = briefings;
        this.drafts = drafts;
        this.selections = selections;
    }

    record Submit(@NotNull @Positive Integer confirmedVersionNo) {}

    record Cancel(@Pattern(regexp = "[^\\x00]*") String reason) {}

    /** U-020 */
    @GetMapping("/purchase-requests")
    Page<PurchaseRequestDetails.Summary> list(
            @RequestParam(defaultValue = "false") boolean mine,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String prNo,
            @RequestParam(required = false) PurchaseRequestDetails.Stage stage,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
                    LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
                    LocalDate to,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        return details.list(
                new PurchaseRequestDetails.Filter(mine, q, prNo, stage, from, to), cursor, limit);
    }

    /** U-010 */
    @GetMapping("/purchase-requests/{purchaseRequestId}/draft")
    Data<PrDrafts.Detail> draft(@PathVariable UUID purchaseRequestId) {
        return new Data<>(drafts.read(purchaseRequestId, drafts.requester()));
    }

    /** U-011 */
    @PatchMapping("/purchase-requests/{purchaseRequestId}/lines/{purchaseRequestLineId}")
    Data<PrDrafts.Changed> changeLine(
            @PathVariable UUID purchaseRequestId,
            @PathVariable UUID purchaseRequestLineId,
            @RequestHeader("If-Match") String ifMatch,
            @Valid @RequestBody PrDrafts.Change request) {
        return new Data<>(
                drafts.changeLine(
                        purchaseRequestId,
                        purchaseRequestLineId,
                        drafts.requester(),
                        ifMatch,
                        request));
    }

    /** U-012 */
    @DeleteMapping("/purchase-requests/{purchaseRequestId}/lines/{purchaseRequestLineId}")
    Data<PrDrafts.Draft> deleteLine(
            @PathVariable UUID purchaseRequestId,
            @PathVariable UUID purchaseRequestLineId,
            @RequestHeader("If-Match") String ifMatch) {
        return new Data<>(
                drafts.deleteLine(
                        purchaseRequestId, purchaseRequestLineId, drafts.requester(), ifMatch));
    }

    /** U-014 */
    @PostMapping(
            "/purchase-requests/{purchaseRequestId}/lines/{purchaseRequestLineId}/item-selection")
    Data<ItemSelections.Selected> selectItem(
            @PathVariable UUID purchaseRequestId,
            @PathVariable UUID purchaseRequestLineId,
            @RequestHeader("If-Match") String ifMatch,
            @RequestBody ItemSelections.Selection request) {
        return new Data<>(
                selections.select(
                        purchaseRequestId,
                        purchaseRequestLineId,
                        drafts.requester(),
                        ifMatch,
                        request));
    }

    /** U-016 */
    @PostMapping("/purchase-requests/{purchaseRequestId}/cancel")
    Data<PrSubmissions.Cancelled> cancel(
            @PathVariable UUID purchaseRequestId,
            @Valid @RequestBody(required = false) Cancel request) {
        return new Data<>(
                submissions.cancel(purchaseRequestId, request == null ? null : request.reason()));
    }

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

    /** U-030 */
    @GetMapping("/briefing")
    Data<Briefings.Briefing> briefing() {
        return briefings.read();
    }

    /** U-034 */
    @GetMapping("/approvals")
    Page<Approvals.Approval> approvals(
            @RequestParam(required = false) Approvals.Type type,
            @RequestParam(required = false) String cursor,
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

    /** U-044 */
    @PostMapping("/purchase-request-lines/{purchaseRequestLineId}/recommendation/rerun")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Data<Recommendations.RerunStarted> rerun(
            @PathVariable UUID purchaseRequestLineId,
            @RequestHeader("Idempotency-Key") String key,
            @Valid @RequestBody Recommendations.Rerun request) {
        return new Data<>(recommendations.rerun(purchaseRequestLineId, RfqLines.key(key), request));
    }

    /** U-043. 보여 줄 업체가 없다는 응답은 영업 상태를 다시 본 결과가 저장된 뒤에 준다. */
    @PostMapping("/purchase-request-lines/{purchaseRequestLineId}/recommendation/next-page")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Data<Recommendations.NextPageStarted> nextPage(
            @PathVariable UUID purchaseRequestLineId,
            @RequestHeader("Idempotency-Key") String key,
            @Valid @RequestBody Recommendations.NextPage request) {
        return new Data<>(
                recommendations
                        .nextPage(purchaseRequestLineId, RfqLines.key(key), request.evalRunId())
                        .orElseThrow(() ->
                                new ApiException(
                                        ErrorCode.VALIDATION_FAILED,
                                        "같은 조건으로 더 보여 줄 업체가 없습니다.",
                                        List.of("evalRunId"))));
    }

    /** U-141 */
    @PostMapping("/eval-runs/{evalRunId}/fallback-review/acknowledge")
    Data<Recommendations.FallbackAcked> acknowledgeFallback(@PathVariable UUID evalRunId) {
        return new Data<>(recommendations.acknowledgeFallback(evalRunId));
    }
}
