package com.venfit.backend.quote;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.Page;
import com.venfit.backend.common.Tasks;
import com.venfit.backend.common.Tasks.TaskCommand;
import com.venfit.backend.quote.QuoteSupport.LineInfo;
import com.venfit.backend.rfq.RfqLines;
import com.venfit.backend.rfq.RfqTargets;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 최종 검토판 생성·조회(U-090, U-092) 및 설명 반영(T-21). */
@Service
public class FinalReviews {

    private static final Pattern DATE_SEP =
            Pattern.compile("(\\d{4})[.\\-/](\\d{1,2})[.\\-/](\\d{1,2})");
    private static final Pattern DATE_KR =
            Pattern.compile("(\\d{4})\\s*년\\s*(\\d{1,2})\\s*월\\s*(\\d{1,2})\\s*일");
    private static final Pattern TEXT_NUMBER = Pattern.compile("\\d[\\d,]*(?:\\.\\d+)?");

    /** 글에 적힌 숫자 하나. 쉼표는 천 단위일 때만 잇는다("7,2EA"는 7과 2, "1,200,000"은 하나). */
    private static final Pattern WRITTEN_NUMBER =
            Pattern.compile("(?:\\d{1,3}(?:,\\d{3})+(?!\\d)|\\d+)(?:\\.\\d+(?![,.]?\\d))?");

    /** 금액 앞뒤에 오면 안 되는 것: 배수(만, K)와 외화. */
    private static final Pattern NOT_WON_AFTER =
            Pattern.compile(
                    "(?i)[십백천만억조%]|[KM](?![A-Za-z])|\\s+[십백천만억조]+(?:\\s*원|\\s*\\d|[^가-힣]|$)|\\s*(?:USD|EUR|JPY|CNY|GBP|달러|유로|엔|위안|[$€¥£])");

    private static final Pattern NOT_WON_BEFORE =
            Pattern.compile("(?i)(?:USD|EUR|JPY|CNY|GBP|[$€¥£])\\s*$");
    private static final Pattern DAYS_AFTER = Pattern.compile("\\s*(?:영업|달력|역)?일");
    private static final Pattern RANK_AFTER = Pattern.compile("\\s*(?:순위|위)");

    private final JdbcClient jdbc;
    private final QuoteSupport support;
    private final QuoteComparisons comparisons;
    private final Tasks tasks;

    FinalReviews(JdbcClient jdbc, QuoteSupport support, QuoteComparisons comparisons, Tasks tasks) {
        this.jdbc = jdbc;
        this.support = support;
        this.comparisons = comparisons;
        this.tasks = tasks;
    }

