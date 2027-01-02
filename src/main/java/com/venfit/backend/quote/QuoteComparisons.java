package com.venfit.backend.quote;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.Page;
import com.venfit.backend.quote.QuoteSupport.LineInfo;
import com.venfit.backend.rfq.RfqLines;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 견적 비교표 생성·재계산·조회(U-072, T-17, U-082). 계산은 모두 코드로 수행한다. */
@Service
public class QuoteComparisons {

    public static final String REPLIED_WITHOUT_QUOTE = "견적 없는 회신";

    /** mail_message_link 연결이 있으면 그 연결을, 없으면 mail_message.rfq_vendor_id를 본다. */
    public static String mailLinkedTo(String mailAlias, String vendorExpr) {
        return " (EXISTS (SELECT 1 FROM venfit.mail_message_link ml WHERE ml.mail_message_id = "
                + mailAlias
                + ".mail_message_id AND ml.rfq_vendor_id = "
                + vendorExpr
                + ") OR ("
                + mailAlias
                + ".rfq_vendor_id = "
                + vendorExpr
                + " AND NOT EXISTS (SELECT 1 FROM venfit.mail_message_link ml WHERE ml.mail_message_id = "
                + mailAlias
                + ".mail_message_id))) ";
    }

    /** 담당자가 PDF를 바꿔 같은 회신의 새 견적판으로 대체한 견적. 읽은 값과 근거를 보여 주려고 남길 뿐 다시 쓰지 않는다. */
    public static String replaced(String quote) {
        return " EXISTS (SELECT 1 FROM venfit.quote rq WHERE rq.rfq_vendor_id = "
                + quote
                + ".rfq_vendor_id AND rq.mail_message_id = "
                + quote
                + ".mail_message_id AND rq.version_no > "
                + quote
                + ".version_no) ";
    }

    /**
     * 뒤에 온 회신을 아직 확정하지 못했거나 금액·납기가 빠졌으면 앞 견적으로 돌아가지 않는다. 그 업체의 비교와 ERP 반영만 보류한다(QTE-01). 견적의 별칭은
     * q다.
     */
    public static final String LATEST_SETTLED = latestSettled("false");

    /** LATEST_SETTLED와 같지만, 뒤에 온 견적(별칭 n) 중 reviewed인 것은 확인이 끝난 것으로 본다. */
    public static String latestSettled(String reviewed) {
        return " "
                + """
                NOT EXISTS (SELECT 1 FROM venfit.quote n
                              JOIN venfit.mail_message nm ON nm.mail_message_id = n.mail_message_id
                              JOIN venfit.mail_message qm ON qm.mail_message_id = q.mail_message_id
                            WHERE n.rfq_vendor_id = q.rfq_vendor_id AND n.quote_id <> q.quote_id
                              AND n.status IN ('REVIEWING', 'EXTRACT_FAILED', 'VERSION_CONFIRM_WAIT', 'INCOMPLETE')
                              AND nm.received_at >= qm.received_at
                              AND (n.late_decision IS NULL OR n.late_decision = 'ACCEPTED')
                              AND NOT\
                """
                + "("
                + reviewed
                + ")"
                + """
                )
                AND NOT EXISTS (SELECT 1 FROM venfit.mail_message nm
                                  JOIN venfit.mail_message qm ON qm.mail_message_id = q.mail_message_id
                                  JOIN venfit.rfq_vendor qrv ON qrv.rfq_vendor_id = q.rfq_vendor_id
                                WHERE\
                """
                + mailLinkedTo("nm", "q.rfq_vendor_id")
                + """
                                  AND nm.direction = 'IN' AND nm.process_status = 'LINKED'
                                  AND nm.reply_type IS NULL
                                  AND NOT COALESCE(nm.received_at > qrv.reply_deadline, false)
                                  AND nm.received_at >= qm.received_at)
                """;
    }

    private final JdbcClient jdbc;
    private final QuoteSupport support;

    QuoteComparisons(JdbcClient jdbc, QuoteSupport support) {
        this.jdbc = jdbc;
        this.support = support;
    }

    /** U-072: 사용자 API 비교표 생성·재계산. */
    @Transactional
    public ComparisonResponse compareForBuyer(UUID lineId, CompareRequest req) {
        CurrentUser buyer = support.requireBuyer();
        LineInfo line = support.lockLine(lineId, buyer.empNo());
        return compareLocked(line, req, "USER", buyer.empNo());
    }

    /** T-17 POST: 도구 API 비교표 생성·재계산. */
    @Transactional
    public ComparisonResponse compareForTool(UUID lineId, CompareRequest req, UUID headerLineId) {
        RfqLines.requireSameLine(headerLineId, lineId);
        LineInfo line = support.lockLine(lineId, null);
        return compareLocked(line, req, "TOOL", "quote.compare");
    }

