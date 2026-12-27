package com.venfit.backend.rfq;

import jakarta.mail.MessagingException;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeUtility;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.util.HtmlUtils;

/** 받은 메일 원문에서 뽑은 글자와 첨부 목록. 읽을 수 없는 부분은 막힌 첨부로 남기고 계속한다. */
class MailText {

    private static final int MAX_DEPTH = 20;

    private final StringBuilder plain = new StringBuilder();
    private final StringBuilder html = new StringBuilder();
    private final List<Attachment> attachments = new ArrayList<>();
    private final Map<Integer, byte[]> files = new HashMap<>();
    private final boolean keepFiles;

    /** scanStatus: ALLOWED | BLOCKED | CHECKING */
    record Attachment(String name, String scanStatus, boolean allowed, String blockedReason) {}

    /** keepFiles가 false면 첨부 내용을 풀지 않는다. 글자만 필요할 때 쓴다. */
    MailText(byte[] raw, boolean keepFiles) {
        this.keepFiles = keepFiles;
        try {
            read(new MimeMessage((Session) null, new ByteArrayInputStream(raw)), 0);
        } catch (MessagingException e) {
            unreadable();
        }
    }

    String text() {
        return plain.toString().isBlank() ? strip(html.toString()) : plain.toString();
    }

    List<Attachment> attachments() {
        return attachments;
    }

    /** 허용된 첨부의 내용. 키는 attachments의 순서다. */
    Map<Integer, byte[]> files() {
        return files;
    }

    private void read(Part part, int depth) {
        try {
            if (part.isMimeType("multipart/*") && depth < MAX_DEPTH) {
                Multipart parts = (Multipart) part.getContent();
                for (int i = 0; i < parts.getCount(); i++) {
                    read(parts.getBodyPart(i), depth + 1);
                }
            } else if (part.getFileName() != null
                    || Part.ATTACHMENT.equalsIgnoreCase(part.getDisposition())
                    || !part.isMimeType("text/*")) {
                attach(part);
            } else {
                (part.isMimeType("text/html") ? html : plain).append(string(part)).append('\n');
            }
        } catch (MessagingException | IOException | RuntimeException e) {
            unreadable();
        }
    }

    // shortcut: 첨부 검사기가 없어 PDF로 시작하는 파일만 허용한다. 검사기가 생기면 CHECKING을 거쳐 그 결과를 쓴다.
    private void attach(Part part) throws MessagingException, IOException {
        String name =
                part.getFileName() == null ? "이름 없음" : MimeUtility.decodeText(part.getFileName());
        // 경로를 뺀 이름만 보여 준다.
        name =
                name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\')) + 1)
                        .replaceAll("\\p{Cntrl}", "")
                        .strip();
        if (name.matches("\\.*")) {
            name = "이름 없음";
        }
        boolean pdf =
                new String(part.getInputStream().readNBytes(5), StandardCharsets.US_ASCII)
                                .equals("%PDF-")
                        && (part.isMimeType("application/pdf")
                                || name.toLowerCase().endsWith(".pdf"));
        if (pdf && keepFiles) {
            files.put(attachments.size(), part.getInputStream().readAllBytes());
        }
        attachments.add(
                pdf
                        ? new Attachment(name, "ALLOWED", true, null)
                        : new Attachment(name, "BLOCKED", false, "PDF 파일만 사용할 수 있습니다."));
    }

    private void unreadable() {
        attachments.add(new Attachment("이름 없음", "BLOCKED", false, "읽을 수 없는 내용입니다."));
    }

    private static String string(Part part) throws MessagingException, IOException {
        try {
            return part.getContent().toString();
        } catch (UnsupportedEncodingException e) {
            return new String(part.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String strip(String html) {
        return HtmlUtils.htmlUnescape(
                        html.replaceAll("(?is)<!--.*?(-->|\\z)", "")
                                .replaceAll("(?is)<(script|style)\\b[^<>]*+>.*?(</\\1>|\\z)", "")
                                .replaceAll("(?i)<(br|/p|/div|/tr|/li)\\b[^<>]*+>", "\n")
                                .replaceAll("<[^<>]*+>", " "))
                .strip();
    }
}
