package com.venfit.erp.port;

import com.venfit.erp.port.ErpModels.CompletedReceipts;
import com.venfit.erp.port.ErpModels.ItemResult;
import com.venfit.erp.port.ErpModels.PrCreate;
import com.venfit.erp.port.ErpModels.PrCreateOutcome;
import com.venfit.erp.port.ErpModels.PrDetail;
import com.venfit.erp.port.ErpModels.PrLookup;
import com.venfit.erp.port.ErpModels.PreflightResults;
import com.venfit.erp.port.ErpModels.QuotePreflight;
import com.venfit.erp.port.ErpModels.QuoteSend;
import com.venfit.erp.port.ErpModels.Submissions;
import com.venfit.erp.port.ErpModels.SupplierResult;
import com.venfit.erp.port.ErpModels.TransactionHistory;
import java.time.LocalDate;
import java.util.List;

public interface ErpConnector {

    String id();

    String defaultMailConnector();

    ItemResult items(String auth, String code, String name, String spec, String model);

    PrCreateOutcome createPurchaseRequest(String auth, String idempotencyKey, PrCreate request);

    PrDetail purchaseRequest(String auth, String prNo);

    PrLookup lookupPurchaseRequest(String auth, String requestKey);

    SupplierResult supplierByBizNo(String auth, String bizNo);

    SupplierResult supplierByCode(String auth, String supplierCode);

    TransactionHistory transactions(
            String auth, String bizNo, String itemCode, LocalDate from, LocalDate to);

    PreflightResults preflightQuotations(String auth, QuotePreflight request);

    Submissions sendQuotations(String auth, String idempotencyKey, QuoteSend batch);

    Submissions submissions(String auth, List<String> transferKeys, String siteCode);

    CompletedReceipts completedReceipts(String auth, LocalDate since, String cursor);
}
