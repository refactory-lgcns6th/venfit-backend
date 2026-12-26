package com.venfit.erp.dodam;

import static com.venfit.erp.dodam.DodamValues.bearer;
import static com.venfit.erp.dodam.DodamValues.date;
import static com.venfit.erp.dodam.DodamValues.nullableText;
import static com.venfit.erp.dodam.DodamValues.qtyFromMilli;
import static com.venfit.erp.dodam.DodamValues.scaledFromKrwMinor;
import static com.venfit.erp.dodam.DodamValues.text;
import static com.venfit.erp.dodam.DodamValues.wholeNumber;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.erp.ApiException;
import com.venfit.erp.Data;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = "venfit.erp.type", havingValue = "DODAM")
class DodamSupplierTransactionsController {

    private final DodamApi dodam;
    private final DodamConfig config;
    private final DodamSupplierController suppliers;
    private final DodamItemController items;

    DodamSupplierTransactionsController(
            DodamApi dodam,
            DodamConfig config,
            DodamSupplierController suppliers,
            DodamItemController items) {
        this.dodam = dodam;
        this.config = config;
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
        var rows = dodam.purchaseHistory(config.siteCode(), auth, supplier.code(), itemCode);
        if (rows == null || rows.stream().anyMatch(Objects::isNull)) {
            throw ApiException.unavailable();
        }
        Map<String, String> catalogNames = null;
        var records = new ArrayList<Transaction>();
        for (var row : rows) {
            LocalDate ordered = date(text(row, "ordered_on"));
            if ((start != null && ordered.isBefore(start))
                    || (end != null && ordered.isAfter(end))) {
                continue;
            }
            long orderedMilli = wholeNumber(row, "ordered_qty_milli");
            if (orderedMilli <= 0) {
                throw ApiException.unavailable();
            }
            long receivedMilli = wholeNumber(row, "received_qty_milli");
            if (receivedMilli < 0) {
                throw ApiException.unavailable();
            }
            String currency = text(row, "currency");
            String unitPrice = null;
            if ("KRW".equals(currency)) {
                long priceMinor = wholeNumber(row, "unit_price_minor");
                if (priceMinor < 0) {
                    throw ApiException.unavailable();
                }
                unitPrice = scaledFromKrwMinor(priceMinor);
            }
            String lastReceived = nullableText(row, "last_received_at");
            Long leadTime =
                    receivedMilli >= orderedMilli && lastReceived != null && !lastReceived.isBlank()
                            ? ChronoUnit.DAYS.between(ordered, date(lastReceived))
                            : null;
            String code = nullableText(row, "item_code");
            if (code != null && code.isBlank()) {
                code = null;
            }
            String name = nullableText(row, "item_name");
            if (name == null || name.isBlank()) {
                if (code == null) {
                    name = "미확인";
                } else {
                    if (catalogNames == null) {
                        catalogNames = items.standardNames(auth);
                    }
                    name = catalogNames.getOrDefault(code, "미확인");
                }
            }
            records.add(
                    new Transaction(
                            ordered,
                            code,
                            name,
                            qtyFromMilli(orderedMilli),
                            unitPrice,
                            leadTime,
                            ordered));
        }
        return new Data<>(new History(records.isEmpty() ? "NONE" : "FOUND", records));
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
