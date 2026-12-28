package com.venfit.erp.connector.dodam;

import static com.venfit.erp.connector.dodam.DodamValues.date;
import static com.venfit.erp.connector.dodam.DodamValues.instant;
import static com.venfit.erp.connector.dodam.DodamValues.nullableText;
import static com.venfit.erp.connector.dodam.DodamValues.nullableWholeNumber;
import static com.venfit.erp.connector.dodam.DodamValues.qtyFromMilli;
import static com.venfit.erp.connector.dodam.DodamValues.scaledFromKrwMinor;
import static com.venfit.erp.connector.dodam.DodamValues.text;
import static com.venfit.erp.connector.dodam.DodamValues.toKrwMinor;
import static com.venfit.erp.connector.dodam.DodamValues.toMilli;
import static com.venfit.erp.connector.dodam.DodamValues.wholeNumber;
import static com.venfit.erp.port.ContractValues.bizNo;
import static com.venfit.erp.port.ContractValues.includes;
import static com.venfit.erp.port.ContractValues.lineNumber;
import static com.venfit.erp.port.ContractValues.normalizedName;
import static com.venfit.erp.port.ContractValues.optionalBizNo;
import static com.venfit.erp.port.ContractValues.paginateReceipts;
import static com.venfit.erp.port.ContractValues.present;
import static com.venfit.erp.port.ContractValues.reference;
import static com.venfit.erp.port.ContractValues.requireSite;
import static com.venfit.erp.port.ContractValues.required;

import com.venfit.erp.ApiException;
import com.venfit.erp.port.ErpConnector;
import com.venfit.erp.port.ErpModels.ClosedInfo;
import com.venfit.erp.port.ErpModels.CompletedReceipt;
import com.venfit.erp.port.ErpModels.CompletedReceipts;
import com.venfit.erp.port.ErpModels.Item;
import com.venfit.erp.port.ErpModels.ItemResult;
import com.venfit.erp.port.ErpModels.PackageRule;
import com.venfit.erp.port.ErpModels.PrCreate;
import com.venfit.erp.port.ErpModels.PrCreateLine;
import com.venfit.erp.port.ErpModels.PrCreateOutcome;
import com.venfit.erp.port.ErpModels.PrDetail;
import com.venfit.erp.port.ErpModels.PrDetailLine;
import com.venfit.erp.port.ErpModels.PrLineRef;
import com.venfit.erp.port.ErpModels.PrLookup;
import com.venfit.erp.port.ErpModels.PrReceipt;
import com.venfit.erp.port.ErpModels.PreflightResult;
import com.venfit.erp.port.ErpModels.PreflightResults;
import com.venfit.erp.port.ErpModels.QuoteLine;
import com.venfit.erp.port.ErpModels.QuotePreflight;
import com.venfit.erp.port.ErpModels.QuoteSend;
import com.venfit.erp.port.ErpModels.Submission;
import com.venfit.erp.port.ErpModels.Submissions;
import com.venfit.erp.port.ErpModels.SupplierResult;
import com.venfit.erp.port.ErpModels.Transaction;
import com.venfit.erp.port.ErpModels.TransactionHistory;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
@ConditionalOnProperty(name = "venfit.erp.connector", havingValue = "DODAM")
class DodamErpConnector implements ErpConnector {

    private static final String PR_NO_PATTERN = "[A-Za-z0-9_-]{1,64}";
    private static final int RECEIPT_PAGE_SIZE = 200;

    private final DodamApi dodam;
    private final DodamQuoteApi quoteApi;
    private final DodamConfig config;
    private final ObjectMapper json;
    private final Duration quoteBatchDeadline;
    private final Duration quoteCallLimit;

    DodamErpConnector(
            DodamApi dodam,
            DodamQuoteApi quoteApi,
            DodamConfig config,
            ObjectMapper json,
            @Value("${venfit.erp.quote-batch-deadline:20s}") Duration quoteBatchDeadline,
            @Value("${spring.http.serviceclient.dodam-quote.connect-timeout}")
                    Duration connectTimeout,
            @Value("${spring.http.serviceclient.dodam-quote.read-timeout}") Duration readTimeout) {
        Assert.state(
                quoteBatchDeadline != null && quoteBatchDeadline.toNanos() > 0,
                "quote-batch-deadline은 양수여야 합니다.");
        this.dodam = dodam;
        this.quoteApi = quoteApi;
        this.config = config;
        this.json = json;
        this.quoteBatchDeadline = quoteBatchDeadline;
        this.quoteCallLimit = connectTimeout.plus(readTimeout);
    }

