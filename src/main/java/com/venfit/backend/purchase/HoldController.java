package com.venfit.backend.purchase;

import com.venfit.backend.common.Data;
import com.venfit.backend.purchase.Holds.Held;
import com.venfit.backend.purchase.Holds.Kind;
import com.venfit.backend.purchase.Holds.Reason;
import com.venfit.backend.rfq.RfqLines;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 구매 업무의 보류와 재개. */
@RestController
@RequestMapping("/api/v1")
class HoldController {

    private final Holds holds;

    HoldController(Holds holds) {
        this.holds = holds;
    }

    /** U-121 */
    @PostMapping("/purchase-request-lines/{lineId}/hold")
    Data<Held> holdLine(
            @PathVariable UUID lineId,
            @RequestHeader("Idempotency-Key") String key,
            @Valid @RequestBody Reason request) {
        return new Data<>(holds.line(Kind.HOLD, lineId, RfqLines.key(key), request.reason()));
    }

    /** U-122 */
    @PostMapping("/purchase-request-lines/{lineId}/resume")
    Data<Held> resumeLine(
            @PathVariable UUID lineId,
            @RequestHeader("Idempotency-Key") String key,
            @Valid @RequestBody Reason request) {
        return new Data<>(holds.line(Kind.RESUME, lineId, RfqLines.key(key), request.reason()));
    }

    /** U-123 */
    @PostMapping("/purchase-requests/{requestId}/hold")
    Data<Held> holdRequest(
            @PathVariable UUID requestId,
            @RequestHeader("Idempotency-Key") String key,
            @Valid @RequestBody Reason request) {
        return new Data<>(holds.request(Kind.HOLD, requestId, RfqLines.key(key), request.reason()));
    }

    /** U-124 */
    @PostMapping("/purchase-requests/{requestId}/resume")
    Data<Held> resumeRequest(
            @PathVariable UUID requestId,
            @RequestHeader("Idempotency-Key") String key,
            @Valid @RequestBody Reason request) {
        return new Data<>(
                holds.request(Kind.RESUME, requestId, RfqLines.key(key), request.reason()));
    }
}
