package com.venfit.erp.dodam;

import static com.venfit.erp.dodam.DodamValues.bearer;
import static com.venfit.erp.dodam.DodamValues.toKrwMinor;
import static com.venfit.erp.dodam.DodamValues.toMilli;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.erp.ApiException;
import com.venfit.erp.Data;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@RestController
@ConditionalOnProperty(name = "venfit.erp.type", havingValue = "DODAM")
class DodamQuotationController {

    private final DodamQuoteApi dodam;
    private final DodamConfig config;
    private final ObjectMapper json;

    DodamQuotationController(DodamQuoteApi dodam, DodamConfig config, ObjectMapper json) {
        this.dodam = dodam;
        this.config = config;
        this.json = json;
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
        String pr = reference(batch.prNo());
        String approval = required(batch.approvalRef());
        var quotes = batch.quotes().stream().map(quote -> prepare(approval, quote)).toList();
        var results = new ArrayList<Submission>(quotes.size());
        for (int index = 0; index < quotes.size(); index++) {
            try {
                results.add(send(auth, pr, quotes.get(index)));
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

    private Submission send(String auth, String pr, Prepared quote) {
        try {
            var response = dodam.submit(config.siteCode(), pr, auth, quote.payload());
            JsonNode body = response.getBody();
            if (body != null
                    && (response.getStatusCode().value() == 200
                            || response.getStatusCode().value() == 201)) {
                String receipt = body.path("erp_registration_no").stringValue("");
                int revision = positiveRevision(body);
                if ("accepted".equals(body.path("status").stringValue(""))
                        && !receipt.isBlank()
                        && revision > 0) {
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
                    String reason = DodamValues.errorBody(json, e).path("code").stringValue("");
                    if ("EXTERNAL_REF_CONFLICT".equals(reason)) {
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

    private Prepared prepare(String approval, QuoteLine quote) {
        if (quote == null) {
            throw ApiException.validation();
        }
        String key = reference(quote.transferKey());
        String supplier = reference(quote.supplierCode());
        int lineNo = positiveLineNo(quote.lineNo());
        required(quote.uom());
        if (quote.quotedOn() == null
                || (quote.deliveryDate() == null && absent(quote.leadTimeDays()))) {
            throw ApiException.validation();
        }
        var item = new LinkedHashMap<String, Object>();
        item.put("request_line", lineNo);
        item.put("offered_qty_milli", toMilli(quote.qty(), 1_000_000_000L));
        item.put("quoted_total_minor", toKrwMinor(quote.finalAmount(), Long.MAX_VALUE));
        if (!absent(quote.unitPrice())) {
            item.put("unit_price_minor", toKrwMinor(quote.unitPrice(), 1_000_000_000L));
        }
        if (quote.deliveryDate() != null) {
            item.put("delivery_on", quote.deliveryDate().toString());
        }
        if (!absent(quote.leadTimeDays())) {
            item.put("lead_days", integer(quote.leadTimeDays(), 0, 1_000_000_000));
        }

        var body = new LinkedHashMap<String, Object>();
        body.put("external_ref", key);
        body.put("vendor_code", supplier);
        body.put("currency", "KRW");
        body.put("source_ref", approval);
        if (quote.vendorQuoteNo() != null) {
            body.put("quote_no", required(quote.vendorQuoteNo()));
        }
        if (quote.validUntil() != null) {
            body.put("valid_till", quote.validUntil().toString());
        }
        if (quote.previous() != null) {
            body.put("previous_external_ref", reference(quote.previous().transferKey()));
        }
        body.put("lines", List.of(item));
        return new Prepared(key, supplier, json.writeValueAsBytes(body));
    }

    private static int positiveLineNo(String value) {
        if (value == null || !value.matches("[1-9][0-9]*")) {
            throw ApiException.validation();
        }
        try {
            int lineNo = Integer.parseInt(value);
            if (lineNo > 1_000_000_000) {
                throw ApiException.validation();
            }
            return lineNo;
        } catch (NumberFormatException e) {
            throw ApiException.validation();
        }
    }

    private static int positiveRevision(JsonNode body) {
        JsonNode revision = body.path("revision");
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

    record Prepared(String key, String supplier, byte[] payload) {
        Submission result(String status) {
            return new Submission(key, supplier, status, null, null, null, null);
        }
    }
}
