package com.venfit.backend.rfq;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.Tasks;
import com.venfit.backend.common.Tasks.TaskCommand;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** 끝난 품목행의 통지·취소 메일 초안(U-125). 글은 에이전트가 T-14로 쓰고, 발송은 따로 승인한다. */
@Service
class NoticeDrafts {

    private final RfqLines lines;
    private final MailDrafts drafts;
    private final Tasks tasks;
    private final Access access;
    private final JdbcClient jdbc;
    private final JsonMapper json;

    NoticeDrafts(
            RfqLines lines,
            MailDrafts drafts,
            Tasks tasks,
            Access access,
            JdbcClient jdbc,
            JsonMapper json) {
        this.lines = lines;
        this.drafts = drafts;
        this.tasks = tasks;
        this.access = access;
        this.jdbc = jdbc;
        this.json = json;
    }

    record NoticeCreate(
            List<@NotNull UUID> rfqVendorIds, @Pattern(regexp = "[^\\x00]*") String reason) {}

    record NoticeCreated(List<UUID> draftIds, UUID taskRunId) {}

    private record NoticeTask(List<UUID> draftIds, List<UUID> rfqVendorIds, String reason) {}

    @Transactional
    NoticeCreated create(UUID rfqId, String key, NoticeCreate request) {
        String buyer = lines.buyer();
        UUID lineId = lines.ofRfq(rfqId);
        lines.owned(lineId);
        if (request.rfqVendorIds() == null || request.rfqVendorIds().isEmpty()) {
            throw new ApiException(ErrorCode.NO_TARGET_SELECTED, "통지할 업체를 선택해 주세요.");
        }
        if (request.reason() == null || request.reason().isBlank()) {
            throw new ApiException(ErrorCode.REASON_REQUIRED, "사유를 입력해 주세요.");
        }
        List<UUID> ids = request.rfqVendorIds().stream().distinct().toList();
        lines.serialize("NOTICE_DRAFT/" + key);
        var line = lines.lock(lineId);
        var before = existing(lineId, key, ids, request.reason());
        if (before.isPresent()) {
            return before.get();
        }
        if (!line.closed()) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED, "구매요청이나 품목행이 삭제된 견적요청만 통지할 수 있습니다.");
        }
        if (count(
                        "SELECT count(*) FROM venfit.rfq_vendor WHERE rfq_vendor_id IN (:ids) AND rfq_id = :rfqId AND sent_at IS NOT NULL",
                        ids,
                        rfqId)
                != ids.size()) {
            throw new ApiException(ErrorCode.VENDOR_NOT_ELIGIBLE, "견적요청을 보내지 않은 업체가 있습니다.");
        }
        List<UUID> draftIds =
                ids.stream().map(id -> drafts.openOrCreate(id, "NOTICE_MAIL")).toList();
        UUID task =
                tasks.enqueue(
                        new TaskCommand(
                                "USER_ACTION",
                                key,
                                "NOTICE_DRAFT",
                                lineId,
                                buyer,
                                Map.of(
                                        "draftIds",
                                        draftIds,
                                        "rfqVendorIds",
                                        ids,
                                        "reason",
                                        request.reason())));
        return new NoticeCreated(draftIds, task);
    }

    private int count(String sql, List<UUID> ids, UUID rfqId) {
        return jdbc.sql(sql).param("ids", ids).param("rfqId", rfqId).query(Integer.class).single();
    }

    /** 같은 키로 이미 만든 결과. 업체의 순서는 달라도 같은 요청이다. */
    private Optional<NoticeCreated> existing(
            UUID lineId, String key, List<UUID> ids, String reason) {
        return jdbc.sql(
                        "SELECT task_run_id, purchase_request_line_id, payload FROM venfit.task_run WHERE tenant_id = ? AND event_id = ? AND task = 'NOTICE_DRAFT'")
                .params(access.tenantId(), key)
                .query((rs, i) -> {
                    NoticeTask task = json.readValue(rs.getString("payload"), NoticeTask.class);
                    if (!lineId.equals(rs.getObject("purchase_request_line_id", UUID.class))
                            || !new HashSet<>(ids).equals(new HashSet<>(task.rfqVendorIds()))
                            || !reason.equals(task.reason())) {
                        throw new ApiException(
                                ErrorCode.IDEMPOTENCY_CONFLICT, "같은 요청 키로 다른 통지 초안을 만들었습니다.");
                    }
                    return new NoticeCreated(
                            task.draftIds(), rs.getObject("task_run_id", UUID.class));
                })
                .optional();
    }
}
