package com.venfit.erp.dodam;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.venfit.erp.ApiException;
import com.venfit.erp.Data;
import jakarta.activation.DataHandler;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.SendFailedException;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import jakarta.mail.util.ByteArrayDataSource;
import java.io.EOFException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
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
@ConditionalOnProperty(name = "venfit.erp.type", havingValue = "DODAM")
class DodamMailController {

    static final String MAIL_DOMAIN = "mail.dodam.example";
    private static final int PAGE_SIZE = 200;
    private static final Set<String> KINDS =
            Set.of("RFQ", "REMINDER", "REINQUIRY", "NEGOTIATION", "NOTICE");
    private static final Pattern OUR_MESSAGE_ID =
            Pattern.compile("<([0-9a-fA-F]{32})@mail\\.dodam\\.example>", Pattern.CASE_INSENSITIVE);

    /** 본문과 첨부의 해시. 같은 요청 키로 다른 내용이 왔는지 본다. */
    private static final String CONTENT_DIGEST = "X-Venfit-Content-Digest";

    private static final String UTF8 = StandardCharsets.UTF_8.name();

    private final JavaMailSender mailSender;
    private final MailpitApi mailpit;
    private final DodamApi dodam;
    private final DodamConfig config;
    // shortcut: 프로세스 안의 잠금만 쓴다, 어댑터를 2대 이상 띄우면 분산 잠금(Valkey)으로 바꾼다
    private final Object[] keyLocks = new Object[64];

    DodamMailController(
            JavaMailSender mailSender, MailpitApi mailpit, DodamApi dodam, DodamConfig config) {
        this.mailSender = mailSender;
        this.mailpit = mailpit;
        this.dodam = dodam;
        this.config = config;
        for (int i = 0; i < keyLocks.length; i++) {
            keyLocks[i] = new Object();
        }
    }

    @PostMapping("/mail/v1/messages")
    Data<MailResult> send(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestBody MailSend request) {
        requireValid(token);
        Prepared mail = validateSend(request, key);
        String bareId = key + "@" + MAIL_DOMAIN;
        synchronized (lockFor(key)) {
            JsonNode existing = findByMessageId(bareId);
            if (existing != null) {
                if (!matchesExisting(existing, mail)) {
                    throw new ApiException(
                            409, "IDEMPOTENCY_CONFLICT", "같은 요청 키로 다른 내용이 등록되어 있습니다.");
                }
                return new Data<>(new MailResult(key, "SENT", null, null));
            }
            MimeMessage mime;
            try {
                mime = buildMime(mail, "<" + bareId + ">");
            } catch (AddressException e) {
                throw ApiException.validation();
            } catch (MessagingException e) {
                return new Data<>(new MailResult(key, "FAILED", null, null)); // 아직 보내지 않았다
            }
            try {
                mailSender.send(mime);
                return new Data<>(new MailResult(key, "SENT", null, null));
            } catch (MailException e) {
                return new Data<>(new MailResult(key, classifySmtpFailure(e), null, null));
            }
        }
    }

    @GetMapping("/mail/v1/messages/{messageId}")
    Data<MailResult> status(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @PathVariable String messageId) {
        requireValid(token);
        if (!messageId.matches("[0-9a-fA-F]{32}")) {
            throw ApiException.validation();
        }
        JsonNode found = findByMessageId(messageId + "@" + MAIL_DOMAIN);
        if (found == null) {
            return new Data<>(new MailResult(messageId, "UNKNOWN", null, null));
        }
        Instant sentAt = parseMailInstant(found.path("Created"));
        return new Data<>(new MailResult(messageId, "SENT", null, sentAt));
    }

