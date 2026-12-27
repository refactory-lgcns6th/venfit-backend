package com.venfit.erp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ExtendWith(OutputCaptureExtension.class)
class DodamMailTests {

    private static final String TOKEN = token("{\"scope\":\"openid erp.write\"}");
    private static final String READ_TOKEN = token("{\"scope\":\"openid\"}");
    private static final String OUR_ADDRESS = "purchasing@dodam.example";
    private static final String VENDOR = "sales@vendor.example";
    private static final String BODY = "도담 견적요청 본문";
    private static final String KEY = "00000000000000000000000000000001";
    private static final String POST_BODY =
            """
            {"kind":"RFQ","mailboxId":"purchase","to":["%s"],"subject":"도담 견적요청","body":"%s","attachments":[]}
            """
                    .formatted(VENDOR, BODY);

    enum SmtpMode {
        ACCEPT,
        REJECT_GREETING,
        REJECT_RCPT,
        REJECT_DATA_4XX,
        DROP_AFTER_DATA,
        FIN_AFTER_DATA,
        PARTIAL_25_AFTER_DATA
    }

    record StoredMail(
            String id,
            String messageId,
            String from,
            String to,
            String subject,
            String created,
            String inReplyTo,
            String references,
            byte[] raw,
            String rawFromHeader,
            boolean deleted) {
        StoredMail(
                String id,
                String messageId,
                String from,
                String to,
                String subject,
                String created,
                String inReplyTo,
                String references,
                byte[] raw) {
            this(
                    id,
                    messageId,
                    from,
                    to,
                    subject,
                    created,
                    inReplyTo,
                    references,
                    raw,
                    null,
                    false);
        }
    }

    private static HttpServer mailpit;
    private static ServerSocket smtpServer;
    private static volatile boolean smtpRunning = true;
    private static volatile SmtpMode smtpMode = SmtpMode.ACCEPT;
    private static volatile boolean mailpitDown = false;
    private static volatile int headersStatus = 200;
    private static volatile String headersBody = "{}";
    private static final List<StoredMail> store = new CopyOnWriteArrayList<>();
    private static final List<String> smtpRawReceived = new CopyOnWriteArrayList<>();

    @Autowired MockMvc mvc;
    @Autowired JavaMailSenderImpl mailSender;

    @DynamicPropertySource
    static void servers(DynamicPropertyRegistry registry) throws IOException {
        mailpit = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mailpit.createContext("/", DodamMailTests::handleMailpit);
        mailpit.start();

        smtpServer = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        Thread acceptor = new Thread(DodamMailTests::runSmtp, "fake-smtp");
        acceptor.setDaemon(true);
        acceptor.start();

        registry.add("venfit.erp.type", () -> "DODAM");
        registry.add("venfit.erp.site-code", () -> "IC");
        registry.add("venfit.mail.address", () -> OUR_ADDRESS);
        registry.add(
                "spring.http.serviceclient.dodam.base-url",
                () -> "http://127.0.0.1:" + mailpit.getAddress().getPort());
        registry.add(
                "spring.http.serviceclient.mailpit.base-url",
                () -> "http://127.0.0.1:" + mailpit.getAddress().getPort());
        registry.add("spring.mail.host", () -> "127.0.0.1");
        registry.add("spring.mail.port", () -> smtpServer.getLocalPort());
    }

    @AfterAll
    static void stop() throws IOException {
        smtpRunning = false;
        smtpServer.close();
        mailpit.stop(0);
    }

    @BeforeEach
    void reset() {
        smtpMode = SmtpMode.ACCEPT;
        mailpitDown = false;
        headersStatus = 200;
        headersBody = "{}";
        store.clear();
        smtpRawReceived.clear();
    }

    private static void runSmtp() {
        while (smtpRunning) {
            try {
                Socket socket = smtpServer.accept();
                Thread worker = new Thread(() -> handleSmtp(socket));
                worker.setDaemon(true);
                worker.start();
            } catch (IOException ignored) {
                // 서버 종료
            }
        }
    }

