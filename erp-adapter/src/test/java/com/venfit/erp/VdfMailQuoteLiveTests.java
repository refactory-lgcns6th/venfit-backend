package com.venfit.erp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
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
@EnabledIfEnvironmentVariable(named = "VDF_URL", matches = ".+")
class VdfMailQuoteLiveTests {

    private static final String VDF = System.getenv("VDF_URL");
    private static final String HELPER =
            System.getenv().getOrDefault("VDF_TEST_HELPER_URL", "http://127.0.0.1:8189");
    private static final String MAILPIT =
            System.getenv().getOrDefault("VDF_MAILPIT_URL", "http://127.0.0.1:8025");
    private static final String MAIL = "/mail/v1/messages";
    private static final String INBOX = "/mail/v1/mailboxes/purchase/messages";
    private static final String QUOTES = "/erp/v1/quotations";
    private static final List<String> EXAMPLES =
            List.of(
                    "A-10_발송.json",
                    "A-11_발송결과.json",
                    "A-12_회신목록.json",
                    "A-13_회신원문.json",
                    "A-07_견적전송.json",
                    "A-09_견적접수.json");
    private static final List<Vendor> VENDORS =
            List.of(
                    new Vendor("V14", "98000.00", "196000.00", 10),
                    new Vendor("V01", "104000.00", "208000.00", 14),
                    new Vendor("V16", "101000.00", "202000.00", 12));

    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    @LocalServerPort int port;
    @Autowired ObjectMapper json;

    @DynamicPropertySource
    static void target(DynamicPropertyRegistry registry) {
        registry.add("spring.http.serviceclient.vdf.base-url", () -> VDF);
        registry.add("spring.http.serviceclient.vdf-quote.base-url", () -> VDF);
    }