    /** U-090: 최종 검토판 생성. 추천만으로 업체를 확정하지 않는다. */
    @Transactional
    public FinalReviewResponse createForBuyer(UUID lineId, String key, FinalReviewRequest req) {
        CurrentUser buyer = support.requireBuyer();
        if (req == null || req.basisQuoteComparisonId() == null) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "기준 비교표 ID가 필요합니다.",
                    List.of("basisQuoteComparisonId"));
        }
        if (req.earlyDecision() != null
                && req.earlyDecision().reason() != null
                && req.earlyDecision().reason().indexOf('\0') >= 0) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED, "허용되지 않는 문자가 포함되어 있습니다.", List.of("reason"));
        }
        String earlyReason = normalizeReason(req.earlyDecision());

        LineInfo line = support.lockLine(lineId, buyer.empNo());
        UUID tenantId = support.tenantId();

        // 같은 멱등 키면 기존 검토판 반환(조건이 다르면 IDEMPOTENCY_CONFLICT).
        ExistingReview byKey = findByIdempotencyKey(lineId, tenantId, key);
        if (byKey != null) {
            if (!Objects.equals(byKey.basisComparisonId(), req.basisQuoteComparisonId().toString())
                    || !Objects.equals(byKey.earlyReason(), earlyReason)) {
                throw new ApiException(
                        ErrorCode.IDEMPOTENCY_CONFLICT, "같은 멱등 키로 다른 최종 검토판 요청이 들어왔습니다.");
            }
            return loadDetailById(byKey.quoteComparisonId(), tenantId);
        }

        BasisComparison basis =
                validateBasisAndPreconditions(
                        lineId, tenantId, req.basisQuoteComparisonId(), earlyReason, true);
        Preference pref = computePreference(tenantId, line.buyerEmpNo());

        // 같은 비교 회차와 같은 조건이면 기존 검토판을 돌려준다.
        ExistingReview latestReady = findLatest(lineId, tenantId);
        if (latestReady != null
                && Objects.equals(
                        latestReady.basisComparisonId(), req.basisQuoteComparisonId().toString())
                && Objects.equals(latestReady.rankingBasis(), pref.basis())
                && Objects.equals(latestReady.earlyReason(), earlyReason)) {
            return loadDetailById(latestReady.quoteComparisonId(), tenantId);
        }

        support.requireUnselected(lineId, null);
        Map<String, Object> earlyDecision =
                earlyReason == null
                        ? null
                        : Map.of(
                                "reason", earlyReason,
                                "decidedBy", buyer.empNo(),
                                "decidedAt", OffsetDateTime.now(ZoneOffset.UTC).toString());
        UUID reviewId =
                createReviewRows(
                        line,
                        basis,
                        pref,
                        earlyDecision,
                        key,
                        buyer.empNo(),
                        Map.of(),
                        null,
                        false);
        tasks.enqueue(
                new TaskCommand(
                        "USER_ACTION",
                        reviewId.toString(),
                        "FINAL_REVIEW",
                        lineId,
                        buyer.empNo(),
                        Map.of("quoteComparisonId", req.basisQuoteComparisonId())));
        return loadDetailById(reviewId, tenantId);
    }

    /** U-091: 최종 검토판 목록 조회(최신순). 조회는 새 판을 만들지 않는다. */
    @Transactional(readOnly = true)
    public Page<FinalReviewSummary> listForBuyer(
            UUID lineId, Boolean latest, Integer cursor, Integer limit) {
        CurrentUser buyer = support.requireBuyer();
        int size = Page.limit(limit);
        support.findLine(lineId, buyer.empNo());
        UUID tenantId = support.tenantId();
        if (Boolean.TRUE.equals(latest)) {
            List<FinalReviewSummary> rows =
                    jdbc.sql(
                                    """
                                    SELECT quote_comparison_id, version_no,
                                           COALESCE(ranking_basis->>'basis', 'BASE') AS ranking_basis,
                                           status, created_at
                                    FROM venfit.quote_comparison
                                    WHERE purchase_request_line_id = ? AND tenant_id = ? AND kind = 'FINAL_REVIEW'
                                    ORDER BY version_no DESC
                                    LIMIT 1\
                                    """)
                            .params(lineId, tenantId)
                            .query(this::mapFinalReviewSummary)
                            .list();
            return new Page<>(rows, new Page.Meta(null));
        }
        List<FinalReviewSummary> rows =
                cursor == null
                        ? jdbc.sql(
                                        """
                                        SELECT quote_comparison_id, version_no,
                                               COALESCE(ranking_basis->>'basis', 'BASE') AS ranking_basis,
                                               status, created_at
                                        FROM venfit.quote_comparison
                                        WHERE purchase_request_line_id = ? AND tenant_id = ? AND kind = 'FINAL_REVIEW'
                                        ORDER BY version_no DESC
                                        LIMIT ?\
                                        """)
                                .params(lineId, tenantId, size + 1)
                                .query(this::mapFinalReviewSummary)
                                .list()
                        : jdbc.sql(
                                        """
                                        SELECT quote_comparison_id, version_no,
                                               COALESCE(ranking_basis->>'basis', 'BASE') AS ranking_basis,
                                               status, created_at
                                        FROM venfit.quote_comparison
                                        WHERE purchase_request_line_id = ? AND tenant_id = ? AND kind = 'FINAL_REVIEW'
                                          AND version_no < (
                                              SELECT version_no FROM venfit.quote_comparison
                                              WHERE purchase_request_line_id = ? AND tenant_id = ? AND kind = 'FINAL_REVIEW' AND version_no = ?
                                          )
                                        ORDER BY version_no DESC
                                        LIMIT ?\
                                        """)
                                .params(lineId, tenantId, lineId, tenantId, cursor, size + 1)
                                .query(this::mapFinalReviewSummary)
                                .list();
        return Page.of(rows, size, FinalReviewSummary::versionNo);
    }

    private FinalReviewSummary mapFinalReviewSummary(ResultSet rs, int rowNum) throws SQLException {
        return new FinalReviewSummary(
                rs.getObject("quote_comparison_id", UUID.class),
                rs.getInt("version_no"),
                rs.getString("ranking_basis"),
                rs.getString("status"),
                rs.getObject("created_at", OffsetDateTime.class));
    }

    /** U-092: 최종 검토판 상세 조회. */
    @Transactional(readOnly = true)
    public FinalReviewResponse detailForBuyer(UUID quoteComparisonId) {
        CurrentUser buyer = support.requireBuyer();
        UUID tenantId = support.tenantId();
        UUID found =
                jdbc.sql(
                                """
                                SELECT qc.quote_comparison_id
                                FROM venfit.quote_comparison qc
                                JOIN venfit.purchase_request_line l ON l.purchase_request_line_id = qc.purchase_request_line_id
                                JOIN venfit.purchase_request pr ON pr.purchase_request_id = l.purchase_request_id
                                WHERE qc.quote_comparison_id = ? AND qc.tenant_id = ? AND qc.kind = 'FINAL_REVIEW' AND pr.buyer_emp_no = ?\
                                """)
                        .params(quoteComparisonId, tenantId, buyer.empNo())
                        .query(UUID.class)
                        .optional()
                        .orElseThrow(
                                () -> new ApiException(ErrorCode.NOT_FOUND, "최종 검토판을 찾을 수 없습니다."));
        return loadDetailById(found, tenantId);
    }

    /** U-142: 대체 모델이 쓴 비교 설명의 재확인. 승인이 아니며 처음 확인한 사람과 시각을 유지한다. */
    @Transactional
    public FallbackAcked acknowledgeFallback(UUID quoteComparisonId) {
        String buyer = support.requireBuyer().empNo();
        return jdbc.sql(
                        """
                        UPDATE venfit.quote_comparison qc SET fallback_ack_by = COALESCE(qc.fallback_ack_by, ?), fallback_ack_at = COALESCE(qc.fallback_ack_at, now()), updated_at = now()
                        FROM venfit.purchase_request_line l JOIN venfit.purchase_request pr ON pr.purchase_request_id = l.purchase_request_id
                        WHERE l.purchase_request_line_id = qc.purchase_request_line_id AND qc.quote_comparison_id = ? AND qc.tenant_id = ? AND pr.buyer_emp_no = ?
                        RETURNING qc.quote_comparison_id, qc.fallback_ack_by, qc.fallback_ack_at\
                        """)
                .params(buyer, quoteComparisonId, support.tenantId(), buyer)
                .query(FallbackAcked.class)
                .optional()
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "비교 결과를 찾을 수 없습니다."));
    }

    /** T-21: 최종 검토판 추천 사유 반영. 순위와 기준은 코드가 정하고, 글의 수치·날짜는 비교표와 대조한다. */
    @Transactional
    public PrepareResponse prepareForTool(
            UUID lineId, PrepareRequest req, UUID headerLineId, UUID taskRunId) {
        RfqLines.requireSameLine(headerLineId, lineId);
        if (req == null || req.basisQuoteComparisonId() == null) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "기준 비교표 ID가 필요합니다.",
                    List.of("basisQuoteComparisonId"));
        }
        LineInfo line = support.lockLine(lineId, null);
        UUID tenantId = support.tenantId();
        BasisComparison basis =
                validateBasisAndPreconditions(
                        lineId, tenantId, req.basisQuoteComparisonId(), null, false);
        Preference pref = computePreference(tenantId, line.buyerEmpNo());
        List<BasisRow> basisRows = loadBasisRows(basis.quoteComparisonId());
        List<RankedRow> ranked = rankRows(basisRows, basis, pref.basis(), Map.of());

        Map<UUID, RankedRow> byVendor = new LinkedHashMap<>();
        for (RankedRow r : ranked) {
            byVendor.put(r.source().rfqVendorId(), r);
        }

        Map<UUID, ExplanationPayload> explanationMap = new LinkedHashMap<>();
        if (req.explanations() != null) {
            for (ExplanationInput exp : req.explanations()) {
                if (exp == null || exp.rfqVendorId() == null) {
                    throw new ApiException(
                            ErrorCode.VALIDATION_FAILED,
                            "설명 대상 업체 ID가 필요합니다.",
                            List.of("rfqVendorId"));
                }
                List<String> invalid = new ArrayList<>();
                if (exp.text() != null && exp.text().indexOf('\0') >= 0) {
                    invalid.add("text");
                }
                if (exp.evidenceIds() != null
                        && exp.evidenceIds().stream()
                                .anyMatch(e -> e != null && e.indexOf('\0') >= 0)) {
                    invalid.add("evidenceIds");
                }
                if (!invalid.isEmpty()) {
                    throw new ApiException(
                            ErrorCode.VALIDATION_FAILED, "허용되지 않는 문자가 포함되어 있습니다.", invalid);
                }
                RankedRow target = byVendor.get(exp.rfqVendorId());
                if (target == null) {
                    throw new ApiException(
                            ErrorCode.VALIDATION_FAILED, "비교표에 없는 업체입니다.", List.of("rfqVendorId"));
                }
                validateExplanationText(exp.text(), target, basis, line);
                explanationMap.put(
                        exp.rfqVendorId(),
                        new ExplanationPayload(
                                exp.text(),
                                exp.evidenceIds() == null
                                        ? List.of()
                                        : List.copyOf(exp.evidenceIds())));
            }
        }

        ExistingReview latestReady = findLatest(lineId, tenantId);
        if (latestReady != null
                && Objects.equals(
                        latestReady.basisComparisonId(), req.basisQuoteComparisonId().toString())
                && Objects.equals(latestReady.rankingBasis(), pref.basis())) {
            // 이미 선정에 쓴 검토판의 설명은 바꾸지 않는다.
            if (latestReady.confirmed()) {
                return new PrepareResponse(
                        latestReady.quoteComparisonId(), latestReady.versionNo());
            }
            support.requireUnselected(lineId, null);
            UUID previousId = latestReady.quoteComparisonId();
            FinalReviewResponse previous = loadDetailById(previousId, tenantId);
            Map<UUID, ExplanationPayload> saved = new LinkedHashMap<>();
            for (FinalReviewRow row : previous.rows()) {
                ExplanationPayload explanation =
                        new ExplanationPayload(row.reason(), row.reasonEvidenceIds());
                if (!ExplanationPayload.EMPTY.equals(explanation)) {
                    saved.put(row.rfqVendorId(), explanation);
                }
            }
            explanationMap
                    .entrySet()
                    .removeIf(e ->
                            e.getValue()
                                    .equals(
                                            saved.getOrDefault(
                                                    e.getKey(), ExplanationPayload.EMPTY)));
            if (explanationMap.isEmpty()) {
                return new PrepareResponse(previousId, latestReady.versionNo());
            }
            if (saved.isEmpty()) {
                UsageLink usage = findReviewUsage(tenantId, taskRunId, null);
                fillReviewExplanations(previousId, explanationMap, usage);
                return new PrepareResponse(previousId, latestReady.versionNo());
            }

            // 검토판 단위 사용 기록이므로 이전 설명을 남길 때는 대체 모델 표시도 보존한다.
            boolean carryFallback =
                    previous.isFallbackModel()
                            && saved.keySet().stream()
                                    .anyMatch(vendor -> !explanationMap.containsKey(vendor));
            UsageLink usage =
                    findReviewUsage(tenantId, taskRunId, carryFallback ? previousId : null);
            saved.putAll(explanationMap);
            UUID reviewId =
                    createReviewRows(
                            line,
                            basis,
                            pref,
                            previous.earlyDecision(),
                            null,
                            "final-review.prepare",
                            saved,
                            usage,
                            carryFallback && (usage == null || !usage.fallback()));
            return prepareResponse(reviewId);
        }

        support.requireUnselected(lineId, null);
        requireEarlyReason(basis.quoteComparisonId(), null);
        UsageLink usage = findReviewUsage(tenantId, taskRunId, null);
        return prepareResponse(
                createReviewRows(
                        line,
                        basis,
                        pref,
                        null,
                        null,
                        "final-review.prepare",
                        explanationMap,
                        usage,
                        false));
    }

    /** 대체 모델의 결과 기록은 T-21보다 늦게 올 수 있어 예약(STARTED)만 있어도 연결한다. */
    private UsageLink findReviewUsage(UUID tenantId, UUID taskRunId, UUID previousId) {
        return jdbc.sql(
                        """
                        SELECT llm_usage_id, is_fallback_model
                        FROM venfit.llm_usage
                        WHERE tenant_id = :tenant
                          AND (status = 'PASS' OR (status = 'STARTED' AND is_fallback_model))
                          AND (task_run_id = :run
                            OR (is_fallback_model AND llm_usage_id = (
                                SELECT llm_usage_id FROM venfit.quote_comparison WHERE quote_comparison_id = :previous)))
                        ORDER BY is_fallback_model DESC, (task_run_id = :run) DESC, created_at DESC, llm_usage_id DESC
                        LIMIT 1\
                        """)
                .param("tenant", tenantId)
                .param("run", taskRunId)
                .param("previous", previousId)
                .query((rs, i) ->
                        new UsageLink(
                                rs.getObject("llm_usage_id", UUID.class),
                                rs.getBoolean("is_fallback_model")))
                .optional()
                .orElse(null);
    }

    private void fillReviewExplanations(
            UUID reviewId, Map<UUID, ExplanationPayload> explanations, UsageLink usage) {
        for (Map.Entry<UUID, ExplanationPayload> e : explanations.entrySet()) {
            List<String> evidence = e.getValue().evidenceIds();
            jdbc.sql(
                            """
                            UPDATE venfit.quote_comparison_row
                            SET reason = ?, reason_evidence_ids = ?, updated_at = clock_timestamp()
                            WHERE quote_comparison_id = ? AND rfq_vendor_id = ?\
                            """)
                    .params(
                            e.getValue().text(),
                            evidence.isEmpty() ? null : evidence.toArray(String[]::new),
                            reviewId,
                            e.getKey())
                    .update();
        }
        jdbc.sql(
                        """
                        UPDATE venfit.quote_comparison
                        SET llm_usage_id = ?, fallback_ack_by = NULL, fallback_ack_at = NULL, updated_at = now()
                        WHERE quote_comparison_id = ?\
                        """)
                .params(usage == null ? null : usage.id(), reviewId)
                .update();
    }

    private PrepareResponse prepareResponse(UUID reviewId) {
        int versionNo =
                jdbc.sql(
                                "SELECT version_no FROM venfit.quote_comparison WHERE quote_comparison_id = ?")
                        .param(reviewId)
                        .query(Integer.class)
                        .single();
        return new PrepareResponse(reviewId, versionNo);
    }

    private void validateExplanationText(
            String text, RankedRow ranked, BasisComparison basis, LineInfo line) {
        if (text == null || text.isBlank()) {
            return;
        }
        BasisRow row = ranked.source();
        Set<LocalDate> allowedDates = new HashSet<>();
        addIfNotNull(allowedDates, row.expectedArrivalDate());
        addIfNotNull(allowedDates, row.deliveryDate());
        addIfNotNull(allowedDates, row.validUntil());
        addIfNotNull(allowedDates, basis.assumedOrderDate());
        addIfNotNull(allowedDates, line.requestedDeliveryDate());

        List<String> units =
                Stream.of("EA", "개(?!월)", basis.basisUom(), row.uom())
                        .filter(Objects::nonNull)
                        .map(u -> u.startsWith("개") ? u : Pattern.quote(u))
                        .distinct()
                        .toList();
        Pattern unitAfter =
                Pattern.compile("(?i)\\s*(?:" + String.join("|", units) + ")(?![A-Za-z])");

        String scrubbed = text;
        for (Pattern p : List.of(DATE_SEP, DATE_KR)) {
            Matcher m = p.matcher(scrubbed);
            StringBuilder sb = new StringBuilder();
            while (m.find()) {
                LocalDate parsed;
                try {
                    parsed =
                            LocalDate.of(
                                    Integer.parseInt(m.group(1)),
                                    Integer.parseInt(m.group(2)),
                                    Integer.parseInt(m.group(3)));
                } catch (RuntimeException e) {
                    throw new ApiException(
                            ErrorCode.VALIDATION_FAILED,
                            "추천 사유의 날짜 형식이 올바르지 않습니다.",
                            List.of("text"));
                }
                if (!allowedDates.contains(parsed)) {
                    throw new ApiException(
                            ErrorCode.VALIDATION_FAILED,
                            "추천 사유의 날짜가 비교표 값과 일치하지 않습니다.",
                            List.of("text"));
                }
                m.appendReplacement(sb, " ");
            }
            m.appendTail(sb);
            scrubbed = sb.toString();
        }

        scrubbed = eraseCode(scrubbed, row.vendorQuoteNo());
        scrubbed = eraseCode(scrubbed, line.erpItemCode());
        // 규격(φ6, 120mm)은 요청 품목에 적힌 그대로일 때만 숫자 대조에서 뺀다.
        for (String word :
                (line.itemName() + " " + support.toJson(line.specs()))
                        .split("[\\s,()\\[\\]{}\":]+")) {
            if (word.matches(".*\\d.*") && !word.matches("[\\d.]+")) {
                scrubbed = scrubbed.replace(word, " ");
            }
        }

        // 금액이 아닌 숫자는 무엇인지 알 수 있게 단위가 붙어야 한다. 수량 2와 같다고 "2만 원"이나 "최종 금액 2"가 통과하면 안 된다.
        Matcher nm = TEXT_NUMBER.matcher(scrubbed);
        while (nm.find()) {
            BigDecimal val = new BigDecimal(nm.group().replace(",", ""));
            String after = scrubbed.substring(nm.end());
            boolean amount =
                    same(val, row.finalAmount(), row.unitPrice())
                            && !NOT_WON_AFTER.matcher(after).lookingAt()
                            && !NOT_WON_BEFORE.matcher(scrubbed.substring(0, nm.start())).find();
            boolean quantity =
                    same(val, basis.basisQty(), row.quotedQty(), row.moq())
                            && unitAfter.matcher(after).lookingAt();
            boolean days =
                    row.leadTimeDays() != null
                            && same(val, BigDecimal.valueOf(row.leadTimeDays()))
                            && DAYS_AFTER.matcher(after).lookingAt();
            boolean rank =
                    ranked.rank() != null
                            && same(val, BigDecimal.valueOf(ranked.rank()))
                            && RANK_AFTER.matcher(after).lookingAt();
            if (!amount && !quantity && !days && !rank) {
                throw new ApiException(
                        ErrorCode.VALIDATION_FAILED,
                        "추천 사유의 수치가 비교표 값과 일치하지 않습니다. 금액은 원 단위 숫자로, 수량·납기·순위는 단위를 붙여 적어 주세요.",
                        List.of("text"));
            }
        }
    }

    /** 숫자로만 된 번호는 더 긴 숫자의 일부이면 두어 금액이 깨지지 않게 한다. */
    private static String eraseCode(String text, String code) {
        if (code == null || code.isBlank()) {
            return text;
        }
        if (!code.matches("\\d+")) {
            return text.replace(code, " ");
        }
        return WRITTEN_NUMBER
                .matcher(text)
                .replaceAll(m -> m.group().equals(code) ? " " : m.group());
    }

    private static boolean same(BigDecimal value, BigDecimal... allowed) {
        return Stream.of(allowed).anyMatch(a -> a != null && a.compareTo(value) == 0);
    }

    private static <T> void addIfNotNull(java.util.Collection<T> col, T value) {
        if (value != null) {
            col.add(value);
        }
    }

    /** 회신 기한 전인데 아직 견적을 받지 못한 업체가 있으면 담당자가 적은 조기 진행 사유가 있어야 한다. U-050을 거치지 않은 업체는 견적요청의 기한으로 본다. */
    private void requireEarlyReason(UUID basisComparisonId, String earlyReason) {
        int unrepliedBeforeDeadline =
                jdbc.sql(
                                """
                                SELECT count(*)
                                FROM venfit.quote_comparison_row qcr
                                JOIN venfit.rfq_vendor v ON v.rfq_vendor_id = qcr.rfq_vendor_id
                                JOIN venfit.rfq r ON r.rfq_id = v.rfq_id
                                WHERE qcr.quote_comparison_id = ?
                                  AND (qcr.inclusion = 'NO_REPLY' OR qcr.inclusion_reason = ?)
                                  AND CASE WHEN\s\
                                """
                                        + RfqTargets.CONFIRMED
                                        + """
                                        THEN v.reply_deadline ELSE r.reply_deadline END > now()\
                                        """)
                        .params(basisComparisonId, QuoteComparisons.REPLIED_WITHOUT_QUOTE)
                        .query(Integer.class)
                        .single();
        if (unrepliedBeforeDeadline > 0 && earlyReason == null) {
            throw new ApiException(
                    ErrorCode.REASON_REQUIRED, "회신 기한 전 견적을 받지 못한 업체가 있어 조기 진행 사유가 필요합니다.");
        }
    }

    BasisComparison validateBasisAndPreconditions(
            UUID lineId,
            UUID tenantId,
            UUID basisComparisonId,
            String earlyReason,
            boolean checkEarlyDecision) {
        BasisComparison basis =
                jdbc.sql(
                                """
                                SELECT quote_comparison_id, version_no, basis_qty, basis_uom,
                                       assumed_order_date, calendar_key
                                FROM venfit.quote_comparison
                                WHERE quote_comparison_id = ? AND purchase_request_line_id = ? AND tenant_id = ? AND kind = 'COMPARISON'\
                                """)
                        .params(basisComparisonId, lineId, tenantId)
                        .query((rs, i) ->
                                new BasisComparison(
                                        rs.getObject("quote_comparison_id", UUID.class),
                                        rs.getInt("version_no"),
                                        rs.getBigDecimal("basis_qty"),
                                        rs.getString("basis_uom"),
                                        rs.getObject("assumed_order_date", LocalDate.class),
                                        rs.getString("calendar_key")))
                        .optional()
                        .orElseThrow(
                                () -> new ApiException(ErrorCode.NOT_FOUND, "기준 비교표를 찾을 수 없습니다."));

        comparisons.requireLatest(lineId, basisComparisonId);

        int negotiating =
                jdbc.sql(
                                """
                                SELECT count(*)
                                FROM venfit.rfq_vendor rv
                                JOIN venfit.rfq r ON r.rfq_id = rv.rfq_id
                                WHERE r.purchase_request_line_id = ? AND r.tenant_id = ? AND rv.status = 'NEGOTIATING'\
                                """)
                        .params(lineId, tenantId)
                        .query(Integer.class)
                        .single();
        if (negotiating > 0) {
            throw new ApiException(
                    ErrorCode.NEGOTIATION_NOT_CLOSED, "협상이 진행 중인 업체가 있어 최종 검토판을 만들 수 없습니다.");
        }

        if (checkEarlyDecision) {
            requireEarlyReason(basisComparisonId, earlyReason);
        }
        return basis;
    }

    /** 담당자의 최근 확정 선정 중 최저가·최단 납기 동일 업체를 제외한 10건으로 선호를 판정한다. */
    Preference computePreference(UUID tenantId, String buyerEmpNo) {
        if (buyerEmpNo == null || buyerEmpNo.isBlank()) {
            return new Preference("BASE", "담당자 선정 이력이 없어 기본 순위를 적용했습니다.");
        }
        List<ConfirmedPick> history =
                jdbc.sql(
                                """
                                SELECT quote_comparison_id, selected_rfq_vendor_id
                                FROM venfit.quote_comparison
                                WHERE tenant_id = ? AND kind = 'FINAL_REVIEW' AND status = 'CONFIRMED' AND selected_by = ?
                                ORDER BY selected_at DESC, quote_comparison_id DESC\
                                """)
                        .params(tenantId, buyerEmpNo)
                        .query((rs, i) ->
                                new ConfirmedPick(
                                        rs.getObject("quote_comparison_id", UUID.class),
                                        rs.getObject("selected_rfq_vendor_id", UUID.class)))
                        .list();

        int validCount = 0;
        int priceCount = 0;
        int leadTimeCount = 0;

        for (ConfirmedPick pick : history) {
            if (validCount >= 10) {
                break;
            }
            List<HistoryRow> rows =
                    jdbc.sql(
                                    """
                                    SELECT rfq_vendor_id, final_amount, expected_arrival_date
                                    FROM venfit.quote_comparison_row
                                    WHERE quote_comparison_id = ?
                                      AND inclusion = 'INCLUDED'
                                      AND COALESCE(meets_required, true) = true
                                      AND final_amount IS NOT NULL
                                      AND expected_arrival_date IS NOT NULL\
                                    """)
                            .param(pick.comparisonId())
                            .query((rs, i) ->
                                    new HistoryRow(
                                            rs.getObject("rfq_vendor_id", UUID.class),
                                            rs.getBigDecimal("final_amount"),
                                            rs.getObject("expected_arrival_date", LocalDate.class)))
                            .list();
            if (rows.size() < 2) {
                continue;
            }
            BigDecimal minAmount =
                    rows.stream()
                            .map(HistoryRow::finalAmount)
                            .min(BigDecimal::compareTo)
                            .orElseThrow();
            LocalDate minDate =
                    rows.stream()
                            .map(HistoryRow::expectedArrivalDate)
                            .min(LocalDate::compareTo)
                            .orElseThrow();
            boolean sameVendor =
                    rows.stream()
                            .anyMatch(r ->
                                    r.finalAmount().compareTo(minAmount) == 0
                                            && r.expectedArrivalDate().equals(minDate));
            if (sameVendor) {
                continue;
            }
            HistoryRow selected =
                    rows.stream()
                            .filter(r -> r.rfqVendorId().equals(pick.selectedRfqVendorId()))
                            .findFirst()
                            .orElse(null);
            if (selected == null) {
                continue;
            }
            validCount++;
            if (selected.finalAmount().compareTo(minAmount) == 0) {
                priceCount++;
            } else if (selected.expectedArrivalDate().equals(minDate)) {
                leadTimeCount++;
            }
        }

        if (validCount < 10) {
            return new Preference(
                    "BASE", "최근 유효 선정 이력이 " + validCount + "건(10건 미만)으로 기본 순위를 적용했습니다.");
        }
        if (priceCount >= 7) {
            return new Preference(
                    "PRICE_FIRST", "최근 유효 선정 10건 중 최저가 선택 " + priceCount + "건으로 가격 우선 순위를 적용했습니다.");
        }
        if (leadTimeCount >= 7) {
            return new Preference(
                    "LEAD_TIME_FIRST",
                    "최근 유효 선정 10건 중 최단 납기 선택 " + leadTimeCount + "건으로 납기 우선 순위를 적용했습니다.");
        }
        return new Preference(
                "BASE",
                "최근 유효 선정 10건 중 최저가 "
                        + priceCount
                        + "건·최단 납기 "
                        + leadTimeCount
                        + "건으로 기본 순위를 적용했습니다.");
    }

    private UUID createReviewRows(
            LineInfo line,
            BasisComparison basis,
            Preference pref,
            Object earlyDecision,
            String idempotencyKey,
            String actor,
            Map<UUID, ExplanationPayload> explanations,
            UsageLink usage,
            boolean legacyFallback) {
        UUID tenantId = support.tenantId();
        List<BasisRow> basisRows = loadBasisRows(basis.quoteComparisonId());
        List<RankedRow> ranked = rankRows(basisRows, basis, pref.basis(), explanations);
        // 설명이 없는 판에 대체 모델 표시를 켜면 담당자가 읽지 않은 첫 설명까지 재확인한 것이 된다.
        boolean explained =
                explanations.values().stream().anyMatch(e -> !ExplanationPayload.EMPTY.equals(e));

        jdbc.sql(
                        """
                        UPDATE venfit.quote_comparison
                        SET status = 'SUPERSEDED', updated_at = clock_timestamp()
                        WHERE purchase_request_line_id = ? AND tenant_id = ? AND kind = 'FINAL_REVIEW' AND status = 'READY'\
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

        Map<String, Object> rankingBasisJson = new LinkedHashMap<>();
        rankingBasisJson.put("basis", pref.basis());
        rankingBasisJson.put("reason", pref.reason());
        rankingBasisJson.put("basisQuoteComparisonId", basis.quoteComparisonId().toString());
        if (idempotencyKey != null) {
            rankingBasisJson.put("idempotencyKey", idempotencyKey);
        }

        if (legacyFallback) {
            rankingBasisJson.put("isFallbackModel", true);
        }

        UUID reviewId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.quote_comparison (
                                    tenant_id, purchase_request_line_id, version_no, kind,
                                    basis_qty, basis_uom, assumed_order_date, calendar_key, status,
                                    ranking_basis, early_decision, llm_usage_id, requested_by, created_at, updated_at
                                ) VALUES (?, ?, ?, 'FINAL_REVIEW', ?, ?, ?, ?, 'READY', ?::jsonb, ?::jsonb, ?, ?, clock_timestamp(), clock_timestamp())
                                RETURNING quote_comparison_id\
                                """)
                        .params(
                                tenantId,
                                line.lineId(),
                                nextVersion,
                                basis.basisQty(),
                                basis.basisUom(),
                                basis.assumedOrderDate(),
                                basis.calendarKey(),
                                support.toJson(rankingBasisJson),
                                support.toJson(earlyDecision),
                                explained && usage != null ? usage.id() : null,
                                actor)
                        .query(UUID.class)
                        .single();

        for (RankedRow r : ranked) {
            BasisRow src = r.source();
            jdbc.sql(
                            """
                            INSERT INTO venfit.quote_comparison_row (
                                tenant_id, quote_comparison_id, rfq_vendor_id, quote_id,
                                inclusion, inclusion_reason, final_amount, unit_price,
                                lead_time_kind, expected_arrival_date, arrival_basis, meets_requested_date,
                                meets_required, rank, reason, reason_evidence_ids
                            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?)\
                            """)
                    .params(
                            tenantId,
                            reviewId,
                            src.rfqVendorId(),
                            src.quoteId(),
                            src.inclusion(),
                            src.inclusionReason(),
                            src.finalAmount(),
                            src.unitPrice(),
                            src.leadTimeKind(),
                            src.expectedArrivalDate(),
                            src.arrivalBasisJson(),
                            src.meetsRequestedDate(),
                            r.meetsRequired(),
                            r.rank(),
                            r.reason(),
                            (r.evidenceIds() == null || r.evidenceIds().isEmpty())
                                    ? null
                                    : r.evidenceIds().toArray(String[]::new))
                    .update();
        }
        return reviewId;
    }

    List<BasisRow> loadBasisRows(UUID basisComparisonId) {
        return jdbc.sql(
                        """
                        SELECT r.rfq_vendor_id, rv.vendor_id, r.quote_id,
                               r.inclusion, r.inclusion_reason, r.final_amount, r.unit_price,
                               r.lead_time_kind, r.expected_arrival_date, r.arrival_basis::text AS arrival_basis,
                               r.meets_requested_date,
                               q.item_match::text AS item_match, q.quoted_qty, q.uom,
                               q.delivery_date, q.lead_time_days, q.moq, q.valid_until, q.vendor_quote_no
                        FROM venfit.quote_comparison_row r
                        JOIN venfit.rfq_vendor rv ON rv.rfq_vendor_id = r.rfq_vendor_id
                        LEFT JOIN venfit.quote q ON q.quote_id = r.quote_id
                        WHERE r.quote_comparison_id = ?
                        ORDER BY rv.selected_at ASC, r.rfq_vendor_id ASC\
                        """)
                .param(basisComparisonId)
                .query((rs, i) ->
                        new BasisRow(
                                rs.getObject("rfq_vendor_id", UUID.class),
                                rs.getLong("vendor_id"),
                                rs.getObject("quote_id", UUID.class),
                                rs.getString("inclusion"),
                                rs.getString("inclusion_reason"),
                                rs.getBigDecimal("final_amount"),
                                rs.getBigDecimal("unit_price"),
                                rs.getString("lead_time_kind"),
                                rs.getObject("expected_arrival_date", LocalDate.class),
                                rs.getString("arrival_basis"),
                                rs.getObject("meets_requested_date", Boolean.class),
                                support.parseMap(rs.getString("item_match")),
                                rs.getBigDecimal("quoted_qty"),
                                rs.getString("uom"),
                                rs.getObject("delivery_date", LocalDate.class),
                                rs.getObject("lead_time_days", Integer.class),
                                rs.getBigDecimal("moq"),
                                rs.getObject("valid_until", LocalDate.class),
                                rs.getString("vendor_quote_no")))
                .list();
    }

    List<RankedRow> rankRows(
            List<BasisRow> rows,
            BasisComparison basis,
            String rankingBasis,
            Map<UUID, ExplanationPayload> explanations) {
        List<BasisRow> eligible = new ArrayList<>();
        List<BasisRow> ineligible = new ArrayList<>();
        for (BasisRow row : rows) {
            boolean itemOk =
                    row.itemMatch() != null && Boolean.TRUE.equals(row.itemMatch().get("matched"));
            boolean qtyOk =
                    Quotes.isQtyUomMatch(
                            row.quotedQty(), row.uom(), basis.basisQty(), basis.basisUom());
            boolean meetsRequired =
                    "INCLUDED".equals(row.inclusion())
                            && itemOk
                            && qtyOk
                            && row.finalAmount() != null
                            && row.expectedArrivalDate() != null;
            if (meetsRequired) {
                eligible.add(row);
            } else {
                ineligible.add(row);
            }
        }

        Comparator<BasisRow> byOnTime =
                Comparator.comparing((BasisRow r) -> !Boolean.TRUE.equals(r.meetsRequestedDate()));
        Comparator<BasisRow> byPrice = Comparator.comparing(BasisRow::finalAmount);
        Comparator<BasisRow> byArrival = Comparator.comparing(BasisRow::expectedArrivalDate);
        Comparator<BasisRow> comparator =
                "LEAD_TIME_FIRST".equals(rankingBasis)
                        ? byOnTime.thenComparing(byArrival).thenComparing(byPrice)
                        : byOnTime.thenComparing(byPrice).thenComparing(byArrival);
        eligible.sort(comparator);

        List<RankedRow> result = new ArrayList<>(rows.size());
        int prevRank = 0;
        BasisRow prev = null;
        for (int i = 0; i < eligible.size(); i++) {
            BasisRow cur = eligible.get(i);
            int rank;
            if (prev != null && isTie(prev, cur)) {
                rank = prevRank;
            } else {
                rank = i + 1;
                prevRank = rank;
            }
            prev = cur;
            ExplanationPayload exp = explanations.get(cur.rfqVendorId());
            result.add(
                    new RankedRow(
                            cur,
                            true,
                            rank,
                            exp == null ? null : exp.text(),
                            exp == null ? List.of() : exp.evidenceIds()));
        }
        for (BasisRow cur : ineligible) {
            ExplanationPayload exp = explanations.get(cur.rfqVendorId());
            result.add(
                    new RankedRow(
                            cur,
                            false,
                            null,
                            exp == null ? null : exp.text(),
                            exp == null ? List.of() : exp.evidenceIds()));
        }
        return result;
    }

    private static boolean isTie(BasisRow a, BasisRow b) {
        return Objects.equals(
                        Boolean.TRUE.equals(a.meetsRequestedDate()),
                        Boolean.TRUE.equals(b.meetsRequestedDate()))
                && a.finalAmount().compareTo(b.finalAmount()) == 0
                && a.expectedArrivalDate().equals(b.expectedArrivalDate());
    }

    FinalReviewResponse loadDetailById(UUID quoteComparisonId, UUID tenantId) {
        ReviewHeader header =
                jdbc.sql(
                                """
                                SELECT quote_comparison_id, version_no, status,
                                       ranking_basis::text AS ranking_basis,
                                       fallback_ack_at,
                                       (SELECT u.is_fallback_model FROM venfit.llm_usage u WHERE u.llm_usage_id = quote_comparison.llm_usage_id) AS llm_fallback,
                                       early_decision::text AS early_decision,
                                       basis_qty, basis_uom,
                                       selected_rfq_vendor_id, selected_quote_id, selection_reason, selected_by, selected_at
                                FROM venfit.quote_comparison
                                WHERE quote_comparison_id = ? AND tenant_id = ? AND kind = 'FINAL_REVIEW'\
                                """)
                        .params(quoteComparisonId, tenantId)
                        .query((rs, i) -> {
                            Map<String, Object> rb =
                                    support.parseMap(rs.getString("ranking_basis"));
                            UUID selVendor = rs.getObject("selected_rfq_vendor_id", UUID.class);
                            Selection sel =
                                    selVendor == null
                                            ? null
                                            : new Selection(
                                                    selVendor,
                                                    rs.getObject("selected_quote_id", UUID.class),
                                                    rs.getString("selection_reason"),
                                                    rs.getString("selected_by"),
                                                    rs.getObject(
                                                            "selected_at", OffsetDateTime.class));
                            return new ReviewHeader(
                                    rs.getObject("quote_comparison_id", UUID.class),
                                    rs.getInt("version_no"),
                                    rs.getString("status"),
                                    rb.get("basis") == null ? "BASE" : rb.get("basis").toString(),
                                    rb.get("reason") == null ? null : rb.get("reason").toString(),
                                    rs.getBoolean("llm_fallback")
                                            || Boolean.TRUE.equals(rb.get("isFallbackModel")),
                                    rs.getObject("fallback_ack_at", OffsetDateTime.class),
                                    support.parseAny(rs.getString("early_decision")),
                                    rs.getBigDecimal("basis_qty"),
                                    rs.getString("basis_uom"),
                                    sel);
                        })
                        .optional()
                        .orElseThrow(
                                () -> new ApiException(ErrorCode.NOT_FOUND, "최종 검토판을 찾을 수 없습니다."));

        List<FinalReviewRow> rows =
                jdbc.sql(
                                """
                                SELECT r.quote_comparison_row_id, r.rfq_vendor_id, rv.vendor_id,
                                       COALESCE(v.vendor_name, rv.vendor_id::text) AS vendor_name,
                                       r.quote_id, r.inclusion, r.inclusion_reason,
                                       r.final_amount, r.unit_price, r.expected_arrival_date,
                                       r.meets_requested_date, r.meets_required, r.rank,
                                       r.reason, r.reason_evidence_ids
                                FROM venfit.quote_comparison_row r
                                JOIN venfit.rfq_vendor rv ON rv.rfq_vendor_id = r.rfq_vendor_id
                                LEFT JOIN common_mirror.vendor v ON v.vendor_id = rv.vendor_id
                                WHERE r.quote_comparison_id = ?
                                ORDER BY r.rank ASC NULLS LAST, rv.selected_at ASC, r.rfq_vendor_id ASC\
                                """)
                        .param(quoteComparisonId)
                        .query((rs, i) ->
                                new FinalReviewRow(
                                        rs.getObject("quote_comparison_row_id", UUID.class),
                                        rs.getObject("rfq_vendor_id", UUID.class),
                                        rs.getLong("vendor_id"),
                                        rs.getString("vendor_name"),
                                        rs.getObject("quote_id", UUID.class),
                                        rs.getString("inclusion"),
                                        rs.getString("inclusion_reason"),
                                        QuoteSupport.money(rs.getBigDecimal("final_amount")),
                                        QuoteSupport.money(rs.getBigDecimal("unit_price")),
                                        rs.getObject("expected_arrival_date", LocalDate.class),
                                        rs.getObject("meets_requested_date", Boolean.class),
                                        rs.getObject("meets_required", Boolean.class),
                                        rs.getObject("rank", Integer.class),
                                        rs.getString("reason"),
                                        QuoteSupport.textArray(rs, "reason_evidence_ids")))
                        .list();

        return new FinalReviewResponse(
                header.quoteComparisonId(),
                header.versionNo(),
                header.status(),
                header.rankingBasis(),
                header.rankingBasisReason(),
                header.isFallbackModel(),
                header.fallbackAckAt(),
                header.earlyDecision(),
                QuoteSupport.qty(header.basisQty()),
                header.basisUom(),
                header.selection(),
                rows);
    }

    ExistingReview findByIdempotencyKey(UUID lineId, UUID tenantId, String key) {
        return jdbc.sql(
                        """
                        SELECT quote_comparison_id, version_no, status,
                               ranking_basis->>'basis' AS basis,
                               ranking_basis->>'basisQuoteComparisonId' AS basis_id,
                               early_decision->>'reason' AS early_reason
                        FROM venfit.quote_comparison
                        WHERE purchase_request_line_id = ? AND tenant_id = ? AND kind = 'FINAL_REVIEW'
                          AND ranking_basis->>'idempotencyKey' = ?
                        LIMIT 1\
                        """)
                .params(lineId, tenantId, key)
                .query((rs, i) ->
                        new ExistingReview(
                                rs.getObject("quote_comparison_id", UUID.class),
                                rs.getInt("version_no"),
                                rs.getString("basis"),
                                rs.getString("basis_id"),
                                rs.getString("early_reason"),
                                "CONFIRMED".equals(rs.getString("status"))))
                .optional()
                .orElse(null);
    }

    /** 지금 쓰는 검토판. 선정이 끝난 판(CONFIRMED)도 포함한다. */
    ExistingReview findLatest(UUID lineId, UUID tenantId) {
        return jdbc.sql(
                        """
                        SELECT quote_comparison_id, version_no, status,
                               ranking_basis->>'basis' AS basis,
                               ranking_basis->>'basisQuoteComparisonId' AS basis_id,
                               early_decision->>'reason' AS early_reason
                        FROM venfit.quote_comparison
                        WHERE purchase_request_line_id = ? AND tenant_id = ? AND kind = 'FINAL_REVIEW' AND status IN ('READY', 'CONFIRMED')
                        ORDER BY version_no DESC
                        LIMIT 1\
                        """)
                .params(lineId, tenantId)
                .query((rs, i) ->
                        new ExistingReview(
                                rs.getObject("quote_comparison_id", UUID.class),
                                rs.getInt("version_no"),
                                rs.getString("basis"),
                                rs.getString("basis_id"),
                                rs.getString("early_reason"),
                                "CONFIRMED".equals(rs.getString("status"))))
                .optional()
                .orElse(null);
    }

    private static String normalizeReason(EarlyDecisionInput input) {
        if (input == null || input.reason() == null || input.reason().isBlank()) {
            return null;
        }
        return input.reason().trim();
    }

    public record EarlyDecisionInput(String reason) {}

    public record FinalReviewRequest(
            UUID basisQuoteComparisonId, EarlyDecisionInput earlyDecision) {}

    public record ExplanationInput(UUID rfqVendorId, String text, List<String> evidenceIds) {}

    public record PrepareRequest(
            UUID basisQuoteComparisonId, List<ExplanationInput> explanations) {}

    public record PrepareResponse(UUID quoteComparisonId, int versionNo) {}

    public record Selection(
            UUID rfqVendorId,
            UUID quoteId,
            String reason,
            String selectedBy,
            OffsetDateTime selectedAt) {}

    public record FinalReviewSummary(
            UUID quoteComparisonId,
            int versionNo,
            String rankingBasis,
            String status,
            OffsetDateTime createdAt) {}

    public record FallbackAcked(
            UUID quoteComparisonId, String fallbackAckBy, OffsetDateTime fallbackAckAt) {}

    public record FinalReviewResponse(
            UUID quoteComparisonId,
            int versionNo,
            String status,
            String rankingBasis,
            String rankingBasisReason,
            boolean isFallbackModel,
            OffsetDateTime fallbackAckAt,
            Object earlyDecision,
            String basisQty,
            String basisUom,
            Selection selection,
            List<FinalReviewRow> rows) {}

    public record FinalReviewRow(
            UUID quoteComparisonRowId,
            UUID rfqVendorId,
            long vendorId,
            String vendorName,
            UUID quoteId,
            String inclusion,
            String inclusionReason,
            String finalAmount,
            String unitPrice,
            LocalDate expectedArrivalDate,
            Boolean meetsRequestedDate,
            Boolean meetsRequired,
            Integer rank,
            String reason,
            List<String> reasonEvidenceIds) {}

    record BasisComparison(
            UUID quoteComparisonId,
            int versionNo,
            BigDecimal basisQty,
            String basisUom,
            LocalDate assumedOrderDate,
            String calendarKey) {}

    record Preference(String basis, String reason) {}

    record ExistingReview(
            UUID quoteComparisonId,
            int versionNo,
            String rankingBasis,
            String basisComparisonId,
            String earlyReason,
            boolean confirmed) {}

    record ExplanationPayload(String text, List<String> evidenceIds) {
        static final ExplanationPayload EMPTY = new ExplanationPayload(null, List.of());

        ExplanationPayload {
            text = text == null || text.isBlank() ? null : text;
        }
    }

    private record UsageLink(UUID id, boolean fallback) {}

    record BasisRow(
            UUID rfqVendorId,
            long vendorId,
            UUID quoteId,
            String inclusion,
            String inclusionReason,
            BigDecimal finalAmount,
            BigDecimal unitPrice,
            String leadTimeKind,
            LocalDate expectedArrivalDate,
            String arrivalBasisJson,
            Boolean meetsRequestedDate,
            Map<String, Object> itemMatch,
            BigDecimal quotedQty,
            String uom,
            LocalDate deliveryDate,
            Integer leadTimeDays,
            BigDecimal moq,
            LocalDate validUntil,
            String vendorQuoteNo) {}

    record RankedRow(
            BasisRow source,
            boolean meetsRequired,
            Integer rank,
            String reason,
            List<String> evidenceIds) {}

    private record ConfirmedPick(UUID comparisonId, UUID selectedRfqVendorId) {}

    private record HistoryRow(
            UUID rfqVendorId, BigDecimal finalAmount, LocalDate expectedArrivalDate) {}

    private record ReviewHeader(
            UUID quoteComparisonId,
            int versionNo,
            String status,
            String rankingBasis,
            String rankingBasisReason,
            boolean isFallbackModel,
            OffsetDateTime fallbackAckAt,
            Object earlyDecision,
            BigDecimal basisQty,
            String basisUom,
            Selection selection) {}
}