    private static void handleSmtp(Socket socket) {
        try (socket;
                var reader =
                        new BufferedReader(
                                new InputStreamReader(
                                        socket.getInputStream(), StandardCharsets.UTF_8));
                var writer =
                        new PrintWriter(
                                new OutputStreamWriter(
                                        socket.getOutputStream(), StandardCharsets.UTF_8),
                                true)) {
            writer.print(
                    smtpMode == SmtpMode.REJECT_GREETING
                            ? "554 no service\r\n"
                            : "220 fake-smtp ready\r\n");
            writer.flush();
            String from = "";
            String to = "";
            String line;
            while ((line = reader.readLine()) != null) {
                String upper = line.toUpperCase();
                if (upper.startsWith("EHLO") || upper.startsWith("HELO")) {
                    writer.print("250 fake-smtp\r\n");
                    writer.flush();
                } else if (upper.startsWith("MAIL FROM:")) {
                    from = extractAddr(line);
                    writer.print("250 OK\r\n");
                    writer.flush();
                } else if (upper.startsWith("RCPT TO:")) {
                    if (smtpMode == SmtpMode.REJECT_RCPT) {
                        writer.print("550 5.1.1 User unknown\r\n");
                        writer.flush();
                        continue;
                    }
                    to = extractAddr(line);
                    writer.print("250 OK\r\n");
                    writer.flush();
                } else if (upper.equals("DATA")) {
                    writer.print("354 End data with <CR><LF>.<CR><LF>\r\n");
                    writer.flush();
                    var data = new StringBuilder();
                    while ((line = reader.readLine()) != null) {
                        if (".".equals(line)) {
                            break;
                        }
                        data.append(line).append("\r\n");
                    }
                    String rawText = data.toString();
                    smtpRawReceived.add(rawText);
                    if (smtpMode == SmtpMode.REJECT_DATA_4XX) {
                        writer.print("451 4.3.0 Temporary error\r\n");
                        writer.flush();
                        continue;
                    }
                    if (smtpMode == SmtpMode.DROP_AFTER_DATA) {
                        return;
                    }
                    byte[] rawBytes = rawText.getBytes(StandardCharsets.UTF_8);
                    var mime =
                            new MimeMessage(
                                    Session.getInstance(new Properties()),
                                    new ByteArrayInputStream(rawBytes));
                    String msgId = mime.getMessageID();
                    if (msgId != null && msgId.startsWith("<") && msgId.endsWith(">")) {
                        msgId = msgId.substring(1, msgId.length() - 1);
                    }
                    String id = "mp-" + (store.size() + 1);
                    String storedSubject =
                            mime.getSubject() == null
                                    ? ""
                                    : mime.getSubject().trim().replaceAll("\\s+", " ");
                    store.add(
                            new StoredMail(
                                    id,
                                    msgId == null ? "" : msgId,
                                    from,
                                    to,
                                    storedSubject,
                                    "2026-12-25T10:00:00Z",
                                    null,
                                    null,
                                    rawBytes));
                    if (smtpMode == SmtpMode.FIN_AFTER_DATA) {
                        socket.shutdownOutput();
                        try {
                            Thread.sleep(50);
                        } catch (InterruptedException ignored) {
                        }
                        return;
                    }
                    if (smtpMode == SmtpMode.PARTIAL_25_AFTER_DATA) {
                        writer.print("25");
                        writer.flush();
                        socket.shutdownOutput();
                        try {
                            Thread.sleep(50);
                        } catch (InterruptedException ignored) {
                        }
                        return;
                    }
                    writer.print("250 OK\r\n");
                    writer.flush();
                } else if (upper.equals("QUIT")) {
                    writer.print("221 Bye\r\n");
                    writer.flush();
                    return;
                } else {
                    writer.print("250 OK\r\n");
                    writer.flush();
                }
            }
        } catch (Exception ignored) {
            // 연결 종료
        }
    }

    private static String extractAddr(String line) {
        int start = line.indexOf('<');
        int end = line.indexOf('>');
        return start >= 0 && end > start ? line.substring(start + 1, end) : "";
    }

