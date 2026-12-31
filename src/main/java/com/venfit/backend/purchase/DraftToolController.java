package com.venfit.backend.purchase;

import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.Data;
import com.venfit.backend.common.ToolCallers;
import com.venfit.backend.common.ToolCallers.Agent;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.rfq.RfqLines;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** 요청자 대화의 구매요청 초안 저장·조회 도구. */
@RestController
class DraftToolController {

    private static final String PATH = "/tools/v1/purchase-requests/{purchaseRequestId}/draft";

    private final PrDrafts drafts;

    DraftToolController(PrDrafts drafts) {
        this.drafts = drafts;
    }

    /** T-03 */
    @ToolCallers(value = Agent.INTAKE, role = Role.REQUESTER)
    @PutMapping(PATH)
    Data<PrDrafts.Draft> save(
            @RequestAttribute(ToolRun.NAME) ToolRun run,
            @PathVariable UUID purchaseRequestId,
            @RequestHeader("X-Pr-Id") String target,
            @RequestHeader(name = "X-Pr-Line-Id", required = false) UUID headerLineId,
            @RequestHeader("If-Match") String ifMatch,
            @Valid @RequestBody PrDrafts.Save request) {
        sameRequest(purchaseRequestId, target);
        return new Data<>(drafts.save(run, purchaseRequestId, headerLineId, ifMatch, request));
    }

    /** T-38. 화면의 조회(U-010)와 같고, 요청자는 로그인 사용자가 아니라 실행을 시작한 직원이다. */
    @ToolCallers(value = Agent.INTAKE, role = Role.REQUESTER)
    @GetMapping(PATH)
    Data<PrDrafts.Detail> read(
            @RequestAttribute(ToolRun.NAME) ToolRun run,
            @PathVariable UUID purchaseRequestId,
            @RequestHeader("X-Pr-Id") String target) {
        sameRequest(purchaseRequestId, target);
        return new Data<>(drafts.read(purchaseRequestId, run.actor()));
    }

    private static void sameRequest(UUID purchaseRequestId, String target) {
        if (!purchaseRequestId.toString().equalsIgnoreCase(target)) {
            throw RfqLines.notFound();
        }
    }
}
