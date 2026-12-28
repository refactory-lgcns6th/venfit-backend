package com.venfit.backend.quote;

import com.venfit.backend.common.Data;
import com.venfit.backend.common.Page;
import com.venfit.backend.rfq.Documents;
import com.venfit.backend.rfq.RfqLines;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 견적 사용자 API (/api/v1). */
@RestController
@RequestMapping("/api/v1")
class QuoteController {

    private final Quotes quotes;
    private final QuoteComparisons comparisons;
    private final FinalReviews finalReviews;
    private final Documents documents;

    QuoteController(
            Quotes quotes,
            QuoteComparisons comparisons,
            FinalReviews finalReviews,
            Documents documents) {
        this.quotes = quotes;
        this.comparisons = comparisons;
        this.finalReviews = finalReviews;
        this.documents = documents;
    }

    @GetMapping("/quotes/{quoteId}")
    Data<Quotes.QuoteDetail> quoteDetail(@PathVariable UUID quoteId) {
        return new Data<>(quotes.detail(quoteId));
    }

    @GetMapping("/quotes/{quoteId}/source")
    ResponseEntity<byte[]> quoteSource(
            @PathVariable UUID quoteId, @RequestParam(defaultValue = "pdf") String format) {
        return documents.quote(quoteId, format);
    }

    @PutMapping("/quotes/{quoteId}/source-selection")
    Data<Quotes.SourceSelectionResponse> selectQuoteSource(
            @PathVariable UUID quoteId,
            @RequestBody(required = false) Quotes.SourceSelectionRequest body) {
        return new Data<>(quotes.selectSource(quoteId, body));
    }

    @PatchMapping("/quotes/{quoteId}/fields")
    Data<Quotes.PatchFieldsResponse> patchQuoteFields(
            @PathVariable UUID quoteId,
            @RequestBody(required = false) Quotes.PatchFieldsRequest body) {
        return new Data<>(quotes.patchFields(quoteId, body));
    }

    @PostMapping("/quotes/{quoteId}/late-decision")
    Data<Quotes.LateDecisionResponse> decideLate(
            @PathVariable UUID quoteId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody(required = false) Quotes.LateDecisionRequest body) {
        return new Data<>(quotes.decideLate(quoteId, RfqLines.key(idempotencyKey), body));
    }

    @PutMapping("/rfq-vendors/{rfqVendorId}/latest-quote")
    Data<Quotes.ConfirmLatestQuoteResponse> confirmLatestQuote(
            @PathVariable UUID rfqVendorId,
            @RequestBody(required = false) Quotes.ConfirmLatestQuoteRequest body) {
        return new Data<>(quotes.confirmLatestQuote(rfqVendorId, body));
    }

    @PostMapping("/purchase-request-lines/{purchaseRequestLineId}/comparisons")
    Data<QuoteComparisons.ComparisonResponse> compare(
            @PathVariable UUID purchaseRequestLineId,
            @RequestBody(required = false) QuoteComparisons.CompareRequest body) {
        return new Data<>(comparisons.compareForBuyer(purchaseRequestLineId, body));
    }

    @GetMapping("/purchase-request-lines/{purchaseRequestLineId}/comparisons")
    Page<QuoteComparisons.ComparisonSummary> listComparisons(
            @PathVariable UUID purchaseRequestLineId,
            @RequestParam(required = false) Boolean latest,
            @RequestParam(required = false) Integer cursor,
            @RequestParam(required = false) Integer limit) {
        return comparisons.listForBuyer(purchaseRequestLineId, latest, cursor, limit);
    }

    @GetMapping("/comparisons/{quoteComparisonId}")
    Data<QuoteComparisons.ComparisonResponse> comparisonDetail(
            @PathVariable UUID quoteComparisonId) {
        return new Data<>(comparisons.detailForBuyer(quoteComparisonId));
    }

    @PostMapping("/comparisons/{quoteComparisonId}/fallback-review/acknowledge")
    Data<FinalReviews.FallbackAcked> acknowledgeFallback(@PathVariable UUID quoteComparisonId) {
        return new Data<>(finalReviews.acknowledgeFallback(quoteComparisonId));
    }

    @PostMapping("/purchase-request-lines/{purchaseRequestLineId}/final-reviews")
    Data<FinalReviews.FinalReviewResponse> createFinalReview(
            @PathVariable UUID purchaseRequestLineId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody FinalReviews.FinalReviewRequest body) {
        return new Data<>(
                finalReviews.createForBuyer(
                        purchaseRequestLineId, RfqLines.key(idempotencyKey), body));
    }

    @GetMapping("/purchase-request-lines/{purchaseRequestLineId}/final-reviews")
    Page<FinalReviews.FinalReviewSummary> listFinalReviews(
            @PathVariable UUID purchaseRequestLineId,
            @RequestParam(required = false) Boolean latest,
            @RequestParam(required = false) Integer cursor,
            @RequestParam(required = false) Integer limit) {
        return finalReviews.listForBuyer(purchaseRequestLineId, latest, cursor, limit);
    }

    @GetMapping("/final-reviews/{quoteComparisonId}")
    Data<FinalReviews.FinalReviewResponse> finalReviewDetail(@PathVariable UUID quoteComparisonId) {
        return new Data<>(finalReviews.detailForBuyer(quoteComparisonId));
    }
}
