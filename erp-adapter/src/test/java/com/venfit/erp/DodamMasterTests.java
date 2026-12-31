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

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ExtendWith(OutputCaptureExtension.class)
class DodamMasterTests {

    private static final String TOKEN = "dodam-master-secret";
    private static HttpServer erp;
    private static final List<String> paths = new CopyOnWriteArrayList<>();

    @Autowired MockMvc mvc;

    @DynamicPropertySource
    static void server(DynamicPropertyRegistry registry) throws IOException {
        erp = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        erp.createContext("/", DodamMasterTests::handle);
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
        paths.clear();
    }

    private static void handle(HttpExchange ex) throws IOException {
        try (ex) {
            if (!("Bearer " + TOKEN).equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                reply(ex, 401, "{}");
                return;
            }
            String path = ex.getRequestURI().getPath();
            String query = ex.getRequestURI().getQuery();
            paths.add(path + (query == null ? "" : "?" + query));
            String body =
                    switch (path) {
                        case "/erp/master/sites/IC/items" ->
                                """
                                [{"item_code":"CL-50","name":"헤룰 클램프","spec":"50A, SUS304","uom_code":"EA",
                                "pack_uom_code":"BX","pack_qty_milli":20000},
                                {"item_code":"FG-50","name":"페룰 가스켓","spec":"50A, EPDM","uom_code":"EA",
                                "pack_uom_code":null,"pack_qty_milli":null}]
                                """;
                        case "/erp/master/sites/IC/vendors" ->
                                """
                                [{"vendor_code":"V100","name":"한맥위생","biz_no":"000-00-00001","use_yn":"Y"},
                                {"vendor_code":"V470","name":"종합위생","biz_no":"000-00-00318","use_yn":"N"}]
                                """;
                        case "/erp/purchase/sites/IC/purchase-history" ->
                                """
                                [{"order_no":"PO1","vendor_code":"V100","ordered_on":"2026-06-20","item_code":"CL-50",
                                "ordered_qty_milli":10000,"price_basis":"quote","unit_price_minor":9182736450,"currency":"KRW",
                                "received_qty_milli":10000,"last_received_at":"2026-06-22 09:00:00"},
                                {"order_no":"PO2","vendor_code":"V100","ordered_on":"2026-06-15","item_code":"UNKNOWN",
                                "ordered_qty_milli":120000,"price_basis":"item","unit_price_minor":4160,"currency":"KRW",
                                "received_qty_milli":119000,"last_received_at":"2026-06-18 09:00:00"},
                                {"order_no":"PO3","vendor_code":"V100","ordered_on":"2026-06-10","item_code":"FG-50",
                                "ordered_qty_milli":5000,"price_basis":"vendor","unit_price_minor":500,"currency":"USD",
                                "received_qty_milli":5000,"last_received_at":"2026-06-12 09:00:00"}]
                                """;
                        default -> "[]";
                    };
            reply(ex, 200, body);
        }
    }

    private static void reply(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
    }

    @Test
    void filtersItemsAndMapsPackageRule(CapturedOutput logs) throws Exception {
        mvc.perform(get("/erp/v1/items").param("code", "CL-50").header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("SINGLE"))
                .andExpect(jsonPath("$.data.items[0].standardName").value("헤룰 클램프"))
                .andExpect(jsonPath("$.data.items[0].orderUnit").value("EA"))
                .andExpect(jsonPath("$.data.items[0].packageRule.unit").value("BX"))
                .andExpect(jsonPath("$.data.items[0].packageRule.qty").value("20.000"));
        mvc.perform(get("/erp/v1/items").param("spec", "50A").header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("MULTIPLE"))
                .andExpect(
                        jsonPath("$.data.items[1].packageRule")
                                .value(org.hamcrest.Matchers.nullValue()));
        mvc.perform(
                        get("/erp/v1/items")
                                .param("name", "페룰가스켓")
                                .param("model", "EPDM")
                                .header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("SINGLE"));
        mvc.perform(get("/erp/v1/items").param("name", " ").header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
        assertFalse(logs.getAll().contains(TOKEN));
    }

    @Test
    void looksUpSupplierByNormalizedBizNoAndSupplierCode() throws Exception {
        mvc.perform(get("/erp/v1/suppliers/0000000001").header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.supplierCode").value("V100"))
                .andExpect(jsonPath("$.data.registered").value(true))
                .andExpect(jsonPath("$.data.tradable").value(true))
                .andExpect(jsonPath("$.data.restriction").doesNotExist())
                .andExpect(jsonPath("$.data.contactDirectorySupported").value(false))
                .andExpect(jsonPath("$.data.contacts").isArray())
                .andExpect(jsonPath("$.data.contacts").isEmpty());
        mvc.perform(
                        get("/erp/v1/suppliers")
                                .param("supplierCode", "V470")
                                .header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.registered").value(true))
                .andExpect(jsonPath("$.data.tradable").value(false))
                .andExpect(jsonPath("$.data.restriction").value("PURCHASING_BLOCKED"));
        mvc.perform(get("/erp/v1/suppliers/999-99-99999").header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.registered").value(false))
                .andExpect(jsonPath("$.data.tradable").value(false))
                .andExpect(jsonPath("$.data.contactDirectorySupported").value(false))
                .andExpect(jsonPath("$.data.contacts").isArray())
                .andExpect(jsonPath("$.data.supplierCode").doesNotExist());
    }

    @Test
    void computesLeadTimeFiltersDatesAndOmitsNonKrwUnitPrice(CapturedOutput logs) throws Exception {
        mvc.perform(
                        get("/erp/v1/suppliers/000-00-00001/transactions")
                                .param("from", "2026-06-10")
                                .param("to", "2026-06-20")
                                .header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("FOUND"))
                .andExpect(jsonPath("$.data.records.length()").value(3))
                .andExpect(jsonPath("$.data.records[0].itemName").value("헤룰 클램프"))
                .andExpect(jsonPath("$.data.records[0].qty").value("10.000"))
                .andExpect(jsonPath("$.data.records[0].unitPrice").value("9182736450.00"))
                .andExpect(jsonPath("$.data.records[0].leadTimeDays").value(2))
                .andExpect(
                        jsonPath("$.data.records[0].appliedAt")
                                .value(
                                        org.hamcrest.Matchers.matchesPattern(
                                                "\\d{4}-\\d{2}-\\d{2}")))
                .andExpect(jsonPath("$.data.records[1].itemName").value("미확인"))
                .andExpect(jsonPath("$.data.records[1].leadTimeDays").doesNotExist())
                .andExpect(jsonPath("$.data.records[2].itemName").value("페룰 가스켓"))
                .andExpect(jsonPath("$.data.records[2].unitPrice").doesNotExist())
                .andExpect(jsonPath("$.data.records[2].leadTimeDays").value(2));
        mvc.perform(
                        get("/erp/v1/suppliers/0000000318/transactions")
                                .header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("RESTRICTED"));
        mvc.perform(
                        get("/erp/v1/suppliers/9999999999/transactions")
                                .header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("NONE"));
        mvc.perform(
                        get("/erp/v1/suppliers/0000000001/transactions")
                                .param("from", "2026-06-21")
                                .header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("NONE"));
        assertEquals("/erp/purchase/sites/IC/purchase-history?vendor=V100", paths.get(1));
        assertFalse(logs.getAll().contains("9182736450"));
    }
}
