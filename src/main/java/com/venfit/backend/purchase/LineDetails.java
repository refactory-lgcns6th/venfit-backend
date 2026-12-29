package com.venfit.backend.purchase;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.backend.handoff.Handoffs;
import com.venfit.backend.handoff.Handoffs.ReceiptItem;
import com.venfit.backend.handoff.Handoffs.TransferResultResponse;
import com.venfit.backend.purchase.PurchaseRequestDetails.NextAction;
import com.venfit.backend.purchase.PurchaseRequestDetails.Selection;
import com.venfit.backend.purchase.PurchaseRequestDetails.Stage;
import com.venfit.backend.purchase.Recommendations.Recommendation;
import com.venfit.backend.quote.FinalReviews;
import com.venfit.backend.quote.FinalReviews.FinalReviewResponse;
import com.venfit.backend.quote.QuoteComparisons;
import com.venfit.backend.quote.QuoteComparisons.ComparisonResponse;
import com.venfit.backend.quote.Quotes;
import com.venfit.backend.quote.Quotes.QuoteDetail;
import com.venfit.backend.rfq.RfqLines;
import com.venfit.backend.rfq.RfqQueries;
import com.venfit.backend.rfq.RfqQueries.RfqView;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** U-022 담당자용 품목행 상세. 저장된 값만 읽으며 각 부분은 그 조회 API와 같다. */
@Service
class LineDetails {

    private final RfqLines owners;
    private final PurchaseRequestDetails requests;
    private final Recommendations recommendations;
    private final RfqQueries rfqs;
    private final Quotes quotes;
    private final QuoteComparisons comparisons;
    private final FinalReviews reviews;
    private final Handoffs handoffs;
    private final JdbcClient jdbc;

    LineDetails(
            RfqLines owners,
            PurchaseRequestDetails requests,
            Recommendations recommendations,
            RfqQueries rfqs,
            Quotes quotes,
            QuoteComparisons comparisons,
            FinalReviews reviews,
            Handoffs handoffs,
            JdbcClient jdbc) {
        this.owners = owners;
        this.requests = requests;
        this.recommendations = recommendations;
        this.rfqs = rfqs;
        this.quotes = quotes;
        this.comparisons = comparisons;
        this.reviews = reviews;
        this.handoffs = handoffs;
        this.jdbc = jdbc;
    }

    record LineDetail(
            UUID purchaseRequestLineId,
            String lineStatus,
            Stage stage,
            boolean onHold,
            @JsonInclude(JsonInclude.Include.NON_NULL) String closedReason,
            @JsonInclude(JsonInclude.Include.NON_NULL) Instant closedAt,
            Recommendation recommendation,
            RfqView rfq,
            List<QuoteDetail> quotes,
            ComparisonResponse latestComparison,
            FinalReviewResponse finalReview,
            Selection selection,
            List<ErpTransfer> erpTransfers,
            List<NextAction> nextActions) {}

    record ErpTransfer(
            UUID draftId,
            String status,
            String approvedBy,
            OffsetDateTime approvedAt,
            OffsetDateTime firstExecutedAt,
            List<ReceiptItem> receipts) {

        static ErpTransfer of(TransferResultResponse t) {
            return new ErpTransfer(
                    t.draftId(),
                    t.status(),
                    t.approvedBy(),
                    t.approvedAt(),
                    t.firstExecutedAt(),
                    t.receipts());
        }
    }

    /** 여러 조회가 같은 시점을 보게 한다. 방금 바꾼 것을 바로 읽으므로 읽기 전용 트랜잭션을 쓰지 않는다. */
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    LineDetail read(UUID lineId) {
        owners.owned(lineId);
        UUID purchaseRequestId =
                jdbc.sql(
                                "SELECT purchase_request_id FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?")
                        .param(lineId)
                        .query(UUID.class)
                        .single();
        var summary =
                requests.lines(purchaseRequestId).lines().stream()
                        .filter(l -> lineId.equals(l.purchaseRequestLineId()))
                        .findFirst()
                        .orElseThrow(RfqLines::notFound);
        var line = summary.line();
        var recommendation = recommendations.read(lineId, null);
        var rfq = rfqs.latest(lineId);
        return new LineDetail(
                lineId,
                summary.lineStatus(),
                line.stage(),
                line.onHold(),
                line.closedReason(),
                line.closedAt(),
                recommendation.runs().isEmpty() ? null : recommendation,
                rfq,
                rfq == null ? List.of() : quotes.latestByVendor(rfq.rfqId()),
                comparisons.listForBuyer(lineId, true, null, null).data().stream()
                        .findFirst()
                        .map(c -> comparisons.detailForBuyer(c.quoteComparisonId()))
                        .orElse(null),
                reviews.listForBuyer(lineId, true, null, null).data().stream()
                        .filter(r -> !"SUPERSEDED".equals(r.status()))
                        .findFirst()
                        .map(r -> reviews.detailForBuyer(r.quoteComparisonId()))
                        .orElse(null),
                summary.selection(),
                handoffs.resultsForBuyer(lineId).stream().map(ErpTransfer::of).toList(),
                requests.nextActions(purchaseRequestId).stream()
                        .filter(a -> lineId.equals(a.purchaseRequestLineId()))
                        .toList());
    }
}
