package com.venfit.backend.vendor;

import com.venfit.backend.common.Data;
import com.venfit.backend.erpclient.ErpClient.Transactions;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.format.annotation.DateTimeFormat.ISO;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1")
class VendorController {

    private final TradeHistory trades;
    private final VendorDetails details;
    private final EvaluationDetails evaluations;

    VendorController(TradeHistory trades, VendorDetails details, EvaluationDetails evaluations) {
        this.trades = trades;
        this.details = details;
        this.evaluations = evaluations;
    }

    /** U-047 */
    @GetMapping("/vendors/{vendorId}")
    Data<JsonNode> detail(@PathVariable long vendorId) {
        return new Data<>(details.read(vendorId));
    }

    /** U-041 */
    @GetMapping("/purchase-request-lines/{purchaseRequestLineId}/recommendation/vendors/{vendorId}")
    Data<JsonNode> evaluation(
            @PathVariable UUID purchaseRequestLineId,
            @PathVariable long vendorId,
            @RequestParam(required = false) UUID evalRunId) {
        return new Data<>(evaluations.read(purchaseRequestLineId, vendorId, evalRunId));
    }

    /** U-042 */
    @GetMapping("/purchase-request-lines/{purchaseRequestLineId}/vendors/{vendorId}/trade-history")
    Data<Transactions> tradeHistory(
            @PathVariable UUID purchaseRequestLineId,
            @PathVariable long vendorId,
            @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to) {
        return new Data<>(trades.forBuyer(purchaseRequestLineId, vendorId, from, to));
    }
}
