package com.venfit.erp.web;

import static com.venfit.erp.port.ContractValues.bearer;
import static com.venfit.erp.port.ContractValues.required;
import static com.venfit.erp.port.ContractValues.validateKey;

import com.venfit.erp.ApiException;
import com.venfit.erp.Data;
import com.venfit.erp.port.ConnectorRegistry;
import com.venfit.erp.port.ErpModels.PrCreate;
import com.venfit.erp.port.ErpModels.PrReceipt;
import com.venfit.erp.port.ErpModels.PreflightResults;
import com.venfit.erp.port.ErpModels.QuotePreflight;
import com.venfit.erp.port.ErpModels.QuoteSend;
import com.venfit.erp.port.ErpModels.Submissions;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
class ErpWriteController {

    private final ConnectorRegistry registry;

    ErpWriteController(ConnectorRegistry registry) {
        this.registry = registry;
    }

    @PostMapping("/erp/v1/purchase-requests")
    ResponseEntity<Data<PrReceipt>> createPurchaseRequest(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestBody PrCreate request) {
        String auth = bearer(token);
        validateKey(key);
        var outcome = registry.erp().createPurchaseRequest(auth, key, request);
        return ResponseEntity.status(outcome.status()).body(new Data<>(outcome.receipt()));
    }

    @PostMapping("/erp/v1/quotations")
    Data<Submissions> sendQuotations(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestBody QuoteSend batch) {
        String auth = bearer(token);
        validateKey(key);
        if (batch.quotes() == null || batch.quotes().isEmpty()) {
            throw ApiException.validation();
        }
        return new Data<>(registry.erp().sendQuotations(auth, key, batch));
    }

    @PostMapping("/erp/v1/quotations/preflight")
    Data<PreflightResults> preflightQuotations(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @RequestBody QuotePreflight request) {
        String auth = bearer(token);
        if (request.quotes() == null || request.quotes().isEmpty()) {
            throw ApiException.validation();
        }
        for (var quote : request.quotes()) {
            if (quote == null) {
                throw ApiException.validation();
            }
            required(quote.supplierCode());
        }
        return new Data<>(registry.erp().preflightQuotations(auth, request));
    }
}
