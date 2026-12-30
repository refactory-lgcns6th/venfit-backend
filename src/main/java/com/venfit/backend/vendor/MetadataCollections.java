package com.venfit.backend.vendor;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.rfq.RfqLines;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** 업체 근거 수집의 횟수와 대상 기록(T-10). 메타데이터 에이전트는 업체 추천 에이전트가 시작한다. */
@Service
class MetadataCollections {

    /** 수집을 부를 수 있는 작업과 그 작업이 쓰는 종류. */
    private static final Map<String, Trigger> TRIGGERS =
            Map.of(
                    "VENDOR_RECOMMEND", Trigger.AUTO,
                    "RECOMMEND_RERUN", Trigger.AUTO,
                    "EVIDENCE_COLLECT", Trigger.BUYER_REQUEST);

    private final JdbcClient jdbc;
    private final Access access;
    private final RfqLines lines;
    private final JsonMapper json;

    MetadataCollections(JdbcClient jdbc, Access access, RfqLines lines, JsonMapper json) {
        this.jdbc = jdbc;
        this.access = access;
        this.lines = lines;
        this.json = json;
    }

    enum Trigger {
        AUTO,
        BUYER_REQUEST
    }

    /** 영업 상태는 이 도구로 수집하지 않는다. */
    record Target(
            @NotNull Long vendorId,
            @NotEmpty
                    List<@NotNull @Pattern(regexp = "(?!business_status$)\\w+") String>
                            metaCodes) {}

    record CollectRequest(
            @NotNull UUID purchaseRequestLineId,
            @NotEmpty List<@NotNull @Valid Target> targets,
            @NotNull Trigger triggerKind) {}

    record Collection(UUID evalRunId, int callNo, int callsRemaining) {}

    private record Recorded(UUID evalRunId, int callNo, int callsRemaining, boolean same) {}

    @Transactional
    Collection collect(
            ToolRun run, UUID headerLineId, String idempotencyKey, CollectRequest request) {
        UUID lineId = request.purchaseRequestLineId();
        RfqLines.requireSameLine(headerLineId, lineId);
        var line = lines.lock(lineId);
        Trigger trigger = TRIGGERS.get(run.task());
        if (trigger == null) {
            throw new ApiException(ErrorCode.ACTION_NOT_ALLOWED, "이 작업에서는 근거를 수집할 수 없습니다.");
        }
        if (trigger != request.triggerKind()) {
            throw invalid("triggerKind");
        }
        String key = RfqLines.key(idempotencyKey);
        String body = json.writeValueAsString(request);
        var recorded =
                jdbc.sql(
                                "SELECT eval_run_id, call_no, calls_remaining, request_body = ?::jsonb AS same FROM venfit.collection_call WHERE tenant_id = ? AND request_id = ?::uuid")
                        .params(body, access.tenantId(), key)
                        .query(Recorded.class)
                        .optional();
        if (recorded.isPresent()) {
            var first = recorded.get();
            if (!first.same()) {
                throw conflict();
            }
            return new Collection(first.evalRunId(), first.callNo(), first.callsRemaining());
        }
        line.requireOpen();
        UUID evalRunId = evaluation(run, lineId);
        requireVendors(request.targets());

        int callNo =
                jdbc.sql(
                                "UPDATE venfit.purchase_request_line SET meta_agent_calls = meta_agent_calls + 1, updated_at = now() WHERE purchase_request_line_id = ? AND meta_agent_calls < 3 RETURNING meta_agent_calls")
                        .param(lineId)
                        .query(Integer.class)
                        .optional()
                        .orElseThrow(() ->
                                new ApiException(
                                        ErrorCode.METADATA_LIMIT_REACHED,
                                        "품목행의 근거 수집 횟수를 모두 썼습니다."));
        var collection = new Collection(evalRunId, callNo, 3 - callNo);
        int added =
                jdbc.sql(
                                """
                                INSERT INTO venfit.collection_call (tenant_id, purchase_request_line_id, eval_run_id, request_id, request_body, call_no, calls_remaining)
                                VALUES (?, ?, ?, ?::uuid, ?::jsonb, ?, ?) ON CONFLICT (tenant_id, request_id) DO NOTHING
                                """)
                        .params(
                                access.tenantId(),
                                lineId,
                                evalRunId,
                                key,
                                body,
                                callNo,
                                collection.callsRemaining())
                        .update();
        if (added == 0) {
            // 다른 품목행이 같은 키를 동시에 썼다. 예외로 차감도 되돌린다
            throw conflict();
        }
        jdbc.sql(
                        """
                        INSERT INTO venfit.eval_collect_item (tenant_id, eval_run_id, vendor_id, meta_code, trigger, call_no, status, requested_by)
                        SELECT DISTINCT :tenant::uuid, :eval::uuid, (t ->> 'vendorId')::bigint, m, :trigger, :callNo, 'QUEUED', :requestedBy::text
                        FROM jsonb_array_elements(:body::jsonb -> 'targets') t, jsonb_array_elements_text(t -> 'metaCodes') m
                        """)
                .param("tenant", access.tenantId())
                .param("eval", evalRunId)
                .param("trigger", trigger.name())
                .param("callNo", callNo)
                .param("requestedBy", trigger == Trigger.BUYER_REQUEST ? run.actor() : null)
                .param("body", body)
                .update();
        return collection;
    }

    /** 이 실행이 맡은 평가. 실행 종료(T-34)와 겹쳐 끝난 평가에 기록하지 않도록 잠근다. */
    private UUID evaluation(ToolRun run, UUID lineId) {
        return jdbc.sql(
                        """
                        SELECT e.eval_run_id FROM venfit.eval_run e
                        JOIN venfit.task_run t ON t.tenant_id = e.tenant_id AND t.payload ->> 'evalRunId' = e.eval_run_id::text
                        WHERE t.task_run_id = ? AND e.tenant_id = ? AND e.purchase_request_line_id = ?
                          AND e.status NOT IN ('DONE', 'FAILED', 'STOPPED')
                        FOR SHARE OF e
                        """)
                .params(run.taskRunId(), access.tenantId(), lineId)
                .query(UUID.class)
                .optional()
                .orElseThrow(
                        () -> new ApiException(ErrorCode.ACTION_NOT_ALLOWED, "진행 중인 업체 평가가 없습니다."));
    }

    private void requireVendors(List<Target> targets) {
        var ids = targets.stream().map(Target::vendorId).collect(Collectors.toSet());
        int found =
                jdbc.sql("SELECT count(*) FROM common_mirror.vendor WHERE vendor_id IN (:ids)")
                        .param("ids", ids)
                        .query(Integer.class)
                        .single();
        if (found != ids.size()) {
            throw invalid("targets");
        }
    }

    private static ApiException conflict() {
        return new ApiException(ErrorCode.IDEMPOTENCY_CONFLICT, "같은 요청 키로 다른 내용을 보냈습니다.");
    }

    private static ApiException invalid(String field) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, "입력값을 확인해 주세요.", List.of(field));
    }
}
