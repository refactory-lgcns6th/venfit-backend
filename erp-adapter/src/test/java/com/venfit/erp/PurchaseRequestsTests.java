package com.venfit.erp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ExtendWith(OutputCaptureExtension.class)
class PurchaseRequestsTests {

    private static final String TOKEN = "purchase-test-private-token";
    private static final String KEY = "a123a123a123a123a123a123a123a123";
    private static final String NUMBER = "0010001046";
    private static final String PRIVATE_ERROR = "ERP 비공개 시험 오류 원문";
    private static final String REQUEST =
            """
            {"requester":"M20101","lines":[{"lineNo":"1","itemCode":"MAT-100110","itemName":"글라스 리프트 핀",
            "spec":"알루미나","qty":"2.000","unit":"EA","desiredDate":"2027-01-20"}]}
            """;
    private static final String ROW =
            """
            {"PurchaseRequisition":"0010001046","PurchaseRequisitionItem":"00001","Material":"MAT-100110",
            "PurchaseRequisitionItemText":"글라스 리프트 핀","RequestedQuantity":"2",
            "BaseUnit":"EA","DeliveryDate":"2027-01-20T00:00:00Z","ProcurementStatus":"Awaiting Approval","IsDeleted":""}
            """;
    private static final String SUCCESS =
            "{\"d\":{\"PurchaseRequisition\":\""
                    + NUMBER
                    + "\",\"to_PurchaseReqnItem\":{\"results\":["
                    + ROW
                    + "]}}}";
    private static final String CONFLICT =
            "{\"error\":{\"code\":\"PR_EXTERNAL_REFERENCE_EXISTS\",\"details\":{\"PurchaseRequisition\":\""
                    + NUMBER
                    + "\"}}}";
    private static final String EXTRA_LINE =
            """
            ,{"lineNo":"2","itemCode":null,"itemName":"현장 제작 자재","qty":"1.500","unit":"EA","desiredDate":"2027-01-22"}
            """;
    private static final String EXTRA_ROW =
            """
            {"PurchaseRequisition":"0010001046","PurchaseRequisitionItem":"00002","Material":null,
            "PurchaseRequisitionItemText":"현장 제작 자재","RequestedQuantity":"1.5",
            "BaseUnit":"EA","DeliveryDate":"2027-01-22T00:00:00Z"}
            """;

    private static final String SECOND_ROW = ROW.replace("00001", "00002");

    private static HttpServer erp;
    private static final List<String> calls = new CopyOnWriteArrayList<>();
    private static final List<String> postBodies = new CopyOnWriteArrayList<>();
    private static final java.util.concurrent.atomic.AtomicInteger descriptionCalls =
            new java.util.concurrent.atomic.AtomicInteger();
    private static volatile Scenario scenario;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    enum Scenario {
        CREATED,
        AUTH,
        FORBIDDEN,
        CSRF_ONCE,
        CSRF_TWICE,
        DUPLICATE,
        DIFFERENT,
        UNKNOWN,
        LOOKUP_FAILURE,
        DROPPED,
        BAD_INPUT,
        BAD_RESPONSE,
        FAILED,
        APPROVED,
        BUYER,
        BUYER_BLANK,
        BUYER_DIFFERENT,
        BUYER_PARTIAL,
        DELETED,
        ONE_DELETED,
        ONE_DELETED_REST_WAITING,
        ABSENT,
        NOT_FOUND,
        MULTILINE,
        COUNT_DIFFERENT,
        ITEM_DIFFERENT,
        UNIT_DIFFERENT,
        DATE_DIFFERENT,
        BLANK_TEXT_MULTILINE,
        CREATED_QTY,
        CREATED_UNIT,
        CREATED_DATE,
        CREATED_MISSING,
        CREATED_EXTRA
    }