    @Test
    void sendsOneMailAndOneQuotationPerVendorAndKeepsRepliesLinked() throws Exception {
        Path fixtures =
                Path.of(
                        java.util.Objects.requireNonNull(
                                System.getenv("VDF_TEST_FIXTURE_DIR"), "VDF_TEST_FIXTURE_DIR 필요"));
        for (Vendor vendor : VENDORS) {
            assertTrue(Files.isRegularFile(fixture(fixtures, vendor)), "VDF 시험 회신 파일 존재");
        }
        String exampleDir = System.getenv("VDF_EXAMPLE_DIR");
        if (exampleDir != null) {
            for (String filename : EXAMPLES) {
                assertFalse(Files.exists(Path.of(exampleDir).resolve(filename)), "예시 응답 새 파일 경로");
            }
        }
        String requester = token("M20101&write=1");
        String buyer = token("P20101&write=1");
        String reader = token("VENFIT_COMM");
        String runKey = key();
        String subject = "VDF 연동 시험 " + runKey;
        String cursor = getAdapter(INBOX, reader).path("data").path("nextCursor").stringValue(null);
        String pr = createPurchaseRequest(requester);
        String deadline = OffsetDateTime.now(ZoneOffset.UTC).plusDays(7).toString();
        Map<String, Object> unapproved = mail(VENDORS.getFirst(), reader, pr, subject, deadline);
        assertEquals(
                "ERP_NOT_READY",
                body(postAdapter(MAIL, buyer, key(), unapproved), 409, "승인 전 메일")
                        .path("error")
                        .path("code")
                        .stringValue());
        assertEquals(0, countMailpit(subject));
        body(send("GET", HELPER + "/approve?pr=" + pr, null, null, null), 200, "구매요청 승인");

        var sent = new ArrayList<Sent>();
        JsonNode mailExample = null;
        for (Vendor vendor : VENDORS) {
            String mailKey = key();
            Map<String, Object> request = mail(vendor, reader, pr, subject, deadline);
            JsonNode response =
                    body(postAdapter(MAIL, buyer, mailKey, request), 200, "A-10 " + vendor.code());
            var data = response.path("data");
            assertEquals("SENT", data.path("status").stringValue());
            String id = data.path("messageId").stringValue();
            String rfq = data.path("rfqNo").stringValue();
            assertTrue(id.matches("[1-9][0-9]*") && rfq.matches("[0-9]{10}"), "발송 문서와 RFQ 번호 확인");
            if (mailExample == null) {
                mailExample = response;
            }
            sent.add(new Sent(vendor, mailKey, request, id, rfq));
        }
        assertEquals(3, sent.stream().map(Sent::rfq).distinct().count());
        assertThreeMailpit(subject);
        for (Sent item : sent) {
            var repeat =
                    body(postAdapter(MAIL, buyer, item.key(), item.request()), 200, "같은 키의 A-10")
                            .path("data");
            assertEquals(item.id(), repeat.path("messageId").stringValue());
            assertEquals(item.rfq(), repeat.path("rfqNo").stringValue());
            assertEquals("SENT", repeat.path("status").stringValue());
        }
        assertThreeMailpit(subject);
        JsonNode status = getAdapter(MAIL + "/" + sent.getFirst().id(), buyer);
        assertEquals("SENT", status.path("data").path("status").stringValue());

        var inboxIds = new ArrayList<String>();
        for (Sent item : sent) {
            String inboundId = insertReply(fixtures, runKey, reader, item);
            inboxIds.add(inboundId);
        }
        JsonNode inbox = getAdapter(INBOX + (cursor == null ? "" : "?since=" + cursor), reader);
        var messages = inbox.path("data").path("messages");
        for (int index = 0; index < sent.size(); index++) {
            String id = inboxIds.get(index);
            String parent = sent.get(index).id();
            assertTrue(
                    messages.valueStream()
                            .anyMatch(message ->
                                    id.equals(message.path("messageId").stringValue(null))
                                            && parent.equals(
                                                    message.path("inReplyTo").stringValue(null))),
                    "A-12 발송 문서별 회신 연결");
        }
        var raw =
                http.send(
                        adapter(MAIL + "/" + inboxIds.getFirst() + "/raw", reader).GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, raw.statusCode(), "A-13 회신 원문");
        assertEquals("message/rfc822", raw.headers().firstValue("Content-Type").orElse(""));
        var mime =
                new MimeMessage(
                        Session.getInstance(new Properties()),
                        new ByteArrayInputStream(raw.body()));
        assertTrue(mime.getMessageID().contains(runKey), "A-13 원래 Message-ID 유지");
        assertNull(mime.getHeader("To"));
        assertTrue(mime.getSentDate() != null, "A-13 수신 시각");

        var keys = new ArrayList<String>();
        var quotations = new ArrayList<Map<String, Object>>();
        for (Sent item : sent) {
            String transferKey = key();
            keys.add(transferKey);
            quotations.add(quote(transferKey, item));
        }
        JsonNode transferred =
                body(
                        postAdapter(
                                QUOTES,
                                buyer,
                                key(),
                                Map.of("prNo", pr, "approvalRef", key(), "quotes", quotations)),
                        200,
                        "A-07 업체별 견적");
        JsonNode confirmed =
                getAdapter("/erp/v1/submissions?transferKeys=" + String.join(",", keys), reader);
        assertReceipts(
                sent,
                keys,
                transferred.path("data").path("results"),
                confirmed.path("data").path("results"),
                reader);

        if (exampleDir != null) {
            Map<String, Object> rawExample =
                    Map.of(
                            "contentType",
                            "message/rfc822",
                            "contentBase64",
                            Base64.getEncoder().encodeToString(raw.body()));
            List<Object> examples =
                    List.of(mailExample, status, inbox, rawExample, transferred, confirmed);
            for (int index = 0; index < EXAMPLES.size(); index++) {
                Files.writeString(
                        Path.of(exampleDir).resolve(EXAMPLES.get(index)),
                        json.writerWithDefaultPrettyPrinter()
                                        .writeValueAsString(
                                                Map.of(
                                                        "httpStatus",
                                                        200,
                                                        "body",
                                                        examples.get(index)))
                                + "\n",
                        StandardOpenOption.CREATE_NEW);
            }
        }
        System.out.printf(
                "VDF C 검증 PR %s, 메일 3건(%s), 회신 3건, 견적 3건%n",
                pr, sent.stream().map(Sent::id).toList());
    }

