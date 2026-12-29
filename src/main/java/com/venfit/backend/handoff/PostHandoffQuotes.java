package com.venfit.backend.handoff;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.handoff.HandoffSupport.LineInfo;
import com.venfit.backend.quote.QuoteComparisons;
import com.venfit.backend.rfq.ReplyCollector;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * ERP 전송이 끝난 뒤 연결된 견적의 조회(U-065)와 재반영 결정(U-066). 결정은 전송 묶음의 context.rehandoff에 쌓는다. 유지(KEEP)는 이미 끝난
 * 묶음에, 재반영(REAPPLY)은 새로 만든 묶음에 남긴다.
 */
@Service
class PostHandoffQuotes {

    private static final String REAPPLY = "REAPPLY";
    private static final String KEEP = "KEEP";

    /** 전송이 끝난 뒤 연결된 견적 q. 재반영이 아닌 보통 묶음으로 이미 보낸 견적은 결정할 것이 없다. */
    private static final String POST_HANDOFF =
            ReplyCollector.afterHandoff("q.mail_message_id", "q.rfq_vendor_id")
                    + "AND NOT"
                    + QuoteComparisons.replaced("q")
                    + """
                    AND NOT EXISTS (SELECT 1 FROM venfit.handoff_receipt hr
                                      JOIN venfit.draft_version hv ON hv.draft_version_id = hr.draft_version_id
                                      JOIN venfit.draft hd ON hd.draft_id = hv.draft_id
                                    WHERE hr.quote_id = q.quote_id AND hr.status NOT IN ('REJECTED', 'FAILED')
                                      AND NOT COALESCE(hd.context -> 'rehandoff' @> jsonb_build_array(jsonb_build_object('quoteId', q.quote_id::text, 'decision', 'REAPPLY')), false))\
                    """;

    private static final String DECISIONS =
            """
            SELECT d.draft_id, d.status, CAST(e ->> 'quoteId' AS uuid) AS quote_id, e ->> 'decision' AS decision, e ->> 'reason' AS reason, e ->> 'hash' AS hash
            FROM venfit.draft d CROSS JOIN LATERAL jsonb_array_elements(d.context -> 'rehandoff') e
            WHERE d.kind = 'ERP_TRANSFER'\
            """;

    /** 담당자가 업체를 빼서 닫은 묶음의 재반영은 없던 것으로 본다. */
    private static String currentDecision(String tenantId, String lineId, String quoteId) {
        return DECISIONS
                + " AND d.tenant_id = "
                + tenantId
                + " AND d.purchase_request_line_id = "
                + lineId
                + " AND d.status <> 'CLOSED' AND e ->> 'quoteId' = "
                + quoteId
                + " ORDER BY CAST(e ->> 'decidedAt' AS timestamptz) DESC LIMIT 1";
    }

    /** 품목행 lineId의 견적(별칭 quote)을 담당자가 유지하기로 했는지. */
    static String kept(String quote, String lineId) {
        return " COALESCE((SELECT k.decision = 'KEEP' FROM ("
                + currentDecision(quote + ".tenant_id", lineId, quote + ".quote_id::text")
                + ") k), false) ";
    }

    private final JdbcClient jdbc;
    private final HandoffSupport support;
    private final TransferDrafts transferDrafts;
    private final Handoffs handoffs;
    private final TransactionTemplate tx;

    PostHandoffQuotes(
            JdbcClient jdbc,
            HandoffSupport support,
            TransferDrafts transferDrafts,
            Handoffs handoffs,
            PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.support = support;
        this.transferDrafts = transferDrafts;
        this.handoffs = handoffs;
        this.tx = new TransactionTemplate(txManager);
    }

    record PostHandoffQuote(
            UUID quoteId,
            int versionNo,
            UUID rfqVendorId,
            String vendorName,
            OffsetDateTime receivedAt,
            UUID prevQuoteId,
            UUID priorHandoffReceiptId,
            List<Change> changes,
            String rehandoffDecision) {}

