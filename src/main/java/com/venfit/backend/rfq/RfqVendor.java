package com.venfit.backend.rfq;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.OffsetDateTime;
import java.util.UUID;

@Entity
@Table(schema = "venfit", name = "rfq_vendor")
class RfqVendor {

    @Id @GeneratedValue UUID rfqVendorId;
    UUID tenantId;
    UUID rfqId;
    long vendorId;
    UUID evalCandidateId;
    String selectedBy;
    OffsetDateTime selectedAt;
    String recipient;
    String status;

    /** U-050 전에는 기본 기한이다. 확정했는지는 RfqTargets.CONFIRMED로 본다. */
    OffsetDateTime replyDeadline;

    OffsetDateTime sentAt;
    String erpRfqNo;

    protected RfqVendor() {}

    RfqVendor(UUID tenantId, UUID rfqId, long vendorId, OffsetDateTime replyDeadline) {
        this.tenantId = tenantId;
        this.rfqId = rfqId;
        this.vendorId = vendorId;
        this.replyDeadline = replyDeadline;
    }
}
