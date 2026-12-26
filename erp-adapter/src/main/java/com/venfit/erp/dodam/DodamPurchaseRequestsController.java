package com.venfit.erp.dodam;

import static com.venfit.erp.dodam.DodamValues.bearer;
import static com.venfit.erp.dodam.DodamValues.date;
import static com.venfit.erp.dodam.DodamValues.instant;
import static com.venfit.erp.dodam.DodamValues.nullableText;
import static com.venfit.erp.dodam.DodamValues.qtyFromMilli;
import static com.venfit.erp.dodam.DodamValues.text;
import static com.venfit.erp.dodam.DodamValues.toMilli;
import static com.venfit.erp.dodam.DodamValues.wholeNumber;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.erp.ApiException;
import com.venfit.erp.Data;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@RestController
@ConditionalOnProperty(name = "venfit.erp.type", havingValue = "DODAM")
@RequestMapping("/erp/v1/purchase-requests")
class DodamPurchaseRequestsController {

    private static final String PR_NO_PATTERN = "[A-Za-z0-9_-]{1,64}";

    private final DodamApi dodam;
    private final DodamConfig config;
    private final DodamItemController items;
    private final ObjectMapper json;

    DodamPurchaseRequestsController(
            DodamApi dodam, DodamConfig config, DodamItemController items, ObjectMapper json) {
        this.dodam = dodam;
        this.config = config;
        this.items = items;
        this.json = json;
    }

