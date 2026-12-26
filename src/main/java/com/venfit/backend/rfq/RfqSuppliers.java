package com.venfit.backend.rfq;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.erpclient.ErpClient;
import com.venfit.backend.erpclient.ErpClient.Contact;
import com.venfit.backend.erpclient.ErpClient.Supplier;
import com.venfit.backend.erpclient.ErpType;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;

/** 견적요청 업체의 ERP 거래처와 담당자 이메일(A-05). 트랜잭션 밖에서 부른다. */
@Component
public class RfqSuppliers {

    private final JdbcClient jdbc;
    private final ErpClient erp;
    private final ErpType erpType;

    RfqSuppliers(JdbcClient jdbc, ErpClient erp, @Value("${venfit.erp-type}") ErpType erpType) {
        this.jdbc = jdbc;
        this.erp = erp;
        this.erpType = erpType;
    }

    enum RecipientCheck {
        MATCHED,
        VENDOR_NOT_REGISTERED,
        EMAIL_NOT_MATCHED,
        NOT_APPLICABLE,
        CHECK_FAILED
    }

    /** 도담은 거래처에 이메일이 없어 담당자가 승인한 주소로 보낸다. */
    boolean dodam() {
        return erpType == ErpType.DODAM;
    }

    /** 평가한 사업자등록번호. 평가 기록이 없으면 업체의 등록번호가 하나일 때만 쓰고, 정하지 못하면 빈 글자다. */
    public String bizNo(UUID rfqVendorId) {
        return jdbc.sql(
                        """
                        SELECT COALESCE(c.business_reg_no, (SELECT min(b.registration_no) FROM common_mirror.business_registration b
                                                            WHERE b.vendor_id = v.vendor_id HAVING count(*) = 1))
                        FROM venfit.rfq_vendor v LEFT JOIN venfit.eval_candidate c ON c.eval_candidate_id = v.eval_candidate_id
                        WHERE v.rfq_vendor_id = ?\
                        """)
                .param(rfqVendorId)
                .query((rs, i) -> rs.getString(1) == null ? "" : rs.getString(1))
                .single();
    }

    Supplier find(String token, UUID rfqVendorId) {
        String bizNo = bizNo(rfqVendorId);
        if (bizNo.isEmpty()) {
            return new Supplier(null, false, false, null, List.of());
        }
        try {
            return erp.supplier(token, bizNo).data();
        } catch (RestClientException e) {
            throw new ApiException(ErrorCode.ERP_UNAVAILABLE, "ERP 거래처를 확인하지 못했습니다.");
        }
    }

    /**
     * ERP에서 확인한 거래처 코드를 대응표에 남긴다. 등록번호의 업체가 견적요청 업체이면 확정하고, 아니면 담당자가 확인할 후보로 둔다(U-132). 담당자가 정한 대응은
     * 바꾸지 않는다.
     */
    void register(UUID rfqVendorId, Supplier supplier) {
        if (!supplier.registered() || supplier.supplierCode() == null) {
            return;
        }
        jdbc.sql(
                        """
                        INSERT INTO venfit.tenant_code_map (tenant_id, map_kind, source_key, source_text, vendor_id, status, confirmed_by, confirmed_at)
                        SELECT v.tenant_id, 'ERP_VENDOR_CODE', ?, m.vendor_name, b.vendor_id, CASE WHEN b.vendor_id IS NULL THEN 'CANDIDATE' ELSE 'CONFIRMED' END,
                               CASE WHEN b.vendor_id IS NOT NULL THEN 'SYSTEM' END, CASE WHEN b.vendor_id IS NOT NULL THEN now() END
                        FROM venfit.rfq_vendor v LEFT JOIN common_mirror.vendor m ON m.vendor_id = v.vendor_id
                        LEFT JOIN common_mirror.business_registration b ON b.vendor_id = v.vendor_id AND b.registration_no = ?
                        WHERE v.rfq_vendor_id = ?
                        ON CONFLICT (tenant_id, map_kind, source_scope, source_key) DO UPDATE
                        SET vendor_id = EXCLUDED.vendor_id, status = EXCLUDED.status, confirmed_by = EXCLUDED.confirmed_by, confirmed_at = EXCLUDED.confirmed_at, updated_at = now()
                        WHERE tenant_code_map.status IN ('CANDIDATE', 'NOT_FOUND') AND tenant_code_map.deleted_at IS NULL AND EXCLUDED.status = 'CONFIRMED'\
                        """)
                .params(supplier.supplierCode(), bizNo(rfqVendorId), rfqVendorId)
                .update();
    }

    RecipientCheck check(Supplier supplier, List<String> to) {
        if (dodam()) {
            return RecipientCheck.NOT_APPLICABLE;
        }
        if (!supplier.registered()) {
            return RecipientCheck.VENDOR_NOT_REGISTERED;
        }
        return !to.isEmpty() && to.stream().allMatch(address -> contact(supplier, address) != null)
                ? RecipientCheck.MATCHED
                : RecipientCheck.EMAIL_NOT_MATCHED;
    }

    static Contact contact(Supplier supplier, String address) {
        return supplier.contacts().stream()
                .filter(c -> address.equalsIgnoreCase(c.email()))
                .findFirst()
                .orElse(null);
    }
}
