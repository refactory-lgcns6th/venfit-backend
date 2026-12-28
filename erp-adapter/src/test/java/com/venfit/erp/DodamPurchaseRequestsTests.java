package com.venfit.erp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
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
class DodamPurchaseRequestsTests {

    private static final String TOKEN = "dodam-pr-secret";
    private static final String KEY = "a123a123a123a123a123a123a123a123";
    private static final String PR_NO = "QP20261225001";
    private static final String REQUEST =
            """
            {"requester":"E1001","lines":[{"lineNo":"1","itemCode":"CL-50","itemName":"헤룰 클램프",
            "spec":"50A, SUS304","qty":"2.000","unit":"EA","desiredDate":"2027-01-20"}]}
            """;
    private static final String EXTRA_LINE =
            """
            ,{"lineNo":"2","itemCode":null,"itemName":"현장 제작 자재","spec":"SUS304, 100mm","qty":"1.500","unit":"EA","desiredDate":"2027-01-22"}
            """;
    private static final String LINE1_CREATE =
            """
            {"line_no":1,"item_code":"CL-50","requested_qty_milli":2000,"item_name":"","spec":"","uom_code":"",
            "need_by":"2027-01-20","deleted":null}
            """;
    private static final String LINE1_DETAIL =
            """
            {"line_no":1,"item_code":"CL-50","requested_qty_milli":2000,"item_name":"헤룰 클램프","spec":"50A, SUS304","uom_code":"EA",
            "need_by":"2027-01-20","deleted":null}
            """;
    private static final String LINE2 =
            """
            {"line_no":2,"item_code":null,"requested_qty_milli":1500,"item_name":"현장 제작 자재","spec":"SUS304, 100mm","uom_code":"EA",
            "need_by":"2027-01-22","deleted":null}
            """;

    private static final String DELETED =
            "\"deleted\":{\"at\":\"2026-12-25 11:00:00\",\"by\":\"E1001\",\"reason\":\"불필요\"}";

    enum Scenario {
        CREATED,
        MULTILINE,
        DUPLICATE,
        DIFFERENT_QTY,
        CONFLICT_OTHER_SITE,
        DROPPED,
        BAD_RESPONSE,
        SERVER_ERROR,
        SUBMITTED,
        NO_HISTORY,
        APPROVED,
        CLOSED,
        CLOSED_OFFSET,
        DELETED_LINE,
        ONE_DELETED,
        NOT_FOUND,
        LOOKUP_FOUND,
        LOOKUP_EMPTY,
        LOOKUP_FAIL
    }

    private static HttpServer erp;
    private static final List<String> postBodies = new CopyOnWriteArrayList<>();
    private static final List<String> getPaths = new CopyOnWriteArrayList<>();
    private static volatile Scenario scenario;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @DynamicPropertySource
    static void server(DynamicPropertyRegistry registry) throws IOException {
        erp = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        erp.createContext("/", DodamPurchaseRequestsTests::handle);
        erp.start();
        registry.add("venfit.erp.type", () -> "DODAM");
        registry.add("venfit.erp.site-code", () -> "IC");
        registry.add("venfit.mail.address", () -> "procurement@dodam.example");
        registry.add(
                "spring.http.serviceclient.dodam.base-url",
                () -> "http://127.0.0.1:" + erp.getAddress().getPort());
        registry.add("spring.http.serviceclient.mailpit.base-url", () -> "http://127.0.0.1:1");
    }

    @AfterAll
    static void stop() {
        erp.stop(0);
    }

    @BeforeEach
    void reset() {
        scenario = Scenario.CREATED;
        postBodies.clear();
        getPaths.clear();
    }

