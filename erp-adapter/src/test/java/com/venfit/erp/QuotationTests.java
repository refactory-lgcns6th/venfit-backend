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
import java.util.concurrent.atomic.AtomicInteger;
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
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ExtendWith(OutputCaptureExtension.class)
class QuotationTests {

    private static final String TOKEN = "test-quote-secret";
    private static final String KEY = "00000000000000000000000000000001";
    private static final String AMOUNT = "196000";
    private static final String LINE =
            """
            {"transferKey":"quote-%s","lineNo":"00001","supplierCode":"%s","rfqNo":"7000000107",
            "quotedOn":"2026-12-25","qty":"2.000","uom":"EA","finalAmount":"%s.00","leadTimeDays":5%s}
            """;
    private static final String RECEIVED =
            "{\"SupplierQuotation\":\"8000000107\",\"Revision\":1,\"Status\":\"accepted\"}";
    private static final List<String> payloads = new CopyOnWriteArrayList<>();
    private static final List<String> revisions = new CopyOnWriteArrayList<>();
    private static final List<String> historyFilters = new CopyOnWriteArrayList<>();
    private static final AtomicInteger fetches = new AtomicInteger();
    private static volatile Mode mode;
    private static HttpServer erp;

    enum Mode {
        ACCEPT,
        DROP_MIDDLE,
        REJECT,
        CONFLICT,
        AUTH_FIRST,
        AUTH_MIDDLE,
        FETCH_FAIL,
        SERVER_ERROR,
        BROKEN_RESPONSE,
        CSRF,
        CSRF_TWICE,
        HISTORY_FAIL,
        REFERENCE_CONFLICT
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @DynamicPropertySource
    static void start(DynamicPropertyRegistry registry) throws IOException {
        erp = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        erp.createContext("/", QuotationTests::handle);
        erp.start();
        registry.add("venfit.erp.site-code", () -> "P100");
        registry.add(
                "spring.http.serviceclient.vdf-quote.base-url",
                () -> "http://127.0.0.1:" + erp.getAddress().getPort());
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
        mode = Mode.ACCEPT;
        fetches.set(0);
        payloads.clear();
        revisions.clear();
        historyFilters.clear();
    }

