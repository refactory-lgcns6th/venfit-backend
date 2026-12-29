package com.venfit.backend.purchase;

import com.venfit.backend.common.Data;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
class PurchaseRequestDetailController {

    private final PurchaseRequestDetails details;
    private final LineDetails lines;

    PurchaseRequestDetailController(PurchaseRequestDetails details, LineDetails lines) {
        this.details = details;
        this.lines = lines;
    }

    /** U-021 */
    @GetMapping("/api/v1/purchase-requests/{purchaseRequestId}")
    Data<Object> detail(@PathVariable UUID purchaseRequestId) {
        return details.detail(purchaseRequestId);
    }

    /** U-022 */
    @GetMapping("/api/v1/purchase-request-lines/{purchaseRequestLineId}")
    Data<LineDetails.LineDetail> line(@PathVariable UUID purchaseRequestLineId) {
        return new Data<>(lines.read(purchaseRequestLineId));
    }
}
