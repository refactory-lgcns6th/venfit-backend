package com.venfit.erp.vdf;

import static com.venfit.erp.vdf.VdfApi.PROCUREMENT;
import static com.venfit.erp.vdf.VdfApi.PRODUCT;
import static com.venfit.erp.vdf.VdfValues.bearer;
import static com.venfit.erp.vdf.VdfValues.decimal;
import static com.venfit.erp.vdf.VdfValues.equal;
import static com.venfit.erp.vdf.VdfValues.text;

import com.venfit.erp.ApiException;
import com.venfit.erp.Data;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = "venfit.erp.type", havingValue = "VDF")
class ItemController {

    private final VdfApi vdf;

    ItemController(VdfApi vdf) {
        this.vdf = vdf;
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
        String filter = code == null ? null : equal("Product", code);
        var products = vdf.read(PRODUCT, "A_Product", auth, filter);
        if (products.isEmpty()) {
            return new ItemResult("NONE", List.of());
        }
        var names = fields(PRODUCT, "A_ProductDescription", "ProductDescription", auth, filter);
        var specs = fields(PROCUREMENT, "A_ProductSpecification", "Specification", auth, filter);
        var orderUnits =
                fields(PRODUCT, "A_ProductProcurement", "PurchaseOrderQuantityUnit", auth, filter);
        var packages = new LinkedHashMap<String, PackageRule>();
        for (var row : vdf.read(PRODUCT, "A_ProductUnitsOfMeasure", auth, filter)) {
            if (row.get("AlternativeUnit") instanceof String unit && !unit.isBlank()) {
                try {
                    String qty =
                            VdfValues.qty(
                                    decimal(row, "QuantityNumerator")
                                            .divide(decimal(row, "QuantityDenominator")));
                    packages.put(text(row, "Product"), new PackageRule(unit, qty));
                } catch (ArithmeticException e) {
                    throw ApiException.unavailable();
                }
            }
        }
        List<Item> items =
                products.stream()
                        .filter(row -> code == null || code.equals(row.get("Product")))
                        .map(row -> {
                            String itemCode = text(row, "Product");
                            return new Item(
                                    itemCode,
                                    names.get(itemCode),
                                    specs.get(itemCode),
                                    orderUnits.getOrDefault(itemCode, text(row, "BaseUnit")),
                                    packages.get(itemCode));
                        })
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

    private Map<String, String> fields(
            String service, String entity, String field, String auth, String filter) {
        var values = new LinkedHashMap<String, String>();
        for (var row : vdf.read(service, entity, auth, filter)) {
            if (row.get(field) instanceof String value && !value.isBlank()) {
                values.putIfAbsent(text(row, "Product"), value);
            }
        }
        return values;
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
