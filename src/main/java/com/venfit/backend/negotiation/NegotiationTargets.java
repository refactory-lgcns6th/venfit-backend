package com.venfit.backend.negotiation;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.Tasks;
import com.venfit.backend.common.Tasks.TaskCommand;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.negotiation.NegotiationSupport.Vendor;
import com.venfit.backend.negotiation.TargetRanges.Basis;
import com.venfit.backend.quote.QuoteComparisons;
import com.venfit.backend.rfq.Hashes;
import com.venfit.backend.rfq.MailDrafts;
import com.venfit.backend.rfq.RfqLines;
import com.venfit.backend.rfq.RfqLines.Line;
import com.venfit.backend.rfq.WorkRecords;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 협상 목표의 제안 요청(U-075), 제안(T-18), 조회(U-136, T-37), 수정(U-076), 승인(U-077). 목표는 업체마다 살아 있는 묶음 하나에 판으로
 * 쌓는다.
 */
@Service
class NegotiationTargets {

    private static final String TASK = "NEGO_TARGET";
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    /** 견적의 납기와 금액 열이 받는 가장 큰 값. */
    private static final int MAX_DAYS = 3650;

    private static final BigDecimal MAX_AMOUNT = BigDecimal.TEN.pow(16);

    private final NegotiationSupport support;
    private final TargetRanges ranges;
    private final QuoteComparisons comparisons;
    private final RfqLines lines;
    private final MailDrafts drafts;
    private final Tasks tasks;
    private final WorkRecords records;
    private final Access access;
    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final TransactionTemplate tx;

    NegotiationTargets(
            NegotiationSupport support,
            TargetRanges ranges,
            QuoteComparisons comparisons,
            RfqLines lines,
            MailDrafts drafts,
            Tasks tasks,
            WorkRecords records,
            Access access,
            JdbcClient jdbc,
            JsonMapper json,
            TransactionTemplate tx) {
        this.support = support;
        this.ranges = ranges;
        this.comparisons = comparisons;
        this.lines = lines;
        this.drafts = drafts;
        this.tasks = tasks;
        this.records = records;
        this.access = access;
        this.jdbc = jdbc;
        this.json = json;
        this.tx = tx;
    }

    record TargetsRequest(List<@NotNull UUID> rfqVendorIds, @NotNull UUID quoteComparisonId) {}

    record TaskRequested(UUID taskRunId) {}

    record Proposal(
            @NotNull UUID quoteComparisonId,
            BigDecimal targetAmount,
            LocalDate targetDeliveryDate,
            Integer targetLeadDays,
            List<@NotNull Basis> basis) {}

    /** 없는 항목은 기준 판의 값을 그대로 둔다. */
    record Edit(
            @NotNull UUID baseDraftVersionId,
            BigDecimal targetAmount,
            LocalDate targetDeliveryDate,
            Integer targetLeadDays,
            @Pattern(regexp = "[^\\x00]*") String note) {}

    record Saved(UUID draftVersionId, int versionNo) {}

    record Approved(
            UUID draftVersionId, UUID approvalId, String decision, OffsetDateTime decidedAt) {}

    @JsonPropertyOrder({"targetAmount", "targetDeliveryDate", "targetLeadDays"})
    record Values(String targetAmount, LocalDate targetDeliveryDate, Integer targetLeadDays) {}

    @JsonPropertyOrder({"targetAmount", "targetDeliveryDate", "targetLeadDays", "editedBy"})
    record Edited(
            String targetAmount,
            LocalDate targetDeliveryDate,
            Integer targetLeadDays,
            String editedBy) {}

    /** draft_version.content. 키 순서를 고정해 저장 뒤에 다시 계산해도 해시가 같다. */
    @JsonPropertyOrder({
        "targetAmount",
        "targetDeliveryDate",
        "targetLeadDays",
        "proposed",
        "edited",
        "basis",
        "note"
    })
    record Content(
            String targetAmount,
            LocalDate targetDeliveryDate,
            Integer targetLeadDays,
            Values proposed,
            Edited edited,
            List<Basis> basis,
            String note) {

        List<String> missing() {
            var missing = new ArrayList<String>();
            if (targetAmount == null) {
                missing.add("targetAmount");
            }
            if (targetDeliveryDate == null && targetLeadDays == null) {
                missing.addAll(List.of("targetDeliveryDate", "targetLeadDays"));
            }
            return missing;
        }
    }

