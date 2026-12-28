package com.venfit.backend.rfq;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.Tasks;
import com.venfit.backend.common.Tasks.TaskCommand;
import com.venfit.backend.rfq.RfqTargets.RfqTarget;
import jakarta.validation.constraints.Future;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** U-050 견적요청 생성. 고른 업체의 조건과 수신자를 채우고 초안 작성을 에이전트에 맡긴다. */
@Service
class RfqRequests {

    private final RfqLines lines;
    private final RfqTargets targets;
    private final RfqRepository rfqs;
    private final RfqVendorRepository vendors;
    private final RfqSuppliers suppliers;
    private final Tasks tasks;
    private final WorkRecords records;
    private final Access access;
    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final TransactionTemplate tx;

    RfqRequests(
            RfqLines lines,
            RfqTargets targets,
            RfqRepository rfqs,
            RfqVendorRepository vendors,
            RfqSuppliers suppliers,
            Tasks tasks,
            WorkRecords records,
            Access access,
            JdbcClient jdbc,
            JsonMapper json,
            TransactionTemplate tx) {
        this.lines = lines;
        this.targets = targets;
        this.rfqs = rfqs;
        this.vendors = vendors;
        this.suppliers = suppliers;
        this.tasks = tasks;
        this.records = records;
        this.access = access;
        this.jdbc = jdbc;
        this.json = json;
        this.tx = tx;
    }

    record RfqCreate(
            List<Long> vendorIds,
            @Pattern(regexp = "STANDARD") String rfqType,
            @NotNull @Future OffsetDateTime replyDeadline,
            Conditions conditions) {}

    record Conditions(String deliveryPlace, String paymentTerms) {}

    record RfqCreated(UUID rfqId, List<UUID> rfqVendorIds, UUID taskRunId) {}

    private record DraftTask(UUID rfqId, List<UUID> rfqVendorIds) {}

    RfqCreated create(UUID lineId, String key, RfqCreate request) {
        String buyer = lines.owned(lineId).buyerEmpNo();
        var before = existing(lineId, key, request);
        if (before.isPresent()) {
            return before.get();
        }
        lines.owned(lineId).requireOpen();
        var recipients = new HashMap<UUID, String>();
        eligible(lineId, request)
                .forEach(t -> recipients.put(t.rfqVendorId(), recipient(t.rfqVendorId())));
        return tx.execute(status -> {
            lines.serialize("RFQ_DRAFT/" + key);
            var line = lines.lock(lineId);
            return existing(lineId, key, request)
                    .orElseGet(() -> {
                        line.requireOpen();
                        return save(
                                lineId, buyer, key, request, eligible(lineId, request), recipients);
                    });
        });
    }

    private RfqCreated save(
            UUID lineId,
            String buyer,
            String key,
            RfqCreate request,
            List<RfqTarget> chosen,
            Map<UUID, String> recipients) {
        Rfq rfq = rfqs.findById(chosen.getFirst().rfqId()).orElseThrow();
        var snapshot = snapshot(lineId, request.conditions());
        if (vendors.existsByRfqIdAndSentAtIsNotNull(rfq.rfqId)) {
            // 이미 보낸 견적요청의 조건은 바꾸지 않는다. 나중에 고른 업체는 회신 기한만 따로 갖는다.
            if (request.conditions() != null
                    && !snapshot.get("conditions").equals(rfq.snapshot.get("conditions"))) {
                throw new ApiException(ErrorCode.RFQ_ALREADY_SENT, "이미 보낸 견적요청의 구매 조건은 바꿀 수 없습니다.");
            }
        } else {
            rfq.snapshot = snapshot;
            rfq.replyDeadline = request.replyDeadline();
            rfqs.saveAndFlush(rfq);
        }
        List<UUID> ids = chosen.stream().map(RfqTarget::rfqVendorId).toList();
        var rows = vendors.findAllById(ids);
        rows.forEach(vendor -> {
            vendor.replyDeadline = request.replyDeadline();
            vendor.recipient = recipients.get(vendor.rfqVendorId);
        });
        vendors.saveAllAndFlush(rows);
        UUID task =
                tasks.enqueue(
                        new TaskCommand(
                                "USER_ACTION",
                                key,
                                "RFQ_DRAFT",
                                lineId,
                                buyer,
                                Map.of("rfqId", rfq.rfqId, "rfqVendorIds", ids)));
        records.addAtClock(
                "RFQ_TARGET_CONFIRMED",
                "USER",
                buyer,
                lineId,
                "PURCHASE_REQUEST_LINE",
                lineId,
                Map.of(
                        "vendor_ids",
                        chosen.stream().map(RfqTarget::vendorId).toList(),
                        "request_key",
                        key,
                        "request_hash",
                        hash(request)));
        return new RfqCreated(rfq.rfqId, ids, task);
    }

