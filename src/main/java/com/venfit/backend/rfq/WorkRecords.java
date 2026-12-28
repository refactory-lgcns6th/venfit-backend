package com.venfit.backend.rfq;

import com.venfit.backend.common.Access;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** 업무 기록. 부른 쪽의 트랜잭션에 들어가고 추가만 한다. detail에 금액, 메일 본문, 주소를 넣지 않는다. */
@Component
public class WorkRecords {

    private final JdbcClient jdbc;
    private final Access access;
    private final JsonMapper json;

    WorkRecords(JdbcClient jdbc, Access access, JsonMapper json) {
        this.jdbc = jdbc;
        this.access = access;
        this.json = json;
    }

    public void add(
            String kind,
            String actorKind,
            String actor,
            UUID purchaseRequestLineId,
            String targetType,
            UUID targetId,
            Map<String, Object> detail) {
        add(
                kind,
                actorKind,
                actor,
                purchaseRequestLineId,
                targetType,
                targetId,
                null,
                null,
                detail);
    }

    /** 잠금 뒤에 기록한 다른 시각과 앞뒤를 비교해야 할 때 쓴다. */
    void addAtClock(
            String kind,
            String actorKind,
            String actor,
            UUID purchaseRequestLineId,
            String targetType,
            UUID targetId,
            Map<String, Object> detail) {
        add(
                kind,
                actorKind,
                actor,
                purchaseRequestLineId,
                targetType,
                targetId,
                null,
                null,
                detail,
                true);
    }

    /** 업체 상태가 바뀐 기록. */
    public void vendorStatus(
            String actorKind,
            String actor,
            UUID purchaseRequestLineId,
            UUID rfqVendorId,
            String from,
            String to,
            Map<String, Object> detail) {
        add(
                "STATUS_CHANGED",
                actorKind,
                actor,
                purchaseRequestLineId,
                "RFQ_VENDOR",
                rfqVendorId,
                from,
                to,
                detail);
    }

    public void add(
            String kind,
            String actorKind,
            String actor,
            UUID purchaseRequestLineId,
            String targetType,
            UUID targetId,
            String from,
            String to,
            Map<String, Object> detail) {
        add(
                kind,
                actorKind,
                actor,
                purchaseRequestLineId,
                targetType,
                targetId,
                from,
                to,
                detail,
                false);
    }

    private void add(
            String kind,
            String actorKind,
            String actor,
            UUID purchaseRequestLineId,
            String targetType,
            UUID targetId,
            String from,
            String to,
            Map<String, Object> detail,
            boolean atClock) {
        String createdAt = atClock ? "clock_timestamp()" : "now()";
        jdbc.sql(
                        """
                        INSERT INTO venfit.work_record (tenant_id, purchase_request_id, purchase_request_line_id, kind, actor_kind, actor, target_type, target_id, from_status,
                                                        to_status, detail, created_at)
                        SELECT tenant_id, purchase_request_id, purchase_request_line_id, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, \
                        """
                                + createdAt
                                + "\nFROM venfit.purchase_request_line WHERE purchase_request_line_id = ? AND tenant_id = ?")
                .params(
                        kind,
                        actorKind,
                        actor,
                        targetType,
                        targetId,
                        from,
                        to,
                        json.writeValueAsString(detail),
                        purchaseRequestLineId,
                        access.tenantId())
                .update();
    }
}