    @Override
    public String id() {
        return "DODAM";
    }

    @Override
    public String defaultMailConnector() {
        return "MAILPIT";
    }

    @Override
    public ItemResult items(String auth, String code, String name, String spec, String model) {
        var rows = readItems(auth);
        List<Item> items =
                rows.stream()
                        .map(DodamErpConnector::toItem)
                        .filter(item -> code == null || code.equals(item.itemCode()))
                        .filter(item ->
                                name == null
                                        || (item.standardName() != null
                                                && normalizedName(item.standardName())
                                                        .contains(normalizedName(name))))
                        .filter(item -> includes(item.spec(), spec) && includes(item.spec(), model))
                        .toList();
        String result =
                switch (items.size()) {
                    case 0 -> "NONE";
                    case 1 -> "SINGLE";
                    default -> "MULTIPLE";
                };
        return new ItemResult(result, items);
    }

    @Override
    public PrCreateOutcome createPurchaseRequest(String auth, String key, PrCreate request) {
        requiredText(request.requester());
        if (request.lines() == null || request.lines().isEmpty()) {
            throw ApiException.validation();
        }
        var lineNumbers = new HashSet<Integer>();
        var lines = request.lines().stream().map(line -> validateLine(line, lineNumbers)).toList();
        checkCatalogUnits(auth, lines);
        String firstItem = lines.getFirst().itemName();
        String reason =
                lines.size() == 1 ? firstItem : firstItem + " 외 " + (lines.size() - 1) + "건";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("interface_key", key);
        body.put("submit", true);
        body.put("reason", reason);
        body.put("lines", lines.stream().map(PrLine::erpBody).toList());
        byte[] payload = json.writeValueAsBytes(body);

        try {
            var response = dodam.createApprovalRequest(config.siteCode(), auth, payload);
            if (response.getStatusCode().value() != 201 || response.getBody() == null) {
                throw ApiException.unavailable();
            }
            JsonNode created = response.getBody();
            String prNo = prNumber(created.path("request_no").stringValue(""));
            JsonNode returnedLines = created.path("lines");
            if (!returnedLines.isArray() || returnedLines.size() != lines.size()) {
                throw ApiException.unavailable();
            }
            List<JsonNode> rows = returnedLines.valueStream().toList();
            if (lines.stream()
                    .anyMatch(line -> rows.stream().noneMatch(row -> line.matches(row, false)))) {
                throw ApiException.unavailable();
            }
            List<PrLineRef> refs = rows.stream().map(DodamErpConnector::lineRef).toList();
            return new PrCreateOutcome(201, new PrReceipt(prNo, refs));
        } catch (HttpClientErrorException e) {
            return switch (e.getStatusCode().value()) {
                case 400, 422 -> throw ApiException.validation();
                case 409 -> new PrCreateOutcome(200, recoverPurchaseRequest(auth, e, lines));
                case 401, 403 -> throw e;
                default -> throw ApiException.unavailable();
            };
        } catch (RestClientException e) {
            throw ApiException.unavailable();
        }
    }

    @Override
    public PrDetail purchaseRequest(String auth, String prNo) {
        if (prNo == null || !prNo.matches(PR_NO_PATTERN)) {
            throw ApiException.validation();
        }
        JsonNode doc;
        try {
            doc = dodam.approvalRequest(config.siteCode(), prNo, auth);
        } catch (HttpClientErrorException.NotFound e) {
            throw prNotFound();
        }
        if (doc == null || !prNo.equals(doc.path("request_no").stringValue(""))) {
            throw ApiException.unavailable();
        }
        JsonNode linesNode = doc.path("lines");
        if (!linesNode.isArray() || linesNode.isEmpty()) {
            throw ApiException.unavailable();
        }
        String status = text(doc, "approval_state");
        ClosedInfo closed = closedInfo(doc.path("closed"), config.timeZone());
        List<PrDetailLine> lines =
                linesNode.valueStream().map(DodamErpConnector::detailLine).toList();
        boolean allDeleted = lines.stream().allMatch(line -> Boolean.TRUE.equals(line.deleted()));
        Map<String, Object> condition;
        if (allDeleted) {
            condition = Map.of("ready", false, "reason", "DELETED");
        } else if (closed != null) {
            condition = Map.of("ready", false, "reason", "CLOSED");
        } else if ("approved".equals(status)) {
            condition = Map.of("ready", true);
        } else {
            condition = Map.of("ready", false, "reason", "NOT_APPROVED");
        }
        String buyer = nullableText(doc, "buyer_emp_no");
        return new PrDetail(
                prNo,
                buyer == null || buyer.isBlank() ? null : buyer,
                status,
                lines,
                closed,
                latestEvent(doc, config.timeZone()),
                condition);
    }

