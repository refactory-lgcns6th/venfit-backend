package com.venfit.backend.handoff;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.erpclient.ErpClient;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** ERP 전송·선정 모듈 공통 인증, 정규화 SHA-256 해시, JSON·업무기록 도우미. */
@Component
class HandoffSupport {

    static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final Access access;
    private final JdbcClient jdbc;
    private final JsonMapper json;

    HandoffSupport(Access access, JdbcClient jdbc, JsonMapper json) {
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

    CurrentUser requireAnyRole(CurrentUser.Role... allowed) {
        CurrentUser user = access.currentUser();
        for (CurrentUser.Role role : allowed) {
            if (user.roles().contains(role)) {
                return user;
            }
        }
        throw new ApiException(ErrorCode.FORBIDDEN, "접근 권한이 없습니다.");
    }

    static boolean isOperatorOrAdmin(CurrentUser user) {
        return user.roles().contains(CurrentUser.Role.ADMIN)
                || user.roles().contains(CurrentUser.Role.OPERATOR);
    }

    UUID tenantId() {
        return access.tenantId();
    }

    LineInfo findLine(UUID lineId, String buyerEmpNo) {
        return line(lineId, buyerEmpNo, "");
    }

    LineInfo lockLine(UUID lineId, String buyerEmpNo) {
        line(lineId, buyerEmpNo, " FOR UPDATE OF l");
        // 잠근 뒤에 다시 읽어야 기다리는 동안 생긴 보류가 보인다.
        return line(lineId, buyerEmpNo, "");
    }

    /** 전송 묶음보다 품목행을 먼저 잠근다. 묶음을 먼저 잠그면 업무 기록을 남길 때 U-129와 서로를 기다린다. */
    void lockLineOf(UUID draftId, String buyerEmpNo) {
        jdbc.sql(
                        "SELECT purchase_request_line_id FROM venfit.draft WHERE draft_id = ? AND tenant_id = ? AND kind = 'ERP_TRANSFER'")
                .params(draftId, tenantId())
                .query(UUID.class)
                .optional()
                .ifPresent(lineId -> lockLine(lineId, buyerEmpNo));
    }

    /** 보류는 같은 범위(품목행 또는 구매요청 전체)의 HOLD 뒤에 RESUME이 없는 것이다. wait_kind는 공통 대기라 보류가 아니다. */
    private LineInfo line(UUID lineId, String buyerEmpNo, String lock) {
        return jdbc.sql(
                        """
                        SELECT l.purchase_request_line_id, l.purchase_request_id, pr.buyer_emp_no,
                               pr.erp_pr_no, pr.status AS pr_status, pr.deleted_at AS pr_deleted_at,
                               l.erp_line_ref, COALESCE(l.erp_qty, l.requested_qty) AS basis_qty,
                               COALESCE(l.erp_uom, l.requested_uom) AS basis_uom,
                               l.closed_at AS line_closed_at,
                               EXISTS (SELECT 1 FROM venfit.work_record w
                                       WHERE w.kind = 'HOLD' AND w.purchase_request_id = l.purchase_request_id
                                         AND (w.purchase_request_line_id = l.purchase_request_line_id OR w.purchase_request_line_id IS NULL)
                                         AND NOT EXISTS (SELECT 1 FROM venfit.work_record r
                                                         WHERE r.kind = 'RESUME' AND r.purchase_request_id = w.purchase_request_id
                                                           AND r.purchase_request_line_id IS NOT DISTINCT FROM w.purchase_request_line_id
                                                           AND r.work_record_id > w.work_record_id)) AS held
                        FROM venfit.purchase_request_line l
                        JOIN venfit.purchase_request pr ON pr.purchase_request_id = l.purchase_request_id
                        WHERE l.purchase_request_line_id = ? AND l.tenant_id = ? AND pr.buyer_emp_no IS NOT DISTINCT FROM COALESCE(?, pr.buyer_emp_no)\
                        """
                                + lock)
                .params(lineId, tenantId(), buyerEmpNo)
                .query(this::mapLine)
                .optional()
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "품목행을 찾을 수 없습니다."));
    }

    /** 같은 이름의 트랜잭션을 한 줄로 세운다. 품목행보다 먼저 잡는다. */
    void serialize(String name) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")
                .param(tenantId() + "/" + name)
                .query((rs, i) -> 1)
                .single();
    }

    private LineInfo mapLine(ResultSet rs, int rowNum) throws SQLException {
        return new LineInfo(
                rs.getObject("purchase_request_line_id", UUID.class),
                rs.getObject("purchase_request_id", UUID.class),
                rs.getString("buyer_emp_no"),
                rs.getString("erp_pr_no"),
                rs.getString("pr_status"),
                rs.getBoolean("held"),
                rs.getObject("pr_deleted_at") != null,
                rs.getString("erp_line_ref"),
                rs.getBigDecimal("basis_qty"),
                rs.getString("basis_uom"),
                rs.getObject("line_closed_at") != null);
    }

    /** 키 순서를 재귀적으로 고정한 JSON의 SHA-256 해시(소문자 64자). */
    String canonicalHash(Object value) {
        Object canonical = canonicalize(value);
        String serialized = json.writeValueAsString(canonical);
        try {
            byte[] digest =
                    MessageDigest.getInstance("SHA-256")
                            .digest(serialized.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    String canonicalHashFromJson(String jsonText) {
        Object parsed = json.readValue(jsonText, Object.class);
        return canonicalHash(parsed);
    }

    private static Object canonicalize(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new TreeMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    sorted.put(e.getKey().toString(), canonicalize(e.getValue()));
                }
            }
            return sorted;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(canonicalize(item));
            }
            return out;
        }
        return value;
    }

    String toJson(Object value) {
        return value == null ? null : json.writeValueAsString(value);
    }

    Map<String, Object> parseMap(String raw) {
        if (raw == null || raw.isBlank()) {
            return new LinkedHashMap<>();
        }
        return json.readValue(raw, MAP_TYPE);
    }

    /** 업무 기록 추가(append-only, 같은 kind·target이면 한 번만 기록). 금액·본문·주소·선정 사유는 detail에 넣지 않는다. */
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

    /** 같은 대상에 여러 번 남길 수 있는 업무 기록. */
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

    /** 담당자 토큰으로 ERP를 조회하다 로그인이 끝났거나 ERP 권한이 없어 막혔는지. 일반 조회 장애와 달리 다시 시도해도 풀리지 않는다. */
    static boolean refused(RuntimeException e) {
        return e instanceof ApiException a
                && (a.code() == ErrorCode.AUTH_REQUIRED || a.code() == ErrorCode.ERP_FORBIDDEN);
    }

    static String money(BigDecimal value) {
        return value == null ? null : value.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    static String qty(BigDecimal value) {
        return value == null ? null : value.setScale(3, RoundingMode.HALF_UP).toPlainString();
    }

    static boolean hasSubWonFraction(BigDecimal value) {
        return value != null && value.remainder(BigDecimal.ONE).compareTo(BigDecimal.ZERO) != 0;
    }

    /** A-03 응답에서 이 품목행을 찾는다. 없으면 ERP 상태를 확인하지 못한 것이다. */
    static ErpClient.PrDetailLine erpLine(ErpClient.PrDetail pr, LineInfo line) {
        return (pr.lines() == null ? List.<ErpClient.PrDetailLine>of() : pr.lines())
                .stream()
                        .filter(l -> Objects.equals(l.lineNo(), line.erpLineRef()))
                        .findFirst()
                        .orElseThrow(() ->
                                new ApiException(
                                        ErrorCode.ERP_UNAVAILABLE, "ERP 구매요청에서 품목행을 확인할 수 없습니다."));
    }

    static String normalizeKey(String key) {
        return key == null ? "" : key.trim().replace("-", "").toLowerCase();
    }

    static String str(Object o) {
        return o == null ? null : o.toString();
    }

    static LocalDate parseDate(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof LocalDate d) {
            return d;
        }
        String s = o.toString().trim();
        return s.isEmpty() ? null : LocalDate.parse(s);
    }

    static Integer parseInt(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof Number n) {
            return n.intValue();
        }
        String s = o.toString().trim();
        return s.isEmpty() ? null : Integer.valueOf(s);
    }

    static BigDecimal parseDecimal(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof BigDecimal b) {
            return b;
        }
        String s = o.toString().trim();
        return s.isEmpty() ? null : new BigDecimal(s);
    }

    record LineInfo(
            UUID lineId,
            UUID purchaseRequestId,
            String buyerEmpNo,
            String erpPrNo,
            String prStatus,
            boolean held,
            boolean prDeleted,
            String erpLineRef,
            BigDecimal basisQty,
            String basisUom,
            boolean lineClosed) {}
}
