package com.venfit.backend.rfq;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 견적요청 대상 업체의 선택과 해제(SUP-04). U-046이 권한과 추천 결과를 확인한 뒤 부른다. U-050을 누르면 선택이 끝난 것이다. */
@Service
public class RfqTargets {

    /** U-050에서 확정했거나 이미 보낸 업체인지. rfq r, rfq_vendor v와 함께 쓴다. 끝난 견적요청의 기록과 다시 고르기 전의 확정은 보지 않는다. */
    public static final String CONFIRMED =
            """
            (v.sent_at IS NOT NULL OR EXISTS (SELECT 1 FROM venfit.work_record c WHERE c.tenant_id = r.tenant_id
                 AND c.purchase_request_line_id = r.purchase_request_line_id AND c.kind = 'RFQ_TARGET_CONFIRMED' AND c.created_at >= GREATEST(r.created_at, v.selected_at)
                 AND c.detail -> 'vendor_ids' @> to_jsonb(v.vendor_id)))\
            """;

    /** 평가 실행 r의 순위에 대체 모델의 결과가 들어 있는지. 근거 보강은 이전 실행의 순위를 복사해 시작하므로 이전 실행까지 본다. */
    public static final String FALLBACK_RANKED =
            """
            EXISTS (
                WITH RECURSIVE ranked AS (
                    SELECT r.eval_run_id, r.trigger, r.parent_run_id
                    UNION ALL
                    SELECT p.eval_run_id, p.trigger, p.parent_run_id
                    FROM ranked c JOIN venfit.eval_run p ON p.eval_run_id = c.parent_run_id AND p.tenant_id = r.tenant_id
                    WHERE c.trigger = 'EVIDENCE_REQUEST'
                )
                SELECT 1 FROM ranked k JOIN venfit.task_run t ON t.payload ->> 'evalRunId' = k.eval_run_id::text
                JOIN venfit.llm_usage u ON u.task_run_id = t.task_run_id AND u.tenant_id = t.tenant_id
                WHERE t.tenant_id = r.tenant_id AND t.purchase_request_line_id = r.purchase_request_line_id
                  AND t.task IN ('VENDOR_RECOMMEND', 'RECOMMEND_MORE', 'RECOMMEND_RERUN', 'EVIDENCE_COLLECT')
                  AND u.judgment_name = 'vendor_rank' AND u.status = 'PASS' AND u.is_fallback_model
            )\
            """;

    private final RfqRepository rfqs;
    private final RfqVendorRepository vendors;
    private final JdbcClient jdbc;
    private final Access access;
    private final RfqLines lines;
    private final int defaultReplyDays;

    RfqTargets(
            RfqRepository rfqs,
            RfqVendorRepository vendors,
            JdbcClient jdbc,
            Access access,
            RfqLines lines,
            @Value("${venfit.rfq.default-reply-days:7}") int defaultReplyDays) {
        this.rfqs = rfqs;
        this.vendors = vendors;
        this.jdbc = jdbc;
        this.access = access;
        this.lines = lines;
        this.defaultReplyDays = defaultReplyDays;
    }

    public record RfqTarget(UUID rfqId, UUID rfqVendorId, long vendorId) {}

    record Choice(
            @NotNull @Positive Long vendorId,
            @NotNull @Pattern(regexp = "SELECTED|REMOVED") String action,
            UUID evalCandidateId) {}

    record ChoiceResult(UUID rfqVendorId, List<Long> selectedVendorIds) {}

