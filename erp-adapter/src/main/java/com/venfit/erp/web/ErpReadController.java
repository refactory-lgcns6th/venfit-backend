package com.venfit.erp.web;

import static com.venfit.erp.port.ContractValues.bearer;
import static com.venfit.erp.port.ContractValues.bizNo;
import static com.venfit.erp.port.ContractValues.boundaryDate;
import static com.venfit.erp.port.ContractValues.isReference;
import static com.venfit.erp.port.ContractValues.present;
import static com.venfit.erp.port.ContractValues.required;
import static com.venfit.erp.port.ContractValues.validateKey;

import com.venfit.erp.ApiException;
import com.venfit.erp.Data;
import com.venfit.erp.port.ConnectorRegistry;
import com.venfit.erp.port.ErpModels.CompletedReceipts;
import com.venfit.erp.port.ErpModels.ItemResult;
import com.venfit.erp.port.ErpModels.PrDetail;
import com.venfit.erp.port.ErpModels.PrLookup;
import com.venfit.erp.port.ErpModels.Submissions;
import com.venfit.erp.port.ErpModels.SupplierResult;
import com.venfit.erp.port.ErpModels.TransactionHistory;
import java.time.LocalDate;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class ErpReadController {

    private final ConnectorRegistry registry;

    ErpReadController(ConnectorRegistry registry) {
        this.registry = registry;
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
        return new Data<>(registry.erp().items(auth, code, name, spec, model));
    }

    @GetMapping("/erp/v1/purchase-requests/{prNo}")
    Data<PrDetail> purchaseRequest(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @PathVariable String prNo) {
        String auth = bearer(token);
        return new Data<>(registry.erp().purchaseRequest(auth, prNo));
    }

    @GetMapping("/erp/v1/purchase-requests")
    Data<PrLookup> lookupPurchaseRequest(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @RequestParam String requestKey) {
        String auth = bearer(token);
        validateKey(requestKey);
        return new Data<>(registry.erp().lookupPurchaseRequest(auth, requestKey));
    }

    @GetMapping("/erp/v1/suppliers/{bizNo}")
    Data<SupplierResult> supplierByBizNo(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @PathVariable String bizNo) {
        String auth = bearer(token);
        return new Data<>(registry.erp().supplierByBizNo(auth, bizNo(bizNo)));
    }

    @GetMapping("/erp/v1/suppliers")
    Data<SupplierResult> supplierByCode(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @RequestParam String supplierCode) {
        String auth = bearer(token);
        required(supplierCode);
        return new Data<>(registry.erp().supplierByCode(auth, supplierCode));
    }

    @GetMapping("/erp/v1/suppliers/{bizNo}/transactions")
    Data<TransactionHistory> transactions(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @PathVariable String bizNo,
            @RequestParam(required = false) String itemCode,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {
        String auth = bearer(token);
        LocalDate start = boundaryDate(from);
        LocalDate end = boundaryDate(to);
        if ((start != null && end != null && start.isAfter(end))
                || (itemCode != null && itemCode.isBlank())) {
            throw ApiException.validation();
        }
        return new Data<>(registry.erp().transactions(auth, bizNo(bizNo), itemCode, start, end));
    }

    @GetMapping("/erp/v1/submissions")
    Data<Submissions> submissions(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @RequestParam List<String> transferKeys,
            @RequestParam(required = false) String siteCode) {
        String auth = bearer(token);
        if (transferKeys.isEmpty() || transferKeys.stream().anyMatch(key -> !isReference(key))) {
            throw ApiException.validation();
        }
        return new Data<>(registry.erp().submissions(auth, transferKeys, siteCode));
    }

    @GetMapping("/erp/v1/completed-receipts")
    Data<CompletedReceipts> completedReceipts(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @RequestParam(required = false) String since,
            @RequestParam(required = false) String cursor) {
        String auth = bearer(token);
        LocalDate sinceDate = boundaryDate(since);
        return new Data<>(registry.erp().completedReceipts(auth, sinceDate, cursor));
    }
}