    record Change(String name, Object previousValue, Object value) {}

    record DecisionRequest(String decision, String reason) {}

    record DecisionResponse(UUID quoteId, String rehandoffDecision, UUID draftId) {}

    private record Decision(
            UUID draftId,
            String status,
            UUID quoteId,
            String decision,
            String reason,
            String hash) {

        DecisionResponse response() {
            return new DecisionResponse(
                    quoteId, decision, REAPPLY.equals(decision) ? draftId : null);
        }
    }

    private record Target(UUID lineId, UUID rfqVendorId) {}

    /** U-065. 이전 견적은 ERP에 마지막으로 접수된 견적이고, 접수가 없으면 바로 앞 견적판이다. */
    List<PostHandoffQuote> list(UUID lineId) {
        CurrentUser buyer = support.requireBuyer();
        support.findLine(lineId, buyer.empNo());
        return jdbc.sql(
                        """
                        SELECT q.quote_id, q.version_no, q.rfq_vendor_id, COALESCE(c.vendor_name, v.vendor_id::text) AS vendor_name, m.received_at,
                               p.quote_id AS prev_quote_id, prior.handoff_receipt_id,
                               p.quote_id IS NOT NULL AND q.status NOT IN ('REVIEWING', 'EXTRACT_FAILED') AS comparable,
                               q.quoted_qty AS q_quoted_qty, q.uom AS q_uom, q.final_amount AS q_final_amount, q.unit_price AS q_unit_price, q.delivery_date AS q_delivery_date,
                               q.lead_time_days AS q_lead_time_days, q.lead_time_basis AS q_lead_time_basis, q.vendor_quote_no AS q_vendor_quote_no, q.valid_until AS q_valid_until,
                               q.moq AS q_moq, q.price_terms AS q_price_terms, q.payment_terms AS q_payment_terms,
                               p.quoted_qty AS p_quoted_qty, p.uom AS p_uom, p.final_amount AS p_final_amount, p.unit_price AS p_unit_price, p.delivery_date AS p_delivery_date,
                               p.lead_time_days AS p_lead_time_days, p.lead_time_basis AS p_lead_time_basis, p.vendor_quote_no AS p_vendor_quote_no, p.valid_until AS p_valid_until,
                               p.moq AS p_moq, p.price_terms AS p_price_terms, p.payment_terms AS p_payment_terms, n.decision
                        FROM venfit.quote q
                        JOIN venfit.mail_message m ON m.mail_message_id = q.mail_message_id
                        JOIN venfit.rfq_vendor v ON v.rfq_vendor_id = q.rfq_vendor_id
                        JOIN venfit.rfq r ON r.rfq_id = v.rfq_id
                        LEFT JOIN common_mirror.vendor c ON c.vendor_id = v.vendor_id
                        LEFT JOIN LATERAL (SELECT h.handoff_receipt_id, h.quote_id FROM venfit.handoff_receipt h JOIN venfit.quote hq ON hq.quote_id = h.quote_id
                                           WHERE h.rfq_vendor_id = q.rfq_vendor_id AND h.status = 'RECEIVED' AND hq.version_no < q.version_no
                                           ORDER BY h.created_at DESC, h.handoff_receipt_id DESC LIMIT 1) prior ON true
                        LEFT JOIN venfit.quote p ON p.quote_id = COALESCE(prior.quote_id, q.prev_quote_id)
                        LEFT JOIN LATERAL (\
                        """
                                + currentDecision("?", "?", "q.quote_id::text")
                                + """
                                ) n ON true
                                WHERE r.purchase_request_line_id = ? AND q.tenant_id = ? AND\
                                """
                                + POST_HANDOFF
                                + " ORDER BY m.received_at DESC, q.quote_id")
                .params(support.tenantId(), lineId, lineId, support.tenantId())
                .query((rs, i) ->
                        new PostHandoffQuote(
                                rs.getObject("quote_id", UUID.class),
                                rs.getInt("version_no"),
                                rs.getObject("rfq_vendor_id", UUID.class),
                                rs.getString("vendor_name"),
                                rs.getObject("received_at", OffsetDateTime.class),
                                rs.getObject("prev_quote_id", UUID.class),
                                rs.getObject("handoff_receipt_id", UUID.class),
                                // 아직 읽지 않은 견적의 빈 값을 지워진 값으로 보이지 않게 한다.
                                rs.getBoolean("comparable") ? changes(rs) : List.of(),
                                rs.getString("decision")))
                .list();
    }

