package com.venfit.backend.negotiation;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.Tasks;
import com.venfit.backend.common.Tasks.TaskCommand;
import com.venfit.backend.negotiation.NegotiationTargets.Target;
import com.venfit.backend.negotiation.Reinquiries.DraftRequested;
import com.venfit.backend.rfq.MailDrafts;
import com.venfit.backend.rfq.RfqLines;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 승인된 목표로 협상 메일 초안을 요청한다(U-078). 글은 에이전트가 T-14로 쓰고, 발송은 U-054로 따로 승인한다. */
@Service
class NegotiationMails {

    private static final String TASK = "NEGOTIATION_DRAFT";
    private static final String KIND = "NEGOTIATION_MAIL";

    private final NegotiationSupport support;
    private final NegotiationTargets targets;
    private final RfqLines lines;
    private final MailDrafts drafts;
    private final Tasks tasks;
    private final JdbcClient jdbc;

    NegotiationMails(
            NegotiationSupport support,
            NegotiationTargets targets,
            RfqLines lines,
            MailDrafts drafts,
            Tasks tasks,
            JdbcClient jdbc) {
        this.support = support;
        this.targets = targets;
        this.lines = lines;
        this.drafts = drafts;
        this.tasks = tasks;
        this.jdbc = jdbc;
    }

    @Transactional
    DraftRequested request(UUID targetVersionId, String key) {
        String buyer = lines.buyer();
        UUID vendorId = targets.target(targetVersionId).rfqVendorId();
        UUID lineId = support.vendor(vendorId).purchaseRequestLineId();
        lines.owned(lineId);
        lines.serialize(TASK + "/" + key);
        var line = lines.lock(lineId);
        var before = support.before(key, TASK, lineId, Map.of("draftVersionId", targetVersionId));
        if (before.isPresent()) {
            return new DraftRequested(
                    UUID.fromString(before.get().payload().get("draftId").asString()),
                    before.get().taskRunId());
        }
        lines.requireMailable(line, KIND, vendorId);
        Target target = targets.target(targetVersionId);
        if (!target.latest()
                || !"DONE".equals(target.status())
                || !support.vendor(vendorId).negotiating()) {
            throw new ApiException(ErrorCode.TARGET_NOT_APPROVED, "승인된 최신 협상 목표가 아닙니다.");
        }
        if (drafts.remaining(vendorId, "NEGOTIATION") <= 0) {
            throw new ApiException(ErrorCode.SEND_LIMIT_REACHED, "이 업체에 보낼 수 있는 횟수를 모두 썼습니다.");
        }
        UUID draftId = drafts.rewrite(vendorId, KIND);
        jdbc.sql("UPDATE venfit.draft SET basis_draft_version_id = ? WHERE draft_id = ?")
                .params(targetVersionId, draftId)
                .update();
        UUID task =
                tasks.enqueue(
                        new TaskCommand(
                                "USER_ACTION",
                                key,
                                TASK,
                                lineId,
                                buyer,
                                Map.of("draftId", draftId, "draftVersionId", targetVersionId)));
        return new DraftRequested(draftId, task);
    }
}