    @Transactional
    ChoiceResult choose(UUID lineId, Choice choice) {
        boolean selecting = "SELECTED".equals(choice.action());
        if (selecting && choice.evalCandidateId() == null) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED, "선택할 추천 결과가 필요합니다.", List.of("evalCandidateId"));
        }
        String buyer = lines.buyer();
        var line = lines.lock(lineId);
        if (!buyer.equals(line.buyerEmpNo())) {
            throw RfqLines.notFound();
        }
        line.requireOpen();
        // 다시 추천한 뒤에는 고른 업체가 결과에 없을 수 있다. 해제는 추천 결과를 보지 않는다.
        if (selecting) {
            requireRecommended(lineId, choice);
        }
        RfqTarget target =
                selecting
                        ? select(lineId, choice.vendorId(), choice.evalCandidateId(), buyer)
                        : remove(lineId, choice.vendorId(), buyer);
        return new ChoiceResult(
                target == null ? null : target.rfqVendorId(),
                selected(lineId).stream().map(RfqTarget::vendorId).toList());
    }

    private void requireRecommended(UUID lineId, Choice choice) {
        boolean fallbackNeedsAck =
                jdbc.sql(
                                """
                                SELECT r.fallback_ack_at IS NULL AND %s
                                FROM venfit.eval_candidate c JOIN venfit.eval_run r
                                  ON r.eval_run_id = c.eval_run_id AND r.tenant_id = c.tenant_id
                                WHERE c.eval_candidate_id = ? AND c.vendor_id = ?
                                  AND r.tenant_id = ? AND r.purchase_request_line_id = ?
                                  AND r.status = 'DONE' AND r.result = 'RECOMMENDED'
                                  AND c.status = 'RECOMMENDABLE' AND c.shown_round IS NOT NULL\
                                """
                                        .formatted(FALLBACK_RANKED))
                        .params(
                                choice.evalCandidateId(),
                                choice.vendorId(),
                                access.tenantId(),
                                lineId)
                        .query(Boolean.class)
                        .optional()
                        .orElseThrow(() ->
                                new ApiException(
                                        ErrorCode.VENDOR_NOT_ELIGIBLE,
                                        "추천 결과에 표시된 업체만 선택할 수 있습니다."));
        if (fallbackNeedsAck) {
            throw new ApiException(ErrorCode.FALLBACK_ACK_REQUIRED, "대체 모델의 추천입니다. 먼저 재확인해 주세요.");
        }
    }

    /** 첫 업체를 고를 때 견적요청이 생긴다. 해제했던 업체를 다시 고르면 같은 행을 되돌린다. 회신 기한은 기본값으로 두고 U-050이 바꾼다. */
    @Transactional
    public RfqTarget select(
            UUID purchaseRequestLineId, long vendorId, UUID evalCandidateId, String empNo) {
        lock(purchaseRequestLineId);
        UUID tenant = access.tenantId();
        // 확정 기록과 잠금 뒤의 앞뒤를 가리므로 트랜잭션 시작 시각(now) 대신 현재 시각을 쓴다.
        OffsetDateTime now =
                jdbc.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single();
        OffsetDateTime deadline = now.plusDays(defaultReplyDays);
        Rfq rfq =
                rfqs.findByPurchaseRequestLineIdAndStatus(purchaseRequestLineId, "OPEN")
                        .orElseGet(() ->
                                rfqs.save(new Rfq(tenant, purchaseRequestLineId, empNo, deadline)));
        RfqVendor vendor =
                vendors.findByRfqIdAndVendorId(rfq.rfqId, vendorId)
                        .orElseGet(() -> new RfqVendor(tenant, rfq.rfqId, vendorId, deadline));
        if (drafted(vendor)) {
            return target(vendor);
        }
        requireChangeable(vendor);
        if (!"SELECTED".equals(vendor.status)) {
            vendor.status = "SELECTED";
            vendor.evalCandidateId = evalCandidateId;
            vendor.selectedBy = empNo;
            vendor.selectedAt = now;
            vendors.saveAndFlush(vendor);
        }
        return target(vendor);
    }

    /** 보내기 전이면 초안이 있어도 해제한다. 남은 초안은 승인하지 못하게 함께 닫는다. */
    @Transactional
    public RfqTarget remove(UUID purchaseRequestLineId, long vendorId, String empNo) {
        lock(purchaseRequestLineId);
        return rfqs.findByPurchaseRequestLineIdAndStatus(purchaseRequestLineId, "OPEN")
                .flatMap(rfq -> vendors.findByRfqIdAndVendorId(rfq.rfqId, vendorId))
                .map(vendor -> {
                    if (drafted(vendor)) {
                        jdbc.sql(
                                        "UPDATE venfit.draft SET status = 'CLOSED', updated_at = now() WHERE rfq_vendor_id = ? AND kind = 'RFQ_MAIL' AND status"
                                                + MailDrafts.LIVE)
                                .param(vendor.rfqVendorId)
                                .update();
                    } else {
                        requireChangeable(vendor);
                    }
                    if (!"REMOVED".equals(vendor.status)) {
                        vendor.status = "REMOVED";
                        vendors.saveAndFlush(vendor);
                    }
                    return target(vendor);
                })
                .orElse(null);
    }

    /** 방금 고른 업체를 바로 읽으므로 읽기 전용 트랜잭션을 쓰지 않는다. */
    @Transactional
    public List<RfqTarget> selected(UUID purchaseRequestLineId) {
        return rfqs.findByPurchaseRequestLineIdAndStatus(purchaseRequestLineId, "OPEN")
                .map(rfq ->
                        vendors
                                .findByRfqIdAndStatusOrderBySelectedAt(rfq.rfqId, "SELECTED")
                                .stream()
                                .map(RfqTargets::target)
                                .toList())
                .orElse(List.of());
    }

    /** 같은 품목행의 선택을 한 줄로 세운다. 두 요청이 동시에 첫 업체를 골라도 견적요청은 하나다. */
    private void lock(UUID purchaseRequestLineId) {
        jdbc.sql(
                        "SELECT 1 FROM venfit.purchase_request_line WHERE purchase_request_line_id = ? AND tenant_id = ? FOR UPDATE")
                .params(purchaseRequestLineId, access.tenantId())
                .query(Integer.class)
                .optional()
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "품목행을 찾을 수 없습니다."));
    }

    /** 초안만 있고 보내지 않은 업체. 보내는 중이거나 결과를 모르면 SEND_RESULT_WAIT다. */
    private static boolean drafted(RfqVendor vendor) {
        return vendor.sentAt == null && "DRAFT_APPROVAL_WAIT".equals(vendor.status);
    }

    private static void requireChangeable(RfqVendor vendor) {
        if (vendor.sentAt != null
                || (vendor.status != null
                        && !vendor.status.equals("SELECTED")
                        && !vendor.status.equals("REMOVED"))) {
            throw new ApiException(ErrorCode.RFQ_ALREADY_SENT, "이미 견적요청을 진행한 업체입니다.");
        }
    }

    private static RfqTarget target(RfqVendor vendor) {
        return new RfqTarget(vendor.rfqId, vendor.rfqVendorId, vendor.vendorId);
    }
}
