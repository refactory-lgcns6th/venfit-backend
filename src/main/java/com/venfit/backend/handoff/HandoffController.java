package com.venfit.backend.handoff;

import com.venfit.backend.common.Data;
import com.venfit.backend.common.Page;
import com.venfit.backend.rfq.RfqLines;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 업체 선정·ERP 전송 사용자 API (/api/v1). */
@RestController
@RequestMapping("/api/v1")
class HandoffController {

    private final TransferDrafts transferDrafts;
    private final Handoffs handoffs;
    private final CodeMappings codeMappings;
    private final ExecutionQueries executionQueries;
    private final PostHandoffQuotes postHandoffQuotes;

    HandoffController(
            TransferDrafts transferDrafts,
            Handoffs handoffs,
            CodeMappings codeMappings,
            ExecutionQueries executionQueries,
            PostHandoffQuotes postHandoffQuotes) {
        this.transferDrafts = transferDrafts;
        this.handoffs = handoffs;
        this.codeMappings = codeMappings;
        this.executionQueries = executionQueries;
        this.postHandoffQuotes = postHandoffQuotes;
    }

    @GetMapping("/purchase-request-lines/{purchaseRequestLineId}/erp-transfer-targets")
    Data<TransferDrafts.TransferTargetsResponse> transferTargets(
            @PathVariable UUID purchaseRequestLineId) {
        return new Data<>(transferDrafts.targetsForBuyer(purchaseRequestLineId));
    }

    @PostMapping("/purchase-request-lines/{purchaseRequestLineId}/erp-transfer-drafts")
    Data<TransferDrafts.TransferDraftResponse> createAdditionalDraft(
            @PathVariable UUID purchaseRequestLineId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody TransferDrafts.CreateAdditionalDraftRequest body) {
        return new Data<>(
                transferDrafts.createAdditionalForBuyer(
                        purchaseRequestLineId, RfqLines.key(idempotencyKey), body));
    }

    @PostMapping("/purchase-request-lines/{purchaseRequestLineId}/erp-transfers")
    ResponseEntity<Data<?>> selectAndApprove(
            @PathVariable UUID purchaseRequestLineId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody Handoffs.SelectRequest body) {
        Handoffs.SelectOutcome out =
                handoffs.selectAndApprove(
                        purchaseRequestLineId, RfqLines.key(idempotencyKey), body);
        if (out.closedOnly()) {
            return ResponseEntity.ok(
                    new Data<>(
                            new Handoffs.ClosedSelectionResponse(
                                    out.draftId(), out.selectedAt(), out.status())));
        }
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(
                        new Data<>(
                                new Handoffs.TransferApprovalResponse(
                                        out.approvalId(),
                                        out.draftId(),
                                        out.selectedAt(),
                                        out.executionId(),
                                        out.status())));
    }

    @GetMapping("/erp-transfers/{draftId}")
    Data<Handoffs.TransferResultResponse> transferResult(@PathVariable UUID draftId) {
        return new Data<>(handoffs.resultForBuyer(draftId));
    }

    @PatchMapping("/erp-transfers/{draftId}")
    Data<TransferDrafts.TransferDraftResponse> patchDraft(
            @PathVariable UUID draftId,
            @RequestHeader("If-Match") String ifMatch,
            @RequestBody TransferDrafts.PatchDraftRequest body) {
        return new Data<>(transferDrafts.patchForBuyer(draftId, ifMatch, body));
    }

    @PostMapping("/erp-transfers/{draftId}/approve")
    ResponseEntity<Data<Handoffs.ReapproveResponse>> reapprove(
            @PathVariable UUID draftId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody Handoffs.ReapproveRequest body) {
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(new Data<>(handoffs.reapprove(draftId, RfqLines.key(idempotencyKey), body)));
    }

    @PostMapping("/erp-transfers/{draftId}/reconcile")
    Data<Handoffs.ReconcileResponse> reconcile(
            @PathVariable UUID draftId, @RequestHeader("Idempotency-Key") String idempotencyKey) {
        RfqLines.key(idempotencyKey);
        return new Data<>(handoffs.reconcileForUser(draftId));
    }

    @PostMapping("/erp-transfers/{draftId}/receipts/{handoffReceiptId}/resolve")
    Data<Handoffs.ManualResolveResponse> resolveUnknown(
            @PathVariable UUID draftId,
            @PathVariable UUID handoffReceiptId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody Handoffs.ManualResolveRequest body) {
        return new Data<>(
                handoffs.resolveUnknown(
                        draftId, handoffReceiptId, RfqLines.key(idempotencyKey), body));
    }

    @PostMapping("/erp-transfers/{draftId}/revoke")
    Data<Handoffs.RevokeResponse> revoke(
            @PathVariable UUID draftId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody Handoffs.RevokeRequest body) {
        return new Data<>(handoffs.revokeForBuyer(draftId, RfqLines.key(idempotencyKey), body));
    }

    @GetMapping("/purchase-request-lines/{purchaseRequestLineId}/post-handoff-quotes")
    Data<List<PostHandoffQuotes.PostHandoffQuote>> postHandoffQuotes(
            @PathVariable UUID purchaseRequestLineId) {
        return new Data<>(postHandoffQuotes.list(purchaseRequestLineId));
    }

    @PostMapping("/quotes/{quoteId}/rehandoff-decision")
    Data<PostHandoffQuotes.DecisionResponse> decideRehandoff(
            @PathVariable UUID quoteId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestBody(required = false) PostHandoffQuotes.DecisionRequest body) {
        return new Data<>(postHandoffQuotes.decide(quoteId, RfqLines.key(idempotencyKey), body));
    }

    @GetMapping("/erp-code-mappings")
    Page<CodeMappings.CodeMappingItem> codeMappings(
            @RequestParam(required = false) String mapKind,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) UUID cursor,
            @RequestParam(required = false) Integer limit) {
        return codeMappings.listForBuyer(mapKind, status, cursor, limit);
    }

    @PostMapping("/erp-code-mappings/{tenantCodeMapId}/confirm")
    Data<CodeMappings.ConfirmResponse> confirmCodeMapping(
            @PathVariable UUID tenantCodeMapId, @RequestBody CodeMappings.ConfirmRequest body) {
        return new Data<>(codeMappings.confirmForBuyer(tenantCodeMapId, body));
    }

    @GetMapping("/executions")
    Page<ExecutionQueries.ExecutionItem> executions(
            @RequestParam(required = false) String targetType,
            @RequestParam(required = false) UUID targetId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) UUID cursor,
            @RequestParam(required = false) Integer limit) {
        return executionQueries.list(targetType, targetId, status, cursor, limit);
    }
}
