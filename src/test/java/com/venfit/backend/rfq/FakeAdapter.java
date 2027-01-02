package com.venfit.backend.rfq;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** A-03·05·09~14 및 preflight를 흉내 낸다. 같은 요청 키의 메일은 한 번만 나간다. */
public class FakeAdapter {

    private static final JsonMapper JSON = JsonMapper.builder().build();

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

    private static final String LINES = "{\"lineNo\":\"00001\"},{\"lineNo\":\"00002\"}";
    private static final String PR_RECEIPT =
            "{\"prNo\":\"0010001046\",\"lines\":[{\"lineNo\":\"00001\",\"itemCode\":\"MAT-100110\"}]}";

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

    /** VDF의 A-11은 보낸 시각을 주지 않는다. */
    volatile boolean noSentAt;

    /** VDF가 메일은 보냈지만 견적요청을 발행하지 않았다. */
    volatile boolean unpublished;

    /** VDF가 A-11에 주는 요청 키. 비어 있으면 마지막 A-10의 키, 빈 글자면 주지 않는다. */
    volatile String mailKey;

    public volatile boolean supplierDown;
    public volatile boolean registered;
    public volatile boolean tradable;
    volatile String otherEmail;
    public volatile boolean contactDirectorySupported;

    /** 연락처 디렉토리 미지원·rfqNo 미발행 어댑터 동작 흉내 */
    public volatile boolean dodam;

    volatile String pr;

    /** A-03의 담당 구매자. null이면 주지 않는다. */
    public volatile String buyerEmpNo;

    volatile boolean losePrRequest;
    volatile boolean prLookupDown;
    public volatile boolean losePrResponse;
    volatile boolean partialPrLookup;
    volatile boolean rejectPr;
    volatile boolean refusePrToken;
    volatile boolean brokenPrResponse;
    volatile String registeredPrKey;
    volatile String failRaw;
    volatile boolean inboxDown;
    volatile String submissionsJson;

    /** 오류 응답의 message */
    volatile String errorMessage;

    /** 다른 사업장의 메일이라 ERP가 보여 주지 않는 것. "사번/메일 번호" */
    final Set<String> hidden = ConcurrentHashMap.newKeySet();

    /** 맡은 사업장의 ERP 권한이 없는 사번. 메일은 볼 수 있다. */
    public final Set<String> forbidden = ConcurrentHashMap.newKeySet();

    volatile Runnable duringRaw;
    volatile Runnable duringPr;

    /** A-02와 A-04를 처리하기 전에 부른다. */
    volatile Runnable beforePr;

    /** A-06의 records. DOWN이면 조회 실패, RESTRICTED면 거래 제한, 404면 어댑터가 업체를 찾지 못함 */
    public volatile String trades;

    /** 마지막 A-06의 검색 조건 */
    public volatile String tradeQuery;

    public volatile String orderUnit;

    /** A-01의 data. null이면 orderUnit으로 만든 품목 하나, "403 코드"처럼 적으면 오류 */
    public volatile String items;

    /** 마지막 A-01의 검색 조건 */
    public volatile String itemQuery;

    /** A-01에 답하기 전에 부른다. */
    public volatile Runnable duringItems;

    /** A-14의 검색 조건별 응답. 값이 "503 ERP_UNAVAILABLE"이면 조회 실패다. */
    public final Map<String, String> receiptPages = new ConcurrentHashMap<>();

