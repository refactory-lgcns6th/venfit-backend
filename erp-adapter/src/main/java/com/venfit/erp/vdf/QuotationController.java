package com.venfit.erp.vdf;

import static com.venfit.erp.vdf.VdfValues.bearer;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.erp.ApiException;
import com.venfit.erp.Data;
import java.math.BigDecimal;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;

@RestController
@ConditionalOnProperty(name = "venfit.erp.type", havingValue = "VDF")
class QuotationController {

    private final VdfQuoteApi vdf;
    private final VdfWrites writes;

    QuotationController(VdfQuoteApi vdf, VdfWrites writes) {
        this.vdf = vdf;
        this.writes = writes;
    }

    @PostMapping("/erp/v1/quotations")
    Data<Submissions> transfer(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestBody QuoteSend batch) {
        String auth = bearer(token);
        if (key == null
                || !key.matches("[0-9a-fA-F]{32}")
                || batch.quotes() == null
                || batch.quotes().isEmpty()) {
            throw ApiException.validation();
        }
        String pr = number(batch.prNo(), 10);
        String approval = required(batch.approvalRef());
        var quotes = batch.quotes().stream().map(quote -> prepare(approval, pr, quote)).toList();
        var results = new ArrayList<Submission>(quotes.size());
        for (int index = 0; index < quotes.size(); index++) {
            try {
                results.add(send(auth, quotes.get(index)));
            } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
                if (index == 0) {
                    throw e;
                }
                quotes.subList(index, quotes.size())
                        .forEach(quote -> results.add(quote.result("FAILED")));
                break;
            }
        }
        return new Data<>(new Submissions(results));
    }

    private Submission send(String auth, Prepared quote) {
        try {
            var response =
                    writes.post(
                            () -> vdf.fetchCsrf(auth, "Fetch"),
                            quote.body(),
                            (csrf, payload) -> vdf.submit(auth, csrf, quote.ifMatch(), payload));
            JsonNode body = response.getBody();
            if (body != null
                    && (response.getStatusCode().value() == 200
                            || response.getStatusCode().value() == 201)) {
                String receipt = body.path("SupplierQuotation").stringValue("");
                int revision = positiveRevision(body);
                if (receipt.matches("[0-9]{10}") && revision > 0) {
                    return new Submission(
                            quote.key(),
                            quote.supplier(),
                            "RECEIVED",
                            receipt,
                            revision,
                            null,
                            null);
                }
            }
            return quote.result("UNKNOWN");
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            throw e;
        } catch (HttpClientErrorException e) {
            int status = e.getStatusCode().value();
            if (status == 409 || status == 422) {
                try {
                    String reason = writes.error(e).path("code").stringValue("");
                    // 같은 전송 키로 이미 접수된 견적이 있다. 거절이 아니므로 접수 조회(A-09)로 확인한다.
                    if ("EXTERNAL_REFERENCE_CONFLICT".equals(reason)) {
                        return quote.result("UNKNOWN");
                    }
                    if (!reason.isBlank()) {
                        return new Submission(
                                quote.key(),
                                quote.supplier(),
                                "REJECTED",
                                null,
                                null,
                                null,
                                reason);
                    }
                } catch (ApiException malformed) {
                    return quote.result("UNKNOWN");
                }
            }
            return quote.result(status == 400 ? "FAILED" : "UNKNOWN");
        } catch (VdfWrites.CsrfUnavailable e) {
            return quote.result("FAILED");
        } catch (ResourceAccessException e) {
            Throwable cause = e.getMostSpecificCause();
            boolean disconnected =
                    cause instanceof ConnectException
                            || cause instanceof UnknownHostException
                            || cause instanceof NoRouteToHostException;
            return quote.result(disconnected ? "FAILED" : "UNKNOWN");
        } catch (RestClientException e) {
            return quote.result("UNKNOWN");
        }
    }

    private static Prepared prepare(String approval, String pr, QuoteLine quote) {
        if (quote == null) {
            throw ApiException.validation();
        }
        String key = reference(quote.transferKey());
        String supplier = reference(quote.supplierCode());
        String lineNo = number(quote.lineNo(), 5);
        if (quote.quotedOn() == null
                || (quote.deliveryDate() == null && absent(quote.leadTimeDays()))) {
            throw ApiException.validation();
        }
        var item = new LinkedHashMap<String, Object>();
        item.put("ExternalItemID", lineNo);
        item.put("RequestForQuotationItem", lineNo);
        item.put("PurchaseRequisition", pr);
        item.put("PurchaseRequisitionItem", lineNo);
        item.put("OrderQuantityUnit", required(quote.uom()));
        String qty = decimal(quote.qty(), 3);
        if (new BigDecimal(qty).signum() <= 0) {
            throw ApiException.validation();
        }
        item.put("ScheduleLineOrderQuantity", qty);
        item.put("QuotedTotalAmount", decimal(quote.finalAmount(), 0));
        if (!absent(quote.unitPrice())) {
            item.put("NetPriceAmount", decimal(quote.unitPrice(), 0));
            item.put("PriceBasisQuantity", "1");
        }
        if (quote.deliveryDate() != null) {
            item.put("ScheduleLineDeliveryDate", quote.deliveryDate().toString());
        }
        if (!absent(quote.leadTimeDays())) {
            item.put("LeadDays", integer(quote.leadTimeDays(), 0, 1_000_000_000));
        }

        var body = new LinkedHashMap<String, Object>();
        body.put("ExternalReference", key);
        body.put("ApprovalReference", approval);
        body.put("RequestForQuotation", number(quote.rfqNo(), 10));
        body.put("Supplier", supplier);
        body.put("Currency", "KRW");
        body.put("QuotationSubmissionDate", quote.quotedOn().toString());
        body.put("Items", List.of(item));
        if (quote.vendorQuoteNo() != null) {
            String vendorNo = required(quote.vendorQuoteNo());
            if (vendorNo.codePointCount(0, vendorNo.length()) > 10) {
                throw ApiException.validation();
            }
            body.put("SupplierQuotationExternalID", vendorNo);
        }
        if (quote.validUntil() != null) {
            body.put("BindingPeriodValidityEndDate", quote.validUntil().toString());
        }
        String ifMatch = null;
        if (quote.previous() != null) {
            reference(quote.previous().transferKey());
            body.put("SupplierQuotation", number(quote.previous().receiptNo(), 10));
            ifMatch = "\"rev-" + integer(quote.previous().revision(), 1, Integer.MAX_VALUE) + "\"";
        }
        return new Prepared(key, supplier, ifMatch, body);
    }

    private static int positiveRevision(JsonNode body) {
        JsonNode revision = body.path("Revision");
        return revision.isIntegralNumber() && revision.canConvertToInt() ? revision.intValue() : 0;
    }

    private static boolean absent(JsonNode value) {
        return value == null || value.isNull();
    }

    private static int integer(JsonNode value, int min, int max) {
        if (absent(value)
                || !value.isIntegralNumber()
                || !value.canConvertToInt()
                || value.intValue() < min
                || value.intValue() > max) {
            throw ApiException.validation();
        }
        return value.intValue();
    }

    private static String decimal(JsonNode value, int scale) {
        if (absent(value) || !value.isString()) {
            throw ApiException.validation();
        }
        String text = value.stringValue();
        if (text.length() > 32 || !text.matches("[0-9]+(?:\\.[0-9]+)?")) {
            throw ApiException.validation();
        }
        var amount = new BigDecimal(text).stripTrailingZeros();
        if (amount.scale() > scale) {
            throw ApiException.validation();
        }
        return amount.toPlainString();
    }

    private static String number(String value, int width) {
        if (value == null || !value.matches("[0-9]{" + width + "}")) {
            throw ApiException.validation();
        }
        return value;
    }

    private static String reference(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_-]{1,64}")) {
            throw ApiException.validation();
        }
        return value;
    }

    private static String required(String value) {
        if (value == null || value.isBlank()) {
            throw ApiException.validation();
        }
        return value;
    }

    record QuoteSend(String approvalRef, String prNo, List<QuoteLine> quotes) {}

    record QuoteLine(
            String transferKey,
            String lineNo,
            String supplierCode,
            String rfqNo,
            LocalDate quotedOn,
            JsonNode qty,
            String uom,
            JsonNode finalAmount,
            LocalDate deliveryDate,
            JsonNode leadTimeDays,
            JsonNode unitPrice,
            String vendorQuoteNo,
            LocalDate validUntil,
            Previous previous) {}

    record Previous(String transferKey, String receiptNo, JsonNode revision) {}

    record Submissions(List<Submission> results) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Submission(
            String transferKey,
            String supplierCode,
            String status,
            String receiptNo,
            Integer revision,
            Object content,
            String rejectReason) {}

    record Prepared(String key, String supplier, String ifMatch, Map<String, Object> body) {
        Submission result(String status) {
            return new Submission(key, supplier, status, null, null, null, null);
        }
    }
}
