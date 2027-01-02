package com.venfit.backend.erpclient;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.backend.common.Data;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.service.annotation.GetExchange;
import org.springframework.web.service.annotation.PostExchange;

/**
 * ERP·메일 어댑터 내부 규격(API 명세서 v0.6의 A-01~07·09~14). 쓰기에서 ERP_UNAVAILABLE이나 MAIL_UNAVAILABLE이 나면 처리됐는지
 * 모르는 상태다. 다시 보내지 말고 먼저 조회한다. 단, details에 NOT_PROCESSED가 있으면 ERP가 인증에서 거절해 처리하지 않은 것이 분명하다.
 */
public interface ErpClient {

    String TOKEN = "X-ERP-Access-Token";
    String KEY = "Idempotency-Key";
    String NOT_PROCESSED = "ERP_AUTH_REFUSED";

    /** A-01 */
    @GetExchange("/erp/v1/items")
    Data<Items> items(
            @RequestHeader(TOKEN) String token,
            @RequestParam(required = false) String name,
            @RequestParam(required = false) String spec,
            @RequestParam(required = false) String model,
            @RequestParam(required = false) String code);

    /** A-02 */
    @PostExchange("/erp/v1/purchase-requests")
    Data<Pr> createPr(
            @RequestHeader(TOKEN) String token,
            @RequestHeader(KEY) String key,
            @RequestBody PrCreate body);

    /** A-03 */
    @GetExchange("/erp/v1/purchase-requests/{prNo}")
    Data<PrDetail> pr(@RequestHeader(TOKEN) String token, @PathVariable String prNo);

    /** A-04 */
    @GetExchange("/erp/v1/purchase-requests")
    Data<PrFound> findPr(@RequestHeader(TOKEN) String token, @RequestParam String requestKey);

    /** A-05 */
    @GetExchange("/erp/v1/suppliers/{bizNo}")
    Data<Supplier> supplier(@RequestHeader(TOKEN) String token, @PathVariable String bizNo);

    /** A-05. 이미 연결된 거래처 */
    @GetExchange("/erp/v1/suppliers")
    Data<Supplier> supplierByCode(
            @RequestHeader(TOKEN) String token, @RequestParam String supplierCode);

    /** A-06 */
    @GetExchange("/erp/v1/suppliers/{bizNo}/transactions")
    Data<Transactions> transactions(
            @RequestHeader(TOKEN) String token,
            @PathVariable String bizNo,
            @RequestParam(required = false) String itemCode,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
                    LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
                    LocalDate to);

    /** 견적 전송 사전 적합성 확인(배치 1회 호출) */
    @PostExchange("/erp/v1/quotations/preflight")
    Data<PreflightResults> preflightQuotations(
            @RequestHeader(TOKEN) String token, @RequestBody QuotePreflight body);

    /** A-07 */
    @PostExchange("/erp/v1/quotations")
    Data<Submissions> sendQuotes(
            @RequestHeader(TOKEN) String token,
            @RequestHeader(KEY) String key,
            @RequestBody QuoteSend body);

    /** A-09 */
    @GetExchange("/erp/v1/submissions")
    Data<Submissions> submissions(
            @RequestHeader(TOKEN) String token, @RequestParam List<String> transferKeys);

    /** A-10 */
    @PostExchange("/mail/v1/messages")
    Data<MailResult> sendMail(
            @RequestHeader(TOKEN) String token,
            @RequestHeader(KEY) String key,
            @RequestBody MailSend body);

    /** A-11. 읽기 토큰으로 조회한다. 발행된 견적요청 번호가 있으면 rfqNo를 함께 돌려준다. */
    @GetExchange("/mail/v1/messages/{messageId}")
    Data<MailResult> mail(@RequestHeader(TOKEN) String token, @PathVariable String messageId);

    /** A-12 */
    @GetExchange("/mail/v1/mailboxes/{mailboxId}/messages")
    Data<Inbox> inbox(
            @RequestHeader(TOKEN) String token,
            @PathVariable String mailboxId,
            @RequestParam(required = false) String since);

    /** A-13. message/rfc822 원문 */
    @GetExchange("/mail/v1/messages/{messageId}/raw")
    byte[] rawMail(@RequestHeader(TOKEN) String token, @PathVariable String messageId);

    /** A-14 */
    @GetExchange("/erp/v1/completed-receipts")
    Data<CompletedReceipts> completedReceipts(
            @RequestHeader(TOKEN) String token,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate since,
            @RequestParam(required = false) String cursor);

    record CompletedReceipts(List<CompletedReceipt> receipts, String nextCursor) {}

    record CompletedReceipt(
            String siteCode,
            String orderNo,
            String lineNo,
            String supplierCode,
            String businessRegNo,
            String itemCode,
            LocalDate completedOn) {}