    @Override
    public PrLookup lookupPurchaseRequest(String auth, String requestKey) {
        try {
            var rows = dodam.listApprovalRequests(config.siteCode(), auth, requestKey);
            if (rows == null || rows.stream().anyMatch(Objects::isNull)) {
                throw new ApiException(503, "ERP_UNAVAILABLE", "ERP를 조회하지 못했습니다.");
            }
            if (rows.isEmpty()) {
                return new PrLookup(false, null, null);
            }
            if (rows.size() != 1) {
                throw new ApiException(503, "ERP_UNAVAILABLE", "ERP를 조회하지 못했습니다.");
            }
            JsonNode row = rows.getFirst();
            String prNo = prNumber(row.path("request_no").stringValue(""));
            JsonNode linesNode = row.path("lines");
            if (!linesNode.isArray() || linesNode.isEmpty()) {
                throw new ApiException(503, "ERP_UNAVAILABLE", "ERP를 조회하지 못했습니다.");
            }
            List<PrLineRef> refs = linesNode.valueStream().map(DodamErpConnector::lineRef).toList();
            return new PrLookup(true, prNo, refs);
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            throw e;
        } catch (RestClientException | ApiException e) {
            throw new ApiException(503, "ERP_UNAVAILABLE", "ERP를 조회하지 못했습니다.");
        }
    }

    @Override
    public SupplierResult supplierByBizNo(String auth, String bizNo) {
        return supplierResult(findBusiness(auth, bizNo));
    }

    @Override
    public SupplierResult supplierByCode(String auth, String supplierCode) {
        var matches =
                readVendors(auth).stream()
                        .filter(row -> supplierCode.equals(text(row, "vendor_code")))
                        .toList();
        return supplierResult(singleSupplier(matches));
    }

    @Override
    public TransactionHistory transactions(
            String auth, String bizNo, String itemCode, LocalDate start, LocalDate end) {
        var supplier = findBusiness(auth, bizNo);
        if (supplier == null) {
            return new TransactionHistory("NONE", List.of());
        }
        if (supplier.blocked()) {
            return new TransactionHistory("RESTRICTED", List.of());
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
                        catalogNames = standardNames(auth);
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
        return new TransactionHistory(records.isEmpty() ? "NONE" : "FOUND", records);
    }

    @Override
    public PreflightResults preflightQuotations(String auth, QuotePreflight request) {
        var results =
                request.quotes().stream()
                        .map(quote -> new PreflightResult(quote.supplierCode(), true, null))
                        .toList();
        return new PreflightResults(results);
    }

    @Override
    public Submissions sendQuotations(String auth, String key, QuoteSend batch) {
        String pr = reference(batch.prNo());
        String approval = required(batch.approvalRef());
        var quotes = batch.quotes().stream().map(quote -> prepareQuote(approval, quote)).toList();
        long deadlineNanos = System.nanoTime() + quoteBatchDeadline.toNanos();
        var results = new ArrayList<Submission>(quotes.size());
        for (int index = 0; index < quotes.size(); index++) {
            // 시작한 건이 끝까지 기다려도 배치 시간을 넘지 않을 때만 보낸다.
            if (index > 0 && deadlineNanos - System.nanoTime() < quoteCallLimit.toNanos()) {
                quotes.subList(index, quotes.size())
                        .forEach(quote -> results.add(quote.failed("BATCH_DEADLINE_EXCEEDED")));
                break;
            }
            try {
                results.add(sendQuote(auth, pr, quotes.get(index)));
            } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
                if (index == 0) {
                    throw e;
                }
                quotes.subList(index, quotes.size())
                        .forEach(quote -> results.add(quote.result("FAILED")));
                break;
            }
        }
        return new Submissions(results);
    }

