package com.venfit.erp.dodam;

import static com.venfit.erp.dodam.DodamValues.bearer;
import static com.venfit.erp.dodam.DodamValues.nullableText;
import static com.venfit.erp.dodam.DodamValues.text;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.erp.ApiException;
import com.venfit.erp.Data;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = "venfit.erp.type", havingValue = "DODAM")
@RequestMapping("/erp/v1/suppliers")
class DodamSupplierController {

    private final DodamApi dodam;
    private final DodamConfig config;

    DodamSupplierController(DodamApi dodam, DodamConfig config) {
        this.dodam = dodam;
        this.config = config;
    }

    @GetMapping("/{bizNo}")
    Data<SupplierResult> byBusinessNumber(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @PathVariable String bizNo) {
        String auth = bearer(token);
        return new Data<>(result(findBusiness(auth, bizNo)));
    }

    @GetMapping
    Data<SupplierResult> bySupplierCode(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @RequestParam String supplierCode) {
        String auth = bearer(token);
        if (supplierCode.isBlank()) {
            throw ApiException.validation();
        }
        var matches =
                readVendors(auth).stream()
                        .filter(row -> supplierCode.equals(text(row, "vendor_code")))
                        .toList();
        return new Data<>(result(single(matches)));
    }

    Supplier findBusiness(String auth, String bizNo) {
        String digits = bizNo.replaceAll("[^0-9]", "");
        if (digits.length() != 10) {
            throw ApiException.validation();
        }
        var matches =
                readVendors(auth).stream()
                        .filter(row -> {
                            String value = nullableText(row, "biz_no");
                            return value != null && digits.equals(value.replaceAll("[^0-9]", ""));
                        })
                        .toList();
        return single(matches);
    }

    private List<Map<String, Object>> readVendors(String auth) {
        var rows = dodam.vendors(config.siteCode(), auth);
        if (rows == null || rows.stream().anyMatch(Objects::isNull)) {
            throw ApiException.unavailable();
        }
        return rows;
    }

    private static Supplier single(List<Map<String, Object>> matches) {
        if (matches.isEmpty()) {
            return null;
        }
        if (matches.size() != 1) {
            throw ApiException.unavailable();
        }
        var row = matches.getFirst();
        String code = text(row, "vendor_code");
        boolean blocked =
                switch (text(row, "use_yn")) {
                    case "Y" -> false;
                    case "N" -> true;
                    default -> throw ApiException.unavailable();
                };
        return new Supplier(code, blocked);
    }

    private static SupplierResult result(Supplier supplier) {
        if (supplier == null) {
            return new SupplierResult(null, false, false, null, List.of());
        }
        return new SupplierResult(
                supplier.code(),
                true,
                !supplier.blocked(),
                supplier.blocked() ? "PURCHASING_BLOCKED" : null,
                List.of());
    }

    record Supplier(String code, boolean blocked) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record SupplierResult(
            String supplierCode,
            boolean registered,
            boolean tradable,
            String restriction,
            List<Object> contacts) {}
}
