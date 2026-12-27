package com.venfit.erp.tck;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.http.Fault;
import java.util.ArrayList;
import org.junit.jupiter.api.AfterAll;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class DodamAdapterTckTests extends AbstractErpAdapterTck {

    private static final String PR_NO = "QP20261225001";
    private static final String PR_PATH = "/erp/purchase/sites/IC/approval-requests";
    private static final String QUOTE_PATH =
            "/erp/purchase/sites/IC/approval-requests/" + PR_NO + "/quotes";

    private static WireMockServer erp;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        erp = new WireMockServer(wireMockConfig().dynamicPort());
        erp.start();
        String baseUrl = "http://127.0.0.1:" + erp.port();
        registry.add("venfit.erp.connector", () -> "DODAM");
        registry.add("venfit.erp.site-code", () -> "IC");
        registry.add("venfit.mail.address", () -> "purchasing@dodam.example");
        registry.add("spring.http.serviceclient.dodam.base-url", () -> baseUrl);
        registry.add("spring.http.serviceclient.dodam.read-timeout", () -> "500ms");
        registry.add("spring.http.serviceclient.dodam-quote.base-url", () -> baseUrl);
        registry.add("spring.http.serviceclient.dodam-quote.read-timeout", () -> "500ms");
        registry.add("spring.http.serviceclient.mailpit.base-url", () -> baseUrl);
        registry.add("venfit.erp.quote-batch-deadline", () -> "1500ms");
    }

    @AfterAll
    static void stop() {
        if (erp != null) {
            erp.stop();
        }
    }

    @Override
    protected WireMockServer wireMock() {
        return erp;
    }

    @Override
    protected String prCreatePath() {
        return PR_PATH;
    }

    @Override
    protected String quoteSubmitPath() {
        return QUOTE_PATH;
    }

    @Override
    protected String validPrCreateBody() {
        return """
        {"requester":"E1001","lines":[{"lineNo":"1","itemCode":"CL-50","itemName":"헤룰 클램프",
        "spec":"50A","qty":"2.000","unit":"EA","desiredDate":"2027-01-20"}]}
        """;
    }

    @Override
    protected String singleQuoteBody() {
        return """
        {"approvalRef":"approval-1","prNo":"QP20261225001","quotes":[
        	{"transferKey":"q-1","lineNo":"1","supplierCode":"V100",
        	"quotedOn":"2026-12-25","qty":"2.000","uom":"EA","finalAmount":"196000.00","leadTimeDays":5}
        ]}
        """;
    }

    @Override
    protected String threeQuotesBody() {
        return """
        {"approvalRef":"approval-1","prNo":"QP20261225001","quotes":[
        	{"transferKey":"q-1","lineNo":"1","supplierCode":"V100",
        	"quotedOn":"2026-12-25","qty":"2.000","uom":"EA","finalAmount":"196000.00","leadTimeDays":5},
        	{"transferKey":"q-2","lineNo":"1","supplierCode":"V200",
        	"quotedOn":"2026-12-25","qty":"2.000","uom":"EA","finalAmount":"198000.00","leadTimeDays":5},
        	{"transferKey":"q-3","lineNo":"1","supplierCode":"V300",
        	"quotedOn":"2026-12-25","qty":"2.000","uom":"EA","finalAmount":"200000.00","leadTimeDays":5}
        ]}
        """;
    }

    @Override
    protected boolean expectedContactDirectorySupported() {
        return false;
    }

    @Override
    protected String mailStatusMessageId() {
        return "000000000000000000000000000000aa";
    }

    @Override
    protected String expectedMailRfqNo() {
        return null;
    }

    @Override
    protected void stubItemsStatus(int status) {
        erp.stubFor(
                get(urlPathEqualTo("/erp/master/sites/IC/items"))
                        .willReturn(
                                aResponse()
                                        .withStatus(status)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody("{}")));
    }

    @Override
    protected void stubPrCreateFault(Fault fault) {
        stubCatalogItems();
        erp.stubFor(post(urlPathEqualTo(PR_PATH)).willReturn(aResponse().withFault(fault)));
    }

    @Override
    protected void stubPrCreateDelay(int delayMs) {
        stubCatalogItems();
        erp.stubFor(
                post(urlPathEqualTo(PR_PATH))
                        .willReturn(
                                aResponse()
                                        .withStatus(201)
                                        .withFixedDelay(delayMs)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody("{}")));
    }

    @Override
    protected void stubPrCreateConflictMismatch() {
        stubCatalogItems();
        erp.stubFor(
                post(urlPathEqualTo(PR_PATH))
                        .willReturn(
                                aResponse()
                                        .withStatus(409)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                "{\"error\":{\"request_no\":\"QP20261225001\"}}")));
        erp.stubFor(
                get(urlPathEqualTo(PR_PATH + "/QP20261225001"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                """
                                                {"request_no":"QP20261225001","lines":[{"line_no":1,"item_code":"CL-50",
                                                "requested_qty_milli":99000,"uom_code":"EA","need_by":"2027-01-20"}]}
                                                """)));
    }

    @Override
    protected void stubQuoteSubmitFault(Fault fault) {
        erp.stubFor(post(urlPathEqualTo(QUOTE_PATH)).willReturn(aResponse().withFault(fault)));
    }

    @Override
    protected void stubQuoteSubmitDelay(int delayMs) {
        erp.stubFor(
                post(urlPathEqualTo(QUOTE_PATH))
                        .willReturn(
                                aResponse()
                                        .withStatus(201)
                                        .withFixedDelay(delayMs)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                "{\"status\":\"accepted\",\"erp_registration_no\":\"42\",\"revision\":1}")));
    }

    @Override
    protected void stubQuoteSubmitReferenceConflict() {
        erp.stubFor(
                post(urlPathEqualTo(QUOTE_PATH))
                        .willReturn(
                                aResponse()
                                        .withStatus(409)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                "{\"error\":{\"status\":409,\"code\":\"EXTERNAL_REF_CONFLICT\"}}")));
    }

    @Override
    protected void stubSubmissionNotFound(String transferKey) {
        erp.stubFor(
                get(urlPathEqualTo(
                                "/erp/purchase/sites/IC/integration-documents/quote/"
                                        + transferKey))
                        .willReturn(
                                aResponse()
                                        .withStatus(404)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody("{}")));
    }

    @Override
    protected void stubSupplierRegisteredAndUnregistered(
            String registeredBizNo, String unregisteredBizNo) {
        erp.stubFor(
                get(urlPathEqualTo("/erp/master/sites/IC/vendors"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                "[{\"vendor_code\":\"V100\",\"name\":\"한맥위생\",\"biz_no\":\""
                                                        + registeredBizNo
                                                        + "\",\"use_yn\":\"Y\"}]")));
    }

    @Override
    protected void stubMailStatusSent(String messageId) {
        erp.stubFor(
                get(urlPathEqualTo(PR_PATH))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody("[]")));
        erp.stubFor(
                get(urlPathEqualTo("/api/v1/search"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                """
                                                {"total":1,"messages_count":1,"messages":[
                                                	{"ID":"mp-1","MessageID":"%s@mail.dodam.example","Created":"2026-12-25T10:00:00Z"}
                                                ]}
                                                """
                                                        .formatted(messageId))));
    }

    @Override
    protected void stubCompletedReceiptsReversalAndPartial() {
        erp.stubFor(
                get(urlPathEqualTo("/erp/master/sites/IC/vendors"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                "[{\"vendor_code\":\"V100\",\"name\":\"한맥위생\",\"biz_no\":\"123-45-67890\",\"use_yn\":\"Y\"}]")));
        erp.stubFor(
                get(urlPathEqualTo("/erp/purchase/sites/IC/purchase-orders"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                """
                                                [
                                                	{"site":"IC","order_no":"PO-REV","vendor_code":"V100","order_state":"issued","closed":null,
                                                	"lines":[{"line_no":1,"item_code":"CL-50","ordered_qty_milli":10000,"posted_qty_milli":10000}]},
                                                	{"site":"IC","order_no":"PO-PARTIAL-CLOSED","vendor_code":"V100","order_state":"issued",
                                                	"closed":{"at":"2026-12-14 10:00:00","by":"E1001","reason":"잔량종결"},
                                                	"lines":[{"line_no":1,"item_code":"CL-51","ordered_qty_milli":10000,"posted_qty_milli":6000}]},
                                                	{"site":"IC","order_no":"PO-CANCELLED","vendor_code":"V100","order_state":"cancelled","closed":null,
                                                	"lines":[{"line_no":1,"item_code":"CL-52","ordered_qty_milli":10000,"posted_qty_milli":10000}]},
                                                	{"site":"IC","order_no":"PO-EARLY","vendor_code":"V100","order_state":"issued","closed":null,
                                                	"lines":[{"line_no":1,"item_code":"CL-53","ordered_qty_milli":5000,"posted_qty_milli":5000}]}
                                                ]
                                                """)));
        erp.stubFor(
                get(urlPathEqualTo("/erp/receiving/sites/IC/receipts"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                """
                                                [
                                                	{"order_no":"PO-REV","order_line":1,"receipt_no":"GR-1","posted_qty_milli":10000,"posted_at":"2026-12-10 09:00:00"},
                                                	{"order_no":"PO-REV","order_line":1,"receipt_no":"GR-2","posted_qty_milli":-4000,"posted_at":"2026-12-12 09:00:00"},
                                                	{"order_no":"PO-REV","order_line":1,"receipt_no":"GR-3","posted_qty_milli":4000,"posted_at":"2026-12-18 09:00:00"},
                                                	{"order_no":"PO-PARTIAL-CLOSED","order_line":1,"receipt_no":"GR-4","posted_qty_milli":6000,"posted_at":"2026-12-11 09:00:00"},
                                                	{"order_no":"PO-EARLY","order_line":1,"receipt_no":"GR-5","posted_qty_milli":5000,"posted_at":"2026-12-01 09:00:00"},
                                                	{"order_no":"PO-EARLY","order_line":1,"receipt_no":"GR-UNPOSTED","posted_qty_milli":null,"posted_at":null}
                                                ]
                                                """)));
    }

    @Override
    protected void stubCompletedReceiptsMany(int count) {
        erp.stubFor(
                get(urlPathEqualTo("/erp/master/sites/IC/vendors"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                "[{\"vendor_code\":\"V100\",\"name\":\"한맥위생\",\"biz_no\":\"1234567890\",\"use_yn\":\"Y\"}]")));
        var orders = new ArrayList<String>(count);
        var receipts = new ArrayList<String>(count);
        for (int i = 1; i <= count; i++) {
            String po = "PO-%04d".formatted(i);
            orders.add(
                    """
                    {"site":"IC","order_no":"%s","vendor_code":"V100","order_state":"issued","closed":null,
                    "lines":[{"line_no":1,"item_code":"CL-50","ordered_qty_milli":1000,"posted_qty_milli":1000}]}
                    """
                            .formatted(po));
            receipts.add(
                    """
                    {"order_no":"%s","order_line":1,"receipt_no":"GR-%04d","posted_qty_milli":1000,"posted_at":"2026-12-15 09:00:00"}
                    """
                            .formatted(po, i));
        }
        erp.stubFor(
                get(urlPathEqualTo("/erp/purchase/sites/IC/purchase-orders"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody("[" + String.join(",", orders) + "]")));
        erp.stubFor(
                get(urlPathEqualTo("/erp/receiving/sites/IC/receipts"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody("[" + String.join(",", receipts) + "]")));
    }

    private void stubCatalogItems() {
        erp.stubFor(
                get(urlPathEqualTo("/erp/master/sites/IC/items"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                "[{\"item_code\":\"CL-50\",\"name\":\"헤룰 클램프\",\"spec\":\"50A\",\"uom_code\":\"EA\"}]")));
    }
}
