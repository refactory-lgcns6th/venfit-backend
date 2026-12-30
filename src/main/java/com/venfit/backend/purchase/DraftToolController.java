package com.venfit.backend.purchase;

import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.Data;
import com.venfit.backend.common.ToolCallers;
import com.venfit.backend.common.ToolCallers.Agent;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.rfq.RfqLines;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** 요청자 대화의 구매요청 초안 저장 도구. */
@RestController
class DraftToolController {

    private final PrDrafts drafts;

    DraftToolController(PrDrafts drafts) {
        this.drafts = drafts;
    }

    /** T-03 */
    @ToolCallers(value = Agent.INTAKE, role = Role.REQUESTER)
    @PutMapping("/tools/v1/purchase-requests/{purchaseRequestId}/draft")
    Data<PrDrafts.Draft> save(
            @RequestAttribute(ToolRun.NAME) ToolRun run,
            @PathVariable UUID purchaseRequestId,
            @RequestHeader("X-Pr-Id") String target,
            @RequestHeader(name = "X-Pr-Line-Id", required = false) UUID headerLineId,
            @RequestHeader("If-Match") String ifMatch,
            @Valid @RequestBody PrDrafts.Save request) {
        if (!purchaseRequestId.toString().equalsIgnoreCase(target)) {
            throw RfqLines.notFound();
        }
        return new Data<>(drafts.save(run, purchaseRequestId, headerLineId, ifMatch, request));
    }
}
