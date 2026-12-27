package com.venfit.erp.connector.vdf;

import jakarta.activation.DataHandler;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import jakarta.mail.util.ByteArrayDataSource;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Date;
import java.util.Properties;
import tools.jackson.databind.JsonNode;

final class InboundMime {

    private static final String UTF8 = StandardCharsets.UTF_8.name();
    private static final Session SESSION = Session.getInstance(new Properties());

    private InboundMime() {}

    static byte[] render(JsonNode source) {
        try {
            var message = new MimeMessage(SESSION);
            String sender = header(VdfMailConnector.field(source, "sender"));
            String senderName = source.path("sender_name").stringValue(null);
            var from = new InternetAddress(sender, true);
            from.validate();
            if (senderName != null) {
                from.setPersonal(header(senderName), UTF8);
            }
            message.setFrom(from);
            message.setSubject(header(VdfMailConnector.field(source, "subject")), UTF8);
            message.setSentDate(
                    Date.from(VdfValues.instant(VdfMailConnector.field(source, "received_at"))));
            copyHeader(message, source, "in_reply_to", "In-Reply-To");
            copyHeader(message, source, "references", "References");
            String body = VdfMailConnector.field(source, "body");
            JsonNode files = source.path("attachments");
            if (files.isEmpty()) {
                message.setText(body, UTF8);
            } else {
                var parts = new MimeMultipart();
                var text = new MimeBodyPart();
                text.setText(body, UTF8);
                parts.addBodyPart(text);
                for (JsonNode file : files) {
                    parts.addBodyPart(attachment(file));
                }
                message.setContent(parts);
            }
            message.saveChanges();
            message.removeHeader("Message-ID"); // saveChanges가 만든 값
            copyHeader(message, source, "message_id", "Message-ID");
            var bytes = new ByteArrayOutputStream();
            message.writeTo(bytes);
            return bytes.toByteArray();
        } catch (MessagingException | IOException | IllegalArgumentException e) {
            throw VdfMailConnector.unavailable();
        }
    }

    private static MimeBodyPart attachment(JsonNode file) throws MessagingException, IOException {
        // VDF의 옛 메일은 첨부 이름만 있고 형식과 내용이 없다. 빈 첨부로 넘겨 회신 수집이 멈추지 않게 한다.
        String mime = header(file.path("mime_type").stringValue("application/octet-stream"));
        if (!mime.matches("[\\w.+-]+/[\\w.+-]+")) {
            throw VdfMailConnector.unavailable();
        }
        byte[] content = Base64.getDecoder().decode(file.path("content_base64").stringValue(""));
        var part = new MimeBodyPart();
        part.setDataHandler(new DataHandler(new ByteArrayDataSource(content, mime)));
        part.setDisposition(MimeBodyPart.ATTACHMENT);
        part.setFileName(header(VdfMailConnector.field(file, "filename")));
        return part;
    }

    private static void copyHeader(MimeMessage message, JsonNode source, String field, String name)
            throws MessagingException {
        String value = source.path(field).stringValue(null);
        if (value != null) {
            message.setHeader(name, header(value));
        }
    }

    private static String header(String value) {
        return value.replaceAll("[\\r\\n]+", " ");
    }
}