    @Override
    public Submissions submissions(String auth, List<String> transferKeys, String siteCode) {
        requireSite(config.siteCode(), siteCode);
        var uomCache = new HashMap<String, Map<Long, String>>();
        return new Submissions(
                transferKeys.stream()
                        .map(key -> lookupSubmission(auth, config.siteCode(), key, uomCache))
                        .toList());
    }

    @Override
    public CompletedReceipts completedReceipts(String auth, LocalDate since, String cursor) {
        var orders = dodam.purchaseOrders(config.siteCode(), auth);
        if (orders == null || orders.stream().anyMatch(Objects::isNull)) {
            throw ApiException.unavailable();
        }
        if (orders.isEmpty()) {
            return paginateReceipts(List.of(), cursor, RECEIPT_PAGE_SIZE);
        }
        var receiptRows = dodam.receipts(config.siteCode(), auth);
        if (receiptRows == null || receiptRows.stream().anyMatch(Objects::isNull)) {
            throw ApiException.unavailable();
        }
        var bizNoByVendor = new HashMap<String, String>();
        for (var vendor : readVendors(auth)) {
            String code = text(vendor, "vendor_code");
            String digits = optionalBizNo(nullableText(vendor, "biz_no"));
            if (digits != null) {
                bizNoByVendor.putIfAbsent(code, digits);
            }
        }
        var movementsByLine = new HashMap<OrderLineKey, List<PostedReceipt>>();
        for (JsonNode receipt : receiptRows) {
            String postedAt = present(nullableText(receipt, "posted_at"));
            JsonNode postedQtyNode = receipt.path("posted_qty_milli");
            if (postedAt == null || postedQtyNode.isMissingNode() || postedQtyNode.isNull()) {
                continue;
            }
            if (!postedQtyNode.isIntegralNumber() || !postedQtyNode.canConvertToLong()) {
                throw ApiException.unavailable();
            }
            long postedQtyMilli = postedQtyNode.longValue();
            if (postedQtyMilli == 0) {
                continue;
            }
            String orderNo = text(receipt, "order_no");
            long orderLine = wholeNumber(receipt, "order_line");
            String receiptNo = present(nullableText(receipt, "receipt_no"));
            movementsByLine
                    .computeIfAbsent(
                            new OrderLineKey(orderNo, orderLine), ignored -> new ArrayList<>())
                    .add(
                            new PostedReceipt(
                                    instant(postedAt, config.timeZone()),
                                    date(postedAt),
                                    receiptNo == null ? "" : receiptNo,
                                    postedQtyMilli));
        }
        var completed = new ArrayList<CompletedReceipt>();
        for (JsonNode order : orders) {
            if (!"issued".equals(text(order, "order_state"))) {
                continue;
            }
            String orderNo = text(order, "order_no");
            String vendorCode = text(order, "vendor_code");
            String orderSite = present(nullableText(order, "site"));
            String resolvedSite = orderSite != null ? orderSite : config.siteCode();
            JsonNode linesNode = order.path("lines");
            if (!linesNode.isArray()) {
                throw ApiException.unavailable();
            }
            for (JsonNode line : linesNode) {
                long lineNo = wholeNumber(line, "line_no");
                long orderedMilli = wholeNumber(line, "ordered_qty_milli");
                long postedMilli = wholeNumber(line, "posted_qty_milli");
                // 발주 수량 이상 반영된 행만 완료로 본다(일부 입고 후 종결 발주 자동 제외).
                if (orderedMilli <= 0 || postedMilli < orderedMilli) {
                    continue;
                }
                var movements = movementsByLine.get(new OrderLineKey(orderNo, lineNo));
                if (movements == null || movements.isEmpty()) {
                    continue;
                }
                movements.sort(
                        Comparator.comparing(PostedReceipt::postedInstant)
                                .thenComparing(PostedReceipt::receiptNo));
                long cumulative = 0L;
                LocalDate completedOn = null;
                for (var movement : movements) {
                    long prev = cumulative;
                    cumulative += movement.qtyMilli();
                    if (prev < orderedMilli && cumulative >= orderedMilli) {
                        completedOn = movement.postedDate();
                    }
                }
                if (cumulative < orderedMilli || completedOn == null) {
                    continue;
                }
                if (since != null && completedOn.isBefore(since)) {
                    continue;
                }
                String itemCode = present(nullableText(line, "item_code"));
                completed.add(
                        new CompletedReceipt(
                                resolvedSite,
                                orderNo,
                                Long.toString(lineNo),
                                vendorCode,
                                bizNoByVendor.get(vendorCode),
                                itemCode,
                                completedOn));
            }
        }
        return paginateReceipts(completed, cursor, RECEIPT_PAGE_SIZE);
    }

