package com.venfit.erp.tck;

import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.http.Fault;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.web.servlet.MockMvc;

/** 모든 ERP 커넥터가 반드시 통과해야 하는 공통 계약 적합성 테스트(TCK). */
@ExtendWith(OutputCaptureExtension.class)
public abstract class AbstractErpAdapterTck {

    protected static final String SECRET_TOKEN =
            "header."
                    + Base64.getUrlEncoder()
                            .withoutPadding()
                            .encodeToString(
                                    "{\"scope\":\"erp.write\"}".getBytes(StandardCharsets.UTF_8))
                    + ".signature";
    protected static final String SECRET_CSRF = "tck-super-secret-csrf-token";
    protected static final String KEY_1 = "00000000000000000000000000000011";
    protected static final String KEY_2 = "00000000000000000000000000000022";

    @Autowired protected MockMvc mvc;

    protected abstract WireMockServer wireMock();

    protected abstract String prCreatePath();

    protected abstract String quoteSubmitPath();

    protected abstract String validPrCreateBody();

    protected abstract String singleQuoteBody();

    protected abstract String threeQuotesBody();

    protected abstract boolean expectedContactDirectorySupported();

    protected abstract String mailStatusMessageId();

    protected abstract String expectedMailRfqNo();

    protected abstract void stubItemsStatus(int status);

    protected abstract void stubPrCreateFault(Fault fault);

    protected abstract void stubPrCreateDelay(int delayMs);

    protected abstract void stubPrCreateConflictMismatch();

    protected abstract void stubQuoteSubmitFault(Fault fault);

    protected abstract void stubQuoteSubmitDelay(int delayMs);

    protected abstract void stubQuoteSubmitReferenceConflict();

    protected abstract void stubSubmissionNotFound(String transferKey);

    protected abstract void stubSupplierRegisteredAndUnregistered(
            String registeredBizNo, String unregisteredBizNo);

    protected abstract void stubMailStatusSent(String messageId);

    protected abstract void stubCompletedReceiptsReversalAndPartial();

    protected abstract void stubCompletedReceiptsMany(int count);

    @BeforeEach
    void resetWireMock() {
        wireMock().resetAll();
    }

    @Test
    void rejectsUnauthorizedAndForbiddenWithoutLeakingSecrets(CapturedOutput logs)
            throws Exception {
        mvc.perform(get("/erp/v1/items").param("code", "ITEM-1"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("AUTH_REQUIRED"))
                .andExpect(jsonPath("$.error.traceId").value(notNullValue()));

        stubItemsStatus(401);
        mvc.perform(
                        get("/erp/v1/items")
                                .param("code", "ITEM-1")
                                .header("X-ERP-Access-Token", SECRET_TOKEN))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("AUTH_REQUIRED"));

        wireMock().resetAll();
        stubItemsStatus(403);
        mvc.perform(
                        get("/erp/v1/items")
                                .param("code", "ITEM-1")
                                .header("X-ERP-Access-Token", SECRET_TOKEN))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("ERP_FORBIDDEN"));

