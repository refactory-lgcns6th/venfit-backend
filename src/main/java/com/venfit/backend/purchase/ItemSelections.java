package com.venfit.backend.purchase;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.ErrorField;
import com.venfit.backend.erpclient.ErpClient.Item;
import com.venfit.backend.rfq.RfqLines;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** U-014 품목 확정과 수량 환산. ERP를 부르는 동안에는 초안을 잠그지 않고, 돌아온 뒤 버전을 다시 확인한다. */
@Service
class ItemSelections {

    private final Access access;
    private final JdbcClient jdbc;
    private final PrDrafts drafts;
    private final ErpItems items;
    private final JsonMapper json;
    private final TransactionTemplate tx;

    ItemSelections(
            Access access,
            JdbcClient jdbc,
            PrDrafts drafts,
            ErpItems items,
            JsonMapper json,
            PlatformTransactionManager transactions) {
        this.access = access;
        this.jdbc = jdbc;
        this.drafts = drafts;
        this.items = items;
        this.json = json;
        this.tx = new TransactionTemplate(transactions);
    }

    record Selection(
            JsonNode itemCode,
            UnitConversion.ManualConversion manualConversion,
            JsonNode unregistered,
            JsonNode candidatesChecked) {}

    record Selected(int versionNo, SelectedLine line) {}

    record SelectedLine(
            String erpItemCode,
            String lineStatus,
            @JsonInclude(JsonInclude.Include.NON_NULL) String erpQty,
            @JsonInclude(JsonInclude.Include.NON_NULL) String erpUom,
            @JsonInclude(JsonInclude.Include.NON_NULL) UnitConversion.Evidence conversionEvidence,
            @JsonInclude(JsonInclude.Include.NON_NULL) String holdReason) {}

    private record Line(String itemName, BigDecimal qty, String unit) {}

    /** 조회 근거. 환산에 쓴 ERP 기준을 나중에 확인할 수 있게 남긴다. */
    private record LookupRef(Item item, Instant lookedUpAt) {}