    @PostMapping
    ResponseEntity<Data<Receipt>> create(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestBody CreateRequest request) {
        String auth = bearer(token);
        validateKey(key);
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
        body.put("lines", lines.stream().map(Line::erpBody).toList());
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
            List<LineRef> refs =
                    rows.stream().map(DodamPurchaseRequestsController::lineRef).toList();
            return ResponseEntity.status(201).body(new Data<>(new Receipt(prNo, refs)));
        } catch (HttpClientErrorException e) {
            return switch (e.getStatusCode().value()) {
                case 400, 422 -> throw ApiException.validation();
                case 409 -> ResponseEntity.ok(new Data<>(recover(auth, e, lines)));
                case 401, 403 -> throw e;
                default -> throw ApiException.unavailable();
            };
        } catch (RestClientException e) {
            throw ApiException.unavailable();
        }
    }

    @GetMapping("/{prNo}")
    Data<PurchaseDetail> detail(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @PathVariable String prNo) {
        String auth = bearer(token);
        if (!prNo.matches(PR_NO_PATTERN)) {
            throw ApiException.validation();
        }
        JsonNode doc;
        try {
            doc = dodam.approvalRequest(config.siteCode(), prNo, auth);
        } catch (HttpClientErrorException.NotFound e) {
            throw notFound();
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
        List<DetailLine> lines =
                linesNode.valueStream().map(DodamPurchaseRequestsController::detailLine).toList();
        boolean anyDeleted =
                linesNode
                        .valueStream()
                        .anyMatch(ln -> ln.has("deleted") && !ln.path("deleted").isNull());
        Map<String, Object> condition;
        if (closed != null) {
            condition = Map.of("ready", false, "reason", "CLOSED");
        } else if ("approved".equals(status) && !anyDeleted) {
            condition = Map.of("ready", true);
        } else {
            condition = Map.of("ready", false, "reason", "NOT_APPROVED");
        }
        return new Data<>(
                new PurchaseDetail(
                        prNo,
                        status,
                        lines,
                        closed,
                        latestEvent(doc, config.timeZone()),
                        condition));
    }

    @GetMapping
    Data<Lookup> lookup(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @RequestParam String requestKey) {
        String auth = bearer(token);
        validateKey(requestKey);
        try {
            var rows = dodam.listApprovalRequests(config.siteCode(), auth, requestKey);
            if (rows == null || rows.stream().anyMatch(Objects::isNull)) {
                throw new ApiException(503, "ERP_UNAVAILABLE", "ERP를 조회하지 못했습니다.");
            }
            if (rows.isEmpty()) {
                return new Data<>(new Lookup(false, null, null));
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
            List<LineRef> refs =
                    linesNode.valueStream().map(DodamPurchaseRequestsController::lineRef).toList();
            return new Data<>(new Lookup(true, prNo, refs));
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            throw e;
        } catch (RestClientException | ApiException e) {
            throw new ApiException(503, "ERP_UNAVAILABLE", "ERP를 조회하지 못했습니다.");
        }
    }

    private Receipt recover(String auth, HttpClientErrorException conflict, List<Line> requested) {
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
        return new Receipt(
                prNo, rows.stream().map(DodamPurchaseRequestsController::lineRef).toList());
    }

    private static DetailLine detailLine(JsonNode row) {
        LineRef ref = lineRef(row);
        String name = blankToNull(nullableText(row, "item_name"));
        String unit = blankToNull(nullableText(row, "uom_code"));
        long qtyMilli = wholeNumber(row, "requested_qty_milli");
        if (qtyMilli <= 0) {
            throw ApiException.unavailable();
        }
        String needBy = blankToNull(nullableText(row, "need_by"));
        LocalDate desiredDate = needBy == null ? null : date(needBy);
        return new DetailLine(
                ref.lineNo(), ref.itemCode(), name, qtyFromMilli(qtyMilli), unit, desiredDate);
    }

    private void checkCatalogUnits(String auth, List<Line> lines) {
        if (lines.stream().noneMatch(line -> line.itemCode() != null)) {
            return;
        }
        Map<String, String> orderUnits = items.orderUnits(auth);
        var mismatches = new ArrayList<String>();
        for (Line line : lines) {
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
                    blankToNull(nullableText(history.get(history.size() - 1), "happened_at"));
            if (happenedAt != null) {
                return instant(happenedAt, zone);
            }
        }
        String approvedAt = blankToNull(nullableText(doc, "approved_at"));
        return approvedAt == null ? null : instant(approvedAt, zone);
    }

    private static ApiException notFound() {
        return new ApiException(404, "NOT_FOUND", "구매요청을 찾을 수 없습니다.");
    }

    private static String prNumber(String number) {
        if (number == null || !number.matches(PR_NO_PATTERN)) {
            throw ApiException.unavailable();
        }
        return number;
    }

    private static LineRef lineRef(JsonNode row) {
        long lineNo = wholeNumber(row, "line_no");
        if (lineNo <= 0 || lineNo > Integer.MAX_VALUE) {
            throw ApiException.unavailable();
        }
        JsonNode codeNode = row.path("item_code");
        if (!(codeNode.isNull() || codeNode.isString())) {
            throw ApiException.unavailable();
        }
        String code = blankToNull(codeNode.stringValue(null));
        return new LineRef(Long.toString(lineNo), code);
    }

    private static void validateKey(String key) {
        if (key == null || !key.matches("[0-9a-fA-F]{32}")) {
            throw ApiException.validation();
        }
    }

    private static Line validateLine(CreateLine line, HashSet<Integer> lineNumbers) {
        if (line == null
                || line.lineNo() == null
                || !line.lineNo().isIntegralNumber()
                || !line.lineNo().canConvertToInt()) {
            throw ApiException.validation();
        }
        int number = line.lineNo().intValue();
        if (number < 1 || number > 1_000_000_000 || !lineNumbers.add(number)) {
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
        return new Line(number, code, itemName, spec, qtyMilli, unit, desiredDate);
    }

    private static String requiredText(JsonNode value) {
        if (value == null || !value.isString() || value.stringValue().isBlank()) {
            throw ApiException.validation();
        }
        return value.stringValue();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    record CreateRequest(JsonNode requester, List<CreateLine> lines) {}

    record CreateLine(
            JsonNode lineNo,
            JsonNode itemCode,
            JsonNode itemName,
            JsonNode spec,
            JsonNode qty,
            JsonNode unit,
            JsonNode desiredDate) {}

    record Receipt(String prNo, List<LineRef> lines) {}

    record LineRef(String lineNo, String itemCode) {}

    record PurchaseDetail(
            String prNo,
            String status,
            List<DetailLine> lines,
            @JsonInclude(JsonInclude.Include.NON_NULL) ClosedInfo closed,
            Instant updatedAt,
            Map<String, Object> erpCondition) {}

    record ClosedInfo(Instant at, String by, String reason) {}

    record DetailLine(
            String lineNo,
            String itemCode,
            String itemName,
            String qty,
            String unit,
            LocalDate desiredDate) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Lookup(boolean found, String prNo, List<LineRef> lines) {}

    record Line(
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
            LineRef ref = lineRef(row);
            if (!Integer.toString(number).equals(ref.lineNo())
                    || !Objects.equals(itemCode, ref.itemCode())) {
                return false;
            }
            if (qtyMilli != wholeNumber(row, "requested_qty_milli")) {
                return false;
            }
            String needBy = blankToNull(nullableText(row, "need_by"));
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
}