    record VersionView(
            UUID draftId,
            UUID draftVersionId,
            int versionNo,
            String payloadHash,
            boolean isFallbackModel,
            OffsetDateTime fallbackAckAt,
            String status,
            String targetAmount,
            LocalDate targetDeliveryDate,
            Integer targetLeadDays,
            Values proposed,
            Edited edited,
            List<Basis> basis,
            List<String> missingInputs,
            String approvedBy,
            OffsetDateTime approvedAt) {}

    record TargetsView(UUID rfqVendorId, String vendorName, List<VersionView> versions) {}

    /** 목표 한 판과 그 묶음의 지금 상태. */
    record Target(
            UUID draftId,
            UUID draftVersionId,
            int versionNo,
            int currentVersionNo,
            String payloadHash,
            String content,
            String status,
            UUID rfqVendorId,
            UUID llmUsageId,
            boolean isFallbackModel,
            OffsetDateTime fallbackAckAt) {

        boolean latest() {
            return versionNo == currentVersionNo
                    && !List.of("CLOSED", "SUPERSEDED").contains(status);
        }
    }

    /** U-075. 고른 업체의 협상을 시작하고, 에이전트가 제안하지 못해도 담당자가 입력할 수 있게 빈 판을 만들어 둔다. */
    @Transactional
    TaskRequested request(UUID lineId, String key, TargetsRequest request) {
        String buyer = lines.buyer();
        lines.owned(lineId);
        if (request.rfqVendorIds() == null || request.rfqVendorIds().isEmpty()) {
            throw new ApiException(ErrorCode.NO_TARGET_SELECTED, "협상할 업체를 선택해 주세요.");
        }
        List<UUID> ids = request.rfqVendorIds().stream().distinct().sorted().toList();
        Map<String, Object> payload =
                Map.of("rfqVendorIds", ids, "quoteComparisonId", request.quoteComparisonId());
        lines.serialize(TASK + "/" + key);
        Line line = lines.lock(lineId);
        var before = support.before(key, TASK, lineId, payload);
        if (before.isPresent()) {
            return new TaskRequested(before.get().taskRunId());
        }
        List<Vendor> vendors = ids.stream().map(support::vendor).toList();
        if (vendors.stream().anyMatch(v -> !lineId.equals(v.purchaseRequestLineId()))) {
            throw RfqLines.notFound();
        }
        for (Vendor vendor : vendors) {
            lines.requireMailable(line, "NEGOTIATION_MAIL", vendor.rfqVendorId());
            if (List.of("REMOVED", "ENDED").contains(vendor.status())) {
                throw new ApiException(ErrorCode.VENDOR_NOT_ELIGIBLE, "견적요청 대상이 아닌 업체가 있습니다.");
            }
            if (support.validQuote(vendor.rfqVendorId()).isEmpty()) {
                throw new ApiException(ErrorCode.NO_VALID_QUOTE, "최신 유효 견적이 없는 업체가 있습니다.");
            }
        }
        comparisons.requireLatest(lineId, request.quoteComparisonId());
        vendors.forEach(v -> start(v, lineId, buyer, request.quoteComparisonId()));
        // 협상 전에 만든 검토판은 옛 것이다. 협상을 끝낸 뒤 같은 비교표로도 새 검토판을 만들게 한다.
        jdbc.sql(
                        """
                        UPDATE venfit.quote_comparison SET status = 'SUPERSEDED', updated_at = clock_timestamp()
                        WHERE purchase_request_line_id = ? AND kind = 'FINAL_REVIEW' AND status = 'READY'\
                        """)
                .param(lineId)
                .update();
        return new TaskRequested(
                tasks.enqueue(new TaskCommand("USER_ACTION", key, TASK, lineId, buyer, payload)));
    }

