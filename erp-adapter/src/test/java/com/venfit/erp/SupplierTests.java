package com.venfit.erp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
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

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ExtendWith(OutputCaptureExtension.class)
class SupplierTests {

    private static final String TOKEN = "supplier-test-private-token";
    private static final String EMAIL = "private-contact@example.test";
    private static final AtomicInteger descriptionCalls = new AtomicInteger();
    private static volatile boolean multiItemHistory = false;
    private static HttpServer erp;

    @Autowired MockMvc mvc;

    @BeforeEach
    void reset() {
        descriptionCalls.set(0);
        multiItemHistory = false;
    }

    @DynamicPropertySource
    static void server(DynamicPropertyRegistry registry) throws IOException {
        erp = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        erp.createContext("/", SupplierTests::handle);
        erp.start();
        registry.add(
                "spring.http.serviceclient.vdf.base-url",
                () -> "http://127.0.0.1:" + erp.getAddress().getPort());
    }

    @AfterAll
    static void stop() {
        erp.stop(0);
    }

    private static void handle(HttpExchange ex) throws IOException {
        try (ex) {
            String entity = ex.getRequestURI().getPath().replaceFirst(".*/", "");
            String filter =
                    ex.getRequestURI().getQuery() == null ? "" : ex.getRequestURI().getQuery();
            boolean restricted = filter.contains("0000001020") || filter.contains("V20");
            String supplier = restricted ? "V20" : "V01";
            String digits = restricted ? "0000001020" : "0000001001";
            String rows =
                    switch (entity) {
                        case "A_BusinessPartnerTaxNumber" ->
                                filter.equals("$filter=BPTaxNumber eq '" + digits + "'")
                                        ? "[{\"BusinessPartner\":\""
                                                + supplier
                                                + "\",\"BPTaxNumber\":\""
                                                + digits
                                                + "\"}]"
                                        : "[]";
                        case "A_Supplier" ->
                                filter.equals("$filter=Supplier eq '" + supplier + "'")
                                        ? "[{\"Supplier\":\""
                                                + supplier
                                                + "\",\"PurchasingIsBlocked\":false}]"
                                        : "[]";
                        case "A_SupplierPurchasingOrg" ->
                                """
                                [{"PurchasingIsBlockedForSupplier":false},{"PurchasingIsBlockedForSupplier":%s}]
                                """
                                        .formatted(restricted);
                        case "A_SupplierContact" ->
                                """
                                [{"ContactCode":"S1","ContactName":"영업","EmailAddress":"%s"}]
                                """
                                        .formatted(EMAIL);
                        case "A_PurchaseOrderHistory" ->
                                multiItemHistory
                                        ? """
                                        [{"Supplier":"V01","Material":"MAT-100110","OrderDate":"2026-07-28T00:00:00Z",
                                        "OrderQuantity":"24","NetPriceAmount":"2962963","Currency":"KRW","PriceBasisQuantity":"3","AgreedDeliveryDate":"2026-08-08T00:00:00Z"},
                                        {"Supplier":"V01","Material":"MAT-100111","OrderDate":"2026-07-29T00:00:00Z",
                                        "OrderQuantity":"10","NetPriceAmount":"100000","Currency":"KRW","PriceBasisQuantity":"1","AgreedDeliveryDate":"2026-08-10T00:00:00Z"}]
                                        """
                                        : """
                                        [{"Supplier":"V01","Material":"%s","OrderDate":"2026-07-28T00:00:00Z",
                                        "OrderQuantity":"24","NetPriceAmount":"2962963","Currency":"KRW","PriceBasisQuantity":"3","AgreedDeliveryDate":"2026-08-08T00:00:00Z"}%s]
                                        """
                                                .formatted(
                                                        filter.endsWith(" eq 'UNKNOWN'")
                                                                ? "UNKNOWN"
                                                                : "MAT-100110",
                                                        filter.contains("Material")
                                                                ? ""
                                                                : """
                                                                ,{"Supplier":"V01","Material":null,"OrderDate":"2026-07-01T00:00:00Z",
                                                                "OrderQuantity":"1","NetPriceAmount":"1000","Currency":"USD","PriceBasisQuantity":"1","AgreedDeliveryDate":null}\
                                                                """);
                        case "A_Product" ->
                                filter.equals("$filter=Product eq 'MAT-100110'")
                                        ? "[{\"Product\":\"MAT-100110\",\"BaseUnit\":\"EA\"}]"
                                        : "[]";
                        case "A_ProductDescription" -> {
                            descriptionCalls.incrementAndGet();
                            yield "[{\"Product\":\"MAT-100110\",\"ProductDescription\":\"글라스 리프트 핀\"},"
                                    + "{\"Product\":\"MAT-100111\",\"ProductDescription\":\"진공 흡착 패드\"}]";
                        }
                        default -> "[]";
                    };
            int status =
                    ("Bearer " + TOKEN).equals(ex.getRequestHeaders().getFirst("Authorization"))
                            ? 200
                            : 401;
            byte[] body = ("{\"d\":{\"results\":" + rows + "}}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(status, body.length);
            ex.getResponseBody().write(body);
        }
    }

    @Test
    void matchesNormalizedBusinessNumberAndSupplierCode(CapturedOutput logs) throws Exception {
        supplier("/erp/v1/suppliers/000-00-01001")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.supplierCode").value("V01"))
                .andExpect(jsonPath("$.data.tradable").value(true))
                .andExpect(jsonPath("$.data.restriction").doesNotExist())
                .andExpect(jsonPath("$.data.contactDirectorySupported").value(true))
                .andExpect(jsonPath("$.data.contacts[0].email").value(EMAIL));
        supplier("/erp/v1/suppliers?supplierCode=V01")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.supplierCode").value("V01"));
        assertFalse(logs.getAll().contains(EMAIL));
        assertFalse(logs.getAll().contains(TOKEN));
    }

    @Test
    void distinguishesUnregisteredAndOrganizationBlocked() throws Exception {
        supplier("/erp/v1/suppliers/0000001020")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.registered").value(true))
                .andExpect(jsonPath("$.data.tradable").value(false))
                .andExpect(jsonPath("$.data.restriction").value("PURCHASING_BLOCKED"))
                .andExpect(jsonPath("$.data.contacts.length()").value(1));
        supplier("/erp/v1/suppliers/9999999999")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.registered").value(false))
                .andExpect(jsonPath("$.data.contactDirectorySupported").value(true))
                .andExpect(jsonPath("$.data.contacts").isArray())
                .andExpect(jsonPath("$.data.contacts").isEmpty())
                .andExpect(jsonPath("$.data.supplierCode").doesNotExist());
    }

    @Test
    void calculatesUnitPriceAndLeadTimeUsingOrderDate(CapturedOutput logs) throws Exception {
        supplier(
                        "/erp/v1/suppliers/0000001001/transactions?itemCode=MAT-100110&from=2026-07-28&to=2026-07-28")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("FOUND"))
                .andExpect(jsonPath("$.data.records[0].itemName").value("글라스 리프트 핀"))
                .andExpect(jsonPath("$.data.records[0].date").value("2026-07-28"))
                .andExpect(jsonPath("$.data.records[0].appliedAt").value("2026-07-28"))
                .andExpect(jsonPath("$.data.records[0].unitPrice").value("987654.33"))
                .andExpect(jsonPath("$.data.records[0].leadTimeDays").value(11));
        supplier("/erp/v1/suppliers/0000001001/transactions?from=2026-07-29")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("NONE"));
        assertFalse(logs.getAll().contains("987654.33"));
        assertFalse(logs.getAll().contains("2962963"));
    }

    @Test
    void keepsHistoryOfItemsOutsideTheCatalog() throws Exception {
        supplier("/erp/v1/suppliers/0000001001/transactions")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.records.length()").value(2))
                .andExpect(jsonPath("$.data.records[1].itemCode").doesNotExist())
                .andExpect(jsonPath("$.data.records[1].itemName").value("미확인"))
                .andExpect(jsonPath("$.data.records[0].qty").value("24.000"))
                .andExpect(jsonPath("$.data.records[1].unitPrice").doesNotExist()); // 원화가 아닌 거래
    }

    @Test
    void preservesRecordsWithUnknownItemAndSeparatesRestrictedFromAbsent() throws Exception {
        supplier("/erp/v1/suppliers/0000001001/transactions?itemCode=UNKNOWN")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.records[0].itemName").value("미확인"));
        supplier("/erp/v1/suppliers/0000001020/transactions")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("RESTRICTED"));
        supplier("/erp/v1/suppliers/9999999999/transactions")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("NONE"));
    }

    @Test
    void bulkLoadsProductDescriptionsOnceForMultipleItemsInTransactions() throws Exception {
        multiItemHistory = true;
        supplier("/erp/v1/suppliers/0000001001/transactions")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.records.length()").value(2))
                .andExpect(jsonPath("$.data.records[0].itemName").value("글라스 리프트 핀"))
                .andExpect(jsonPath("$.data.records[1].itemName").value("진공 흡착 패드"));
        assertEquals(1, descriptionCalls.get());
    }

    private ResultActions supplier(String path) throws Exception {
        return mvc.perform(get(path).header("X-ERP-Access-Token", TOKEN));
    }
}
