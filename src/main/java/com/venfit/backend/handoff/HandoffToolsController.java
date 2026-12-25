package com.venfit.backend.handoff;

import java.util.UUID;

import com.venfit.backend.common.Data;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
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

	@PostMapping("/purchase-request-lines/{purchaseRequestLineId}/erp-transfer-drafts")
	Data<TransferDrafts.TransferDraftResponse> prepareTransferDraft(
			@PathVariable UUID purchaseRequestLineId,
			@RequestHeader(name = "X-Pr-Line-Id", required = false) String headerLineId) {
		return new Data<>(transferDrafts.prepareForTool(purchaseRequestLineId, headerLineId));
	}

}
