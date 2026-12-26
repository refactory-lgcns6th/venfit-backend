package com.venfit.backend.rfq;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/** A-03·05·10~13을 흉내 낸다. VDF처럼 같은 요청 키의 메일은 한 번만 나간다. */
public class FakeAdapter {

    public record Call(String method, String path, String key, String token, String body) {}

    public record Mail(String id, String from, String inReplyTo, byte[] raw, String receivedAt) {

        public Mail(String id, String from, String inReplyTo, byte[] raw) {
            this(id, from, inReplyTo, raw, "2026-12-26T03:00:00Z");
        }
    }

    static final Map<String, String[]> SUPPLIERS =
            Map.of(
                    "0000001014",
                    new String[] {"V14", "sales@v14.example"},
                    "0000001001",
                    new String[] {"V01", "sales@hangyeol.example"},
                    "0000001016",
                    new String[] {"V16", "sales@v16.example"});

    public final List<Call> calls = new CopyOnWriteArrayList<>();

    /** 요청 키별로 실제로 나간 메일 번호 */
    final Map<String, String> sent = new ConcurrentHashMap<>();

    final List<Mail> inbox = new CopyOnWriteArrayList<>();

    /**
     * 다음 A-10이 할 일. SENT, FAILED, QUEUED, UNKNOWN, DROP(보낸 뒤 연결 끊음), LOST(보내지 못하고 끊음), 또는 "422 코드
     * 상세"
     */
    public volatile String send;

    /** A-11의 상태 */
    volatile String result;

    volatile boolean supplierDown;
    volatile boolean registered;
    volatile boolean tradable;
    volatile String otherEmail;

    /** 도담: 거래처에 담당자가 없고 메일이 나가도 rfqNo가 없다. */
    volatile boolean dodam;

    volatile String pr;
    volatile String failRaw;
    volatile boolean inboxDown;

    /** 다른 사업장의 메일이라 ERP가 보여 주지 않는 것. "사번/메일 번호" */
    final Set<String> hidden = ConcurrentHashMap.newKeySet();

    volatile Runnable duringRaw;
    volatile Runnable duringPr;

    /** A-06의 records. DOWN이면 조회 실패 */
    public volatile String trades;

    public volatile String orderUnit;
    private final HttpServer server;

    FakeAdapter() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.setExecutor(
                Executors.newCachedThreadPool(r -> {
                    Thread thread = new Thread(r);
                    thread.setDaemon(true);
                    return thread;
                }));
        server.createContext("/", this::handle);
        server.start();
        reset();
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    void reset() {
        calls.clear();
        sent.clear();
        inbox.clear();
        send = "SENT";
        result = "SENT";
        supplierDown = false;
        registered = true;
        tradable = true;
        otherEmail = null;
        dodam = false;
        pr = "APPROVED";
        failRaw = null;
        inboxDown = false;
        hidden.clear();
        duringRaw = null;
        duringPr = null;
        trades = "";
        orderUnit = "EA";
    }

    public List<Call> sends() {
        return calls.stream()
                .filter(c -> c.method.equals("POST") && c.path.equals("/mail/v1/messages"))
                .toList();
    }

    public long count(String method, String pathPart) {
        return calls.stream()
                .filter(c -> c.method.equals(method) && c.path.contains(pathPart))
                .count();
    }

    private void handle(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        calls.add(
                new Call(
                        ex.getRequestMethod(),
                        path,
                        ex.getRequestHeaders().getFirst("Idempotency-Key"),
                        ex.getRequestHeaders().getFirst("X-ERP-Access-Token"),
                        body));
        String last = path.substring(path.lastIndexOf('/') + 1);
        if (path.equals("/erp/v1/items")) {
            data(
                    ex,
                    "{\"result\":\"FOUND\",\"items\":[{\"itemCode\":\"MAT-100110\",\"orderUnit\":\""
                            + orderUnit
                            + "\"}]}");
        } else if (last.equals("transactions")) {
            if (trades.equals("DOWN")) {
                error(ex, 503, "ERP_UNAVAILABLE");
            } else {
                data(
                        ex,
                        "{\"status\":\""
                                + (trades.isEmpty() ? "NONE" : "FOUND")
                                + "\",\"records\":["
                                + trades
                                + "]}");
            }
        } else if (path.startsWith("/erp/v1/suppliers/")) {
            supplier(ex, last);
        } else if (path.startsWith("/erp/v1/purchase-requests/")) {
            if (duringPr != null) {
                duringPr.run();
            }
            switch (pr) {
                case "APPROVED" ->
                        data(
                                ex,
                                "{\"prNo\":\""
                                        + last
                                        + "\",\"lines\":[],\"erpCondition\":{\"ready\":true}}");
                case "DOWN" -> error(ex, 503, "ERP_UNAVAILABLE");
                default ->
                        data(
                                ex,
                                "{\"prNo\":\""
                                        + last
                                        + "\",\"lines\":[],\"erpCondition\":{\"ready\":false,\"reason\":\"NOT_APPROVED\"}}");
            }
        } else if (path.equals("/mail/v1/messages")) {
            send(ex);
        } else if (path.endsWith("/raw")) {
            String id = path.split("/")[4];
            if (duringRaw != null) {
                duringRaw.run();
            }
            if (id.equals(failRaw)) {
                error(ex, 503, "MAIL_UNAVAILABLE");
            } else {
                reply(
                        ex,
                        200,
                        "message/rfc822",
                        inbox.stream().filter(m -> m.id.equals(id)).findFirst().orElseThrow().raw);
            }
        } else if (path.startsWith("/mail/v1/mailboxes/")) {
            inbox(ex);
        } else if (result.equals("DOWN")) {
            error(ex, 503, "MAIL_UNAVAILABLE");
        } else {
            data(
                    ex,
                    "{\"messageId\":\""
                            + last
                            + "\",\"status\":\""
                            + result
                            + "\",\"sentAt\":\"2026-12-26T01:02:03Z\"}");
        }
    }

