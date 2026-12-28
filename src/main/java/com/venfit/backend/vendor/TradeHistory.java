package com.venfit.backend.vendor;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.erpclient.ErpClient;
import com.venfit.backend.erpclient.ErpClient.Supplier;
import com.venfit.backend.erpclient.ErpClient.Transaction;
import com.venfit.backend.erpclient.ErpClient.Transactions;
import com.venfit.backend.rfq.RfqLines;
import com.venfit.backend.rfq.RfqSuppliers;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;

/** 업체의 ERP 거래 상태(A-05)와 과거 거래(A-06). 볼 때마다 조회하고 저장하지 않는다. */
@Service
class TradeHistory {

    private static final String LOOKUP_FAILED = "LOOKUP_FAILED";

    private final RfqLines lines;
    private final RfqSuppliers suppliers;
    private final ErpClient erp;
    private final Access access;

    TradeHistory(RfqLines lines, RfqSuppliers suppliers, ErpClient erp, Access access) {
        this.lines = lines;
        this.suppliers = suppliers;
        this.erp = erp;
        this.access = access;
    }

    /**
     * tradingStatus: TRADABLE | RESTRICTED | UNREGISTERED | LOOKUP_FAILED, status: FOUND | NONE |
     * RESTRICTED | LOOKUP_FAILED
     */
    record ToolHistory(String tradingStatus, String status, List<Transaction> records) {}

    /** U-042. 사업자등록번호를 정하지 못한 업체는 ERP에서 찾을 수 없어 조회 실패로 답한다. */
    Transactions forBuyer(UUID lineId, long vendorId, LocalDate from, LocalDate to) {
        lines.owned(lineId);
        requirePeriod(from, to);
        String bizNo = suppliers.bizNo(lineId, vendorId);
        if (bizNo.isEmpty()) {
            return new Transactions(LOOKUP_FAILED, List.of());
        }
        try {
            return erp.transactions(access.erpToken(false), bizNo, null, from, to).data();
        } catch (ApiException e) {
            // 어댑터의 404와 422는 조회 실패다. 우리 쪽 대상이 없거나 입력이 틀린 것이 아니다.
            throw e.code() == ErrorCode.NOT_FOUND || e.code() == ErrorCode.VALIDATION_FAILED
                    ? unavailable()
                    : e;
        } catch (RestClientException e) {
            throw unavailable();
        }
    }

    /** T-08. 에이전트가 평가를 이어 갈 수 있게 ERP 장애도 값으로 답한다. 로그인 만료와 권한 거절은 다시 불러도 풀리지 않으므로 오류로 답한다. */
    ToolHistory forAgent(
            ToolRun run, UUID lineId, String bizNo, String itemCode, LocalDate from, LocalDate to) {
        lines.get(lineId);
        requirePeriod(from, to);
        // 어댑터가 거절할 입력을 ERP 장애로 답하지 않는다.
        if (bizNo.replaceAll("[^0-9]", "").length() != 10) {
            throw new ApiException(
                    ErrorCode.INVALID_QUERY, "사업자등록번호는 숫자 10자리입니다.", List.of("businessRegNo"));
        }
        if (itemCode != null && itemCode.isBlank()) {
            throw new ApiException(ErrorCode.INVALID_QUERY, "품목 코드가 비어 있습니다.", List.of("itemCode"));
        }
        String token;
        Supplier supplier;
        try {
            token = access.erpToken(run);
            supplier = erp.supplier(token, bizNo).data();
        } catch (ApiException | RestClientException e) {
            passAuthFailure(e);
            return new ToolHistory(LOOKUP_FAILED, LOOKUP_FAILED, List.of());
        }
        if (!supplier.registered()) {
            return new ToolHistory("UNREGISTERED", "NONE", List.of());
        }
        String trading = supplier.tradable() ? "TRADABLE" : "RESTRICTED";
        try {
            var trades = erp.transactions(token, bizNo, itemCode, from, to).data();
            return new ToolHistory(trading, trades.status(), trades.records());
        } catch (ApiException | RestClientException e) {
            passAuthFailure(e);
            return new ToolHistory(trading, LOOKUP_FAILED, List.of());
        }
    }

    private static void passAuthFailure(RuntimeException e) {
        if (e instanceof ApiException refused
                && (refused.code() == ErrorCode.ERP_FORBIDDEN
                        || refused.code() == ErrorCode.AUTH_REQUIRED)) {
            throw refused;
        }
    }

    private static void requirePeriod(LocalDate from, LocalDate to) {
        if (from != null && to != null && from.isAfter(to)) {
            throw new ApiException(
                    ErrorCode.INVALID_QUERY, "시작일이 종료일보다 늦습니다.", List.of("from", "to"));
        }
    }

    private static ApiException unavailable() {
        return new ApiException(ErrorCode.ERP_UNAVAILABLE, "ERP 거래 실적을 확인하지 못했습니다.");
    }
}
