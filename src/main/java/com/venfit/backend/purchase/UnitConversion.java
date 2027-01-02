package com.venfit.backend.purchase;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.erpclient.ErpClient.Item;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import org.springframework.util.StringUtils;
import tools.jackson.databind.JsonNode;

final class UnitConversion {
    private static final Map<String, String> UNIT_ALIASES =
            Map.of("개", "EA", "박스", "BOX", "BX", "BOX", "롤", "RL", "세트", "SET");

    private UnitConversion() {}

    static Result calculate(BigDecimal qty, String unit, Item item, ManualConversion manual) {
        String orderUnit = item.orderUnit();
        boolean sameOrderUnit = sameUnit(unit, orderUnit);
        var pack = item.packageRule();
        boolean matchingPack = pack != null && sameUnit(unit, pack.unit());
        if (manual != null
                && (sameOrderUnit
                        || pack != null
                        || manual.quantityPerUnit() == null
                        || !manual.quantityPerUnit().isString()
                        || !manual.quantityPerUnit().asString().matches("[0-9]+\\.[0-9]{3}")
                        || manual.unit() == null
                        || !manual.unit().isString()
                        || !sameUnit(orderUnit, manual.unit().asString()))) {
            throw invalidManual();
        }
        if (!StringUtils.hasText(unit) || !StringUtils.hasText(orderUnit)) {
            return new Result(null, "UNIT_UNKNOWN");
        }

        BigDecimal factor = BigDecimal.ONE;
        String kind = "ERP_PACK";
        if (manual != null) {
            factor = new BigDecimal(manual.quantityPerUnit().asString());
            if (factor.signum() <= 0) {
                throw invalidManual();
            }
            kind = "REQUESTER_ANSWER";
        } else if (!sameOrderUnit) {
            if (!matchingPack
                    || pack.qty() == null
                    || !pack.qty().matches("[0-9]+(\\.[0-9]{1,3})?")) {
                return new Result(null, "CONVERSION_UNKNOWN");
            }
            factor = new BigDecimal(pack.qty());
        }
        if (qty == null || qty.signum() <= 0 || factor.signum() <= 0) {
            return new Result(null, "CONVERSION_UNKNOWN");
        }

        BigDecimal converted = qty.multiply(factor);
        Integer decimals = item.orderUnitDecimals();
        int scale = converted.stripTrailingZeros().scale();
        if (decimals == null && scale > 0) {
            return new Result(null, "PRECISION_UNKNOWN");
        }
        // API 수량 형식과 초안의 주문 수량이 받아들이는 범위에서만 확정한다.
        if (decimals != null && (decimals < 0 || scale > decimals)
                || scale > 3
                || converted.precision() - converted.scale() > 15) {
            return new Result(null, "INEXACT_CONVERSION");
        }
        return new Result(
                new Preview(
                        converted.setScale(3, RoundingMode.UNNECESSARY).toPlainString(),
                        orderUnit,
                        new Evidence(
                                kind,
                                item.itemCode(),
                                unit,
                                orderUnit,
                                factor.setScale(3, RoundingMode.UNNECESSARY).toPlainString())),
                null);
    }

    private static boolean sameUnit(String left, String right) {
        return StringUtils.hasText(left)
                && StringUtils.hasText(right)
                && UNIT_ALIASES
                        .getOrDefault(left, left)
                        .equals(UNIT_ALIASES.getOrDefault(right, right));
    }

    private static ApiException invalidManual() {
        return new ApiException(
                ErrorCode.VALIDATION_FAILED, "포장당 수량과 단위를 확인해 주세요.", List.of("manualConversion"));
    }

    record ManualConversion(JsonNode quantityPerUnit, JsonNode unit) {}

    record Preview(String erpQty, String erpUom, Evidence conversionEvidence) {}

    record Evidence(
            String kind,
            String itemCode,
            String fromUnit,
            String toUnit,
            String conversionFactor) {}

    record Result(Preview preview, String holdReason) {}
}
