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
class DodamQuotationTests {

    private static final String TOKEN = "dodam-quote-secret";
    private static final String KEY = "00000000000000000000000000000001";
    private static final String PR_NO = "QP20261225001";
    private static final String AMOUNT = "196000";
    private static final String LINE =
            """
            {"transferKey":"quote-%s","lineNo":"1","supplierCode":"%s",
            "quotedOn":"2026-12-25","qty":"2.000","uom":"EA","finalAmount":"%s.00","leadTimeDays":5%s}
            """;
    private static final String ACCEPTED =
            """
            {"external_ref":"quote-V100","document_type":"quote","request_no":"QP20261225001","vendor":"V100",
            "status":"accepted","erp_registration_no":"42","revision":1}
            """;

    enum Mode {
        ACCEPT,
        DROP_MIDDLE,
        REJECT_ONE,
        VERSION_CONFLICT,
        EXTERNAL_REF_CONFLICT,
        AUTH_FIRST,
        AUTH_MIDDLE,
        SERVER_ERROR,
        PR_LOOKUP_FAIL
    }

    private static HttpServer erp;
    private static final List<String> payloads = new CopyOnWriteArrayList<>();
    private static final List<String> getPaths = new CopyOnWriteArrayList<>();
    private static volatile Mode mode;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @DynamicPropertySource
    static void server(DynamicPropertyRegistry registry) throws IOException {
        erp = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        erp.createContext("/", DodamQuotationTests::handle);
        erp.start();
        registry.add("venfit.erp.type", () -> "DODAM");
        registry.add("venfit.erp.site-code", () -> "IC");
        registry.add("venfit.mail.address", () -> "procurement@dodam.example");
        registry.add(
                "spring.http.serviceclient.dodam.base-url",
                () -> "http://127.0.0.1:" + erp.getAddress().getPort());
        registry.add(
                "spring.http.serviceclient.dodam-quote.base-url",
                () -> "http://127.0.0.1:" + erp.getAddress().getPort());
        registry.add("spring.http.serviceclient.mailpit.base-url", () -> "http://127.0.0.1:1");
    }

    @AfterAll
    static void stop() {
        erp.stop(0);
    }

    @BeforeEach
    void reset() {
        mode = Mode.ACCEPT;
        payloads.clear();
        getPaths.clear();
    }