    /** 같은 키로 이미 만든 결과. 품목행, 업체, 회신 기한, 구매 조건 중 하나라도 다르면 거절한다. */
    private Optional<RfqCreated> existing(UUID lineId, String key, RfqCreate request) {
        return jdbc.sql(
                        """
                        SELECT t.task_run_id, t.purchase_request_line_id, t.payload, w.detail ->> 'request_hash' AS request_hash
                        FROM venfit.task_run t JOIN venfit.work_record w ON w.tenant_id = t.tenant_id AND w.purchase_request_line_id = t.purchase_request_line_id
                             AND w.kind = 'RFQ_TARGET_CONFIRMED' AND w.detail ->> 'request_key' = t.event_id
                        WHERE t.tenant_id = ? AND t.event_id = ? AND t.task = 'RFQ_DRAFT'\
                        """)
                .params(access.tenantId(), key)
                .query((rs, i) -> {
                    DraftTask task = json.readValue(rs.getString("payload"), DraftTask.class);
                    if (!lineId.equals(rs.getObject("purchase_request_line_id", UUID.class))
                            || !hash(request).equals(rs.getString("request_hash"))) {
                        throw new ApiException(
                                ErrorCode.IDEMPOTENCY_CONFLICT, "같은 요청 키로 다른 견적요청을 만들었습니다.");
                    }
                    return new RfqCreated(
                            task.rfqId(),
                            task.rfqVendorIds(),
                            rs.getObject("task_run_id", UUID.class));
                })
                .optional();
    }

    /** 업체 순서와 시간대 표기는 달라도 같은 요청이다. */
    private String hash(RfqCreate request) {
        var ids =
                request.vendorIds() == null
                        ? List.of()
                        : request.vendorIds().stream()
                                .filter(Objects::nonNull)
                                .distinct()
                                .sorted()
                                .toList();
        var conditions =
                request.conditions() == null ? new Conditions(null, null) : request.conditions();
        var same =
                Arrays.asList(
                        ids,
                        request.replyDeadline().toInstant().toString(),
                        conditions.deliveryPlace(),
                        conditions.paymentTerms());
        return Hashes.sha256(json.writeValueAsString(same).getBytes(StandardCharsets.UTF_8));
    }

    private List<RfqTarget> eligible(UUID lineId, RfqCreate request) {
        var selected = targets.selected(lineId);
        if (selected.isEmpty() || request.vendorIds() == null || request.vendorIds().isEmpty()) {
            throw new ApiException(ErrorCode.NO_TARGET_SELECTED, "견적을 요청할 업체를 선택해 주세요.");
        }
        return request.vendorIds().stream()
                .distinct()
                .map(id ->
                        selected.stream()
                                .filter(t -> id != null && t.vendorId() == id)
                                .findFirst()
                                .orElseThrow(() ->
                                        new ApiException(
                                                ErrorCode.VENDOR_NOT_ELIGIBLE,
                                                "선택하지 않은 업체가 있습니다.")))
                .toList();
    }

    /** 주소가 없거나 조회에 실패하면 비워 둔다. 발송 전에 다시 확인하므로 초안은 만든다. */
    private String recipient(UUID rfqVendorId) {
        try {
            return suppliers.find(access.erpToken(false), rfqVendorId).contacts().stream()
                    .map(c -> c.email())
                    .filter(email -> email != null && !email.isBlank())
                    .findFirst()
                    .orElse(null);
        } catch (ApiException e) {
            return null;
        }
    }

    private Map<String, Object> snapshot(UUID lineId, Conditions conditions) {
        String line =
                jdbc.sql(
                                """
                                SELECT jsonb_build_object('itemName', item_name, 'erpItemCode', erp_item_code, 'specs', specs,
                                       'qty', CASE WHEN erp_qty IS NULL THEN requested_qty ELSE erp_qty END::text,
                                       'uom', CASE WHEN erp_qty IS NULL THEN requested_uom ELSE erp_uom END, 'requestedDeliveryDate', requested_delivery_date)
                                FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?\
                                """)
                        .param(lineId)
                        .query(String.class)
                        .single();
        Map<String, Object> snapshot = json.readValue(line, new TypeReference<>() {});
        snapshot.put(
                "conditions",
                json.convertValue(
                        conditions == null ? new Conditions(null, null) : conditions, Map.class));
        return snapshot;
    }
}