    private static void handleMailpit(HttpExchange ex) throws IOException {
        try (ex) {
            String path = ex.getRequestURI().getPath();
            if (path.equals("/erp/purchase/sites/IC/approval-requests")) {
                boolean valid =
                        List.of("Bearer " + TOKEN, "Bearer " + READ_TOKEN, "Bearer opaque-token")
                                .contains(ex.getRequestHeaders().getFirst("Authorization"));
                reply(
                        ex,
                        valid ? 200 : 401,
                        "application/json",
                        (valid ? "[]" : "{}").getBytes(StandardCharsets.UTF_8));
                return;
            }
            if (mailpitDown) {
                reply(ex, 503, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
                return;
            }
            String query = ex.getRequestURI().getRawQuery();
            // Mailpit은 저장소를 못 읽으면 단건 조회에도 404를 준다.
            if (path.startsWith("/api/v1/message/") && headersStatus == 404) {
                reply(ex, 404, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
                return;
            }
            if (path.endsWith("/headers") && (headersStatus != 200 || !"{}".equals(headersBody))) {
                reply(
                        ex,
                        headersStatus,
                        "application/json",
                        headersBody.getBytes(StandardCharsets.UTF_8));
                return;
            }
            if ("/api/v1/search".equals(path)) {
                String q = param(query, "query");
                String target =
                        q.startsWith("message-id:") ? q.substring("message-id:".length()) : "";
                var matched =
                        store.stream().filter(m -> m.messageId().equalsIgnoreCase(target)).toList();
                reply(
                        ex,
                        200,
                        "application/json",
                        listJson(matched, matched.size()).getBytes(StandardCharsets.UTF_8));
                return;
            }
            if ("/api/v1/messages".equals(path)) {
                int start = Integer.parseInt(param(query, "start", "0"));
                int limit = Integer.parseInt(param(query, "limit", "50"));
                var newestFirst = store.reversed();
                int end = Math.min(newestFirst.size(), start + limit);
                var slice =
                        start < newestFirst.size()
                                ? newestFirst.subList(start, end)
                                : List.<StoredMail>of();
                reply(
                        ex,
                        200,
                        "application/json",
                        listJson(slice, newestFirst.size()).getBytes(StandardCharsets.UTF_8));
                return;
            }
            if (path.startsWith("/api/v1/message/")) {
                String rest = path.substring("/api/v1/message/".length());
                String[] parts = rest.split("/", 2);
                String id = parts[0];
                String sub = parts.length > 1 ? parts[1] : "";
                var found = store.stream().filter(m -> m.id().equals(id)).findFirst().orElse(null);
                if (found == null) {
                    reply(ex, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8));
                    return;
                }
                switch (sub) {
                    case "" ->
                            reply(
                                    ex,
                                    200,
                                    "application/json",
                                    summaryJson(found).getBytes(StandardCharsets.UTF_8));
                    case "headers" -> {
                        if (found.deleted()) {
                            store.remove(found);
                            reply(
                                    ex,
                                    404,
                                    "application/json",
                                    "{\"error\":\"deleted\"}".getBytes(StandardCharsets.UTF_8));
                            return;
                        }
                        var entries = new ArrayList<String>();
                        var digest =
                                java.util.regex.Pattern.compile("X-Venfit-Content-Digest: (\\w+)")
                                        .matcher(new String(found.raw(), StandardCharsets.UTF_8));
                        if (digest.find()) {
                            entries.add(
                                    "\"X-Venfit-Content-Digest\":[\"" + digest.group(1) + "\"]");
                        }
                        if (found.rawFromHeader() != null) {
                            entries.add("\"From\":[\"" + esc(found.rawFromHeader()) + "\"]");
                        }
                        if (found.inReplyTo() != null) {
                            entries.add("\"In-Reply-To\":[\"" + esc(found.inReplyTo()) + "\"]");
                        }
                        if (found.references() != null) {
                            entries.add("\"References\":[\"" + esc(found.references()) + "\"]");
                        }
                        reply(
                                ex,
                                200,
                                "application/json",
                                ("{" + String.join(",", entries) + "}")
                                        .getBytes(StandardCharsets.UTF_8));
                    }
                    case "raw" -> reply(ex, 200, "text/plain", found.raw());
                    default ->
                            reply(
                                    ex,
                                    404,
                                    "text/plain",
                                    "not found".getBytes(StandardCharsets.UTF_8));
                }
                return;
            }
            reply(ex, 404, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String listJson(List<StoredMail> items, int total) {
        var rows = items.stream().map(DodamMailTests::summaryJson).toList();
        return "{\"total\":"
                + total
                + ",\"messages_count\":"
                + total
                + ",\"messages\":["
                + String.join(",", rows)
                + "]}";
    }

    private static String summaryJson(StoredMail mail) {
        String fromJson =
                mail.from() == null ? "null" : "{\"Address\":\"" + esc(mail.from()) + "\"}";
        return """
        {"ID":"%s","MessageID":"%s","From":%s,"To":[{"Address":"%s"}],
        "Subject":"%s","Created":"%s"}
        """
                .formatted(
                        esc(mail.id()),
                        esc(mail.messageId()),
                        fromJson,
                        esc(mail.to()),
                        esc(mail.subject()),
                        esc(mail.created()));
    }

    private static String param(String query, String name) {
        return param(query, name, "");
    }

    private static String param(String query, String name, String fallback) {
        if (query == null) {
            return fallback;
        }
        for (String part : query.split("&")) {
            String[] kv = part.split("=", 2);
            if (kv.length == 2 && name.equals(kv[0])) {
                return java.net.URLDecoder.decode(kv[1], StandardCharsets.UTF_8);
            }
        }
        return fallback;
    }

    private static String esc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static void reply(HttpExchange ex, int status, String contentType, byte[] body)
            throws IOException {
        ex.getResponseHeaders().set("Content-Type", contentType);
        ex.sendResponseHeaders(status, body.length);
        ex.getResponseBody().write(body);
    }

    @Test
    void sendsMailWithFixedMessageIdAttachmentAndIdempotency(CapturedOutput logs) throws Exception {
        String withFile =
                POST_BODY.replace(
                        "\"attachments\":[]",
                        "\"attachments\":[{\"name\":\"견적요청.txt\",\"mimeType\":\"text/plain\",\"contentBase64\":\"QUJD\"}]");
        send(withFile)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.messageId").value(KEY))
                .andExpect(jsonPath("$.data.status").value("SENT"))
                .andExpect(jsonPath("$.data.rfqNo").doesNotExist());
        assertEquals(1, smtpRawReceived.size());
        var sentMime =
                new MimeMessage(
                        Session.getInstance(new Properties()),
                        new ByteArrayInputStream(
                                smtpRawReceived.getFirst().getBytes(StandardCharsets.UTF_8)));
        assertEquals("<" + KEY + "@mail.dodam.example>", sentMime.getMessageID());
        assertNull(sentMime.getHeader("Cc"));
        assertNull(sentMime.getHeader("Bcc"));
        var parts = (MimeMultipart) sentMime.getContent();
        assertEquals(
                "ABC",
                new String(
                        parts.getBodyPart(1).getInputStream().readAllBytes(),
                        StandardCharsets.UTF_8));

        // 같은 키·같은 내용은 다시 보내지 않는다
        send(withFile)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SENT"));
        assertEquals(1, smtpRawReceived.size());

        // 같은 키로 본문·첨부·종류·제목·수신자 중 하나라도 다르면 409 IDEMPOTENCY_CONFLICT
        for (String other :
                List.of(
                        POST_BODY,
                        withFile.replace(BODY, "다른 본문"),
                        withFile.replace("QUJD", "QUJE"),
                        withFile.replace("\"RFQ\"", "\"NOTICE\""))) {
            send(other)
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error.code").value("IDEMPOTENCY_CONFLICT"));
        }
        send(POST_BODY.replace("도담 견적요청", "다른 제목"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("IDEMPOTENCY_CONFLICT"));
        send(POST_BODY.replace(VENDOR, "other@vendor.example"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("IDEMPOTENCY_CONFLICT"));
        assertEquals(1, smtpRawReceived.size());

        // A-11 조회
        mvc.perform(get("/mail/v1/messages/" + KEY).header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SENT"))
                .andExpect(jsonPath("$.data.sentAt").value("2026-12-25T10:00:00Z"));
        mvc.perform(
                        get("/mail/v1/messages/fedcba9876543210fedcba9876543210")
                                .header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("UNKNOWN"));
        assertEquals(1, smtpRawReceived.size());

        for (String secret : List.of(TOKEN, VENDOR, BODY)) {
            assertFalse(logs.getAll().contains(secret));
        }
    }

    @Test
    void refusesATokenTheErpDoesNotAccept() throws Exception {
        mvc.perform(
                        post("/mail/v1/messages")
                                .header("X-ERP-Access-Token", "garbage")
                                .header("Idempotency-Key", KEY)
                                .contentType("application/json")
                                .content(POST_BODY))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("AUTH_REQUIRED"));
        for (String path :
                List.of(
                        "/mail/v1/messages/" + KEY,
                        "/mail/v1/mailboxes/purchase/messages",
                        "/mail/v1/messages/mp-1/raw")) {
            mvc.perform(get(path).header("X-ERP-Access-Token", "garbage"))
                    .andExpect(status().isUnauthorized());
        }
        assertEquals(0, smtpRawReceived.size());
    }

    @Test
    void readOnlyOrUnreadableTokenCannotSendButCanCheckTheResult() throws Exception {
        for (String token : List.of(READ_TOKEN, "opaque-token")) {
            mvc.perform(
                            post("/mail/v1/messages")
                                    .header("X-ERP-Access-Token", token)
                                    .header("Idempotency-Key", KEY)
                                    .contentType("application/json")
                                    .content(POST_BODY))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error.code").value("ERP_FORBIDDEN"));
            mvc.perform(get("/mail/v1/messages/" + KEY).header("X-ERP-Access-Token", token))
                    .andExpect(status().isOk());
            mvc.perform(
                            get("/mail/v1/mailboxes/purchase/messages")
                                    .header("X-ERP-Access-Token", token))
                    .andExpect(status().isOk());
        }
        assertEquals(0, smtpRawReceived.size());
    }

    @Test
    void otherMailboxesCannotSendOrRead() throws Exception {
        send(POST_BODY.replace("\"purchase\"", "\"unconfigured\""))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
        mvc.perform(
                        get("/mail/v1/mailboxes/unconfigured/messages")
                                .header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
        assertEquals(0, smtpRawReceived.size());
    }

    @Test
    void sendsOnlyOnceUnderConcurrentRequestsWithSameKey() throws Exception {
        var pool = Executors.newFixedThreadPool(4);
        var start = new CountDownLatch(1);
        var futures = new ArrayList<Future<Integer>>();
        for (int i = 0; i < 4; i++) {
            futures.add(
                    pool.submit(() -> {
                        start.await();
                        return send(POST_BODY).andReturn().getResponse().getStatus();
                    }));
        }
        start.countDown();
        for (var future : futures) {
            assertEquals(200, future.get());
        }
        pool.shutdown();
        assertEquals(1, smtpRawReceived.size());
    }

    @Test
    void separatesSmtpRejectFromDroppedResponseAndMapsMailpitFailure() throws Exception {
        smtpMode = SmtpMode.REJECT_RCPT;
        send(POST_BODY)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("FAILED"));

        reset();
        smtpMode = SmtpMode.DROP_AFTER_DATA;
        send(POST_BODY)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("UNKNOWN"));
        assertEquals(1, smtpRawReceived.size());

        mailpitDown = true;
        mvc.perform(get("/mail/v1/messages/" + KEY).header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("MAIL_UNAVAILABLE"));
    }

    @Test
    void filtersInboxToOurAddressAppliesCursorAndResolvesInReplyToAndRaw() throws Exception {
        byte[] rawReply =
                ("From: "
                                + VENDOR
                                + "\r\nTo: "
                                + OUR_ADDRESS
                                + "\r\nSubject: Re: 도담 견적요청\r\n\r\n견적서입니다.\r\n")
                        .getBytes(StandardCharsets.UTF_8);
        store.add(
                new StoredMail(
                        "out-1",
                        KEY + "@mail.dodam.example",
                        OUR_ADDRESS,
                        VENDOR,
                        "도담 견적요청",
                        "2026-12-25T10:00:00Z",
                        null,
                        null,
                        "outbound".getBytes(StandardCharsets.UTF_8)));
        store.add(
                new StoredMail(
                        "in-1",
                        "r1@vendor.example",
                        VENDOR,
                        OUR_ADDRESS,
                        "Re: 1차",
                        "2026-12-25T10:05:00Z",
                        "<" + KEY + "@mail.dodam.example>",
                        null,
                        rawReply));
        store.add(
                new StoredMail(
                        "in-2",
                        "r2@vendor.example",
                        VENDOR,
                        OUR_ADDRESS,
                        "Re: 2차",
                        "2026-12-25T10:10:00Z",
                        "<other@vendor.example>",
                        "<11111111111111111111111111111111@mail.dodam.example> <22222222222222222222222222222222@mail.dodam.example>",
                        rawReply));
        store.add(
                new StoredMail(
                        "in-3",
                        "r3@vendor.example",
                        VENDOR,
                        OUR_ADDRESS,
                        "일반 문의",
                        "2026-12-25T10:15:00Z",
                        "<foreign@other.example>",
                        null,
                        rawReply));

        mvc.perform(get("/mail/v1/mailboxes/purchase/messages").header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.messages.length()").value(3))
                .andExpect(jsonPath("$.data.messages[0].messageId").value("in-1"))
                .andExpect(jsonPath("$.data.messages[0].inReplyTo").value(KEY))
                .andExpect(jsonPath("$.data.messages[1].messageId").value("in-2"))
                .andExpect(
                        jsonPath("$.data.messages[1].inReplyTo")
                                .value("22222222222222222222222222222222"))
                .andExpect(jsonPath("$.data.messages[2].messageId").value("in-3"))
                .andExpect(
                        jsonPath("$.data.messages[2].inReplyTo")
                                .value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.data.nextCursor").value("in-3"));

        // 커서 이후 새 메일만
        mvc.perform(
                        get("/mail/v1/mailboxes/purchase/messages")
                                .param("since", "in-1")
                                .header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.messages.length()").value(2))
                .andExpect(jsonPath("$.data.messages[0].messageId").value("in-2"))
                .andExpect(jsonPath("$.data.nextCursor").value("in-3"));

        // 새 메일 없으면 커서 유지
        mvc.perform(
                        get("/mail/v1/mailboxes/purchase/messages")
                                .param("since", "in-3")
                                .header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.messages.length()").value(0))
                .andExpect(jsonPath("$.data.nextCursor").value("in-3"));

        // 커서가 지워졌으면 전체 반환
        mvc.perform(
                        get("/mail/v1/mailboxes/purchase/messages")
                                .param("since", "deleted-cursor")
                                .header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.messages.length()").value(3))
                .andExpect(jsonPath("$.data.nextCursor").value("in-3"));

        // A-13 원문 조회: 우리 메일함 메일은 200, 다른 사람 앞 메일(out-1)은 404
        var raw =
                mvc.perform(get("/mail/v1/messages/in-1/raw").header("X-ERP-Access-Token", TOKEN))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse();
        assertEquals("message/rfc822", raw.getContentType());
        assertTrue(
                new String(raw.getContentAsByteArray(), StandardCharsets.UTF_8)
                        .contains("견적서입니다."));

        mvc.perform(get("/mail/v1/messages/out-1/raw").header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
        mvc.perform(get("/mail/v1/messages/latest/raw").header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("NOT_FOUND"));
    }

    @Test
    void returnsUnknownWhenSmtpClosesAfterDataWithFinOrPartial25() throws Exception {
        smtpMode = SmtpMode.FIN_AFTER_DATA;
        send(POST_BODY)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("UNKNOWN"));
        mvc.perform(get("/mail/v1/messages/" + KEY).header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SENT"));

        reset();
        smtpMode = SmtpMode.PARTIAL_25_AFTER_DATA;
        send(POST_BODY)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("UNKNOWN"));

        reset();
        smtpMode = SmtpMode.REJECT_DATA_4XX;
        send(POST_BODY)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("FAILED"));
    }

    @Test
    void listsMailWithMissingOrBrokenFromAndAdvancesCursorPastDeletedMail() throws Exception {
        byte[] rawBroken =
                ("To: " + OUR_ADDRESS + "\r\nSubject: 깨진 발신자\r\n\r\n본문\r\n")
                        .getBytes(StandardCharsets.UTF_8);
        store.add(
                new StoredMail(
                        "bad-none",
                        "m1@example.test",
                        "",
                        OUR_ADDRESS,
                        "From 없음",
                        "2026-12-25T10:01:00Z",
                        null,
                        null,
                        rawBroken,
                        null,
                        false));
        store.add(
                new StoredMail(
                        "bad-empty",
                        "m2@example.test",
                        "",
                        OUR_ADDRESS,
                        "빈 꺾쇠",
                        "2026-12-25T10:02:00Z",
                        null,
                        null,
                        rawBroken,
                        "<>",
                        false));
        store.add(
                new StoredMail(
                        "bad-daemon",
                        "m3@example.test",
                        "",
                        OUR_ADDRESS,
                        "데몬",
                        "2026-12-25T10:03:00Z",
                        null,
                        null,
                        rawBroken,
                        "MAILER-DAEMON",
                        false));
        store.add(
                new StoredMail(
                        "bad-broken",
                        "m4@example.test",
                        null,
                        OUR_ADDRESS,
                        "깨진 형식",
                        "2026-12-25T10:04:00Z",
                        null,
                        null,
                        rawBroken,
                        "broken <unclosed",
                        false));
        store.add(
                new StoredMail(
                        "deleted-1",
                        "m5@example.test",
                        VENDOR,
                        OUR_ADDRESS,
                        "지워진 메일",
                        "2026-12-25T10:05:00Z",
                        null,
                        null,
                        rawBroken,
                        null,
                        true));
        store.add(
                new StoredMail(
                        "good-1",
                        "m6@example.test",
                        VENDOR,
                        OUR_ADDRESS,
                        "정상 회신",
                        "2026-12-25T10:06:00Z",
                        "<" + KEY + "@mail.dodam.example>",
                        null,
                        rawBroken,
                        null,
                        false));

        mvc.perform(get("/mail/v1/mailboxes/purchase/messages").header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.messages.length()").value(5))
                .andExpect(jsonPath("$.data.messages[0].messageId").value("bad-none"))
                .andExpect(jsonPath("$.data.messages[0].from").value(""))
                .andExpect(jsonPath("$.data.messages[1].from").value("<>"))
                .andExpect(jsonPath("$.data.messages[2].from").value("MAILER-DAEMON"))
                .andExpect(jsonPath("$.data.messages[3].from").value("broken <unclosed"))
                .andExpect(jsonPath("$.data.messages[4].messageId").value("good-1"))
                .andExpect(jsonPath("$.data.messages[4].inReplyTo").value(KEY))
                .andExpect(jsonPath("$.data.nextCursor").value("good-1"));

        // 커서가 그사이 지워진 메일은 지나간다
        store.removeIf(m -> m.id().equals("good-1"));
        store.add(
                new StoredMail(
                        "deleted-2",
                        "m7@example.test",
                        VENDOR,
                        OUR_ADDRESS,
                        "지워진 메일",
                        "2026-12-25T10:07:00Z",
                        null,
                        null,
                        rawBroken,
                        null,
                        true));
        mvc.perform(
                        get("/mail/v1/mailboxes/purchase/messages")
                                .param("since", "bad-broken")
                                .header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.messages.length()").value(0))
                .andExpect(jsonPath("$.data.nextCursor").value("deleted-2"));

        // A-13으로 깨진 From 메일 원문도 받을 수 있다
        mvc.perform(get("/mail/v1/messages/bad-broken/raw").header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isOk());

        // 메일 서버 자체가 응답하지 않으면 MAIL_UNAVAILABLE
        mailpitDown = true;
        mvc.perform(get("/mail/v1/mailboxes/purchase/messages").header("X-ERP-Access-Token", TOKEN))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("MAIL_UNAVAILABLE"));
    }

    @Test
    void normalizesWhitespaceAndEncodedWordSubjectsForIdempotency() throws Exception {
        List<String> trickySubjects =
                List.of(
                        "  앞뒤 공백 제목  ",
                        "Long   English    subject   with   multiple   spaces   that   might   fold   across   lines",
                        "=?UTF-8?B?7ZWc6riA?=");
        int seq = 0;
        for (String subject : trickySubjects) {
            reset();
            String key = String.format("%032x", ++seq);
            String body =
                    """
                    {"kind":"RFQ","mailboxId":"purchase","to":["%s"],"subject":"%s","body":"%s","attachments":[]}
                    """
                            .formatted(VENDOR, subject, BODY);
            mvc.perform(
                            post("/mail/v1/messages")
                                    .header("X-ERP-Access-Token", TOKEN)
                                    .header("Idempotency-Key", key)
                                    .contentType("application/json")
                                    .content(body))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.status").value("SENT"));
            mvc.perform(
                            post("/mail/v1/messages")
                                    .header("X-ERP-Access-Token", TOKEN)
                                    .header("Idempotency-Key", key)
                                    .contentType("application/json")
                                    .content(body))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.status").value("SENT"));
            assertEquals(1, smtpRawReceived.size(), subject);
            String different = body.replace(subject, "다른 제목");
            mvc.perform(
                            post("/mail/v1/messages")
                                    .header("X-ERP-Access-Token", TOKEN)
                                    .header("Idempotency-Key", key)
                                    .contentType("application/json")
                                    .content(different))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error.code").value("IDEMPOTENCY_CONFLICT"));
        }
    }

    /** 헤더를 잠깐 못 읽으면 멈춘다. 404여도 목록에 남아 있으면 지워진 것이 아니다. */
    @Test
    void inboxStopsInsteadOfSkippingMailWhenHeadersCannotBeRead() throws Exception {
        store.add(
                new StoredMail(
                        "r1",
                        "r1@example.test",
                        VENDOR,
                        OUR_ADDRESS,
                        "회신",
                        "2026-12-25T10:01:00Z",
                        null,
                        null,
                        new byte[0]));
        for (int status : List.of(500, 503, 429, 404)) {
            headersStatus = status;
            inbox().andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.error.code").value("MAIL_UNAVAILABLE"));
        }
        headersStatus = 200;
        for (String broken : List.of("{\"From\":[", "[]")) {
            headersBody = broken;
            inbox().andExpect(status().isServiceUnavailable());
        }
        headersBody = "{}";
        inbox().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.messages[0].messageId").value("r1"));
        store.clear();
        store.add(
                new StoredMail(
                        "r2",
                        "r2@example.test",
                        VENDOR,
                        OUR_ADDRESS,
                        "지워진 회신",
                        "2026-12-25T10:02:00Z",
                        null,
                        null,
                        new byte[0],
                        null,
                        true));
        inbox().andExpect(status().isOk())
                .andExpect(jsonPath("$.data.messages.length()").value(0))
                .andExpect(jsonPath("$.data.nextCursor").value("r2"));
    }

    /** 접속하지 못했으면 나갔을 리 없으므로 FAILED다. 주소 모양이 틀리면 접속하지 않고 422다. */
    @Test
    void mailThatNeverLeftIsFailedNotUnknown() throws Exception {
        smtpMode = SmtpMode.REJECT_GREETING;
        send(POST_BODY)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("FAILED"));
        smtpMode = SmtpMode.ACCEPT;
        int port = mailSender.getPort();
        try (var closed = new ServerSocket(0)) {
            mailSender.setPort(closed.getLocalPort());
            closed.close();
            send(POST_BODY)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.status").value("FAILED"));
        } finally {
            mailSender.setPort(port);
        }
        for (String address : List.of("a..b@x.example", "a.@x.example")) {
            send(POST_BODY.replace(VENDOR, address)).andExpect(status().isUnprocessableContent());
        }
        assertEquals(0, smtpRawReceived.size());
        send(POST_BODY).andExpect(jsonPath("$.data.status").value("SENT"));
    }

    private static String token(String claims) {
        return "header."
                + java.util.Base64.getUrlEncoder()
                        .withoutPadding()
                        .encodeToString(claims.getBytes(StandardCharsets.UTF_8))
                + ".signature";
    }

    private ResultActions inbox() throws Exception {
        return mvc.perform(
                get("/mail/v1/mailboxes/purchase/messages").header("X-ERP-Access-Token", TOKEN));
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
