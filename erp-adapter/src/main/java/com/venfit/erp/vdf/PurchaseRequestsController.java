package com.venfit.erp.vdf;

import static com.venfit.erp.vdf.VdfApi.PURCHASE_REQUEST;
import static com.venfit.erp.vdf.VdfValues.bearer;
import static com.venfit.erp.vdf.VdfValues.equal;
import static com.venfit.erp.vdf.VdfValues.text;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.erp.ApiException;
import com.venfit.erp.Data;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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

@RestController
@ConditionalOnProperty(name = "venfit.erp.type", havingValue = "VDF")
@RequestMapping("/erp/v1/purchase-requests")
class PurchaseRequestsController {

    private final VdfApi vdf;
    private final VdfWrites writes;
    private final ItemController items;

    PurchaseRequestsController(VdfApi vdf, VdfWrites writes, ItemController items) {
        this.vdf = vdf;
        this.writes = writes;
        this.items = items;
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
        String suffix = lines.size() == 1 ? "" : " 외 " + (lines.size() - 1) + " 건";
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
            List<LineRef> refs =
                    results.valueStream().map(PurchaseRequestsController::lineRef).toList();
            if (!new HashSet<>(refs).equals(new HashSet<>(lines.stream().map(Line::ref).toList()))
                    || refs.size() != lines.size()) {
                throw ApiException.unavailable();
            }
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
        if (!prNo.matches("[0-9]{1,10}")) {
            throw ApiException.validation();
        }
        String number = "0".repeat(10 - prNo.length()) + prNo;
        List<Map<String, Object>> rows;
        try {
            rows = rows(auth, equal("PurchaseRequisition", number));
        } catch (HttpClientErrorException.NotFound e) {
            throw notFound();
        }
        if (rows.isEmpty()) {
            throw notFound();
        }
        if (rows.stream().anyMatch(row -> !number.equals(row.get("PurchaseRequisition")))) {
            throw ApiException.unavailable();
        }
        List<DetailLine> lines = rows.stream().map(row -> detailLine(auth, row)).toList();
        boolean ready =
                lines.stream().allMatch(line -> "Approved".equals(line.status()))
                        && rows.stream().noneMatch(row -> "X".equals(row.get("IsDeleted")));
        Map<String, Object> condition =
                ready ? Map.of("ready", true) : Map.of("ready", false, "reason", "NOT_APPROVED");
        return new Data<>(new PurchaseDetail(number, lines, null, condition));
    }

    private DetailLine detailLine(String auth, Map<String, Object> row) {
        LineRef ref = lineRef(row);
        String name = VdfValues.nullableText(row, "PurchaseRequisitionItemText");
        if ((name == null || name.isBlank()) && ref.itemCode() != null) {
            var matches = items.search(auth, ref.itemCode(), null, null, null).items();
            name = matches.size() == 1 ? matches.getFirst().standardName() : null;
        }
        return new DetailLine(
                ref.lineNo(),
                ref.itemCode(),
                name,
                VdfValues.qty(VdfValues.decimal(row, "RequestedQuantity")),
                text(row, "BaseUnit"),
                VdfValues.date(text(row, "DeliveryDate")),
                text(row, "ProcurementStatus"));
    }

    private static ApiException notFound() {
        return new ApiException(404, "NOT_FOUND", "구매요청을 찾을 수 없습니다.");
    }

    @GetMapping
    Data<Lookup> lookup(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @RequestParam String requestKey) {
        String auth = bearer(token);
        validateKey(requestKey);
        try {
            var rows = rows(auth, equal("PurReqnExternalReference", requestKey));
            if (rows.isEmpty()) {
                return new Data<>(new Lookup(false, null, null));
            }
            String number = prNumber(text(rows.getFirst(), "PurchaseRequisition"));
            if (rows.stream().anyMatch(row -> !number.equals(row.get("PurchaseRequisition")))) {
                throw ApiException.unavailable();
            }
            return new Data<>(
                    new Lookup(
                            true,
                            number,
                            rows.stream().map(PurchaseRequestsController::lineRef).toList()));
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            throw e;
        } catch (RestClientException | ApiException e) {
            throw new ApiException(503, "ERP_UNAVAILABLE", "ERP를 조회하지 못했습니다.");
        }
    }

    private Receipt recover(String auth, HttpClientErrorException conflict, List<Line> requested) {
        String prNo;
        List<Map<String, Object>> rows;
        try {
            JsonNode error = writes.error(conflict);
            if (!"PR_EXTERNAL_REFERENCE_EXISTS".equals(error.path("code").stringValue(""))) {
                throw ApiException.unavailable();
            }
            prNo = prNumber(error.path("details").path("PurchaseRequisition").stringValue(""));
            rows = rows(auth, equal("PurchaseRequisition", prNo));
            if (rows.isEmpty()
                    || rows.stream()
                            .anyMatch(row -> !prNo.equals(row.get("PurchaseRequisition")))) {
                throw ApiException.unavailable();
            }
        } catch (RestClientException e) {
            throw ApiException.unavailable();
        }
        if (rows.size() != requested.size()
                || requested.stream().anyMatch(line -> rows.stream().noneMatch(line::matches))) {
            throw new ApiException(409, "IDEMPOTENCY_CONFLICT", "같은 요청 키로 다른 내용이 등록되어 있습니다.");
        }
        return new Receipt(prNo, rows.stream().map(PurchaseRequestsController::lineRef).toList());
    }

    private List<Map<String, Object>> rows(String auth, String filter) {
        return vdf.read(PURCHASE_REQUEST, "A_PurchaseRequisitionItem", auth, filter);
    }

    private static String prNumber(String number) {
        if (!number.matches("[0-9]{10}")) {
            throw ApiException.unavailable();
        }
        return number;
    }

    private static LineRef lineRef(Map<String, Object> row) {
        String lineNo = text(row, "PurchaseRequisitionItem");
        if (!lineNo.matches("[0-9]{5}") || !row.containsKey("Material")) {
            throw ApiException.unavailable();
        }
        return new LineRef(lineNo, VdfValues.nullableText(row, "Material"));
    }

    private static LineRef lineRef(JsonNode row) {
        String lineNo = row.path("PurchaseRequisitionItem").stringValue("");
        JsonNode material = row.path("Material");
        if (!lineNo.matches("[0-9]{5}") || !(material.isNull() || material.isString())) {
            throw ApiException.unavailable();
        }
        return new LineRef(lineNo, material.stringValue(null));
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
        return new Line(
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
            List<DetailLine> lines,
            String updatedAt,
            Map<String, Object> erpCondition) {}

    record DetailLine(
            String lineNo,
            String itemCode,
            String itemName,
            String qty,
            String unit,
            LocalDate desiredDate,
            String status) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Lookup(boolean found, String prNo, List<LineRef> lines) {}

    record Line(
            int number,
            String itemCode,
            String itemName,
            BigDecimal qty,
            String unit,
            LocalDate desiredDate) {

        LineRef ref() {
            return new LineRef(String.format(Locale.ROOT, "%05d", number), itemCode);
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
                    && qty.compareTo(VdfValues.decimal(row, "RequestedQuantity")) == 0
                    && unit.equals(text(row, "BaseUnit"))
                    && desiredDate.equals(VdfValues.date(text(row, "DeliveryDate")));
        }
    }
}
