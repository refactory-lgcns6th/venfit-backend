package com.venfit.erp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.mail.Message;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@EnabledIfEnvironmentVariable(named = "DODAM_URL", matches = ".+")
class DodamLiveTests {

    private static final String DODAM = System.getenv("DODAM_URL");
    private static final String SITE = System.getenv().getOrDefault("DODAM_SITE_CODE", "IC");
    private static final String HELPER =
            System.getenv().getOrDefault("DODAM_TEST_HELPER_URL", "http://127.0.0.1:8289");
    private static final String MAILPIT =
            System.getenv().getOrDefault("DODAM_MAILPIT_URL", "http://127.0.0.1:8025");
    private static final String SMTP_HOST =
            System.getenv().getOrDefault("DODAM_SMTP_HOST", "127.0.0.1");
    private static final int SMTP_PORT =
            Integer.parseInt(System.getenv().getOrDefault("DODAM_SMTP_PORT", "1025"));
    private static final String OUR_MAIL =
            System.getenv().getOrDefault("DODAM_MAIL_ADDRESS", "procurement@dodam.example");

    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    @LocalServerPort int port;
    @Autowired ObjectMapper json;

    @DynamicPropertySource
    static void target(DynamicPropertyRegistry registry) {
        registry.add("venfit.erp.connector", () -> "DODAM");
        registry.add("venfit.erp.site-code", () -> SITE);
        registry.add("venfit.mail.address", () -> OUR_MAIL);
        registry.add("venfit.auth.issuer", () -> HELPER);
        registry.add("venfit.auth.jwks-uri", () -> HELPER + "/certs");
        registry.add("venfit.auth.expected-audience", () -> "erp-dodam");
        registry.add("spring.http.serviceclient.dodam.base-url", () -> DODAM);
        registry.add("spring.http.serviceclient.dodam-quote.base-url", () -> DODAM);
        registry.add("spring.http.serviceclient.mailpit.base-url", () -> MAILPIT);
        registry.add("spring.mail.host", () -> SMTP_HOST);
        registry.add("spring.mail.port", () -> SMTP_PORT);
    }

