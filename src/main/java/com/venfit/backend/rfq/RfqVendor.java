package com.venfit.backend.rfq;


import java.time.OffsetDateTime;
import java.util.UUID;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(schema = "venfit", name = "rfq_vendor")
class RfqVendor {

	@Id
	@GeneratedValue
	UUID rfqVendorId;
	UUID tenantId;
	UUID rfqId;
	long vendorId;
	UUID evalCandidateId;
	String selectedBy;
	OffsetDateTime selectedAt;
	String recipient;
	String status;
	OffsetDateTime replyDeadline;
	OffsetDateTime sentAt;
	String erpRfqNo;

	protected RfqVendor() {
	}

	RfqVendor(UUID tenantId, UUID rfqId, long vendorId) {
		this.tenantId = tenantId;
		this.rfqId = rfqId;
		this.vendorId = vendorId;
	}

}
