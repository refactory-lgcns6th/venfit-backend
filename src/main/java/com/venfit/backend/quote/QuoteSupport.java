package com.venfit.backend.quote;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.ErrorCode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** 견적 모듈 공통 인증 확인, 숫자 서식, JSON 변환 도우미. */
@Component
public class QuoteSupport {

    static final ZoneId KST = ZoneId.of("Asia/Seoul");
    static final String DEFAULT_CALENDAR_KEY = "KR_DEFAULT:v1";

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final Access access;
    private final JdbcClient jdbc;
    private final JsonMapper json;

    QuoteSupport(Access access, JdbcClient jdbc, JsonMapper json) {
        this.access = access;
        this.jdbc = jdbc;
        this.json = json;
    }

    CurrentUser requireBuyer() {
        CurrentUser user = access.currentUser();
        if (!user.roles().contains(CurrentUser.Role.BUYER)) {
            throw new ApiException(ErrorCode.FORBIDDEN, "구매 담당자 권한이 필요합니다.");
        }
        return user;
    }

    UUID tenantId() {
        return access.tenantId();
    }

    LineInfo lockLine(UUID lineId, String buyerEmpNo) {
        String sql =
                buyerEmpNo == null
                        ? """
                        SELECT l.purchase_request_line_id, l.purchase_request_id, pr.buyer_emp_no,
                               l.erp_item_code, l.item_name, l.specs::text AS specs,
                               COALESCE(l.erp_qty, l.requested_qty) AS basis_qty,
                               COALESCE(l.erp_uom, l.requested_uom) AS basis_uom,
                               l.requested_delivery_date
                        FROM venfit.purchase_request_line l
                        JOIN venfit.purchase_request pr ON pr.purchase_request_id = l.purchase_request_id
                        WHERE l.purchase_request_line_id = ? AND l.tenant_id = ?
                        FOR UPDATE OF l\
                        """
                        : """
                        SELECT l.purchase_request_line_id, l.purchase_request_id, pr.buyer_emp_no,
                               l.erp_item_code, l.item_name, l.specs::text AS specs,
                               COALESCE(l.erp_qty, l.requested_qty) AS basis_qty,
                               COALESCE(l.erp_uom, l.requested_uom) AS basis_uom,
                               l.requested_delivery_date
                        FROM venfit.purchase_request_line l
                        JOIN venfit.purchase_request pr ON pr.purchase_request_id = l.purchase_request_id
                        WHERE l.purchase_request_line_id = ? AND l.tenant_id = ? AND pr.buyer_emp_no = ?
                        FOR UPDATE OF l\
                        """;
        var stmt = jdbc.sql(sql);
        stmt =
                buyerEmpNo == null
                        ? stmt.params(lineId, tenantId())
                        : stmt.params(lineId, tenantId(), buyerEmpNo);
        return stmt.query(this::mapLine)
                .optional()
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "품목행을 찾을 수 없습니다."));
    }

    LineInfo findLine(UUID lineId, String buyerEmpNo) {
        String sql =
                buyerEmpNo == null
                        ? """
                        SELECT l.purchase_request_line_id, l.purchase_request_id, pr.buyer_emp_no,
                               l.erp_item_code, l.item_name, l.specs::text AS specs,
                               COALESCE(l.erp_qty, l.requested_qty) AS basis_qty,
                               COALESCE(l.erp_uom, l.requested_uom) AS basis_uom,
                               l.requested_delivery_date
                        FROM venfit.purchase_request_line l
                        JOIN venfit.purchase_request pr ON pr.purchase_request_id = l.purchase_request_id
                        WHERE l.purchase_request_line_id = ? AND l.tenant_id = ?\
                        """
                        : """
                        SELECT l.purchase_request_line_id, l.purchase_request_id, pr.buyer_emp_no,
                               l.erp_item_code, l.item_name, l.specs::text AS specs,
                               COALESCE(l.erp_qty, l.requested_qty) AS basis_qty,
                               COALESCE(l.erp_uom, l.requested_uom) AS basis_uom,
                               l.requested_delivery_date
                        FROM venfit.purchase_request_line l
                        JOIN venfit.purchase_request pr ON pr.purchase_request_id = l.purchase_request_id
                        WHERE l.purchase_request_line_id = ? AND l.tenant_id = ? AND pr.buyer_emp_no = ?\
                        """;
        var stmt = jdbc.sql(sql);
        stmt =
                buyerEmpNo == null
                        ? stmt.params(lineId, tenantId())
                        : stmt.params(lineId, tenantId(), buyerEmpNo);
        return stmt.query(this::mapLine)
                .optional()
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "품목행을 찾을 수 없습니다."));
    }

    private LineInfo mapLine(ResultSet rs, int rowNum) throws SQLException {
        return new LineInfo(
                rs.getObject("purchase_request_line_id", UUID.class),
                rs.getObject("purchase_request_id", UUID.class),
                rs.getString("buyer_emp_no"),
                rs.getString("erp_item_code"),
                rs.getString("item_name"),
                parseAny(rs.getString("specs")),
                rs.getBigDecimal("basis_qty"),
                rs.getString("basis_uom"),
                rs.getObject("requested_delivery_date", LocalDate.class));
    }

    String toJson(Object value) {
        return value == null ? null : json.writeValueAsString(value);
    }

    /** 품목행을 먼저 잠가 선정(Handoffs)과 같은 잠금 순서를 유지하고, 닫힘·선정 완료 여부를 확인한다. */
    LineInfo lockLineForQuoteChange(UUID lineId, String buyerEmpNo) {
        return lockLineForQuoteChange(lineId, buyerEmpNo, null);
    }

    /** correctableVendorId가 ERP에 다르게 접수된 업체이면 선정한 뒤에도 연다. 정정해 보낼 견적의 빠진 값을 채워야 전송이 끝난다. */
    LineInfo lockLineForQuoteChange(UUID lineId, String buyerEmpNo, UUID correctableVendorId) {
        LineInfo line = lockLine(lineId, buyerEmpNo);
        requireUnselected(lineId, correctableVendorId);
        return line;
    }

    /** 잠근 품목행이 닫히거나 선정을 마쳤으면 새 견적 자료를 만들지 않는다. */
    void requireUnselected(UUID lineId, UUID correctableVendorId) {
        requireNotClosed(lineId);
        int confirmed =
                jdbc.sql(
                                """
                                SELECT count(*) FROM venfit.quote_comparison
                                WHERE purchase_request_line_id = ? AND tenant_id = ? AND status = 'CONFIRMED'\
                                """)
                        .params(lineId, tenantId())
                        .query(Integer.class)
                        .single();
        if (confirmed > 0 && !correcting(lineId, correctableVendorId)) {
            throw new ApiException(ErrorCode.ALREADY_SELECTED, "이미 업체 선정이 완료된 품목행입니다.");
        }
    }

    void requireNotClosed(UUID lineId) {
        boolean closed =
                jdbc.sql(
                                """
                                SELECT l.closed_at IS NOT NULL OR pr.deleted_at IS NOT NULL OR pr.status IN ('DELETED', 'CANCELLED')
                                FROM venfit.purchase_request_line l
                                JOIN venfit.purchase_request pr ON pr.purchase_request_id = l.purchase_request_id
                                WHERE l.purchase_request_line_id = ? AND l.tenant_id = ?\
                                """)
                        .params(lineId, tenantId())
                        .query(Boolean.class)
                        .single();
        if (closed) {
            throw new ApiException(ErrorCode.LINE_CLOSED, "닫히거나 삭제된 품목행입니다.");
        }
    }

    /** 아직 끝나지 않은 전송 묶음이 있고, 이 업체의 마지막 접수가 보낸 것과 다른지. 앞 묶음의 접수도 추가 묶음에서 정정한다. */
    private boolean correcting(UUID lineId, UUID rfqVendorId) {
        return rfqVendorId != null
                && jdbc.sql(
                                """
                                SELECT EXISTS (SELECT 1 FROM venfit.draft d
                                    WHERE d.purchase_request_line_id = ? AND d.tenant_id = ? AND d.kind = 'ERP_TRANSFER' AND d.status IN ('APPROVAL_WAIT', 'CORRECTION_WAIT', 'REPLY_REVIEW_WAIT')
                                      AND NOT (SELECT r.matched FROM venfit.handoff_receipt r JOIN venfit.draft_version dv ON dv.draft_version_id = r.draft_version_id
                                               JOIN venfit.draft p ON p.draft_id = dv.draft_id
                                               WHERE p.purchase_request_line_id = d.purchase_request_line_id AND p.kind = 'ERP_TRANSFER' AND r.rfq_vendor_id = ? AND r.status = 'RECEIVED'
                                               ORDER BY p.created_at DESC, dv.version_no DESC, r.created_at DESC, r.handoff_receipt_id DESC LIMIT 1))\
                                """)
                        .params(lineId, tenantId(), rfqVendorId)
                        .query(Boolean.class)
                        .single();
    }

    /** 업무 기록 추가(append-only, 같은 kind·target이면 한 번만 기록). 금액·본문·주소는 detail에 넣지 않는다. */
    void recordWork(
            UUID purchaseRequestId,
            UUID purchaseRequestLineId,
            String kind,
            String actorKind,
            String actor,
            String targetType,
            UUID targetId,
            String fromStatus,
            String toStatus,
            Map<String, Object> detail) {
        UUID tenantId = tenantId();
        jdbc.sql(
                        """
                        INSERT INTO venfit.work_record (
                            tenant_id, purchase_request_id, purchase_request_line_id,
                            kind, actor_kind, actor, target_type, target_id,
                            from_status, to_status, detail
                        )
                        SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb
                        WHERE NOT EXISTS (
                            SELECT 1 FROM venfit.work_record
                            WHERE tenant_id = ? AND kind = ? AND target_type = ? AND target_id = ?
                        )\
                        """)
                .params(
                        tenantId,
                        purchaseRequestId,
                        purchaseRequestLineId,
                        kind,
                        actorKind,
                        actor,
                        targetType,
                        targetId,
                        fromStatus,
                        toStatus,
                        toJson(detail),
                        tenantId,
                        kind,
                        targetType,
                        targetId)
                .update();
    }

    /** 업무 기록 추가(append-only, 같은 대상에 여러 번 상태 변경 기록). 금액·본문·주소·원문은 detail에 넣지 않는다. */
    void appendWork(
            UUID purchaseRequestId,
            UUID purchaseRequestLineId,
            String kind,
            String actorKind,
            String actor,
            String targetType,
            UUID targetId,
            String fromStatus,
            String toStatus,
            Map<String, Object> detail) {
        jdbc.sql(
                        """
                        INSERT INTO venfit.work_record (
                            tenant_id, purchase_request_id, purchase_request_line_id,
                            kind, actor_kind, actor, target_type, target_id,
                            from_status, to_status, detail
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)\
                        """)
                .params(
                        tenantId(),
                        purchaseRequestId,
                        purchaseRequestLineId,
                        kind,
                        actorKind,
                        actor,
                        targetType,
                        targetId,
                        fromStatus,
                        toStatus,
                        toJson(detail))
                .update();
    }

    /** 한도에 걸려 실행이 이미 끝나면 추출 작업자가 실패 처리를 할 수 없다. */
    public static void stopExtraction(JdbcClient jdbc, UUID tenantId, UUID taskRunId) {
        jdbc.sql(
                        """
                        UPDATE venfit.quote q SET status = 'EXTRACT_FAILED',
                            convert_status = CASE WHEN q.raw_doc_id IS NOT NULL AND q.md_raw_doc_id IS NULL THEN 'FAILED' ELSE q.convert_status END,
                            updated_at = clock_timestamp()
                        FROM venfit.task_run t
                        WHERE t.tenant_id = ? AND t.task_run_id = ? AND t.task = 'QUOTE_EXTRACT' AND t.status = 'STOPPED'
                          AND t.stop_reason IN ('MODEL_CALL_LIMIT', 'TOKEN_LIMIT', 'COST_LIMIT', 'PR_BUDGET', 'TIME_LIMIT')
                          AND q.tenant_id = t.tenant_id AND q.quote_id::text = t.payload ->> 'quoteId'
                          AND q.raw_doc_id::text IS NOT DISTINCT FROM t.payload ->> 'rawDocId' AND q.status = 'REVIEWING'
                          -- A → B → A로 다시 선택했으면 처음 A의 늦은 중단을 무시한다.
                          AND NOT EXISTS (
                              SELECT 1 FROM venfit.task_run newer
                              WHERE newer.tenant_id = t.tenant_id AND newer.task = 'QUOTE_EXTRACT'
                                AND newer.purchase_request_line_id = t.purchase_request_line_id
                                AND newer.payload ->> 'quoteId' = t.payload ->> 'quoteId'
                                AND newer.created_at > t.created_at)
                        RETURNING q.quote_id
                        """)
                .params(tenantId, taskRunId)
                .query(UUID.class)
                .optional()
                .ifPresent(id -> notifyValidation(jdbc, id, tenantId));
    }

    // U-127에서 새 값으로 검증할 때만 같은 상태의 알림을 다시 보낸다.
    void notifyValidation(UUID quoteId, UUID tenantId) {
        notifyValidation(jdbc, quoteId, tenantId);
    }

    private static void notifyValidation(JdbcClient jdbc, UUID quoteId, UUID tenantId) {
        jdbc.sql(
                        """
                        INSERT INTO venfit.notification (tenant_id, recipient_emp_no, kind, purchase_request_id, target_ref, message, status, event_id)
                        SELECT p.tenant_id, p.buyer_emp_no,
                               CASE WHEN q.status = 'VALID' THEN 'REPLY_STATUS' ELSE 'HUMAN_REVIEW' END,
                               p.purchase_request_id,
                               jsonb_build_object('purchaseRequestLineIds', jsonb_build_array(l.purchase_request_line_id), 'quoteId', q.quote_id),
                               CASE WHEN q.status = 'VALID' THEN '견적 검증이 완료되었습니다.' ELSE '견적을 확인해 주세요.' END,
                               'PENDING', e.event_id
                        FROM venfit.quote q
                        JOIN venfit.rfq_vendor v ON v.rfq_vendor_id = q.rfq_vendor_id
                        JOIN venfit.rfq r ON r.rfq_id = v.rfq_id
                        JOIN venfit.purchase_request_line l ON l.purchase_request_line_id = r.purchase_request_line_id
                        JOIN venfit.purchase_request p ON p.purchase_request_id = l.purchase_request_id
                        CROSS JOIN LATERAL (
                            SELECT 'E-07/' || q.quote_id || '/' || q.status || '/' || COALESCE(max(w.work_record_id), 0) AS event_id
                            FROM venfit.work_record w
                            WHERE w.tenant_id = q.tenant_id AND w.target_type = 'QUOTE' AND w.target_id = q.quote_id
                              AND w.kind = 'STATUS_CHANGED' AND w.detail ->> 'action' = 'FIELDS_UPDATED'
                        ) e
                        WHERE q.quote_id = ? AND q.tenant_id = ? AND p.tenant_id = q.tenant_id
                          AND q.status IN ('VALID', 'INCOMPLETE', 'VERSION_CONFIRM_WAIT', 'EXTRACT_FAILED')
                          AND p.buyer_emp_no IS NOT NULL AND p.deleted_at IS NULL AND p.status <> 'DELETED'
                          AND NOT EXISTS (SELECT 1 FROM venfit.notification n WHERE n.tenant_id = p.tenant_id AND n.event_id = e.event_id)
                        ON CONFLICT DO NOTHING\
                        """)
                .params(quoteId, tenantId)
                .update();
    }

    Map<String, Object> parseMap(String raw) {
        if (raw == null || raw.isBlank()) {
            return new LinkedHashMap<>();
        }
        return json.readValue(raw, MAP_TYPE);
    }

    Object parseAny(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return json.readValue(raw, Object.class);
    }

    static String money(BigDecimal value) {
        return value == null ? null : value.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    static String qty(BigDecimal value) {
        return value == null ? null : value.setScale(3, RoundingMode.HALF_UP).toPlainString();
    }

    static List<String> textArray(ResultSet rs, String column) throws SQLException {
        Array arr = rs.getArray(column);
        if (arr == null) {
            return List.of();
        }
        Object raw = arr.getArray();
        if (raw instanceof String[] strings) {
            return List.of(strings);
        }
        Object[] objs = (Object[]) raw;
        List<String> out = new ArrayList<>(objs.length);
        for (Object o : objs) {
            if (o != null) {
                out.add(o.toString());
            }
        }
        return Collections.unmodifiableList(out);
    }

    static List<Mismatch> extractMismatches(Map<String, Object> fieldStatus) {
        if (fieldStatus == null || fieldStatus.isEmpty()) {
            return List.of();
        }
        List<Mismatch> out = new ArrayList<>();
        for (Map.Entry<String, Object> e : fieldStatus.entrySet()) {
            if (e.getValue() instanceof Map<?, ?> m && "MISMATCH".equals(m.get("status"))) {
                out.add(
                        new Mismatch(
                                e.getKey(),
                                str(m.get("mailValue")),
                                str(m.get("mailLocation")),
                                str(m.get("pdfValue")),
                                str(m.get("pdfLocation"))));
            }
        }
        return out;
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }

    record LineInfo(
            UUID lineId,
            UUID purchaseRequestId,
            String buyerEmpNo,
            String erpItemCode,
            String itemName,
            Object specs,
            BigDecimal basisQty,
            String basisUom,
            LocalDate requestedDeliveryDate) {}

    public record Mismatch(
            String name,
            String mailValue,
            String mailLocation,
            String pdfValue,
            String pdfLocation) {}
}