    private static void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!("Bearer " + TOKEN)
                    .equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                reply(exchange, 401, "{}");
                return;
            }
            if ("GET".equals(exchange.getRequestMethod())) {
                String path = exchange.getRequestURI().getPath();
                String query = exchange.getRequestURI().getQuery();
                if (path.endsWith("/A_IntegrationDocument")) {
                    if (query.contains("'absent'")) {
                        reply(exchange, 404, "{}");
                    } else if (query.contains("'rejected'")) {
                        reply(
                                exchange,
                                200,
                                """
                                {"d":{"results":[{"ExternalReference":"rejected","Operation":"QUOTE","Status":"rejected",
                                "LogMessage":[{"LogMessageCode":"PR_NOT_APPROVED"}]}]}}
                                """);
                    } else {
                        reply(
                                exchange,
                                200,
                                """
                                {"d":{"results":[{"ExternalReference":"older","Operation":"QUOTE","Status":"accepted",
                                "SupplierQuotation":"8000000107","Revision":1}]}}
                                """);
                    }
                    return;
                }
                if (path.endsWith("/A_SupplierQuotationHistory")) {
                    historyFilters.add(query);
                    reply(
                            exchange,
                            mode == Mode.HISTORY_FAIL ? 503 : 200,
                            """
                            {"d":{"results":[{"ExternalReference":"older","SupplierQuotation":"8000000107","Revision":1,
                            "Supplier":"V14","RequestForQuotation":"7000000107","QuotationSubmissionDate":"2026-12-25",
                            "Items":[{"PurchaseRequisitionItem":"00001","ScheduleLineOrderQuantity":"2",
                            "OrderQuantityUnit":"EA","QuotedTotalAmount":"196000","NetPriceAmount":"98000","LeadDays":5}]}]}}
                            """);
                    return;
                }
                int fetch = fetches.incrementAndGet();
                exchange.getResponseHeaders().set("X-CSRF-Token", "csrf-" + fetch);
                int code =
                        switch (mode) {
                            case AUTH_FIRST -> 401;
                            case FETCH_FAIL -> 503;
                            default -> 200;
                        };
                reply(exchange, code, "{}");
                return;
            }
            String body =
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            payloads.add(body);
            String revision = exchange.getRequestHeaders().getFirst("If-Match");
            revisions.add(revision == null ? "" : revision);
            switch (mode) {
                case DROP_MIDDLE -> {
                    if (!body.contains("\"Supplier\":\"V01\"")) {
                        reply(exchange, 201, RECEIVED);
                    }
                }
                case AUTH_MIDDLE -> reply(exchange, payloads.size() == 2 ? 403 : 201, RECEIVED);
                case REJECT -> reply(exchange, 422, "{\"error\":{\"code\":\"RFQ_NOT_PUBLISHED\"}}");
                case CONFLICT -> reply(exchange, 409, "{\"error\":{\"code\":\"STALE_REVISION\"}}");
                case REFERENCE_CONFLICT ->
                        reply(
                                exchange,
                                409,
                                "{\"error\":{\"code\":\"EXTERNAL_REFERENCE_CONFLICT\"}}");
                case SERVER_ERROR -> reply(exchange, 503, "{}");
                case BROKEN_RESPONSE -> reply(exchange, 201, "{");
                case CSRF, CSRF_TWICE -> {
                    if (payloads.size() == 1 || mode == Mode.CSRF_TWICE) {
                        exchange.getResponseHeaders().set("X-CSRF-Token", "Required");
                        reply(exchange, 403, "{}");
                    } else {
                        reply(exchange, 201, RECEIVED);
                    }
                }
                default -> reply(exchange, 201, RECEIVED);
            }
        }
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    @Test
    void validatesEveryQuoteBeforeAnyErpCalls() throws Exception {
        String invalid = line("V01").replace(AMOUNT + ".00", AMOUNT + ".01");
        send(line("V14"), invalid, line("V16"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
        assertEquals(0, fetches.get());
        assertEquals(List.of(), payloads);
    }

    @Test
    void sendsCanonicalAmountsAndAddsRevisionOnlyWhenPresent(CapturedOutput logs) throws Exception {
        String revised =
                LINE.formatted(
                        "V01",
                        "V01",
                        AMOUNT,
                        """
                        ,"unitPrice":"98000.00","previous":{"transferKey":"older","receiptNo":"8000000107","revision":2}
                        """);
        send(line("V14"), revised)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.results[0].receiptNo").value("8000000107"));
        var first = json.readTree(payloads.getFirst()).path("Items").path(0);
        var second = json.readTree(payloads.getLast()).path("Items").path(0);
        assertEquals(AMOUNT, first.path("QuotedTotalAmount").stringValue());
        assertFalse(first.has("NetPriceAmount"));
        assertFalse(first.has("PriceBasisQuantity"));
        assertEquals("98000", second.path("NetPriceAmount").stringValue());
        assertEquals("1", second.path("PriceBasisQuantity").stringValue());
        assertEquals(List.of("", "\"rev-2\""), revisions);
        assertEquals(1, fetches.get());
        assertFalse(logs.getAll().contains(TOKEN));
        assertFalse(logs.getAll().contains(AMOUNT));
    }

    @Test
    void doesNotResendTheLostMiddleQuoteAndContinues() throws Exception {
        mode = Mode.DROP_MIDDLE;
        send(line("V14"), line("V01"), line("V16"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.results[0].status").value("RECEIVED"))
                .andExpect(jsonPath("$.data.results[1].status").value("UNKNOWN"))
                .andExpect(jsonPath("$.data.results[2].status").value("RECEIVED"));
        assertEquals(1, fetches.get());
        assertEquals(3, payloads.size());
        assertEquals(
                1, payloads.stream().filter(body -> body.contains("\"Supplier\":\"V01\"")).count());
    }

    @Test
    void separatesRejectionBeforeSendFailureAndUnknownResult() throws Exception {
        mode = Mode.REJECT;
        send(line("V14"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.results[0].status").value("REJECTED"))
                .andExpect(jsonPath("$.data.results[0].rejectReason").value("RFQ_NOT_PUBLISHED"));
        mode = Mode.CONFLICT;
        send(line("V14"))
                .andExpect(jsonPath("$.data.results[0].rejectReason").value("STALE_REVISION"));
        mode = Mode.REFERENCE_CONFLICT;
        send(line("V14")).andExpect(jsonPath("$.data.results[0].status").value("UNKNOWN"));
        mode = Mode.FETCH_FAIL;
        send(line("V14")).andExpect(jsonPath("$.data.results[0].status").value("FAILED"));
        assertEquals(3, payloads.size());
        for (Mode failure : List.of(Mode.SERVER_ERROR, Mode.BROKEN_RESPONSE)) {
            reset();
            mode = failure;
            send(line("V14")).andExpect(jsonPath("$.data.results[0].status").value("UNKNOWN"));
            assertEquals(1, payloads.size());
        }
    }

    @Test
    void mapsFirstAuthenticationFailureAndStopsFurtherQuotesOnLaterFailure() throws Exception {
        mode = Mode.AUTH_FIRST;
        send(line("V14")).andExpect(status().isUnauthorized());
        reset();
        mode = Mode.AUTH_MIDDLE;
        send(line("V14"), line("V01"), line("V16"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.results[0].status").value("RECEIVED"))
                .andExpect(jsonPath("$.data.results[1].status").value("FAILED"))
                .andExpect(jsonPath("$.data.results[2].status").value("FAILED"));
        assertEquals(1, fetches.get());
        assertEquals(2, payloads.size());
    }

    @Test
    void onlyRetriesExplicitCsrfRejection() throws Exception {
        mode = Mode.CSRF;
        send(line("V14"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.results[0].status").value("RECEIVED"));
        assertEquals(2, fetches.get());
        assertEquals(2, payloads.size());
        assertEquals(payloads.getFirst(), payloads.getLast());
        reset();
        mode = Mode.CSRF_TWICE;
        send(line("V14"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.results[0].status").value("FAILED"));
        assertEquals(2, fetches.get());
        assertEquals(2, payloads.size());
    }

    @Test
    void keepsTheOriginalReceiptRevisionAndMapsRejectedAndMissingReceipts() throws Exception {
        mvc.perform(
                        get("/erp/v1/submissions")
                                .param("transferKeys", "older", "rejected", "absent")
                                .header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.results[0].status").value("RECEIVED"))
                .andExpect(jsonPath("$.data.results[0].supplierCode").value("V14"))
                .andExpect(jsonPath("$.data.results[0].revision").value(1))
                .andExpect(jsonPath("$.data.results[0].content.currency").value("KRW"))
                .andExpect(jsonPath("$.data.results[0].content.finalAmount").value("196000.00"))
                .andExpect(jsonPath("$.data.results[0].content.qty").value("2.000"))
                .andExpect(jsonPath("$.data.results[1].status").value("REJECTED"))
                .andExpect(jsonPath("$.data.results[1].supplierCode").doesNotExist())
                .andExpect(jsonPath("$.data.results[1].rejectReason").value("PR_NOT_APPROVED"))
                .andExpect(jsonPath("$.data.results[2].status").value("NOT_FOUND"))
                .andExpect(jsonPath("$.data.results[2].supplierCode").doesNotExist());
        assertEquals(
                List.of("$filter=ExternalReference eq 'older' and Revision eq '1'"),
                historyFilters);
        assertEquals(List.of(), payloads);
    }

    @Test
    void answersOnlyForTheConfiguredSite() throws Exception {
        mvc.perform(
                        get("/erp/v1/submissions")
                                .param("transferKeys", "absent")
                                .param("siteCode", "P100")
                                .header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.results[0].status").value("NOT_FOUND"));
        mvc.perform(
                        get("/erp/v1/submissions")
                                .param("transferKeys", "absent")
                                .param("siteCode", "P200")
                                .header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
    }

    @Test
    void failsTheWholeLookupWhenTheAcceptedSnapshotCannotBeRead() throws Exception {
        mode = Mode.HISTORY_FAIL;
        mvc.perform(
                        get("/erp/v1/submissions")
                                .param("transferKeys", "older", "absent")
                                .header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("ERP_UNAVAILABLE"));
    }

    @Test
    void omitsLongVendorQuoteNoAndFractionalUnitPriceWithoutRejecting() throws Exception {
        String longVendorNo =
                LINE.formatted(
                        "V14",
                        "V14",
                        AMOUNT,
                        """
                        ,"vendorQuoteNo":"VQ-2026-LONG-0001","unitPrice":"98000.50"
                        """);
        String shortVendorNo =
                LINE.formatted(
                        "V01",
                        "V01",
                        AMOUNT,
                        """
                        ,"vendorQuoteNo":"VQ-10CHARS","unitPrice":"98000.00"
                        """);
        send(longVendorNo, shortVendorNo)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.results[0].status").value("RECEIVED"))
                .andExpect(jsonPath("$.data.results[1].status").value("RECEIVED"));
        var first = json.readTree(payloads.getFirst());
        var second = json.readTree(payloads.getLast());
        assertFalse(first.has("SupplierQuotationExternalID"));
        assertFalse(first.path("Items").path(0).has("NetPriceAmount"));
        assertFalse(first.path("Items").path(0).has("PriceBasisQuantity"));
        assertEquals("VQ-10CHARS", second.path("SupplierQuotationExternalID").stringValue());
        assertEquals("98000", second.path("Items").path(0).path("NetPriceAmount").stringValue());
    }

    @Test
    void preflightsQuotationBatchInMemoryWithoutCallingErp() throws Exception {
        String body =
                """
                {"prNo":"0010001047","quotes":[
                	{"supplierCode":"V14","lineNo":"00001","rfqNo":"7000000107"},
                	{"supplierCode":"V01","lineNo":"00001","rfqNo":null},
                	{"supplierCode":"V16","lineNo":"00001","rfqNo":"  "}
                ]}
                """;
        mvc.perform(
                        post("/erp/v1/quotations/preflight")
                                .header("X-ERP-Access-Token", TOKEN)
                                .contentType("application/json")
                                .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.results.length()").value(3))
                .andExpect(jsonPath("$.data.results[0].supplierCode").value("V14"))
                .andExpect(jsonPath("$.data.results[0].eligible").value(true))
                .andExpect(jsonPath("$.data.results[0].reason").doesNotExist())
                .andExpect(jsonPath("$.data.results[1].supplierCode").value("V01"))
                .andExpect(jsonPath("$.data.results[1].eligible").value(false))
                .andExpect(jsonPath("$.data.results[1].reason").value("RFQ_NOT_PUBLISHED"))
                .andExpect(jsonPath("$.data.results[2].supplierCode").value("V16"))
                .andExpect(jsonPath("$.data.results[2].eligible").value(false))
                .andExpect(jsonPath("$.data.results[2].reason").value("RFQ_NOT_PUBLISHED"));
        assertEquals(0, fetches.get());
        assertEquals(List.of(), payloads);
        assertEquals(List.of(), historyFilters);

        mvc.perform(
                        post("/erp/v1/quotations/preflight")
                                .contentType("application/json")
                                .content(body))
                .andExpect(status().isUnauthorized());
        mvc.perform(
                        post("/erp/v1/quotations/preflight")
                                .header("X-ERP-Access-Token", TOKEN)
                                .contentType("application/json")
                                .content("{\"prNo\":\"0010001047\",\"quotes\":[]}"))
                .andExpect(status().isUnprocessableContent());
    }

    private static String line(String supplier) {
        return LINE.formatted(supplier, supplier, AMOUNT, "");
    }

    private ResultActions send(String... lines) throws Exception {
        String request =
                "{\"approvalRef\":\"approval-1\",\"prNo\":\"0010001047\",\"quotes\":["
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