    private static void handle(HttpExchange ex) throws IOException {
        try (ex) {
            if (!("Bearer " + TOKEN).equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                reply(ex, 401, "{}");
                return;
            }
            String path = ex.getRequestURI().getPath();
            String query = ex.getRequestURI().getQuery();
            if ("GET".equals(ex.getRequestMethod())) {
                getPaths.add(path + (query == null ? "" : "?" + query));
                if (path.endsWith("/items")) {
                    reply(
                            ex,
                            200,
                            """
                            [{"item_code":"CL-50","name":"헤룰 클램프","spec":"50A, SUS304","uom_code":"EA",
                            "pack_uom_code":"BX","pack_qty_milli":20000}]
                            """);
                    return;
                }
                if (path.endsWith("/approval-requests")) {
                    if (scenario == Scenario.LOOKUP_FAIL) {
                        reply(ex, 503, "{}");
                    } else if (scenario == Scenario.LOOKUP_EMPTY
                            || (scenario == Scenario.DROPPED && postBodies.isEmpty())) {
                        reply(ex, 200, "[]");
                    } else {
                        reply(
                                ex,
                                200,
                                "[{\"request_no\":\""
                                        + PR_NO
                                        + "\",\"lines\":["
                                        + LINE1_CREATE
                                        + "]}]");
                    }
                    return;
                }
                if (scenario == Scenario.NOT_FOUND) {
                    reply(ex, 404, "{\"error\":{\"status\":404,\"message\":\"없음\"}}");
                    return;
                }
                String state =
                        switch (scenario) {
                            case APPROVED, CLOSED, CLOSED_OFFSET, DELETED_LINE, ONE_DELETED ->
                                    "approved";
                            default -> "submitted";
                        };
                String closed =
                        switch (scenario) {
                            case CLOSED ->
                                    "{\"at\":\"2026-12-25 15:37:23\",\"by\":\"E2001\",\"reason\":\"취소\"}";
                            case CLOSED_OFFSET ->
                                    "{\"at\":\"2026-12-25T06:37:23Z\",\"by\":\"E2001\",\"reason\":\"취소\"}";
                            default -> "null";
                        };
                String happenedAt =
                        scenario == Scenario.CLOSED_OFFSET
                                ? "2026-12-25T06:37:23Z"
                                : "2026-12-25 15:37:23";
                String line =
                        switch (scenario) {
                            case DIFFERENT_QTY -> LINE1_DETAIL.replace("2000", "3000");
                            case DELETED_LINE -> LINE1_DETAIL.replace("\"deleted\":null", DELETED);
                            case ONE_DELETED ->
                                    LINE1_DETAIL.replace("\"deleted\":null", DELETED) + "," + LINE2;
                            default -> LINE1_DETAIL;
                        };
                reply(
                        ex,
                        200,
                        """
                        {"request_no":"%s","approval_state":"%s","closed":%s,%s
                        "history":[%s],
                        "lines":[%s]}
                        """
                                .formatted(
                                        PR_NO,
                                        state,
                                        closed,
                                        switch (scenario) {
                                            case CLOSED -> "\"buyer_emp_no\":\"E2001\",";
                                            case DELETED_LINE -> "\"buyer_emp_no\":null,";
                                            case NO_HISTORY -> "\"buyer_emp_no\":\"\",";
                                            default -> "";
                                        },
                                        scenario == Scenario.NO_HISTORY
                                                ? ""
                                                : "{\"seq\":1,\"action\":\"submit\",\"happened_at\":\""
                                                        + happenedAt
                                                        + "\"}",
                                        line));
                return;
            }
            byte[] bytes = ex.getRequestBody().readAllBytes();
            postBodies.add(new String(bytes, StandardCharsets.UTF_8));
            if (!Integer.toString(bytes.length)
                    .equals(ex.getRequestHeaders().getFirst("Content-Length"))) {
                reply(ex, 400, "{}");
                return;
            }
            switch (scenario) {
                case CREATED ->
                        reply(
                                ex,
                                201,
                                "{\"request_no\":\""
                                        + PR_NO
                                        + "\",\"lines\":["
                                        + LINE1_CREATE
                                        + "]}");
                case MULTILINE ->
                        reply(
                                ex,
                                201,
                                "{\"request_no\":\""
                                        + PR_NO
                                        + "\",\"lines\":["
                                        + LINE1_CREATE
                                        + ","
                                        + LINE2
                                        + "]}");
                case DUPLICATE, DIFFERENT_QTY ->
                        reply(
                                ex,
                                409,
                                "{\"error\":{\"status\":409,\"message\":\"중복\",\"site\":\"IC\",\"request_no\":\""
                                        + PR_NO
                                        + "\"}}");
                case CONFLICT_OTHER_SITE ->
                        reply(ex, 409, "{\"error\":{\"status\":409,\"message\":\"다른 사업장\"}}");
                case DROPPED -> {}
                case BAD_RESPONSE ->
                        reply(
                                ex,
                                201,
                                "{\"request_no\":\""
                                        + PR_NO
                                        + "\",\"lines\":["
                                        + LINE1_CREATE.replace("2000", "9000")
                                        + "]}");
                case SERVER_ERROR -> reply(ex, 500, "{}");
                default -> reply(ex, 500, "{}");
            }
        }
    }

