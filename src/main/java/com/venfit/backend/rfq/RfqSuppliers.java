package com.venfit.backend.rfq;


import java.util.List;
import java.util.UUID;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.erpclient.ErpClient;
import com.venfit.backend.erpclient.ErpClient.Contact;
import com.venfit.backend.erpclient.ErpClient.Supplier;
import com.venfit.backend.erpclient.ErpType;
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
		MATCHED, VENDOR_NOT_REGISTERED, EMAIL_NOT_MATCHED, NOT_APPLICABLE, CHECK_FAILED
	}

	/** 도담은 거래처에 이메일이 없어 담당자가 승인한 주소로 보낸다. */
	boolean dodam() {
		return erpType == ErpType.DODAM;
	}

	/** 평가한 사업자등록번호. 평가 기록이 없으면 업체의 등록번호가 하나일 때만 쓰고, 정하지 못하면 빈 글자다. */
	public String bizNo(UUID rfqVendorId) {
		return jdbc.sql("""
				SELECT COALESCE(c.business_reg_no, (SELECT min(b.registration_no) FROM common_mirror.business_registration b
				                                    WHERE b.vendor_id = v.vendor_id HAVING count(*) = 1))
				FROM venfit.rfq_vendor v LEFT JOIN venfit.eval_candidate c ON c.eval_candidate_id = v.eval_candidate_id
				WHERE v.rfq_vendor_id = ?""")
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
		}
		catch (RestClientException e) {
			throw new ApiException(ErrorCode.ERP_UNAVAILABLE, "ERP 거래처를 확인하지 못했습니다.");
		}
	}

	RecipientCheck check(Supplier supplier, List<String> to) {
		if (dodam()) {
			return RecipientCheck.NOT_APPLICABLE;
		}
		if (!supplier.registered()) {
			return RecipientCheck.VENDOR_NOT_REGISTERED;
		}
		return !to.isEmpty() && to.stream().allMatch(address -> contact(supplier, address) != null) ? RecipientCheck.MATCHED
				: RecipientCheck.EMAIL_NOT_MATCHED;
	}

	static Contact contact(Supplier supplier, String address) {
		return supplier.contacts().stream().filter(c -> address.equalsIgnoreCase(c.email())).findFirst().orElse(null);
	}

}
