package com.venfit.backend.handoff;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.Page;
import com.venfit.backend.negotiation.NegotiationMailChecks;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 고객사 ERP 거래처·품목 코드 대응 조회(U-132) 및 확정(U-133). */
@Service
public class CodeMappings {

    private static final Set<String> MAP_KINDS = Set.of("ERP_ITEM_CODE", "ERP_VENDOR_CODE");
    private static final Set<String> STATUSES =
            Set.of("CANDIDATE", "CONFIRMED", "NOT_FOUND", "RELEASED");

    private final JdbcClient jdbc;
    private final HandoffSupport support;
    private final TransactionTemplate tx;
    private final TransactionTemplate readTx;

    CodeMappings(JdbcClient jdbc, HandoffSupport support, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.support = support;
        this.tx = new TransactionTemplate(txManager);
        this.readTx = new TransactionTemplate(txManager);
        this.readTx.setReadOnly(true);
    }

    /** U-132: 고객사 ERP 코드 대응 목록(최신순 커서 페이징). 후보가 1건이어도 자동 확정하지 않는다. */
    public Page<CodeMappingItem> listForBuyer(
            String mapKind, String status, UUID cursor, Integer limit) {
        support.requireBuyer();
        int pageSize = Page.limit(limit);

        String resolvedKind = (mapKind == null || mapKind.isBlank()) ? null : mapKind.trim();
        if (resolvedKind != null && !MAP_KINDS.contains(resolvedKind)) {
            throw new ApiException(
                    ErrorCode.INVALID_QUERY, "지원하지 않는 mapKind입니다.", List.of("mapKind"));
        }
        String resolvedStatus = (status == null || status.isBlank()) ? "CANDIDATE" : status.trim();
        if (!STATUSES.contains(resolvedStatus)) {
            throw new ApiException(
                    ErrorCode.INVALID_QUERY, "지원하지 않는 status입니다.", List.of("status"));
        }

        UUID tenantId = support.tenantId();
        return readTx.execute(s -> {
            List<MapRow> rows =
                    jdbc.sql(
                                    """
                                    SELECT tenant_code_map_id, map_kind, source_key, source_text, status, confirmed_by, confirmed_at
                                    FROM venfit.tenant_code_map
                                    WHERE tenant_id = ? AND deleted_at IS NULL AND status = ?
                                      AND (?::text IS NULL OR map_kind = ?)
                                      AND (?::uuid IS NULL OR (created_at, tenant_code_map_id) < (
                                          SELECT created_at, tenant_code_map_id
                                          FROM venfit.tenant_code_map
                                          WHERE tenant_code_map_id = ? AND tenant_id = ? AND deleted_at IS NULL
                                      ))
                                    ORDER BY created_at DESC, tenant_code_map_id DESC
                                    LIMIT ?\
                                    """)
                            .params(
                                    tenantId,
                                    resolvedStatus,
                                    resolvedKind,
                                    resolvedKind,
                                    cursor,
                                    cursor,
                                    tenantId,
                                    pageSize + 1)
                            .query((rs, i) ->
                                    new MapRow(
                                            rs.getObject("tenant_code_map_id", UUID.class),
                                            rs.getString("map_kind"),
                                            rs.getString("source_key"),
                                            rs.getString("source_text"),
                                            rs.getString("status"),
                                            rs.getString("confirmed_by"),
                                            rs.getObject("confirmed_at", OffsetDateTime.class)))
                            .list();

            Page<MapRow> paged = Page.of(rows, pageSize, MapRow::id);
            Map<String, List<CandidateItem>> vendors =
                    paged.data().stream().anyMatch(r -> "ERP_VENDOR_CODE".equals(r.mapKind()))
                            ? vendorsByName()
                            : Map.of();
            List<CodeMappingItem> items =
                    paged.data().stream()
                            .map(r ->
                                    new CodeMappingItem(
                                            r.id(),
                                            r.mapKind(),
                                            r.sourceKey(),
                                            r.sourceText(),
                                            r.status(),
                                            findCandidates(r.mapKind(), r.sourceText(), vendors),
                                            r.confirmedBy(),
                                            r.confirmedAt()))
                            .toList();
            return new Page<>(items, paged.meta());
        });
    }