    private static void reply(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
    }

    @Test
    void createsApprovalRequestWithMilliQtyAndSubmitTrue(CapturedOutput logs) throws Exception {
        create(REQUEST)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.prNo").value(PR_NO))
                .andExpect(jsonPath("$.data.lines[0].lineNo").value("1"))
                .andExpect(jsonPath("$.data.lines[0].itemCode").value("CL-50"));
        JsonNode body = json.readTree(postBodies.getFirst());
        assertEquals(KEY, body.path("interface_key").stringValue());
        assertTrue(body.path("submit").booleanValue());
        assertEquals("헤룰 클램프", body.path("reason").stringValue());
        assertEquals(2000, body.path("lines").path(0).path("qty_milli").longValue());
        assertEquals("2027-01-20", body.path("lines").path(0).path("need_by").stringValue());
        assertFalse(logs.getAll().contains(TOKEN));
    }

    @Test
    void createsMultilineWithUnregisteredItemAndCountReason() throws Exception {
        scenario = Scenario.MULTILINE;
        create(REQUEST.replace("]}", EXTRA_LINE + "]}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.lines.length()").value(2))
                .andExpect(jsonPath("$.data.lines[1].lineNo").value("2"))
                .andExpect(
                        jsonPath("$.data.lines[1].itemCode")
                                .value(org.hamcrest.Matchers.nullValue()));
        JsonNode body = json.readTree(postBodies.getFirst());
        assertEquals("헤룰 클램프 외 1건", body.path("reason").stringValue());
        JsonNode line2 = body.path("lines").path(1);
        assertFalse(line2.has("item_code"));
        assertEquals("현장 제작 자재", line2.path("item_name").stringValue());
        assertEquals("SUS304, 100mm", line2.path("spec").stringValue());
        assertEquals("EA", line2.path("uom_code").stringValue());
        assertEquals(1500, line2.path("qty_milli").longValue());
    }

    @Test
    void readsLineNumbersAsStringsAndIgnoresLeadingZeros() throws Exception {
        create(REQUEST.replace("\"lineNo\":\"1\"", "\"lineNo\":\"001\""))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.lines[0].lineNo").value("1"));
        assertEquals(
                1,
                json.readTree(postBodies.getFirst())
                        .path("lines")
                        .path(0)
                        .path("line_no")
                        .intValue());
        create(REQUEST.replace("\"lineNo\":\"1\"", "\"lineNo\":1"))
                .andExpect(status().isUnprocessableContent());
        assertEquals(1, postBodies.size());
    }

    @Test
    void validatesPrecisionAndMissingUnregisteredSpec() throws Exception {
        create(REQUEST.replace("2.000", "2.0001"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
        String noSpec = REQUEST.replace("\"CL-50\"", "null").replace("\"50A, SUS304\"", "null");
        create(noSpec)
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
        assertEquals(List.of(), postBodies);
    }

    @Test
    void recovers409OnlyWhenStoredLinesMatch() throws Exception {
        scenario = Scenario.DUPLICATE;
        create(REQUEST).andExpect(status().isOk()).andExpect(jsonPath("$.data.prNo").value(PR_NO));
        assertEquals(1, postBodies.size());
        reset();
        scenario = Scenario.DIFFERENT_QTY;
        create(REQUEST)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("IDEMPOTENCY_CONFLICT"));
        assertEquals(1, postBodies.size());
    }

    @Test
    void neverResendsOnDroppedOrMismatched201Response() throws Exception {
        for (var failure :
                List.of(
                        Scenario.DROPPED,
                        Scenario.BAD_RESPONSE,
                        Scenario.SERVER_ERROR,
                        Scenario.CONFLICT_OTHER_SITE)) {
            reset();
            scenario = failure;
            create(REQUEST)
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.error.code").value("ERP_UNAVAILABLE"));
            assertEquals(1, postBodies.size(), failure.name());
        }
    }

    @Test
    void mapsApprovalClosedDeletedAndNotFound() throws Exception {
        scenario = Scenario.SUBMITTED;
        detail().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("submitted"))
                .andExpect(jsonPath("$.data.closed").doesNotExist())
                .andExpect(jsonPath("$.data.updatedAt").exists())
                .andExpect(jsonPath("$.data.erpCondition.ready").value(false))
                .andExpect(jsonPath("$.data.erpCondition.reason").value("NOT_APPROVED"));

        // ERP가 시각을 주지 않으면 만들어 넣지 않는다.
        scenario = Scenario.NO_HISTORY;
        detail().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.buyerEmpNo").doesNotExist())
                .andExpect(jsonPath("$.data.updatedAt").value(org.hamcrest.Matchers.nullValue()));

        scenario = Scenario.APPROVED;
        detail().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.lines[0].deleted").doesNotExist())
                .andExpect(jsonPath("$.data.buyerEmpNo").doesNotExist())
                .andExpect(jsonPath("$.data.erpCondition.ready").value(true))
                .andExpect(jsonPath("$.data.erpCondition.reason").doesNotExist());

        scenario = Scenario.CLOSED;
        detail().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("approved"))
                .andExpect(jsonPath("$.data.closed.by").value("E2001"))
                .andExpect(jsonPath("$.data.buyerEmpNo").value("E2001"))
                .andExpect(jsonPath("$.data.erpCondition.ready").value(false))
                .andExpect(jsonPath("$.data.erpCondition.reason").value("CLOSED"));

