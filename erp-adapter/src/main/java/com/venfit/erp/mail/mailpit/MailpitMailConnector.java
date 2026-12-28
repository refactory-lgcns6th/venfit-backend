package com.venfit.erp.mail.mailpit;

import static com.venfit.erp.port.ContractValues.header;
import static com.venfit.erp.port.ContractValues.required;

import com.venfit.erp.ApiException;
import com.venfit.erp.port.ErpModels.Inbox;
import com.venfit.erp.port.ErpModels.InboxMail;
import com.venfit.erp.port.ErpModels.MailAttachment;
import com.venfit.erp.port.ErpModels.MailResult;
import com.venfit.erp.port.ErpModels.MailSend;
import com.venfit.erp.port.MailConnector;
import com.venfit.erp.port.MailTokenAuthorizer;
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
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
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
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;

@Component
@ConditionalOnExpression(
        "'MAILPIT'.equals('${venfit.mail.connector:}') || ('${venfit.mail.connector:}'.isEmpty() && 'DODAM'.equals('${venfit.erp.connector:}'))")
class MailpitMailConnector implements MailConnector {

    static final String MAIL_DOMAIN = "mail.dodam.example";
    private static final int PAGE_SIZE = 200;
    private static final Set<String> KINDS =
            Set.of("RFQ", "REMINDER", "REINQUIRY", "NEGOTIATION", "NOTICE");
    private static final Pattern OUR_MESSAGE_ID =
            Pattern.compile("<([0-9a-fA-F]{32})@mail\\.dodam\\.example>", Pattern.CASE_INSENSITIVE);

    /** 종류, 본문, 첨부의 해시. 같은 요청 키로 다른 내용이 왔는지 본다. */
    private static final String CONTENT_DIGEST = "X-Venfit-Content-Digest";

    private static final String UTF8 = StandardCharsets.UTF_8.name();

    private final JavaMailSender mailSender;
    private final MailpitApi mailpit;
    private final MailpitConfig config;
    private final MailTokenAuthorizer authorizer;
    // shortcut: 프로세스 안의 잠금만 쓴다, 어댑터를 2대 이상 띄우면 분산 잠금(Valkey)으로 바꾼다
    private final Object[] keyLocks = new Object[64];

    MailpitMailConnector(
            JavaMailSender mailSender,
            MailpitApi mailpit,
            MailpitConfig config,
            ObjectProvider<MailTokenAuthorizer> authorizer) {
        this.mailSender = mailSender;
        this.mailpit = mailpit;
        this.config = config;
        this.authorizer = authorizer.getIfAvailable();
        Assert.state(
                this.authorizer != null,
                "MAIL_CONNECTOR=MAILPIT을 도담이 아닌 ERP와 쓰려면 ERP_TOKEN_ISSUER가 필요합니다.");
        for (int i = 0; i < keyLocks.length; i++) {
            keyLocks[i] = new Object();
        }
    }

    @Override
    public String id() {
        return "MAILPIT";
    }

    @Override
    public MailResult send(String token, String key, MailSend request) {
        authorizer.verify(token, true);
        Prepared mail = validateSend(request);
        String bareId = key + "@" + MAIL_DOMAIN;
        synchronized (lockFor(key)) {
            JsonNode existing = findByMessageId(bareId);
            if (existing != null) {
                if (!matchesExisting(existing, mail)) {
                    throw new ApiException(
                            409, "IDEMPOTENCY_CONFLICT", "같은 요청 키로 다른 내용이 등록되어 있습니다.");
                }
                return new MailResult(key, "SENT", null, null, null);
            }
            MimeMessage mime;
            try {
                mime = buildMime(mail, "<" + bareId + ">");
            } catch (AddressException e) {
                throw ApiException.validation();
            } catch (MessagingException e) {
                return new MailResult(key, "FAILED", null, null, null); // 아직 보내지 않았다
            }
            try {
                mailSender.send(mime);
                return new MailResult(key, "SENT", null, null, null);
            } catch (MailException e) {
                return new MailResult(key, classifySmtpFailure(e), null, null, null);
            }
        }
    }

    @Override
    public MailResult status(String token, String messageId) {
        authorizer.verify(token, false);
        if (!messageId.matches("[0-9a-fA-F]{32}")) {
            throw ApiException.validation();
        }
        JsonNode found = findByMessageId(messageId + "@" + MAIL_DOMAIN);
        if (found == null) {
            return new MailResult(messageId, "UNKNOWN", null, null, null);
        }
        Instant sentAt = parseMailInstant(found.path("Created"));
        return new MailResult(messageId, "SENT", null, sentAt, null);
    }

    @Override
    public Inbox inbox(String token, String mailboxId, String since) {
        authorizer.verify(token, false);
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
        return new Inbox(messages, lastCursor);
    }

    @Override
    public byte[] raw(String token, String messageId) {
        authorizer.verify(token, false);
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
            return raw;
        } catch (HttpClientErrorException.NotFound e) {
            throw notFound();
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
            update(sha, mail.kind().getBytes(StandardCharsets.UTF_8));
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
        String iso = value.stringValue().replace(' ', 'T');
        try {
            if (iso.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9:.]+")) {
                return LocalDateTime.parse(iso).atZone(config.timeZone()).toInstant();
            }
            return OffsetDateTime.parse(iso).toInstant();
        } catch (DateTimeException e) {
            throw unavailable();
        }
    }

    private Object lockFor(String key) {
        return keyLocks[Math.floorMod(key.toLowerCase(Locale.ROOT).hashCode(), keyLocks.length)];
    }

    private static Prepared validateSend(MailSend request) {
        if (request.kind() == null
                || !KINDS.contains(request.kind())
                || request.to() == null
                || request.to().size() != 1) {
            throw ApiException.validation();
        }
        String recipient = request.to().getFirst();
        if (recipient == null || !recipient.matches(MailpitConfig.EMAIL_PATTERN)) {
            throw ApiException.validation();
        }
        String subject = normalizeSubject(header(request.subject()));
        String body = required(request.body());
        List<PreparedAttachment> attachments =
                request.attachments() == null
                        ? List.of()
                        : request.attachments().stream()
                                .map(MailpitMailConnector::validateAttachment)
                                .toList();
        return new Prepared(request.kind(), recipient, subject, body, attachments);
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

    private static ApiException notFound() {
        return new ApiException(404, "NOT_FOUND", "메일을 찾을 수 없습니다.");
    }

    private static ApiException unavailable() {
        return new ApiException(503, "MAIL_UNAVAILABLE", "메일 응답을 확인하지 못했습니다.");
    }

    private record Prepared(
            String kind,
            String recipient,
            String subject,
            String body,
            List<PreparedAttachment> attachments) {}

    private record PreparedAttachment(String name, String mimeType, byte[] content) {}
}