    /** U-133: ERP 거래처 코드(vendorId) 또는 품목코드(termId) 대응을 고객사 내부에만 확정한다. */
    public ConfirmResponse confirmForBuyer(UUID tenantCodeMapId, ConfirmRequest req) {
        CurrentUser buyer = support.requireBuyer();
        if (req == null || (req.vendorId() == null) == (req.termId() == null)) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED, "vendorId 또는 termId 중 하나만 지정해야 합니다.");
        }
        UUID tenantId = support.tenantId();
        return tx.execute(s -> confirmLocked(tenantCodeMapId, tenantId, buyer.empNo(), req));
    }

    private ConfirmResponse confirmLocked(
            UUID id, UUID tenantId, String empNo, ConfirmRequest req) {
        LockRow row =
                jdbc.sql(
                                """
                                SELECT tenant_code_map_id, map_kind, vendor_id, term_id, status, confirmed_by, confirmed_at
                                FROM venfit.tenant_code_map
                                WHERE tenant_code_map_id = ? AND tenant_id = ? AND deleted_at IS NULL
                                FOR UPDATE\
                                """)
                        .params(id, tenantId)
                        .query((rs, i) ->
                                new LockRow(
                                        rs.getObject("tenant_code_map_id", UUID.class),
                                        rs.getString("map_kind"),
                                        rs.getObject("vendor_id", Long.class),
                                        rs.getObject("term_id", UUID.class),
                                        rs.getString("status"),
                                        rs.getString("confirmed_by"),
                                        rs.getObject("confirmed_at", OffsetDateTime.class)))
                        .optional()
                        .orElseThrow(() ->
                                new ApiException(ErrorCode.NOT_FOUND, "코드 대응 항목을 찾을 수 없습니다."));

        boolean isVendor = "ERP_VENDOR_CODE".equals(row.mapKind());
        if (isVendor && req.vendorId() == null) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "거래처 코드 대응에는 vendorId가 필요합니다.",
                    List.of("vendorId"));
        }
        if (!isVendor && req.termId() == null) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED, "품목코드 대응에는 termId가 필요합니다.", List.of("termId"));
        }

        // 대상 업체·표현 존재 여부 확인
        if (isVendor) {
            Integer exists =
                    jdbc.sql("SELECT count(*) FROM common_mirror.vendor WHERE vendor_id = ?")
                            .param(req.vendorId())
                            .query(Integer.class)
                            .single();
            if (exists == null || exists == 0) {
                throw new ApiException(
                        ErrorCode.VALIDATION_FAILED, "존재하지 않는 업체입니다.", List.of("vendorId"));
            }
        } else {
            Integer exists =
                    jdbc.sql(
                                    "SELECT count(*) FROM common_mirror.expression WHERE term_id = ? AND expression_type = 'item'")
                            .param(req.termId())
                            .query(Integer.class)
                            .single();
            if (exists == null || exists == 0) {
                throw new ApiException(
                        ErrorCode.VALIDATION_FAILED, "존재하지 않는 품목 표현입니다.", List.of("termId"));
            }
        }

        if ("CONFIRMED".equals(row.status())) {
            boolean sameTarget =
                    isVendor
                            ? Objects.equals(row.vendorId(), req.vendorId())
                            : Objects.equals(row.termId(), req.termId());
            if (sameTarget) {
                return new ConfirmResponse(
                        row.id(), "CONFIRMED", row.confirmedBy(), row.confirmedAt());
            }
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "이미 다른 대상으로 확정된 대응은 변경할 수 없습니다.",
                    List.of(isVendor ? "vendorId" : "termId"));
        }
        if (!"CANDIDATE".equals(row.status()) && !"NOT_FOUND".equals(row.status())) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "확정할 수 없는 대응 상태입니다.");
        }

        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.sql(
                        """
                        UPDATE venfit.tenant_code_map
                        SET vendor_id = ?, term_id = ?, status = 'CONFIRMED',
                            confirmed_by = ?, confirmed_at = ?, updated_at = now()
                        WHERE tenant_code_map_id = ?\
                        """)
                .params(
                        isVendor ? req.vendorId() : null,
                        isVendor ? null : req.termId(),
                        empNo,
                        now,
                        row.id())
                .update();

        return new ConfirmResponse(row.id(), "CONFIRMED", empNo, now);
    }

    // shortcut: 업체를 모두 읽어 비교한다, 업체가 크게 늘면 정규화한 이름 열로 바꾼다
    private Map<String, List<CandidateItem>> vendorsByName() {
        return jdbc
                .sql("SELECT vendor_id, vendor_name FROM common_mirror.vendor ORDER BY vendor_id")
                .query((rs, i) ->
                        new CandidateItem(
                                rs.getLong("vendor_id"),
                                null,
                                rs.getString("vendor_name"),
                                null,
                                null))
                .list()
                .stream()
                .collect(Collectors.groupingBy(v -> NegotiationMailChecks.company(v.name())));
    }

    private List<CandidateItem> findCandidates(
            String mapKind, String sourceText, Map<String, List<CandidateItem>> vendors) {
        if (sourceText == null || sourceText.isBlank()) {
            return List.of();
        }
        if ("ERP_VENDOR_CODE".equals(mapKind)) {
            String name = NegotiationMailChecks.company(sourceText);
            return name.isEmpty()
                    ? List.of()
                    : vendors.getOrDefault(name, List.of()).stream().limit(10).toList();
        }
        return jdbc.sql(
                        """
                        SELECT term_id, raw_text, context::text AS context
                        FROM common_mirror.expression
                        WHERE expression_type = 'item' AND raw_text = ?
                        ORDER BY term_id ASC
                        LIMIT 10\
                        """)
                .param(sourceText)
                .query((rs, i) -> {
                    String raw = rs.getString("raw_text");
                    return new CandidateItem(
                            null,
                            rs.getObject("term_id", UUID.class),
                            raw,
                            raw,
                            support.parseMap(rs.getString("context")));
                })
                .list();
    }

    public record CodeMappingItem(
            UUID tenantCodeMapId,
            String mapKind,
            String sourceKey,
            String sourceText,
            String status,
            List<CandidateItem> candidates,
            String confirmedBy,
            OffsetDateTime confirmedAt) {}

    public record CandidateItem(
            Long vendorId, UUID termId, String name, String rawText, Map<String, Object> context) {}

    public record ConfirmRequest(Long vendorId, UUID termId) {}

    public record ConfirmResponse(
            UUID tenantCodeMapId, String status, String confirmedBy, OffsetDateTime confirmedAt) {}

    private record MapRow(
            UUID id,
            String mapKind,
            String sourceKey,
            String sourceText,
            String status,
            String confirmedBy,
            OffsetDateTime confirmedAt) {}

    private record LockRow(
            UUID id,
            String mapKind,
            Long vendorId,
            UUID termId,
            String status,
            String confirmedBy,
            OffsetDateTime confirmedAt) {}
}