        scenario = Scenario.DELETED_LINE;
        detail().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.lines[0].deleted").value(true))
                .andExpect(jsonPath("$.data.buyerEmpNo").doesNotExist())
                .andExpect(jsonPath("$.data.erpCondition.ready").value(false))
                .andExpect(jsonPath("$.data.erpCondition.reason").value("DELETED"));

        scenario = Scenario.ONE_DELETED;
        detail().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.lines[0].deleted").value(true))
                .andExpect(jsonPath("$.data.lines[1].deleted").doesNotExist())
                .andExpect(jsonPath("$.data.erpCondition.ready").value(true));

        scenario = Scenario.NOT_FOUND;
        detail().andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
    }

    @Test
    void looksUpByInterfaceKeyAfterDroppedPost() throws Exception {
        scenario = Scenario.DROPPED;
        lookup().andExpect(status().isOk()).andExpect(jsonPath("$.data.found").value(false));
        create(REQUEST).andExpect(status().isServiceUnavailable());
        lookup().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.found").value(true))
                .andExpect(jsonPath("$.data.prNo").value(PR_NO))
                .andExpect(jsonPath("$.data.lines[0].lineNo").value("1"));
        assertEquals(
                "/erp/purchase/sites/IC/approval-requests?interface_key=" + KEY,
                getPaths.getLast());
        assertEquals(1, postBodies.size());

        scenario = Scenario.LOOKUP_FAIL;
        lookup().andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("ERP_UNAVAILABLE"));
    }

    @Test
    void rejectsUnitMismatchBeforeCreatingInDodam() throws Exception {
        String wrongUnit = REQUEST.replace("\"unit\":\"EA\"", "\"unit\":\"BX\"");
        create(wrongUnit)
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"))
                .andExpect(
                        jsonPath("$.error.details[0]")
                                .value(
                                        org.hamcrest.Matchers.allOf(
                                                org.hamcrest.Matchers.containsString("1"),
                                                org.hamcrest.Matchers.containsString("unit"))));
        assertEquals(List.of(), postBodies);
        assertEquals(1, getPaths.stream().filter(p -> p.endsWith("/items")).count());
    }

    @Test
    void convertsNaiveDodamTimestampsUsingConfiguredTimeZoneAndKeepsOffsets() throws Exception {
        scenario = Scenario.CLOSED;
        detail().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.updatedAt").value("2026-12-25T06:37:23Z"))
                .andExpect(jsonPath("$.data.closed.at").value("2026-12-25T06:37:23Z"));

        scenario = Scenario.CLOSED_OFFSET;
        detail().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.updatedAt").value("2026-12-25T06:37:23Z"))
                .andExpect(jsonPath("$.data.closed.at").value("2026-12-25T06:37:23Z"));
    }

    private ResultActions create(String body) throws Exception {
        return mvc.perform(
                post("/erp/v1/purchase-requests")
                        .header("X-ERP-Access-Token", TOKEN)
                        .header("Idempotency-Key", KEY)
                        .contentType("application/json")
                        .content(body));
    }

    private ResultActions detail() throws Exception {
        return mvc.perform(
                get("/erp/v1/purchase-requests/" + PR_NO).header("X-ERP-Access-Token", TOKEN));
    }

    private ResultActions lookup() throws Exception {
        return mvc.perform(
                get("/erp/v1/purchase-requests")
                        .param("requestKey", KEY)
                        .header("X-ERP-Access-Token", TOKEN));
    }
}