    @GetMapping("/mail/v1/mailboxes/{mailboxId}/messages")
    Data<Inbox> inbox(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @RequestParam(required = false) String since) {
        requireValid(token);
        if (since != null && !since.matches("[A-Za-z0-9_-]{1,64}")) {
            throw ApiException.validation();
        }
        List<JsonNode> allOldestFirst = readAllOldestFirst();
        var ours = allOldestFirst.stream().filter(this::isAddressedToUs).toList();
        List<JsonNode> slice = ours;
        if (since != null) {
            int idx = -1;
            for (int i = 0; i < ours.size(); i++) {
                if (since.equals(ours.get(i).path("ID").stringValue(""))) {
                    idx = i;
                    break;
                }
            }
            if (idx >= 0) {
                slice = ours.subList(idx + 1, ours.size());
            }
        }
        var messages = new ArrayList<InboxMail>(slice.size());
        String lastCursor = since;
        for (JsonNode row : slice) {
            String id = row.path("ID").stringValue("");
            if (id.isBlank()) {
                continue;
            }
            lastCursor = id;
            JsonNode headers = readHeadersOrNull(id);
            if (headers == null) {
                continue;
            }
            Instant receivedAt = parseMailInstant(row.path("Created"));
            String from = resolveSender(row, headers);
            String subject =
                    row.path("Subject").isString() ? row.path("Subject").stringValue() : "";
            messages.add(new InboxMail(id, from, subject, receivedAt, resolveInReplyTo(headers)));
        }
        return new Data<>(new Inbox(messages, lastCursor));
    }

