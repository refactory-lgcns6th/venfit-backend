package com.venfit.backend.purchase;

import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.Data;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.ToolCallers;
import com.venfit.backend.common.ToolCallers.Agent;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.erpclient.ErpClient;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;

/** 요청자의 ERP 품목 조회 도구. 후보만 돌려주고 저장하지 않는다. */
@RestController
class ItemToolController {

    private final ErpClient erp;

    private final Access access;
    private final JdbcClient jdbc;

    ItemToolController(ErpClient erp, Access access, JdbcClient jdbc) {
        this.erp = erp;
        this.access = access;
        this.jdbc = jdbc;
    }

    /** T-02. 조회 실패를 후보 없음(NONE)으로 답하지 않는다. 검색 조건이 하나도 없으면 어댑터가 VALIDATION_FAILED로 거절한다. */
    @ToolCallers(value = Agent.INTAKE, role = Role.REQUESTER)
    @GetMapping("/tools/v1/erp/items")
    Data<ErpClient.Items> items(
            @RequestAttribute(ToolRun.NAME) ToolRun run,
            @RequestParam(required = false) String name,
            @RequestParam(required = false) String spec,
            @RequestParam(required = false) String model,
            @RequestParam(required = false) String code) {
        return lookup(run, name, spec, model, code);
    }

    /** T-27. 실행에서 확인한 품목행의 원수량과 단위로 주문 수량을 미리 계산한다. */
    @ToolCallers(value = Agent.INTAKE, role = Role.REQUESTER)
    @PostMapping("/tools/v1/purchase-request-lines/{purchaseRequestLineId}/uom-conversion")
    Data<UnitConversion.Preview> preview(
            @RequestAttribute(ToolRun.NAME) ToolRun run,
            @PathVariable UUID purchaseRequestLineId,
            @RequestHeader("X-Pr-Line-Id") UUID headerLineId,
            @RequestBody Selection selection) {
        if (!purchaseRequestLineId.equals(headerLineId)) {
            throw notFound();
        }
        var line =
                jdbc.sql(
                                """
                                SELECT l.requested_qty AS qty, l.requested_uom AS unit,
                                       l.closed_at IS NOT NULL OR p.status IN ('CANCELLED', 'DELETED') AS closed
                                FROM venfit.purchase_request_line l
                                JOIN venfit.purchase_request p ON p.purchase_request_id = l.purchase_request_id
                                    AND p.tenant_id = l.tenant_id
                                WHERE l.purchase_request_line_id = ? AND l.tenant_id = ?
                                  AND p.requester_emp_no = ?
                                """)
                        .params(purchaseRequestLineId, access.tenantId(), run.actor())
                        .query(Line.class)
                        .optional()
                        .orElseThrow(ItemToolController::notFound);
        if (line.closed()) {
            throw new ApiException(ErrorCode.LINE_CLOSED, "종료된 품목행입니다.");
        }
        if (selection.itemCode() == null
                || !selection.itemCode().isString()
                || !StringUtils.hasText(selection.itemCode().asString())) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED, "선택한 품목코드를 확인해 주세요.", List.of("itemCode"));
        }
        var item = selectedItem(run, selection.itemCode().asString());
        var conversion =
                UnitConversion.calculate(
                        line.qty(), line.unit(), item, selection.manualConversion());
        if (conversion.preview() == null) {
            throw new ApiException(
                    ErrorCode.CONVERSION_UNKNOWN, "포장당 수량이나 ERP 주문 단위의 허용 정밀도를 확인해 주세요.");
        }
        return new Data<>(conversion.preview());
    }

    private ErpClient.Item selectedItem(ToolRun run, String code) {
        var data = lookup(run, null, null, null, code).data();
        var items = data.items();
        if (items == null
                || items.stream().anyMatch(item -> item == null || !code.equals(item.itemCode()))) {
            throw unavailable();
        }
        String expectedResult =
                items.isEmpty() ? "NONE" : items.size() == 1 ? "SINGLE" : "MULTIPLE";
        if (!expectedResult.equals(data.result())) {
            throw unavailable();
        }
        if (items.isEmpty()) {
            throw new ApiException(ErrorCode.ITEM_NOT_FOUND, "ERP 품목을 다시 선택해 주세요.");
        }
        if (items.size() > 1) {
            throw new ApiException(
                    ErrorCode.ITEM_AMBIGUOUS, "일치하는 ERP 품목이 여러 건입니다. 품목을 다시 선택해 주세요.");
        }
        return items.getFirst();
    }

    private Data<ErpClient.Items> lookup(
            ToolRun run, String name, String spec, String model, String code) {
        try {
            var found = erp.items(access.erpToken(run), name, spec, model, code);
            if (found == null || found.data() == null || found.data().result() == null) {
                throw unavailable();
            }
            return found;
        } catch (ApiException e) {
            // 어댑터의 404는 우리 쪽 대상이 없다는 뜻이 아니다
            throw e.code() == ErrorCode.NOT_FOUND ? unavailable() : e;
        } catch (RestClientException e) {
            throw unavailable();
        }
    }

    private static ApiException unavailable() {
        return new ApiException(ErrorCode.ERP_UNAVAILABLE, "ERP 품목을 확인하지 못했습니다.");
    }

    private static ApiException notFound() {
        return new ApiException(ErrorCode.NOT_FOUND, "대상을 찾을 수 없습니다.");
    }

    record Selection(JsonNode itemCode, UnitConversion.ManualConversion manualConversion) {}

    private record Line(BigDecimal qty, String unit, boolean closed) {}
}
