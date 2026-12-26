package com.venfit.erp.vdf;

import static com.venfit.erp.vdf.VdfApi.PROCUREMENT;
import static com.venfit.erp.vdf.VdfValues.bearer;
import static com.venfit.erp.vdf.VdfValues.equal;
import static com.venfit.erp.vdf.VdfValues.text;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.erp.ApiException;
import com.venfit.erp.Data;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = "venfit.erp.type", havingValue = "VDF")
@RequestMapping("/erp/v1/suppliers")
class SupplierController {

    private static final String PARTNER = "API_BUSINESS_PARTNER";

    private final VdfApi vdf;

    SupplierController(VdfApi vdf) {
        this.vdf = vdf;
    }

    @GetMapping("/{bizNo}")
    Data<SupplierResult> byBusinessNumber(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @PathVariable String bizNo) {
        String auth = bearer(token);
        return new Data<>(details(auth, findBusiness(auth, bizNo)));
    }

    @GetMapping
    Data<SupplierResult> bySupplierCode(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @RequestParam String supplierCode) {
        String auth = bearer(token);
        if (supplierCode.isBlank()) {
            throw ApiException.validation();
        }
        return new Data<>(details(auth, findSupplier(auth, supplierCode)));
    }

    Supplier findBusiness(String auth, String bizNo) {
        String digits = bizNo.replaceAll("[^0-9]", "");
        if (digits.length() != 10) {
            throw ApiException.validation();
        }
        var codes =
                vdf
                        .read(
                                PARTNER,
                                "A_BusinessPartnerTaxNumber",
                                auth,
                                equal("BPTaxNumber", digits))
                        .stream()
                        .filter(row ->
                                digits.equals(text(row, "BPTaxNumber").replaceAll("[^0-9]", "")))
                        .map(row -> text(row, "BusinessPartner"))
                        .distinct()
                        .toList();
        if (codes.size() > 1) {
            throw ApiException.unavailable();
        }
        return codes.isEmpty() ? null : findSupplier(auth, codes.getFirst());
    }

    private Supplier findSupplier(String auth, String code) {
        String filter = equal("Supplier", code);
        var suppliers =
                vdf.read(PARTNER, "A_Supplier", auth, filter).stream()
                        .filter(row -> code.equals(text(row, "Supplier")))
                        .toList();
        if (suppliers.isEmpty()) {
            return null;
        }
        if (suppliers.size() != 1) {
            throw ApiException.unavailable();
        }
        boolean blocked =
                flag(suppliers.getFirst(), "PurchasingIsBlocked")
                        || vdf.read(PARTNER, "A_SupplierPurchasingOrg", auth, filter).stream()
                                .anyMatch(row -> flag(row, "PurchasingIsBlockedForSupplier"));
        return new Supplier(code, blocked);
    }

    private SupplierResult details(String auth, Supplier supplier) {
        if (supplier == null) {
            return new SupplierResult(null, false, false, null, List.of());
        }
        var contacts =
                vdf
                        .read(
                                PROCUREMENT,
                                "A_SupplierContact",
                                auth,
                                equal("Supplier", supplier.code()))
                        .stream()
                        .map(row ->
                                new Contact(
                                        text(row, "ContactCode"),
                                        text(row, "ContactName"),
                                        text(row, "EmailAddress")))
                        .toList();
        return new SupplierResult(
                supplier.code(),
                true,
                !supplier.blocked(),
                supplier.blocked() ? "PURCHASING_BLOCKED" : null,
                contacts);
    }

    private static boolean flag(Map<String, Object> row, String field) {
        if (row.get(field) instanceof Boolean value) {
            return value;
        }
        throw ApiException.unavailable();
    }

    record Supplier(String code, boolean blocked) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record SupplierResult(
            String supplierCode,
            boolean registered,
            boolean tradable,
            String restriction,
            List<Contact> contacts) {}

    record Contact(String contactCode, String name, String email) {}
}
