package com.venfit.erp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ExtendWith(OutputCaptureExtension.class)
class MailTests {

    private static final String TOKEN = "test-mail-secret";
    private static final String RECIPIENT = "private-mail@example.test";
    private static final String BODY = "시험용 메일 본문";
    private static final String KEY = "00000000000000000000000000000001";
    private static final String POST =
            """
            {"kind":"RFQ","mailboxId":"purchase","to":["%s"],"subject":"시험 제목","body":"%s","attachments":[],
            "rfq":{"prNo":"0010001047","lineNo":"00001","supplierCode":"V01","contactCode":"S1","currency":"KRW",
            "replyDeadline":"2099-01-01T10:00:00+09:00"}}
            """
                    .formatted(RECIPIENT, BODY);
    private static final String DOC =
            """
            {"id":7,"revision":3,"kind":"RFQ","external_ref":"%1$s","approval_key":"%1$s","request_for_quotation":"7000000107","delivery_status":"%%s"}
            """
                    .formatted(KEY);
    private static final String ROOT = "/api/mail";
    private static final String DRAFT = ROOT + "/documents";
    private static final String APPROVE = DRAFT + "/7/approve";
    private static final String DISPATCH = DRAFT + "/7/dispatch";
    private static final List<String> posts = new CopyOnWriteArrayList<>();
    private static final List<String> payloads = new CopyOnWriteArrayList<>();
    private static volatile String drop;
    private static volatile String csrfRejection;
    private static volatile String approvalReply;
    private static volatile String upstreamCode;
    private static volatile int upstreamStatus;
    private static volatile String delivery;
    private static volatile boolean approved;
    private static volatile String documentState;
    private static volatile int attempts;
    private static volatile String lifecycle;
    private static HttpServer erp;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @DynamicPropertySource
    static void start(DynamicPropertyRegistry registry) throws IOException {
        erp = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        erp.createContext("/", MailTests::handle);
        erp.start();
        registry.add(
                "spring.http.serviceclient.vdf.base-url",
                () -> "http://127.0.0.1:" + erp.getAddress().getPort());
    }

    @AfterAll
    static void stop() {
        erp.stop(0);
    }

    @BeforeEach
    void reset() {
        drop = null;
        csrfRejection = null;
        approvalReply = null;
        upstreamCode = null;
        upstreamStatus = 0;
        delivery = "accepted";
        approved = true;
        documentState = "not_sent";
        attempts = 0;
        lifecycle = "Published";
        posts.clear();
        payloads.clear();
    }