    public final List<String> receiptQueries = new CopyOnWriteArrayList<>();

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
        receiptPages.clear();
        receiptQueries.clear();
        sent.clear();
        inbox.clear();
        send = "SENT";
        result = "SENT";
        noSentAt = false;
        unpublished = false;
        mailKey = null;
        supplierDown = false;
        registered = true;
        tradable = true;
        otherEmail = null;
        contactDirectorySupported = true;
        dodam = false;
        pr = "APPROVED";
        buyerEmpNo = "P20101";
        losePrRequest = false;
        prLookupDown = false;
        losePrResponse = false;
        partialPrLookup = false;
        rejectPr = false;
        refusePrToken = false;
        brokenPrResponse = false;
        registeredPrKey = null;
        failRaw = null;
        inboxDown = false;
        submissionsJson = "{\"results\":[]}";
        errorMessage = "거절";
        hidden.clear();
        forbidden.clear();
        duringRaw = null;
        duringPr = null;
        beforePr = null;
        trades = "";
        tradeQuery = null;
        orderUnit = "EA";
        items = null;
        itemQuery = null;
        duringItems = null;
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
            itemQuery = ex.getRequestURI().getQuery();
            if (duringItems != null) {
                duringItems.run();
            }
            if (items != null && !items.startsWith("{")) {
                error(ex, Integer.parseInt(items.substring(0, 3)), items.substring(4));
                return;
            }
            data(
                    ex,
                    items != null
                            ? items
                            : "{\"result\":\"SINGLE\",\"items\":[{\"itemCode\":\"MAT-100110\",\"orderUnit\":\""
                                    + orderUnit
                                    + "\"}]}");
        } else if (path.equals("/erp/v1/completed-receipts")) {
            String query = ex.getRequestURI().getQuery();
            receiptQueries.add(query);
            String page = receiptPages.getOrDefault(query, "{\"receipts\":[]}");
            if (page.startsWith("{")) {
                data(ex, page);
            } else {
                error(ex, Integer.parseInt(page.substring(0, 3)), page.substring(4));
            }
        } else if (last.equals("transactions")) {
            tradeQuery = ex.getRequestURI().getQuery();
            if (forbidden.contains(
                    ex.getRequestHeaders().getFirst("X-ERP-Access-Token").replace("token-", ""))) {
                error(ex, 403, "ERP_FORBIDDEN");
            } else if (trades.equals("DOWN")) {
                error(ex, 503, "ERP_UNAVAILABLE");
            } else if (trades.equals("404")) {
                error(ex, 404, "NOT_FOUND");
            } else if (trades.equals("RESTRICTED")) {
                data(ex, "{\"status\":\"RESTRICTED\",\"records\":[]}");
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
        } else if (path.equals("/erp/v1/quotations/preflight")) {
            preflight(ex, body);
        } else if (path.equals("/erp/v1/submissions")) {
            data(ex, submissionsJson);
        } else if (path.equals("/erp/v1/purchase-requests")) {
            if (beforePr != null) {
                beforePr.run();
            }
            if (forbidden.contains(
                    ex.getRequestHeaders().getFirst("X-ERP-Access-Token").replace("token-", ""))) {
                error(ex, 403, "ERP_FORBIDDEN");
            } else if ("POST".equals(ex.getRequestMethod())) {
                if (rejectPr) {
                    error(ex, 422, "VALIDATION_FAILED");
                } else if (refusePrToken) {
                    error(ex, 401, "AUTH_REQUIRED");
                } else if (losePrRequest) {
                    error(ex, 503, "ERP_UNAVAILABLE");
                } else {
                    registeredPrKey = ex.getRequestHeaders().getFirst("Idempotency-Key");
                    if (losePrResponse) {
                        error(ex, 503, "ERP_UNAVAILABLE");
                    } else if (brokenPrResponse) {
                        reply(
                                ex,
                                200,
                                "application/json",
                                "{\"data\":".getBytes(StandardCharsets.UTF_8));
                    } else {
                        data(ex, PR_RECEIPT);
                    }
                }
            } else if (prLookupDown) {
                error(ex, 503, "ERP_UNAVAILABLE");
            } else if (registeredPrKey != null
                    && ("requestKey=" + registeredPrKey).equals(ex.getRequestURI().getRawQuery())) {
                data(
                        ex,
                        partialPrLookup
                                ? "{\"found\":true,\"prNo\":\"0010001046\",\"lines\":[]}"
                                : PR_RECEIPT.replaceFirst("\\{", "{\"found\":true,"));
            } else {
                data(ex, "{\"found\":false}");
            }
        } else if (path.startsWith("/erp/v1/purchase-requests/")) {
            if (duringPr != null) {
                duringPr.run();
            }
            switch (pr) {
                case "APPROVED" ->
                        pr(
                                ex,
                                last,
                                registeredPrKey == null
                                        ? LINES
                                        : "{\"lineNo\":\"00001\",\"itemCode\":\"MAT-100110\",\"status\":\"Approved\"}",
                                "{\"ready\":true}");
                case "CLOSED" -> pr(ex, last, LINES, "{\"ready\":false,\"reason\":\"CLOSED\"}");
                case "NO_CONDITION" -> pr(ex, last, LINES, "null");
                case "DELETED" ->
                        pr(
                                ex,
                                last,
                                LINES.replace("\"00001\"", "\"00001\",\"deleted\":true"),
                                "{\"ready\":false,\"reason\":\"DELETED\"}");
                case "ALL_DELETED" ->
                        pr(
                                ex,
                                last,
                                LINES.replace("}", ",\"deleted\":true}"),
                                "{\"ready\":false,\"reason\":\"DELETED\"}");
                case "ONLY_FIRST_DELETED" ->
                        pr(
                                ex,
                                last,
                                "{\"lineNo\":\"00001\",\"deleted\":true}",
                                "{\"ready\":false,\"reason\":\"DELETED\"}");
                case "ONLY_SECOND_DELETED" ->
                        pr(
                                ex,
                                last,
                                "{\"lineNo\":\"00002\",\"deleted\":true}",
                                "{\"ready\":false,\"reason\":\"DELETED\"}");
                case "NOT_FOUND" -> error(ex, 404, "NOT_FOUND");
                case "OTHER_PR" -> pr(ex, "0010009999", LINES, "{\"ready\":true}");
                case "NO_LINE" -> pr(ex, last, "", "{\"ready\":true}");
                case "VDF_MIXED" ->
                        pr(
                                ex,
                                last,
                                "{\"lineNo\":\"00001\",\"status\":\"Approved\"},{\"lineNo\":\"00002\",\"status\":\"Awaiting Approval\"}",
                                "{\"ready\":false}");
                case "VDF_APPROVED" ->
                        pr(
                                ex,
                                last,
                                "{\"lineNo\":\"00001\",\"status\":\"Approved\"},{\"lineNo\":\"00002\",\"status\":\"Awaiting Approval\",\"deleted\":true}",
                                "{\"ready\":true}");
                case "FORBIDDEN" -> error(ex, 403, "ERP_FORBIDDEN");
                // 상태가 401이면 토큰을 새로 받아 다시 부르므로 코드로만 알린다.
                case "AUTH_REQUIRED" -> error(ex, 403, "AUTH_REQUIRED");
                case "DOWN" -> error(ex, 503, "ERP_UNAVAILABLE");
                default -> pr(ex, last, LINES, "{\"ready\":false,\"reason\":\"NOT_APPROVED\"}");
            }
        } else if (path.equals("/mail/v1/messages")) {
            send(ex, body);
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
        } else if (result.startsWith("4")) {
            error(ex, Integer.parseInt(result.split(" ")[0]), result.split(" ")[1]);
        } else if (last.length() == 32 && !dodam) {
            error(ex, 422, "VALIDATION_FAILED"); // VDF는 요청 키로 메일을 찾지 못한다
        } else if (last.length() == 32 && !sent.containsKey(last)) {
            data(ex, "{\"messageId\":\"" + last + "\",\"status\":\"UNKNOWN\"}");
        } else {
            String rfqNoField =
                    "SENT".equals(result) && !dodam && !unpublished
                            ? ",\"rfqNo\":\"700000000" + last + "\""
                            : "";
            String owner =
                    mailKey != null || sends().isEmpty()
                            ? Objects.toString(mailKey, "")
                            : sends().getLast().key();
            data(
                    ex,
                    "{\"messageId\":\""
                            + last
                            + "\",\"status\":\""
                            + result
                            + "\""
                            + rfqNoField
                            + (dodam || owner.isEmpty() ? "" : ",\"requestKey\":\"" + owner + "\"")
                            + (noSentAt ? "}" : ",\"sentAt\":\"2026-12-26T01:02:03Z\"}"));
        }
    }

    private void pr(HttpExchange ex, String prNo, String lines, String condition)
            throws IOException {
        data(
                ex,
                "{\"prNo\":\""
                        + prNo
                        + (buyerEmpNo == null ? "" : "\",\"buyerEmpNo\":\"" + buyerEmpNo)
                        + "\",\"lines\":["
                        + lines
                        + "],\"erpCondition\":"
                        + condition
                        + "}");
    }

    private void preflight(HttpExchange ex, String body) throws IOException {
        JsonNode root = JSON.readTree(body);
        var items = new ArrayList<String>();
        for (JsonNode q : root.path("quotes")) {
            String code = q.path("supplierCode").asString();
            String rfqNo =
                    q.path("rfqNo").isNull() || q.path("rfqNo").isMissingNode()
                            ? null
                            : q.path("rfqNo").asString();
            boolean eligible = dodam || (rfqNo != null && !rfqNo.isBlank());
            items.add(
                    "{\"supplierCode\":\""
                            + code
                            + "\",\"eligible\":"
                            + eligible
                            + (eligible ? "" : ",\"reason\":\"RFQ_NOT_PUBLISHED\"")
                            + "}");
        }
        data(ex, "{\"results\":[" + String.join(",", items) + "]}");
    }

    private void supplier(HttpExchange ex, String bizNo) throws IOException {
        if (supplierDown) {
            error(ex, 503, "ERP_UNAVAILABLE");
            return;
        }
        boolean directory = contactDirectorySupported && !dodam;
        String[] supplier = SUPPLIERS.get(bizNo);
        data(
                ex,
                !registered
                        ? "{\"registered\":false,\"tradable\":false,\"contactDirectorySupported\":"
                                + directory
                                + ",\"contacts\":[]}"
                        : "{\"supplierCode\":\""
                                + supplier[0]
                                + "\",\"registered\":true,\"tradable\":"
                                + tradable
                                + ",\"contactDirectorySupported\":"
                                + directory
                                + ",\"contacts\":"
                                + (!directory
                                        ? "[]}"
                                        : "[{\"contactCode\":\"S1\",\"name\":\"영업\",\"email\":\""
                                                + (otherEmail == null ? supplier[1] : otherEmail)
                                                + "\"}]}"));
    }

    private void send(HttpExchange ex, String body) throws IOException {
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
        if (!dodam && !body.isBlank()) {
            JsonNode req = JSON.readTree(body);
            String kind = req.path("kind").asString("");
            boolean hasRfqNo =
                    !req.path("rfqNo").isNull()
                            && !req.path("rfqNo").isMissingNode()
                            && !req.path("rfqNo").asString("").isBlank();
            if (!"RFQ".equals(kind) && !hasRfqNo) {
                error(ex, 409, "ERP_NOT_READY");
                return;
            }
        }
        if (mode.equals("LOST")) {
            ex.close();
            return;
        }
        if (dodam && mode.equals("UNKNOWN")) {
            data(
                    ex,
                    "{\"messageId\":\""
                            + key
                            + "\",\"status\":\"UNKNOWN\"}"); // 도담은 메일 번호로 요청 키를 준다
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

    private void error(HttpExchange ex, int status, String code) throws IOException {
        error(ex, status, code, "");
    }

    private void error(HttpExchange ex, int status, String code, String details)
            throws IOException {
        reply(
                ex,
                status,
                "application/json",
                ("{\"error\":{\"code\":\""
                                + code
                                + "\",\"message\":\""
                                + errorMessage
                                + "\",\"details\":["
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