        assertFalse(logs.getAll().contains(SECRET_TOKEN));
        assertFalse(logs.getAll().contains(SECRET_CSRF));
    }

    @Test
    void returnsStandardErrorWithoutTraceIdHeader() throws Exception {
        mvc.perform(get("/erp/v1/items").header("X-ERP-Access-Token", SECRET_TOKEN))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.error.traceId").isString());
    }

    @Test
    void doesNotRetryPurchaseRequestOnConnectionResetOrTimeout() throws Exception {
        stubPrCreateFault(Fault.CONNECTION_RESET_BY_PEER);
        mvc.perform(
                        post("/erp/v1/purchase-requests")
                                .header("X-ERP-Access-Token", SECRET_TOKEN)
                                .header("Idempotency-Key", KEY_1)
                                .contentType("application/json")
                                .content(validPrCreateBody()))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("ERP_UNAVAILABLE"));
        wireMock().verify(1, postRequestedFor(urlPathEqualTo(prCreatePath())));

        wireMock().resetAll();
        stubPrCreateDelay(1500);
        mvc.perform(
                        post("/erp/v1/purchase-requests")
                                .header("X-ERP-Access-Token", SECRET_TOKEN)
                                .header("Idempotency-Key", KEY_2)
                                .contentType("application/json")
                                .content(validPrCreateBody()))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("ERP_UNAVAILABLE"));
        wireMock().verify(1, postRequestedFor(urlPathEqualTo(prCreatePath())));
    }

    @Test
    void mapsPurchaseRequestConflictMismatchTo409() throws Exception {
        stubPrCreateConflictMismatch();
        mvc.perform(
                        post("/erp/v1/purchase-requests")
                                .header("X-ERP-Access-Token", SECRET_TOKEN)
                                .header("Idempotency-Key", KEY_1)
                                .contentType("application/json")
                                .content(validPrCreateBody()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("IDEMPOTENCY_CONFLICT"));
        wireMock().verify(1, postRequestedFor(urlPathEqualTo(prCreatePath())));
    }

    @Test
    void doesNotRetryQuotationOnConnectionResetOrTimeoutOrReferenceConflict() throws Exception {
        stubQuoteSubmitFault(Fault.CONNECTION_RESET_BY_PEER);
        mvc.perform(
                        post("/erp/v1/quotations")
                                .header("X-ERP-Access-Token", SECRET_TOKEN)
                                .header("Idempotency-Key", KEY_1)
                                .contentType("application/json")
                                .content(singleQuoteBody()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.results[0].status").value("UNKNOWN"));
        wireMock().verify(1, postRequestedFor(urlPathEqualTo(quoteSubmitPath())));

        wireMock().resetAll();
        stubQuoteSubmitDelay(1200);
        mvc.perform(
                        post("/erp/v1/quotations")
                                .header("X-ERP-Access-Token", SECRET_TOKEN)
                                .header("Idempotency-Key", KEY_2)
                                .contentType("application/json")
                                .content(singleQuoteBody()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.results[0].status").value("UNKNOWN"));
        wireMock().verify(1, postRequestedFor(urlPathEqualTo(quoteSubmitPath())));

        wireMock().resetAll();
        stubQuoteSubmitReferenceConflict();
        mvc.perform(
                        post("/erp/v1/quotations")
                                .header("X-ERP-Access-Token", SECRET_TOKEN)
                                .header("Idempotency-Key", KEY_1)
                                .contentType("application/json")
                                .content(singleQuoteBody()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.results[0].status").value("UNKNOWN"));
        wireMock().verify(1, postRequestedFor(urlPathEqualTo(quoteSubmitPath())));
    }

    @Test
    void separatesInFlightTimeoutUnknownFromUnsentDeadlineExceededFailed() throws Exception {
        stubQuoteSubmitDelay(1200);
        mvc.perform(
                        post("/erp/v1/quotations")
                                .header("X-ERP-Access-Token", SECRET_TOKEN)
                                .header("Idempotency-Key", KEY_1)
                                .contentType("application/json")
                                .content(threeQuotesBody()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.results.length()").value(3))
                .andExpect(jsonPath("$.data.results[0].status").value("UNKNOWN"))
                .andExpect(jsonPath("$.data.results[0].rejectReason").doesNotExist())
                .andExpect(jsonPath("$.data.results[1].status").value("FAILED"))
                .andExpect(
                        jsonPath("$.data.results[1].rejectReason").value("BATCH_DEADLINE_EXCEEDED"))
                .andExpect(jsonPath("$.data.results[2].status").value("FAILED"))
                .andExpect(
                        jsonPath("$.data.results[2].rejectReason")
                                .value("BATCH_DEADLINE_EXCEEDED"));
        // 1번째만 전송되고 데드라인 초과 후 2·3번째는 ERP를 호출하지 않는다.
        wireMock().verify(1, postRequestedFor(urlPathEqualTo(quoteSubmitPath())));
    }

    @Test
    void preservesNotFoundSubmissionWithoutMisclassifying() throws Exception {
        stubSubmissionNotFound("missing-transfer-1");
        mvc.perform(
                        get("/erp/v1/submissions")
                                .param("transferKeys", "missing-transfer-1")
                                .header("X-ERP-Access-Token", SECRET_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.results[0].status").value("NOT_FOUND"))
                .andExpect(jsonPath("$.data.results[0].receiptNo").doesNotExist())
                .andExpect(jsonPath("$.data.results[0].rejectReason").doesNotExist());
    }

    @Test
    void exposesContactDirectorySupportedAndNonNullContactsArray() throws Exception {
        stubSupplierRegisteredAndUnregistered("1234567890", "9999999999");
        mvc.perform(
                        get("/erp/v1/suppliers/123-45-67890")
                                .header("X-ERP-Access-Token", SECRET_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.registered").value(true))
                .andExpect(
                        jsonPath("$.data.contactDirectorySupported")
                                .value(expectedContactDirectorySupported()))
                .andExpect(jsonPath("$.data.contacts").isArray());

        mvc.perform(
                        get("/erp/v1/suppliers/999-99-99999")
                                .header("X-ERP-Access-Token", SECRET_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.registered").value(false))
                .andExpect(
                        jsonPath("$.data.contactDirectorySupported")
                                .value(expectedContactDirectorySupported()))
                .andExpect(jsonPath("$.data.contacts").isArray())
                .andExpect(jsonPath("$.data.contacts").isEmpty());
    }

    @Test
    void readsMailStatusAsPureGetWithoutPostAndReturnsRfqNoWhenSupported() throws Exception {
        String id = mailStatusMessageId();
        stubMailStatusSent(id);
        var result =
                mvc.perform(
                                get("/mail/v1/messages/" + id)
                                        .header("X-ERP-Access-Token", SECRET_TOKEN))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.status").value("SENT"))
                        .andExpect(jsonPath("$.data.sentAt").value("2026-12-25T10:00:00Z"));
        if (expectedMailRfqNo() != null) {
            result.andExpect(jsonPath("$.data.rfqNo").value(expectedMailRfqNo()));
        }
        wireMock().verify(0, postRequestedFor(anyUrl()));
    }

    @Test
    void computesCompletedReceiptsWithReversalLastCrossingSinceFilterAndPagination()
            throws Exception {
        stubCompletedReceiptsReversalAndPartial();
        mvc.perform(get("/erp/v1/completed-receipts").header("X-ERP-Access-Token", SECRET_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.receipts.length()").value(2))
                .andExpect(
                        jsonPath("$.data.receipts[*].orderNo")
                                .value(not(hasItem("PO-PARTIAL-CLOSED"))))
                .andExpect(jsonPath("$.data.receipts[0].orderNo").value("PO-EARLY"))
                .andExpect(jsonPath("$.data.receipts[0].completedOn").value("2026-12-01"))
                .andExpect(jsonPath("$.data.receipts[1].orderNo").value("PO-REV"))
                .andExpect(jsonPath("$.data.receipts[1].businessRegNo").value("1234567890"))
                .andExpect(jsonPath("$.data.receipts[1].completedOn").value("2026-12-18"))
                .andExpect(jsonPath("$.data.nextCursor").doesNotExist());

        mvc.perform(
                        get("/erp/v1/completed-receipts")
                                .param("since", "2026-12-15")
                                .header("X-ERP-Access-Token", SECRET_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.receipts.length()").value(1))
                .andExpect(jsonPath("$.data.receipts[0].orderNo").value("PO-REV"))
                .andExpect(jsonPath("$.data.receipts[0].completedOn").value("2026-12-18"));

        mvc.perform(
                        get("/erp/v1/completed-receipts")
                                .param("since", "2026-99-99")
                                .header("X-ERP-Access-Token", SECRET_TOKEN))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));

        mvc.perform(
                        get("/erp/v1/completed-receipts")
                                .param("cursor", "bad-cursor")
                                .header("X-ERP-Access-Token", SECRET_TOKEN))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));

        wireMock().resetAll();
        stubCompletedReceiptsMany(205);
        String firstPage =
                mvc.perform(
                                get("/erp/v1/completed-receipts")
                                        .header("X-ERP-Access-Token", SECRET_TOKEN))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.receipts.length()").value(200))
                        .andReturn()
                        .getResponse()
                        .getContentAsString();

        mvc.perform(
                        get("/erp/v1/completed-receipts")
                                .param(
                                        "cursor",
                                        com.jayway.jsonpath.JsonPath.<String>read(
                                                firstPage, "$.data.nextCursor"))
                                .header("X-ERP-Access-Token", SECRET_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.receipts.length()").value(5))
                .andExpect(jsonPath("$.data.nextCursor").doesNotExist());
    }
}
