package com.venfit.erp.vdf;

import static com.venfit.erp.vdf.VdfApi.PROCUREMENT;
import static com.venfit.erp.vdf.VdfValues.bearer;
import static com.venfit.erp.vdf.VdfValues.date;
import static com.venfit.erp.vdf.VdfValues.decimal;
import static com.venfit.erp.vdf.VdfValues.equal;
import static com.venfit.erp.vdf.VdfValues.text;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.erp.ApiException;
import com.venfit.erp.Data;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = "venfit.erp.type", havingValue = "VDF")
class SupplierTransactionsController {

    private final VdfApi vdf;
    private final SupplierController suppliers;
    private final ItemController items;

    SupplierTransactionsController(VdfApi vdf, SupplierController suppliers, ItemController items) {
        this.vdf = vdf;
        this.suppliers = suppliers;
        this.items = items;
    }

    @GetMapping("/erp/v1/suppliers/{bizNo}/transactions")
    Data<History> transactions(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @PathVariable String bizNo,
            @RequestParam(required = false) String itemCode,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {
        String auth = bearer(token);
        LocalDate start = boundary(from);
        LocalDate end = boundary(to);
        if ((start != null && end != null && start.isAfter(end))
                || (itemCode != null && itemCode.isBlank())) {
            throw ApiException.validation();
        }
        var supplier = suppliers.findBusiness(auth, bizNo);
        if (supplier == null) {
            return new Data<>(new History("NONE", List.of()));
        }
        if (supplier.blocked()) {
            return new Data<>(new History("RESTRICTED", List.of()));
        }
        String filter = equal("Supplier", supplier.code());
        if (itemCode != null) {
            filter += " and " + equal("Material", itemCode);
        }
        var names = new HashMap<String, String>();
        var records = new ArrayList<Transaction>();
        for (var row : vdf.read(PROCUREMENT, "A_PurchaseOrderHistory", auth, filter)) {
            LocalDate ordered = date(text(row, "OrderDate"));
            if ((start != null && ordered.isBefore(start))
                    || (end != null && ordered.isAfter(end))) {
                continue;
            }
            // 카탈로그에 없는 품목은 VDF가 Material을 비워 준다.
            String code = VdfValues.nullableText(row, "Material");
            String qty = VdfValues.qty(decimal(row, "OrderQuantity"));
            var priceBasis = decimal(row, "PriceBasisQuantity");
            if (priceBasis.signum() <= 0) {
                throw ApiException.unavailable();
            }
            // 응답에 통화가 없어 원화가 아닌 단가는 비운다.
            String unitPrice =
                    "KRW".equals(text(row, "Currency"))
                            ? decimal(row, "NetPriceAmount")
                                    .divide(priceBasis, 2, RoundingMode.HALF_UP)
                                    .toPlainString()
                            : null;
            String delivery = VdfValues.nullableText(row, "AgreedDeliveryDate");
            Long leadTime =
                    delivery == null ? null : ChronoUnit.DAYS.between(ordered, date(delivery));
            String name =
                    code == null || code.isBlank()
                            ? "미확인"
                            : names.computeIfAbsent(code, material -> itemName(auth, material));
            records.add(new Transaction(ordered, code, name, qty, unitPrice, leadTime, ordered));
        }
        return new Data<>(new History(records.isEmpty() ? "NONE" : "FOUND", records));
    }

    private String itemName(String auth, String code) {
        var matches = items.search(auth, code, null, null, null).items();
        if (matches.size() == 1 && matches.getFirst().standardName() != null) {
            return matches.getFirst().standardName();
        }
        return "미확인";
    }

    private static LocalDate boundary(String value) {
        if (value == null) {
            return null;
        }
        try {
            if (value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
                return LocalDate.parse(value);
            }
        } catch (DateTimeParseException e) {
            throw ApiException.validation();
        }
        throw ApiException.validation();
    }

    record History(String status, List<Transaction> records) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Transaction(
            LocalDate date,
            String itemCode,
            String itemName,
            String qty,
            String unitPrice,
            Long leadTimeDays,
            LocalDate appliedAt) {}
}
