package com.venfit.backend.handoff;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.erpclient.ErpClient;
import com.venfit.backend.handoff.HandoffSupport.LineInfo;
import com.venfit.backend.quote.QuoteComparisons;
import com.venfit.backend.rfq.RfqLines;
import com.venfit.backend.rfq.RfqSuppliers;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

/** ERP 전송 묶음 초안 준비(T-22) 및 대상 조회(U-095). 어댑터 호출은 트랜잭션 밖에서 수행한다. */
@Service
public class TransferDrafts {

    private final JdbcClient jdbc;
    private final Access access;
    private final ErpClient erp;
    private final RfqSuppliers suppliers;
    private final HandoffSupport support;
    private final TransactionTemplate tx;
    private final TransactionTemplate readTx;

    TransferDrafts(
            JdbcClient jdbc,
            Access access,
            ErpClient erp,
            RfqSuppliers suppliers,
            HandoffSupport support,
            PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.access = access;
        this.erp = erp;
        this.suppliers = suppliers;
        this.support = support;
        this.tx = new TransactionTemplate(txManager);
        this.readTx = new TransactionTemplate(txManager);
        this.readTx.setReadOnly(true);
    }

    /** T-22: 업체별 최신 유효 견적 1건씩으로 ERP 전송 묶음 초안을 준비한다. */
    public TransferDraftResponse prepareForTool(ToolRun run, UUID lineId, UUID headerLineId) {
        RfqLines.requireSameLine(headerLineId, lineId);
        UUID tenantId = support.tenantId();

        // 1단계: DB 조회(트랜잭션 밖에서 A-05를 부르기 전에 필요한 정보만 읽는다).
        PreparedInput input = tx.execute(s -> loadInput(lineId, tenantId));

        // 2단계: A-05 거래처 등록 상태 확인(트랜잭션 밖) 및 페이로드 생성(U-129와 공통).
        String readToken = access.erpToken(run);
        BuiltPayload built =
                buildPayload(
                        input.line(),
                        input.vendors(),
                        input.buyerExcluded(),
                        Map.of(),
                        Map.of(),
                        readToken);

        // 3단계: 품목행을 잠그고 draft/draft_version 저장.
        SavedDraft saved =
                tx.execute(s ->
                        saveDraft(
                                lineId,
                                tenantId,
                                input,
                                built.content(),
                                built.payloadHash(),
                                built.excludedJson()));
        return new TransferDraftResponse(
                saved.draftId(),
                saved.versionNo(),
                saved.payloadHash(),
                built.targets(),
                built.excluded());
    }