    private Map<String, String> standardNames(String auth) {
        var names = new LinkedHashMap<String, String>();
        for (var row : readItems(auth)) {
            String code = text(row, "item_code");
            String name = nullableText(row, "name");
            if (name != null && !name.isBlank()) {
                names.putIfAbsent(code, name);
            }
        }
        return names;
    }

    private Map<String, String> orderUnits(String auth) {
        var units = new LinkedHashMap<String, String>();
        for (var row : readItems(auth)) {
            units.putIfAbsent(text(row, "item_code"), text(row, "uom_code"));
        }
        return units;
    }

    private List<Map<String, Object>> readItems(String auth) {
        var rows = dodam.items(config.siteCode(), auth);
        if (rows == null || rows.stream().anyMatch(Objects::isNull)) {
            throw ApiException.unavailable();
        }
        return rows;
    }

    private List<Map<String, Object>> readVendors(String auth) {
        var rows = dodam.vendors(config.siteCode(), auth);
        if (rows == null || rows.stream().anyMatch(Objects::isNull)) {
            throw ApiException.unavailable();
        }
        return rows;
    }

    private Supplier findBusiness(String auth, String rawBizNo) {
        String digits = bizNo(rawBizNo);
        var matches =
                readVendors(auth).stream()
                        .filter(row -> {
                            String value = nullableText(row, "biz_no");
                            return value != null && digits.equals(value.replaceAll("[^0-9]", ""));
                        })
                        .toList();
        return singleSupplier(matches);
    }

    private PrReceipt recoverPurchaseRequest(
            String auth, HttpClientErrorException conflict, List<PrLine> requested) {
        String prNo;
        List<JsonNode> rows;
        try {
            JsonNode error = DodamValues.errorBody(json, conflict);
            prNo = prNumber(error.path("request_no").stringValue(""));
            JsonNode detail = dodam.approvalRequest(config.siteCode(), prNo, auth);
            if (detail == null || !prNo.equals(detail.path("request_no").stringValue(""))) {
                throw ApiException.unavailable();
            }
            JsonNode linesNode = detail.path("lines");
            if (!linesNode.isArray() || linesNode.isEmpty()) {
                throw ApiException.unavailable();
            }
            rows = linesNode.valueStream().toList();
        } catch (RestClientException e) {
            throw ApiException.unavailable();
        }
        if (rows.size() != requested.size()
                || requested.stream()
                        .anyMatch(
                                line -> rows.stream().noneMatch(row -> line.matches(row, true)))) {
            throw new ApiException(409, "IDEMPOTENCY_CONFLICT", "같은 요청 키로 다른 내용이 등록되어 있습니다.");
        }
        return new PrReceipt(prNo, rows.stream().map(DodamErpConnector::lineRef).toList());
    }

    private void checkCatalogUnits(String auth, List<PrLine> lines) {
        if (lines.stream().noneMatch(line -> line.itemCode() != null)) {
            return;
        }
        Map<String, String> orderUnits = orderUnits(auth);
        var mismatches = new ArrayList<String>();
        for (PrLine line : lines) {
            if (line.itemCode() != null) {
                String baseUnit = orderUnits.get(line.itemCode());
                if (baseUnit != null && !baseUnit.equals(line.unit())) {
                    mismatches.add("line " + line.number() + ": unit");
                }
            }
        }
        if (!mismatches.isEmpty()) {
            throw new ApiException(422, "VALIDATION_FAILED", "요청 값을 확인해 주세요.", mismatches);
        }
    }

