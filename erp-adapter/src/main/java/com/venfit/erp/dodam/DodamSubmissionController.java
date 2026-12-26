package com.venfit.erp.dodam;

import static com.venfit.erp.dodam.DodamValues.bearer;
import static com.venfit.erp.dodam.DodamValues.nullableText;
import static com.venfit.erp.dodam.DodamValues.qtyFromMilli;
import static com.venfit.erp.dodam.DodamValues.scaledFromKrwMinor;
import static com.venfit.erp.dodam.DodamValues.text;
import static com.venfit.erp.dodam.DodamValues.wholeNumber;

import com.venfit.erp.ApiException;
import com.venfit.erp.Data;
import com.venfit.erp.dodam.DodamQuotationController.Submission;
import com.venfit.erp.dodam.DodamQuotationController.Submissions;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.HttpClientErrorException;
import tools.jackson.databind.JsonNode;

@RestController
@ConditionalOnProperty(name = "venfit.erp.type", havingValue = "DODAM")
class DodamSubmissionController {

    private final DodamApi dodam;
    private final DodamConfig config;

    DodamSubmissionController(DodamApi dodam, DodamConfig config) {
        this.dodam = dodam;
        this.config = config;
    }

    @GetMapping("/erp/v1/submissions")
    Data<Submissions> submissions(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @RequestParam List<String> transferKeys,
            @RequestParam(required = false) String siteCode) {
        String auth = bearer(token);
        if (transferKeys.isEmpty()
                || transferKeys.stream().anyMatch(key -> !key.matches("[A-Za-z0-9_-]{1,64}"))) {
            throw ApiException.validation();
        }
        String site = config.siteCode();
        if (siteCode != null) {
            if (!siteCode.matches(DodamConfig.SITE_PATTERN)) {
                throw ApiException.validation();
            }
            site = siteCode;
        }
        var uomCache = new HashMap<String, Map<Long, String>>();
        String resolvedSite = site;
        return new Data<>(
                new Submissions(
                        transferKeys.stream()
                                .map(key -> lookup(auth, resolvedSite, key, uomCache))
                                .toList()));
    }

    private Submission lookup(
            String auth, String site, String key, Map<String, Map<Long, String>> uomCache) {
        JsonNode doc;
        try {
            doc = dodam.quoteReceipt(site, key, auth);
        } catch (HttpClientErrorException.NotFound e) {
            return missing(key);
        }
        if (doc == null || !key.equals(text(doc, "external_ref"))) {
            throw ApiException.unavailable();
        }
        if (!"quote".equals(text(doc, "document_type"))) {
            return missing(key);
        }
        return switch (text(doc, "status")) {
            case "rejected" ->
                    new Submission(
                            key,
                            nullableText(doc, "vendor"),
                            "REJECTED",
                            null,
                            null,
                            null,
                            text(doc.path("error"), "code"));
            case "accepted" -> accepted(auth, site, key, doc, uomCache);
            default -> throw ApiException.unavailable();
        };
    }

    private Submission accepted(
            String auth,
            String site,
            String key,
            JsonNode doc,
            Map<String, Map<Long, String>> uomCache) {
        String receiptNo = text(doc, "erp_registration_no");
        int revision = revision(doc);
        String supplier = text(doc, "vendor");
        String requestNo = text(doc, "request_no");
        String currency = text(doc, "currency");
        if (!"KRW".equals(currency)) {
            throw ApiException.unavailable();
        }
        JsonNode lines = doc.path("lines");
        if (!lines.isArray() || lines.size() != 1) {
            throw ApiException.unavailable();
        }
        JsonNode item = lines.get(0);
        long requestLine = wholeNumber(item, "request_line");
        if (requestLine <= 0) {
            throw ApiException.unavailable();
        }
        String uom = uomForLine(auth, site, requestNo, requestLine, uomCache);
        long qtyMilli = wholeNumber(item, "offered_qty_milli");
        long totalMinor = wholeNumber(item, "quoted_total_minor");
        if (qtyMilli <= 0 || totalMinor < 0) {
            throw ApiException.unavailable();
        }

        var content = new LinkedHashMap<String, Object>();
        content.put("transferKey", key);
        content.put("supplierCode", supplier);
        content.put("lineNo", Long.toString(requestLine));
        content.put("currency", currency);
        content.put("uom", uom);
        content.put("qty", qtyFromMilli(qtyMilli));
        content.put("finalAmount", scaledFromKrwMinor(totalMinor));
        String deliveryOn = nullableText(item, "delivery_on");
        if (deliveryOn != null && !deliveryOn.isBlank()) {
            content.put("deliveryDate", deliveryOn);
        }
        JsonNode leadDays = item.path("lead_days");
        if (leadDays.isIntegralNumber() && leadDays.canConvertToInt()) {
            content.put("leadTimeDays", leadDays.intValue());
        } else if (!leadDays.isNull() && !leadDays.isMissingNode()) {
            throw ApiException.unavailable();
        }
        JsonNode unitPrice = item.path("unit_price_minor");
        if (unitPrice.isIntegralNumber() && unitPrice.canConvertToLong()) {
            long minor = unitPrice.longValue();
            if (minor < 0) {
                throw ApiException.unavailable();
            }
            content.put("unitPrice", scaledFromKrwMinor(minor));
        } else if (!unitPrice.isNull() && !unitPrice.isMissingNode()) {
            throw ApiException.unavailable();
        }
        String quoteNo = nullableText(doc, "quote_no");
        if (quoteNo != null && !quoteNo.isBlank()) {
            content.put("vendorQuoteNo", quoteNo);
        }
        String validTill = nullableText(doc, "valid_till");
        if (validTill != null && !validTill.isBlank()) {
            content.put("validUntil", validTill);
        }
        return new Submission(key, supplier, "RECEIVED", receiptNo, revision, content, null);
    }

    private String uomForLine(
            String auth,
            String site,
            String requestNo,
            long lineNo,
            Map<String, Map<Long, String>> uomCache) {
        var lineUoms = uomCache.computeIfAbsent(requestNo, no -> loadUoms(auth, site, no));
        String uom = lineUoms.get(lineNo);
        if (uom == null || uom.isBlank()) {
            throw ApiException.unavailable();
        }
        return uom;
    }

    private Map<Long, String> loadUoms(String auth, String site, String requestNo) {
        JsonNode pr = dodam.approvalRequest(site, requestNo, auth);
        if (pr == null || !requestNo.equals(pr.path("request_no").stringValue(""))) {
            throw ApiException.unavailable();
        }
        JsonNode lines = pr.path("lines");
        if (!lines.isArray()) {
            throw ApiException.unavailable();
        }
        var uoms = new LinkedHashMap<Long, String>();
        for (JsonNode line : lines) {
            long number = wholeNumber(line, "line_no");
            String uom = nullableText(line, "uom_code");
            if (uom != null && !uom.isBlank()) {
                uoms.put(number, uom);
            }
        }
        return uoms;
    }

    private static int revision(JsonNode doc) {
        JsonNode revision = doc.path("revision");
        if (revision.isIntegralNumber() && revision.canConvertToInt() && revision.intValue() > 0) {
            return revision.intValue();
        }
        throw ApiException.unavailable();
    }

    private static Submission missing(String key) {
        return new Submission(key, null, "NOT_FOUND", null, null, null, null);
    }
}
