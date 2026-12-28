package com.venfit.backend.rfq;

import com.venfit.backend.common.Data;
import com.venfit.backend.common.Page;
import com.venfit.backend.rfq.DeadlineDecisions.DeadlineDecided;
import com.venfit.backend.rfq.DeadlineDecisions.DeadlineDecision;
import com.venfit.backend.rfq.MailDecisions.Decided;
import com.venfit.backend.rfq.MailDecisions.Reason;
import com.venfit.backend.rfq.MailDrafts.DraftCreated;
import com.venfit.backend.rfq.MailDrafts.DraftEdit;
import com.venfit.backend.rfq.MailDrafts.DraftView;
import com.venfit.backend.rfq.MailSends.Approve;
import com.venfit.backend.rfq.MailSends.Approved;
import com.venfit.backend.rfq.MailSends.Reconciled;
import com.venfit.backend.rfq.MailSends.Resolve;
import com.venfit.backend.rfq.MailSends.Resolved;
import com.venfit.backend.rfq.MailSends.SendView;
import com.venfit.backend.rfq.NoticeDrafts.NoticeCreate;
import com.venfit.backend.rfq.NoticeDrafts.NoticeCreated;
import com.venfit.backend.rfq.Replies.Excluded;
import com.venfit.backend.rfq.Replies.Exclusion;
import com.venfit.backend.rfq.Replies.LinkRequest;
import com.venfit.backend.rfq.Replies.LinkedView;
import com.venfit.backend.rfq.Replies.MailView;
import com.venfit.backend.rfq.Replies.ReplyDone;
import com.venfit.backend.rfq.Replies.ReplyView;
import com.venfit.backend.rfq.Replies.Unlinked;
import com.venfit.backend.rfq.RfqQueries.RfqView;
import com.venfit.backend.rfq.RfqRequests.RfqCreate;
import com.venfit.backend.rfq.RfqRequests.RfqCreated;
import com.venfit.backend.rfq.RfqTargets.Choice;
import com.venfit.backend.rfq.RfqTargets.ChoiceResult;
import jakarta.validation.Valid;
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
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
class RfqController {

    private static final String KEY = "Idempotency-Key";

    private final RfqRequests requests;
    private final RfqTargets targets;
    private final RfqQueries queries;
    private final MailDrafts drafts;
    private final NoticeDrafts notices;
    private final MailDecisions decisions;
    private final MailSends sends;
    private final Replies replies;
    private final Documents documents;
    private final DeadlineDecisions deadlines;

    RfqController(
            RfqRequests requests,
            RfqTargets targets,
            RfqQueries queries,
            MailDrafts drafts,
            NoticeDrafts notices,
            MailDecisions decisions,
            MailSends sends,
            Replies replies,
            Documents documents,
            DeadlineDecisions deadlines) {
        this.requests = requests;
        this.targets = targets;
        this.queries = queries;
        this.drafts = drafts;
        this.notices = notices;
        this.decisions = decisions;
        this.sends = sends;
        this.replies = replies;
        this.documents = documents;
        this.deadlines = deadlines;
    }

    /** U-046 */
    @PostMapping("/purchase-request-lines/{purchaseRequestLineId}/rfq-target-choices")
    Data<ChoiceResult> choose(
            @PathVariable UUID purchaseRequestLineId, @Valid @RequestBody Choice request) {
        return new Data<>(targets.choose(purchaseRequestLineId, request));
    }

    /** U-050 */
    @PostMapping("/purchase-request-lines/{purchaseRequestLineId}/rfqs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Data<RfqCreated> create(
            @PathVariable UUID purchaseRequestLineId,
            @RequestHeader(KEY) String key,
            @Valid @RequestBody RfqCreate request) {
        return new Data<>(requests.create(purchaseRequestLineId, RfqLines.key(key), request));
    }

    /** U-051 */
    @GetMapping("/rfqs/{rfqId}")
    Data<RfqView> rfq(@PathVariable UUID rfqId) {
        return new Data<>(queries.rfq(rfqId));
    }

    /** U-052 */
    @GetMapping("/mail-drafts/{draftId}")
    ResponseEntity<Data<DraftView>> draft(
            @PathVariable UUID draftId, @RequestParam(required = false) Integer versionNo) {
        DraftView draft = drafts.view(draftId, versionNo);
        return ResponseEntity.ok()
                .eTag(draft.payloadHash())
                .body(new Data<>(draft.with(drafts.recipientCheck(draft))));
    }

    /** U-063 */
    @PostMapping("/rfqs/{rfqId}/deadline-decisions")
    Data<DeadlineDecided> decideDeadline(
            @PathVariable UUID rfqId,
            @RequestHeader(KEY) String key,
            @Valid @RequestBody DeadlineDecision request) {
        return new Data<>(deadlines.decide(rfqId, RfqLines.key(key), request));
    }

