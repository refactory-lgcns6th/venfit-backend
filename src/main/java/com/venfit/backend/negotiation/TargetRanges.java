package com.venfit.backend.negotiation;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.erpclient.ErpClient;
import com.venfit.backend.negotiation.NegotiationSupport.Vendor;
import com.venfit.backend.quote.QuoteComparisons;
import com.venfit.backend.rfq.RfqLines;
import com.venfit.backend.rfq.RfqSuppliers;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;

/** 협상 목표 금액의 범위(T-29). 코드가 계산하고 저장하지 않는다. 근거에 다른 업체의 이름이나 견적번호를 넣지 않는다. */
@Component
class TargetRanges {

    private final NegotiationSupport support;
    private final QuoteComparisons comparisons;
    private final RfqSuppliers suppliers;
    private final ErpClient erp;
    private final Access access;
    private final JdbcClient jdbc;

    TargetRanges(
            NegotiationSupport support,
            QuoteComparisons comparisons,
            RfqSuppliers suppliers,
            ErpClient erp,
            Access access,
            JdbcClient jdbc) {
        this.support = support;
        this.comparisons = comparisons;
        this.suppliers = suppliers;
        this.erp = erp;
        this.access = access;
        this.jdbc = jdbc;
    }

    record RangeRequest(@NotNull UUID quoteComparisonId) {}

    /** type: MIN_QUOTE | AVG_QUOTE | PAST_PRICE | LEAD_TIME */
    record Basis(String type, String value, String source) {}

    record TargetRange(String minAmount, String maxAmount) {

        boolean contains(BigDecimal amount) {
            return amount.compareTo(new BigDecimal(minAmount)) >= 0
                    && amount.compareTo(new BigDecimal(maxAmount)) <= 0;
        }
    }

    record Range(TargetRange targetRange, List<Basis> basis) {}

    private record Line(String erpItemCode, String uom) {}

    private record Row(
            BigDecimal finalAmount,
            LocalDate expectedArrivalDate,
            BigDecimal basisQty,
            boolean mine) {}

    Range range(ToolRun run, UUID headerLineId, UUID rfqVendorId, UUID quoteComparisonId) {
        Vendor vendor = support.vendor(rfqVendorId);
        RfqLines.requireSameLine(headerLineId, vendor.purchaseRequestLineId());
        return range(vendor, quoteComparisonId, pastPrice(run, vendor));
    }

    /**
     * 그 업체와 이 품목을 가장 최근에 거래한 단가(A-06). ERP 장애로 조회하지 못하거나 단위를 확인하지 못하면 null이다. 로그인 만료와 권한 거절은 거래 이력이
     * 없는 것과 구분되게 오류로 답한다. 트랜잭션 밖에서 부른다.
     */
    BigDecimal pastPrice(ToolRun run, Vendor vendor) {
        Line line =
                jdbc.sql(
                                "SELECT erp_item_code, COALESCE(erp_uom, requested_uom) AS uom FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?")
                        .param(vendor.purchaseRequestLineId())
                        .query(Line.class)
                        .single();
        String bizNo = suppliers.bizNo(vendor.rfqVendorId());
        if (line.erpItemCode() == null || line.uom() == null || bizNo.isEmpty()) {
            return null;
        }
        try {
            String token = access.erpToken(run);
            // 거래 실적에는 단위가 없어 품목의 발주 단위로 확인한다.
            var items = erp.items(token, null, null, null, line.erpItemCode()).data().items();
            if (items == null
                    || items.stream()
                            .noneMatch(i ->
                                    line.erpItemCode().equals(i.itemCode())
                                            && line.uom().equalsIgnoreCase(i.orderUnit()))) {
                return null;
            }
            var trades = erp.transactions(token, bizNo, line.erpItemCode(), null, null).data();
            return !"FOUND".equals(trades.status())
                    ? null
                    : trades.records().stream()
                            .filter(t ->
                                    line.erpItemCode().equals(t.itemCode())
                                            && t.date() != null
                                            && t.unitPrice() != null)
                            .max(Comparator.comparing(ErpClient.Transaction::date))
                            .map(t -> new BigDecimal(t.unitPrice()))
                            .filter(p -> p.signum() > 0)
                            .orElse(null);
        } catch (ApiException e) {
            if (e.code() == ErrorCode.ERP_FORBIDDEN || e.code() == ErrorCode.AUTH_REQUIRED) {
                throw e;
            }
            return null;
        } catch (RestClientException | NumberFormatException e) {
            return null;
        }
    }

    Range range(Vendor vendor, UUID quoteComparisonId, BigDecimal pastPrice) {
        comparisons.requireLatest(vendor.purchaseRequestLineId(), quoteComparisonId);
        List<Row> rows =
                jdbc.sql(
                                """
                                SELECT r.final_amount, r.expected_arrival_date, c.basis_qty, r.rfq_vendor_id = ? AS mine
                                FROM venfit.quote_comparison_row r JOIN venfit.quote_comparison c ON c.quote_comparison_id = r.quote_comparison_id
                                WHERE r.quote_comparison_id = ? AND (r.inclusion = 'INCLUDED' OR r.rfq_vendor_id = ?)\
                                """)
                        .params(vendor.rfqVendorId(), quoteComparisonId, vendor.rfqVendorId())
                        .query(Row.class)
                        .list();
        if (rows.stream().noneMatch(Row::mine)) {
            throw new ApiException(
                    ErrorCode.REVIEW_VERSION_STALE, "비교표에 없는 업체입니다. 비교표를 다시 확인해 주세요.");
        }
        var mine = support.validQuote(vendor.rfqVendorId()).map(q -> q.finalAmount()).orElse(null);
        var amounts =
                new ArrayList<>(
                        rows.stream().filter(r -> !r.mine()).map(Row::finalAmount).toList());
        boolean alone = amounts.isEmpty();
        if (mine != null) {
            amounts.add(mine);
        }
        String source = "QUOTE_COMPARISON/" + quoteComparisonId;
        var basis = new ArrayList<Basis>();
        BigDecimal min = amounts.stream().min(BigDecimal::compareTo).orElse(null);
        BigDecimal avg = null;
        if (min != null) {
            avg =
                    amounts.stream()
                            .reduce(BigDecimal.ZERO, BigDecimal::add)
                            .divide(BigDecimal.valueOf(amounts.size()), 0, RoundingMode.DOWN);
            basis.add(new Basis("MIN_QUOTE", NegotiationSupport.won(min), source));
            basis.add(new Basis("AVG_QUOTE", NegotiationSupport.won(avg), source));
        }
        if (pastPrice != null) {
            basis.add(
                    new Basis(
                            "PAST_PRICE",
                            pastPrice.setScale(2, RoundingMode.DOWN).toPlainString(),
                            "ERP_TRANSACTION"));
        }
        rows.stream()
                .map(Row::expectedArrivalDate)
                .filter(d -> d != null)
                .min(Comparator.naturalOrder())
                .ifPresent(d -> basis.add(new Basis("LEAD_TIME", d.toString(), source)));
        if (mine == null || (alone && pastPrice == null)) {
            return new Range(null, basis);
        }
        if (pastPrice != null) {
            min = min.min(pastPrice.multiply(rows.getFirst().basisQty()));
        }
        // min에는 이 업체의 금액도 들어 있어 max를 넘지 않는다.
        return new Range(
                new TargetRange(NegotiationSupport.won(min), NegotiationSupport.won(avg.min(mine))),
                basis);
    }
}
