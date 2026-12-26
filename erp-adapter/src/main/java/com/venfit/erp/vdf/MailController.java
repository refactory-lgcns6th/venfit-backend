package com.venfit.erp.vdf;

import static com.venfit.erp.vdf.VdfApi.PROCUREMENT;
import static com.venfit.erp.vdf.VdfApi.PURCHASE_REQUEST;
import static com.venfit.erp.vdf.VdfValues.bearer;
import static com.venfit.erp.vdf.VdfValues.equal;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.erp.ApiException;
import com.venfit.erp.Data;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;

@RestController
@ConditionalOnProperty(name = "venfit.erp.type", havingValue = "VDF")
class MailController {

    private static final Pattern OUTBOUND_MESSAGE_ID =
            Pattern.compile("<([1-9][0-9]{0,17})\\.[^@<>]+@mail\\.vdf\\.example>");

    private final VdfApi vdf;
    private final VdfWrites writes;

    MailController(VdfApi vdf, VdfWrites writes) {
        this.vdf = vdf;
        this.writes = writes;
    }

    @GetMapping(value = "/mail/v1/messages/{messageId}/raw", produces = "message/rfc822")
    ResponseEntity<byte[]> raw(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @PathVariable String messageId) {
        String auth = bearer(token);
        checkDocumentId(messageId);
        try {
            JsonNode message = vdf.inbound(messageId, auth);
            if (!messageId.equals(documentId(message))) {
                throw unavailable();
            }
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType("message/rfc822"))
                    .body(InboundMime.render(message));
        } catch (HttpClientErrorException.NotFound e) {
            throw new ApiException(404, "NOT_FOUND", "메일을 찾을 수 없습니다.");
        } catch (HttpClientErrorException e) {
            throw mailError(e);
        } catch (RestClientException e) {
            throw unavailable();
        } catch (ApiException e) {
            throw e.status() == 503 ? unavailable() : e;
        }
    }

    @GetMapping("/mail/v1/mailboxes/{mailboxId}/messages")
    Data<Inbox> inbox(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @RequestParam(required = false) String since) {
        String auth = bearer(token);
        if (since != null && !since.matches("[0-9]{1,18}")) {
            throw ApiException.validation();
        }
        long cursor = since == null ? 0 : Long.parseLong(since);
        try {
            var rows = vdf.inbox(auth);
            if (rows == null) {
                throw unavailable();
            }
            var messages =
                    rows.stream()
                            .filter(row -> Long.parseLong(documentId(row)) > cursor)
                            .sorted(
                                    Comparator.comparingLong(
                                            row -> Long.parseLong(documentId(row))))
                            .map(row ->
                                    new InboxMail(
                                            documentId(row),
                                            field(row, "sender"),
                                            field(row, "subject"),
                                            VdfValues.instant(field(row, "received_at")),
                                            resolveReply(auth, row)))
                            .toList();
            return new Data<>(
                    new Inbox(
                            messages, messages.isEmpty() ? since : messages.getLast().messageId()));
        } catch (HttpClientErrorException e) {
            throw mailError(e);
        } catch (RestClientException e) {
            throw unavailable();
        } catch (ApiException e) {
            throw e.status() == 503 ? unavailable() : e;
        }
    }

    private String resolveReply(String auth, JsonNode row) {
        if (!"linked".equals(row.path("link_state").stringValue(null))
                || "PO".equals(row.path("reply_to_template").stringValue(null))) {
            return null;
        }
        String directId = row.path("reply_to").asString("");
        if (directId.matches("[1-9][0-9]{0,17}")) {
            return directId;
        }
        String rfq = row.path("request_for_quotation").stringValue(null);
        // 현재 gateway 응답은 연결된 문서의 번호 대신 회신 헤더를 보존한다.
        var candidates = messageIds(row.path("in_reply_to").stringValue(""));
        candidates.addAll(messageIds(row.path("references").stringValue("")).reversed());
        for (String candidate : candidates) {
            var match = OUTBOUND_MESSAGE_ID.matcher(candidate);
            if (!match.matches()) {
                continue;
            }
            String id = match.group(1);
            try {
                JsonNode sent = vdf.mailDocument(id, auth);
                if (id.equals(documentId(sent))
                        && candidate.equals(sent.path("message_id").stringValue(null))
                        && "accepted".equals(sent.path("delivery_status").stringValue(null))
                        && Objects.equals(
                                rfq, sent.path("request_for_quotation").stringValue(null))) {
                    return id;
                }
            } catch (HttpClientErrorException.NotFound | HttpClientErrorException.Forbidden e) {
                // 다른 메일함의 References는 후보에서 제외한다.
            }
        }
        return null;
    }

    private static ArrayList<String> messageIds(String header) {
        var ids = new ArrayList<String>();
        var matcher = OUTBOUND_MESSAGE_ID.matcher(header);
        while (matcher.find()) {
            ids.add(matcher.group());
        }
        return ids;
    }

    static String field(JsonNode row, String name) {
        String value = row.path(name).stringValue(null);
        if (value == null) {
            throw unavailable();
        }
        return value;
    }

    @GetMapping("/mail/v1/messages/{messageId}")
    Data<MailResult> status(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @PathVariable String messageId) {
        String auth = bearer(token);
        checkDocumentId(messageId);
        try {
            JsonNode document = vdf.mailDocument(messageId, auth);
            if (!messageId.equals(documentId(document))) {
                throw unavailable();
            }
            String delivery = document.path("delivery_status").stringValue("");
            if (("pending".equals(delivery) || "unknown".equals(delivery))
                    && document.path("attempt_count").asInt(0) > 0) {
                String key = document.path("approval_key").stringValue("");
                if (key.isBlank()) {
                    throw unavailable();
                }
                document = action(auth, messageId, "dispatch", key, revision(document));
            }
            return new Data<>(result(messageId, document, false));
        } catch (HttpClientErrorException.NotFound e) {
            throw new ApiException(404, "NOT_FOUND", "메일을 찾을 수 없습니다.");
        } catch (HttpClientErrorException e) {
            throw mailError(e);
        } catch (RestClientException e) {
            throw unavailable();
        } catch (ApiException e) {
            throw e.status() == 503 ? unavailable() : e;
        }
    }

    @PostMapping("/mail/v1/messages")
    Data<MailResult> send(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestBody MailSend request) {
        String auth = bearer(token);
        var draft = draft(request, key);
        String id;
        long revision;
        try {
            if ("RFQ".equals(request.kind())) {
                checkRfq(auth, request.rfq(), request.to().getFirst());
            } else {
                checkRecipient(auth, request.rfqNo(), request.to().getFirst());
            }
            JsonNode saved =
                    writes.post(
                                    auth,
                                    null,
                                    draft,
                                    (csrf, payload) -> vdf.createMail(auth, csrf, payload))
                            .getBody();
            id = documentId(saved);
            revision = revision(saved);
        } catch (HttpClientErrorException e) {
            throw mailError(e);
        } catch (RestClientException e) {
            throw unavailable();
        } catch (ApiException e) {
            throw e.status() == 503 ? unavailable() : e;
        }

        try {
            JsonNode approval = action(auth, id, "approve", key, revision);
            if (approval == null || !key.equals(approval.path("approval_key").stringValue(""))) {
                return new Data<>(unknown(id));
            }
            return new Data<>(result(id, action(auth, id, "dispatch", key, revision), true));
        } catch (VdfWrites.CsrfRejected e) {
            throw unavailable();
        } catch (HttpClientErrorException e) {
            ApiException error = mailError(e);
            if (error.status() != 503) {
                throw error;
            }
            return new Data<>(unknown(id));
        } catch (RestClientException e) {
            return new Data<>(unknown(id));
        } catch (ApiException e) {
            if (e.status() != 503) {
                throw e;
            }
            return new Data<>(unknown(id));
        }
    }

    private static Map<String, Object> draft(MailSend request, String key) {
        if (key == null
                || !key.matches("[0-9a-fA-F]{32}")
                || request.kind() == null
                || request.to() == null
                || request.to().size() != 1) {
            throw ApiException.validation();
        }
        String recipient = request.to().getFirst();
        if (recipient == null || !recipient.matches("[^\\s,<>@]+@[^\\s,<>@]+")) {
            throw ApiException.validation();
        }
        String kind =
                switch (request.kind()) {
                    case "RFQ", "REMINDER", "NEGOTIATION" -> request.kind();
                    case "REINQUIRY", "NOTICE" -> "INQUIRY";
                    default -> throw ApiException.validation();
                };
        var body = new LinkedHashMap<String, Object>();
        body.put("external_ref", key);
        body.put("kind", kind);
        body.put("subject", header(request.subject()));
        body.put("body", required(request.body()));
        body.put("recipient", recipient);
        body.put(
                "attachments",
                request.attachments() == null
                        ? List.of()
                        : request.attachments().stream().map(MailController::attachment).toList());
        if ("RFQ".equals(kind)) {
            MailRfq rfq = request.rfq();
            if (rfq == null || !"KRW".equals(rfq.currency()) || rfq.replyDeadline() == null) {
                throw ApiException.validation();
            }
            body.put("purchase_requisition", number(rfq.prNo(), 10));
            body.put("items", List.of(number(rfq.lineNo(), 5)));
            body.put("supplier", required(rfq.supplierCode()));
            body.put("contact_code", required(rfq.contactCode()));
            body.put("currency", rfq.currency());
            body.put("submission_deadline", rfq.replyDeadline().toInstant().toString());
        } else {
            body.put("request_for_quotation", number(request.rfqNo(), 10));
        }
        return body;
    }

    private static Map<String, String> attachment(MailAttachment file) {
        if (file == null
                || file.mimeType() == null
                || !file.mimeType().matches("[\\w.+-]+/[\\w.+-]+")) {
            throw ApiException.validation();
        }
        String content = required(file.contentBase64());
        try {
            if (Base64.getDecoder().decode(content).length > 4 * 1024 * 1024) {
                throw ApiException.validation();
            }
        } catch (IllegalArgumentException e) {
            throw ApiException.validation();
        }
        return Map.of(
                "filename",
                header(file.name()),
                "mime_type",
                file.mimeType(),
                "content_base64",
                content);
    }

    private void checkRfq(String auth, MailRfq rfq, String recipient) {
        var rows =
                vdf.read(
                        PURCHASE_REQUEST,
                        "A_PurchaseRequisitionItem",
                        auth,
                        equal("PurchaseRequisition", rfq.prNo()));
        var row =
                rows.stream()
                        .filter(item -> rfq.lineNo().equals(item.get("PurchaseRequisitionItem")))
                        .findFirst()
                        .orElseThrow(ApiException::validation);
        if (!"Approved".equals(VdfValues.text(row, "ProcurementStatus"))) {
            throw new ApiException(409, "ERP_NOT_READY", "구매요청이 최종 승인되지 않았습니다.");
        }
        if ("X".equals(row.get("IsDeleted"))) {
            throw ApiException.validation();
        }
        if (contacts(auth, rfq.supplierCode()).stream()
                .noneMatch(contact ->
                        rfq.contactCode().equals(contact.get("ContactCode"))
                                && recipient.equals(contact.get("EmailAddress")))) {
            throw badRecipient();
        }
    }

    private void checkRecipient(String auth, String rfqNo, String recipient) {
        var bidders =
                vdf.read(
                        "API_RFQ_PROCESS_SRV",
                        "A_RequestForQuotationBidder",
                        auth,
                        equal("RequestForQuotation", rfqNo));
        if (bidders.size() != 1) {
            throw ApiException.validation();
        }
        String supplier = VdfValues.text(bidders.getFirst(), "Supplier");
        if (contacts(auth, supplier).stream()
                .noneMatch(contact -> recipient.equals(contact.get("EmailAddress")))) {
            throw badRecipient();
        }
    }

    private List<Map<String, Object>> contacts(String auth, String supplier) {
        return vdf.read(PROCUREMENT, "A_SupplierContact", auth, equal("Supplier", supplier));
    }

    private JsonNode action(String auth, String id, String action, String key, long revision) {
        return writes.post(
                        auth,
                        null,
                        Map.of("approval_key", key, "revision", revision),
                        (csrf, payload) -> vdf.mailAction(id, action, auth, csrf, payload))
                .getBody();
    }

    private ApiException mailError(HttpClientErrorException e) {
        int status = e.getStatusCode().value();
        if (status == 401) {
            return ApiException.authRequired();
        }
        if (status == 403) {
            return new ApiException(403, "ERP_FORBIDDEN", "ERP 권한이 없습니다.");
        }
        String code;
        try {
            code = writes.error(e).path("code").stringValue("");
        } catch (ApiException malformed) {
            return unavailable();
        }
        return switch (code) {
            case "MAIL_REFERENCE_CONFLICT", "MAIL_APPROVAL_CONFLICT", "STALE_REVISION" ->
                    new ApiException(409, "IDEMPOTENCY_CONFLICT", "같은 요청 키로 다른 내용이 등록되어 있습니다.");
            case "MAIL_CLOSED" ->
                    new ApiException(422, "VALIDATION_FAILED", "닫힌 메일입니다.", List.of("MAIL_CLOSED"));
            case "RECIPIENT_NOT_ALLOWED" -> badRecipient();
            case "PR_NOT_APPROVED", "ERP_NOT_READY" ->
                    new ApiException(409, "ERP_NOT_READY", "구매요청이 최종 승인되지 않았습니다.");
            default ->
                    status == 400 || status == 413 || status == 422
                            ? ApiException.validation()
                            : unavailable();
        };
    }

    private static ApiException badRecipient() {
        return new ApiException(422, "RECIPIENT_NOT_ALLOWED", "ERP에 등록된 메일 수신자와 일치하지 않습니다.");
    }

    static ApiException unavailable() {
        return new ApiException(503, "MAIL_UNAVAILABLE", "메일 응답을 확인하지 못했습니다.");
    }

    private static String documentId(JsonNode document) {
        String id = document == null ? "" : document.path("id").asString("");
        if (!id.matches("[1-9][0-9]{0,17}")) {
            throw unavailable();
        }
        return id;
    }

    private static long revision(JsonNode document) {
        JsonNode revision = document.path("revision");
        if (!revision.isIntegralNumber()
                || !revision.canConvertToLong()
                || revision.longValue() <= 0) {
            throw unavailable();
        }
        return revision.longValue();
    }

    private static MailResult result(String id, JsonNode document, boolean sentRfq) {
        if (!id.equals(documentId(document))) {
            throw unavailable();
        }
        String status =
                switch (document.path("delivery_status").stringValue("")) {
                    case "accepted" -> "SENT";
                    case "pending", "not_sent" -> "QUEUED";
                    case "failed" -> "FAILED";
                    case "unknown" -> "UNKNOWN";
                    default -> throw unavailable();
                };
        String rfq =
                sentRfq && "SENT".equals(status)
                        ? document.path("request_for_quotation").stringValue(null)
                        : null;
        String sent =
                sentRfq || !"SENT".equals(status)
                        ? null
                        : document.path("sent_at").stringValue(null);
        return new MailResult(id, status, rfq, sent == null ? null : VdfValues.instant(sent));
    }

    private static void checkDocumentId(String id) {
        if (!id.matches("[1-9][0-9]{0,17}")) {
            throw ApiException.validation();
        }
    }

    private static MailResult unknown(String id) {
        return new MailResult(id, "UNKNOWN", null, null);
    }

    private static String number(String value, int width) {
        if (value == null || !value.matches("[0-9]{" + width + "}")) {
            throw ApiException.validation();
        }
        return value;
    }

    private static String header(String value) {
        if (required(value).indexOf('\r') >= 0 || value.indexOf('\n') >= 0) {
            throw ApiException.validation();
        }
        return value;
    }

    private static String required(String value) {
        if (value == null || value.isBlank()) {
            throw ApiException.validation();
        }
        return value;
    }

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

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record MailResult(String messageId, String status, String rfqNo, Instant sentAt) {}

    record Inbox(List<InboxMail> messages, String nextCursor) {}

    record InboxMail(
            String messageId, String from, String subject, Instant receivedAt, String inReplyTo) {}
}