    Selected select(UUID id, UUID lineId, String requester, String ifMatch, Selection selection) {
        Line before = tx.execute(s -> line(id, lineId, requester, ifMatch));
        if (selection.unregistered() != null) {
            return unregistered(id, lineId, requester, ifMatch, selection, before.itemName());
        }
        if (selection.candidatesChecked() != null) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "후보 확인 여부는 미등록 요청에만 보낼 수 있습니다.",
                    List.of("candidatesChecked"));
        }
        JsonNode code = selection.itemCode();
        if (code == null || !code.isString() || !StringUtils.hasText(code.asString())) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED, "선택한 품목코드를 확인해 주세요.", List.of("itemCode"));
        }
        Item item = items.selected(access.erpToken(false), code.asString());
        return tx.execute(s -> {
            Line line = line(id, lineId, requester, ifMatch);
            var result =
                    UnitConversion.calculate(
                            line.qty(), line.unit(), item, selection.manualConversion());
            return save(id, lineId, item, result);
        });
    }

    private Selected unregistered(
            UUID id,
            UUID lineId,
            String requester,
            String ifMatch,
            Selection selection,
            String itemName) {
        JsonNode sent = selection.unregistered();
        if (!sent.isBoolean()
                || !sent.asBoolean()
                || selection.itemCode() != null
                || selection.manualConversion() != null) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "품목코드와 미등록 중 하나만 보내 주세요.",
                    List.of("unregistered"));
        }
        JsonNode checked = selection.candidatesChecked();
        if (checked != null && !checked.isBoolean()) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "후보 확인 여부를 확인해 주세요.",
                    List.of("candidatesChecked"));
        }
        if (!StringUtils.hasText(itemName)) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED,
                    "품목명을 먼저 입력해 주세요.",
                    List.of("itemName"),
                    List.of(new ErrorField("itemName", lineId)));
        }
        items.requireUnregistered(
                access.erpToken(false), itemName, checked != null && checked.asBoolean());
        return tx.execute(s -> {
            line(id, lineId, requester, ifMatch);
            return save(id, lineId, null, new UnitConversion.Result(null, null));
        });
    }

    /** 초안을 잠그고 버전을 확인한 뒤 품목행을 읽는다. 남의 구매요청이나 없는 행은 버전보다 먼저 404다. */
    private Line line(UUID id, UUID lineId, String requester, String ifMatch) {
        boolean belongs =
                jdbc.sql(
                                "SELECT EXISTS (SELECT 1 FROM venfit.purchase_request_line WHERE tenant_id = ? AND purchase_request_id = ? AND purchase_request_line_id = ?)")
                        .params(access.tenantId(), id, lineId)
                        .query(Boolean.class)
                        .single();
        if (!belongs) {
            throw RfqLines.notFound();
        }
        drafts.lock(id, requester, ifMatch);
        return jdbc.sql(
                        "SELECT item_name, requested_qty AS qty, requested_uom AS unit FROM venfit.purchase_request_line WHERE tenant_id = ? AND purchase_request_line_id = ? AND closed_at IS NULL")
                .params(access.tenantId(), lineId)
                .query(Line.class)
                .optional()
                .orElseThrow(RfqLines::notFound);
    }

    /** 이전 선택의 환산값과 근거, 보류 사유를 모두 새 결과로 바꾼다. 다른 답이 남은 행은 환산이 끝나도 답을 기다린다. item이 null이면 미등록이다. */
    private Selected save(UUID id, UUID lineId, Item item, UnitConversion.Result result) {
        var preview = result.preview();
        String status =
                jdbc.sql(
                                """
                                UPDATE venfit.purchase_request_line l SET erp_item_code = :code, item_lookup_ref = :ref::jsonb,
                                    erp_qty = :qty::numeric, erp_uom = :uom, conversion_evidence = :evidence::jsonb, hold_reason = :hold,
                                    missing_fields = CASE WHEN :code::text IS NULL THEN array_append(array_remove(l.missing_fields, 'erpItemCode'), 'erpItemCode')
                                        ELSE array_remove(l.missing_fields, 'erpItemCode') END,
                                    reconfirm_fields = array_remove(l.reconfirm_fields, 'erpItemCode'),
                                    line_status = CASE WHEN :code::text IS NULL THEN 'ITEM_UNREGISTERED'
                                        WHEN :hold::text IS NOT NULL THEN 'QTY_HOLD'
                                        WHEN cardinality(array_remove(l.missing_fields, 'erpItemCode')) > 0
                                          OR cardinality(array_remove(l.reconfirm_fields, 'erpItemCode')) > 0 THEN 'NEEDS_ANSWER'
                                        ELSE 'READY' END,
                                    updated_at = now()
                                WHERE l.tenant_id = :tenant AND l.purchase_request_line_id = :line
                                RETURNING l.line_status\
                                """)
                        .param("code", item == null ? null : item.itemCode())
                        .param(
                                "ref",
                                item == null
                                        ? null
                                        : json.writeValueAsString(
                                                new LookupRef(item, Instant.now())))
                        .param("qty", preview == null ? null : preview.erpQty())
                        .param("uom", preview == null ? null : preview.erpUom())
                        .param(
                                "evidence",
                                preview == null
                                        ? null
                                        : json.writeValueAsString(preview.conversionEvidence()))
                        .param("hold", result.holdReason())
                        .param("tenant", access.tenantId())
                        .param("line", lineId)
                        .query(String.class)
                        .single();
        return new Selected(
                drafts.saved(id).versionNo(),
                new SelectedLine(
                        item == null ? null : item.itemCode(),
                        status,
                        preview == null ? null : preview.erpQty(),
                        preview == null ? null : preview.erpUom(),
                        preview == null ? null : preview.conversionEvidence(),
                        result.holdReason()));
    }
}