    private String createPurchaseRequest(String requester) throws Exception {
        String date = LocalDate.now(ZoneOffset.UTC).plusDays(30).toString();
        var line =
                Map.of(
                        "lineNo",
                        "1",
                        "itemCode",
                        "MAT-100110",
                        "itemName",
                        "글라스 리프트 핀",
                        "spec",
                        "알루미나 세라믹",
                        "qty",
                        "2.000",
                        "unit",
                        "EA",
                        "desiredDate",
                        date);
        return body(
                        postAdapter(
                                "/erp/v1/purchase-requests",
                                requester,
                                key(),
                                Map.of("requester", "M20101", "lines", List.of(line))),
                        201,
                        "C 시험용 구매요청 등록")
                .path("data")
                .path("prNo")
                .stringValue();
    }

    private Map<String, Object> mail(
            Vendor vendor, String reader, String pr, String subject, String deadline)
            throws Exception {
        JsonNode contact =
                getAdapter("/erp/v1/suppliers?supplierCode=" + vendor.code(), reader)
                        .path("data")
                        .path("contacts")
                        .path(0);
        var rfq =
                Map.of(
                        "prNo",
                        pr,
                        "lineNo",
                        "00001",
                        "supplierCode",
                        vendor.code(),
                        "contactCode",
                        contact.path("contactCode").stringValue(),
                        "currency",
                        "KRW",
                        "replyDeadline",
                        deadline);
        return Map.of(
                "kind",
                "RFQ",
                "mailboxId",
                "purchase",
                "to",
                List.of(contact.path("email").stringValue()),
                "subject",
                subject + " " + vendor.code(),
                "body",
                "가상 공급사 견적요청 시험입니다.",
                "attachments",
                List.of(),
                "rfq",
                rfq);
    }

    private String insertReply(Path fixtures, String runKey, String reader, Sent sent)
            throws Exception {
        String messageId =
                body(
                                send(
                                        "GET",
                                        VDF + "/api/mail/documents/" + sent.id(),
                                        reader,
                                        null,
                                        null),
                                200,
                                "VDF 발송 문서")
                        .path("message_id")
                        .stringValue();
        var fixture = json.readTree(Files.readString(fixture(fixtures, sent.vendor())));
        var reply = new LinkedHashMap<String, Object>();
        for (String field : List.of("sender", "sender_name", "subject", "body")) {
            reply.put(field, fixture.path(field).stringValue());
        }
        reply.put(
                "message_id",
                fixture.path("message_id").stringValue().replace("@", "." + runKey + "@"));
        reply.put("in_reply_to", messageId);
        if (fixture.has("attachments")) {
            reply.put("attachments", fixture.path("attachments"));
        }
        JsonNode inbound =
                body(
                        send(
                                "POST",
                                "http://127.0.0.1:8113/internal/inbox/C01/IC",
                                null,
                                null,
                                reply),
                        201,
                        "가상 회신 주입");
        assertEquals(sent.id(), inbound.path("reply_to").asString());
        assertEquals("linked", inbound.path("link_state").stringValue());
        assertEquals(sent.vendor().code(), inbound.path("supplier").stringValue());
        var linked =
                body(
                        send(
                                "GET",
                                VDF + "/api/mail/inbox?request_for_quotation=" + sent.rfq(),
                                reader,
                                null,
                                null),
                        200,
                        "VDF RFQ별 수신함");
        String id = inbound.path("id").asString();
        assertTrue(
                linked.valueStream()
                        .anyMatch(row ->
                                id.equals(row.path("id").asString())
                                        && sent.rfq()
                                                .equals(
                                                        row.path("request_for_quotation")
                                                                .stringValue())),
                "회신의 RFQ 번호 일치");
        return id;
    }

    private static Map<String, Object> quote(String transferKey, Sent sent) {
        Vendor vendor = sent.vendor();
        return Map.ofEntries(
                Map.entry("transferKey", transferKey),
                Map.entry("lineNo", "00001"),
                Map.entry("supplierCode", vendor.code()),
                Map.entry("rfqNo", sent.rfq()),
                Map.entry("quotedOn", LocalDate.now(ZoneOffset.UTC).toString()),
                Map.entry("qty", "2.000"),
                Map.entry("uom", "EA"),
                Map.entry("finalAmount", vendor.amount()),
                Map.entry("unitPrice", vendor.price()),
                Map.entry("leadTimeDays", vendor.days()));
    }

