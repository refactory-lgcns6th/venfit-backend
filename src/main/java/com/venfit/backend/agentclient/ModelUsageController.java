package com.venfit.backend.agentclient;

import com.venfit.backend.common.Data;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
class ModelUsageController {

    private final ModelUsage usage;

    ModelUsageController(ModelUsage usage) {
        this.usage = usage;
    }

    /** U-112 */
    @GetMapping("/api/v1/purchase-requests/{purchaseRequestId}/usage")
    Data<ModelUsage.Summary> summary(@PathVariable UUID purchaseRequestId) {
        return new Data<>(usage.summary(purchaseRequestId));
    }
}
