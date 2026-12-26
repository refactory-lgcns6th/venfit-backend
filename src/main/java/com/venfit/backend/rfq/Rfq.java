package com.venfit.backend.rfq;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(schema = "venfit", name = "rfq")
class Rfq {

    @Id @GeneratedValue UUID rfqId;
    UUID tenantId;
    UUID purchaseRequestLineId;
    String rfqType = "STANDARD";

    /** 첫 업체를 고를 때는 비어 있고 U-050이 채운다. */
    @JdbcTypeCode(SqlTypes.JSON)
    Map<String, Object> snapshot = Map.of();

    /** U-050 전에는 기본 기한이다. */
    OffsetDateTime replyDeadline;

    String createdBy;
    String status = "OPEN";

    protected Rfq() {}

    Rfq(UUID tenantId, UUID purchaseRequestLineId, String createdBy, OffsetDateTime replyDeadline) {
        this.tenantId = tenantId;
        this.purchaseRequestLineId = purchaseRequestLineId;
        this.createdBy = createdBy;
        this.replyDeadline = replyDeadline;
    }
}