    private static void handle(HttpExchange ex) throws IOException {
        try (ex) {
            String path = ex.getRequestURI().getPath();
            if (!("Bearer " + TOKEN).equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                reply(ex, 401, "{}");
                return;
            }
            if (path.equals(ROOT)) {
                ex.getResponseHeaders().set("X-CSRF-Token", "test-csrf");
                reply(ex, 200, "{}");
                return;
            }
            if (ex.getRequestMethod().equals("GET")) {
                if (path.equals(ROOT + "/inbox")) {
                    reply(
                            ex,
                            200,
                            """
                            [{"id":10,"sender":"sender@example.test","subject":"제목","received_at":"2026-12-24 03:04:05","link_state":"unlinked"},
                            {"id":2,"sender":"sender@example.test","subject":"이전","received_at":"2026-12-24 03:04:05","link_state":"unlinked"},
                            {"id":8,"sender":"sender@example.test","subject":"회신","received_at":"2026-12-24 03:04:05","link_state":"linked",
                            "request_for_quotation":"7000000107","in_reply_to":"<8.C01@mail.vdf.example>",
                            "references":"<7.C01@mail.vdf.example>"}]
                            """);
                    return;
                }
                if (path.equals(ROOT + "/inbox/8")) {
                    reply(
                            ex,
                            200,
                            """
                            {"id":8,"message_id":"<incoming@example.test>","sender":"sender@example.test","sender_name":"공급사",
                            "subject":"견적 회신\\r\\nBcc: invalid@example.test","received_at":"2026-12-24 03:04:05","body":"한글 본문",
                            "attachments":[{"filename":"견적서.txt","mime_type":"text/plain","content_base64":"QUJD"}]}
                            """);
                    return;
                }
                if (path.equals(ROOT + "/inbox/1")) {
                    reply(
                            ex,
                            200,
                            """
                            {"id":1,"message_id":null,"sender":"sender@example.test","sender_name":null,"subject":"옛 메일",
                            "received_at":"2026-12-24 03:04:05","body":"본문",
                            "attachments":[{"filename":"견적서.pdf","mime_type":null,"content_base64":null}]}
                            """);
                    return;
                }
                if (path.equals(DRAFT + "/7")) {
                    if (documentState.equals("503")) {
                        reply(ex, 503, "{}");
                        return;
                    }
                    String document =
                            DOC.formatted(documentState)
                                    .replace(
                                            "\"revision\":3,",
                                            "\"revision\":3,\"message_id\":\"<7.C01@mail.vdf.example>\",\"attempt_count\":"
                                                    + attempts
                                                    + ",");
                    reply(ex, 200, document);
                    return;
                }
                if (path.equals(DRAFT + "/8")) {
                    reply(ex, 404, "{}");
                    return;
                }
                if (path.contains("/A_RequestForQuotation(")
                        || path.endsWith("/A_RequestForQuotation")) {
                    if (lifecycle.isEmpty()) {
                        reply(ex, 200, "{\"d\":{}}");
                    } else if (path.endsWith("('7000000107')") && !lifecycle.matches("[0-9]+")) {
                        reply(ex, 200, "{\"d\":{\"RFQLifecycleStatus\":\"" + lifecycle + "\"}}");
                    } else {
                        reply(
                                ex,
                                lifecycle.matches("[0-9]+") ? Integer.parseInt(lifecycle) : 404,
                                "{}");
                    }
                    return;
                }
                String rows;
                if (path.endsWith("/A_PurchaseRequisitionItem")) {
                    rows =
                            """
                            [{"PurchaseRequisitionItem":"00001","IsDeleted":"","ProcurementStatus":"%s"}]
                            """
                                    .formatted(approved ? "Approved" : "Awaiting Approval");
                } else if (path.endsWith("/A_RequestForQuotationBidder")) {
                    rows = "[{\"Supplier\":\"V01\"}]";
                } else {
                    rows = "[{\"ContactCode\":\"S1\",\"EmailAddress\":\"" + RECIPIENT + "\"}]";
                }
                reply(ex, 200, "{\"d\":{\"results\":" + rows + "}}");
                return;
            }
            posts.add(path);
            payloads.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            if (path.equals(csrfRejection)) {
                ex.getResponseHeaders().set("X-CSRF-Token", "Required");
                reply(ex, 403, "{}");
                return;
            }
            if (path.equals(drop)) {
                return;
            }
            if (path.equals(DRAFT) && upstreamCode != null) {
                reply(ex, upstreamStatus, "{\"error\":{\"code\":\"" + upstreamCode + "\"}}");
                return;
            }
            if (path.equals(APPROVE) && approvalReply != null) {
                reply(ex, 200, approvalReply);
                return;
            }
            reply(ex, path.equals(DRAFT) ? 201 : 200, DOC.formatted(delivery));
        }
    }

