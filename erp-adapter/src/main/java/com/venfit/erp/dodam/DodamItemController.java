package com.venfit.erp.dodam;

import static com.venfit.erp.dodam.DodamValues.bearer;
import static com.venfit.erp.dodam.DodamValues.nullableText;
import static com.venfit.erp.dodam.DodamValues.nullableWholeNumber;
import static com.venfit.erp.dodam.DodamValues.qtyFromMilli;
import static com.venfit.erp.dodam.DodamValues.text;

import com.venfit.erp.ApiException;
import com.venfit.erp.Data;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = "venfit.erp.type", havingValue = "DODAM")
class DodamItemController {

    private final DodamApi dodam;
    private final DodamConfig config;

    DodamItemController(DodamApi dodam, DodamConfig config) {
        this.dodam = dodam;
        this.config = config;
    }

    @GetMapping("/erp/v1/items")
    Data<ItemResult> items(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @RequestParam(required = false) String code,
            @RequestParam(required = false) String name,
            @RequestParam(required = false) String spec,
            @RequestParam(required = false) String model) {
        String auth = bearer(token);
        code = present(code);
        name = present(name);
        spec = present(spec);
        model = present(model);
        if (code == null && name == null && spec == null && model == null) {
            throw ApiException.validation();
        }
        return new Data<>(search(auth, code, name, spec, model));
    }

    ItemResult search(String auth, String code, String name, String spec, String model) {
        var rows = readItems(auth);
        List<Item> items =
                rows.stream()
                        .map(DodamItemController::toItem)
                        .filter(item -> code == null || code.equals(item.itemCode()))
                        .filter(item ->
                                name == null
                                        || (item.standardName() != null
                                                && normalizedName(item.standardName())
                                                        .contains(normalizedName(name))))
                        .filter(item -> includes(item.spec(), spec) && includes(item.spec(), model))
                        .toList();
        String result =
                switch (items.size()) {
                    case 0 -> "NONE";
                    case 1 -> "SINGLE";
                    default -> "MULTIPLE";
                };
        return new ItemResult(result, items);
    }

    Map<String, String> standardNames(String auth) {
        var names = new LinkedHashMap<String, String>();
        for (var row : readItems(auth)) {
            String code = text(row, "item_code");
            String name = nullableText(row, "name");
            if (name != null && !name.isBlank()) {
                names.putIfAbsent(code, name);
            }
        }
        return names;
    }

    Map<String, String> orderUnits(String auth) {
        var units = new LinkedHashMap<String, String>();
        for (var row : readItems(auth)) {
            units.putIfAbsent(text(row, "item_code"), text(row, "uom_code"));
        }
        return units;
    }

    private List<Map<String, Object>> readItems(String auth) {
        var rows = dodam.items(config.siteCode(), auth);
        if (rows == null || rows.stream().anyMatch(Objects::isNull)) {
            throw ApiException.unavailable();
        }
        return rows;
    }

    private static Item toItem(Map<String, Object> row) {
        String itemCode = text(row, "item_code");
        String standardName = nullableText(row, "name");
        String spec = nullableText(row, "spec");
        String orderUnit = text(row, "uom_code");
        String packUnit = present(nullableText(row, "pack_uom_code"));
        Long packQtyMilli = nullableWholeNumber(row, "pack_qty_milli");
        PackageRule packageRule = null;
        if (packUnit != null && packQtyMilli != null) {
            if (packQtyMilli <= 0) {
                throw ApiException.unavailable();
            }
            packageRule = new PackageRule(packUnit, qtyFromMilli(packQtyMilli));
        }
        return new Item(itemCode, standardName, spec, orderUnit, packageRule);
    }

    private static boolean includes(String value, String query) {
        return query == null || (value != null && value.contains(query));
    }

    private static String present(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String normalizedName(String value) {
        return value.replaceAll("(?U)\\s+", "").toLowerCase(Locale.ROOT);
    }

    record ItemResult(String result, List<Item> items) {}

    record Item(
            String itemCode,
            String standardName,
            String spec,
            String orderUnit,
            PackageRule packageRule) {}

    record PackageRule(String unit, String qty) {}
}
