package com.venfit.backend.negotiation;

import com.venfit.backend.common.Data;
import com.venfit.backend.negotiation.FallbackReviews.FallbackAcked;
import com.venfit.backend.negotiation.FallbackReviews.FallbackCheck;
import com.venfit.backend.negotiation.LegalReviews.Acknowledge;
import com.venfit.backend.negotiation.LegalReviews.Acknowledged;
import com.venfit.backend.negotiation.LegalReviews.ReviewRequest;
import com.venfit.backend.negotiation.LegalReviews.ReviewRequested;
import com.venfit.backend.negotiation.NegotiationClosures.Closed;
import com.venfit.backend.negotiation.NegotiationClosures.Closure;
import com.venfit.backend.negotiation.NegotiationTargets.Approved;
import com.venfit.backend.negotiation.NegotiationTargets.Edit;
import com.venfit.backend.negotiation.NegotiationTargets.Saved;
import com.venfit.backend.negotiation.NegotiationTargets.TargetsRequest;
import com.venfit.backend.negotiation.NegotiationTargets.TargetsView;
import com.venfit.backend.negotiation.NegotiationTargets.TaskRequested;
import com.venfit.backend.negotiation.Reinquiries.DraftRequested;
import com.venfit.backend.negotiation.Reinquiries.Reinquiry;
import com.venfit.backend.rfq.RfqLines;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
class NegotiationController {

    private static final String KEY = "Idempotency-Key";

    private final Reinquiries reinquiries;
    private final NegotiationTargets targets;
    private final NegotiationMails mails;
    private final LegalReviews reviews;
    private final NegotiationClosures closures;
    private final FallbackReviews fallbacks;

    NegotiationController(
            Reinquiries reinquiries,
            NegotiationTargets targets,
            NegotiationMails mails,
            LegalReviews reviews,
            NegotiationClosures closures,
            FallbackReviews fallbacks) {
        this.reinquiries = reinquiries;
        this.targets = targets;
        this.mails = mails;
        this.reviews = reviews;
        this.closures = closures;
        this.fallbacks = fallbacks;
    }

    /** U-074 */
    @PostMapping("/purchase-request-lines/{purchaseRequestLineId}/reinquiries")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Data<DraftRequested> reinquire(
            @PathVariable UUID purchaseRequestLineId,
            @RequestHeader(KEY) String key,
            @Valid @RequestBody Reinquiry request) {
        return new Data<>(reinquiries.request(purchaseRequestLineId, RfqLines.key(key), request));
    }

    /** U-075 */
    @PostMapping("/purchase-request-lines/{purchaseRequestLineId}/negotiation-targets")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Data<TaskRequested> requestTargets(
            @PathVariable UUID purchaseRequestLineId,
            @RequestHeader(KEY) String key,
            @Valid @RequestBody TargetsRequest request) {
        return new Data<>(targets.request(purchaseRequestLineId, RfqLines.key(key), request));
    }

    /** U-136 */
    @GetMapping("/rfq-vendors/{rfqVendorId}/negotiation-targets")
    Data<TargetsView> targets(@PathVariable UUID rfqVendorId) {
        return new Data<>(targets.view(rfqVendorId));
    }

    /** U-076 */
    @PostMapping("/rfq-vendors/{rfqVendorId}/negotiation-targets")
    Data<Saved> editTarget(@PathVariable UUID rfqVendorId, @Valid @RequestBody Edit request) {
        return new Data<>(targets.edit(rfqVendorId, request));
    }

    /** U-077 */
    @PostMapping("/negotiation-targets/{draftVersionId}/approve")
    Data<Approved> approveTarget(
            @PathVariable UUID draftVersionId, @RequestHeader(KEY) String key) {
        return new Data<>(targets.approve(draftVersionId, RfqLines.key(key)));
    }

    /** U-078 */
    @PostMapping("/negotiation-targets/{draftVersionId}/drafts")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Data<DraftRequested> requestMail(
            @PathVariable UUID draftVersionId, @RequestHeader(KEY) String key) {
        return new Data<>(mails.request(draftVersionId, RfqLines.key(key)));
    }

    /** U-079 */
    @PostMapping("/mail-drafts/{draftId}/legal-review")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Data<ReviewRequested> requestReview(
            @PathVariable UUID draftId,
            @RequestHeader(KEY) String key,
            @Valid @RequestBody ReviewRequest request) {
        return new Data<>(reviews.request(draftId, RfqLines.key(key), request));
    }

    /** U-080 */
    @PostMapping("/mail-drafts/{draftId}/legal-review/acknowledge")
    Data<Acknowledged> acknowledgeReview(
            @PathVariable UUID draftId, @Valid @RequestBody Acknowledge request) {
        return new Data<>(reviews.acknowledge(draftId, request));
    }

    /** U-081 */
    @PostMapping("/rfq-vendors/{rfqVendorId}/negotiation-closure")
    Data<Closed> close(
            @PathVariable UUID rfqVendorId,
            @RequestHeader(KEY) String key,
            @Valid @RequestBody Closure request) {
        return new Data<>(closures.close(rfqVendorId, RfqLines.key(key), request));
    }

    /** U-126 */
    @PostMapping("/draft-versions/{draftVersionId}/fallback-review/acknowledge")
    Data<FallbackAcked> acknowledgeFallback(
            @PathVariable UUID draftVersionId, @Valid @RequestBody FallbackCheck request) {
        return new Data<>(fallbacks.acknowledge(draftVersionId, request));
    }
}
