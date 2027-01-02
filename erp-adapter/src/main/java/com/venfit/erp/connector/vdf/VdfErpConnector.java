package com.venfit.erp.connector.vdf;

import static com.venfit.erp.connector.vdf.VdfApi.PROCUREMENT;
import static com.venfit.erp.connector.vdf.VdfApi.PRODUCT;
import static com.venfit.erp.connector.vdf.VdfApi.PURCHASE_REQUEST;
import static com.venfit.erp.connector.vdf.VdfValues.date;
import static com.venfit.erp.connector.vdf.VdfValues.decimal;
import static com.venfit.erp.connector.vdf.VdfValues.equal;
import static com.venfit.erp.connector.vdf.VdfValues.nullableText;
import static com.venfit.erp.connector.vdf.VdfValues.text;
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
import com.venfit.erp.port.ErpModels.SupplierContact;
import com.venfit.erp.port.ErpModels.SupplierResult;
import com.venfit.erp.port.ErpModels.Transaction;
import com.venfit.erp.port.ErpModels.TransactionHistory;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.IntPredicate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;

@Component
@ConditionalOnProperty(name = "venfit.erp.connector", havingValue = "VDF")
class VdfErpConnector implements ErpConnector {

    private static final String PARTNER = "API_BUSINESS_PARTNER";
    private static final int RECEIPT_PAGE_SIZE = 200;

    private final VdfApi vdf;
    private final VdfQuoteApi quoteApi;
    private final VdfWrites writes;
    private final String siteCode;
    private final Duration quoteBatchDeadline;
    private final Duration quoteCallLimit;

    VdfErpConnector(
            VdfApi vdf,
            VdfQuoteApi quoteApi,
            VdfWrites writes,
            @Value("${venfit.erp.site-code:}") String siteCode,
            @Value("${venfit.erp.quote-batch-deadline:20s}") Duration quoteBatchDeadline,
            @Value("${spring.http.serviceclient.vdf-quote.connect-timeout}")
                    Duration connectTimeout,
            @Value("${spring.http.serviceclient.vdf-quote.read-timeout}") Duration readTimeout) {
        Assert.state(
                quoteBatchDeadline != null && quoteBatchDeadline.toNanos() > 0,
                "quote-batch-deadline은 양수여야 합니다.");
        this.vdf = vdf;
        this.quoteApi = quoteApi;
        this.writes = writes;
        this.siteCode = siteCode == null ? "" : siteCode.trim();
        this.quoteBatchDeadline = quoteBatchDeadline;
        this.quoteCallLimit = connectTimeout.plus(readTimeout);
    }

    @Override
    public String id() {
        return "VDF";
    }

    @Override
    public String defaultMailConnector() {
        return "VDF_MAIL";
    }

