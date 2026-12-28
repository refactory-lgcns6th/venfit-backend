package com.venfit.erp.port;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

public final class ErpModels {

    private ErpModels() {}

    public record ItemResult(String result, List<Item> items) {}

    public record Item(
            String itemCode,
            String standardName,
            String spec,
            String orderUnit,
            PackageRule packageRule) {}

    public record PackageRule(String unit, String qty) {}

    public record PrCreate(JsonNode requester, List<PrCreateLine> lines) {}

    public record PrCreateLine(
            JsonNode lineNo,
            JsonNode itemCode,
            JsonNode itemName,
            JsonNode spec,
            JsonNode qty,
            JsonNode unit,
            JsonNode desiredDate) {}

    public record PrReceipt(String prNo, List<PrLineRef> lines) {}

    public record PrCreateOutcome(int status, PrReceipt receipt) {}

    public record PrLineRef(String lineNo, String itemCode) {}

    public record PrDetail(
            String prNo,
            @JsonInclude(JsonInclude.Include.NON_NULL) String buyerEmpNo,
            @JsonInclude(JsonInclude.Include.NON_NULL) String status,
            List<PrDetailLine> lines,
            @JsonInclude(JsonInclude.Include.NON_NULL) ClosedInfo closed,
            Instant updatedAt,
            Map<String, Object> erpCondition) {}

    public record ClosedInfo(Instant at, String by, String reason) {}

    public record PrDetailLine(
            String lineNo,
            String itemCode,
            String itemName,
            String qty,
            String unit,
            LocalDate desiredDate,
            @JsonInclude(JsonInclude.Include.NON_NULL) String status,
            @JsonInclude(JsonInclude.Include.NON_NULL) Boolean deleted) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PrLookup(boolean found, String prNo, List<PrLineRef> lines) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SupplierResult(
            String supplierCode,
            boolean registered,
            boolean tradable,
            String restriction,
            boolean contactDirectorySupported,
            List<SupplierContact> contacts) {
        public SupplierResult {
            contacts = contacts == null ? List.of() : List.copyOf(contacts);
        }
    }

    public record SupplierContact(String contactCode, String name, String email) {}

    public record TransactionHistory(String status, List<Transaction> records) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Transaction(
            LocalDate date,
            String itemCode,
            String itemName,
            String qty,
            String unitPrice,
            Long leadTimeDays,
            LocalDate appliedAt) {}

    public record QuoteSend(String approvalRef, String prNo, List<QuoteLine> quotes) {}

    public record QuoteLine(
            String transferKey,
            String lineNo,
            String supplierCode,
            String rfqNo,
            LocalDate quotedOn,
            JsonNode qty,
            String uom,
            JsonNode finalAmount,
            LocalDate deliveryDate,
            JsonNode leadTimeDays,
            JsonNode unitPrice,
            String vendorQuoteNo,
            LocalDate validUntil,
            PreviousQuote previous) {}

    public record PreviousQuote(String transferKey, String receiptNo, JsonNode revision) {}

    public record Submissions(List<Submission> results) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Submission(
            String transferKey,
            String supplierCode,
            String status,
            String receiptNo,
            Integer revision,
            Object content,
            String rejectReason) {}

    public record QuotePreflight(String prNo, List<PreflightQuote> quotes) {}

    public record PreflightQuote(
            String supplierCode, String lineNo, String rfqNo, String vendorQuoteNo) {}

    public record PreflightResults(List<PreflightResult> results) {}

    public record PreflightResult(
            String supplierCode,
            boolean eligible,
            @JsonInclude(JsonInclude.Include.NON_NULL) String reason) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CompletedReceipts(List<CompletedReceipt> receipts, String nextCursor) {
        public CompletedReceipts {
            receipts = receipts == null ? List.of() : List.copyOf(receipts);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CompletedReceipt(
            String siteCode,
            String orderNo,
            String lineNo,
            String supplierCode,
            String businessRegNo,
            String itemCode,
            LocalDate completedOn) {}

    public record MailSend(
            String kind,
            String mailboxId,
            List<String> to,
            String subject,
            String body,
            List<MailAttachment> attachments,
            MailRfq rfq,
            String rfqNo) {}

    public record MailAttachment(String name, String mimeType, String contentBase64) {}

    public record MailRfq(
            String prNo,
            String lineNo,
            String supplierCode,
            String contactCode,
            String currency,
            OffsetDateTime replyDeadline) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    /** requestKey는 이 메일을 만든 A-10의 요청 키. ERP가 알려 줄 때만 있다. */
    public record MailResult(
            String messageId, String status, String rfqNo, Instant sentAt, String requestKey) {}

    public record Inbox(List<InboxMail> messages, String nextCursor) {}

    public record InboxMail(
            String messageId,
            String from,
            String subject,
            Instant receivedAt,
            String inReplyTo,
            @JsonInclude(JsonInclude.Include.NON_NULL) String scopeCode) {
        public InboxMail(
                String messageId,
                String from,
                String subject,
                Instant receivedAt,
                String inReplyTo) {
            this(messageId, from, subject, receivedAt, inReplyTo, null);
        }
    }
}
