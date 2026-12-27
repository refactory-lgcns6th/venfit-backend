package com.venfit.backend.negotiation;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.Tasks;
import com.venfit.backend.common.Tasks.TaskCommand;
import com.venfit.backend.quote.Quotes;
import com.venfit.backend.rfq.MailDrafts;
import com.venfit.backend.rfq.RfqLines;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** 재문의 메일 초안 요청(U-074). 글은 에이전트가 T-14로 쓴다. */
@Service
class Reinquiries {

    private static final String TASK = "REINQUIRY_DRAFT";

    private final NegotiationSupport support;
    private final RfqLines lines;
    private final MailDrafts drafts;
    private final Tasks tasks;
    private final JdbcClient jdbc;
    private final JsonMapper json;

    Reinquiries(
            NegotiationSupport support,
            RfqLines lines,
            MailDrafts drafts,
            Tasks tasks,
            JdbcClient jdbc,
            JsonMapper json) {
        this.support = support;
        this.lines = lines;
        this.drafts = drafts;
        this.tasks = tasks;
        this.jdbc = jdbc;
        this.json = json;
    }

    record Reinquiry(@NotNull UUID rfqVendorId, List<String> missingFields) {}

    record DraftRequested(UUID draftId, UUID taskRunId) {}

    @Transactional
    DraftRequested request(UUID lineId, String key, Reinquiry request) {
        String buyer = lines.buyer();
        lines.owned(lineId);
        if (request.missingFields() == null
                || request.missingFields().isEmpty()
                || request.missingFields().stream()
                        .anyMatch(f -> f == null || !Quotes.PATCHABLE_FIELDS.contains(f))) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "다시 물어볼 견적 항목을 선택해 주세요.",
                    List.of("missingFields"));
        }
        UUID vendorId = request.rfqVendorId();
        List<String> fields = request.missingFields().stream().distinct().sorted().toList();
        lines.serialize(TASK + "/" + key);
        var line = lines.lock(lineId);
        var before =
                support.before(
                        key,
                        TASK,
                        lineId,
                        Map.of("rfqVendorId", vendorId, "missingFields", fields));
        if (before.isPresent()) {
            return new DraftRequested(
                    UUID.fromString(before.get().payload().get("draftId").asString()),
                    before.get().taskRunId());
        }
        var vendor = support.vendor(vendorId);
        if (!lineId.equals(vendor.purchaseRequestLineId())) {
            throw RfqLines.notFound();
        }
        lines.requireMailable(line, "REINQUIRY_MAIL", vendorId);
        if (vendor.lastReplyAt() == null || List.of("REMOVED", "ENDED").contains(vendor.status())) {
            throw new ApiException(ErrorCode.VENDOR_NOT_ELIGIBLE, "회신을 받은 업체에만 다시 물어볼 수 있습니다.");
        }
        if (drafts.remaining(vendorId, "REINQUIRY") <= 0) {
            throw new ApiException(ErrorCode.SEND_LIMIT_REACHED, "이 업체에 보낼 수 있는 횟수를 모두 썼습니다.");
        }
        UUID draftId = drafts.rewrite(vendorId, "REINQUIRY_MAIL");
        jdbc.sql(
                        """
                        UPDATE venfit.draft SET context = jsonb_build_object('missingFields', ?::jsonb) || COALESCE(
                            (SELECT jsonb_build_object('quoteId', q.quote_id, 'sourceLocations', q.source_locations) FROM venfit.quote q JOIN venfit.mail_message m ON m.mail_message_id = q.mail_message_id
                             WHERE q.rfq_vendor_id = ? ORDER BY m.received_at DESC, q.version_no DESC LIMIT 1), '{}')
                        WHERE draft_id = ?\
                        """)
                .params(json.writeValueAsString(fields), vendorId, draftId)
                .update();
        UUID task =
                tasks.enqueue(
                        new TaskCommand(
                                "USER_ACTION",
                                key,
                                TASK,
                                lineId,
                                buyer,
                                Map.of(
                                        "draftId",
                                        draftId,
                                        "rfqVendorId",
                                        vendorId,
                                        "missingFields",
                                        fields)));
        return new DraftRequested(draftId, task);
    }
}
