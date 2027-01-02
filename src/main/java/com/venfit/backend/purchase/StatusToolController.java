package com.venfit.backend.purchase;

import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.Data;
import com.venfit.backend.common.ToolCallers;
import com.venfit.backend.common.ToolCallers.Agent;
import com.venfit.backend.common.ToolRun;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** T-05 구매요청 상태 조회 도구. 필요한 역할이 달라 에이전트별로 받는다. */
@RestController
class StatusToolController {

    private static final String PATH = "/tools/v1/purchase-requests/{purchaseRequestId}/status";

    private final PurchaseRequestDetails details;
    private final Briefings briefings;

    StatusToolController(PurchaseRequestDetails details, Briefings briefings) {
        this.details = details;
        this.briefings = briefings;
    }

    /** T-06 */
    @ToolCallers(value = Agent.BUYER, role = Role.BUYER, lineOptional = true)
    @GetMapping("/tools/v1/briefing")
    Data<Briefings.Briefing> briefing(@RequestAttribute(ToolRun.NAME) ToolRun run) {
        return briefings.read(run.actor());
    }

    @ToolCallers(value = Agent.REQUESTER, role = Role.REQUESTER)
    @GetMapping(value = PATH, headers = "X-Agent-Id=requester")
    Data<PurchaseRequestDetails.StatusResult> forRequester(
            @RequestAttribute(ToolRun.NAME) ToolRun run,
            @RequestHeader("X-Pr-Id") UUID headerPrId,
            @PathVariable UUID purchaseRequestId,
            @RequestParam(required = false) String erpPrNo,
            @RequestParam(required = false) String itemName) {
        return new Data<>(
                details.requesterStatus(run, headerPrId, purchaseRequestId, erpPrNo, itemName));
    }

    /** 요청자가 아닌 에이전트는 모두 여기로 와서 도구 앞단이 거른다. */
    @ToolCallers(Agent.BUYER)
    @GetMapping(PATH)
    Data<PurchaseRequestDetails.StatusResult> forBuyer(
            @RequestAttribute(ToolRun.NAME) ToolRun run,
            @RequestHeader("X-Pr-Line-Id") UUID headerLineId,
            @PathVariable UUID purchaseRequestId,
            @RequestParam(required = false) String erpPrNo,
            @RequestParam(required = false) String itemName) {
        return new Data<>(
                details.buyerStatus(run, headerLineId, purchaseRequestId, erpPrNo, itemName));
    }
}
