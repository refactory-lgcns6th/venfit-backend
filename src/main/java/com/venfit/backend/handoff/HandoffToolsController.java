package com.venfit.backend.handoff;

import com.venfit.backend.common.Data;
import com.venfit.backend.common.ToolCallers;
import com.venfit.backend.common.ToolCallers.Agent;
import com.venfit.backend.common.ToolRun;
import java.util.UUID;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** ERP 전송 에이전트 도구 API (/tools/v1). */
@RestController
@RequestMapping("/tools/v1")
class HandoffToolsController {

    private final TransferDrafts transferDrafts;

    HandoffToolsController(TransferDrafts transferDrafts) {
        this.transferDrafts = transferDrafts;
    }

    @ToolCallers(Agent.HANDOFF)
    @PostMapping("/purchase-request-lines/{purchaseRequestLineId}/erp-transfer-drafts")
    Data<TransferDrafts.TransferDraftResponse> prepareTransferDraft(
            @RequestAttribute(ToolRun.NAME) ToolRun run,
            @PathVariable UUID purchaseRequestLineId,
            @RequestHeader("X-Pr-Line-Id") UUID headerLineId) {
        return new Data<>(transferDrafts.prepareForTool(run, purchaseRequestLineId, headerLineId));
    }
}