    private void start(Vendor vendor, UUID lineId, String buyer, UUID quoteComparisonId) {
        UUID vendorId = vendor.rfqVendorId();
        if (vendor.negotiating()) {
            return;
        }
        jdbc.sql(
                        "UPDATE venfit.rfq_vendor SET status = 'NEGOTIATING', nego_closed_at = NULL, nego_closed_by = NULL, updated_at = now() WHERE rfq_vendor_id = ?")
                .param(vendorId)
                .update();
        records.vendorStatus(
                "USER",
                buyer,
                lineId,
                vendorId,
                vendor.status(),
                "NEGOTIATING",
                Map.of("quote_comparison_id", quoteComparisonId));
        // 앞 협상에서 승인한 목표로 새 협상의 메일을 만들지 않는다.
        UUID previous =
                jdbc.sql(
                                """
                                UPDATE venfit.draft SET status = 'SUPERSEDED', updated_at = now() WHERE rfq_vendor_id = ? AND kind = 'NEGO_TARGET' AND status = 'DONE' RETURNING draft_id\
                                """)
                        .param(vendorId)
                        .query(UUID.class)
                        .optional()
                        .orElse(null);
        if (previous != null) {
            voidApprovals(previous);
        }
        UUID draftId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.draft (tenant_id, kind, rfq_vendor_id, status, current_version_no, quote_comparison_id, supersedes_draft_id)
                                VALUES (?, 'NEGO_TARGET', ?, 'CONDITION_WAIT', 0, ?, ?) RETURNING draft_id\
                                """)
                        .params(
                                Arrays.asList(
                                        access.tenantId(), vendorId, quoteComparisonId, previous))
                        .query(UUID.class)
                        .single();
        addVersion(
                draftId,
                vendorId,
                new Content(null, null, null, null, null, List.of(), null),
                null,
                null);
    }

    /** T-18. 금액은 서버가 계산한 범위 안에서만, 근거는 서버가 계산한 것만 받는다. */
    Saved propose(ToolRun run, UUID headerLineId, UUID rfqVendorId, Proposal request) {
        Vendor vendor = support.vendor(rfqVendorId);
        UUID lineId = vendor.purchaseRequestLineId();
        RfqLines.requireSameLine(headerLineId, lineId);
        requireValues(
                request.targetAmount(), request.targetDeliveryDate(), request.targetLeadDays());
        BigDecimal pastPrice = ranges.pastPrice(run, vendor);
        return tx.execute(status -> {
            lines.requireMailable(lines.lock(lineId), "NEGOTIATION_MAIL", rfqVendorId);
            if (!support.vendor(rfqVendorId).negotiating()) {
                throw new ApiException(ErrorCode.VENDOR_NOT_ELIGIBLE, "협상 중인 업체가 아닙니다.");
            }
            var range = ranges.range(vendor, request.quoteComparisonId(), pastPrice);
            if (request.targetAmount() != null
                    && (range.targetRange() == null
                            || !range.targetRange().contains(request.targetAmount()))) {
                throw invalid("목표 금액이 계산한 범위를 벗어났습니다.", "targetAmount");
            }
            List<Basis> basis = request.basis() == null ? List.of() : request.basis();
            if (!range.basis().containsAll(basis)) {
                throw invalid("근거가 계산한 값과 다릅니다.", "basis");
            }
            Target now = current(rfqVendorId).orElseThrow(RfqLines::notFound);
            var values =
                    new Values(
                            NegotiationSupport.won(request.targetAmount()),
                            request.targetDeliveryDate(),
                            request.targetLeadDays());
            var content =
                    new Content(
                            values.targetAmount(),
                            values.targetDeliveryDate(),
                            values.targetLeadDays(),
                            values,
                            null,
                            basis,
                            null);
            Content before = json.readValue(now.content(), Content.class);
            // 같은 제안이 다시 와도 담당자가 고치거나 승인한 판을 덮지 않는다.
            if (values.equals(before.proposed()) && basis.equals(before.basis())) {
                return new Saved(now.draftVersionId(), now.versionNo());
            }
            requireSettled(rfqVendorId);
            if (before.edited() != null || "DONE".equals(now.status())) {
                throw new ApiException(
                        ErrorCode.VERSION_MISMATCH, "담당자가 고치거나 승인한 목표가 있어 새 제안을 저장하지 않습니다.");
            }
            jdbc.sql("UPDATE venfit.draft SET quote_comparison_id = ? WHERE draft_id = ?")
                    .params(request.quoteComparisonId(), now.draftId())
                    .update();
            Saved saved = addVersion(now.draftId(), rfqVendorId, content, null, null);
            records.add(
                    "DRAFT_CREATED",
                    "AGENT",
                    "negotiation.target.propose",
                    lineId,
                    "DRAFT_VERSION",
                    saved.draftVersionId(),
                    Map.of("draft_id", now.draftId(), "version_no", saved.versionNo()));
            return saved;
        });
    }

    /** U-136 */
    @Transactional(readOnly = true)
    TargetsView view(UUID rfqVendorId) {
        lines.buyer();
        Vendor vendor = support.vendor(rfqVendorId);
        lines.owned(vendor.purchaseRequestLineId());
        return view(vendor);
    }

    /** T-37. 승인자와 수정자는 에이전트에 주지 않는다. */
    @Transactional(readOnly = true)
    JsonNode forAgent(UUID headerLineId, UUID rfqVendorId) {
        Vendor vendor = support.vendor(rfqVendorId);
        RfqLines.requireSameLine(headerLineId, vendor.purchaseRequestLineId());
        JsonNode view = json.valueToTree(view(vendor));
        for (JsonNode version : view.path("versions")) {
            ((ObjectNode) version).remove("approvedBy");
            if (version.path("edited") instanceof ObjectNode edited) {
                edited.remove("editedBy");
            }
        }
        return view;
    }

    private TargetsView view(Vendor vendor) {
        UUID rfqVendorId = vendor.rfqVendorId();
        var versions =
                jdbc.sql(
                                """
                                SELECT d.draft_id, n.draft_version_id, n.version_no, n.payload_hash, COALESCE(u.is_fallback_model, false) AS is_fallback_model, n.fallback_ack_at,
                                       CASE WHEN n.version_no = d.current_version_no THEN d.status ELSE 'SUPERSEDED' END AS status, n.content, a.approver_emp_no, a.decided_at
                                FROM venfit.draft d JOIN venfit.draft_version n ON n.draft_id = d.draft_id LEFT JOIN venfit.llm_usage u ON u.llm_usage_id = n.llm_usage_id
                                LEFT JOIN LATERAL (SELECT approver_emp_no, decided_at FROM venfit.approval WHERE draft_version_id = n.draft_version_id AND decision = 'APPROVED'
                                                   ORDER BY decided_at DESC LIMIT 1) a ON true
                                WHERE d.rfq_vendor_id = ? AND d.kind = 'NEGO_TARGET' ORDER BY d.created_at DESC, n.version_no DESC\
                                """)
                        .param(rfqVendorId)
                        .query((rs, i) -> {
                            Content c = json.readValue(rs.getString("content"), Content.class);
                            return new VersionView(
                                    rs.getObject("draft_id", UUID.class),
                                    rs.getObject("draft_version_id", UUID.class),
                                    rs.getInt("version_no"),
                                    rs.getString("payload_hash"),
                                    rs.getBoolean("is_fallback_model"),
                                    rs.getObject("fallback_ack_at", OffsetDateTime.class),
                                    rs.getString("status"),
                                    c.targetAmount(),
                                    c.targetDeliveryDate(),
                                    c.targetLeadDays(),
                                    c.proposed() == null
                                            ? new Values(null, null, null)
                                            : c.proposed(),
                                    c.edited(),
                                    c.basis(),
                                    c.missing(),
                                    rs.getString("approver_emp_no"),
                                    rs.getObject("decided_at", OffsetDateTime.class));
                        })
                        .list();
        return new TargetsView(rfqVendorId, vendor.vendorName(), versions);
    }

    /** U-076. 담당자는 계산한 범위 밖의 금액도 넣을 수 있다. */
    @Transactional
    Saved edit(UUID rfqVendorId, Edit request) {
        String buyer = lines.buyer();
        UUID lineId = support.vendor(rfqVendorId).purchaseRequestLineId();
        lines.owned(lineId);
        requireValues(
                request.targetAmount(), request.targetDeliveryDate(), request.targetLeadDays());
        if (request.targetAmount() == null
                && request.targetDeliveryDate() == null
                && request.targetLeadDays() == null
                && request.note() == null) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "바꿀 값을 입력해 주세요.");
        }
        Line line = lines.lock(lineId);
        Target base = target(request.baseDraftVersionId());
        if (!rfqVendorId.equals(base.rfqVendorId())) {
            throw RfqLines.notFound();
        }
        lines.requireMailable(line, "NEGOTIATION_MAIL", rfqVendorId);
        requireLatest(base);
        Content before = json.readValue(base.content(), Content.class);
        Edited last =
                before.edited() == null ? new Edited(null, null, null, null) : before.edited();
        String amount = NegotiationSupport.won(request.targetAmount());
        var edited =
                new Edited(
                        or(amount, last.targetAmount()),
                        or(request.targetDeliveryDate(), last.targetDeliveryDate()),
                        or(request.targetLeadDays(), last.targetLeadDays()),
                        buyer);
        var content =
                new Content(
                        or(amount, before.targetAmount()),
                        or(request.targetDeliveryDate(), before.targetDeliveryDate()),
                        or(request.targetLeadDays(), before.targetLeadDays()),
                        before.proposed(),
                        edited,
                        before.basis(),
                        or(request.note(), before.note()));
        if (content.equals(before)) {
            return new Saved(base.draftVersionId(), base.versionNo());
        }
        requireSettled(rfqVendorId);
        // 고치지 않은 값은 앞 판을 쓴 모델의 것이므로 호출 기록을 이어 둔다.
        return addVersion(base.draftId(), rfqVendorId, content, buyer, base.llmUsageId());
    }

    /** U-077 */
    @Transactional
    Approved approve(UUID draftVersionId, String key) {
        String buyer = lines.buyer();
        Target target = target(draftVersionId);
        UUID lineId = support.vendor(target.rfqVendorId()).purchaseRequestLineId();
        lines.owned(lineId);
        lines.serialize("TARGET_APPROVE/" + key);
        Line line = lines.lock(lineId);
        var before =
                jdbc.sql(
                                """
                                SELECT a.draft_version_id, a.approval_id, a.decision, a.decided_at FROM venfit.approval a
                                JOIN venfit.draft_version n ON n.draft_version_id = a.draft_version_id JOIN venfit.draft d ON d.draft_id = n.draft_id
                                WHERE a.tenant_id = ? AND d.kind = 'NEGO_TARGET' AND (a.request_key = ? OR (a.draft_version_id = ? AND a.effect_status = 'VALID'))
                                ORDER BY a.request_key = ? DESC LIMIT 1\
                                """)
                        .params(access.tenantId(), key, draftVersionId, key)
                        .query(Approved.class)
                        .optional();
        if (before.isPresent()) {
            if (!before.get().draftVersionId().equals(draftVersionId)) {
                throw new ApiException(ErrorCode.IDEMPOTENCY_CONFLICT, "같은 요청 키로 다른 목표를 승인했습니다.");
            }
            return before.get();
        }
        lines.requireMailable(line, "NEGOTIATION_MAIL", target.rfqVendorId());
        target = target(draftVersionId);
        requireLatest(target);
        List<String> missing = json.readValue(target.content(), Content.class).missing();
        if (!missing.isEmpty()) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "목표 금액과 납기를 입력해 주세요.", missing);
        }
        if (target.isFallbackModel() && target.fallbackAckAt() == null) {
            throw new ApiException(
                    ErrorCode.FALLBACK_ACK_REQUIRED, "대체 모델이 제안한 목표입니다. 먼저 재확인해 주세요.");
        }
        Approved approved =
                jdbc.sql(
                                """
                                INSERT INTO venfit.approval (tenant_id, draft_version_id, decision, effect_status, approved_payload_hash, approver_emp_no, decided_at, request_key)
                                VALUES (?, ?, 'APPROVED', 'VALID', ?, ?, now(), ?) RETURNING draft_version_id, approval_id, decision, decided_at\
                                """)
                        .params(access.tenantId(), draftVersionId, target.payloadHash(), buyer, key)
                        .query(Approved.class)
                        .single();
        jdbc.sql(
                        "UPDATE venfit.draft SET status = 'DONE', completed_at = now(), updated_at = now() WHERE draft_id = ?")
                .param(target.draftId())
                .update();
        records.add(
                "APPROVED",
                "USER",
                buyer,
                lineId,
                "APPROVAL",
                approved.approvalId(),
                Map.of("draft_version_id", draftVersionId, "approver_emp_no", buyer));
        return approved;
    }

    /** 목표가 바뀌면 결과를 모르는 협상 메일을 같은 내용으로 다시 확인할 수 없다. */
    private void requireSettled(UUID rfqVendorId) {
        if (drafts.sending(rfqVendorId, "NEGOTIATION_MAIL")) {
            throw new ApiException(ErrorCode.SEND_IN_PROGRESS, "보내는 중이거나 결과를 확인하고 있는 협상 메일이 있습니다.");
        }
    }

    /** 최신 판이고 아직 협상 중인지. */
    private void requireLatest(Target target) {
        if (!target.latest() || !support.vendor(target.rfqVendorId()).negotiating()) {
            throw new ApiException(ErrorCode.SUPERSEDED, "목표가 바뀌었거나 협상이 끝났습니다. 다시 확인해 주세요.");
        }
    }

    private static final String TARGET =
            """
            SELECT d.draft_id, n.draft_version_id, n.version_no, d.current_version_no, n.payload_hash, n.content, d.status, d.rfq_vendor_id, n.llm_usage_id,
                   COALESCE(u.is_fallback_model, false) AS is_fallback_model, n.fallback_ack_at
            FROM venfit.draft d JOIN venfit.draft_version n ON n.draft_id = d.draft_id LEFT JOIN venfit.llm_usage u ON u.llm_usage_id = n.llm_usage_id
            WHERE d.tenant_id = ? AND d.kind = 'NEGO_TARGET' AND\s\
            """;

    Target target(UUID draftVersionId) {
        return jdbc.sql(TARGET + "n.draft_version_id = ?")
                .params(access.tenantId(), draftVersionId)
                .query(Target.class)
                .optional()
                .orElseThrow(RfqLines::notFound);
    }

    /** 업체의 살아 있는 묶음의 최신 판. */
    private Optional<Target> current(UUID rfqVendorId) {
        return jdbc.sql(
                        TARGET
                                + "d.rfq_vendor_id = ? AND n.version_no = d.current_version_no AND d.status NOT IN ('CLOSED', 'SUPERSEDED')")
                .params(access.tenantId(), rfqVendorId)
                .query(Target.class)
                .optional();
    }

    /** 목표가 바뀌면 앞 승인과, 그 목표로 써서 아직 보내지 않은 협상 메일을 쓰지 않는다. */
    private Saved addVersion(
            UUID draftId, UUID rfqVendorId, Content content, String editedBy, UUID llmUsageId) {
        voidApprovals(draftId);
        jdbc.sql(
                        "UPDATE venfit.draft SET status = 'SUPERSEDED', updated_at = now() WHERE rfq_vendor_id = ? AND kind = 'NEGOTIATION_MAIL' AND status"
                                + MailDrafts.LIVE)
                .param(rfqVendorId)
                .update();
        int versionNo =
                jdbc.sql(
                                """
                                UPDATE venfit.draft SET current_version_no = current_version_no + 1, status = ?, completed_at = NULL, updated_at = now() WHERE draft_id = ?
                                RETURNING current_version_no\
                                """)
                        .params(
                                content.missing().isEmpty() ? "APPROVAL_WAIT" : "CONDITION_WAIT",
                                draftId)
                        .query(Integer.class)
                        .single();
        return jdbc.sql(
                        """
                        INSERT INTO venfit.draft_version (tenant_id, draft_id, version_no, content, payload_hash, edited_by, llm_usage_id) VALUES (?, ?, ?, ?::jsonb, ?, ?, ?)
                        RETURNING draft_version_id, version_no\
                        """)
                .params(
                        Arrays.asList(
                                access.tenantId(),
                                draftId,
                                versionNo,
                                json.writeValueAsString(content),
                                hash(content),
                                editedBy,
                                llmUsageId))
                .query(Saved.class)
                .single();
    }

    private void voidApprovals(UUID draftId) {
        jdbc.sql(
                        """
                        UPDATE venfit.approval SET effect_status = 'VOID', updated_at = now()
                        WHERE effect_status = 'VALID' AND draft_version_id IN (SELECT draft_version_id FROM venfit.draft_version WHERE draft_id = ?)\
                        """)
                .param(draftId)
                .update();
    }

    private String hash(Content content) {
        return Hashes.sha256(json.writeValueAsString(content).getBytes(StandardCharsets.UTF_8));
    }

    private static void requireValues(BigDecimal amount, LocalDate deliveryDate, Integer leadDays) {
        if (amount != null
                && (amount.signum() <= 0
                        || amount.compareTo(MAX_AMOUNT) >= 0
                        || amount.stripTrailingZeros().scale() > 0)) {
            throw invalid("목표 금액은 0보다 큰 원 단위 금액입니다.", "targetAmount");
        }
        if (deliveryDate != null
                && (!deliveryDate.isAfter(LocalDate.now(KST)) || deliveryDate.getYear() > 2100)) {
            throw invalid("목표 납품일은 오늘보다 뒤여야 합니다.", "targetDeliveryDate");
        }
        if (leadDays != null && (leadDays < 1 || leadDays > MAX_DAYS)) {
            throw invalid("목표 납기 일수를 확인해 주세요.", "targetLeadDays");
        }
    }

    private static ApiException invalid(String message, String field) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, message, List.of(field));
    }

    private static <T> T or(T value, T otherwise) {
        return value == null ? otherwise : value;
    }
}
