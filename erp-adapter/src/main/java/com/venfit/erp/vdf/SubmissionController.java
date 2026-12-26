package com.venfit.erp.vdf;

import static com.venfit.erp.vdf.VdfApi.PROCUREMENT;
import static com.venfit.erp.vdf.VdfValues.bearer;
import static com.venfit.erp.vdf.VdfValues.equal;
import static com.venfit.erp.vdf.VdfValues.text;

import com.venfit.erp.ApiException;
import com.venfit.erp.Data;
import com.venfit.erp.vdf.QuotationController.Submission;
import com.venfit.erp.vdf.QuotationController.Submissions;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.HttpClientErrorException;

@RestController
@ConditionalOnProperty(name = "venfit.erp.type", havingValue = "VDF")
class SubmissionController {

    private final VdfApi vdf;

    SubmissionController(VdfApi vdf) {
        this.vdf = vdf;
    }

    @GetMapping("/erp/v1/submissions")
    Data<Submissions> submissions(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @RequestParam List<String> transferKeys) {
        String auth = bearer(token);
        if (transferKeys.isEmpty()
                || transferKeys.stream().anyMatch(key -> !key.matches("[A-Za-z0-9_-]{1,64}"))) {
            throw ApiException.validation();
        }
        return new Data<>(
                new Submissions(transferKeys.stream().map(key -> lookup(auth, key)).toList()));
    }

    private Submission lookup(String auth, String key) {
        List<Map<String, Object>> records;
        String filter = equal("ExternalReference", key);
        try {
            records = vdf.read(PROCUREMENT, "A_IntegrationDocument", auth, filter);
        } catch (HttpClientErrorException.NotFound e) {
            return missing(key);
        }
        if (records.isEmpty()) {
            return missing(key);
        }
        var receipt = only(records);
        if (!key.equals(text(receipt, "ExternalReference"))) {
            throw ApiException.unavailable();
        }
        if (!"QUOTE".equals(text(receipt, "Operation"))) {
            return missing(key);
        }
        return switch (text(receipt, "Status")) {
            case "rejected" ->
                    new Submission(key, null, "REJECTED", null, null, null, rejectionCode(receipt));
            case "accepted" -> accepted(auth, key, filter, receipt);
            default -> throw ApiException.unavailable();
        };
    }

    private Submission accepted(
            String auth, String key, String filter, Map<String, Object> receipt) {
        String number = text(receipt, "SupplierQuotation");
        int revision = revision(receipt);
        if (!number.matches("[0-9]{10}")) {
            throw ApiException.unavailable();
        }
        var snapshot =
                only(
                        vdf.read(
                                PROCUREMENT,
                                "A_SupplierQuotationHistory",
                                auth,
                                filter + " and " + equal("Revision", Integer.toString(revision))));
        if (!key.equals(text(snapshot, "ExternalReference"))
                || !number.equals(text(snapshot, "SupplierQuotation"))
                || revision != revision(snapshot)) {
            throw ApiException.unavailable();
        }
        if (!(snapshot.get("Items") instanceof List<?> items)
                || items.size() != 1
                || !(items.getFirst() instanceof Map<?, ?> item)) {
            throw ApiException.unavailable();
        }
        String supplier = text(snapshot, "Supplier");
        var content = new LinkedHashMap<String, Object>();
        content.put("transferKey", key);
        content.put("supplierCode", supplier);
        content.put("rfqNo", text(snapshot, "RequestForQuotation"));
        content.put("quotedOn", text(snapshot, "QuotationSubmissionDate"));
        content.put("lineNo", text(item, "PurchaseRequisitionItem"));
        content.put("uom", text(item, "OrderQuantityUnit"));
        content.put("qty", scaled(item, "ScheduleLineOrderQuantity", 3));
        content.put("finalAmount", scaled(item, "QuotedTotalAmount", 2));
        copy(content, "deliveryDate", item, "ScheduleLineDeliveryDate");
        copy(content, "leadTimeDays", item, "LeadDays");
        if (item.get("NetPriceAmount") != null) {
            content.put("unitPrice", scaled(item, "NetPriceAmount", 2));
        }
        copy(content, "vendorQuoteNo", snapshot, "SupplierQuotationExternalID");
        copy(content, "validUntil", snapshot, "BindingPeriodValidityEndDate");
        return new Submission(key, supplier, "RECEIVED", number, revision, content, null);
    }

    private static Map<String, Object> only(List<Map<String, Object>> rows) {
        if (rows.size() != 1) {
            throw ApiException.unavailable();
        }
        return rows.getFirst();
    }

    private static int revision(Map<String, Object> row) {
        if (row.get("Revision") instanceof Integer revision && revision > 0) {
            return revision;
        }
        throw ApiException.unavailable();
    }

    private static String rejectionCode(Map<String, Object> receipt) {
        if (receipt.get("LogMessage") instanceof List<?> entries
                && !entries.isEmpty()
                && entries.getFirst() instanceof Map<?, ?> log) {
            return text(log, "LogMessageCode");
        }
        throw ApiException.unavailable();
    }

    private static String scaled(Map<?, ?> item, String key, int scale) {
        try {
            return VdfValues.decimal(item, key).setScale(scale).toPlainString();
        } catch (ArithmeticException e) {
            throw ApiException.unavailable();
        }
    }

    private static void copy(
            Map<String, Object> target, String name, Map<?, ?> source, String key) {
        if (source.get(key) != null) {
            target.put(name, source.get(key));
        }
    }

    private static Submission missing(String key) {
        return new Submission(key, null, "NOT_FOUND", null, null, null, null);
    }
}