    private void assertReceipts(
            List<Sent> sent, List<String> keys, JsonNode transfer, JsonNode lookup, String reader)
            throws Exception {
        assertEquals(sent.size(), transfer.size());
        assertEquals(sent.size(), lookup.size());
        for (int index = 0; index < sent.size(); index++) {
            var result = transfer.path(index);
            var receipt = lookup.path(index);
            var vendor = sent.get(index).vendor();
            assertEquals("RECEIVED", result.path("status").stringValue(), "A-07 " + vendor.code());
            assertEquals("RECEIVED", receipt.path("status").stringValue(), "A-09 " + vendor.code());
            assertEquals(keys.get(index), receipt.path("transferKey").stringValue());
            assertEquals(
                    result.path("receiptNo").stringValue(),
                    receipt.path("receiptNo").stringValue());
            assertEquals(1, receipt.path("revision").intValue());
            assertEquals(vendor.code(), receipt.path("supplierCode").stringValue());
            assertTrue(
                    vendor.amount()
                            .equals(receipt.path("content").path("finalAmount").stringValue()),
                    "원본 견적 금액 일치");
            String filter = "RequestForQuotation%20eq%20%27" + sent.get(index).rfq() + "%27";
            JsonNode rows =
                    body(
                                    send(
                                            "GET",
                                            VDF
                                                    + "/sap/opu/odata/sap/API_QTN_PROCESS_SRV/A_SupplierQuotation?$filter="
                                                    + filter,
                                            reader,
                                            null,
                                            null),
                                    200,
                                    "VDF RFQ별 견적")
                            .path("d")
                            .path("results");
            assertEquals(1, rows.size());
        }
    }

    private long countMailpit(String subject) throws Exception {
        JsonNode messages =
                body(send("GET", MAILPIT + "/api/v1/messages", null, null, null), 200, "Mailpit 목록")
                        .path("messages");
        return messages.valueStream()
                .filter(row -> row.path("Subject").stringValue("").startsWith(subject))
                .count();
    }

    private void assertThreeMailpit(String subject) throws Exception {
        long count = countMailpit(subject);
        for (int attempt = 0; count < 3 && attempt < 20; attempt++) {
            Thread.sleep(200);
            count = countMailpit(subject);
        }
        assertEquals(3, count, "Mailpit 배치 발송 건수");
    }

    private String token(String employee) throws Exception {
        return body(
                        send("GET", HELPER + "/token?emp=" + employee, null, null, null),
                        200,
                        "시험 토큰 발급")
                .path("token")
                .stringValue();
    }

    private JsonNode getAdapter(String path, String token) throws Exception {
        return body(send("GET", base() + path, token, null, null), 200, path.split("\\?", 2)[0]);
    }

    private HttpResponse<String> postAdapter(String path, String token, String key, Object data)
            throws Exception {
        return send("POST", base() + path, token, key, data);
    }

    private HttpResponse<String> send(
            String method, String url, String token, String key, Object data)
            throws IOException, InterruptedException {
        var request = request(url);
        if (token != null) {
            request.header(
                    url.startsWith(base() + "/") ? "X-ERP-Access-Token" : "Authorization",
                    url.startsWith(base() + "/") ? token : "Bearer " + token);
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

    private JsonNode body(HttpResponse<String> response, int expected, String description) {
        assertEquals(expected, response.statusCode(), description);
        return json.readTree(response.body());
    }

    private HttpRequest.Builder adapter(String path, String token) {
        return request(base() + path).header("X-ERP-Access-Token", token);
    }

    private String base() {
        return "http://127.0.0.1:" + port;
    }

    private static HttpRequest.Builder request(String url) {
        return HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(60));
    }

    private static Path fixture(Path dir, Vendor vendor) {
        return dir.resolve("회신_" + vendor.code() + ".json");
    }

    private static String key() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    record Vendor(String code, String price, String amount, int days) {}

    record Sent(Vendor vendor, String key, Map<String, Object> request, String id, String rfq) {}
}