    @Test
    void verifiesFullDodamErpAndMailFlow() throws Exception {
        String reader = token("E0900");
        String requester = token("E1001&write=1");
        String buyer = token("E2001&write=1");

        // A-01 품목
        JsonNode singleItem = get("/erp/v1/items?code=CL-50", reader);
        assertEquals("SINGLE", singleItem.path("result").stringValue());
        assertEquals(
                "BX",
                singleItem.path("items").path(0).path("packageRule").path("unit").stringValue());
        assertEquals(
                "20.000",
                singleItem.path("items").path(0).path("packageRule").path("qty").stringValue());
        assertEquals(
                "MULTIPLE", get("/erp/v1/items?spec=50A", reader).path("result").stringValue());
        assertEquals(
                "NONE",
                get("/erp/v1/items?code=NO-SUCH-ITEM", reader).path("result").stringValue());

        // A-05 거래처
        JsonNode v100 = get("/erp/v1/suppliers/0000000001", reader);
        assertEquals("V100", v100.path("supplierCode").stringValue());
        assertTrue(v100.path("registered").booleanValue() && v100.path("tradable").booleanValue());
        assertFalse(v100.path("contactDirectorySupported").booleanValue());
        assertEquals(0, v100.path("contacts").size());
        assertEquals(v100, get("/erp/v1/suppliers?supplierCode=V100", reader));
        JsonNode blocked = get("/erp/v1/suppliers/0000000318", reader);
        assertEquals("PURCHASING_BLOCKED", blocked.path("restriction").stringValue());
        assertFalse(blocked.path("tradable").booleanValue());
        assertFalse(get("/erp/v1/suppliers/9999999999", reader).path("registered").booleanValue());

        // A-06 거래 실적
        JsonNode history =
                get(
                        "/erp/v1/suppliers/0000000306/transactions?itemCode=SAN-ALC70&from=2026-06-17&to=2026-06-17",
                        reader);
        assertEquals("FOUND", history.path("status").stringValue());
        assertEquals(7, history.path("records").path(0).path("leadTimeDays").intValue());
        assertEquals("50900.00", history.path("records").path(0).path("unitPrice").stringValue());
        JsonNode partial =
                get(
                        "/erp/v1/suppliers/0000000304/transactions?itemCode=MSK-3PLY&from=2026-06-10&to=2026-06-10",
                        reader);
        assertEquals("FOUND", partial.path("status").stringValue());
        assertTrue(partial.path("records").path(0).path("leadTimeDays").isMissingNode());
        assertEquals(
                "RESTRICTED",
                get("/erp/v1/suppliers/0000000318/transactions", reader)
                        .path("status")
                        .stringValue());
        assertEquals(
                "NONE",
                get("/erp/v1/suppliers/9999999999/transactions", reader)
                        .path("status")
                        .stringValue());

        // A-02 단위 불일치 사전 차단
        LocalDate due = LocalDate.now(ZoneOffset.UTC).plusDays(21);
        Map<String, Object> wrongUnitBody =
                Map.of(
                        "requester",
                        "E1001",
                        "lines",
                        List.of(
                                Map.of(
                                        "lineNo",
                                        "1",
                                        "itemCode",
                                        "CL-50",
                                        "itemName",
                                        "헤룰 클램프",
                                        "spec",
                                        "50A, SUS304",
                                        "qty",
                                        "2.000",
                                        "unit",
                                        "BX",
                                        "desiredDate",
                                        due.toString())));
        JsonNode wrongUnit =
                body(
                        post("/erp/v1/purchase-requests", requester, key(), wrongUnitBody),
                        422,
                        "A-02 단위 불일치");
        assertEquals("VALIDATION_FAILED", wrongUnit.path("error").path("code").stringValue());

        // A-04 -> A-02 -> A-03 -> 승인 -> A-03
        String prKey = key();
        assertFalse(
                get("/erp/v1/purchase-requests?requestKey=" + prKey, requester)
                        .path("found")
                        .booleanValue());
        Map<String, Object> prBody =
                Map.of(
                        "requester",
                        "E1001",
                        "lines",
                        List.of(
                                Map.of(
                                        "lineNo",
                                        "1",
                                        "itemCode",
                                        "CL-50",
                                        "itemName",
                                        "헤룰 클램프",
                                        "spec",
                                        "50A, SUS304",
                                        "qty",
                                        "2.000",
                                        "unit",
                                        "EA",
                                        "desiredDate",
                                        due.toString())));
        JsonNode created =
                body(post("/erp/v1/purchase-requests", requester, prKey, prBody), 201, "A-02 등록")
                        .path("data");
        String prNo = created.path("prNo").stringValue();
        assertFalse(prNo.isBlank());
        assertEquals("1", created.path("lines").path(0).path("lineNo").stringValue());
        assertEquals(
                created,
                body(post("/erp/v1/purchase-requests", requester, prKey, prBody), 200, "A-02 같은 키")
                        .path("data"));
        Map<String, Object> diffPrBody =
                Map.of(
                        "requester",
                        "E1001",
                        "lines",
                        List.of(
                                Map.of(
                                        "lineNo",
                                        "1",
                                        "itemCode",
                                        "CL-50",
                                        "itemName",
                                        "헤룰 클램프",
                                        "spec",
                                        "50A, SUS304",
                                        "qty",
                                        "3.000",
                                        "unit",
                                        "EA",
                                        "desiredDate",
                                        due.toString())));
        assertEquals(
                "IDEMPOTENCY_CONFLICT",
                body(
                                post("/erp/v1/purchase-requests", requester, prKey, diffPrBody),
                                409,
                                "A-02 다른 내용")
                        .path("error")
                        .path("code")
                        .stringValue());
        JsonNode found = get("/erp/v1/purchase-requests?requestKey=" + prKey, requester);
        assertTrue(found.path("found").booleanValue());
        assertEquals(prNo, found.path("prNo").stringValue());

        JsonNode beforeApprove = get("/erp/v1/purchase-requests/" + prNo, requester);
        assertEquals("submitted", beforeApprove.path("status").stringValue());
        assertEquals("E2001", beforeApprove.path("buyerEmpNo").stringValue());
        assertFalse(beforeApprove.path("erpCondition").path("ready").booleanValue());
        assertEquals(
                "NOT_APPROVED", beforeApprove.path("erpCondition").path("reason").stringValue());
        Instant updatedAt = Instant.parse(beforeApprove.path("updatedAt").stringValue());
        assertTrue(
                Duration.between(updatedAt, Instant.now()).abs().toMinutes() < 5,
                "A-03 updatedAt UTC 변환");

        body(send("GET", HELPER + "/approve?pr=" + prNo, null, null, null), 200, "도담 승인");
        JsonNode afterApprove = get("/erp/v1/purchase-requests/" + prNo, requester);
        assertEquals("approved", afterApprove.path("status").stringValue());
        assertTrue(afterApprove.path("erpCondition").path("ready").booleanValue());

        // A-07 견적 전송 -> A-09 접수 조회 -> A-07 수정 견적 -> A-09 재조회
        String q1Key = key();
        String q2Key = key();
        String today = LocalDate.now(ZoneOffset.UTC).toString();
        String validUntil = LocalDate.now(ZoneOffset.UTC).plusDays(30).toString();
        Map<String, Object> quoteBatch =
                Map.of(
                        "approvalRef",
                        key(),
                        "prNo",
                        prNo,
                        "quotes",
                        List.of(
                                Map.ofEntries(
                                        Map.entry("transferKey", q1Key),
                                        Map.entry("lineNo", "1"),
                                        Map.entry("supplierCode", "V100"),
                                        Map.entry("quotedOn", today),
                                        Map.entry("qty", "2.000"),
                                        Map.entry("uom", "EA"),
                                        Map.entry("finalAmount", "200000.00"),
                                        Map.entry("unitPrice", "100000.00"),
                                        Map.entry("leadTimeDays", 5),
                                        Map.entry("vendorQuoteNo", "VQ-100-1"),
                                        Map.entry("validUntil", validUntil)),
                                Map.ofEntries(
                                        Map.entry("transferKey", q2Key),
                                        Map.entry("lineNo", "1"),
                                        Map.entry("supplierCode", "V200"),
                                        Map.entry("quotedOn", today),
                                        Map.entry("qty", "2.000"),
                                        Map.entry("uom", "EA"),
                                        Map.entry("finalAmount", "210000.00"),
                                        Map.entry("unitPrice", "105000.00"),
                                        Map.entry("leadTimeDays", 7),
                                        Map.entry("vendorQuoteNo", "VQ-200-1"),
                                        Map.entry("validUntil", validUntil))));
        JsonNode sentQuotes =
                body(post("/erp/v1/quotations", buyer, key(), quoteBatch), 200, "A-07 전송")
                        .path("data")
                        .path("results");
        assertEquals("RECEIVED", sentQuotes.path(0).path("status").stringValue());
        assertEquals(1, sentQuotes.path(0).path("revision").intValue());
        assertEquals("RECEIVED", sentQuotes.path(1).path("status").stringValue());

        JsonNode checked =
                get(
                                "/erp/v1/submissions?siteCode="
                                        + SITE
                                        + "&transferKeys="
                                        + q1Key
                                        + ","
                                        + q2Key
                                        + ",missing-key",
                                reader)
                        .path("results");
        assertEquals("RECEIVED", checked.path(0).path("status").stringValue());
        assertEquals("1", checked.path(0).path("content").path("lineNo").stringValue());
        assertEquals("KRW", checked.path(0).path("content").path("currency").stringValue());
        assertEquals("EA", checked.path(0).path("content").path("uom").stringValue());
        assertEquals(
                "200000.00", checked.path(0).path("content").path("finalAmount").stringValue());
        assertTrue(checked.path(0).path("content").path("rfqNo").isMissingNode());
        assertTrue(checked.path(0).path("content").path("quotedOn").isMissingNode());
        assertEquals("NOT_FOUND", checked.path(2).path("status").stringValue());

        String revisedKey = key();
        Map<String, Object> revisedBatch =
                Map.of(
                        "approvalRef",
                        key(),
                        "prNo",
                        prNo,
                        "quotes",
                        List.of(
                                Map.ofEntries(
                                        Map.entry("transferKey", revisedKey),
                                        Map.entry("lineNo", "1"),
                                        Map.entry("supplierCode", "V100"),
                                        Map.entry("quotedOn", today),
                                        Map.entry("qty", "2.000"),
                                        Map.entry("uom", "EA"),
                                        Map.entry("finalAmount", "190000.00"),
                                        Map.entry("unitPrice", "95000.00"),
                                        Map.entry("leadTimeDays", 4),
                                        Map.entry("vendorQuoteNo", "VQ-100-2"),
                                        Map.entry("validUntil", validUntil),
                                        Map.entry(
                                                "previous",
                                                Map.of(
                                                        "transferKey",
                                                        q1Key,
                                                        "receiptNo",
                                                        sentQuotes
                                                                .path(0)
                                                                .path("receiptNo")
                                                                .stringValue(),
                                                        "revision",
                                                        1)))));
        JsonNode revisedResult =
                body(post("/erp/v1/quotations", buyer, key(), revisedBatch), 200, "A-07 수정 견적")
                        .path("data")
                        .path("results")
                        .path(0);
        assertEquals("RECEIVED", revisedResult.path("status").stringValue());
        assertEquals(2, revisedResult.path("revision").intValue());
        JsonNode revisedChecked =
                get("/erp/v1/submissions?siteCode=" + SITE + "&transferKeys=" + revisedKey, reader)
                        .path("results")
                        .path(0);
        assertEquals(2, revisedChecked.path("revision").intValue());
        assertEquals("190000.00", revisedChecked.path("content").path("finalAmount").stringValue());

        // A-10 발송 -> A-11 결과 -> 회신 주입 -> A-12 회신 목록 -> A-13 원문
        String beforeCursor =
                get("/mail/v1/mailboxes/purchase/messages", reader)
                        .path("nextCursor")
                        .stringValue(null);
        String mailKey = key();
        String subject = "도담 실연동 견적요청 " + mailKey.substring(0, 8);
        Map<String, Object> mailReq =
                Map.of(
                        "kind",
                        "RFQ",
                        "mailboxId",
                        "purchase",
                        "to",
                        List.of("sales@hangyeol.example"),
                        "subject",
                        subject,
                        "body",
                        "도담 견적요청 본문입니다.",
                        "attachments",
                        List.of());
        JsonNode mailSent =
                body(post("/mail/v1/messages", buyer, mailKey, mailReq), 200, "A-10 발송")
                        .path("data");
        assertEquals(mailKey, mailSent.path("messageId").stringValue());
        assertEquals("SENT", mailSent.path("status").stringValue());
        assertEquals(
                "SENT",
                body(post("/mail/v1/messages", buyer, mailKey, mailReq), 200, "A-10 같은 키")
                        .path("data")
                        .path("status")
                        .stringValue());
        Map<String, Object> diffMail =
                Map.of(
                        "kind",
                        "RFQ",
                        "mailboxId",
                        "purchase",
                        "to",
                        List.of("sales@hangyeol.example"),
                        "subject",
                        subject + " 변경",
                        "body",
                        "본문",
                        "attachments",
                        List.of());
        assertEquals(
                "IDEMPOTENCY_CONFLICT",
                body(post("/mail/v1/messages", buyer, mailKey, diffMail), 409, "A-10 충돌")
                        .path("error")
                        .path("code")
                        .stringValue());

        // 공백·RFC2047 모양 제목의 실제 Mailpit 멱등 확인
        for (String tricky :
                List.of("  앞뒤   공백  " + mailKey.substring(0, 6), "=?UTF-8?B?7ZWc6riA?=")) {
            String trickyKey = key();
            Map<String, Object> trickyReq =
                    Map.of(
                            "kind",
                            "RFQ",
                            "mailboxId",
                            "purchase",
                            "to",
                            List.of("sales@hangyeol.example"),
                            "subject",
                            tricky,
                            "body",
                            "본문",
                            "attachments",
                            List.of());
            assertEquals(
                    "SENT",
                    body(
                                    post("/mail/v1/messages", buyer, trickyKey, trickyReq),
                                    200,
                                    "A-10 특수 제목 1차")
                            .path("data")
                            .path("status")
                            .stringValue());
            assertEquals(
                    "SENT",
                    body(
                                    post("/mail/v1/messages", buyer, trickyKey, trickyReq),
                                    200,
                                    "A-10 특수 제목 2차")
                            .path("data")
                            .path("status")
                            .stringValue());
        }

        JsonNode mailStatus = get("/mail/v1/messages/" + mailKey, buyer);
        assertEquals("SENT", mailStatus.path("status").stringValue());
        assertFalse(mailStatus.path("sentAt").stringValue("").isBlank());
        assertEquals(
                "UNKNOWN", get("/mail/v1/messages/" + key(), buyer).path("status").stringValue());

        injectReply(
                "sales@hangyeol.example",
                "Re: " + subject,
                "<" + mailKey + "@mail.dodam.example>",
                "도담 회신 단가 95000원");
        JsonNode inbox = waitForReply(reader, beforeCursor, mailKey);
        JsonNode replyItem =
                inbox.path("messages")
                        .valueStream()
                        .filter(m -> mailKey.equals(m.path("inReplyTo").stringValue(null)))
                        .findFirst()
                        .orElseThrow();
        String replyId = replyItem.path("messageId").stringValue();
        assertEquals("sales@hangyeol.example", replyItem.path("from").stringValue());

        String nextCursor = inbox.path("nextCursor").stringValue();
        JsonNode emptyInbox =
                get("/mail/v1/mailboxes/purchase/messages?since=" + nextCursor, reader);
        assertEquals(0, emptyInbox.path("messages").size());
        assertEquals(nextCursor, emptyInbox.path("nextCursor").stringValue());

        var raw =
                http.send(
                        HttpRequest.newBuilder(
                                        URI.create(
                                                base() + "/mail/v1/messages/" + replyId + "/raw"))
                                .header("X-ERP-Access-Token", reader)
                                .GET()
                                .build(),
                        HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, raw.statusCode(), "A-13 회신 원문");
        assertEquals("message/rfc822", raw.headers().firstValue("Content-Type").orElse(""));
        var parsed =
                new MimeMessage(
                        Session.getInstance(new Properties()),
                        new ByteArrayInputStream(raw.body()));
        assertTrue(parsed.getSubject().contains(subject));

        // 발송 메일(받는 사람이 우리 메일함이 아닌 것)의 Mailpit ID로 원문 조회 시 404
        String outboundMpId =
                body(
                                send(
                                        "GET",
                                        MAILPIT
                                                + "/api/v1/search?query=message-id:"
                                                + mailKey
                                                + "@mail.dodam.example",
                                        null,
                                        null,
                                        null),
                                200,
                                "Mailpit 발송 메일 검색")
                        .path("messages")
                        .path(0)
                        .path("ID")
                        .stringValue();
        assertEquals(
                404,
                send(
                                "GET",
                                base() + "/mail/v1/messages/" + outboundMpId + "/raw",
                                reader,
                                null,
                                null)
                        .statusCode());

        // JWKS erp.write 검증: 쓰기 스코프 없는 토큰은 A-10 403 ERP_FORBIDDEN
        assertEquals(
                "ERP_FORBIDDEN",
                body(post("/mail/v1/messages", reader, key(), mailReq), 403, "A-10 erp.write 없음")
                        .path("error")
                        .path("code")
                        .stringValue());

        // preflight 배치 검증
        JsonNode preflight =
                body(
                                post(
                                        "/erp/v1/quotations/preflight",
                                        reader,
                                        null,
                                        Map.of(
                                                "prNo",
                                                prNo,
                                                "quotes",
                                                List.of(
                                                        Map.of(
                                                                "supplierCode",
                                                                "V100",
                                                                "lineNo",
                                                                "1")))),
                                200,
                                "도담 preflight")
                        .path("data")
                        .path("results");
        assertTrue(preflight.path(0).path("eligible").booleanValue());

        // A-14 완료 입고 조회
        JsonNode completed = get("/erp/v1/completed-receipts", reader).path("receipts");
        assertTrue(completed.isArray() && completed.size() > 0, "A-14 도담 완료 입고 1건 이상");
        assertTrue(
                completed
                        .path(0)
                        .path("completedOn")
                        .stringValue("")
                        .matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"));

        System.out.printf(
                "도담 실연동 검증 완료: PR=%s, 견적 rev2, 메일=%s, 회신=%s, A-14=%d건%n",
                prNo, mailKey, replyId, completed.size());
    }

    private JsonNode waitForReply(String reader, String cursor, String mailKey) throws Exception {
        String path =
                "/mail/v1/mailboxes/purchase/messages" + (cursor == null ? "" : "?since=" + cursor);
        for (int attempt = 0; attempt < 15; attempt++) {
            JsonNode inbox = get(path, reader);
            if (inbox.path("messages")
                    .valueStream()
                    .anyMatch(m -> mailKey.equals(m.path("inReplyTo").stringValue(null)))) {
                return inbox;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("Mailpit 회신 수신을 확인하지 못했습니다.");
    }

    private void injectReply(String from, String subject, String inReplyTo, String bodyText)
            throws Exception {
        var props = new Properties();
        props.put("mail.smtp.host", SMTP_HOST);
        props.put("mail.smtp.port", Integer.toString(SMTP_PORT));
        var session = Session.getInstance(props);
        var message = new MimeMessage(session);
        message.setFrom(new InternetAddress(from));
        message.setRecipient(Message.RecipientType.TO, new InternetAddress(OUR_MAIL));
        message.setSubject(subject, StandardCharsets.UTF_8.name());
        message.setHeader("In-Reply-To", inReplyTo);
        message.setText(bodyText, StandardCharsets.UTF_8.name());
        Transport.send(message);
    }

    private String token(String employee) throws Exception {
        return body(send("GET", HELPER + "/token?emp=" + employee, null, null, null), 200, "토큰 발급")
                .path("token")
                .stringValue();
    }

    private JsonNode get(String path, String token) throws Exception {
        return body(send("GET", base() + path, token, null, null), 200, path.split("\\?", 2)[0])
                .path("data");
    }

    private HttpResponse<String> post(String path, String token, String key, Object data)
            throws Exception {
        return send("POST", base() + path, token, key, data);
    }

    private HttpResponse<String> send(
            String method, String url, String token, String key, Object data)
            throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(45));
        if (token != null) {
            request.header("X-ERP-Access-Token", token);
        }
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        if (data != null) {
            request.header("Content-Type", "application/json");
        }
        return http.send(
                request.method(
                                method,
                                data == null
                                        ? HttpRequest.BodyPublishers.noBody()
                                        : HttpRequest.BodyPublishers.ofString(
                                                json.writeValueAsString(data)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode body(HttpResponse<String> response, int expected, String label) {
        assertEquals(expected, response.statusCode(), label + " -> " + response.body());
        return json.readTree(response.body());
    }

    private String base() {
        return "http://127.0.0.1:" + port;
    }

    private static String key() {
        return UUID.randomUUID().toString().replace("-", "");
    }
}
