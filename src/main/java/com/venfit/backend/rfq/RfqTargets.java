package com.venfit.backend.rfq;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 견적요청 대상 업체의 선택과 해제(SUP-04). U-046이 권한과 추천 결과를 확인한 뒤 부른다. U-050을 누르면 선택이 끝난 것이다. */
@Service
public class RfqTargets {

    /** U-050에서 확정했거나 이미 보낸 업체인지. rfq r, rfq_vendor v와 함께 쓴다. 끝난 견적요청의 기록은 보지 않는다. */
    public static final String CONFIRMED =
            """
            (v.sent_at IS NOT NULL OR EXISTS (SELECT 1 FROM venfit.work_record c WHERE c.tenant_id = r.tenant_id
                 AND c.purchase_request_line_id = r.purchase_request_line_id AND c.kind = 'RFQ_TARGET_CONFIRMED' AND c.created_at >= r.created_at
                 AND c.detail -> 'vendor_ids' @> to_jsonb(v.vendor_id)))\
            """;

    private final RfqRepository rfqs;
    private final RfqVendorRepository vendors;
    private final JdbcClient jdbc;
    private final Access access;
    private final int defaultReplyDays;

    RfqTargets(
            RfqRepository rfqs,
            RfqVendorRepository vendors,
            JdbcClient jdbc,
            Access access,
            @Value("${venfit.rfq.default-reply-days:7}") int defaultReplyDays) {
        this.rfqs = rfqs;
        this.vendors = vendors;
        this.jdbc = jdbc;
        this.access = access;
        this.defaultReplyDays = defaultReplyDays;
    }

    public record RfqTarget(UUID rfqId, UUID rfqVendorId, long vendorId) {}

    /** 첫 업체를 고를 때 견적요청이 생긴다. 해제했던 업체를 다시 고르면 같은 행을 되돌린다. 회신 기한은 기본값으로 두고 U-050이 바꾼다. */
    @Transactional
    public RfqTarget select(
            UUID purchaseRequestLineId, long vendorId, UUID evalCandidateId, String empNo) {
        lock(purchaseRequestLineId);
        UUID tenant = access.tenantId();
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        OffsetDateTime deadline = now.plusDays(defaultReplyDays);
        Rfq rfq =
                rfqs.findByPurchaseRequestLineIdAndStatus(purchaseRequestLineId, "OPEN")
                        .orElseGet(() ->
                                rfqs.save(new Rfq(tenant, purchaseRequestLineId, empNo, deadline)));
        RfqVendor vendor =
                vendors.findByRfqIdAndVendorId(rfq.rfqId, vendorId)
                        .orElseGet(() -> new RfqVendor(tenant, rfq.rfqId, vendorId, deadline));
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

    @Transactional
    public void remove(UUID purchaseRequestLineId, long vendorId, String empNo) {
        lock(purchaseRequestLineId);
        rfqs.findByPurchaseRequestLineIdAndStatus(purchaseRequestLineId, "OPEN")
                .flatMap(rfq -> vendors.findByRfqIdAndVendorId(rfq.rfqId, vendorId))
                .ifPresent(vendor -> {
                    requireChangeable(vendor);
                    vendor.status = "REMOVED";
                    vendors.saveAndFlush(vendor);
                });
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

    private static void requireChangeable(RfqVendor vendor) {
        if (vendor.status != null
                && !vendor.status.equals("SELECTED")
                && !vendor.status.equals("REMOVED")) {
            throw new ApiException(ErrorCode.RFQ_ALREADY_SENT, "이미 견적요청을 진행한 업체입니다.");
        }
    }

    private static RfqTarget target(RfqVendor vendor) {
        return new RfqTarget(vendor.rfqId, vendor.rfqVendorId, vendor.vendorId);
    }
}