    @DynamicPropertySource
    static void server(DynamicPropertyRegistry registry) throws IOException {
        erp = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        erp.createContext("/", PurchaseRequestsTests::handle);
        erp.start();
        registry.add(
                "spring.http.serviceclient.vdf.base-url",
                () -> "http://127.0.0.1:" + erp.getAddress().getPort());
    }

    @AfterAll
    static void stop() {
        erp.stop(0);
    }

    @BeforeEach
    void reset() {
        scenario = Scenario.CREATED;
        calls.clear();
        postBodies.clear();
        descriptionCalls.set(0);
    }

    private static void handle(HttpExchange ex) throws IOException {
        try (ex) {
            if (!("Bearer " + TOKEN).equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                send(ex, 401, "{}");
                return;
            }
            String csrf = ex.getRequestHeaders().getFirst("X-CSRF-Token");
            if ("Fetch".equals(csrf)) {
                calls.add("Fetch");
                if (scenario == Scenario.AUTH) {
                    send(ex, 401, "{}");
                    return;
                }
                ex.getResponseHeaders().add("X-CSRF-Token", "csrf-" + calls.size());
                send(ex, 200, "{}");
                return;
            }
            if (ex.getRequestMethod().equals("GET")) {
                if (ex.getRequestURI().getPath().endsWith("/A_ProductDescription")) {
                    descriptionCalls.incrementAndGet();
                    send(
                            ex,
                            200,
                            """
                            {"d":{"results":[
                            	{"Product":"MAT-100110","ProductDescription":"글라스 리프트 핀"},
                            	{"Product":"MAT-100111","ProductDescription":"진공 흡착 패드"}
                            ]}}
                            """);
                    return;
                }
                calls.add(ex.getRequestURI().getQuery());
                String row =
                        switch (scenario) {
                            case DIFFERENT -> ROW.replace("\"2\"", "\"3\"");
                            case ITEM_DIFFERENT ->
                                    ROW
                                            + ","
                                            + EXTRA_ROW.replace(
                                                    "\"Material\":null",
                                                    "\"Material\":\"MAT-100111\"");
                            case UNIT_DIFFERENT ->
                                    ROW + "," + EXTRA_ROW.replace("\"EA\"", "\"BOX\"");
                            case DATE_DIFFERENT ->
                                    ROW + "," + EXTRA_ROW.replace("2027-01-22", "2027-01-23");
                            case APPROVED -> ROW.replace("Awaiting Approval", "Approved");
                            case BUYER -> buyer(ROW + "," + SECOND_ROW, "P20101");
                            case BUYER_BLANK -> buyer(ROW, "");
                            case BUYER_DIFFERENT ->
                                    buyer(ROW, "P20101") + "," + buyer(SECOND_ROW, "P20102");
                            case BUYER_PARTIAL -> buyer(ROW, "P20101") + "," + SECOND_ROW;
                            case DELETED ->
                                    ROW.replace("Awaiting Approval", "Approved")
                                            .replace("\"IsDeleted\":\"\"", "\"IsDeleted\":\"X\"");
                            case ONE_DELETED ->
                                    ROW.replace("Awaiting Approval", "Approved")
                                                    .replace(
                                                            "\"IsDeleted\":\"\"",
                                                            "\"IsDeleted\":\"X\"")
                                            + ","
                                            + EXTRA_ROW.replace(
                                                    "\"BaseUnit\"",
                                                    "\"ProcurementStatus\":\"Approved\",\"IsDeleted\":\"\",\"BaseUnit\"");
                            case ONE_DELETED_REST_WAITING ->
                                    ROW.replace("Awaiting Approval", "Approved")
                                                    .replace(
                                                            "\"IsDeleted\":\"\"",
                                                            "\"IsDeleted\":\"X\"")
                                            + ","
                                            + EXTRA_ROW.replace(
                                                    "\"BaseUnit\"",
                                                    "\"ProcurementStatus\":\"Awaiting Approval\",\"IsDeleted\":\"\",\"BaseUnit\"");
                            case BLANK_TEXT_MULTILINE ->
                                    """
                                    {"PurchaseRequisition":"0010001046","PurchaseRequisitionItem":"00001","Material":"MAT-100110",
                                    "PurchaseRequisitionItemText":"","RequestedQuantity":"2",
                                    "BaseUnit":"EA","DeliveryDate":"2027-01-20T00:00:00Z","ProcurementStatus":"Approved","IsDeleted":""},
                                    {"PurchaseRequisition":"0010001046","PurchaseRequisitionItem":"00002","Material":"MAT-100111",
                                    "PurchaseRequisitionItemText":null,"RequestedQuantity":"3",
                                    "BaseUnit":"EA","DeliveryDate":"2027-01-21T00:00:00Z","ProcurementStatus":"Approved","IsDeleted":""}
                                    """;
                            case ABSENT -> "";
                            case DROPPED -> postBodies.isEmpty() ? "" : ROW;
                            default -> ROW;
                        };
                int status =
                        switch (scenario) {
                            case LOOKUP_FAILURE -> 403;
                            case NOT_FOUND -> 404;
                            case FAILED -> 503;
                            default -> 200;
                        };
                send(ex, status, "{\"d\":{\"results\":[" + row + "]}}");
                return;
            }
            calls.add(csrf);
            byte[] request = ex.getRequestBody().readAllBytes();
            postBodies.add(new String(request, StandardCharsets.UTF_8));
            if (!Integer.toString(request.length)
                    .equals(ex.getRequestHeaders().getFirst("Content-Length"))) {
                send(ex, 400, "{}");
                return;
            }
            switch (scenario) {
                case CREATED -> send(ex, 201, SUCCESS);
                case CREATED_QTY -> send(ex, 201, SUCCESS.replace("\"2\"", "\"3\""));
                case CREATED_UNIT -> send(ex, 201, SUCCESS.replace("\"EA\"", "\"BOX\""));
                case CREATED_DATE -> send(ex, 201, SUCCESS.replace("2027-01-20", "2027-01-21"));
                case CREATED_MISSING -> send(ex, 201, SUCCESS.replace(ROW, ""));
                case CREATED_EXTRA -> send(ex, 201, SUCCESS.replace(ROW, ROW + "," + EXTRA_ROW));
                case MULTILINE -> send(ex, 201, SUCCESS.replace(ROW, ROW + "," + EXTRA_ROW));
                case CSRF_ONCE, CSRF_TWICE -> {
                    if (scenario == Scenario.CSRF_ONCE && postBodies.size() == 2) {
                        send(ex, 201, SUCCESS);
                    } else {
                        ex.getResponseHeaders().add("X-CSRF-Token", "Required");
                        send(ex, 403, "CSRF Token required");
                    }
                }
                case FORBIDDEN -> send(ex, 403, "{}");
                case DUPLICATE,
                        DIFFERENT,
                        LOOKUP_FAILURE,
                        COUNT_DIFFERENT,
                        ITEM_DIFFERENT,
                        UNIT_DIFFERENT,
                        DATE_DIFFERENT ->
                        send(ex, 409, CONFLICT);
                case UNKNOWN -> send(ex, 409, CONFLICT.replace(NUMBER, ""));
                case BAD_INPUT ->
                        send(
                                ex,
                                422,
                                "{\"error\":{\"code\":\"PR_ITEM_INVALID\",\"message\":\""
                                        + PRIVATE_ERROR
                                        + "\"}}");
                case BAD_RESPONSE -> send(ex, 201, "{");
                case FAILED -> send(ex, 500, "{}");
                case DROPPED -> {}
                default -> send(ex, 500, "{}");
            }
        }
    }

