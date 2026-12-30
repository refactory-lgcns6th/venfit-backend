package com.venfit.backend.rfq;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.erpclient.ErpClient;
import com.venfit.backend.erpclient.ErpClient.Contact;
import com.venfit.backend.erpclient.ErpClient.Supplier;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;

/** 견적요청 업체의 ERP 거래처와 담당자 이메일(A-05). 트랜잭션 밖에서 부른다. */
@Component
public class RfqSuppliers {

    private final JdbcClient jdbc;
    private final ErpClient erp;

    RfqSuppliers(JdbcClient jdbc, ErpClient erp) {
        this.jdbc = jdbc;
        this.erp = erp;
    }

    enum RecipientCheck {
        MATCHED,
        VENDOR_NOT_REGISTERED,
        EMAIL_NOT_MATCHED,
        NOT_APPLICABLE,
        CHECK_FAILED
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

    /** 견적요청 전의 업체. 이 품목행에서 가장 최근에 평가한 번호를 먼저 쓰고, 나머지는 위와 같다. 평가한 업체는 공통 자료에서 빠졌어도 찾는다. */
    public String bizNo(UUID purchaseRequestLineId, long vendorId) {
        return jdbc.sql(
                        """
                        SELECT COALESCE((SELECT c.business_reg_no FROM venfit.eval_candidate c JOIN venfit.eval_run e ON e.eval_run_id = c.eval_run_id
                                         WHERE e.purchase_request_line_id = :line AND c.vendor_id = :vendor ORDER BY e.created_at DESC LIMIT 1),
                                        (SELECT min(b.registration_no) FROM common_mirror.business_registration b
                                         WHERE b.vendor_id = :vendor HAVING count(*) = 1),
                                        (SELECT '' FROM common_mirror.vendor v WHERE v.vendor_id = :vendor))\
                        """)
                .param("line", purchaseRequestLineId)
                .param("vendor", vendorId)
                .query(String.class)
                .optional()
                .orElseThrow(RfqLines::notFound);
    }

    Supplier find(String token, UUID rfqVendorId) {
        return find(token, bizNo(rfqVendorId));
    }

    public Supplier find(String token, String bizNo) {
        if (bizNo.isEmpty()) {
            return new Supplier(null, false, false, null, true, List.of());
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
        register(rfqVendorId, supplier.supplierCode(), bizNo(rfqVendorId));
    }

    public boolean belongsToVendor(String bizNo, long vendorId) {
        return jdbc.sql(
                        "SELECT EXISTS (SELECT 1 FROM common_mirror.business_registration WHERE registration_no = ? AND vendor_id = ?)")
                .params(bizNo, vendorId)
                .query(Boolean.class)
                .single();
    }

    /** 조회에 사용한 번호로 귀속을 다시 확인한다. 번호가 null이면 후보로만 남긴다. */
    public void register(UUID rfqVendorId, String supplierCode, String bizNo) {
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
                .params(supplierCode, bizNo, rfqVendorId)
                .update();
    }

    RecipientCheck check(Supplier supplier, List<String> to) {
        // ERP가 거래처 연락처 디렉토리를 지원하지 않으면 이메일 대조 대상이 아니다.
        if (!supplier.contactDirectorySupported()) {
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