    private static List<Change> changes(ResultSet rs) throws SQLException {
        Map<String, Object> before = values(rs, "p_");
        return values(rs, "q_").entrySet().stream()
                .filter(e -> !Objects.equals(before.get(e.getKey()), e.getValue()))
                .map(e -> new Change(e.getKey(), before.get(e.getKey()), e.getValue()))
                .toList();
    }

    private static Map<String, Object> values(ResultSet rs, String prefix) throws SQLException {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("quotedQty", HandoffSupport.qty(rs.getBigDecimal(prefix + "quoted_qty")));
        values.put("uom", rs.getString(prefix + "uom"));
        values.put("finalAmount", HandoffSupport.money(rs.getBigDecimal(prefix + "final_amount")));
        values.put("unitPrice", HandoffSupport.money(rs.getBigDecimal(prefix + "unit_price")));
        values.put("deliveryDate", rs.getObject(prefix + "delivery_date", LocalDate.class));
        values.put("leadTimeDays", rs.getObject(prefix + "lead_time_days", Integer.class));
        values.put("leadTimeBasis", rs.getString(prefix + "lead_time_basis"));
        values.put("vendorQuoteNo", rs.getString(prefix + "vendor_quote_no"));
        values.put("validUntil", rs.getObject(prefix + "valid_until", LocalDate.class));
        values.put("moq", HandoffSupport.qty(rs.getBigDecimal(prefix + "moq")));
        values.put("priceTerms", rs.getString(prefix + "price_terms"));
        values.put("paymentTerms", rs.getString(prefix + "payment_terms"));
        return values;
    }