    /** T-17 GET: 저장된 최신 비교표만 반환(없으면 404). */
    @Transactional(readOnly = true)
    public ComparisonResponse latestForTool(UUID lineId, UUID headerLineId) {
        RfqLines.requireSameLine(headerLineId, lineId);
        LineInfo line = support.findLine(lineId, null);
        ComparisonHeader header =
                jdbc.sql(
                                """
                                SELECT quote_comparison_id, purchase_request_line_id, version_no,
                                       basis_qty, basis_uom, assumed_order_date, calendar_key, status, created_at
                                FROM venfit.quote_comparison
                                WHERE purchase_request_line_id = ? AND tenant_id = ? AND kind = 'COMPARISON'
                                ORDER BY version_no DESC
                                LIMIT 1\
                                """)
                        .params(lineId, support.tenantId())
                        .query((rs, i) ->
                                new ComparisonHeader(
                                        rs.getObject("quote_comparison_id", UUID.class),
                                        rs.getObject("purchase_request_line_id", UUID.class),
                                        rs.getInt("version_no"),
                                        rs.getBigDecimal("basis_qty"),
                                        rs.getString("basis_uom"),
                                        rs.getObject("assumed_order_date", LocalDate.class),
                                        rs.getString("calendar_key"),
                                        rs.getString("status"),
                                        rs.getObject("created_at", OffsetDateTime.class)))
                        .optional()
                        .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "저장된 비교표가 없습니다."));
        return loadComparisonResponse(header, line);
    }

    /** U-073: 비교 회차 목록 조회(최신순). 조회는 새 판을 만들지 않는다. */
    @Transactional(readOnly = true)
    public Page<ComparisonSummary> listForBuyer(
            UUID lineId, Boolean latest, Integer cursor, Integer limit) {
        CurrentUser buyer = support.requireBuyer();
        int size = Page.limit(limit);
        support.findLine(lineId, buyer.empNo());
        UUID tenantId = support.tenantId();
        if (Boolean.TRUE.equals(latest)) {
            List<ComparisonSummary> rows =
                    jdbc.sql(
                                    """
                                    SELECT quote_comparison_id, version_no, assumed_order_date, calendar_key, created_at
                                    FROM venfit.quote_comparison
                                    WHERE purchase_request_line_id = ? AND tenant_id = ? AND kind = 'COMPARISON'
                                    ORDER BY version_no DESC
                                    LIMIT 1\
                                    """)
                            .params(lineId, tenantId)
                            .query(this::mapComparisonSummary)
                            .list();
            return new Page<>(rows, new Page.Meta(null));
        }
        List<ComparisonSummary> rows =
                cursor == null
                        ? jdbc.sql(
                                        """
                                        SELECT quote_comparison_id, version_no, assumed_order_date, calendar_key, created_at
                                        FROM venfit.quote_comparison
                                        WHERE purchase_request_line_id = ? AND tenant_id = ? AND kind = 'COMPARISON'
                                        ORDER BY version_no DESC
                                        LIMIT ?\
                                        """)
                                .params(lineId, tenantId, size + 1)
                                .query(this::mapComparisonSummary)
                                .list()
                        : jdbc.sql(
                                        """
                                        SELECT quote_comparison_id, version_no, assumed_order_date, calendar_key, created_at
                                        FROM venfit.quote_comparison
                                        WHERE purchase_request_line_id = ? AND tenant_id = ? AND kind = 'COMPARISON'
                                          AND version_no < (
                                              SELECT version_no FROM venfit.quote_comparison
                                              WHERE purchase_request_line_id = ? AND tenant_id = ? AND kind = 'COMPARISON' AND version_no = ?
                                          )
                                        ORDER BY version_no DESC
                                        LIMIT ?\
                                        """)
                                .params(lineId, tenantId, lineId, tenantId, cursor, size + 1)
                                .query(this::mapComparisonSummary)
                                .list();
        return Page.of(rows, size, ComparisonSummary::versionNo);
    }

    private ComparisonSummary mapComparisonSummary(ResultSet rs, int rowNum) throws SQLException {
        return new ComparisonSummary(
                rs.getObject("quote_comparison_id", UUID.class),
                rs.getInt("version_no"),
                rs.getObject("assumed_order_date", LocalDate.class),
                rs.getString("calendar_key"),
                rs.getObject("created_at", OffsetDateTime.class));
    }

    /** U-082: 비교 회차 상세 조회(과거 SUPERSEDED 회차 포함). */
    @Transactional(readOnly = true)
    public ComparisonResponse detailForBuyer(UUID quoteComparisonId) {
        CurrentUser buyer = support.requireBuyer();
        ComparisonHeader header =
                jdbc.sql(
                                """
                                SELECT qc.quote_comparison_id, qc.purchase_request_line_id, qc.version_no,
                                       qc.basis_qty, qc.basis_uom, qc.assumed_order_date, qc.calendar_key, qc.status, qc.created_at
                                FROM venfit.quote_comparison qc
                                JOIN venfit.purchase_request_line l ON l.purchase_request_line_id = qc.purchase_request_line_id
                                JOIN venfit.purchase_request pr ON pr.purchase_request_id = l.purchase_request_id
                                WHERE qc.quote_comparison_id = ? AND qc.tenant_id = ? AND qc.kind = 'COMPARISON' AND pr.buyer_emp_no = ?\
                                """)
                        .params(quoteComparisonId, support.tenantId(), buyer.empNo())
                        .query((rs, i) ->
                                new ComparisonHeader(
                                        rs.getObject("quote_comparison_id", UUID.class),
                                        rs.getObject("purchase_request_line_id", UUID.class),
                                        rs.getInt("version_no"),
                                        rs.getBigDecimal("basis_qty"),
                                        rs.getString("basis_uom"),
                                        rs.getObject("assumed_order_date", LocalDate.class),
                                        rs.getString("calendar_key"),
                                        rs.getString("status"),
                                        rs.getObject("created_at", OffsetDateTime.class)))
                        .optional()
                        .orElseThrow(
                                () -> new ApiException(ErrorCode.NOT_FOUND, "비교표를 찾을 수 없습니다."));
        LineInfo line = support.findLine(header.lineId(), buyer.empNo());
        return loadComparisonResponse(header, line);
    }

    /** 현재 품목행의 활성 업체별 비교 대상 견적 스냅샷(비교표·최종 검토판·ERP 전송의 최신성 검증 공통). */
    public Map<UUID, UUID> activeQuoteByVendor(UUID lineId) {
        UUID rfqId = findRfqId(lineId);
        if (rfqId == null) {
            return Map.of();
        }
        List<VendorSlot> vendors = loadActiveVendors(rfqId);
        Map<UUID, UUID> snapshot = new LinkedHashMap<>();
        for (VendorSlot v : vendors) {
            ActiveQuote q = resolveActiveQuote(v);
            snapshot.put(v.rfqVendorId(), q == null ? null : q.quoteId());
        }
        return snapshot;
    }

    /** 품목행의 최신 비교표이고, 만든 뒤에 견적판이나 대상 업체가 바뀌지 않았는지 확인한다. */
    public void requireLatest(UUID lineId, UUID quoteComparisonId) {
        record Latest(UUID quoteComparisonId, String status, OffsetDateTime createdAt) {}
        Latest latest =
                jdbc.sql(
                                """
                                SELECT quote_comparison_id, status, created_at
                                FROM venfit.quote_comparison
                                WHERE purchase_request_line_id = ? AND tenant_id = ? AND kind = 'COMPARISON'
                                ORDER BY version_no DESC
                                LIMIT 1\
                                """)
                        .params(lineId, support.tenantId())
                        .query(Latest.class)
                        .optional()
                        .orElse(null);
        if (latest == null
                || !"READY".equals(latest.status())
                || !latest.quoteComparisonId().equals(quoteComparisonId)) {
            throw new ApiException(
                    ErrorCode.REVIEW_VERSION_STALE, "최신 비교표가 아닙니다. 비교표를 다시 확인해 주세요.");
        }
        String change = quoteChangeSince(lineId, quoteComparisonId, latest.createdAt());
        if (change != null) {
            throw new ApiException(ErrorCode.REVIEW_VERSION_STALE, "비교표 생성 이후 " + change);
        }
    }

    /** 최종 검토판의 업체별 견적과 견적 내용이 생성 시점 그대로인지 조회한다. */
    public boolean areReviewQuotesFresh(UUID lineId, UUID reviewId, OffsetDateTime createdAt) {
        return quoteChangeSince(lineId, reviewId, createdAt) == null;
    }

    public void requireFreshReviewQuotes(UUID lineId, UUID reviewId, OffsetDateTime createdAt) {
        String change = quoteChangeSince(lineId, reviewId, createdAt);
        if (change != null) {
            throw new ApiException(ErrorCode.REVIEW_VERSION_STALE, "검토판 생성 이후 " + change);
        }
    }

    private String quoteChangeSince(UUID lineId, UUID comparisonId, OffsetDateTime createdAt) {
        Map<UUID, UUID> basisQuotes = new LinkedHashMap<>();
        jdbc.sql(
                        "SELECT rfq_vendor_id, quote_id FROM venfit.quote_comparison_row WHERE quote_comparison_id = ?")
                .param(comparisonId)
                .query((rs, i) -> {
                    basisQuotes.put(
                            rs.getObject("rfq_vendor_id", UUID.class),
                            rs.getObject("quote_id", UUID.class));
                    return 0;
                })
                .list();
        if (!basisQuotes.equals(activeQuoteByVendor(lineId))) {
            return "견적이 변경되었습니다.";
        }
        return hasQuoteUpdatedSince(comparisonId, createdAt) ? "견적 내용이 갱신되었습니다." : null;
    }

    private ComparisonResponse compareLocked(
            LineInfo line, CompareRequest req, String actorKind, String actor) {
        UUID tenantId = support.tenantId();
        LocalDate assumedOrderDate =
                (req != null && req.assumedOrderDate() != null)
                        ? req.assumedOrderDate()
                        : LocalDate.now(QuoteSupport.KST);
        if (req != null && req.calendarKey() != null && req.calendarKey().indexOf('\0') >= 0) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED, "허용되지 않는 문자가 포함되어 있습니다.", List.of("calendarKey"));
        }
        String requestedKey =
                (req != null && req.calendarKey() != null && !req.calendarKey().isBlank())
                        ? req.calendarKey().trim()
                        : QuoteSupport.DEFAULT_CALENDAR_KEY;
        BusinessCalendar calendar = businessCalendar();

        UUID rfqId = findRfqId(line.lineId());
        if (rfqId == null) {
            throw new ApiException(ErrorCode.NO_VALID_QUOTE, "받은 견적이 없습니다.");
        }
        List<VendorSlot> vendors = loadActiveVendors(rfqId);
        List<ComputedRow> computed = new ArrayList<>();
        boolean anyQuote = false;
        for (VendorSlot vendor : vendors) {
            ActiveQuote quote = resolveActiveQuote(vendor);
            if (quote != null && quote.quoteId() != null) {
                anyQuote = true;
            }
            computed.add(
                    computeRow(
                            vendor,
                            quote,
                            assumedOrderDate,
                            requestedKey,
                            calendar,
                            line.requestedDeliveryDate()));
        }
        if (!anyQuote) {
            throw new ApiException(ErrorCode.NO_VALID_QUOTE, "받은 견적이 없습니다.");
        }

        // 영업일 계산에 쓴 달력이 있으면 그 키와 버전을 남긴다.
        String applied =
                computed.stream()
                        .filter(r ->
                                r.expectedArrivalDate() != null
                                        && "BUSINESS_DAYS".equals(r.arrivalBasis().get("kind")))
                        .flatMap(r ->
                                Stream.of(
                                        r.arrivalBasis().get("calendarKey").toString().split(",")))
                        .filter(k -> !k.isEmpty())
                        .distinct()
                        .sorted()
                        .collect(Collectors.joining(","));
        String calendarKey = applied.isEmpty() ? requestedKey : applied;

        // 기존 최신 READY 비교표와 견적판 묶음·가정 발주일이 같으면 기존 회차를 반환한다.
        ComparisonHeader existing =
                jdbc.sql(
                                """
                                SELECT quote_comparison_id, purchase_request_line_id, version_no,
                                       basis_qty, basis_uom, assumed_order_date, calendar_key, status, created_at
                                FROM venfit.quote_comparison
                                WHERE purchase_request_line_id = ? AND tenant_id = ? AND kind = 'COMPARISON' AND status = 'READY'
                                ORDER BY version_no DESC
                                LIMIT 1\
                                """)
                        .params(line.lineId(), tenantId)
                        .query((rs, i) ->
                                new ComparisonHeader(
                                        rs.getObject("quote_comparison_id", UUID.class),
                                        rs.getObject("purchase_request_line_id", UUID.class),
                                        rs.getInt("version_no"),
                                        rs.getBigDecimal("basis_qty"),
                                        rs.getString("basis_uom"),
                                        rs.getObject("assumed_order_date", LocalDate.class),
                                        rs.getString("calendar_key"),
                                        rs.getString("status"),
                                        rs.getObject("created_at", OffsetDateTime.class)))
                        .optional()
                        .orElse(null);

        if (existing != null
                && existing.assumedOrderDate().equals(assumedOrderDate)
                && existing.calendarKey().equals(calendarKey)
                && existing.basisQty().compareTo(line.basisQty()) == 0
                && existing.basisUom().equals(line.basisUom())
                && !hasQuoteUpdatedSince(existing.quoteComparisonId(), existing.createdAt())
                && sameRows(existing.quoteComparisonId(), computed)) {
            return loadComparisonResponse(existing, line);
        }
        support.requireUnselected(line.lineId(), null);

        jdbc.sql(
                        """
                        UPDATE venfit.quote_comparison
                        SET status = 'SUPERSEDED', updated_at = clock_timestamp()
                        WHERE purchase_request_line_id = ? AND tenant_id = ? AND kind = 'COMPARISON' AND status = 'READY'\
                        """)
                .params(line.lineId(), tenantId)
                .update();

        int nextVersion =
                jdbc.sql(
                                """
                                SELECT COALESCE(MAX(version_no), 0) + 1
                                FROM venfit.quote_comparison
                                WHERE purchase_request_line_id = ?\
                                """)
                        .param(line.lineId())
                        .query(Integer.class)
                        .single();

        ComparisonHeader created =
                jdbc.sql(
                                """
                                INSERT INTO venfit.quote_comparison (
                                    tenant_id, purchase_request_line_id, version_no, kind,
                                    basis_qty, basis_uom, assumed_order_date, calendar_key, status, requested_by,
                                    created_at, updated_at
                                ) VALUES (?, ?, ?, 'COMPARISON', ?, ?, ?, ?, 'READY', ?, clock_timestamp(), clock_timestamp())
                                RETURNING quote_comparison_id, purchase_request_line_id, version_no,
                                          basis_qty, basis_uom, assumed_order_date, calendar_key, status, created_at\
                                """)
                        .params(
                                tenantId,
                                line.lineId(),
                                nextVersion,
                                line.basisQty(),
                                line.basisUom(),
                                assumedOrderDate,
                                calendarKey,
                                actor)
                        .query((rs, i) ->
                                new ComparisonHeader(
                                        rs.getObject("quote_comparison_id", UUID.class),
                                        rs.getObject("purchase_request_line_id", UUID.class),
                                        rs.getInt("version_no"),
                                        rs.getBigDecimal("basis_qty"),
                                        rs.getString("basis_uom"),
                                        rs.getObject("assumed_order_date", LocalDate.class),
                                        rs.getString("calendar_key"),
                                        rs.getString("status"),
                                        rs.getObject("created_at", OffsetDateTime.class)))
                        .single();

        for (ComputedRow row : computed) {
            jdbc.sql(
                            """
                            INSERT INTO venfit.quote_comparison_row (
                                tenant_id, quote_comparison_id, rfq_vendor_id, quote_id,
                                inclusion, inclusion_reason, final_amount, unit_price,
                                lead_time_kind, expected_arrival_date, arrival_basis, meets_requested_date,
                                quote_snapshot
                            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?,
                                (SELECT jsonb_build_object('moq', moq, 'priceTerms', price_terms,
                                                           'paymentTerms', payment_terms, 'validUntil', valid_until)
                                 FROM venfit.quote WHERE quote_id = ? AND tenant_id = ?))\
                            """)
                    .params(
                            tenantId,
                            created.quoteComparisonId(),
                            row.rfqVendorId(),
                            row.quoteId(),
                            row.inclusion(),
                            row.inclusionReason(),
                            row.finalAmount(),
                            row.unitPrice(),
                            row.leadTimeKind(),
                            row.expectedArrivalDate(),
                            support.toJson(row.arrivalBasis()),
                            row.meetsRequestedDate(),
                            row.quoteId(),
                            tenantId)
                    .update();
        }

        Map<String, Object> workDetail = new LinkedHashMap<>();
        workDetail.put("version_no", created.versionNo());
        workDetail.put("basis_qty", QuoteSupport.qty(line.basisQty()));
        workDetail.put("basis_uom", line.basisUom());
        workDetail.put("assumed_order_date", assumedOrderDate.toString());
        support.recordWork(
                line.purchaseRequestId(),
                line.lineId(),
                "COMPARISON_CREATED",
                actorKind,
                actor,
                "QUOTE_COMPARISON",
                created.quoteComparisonId(),
                null,
                "READY",
                workDetail);

        return loadComparisonResponse(created, line);
    }

    private boolean hasQuoteUpdatedSince(UUID comparisonId, OffsetDateTime createdAt) {
        Integer changed =
                jdbc.sql(
                                """
                                SELECT count(*)
                                FROM venfit.quote_comparison_row r
                                JOIN venfit.quote q ON q.quote_id = r.quote_id
                                WHERE r.quote_comparison_id = ? AND q.updated_at >= ?\
                                """)
                        .params(comparisonId, createdAt)
                        .query(Integer.class)
                        .single();
        return changed != null && changed > 0;
    }

    private boolean sameRows(UUID comparisonId, List<ComputedRow> computed) {
        List<RowFingerprint> existing =
                jdbc.sql(
                                """
                                SELECT rfq_vendor_id, quote_id, inclusion, inclusion_reason, final_amount, expected_arrival_date
                                FROM venfit.quote_comparison_row
                                WHERE quote_comparison_id = ?\
                                """)
                        .param(comparisonId)
                        .query((rs, i) ->
                                new RowFingerprint(
                                        rs.getObject("rfq_vendor_id", UUID.class),
                                        rs.getObject("quote_id", UUID.class),
                                        rs.getString("inclusion"),
                                        rs.getString("inclusion_reason"),
                                        rs.getBigDecimal("final_amount"),
                                        rs.getObject("expected_arrival_date", LocalDate.class)))
                        .list();
        if (existing.size() != computed.size()) {
            return false;
        }
        Map<UUID, RowFingerprint> byVendor = new LinkedHashMap<>();
        for (RowFingerprint f : existing) {
            byVendor.put(f.rfqVendorId(), f);
        }
        for (ComputedRow c : computed) {
            RowFingerprint f = byVendor.get(c.rfqVendorId());
            if (f == null) {
                return false;
            }
            if (!Objects.equals(f.quoteId(), c.quoteId())
                    || !Objects.equals(f.inclusion(), c.inclusion())
                    || !Objects.equals(f.inclusionReason(), c.inclusionReason())
                    || !sameDecimal(f.finalAmount(), c.finalAmount())
                    || !Objects.equals(f.expectedArrivalDate(), c.expectedArrivalDate())) {
                return false;
            }
        }
        return true;
    }

    private static boolean sameDecimal(BigDecimal a, BigDecimal b) {
        if (a == null && b == null) {
            return true;
        }
        return a != null && b != null && a.compareTo(b) == 0;
    }

    private ComputedRow computeRow(
            VendorSlot vendor,
            ActiveQuote q,
            LocalDate assumedOrderDate,
            String calendarKey,
            BusinessCalendar calendar,
            LocalDate requestedDeliveryDate) {
        if (q == null && vendor.repliedWithoutQuote()) {
            return new ComputedRow(
                    vendor.rfqVendorId(),
                    null,
                    "HOLD",
                    REPLIED_WITHOUT_QUOTE,
                    null,
                    null,
                    "UNKNOWN",
                    null,
                    null,
                    null);
        }
        if (q == null) {
            return new ComputedRow(
                    vendor.rfqVendorId(),
                    null,
                    "NO_REPLY",
                    null,
                    null,
                    null,
                    "UNKNOWN",
                    null,
                    null,
                    null);
        }

        if (q.quoteId() == null) {
            return new ComputedRow(
                    vendor.rfqVendorId(),
                    null,
                    "HOLD",
                    "새 회신 확인 대기",
                    null,
                    null,
                    "UNKNOWN",
                    null,
                    null,
                    null);
        }

        DeliveryCalc delivery =
                calculateDelivery(
                        q, assumedOrderDate, calendarKey, calendar, requestedDeliveryDate);
        boolean isLatestValid =
                "VALID".equals(q.status()) && q.quoteId().equals(vendor.latestQuoteId());

        if (isLatestValid) {
            if (delivery.holdReason() != null) {
                return new ComputedRow(
                        vendor.rfqVendorId(),
                        q.quoteId(),
                        "HOLD",
                        delivery.holdReason(),
                        q.finalAmount(),
                        q.unitPrice(),
                        delivery.leadTimeKind(),
                        null,
                        delivery.arrivalBasis(),
                        null);
            }
            return new ComputedRow(
                    vendor.rfqVendorId(),
                    q.quoteId(),
                    "INCLUDED",
                    null,
                    q.finalAmount(),
                    q.unitPrice(),
                    delivery.leadTimeKind(),
                    delivery.expectedArrivalDate(),
                    delivery.arrivalBasis(),
                    delivery.meetsRequestedDate());
        }

        if ("VERSION_CONFIRM_WAIT".equals(q.status())) {
            return new ComputedRow(
                    vendor.rfqVendorId(),
                    q.quoteId(),
                    "HOLD",
                    "최신 견적판 확인 대기",
                    q.finalAmount(),
                    q.unitPrice(),
                    delivery.leadTimeKind(),
                    delivery.expectedArrivalDate(),
                    delivery.arrivalBasis(),
                    delivery.meetsRequestedDate());
        }

        if (delivery.holdReason() != null) {
            return new ComputedRow(
                    vendor.rfqVendorId(),
                    q.quoteId(),
                    "HOLD",
                    delivery.holdReason(),
                    q.finalAmount(),
                    q.unitPrice(),
                    delivery.leadTimeKind(),
                    null,
                    delivery.arrivalBasis(),
                    null);
        }

        boolean hasAmount = q.finalAmount() != null;
        boolean hasDelivery = q.deliveryDate() != null || q.leadTimeDays() != null;
        if (hasAmount || hasDelivery) {
            String reason = !hasAmount ? "최종 금액 미확인" : !hasDelivery ? "납기 미확인" : "필수 항목 미확인";
            return new ComputedRow(
                    vendor.rfqVendorId(),
                    q.quoteId(),
                    "REFERENCE_ONLY",
                    reason,
                    q.finalAmount(),
                    q.unitPrice(),
                    delivery.leadTimeKind(),
                    delivery.expectedArrivalDate(),
                    delivery.arrivalBasis(),
                    delivery.meetsRequestedDate());
        }

        return new ComputedRow(
                vendor.rfqVendorId(),
                q.quoteId(),
                "HOLD",
                "최종 금액·납기 미확인",
                null,
                q.unitPrice(),
                "UNKNOWN",
                null,
                null,
                null);
    }

    private DeliveryCalc calculateDelivery(
            ActiveQuote q,
            LocalDate assumedOrderDate,
            String calendarKey,
            BusinessCalendar calendar,
            LocalDate requestedDeliveryDate) {
        if (q.deliveryDate() != null) {
            Map<String, Object> basis =
                    Map.of("kind", "FIXED_DATE", "deliveryDate", q.deliveryDate().toString());
            return new DeliveryCalc(
                    "FIXED_DATE",
                    q.deliveryDate(),
                    basis,
                    meetsRequested(q.deliveryDate(), requestedDeliveryDate),
                    null);
        }
        if (q.leadTimeDays() != null) {
            if ("CALENDAR_DAYS".equals(q.leadTimeBasis())) {
                LocalDate arrival = assumedOrderDate.plusDays(q.leadTimeDays());
                Map<String, Object> basis = new LinkedHashMap<>();
                basis.put("kind", "CALENDAR_DAYS");
                basis.put("assumedOrderDate", assumedOrderDate.toString());
                basis.put("leadTimeDays", q.leadTimeDays());
                basis.put("calendarKey", calendarKey);
                return new DeliveryCalc(
                        "LEAD_DAYS",
                        arrival,
                        basis,
                        meetsRequested(arrival, requestedDeliveryDate),
                        null);
            }
            if ("BUSINESS_DAYS".equals(q.leadTimeBasis())) {
                var arrival = calendar.arrive(assumedOrderDate, q.leadTimeDays());
                Map<String, Object> basis = new LinkedHashMap<>();
                basis.put("kind", "BUSINESS_DAYS");
                basis.put("assumedOrderDate", assumedOrderDate.toString());
                basis.put("leadTimeDays", q.leadTimeDays());
                if (arrival == null) {
                    return new DeliveryCalc("LEAD_DAYS", null, basis, null, "영업일 달력이 없어 보류");
                }
                basis.put("calendarKey", arrival.calendarKey());
                return new DeliveryCalc(
                        "LEAD_DAYS",
                        arrival.date(),
                        basis,
                        meetsRequested(arrival.date(), requestedDeliveryDate),
                        null);
            }
            Map<String, Object> basis = new LinkedHashMap<>();
            basis.put("kind", "UNKNOWN");
            if (q.deliveryRaw() != null) {
                basis.put("deliveryRaw", q.deliveryRaw());
            }
            return new DeliveryCalc("UNKNOWN", null, basis, null, "납기 기준(달력일·영업일) 불명");
        }
        return new DeliveryCalc("UNKNOWN", null, null, null, null);
    }

    private BusinessCalendar businessCalendar() {
        return BusinessCalendar.of(
                jdbc.sql(
                                "SELECT config_key, value::text AS value, version FROM venfit.app_config WHERE tenant_id = ? AND config_key LIKE ?")
                        .params(support.tenantId(), BusinessCalendar.PREFIX + "%")
                        .query((rs, i) ->
                                new BusinessCalendar.Entry(
                                        rs.getString("config_key"),
                                        support.parseAny(rs.getString("value")),
                                        rs.getInt("version")))
                        .list());
    }

    private static Boolean meetsRequested(
            LocalDate expectedArrival, LocalDate requestedDeliveryDate) {
        if (expectedArrival == null || requestedDeliveryDate == null) {
            return null;
        }
        return !expectedArrival.isAfter(requestedDeliveryDate);
    }

    private UUID findRfqId(UUID lineId) {
        return jdbc.sql(
                        """
                        SELECT rfq_id
                        FROM venfit.rfq
                        WHERE purchase_request_line_id = ? AND tenant_id = ?
                        ORDER BY (status = 'OPEN') DESC, created_at DESC
                        LIMIT 1\
                        """)
                .params(lineId, support.tenantId())
                .query(UUID.class)
                .optional()
                .orElse(null);
    }

    private List<VendorSlot> loadActiveVendors(UUID rfqId) {
        return jdbc.sql(
                        """
                        SELECT rv.rfq_vendor_id, rv.vendor_id, rv.latest_quote_id, rv.status,
                               EXISTS (SELECT 1 FROM venfit.mail_message m
                                       WHERE\s\
                        """
                                + mailLinkedTo("m", "rv.rfq_vendor_id")
                                + """
                                                 AND m.direction = 'IN' AND m.process_status = 'LINKED'
                                                 AND m.reply_type IS NOT NULL
                                                 AND NOT COALESCE(m.received_at > rv.reply_deadline, false)) AS replied
                                FROM venfit.rfq_vendor rv
                                WHERE rv.rfq_id = ? AND rv.tenant_id = ? AND rv.status <> 'REMOVED'
                                ORDER BY rv.selected_at ASC, rv.rfq_vendor_id ASC\
                                """)
                .params(rfqId, support.tenantId())
                .query((rs, i) ->
                        new VendorSlot(
                                rs.getObject("rfq_vendor_id", UUID.class),
                                rs.getLong("vendor_id"),
                                rs.getObject("latest_quote_id", UUID.class),
                                rs.getString("status"),
                                rs.getBoolean("replied")))
                .list();
    }

    private ActiveQuote resolveActiveQuote(VendorSlot vendor) {
        if (vendor.latestQuoteId() != null) {
            ActiveQuote latest = loadQuoteById(vendor.latestQuoteId());
            if (latest != null) {
                return latest;
            }
        }
        // 가장 늦게 받은 회신을 본다. 같은 시각이면 확정하지 못한 쪽이 먼저다. 아직 분류하지 않아 견적판이 없으면 quote_id가 빈 행이 나온다.
        return jdbc.sql(
                        """
                        SELECT q.quote_id, q.status, q.final_amount, q.unit_price,
                               q.delivery_date, q.lead_time_days, q.lead_time_basis, q.delivery_raw
                        FROM venfit.mail_message m
                        JOIN venfit.rfq_vendor rv ON rv.rfq_vendor_id = ?
                        LEFT JOIN venfit.quote q ON q.mail_message_id = m.mail_message_id AND q.rfq_vendor_id = rv.rfq_vendor_id AND NOT\
                        """
                                + replaced("q")
                                + """

                                WHERE m.tenant_id = ? AND m.direction = 'IN'
                                  AND\s\
                                """
                                + mailLinkedTo("m", "rv.rfq_vendor_id")
                                + """
                                  AND CASE WHEN q.quote_id IS NULL
                                           THEN m.process_status = 'LINKED' AND m.reply_type IS NULL
                                                AND NOT COALESCE(m.received_at > rv.reply_deadline, false)
                                           ELSE q.late_decision IS NULL OR q.late_decision = 'ACCEPTED' END
                                ORDER BY m.received_at DESC, (q.status = 'VALID') IS TRUE, q.version_no DESC
                                LIMIT 1\
                                """)
                .params(vendor.rfqVendorId(), support.tenantId())
                .query((rs, i) ->
                        new ActiveQuote(
                                rs.getObject("quote_id", UUID.class),
                                rs.getString("status"),
                                rs.getBigDecimal("final_amount"),
                                rs.getBigDecimal("unit_price"),
                                rs.getObject("delivery_date", LocalDate.class),
                                rs.getObject("lead_time_days", Integer.class),
                                rs.getString("lead_time_basis"),
                                rs.getString("delivery_raw")))
                .optional()
                .orElse(null);
    }

    private ActiveQuote loadQuoteById(UUID quoteId) {
        return jdbc.sql(
                        """
                        SELECT quote_id, status, final_amount, unit_price,
                               delivery_date, lead_time_days, lead_time_basis, delivery_raw
                        FROM venfit.quote q
                        WHERE q.quote_id = ? AND q.tenant_id = ? AND\s\
                        """
                                + LATEST_SETTLED)
                .params(quoteId, support.tenantId())
                .query((rs, i) ->
                        new ActiveQuote(
                                rs.getObject("quote_id", UUID.class),
                                rs.getString("status"),
                                rs.getBigDecimal("final_amount"),
                                rs.getBigDecimal("unit_price"),
                                rs.getObject("delivery_date", LocalDate.class),
                                rs.getObject("lead_time_days", Integer.class),
                                rs.getString("lead_time_basis"),
                                rs.getString("delivery_raw")))
                .optional()
                .orElse(null);
    }

    ComparisonResponse loadComparisonResponse(ComparisonHeader header, LineInfo line) {
        List<ComparisonRowResponse> rows =
                jdbc.sql(
                                """
                                SELECT r.quote_comparison_row_id, r.rfq_vendor_id,
                                       COALESCE(v.vendor_name, rv.vendor_id::text) AS vendor_name,
                                       r.quote_id, q.raw_item_text, q.item_match::text AS item_match,
                                       r.inclusion, r.inclusion_reason,
                                       r.final_amount, r.unit_price,
                                       CASE WHEN r.quote_snapshot IS NULL THEN q.moq
                                            ELSE (r.quote_snapshot->>'moq')::numeric END AS moq,
                                       CASE WHEN r.quote_snapshot IS NULL THEN q.price_terms
                                            ELSE r.quote_snapshot->>'priceTerms' END AS price_terms,
                                       CASE WHEN r.quote_snapshot IS NULL THEN q.payment_terms
                                            ELSE r.quote_snapshot->>'paymentTerms' END AS payment_terms,
                                       CASE WHEN r.quote_snapshot IS NULL THEN q.valid_until
                                            ELSE (r.quote_snapshot->>'validUntil')::date END AS valid_until,
                                       r.lead_time_kind, r.expected_arrival_date,
                                       r.arrival_basis::text AS arrival_basis, r.meets_requested_date
                                FROM venfit.quote_comparison_row r
                                JOIN venfit.rfq_vendor rv ON rv.rfq_vendor_id = r.rfq_vendor_id
                                LEFT JOIN common_mirror.vendor v ON v.vendor_id = rv.vendor_id
                                LEFT JOIN venfit.quote q ON q.quote_id = r.quote_id
                                WHERE r.quote_comparison_id = ?
                                ORDER BY rv.selected_at ASC, r.rfq_vendor_id ASC\
                                """)
                        .param(header.quoteComparisonId())
                        .query((rs, i) ->
                                new ComparisonRowResponse(
                                        rs.getObject("quote_comparison_row_id", UUID.class),
                                        rs.getObject("rfq_vendor_id", UUID.class),
                                        rs.getString("vendor_name"),
                                        rs.getObject("quote_id", UUID.class),
                                        rs.getString("raw_item_text"),
                                        support.parseAny(rs.getString("item_match")),
                                        rs.getString("inclusion"),
                                        rs.getString("inclusion_reason"),
                                        QuoteSupport.money(rs.getBigDecimal("final_amount")),
                                        QuoteSupport.money(rs.getBigDecimal("unit_price")),
                                        QuoteSupport.qty(rs.getBigDecimal("moq")),
                                        rs.getString("price_terms"),
                                        rs.getString("payment_terms"),
                                        rs.getObject("valid_until", LocalDate.class),
                                        rs.getString("lead_time_kind"),
                                        rs.getObject("expected_arrival_date", LocalDate.class),
                                        support.parseAny(rs.getString("arrival_basis")),
                                        rs.getObject("meets_requested_date", Boolean.class)))
                        .list();

        return new ComparisonResponse(
                header.quoteComparisonId(),
                header.versionNo(),
                new ItemSummary(line.erpItemCode(), line.itemName(), line.specs()),
                QuoteSupport.qty(header.basisQty()),
                header.basisUom(),
                line.requestedDeliveryDate(),
                header.assumedOrderDate(),
                header.calendarKey(),
                header.status(),
                rows,
                header.createdAt());
    }

    public record CompareRequest(LocalDate assumedOrderDate, String calendarKey) {}

    public record ComparisonSummary(
            UUID quoteComparisonId,
            int versionNo,
            LocalDate assumedOrderDate,
            String calendarKey,
            OffsetDateTime createdAt) {}

    public record ItemSummary(String erpItemCode, String itemName, Object specs) {}

    public record ComparisonResponse(
            UUID quoteComparisonId,
            int versionNo,
            ItemSummary item,
            String basisQty,
            String basisUom,
            LocalDate requestedDeliveryDate,
            LocalDate assumedOrderDate,
            String calendarKey,
            String status,
            List<ComparisonRowResponse> rows,
            OffsetDateTime createdAt) {}

    public record ComparisonRowResponse(
            UUID quoteComparisonRowId,
            UUID rfqVendorId,
            String vendorName,
            UUID quoteId,
            String rawItemText,
            Object itemMatch,
            String inclusion,
            String inclusionReason,
            String finalAmount,
            String unitPrice,
            String moq,
            String priceTerms,
            String paymentTerms,
            LocalDate validUntil,
            String leadTimeKind,
            LocalDate expectedArrivalDate,
            Object arrivalBasis,
            Boolean meetsRequestedDate) {}

    record ComparisonHeader(
            UUID quoteComparisonId,
            UUID lineId,
            int versionNo,
            BigDecimal basisQty,
            String basisUom,
            LocalDate assumedOrderDate,
            String calendarKey,
            String status,
            OffsetDateTime createdAt) {}

    private record VendorSlot(
            UUID rfqVendorId,
            long vendorId,
            UUID latestQuoteId,
            String status,
            boolean repliedWithoutQuote) {}

    private record ActiveQuote(
            UUID quoteId,
            String status,
            BigDecimal finalAmount,
            BigDecimal unitPrice,
            LocalDate deliveryDate,
            Integer leadTimeDays,
            String leadTimeBasis,
            String deliveryRaw) {}

    private record DeliveryCalc(
            String leadTimeKind,
            LocalDate expectedArrivalDate,
            Map<String, Object> arrivalBasis,
            Boolean meetsRequestedDate,
            String holdReason) {}

    private record ComputedRow(
            UUID rfqVendorId,
            UUID quoteId,
            String inclusion,
            String inclusionReason,
            BigDecimal finalAmount,
            BigDecimal unitPrice,
            String leadTimeKind,
            LocalDate expectedArrivalDate,
            Map<String, Object> arrivalBasis,
            Boolean meetsRequestedDate) {}

    private record RowFingerprint(
            UUID rfqVendorId,
            UUID quoteId,
            String inclusion,
            String inclusionReason,
            BigDecimal finalAmount,
            LocalDate expectedArrivalDate) {}
}