    private static String buyer(String row, String empNo) {
        return row.replace(
                "\"BaseUnit\"", "\"YY1_ResponsibleBuyer\":\"" + empNo + "\",\"BaseUnit\"");
    }

    private static void send(HttpExchange ex, int status, String content) throws IOException {
        byte[] body = content.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, body.length);
        ex.getResponseBody().write(body);
    }

    @Test
    void createsWithOriginalExternalReferencesAndCanonicalQuantity(CapturedOutput logs)
            throws Exception {
        create(REQUEST)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.prNo").value(NUMBER))
                .andExpect(jsonPath("$.data.lines[0].lineNo").value("00001"))
                .andExpect(jsonPath("$.data.lines[0].itemCode").value("MAT-100110"));
        assertEquals(List.of("Fetch", "csrf-1"), calls);
        JsonNode body = json.readTree(postBodies.getFirst());
        assertEquals("ZMNT", body.path("PurchaseRequisitionType").stringValue());
        assertEquals("글라스 리프트 핀", body.path("PurReqnDescription").stringValue());
        assertFalse(body.has("requester"));
        JsonNode item = body.path("to_PurchaseReqnItem").path(0);
        assertEquals("00001", item.path("PurchaseRequisitionItem").stringValue());
        assertEquals("1", item.path("PurReqnItemExternalReference").stringValue());
        assertEquals(KEY, item.path("PurReqnExternalReference").stringValue());
        assertEquals("VENFIT", item.path("PurReqnExternalSystemId").stringValue());
        assertEquals("2", item.path("RequestedQuantity").stringValue());
        assertEquals("/Date(1800403200000)/", item.path("DeliveryDate").stringValue());
        assertFalse(logs.getAll().contains(TOKEN));
    }

    @Test
    void retriesOnlyRequiredCsrfOnce() throws Exception {
        scenario = Scenario.CSRF_ONCE;
        create(REQUEST).andExpect(status().isCreated());
        assertEquals(List.of("Fetch", "csrf-1", "Fetch", "csrf-3"), calls);
        assertEquals(postBodies.get(0), postBodies.get(1));
        reset();
        scenario = Scenario.CSRF_TWICE;
        create(REQUEST)
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("ERP_UNAVAILABLE"));
        assertEquals(List.of("Fetch", "csrf-1", "Fetch", "csrf-3"), calls);
    }

    @Test
    void sendsSeveralLinesIncludingOneWithoutAnErpItemCode() throws Exception {
        scenario = Scenario.MULTILINE;
        create(REQUEST.replace("]}", EXTRA_LINE + "]}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.lines.length()").value(2))
                .andExpect(jsonPath("$.data.lines[1].lineNo").value("00002"))
                .andExpect(
                        jsonPath("$.data.lines[1].itemCode")
                                .value(org.hamcrest.Matchers.nullValue()));
        var root = json.readTree(postBodies.getFirst());
        assertEquals("글라스 리프트 핀 외 1건", root.path("PurReqnDescription").stringValue());
        var items = root.path("to_PurchaseReqnItem");
        assertEquals("MAT-100110", items.path(0).path("Material").stringValue());
        assertFalse(items.path(1).has("Material"));
        assertEquals("현장 제작 자재", items.path(1).path("PurchaseRequisitionItemText").stringValue());
    }

    @Test
    void comparesAllLinesForDifferentCountItemUnitAndDate() throws Exception {
        String request = REQUEST.replace("]}", EXTRA_LINE + "]}");
        for (var mismatch :
                List.of(
                        Scenario.COUNT_DIFFERENT,
                        Scenario.ITEM_DIFFERENT,
                        Scenario.UNIT_DIFFERENT,
                        Scenario.DATE_DIFFERENT)) {
            reset();
            scenario = mismatch;
            create(request)
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error.code").value("IDEMPOTENCY_CONFLICT"));
            assertEquals(1, postBodies.size());
        }
    }

    @Test
    void doesNotConfirmACreatedRequestWhoseLinesDiffer() throws Exception {
        for (var mismatch :
                List.of(
                        Scenario.CREATED_QTY,
                        Scenario.CREATED_UNIT,
                        Scenario.CREATED_DATE,
                        Scenario.CREATED_MISSING,
                        Scenario.CREATED_EXTRA)) {
            reset();
            scenario = mismatch;
            create(REQUEST)
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.error.code").value("ERP_UNAVAILABLE"));
            assertEquals(1, postBodies.size(), mismatch.name());
        }
    }

    @Test
    void readsLineNumbersAsStringsAndIgnoresLeadingZeros() throws Exception {
        create(REQUEST.replace("\"lineNo\":\"1\"", "\"lineNo\":\"00001\""))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.lines[0].lineNo").value("00001"));
        reset();
        for (String bad :
                List.of("1", "\"0\"", "\"-1\"", "\"1a\"", "\"100000\"", "\"99999999999\"")) {
            create(REQUEST.replace("\"lineNo\":\"1\"", "\"lineNo\":" + bad))
                    .andExpect(status().isUnprocessableContent());
        }
        create(
                        REQUEST.replace(
                                "]}",
                                EXTRA_LINE.replace("\"lineNo\":\"2\"", "\"lineNo\":\"01\"") + "]}"))
                .andExpect(status().isUnprocessableContent());
        assertEquals(List.of(), postBodies);
    }

    @Test
    void preservesAuthErrorsWithoutRetry() throws Exception {
        scenario = Scenario.AUTH;
        create(REQUEST)
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("AUTH_REQUIRED"));
        assertEquals(List.of("Fetch"), calls);
        reset();
        scenario = Scenario.FORBIDDEN;
        create(REQUEST)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("ERP_FORBIDDEN"));
        assertEquals(List.of("Fetch", "csrf-1"), calls);
    }

    @Test
    void acceptsDuplicateOnlyAfterComparingStoredLines() throws Exception {
        scenario = Scenario.DUPLICATE;
        create(REQUEST).andExpect(status().isOk()).andExpect(jsonPath("$.data.prNo").value(NUMBER));
        assertEquals(
                List.of("Fetch", "csrf-1", "$filter=PurchaseRequisition eq '" + NUMBER + "'"),
                calls);
        reset();
        scenario = Scenario.DIFFERENT;
        create(REQUEST)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("IDEMPOTENCY_CONFLICT"));
        assertEquals(1, postBodies.size());
    }

    @Test
    void neverResendsWhenTheWriteResultIsUnknown() throws Exception {
        for (var failure :
                List.of(
                        Scenario.DROPPED,
                        Scenario.FAILED,
                        Scenario.BAD_RESPONSE,
                        Scenario.UNKNOWN,
                        Scenario.LOOKUP_FAILURE)) {
            reset();
            scenario = failure;
            create(REQUEST)
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.error.code").value("ERP_UNAVAILABLE"))
                    .andExpect(jsonPath("$.error.message").value("ERP 응답을 확인하지 못했습니다."));
            assertEquals(1, postBodies.size(), failure.name());
        }
    }

    @Test
    void validatesQuantityTypeAndMapsVdfRejection(CapturedOutput logs) throws Exception {
        create(REQUEST.replace("\"2.000\"", "2.000")).andExpect(status().isUnprocessableContent());
        assertEquals(List.of(), calls);
        scenario = Scenario.BAD_INPUT;
        create(REQUEST)
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
        assertEquals(1, postBodies.size());
        assertFalse(logs.getAll().contains(PRIVATE_ERROR));
    }

    @Test
    void readsApprovalAndKeepsDeletedLinesInTheirErpStatus() throws Exception {
        detail("10001046")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.prNo").value(NUMBER))
                .andExpect(jsonPath("$.data.updatedAt").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.lines[0].qty").value("2.000"))
                .andExpect(jsonPath("$.data.lines[0].desiredDate").value("2027-01-20"))
                .andExpect(jsonPath("$.data.lines[0].status").value("Awaiting Approval"))
                .andExpect(jsonPath("$.data.erpCondition.reason").value("NOT_APPROVED"));
        scenario = Scenario.APPROVED;
        detail(NUMBER)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.erpCondition.ready").value(true))
                .andExpect(jsonPath("$.data.lines[0].deleted").doesNotExist())
                .andExpect(jsonPath("$.data.erpCondition.reason").doesNotExist());
        scenario = Scenario.DELETED;
        detail(NUMBER)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.lines[0].status").value("Approved"))
                .andExpect(jsonPath("$.data.lines[0].deleted").value(true))
                .andExpect(jsonPath("$.data.erpCondition.ready").value(false))
                .andExpect(jsonPath("$.data.erpCondition.reason").value("DELETED"));
        // 남은 행이 있으면 남은 행만으로 정한다.
        scenario = Scenario.ONE_DELETED;
        detail(NUMBER)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.lines[0].deleted").value(true))
                .andExpect(jsonPath("$.data.lines[1].deleted").doesNotExist())
                .andExpect(jsonPath("$.data.erpCondition.ready").value(true));
        scenario = Scenario.ONE_DELETED_REST_WAITING;
        detail(NUMBER)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.erpCondition.ready").value(false))
                .andExpect(jsonPath("$.data.erpCondition.reason").value("NOT_APPROVED"));
    }

    @Test
    void returnsTheBuyerOnlyWhenEveryLineHasTheSameOne() throws Exception {
        scenario = Scenario.BUYER;
        detail(NUMBER)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.buyerEmpNo").value("P20101"));
        for (var unknown :
                List.of(
                        Scenario.APPROVED,
                        Scenario.BUYER_BLANK,
                        Scenario.BUYER_DIFFERENT,
                        Scenario.BUYER_PARTIAL)) {
            scenario = unknown;
            detail(NUMBER)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.buyerEmpNo").doesNotExist());
        }
    }

    @Test
    void mapsAbsentDetailAndErp404ToNotFound() throws Exception {
        for (var missing : List.of(Scenario.ABSENT, Scenario.NOT_FOUND)) {
            scenario = missing;
            detail(NUMBER)
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
        }
    }

    @Test
    void findsStoredRequestAfterDroppedResponseWithoutSendingItAgain() throws Exception {
        scenario = Scenario.DROPPED;
        lookup().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.found").value(false))
                .andExpect(jsonPath("$.data.prNo").doesNotExist());
        create(REQUEST).andExpect(status().isServiceUnavailable());
        lookup().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.found").value(true))
                .andExpect(jsonPath("$.data.prNo").value(NUMBER))
                .andExpect(jsonPath("$.data.lines[0].lineNo").value("00001"));
        assertEquals(1, postBodies.size());
        assertEquals("$filter=PurReqnExternalReference eq '" + KEY + "'", calls.getLast());
    }

    @Test
    void preservesLookupFailureAsUnknown() throws Exception {
        scenario = Scenario.FAILED;
        lookup().andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.message").value("ERP를 조회하지 못했습니다."));
    }

    @Test
    void bulkLoadsProductDescriptionsOnceForBlankPrLineNames() throws Exception {
        scenario = Scenario.BLANK_TEXT_MULTILINE;
        detail(NUMBER)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.lines[0].itemName").value("글라스 리프트 핀"))
                .andExpect(jsonPath("$.data.lines[1].itemName").value("진공 흡착 패드"));
        assertEquals(1, descriptionCalls.get());
    }

    private ResultActions lookup() throws Exception {
        return mvc.perform(
                get("/erp/v1/purchase-requests")
                        .param("requestKey", KEY)
                        .header("X-ERP-Access-Token", TOKEN));
    }

    private ResultActions detail(String number) throws Exception {
        return mvc.perform(
                get("/erp/v1/purchase-requests/{number}", number)
                        .header("X-ERP-Access-Token", TOKEN));
    }

    private ResultActions create(String request) throws Exception {
        return mvc.perform(
                post("/erp/v1/purchase-requests")
                        .header("X-ERP-Access-Token", TOKEN)
                        .header("Idempotency-Key", KEY)
                        .contentType("application/json")
                        .content(request));
    }
}