    /** U-125 */
    @PostMapping("/rfqs/{rfqId}/notice-drafts")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Data<NoticeCreated> createNotices(
            @PathVariable UUID rfqId,
            @RequestHeader(KEY) String key,
            @Valid @RequestBody NoticeCreate request) {
        return new Data<>(notices.create(rfqId, RfqLines.key(key), request));
    }

    /** U-053 */
    @PatchMapping("/mail-drafts/{draftId}")
    Data<DraftCreated> editDraft(
            @PathVariable UUID draftId,
            @RequestHeader("If-Match") String ifMatch,
            @Valid @RequestBody DraftEdit request) {
        return new Data<>(drafts.edit(draftId, ifMatch, request));
    }

    /** U-054 */
    @PostMapping("/mail-drafts/{draftId}/approve")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Data<Approved> approve(
            @PathVariable UUID draftId,
            @RequestHeader(KEY) String key,
            @Valid @RequestBody Approve request) {
        return new Data<>(sends.approve(draftId, RfqLines.key(key), request));
    }

    /** U-055 */
    @PostMapping("/mail-drafts/{draftId}/reject")
    Data<Decided> reject(@PathVariable UUID draftId, @Valid @RequestBody Reason request) {
        return new Data<>(decisions.reject(draftId, request));
    }

    /** U-056 */
    @PostMapping("/mail-approvals/{approvalId}/revoke")
    Data<Decided> revoke(@PathVariable UUID approvalId, @Valid @RequestBody Reason request) {
        return new Data<>(decisions.revoke(approvalId, request));
    }

    /** U-057 */
    @GetMapping("/mail-sends/{executionId}")
    Data<SendView> send(@PathVariable UUID executionId) {
        return new Data<>(sends.view(executionId));
    }

    /** U-058. 확인은 몇 번을 불러도 결과가 같아 키는 모양만 본다. */
    @PostMapping("/mail-sends/{executionId}/reconcile")
    Data<Reconciled> reconcile(@PathVariable UUID executionId, @RequestHeader(KEY) String key) {
        RfqLines.key(key);
        return new Data<>(sends.reconcile(executionId));
    }

    /** 결과를 모르는 발송을 담당자가 확인한 근거로 푼다. */
    @PostMapping("/mail-sends/{executionId}/resolve")
    Data<Resolved> resolve(
            @PathVariable UUID executionId,
            @RequestHeader(KEY) String key,
            @Valid @RequestBody Resolve body) {
        return new Data<>(sends.resolve(executionId, RfqLines.key(key), body));
    }

    /** U-059 */
    @GetMapping("/rfqs/{rfqId}/replies")
    Data<List<ReplyView>> replies(
            @PathVariable UUID rfqId, @RequestParam(required = false) UUID rfqVendorId) {
        return new Data<>(replies.list(rfqId, rfqVendorId));
    }

    /** U-135 */
    @GetMapping("/received-messages")
    Page<Unlinked> unlinked(
            @RequestParam(required = false) String processStatus,
            @RequestParam(required = false) UUID cursor,
            @RequestParam(required = false) Integer limit) {
        return replies.unlinked(processStatus, cursor, limit);
    }

    /** U-060 */
    @GetMapping("/received-messages/{mailMessageId}")
    Data<MailView> receivedMessage(@PathVariable UUID mailMessageId) {
        return new Data<>(replies.mail(mailMessageId));
    }

    /** U-062 */
    @PostMapping("/received-messages/{mailMessageId}/links")
    Data<LinkedView> link(
            @PathVariable UUID mailMessageId, @Valid @RequestBody LinkRequest request) {
        return new Data<>(replies.link(mailMessageId, request));
    }

    /** 이 업체의 회신이 아니라고 확인한 후보를 뺀다. */
    @PostMapping("/received-messages/{mailMessageId}/candidate-exclusions")
    Data<Excluded> exclude(
            @PathVariable UUID mailMessageId, @Valid @RequestBody Exclusion request) {
        return new Data<>(replies.exclude(mailMessageId, request));
    }

    /** U-134 */
    @PostMapping("/rfq-vendors/{rfqVendorId}/buyer-reply/complete")
    Data<ReplyDone> completeReply(@PathVariable UUID rfqVendorId) {
        return new Data<>(replies.completeReply(rfqVendorId));
    }

    /** U-061 */
    @GetMapping("/received-messages/{mailMessageId}/attachments/{index}")
    ResponseEntity<byte[]> attachment(@PathVariable UUID mailMessageId, @PathVariable int index) {
        return documents.attachment(mailMessageId, index);
    }
}