    @GetMapping(value = "/mail/v1/messages/{messageId}/raw", produces = "message/rfc822")
    ResponseEntity<byte[]> raw(
            @RequestHeader(value = "X-ERP-Access-Token", required = false) String token,
            @PathVariable String messageId) {
        requireValid(token);
        if (!messageId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw ApiException.validation();
        }
        if ("latest".equalsIgnoreCase(messageId)) {
            throw notFound();
        }
        try {
            JsonNode meta = mailpit.message(messageId);
            if (meta == null || !isAddressedToUs(meta)) {
                throw notFound();
            }
            byte[] raw = mailpit.raw(messageId);
            if (raw == null) {
                throw unavailable();
            }
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType("message/rfc822"))
                    .body(raw);
        } catch (HttpClientErrorException.NotFound e) {
            throw notFound();
        } catch (RestClientException e) {
            throw unavailable();
        }
    }

    /** Mailpit은 토큰을 보지 않으므로 도담 gateway에 가벼운 조회를 보내 토큰이 유효한지 확인한다. 401·403은 그대로 올라간다. */
    private void requireValid(String token) {
        try {
            dodam.listApprovalRequests(
                    config.siteCode(), DodamValues.bearer(token), "venfit-token-check");
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            throw e;
        } catch (RestClientException e) {
            throw unavailable();
        }
    }

    private JsonNode findByMessageId(String bareId) {
        String query = "message-id:" + bareId;
        int start = 0;
        try {
            while (true) {
                JsonNode page = mailpit.search(query, start, PAGE_SIZE);
                if (page == null || !page.path("messages").isArray()) {
                    throw unavailable();
                }
                JsonNode messages = page.path("messages");
                for (JsonNode row : messages) {
                    if (bareId.equalsIgnoreCase(
                            stripAngles(row.path("MessageID").stringValue("")))) {
                        return row;
                    }
                }
                int count = messages.size();
                long total = page.path("messages_count").asLong(count);
                start += count;
                if (count < PAGE_SIZE || start >= total) {
                    return null;
                }
            }
        } catch (RestClientException e) {
            throw unavailable();
        }
    }

    private List<JsonNode> readAllOldestFirst() {
        var newestFirst = new ArrayList<JsonNode>();
        int start = 0;
        try {
            while (true) {
                JsonNode page = mailpit.messages(start, PAGE_SIZE);
                if (page == null || !page.path("messages").isArray()) {
                    throw unavailable();
                }
                JsonNode messages = page.path("messages");
                for (JsonNode row : messages) {
                    newestFirst.add(row);
                }
                int count = messages.size();
                long total = page.path("total").asLong(count);
                start += count;
                if (count < PAGE_SIZE || start >= total) {
                    break;
                }
            }
        } catch (RestClientException e) {
            throw unavailable();
        }
        return newestFirst.reversed();
    }

    /**
     * 그사이 지워진 메일만 null이다. Mailpit은 저장소를 못 읽을 때도 404를 주므로 목록에서도 없어졌는지 본다. 나머지 실패는 멈춰야 커서가 회신을 건너뛰지
     * 않는다(OPS-02).
     */
    private JsonNode readHeadersOrNull(String id) {
        JsonNode headers;
        try {
            headers = mailpit.headers(id);
        } catch (HttpClientErrorException.NotFound e) {
            if (readAllOldestFirst().stream()
                    .anyMatch(row -> id.equals(row.path("ID").stringValue("")))) {
                throw unavailable();
            }
            return null;
        } catch (RestClientException e) {
            throw unavailable();
        }
        if (headers == null || !headers.isObject()) {
            throw unavailable();
        }
        return headers;
    }

    private static String resolveSender(JsonNode row, JsonNode headers) {
        String address = row.path("From").path("Address").stringValue("");
        if (!address.isBlank()) {
            return address;
        }
        var rawFrom = headerValues(headers, "From");
        return rawFrom.isEmpty() ? "" : rawFrom.getFirst();
    }

    private static String resolveInReplyTo(JsonNode headers) {
        var candidates = new ArrayList<String>();
        for (String value : headerValues(headers, "In-Reply-To")) {
            candidates.addAll(extractKeys(value));
        }
        var refs = new ArrayList<String>();
        for (String value : headerValues(headers, "References")) {
            refs.addAll(extractKeys(value));
        }
        candidates.addAll(refs.reversed());
        return candidates.isEmpty() ? null : candidates.getFirst();
    }

    private static List<String> headerValues(JsonNode headers, String name) {
        var out = new ArrayList<String>();
        for (var entry : headers.properties()) {
            if (name.equalsIgnoreCase(entry.getKey())) {
                JsonNode value = entry.getValue();
                if (value.isArray()) {
                    for (JsonNode item : value) {
                        if (item.isString()) {
                            out.add(item.stringValue());
                        }
                    }
                } else if (value.isString()) {
                    out.add(value.stringValue());
                }
            }
        }
        return out;
    }

    private static List<String> extractKeys(String header) {
        var keys = new ArrayList<String>();
        var matcher = OUR_MESSAGE_ID.matcher(header);
        while (matcher.find()) {
            keys.add(matcher.group(1));
        }
        return keys;
    }

    private boolean isAddressedToUs(JsonNode message) {
        JsonNode to = message.path("To");
        if (!to.isArray()) {
            return false;
        }
        for (JsonNode entry : to) {
            if (config.mailAddress().equalsIgnoreCase(entry.path("Address").stringValue(""))) {
                return true;
            }
        }
        return false;
    }

    private boolean matchesExisting(JsonNode existing, Prepared mail) {
        JsonNode to = existing.path("To");
        if (!to.isArray() || to.size() != 1) {
            return false;
        }
        String existingTo = to.get(0).path("Address").stringValue("");
        String existingSubject =
                existing.path("Subject").isString()
                        ? normalizeSubject(existing.path("Subject").stringValue())
                        : "";
        if (!mail.recipient().equalsIgnoreCase(existingTo)
                || !mail.subject().equals(existingSubject)) {
            return false;
        }
        JsonNode headers = readHeadersOrNull(existing.path("ID").stringValue(""));
        if (headers == null) {
            throw unavailable();
        }
        return headerValues(headers, CONTENT_DIGEST).contains(digest(mail));
    }

    private static String digest(Prepared mail) {
        try {
            var sha = MessageDigest.getInstance("SHA-256");
            update(sha, mail.body().getBytes(StandardCharsets.UTF_8));
            for (PreparedAttachment file : mail.attachments()) {
                update(sha, file.name().getBytes(StandardCharsets.UTF_8));
                update(sha, file.mimeType().getBytes(StandardCharsets.UTF_8));
                update(sha, file.content());
            }
            return HexFormat.of().formatHex(sha.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 길이를 앞에 붙여 본문과 첨부의 경계가 달라도 같은 해시가 되지 않게 한다. */
    private static void update(MessageDigest sha, byte[] part) {
        sha.update(ByteBuffer.allocate(4).putInt(part.length).array());
        sha.update(part);
    }

    private MimeMessage buildMime(Prepared mail, String messageIdHeader) throws MessagingException {
        var session = mailSender.createMimeMessage().getSession();
        var message =
                new MimeMessage(session) {
                    @Override
                    protected void updateMessageID() throws MessagingException {
                        setHeader("Message-ID", messageIdHeader);
                    }
                };
        message.setFrom(new InternetAddress(config.mailAddress(), true));
        message.setRecipient(Message.RecipientType.TO, new InternetAddress(mail.recipient(), true));
        message.setHeader(CONTENT_DIGEST, digest(mail));
        if (mail.subject().contains("=?")) {
            // RFC 2047 모양의 문자열이 메일 서버에서 디코딩돼 제목이 바뀌지 않게 직접 Base64로 감싼다.
            message.setHeader("Subject", encodeRfc2047(mail.subject()));
        } else {
            message.setSubject(mail.subject(), UTF8);
        }
        if (mail.attachments().isEmpty()) {
            message.setText(mail.body(), UTF8);
        } else {
            var parts = new MimeMultipart();
            var textPart = new MimeBodyPart();
            textPart.setText(mail.body(), UTF8);
            parts.addBodyPart(textPart);
            for (PreparedAttachment file : mail.attachments()) {
                var part = new MimeBodyPart();
                part.setDataHandler(
                        new DataHandler(new ByteArrayDataSource(file.content(), file.mimeType())));
                part.setDisposition(MimeBodyPart.ATTACHMENT);
                part.setFileName(file.name());
                parts.addBodyPart(part);
            }
            message.setContent(parts);
        }
        message.saveChanges();
        return message;
    }

    /** 나갔을 리 없거나 서버가 거절한 것만 FAILED다. */
    private static String classifySmtpFailure(MailException error) {
        // 접속·인사 단계의 실패다. 이때만 Spring이 같은 예외를 cause와 failedMessages에 함께 넣는다.
        if (error instanceof MailAuthenticationException
                || error instanceof MailSendException connect
                        && connect.getCause() != null
                        && connect.getFailedMessages().containsValue(connect.getCause())) {
            return "FAILED";
        }
        var queue = new ArrayDeque<Throwable>();
        var seen = new IdentityHashMap<Throwable, Boolean>();
        queue.add(error);
        boolean explicitReject = false;
        while (!queue.isEmpty()) {
            Throwable current = queue.poll();
            if (current == null || seen.put(current, Boolean.TRUE) != null) {
                continue;
            }
            if (current instanceof SocketTimeoutException
                    || current instanceof EOFException
                    || current instanceof SocketException) {
                return "UNKNOWN";
            }
            int returnCode = smtpReturnCode(current);
            if (returnCode >= 400 && returnCode <= 599) {
                explicitReject = true;
            }
            if (current instanceof MailSendException mse) {
                for (Exception nested : mse.getMessageExceptions()) {
                    queue.add(nested);
                }
            }
            if (current instanceof MessagingException me && me.getNextException() != null) {
                queue.add(me.getNextException());
            }
            if (current.getCause() != null) {
                queue.add(current.getCause());
            }
        }
        return explicitReject ? "FAILED" : "UNKNOWN";
    }

    private static int smtpReturnCode(Throwable error) {
        if (!(error instanceof SendFailedException)) {
            return -1;
        }
        try {
            Object rc = error.getClass().getMethod("getReturnCode").invoke(error);
            return rc instanceof Integer code ? code : -1;
        } catch (ReflectiveOperationException e) {
            return -1;
        }
    }

    private Instant parseMailInstant(JsonNode value) {
        if (value == null || !value.isString() || value.stringValue().isBlank()) {
            throw unavailable();
        }
        try {
            return DodamValues.instant(value.stringValue(), config.timeZone());
        } catch (ApiException e) {
            throw unavailable();
        }
    }

    private Object lockFor(String key) {
        return keyLocks[Math.floorMod(key.toLowerCase(Locale.ROOT).hashCode(), keyLocks.length)];
    }

    private static Prepared validateSend(MailSend request, String key) {
        if (key == null
                || !key.matches("[0-9a-fA-F]{32}")
                || request.kind() == null
                || !KINDS.contains(request.kind())
                || request.to() == null
                || request.to().size() != 1) {
            throw ApiException.validation();
        }
        String recipient = request.to().getFirst();
        if (recipient == null || !recipient.matches(DodamConfig.EMAIL_PATTERN)) {
            throw ApiException.validation();
        }
        String subject = normalizeSubject(header(request.subject()));
        String body = required(request.body());
        List<PreparedAttachment> attachments =
                request.attachments() == null
                        ? List.of()
                        : request.attachments().stream()
                                .map(DodamMailController::validateAttachment)
                                .toList();
        return new Prepared(recipient, subject, body, attachments);
    }

    private static String normalizeSubject(String value) {
        return value.trim().replaceAll("\\s+", " ");
    }

    private static String encodeRfc2047(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        var words = new ArrayList<String>();
        for (int i = 0; i < bytes.length; ) {
            int end = Math.min(i + 42, bytes.length);
            while (end < bytes.length && (bytes[end] & 0xC0) == 0x80) {
                end--;
            }
            words.add(
                    "=?UTF-8?B?"
                            + Base64.getEncoder().encodeToString(Arrays.copyOfRange(bytes, i, end))
                            + "?=");
            i = end;
        }
        return String.join("\r\n ", words);
    }

    private static PreparedAttachment validateAttachment(MailAttachment file) {
        if (file == null
                || file.mimeType() == null
                || !file.mimeType().matches("[\\w.+-]+/[\\w.+-]+")) {
            throw ApiException.validation();
        }
        String content = required(file.contentBase64());
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(content);
        } catch (IllegalArgumentException e) {
            throw ApiException.validation();
        }
        if (bytes.length > 4 * 1024 * 1024) {
            throw ApiException.validation();
        }
        return new PreparedAttachment(header(file.name()), file.mimeType(), bytes);
    }

    private static String stripAngles(String id) {
        String trimmed = id.trim();
        if (trimmed.startsWith("<") && trimmed.endsWith(">") && trimmed.length() >= 2) {
            return trimmed.substring(1, trimmed.length() - 1);
        }
        return trimmed;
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

    private static ApiException notFound() {
        return new ApiException(404, "NOT_FOUND", "메일을 찾을 수 없습니다.");
    }

    private static ApiException unavailable() {
        return new ApiException(503, "MAIL_UNAVAILABLE", "메일 응답을 확인하지 못했습니다.");
    }

    record MailSend(
            String kind,
            String mailboxId,
            List<String> to,
            String subject,
            String body,
            List<MailAttachment> attachments,
            Object rfq,
            String rfqNo) {}

    record MailAttachment(String name, String mimeType, String contentBase64) {}

    record Prepared(
            String recipient, String subject, String body, List<PreparedAttachment> attachments) {}

    record PreparedAttachment(String name, String mimeType, byte[] content) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record MailResult(String messageId, String status, String rfqNo, Instant sentAt) {}

    record Inbox(List<InboxMail> messages, String nextCursor) {}

    record InboxMail(
            String messageId, String from, String subject, Instant receivedAt, String inReplyTo) {}
}
