package com.venfit.backend.rfq;

import com.venfit.backend.common.Data;
import com.venfit.backend.common.ToolCallers;
import com.venfit.backend.common.ToolCallers.Agent;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.rfq.MailDrafts.DraftCreate;
import com.venfit.backend.rfq.MailDrafts.DraftCreated;
import com.venfit.backend.rfq.Replies.Classified;
import com.venfit.backend.rfq.Replies.ToolReply;
import com.venfit.backend.rfq.RfqQueries.RfqView;
import jakarta.validation.Valid;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.format.annotation.DateTimeFormat.ISO;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** 에이전트 도구 API. 호출자와 실행 상태는 앞단이 확인하고, 여기서는 대상 품목행만 대조한다. */
@RestController
@RequestMapping("/tools/v1")
class RfqToolController {

    private static final String LINE = "X-Pr-Line-Id";

    private final MailDrafts drafts;
    private final Replies replies;
    private final RfqQueries queries;

    RfqToolController(MailDrafts drafts, Replies replies, RfqQueries queries) {
        this.drafts = drafts;
        this.replies = replies;
        this.queries = queries;
    }

    /** T-14 */
    @ToolCallers(
            value = {Agent.QUOTATION, Agent.NEGOTIATION},
            systemTasks = "REMINDER_DRAFT")
    @PostMapping("/mail-drafts")
    Data<DraftCreated> createDraft(
            @RequestAttribute(ToolRun.NAME) ToolRun run,
            @RequestHeader(LINE) UUID lineId,
            @Valid @RequestBody DraftCreate request) {
        drafts.requireOwnReminder(run, request);
        return new Data<>(drafts.create(lineId, request));
    }

    /** T-35 */
    @ToolCallers(
            value = {Agent.QUOTATION, Agent.NEGOTIATION},
            systemTasks = "REMINDER_DRAFT")
    @GetMapping("/rfq-vendors/{rfqVendorId}/rfq")
    Data<RfqView> rfq(@RequestHeader(LINE) UUID lineId, @PathVariable UUID rfqVendorId) {
        return new Data<>(queries.forAgent(lineId, rfqVendorId));
    }

    /** T-36 */
    @ToolCallers({Agent.QUOTATION, Agent.NEGOTIATION})
    @GetMapping("/mail-drafts/{draftId}")
    Data<JsonNode> draft(
            @RequestHeader(LINE) UUID lineId,
            @PathVariable UUID draftId,
            @RequestParam(required = false) Integer versionNo) {
        return new Data<>(drafts.forAgent(lineId, draftId, versionNo));
    }

    /** T-15 */
    @ToolCallers(value = Agent.QUOTATION, systemTasks = "REMINDER_DRAFT")
    @GetMapping("/rfqs/{rfqId}/replies")
    Data<List<ToolReply>> replies(
            @RequestHeader(LINE) UUID lineId,
            @PathVariable UUID rfqId,
            @RequestParam(required = false) UUID rfqVendorId,
            @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE_TIME)
                    OffsetDateTime since) {
        return new Data<>(replies.forAgent(lineId, rfqId, rfqVendorId, since));
    }

    /** T-31 */
    @ToolCallers(Agent.EVENT)
    @PostMapping("/received-messages/{mailMessageId}/classify")
    Data<Classified> classify(@RequestHeader(LINE) UUID lineId, @PathVariable UUID mailMessageId) {
        return new Data<>(replies.classify(lineId, mailMessageId));
    }
}