    private static void reply(HttpExchange ex, int status, String body) throws IOException {
        byte[] data = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, data.length);
        ex.getResponseBody().write(data);
    }

    @Test
    void sendsDraftApprovalAndDispatchInOrderWithTheSameKey(CapturedOutput logs) throws Exception {
        send(POST)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.messageId").value("7"))
                .andExpect(jsonPath("$.data.status").value("SENT"))
                .andExpect(jsonPath("$.data.rfqNo").value("7000000107"));
        assertEquals(List.of(DRAFT, APPROVE, DISPATCH), posts);
        assertEquals(KEY, json.readTree(payloads.getFirst()).path("external_ref").stringValue());
        assertEquals(KEY, json.readTree(payloads.getLast()).path("approval_key").stringValue());
        assertEquals(3, json.readTree(payloads.getLast()).path("revision").intValue());
        for (String value : List.of(TOKEN, RECIPIENT, BODY, "시험 제목")) {
            assertFalse(logs.getAll().contains(value));
        }
    }

    @Test
    void stopsAfterEachLostResponseWithoutRepeatingPosts() throws Exception {
        for (String path : List.of(DRAFT, APPROVE, DISPATCH)) {
            reset();
            drop = path;
            ResultActions result = send(POST);
            if (path.equals(DRAFT)) {
                result.andExpect(status().isServiceUnavailable())
                        .andExpect(jsonPath("$.error.code").value("MAIL_UNAVAILABLE"));
            } else {
                result.andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.status").value("UNKNOWN"));
            }
            assertEquals(
                    List.of(DRAFT, APPROVE, DISPATCH)
                            .subList(0, List.of(DRAFT, APPROVE, DISPATCH).indexOf(path) + 1),
                    posts);
        }
    }

    @Test
    void unreadableApprovalIsUnknownAndNeverDispatched() throws Exception {
        for (String body : List.of("{}", "{\"approval_key\":123}")) {
            reset();
            approvalReply = body;
            send(POST)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.messageId").value("7"))
                    .andExpect(jsonPath("$.data.status").value("UNKNOWN"));
            assertEquals(List.of(DRAFT, APPROVE), posts);
        }
    }

    @Test
    void mapsOtherMailKindsAndChecksTheirRecipient() throws Exception {
        String mail =
                """
                {"kind":"%s","mailboxId":"purchase","to":["%s"],"subject":"제목","body":"본문","attachments":[],"rfqNo":"7000000107"}
                """;
        for (var kind :
                java.util.Map.of(
                                "REMINDER",
                                "REMINDER",
                                "NEGOTIATION",
                                "NEGOTIATION",
                                "REINQUIRY",
                                "INQUIRY",
                                "NOTICE",
                                "INQUIRY")
                        .entrySet()) {
            reset();
            send(mail.formatted(kind.getKey(), RECIPIENT))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.status").value("SENT"));
            assertEquals(
                    kind.getValue(), json.readTree(payloads.getFirst()).path("kind").stringValue());
        }
        reset();
        send(mail.formatted("NOTICE", "wrong@example.test"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("RECIPIENT_NOT_ALLOWED"));
        assertEquals(List.of(), posts);
    }

    /** 문서는 만들어졌으므로 번호를 줘야 나중에 상태를 조회하고 이어서 보낼 수 있다. */
    @Test
    void repeatedCsrfRejectionKeepsTheMessageId() throws Exception {
        csrfRejection = DISPATCH;
        send(POST)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.messageId").value("7"))
                .andExpect(jsonPath("$.data.status").value("UNKNOWN"));
        assertEquals(List.of(DRAFT, APPROVE, DISPATCH, DISPATCH), posts);
    }

    @Test
    void validatesRecipientAndApprovalBeforeWriting() throws Exception {
        send(POST.replace(RECIPIENT, "wrong@example.test"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("RECIPIENT_NOT_ALLOWED"));
        approved = false;
        send(POST)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ERP_NOT_READY"));
        assertEquals(List.of(), posts);
    }

    @Test
    void mapsDeliveryStatesAndHidesRfqUntilSent() throws Exception {
        for (String state : List.of("pending", "failed", "unknown")) {
            delivery = state;
            send(POST)
                    .andExpect(status().isOk())
                    .andExpect(
                            jsonPath("$.data.status")
                                    .value(
                                            state.equals("pending")
                                                    ? "UNKNOWN"
                                                    : state.toUpperCase(java.util.Locale.ROOT)))
                    .andExpect(jsonPath("$.data.rfqNo").doesNotExist());
        }
    }

    @Test
    void mapsClosedAndConflictingMail() throws Exception {
        upstreamStatus = 409;
        upstreamCode = "MAIL_CLOSED";
        send(POST)
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.details[0]").value("MAIL_CLOSED"));
        for (String code :
                List.of("MAIL_REFERENCE_CONFLICT", "MAIL_APPROVAL_CONFLICT", "STALE_REVISION")) {
            upstreamCode = code;
            send(POST)
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error.code").value("IDEMPOTENCY_CONFLICT"));
        }
    }

    @Test
    void onlyTheConfiguredMailboxCanSendOrRead() throws Exception {
        send(POST.replace("\"mailboxId\":\"purchase\"", "\"mailboxId\":\"other\""))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
        mvc.perform(get("/mail/v1/mailboxes/other/messages").header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
        assertEquals(List.of(), posts);
    }

    @Test
    void statusIsReadOnlyAndReturnsRfqNoWhenSent() throws Exception {
        mvc.perform(get("/mail/v1/messages/7").header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("QUEUED"))
                .andExpect(jsonPath("$.data.rfqNo").doesNotExist());
        assertEquals(List.of(), posts);
        documentState = "unknown";
        attempts = 1;
        mvc.perform(get("/mail/v1/messages/7").header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("UNKNOWN"))
                .andExpect(jsonPath("$.data.rfqNo").doesNotExist());
        assertEquals(List.of(), posts);
        documentState = "accepted";
        mvc.perform(get("/mail/v1/messages/7").header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SENT"))
                .andExpect(jsonPath("$.data.rfqNo").value("7000000107"))
                .andExpect(jsonPath("$.data.requestKey").value(KEY));
        assertEquals(List.of(), posts);
        mvc.perform(get("/mail/v1/messages/8").header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isNotFound());
        mvc.perform(
                        get("/mail/v1/mailboxes/bad mailbox/messages")
                                .header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
        send(POST.replace("\"mailboxId\":\"purchase\"", "\"mailboxId\":null"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
        assertEquals(List.of(), posts);
    }

    /** 메일이 나갔어도 발행되지 않은 견적요청의 번호로는 견적을 전송할 수 없다. */
    @Test
    void theRfqNumberIsReturnedOnlyWhenPublished() throws Exception {
        documentState = "accepted";
        // 조회 실패(403, 404, 503)와 빈 응답도 발행을 확인하지 못한 것일 뿐, 메일은 나갔다.
        for (String state : List.of("InPreparation", "Cancelled", "403", "404", "503", "")) {
            lifecycle = state;
            mvc.perform(get("/mail/v1/messages/7").header("X-ERP-Access-Token", TOKEN))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.status").value("SENT"))
                    .andExpect(jsonPath("$.data.requestKey").value(KEY))
                    .andExpect(jsonPath("$.data.rfqNo").doesNotExist());
        }
        lifecycle = "401";
        mvc.perform(get("/mail/v1/messages/7").header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("AUTH_REQUIRED"));
        // 메일 문서를 조회하지 못하면 나갔는지 알 수 없다.
        documentState = "503";
        mvc.perform(get("/mail/v1/messages/7").header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("MAIL_UNAVAILABLE"));
        assertEquals(List.of(), posts);
    }

    @Test
    void ordersIncomingMailByNumericCursorAndUsesTheVerifiedParent() throws Exception {
        documentState = "accepted";
        mvc.perform(
                        get("/mail/v1/mailboxes/purchase/messages")
                                .param("since", "2")
                                .header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.messages.length()").value(2))
                .andExpect(jsonPath("$.data.messages[0].messageId").value("8"))
                .andExpect(jsonPath("$.data.messages[0].inReplyTo").value("7"))
                .andExpect(jsonPath("$.data.messages[0].receivedAt").value("2026-12-24T03:04:05Z"))
                .andExpect(jsonPath("$.data.messages[1].messageId").value("10"))
                .andExpect(
                        jsonPath("$.data.messages[1].inReplyTo")
                                .value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.nextCursor").value("10"));
        mvc.perform(
                        get("/mail/v1/mailboxes/purchase/messages")
                                .param("since", "10")
                                .header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.messages.length()").value(0))
                .andExpect(jsonPath("$.data.nextCursor").value("10"));
    }

    @Test
    void exportsMimeWithUtf8AttachmentAndNoInjectedHeaders() throws Exception {
        var response =
                mvc.perform(get("/mail/v1/messages/8/raw").header("X-ERP-Access-Token", TOKEN))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse();
        assertEquals("message/rfc822", response.getContentType());
        var mail =
                new MimeMessage(
                        Session.getInstance(new Properties()),
                        new ByteArrayInputStream(response.getContentAsByteArray()));
        assertEquals("<incoming@example.test>", mail.getMessageID());
        assertEquals(Instant.parse("2026-12-24T03:04:05Z"), mail.getSentDate().toInstant());
        assertNull(mail.getHeader("To"));
        assertNull(mail.getHeader("Bcc"));
        assertEquals("견적 회신 Bcc: invalid@example.test", mail.getSubject());
        var parts = (MimeMultipart) mail.getContent();
        assertEquals("한글 본문", parts.getBodyPart(0).getContent());
        assertEquals("견적서.txt", parts.getBodyPart(1).getFileName());
        assertEquals(
                "ABC",
                new String(
                        parts.getBodyPart(1).getInputStream().readAllBytes(),
                        StandardCharsets.UTF_8));
    }

    @Test
    void rawMailErrorIsJsonEvenWhenOnlyMailIsAccepted() throws Exception {
        mvc.perform(
                        get("/mail/v1/messages/abc/raw")
                                .header("X-ERP-Access-Token", TOKEN)
                                .accept("message/rfc822"))
                .andExpect(status().is4xxClientError())
                .andExpect(jsonPath("$.error.code").exists());
    }

    @Test
    void exportsOldMailWithoutMessageIdOrAttachmentContent() throws Exception {
        var response =
                mvc.perform(get("/mail/v1/messages/1/raw").header("X-ERP-Access-Token", TOKEN))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse();
        var mail =
                new MimeMessage(
                        Session.getInstance(new Properties()),
                        new ByteArrayInputStream(response.getContentAsByteArray()));
        assertNull(mail.getMessageID());
        var file = ((MimeMultipart) mail.getContent()).getBodyPart(1);
        assertEquals("견적서.pdf", file.getFileName());
        assertEquals(0, file.getInputStream().readAllBytes().length);
    }

    private ResultActions send(String body) throws Exception {
        return mvc.perform(
                post("/mail/v1/messages")
                        .header("X-ERP-Access-Token", TOKEN)
                        .header("Idempotency-Key", KEY)
                        .contentType("application/json")
                        .content(body));
    }
}