    private static void handle(HttpExchange ex) throws IOException {
        try (ex) {
            if (!("Bearer " + TOKEN).equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                reply(ex, 401, "{}");
                return;
            }
            String path = ex.getRequestURI().getPath();
            if ("GET".equals(ex.getRequestMethod())) {
                getPaths.add(path);
                if (path.contains("/integration-documents/quote/")) {
                    if (path.endsWith("/absent")) {
                        reply(ex, 404, "{\"error\":{\"status\":404,\"message\":\"없음\"}}");
                    } else if (path.endsWith("/rejected")) {
                        reply(
                                ex,
                                200,
                                """
                                {"external_ref":"rejected","document_type":"quote","request_no":"QP20261225001",
                                "vendor":"V200","status":"rejected","erp_registration_no":null,"lines":[],
                                "error":{"status":422,"code":"REQUEST_NOT_APPROVED","message":"미승인"}}
                                """);
                    } else {
                        reply(
                                ex,
                                200,
                                """
                                {"external_ref":"older","document_type":"quote","request_no":"QP20261225001",
                                "vendor":"V100","status":"accepted","erp_registration_no":"42","revision":1,
                                "currency":"KRW","source_ref":"approval-1","quote_no":"Q-1","valid_till":"2027-01-31",
                                "lines":[{"request_line":1,"erp_line_ref":1,"offered_qty_milli":2000,
                                "quoted_total_minor":196000,"unit_price_minor":98000,"delivery_on":"2027-01-15","lead_days":5}]}
                                """);
                    }
                    return;
                }
                if (path.endsWith("/approval-requests/" + PR_NO)) {
                    if (mode == Mode.PR_LOOKUP_FAIL) {
                        reply(ex, 503, "{}");
                    } else {
                        reply(
                                ex,
                                200,
                                """
                                {"request_no":"QP20261225001","lines":[{"line_no":1,"uom_code":"EA"}]}
                                """);
                    }
                    return;
                }
                reply(ex, 404, "{}");
                return;
            }
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            payloads.add(body);
            switch (mode) {
                case DROP_MIDDLE -> {
                    if (!body.contains("\"vendor_code\":\"V200\"")) {
                        reply(ex, 201, ACCEPTED);
                    }
                }
                case REJECT_ONE -> {
                    if (body.contains("\"vendor_code\":\"V200\"")) {
                        reply(
                                ex,
                                422,
                                "{\"error\":{\"status\":422,\"code\":\"REQUEST_CLOSED\",\"message\":\"종결\"}}");
                    } else {
                        reply(ex, 201, ACCEPTED);
                    }
                }
                case VERSION_CONFLICT ->
                        reply(
                                ex,
                                409,
                                "{\"error\":{\"status\":409,\"code\":\"QUOTE_VERSION_CONFLICT\",\"message\":\"구버전\"}}");
                case EXTERNAL_REF_CONFLICT ->
                        reply(
                                ex,
                                409,
                                "{\"error\":{\"status\":409,\"code\":\"EXTERNAL_REF_CONFLICT\",\"message\":\"충돌\"}}");
                case AUTH_FIRST -> reply(ex, 401, "{}");
                case AUTH_MIDDLE -> reply(ex, payloads.size() == 2 ? 403 : 201, ACCEPTED);
                case SERVER_ERROR -> reply(ex, 503, "{}");
                default -> reply(ex, 201, ACCEPTED);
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
    void validatesZeroPaddedLineNoAndFractionalWonBeforeCallingErp() throws Exception {
        send(line("V100").replace("\"lineNo\":\"1\"", "\"lineNo\":\"00001\""))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
        send(line("V100").replace(AMOUNT + ".00", AMOUNT + ".01"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
        assertEquals(List.of(), payloads);
    }

    @Test
    void sendsMilliAndMinorValuesAndRevisedPreviousExternalRef(CapturedOutput logs)
            throws Exception {
        String revised =
                LINE.formatted(
                        "V200",
                        "V200",
                        AMOUNT,
                        """
                        ,"unitPrice":"98000.00","vendorQuoteNo":"VQ-2026-0001","validUntil":"2027-01-31",
                        "previous":{"transferKey":"older","receiptNo":"42","revision":1}
                        """);
        send(line("V100"), revised)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.results[0].status").value("RECEIVED"))
                .andExpect(jsonPath("$.data.results[0].receiptNo").value("42"))
                .andExpect(jsonPath("$.data.results[0].revision").value(1));
        JsonNode first = json.readTree(payloads.getFirst());
        JsonNode second = json.readTree(payloads.getLast());
        assertFalse(first.has("previous_external_ref"));
        assertEquals(2000, first.path("lines").path(0).path("offered_qty_milli").longValue());
        assertEquals(196000, first.path("lines").path(0).path("quoted_total_minor").longValue());
        assertEquals("older", second.path("previous_external_ref").stringValue());
        assertEquals(98000, second.path("lines").path(0).path("unit_price_minor").longValue());
        assertEquals("VQ-2026-0001", second.path("quote_no").stringValue());
        assertFalse(logs.getAll().contains(TOKEN));
        assertFalse(logs.getAll().contains(AMOUNT));
    }

    @Test
    void isolatesDroppedOrRejectedVendorWithoutResending() throws Exception {
        mode = Mode.DROP_MIDDLE;
        send(line("V100"), line("V200"), line("V300"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.results[0].status").value("RECEIVED"))
                .andExpect(jsonPath("$.data.results[1].status").value("UNKNOWN"))
                .andExpect(jsonPath("$.data.results[2].status").value("RECEIVED"));
        assertEquals(3, payloads.size());

        reset();
        mode = Mode.REJECT_ONE;
        send(line("V100"), line("V200"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.results[0].status").value("RECEIVED"))
                .andExpect(jsonPath("$.data.results[1].status").value("REJECTED"))
                .andExpect(jsonPath("$.data.results[1].rejectReason").value("REQUEST_CLOSED"));
    }

    @Test
    void treatsExternalRefConflictAsUnknownAndVersionConflictAsRejected() throws Exception {
        mode = Mode.EXTERNAL_REF_CONFLICT;
        send(line("V100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.results[0].status").value("UNKNOWN"))
                .andExpect(jsonPath("$.data.results[0].rejectReason").doesNotExist());

        reset();
        mode = Mode.VERSION_CONFLICT;
        send(line("V100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.results[0].status").value("REJECTED"))
                .andExpect(
                        jsonPath("$.data.results[0].rejectReason").value("QUOTE_VERSION_CONFLICT"));

        reset();
        mode = Mode.AUTH_FIRST;
        send(line("V100")).andExpect(status().isUnauthorized());

        reset();
        mode = Mode.AUTH_MIDDLE;
        send(line("V100"), line("V200"), line("V300"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.results[0].status").value("RECEIVED"))
                .andExpect(jsonPath("$.data.results[1].status").value("FAILED"))
                .andExpect(jsonPath("$.data.results[2].status").value("FAILED"));
        assertEquals(2, payloads.size());
    }

    @Test
    void looksUpSubmissionsOfTheConfiguredSiteAndBuildsVdfCompatibleContent() throws Exception {
        mvc.perform(
                        get("/erp/v1/submissions")
                                .param("transferKeys", "older", "rejected", "absent")
                                .param("siteCode", "IC")
                                .header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.results[0].status").value("RECEIVED"))
                .andExpect(jsonPath("$.data.results[0].supplierCode").value("V100"))
                .andExpect(jsonPath("$.data.results[0].receiptNo").value("42"))
                .andExpect(jsonPath("$.data.results[0].revision").value(1))
                .andExpect(jsonPath("$.data.results[0].content.lineNo").value("1"))
                .andExpect(jsonPath("$.data.results[0].content.currency").value("KRW"))
                .andExpect(jsonPath("$.data.results[0].content.uom").value("EA"))
                .andExpect(jsonPath("$.data.results[0].content.qty").value("2.000"))
                .andExpect(jsonPath("$.data.results[0].content.finalAmount").value("196000.00"))
                .andExpect(jsonPath("$.data.results[0].content.unitPrice").value("98000.00"))
                .andExpect(jsonPath("$.data.results[0].content.deliveryDate").value("2027-01-15"))
                .andExpect(jsonPath("$.data.results[0].content.leadTimeDays").value(5))
                .andExpect(jsonPath("$.data.results[0].content.vendorQuoteNo").value("Q-1"))
                .andExpect(jsonPath("$.data.results[0].content.validUntil").value("2027-01-31"))
                .andExpect(jsonPath("$.data.results[0].content.rfqNo").doesNotExist())
                .andExpect(jsonPath("$.data.results[0].content.quotedOn").doesNotExist())
                .andExpect(jsonPath("$.data.results[1].status").value("REJECTED"))
                .andExpect(jsonPath("$.data.results[1].rejectReason").value("REQUEST_NOT_APPROVED"))
                .andExpect(jsonPath("$.data.results[2].status").value("NOT_FOUND"));
        assertEquals(
                "/erp/purchase/sites/IC/integration-documents/quote/older", getPaths.getFirst());

        mode = Mode.PR_LOOKUP_FAIL;
        mvc.perform(
                        get("/erp/v1/submissions")
                                .param("transferKeys", "older")
                                .header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("ERP_UNAVAILABLE"));
    }

    @Test
    void refusesSubmissionsOfAnotherSite() throws Exception {
        mvc.perform(
                        get("/erp/v1/submissions")
                                .param("transferKeys", "older")
                                .param("siteCode", "YS")
                                .header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
        assertEquals(List.of(), getPaths);
    }

    @Test
    void rejectsUnitPriceOverErpLimitWithoutCallingErp() throws Exception {
        send(LINE.formatted("V100", "V100", "3000000000", ",\"unitPrice\":\"1000000001.00\""))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
        assertEquals(List.of(), payloads);
        send(LINE.formatted("V100", "V100", "3000000000", ",\"unitPrice\":\"1000000000.00\""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.results[0].status").value("RECEIVED"));
    }

    @Test
    void preflightsBatchInMemory() throws Exception {
        String preflightBody =
                """
                {"prNo":"QP20261225001","quotes":[
                	{"supplierCode":"V100","lineNo":"1","rfqNo":null},
                	{"supplierCode":"V200","lineNo":"1","rfqNo":"RFQ-1"}
                ]}
                """;
        mvc.perform(
                        post("/erp/v1/quotations/preflight")
                                .header("X-ERP-Access-Token", TOKEN)
                                .contentType("application/json")
                                .content(preflightBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.results.length()").value(2))
                .andExpect(jsonPath("$.data.results[0].supplierCode").value("V100"))
                .andExpect(jsonPath("$.data.results[0].eligible").value(true))
                .andExpect(jsonPath("$.data.results[0].reason").doesNotExist())
                .andExpect(jsonPath("$.data.results[1].supplierCode").value("V200"))
                .andExpect(jsonPath("$.data.results[1].eligible").value(true))
                .andExpect(jsonPath("$.data.results[1].reason").doesNotExist());
        assertEquals(List.of(), payloads);
        assertEquals(List.of(), getPaths);
    }

    private static String line(String supplier) {
        return LINE.formatted(supplier, supplier, AMOUNT, "");
    }

    private ResultActions send(String... lines) throws Exception {
        String request =
                "{\"approvalRef\":\"approval-1\",\"prNo\":\""
                        + PR_NO
                        + "\",\"quotes\":["
                        + String.join(",", lines)
                        + "]}";
        return mvc.perform(
                post("/erp/v1/quotations")
                        .header("X-ERP-Access-Token", TOKEN)
                        .header("Idempotency-Key", KEY)
                        .contentType("application/json")
                        .content(request));
    }
}