    private void supplier(HttpExchange ex, String bizNo) throws IOException {
        if (supplierDown) {
            error(ex, 503, "ERP_UNAVAILABLE");
            return;
        }
        String[] supplier = SUPPLIERS.get(bizNo);
        data(
                ex,
                !registered
                        ? "{\"registered\":false,\"tradable\":false,\"contacts\":[]}"
                        : "{\"supplierCode\":\""
                                + supplier[0]
                                + "\",\"registered\":true,\"tradable\":"
                                + tradable
                                + ",\"contacts\":"
                                + (dodam
                                        ? "[]}"
                                        : "[{\"contactCode\":\"S1\",\"name\":\"영업\",\"email\":\""
                                                + (otherEmail == null ? supplier[1] : otherEmail)
                                                + "\"}]}"));
    }

    private void send(HttpExchange ex) throws IOException {
        String key = ex.getRequestHeaders().getFirst("Idempotency-Key");
        String mode = send;
        if (mode.startsWith("4")) {
            String[] part = mode.split(" ");
            error(
                    ex,
                    Integer.parseInt(part[0]),
                    part[1],
                    part.length > 2 ? "\"" + part[2] + "\"" : "");
            return;
        }
        if (mode.equals("LOST")) {
            ex.close();
            return;
        }
        String id;
        synchronized (sent) {
            id = sent.computeIfAbsent(key, k -> String.valueOf(sent.size() + 1));
        }
        if (mode.equals("DROP")) {
            ex.close();
            return;
        }
        data(
                ex,
                "{\"messageId\":\""
                        + id
                        + "\",\"status\":\""
                        + mode
                        + "\""
                        + (mode.equals("SENT") && !dodam
                                ? ",\"rfqNo\":\"700000000" + id + "\""
                                : "")
                        + "}");
    }

    private void inbox(HttpExchange ex) throws IOException {
        if (inboxDown) {
            error(ex, 503, "MAIL_UNAVAILABLE");
            return;
        }
        String query = ex.getRequestURI().getRawQuery();
        var since = Pattern.compile("since=(\\d+)").matcher(query == null ? "" : query);
        int from = since.find() ? Integer.parseInt(since.group(1)) : 0;
        var items = new ArrayList<String>();
        int next = from;
        for (Mail mail : inbox) {
            int id = Integer.parseInt(mail.id);
            if (id > from
                    && !hidden.contains(
                            ex.getRequestHeaders()
                                            .getFirst("X-ERP-Access-Token")
                                            .replace("token-", "")
                                    + "/"
                                    + mail.id)) {
                items.add(
                        "{\"messageId\":\""
                                + mail.id
                                + "\",\"from\":\""
                                + mail.from
                                + "\",\"subject\":\"RE: 견적 요청\",\"receivedAt\":\""
                                + mail.receivedAt
                                + "\""
                                + (mail.inReplyTo == null
                                        ? ""
                                        : ",\"inReplyTo\":\"" + mail.inReplyTo + "\"")
                                + "}");
                next = Math.max(next, id);
            }
        }
        data(
                ex,
                "{\"messages\":[" + String.join(",", items) + "],\"nextCursor\":\"" + next + "\"}");
    }

    private static void data(HttpExchange ex, String json) throws IOException {
        reply(
                ex,
                200,
                "application/json",
                ("{\"data\":" + json + "}").getBytes(StandardCharsets.UTF_8));
    }

    private static void error(HttpExchange ex, int status, String code) throws IOException {
        error(ex, status, code, "");
    }

    private static void error(HttpExchange ex, int status, String code, String details)
            throws IOException {
        reply(
                ex,
                status,
                "application/json",
                ("{\"error\":{\"code\":\""
                                + code
                                + "\",\"message\":\"거절\",\"details\":["
                                + details
                                + "],\"traceId\":\"\"}}")
                        .getBytes(StandardCharsets.UTF_8));
    }

    private static void reply(HttpExchange ex, int status, String type, byte[] body)
            throws IOException {
        ex.getResponseHeaders().add("Content-Type", type);
        ex.sendResponseHeaders(status, body.length);
        ex.getResponseBody().write(body);
        ex.close();
    }
}