    /** U-066. 재반영은 묶음만 만들고 보내지 않는다. 전송은 담당자가 U-131로 승인해야 한다. */
    DecisionResponse decide(UUID quoteId, String key, DecisionRequest req) {
        String buyer = support.requireBuyer().empNo();
        if (req == null || !(REAPPLY.equals(req.decision()) || KEEP.equals(req.decision()))) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "decision은 REAPPLY 또는 KEEP입니다.",
                    List.of("decision"));
        }
        if (req.reason() == null || req.reason().isBlank()) {
            throw new ApiException(ErrorCode.REASON_REQUIRED, "사유를 입력해 주세요.");
        }
        if (req.reason().indexOf('\0') >= 0) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED, "사유에 쓸 수 없는 문자가 있습니다.", List.of("reason"));
        }
        Target target =
                jdbc.sql(
                                """
                                SELECT r.purchase_request_line_id AS line_id, v.rfq_vendor_id FROM venfit.quote q
                                JOIN venfit.rfq_vendor v ON v.rfq_vendor_id = q.rfq_vendor_id JOIN venfit.rfq r ON r.rfq_id = v.rfq_id
                                WHERE q.quote_id = ? AND q.tenant_id = ?\
                                """)
                        .params(quoteId, support.tenantId())
                        .query(Target.class)
                        .optional()
                        .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "견적을 찾을 수 없습니다."));
        LineInfo line = support.findLine(target.lineId(), buyer);
        String hash =
                support.canonicalHash(
                        Map.of(
                                "quoteId",
                                quoteId.toString(),
                                "decision",
                                req.decision(),
                                "reason",
                                req.reason()));

        if (KEEP.equals(req.decision())) {
            return tx.execute(s -> {
                DecisionResponse before = decided(lock(line, key, buyer), quoteId, key, hash, req);
                if (before != null) {
                    return before;
                }
                if (correcting(line.lineId(), target.rfqVendorId())) {
                    throw new ApiException(
                            ErrorCode.TRANSFER_IN_PROGRESS,
                            "ERP 접수를 정정하거나 확인하고 있는 업체입니다. 진행 중인 전송 묶음에서 새 견적으로 보내 주세요.");
                }
                keep(line.lineId(), entries(quoteId, key, hash, req, buyer));
                finishReviewed(line);
                return new DecisionResponse(quoteId, KEEP, null);
            });
        }

        DecisionResponse before = decided(line, quoteId, key, hash, req);
        if (before != null) {
            return before;
        }
        TransferDrafts.BuiltPayload built =
                transferDrafts.buildReapply(
                        transferDrafts.loadReapply(line, target.rfqVendorId(), quoteId));
        return tx.execute(s -> {
            LineInfo locked = lock(line, key, buyer);
            DecisionResponse raced = decided(locked, quoteId, key, hash, req);
            if (raced != null) {
                return raced;
            }
            UUID draftId =
                    transferDrafts.saveReapply(
                            transferDrafts.loadReapply(locked, target.rfqVendorId(), quoteId),
                            built,
                            buyer,
                            entries(quoteId, key, hash, req, buyer));
            return new DecisionResponse(quoteId, REAPPLY, draftId);
        });
    }

    /** 열린 묶음이 이 업체의 접수를 맞춰야 끝나는지. 이때 새 견적을 유지하면 보낼 견적이 없어 묶음을 끝낼 수 없다. */
    private boolean correcting(UUID lineId, UUID rfqVendorId) {
        return jdbc.sql(
                        """
                        SELECT EXISTS (SELECT 1 FROM venfit.draft o
                                       WHERE o.purchase_request_line_id = :line AND o.tenant_id = :tenant AND o.kind = 'ERP_TRANSFER' AND o.status NOT IN ('DONE', 'CLOSED')
                                         AND (o.context -> 'scopeVendorIds' IS NULL OR jsonb_exists(o.context -> 'scopeVendorIds', :vendor::text)))
                           AND COALESCE((SELECT r.status <> 'RECEIVED' OR r.matched IS NOT TRUE FROM venfit.handoff_receipt r
                                           JOIN venfit.draft_version dv ON dv.draft_version_id = r.draft_version_id
                                           JOIN venfit.draft d ON d.draft_id = dv.draft_id
                                         WHERE d.purchase_request_line_id = :line AND d.tenant_id = :tenant AND d.kind = 'ERP_TRANSFER'
                                           AND r.rfq_vendor_id = :vendor AND r.status NOT IN ('REJECTED', 'FAILED')
                                         ORDER BY d.created_at DESC, dv.version_no DESC, r.created_at DESC, r.handoff_receipt_id DESC LIMIT 1), false)\
                        """)
                .param("line", lineId)
                .param("tenant", support.tenantId())
                .param("vendor", rfqVendorId)
                .query(Boolean.class)
                .single();
    }

    private LineInfo lock(LineInfo line, String key, String buyer) {
        support.serialize("rehandoff/" + key);
        return support.lockLine(line.lineId(), buyer);
    }

    /** 이미 정한 결과가 있으면 돌려주고, 정할 수 없는 견적이면 막는다. 새로 정해야 하면 null이다. */
    private DecisionResponse decided(
            LineInfo line, UUID quoteId, String key, String hash, DecisionRequest req) {
        Decision same =
                jdbc.sql(DECISIONS + " AND d.tenant_id = ? AND e ->> 'key' = ? LIMIT 1")
                        .params(support.tenantId(), key)
                        .query(Decision.class)
                        .optional()
                        .orElse(null);
        if (same != null) {
            if (!hash.equals(same.hash())) {
                throw new ApiException(ErrorCode.IDEMPOTENCY_CONFLICT, "같은 요청 키로 다른 결정을 했습니다.");
            }
            return same.response();
        }
        if (!jdbc.sql(
                        "SELECT EXISTS (SELECT 1 FROM venfit.quote q WHERE q.quote_id = ? AND"
                                + POST_HANDOFF
                                + ")")
                .param(quoteId)
                .query(Boolean.class)
                .single()) {
            throw new ApiException(ErrorCode.NOT_POST_HANDOFF, "ERP 전송이 끝난 뒤 온 견적이 아닙니다.");
        }
        if (Handoffs.blockedBy(line) == ErrorCode.LINE_CLOSED) {
            throw new ApiException(ErrorCode.LINE_CLOSED, "삭제되거나 종료된 품목행입니다.");
        }
        Decision current = current(jdbc, support.tenantId(), line.lineId(), quoteId);
        if (current == null || KEEP.equals(current.decision())) {
            return null;
        }
        if (REAPPLY.equals(req.decision())) {
            return current.response();
        }
        throw "DONE".equals(current.status())
                ? new ApiException(ErrorCode.NOT_POST_HANDOFF, "이미 재반영해 ERP 전송이 끝난 견적입니다.")
                : new ApiException(ErrorCode.TRANSFER_IN_PROGRESS, "재반영 묶음을 만든 뒤에는 결정을 바꿀 수 없습니다.");
    }

    private static Decision current(JdbcClient jdbc, UUID tenantId, UUID lineId, UUID quoteId) {
        return jdbc.sql(currentDecision("?", "?", "?"))
                .params(tenantId, lineId, quoteId.toString())
                .query(Decision.class)
                .optional()
                .orElse(null);
    }

    /** 담당자가 유지하기로 한 견적이면 그 사유, 아니면 null이다. 유지하는 동안에는 어느 묶음으로도 보내지 않는다. */
    static String keptReason(JdbcClient jdbc, UUID tenantId, UUID lineId, UUID quoteId) {
        Decision current = current(jdbc, tenantId, lineId, quoteId);
        return current != null && KEEP.equals(current.decision()) ? current.reason() : null;
    }

    private static List<Map<String, Object>> entries(
            UUID quoteId, String key, String hash, DecisionRequest req, String buyer) {
        return List.of(
                Map.of(
                        "quoteId", quoteId.toString(),
                        "decision", req.decision(),
                        "reason", req.reason(),
                        "decidedBy", buyer,
                        "decidedAt", OffsetDateTime.now(ZoneOffset.UTC).toString(),
                        "key", key,
                        "hash", hash));
    }

    /** 새 회신을 기다리던 묶음은 유지로 정해 더 볼 회신이 없으면 끝낸다. */
    private void finishReviewed(LineInfo line) {
        jdbc.sql(
                        "SELECT draft_id FROM venfit.draft WHERE purchase_request_line_id = ? AND tenant_id = ? AND kind = 'ERP_TRANSFER' AND status = 'REPLY_REVIEW_WAIT'")
                .params(line.lineId(), support.tenantId())
                .query(UUID.class)
                .optional()
                .ifPresent(id -> handoffs.rollupStatuses(id, null, null, line, support.tenantId()));
    }

    private void keep(UUID lineId, List<Map<String, Object>> entries) {
        int saved =
                jdbc.sql(
                                """
                                UPDATE venfit.draft SET updated_at = now(),
                                       context = COALESCE(context, '{}') || jsonb_build_object('rehandoff', COALESCE(context -> 'rehandoff', '[]') || ?::jsonb)
                                WHERE draft_id = (SELECT draft_id FROM venfit.draft WHERE purchase_request_line_id = ? AND tenant_id = ? AND kind = 'ERP_TRANSFER' AND status <> 'CLOSED'
                                                  ORDER BY (status = 'DONE') DESC, created_at DESC LIMIT 1)\
                                """)
                        .params(support.toJson(entries), lineId, support.tenantId())
                        .update();
        if (saved == 0) {
            throw new ApiException(ErrorCode.NOT_POST_HANDOFF, "ERP 전송이 끝난 뒤 온 견적이 아닙니다.");
        }
    }
}
