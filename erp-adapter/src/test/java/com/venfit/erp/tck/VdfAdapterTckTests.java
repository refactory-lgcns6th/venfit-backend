package com.venfit.erp.tck;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.http.Fault;
import java.util.ArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class VdfAdapterTckTests extends AbstractErpAdapterTck {

    private static final String PR_PATH =
            "/sap/opu/odata/sap/API_PURCHASEREQ_PROCESS_SRV/A_PurchaseRequisitionHeader";
    private static final String QUOTE_PATH =
            "/sap/opu/odata/sap/ZMOCK_PROCUREMENT_SRV/SupplierQuotationS4Request_In";

    private static WireMockServer erp;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        erp = new WireMockServer(wireMockConfig().dynamicPort());
        erp.start();
        String baseUrl = "http://127.0.0.1:" + erp.port();
        registry.add("venfit.erp.connector", () -> "VDF");
        registry.add("venfit.erp.site-code", () -> "IC");
        registry.add("spring.http.serviceclient.vdf.base-url", () -> baseUrl);
        registry.add("spring.http.serviceclient.vdf.read-timeout", () -> "500ms");
        registry.add("spring.http.serviceclient.vdf-quote.base-url", () -> baseUrl);
        registry.add("spring.http.serviceclient.vdf-quote.read-timeout", () -> "500ms");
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
        {"requester":"M20101","lines":[{"lineNo":"1","itemCode":"MAT-100110","itemName":"글라스 리프트 핀",
        "spec":"알루미나","qty":"2.000","unit":"EA","desiredDate":"2027-01-20"}]}
        """;
    }

    @Override
    protected String singleQuoteBody() {
        return """
        {"approvalRef":"approval-1","prNo":"0010001047","quotes":[
        	{"transferKey":"q-1","lineNo":"00001","supplierCode":"V14","rfqNo":"7000000107",
        	"quotedOn":"2026-12-25","qty":"2.000","uom":"EA","finalAmount":"196000.00","leadTimeDays":5}
        ]}
        """;
    }

    @Override
    protected String threeQuotesBody() {
        return """
        {"approvalRef":"approval-1","prNo":"0010001047","quotes":[
        	{"transferKey":"q-1","lineNo":"00001","supplierCode":"V14","rfqNo":"7000000107",
        	"quotedOn":"2026-12-25","qty":"2.000","uom":"EA","finalAmount":"196000.00","leadTimeDays":5},
        	{"transferKey":"q-2","lineNo":"00001","supplierCode":"V01","rfqNo":"7000000107",
        	"quotedOn":"2026-12-25","qty":"2.000","uom":"EA","finalAmount":"198000.00","leadTimeDays":5},
        	{"transferKey":"q-3","lineNo":"00001","supplierCode":"V16","rfqNo":"7000000107",
        	"quotedOn":"2026-12-25","qty":"2.000","uom":"EA","finalAmount":"200000.00","leadTimeDays":5}
        ]}
        """;
    }

    @Override
    protected boolean expectedContactDirectorySupported() {
        return true;
    }

    @Override
    protected String mailStatusMessageId() {
        return "55";
    }

    @Override
    protected String expectedMailRfqNo() {
        return "7000000107";
    }

    @Override
    protected void stubItemsStatus(int status) {
        erp.stubFor(
                get(urlPathEqualTo("/sap/opu/odata/sap/API_PRODUCT_SRV/A_Product"))
                        .willReturn(
                                aResponse()
                                        .withStatus(status)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody("{}")));
    }

    @Override
    protected void stubPrCreateFault(Fault fault) {
        stubCsrf("/sap/opu/odata/sap/API_PURCHASEREQ_PROCESS_SRV");
        erp.stubFor(post(urlPathEqualTo(PR_PATH)).willReturn(aResponse().withFault(fault)));
    }

    @Override
    protected void stubPrCreateDelay(int delayMs) {
        stubCsrf("/sap/opu/odata/sap/API_PURCHASEREQ_PROCESS_SRV");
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
        stubCsrf("/sap/opu/odata/sap/API_PURCHASEREQ_PROCESS_SRV");
        erp.stubFor(
                post(urlPathEqualTo(PR_PATH))
                        .willReturn(
                                aResponse()
                                        .withStatus(409)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                "{\"error\":{\"code\":\"PR_EXTERNAL_REFERENCE_EXISTS\",\"details\":{\"PurchaseRequisition\":\"0010001046\"}}}")));
        erp.stubFor(
                get(urlPathEqualTo(
                                "/sap/opu/odata/sap/API_PURCHASEREQ_PROCESS_SRV/A_PurchaseRequisitionItem"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                """
                                                {"d":{"results":[{"PurchaseRequisition":"0010001046","PurchaseRequisitionItem":"00001",
                                                "Material":"MAT-100110","PurchaseRequisitionItemText":"글라스 리프트 핀","RequestedQuantity":"99",
                                                "BaseUnit":"EA","DeliveryDate":"2027-01-20T00:00:00Z","ProcurementStatus":"Approved","IsDeleted":""}]}}
                                                """)));
    }

    @Override
    protected void stubQuoteSubmitFault(Fault fault) {
        stubCsrf("/sap/opu/odata/sap/ZMOCK_PROCUREMENT_SRV");
        erp.stubFor(post(urlPathEqualTo(QUOTE_PATH)).willReturn(aResponse().withFault(fault)));
    }

    @Override
    protected void stubQuoteSubmitDelay(int delayMs) {
        stubCsrf("/sap/opu/odata/sap/ZMOCK_PROCUREMENT_SRV");
        erp.stubFor(
                post(urlPathEqualTo(QUOTE_PATH))
                        .willReturn(
                                aResponse()
                                        .withStatus(201)
                                        .withFixedDelay(delayMs)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                "{\"SupplierQuotation\":\"8000000107\",\"Revision\":1,\"Status\":\"accepted\"}")));
    }

    @Override
    protected void stubQuoteSubmitReferenceConflict() {
        stubCsrf("/sap/opu/odata/sap/ZMOCK_PROCUREMENT_SRV");
        erp.stubFor(
                post(urlPathEqualTo(QUOTE_PATH))
                        .willReturn(
                                aResponse()
                                        .withStatus(409)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                "{\"error\":{\"code\":\"EXTERNAL_REFERENCE_CONFLICT\"}}")));
    }

    @Override
    protected void stubSubmissionNotFound(String transferKey) {
        erp.stubFor(
                get(urlPathEqualTo(
                                "/sap/opu/odata/sap/ZMOCK_PROCUREMENT_SRV/A_IntegrationDocument"))
                        .withQueryParam("$filter", containing(transferKey))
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
                get(urlPathEqualTo(
                                "/sap/opu/odata/sap/API_BUSINESS_PARTNER/A_BusinessPartnerTaxNumber"))
                        .withQueryParam(
                                "$filter", equalTo("BPTaxNumber eq '" + registeredBizNo + "'"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                "{\"d\":{\"results\":[{\"BusinessPartner\":\"V01\",\"BPTaxNumber\":\""
                                                        + registeredBizNo
                                                        + "\"}]}}")));
        erp.stubFor(
                get(urlPathEqualTo(
                                "/sap/opu/odata/sap/API_BUSINESS_PARTNER/A_BusinessPartnerTaxNumber"))
                        .withQueryParam(
                                "$filter", equalTo("BPTaxNumber eq '" + unregisteredBizNo + "'"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody("{\"d\":{\"results\":[]}}")));
        erp.stubFor(
                get(urlPathEqualTo("/sap/opu/odata/sap/API_BUSINESS_PARTNER/A_Supplier"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                "{\"d\":{\"results\":[{\"Supplier\":\"V01\",\"PurchasingIsBlocked\":false}]}}")));
        erp.stubFor(
                get(urlPathEqualTo(
                                "/sap/opu/odata/sap/API_BUSINESS_PARTNER/A_SupplierPurchasingOrg"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                "{\"d\":{\"results\":[{\"PurchasingIsBlockedForSupplier\":false}]}}")));
        erp.stubFor(
                get(urlPathEqualTo("/sap/opu/odata/sap/ZMOCK_PROCUREMENT_SRV/A_SupplierContact"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                "{\"d\":{\"results\":[{\"ContactCode\":\"C1\",\"ContactName\":\"담당\",\"EmailAddress\":\"sales@vendor.example\"}]}}")));
    }

    @Override
    protected void stubMailStatusSent(String messageId) {
        erp.stubFor(
                get(urlPathEqualTo("/api/mail/documents/" + messageId))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                """
                                                {"id":55,"delivery_status":"accepted","request_for_quotation":"7000000107",
                                                "sent_at":"2026-12-25T10:00:00Z"}
                                                """)));
    }

    @Override
    protected void stubCompletedReceiptsReversalAndPartial() {
        erp.stubFor(
                get(urlPathEqualTo(
                                "/sap/opu/odata/sap/API_BUSINESS_PARTNER/A_BusinessPartnerTaxNumber"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                "{\"d\":{\"results\":[{\"BusinessPartner\":\"V01\",\"BPTaxNumber\":\"123-45-67890\"}]}}")));
        erp.stubFor(
                get(urlPathEqualTo(
                                "/sap/opu/odata/sap/ZMOCK_PROCUREMENT_SRV/A_PurchaseOrderHistory"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                """
                                                {"d":{"results":[
                                                	{"PurchaseOrder":"PO-REV","PurchaseOrderItem":"00001","Plant":"IC","Supplier":"V01","Material":"MAT-1",
                                                	"OrderDate":"2026-12-01","OrderQuantity":"10",
                                                	"GoodsReceipts":[
                                                		{"PostingDate":"2026-12-10","Quantity":"10","GoodsMovementType":"101","IsReversal":false},
                                                		{"PostingDate":"2026-12-12","Quantity":"4","GoodsMovementType":"102","IsReversal":true},
                                                		{"PostingDate":"2026-12-18","Quantity":"4","GoodsMovementType":"101","IsReversal":false}
                                                	]},
                                                	{"PurchaseOrder":"PO-PARTIAL-CLOSED","PurchaseOrderItem":"00001","Plant":"IC","Supplier":"V01","Material":"MAT-2",
                                                	"OrderDate":"2026-12-01","OrderQuantity":"10",
                                                	"GoodsReceipts":[
                                                		{"PostingDate":"2026-12-10","Quantity":"10","GoodsMovementType":"101","IsReversal":false},
                                                		{"PostingDate":"2026-12-12","Quantity":"4","GoodsMovementType":"102","IsReversal":true}
                                                	]},
                                                	{"PurchaseOrder":"PO-EARLY","PurchaseOrderItem":"00001","Plant":"IC","Supplier":"V01","Material":"MAT-3",
                                                	"OrderDate":"2026-11-20","OrderQuantity":"5",
                                                	"GoodsReceipts":[
                                                		{"PostingDate":"2026-12-01","Quantity":"5","GoodsMovementType":"101","IsReversal":false}
                                                	]}
                                                ]}}
                                                """)));
    }

    @Override
    protected void stubCompletedReceiptsMany(int count) {
        erp.stubFor(
                get(urlPathEqualTo(
                                "/sap/opu/odata/sap/API_BUSINESS_PARTNER/A_BusinessPartnerTaxNumber"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                "{\"d\":{\"results\":[{\"BusinessPartner\":\"V01\",\"BPTaxNumber\":\"1234567890\"}]}}")));
        var rows = new ArrayList<String>(count);
        for (int i = 1; i <= count; i++) {
            rows.add(
                    """
                    {"PurchaseOrder":"PO-%04d","PurchaseOrderItem":"00001","Plant":"PT","Supplier":"V01","Material":"MAT-1",
                    "OrderDate":"2026-12-01","OrderQuantity":"1",
                    "GoodsReceipts":[{"PostingDate":"2026-12-15","Quantity":"1","GoodsMovementType":"101","IsReversal":false}]}
                    """
                            .formatted(i));
        }
        erp.stubFor(
                get(urlPathEqualTo(
                                "/sap/opu/odata/sap/ZMOCK_PROCUREMENT_SRV/A_PurchaseOrderHistory"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                "{\"d\":{\"results\":["
                                                        + String.join(",", rows)
                                                        + "]}}")));
    }

    /** 사업장은 입고의 중복을 가르는 값이라, 없으면 다른 값으로 채우지 않는다. */
    @Test
    void completedReceiptWithoutPlantIsUnavailable() throws Exception {
        stubCompletedReceiptsMany(1);
        mvc.perform(
                        MockMvcRequestBuilders.get("/erp/v1/completed-receipts")
                                .header("X-ERP-Access-Token", SECRET_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.receipts[0].siteCode").value("PT"));
        erp.stubFor(
                get(urlPathEqualTo(
                                "/sap/opu/odata/sap/ZMOCK_PROCUREMENT_SRV/A_PurchaseOrderHistory"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                """
                                                {"d":{"results":[{"PurchaseOrder":"PO-1","PurchaseOrderItem":"00001","Supplier":"V01","Material":"MAT-1",
                                                "OrderDate":"2026-12-01","OrderQuantity":"1",
                                                "GoodsReceipts":[{"PostingDate":"2026-12-15","Quantity":"1","GoodsMovementType":"101","IsReversal":false}]}]}}
                                                """)));
        mvc.perform(
                        MockMvcRequestBuilders.get("/erp/v1/completed-receipts")
                                .header("X-ERP-Access-Token", SECRET_TOKEN))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("ERP_UNAVAILABLE"));
    }

    /** VDF의 대체 단위 환산은 BaseUnit 기준이므로 구매 단위가 다르면 packageRule을 생략한다. */
    @Test
    void omitsPackageRuleWhenPurchaseOrderUnitDiffersFromBaseUnit() throws Exception {
        erp.stubFor(
                get(urlPathEqualTo("/sap/opu/odata/sap/API_PRODUCT_SRV/A_Product"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                """
                                                {"d":{"results":[
                                                    {"Product":"MAT-DIFF","BaseUnit":"EA"},
                                                    {"Product":"MAT-SAME","BaseUnit":"EA"},
                                                    {"Product":"MAT-EMPTY","BaseUnit":"EA"}
                                                ]}}
                                                """)));
        erp.stubFor(
                get(urlPathEqualTo("/sap/opu/odata/sap/API_PRODUCT_SRV/A_ProductDescription"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                """
                                                {"d":{"results":[
                                                    {"Product":"MAT-DIFF","ProductDescription":"단위 다름 품목"},
                                                    {"Product":"MAT-SAME","ProductDescription":"단위 같음 품목"},
                                                    {"Product":"MAT-EMPTY","ProductDescription":"구매 단위 비어 있음 품목"}
                                                ]}}
                                                """)));
        erp.stubFor(
                get(urlPathEqualTo(
                                "/sap/opu/odata/sap/ZMOCK_PROCUREMENT_SRV/A_ProductSpecification"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody("{\"d\":{\"results\":[]}}")));
        erp.stubFor(
                get(urlPathEqualTo("/sap/opu/odata/sap/API_PRODUCT_SRV/A_ProductProcurement"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                """
                                                {"d":{"results":[
                                                    {"Product":"MAT-DIFF","PurchaseOrderQuantityUnit":"BOX"},
                                                    {"Product":"MAT-SAME","PurchaseOrderQuantityUnit":"EA"},
                                                    {"Product":"MAT-EMPTY","PurchaseOrderQuantityUnit":" "}
                                                ]}}
                                                """)));
        erp.stubFor(
                get(urlPathEqualTo("/sap/opu/odata/sap/API_PRODUCT_SRV/A_ProductUnitsOfMeasure"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("Content-Type", "application/json")
                                        .withBody(
                                                """
                                                {"d":{"results":[
                                                    {"Product":"MAT-DIFF","AlternativeUnit":"PALLET","QuantityNumerator":"100","QuantityDenominator":"1"},
                                                    {"Product":"MAT-SAME","AlternativeUnit":"BOX","QuantityNumerator":"10","QuantityDenominator":"1"},
                                                    {"Product":"MAT-EMPTY","AlternativeUnit":"BOX","QuantityNumerator":"5","QuantityDenominator":"1"}
                                                ]}}
                                                """)));

        mvc.perform(
                        MockMvcRequestBuilders.get("/erp/v1/items")
                                .param("name", "품목")
                                .header("X-ERP-Access-Token", SECRET_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("MULTIPLE"))
                .andExpect(jsonPath("$.data.items[0].itemCode").value("MAT-DIFF"))
                .andExpect(jsonPath("$.data.items[0].orderUnit").value("BOX"))
                .andExpect(jsonPath("$.data.items[0].packageRule").doesNotExist())
                .andExpect(jsonPath("$.data.items[1].itemCode").value("MAT-SAME"))
                .andExpect(jsonPath("$.data.items[1].orderUnit").value("EA"))
                .andExpect(jsonPath("$.data.items[1].packageRule.unit").value("BOX"))
                .andExpect(jsonPath("$.data.items[1].packageRule.qty").value("10.000"))
                .andExpect(jsonPath("$.data.items[2].itemCode").value("MAT-EMPTY"))
                .andExpect(jsonPath("$.data.items[2].orderUnit").value("EA"))
                .andExpect(jsonPath("$.data.items[2].packageRule.unit").value("BOX"))
                .andExpect(jsonPath("$.data.items[2].packageRule.qty").value("5.000"));
    }

    /** 소수 3자리로 정확히 나타낼 수 없는 환산값과 분모 0이 있으면 그 품목의 packageRule만 생략한다. */
    @Test
    void omitsOnlyPackageRuleThatCannotBeExpressedExactly() throws Exception {
        stubItemRows(
                "A_Product",
                """
                {"Product":"MAT-TWELFTH","BaseUnit":"EA"},
                {"Product":"MAT-SIXTEENTH","BaseUnit":"EA"},
                {"Product":"MAT-ZERO","BaseUnit":"EA"},
                {"Product":"MAT-OK","BaseUnit":"EA"},
                {"Product":"MAT-MIX","BaseUnit":"EA"}
                """);
        stubItemRows(
                "A_ProductUnitsOfMeasure",
                """
                {"Product":"MAT-TWELFTH","AlternativeUnit":"BOX","QuantityNumerator":"1","QuantityDenominator":"12"},
                {"Product":"MAT-SIXTEENTH","AlternativeUnit":"BOX","QuantityNumerator":"1","QuantityDenominator":"16"},
                {"Product":"MAT-ZERO","AlternativeUnit":"BOX","QuantityNumerator":"1","QuantityDenominator":"0"},
                {"Product":"MAT-OK","AlternativeUnit":"BOX","QuantityNumerator":"1","QuantityDenominator":"8"},
                {"Product":"MAT-MIX","AlternativeUnit":"CS","QuantityNumerator":"5","QuantityDenominator":"1"},
                {"Product":"MAT-MIX","AlternativeUnit":"BOX","QuantityNumerator":"1","QuantityDenominator":"12"},
                {"Product":"MAT-MIX","AlternativeUnit":"PALLET","QuantityNumerator":"10","QuantityDenominator":"1"}
                """);
        stubItemRows(
                "A_ProductDescription",
                """
                {"Product":"MAT-TWELFTH","ProductDescription":"품목 TWELFTH"},
                {"Product":"MAT-SIXTEENTH","ProductDescription":"품목 SIXTEENTH"},
                {"Product":"MAT-ZERO","ProductDescription":"품목 ZERO"},
                {"Product":"MAT-OK","ProductDescription":"품목 OK"},
                {"Product":"MAT-MIX","ProductDescription":"품목 MIX"}
                """);
        stubItemRows("A_ProductProcurement", "");
        erp.stubFor(
                get(urlPathEqualTo(
                                "/sap/opu/odata/sap/ZMOCK_PROCUREMENT_SRV/A_ProductSpecification"))
                        .willReturn(okJson("{\"d\":{\"results\":[]}}")));

        mvc.perform(
                        MockMvcRequestBuilders.get("/erp/v1/items")
                                .param("name", "품목")
                                .header("X-ERP-Access-Token", SECRET_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(5))
                .andExpect(jsonPath("$.data.items[0].packageRule").doesNotExist())
                .andExpect(jsonPath("$.data.items[1].packageRule").doesNotExist())
                .andExpect(jsonPath("$.data.items[2].packageRule").doesNotExist())
                .andExpect(jsonPath("$.data.items[3].itemCode").value("MAT-OK"))
                .andExpect(jsonPath("$.data.items[3].packageRule.unit").value("BOX"))
                .andExpect(jsonPath("$.data.items[3].packageRule.qty").value("0.125"))
                .andExpect(jsonPath("$.data.items[4].itemCode").value("MAT-MIX"))
                .andExpect(jsonPath("$.data.items[4].packageRule").doesNotExist());
    }

    private void stubItemRows(String entity, String rows) {
        erp.stubFor(
                get(urlPathEqualTo("/sap/opu/odata/sap/API_PRODUCT_SRV/" + entity))
                        .willReturn(okJson("{\"d\":{\"results\":[" + rows + "]}}")));
    }

    private void stubCsrf(String servicePath) {
        erp.stubFor(
                get(urlPathEqualTo(servicePath))
                        .withHeader("X-CSRF-Token", equalTo("Fetch"))
                        .willReturn(
                                aResponse()
                                        .withStatus(200)
                                        .withHeader("X-CSRF-Token", SECRET_CSRF)
                                        .withBody("{}")));
    }
}