    /** U-129: 담당자가 제외 업체를 수정하거나 정정 새 판을 만든다. */
    public TransferDraftResponse patchForBuyer(
            UUID draftId, String ifMatch, PatchDraftRequest req) {
        CurrentUser buyer = support.requireBuyer();
        String expectedHash = stripQuotes(ifMatch);
        if (expectedHash.isBlank()) {
            throw new ApiException(ErrorCode.VERSION_MISMATCH, "If-Match 해시가 비어 있습니다.");
        }
        if (req == null || req.excluded() == null) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "excluded 목록이 필요합니다.");
        }
        Map<UUID, String> buyerExcluded = new LinkedHashMap<>();
        for (BuyerExclusion item : req.excluded()) {
            if (item == null || item.rfqVendorId() == null) {
                throw new ApiException(ErrorCode.VALIDATION_FAILED, "제외 대상 업체 ID가 누락되었습니다.");
            }
            if (item.reason() == null || item.reason().isBlank()) {
                throw new ApiException(ErrorCode.REASON_REQUIRED, "제외 사유가 필요합니다.");
            }
            if (buyerExcluded.putIfAbsent(item.rfqVendorId(), item.reason().trim()) != null) {
                throw new ApiException(ErrorCode.VALIDATION_FAILED, "같은 업체가 중복 지정되었습니다.");
            }
        }

        UUID tenantId = support.tenantId();
        PatchInput input =
                tx.execute(s ->
                        loadPatchInput(
                                draftId, tenantId, buyer.empNo(), expectedHash, buyerExcluded));
        // 유지하기로 한 견적(U-066)은 담당자가 그 사유로 뺀 것과 같다.
        for (VendorCandidate v : input.vendors()) {
            String kept = keptReason(input.line().lineId(), v);
            if (kept != null) {
                buyerExcluded.putIfAbsent(v.rfqVendorId(), kept);
            }
        }

        String readToken = access.erpToken(false);
        BuiltPayload built =
                buildPayload(
                        input.line(),
                        input.vendors(),
                        buyerExcluded,
                        input.latestReceipts(),
                        input.lastReceived(),
                        readToken);

        SavedDraft saved =
                tx.execute(s ->
                        savePatchedDraft(
                                draftId,
                                input.line(),
                                tenantId,
                                buyer.empNo(),
                                expectedHash,
                                input.readVersionNo(),
                                input.readStatus(),
                                built.content(),
                                built.payloadHash(),
                                built.excludedJson(),
                                built.filledReceipts(),
                                input.lastReceived().values()));
        return new TransferDraftResponse(
                saved.draftId(),
                saved.versionNo(),
                saved.payloadHash(),
                built.targets(),
                built.excluded());
    }

    /** U-130: 선정 완료 뒤 거래처 등록이 확인된 업체만 담아 추가 전송 묶음을 만든다. */
    public TransferDraftResponse createAdditionalForBuyer(
            UUID lineId, String key, CreateAdditionalDraftRequest req) {
        CurrentUser buyer = support.requireBuyer();
        if (req == null || req.rfqVendorIds() == null || req.rfqVendorIds().isEmpty()) {
            throw new ApiException(ErrorCode.NO_TARGET_SELECTED, "추가 전송할 업체를 선택해야 합니다.");
        }
        Set<UUID> seen = new HashSet<>();
        for (UUID id : req.rfqVendorIds()) {
            if (id == null || !seen.add(id)) {
                throw new ApiException(ErrorCode.VALIDATION_FAILED, "업체 목록이 올바르지 않거나 중복되었습니다.");
            }
        }

        String reqHash =
                support.canonicalHash(
                        Map.of(
                                "lineId", lineId.toString(),
                                "rfqVendorIds",
                                        req.rfqVendorIds().stream()
                                                .map(UUID::toString)
                                                .sorted()
                                                .toList()));
        UUID tenantId = support.tenantId();

        // 1단계: 멱등 확인 및 DB 사전 검증(저장 없음).
        AdditionalInput input =
                tx.execute(s ->
                        loadAdditionalInput(
                                lineId,
                                tenantId,
                                buyer.empNo(),
                                key,
                                reqHash,
                                req.rfqVendorIds(),
                                false));
        if (input.replay() != null) {
            return input.replay();
        }

        // 2단계: A-05 거래처 등록 확인 및 사전 적합성 배치 확인(트랜잭션 밖).
        String readToken = access.erpToken(false);
        Map<UUID, String> resolvedCodes = new LinkedHashMap<>();
        Map<UUID, String> lookupNumbers = new LinkedHashMap<>();
        List<ErpClient.PreflightQuote> preflightQuotes = new ArrayList<>();
        for (VendorCandidate v : input.selectedVendors()) {
            UUID vendorRef = v.rfqVendorId();
            String bizNo = null;
            if (!StringUtils.hasText(v.supplierCode())) {
                bizNo = suppliers.bizNo(vendorRef);
                if (!StringUtils.hasText(bizNo)) {
                    throw unregisteredSupplier();
                }
            }
            ErpClient.Supplier supplier = checkSupplier(readToken, v.supplierCode(), bizNo);
            if (supplier == null || !supplier.registered()) {
                throw unregisteredSupplier();
            }
            String resolvedCode =
                    StringUtils.hasText(supplier.supplierCode())
                            ? supplier.supplierCode()
                            : v.supplierCode();
            if (bizNo != null) {
                if (!StringUtils.hasText(resolvedCode)) {
                    throw new ApiException(ErrorCode.ERP_UNAVAILABLE, "ERP 거래처 코드를 확인하지 못했습니다.");
                }
                if (!suppliers.belongsToVendor(bizNo, v.vendorId())) {
                    tx.executeWithoutResult(s -> suppliers.register(vendorRef, resolvedCode, null));
                    throw unregisteredSupplier();
                }
                lookupNumbers.put(vendorRef, bizNo);
            }
            resolvedCodes.put(vendorRef, resolvedCode);
            preflightQuotes.add(preflightQuote(input.line(), v, resolvedCode));
        }
        Map<String, ErpClient.PreflightResult> preflightBySupplier =
                preflight(readToken, input.line().erpPrNo(), preflightQuotes);

        List<Map<String, Object>> payloadQuotes = new ArrayList<>();
        List<TargetItem> targets = new ArrayList<>();
        for (VendorCandidate v : input.selectedVendors()) {
            String resolvedCode = resolvedCodes.get(v.rfqVendorId());
            ErpClient.PreflightResult check = preflightBySupplier.get(resolvedCode);
            if (!check.eligible()) {
                String reason =
                        (check.reason() == null || check.reason().isBlank())
                                ? "ERP_NOT_READY"
                                : check.reason();
                throw new ApiException(
                        ErrorCode.ERP_NOT_READY, "ERP 전송 사전 조건이 충족되지 않았습니다.", List.of(reason));
            }
            payloadQuotes.add(buildQuoteMap(input.line(), v, resolvedCode, null));
            targets.add(
                    new TargetItem(
                            v.rfqVendorId(),
                            v.vendorId(),
                            v.vendorName(),
                            resolvedCode,
                            v.quoteId(),
                            HandoffSupport.money(v.finalAmount()),
                            v.deliveryDate(),
                            v.leadTimeDays(),
                            v.validUntil()));
        }

        Map<String, Object> content = new LinkedHashMap<>();
        content.put("prNo", input.line().erpPrNo());
        content.put("quotes", payloadQuotes);
        String payloadHash = support.canonicalHash(content);

        Map<String, Object> context = new LinkedHashMap<>();
        context.put("excluded", List.of());
        context.put("createKey", key);
        context.put("createHash", reqHash);
        context.put("scopeVendorIds", req.rfqVendorIds().stream().map(UUID::toString).toList());

        // 3단계: 잠금·재검증 후 새 묶음 저장.
        return tx.execute(s ->
                saveAdditionalDraft(
                        lineId,
                        tenantId,
                        buyer.empNo(),
                        key,
                        reqHash,
                        req.rfqVendorIds(),
                        input,
                        resolvedCodes,
                        lookupNumbers,
                        content,
                        payloadHash,
                        context,
                        targets));
    }

    /** T-22·U-129 공통: 최신 유효 견적, 담당자 제외, 사전 적합성 배치 확인, 접수 이력(previous)을 반영해 페이로드를 만든다. */
    private BuiltPayload buildPayload(
            LineInfo line,
            List<VendorCandidate> vendors,
            Map<UUID, String> buyerExcluded,
            Map<UUID, ReceiptSummary> latestReceipts,
            Map<UUID, ReceiptSummary> lastReceived,
            String readToken) {
        List<Map<String, Object>> payloadQuotes = new ArrayList<>();
        List<TargetItem> targets = new ArrayList<>();
        List<ExcludedItem> excluded = new ArrayList<>();
        List<Map<String, Object>> excludedJson = new ArrayList<>();

        Map<UUID, EarlyExclusion> earlyExcluded = new LinkedHashMap<>();
        Map<UUID, String> resolvedCodes = new LinkedHashMap<>();
        List<ErpClient.PreflightQuote> preflightQuotes = new ArrayList<>();

        for (VendorCandidate v : vendors) {
            boolean hasValidLatest =
                    v.quoteId() != null && "VALID".equals(v.quoteStatus()) && v.quoteIsLatest();

            ReceiptSummary latest = latestReceipts.get(v.rfqVendorId());
            // 이미 접수·일치하고 견적도 그대로면 대상과 제외 목록 모두에서 뺀다.
            if (latest != null
                    && "RECEIVED".equals(latest.status())
                    && Boolean.TRUE.equals(latest.matched())
                    && hasValidLatest
                    && v.quoteId().equals(latest.quoteId())) {
                continue;
            }

            String buyerReason = buyerExcluded.get(v.rfqVendorId());
            if (buyerReason != null) {
                UUID qId = hasValidLatest ? v.quoteId() : null;
                earlyExcluded.put(v.rfqVendorId(), new EarlyExclusion(qId, buyerReason, true));
                continue;
            }

            if (!hasValidLatest) {
                earlyExcluded.put(
                        v.rfqVendorId(), new EarlyExclusion(null, "NO_VALID_QUOTE", false));
                continue;
            }
            if (v.supplierCode() == null || v.supplierCode().isBlank()) {
                earlyExcluded.put(
                        v.rfqVendorId(),
                        new EarlyExclusion(v.quoteId(), "ERP_UNREGISTERED", false));
                continue;
            }

            ErpClient.Supplier supplier = checkSupplier(readToken, v.supplierCode());
            if (supplier == null || !supplier.registered()) {
                earlyExcluded.put(
                        v.rfqVendorId(),
                        new EarlyExclusion(v.quoteId(), "ERP_UNREGISTERED", false));
                continue;
            }
            String resolvedCode =
                    (supplier.supplierCode() != null && !supplier.supplierCode().isBlank())
                            ? supplier.supplierCode()
                            : v.supplierCode();
            resolvedCodes.put(v.rfqVendorId(), resolvedCode);
            preflightQuotes.add(preflightQuote(line, v, resolvedCode));
        }

        // 후보 견적 전체를 단 1회 배치 호출로 사전 적합성 판정한다(N+1 금지).
        Map<String, ErpClient.PreflightResult> preflightBySupplier =
                preflight(readToken, line.erpPrNo(), preflightQuotes);

        // 담당자가 판 번호 없이 접수로 푼 건을 정정하려면 ERP의 판 번호가 필요하다. 비운 채 보내면 VDF 어댑터가 묶음 전체를 거절한다.
        Map<UUID, ReceiptSummary> filledReceipts =
                fillRevisions(
                        lastReceived.values().stream()
                                .filter(r ->
                                        r.erpRevision() == null
                                                && resolvedCodes.containsKey(r.rfqVendorId())
                                                && preflightBySupplier
                                                        .get(resolvedCodes.get(r.rfqVendorId()))
                                                        .eligible())
                                .toList());

        for (VendorCandidate v : vendors) {
            EarlyExclusion early = earlyExcluded.get(v.rfqVendorId());
            if (early != null) {
                excluded.add(
                        new ExcludedItem(
                                v.rfqVendorId(), v.vendorName(), early.quoteId(), early.reason()));
                excludedJson.add(
                        excludedEntry(
                                v.rfqVendorId(),
                                v.vendorName(),
                                early.quoteId(),
                                early.reason(),
                                early.byBuyer()));
                continue;
            }
            String resolvedCode = resolvedCodes.get(v.rfqVendorId());
            if (resolvedCode == null) {
                continue;
            }
            ErpClient.PreflightResult check = preflightBySupplier.get(resolvedCode);
            if (!check.eligible()) {
                String reason =
                        (check.reason() == null || check.reason().isBlank())
                                ? "ERP_NOT_READY"
                                : check.reason();
                excluded.add(
                        new ExcludedItem(v.rfqVendorId(), v.vendorName(), v.quoteId(), reason));
                excludedJson.add(
                        excludedEntry(v.rfqVendorId(), v.vendorName(), v.quoteId(), reason, false));
                continue;
            }

            Map<String, Object> prevMap = null;
            ReceiptSummary prevRec =
                    filledReceipts.getOrDefault(v.rfqVendorId(), lastReceived.get(v.rfqVendorId()));
            if (prevRec != null && prevRec.erpRevision() == null) {
                excluded.add(
                        new ExcludedItem(
                                v.rfqVendorId(), v.vendorName(), v.quoteId(), "ERP_NOT_READY"));
                excludedJson.add(
                        excludedEntry(
                                v.rfqVendorId(),
                                v.vendorName(),
                                v.quoteId(),
                                "ERP_NOT_READY",
                                false));
                continue;
            }
            if (prevRec != null) {
                prevMap = new LinkedHashMap<>();
                prevMap.put("transferKey", prevRec.receiptId().toString());
                if (prevRec.receiptNo() != null) {
                    prevMap.put("receiptNo", prevRec.receiptNo());
                }
                prevMap.put("revision", prevRec.erpRevision());
            }

            payloadQuotes.add(buildQuoteMap(line, v, resolvedCode, prevMap));
            targets.add(
                    new TargetItem(
                            v.rfqVendorId(),
                            v.vendorId(),
                            v.vendorName(),
                            resolvedCode,
                            v.quoteId(),
                            HandoffSupport.money(v.finalAmount()),
                            v.deliveryDate(),
                            v.leadTimeDays(),
                            v.validUntil()));
        }

        Map<String, Object> content = new LinkedHashMap<>();
        content.put("prNo", line.erpPrNo());
        content.put("quotes", payloadQuotes);
        String payloadHash = support.canonicalHash(content);
        return new BuiltPayload(
                content, payloadHash, targets, excluded, excludedJson, filledReceipts.values());
    }

    private static Map<String, Object> buildQuoteMap(
            LineInfo line, VendorCandidate v, String resolvedCode, Map<String, Object> previous) {
        LocalDate quotedOn =
                (v.receivedAt() != null ? v.receivedAt() : v.quoteCreatedAt())
                        .atZoneSameInstant(HandoffSupport.KST)
                        .toLocalDate();

        // ERP로 보낼 값만 넣는다. 순위, 선정 여부, 선정 사유는 절대 넣지 않는다.
        Map<String, Object> qMap = new LinkedHashMap<>();
        qMap.put("rfqVendorId", v.rfqVendorId().toString());
        qMap.put("quoteId", v.quoteId().toString());
        qMap.put("supplierCode", resolvedCode);
        // 발행된 견적요청 번호가 있을 때만 포함한다.
        if (v.erpRfqNo() != null) {
            qMap.put("rfqNo", v.erpRfqNo());
        }
        qMap.put("lineNo", line.erpLineRef());
        qMap.put("quotedOn", quotedOn.toString());
        qMap.put("qty", HandoffSupport.qty(line.basisQty()));
        qMap.put("uom", line.basisUom());
        qMap.putAll(
                new QuoteValues(
                                v.finalAmount(),
                                v.unitPrice(),
                                v.deliveryDate(),
                                v.leadTimeDays(),
                                v.vendorQuoteNo(),
                                v.validUntil())
                        .toMap());
        if (previous != null) {
            qMap.put("previous", previous);
        }
        return qMap;
    }

    /** ERP로 보내는 값 가운데 견적에서 읽은 것. */
    record QuoteValues(
            BigDecimal finalAmount,
            BigDecimal unitPrice,
            LocalDate deliveryDate,
            Integer leadTimeDays,
            String vendorQuoteNo,
            LocalDate validUntil) {

        private Map<String, Object> toMap() {
            Map<String, Object> qMap = new LinkedHashMap<>();
            qMap.put("finalAmount", HandoffSupport.money(finalAmount));
            if (deliveryDate != null) {
                qMap.put("deliveryDate", deliveryDate.toString());
            } else if (leadTimeDays != null) {
                qMap.put("leadTimeDays", leadTimeDays);
            }
            // 단가에 원 단위 아래가 있으면 그 선택 항목만 뺀다.
            if (unitPrice != null && !HandoffSupport.hasSubWonFraction(unitPrice)) {
                qMap.put("unitPrice", HandoffSupport.money(unitPrice));
            }
            if (vendorQuoteNo != null && !vendorQuoteNo.isBlank()) {
                qMap.put("vendorQuoteNo", vendorQuoteNo.trim());
            }
            if (validUntil != null) {
                qMap.put("validUntil", validUntil.toString());
            }
            return qMap;
        }

        /** 저장된 전송 내용의 값과 같은지. */
        boolean sameAs(Map<String, Object> quote) {
            Map<String, Object> now = toMap();
            return Stream.of(
                            "finalAmount",
                            "deliveryDate",
                            "leadTimeDays",
                            "unitPrice",
                            "vendorQuoteNo",
                            "validUntil")
                    .allMatch(name ->
                            Objects.equals(
                                    HandoffSupport.str(quote.get(name)),
                                    HandoffSupport.str(now.get(name))));
        }
    }

    private static Map<String, Object> excludedEntry(
            UUID rfqVendorId, String vendorName, UUID quoteId, String reason, boolean byBuyer) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("rfqVendorId", rfqVendorId.toString());
        m.put("vendorName", vendorName);
        if (quoteId != null) {
            m.put("quoteId", quoteId.toString());
        }
        m.put("reason", reason);
        if (byBuyer) {
            m.put("byBuyer", true);
        }
        return m;
    }

    private static String stripQuotes(String value) {
        if (value == null) {
            return "";
        }
        String t = value.trim();
        if (t.length() >= 2 && t.startsWith("\"") && t.endsWith("\"")) {
            return t.substring(1, t.length() - 1).trim();
        }
        return t;
    }

    /** U-095: 현재 전송 묶음과 A-03으로 확인한 erpCondition을 반환한다. */
    public TransferTargetsResponse targetsForBuyer(UUID lineId) {
        CurrentUser buyer = support.requireBuyer();
        UUID tenantId = support.tenantId();
        LoadedDraft loaded = readTx.execute(s -> loadCurrentDraft(lineId, tenantId, buyer.empNo()));

        // A-03은 트랜잭션 밖에서 로그인한 구매 담당자 토큰으로 조회한다.
        ErpClient.PrDetail prDetail =
                fetchPrCondition(access.erpToken(false), loaded.line().erpPrNo());
        ErpClient.PrDetailLine erpLine = HandoffSupport.erpLine(prDetail, loaded.line());
        String erpStatus = prDetail.status() == null ? erpLine.status() : prDetail.status();
        boolean ready = prDetail.erpCondition() != null && prDetail.erpCondition().ready();
        String reason = prDetail.erpCondition() == null ? null : prDetail.erpCondition().reason();
        if (Boolean.TRUE.equals(erpLine.deleted())) {
            // 다른 행이 남아 구매요청은 준비됐어도 이 행은 보낼 수 없다.
            ready = false;
            reason = "DELETED";
        }

        return new TransferTargetsResponse(
                loaded.draftId(),
                loaded.versionNo(),
                loaded.payloadHash(),
                new ErpConditionView(ready, reason, erpStatus),
                loaded.targets(),
                loaded.excluded());
    }

    private ErpClient.PrDetail fetchPrCondition(String token, String erpPrNo) {
        try {
            var res = erp.pr(token, erpPrNo);
            if (res == null || res.data() == null) {
                throw new ApiException(ErrorCode.ERP_UNAVAILABLE, "ERP 구매요청 상태를 확인할 수 없습니다.");
            }
            return res.data();
        } catch (ApiException e) {
            if (e.code().status == 503
                    || e.code() == ErrorCode.ERP_FORBIDDEN
                    || e.code() == ErrorCode.AUTH_REQUIRED) {
                throw e;
            }
            throw new ApiException(ErrorCode.ERP_UNAVAILABLE, "ERP 구매요청 상태 조회에 실패했습니다.");
        } catch (RuntimeException e) {
            throw new ApiException(ErrorCode.ERP_UNAVAILABLE, "ERP 구매요청 상태 조회에 실패했습니다.");
        }
    }

    private LoadedDraft loadCurrentDraft(UUID lineId, UUID tenantId, String buyerEmpNo) {
        LineInfo line = support.findLine(lineId, buyerEmpNo);
        DraftVersionRow row =
                jdbc.sql(
                                """
                                SELECT d.draft_id, d.current_version_no, d.context::text AS context,
                                       dv.payload_hash, dv.content::text AS content
                                FROM venfit.draft d
                                JOIN venfit.draft_version dv ON dv.draft_id = d.draft_id AND dv.version_no = d.current_version_no
                                WHERE d.purchase_request_line_id = ? AND d.tenant_id = ? AND d.kind = 'ERP_TRANSFER'
                                ORDER BY (d.status IN ('WRITING', 'APPROVAL_WAIT', 'EXECUTING', 'PARTIAL', 'CORRECTION_WAIT', 'REPLY_REVIEW_WAIT')) DESC,
                                         d.created_at DESC, d.draft_id DESC
                                LIMIT 1\
                                """)
                        .params(lineId, tenantId)
                        .query((rs, i) ->
                                new DraftVersionRow(
                                        rs.getObject("draft_id", UUID.class),
                                        rs.getInt("current_version_no"),
                                        rs.getString("context"),
                                        rs.getString("payload_hash"),
                                        rs.getString("content")))
                        .optional()
                        .orElseThrow(() ->
                                new ApiException(ErrorCode.NOT_FOUND, "전송 묶음 초안을 찾을 수 없습니다."));

        Map<UUID, VendorMeta> vendorMeta = new LinkedHashMap<>();
        jdbc.sql(
                        """
                        SELECT rv.rfq_vendor_id, rv.vendor_id, COALESCE(v.vendor_name, rv.vendor_id::text) AS vendor_name
                        FROM venfit.rfq_vendor rv
                        JOIN venfit.rfq r ON r.rfq_id = rv.rfq_id
                        LEFT JOIN common_mirror.vendor v ON v.vendor_id = rv.vendor_id
                        WHERE r.purchase_request_line_id = ? AND rv.tenant_id = ?\
                        """)
                .params(lineId, tenantId)
                .query((rs, i) -> {
                    UUID rvId = rs.getObject("rfq_vendor_id", UUID.class);
                    vendorMeta.put(
                            rvId,
                            new VendorMeta(rs.getLong("vendor_id"), rs.getString("vendor_name")));
                    return 0;
                })
                .list();

        List<TargetItem> targets = parseTargetItems(row.contentJson(), vendorMeta);
        List<ExcludedItem> excluded = parseExcluded(support.parseMap(row.contextJson()));
        return new LoadedDraft(
                line, row.draftId(), row.versionNo(), row.payloadHash(), targets, excluded);
    }

    private List<TargetItem> parseTargetItems(
            String contentJson, Map<UUID, VendorMeta> vendorMeta) {
        Map<String, Object> content = support.parseMap(contentJson);
        List<TargetItem> targets = new ArrayList<>();
        if (content.get("quotes") instanceof List<?> quotes) {
            for (Object o : quotes) {
                if (o instanceof Map<?, ?> q) {
                    UUID rvId = UUID.fromString(q.get("rfqVendorId").toString());
                    VendorMeta meta = vendorMeta.getOrDefault(rvId, new VendorMeta(0L, ""));
                    targets.add(
                            new TargetItem(
                                    rvId,
                                    meta.vendorId(),
                                    meta.vendorName(),
                                    HandoffSupport.str(q.get("supplierCode")),
                                    UUID.fromString(q.get("quoteId").toString()),
                                    HandoffSupport.str(q.get("finalAmount")),
                                    HandoffSupport.parseDate(q.get("deliveryDate")),
                                    HandoffSupport.parseInt(q.get("leadTimeDays")),
                                    HandoffSupport.parseDate(q.get("validUntil"))));
                }
            }
        }
        return targets;
    }

    private Map<UUID, VendorMeta> loadVendorMeta(UUID lineId, UUID tenantId) {
        Map<UUID, VendorMeta> vendorMeta = new LinkedHashMap<>();
        jdbc.sql(
                        """
                        SELECT rv.rfq_vendor_id, rv.vendor_id, COALESCE(v.vendor_name, rv.vendor_id::text) AS vendor_name
                        FROM venfit.rfq_vendor rv
                        JOIN venfit.rfq r ON r.rfq_id = rv.rfq_id
                        LEFT JOIN common_mirror.vendor v ON v.vendor_id = rv.vendor_id
                        WHERE r.purchase_request_line_id = ? AND rv.tenant_id = ?\
                        """)
                .params(lineId, tenantId)
                .query((rs, i) -> {
                    UUID rvId = rs.getObject("rfq_vendor_id", UUID.class);
                    vendorMeta.put(
                            rvId,
                            new VendorMeta(rs.getLong("vendor_id"), rs.getString("vendor_name")));
                    return 0;
                })
                .list();
        return vendorMeta;
    }

    static List<ExcludedItem> parseExcluded(Map<String, Object> context) {
        List<ExcludedItem> out = new ArrayList<>();
        if (context.get("excluded") instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    String qStr = HandoffSupport.str(m.get("quoteId"));
                    out.add(
                            new ExcludedItem(
                                    UUID.fromString(m.get("rfqVendorId").toString()),
                                    HandoffSupport.str(m.get("vendorName")),
                                    qStr == null ? null : UUID.fromString(qStr),
                                    HandoffSupport.str(m.get("reason"))));
                }
            }
        }
        return out;
    }

    static Map<UUID, String> parseBuyerExcluded(Map<String, Object> context) {
        Map<UUID, String> out = new LinkedHashMap<>();
        if (context.get("excluded") instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m && Boolean.TRUE.equals(m.get("byBuyer"))) {
                    String idStr = HandoffSupport.str(m.get("rfqVendorId"));
                    String reason = HandoffSupport.str(m.get("reason"));
                    if (idStr != null && reason != null) {
                        out.put(UUID.fromString(idStr), reason);
                    }
                }
            }
        }
        return out;
    }

    /**
     * 묶음을 끝낼지 정할 때 볼 업체별 접수. 보통은 가장 최근 접수이고, 담당자가 뺀 업체는 ERP에 마지막으로 접수된 것만 본다. ERP에 다르게 접수된 견적이 남아
     * 있으면 뺐어도 정정해야 끝난다.
     */
    static List<ReceiptState> receiptsToSettle(
            JdbcClient jdbc, UUID draftId, Map<String, Object> context) {
        return jdbc.sql(
                        """
                        SELECT DISTINCT ON (r.rfq_vendor_id)
                               r.handoff_receipt_id, r.rfq_vendor_id, r.status, r.receipt_no, r.matched
                        FROM venfit.handoff_receipt r
                        JOIN venfit.draft_version dv ON dv.draft_version_id = r.draft_version_id
                        WHERE dv.draft_id = ? AND (r.status = 'RECEIVED' OR r.rfq_vendor_id <> ALL(?))
                        ORDER BY r.rfq_vendor_id, dv.version_no DESC, r.created_at DESC, r.handoff_receipt_id DESC\
                        """)
                .params(draftId, parseBuyerExcluded(context).keySet().toArray(UUID[]::new))
                .query(TransferDrafts::receiptState)
                .list();
    }

    /**
     * 담당자가 뺀 업체를 빼고 모두 접수된 견적이 확인이 끝난 최신 유효 견적인지. 새 견적을 유지(U-066)하기로 했으면 그 견적은 상태와 관계없이 확인이 끝난 것으로
     * 본다.
     */
    static boolean settled(JdbcClient jdbc, List<ReceiptState> receipts, Set<UUID> buyerExcluded) {
        return jdbc.sql(
                        """
                        SELECT NOT EXISTS (SELECT 1 FROM venfit.handoff_receipt r JOIN venfit.rfq_vendor rv ON rv.rfq_vendor_id = r.rfq_vendor_id
                            JOIN venfit.rfq f ON f.rfq_id = rv.rfq_id
                            WHERE r.handoff_receipt_id = ANY(?) AND NOT EXISTS (
                            SELECT 1 FROM venfit.quote q WHERE q.quote_id = rv.latest_quote_id AND q.is_latest AND q.status = 'VALID' AND (q.quote_id = r.quote_id OR\
                        """
                                + PostHandoffQuotes.kept("q", "f.purchase_request_line_id")
                                + ") AND"
                                + QuoteComparisons.latestSettled(
                                        PostHandoffQuotes.kept("n", "f.purchase_request_line_id"))
                                + "))")
                .param(
                        receipts.stream()
                                .filter(r -> !buyerExcluded.contains(r.rfqVendorId()))
                                .map(ReceiptState::receiptId)
                                .toArray(UUID[]::new))
                .query(Boolean.class)
                .single();
    }

    /** 추가 묶음의 업체 중 앞 묶음까지 통틀어 ERP에 마지막으로 접수된 것이 보낸 것과 다른 업체가 있는지. 있으면 그 업체를 뺐어도 정정해야 끝난다. */
    static boolean wrongInErp(JdbcClient jdbc, UUID draftId, Map<String, Object> context) {
        return lastReceivedInScope(jdbc, draftId, context).stream()
                .anyMatch(r -> !Boolean.TRUE.equals(r.matched()));
    }

    /** 추가 묶음의 업체별로 앞 묶음까지 통틀어 ERP에 마지막으로 접수된 것. */
    static List<ReceiptState> lastReceivedInScope(
            JdbcClient jdbc, UUID draftId, Map<String, Object> context) {
        Set<UUID> scope = parseScopeVendorIds(context);
        if (scope == null) {
            return List.of();
        }
        return jdbc.sql(
                        """
                        SELECT DISTINCT ON (r.rfq_vendor_id)
                               r.handoff_receipt_id, r.rfq_vendor_id, r.status, r.receipt_no, r.matched
                        FROM venfit.handoff_receipt r
                        JOIN venfit.draft_version dv ON dv.draft_version_id = r.draft_version_id
                        JOIN venfit.draft d ON d.draft_id = dv.draft_id
                        WHERE d.purchase_request_line_id = (SELECT purchase_request_line_id FROM venfit.draft WHERE draft_id = ?)
                          AND d.kind = 'ERP_TRANSFER' AND r.rfq_vendor_id = ANY(?) AND r.status = 'RECEIVED'
                        ORDER BY r.rfq_vendor_id, d.created_at DESC, dv.version_no DESC, r.created_at DESC, r.handoff_receipt_id DESC\
                        """)
                .params(draftId, scope.toArray(UUID[]::new))
                .query(TransferDrafts::receiptState)
                .list();
    }

    private static ReceiptState receiptState(ResultSet rs, int row) throws SQLException {
        return new ReceiptState(
                rs.getObject("handoff_receipt_id", UUID.class),
                rs.getObject("rfq_vendor_id", UUID.class),
                rs.getString("status"),
                rs.getString("receipt_no"),
                rs.getObject("matched", Boolean.class));
    }

    private static Set<UUID> parseScopeVendorIds(Map<String, Object> context) {
        if (!(context.get("scopeVendorIds") instanceof List<?> list)) {
            return null;
        }
        Set<UUID> ids = new HashSet<>();
        for (Object o : list) {
            if (o != null) {
                ids.add(UUID.fromString(o.toString()));
            }
        }
        return ids;
    }

    private ErpClient.Supplier checkSupplier(String readToken, String supplierCode) {
        return checkSupplier(readToken, supplierCode, null);
    }

    private ErpClient.Supplier checkSupplier(String readToken, String supplierCode, String bizNo) {
        try {
            if (bizNo != null) {
                return Objects.requireNonNull(suppliers.find(readToken, bizNo));
            }
            var res = erp.supplierByCode(readToken, supplierCode);
            return res == null ? null : res.data();
        } catch (ApiException e) {
            if (e.code().status == 503 || HandoffSupport.refused(e)) {
                throw e;
            }
            throw new ApiException(ErrorCode.ERP_UNAVAILABLE, "ERP 거래처 조회에 실패했습니다.");
        } catch (RuntimeException e) {
            throw new ApiException(ErrorCode.ERP_UNAVAILABLE, "ERP 거래처 조회에 실패했습니다.");
        }
    }

    private static ApiException unregisteredSupplier() {
        return new ApiException(ErrorCode.VENDOR_NOT_REGISTERED, "ERP에 등록되지 않은 거래처입니다.");
    }

    private static ErpClient.PreflightQuote preflightQuote(
            LineInfo line, VendorCandidate v, String resolvedCode) {
        String quoteNo =
                (v.vendorQuoteNo() == null || v.vendorQuoteNo().isBlank())
                        ? null
                        : v.vendorQuoteNo().trim();
        return new ErpClient.PreflightQuote(resolvedCode, line.erpLineRef(), v.erpRfqNo(), quoteNo);
    }

    private Map<String, ErpClient.PreflightResult> preflight(
            String readToken, String prNo, List<ErpClient.PreflightQuote> quotes) {
        if (quotes.isEmpty()) {
            return Map.of();
        }
        try {
            var res =
                    erp.preflightQuotations(readToken, new ErpClient.QuotePreflight(prNo, quotes));
            List<ErpClient.PreflightResult> results =
                    (res == null || res.data() == null || res.data().results() == null)
                            ? List.of()
                            : res.data().results();
            Map<String, ErpClient.PreflightResult> bySupplier = new LinkedHashMap<>();
            for (ErpClient.PreflightResult r : results) {
                if (r != null && r.supplierCode() != null) {
                    bySupplier.put(r.supplierCode(), r);
                }
            }
            if (!quotes.stream().allMatch(q -> bySupplier.containsKey(q.supplierCode()))) {
                throw new ApiException(
                        ErrorCode.ERP_UNAVAILABLE, "ERP 견적 전송 사전 확인 결과에 빠진 업체가 있습니다.");
            }
            return bySupplier;
        } catch (ApiException e) {
            if (e.code().status == 503 || HandoffSupport.refused(e)) {
                throw e;
            }
            throw new ApiException(ErrorCode.ERP_UNAVAILABLE, "ERP 견적 전송 사전 확인에 실패했습니다.");
        } catch (RuntimeException e) {
            throw new ApiException(ErrorCode.ERP_UNAVAILABLE, "ERP 견적 전송 사전 확인에 실패했습니다.");
        }
    }

    /** 판 번호를 모르는 접수를 A-09로 채운다. ERP가 접수로 답하지 않은 건은 결과에 넣지 않는다. */
    private Map<UUID, ReceiptSummary> fillRevisions(List<ReceiptSummary> receipts) {
        if (receipts.isEmpty()) {
            return Map.of();
        }
        try {
            var res =
                    erp.submissions(
                            access.erpToken(false),
                            receipts.stream().map(r -> r.receiptId().toString()).toList());
            List<ErpClient.Submission> results =
                    (res == null || res.data() == null || res.data().results() == null)
                            ? List.of()
                            : res.data().results();
            Map<UUID, ReceiptSummary> filled = new LinkedHashMap<>();
            for (ReceiptSummary r : receipts) {
                String key = HandoffSupport.normalizeKey(r.receiptId().toString());
                results.stream()
                        .filter(s ->
                                s != null
                                        && key.equals(HandoffSupport.normalizeKey(s.transferKey()))
                                        && "RECEIVED".equals(s.status())
                                        && s.revision() != null
                                        && s.receiptNo() != null
                                        && !s.receiptNo().isBlank())
                        .findFirst()
                        .ifPresent(s ->
                                filled.put(
                                        r.rfqVendorId(),
                                        new ReceiptSummary(
                                                r.receiptId(),
                                                r.rfqVendorId(),
                                                r.quoteId(),
                                                r.status(),
                                                s.receiptNo().trim(),
                                                s.revision(),
                                                r.matched())));
            }
            return filled;
        } catch (RuntimeException e) {
            if (HandoffSupport.refused(e)) {
                throw e;
            }
            throw new ApiException(ErrorCode.ERP_UNAVAILABLE, "ERP 접수 상태 조회에 실패했습니다.");
        }
    }

    private void saveRevisions(Collection<ReceiptSummary> filledReceipts) {
        // 승인할 때 previous와 저장된 접수를 대조하므로 ERP에서 받은 값을 함께 저장한다.
        for (ReceiptSummary r : filledReceipts) {
            jdbc.sql(
                            """
                            UPDATE venfit.handoff_receipt SET receipt_no = ?, erp_revision = ?, updated_at = now()
                            WHERE handoff_receipt_id = ? AND status = 'RECEIVED' AND erp_revision IS NULL\
                            """)
                    .params(r.receiptNo(), r.erpRevision(), r.receiptId())
                    .update();
        }
    }

    private void ensureNotSelected(UUID lineId, UUID tenantId) {
        if (isSelected(lineId, tenantId)) {
            throw new ApiException(ErrorCode.ALREADY_SELECTED, "이미 업체 선정이 완료된 품목행입니다.");
        }
    }

    private boolean isSelected(UUID lineId, UUID tenantId) {
        return jdbc.sql(
                        """
                        SELECT EXISTS (SELECT 1 FROM venfit.quote_comparison
                        WHERE purchase_request_line_id = ? AND tenant_id = ? AND status = 'CONFIRMED')\
                        """)
                .params(lineId, tenantId)
                .query(Boolean.class)
                .single();
    }

    private PreparedInput loadInput(UUID lineId, UUID tenantId) {
        LineInfo line = support.findLine(lineId, null);
        ensureNotSelected(lineId, tenantId);

        UUID finalReviewId =
                jdbc.sql(
                                """
                                SELECT quote_comparison_id
                                FROM venfit.quote_comparison
                                WHERE purchase_request_line_id = ? AND tenant_id = ? AND kind = 'FINAL_REVIEW'
                                ORDER BY version_no DESC
                                LIMIT 1\
                                """)
                        .params(lineId, tenantId)
                        .query(UUID.class)
                        .optional()
                        .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "최종 검토판이 없습니다."));

        // 이미 전송을 시작한 묶음이 있으면 차단한다. 대기 중인 묶음이 있으면 담당자 제외 정보와 판 스냅샷을 유지한다.
        ExistingSnapshot active =
                jdbc.sql(
                                """
                                SELECT draft_id, current_version_no, status, context::text AS context FROM venfit.draft
                                WHERE purchase_request_line_id = ? AND tenant_id = ? AND kind = 'ERP_TRANSFER'
                                  AND status IN ('WRITING', 'APPROVAL_WAIT', 'EXECUTING', 'PARTIAL', 'CORRECTION_WAIT', 'REPLY_REVIEW_WAIT', 'DONE', 'CLOSED')
                                ORDER BY (status IN ('WRITING', 'APPROVAL_WAIT', 'EXECUTING', 'PARTIAL', 'CORRECTION_WAIT', 'REPLY_REVIEW_WAIT')) DESC,
                                         created_at DESC
                                LIMIT 1\
                                """)
                        .params(lineId, tenantId)
                        .query((rs, i) ->
                                new ExistingSnapshot(
                                        rs.getObject("draft_id", UUID.class),
                                        rs.getInt("current_version_no"),
                                        rs.getString("status"),
                                        rs.getString("context")))
                        .optional()
                        .orElse(null);
        if (active != null
                && !"WRITING".equals(active.status())
                && !"APPROVAL_WAIT".equals(active.status())) {
            throw new ApiException(ErrorCode.TRANSFER_IN_PROGRESS, "이미 ERP 전송을 시작했거나 끝냈습니다.");
        }
        Map<UUID, String> buyerExcluded =
                active == null
                        ? Map.of()
                        : parseBuyerExcluded(support.parseMap(active.contextJson()));

        List<VendorCandidate> vendors = loadVendorCandidates(lineId, tenantId, null);
        return new PreparedInput(
                line,
                finalReviewId,
                vendors,
                buyerExcluded,
                active == null ? null : active.draftId(),
                active == null ? null : active.versionNo(),
                active == null ? null : active.status());
    }

    private PatchInput loadPatchInput(
            UUID draftId,
            UUID tenantId,
            String buyerEmpNo,
            String expectedHash,
            Map<UUID, String> buyerExcluded) {
        PatchDraftRow draft = loadPatchableDraft(draftId, tenantId, buyerEmpNo, false);
        LineInfo line = support.findLine(draft.lineId(), buyerEmpNo);
        requireOpen(line);
        verifyPatchable(draft, expectedHash);

        Map<String, Object> ctx = support.parseMap(draft.contextJson());
        Set<UUID> scopeIds = parseScopeVendorIds(ctx);

        List<VendorCandidate> allLineVendors = loadVendorCandidates(draft.lineId(), tenantId, null);
        Set<UUID> lineVendorIds = new HashSet<>();
        for (VendorCandidate v : allLineVendors) {
            lineVendorIds.add(v.rfqVendorId());
        }
        for (UUID excludedId : buyerExcluded.keySet()) {
            if (!lineVendorIds.contains(excludedId)) {
                throw new ApiException(ErrorCode.VALIDATION_FAILED, "이 견적요청의 업체가 아닙니다.");
            }
        }

        List<VendorCandidate> scopedVendors =
                scopeIds == null
                        ? allLineVendors
                        : allLineVendors.stream()
                                .filter(v -> scopeIds.contains(v.rfqVendorId()))
                                .toList();

        // 상태(CORRECTION_WAIT vs APPROVAL_WAIT)와 무관하게 이 품목행의 실제 접수 이력을 항상 읽는다.
        Map<UUID, ReceiptSummary> latestReceipts = latestReceipts(draft.lineId(), tenantId, false);
        Map<UUID, ReceiptSummary> lastReceived = latestReceipts(draft.lineId(), tenantId, true);

        return new PatchInput(
                line,
                draft.currentVersionNo(),
                draft.status(),
                scopedVendors,
                latestReceipts,
                lastReceived);
    }

    private String keptReason(UUID lineId, VendorCandidate v) {
        return v.quoteId() == null
                ? null
                : PostHandoffQuotes.keptReason(jdbc, support.tenantId(), lineId, v.quoteId());
    }

    /** 업체별 마지막 접수. receivedOnly면 ERP에 접수된 것만 본다. */
    private Map<UUID, ReceiptSummary> latestReceipts(
            UUID lineId, UUID tenantId, boolean receivedOnly) {
        Map<UUID, ReceiptSummary> receipts = new LinkedHashMap<>();
        jdbc.sql(
                        """
                        SELECT DISTINCT ON (r.rfq_vendor_id)
                               r.handoff_receipt_id, r.rfq_vendor_id, r.quote_id, r.status,
                               r.receipt_no, r.erp_revision, r.matched
                        FROM venfit.handoff_receipt r
                        JOIN venfit.draft_version dv ON dv.draft_version_id = r.draft_version_id
                        JOIN venfit.draft d ON d.draft_id = dv.draft_id
                        WHERE d.purchase_request_line_id = ? AND d.tenant_id = ? AND d.kind = 'ERP_TRANSFER'
                          AND (NOT ? OR r.status = 'RECEIVED')
                        ORDER BY r.rfq_vendor_id, d.created_at DESC, dv.version_no DESC, r.created_at DESC, r.handoff_receipt_id DESC\
                        """)
                .params(lineId, tenantId, receivedOnly)
                .query((rs, i) ->
                        new ReceiptSummary(
                                rs.getObject("handoff_receipt_id", UUID.class),
                                rs.getObject("rfq_vendor_id", UUID.class),
                                rs.getObject("quote_id", UUID.class),
                                rs.getString("status"),
                                rs.getString("receipt_no"),
                                rs.getObject("erp_revision", Integer.class),
                                rs.getObject("matched", Boolean.class)))
                .list()
                .forEach(r -> receipts.put(r.rfqVendorId(), r));
        return receipts;
    }

    private PatchDraftRow loadPatchableDraft(
            UUID draftId, UUID tenantId, String buyerEmpNo, boolean lock) {
        String sql =
                """
                SELECT d.draft_id, d.purchase_request_line_id, d.status, d.current_version_no,
                       d.context::text AS context, dv.payload_hash
                FROM venfit.draft d
                JOIN venfit.draft_version dv ON dv.draft_id = d.draft_id AND dv.version_no = d.current_version_no
                JOIN venfit.purchase_request_line l ON l.purchase_request_line_id = d.purchase_request_line_id
                JOIN venfit.purchase_request pr ON pr.purchase_request_id = l.purchase_request_id
                WHERE d.draft_id = ? AND d.tenant_id = ? AND d.kind = 'ERP_TRANSFER' AND pr.buyer_emp_no = ?\
                """
                        + (lock ? " FOR UPDATE OF d" : "");
        return jdbc.sql(sql)
                .params(draftId, tenantId, buyerEmpNo)
                .query((rs, i) ->
                        new PatchDraftRow(
                                rs.getObject("draft_id", UUID.class),
                                rs.getObject("purchase_request_line_id", UUID.class),
                                rs.getString("status"),
                                rs.getInt("current_version_no"),
                                rs.getString("context"),
                                rs.getString("payload_hash")))
                .optional()
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "전송 묶음을 찾을 수 없습니다."));
    }

    /** 보류는 U-131에서 막으므로 여기서는 수정을 허용한다. */
    private static void requireOpen(LineInfo line) {
        if (Handoffs.blockedBy(line) == ErrorCode.LINE_CLOSED) {
            throw new ApiException(ErrorCode.LINE_CLOSED, "삭제되거나 종료된 품목행입니다.");
        }
    }

    private void verifyPatchable(PatchDraftRow draft, String expectedHash) {
        if ("DONE".equals(draft.status()) || "CLOSED".equals(draft.status())) {
            throw new ApiException(ErrorCode.ALREADY_COMPLETED, "이미 완료된 전송 묶음입니다.");
        }
        Integer unresolved =
                jdbc.sql(
                                """
                                SELECT count(*)
                                FROM venfit.handoff_receipt r
                                JOIN venfit.draft_version dv ON dv.draft_version_id = r.draft_version_id
                                WHERE dv.draft_id = ?
                                  AND (r.status IN ('PENDING', 'UNKNOWN') OR (r.status = 'RECEIVED' AND r.matched IS NULL))\
                                """)
                        .param(draft.draftId())
                        .query(Integer.class)
                        .single();
        if (unresolved != null && unresolved > 0) {
            throw new ApiException(ErrorCode.TRANSFER_IN_PROGRESS, "결과를 확인하지 못한 접수가 있습니다.");
        }
        if ("HOLD".equals(draft.status())) {
            throw new ApiException(ErrorCode.BUYER_HOLD, "보류 중인 전송 묶음입니다.");
        }
        if (!Set.of("APPROVAL_WAIT", "CORRECTION_WAIT", "REPLY_REVIEW_WAIT")
                .contains(draft.status())) {
            throw new ApiException(ErrorCode.TRANSFER_IN_PROGRESS, "수정할 수 없는 전송 묶음 상태입니다.");
        }
        if (!Objects.equals(draft.payloadHash(), expectedHash)) {
            throw new ApiException(ErrorCode.VERSION_MISMATCH, "If-Match 해시가 현재 판과 일치하지 않습니다.");
        }
    }

    private SavedDraft savePatchedDraft(
            UUID draftId,
            LineInfo line,
            UUID tenantId,
            String buyerEmpNo,
            String expectedHash,
            int readVersionNo,
            String readStatus,
            Map<String, Object> content,
            String payloadHash,
            List<Map<String, Object>> excludedJson,
            Collection<ReceiptSummary> filledReceipts,
            Collection<ReceiptSummary> lastReceived) {
        requireOpen(support.lockLine(line.lineId(), buyerEmpNo));
        PatchDraftRow draft = loadPatchableDraft(draftId, tenantId, buyerEmpNo, true);
        if (draft.currentVersionNo() != readVersionNo
                || !Objects.equals(draft.status(), readStatus)) {
            throw new ApiException(ErrorCode.VERSION_MISMATCH, "전송 묶음이 다른 요청에 의해 변경되었습니다.");
        }
        verifyPatchable(draft, expectedHash);

        saveRevisions(filledReceipts);

        int nextVersion = draft.currentVersionNo() + 1;
        String contentJson = support.toJson(content);
        Map<String, Object> updatedContext = support.parseMap(draft.contextJson());
        updatedContext.put("excluded", excludedJson);
        String contextJson = support.toJson(updatedContext);

        jdbc.sql(
                        """
                        INSERT INTO venfit.draft_version (tenant_id, draft_id, version_no, content, payload_hash, edited_by)
                        VALUES (?, ?, ?, ?::jsonb, ?, ?)\
                        """)
                .params(tenantId, draftId, nextVersion, contentJson, payloadHash, buyerEmpNo)
                .update();

        // 이전 판의 유효 승인은 더 이상 쓰지 않는다.
        jdbc.sql(
                        """
                        UPDATE venfit.approval
                        SET effect_status = 'EXPIRED', updated_at = now()
                        WHERE tenant_id = ? AND effect_status = 'VALID'
                          AND draft_version_id IN (SELECT draft_version_id FROM venfit.draft_version WHERE draft_id = ?)\
                        """)
                .params(tenantId, draftId)
                .update();

        // 보낼 대상이 없을 때만 끝낸다. 접수·일치만 남았으면 DONE, 선정 뒤 접수된 업체 없이 모두 뺐으면 CLOSED다(뺀 업체는 U-130으로 다시 보낸다).
        boolean targetsEmpty = !(content.get("quotes") instanceof List<?> qList) || qList.isEmpty();
        List<ReceiptState> counted =
                targetsEmpty ? receiptsToSettle(jdbc, draftId, updatedContext) : List.of();
        // 접수된 업체라도 새 회신을 확인하는 중이면 그 견적으로 정정할 수 있으므로 끝내지 않는다. 기다리지 않으려면 담당자가 그 업체를 뺀다.
        boolean received =
                !counted.isEmpty()
                        && counted.stream()
                                .allMatch(r ->
                                        "RECEIVED".equals(r.status())
                                                && Boolean.TRUE.equals(r.matched()))
                        && !wrongInErp(jdbc, draftId, updatedContext);
        // 추가 묶음이면 앞 묶음에서 접수된 업체의 새 회신도 기다린다.
        boolean completeNow =
                received
                        && settled(jdbc, counted, parseBuyerExcluded(updatedContext).keySet())
                        && settled(
                                jdbc,
                                lastReceivedInScope(jdbc, draftId, updatedContext),
                                parseBuyerExcluded(updatedContext).keySet());
        // 추가 묶음의 업체가 새 회신 확인 때문에 잠깐 빠진 것이면 닫지 않고 기다린다. 앞 묶음에서 늦게 접수된 업체는 더 보낼 것이 없다.
        Set<UUID> scope = parseScopeVendorIds(updatedContext);
        Set<UUID> buyerExcluded = parseBuyerExcluded(updatedContext).keySet();
        List<ReceiptState> receivedElsewhere =
                scope == null
                        ? List.of()
                        : lastReceived.stream()
                                .filter(r -> scope.contains(r.rfqVendorId()))
                                .map(r ->
                                        new ReceiptState(
                                                r.receiptId(),
                                                r.rfqVendorId(),
                                                r.status(),
                                                r.receiptNo(),
                                                r.matched()))
                                .toList();
        boolean closeNow =
                targetsEmpty
                        && counted.isEmpty()
                        && isSelected(line.lineId(), tenantId)
                        && (scope == null
                                || scope.stream()
                                                .allMatch(v ->
                                                        buyerExcluded.contains(v)
                                                                || receivedElsewhere.stream()
                                                                        .anyMatch(r ->
                                                                                v.equals(
                                                                                        r
                                                                                                .rfqVendorId())))
                                        && settled(jdbc, receivedElsewhere, buyerExcluded))
                        && !wrongInErp(jdbc, draftId, updatedContext);

        if (completeNow) {
            jdbc.sql(
                            """
                            UPDATE venfit.draft
                            SET current_version_no = ?, status = 'DONE', completed_at = COALESCE(completed_at, now()),
                                context = ?::jsonb, updated_at = now()
                            WHERE draft_id = ?\
                            """)
                    .params(nextVersion, contextJson, draftId)
                    .update();
            List<Map<String, Object>> receiptSummary = new ArrayList<>();
            for (ReceiptState r : counted) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("rfq_vendor_id", r.rfqVendorId().toString());
                item.put("status", r.status());
                if (r.receiptNo() != null) {
                    item.put("receipt_no", r.receiptNo());
                }
                receiptSummary.add(item);
            }
            support.recordWork(
                    line.purchaseRequestId(),
                    line.lineId(),
                    "ERP_TRANSFERRED",
                    "TOOL",
                    "erp.transfer",
                    "DRAFT",
                    draftId,
                    draft.status(),
                    "DONE",
                    Map.of("receipts", receiptSummary));
        } else {
            jdbc.sql(
                            """
                            UPDATE venfit.draft
                            SET current_version_no = ?, status = ?, context = ?::jsonb, updated_at = now()
                            WHERE draft_id = ?\
                            """)
                    .params(
                            nextVersion,
                            closeNow ? "CLOSED" : received ? "REPLY_REVIEW_WAIT" : "APPROVAL_WAIT",
                            contextJson,
                            draftId)
                    .update();
        }

        return new SavedDraft(draftId, nextVersion, payloadHash);
    }

    private AdditionalInput loadAdditionalInput(
            UUID lineId,
            UUID tenantId,
            String buyerEmpNo,
            String key,
            String reqHash,
            List<UUID> requestedIds,
            boolean locked) {
        if (locked) {
            support.serialize("erp-transfer-create/" + key);
        }
        LineInfo line =
                locked
                        ? support.lockLine(lineId, buyerEmpNo)
                        : support.findLine(lineId, buyerEmpNo);

        // 1) 같은 키 멱등 확인(고객사 전체에서 유일)
        TransferDraftResponse replay = findCreateReplayByKey(tenantId, key, reqHash);
        if (replay != null) {
            return new AdditionalInput(replay, line, null, List.of());
        }

        // 2) 선정을 마쳤고 진행 중인 묶음이 없는지 확인
        BundleBase base = newBundleBase(lineId, tenantId);

        // 3) 고른 업체별 조건 검증(하나라도 어긋나면 생성하지 않는다)
        Map<UUID, VendorCandidate> byId = new LinkedHashMap<>();
        for (VendorCandidate v : loadVendorCandidates(lineId, tenantId, null)) {
            byId.put(v.rfqVendorId(), v);
        }
        List<VendorCandidate> selected = new ArrayList<>();
        for (UUID rvId : requestedIds) {
            VendorCandidate v = byId.get(rvId);
            if (v == null) {
                throw new ApiException(ErrorCode.NOT_FOUND, "이 품목행의 견적요청 업체를 찾을 수 없습니다.");
            }
            Integer alreadyReceived =
                    jdbc.sql(
                                    """
                                    SELECT count(*)
                                    FROM venfit.handoff_receipt r
                                    JOIN venfit.draft_version dv ON dv.draft_version_id = r.draft_version_id
                                    JOIN venfit.draft d ON d.draft_id = dv.draft_id
                                    WHERE d.purchase_request_line_id = ? AND d.tenant_id = ? AND d.kind = 'ERP_TRANSFER'
                                      AND r.rfq_vendor_id = ? AND r.status = 'RECEIVED'\
                                    """)
                            .params(lineId, tenantId, rvId)
                            .query(Integer.class)
                            .single();
            if (alreadyReceived != null && alreadyReceived > 0) {
                throw new ApiException(ErrorCode.ALREADY_COMPLETED, "이미 ERP에 접수된 업체입니다.");
            }
            if (v.quoteId() == null || !"VALID".equals(v.quoteStatus()) || !v.quoteIsLatest()) {
                throw new ApiException(ErrorCode.NO_VALID_QUOTE, "유효한 최신 견적이 없는 업체입니다.");
            }
            if (keptReason(lineId, v) != null) {
                throw new ApiException(
                        ErrorCode.NO_VALID_QUOTE, "유지하기로 정한 견적입니다. 보내려면 재반영으로 바꿔 주세요.");
            }
            selected.add(v);
        }

        return new AdditionalInput(null, line, base, selected);
    }

    /** 선정을 마친 품목행에 진행 중인 묶음(uq_draft_2)이 없을 때만 새 묶음을 만든다. */
    private BundleBase newBundleBase(UUID lineId, UUID tenantId) {
        UUID confirmedReviewId =
                jdbc.sql(
                                """
                                SELECT quote_comparison_id FROM venfit.quote_comparison
                                WHERE purchase_request_line_id = ? AND tenant_id = ? AND status = 'CONFIRMED'
                                LIMIT 1\
                                """)
                        .params(lineId, tenantId)
                        .query(UUID.class)
                        .optional()
                        .orElseThrow(() ->
                                new ApiException(ErrorCode.NOT_SELECTED, "업체 선정이 완료되지 않았습니다."));

        Integer activeCount =
                jdbc.sql(
                                """
                                SELECT count(*) FROM venfit.draft
                                WHERE purchase_request_line_id = ? AND tenant_id = ? AND kind = 'ERP_TRANSFER'
                                  AND status IN ('WRITING', 'APPROVAL_WAIT', 'EXECUTING', 'PARTIAL', 'CORRECTION_WAIT', 'REPLY_REVIEW_WAIT')\
                                """)
                        .params(lineId, tenantId)
                        .query(Integer.class)
                        .single();
        if (activeCount != null && activeCount > 0) {
            throw new ApiException(
                    ErrorCode.TRANSFER_IN_PROGRESS, "진행 중인 전송 묶음이 있어 추가 묶음을 만들 수 없습니다.");
        }

        UUID prevDraftId =
                jdbc.sql(
                                """
                                SELECT draft_id FROM venfit.draft
                                WHERE purchase_request_line_id = ? AND tenant_id = ? AND kind = 'ERP_TRANSFER'
                                ORDER BY created_at DESC, draft_id DESC
                                LIMIT 1\
                                """)
                        .params(lineId, tenantId)
                        .query(UUID.class)
                        .optional()
                        .orElse(null);
        return new BundleBase(confirmedReviewId, prevDraftId);
    }

    /** U-066: 이 견적을 새 묶음에 담을 수 있는지. 저장 직전에 품목행을 잠그고 다시 부른다. */
    ReapplyInput loadReapply(LineInfo line, UUID rfqVendorId, UUID quoteId) {
        UUID tenantId = support.tenantId();
        BundleBase base = newBundleBase(line.lineId(), tenantId);
        VendorCandidate vendor =
                loadVendorCandidates(line.lineId(), tenantId, Set.of(rfqVendorId)).stream()
                        .filter(v ->
                                quoteId.equals(v.quoteId())
                                        && "VALID".equals(v.quoteStatus())
                                        && v.quoteIsLatest())
                        .findFirst()
                        .orElseThrow(() ->
                                new ApiException(
                                        ErrorCode.NO_VALID_QUOTE, "확인이 끝난 최신 유효 견적만 재반영할 수 있습니다."));
        return new ReapplyInput(line, base, vendor);
    }

    /** U-066: ERP를 조회하므로 트랜잭션 밖에서 부른다. */
    BuiltPayload buildReapply(ReapplyInput input) {
        UUID tenantId = support.tenantId();
        UUID lineId = input.line().lineId();
        BuiltPayload built =
                buildPayload(
                        input.line(),
                        List.of(input.vendor()),
                        Map.of(),
                        latestReceipts(lineId, tenantId, false),
                        latestReceipts(lineId, tenantId, true),
                        access.erpToken(false));
        if (!built.excluded().isEmpty()) {
            String reason = built.excluded().getFirst().reason();
            if ("ERP_UNREGISTERED".equals(reason)) {
                throw new ApiException(ErrorCode.VENDOR_NOT_REGISTERED, "ERP에 등록되지 않은 거래처입니다.");
            }
            throw new ApiException(
                    ErrorCode.ERP_NOT_READY, "ERP 전송 사전 조건이 충족되지 않았습니다.", List.of(reason));
        }
        if (built.targets().isEmpty()) {
            throw new ApiException(ErrorCode.NOT_POST_HANDOFF, "이미 ERP에 접수된 견적입니다.");
        }
        return built;
    }

    UUID saveReapply(ReapplyInput input, BuiltPayload built, String buyerEmpNo, Object rehandoff) {
        saveRevisions(built.filledReceipts());
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("excluded", List.of());
        context.put("scopeVendorIds", List.of(input.vendor().rfqVendorId().toString()));
        context.put("rehandoff", rehandoff);
        return insertBundle(
                input.line().lineId(),
                input.base(),
                built.content(),
                built.payloadHash(),
                context,
                buyerEmpNo);
    }

    private TransferDraftResponse saveAdditionalDraft(
            UUID lineId,
            UUID tenantId,
            String buyerEmpNo,
            String key,
            String reqHash,
            List<UUID> requestedIds,
            AdditionalInput original,
            Map<UUID, String> resolvedCodes,
            Map<UUID, String> lookupNumbers,
            Map<String, Object> content,
            String payloadHash,
            Map<String, Object> context,
            List<TargetItem> targets) {
        AdditionalInput checked =
                loadAdditionalInput(lineId, tenantId, buyerEmpNo, key, reqHash, requestedIds, true);
        if (checked.replay() != null) {
            return checked.replay();
        }

        for (int i = 0; i < checked.selectedVendors().size(); i++) {
            VendorCandidate v = checked.selectedVendors().get(i);
            VendorCandidate before = original.selectedVendors().get(i);
            UUID vendorRef = v.rfqVendorId();
            String code = resolvedCodes.get(vendorRef);
            if (v.vendorId() != before.vendorId()
                    || !Objects.equals(checked.line().erpPrNo(), original.line().erpPrNo())
                    || !buildQuoteMap(checked.line(), v, code, null)
                            .equals(buildQuoteMap(original.line(), before, code, null))) {
                throw new ApiException(ErrorCode.VERSION_MISMATCH, "ERP 전송 대상이 다른 요청에 의해 변경되었습니다.");
            }
            String bizNo = lookupNumbers.get(vendorRef);
            if (bizNo == null) {
                if (!Objects.equals(v.supplierCode(), before.supplierCode())) {
                    throw unregisteredSupplier();
                }
            } else if (!bizNo.equals(suppliers.bizNo(vendorRef))) {
                throw unregisteredSupplier();
            } else if (!StringUtils.hasText(v.supplierCode())) {
                suppliers.register(vendorRef, code, bizNo);
            } else if (!code.equals(v.supplierCode())) {
                throw unregisteredSupplier();
            }
        }
        if (!lookupNumbers.isEmpty()) {
            List<VendorCandidate> registered =
                    loadVendorCandidates(lineId, tenantId, lookupNumbers.keySet());
            if (registered.size() != lookupNumbers.size()
                    || registered.stream()
                            .anyMatch(v ->
                                    !Objects.equals(
                                            resolvedCodes.get(v.rfqVendorId()),
                                            v.supplierCode()))) {
                throw unregisteredSupplier();
            }
        }

        UUID draftId =
                insertBundle(lineId, checked.base(), content, payloadHash, context, buyerEmpNo);
        return new TransferDraftResponse(draftId, 1, payloadHash, targets, List.of());
    }

    private UUID insertBundle(
            UUID lineId,
            BundleBase base,
            Map<String, Object> content,
            String payloadHash,
            Map<String, Object> context,
            String buyerEmpNo) {
        UUID tenantId = support.tenantId();
        UUID draftId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.draft (
                                    tenant_id, kind, purchase_request_line_id, status, current_version_no,
                                    supersedes_draft_id, quote_comparison_id, context
                                ) VALUES (?, 'ERP_TRANSFER', ?, 'APPROVAL_WAIT', 1, ?, ?, ?::jsonb)
                                RETURNING draft_id\
                                """)
                        .params(
                                tenantId,
                                lineId,
                                base.prevDraftId(),
                                base.confirmedReviewId(),
                                support.toJson(context))
                        .query(UUID.class)
                        .single();

        jdbc.sql(
                        """
                        INSERT INTO venfit.draft_version (tenant_id, draft_id, version_no, content, payload_hash, edited_by)
                        VALUES (?, ?, 1, ?::jsonb, ?, ?)\
                        """)
                .params(tenantId, draftId, support.toJson(content), payloadHash, buyerEmpNo)
                .update();
        return draftId;
    }

    private TransferDraftResponse findCreateReplayByKey(UUID tenantId, String key, String reqHash) {
        DraftReplayRow row =
                jdbc.sql(
                                """
                                SELECT d.draft_id, d.purchase_request_line_id, d.context::text AS context,
                                       dv.version_no, dv.payload_hash, dv.content::text AS content
                                FROM venfit.draft d
                                JOIN venfit.draft_version dv ON dv.draft_id = d.draft_id AND dv.version_no = 1
                                WHERE d.tenant_id = ? AND d.kind = 'ERP_TRANSFER' AND d.context->>'createKey' = ?
                                LIMIT 1\
                                """)
                        .params(tenantId, key)
                        .query((rs, i) ->
                                new DraftReplayRow(
                                        rs.getObject("draft_id", UUID.class),
                                        rs.getObject("purchase_request_line_id", UUID.class),
                                        rs.getString("context"),
                                        rs.getInt("version_no"),
                                        rs.getString("payload_hash"),
                                        rs.getString("content")))
                        .optional()
                        .orElse(null);
        if (row == null) {
            return null;
        }
        Map<String, Object> ctx = support.parseMap(row.contextJson());
        if (!Objects.equals(HandoffSupport.str(ctx.get("createHash")), reqHash)) {
            throw new ApiException(ErrorCode.IDEMPOTENCY_CONFLICT, "같은 멱등 키로 다른 내용이 요청되었습니다.");
        }
        Map<UUID, VendorMeta> vendorMeta = loadVendorMeta(row.lineId(), tenantId);
        List<TargetItem> targets = parseTargetItems(row.contentJson(), vendorMeta);
        return new TransferDraftResponse(
                row.draftId(), row.versionNo(), row.payloadHash(), targets, List.of());
    }

    private List<VendorCandidate> loadVendorCandidates(
            UUID lineId, UUID tenantId, Set<UUID> filterVendorIds) {
        UUID rfqId =
                jdbc.sql(
                                """
                                SELECT rfq_id FROM venfit.rfq
                                WHERE purchase_request_line_id = ? AND tenant_id = ?
                                ORDER BY (status = 'OPEN') DESC, created_at DESC
                                LIMIT 1\
                                """)
                        .params(lineId, tenantId)
                        .query(UUID.class)
                        .optional()
                        .orElse(null);
        if (rfqId == null) {
            return List.of();
        }

        List<VendorCandidate> vendors =
                jdbc.sql(
                                """
                                SELECT rv.rfq_vendor_id, rv.vendor_id,
                                       COALESCE(v.vendor_name, rv.vendor_id::text) AS vendor_name,
                                       rv.erp_rfq_no,
                                       (SELECT tcm.source_key FROM venfit.tenant_code_map tcm
                                        WHERE tcm.tenant_id = rv.tenant_id AND tcm.map_kind = 'ERP_VENDOR_CODE'
                                          AND tcm.vendor_id = rv.vendor_id AND tcm.status = 'CONFIRMED' AND tcm.deleted_at IS NULL
                                        ORDER BY tcm.confirmed_at DESC NULLS LAST LIMIT 1) AS supplier_code,
                                       q.quote_id, q.status AS quote_status, q.is_latest AS quote_is_latest,
                                       q.final_amount, q.unit_price, q.delivery_date, q.lead_time_days,
                                       q.vendor_quote_no, q.valid_until, q.created_at AS quote_created_at,
                                       m.received_at
                                FROM venfit.rfq_vendor rv
                                LEFT JOIN common_mirror.vendor v ON v.vendor_id = rv.vendor_id
                                LEFT JOIN venfit.quote q ON q.quote_id = rv.latest_quote_id AND\s\
                                """
                                        + QuoteComparisons.LATEST_SETTLED
                                        + """
                                        LEFT JOIN venfit.mail_message m ON m.mail_message_id = q.mail_message_id
                                        WHERE rv.rfq_id = ? AND rv.tenant_id = ? AND rv.status <> 'REMOVED'
                                        ORDER BY rv.selected_at ASC, rv.rfq_vendor_id ASC\
                                        """)
                        .params(rfqId, tenantId)
                        .query((rs, i) ->
                                new VendorCandidate(
                                        rs.getObject("rfq_vendor_id", UUID.class),
                                        rs.getLong("vendor_id"),
                                        rs.getString("vendor_name"),
                                        rs.getString("erp_rfq_no"),
                                        rs.getString("supplier_code"),
                                        rs.getObject("quote_id", UUID.class),
                                        rs.getString("quote_status"),
                                        Boolean.TRUE.equals(
                                                rs.getObject("quote_is_latest", Boolean.class)),
                                        rs.getBigDecimal("final_amount"),
                                        rs.getBigDecimal("unit_price"),
                                        rs.getObject("delivery_date", LocalDate.class),
                                        rs.getObject("lead_time_days", Integer.class),
                                        rs.getString("vendor_quote_no"),
                                        rs.getObject("valid_until", LocalDate.class),
                                        rs.getObject("quote_created_at", OffsetDateTime.class),
                                        rs.getObject("received_at", OffsetDateTime.class)))
                        .list();

        if (filterVendorIds == null) {
            return vendors;
        }
        return vendors.stream().filter(v -> filterVendorIds.contains(v.rfqVendorId())).toList();
    }

    private SavedDraft saveDraft(
            UUID lineId,
            UUID tenantId,
            PreparedInput input,
            Map<String, Object> content,
            String payloadHash,
            List<Map<String, Object>> excludedJson) {
        support.lockLine(lineId, null);
        ensureNotSelected(lineId, tenantId);

        ExistingDraft existing =
                jdbc.sql(
                                """
                                SELECT d.draft_id, d.status, d.current_version_no, d.quote_comparison_id,
                                       d.context::text AS context,
                                       dv.payload_hash
                                FROM venfit.draft d
                                JOIN venfit.draft_version dv ON dv.draft_id = d.draft_id AND dv.version_no = d.current_version_no
                                WHERE d.purchase_request_line_id = ? AND d.tenant_id = ? AND d.kind = 'ERP_TRANSFER'
                                  AND d.status IN ('WRITING', 'APPROVAL_WAIT', 'EXECUTING', 'PARTIAL', 'CORRECTION_WAIT', 'REPLY_REVIEW_WAIT', 'DONE', 'CLOSED')
                                ORDER BY (d.status IN ('WRITING', 'APPROVAL_WAIT', 'EXECUTING', 'PARTIAL', 'CORRECTION_WAIT', 'REPLY_REVIEW_WAIT')) DESC,
                                         d.created_at DESC
                                LIMIT 1
                                FOR UPDATE OF d\
                                """)
                        .params(lineId, tenantId)
                        .query((rs, i) ->
                                new ExistingDraft(
                                        rs.getObject("draft_id", UUID.class),
                                        rs.getString("status"),
                                        rs.getInt("current_version_no"),
                                        rs.getObject("quote_comparison_id", UUID.class),
                                        rs.getString("context"),
                                        rs.getString("payload_hash")))
                        .optional()
                        .orElse(null);

        if (existing != null
                && !"WRITING".equals(existing.status())
                && !"APPROVAL_WAIT".equals(existing.status())) {
            throw new ApiException(ErrorCode.TRANSFER_IN_PROGRESS, "이미 ERP 전송을 시작했거나 끝냈습니다.");
        }
        boolean unchanged =
                (input.existingDraftId() == null && existing == null)
                        || (input.existingDraftId() != null
                                && existing != null
                                && Objects.equals(existing.draftId(), input.existingDraftId())
                                && Objects.equals(
                                        existing.currentVersionNo(), input.existingVersionNo())
                                && Objects.equals(existing.status(), input.existingStatus()));
        if (!unchanged) {
            throw new ApiException(ErrorCode.VERSION_MISMATCH, "전송 묶음이 다른 요청에 의해 변경되었습니다.");
        }

        UUID finalReviewId = input.finalReviewId();
        String contentJson = support.toJson(content);

        if (existing != null) {
            Map<String, Object> mergedContext = support.parseMap(existing.context());
            mergedContext.put("excluded", excludedJson);
            String contextJson = support.toJson(mergedContext);

            boolean sameContext =
                    existing.context() != null
                            && support.canonicalHashFromJson(existing.context())
                                    .equals(support.canonicalHash(mergedContext));
            if (Objects.equals(existing.quoteComparisonId(), finalReviewId)
                    && Objects.equals(existing.payloadHash(), payloadHash)
                    && sameContext) {
                return new SavedDraft(
                        existing.draftId(), existing.currentVersionNo(), existing.payloadHash());
            }
            int nextVersion = existing.currentVersionNo() + 1;
            jdbc.sql(
                            """
                            INSERT INTO venfit.draft_version (tenant_id, draft_id, version_no, content, payload_hash)
                            VALUES (?, ?, ?, ?::jsonb, ?)\
                            """)
                    .params(tenantId, existing.draftId(), nextVersion, contentJson, payloadHash)
                    .update();
            jdbc.sql(
                            """
                            UPDATE venfit.draft
                            SET current_version_no = ?, status = 'APPROVAL_WAIT', quote_comparison_id = ?,
                                context = ?::jsonb, updated_at = now()
                            WHERE draft_id = ?\
                            """)
                    .params(nextVersion, finalReviewId, contextJson, existing.draftId())
                    .update();
            return new SavedDraft(existing.draftId(), nextVersion, payloadHash);
        }

        Map<String, Object> context = new LinkedHashMap<>();
        context.put("excluded", excludedJson);
        String contextJson = support.toJson(context);

        UUID draftId =
                jdbc.sql(
                                """
                                INSERT INTO venfit.draft (
                                    tenant_id, kind, purchase_request_line_id, status, current_version_no, quote_comparison_id, context
                                ) VALUES (?, 'ERP_TRANSFER', ?, 'APPROVAL_WAIT', 1, ?, ?::jsonb)
                                RETURNING draft_id\
                                """)
                        .params(tenantId, lineId, finalReviewId, contextJson)
                        .query(UUID.class)
                        .single();

        jdbc.sql(
                        """
                        INSERT INTO venfit.draft_version (tenant_id, draft_id, version_no, content, payload_hash)
                        VALUES (?, ?, 1, ?::jsonb, ?)\
                        """)
                .params(tenantId, draftId, contentJson, payloadHash)
                .update();

        return new SavedDraft(draftId, 1, payloadHash);
    }

    public record TransferDraftResponse(
            UUID draftId,
            int versionNo,
            String payloadHash,
            List<TargetItem> targets,
            List<ExcludedItem> excluded) {}

    public record ErpConditionView(boolean ready, String reason, String erpStatus) {}

    public record TransferTargetsResponse(
            UUID draftId,
            int versionNo,
            String payloadHash,
            ErpConditionView erpCondition,
            List<TargetItem> targets,
            List<ExcludedItem> excluded) {}

    public record TargetItem(
            UUID rfqVendorId,
            long vendorId,
            String vendorName,
            String erpVendorCode,
            UUID quoteId,
            String finalAmount,
            LocalDate deliveryDate,
            Integer leadTimeDays,
            LocalDate validUntil) {}

    public record PatchDraftRequest(List<BuyerExclusion> excluded) {}

    public record BuyerExclusion(UUID rfqVendorId, String reason) {}

    public record CreateAdditionalDraftRequest(List<UUID> rfqVendorIds) {}

    public record ExcludedItem(UUID rfqVendorId, String vendorName, UUID quoteId, String reason) {}

    private record EarlyExclusion(UUID quoteId, String reason, boolean byBuyer) {}

    record BuiltPayload(
            Map<String, Object> content,
            String payloadHash,
            List<TargetItem> targets,
            List<ExcludedItem> excluded,
            List<Map<String, Object>> excludedJson,
            Collection<ReceiptSummary> filledReceipts) {}

    private record PreparedInput(
            LineInfo line,
            UUID finalReviewId,
            List<VendorCandidate> vendors,
            Map<UUID, String> buyerExcluded,
            UUID existingDraftId,
            Integer existingVersionNo,
            String existingStatus) {}

    private record ExistingSnapshot(
            UUID draftId, int versionNo, String status, String contextJson) {}

    private record PatchDraftRow(
            UUID draftId,
            UUID lineId,
            String status,
            int currentVersionNo,
            String contextJson,
            String payloadHash) {}

    record ReceiptState(
            UUID receiptId, UUID rfqVendorId, String status, String receiptNo, Boolean matched) {}

    private record ReceiptSummary(
            UUID receiptId,
            UUID rfqVendorId,
            UUID quoteId,
            String status,
            String receiptNo,
            Integer erpRevision,
            Boolean matched) {}

    private record PatchInput(
            LineInfo line,
            int readVersionNo,
            String readStatus,
            List<VendorCandidate> vendors,
            Map<UUID, ReceiptSummary> latestReceipts,
            Map<UUID, ReceiptSummary> lastReceived) {}

    private record AdditionalInput(
            TransferDraftResponse replay,
            LineInfo line,
            BundleBase base,
            List<VendorCandidate> selectedVendors) {}

    private record BundleBase(UUID confirmedReviewId, UUID prevDraftId) {}

    record ReapplyInput(LineInfo line, BundleBase base, VendorCandidate vendor) {}

    private record DraftReplayRow(
            UUID draftId,
            UUID lineId,
            String contextJson,
            int versionNo,
            String payloadHash,
            String contentJson) {}

    private record VendorCandidate(
            UUID rfqVendorId,
            long vendorId,
            String vendorName,
            String erpRfqNo,
            String supplierCode,
            UUID quoteId,
            String quoteStatus,
            boolean quoteIsLatest,
            BigDecimal finalAmount,
            BigDecimal unitPrice,
            LocalDate deliveryDate,
            Integer leadTimeDays,
            String vendorQuoteNo,
            LocalDate validUntil,
            OffsetDateTime quoteCreatedAt,
            OffsetDateTime receivedAt) {}

    private record ExistingDraft(
            UUID draftId,
            String status,
            int currentVersionNo,
            UUID quoteComparisonId,
            String context,
            String payloadHash) {}

    private record SavedDraft(UUID draftId, int versionNo, String payloadHash) {}

    private record DraftVersionRow(
            UUID draftId,
            int versionNo,
            String contextJson,
            String payloadHash,
            String contentJson) {}

    private record VendorMeta(long vendorId, String vendorName) {}

    private record LoadedDraft(
            LineInfo line,
            UUID draftId,
            int versionNo,
            String payloadHash,
            List<TargetItem> targets,
            List<ExcludedItem> excluded) {}
}