    private Submission sendQuote(String auth, String pr, PreparedQuote quote) {
        try {
            var response = quoteApi.submit(config.siteCode(), pr, auth, quote.payload());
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

    private PreparedQuote prepareQuote(String approval, QuoteLine quote) {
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
        return new PreparedQuote(key, supplier, json.writeValueAsBytes(body));
    }

    private Submission lookupSubmission(
            String auth, String site, String key, Map<String, Map<Long, String>> uomCache) {
        JsonNode doc;
        try {
            doc = dodam.quoteReceipt(site, key, auth);
        } catch (HttpClientErrorException.NotFound e) {
            return missingSubmission(key);
        }
        if (doc == null || !key.equals(text(doc, "external_ref"))) {
            throw ApiException.unavailable();
        }
        if (!"quote".equals(text(doc, "document_type"))) {
            return missingSubmission(key);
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
            case "accepted" -> acceptedSubmission(auth, site, key, doc, uomCache);
            default -> throw ApiException.unavailable();
        };
    }

    private Submission acceptedSubmission(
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

    private static Item toItem(Map<String, Object> row) {
        String itemCode = text(row, "item_code");
        String standardName = nullableText(row, "name");
        String spec = nullableText(row, "spec");
        String orderUnit = text(row, "uom_code");
        String packUnit = present(nullableText(row, "pack_uom_code"));
        Long packQtyMilli = nullableWholeNumber(row, "pack_qty_milli");
        PackageRule packageRule = null;
        if (packUnit != null && packQtyMilli != null) {
            if (packQtyMilli <= 0) {
                throw ApiException.unavailable();
            }
            packageRule = new PackageRule(packUnit, qtyFromMilli(packQtyMilli));
        }
        return new Item(itemCode, standardName, spec, orderUnit, packageRule);
    }

    private static Supplier singleSupplier(List<Map<String, Object>> matches) {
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

    private static SupplierResult supplierResult(Supplier supplier) {
        if (supplier == null) {
            return new SupplierResult(null, false, false, null, false, List.of());
        }
        return new SupplierResult(
                supplier.code(),
                true,
                !supplier.blocked(),
                supplier.blocked() ? "PURCHASING_BLOCKED" : null,
                false,
                List.of());
    }

    private static PrDetailLine detailLine(JsonNode row) {
        PrLineRef ref = lineRef(row);
        String name = present(nullableText(row, "item_name"));
        String unit = present(nullableText(row, "uom_code"));
        long qtyMilli = wholeNumber(row, "requested_qty_milli");
        if (qtyMilli <= 0) {
            throw ApiException.unavailable();
        }
        String needBy = present(nullableText(row, "need_by"));
        LocalDate desiredDate = needBy == null ? null : date(needBy);
        Boolean deleted = row.has("deleted") && !row.path("deleted").isNull() ? Boolean.TRUE : null;
        return new PrDetailLine(
                ref.lineNo(),
                ref.itemCode(),
                name,
                qtyFromMilli(qtyMilli),
                unit,
                desiredDate,
                null,
                deleted);
    }

    private static ClosedInfo closedInfo(JsonNode node, ZoneId zone) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            throw ApiException.unavailable();
        }
        return new ClosedInfo(
                instant(text(node, "at"), zone), text(node, "by"), nullableText(node, "reason"));
    }

    private static Instant latestEvent(JsonNode doc, ZoneId zone) {
        JsonNode history = doc.path("history");
        if (history.isArray() && !history.isEmpty()) {
            String happenedAt =
                    present(nullableText(history.get(history.size() - 1), "happened_at"));
            if (happenedAt != null) {
                return instant(happenedAt, zone);
            }
        }
        String approvedAt = present(nullableText(doc, "approved_at"));
        return approvedAt == null ? null : instant(approvedAt, zone);
    }

    private static ApiException prNotFound() {
        return new ApiException(404, "NOT_FOUND", "구매요청을 찾을 수 없습니다.");
    }

    private static String prNumber(String number) {
        if (number == null || !number.matches(PR_NO_PATTERN)) {
            throw ApiException.unavailable();
        }
        return number;
    }

    private static PrLineRef lineRef(JsonNode row) {
        long lineNo = wholeNumber(row, "line_no");
        if (lineNo <= 0 || lineNo > Integer.MAX_VALUE) {
            throw ApiException.unavailable();
        }
        JsonNode codeNode = row.path("item_code");
        if (!(codeNode.isNull() || codeNode.isString())) {
            throw ApiException.unavailable();
        }
        String code = present(codeNode.stringValue(null));
        return new PrLineRef(Long.toString(lineNo), code);
    }

    private static PrLine validateLine(PrCreateLine line, HashSet<Integer> lineNumbers) {
        if (line == null) {
            throw ApiException.validation();
        }
        int number = lineNumber(line.lineNo());
        if (number < 1 || !lineNumbers.add(number)) {
            throw ApiException.validation();
        }
        long qtyMilli = toMilli(line.qty(), 1_000_000_000L);
        LocalDate desiredDate;
        try {
            String rawDate = requiredText(line.desiredDate());
            if (!rawDate.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
                throw ApiException.validation();
            }
            desiredDate = LocalDate.parse(rawDate);
        } catch (DateTimeParseException e) {
            throw ApiException.validation();
        }
        String code =
                line.itemCode() == null || line.itemCode().isNull()
                        ? null
                        : requiredText(line.itemCode());
        String itemName = requiredText(line.itemName());
        String unit = requiredText(line.unit());
        String spec;
        if (code == null) {
            spec = requiredText(line.spec());
        } else if (line.spec() == null || line.spec().isNull()) {
            spec = null;
        } else if (line.spec().isString()) {
            spec = line.spec().stringValue();
        } else {
            throw ApiException.validation();
        }
        return new PrLine(number, code, itemName, spec, qtyMilli, unit, desiredDate);
    }

    private static String requiredText(JsonNode value) {
        if (value == null || !value.isString() || value.stringValue().isBlank()) {
            throw ApiException.validation();
        }
        return value.stringValue();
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

    private static int revision(JsonNode doc) {
        JsonNode revision = doc.path("revision");
        if (revision.isIntegralNumber() && revision.canConvertToInt() && revision.intValue() > 0) {
            return revision.intValue();
        }
        throw ApiException.unavailable();
    }

    private static Submission missingSubmission(String key) {
        return new Submission(key, null, "NOT_FOUND", null, null, null, null);
    }

    private record Supplier(String code, boolean blocked) {}

    private record PrLine(
            int number,
            String itemCode,
            String itemName,
            String spec,
            long qtyMilli,
            String unit,
            LocalDate desiredDate) {

        Map<String, Object> erpBody() {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("line_no", number);
            if (itemCode != null) {
                body.put("item_code", itemCode);
            } else {
                body.put("item_name", itemName);
                body.put("spec", spec);
                body.put("uom_code", unit);
            }
            body.put("qty_milli", qtyMilli);
            body.put("need_by", desiredDate.toString());
            return body;
        }

        boolean matches(JsonNode row, boolean checkCatalogUnit) {
            PrLineRef ref = lineRef(row);
            if (!Integer.toString(number).equals(ref.lineNo())
                    || !Objects.equals(itemCode, ref.itemCode())) {
                return false;
            }
            if (qtyMilli != wholeNumber(row, "requested_qty_milli")) {
                return false;
            }
            String needBy = present(nullableText(row, "need_by"));
            if (needBy == null || !desiredDate.equals(date(needBy))) {
                return false;
            }
            if (itemCode == null) {
                return itemName.equals(nullableText(row, "item_name"))
                        && spec.equals(nullableText(row, "spec"))
                        && unit.equals(nullableText(row, "uom_code"));
            }
            return !checkCatalogUnit || unit.equals(nullableText(row, "uom_code"));
        }
    }

    private record PreparedQuote(String key, String supplier, byte[] payload) {
        Submission result(String status) {
            return new Submission(key, supplier, status, null, null, null, null);
        }

        Submission failed(String reason) {
            return new Submission(key, supplier, "FAILED", null, null, null, reason);
        }
    }

    private record OrderLineKey(String orderNo, long lineNo) {}

    private record PostedReceipt(
            Instant postedInstant, LocalDate postedDate, String receiptNo, long qtyMilli) {}
}
