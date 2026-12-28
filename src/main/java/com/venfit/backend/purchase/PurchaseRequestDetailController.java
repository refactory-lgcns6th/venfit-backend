package com.venfit.backend.purchase;

import com.venfit.backend.common.Data;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
class PurchaseRequestDetailController {

    private final PurchaseRequestDetails details;

    PurchaseRequestDetailController(PurchaseRequestDetails details) {
        this.details = details;
    }

    /** U-021 */
    @GetMapping("/api/v1/purchase-requests/{purchaseRequestId}")
    Data<Object> detail(@PathVariable UUID purchaseRequestId) {
        return details.detail(purchaseRequestId);
    }
}
