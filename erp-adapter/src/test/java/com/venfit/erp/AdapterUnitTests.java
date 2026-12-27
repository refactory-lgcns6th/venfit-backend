package com.venfit.erp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.venfit.erp.port.ConnectorRegistry;
import com.venfit.erp.port.ContractValues;
import com.venfit.erp.port.ErpConnector;
import com.venfit.erp.port.ErpModels;
import com.venfit.erp.port.ErpModels.CompletedReceipt;
import com.venfit.erp.port.ErpModels.SupplierResult;
import com.venfit.erp.port.MailConnector;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

class AdapterUnitTests {

    @Test
    void apiErrorsHandlesNullTraceIdWithoutNpe() {
        MDC.remove("trace_id");
        var response = new ApiErrors().api(ApiException.validation());
        assertEquals(422, response.getStatusCode().value());
        @SuppressWarnings("unchecked")
        var envelope = (Map<String, Object>) response.getBody();
        @SuppressWarnings("unchecked")
        var error = (Map<String, Object>) envelope.get("error");
        assertEquals("VALIDATION_FAILED", error.get("code"));
        assertEquals("", error.get("traceId"));
    }

    @Test
    void supplierResultNeverExposesNullContacts() {
        var result = new SupplierResult("V100", true, true, null, false, null);
        assertTrue(result.contacts() != null && result.contacts().isEmpty());
    }

    @Test
    void connectorRegistrySelectsDefaultAndExplicitConnectorsAndFailsFastOnMismatch() {
        var erpA = stubErp("ERP_A", "MAIL_A");
        var erpADup = stubErp("ERP_A", "MAIL_A");
        var mailA = stubMail("MAIL_A");
        var mailADup = stubMail("MAIL_A");
        var mailB = stubMail("MAIL_B");

        var defaultMail = new ConnectorRegistry(List.of(erpA), List.of(mailA, mailB), "ERP_A", "");
        assertSame(erpA, defaultMail.erp());
        assertSame(mailA, defaultMail.mail());

        var explicitMail =
                new ConnectorRegistry(List.of(erpA), List.of(mailA, mailB), "ERP_A", "MAIL_B");
        assertSame(erpA, explicitMail.erp());
        assertSame(mailB, explicitMail.mail());

        assertThrows(
                IllegalStateException.class,
                () -> new ConnectorRegistry(List.of(erpA), List.of(mailA), "MISSING", ""));
        assertThrows(
                IllegalStateException.class,
                () -> new ConnectorRegistry(List.of(erpA, erpADup), List.of(mailA), "ERP_A", ""));
        assertThrows(
                IllegalStateException.class,
                () -> new ConnectorRegistry(List.of(erpA), List.of(mailB), "ERP_A", ""));
        assertThrows(
                IllegalStateException.class,
                () ->
                        new ConnectorRegistry(
                                List.of(erpA), List.of(mailA, mailADup), "ERP_A", "MAIL_A"));
        assertThrows(
                IllegalStateException.class,
                () -> new ConnectorRegistry(List.of(erpA), List.of(mailA), "", ""));
    }

    @Test
    void normalizesOptionalBizNoAndPaginatesCompletedReceipts() {
        assertEquals("1234567890", ContractValues.optionalBizNo("123-45-67890"));
        assertEquals(null, ContractValues.optionalBizNo("123-45"));
        assertEquals(null, ContractValues.optionalBizNo(null));

        var receipts =
                List.of(
                        new CompletedReceipt(
                                "IC",
                                "PO1",
                                "1",
                                "V01",
                                "1234567890",
                                "ITM-1",
                                LocalDate.of(2026, 12, 1)),
                        new CompletedReceipt(
                                "IC",
                                "PO2",
                                "1",
                                "V01",
                                "1234567890",
                                "ITM-2",
                                LocalDate.of(2026, 12, 2)),
                        new CompletedReceipt(
                                "IC",
                                "PO3",
                                "1",
                                "V01",
                                "1234567890",
                                "ITM-3",
                                LocalDate.of(2026, 12, 3)));
        var page1 = ContractValues.paginateReceipts(receipts, null, 2);
        assertEquals(2, page1.receipts().size());
        // 앞쪽 행이 사라져도 다음 쪽은 마지막으로 받은 행 뒤에서 이어진다.
        var page2 = ContractValues.paginateReceipts(receipts.subList(1, 3), page1.nextCursor(), 2);
        assertEquals(List.of(receipts.get(2)), page2.receipts());
        assertEquals(null, page2.nextCursor());
        for (String bad : List.of("2", "abc", "***", "bad-cursor")) {
            assertThrows(
                    ApiException.class, () -> ContractValues.paginateReceipts(receipts, bad, 2));
        }
    }

    private static ErpConnector stubErp(String id, String defaultMail) {
        return new ErpConnector() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public String defaultMailConnector() {
                return defaultMail;
            }

            @Override
            public ErpModels.ItemResult items(
                    String auth, String code, String name, String spec, String model) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ErpModels.PrCreateOutcome createPurchaseRequest(
                    String auth, String idempotencyKey, ErpModels.PrCreate request) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ErpModels.PrDetail purchaseRequest(String auth, String prNo) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ErpModels.PrLookup lookupPurchaseRequest(String auth, String requestKey) {
                throw new UnsupportedOperationException();
            }

            @Override
            public SupplierResult supplierByBizNo(String auth, String bizNo) {
                throw new UnsupportedOperationException();
            }

            @Override
            public SupplierResult supplierByCode(String auth, String supplierCode) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ErpModels.TransactionHistory transactions(
                    String auth, String bizNo, String itemCode, LocalDate from, LocalDate to) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ErpModels.PreflightResults preflightQuotations(
                    String auth, ErpModels.QuotePreflight request) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ErpModels.Submissions sendQuotations(
                    String auth, String idempotencyKey, ErpModels.QuoteSend batch) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ErpModels.Submissions submissions(
                    String auth, List<String> transferKeys, String siteCode) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ErpModels.CompletedReceipts completedReceipts(
                    String auth, LocalDate since, String cursor) {
                throw new UnsupportedOperationException();
            }
        };
    }

    private static MailConnector stubMail(String id) {
        return new MailConnector() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public ErpModels.MailResult send(
                    String token, String idempotencyKey, ErpModels.MailSend request) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ErpModels.MailResult status(String token, String messageId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ErpModels.Inbox inbox(String token, String mailboxId, String since) {
                throw new UnsupportedOperationException();
            }

            @Override
            public byte[] raw(String token, String messageId) {
                throw new UnsupportedOperationException();
            }
        };
    }
}