    record Items(String result, List<Item> items) {}

    record Item(
            String itemCode,
            String standardName,
            String spec,
            String orderUnit,
            PackageRule packageRule,
            @JsonInclude(JsonInclude.Include.NON_NULL) Integer orderUnitDecimals) {}

    record PackageRule(String unit, String qty) {}

    record PrCreate(String requester, List<PrCreateLine> lines) {}

    record PrCreateLine(
            String lineNo,
            String itemCode,
            String itemName,
            String spec,
            String qty,
            String unit,
            LocalDate desiredDate) {}

    record Pr(String prNo, List<PrLine> lines) {}

    /** lineNo는 ERP 행 번호 문자열이다. 앞의 0을 지우지 않는다. */
    record PrLine(String lineNo, String itemCode) {}

    /** buyerEmpNo: 담당 구매자의 ERP 사번. ERP에 없으면 null */
    record PrDetail(
            String prNo,
            String buyerEmpNo,
            String status,
            List<PrDetailLine> lines,
            Closed closed,
            OffsetDateTime updatedAt,
            Condition erpCondition) {}

    record PrDetailLine(
            String lineNo,
            String itemCode,
            String itemName,
            String qty,
            String unit,
            LocalDate desiredDate,
            String status,
            Boolean deleted) {}

    record Closed(String at, String by, String reason) {}

    /** reason: NOT_APPROVED | CLOSED | DELETED */
    record Condition(boolean ready, String reason) {}

    record PrFound(boolean found, String prNo, List<PrLine> lines) {}

    record Supplier(
            String supplierCode,
            boolean registered,
            boolean tradable,
            String restriction,
            boolean contactDirectorySupported,
            List<Contact> contacts) {
        public Supplier {
            contacts = contacts == null ? List.of() : List.copyOf(contacts);
        }
    }

    record Contact(String contactCode, String name, String email) {}

    /** status: FOUND | NONE | RESTRICTED */
    record Transactions(String status, List<Transaction> records) {}

    record Transaction(
            LocalDate date,
            String itemCode,
            String itemName,
            String qty,
            String unitPrice,
            Integer leadTimeDays,
            LocalDate appliedAt) {}

    record QuoteSend(String approvalRef, String prNo, List<QuoteLine> quotes) {}

    record QuoteLine(
            String transferKey,
            String lineNo,
            String supplierCode,
            String rfqNo,
            LocalDate quotedOn,
            String qty,
            String uom,
            String finalAmount,
            LocalDate deliveryDate,
            Integer leadTimeDays,
            String unitPrice,
            String vendorQuoteNo,
            LocalDate validUntil,
            Previous previous) {}

    record Previous(String transferKey, String receiptNo, Integer revision) {}

    record Submissions(List<Submission> results) {}

    /**
     * status: A-07은 RECEIVED | REJECTED | FAILED | UNKNOWN, A-09는 RECEIVED | REJECTED | NOT_FOUND.
     * content는 A-09만
     */
    record Submission(
            String transferKey,
            String supplierCode,
            String status,
            String receiptNo,
            Integer revision,
            Object content,
            String rejectReason) {}

    record QuotePreflight(String prNo, List<PreflightQuote> quotes) {}

    record PreflightQuote(String supplierCode, String lineNo, String rfqNo, String vendorQuoteNo) {}

    record PreflightResults(List<PreflightResult> results) {}

    record PreflightResult(String supplierCode, boolean eligible, String reason) {}

    /**
     * kind: RFQ | REMINDER | REINQUIRY | NEGOTIATION | NOTICE. 견적요청은 rfq, 후속 메일은 저장된 rfqNo를 전달한다.
     */
    record MailSend(
            String kind,
            String mailboxId,
            List<String> to,
            String subject,
            String body,
            List<MailAttachment> attachments,
            MailRfq rfq,
            String rfqNo) {}

    record MailAttachment(String name, String mimeType, String contentBase64) {}

    record MailRfq(
            String prNo,
            String lineNo,
            String supplierCode,
            String contactCode,
            String currency,
            OffsetDateTime replyDeadline) {}

    /**
     * status: SENT | QUEUED | FAILED | UNKNOWN. rfqNo는 A-10·A-11, sentAt은 A-11. requestKey는 A-10의
     * 요청 키이고 ERP가 알려 줄 때만 있다.
     */
    record MailResult(
            String messageId,
            String status,
            String rfqNo,
            OffsetDateTime sentAt,
            String requestKey) {}

    record Inbox(List<InboxMail> messages, String nextCursor) {}

    /** inReplyTo는 A-10이 준 messageId와 같은 값이다. 연결할 메일을 모르면 null */
    record InboxMail(
            String messageId,
            String from,
            String subject,
            OffsetDateTime receivedAt,
            String inReplyTo) {}
}