    @Override
    public ItemResult items(String auth, String code, String name, String spec, String model) {
        String filter = code == null ? null : equal("Product", code);
        var products = vdf.read(PRODUCT, "A_Product", auth, filter);
        if (products.isEmpty()) {
            return new ItemResult("NONE", List.of());
        }
        var names = fields(PRODUCT, "A_ProductDescription", "ProductDescription", auth, filter);
        var specs = fields(PROCUREMENT, "A_ProductSpecification", "Specification", auth, filter);
        var orderUnits =
                fields(PRODUCT, "A_ProductProcurement", "PurchaseOrderQuantityUnit", auth, filter);
        var packages = new LinkedHashMap<String, PackageRule>();
        var inexact = new HashSet<String>();
        for (var row : vdf.read(PRODUCT, "A_ProductUnitsOfMeasure", auth, filter)) {
            if (row.get("AlternativeUnit") instanceof String unit && !unit.isBlank()) {
                var numerator = decimal(row, "QuantityNumerator");
                var denominator = decimal(row, "QuantityDenominator");
                try {
                    // 소수 3자리로 정확하지 않거나 분모가 0이면 반올림하지 않는다.
                    String qty =
                            numerator
                                    .divide(denominator, 3, RoundingMode.UNNECESSARY)
                                    .toPlainString();
                    packages.put(text(row, "Product"), new PackageRule(unit, qty));
                } catch (ArithmeticException e) {
                    inexact.add(text(row, "Product"));
                }
            }
        }
        // 다른 단위의 환산값이 남으면 요청자가 생략된 단위의 포장당 수량을 직접 입력할 수 없다.
        packages.keySet().removeAll(inexact);
        List<Item> items =
                products.stream()
                        .filter(row -> code == null || code.equals(row.get("Product")))
                        .map(row -> {
                            String itemCode = text(row, "Product");
                            String baseUnit = text(row, "BaseUnit");
                            String orderUnit = orderUnits.getOrDefault(itemCode, baseUnit);
                            // A_ProductUnitsOfMeasure 환산은 BaseUnit 기준이라 구매 단위가 다르면 생략한다.
                            PackageRule packageRule =
                                    baseUnit.equals(orderUnit) ? packages.get(itemCode) : null;
                            return new Item(
                                    itemCode,
                                    names.get(itemCode),
                                    specs.get(itemCode),
                                    orderUnit,
                                    packageRule);
                        })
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
        String suffix = lines.size() == 1 ? "" : " 외 " + (lines.size() - 1) + "건";
        Map<String, Object> body =
                Map.of(
                        "PurchaseRequisitionType",
                        "ZMNT",
                        "PurReqnDescription",
                        limit(lines.getFirst().itemName(), 40 - suffix.length()) + suffix,
                        "to_PurchaseReqnItem",
                        lines.stream().map(line -> line.erpBody(key)).toList());

        try {
            var response =
                    writes.post(
                            auth,
                            PURCHASE_REQUEST,
                            body,
                            (csrf, payload) -> vdf.createPurchaseRequest(auth, csrf, payload));
            if (response.getStatusCode().value() != 201 || response.getBody() == null) {
                throw ApiException.unavailable();
            }
            JsonNode created = response.getBody().path("d");
            String prNo = prNumber(created.path("PurchaseRequisition").stringValue(""));
            JsonNode results = created.path("to_PurchaseReqnItem").path("results");
            if (!results.isArray()) {
                throw ApiException.unavailable();
            }
            var rows = writes.rows(results);
            if (!sameLines(lines, rows)) {
                throw ApiException.unavailable();
            }
            return new PrCreateOutcome(
                    201, new PrReceipt(prNo, rows.stream().map(VdfErpConnector::lineRef).toList()));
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
        if (prNo == null || !prNo.matches("[0-9]{1,10}")) {
            throw ApiException.validation();
        }
        String number = "0".repeat(10 - prNo.length()) + prNo;
        List<Map<String, Object>> rows;
        try {
            rows = prRows(auth, equal("PurchaseRequisition", number));
        } catch (HttpClientErrorException.NotFound e) {
            throw prNotFound();
        }
        if (rows.isEmpty()) {
            throw prNotFound();
        }
        if (rows.stream().anyMatch(row -> !number.equals(row.get("PurchaseRequisition")))) {
            throw ApiException.unavailable();
        }
        var missingNameCodes = new HashSet<String>();
        for (var row : rows) {
            PrLineRef ref = lineRef(row);
            String name = nullableText(row, "PurchaseRequisitionItemText");
            if ((name == null || name.isBlank()) && ref.itemCode() != null) {
                missingNameCodes.add(ref.itemCode());
            }
        }
        Map<String, String> descriptions = productDescriptions(auth, missingNameCodes);
        List<PrDetailLine> lines = rows.stream().map(row -> detailLine(row, descriptions)).toList();
        // 삭제된 행은 빼고 남은 행만으로 정한다. 삭제 여부는 행마다 deleted로 알린다.
        List<PrDetailLine> remaining =
                lines.stream().filter(line -> !Boolean.TRUE.equals(line.deleted())).toList();
        boolean ready =
                !remaining.isEmpty()
                        && remaining.stream().allMatch(line -> "Approved".equals(line.status()));
        Map<String, Object> condition =
                ready
                        ? Map.of("ready", true)
                        : Map.of(
                                "ready",
                                false,
                                "reason",
                                remaining.isEmpty() ? "DELETED" : "NOT_APPROVED");
        // 담당 구매자는 요청 전체에 한 명이다. 행마다 다르거나 비면 넣지 않는다.
        var buyers =
                rows.stream()
                        .map(row -> nullableText(row, "YY1_ResponsibleBuyer"))
                        .distinct()
                        .toList();
        String buyer = buyers.size() == 1 ? present(buyers.getFirst()) : null;
        return new PrDetail(number, buyer, null, lines, null, null, condition);
    }

    @Override
    public PrLookup lookupPurchaseRequest(String auth, String requestKey) {
        try {
            var rows = prRows(auth, equal("PurReqnExternalReference", requestKey));
            if (rows.isEmpty()) {
                return new PrLookup(false, null, null);
            }
            String number = prNumber(text(rows.getFirst(), "PurchaseRequisition"));
            if (rows.stream().anyMatch(row -> !number.equals(row.get("PurchaseRequisition")))) {
                throw ApiException.unavailable();
            }
            return new PrLookup(true, number, rows.stream().map(VdfErpConnector::lineRef).toList());
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            throw e;
        } catch (RestClientException | ApiException e) {
            throw new ApiException(503, "ERP_UNAVAILABLE", "ERP를 조회하지 못했습니다.");
        }
    }

    @Override
    public SupplierResult supplierByBizNo(String auth, String bizNo) {
        return supplierDetails(auth, findBusiness(auth, bizNo));
    }

    @Override
    public SupplierResult supplierByCode(String auth, String supplierCode) {
        return supplierDetails(auth, findSupplier(auth, supplierCode));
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
        String filter = equal("Supplier", supplier.code());
        if (itemCode != null) {
            filter += " and " + equal("Material", itemCode);
        }
        var matchingRows = new ArrayList<Map<String, Object>>();
        var neededCodes = new HashSet<String>();
        for (var row : vdf.read(PROCUREMENT, "A_PurchaseOrderHistory", auth, filter)) {
            LocalDate ordered = date(text(row, "OrderDate"));
            if ((start != null && ordered.isBefore(start))
                    || (end != null && ordered.isAfter(end))) {
                continue;
            }
            matchingRows.add(row);
            String code = nullableText(row, "Material");
            if (code != null && !code.isBlank()) {
                neededCodes.add(code);
            }
        }
        Map<String, String> names = productDescriptions(auth, neededCodes);
        var records = new ArrayList<Transaction>(matchingRows.size());
        for (var row : matchingRows) {
            LocalDate ordered = date(text(row, "OrderDate"));
            // 카탈로그에 없는 품목은 VDF가 Material을 비워 준다.
            String code = nullableText(row, "Material");
            String qty = VdfValues.qty(decimal(row, "OrderQuantity"));
            var priceBasis = decimal(row, "PriceBasisQuantity");
            if (priceBasis.signum() <= 0) {
                throw ApiException.unavailable();
            }
            // 응답에 통화가 없어 원화가 아닌 단가는 비운다.
            String unitPrice =
                    "KRW".equals(text(row, "Currency"))
                            ? decimal(row, "NetPriceAmount")
                                    .divide(priceBasis, 2, RoundingMode.HALF_UP)
                                    .toPlainString()
                            : null;
            String delivery = nullableText(row, "AgreedDeliveryDate");
            Long leadTime =
                    delivery == null ? null : ChronoUnit.DAYS.between(ordered, date(delivery));
            String name = code == null || code.isBlank() ? "미확인" : names.getOrDefault(code, "미확인");
            records.add(new Transaction(ordered, code, name, qty, unitPrice, leadTime, ordered));
        }
        return new TransactionHistory(records.isEmpty() ? "NONE" : "FOUND", records);
    }

    @Override
    public PreflightResults preflightQuotations(String auth, QuotePreflight request) {
        var results =
                request.quotes().stream()
                        .map(quote ->
                                quote.rfqNo() == null || quote.rfqNo().isBlank()
                                        ? new PreflightResult(
                                                quote.supplierCode(), false, "RFQ_NOT_PUBLISHED")
                                        : new PreflightResult(quote.supplierCode(), true, null))
                        .toList();
        return new PreflightResults(results);
    }

    @Override
    public Submissions sendQuotations(String auth, String key, QuoteSend batch) {
        String pr = number(batch.prNo(), 10);
        String approval = required(batch.approvalRef());
        var quotes =
                batch.quotes().stream().map(quote -> prepareQuote(approval, pr, quote)).toList();
        long deadlineNanos = System.nanoTime() + quoteBatchDeadline.toNanos();
        IntPredicate hasTimeFor =
                calls -> deadlineNanos - System.nanoTime() >= calls * quoteCallLimit.toNanos();
        var csrfSession =
                writes.session(() -> quoteApi.fetchCsrf(auth, "Fetch"), () -> hasTimeFor.test(2));
        var results = new ArrayList<Submission>(quotes.size());
        for (int index = 0; index < quotes.size(); index++) {
            // 시작한 건이 끝까지 기다려도 배치 시간을 넘지 않을 때만 보낸다.
            if (index > 0 && !hasTimeFor.test(csrfSession.hasToken() ? 1 : 2)) {
                quotes.subList(index, quotes.size())
                        .forEach(quote -> results.add(quote.failed("BATCH_DEADLINE_EXCEEDED")));
                break;
            }
            try {
                results.add(sendQuote(auth, csrfSession, quotes.get(index)));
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
        requireSite(this.siteCode, siteCode);
        return new Submissions(
                transferKeys.stream().map(key -> lookupSubmission(auth, key)).toList());
    }

    @Override
    public CompletedReceipts completedReceipts(String auth, LocalDate since, String cursor) {
        var historyRows = vdf.read(PROCUREMENT, "A_PurchaseOrderHistory", auth, null);
        if (historyRows.isEmpty()) {
            return paginateReceipts(List.of(), cursor, RECEIPT_PAGE_SIZE);
        }
        var bizNoBySupplier = new HashMap<String, String>();
        for (var taxRow : vdf.read(PARTNER, "A_BusinessPartnerTaxNumber", auth, null)) {
            String partner = text(taxRow, "BusinessPartner");
            String digits = optionalBizNo(nullableText(taxRow, "BPTaxNumber"));
            if (digits != null) {
                bizNoBySupplier.putIfAbsent(partner, digits);
            }
        }
        var completed = new ArrayList<CompletedReceipt>();
        for (var row : historyRows) {
            Object rawReceiptsObj = row.get("GoodsReceipts");
            if (rawReceiptsObj == null) {
                continue;
            }
            if (!(rawReceiptsObj instanceof List<?> rawReceipts)) {
                throw ApiException.unavailable();
            }
            if (rawReceipts.isEmpty()) {
                continue;
            }
            BigDecimal ordered = decimal(row, "OrderQuantity");
            if (ordered.signum() <= 0) {
                continue;
            }
            var movements = new ArrayList<ReceiptMovement>(rawReceipts.size());
            for (Object entry : rawReceipts) {
                if (!(entry instanceof Map<?, ?> gr)) {
                    throw ApiException.unavailable();
                }
                String movementType = text(gr, "GoodsMovementType");
                BigDecimal qty = decimal(gr, "Quantity").abs();
                BigDecimal delta =
                        switch (movementType) {
                            case "101" -> qty;
                            case "102" -> qty.negate();
                            default -> null;
                        };
                if (delta != null) {
                    movements.add(new ReceiptMovement(date(text(gr, "PostingDate")), delta));
                }
            }
            movements.sort(Comparator.comparing(ReceiptMovement::postingDate));
            BigDecimal cumulative = BigDecimal.ZERO;
            LocalDate completedOn = null;
            for (var movement : movements) {
                BigDecimal prev = cumulative;
                cumulative = cumulative.add(movement.delta());
                if (prev.compareTo(ordered) < 0 && cumulative.compareTo(ordered) >= 0) {
                    completedOn = movement.postingDate();
                }
            }
            if (cumulative.compareTo(ordered) < 0 || completedOn == null) {
                continue;
            }
            if (since != null && completedOn.isBefore(since)) {
                continue;
            }
            String orderNo = text(row, "PurchaseOrder");
            String lineNo = text(row, "PurchaseOrderItem");
            String supplierCode = text(row, "Supplier");
            String itemCode = present(nullableText(row, "Material"));
            completed.add(
                    new CompletedReceipt(
                            text(row, "Plant"),
                            orderNo,
                            lineNo,
                            supplierCode,
                            bizNoBySupplier.get(supplierCode),
                            itemCode,
                            completedOn));
        }
        return paginateReceipts(completed, cursor, RECEIPT_PAGE_SIZE);
    }

    private Map<String, String> fields(
            String service, String entity, String field, String auth, String filter) {
        var values = new LinkedHashMap<String, String>();
        for (var row : vdf.read(service, entity, auth, filter)) {
            if (row.get(field) instanceof String value && !value.isBlank()) {
                values.putIfAbsent(text(row, "Product"), value);
            }
        }
        return values;
    }

    private Map<String, String> productDescriptions(String auth, Set<String> codes) {
        if (codes.isEmpty()) {
            return Map.of();
        }
        String filter = codes.size() == 1 ? equal("Product", codes.iterator().next()) : null;
        return fields(PRODUCT, "A_ProductDescription", "ProductDescription", auth, filter);
    }

    private PrDetailLine detailLine(Map<String, Object> row, Map<String, String> descriptions) {
        PrLineRef ref = lineRef(row);
        String name = nullableText(row, "PurchaseRequisitionItemText");
        if ((name == null || name.isBlank()) && ref.itemCode() != null) {
            name = descriptions.get(ref.itemCode());
        }
        Boolean deleted = "X".equals(row.get("IsDeleted")) ? Boolean.TRUE : null;
        return new PrDetailLine(
                ref.lineNo(),
                ref.itemCode(),
                name,
                VdfValues.qty(decimal(row, "RequestedQuantity")),
                text(row, "BaseUnit"),
                date(text(row, "DeliveryDate")),
                text(row, "ProcurementStatus"),
                deleted);
    }

    private PrReceipt recoverPurchaseRequest(
            String auth, HttpClientErrorException conflict, List<PrLine> requested) {
        String prNo;
        List<Map<String, Object>> rows;
        try {
            JsonNode error = writes.error(conflict);
            if (!"PR_EXTERNAL_REFERENCE_EXISTS".equals(error.path("code").stringValue(""))) {
                throw ApiException.unavailable();
            }
            prNo = prNumber(error.path("details").path("PurchaseRequisition").stringValue(""));
            rows = prRows(auth, equal("PurchaseRequisition", prNo));
            if (rows.isEmpty()
                    || rows.stream()
                            .anyMatch(row -> !prNo.equals(row.get("PurchaseRequisition")))) {
                throw ApiException.unavailable();
            }
        } catch (RestClientException e) {
            throw ApiException.unavailable();
        }
        if (!sameLines(requested, rows)) {
            throw new ApiException(409, "IDEMPOTENCY_CONFLICT", "같은 요청 키로 다른 내용이 등록되어 있습니다.");
        }
        return new PrReceipt(prNo, rows.stream().map(VdfErpConnector::lineRef).toList());
    }

    private static boolean sameLines(List<PrLine> requested, List<Map<String, Object>> rows) {
        return rows.size() == requested.size()
                && requested.stream().allMatch(line -> rows.stream().anyMatch(line::matches));
    }

    private List<Map<String, Object>> prRows(String auth, String filter) {
        return vdf.read(PURCHASE_REQUEST, "A_PurchaseRequisitionItem", auth, filter);
    }

    private Supplier findBusiness(String auth, String rawBizNo) {
        String digits = bizNo(rawBizNo);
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

    private SupplierResult supplierDetails(String auth, Supplier supplier) {
        if (supplier == null) {
            return new SupplierResult(null, false, false, null, true, List.of());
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
                                new SupplierContact(
                                        text(row, "ContactCode"),
                                        text(row, "ContactName"),
                                        text(row, "EmailAddress")))
                        .toList();
        return new SupplierResult(
                supplier.code(),
                true,
                !supplier.blocked(),
                supplier.blocked() ? "PURCHASING_BLOCKED" : null,
                true,
                contacts);
    }

    private Submission sendQuote(
            String auth, VdfWrites.CsrfSession csrfSession, PreparedQuote quote) {
        try {
            var response =
                    csrfSession.post(
                            quote.body(),
                            (csrf, payload) ->
                                    quoteApi.submit(auth, csrf, quote.ifMatch(), payload));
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

    private Submission lookupSubmission(String auth, String key) {
        List<Map<String, Object>> records;
        String filter = equal("ExternalReference", key);
        try {
            records = vdf.read(PROCUREMENT, "A_IntegrationDocument", auth, filter);
        } catch (HttpClientErrorException.NotFound e) {
            return missingSubmission(key);
        }
        if (records.isEmpty()) {
            return missingSubmission(key);
        }
        var receipt = only(records);
        if (!key.equals(text(receipt, "ExternalReference"))) {
            throw ApiException.unavailable();
        }
        if (!"QUOTE".equals(text(receipt, "Operation"))) {
            return missingSubmission(key);
        }
        return switch (text(receipt, "Status")) {
            case "rejected" ->
                    new Submission(key, null, "REJECTED", null, null, null, rejectionCode(receipt));
            case "accepted" -> acceptedSubmission(auth, key, filter, receipt);
            default -> throw ApiException.unavailable();
        };
    }

    private Submission acceptedSubmission(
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
        content.put("currency", "KRW");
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

    private static PreparedQuote prepareQuote(String approval, String pr, QuoteLine quote) {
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
        String qty = decimalString(quote.qty(), 3);
        if (new BigDecimal(qty).signum() <= 0) {
            throw ApiException.validation();
        }
        item.put("ScheduleLineOrderQuantity", qty);
        item.put("QuotedTotalAmount", decimalString(quote.finalAmount(), 0));
        if (!absent(quote.unitPrice())) {
            BigDecimal parsedUnitPrice = parseDecimal(quote.unitPrice());
            if (parsedUnitPrice.scale() <= 0) {
                item.put("NetPriceAmount", parsedUnitPrice.toPlainString());
                item.put("PriceBasisQuantity", "1");
            }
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
            // VDF 선택 필드는 10자 제한이 있으므로 초과 시 해당 선택 필드만 생략한다.
            if (vendorNo.codePointCount(0, vendorNo.length()) <= 10) {
                body.put("SupplierQuotationExternalID", vendorNo);
            }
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
        return new PreparedQuote(key, supplier, ifMatch, body);
    }

    private static ApiException prNotFound() {
        return new ApiException(404, "NOT_FOUND", "구매요청을 찾을 수 없습니다.");
    }

    private static String prNumber(String number) {
        if (!number.matches("[0-9]{10}")) {
            throw ApiException.unavailable();
        }
        return number;
    }

    private static PrLineRef lineRef(Map<String, Object> row) {
        String lineNo = text(row, "PurchaseRequisitionItem");
        if (!lineNo.matches("[0-9]{5}") || !row.containsKey("Material")) {
            throw ApiException.unavailable();
        }
        return new PrLineRef(lineNo, nullableText(row, "Material"));
    }

    private static PrLine validateLine(PrCreateLine line, HashSet<Integer> lineNumbers) {
        if (line == null) {
            throw ApiException.validation();
        }
        int number = lineNumber(line.lineNo());
        if (number < 1 || number > 99999 || !lineNumbers.add(number)) {
            throw ApiException.validation();
        }
        String qty = requiredText(line.qty());
        if (!qty.matches("[0-9]+(?:\\.[0-9]{1,3})?") || new BigDecimal(qty).signum() <= 0) {
            throw ApiException.validation();
        }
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
        return new PrLine(
                number,
                code,
                requiredText(line.itemName()),
                new BigDecimal(qty),
                requiredText(line.unit()),
                desiredDate);
    }

    private static String requiredText(JsonNode value) {
        if (value == null || !value.isString() || value.stringValue().isBlank()) {
            throw ApiException.validation();
        }
        return value.stringValue();
    }

    private static String limit(String value, int length) {
        return value.substring(
                0,
                value.offsetByCodePoints(
                        0, Math.min(length, value.codePointCount(0, value.length()))));
    }

    private static boolean flag(Map<String, Object> row, String field) {
        if (row.get(field) instanceof Boolean value) {
            return value;
        }
        throw ApiException.unavailable();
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

    private static BigDecimal parseDecimal(JsonNode value) {
        if (absent(value) || !value.isString()) {
            throw ApiException.validation();
        }
        String text = value.stringValue();
        if (text.length() > 32 || !text.matches("[0-9]+(?:\\.[0-9]+)?")) {
            throw ApiException.validation();
        }
        return new BigDecimal(text).stripTrailingZeros();
    }

    private static String decimalString(JsonNode value, int scale) {
        var amount = parseDecimal(value);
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
            return decimal(item, key).setScale(scale).toPlainString();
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

    private static Submission missingSubmission(String key) {
        return new Submission(key, null, "NOT_FOUND", null, null, null, null);
    }

    private record Supplier(String code, boolean blocked) {}

    private record PrLine(
            int number,
            String itemCode,
            String itemName,
            BigDecimal qty,
            String unit,
            LocalDate desiredDate) {

        PrLineRef ref() {
            return new PrLineRef(String.format(Locale.ROOT, "%05d", number), itemCode);
        }

        Map<String, Object> erpBody(String key) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("PurchaseRequisitionItem", ref().lineNo());
            if (itemCode != null) {
                body.put("Material", itemCode);
            }
            body.put("PurchaseRequisitionItemText", limit(itemName, 40));
            body.put("RequestedQuantity", qty.stripTrailingZeros().toPlainString());
            body.put("BaseUnit", unit);
            body.put("DeliveryDate", "/Date(" + desiredDate.toEpochDay() * 86_400_000 + ")/");
            body.put("PurReqnExternalReference", key);
            body.put("PurReqnExternalSystemId", "VENFIT");
            body.put("PurReqnItemExternalReference", Integer.toString(number));
            return body;
        }

        boolean matches(Map<String, Object> row) {
            return ref().equals(lineRef(row))
                    && (itemCode != null
                            || limit(itemName, 40).equals(row.get("PurchaseRequisitionItemText")))
                    && qty.compareTo(decimal(row, "RequestedQuantity")) == 0
                    && unit.equals(text(row, "BaseUnit"))
                    && desiredDate.equals(date(text(row, "DeliveryDate")));
        }
    }

    private record PreparedQuote(
            String key, String supplier, String ifMatch, Map<String, Object> body) {
        Submission result(String status) {
            return new Submission(key, supplier, status, null, null, null, null);
        }

        Submission failed(String reason) {
            return new Submission(key, supplier, "FAILED", null, null, null, reason);
        }
    }

    private record ReceiptMovement(LocalDate postingDate, BigDecimal delta) {}
}
