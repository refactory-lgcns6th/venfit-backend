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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** 업체 근거 수집의 횟수, 대상 기록, 업체별 조사 중 표시(T-10). 메타데이터 에이전트는 업체 추천 에이전트가 시작한다. */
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
            @NotEmpty List<@NotNull @Pattern(regexp = "(?!business_status$)\\w+") String> metaCodes,
            String productModelRef,
            String siteRef) {

        String subjectRef() {
            return new CollectScope(productModelRef, siteRef).subjectRef();
        }
    }

    record CollectRequest(
            @NotNull UUID purchaseRequestLineId,
            @NotEmpty List<@NotNull @Valid Target> targets,
            @NotNull Trigger triggerKind) {}

    /** 전부 대기하거나 이미 결과가 있으면 callNo가 null이고, 에이전트는 수집을 시작하지 않는다. */
    record Collection(
            UUID evalRunId,
            Integer callNo,
            int callsRemaining,
            List<Target> targets,
            List<Target> waitingTargets) {}

    private record Recorded(UUID evalRunId, int callNo, int callsRemaining, boolean same) {}

    private record Item(long vendorId, String metaCode, String subjectRef) {}

    @Transactional
    Collection collect(
            ToolRun run, UUID headerLineId, String idempotencyKey, CollectRequest request) {
        UUID lineId = request.purchaseRequestLineId();
        RfqLines.requireSameLine(headerLineId, lineId);
        String key = RfqLines.key(idempotencyKey);
        lines.serialize("metadata.collect/" + key);
        var line = lines.lock(lineId);
        Trigger trigger = TRIGGERS.get(run.task());
        if (trigger == null) {
            throw new ApiException(ErrorCode.ACTION_NOT_ALLOWED, "이 작업에서는 근거를 수집할 수 없습니다.");
        }
        if (trigger != request.triggerKind()) {
            throw invalid("triggerKind");
        }
        requireRefs(request.targets());
        String body = json.writeValueAsString(request);
        // 품목행을 기다리는 동안 T-34가 끝냈으면 재전송도 거절한다
        UUID evalRunId = evaluation(run, lineId);
        var recorded =
                jdbc.sql(
                                "SELECT eval_run_id, call_no, calls_remaining, request_body = ?::jsonb AS same FROM venfit.collection_call WHERE tenant_id = ? AND request_id = ?::uuid")
                        .params(body, access.tenantId(), key)
                        .query(Recorded.class)
                        .optional();
        if (recorded.isPresent()) {
            var first = recorded.get();
            if (!first.same()) {
                throw new ApiException(ErrorCode.IDEMPOTENCY_CONFLICT, "같은 요청 키로 다른 내용을 보냈습니다.");
            }
            return new Collection(
                    first.evalRunId(),
                    first.callNo(),
                    first.callsRemaining(),
                    only(request.targets(), recordedItems(first, false)::remove),
                    only(request.targets(), recordedItems(first, true)::remove));
        }
        line.requireOpen();
        requireVendors(request.targets());

        // 잠근 뒤에 읽어야 방금 표시를 푼 수집의 결과가 보인다
        Set<Long> busy = lockVendors(request.targets());
        Set<Item> known = found(evalRunId, lineId);
        Map<String, String> comparable = comparable(request.targets());
        List<Target> needed =
                only(
                        request.targets(),
                        i ->
                                known.add(
                                        new Item(
                                                i.vendorId(),
                                                i.metaCode(),
                                                comparable.get(i.subjectRef()))));
        var waiting = needed.stream().filter(t -> busy.contains(t.vendorId())).toList();
        var targets = needed.stream().filter(t -> !busy.contains(t.vendorId())).toList();
        if (targets.isEmpty()) {
            int calls =
                    jdbc.sql(
                                    "SELECT meta_agent_calls FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?")
                            .param(lineId)
                            .query(Integer.class)
                            .single();
            return new Collection(evalRunId, null, 3 - calls, targets, waiting);
        }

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
        jdbc.sql(
                        """
                        UPDATE venfit.vendor_refresh_lock SET tenant_id = :tenant, is_updating = true, owner_token = :key::uuid, owner_run_id = :eval,
                            started_at = clock_timestamp(), lease_until = clock_timestamp() + interval '10 minutes', updated_at = now()
                        WHERE vendor_id IN (:vendors)
                        """)
                .param("tenant", access.tenantId())
                .param("key", key)
                .param("eval", evalRunId)
                .param("vendors", vendorIds(targets))
                .update();
        jdbc.sql(
                        """
                        INSERT INTO venfit.collection_call (tenant_id, purchase_request_line_id, eval_run_id, request_id, request_body, call_no, calls_remaining)
                        VALUES (?, ?, ?, ?::uuid, ?::jsonb, ?, ?)
                        """)
                .params(access.tenantId(), lineId, evalRunId, key, body, callNo, 3 - callNo)
                .update();
        String requestedBy = trigger == Trigger.BUYER_REQUEST ? run.actor() : null;
        record(evalRunId, callNo, trigger, requestedBy, "QUEUED", targets);
        // 대기한 항목도 남겨야 같은 키로 다시 불렀을 때 처음 응답을 돌려준다
        record(evalRunId, callNo, trigger, requestedBy, "LOCK_WAITING", waiting);
        return new Collection(evalRunId, callNo, 3 - callNo, targets, waiting);
    }

    /**
     * 그 호출이 맡은 업체의 항목이 모두 끝났으면 조사 중 표시를 푼다. T-30이 결과를 저장한 트랜잭션에서 부른다. 유효 시간이 지났거나 다른 호출이 이어받은 표시는
     * 그대로 둔다.
     */
    @Transactional
    void release(UUID evalRunId, int callNo, long vendorId) {
        // 마지막 두 항목을 동시에 저장해도 한쪽은 상대의 결과를 보도록 잠근 뒤 확인한다
        jdbc.sql("SELECT 1 FROM venfit.vendor_refresh_lock WHERE vendor_id = ? FOR UPDATE")
                .param(vendorId)
                .query(Integer.class)
                .optional();
        jdbc.sql(
                        """
                        UPDATE venfit.vendor_refresh_lock v SET is_updating = false, owner_token = NULL, lease_until = NULL, updated_at = now()
                        FROM venfit.collection_call c
                        WHERE c.tenant_id = ? AND c.eval_run_id = ? AND c.call_no = ? AND v.vendor_id = ?
                          AND v.tenant_id = c.tenant_id AND v.owner_run_id = c.eval_run_id
                          AND v.owner_token = c.request_id AND v.lease_until > clock_timestamp()
                          AND NOT EXISTS (SELECT 1 FROM venfit.eval_collect_item i
                              WHERE i.tenant_id = c.tenant_id AND i.eval_run_id = c.eval_run_id AND i.call_no = c.call_no
                                AND i.vendor_id = v.vendor_id AND i.status NOT IN ('FOUND', 'REUSED', 'UNRESOLVED'))
                        """)
                .params(access.tenantId(), evalRunId, callNo, vendorId)
                .update();
    }

    /** 업체마다 한 행을 번호 순서로 잠그고, 다른 호출이 조사 중인 업체를 돌려준다. 순서가 같아야 겹친 요청끼리 서로 기다리지 않는다. */
    private Set<Long> lockVendors(List<Target> targets) {
        jdbc.sql(
                        """
                        INSERT INTO venfit.vendor_refresh_lock AS v (vendor_id, tenant_id)
                        SELECT id, :tenant::uuid FROM unnest(:vendors::bigint[]) id ORDER BY id
                        ON CONFLICT (vendor_id) DO UPDATE SET updated_at = v.updated_at
                        """)
                .param("tenant", access.tenantId())
                .param("vendors", vendorIds(targets).toArray(Long[]::new))
                .update();
        // 잠금을 기다리는 동안 만료될 수 있어 모두 잠근 뒤의 시각으로 판단한다
        return jdbc.sql(
                        "SELECT vendor_id FROM venfit.vendor_refresh_lock WHERE vendor_id IN (:vendors) AND is_updating AND lease_until > clock_timestamp()")
                .param("vendors", vendorIds(targets))
                .query(Long.class)
                .set();
    }

    /** 이 평가에서 이미 찾았고 지금도 T-09가 돌려주는 결과. 찾지 못한 항목은 다시 조사할 수 있다. */
    private Set<Item> found(UUID evalRunId, UUID lineId) {
        return new HashSet<>(
                jdbc.sql(
                                "SELECT vendor_id, meta_code, "
                                        + CollectScope.comparable("i.subject_ref")
                                        + """
                                         AS subject_ref FROM venfit.eval_collect_item i
                                        WHERE i.tenant_id = :tenant AND i.eval_run_id = :eval
                                          AND i.vendor_meta_id IN (SELECT vendor_meta_id FROM venfit.vendor_meta WHERE \
                                        """
                                        + VendorFacts.REUSABLE
                                        + ")")
                        .param("tenant", access.tenantId())
                        .param("eval", evalRunId)
                        .param("line", lineId)
                        .query(Item.class)
                        .list());
    }

    private Map<String, String> comparable(List<Target> targets) {
        var values = new HashMap<String, String>();
        jdbc.sql(
                        "SELECT s, "
                                + CollectScope.comparable("s")
                                + " AS same FROM unnest(:subjects::text[]) s")
                .param(
                        "subjects",
                        targets.stream()
                                .map(Target::subjectRef)
                                .filter(Objects::nonNull)
                                .toArray(String[]::new))
                .query(
                        (RowCallbackHandler)
                                rs -> values.put(rs.getString("s"), rs.getString("same")));
        return values;
    }

    /** 고른 항목만 남긴다. 고르는 쪽이 한 번 고른 항목을 다시 고르지 않아 겹쳐 보낸 항목은 처음 것만 남는다. */
    private static List<Target> only(List<Target> targets, Predicate<Item> choose) {
        return targets.stream()
                .map(t ->
                        new Target(
                                t.vendorId(),
                                t.metaCodes().stream()
                                        .filter(code ->
                                                choose.test(
                                                        new Item(
                                                                t.vendorId(),
                                                                code,
                                                                t.subjectRef())))
                                        .toList(),
                                t.productModelRef(),
                                t.siteRef()))
                .filter(t -> !t.metaCodes().isEmpty())
                .toList();
    }

    /** 처음 응답의 대기 여부를 LOCK_WAITING으로 되살리므로 이 상태는 나중에도 바꾸면 안 된다. */
    private Set<Item> recordedItems(Recorded call, boolean waiting) {
        return new HashSet<>(
                jdbc.sql(
                                "SELECT vendor_id, meta_code, subject_ref FROM venfit.eval_collect_item WHERE tenant_id = ? AND eval_run_id = ? AND call_no = ? AND (status = 'LOCK_WAITING') = ?")
                        .params(access.tenantId(), call.evalRunId(), call.callNo(), waiting)
                        .query(Item.class)
                        .list());
    }

    private void record(
            UUID evalRunId,
            int callNo,
            Trigger trigger,
            String requestedBy,
            String status,
            List<Target> targets) {
        var items =
                targets.stream()
                        .flatMap(t ->
                                t.metaCodes().stream()
                                        .map(code -> new Item(t.vendorId(), code, t.subjectRef())))
                        .toList();
        jdbc.sql(
                        """
                        INSERT INTO venfit.eval_collect_item (tenant_id, eval_run_id, vendor_id, meta_code, subject_ref, trigger, call_no, status, requested_by)
                        SELECT :tenant::uuid, :eval::uuid, "vendorId", "metaCode", "subjectRef", :trigger, :callNo, :status, :requestedBy::text
                        FROM jsonb_to_recordset(:items::jsonb) AS i ("vendorId" bigint, "metaCode" text, "subjectRef" text)
                        """)
                .param("tenant", access.tenantId())
                .param("eval", evalRunId)
                .param("trigger", trigger.name())
                .param("callNo", callNo)
                .param("status", status)
                .param("requestedBy", requestedBy)
                .param("items", json.writeValueAsString(items))
                .update();
    }

    /** 이 실행이 맡은 평가. T-34와 같은 순서(실행, 평가)로 잠가, 먼저 끝났으면 거절하고 기록하는 중이면 T-34가 기다렸다가 표시를 푼다. */
    private UUID evaluation(ToolRun run, UUID lineId) {
        return jdbc.sql(
                        "SELECT payload ->> 'evalRunId' FROM venfit.task_run WHERE tenant_id = ? AND task_run_id = ? AND status = 'RUNNING' FOR SHARE")
                .params(access.tenantId(), run.taskRunId())
                .query(String.class)
                .optional()
                .flatMap(id ->
                        jdbc.sql(
                                        """
                                        SELECT eval_run_id FROM venfit.eval_run
                                        WHERE tenant_id = ? AND eval_run_id::text = ? AND purchase_request_line_id = ?
                                          AND status NOT IN ('DONE', 'FAILED', 'STOPPED')
                                        FOR SHARE
                                        """)
                                .params(access.tenantId(), id, lineId)
                                .query(UUID.class)
                                .optional())
                .orElseThrow(
                        () -> new ApiException(ErrorCode.ACTION_NOT_ALLOWED, "진행 중인 업체 평가가 없습니다."));
    }

    private static void requireRefs(List<Target> targets) {
        for (Target t : targets) {
            if (t.productModelRef() != null
                    && !VendorFacts.validRef(t.productModelRef(), VendorFacts.MODEL_REF)) {
                throw invalid("productModelRef");
            }
            if (t.siteRef() != null && !VendorFacts.validRef(t.siteRef(), VendorFacts.SITE_REF)) {
                throw invalid("siteRef");
            }
        }
    }

    private static Set<Long> vendorIds(List<Target> targets) {
        return targets.stream().map(Target::vendorId).collect(Collectors.toSet());
    }

    private void requireVendors(List<Target> targets) {
        var ids = vendorIds(targets);
        int found =
                jdbc.sql("SELECT count(*) FROM common_mirror.vendor WHERE vendor_id IN (:ids)")
                        .param("ids", ids)
                        .query(Integer.class)
                        .single();
        if (found != ids.size()) {
            throw invalid("targets");
        }
    }

    private static ApiException invalid(String field) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, "입력값을 확인해 주세요.", List.of(field));
    }
}
