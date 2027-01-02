package com.venfit.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import com.venfit.backend.agentclient.StaleRecommendationRuns;
import com.venfit.backend.common.ToolCallers;
import com.venfit.backend.common.ToolRun;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.catalina.connector.Connector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.json.JsonMapper;

/** 도구 API의 실제 확인. 쿠버네티스와 로그인 서버만 가짜다. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE) // 요청을 찍으면 토큰이 출력에 남는다
@Sql("/seed/common-test.sql")
@ExtendWith(OutputCaptureExtension.class)
class ToolAccessTests {

    static final FakeIdp IDP = new FakeIdp();

    static final String AGENT = "system:serviceaccount:venfit-agent:agent";

    static final String LINE = "10000000-0000-4000-8000-000000000011";

    static final String TOOL = "/tools/v1/purchase-request-lines/" + LINE + "/comparisons";

    @TempDir static Path account;

    static HttpServer kubernetes;

    /** 0이면 답하지 않고, 1이면 본문을 보내다가 연결을 끊는다. */
    static volatile int reviewStatus;

    /** 남은 수만큼 먼저 500으로 답한다. */
    static final AtomicInteger reviewFailures = new AtomicInteger();

    static final AtomicInteger reviews = new AtomicInteger();

    static volatile String review;

    static volatile String asked;

    static volatile String askedBy;

    static final String REQUEST = "10000000-0000-4000-8000-000000000001";

    static volatile int erpStatus;

    static volatile String erpAnswer;

    static volatile String erpQuery;

    static volatile String erpToken;

    static volatile String erpTrace;

    @Autowired MockMvc mvc;

    @Autowired JdbcClient jdbc;

    @Autowired StaleRecommendationRuns staleRuns;

    @Autowired LoginSessions sessions;

    @Autowired Idp idp;

    @Autowired ServletWebServerApplicationContext server;

    @Autowired JsonMapper json;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping mappings;

    @LocalServerPort int port;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws IOException {
        Files.writeString(account.resolve("token"), "backend-own-token\n");
        kubernetes = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        kubernetes.createContext(
                "/apis/authentication.k8s.io/v1/tokenreviews",
                x -> {
                    asked = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    askedBy = x.getRequestHeaders().getFirst("Authorization");
                    reviews.incrementAndGet();
                    boolean fails = reviewFailures.getAndUpdate(n -> Math.max(0, n - 1)) > 0;
                    if (reviewStatus == 0) {
                        x.close();
                        return;
                    }
                    byte[] body = review.getBytes(StandardCharsets.UTF_8);
                    x.getResponseHeaders().add("Content-Type", "application/json");
                    boolean cut = reviewStatus == 1;
                    x.sendResponseHeaders(
                            fails ? 500 : cut ? 201 : reviewStatus, body.length + (cut ? 1 : 0));
                    x.getResponseBody().write(body);
                    x.close();
                });
        kubernetes.createContext(
                "/erp/v1/items",
                x -> {
                    erpQuery = x.getRequestURI().getQuery();
                    erpToken = x.getRequestHeaders().getFirst("X-ERP-Access-Token");
                    erpTrace = x.getRequestHeaders().getFirst("X-Trace-Id");
                    byte[] body = erpAnswer.getBytes(StandardCharsets.UTF_8);
                    x.getResponseHeaders().add("Content-Type", "application/json");
                    x.sendResponseHeaders(erpStatus, body.length);
                    x.getResponseBody().write(body);
                    x.close();
                });
        kubernetes.start();
        registry.add(
                "spring.http.serviceclient.erp.base-url",
                () -> "http://127.0.0.1:" + kubernetes.getAddress().getPort());
        registry.add("venfit.auth.issuer", IDP::issuer);
        registry.add("venfit.auth.base-url", () -> "https://localhost:8000");
        registry.add(
                "venfit.tools.kubernetes-url",
                () -> "http://127.0.0.1:" + kubernetes.getAddress().getPort());
        registry.add("venfit.tools.service-account", account::toString);
    }

    @BeforeEach
    void ready() {
        IDP.reset();
        reviewStatus = 201;
        reviewFailures.set(0);
        reviews.set(0);
        review = reviewed(true, AGENT, "venfit-backend-tools");
        jdbc.sql("DELETE FROM venfit_auth.login_session").update();
        login();
        erp(200, "{\"data\":{\"result\":\"NONE\",\"items\":[]}}");
        erpQuery = null;
        erpTrace = null;
    }

    @Test
    void agentCallsForTheEmployeeWhoStartedTheRun() throws Exception {
        UUID run = run("RUNNING", "P20101", LINE);
        // 비교표가 아직 없다는 도구의 답까지 왔는지는 실행 정보가 붙었는지로 본다
        call(run).andExpect(request().attribute(ToolRun.NAME, new ToolRun(run, "CHAT", "P20101")));
        assertThat(asked).contains("\"token\":\"agent-token\"", "venfit-backend-tools");
        assertThat(askedBy).isEqualTo("Bearer backend-own-token");
    }

    @Test
    void runWithoutLineIsLimitedToTheEmployeesLines() throws Exception {
        UUID run = run("RUNNING", "P20101", null);
        call(run).andExpect(request().attribute(ToolRun.NAME, new ToolRun(run, "CHAT", "P20101")));
        jdbc.sql("UPDATE venfit.purchase_request SET buyer_emp_no = 'P99999'").update();
        refused(call(run), 404, "NOT_FOUND");
    }

    @Test
    void eachPortServesOnlyItsOwnApi() throws Exception {
        UUID run = run("RUNNING", "P20101", LINE);
        assertThat(send(port, TOOL, run)).isIn(401, 403, 404);
        assertThat(asked).isNull();
        for (String path : List.of("/api/v1/me", LoginController.LOGIN, "/readyz", "/")) {
            assertThat(send(toolPort(), path, run)).as(path).isEqualTo(404);
        }
        send(toolPort(), TOOL, run);
        assertThat(asked).isNotNull();
        assertThat(send(port, "/readyz", run)).isEqualTo(200);
    }

    @Test
    void callerMustBeTheAgentService(CapturedOutput output) throws Exception {
        UUID run = run("RUNNING", "P20101", LINE);
        for (String header : List.of("", "Bearer ", "Bearer   ")) {
            refused(
                    mvc.perform(tool(run).header("Authorization", header)),
                    403,
                    "ACTION_NOT_ALLOWED");
        }
        assertThat(asked).isNull();
        for (String answer :
                List.of(
                        reviewed(false, AGENT, "venfit-backend-tools"),
                        reviewed(true, AGENT, "venfit-agent-api"),
                        reviewed(
                                true,
                                "system:serviceaccount:venfit-app:backend",
                                "venfit-backend-tools"),
                        "{\"status\":{\"authenticated\":true}}",
                        "{\"status\":{\"user\":{},\"error\":\"invalid bearer token\"}}",
                        "{}")) {
            review = answer;
            refused(call(run), 403, "ACTION_NOT_ALLOWED");
        }
        assertThat(output).doesNotContain("agent-token", "backend-own-token");
    }

    @ParameterizedTest
    @CsvSource({"401, 1", "403, 1", "500, 2", "0, 2", "1, 2"})
    void toolsStopWhenTheCallerCannotBeChecked(int status, int calls, CapturedOutput output)
            throws Exception {
        reviewStatus = status;
        review = "{\"message\":\"agent-token\"}";
        refused(call(run("RUNNING", "P20101", LINE)), 503, "POLICY_UNAVAILABLE");
        assertThat(reviews).hasValue(calls);
        assertThat(output).contains("TokenReview").doesNotContain("agent-token");
    }

    @Test
    void callerIsCheckedOnceMoreAfterATemporaryFailure() throws Exception {
        reviewFailures.set(1);
        UUID run = run("RUNNING", "P20101", LINE);
        call(run).andExpect(request().attribute(ToolRun.NAME, new ToolRun(run, "CHAT", "P20101")));
        assertThat(reviews).hasValue(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PENDING", "DONE", "FAILED", "STOPPED", "HELD"})
    void runMustBeInProgress(String state) throws Exception {
        refused(call(run(state, "P20101", LINE)), 403, "ACTION_NOT_ALLOWED");
    }

    @Test
    void unknownRunAndOtherLineAreNotFound() throws Exception {
        refused(call(UUID.randomUUID()), 404, "NOT_FOUND");
        UUID run = run("RUNNING", "P20101", LINE);
        UUID otherTenant = run("RUNNING", "P20101", null);
        jdbc.sql(
                        "UPDATE venfit.task_run SET tenant_id = '00000000-0000-4000-8000-0000000000c2' WHERE task_run_id = ?")
                .param(otherTenant)
                .update();
        refused(call(otherTenant), 404, "NOT_FOUND");
        // 같은 담당자의 다른 품목행
        UUID second = secondLine();
        MockHttpServletRequestBuilder other =
                get(TOOL.replace(LINE, second.toString()))
                        .header("Authorization", "Bearer agent-token")
                        .header("X-Run-Id", run)
                        .header("X-Agent-Id", "quotation")
                        .header("X-Pr-Line-Id", second);
        refused(mvc.perform(onToolPort(other)), 404, "NOT_FOUND");
        refused(
                mvc.perform(onToolPort(get(TOOL).header("Authorization", "Bearer agent-token"))),
                422,
                "VALIDATION_FAILED");
    }

    @ParameterizedTest
    @CsvSource({"requester", "metadata", "QUOTATION", "made-up", "''"})
    void agentMustBeAllowedToUseTheTool(String agent) throws Exception {
        UUID run = run("RUNNING", "P20101", LINE);
        refused(mvc.perform(tool(run, agent)), 403, "ACTION_NOT_ALLOWED");
    }

    @ParameterizedTest
    @CsvSource({"MAIL_RECEIVED, QUOTE_COMPARE", "SCHEDULE, QUOTE_COMPARE"})
    void automaticRunUsesTheToolsOfItsTaskWithoutALogin(String kind, String task) throws Exception {
        jdbc.sql("DELETE FROM venfit_auth.login_session").update();
        UUID run = run("RUNNING", "SYSTEM", LINE, kind, task);
        call(run).andExpect(request().attribute(ToolRun.NAME, new ToolRun(run, task, "SYSTEM")));
        refused(mvc.perform(tool(run, "metadata")), 403, "ACTION_NOT_ALLOWED");
        jdbc.sql("UPDATE venfit.task_run SET status = 'DONE', ended_at = now()").update();
        refused(call(run), 403, "ACTION_NOT_ALLOWED");
    }

    /** 다른 작업, 정해지지 않은 작업, 직원이 시작한 실행. */
    @ParameterizedTest
    @CsvSource({
        "ERP_EVENT, VENDOR_RECOMMEND",
        "MAIL_RECEIVED, QUOTE_EXTRACT",
        "SCHEDULE, REMINDER_DRAFT",
        "SCHEDULE, NEW_TASK",
        "USER_ACTION, QUOTE_COMPARE",
        "CHAT_TURN, QUOTE_COMPARE"
    })
    void automaticRunCannotUseOtherTools(String kind, String task) throws Exception {
        refused(call(run("RUNNING", "SYSTEM", LINE, kind, task)), 403, "ACTION_NOT_ALLOWED");
    }

    @Test
    void automaticRunNeedsItsOwnLine() throws Exception {
        refused(
                call(run("RUNNING", "SYSTEM", null, "SCHEDULE", "QUOTE_COMPARE")),
                404,
                "NOT_FOUND");
        refused(call(run("RUNNING", null, LINE)), 404, "NOT_FOUND");
    }

    @Test
    void revokedLoginStopsTheNextToolCall() throws Exception {
        UUID run = run("RUNNING", "P20101", LINE);
        call(run).andExpect(request().attribute(ToolRun.NAME, new ToolRun(run, "CHAT", "P20101")));
        IDP.failure = 500;
        IDP.failureCode = "server_error";
        refused(call(run), 503, "ERP_UNAVAILABLE");
        IDP.failure = 400;
        IDP.failureCode = "invalid_grant";
        refused(call(run), 401, "AUTH_REQUIRED");
    }

    @Test
    void employeesRunDoesNotBecomeAutomaticWhenTheLoginEnds() throws Exception {
        jdbc.sql("DELETE FROM venfit_auth.login_session").update();
        refused(
                call(run("RUNNING", "P20101", LINE, "USER_ACTION", "QUOTE_COMPARE")),
                401,
                "AUTH_REQUIRED");
    }

    @Test
    void employeeMustStillBeLoggedInWithTheRole() throws Exception {
        UUID run = run("RUNNING", "P20101", LINE);
        IDP.roles = List.of("REQUESTER");
        jdbc.sql("DELETE FROM venfit_auth.login_session").update();
        login();
        refused(call(run), 404, "NOT_FOUND");
        jdbc.sql(
                        "UPDATE venfit_auth.login_session SET created_at = now() - interval '1 hour', last_activity_at = now() - interval '31 minutes'")
                .update();
        refused(call(run), 401, "AUTH_REQUIRED");
    }

    @Test
    void agentWorkRenewsTheTokenButNotTheSession() throws Exception {
        UUID run = run("RUNNING", "P20101", LINE);
        jdbc.sql("DELETE FROM venfit_auth.login_session").update();
        IDP.life = -120;
        login();
        jdbc.sql(
                        "UPDATE venfit_auth.login_session SET created_at = now() - interval '1 hour', last_activity_at = now() - interval '20 minutes'")
                .update();
        IDP.life = 300;
        call(run).andExpect(request().attribute(ToolRun.NAME, new ToolRun(run, "CHAT", "P20101")));
        assertThat(
                        jdbc.sql(
                                        "SELECT last_activity_at < now() - interval '19 minutes' FROM venfit_auth.login_session")
                                .query(Boolean.class)
                                .single())
                .isTrue();
    }

    /** 도구가 허용한 에이전트(negotiation, handoff)라도 그 작업을 맡지 않았으면 쓸 수 없다. */
    @ParameterizedTest
    @CsvSource({
        "RFQ_DRAFT, negotiation, false",
        "QUOTE_COMPARE, handoff, false",
        "NEGO_TARGET, quotation, false",
        "VENDOR_RECOMMEND, quotation, false",
        "NEW_TASK, quotation, false",
        "QUOTE_COMPARE, quotation, true",
        "NEGO_TARGET, negotiation, true",
        "FINAL_REVIEW, handoff, true",
        "CHAT, negotiation, true"
    })
    void agentMustBeInChargeOfTheTask(String task, String agent, boolean allowed) throws Exception {
        UUID run = run("RUNNING", "P20101", LINE, "USER_ACTION", task);
        if (allowed) {
            mvc.perform(tool(run, agent))
                    .andExpect(request().attribute(ToolRun.NAME, new ToolRun(run, task, "P20101")));
        } else {
            refused(mvc.perform(tool(run, agent)), 403, "ACTION_NOT_ALLOWED");
        }
    }

    /** T-09는 명세의 호출자에게만 답한다. */
    @ParameterizedTest
    @CsvSource({
        "P20101, CHAT, buyer, true",
        "P20101, CHAT, recommendation, true",
        "P20101, CHAT, metadata, true",
        "P20101, FINAL_REVIEW, handoff, true",
        "SYSTEM, VENDOR_RECOMMEND, metadata, true",
        "P20101, CHAT, requester, false",
        "P20101, CHAT, intake, false",
        "P20101, CHAT, quotation, false",
        "P20101, CHAT, negotiation, false",
        "SYSTEM, QUOTE_EXTRACT, event, false"
    })
    void vendorMetaAnswersOnlyItsCallers(String actor, String task, String agent, boolean allowed)
            throws Exception {
        String kind = "SYSTEM".equals(actor) ? "ERP_EVENT" : "USER_ACTION";
        var result =
                mvc.perform(
                        onToolPort(
                                get("/tools/v1/vendors/1014/meta?metaCodes=company_name")
                                        .header("Authorization", "Bearer agent-token")
                                        .header("X-Run-Id", run("RUNNING", actor, LINE, kind, task))
                                        .header("X-Agent-Id", agent)
                                        .header("X-Pr-Line-Id", LINE)));
        if (allowed) {
            result.andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.values[0].value").value("유니진공"));
        } else {
            refused(result, 403, "ACTION_NOT_ALLOWED");
        }
    }

    /** 인증을 거친 도구가 실제로 답하는지. 자동 작업은 로그인한 직원이 없어도 된다. */
    @Test
    void theToolAnswersBothTheEmployeesRunAndTheAutomaticRun() throws Exception {
        UUID rfq =
                jdbc.sql(
                                """
                                INSERT INTO venfit.rfq (tenant_id, purchase_request_line_id, rfq_type, snapshot, reply_deadline, created_by, status)
                                SELECT tenant_id, purchase_request_line_id, 'STANDARD', '{}'::jsonb, now(), 'P20101', 'OPEN'
                                FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?::uuid RETURNING rfq_id
                                """)
                        .param(LINE)
                        .query(UUID.class)
                        .single();
        UUID employee = run("RUNNING", "P20101", LINE);
        replies(employee, rfq).andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
        jdbc.sql("DELETE FROM venfit_auth.login_session").update();
        UUID automatic = run("RUNNING", "SYSTEM", LINE, "SCHEDULE", "REMINDER_DRAFT");
        replies(automatic, rfq).andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
    }

    private ResultActions replies(UUID run, UUID rfq) throws Exception {
        return mvc.perform(
                onToolPort(
                        get("/tools/v1/rfqs/" + rfq + "/replies")
                                .header("Authorization", "Bearer agent-token")
                                .header("X-Run-Id", run)
                                .header("X-Agent-Id", "quotation")
                                .header("X-Pr-Line-Id", LINE)));
    }

    @ParameterizedTest
    @CsvSource({
        "rfq-vendors/{id}/rfq, 404, NOT_FOUND",
        "mail-drafts/{id}, 403, ACTION_NOT_ALLOWED",
        "rfq-vendors/{id}/negotiation-targets, 403, ACTION_NOT_ALLOWED"
    })
    void automaticReminderCanLookUpOnlyTheRfq(String path, int expectedStatus, String code)
            throws Exception {
        UUID run = run("RUNNING", "SYSTEM", LINE, "SCHEDULE", "REMINDER_DRAFT");
        var result =
                mvc.perform(
                        onToolPort(
                                get("/tools/v1/" + path, UUID.randomUUID())
                                        .header("Authorization", "Bearer agent-token")
                                        .header("X-Run-Id", run)
                                        .header("X-Agent-Id", "quotation")
                                        .header("X-Pr-Line-Id", LINE)));
        ToolRun acceptedRun =
                expectedStatus == 404 ? new ToolRun(run, "REMINDER_DRAFT", "SYSTEM") : null;
        result.andExpect(status().is(expectedStatus))
                .andExpect(jsonPath("$.error.code").value(code))
                .andExpect(request().attribute(ToolRun.NAME, (Object) acceptedRun));
    }

    /** 자동 작업에 연 도구 전부. 도구를 더 열면 여기도 고친다. */
    @Test
    void automaticTasksOpenOnlyTheseTools() {
        var open = new TreeMap<String, List<String>>();
        mappings.getHandlerMethods()
                .forEach((mapping, method) -> {
                    var callers = method.getMethodAnnotation(ToolCallers.class);
                    if (callers != null && callers.systemTasks().length > 0) {
                        open.put(
                                mapping.getMethodsCondition().getMethods()
                                        + " "
                                        + mapping.getPatternValues(),
                                List.of(callers.systemTasks()));
                    }
                });
        assertThat(open)
                .containsExactlyInAnyOrderEntriesOf(
                        Map.ofEntries(
                                Map.entry("[GET] [/tools/v1/runs/{taskRunId}/budget]", MODEL_TASKS),
                                Map.entry("[POST] [/tools/v1/runs/{taskRunId}/usage]", MODEL_TASKS),
                                Map.entry(
                                        "[POST] [/tools/v1/runs/{taskRunId}/finish]",
                                        List.of(
                                                "VENDOR_RECOMMEND",
                                                "REMINDER_DRAFT",
                                                "QUOTE_COMPARE")),
                                Map.entry(
                                        "[GET] [/tools/v1/erp/suppliers/{businessRegNo}/transactions]",
                                        List.of("VENDOR_RECOMMEND")),
                                Map.entry(
                                        "[POST] [/tools/v1/metadata/collect]",
                                        List.of("VENDOR_RECOMMEND")),
                                Map.entry(
                                        "[POST] [/tools/v1/vendors/candidates]",
                                        List.of("VENDOR_RECOMMEND")),
                                Map.entry(
                                        "[POST] [/tools/v1/terms/resolve]",
                                        List.of("VENDOR_RECOMMEND")),
                                Map.entry(
                                        "[POST] [/tools/v1/graph/query]",
                                        List.of("VENDOR_RECOMMEND")),
                                Map.entry(
                                        "[GET] [/tools/v1/specs/{specType}/schema]",
                                        List.of("VENDOR_RECOMMEND")),
                                Map.entry(
                                        "[GET] [/tools/v1/vendors/{vendorId}/meta]",
                                        List.of("VENDOR_RECOMMEND")),
                                Map.entry(
                                        "[PUT] [/tools/v1/eval-runs/{evalRunId}/vendors/{vendorId}]",
                                        List.of("VENDOR_RECOMMEND")),
                                Map.entry(
                                        "[GET] [/tools/v1/purchase-request-lines/{purchaseRequestLineId}/recommendation]",
                                        List.of("VENDOR_RECOMMEND")),
                                Map.entry(
                                        "[POST] [/tools/v1/mail-drafts]",
                                        List.of("REMINDER_DRAFT")),
                                Map.entry(
                                        "[GET] [/tools/v1/rfq-vendors/{rfqVendorId}/rfq]",
                                        List.of("REMINDER_DRAFT")),
                                Map.entry(
                                        "[GET] [/tools/v1/rfqs/{rfqId}/replies]",
                                        List.of("REMINDER_DRAFT")),
                                Map.entry(
                                        "[POST] [/tools/v1/web/search]",
                                        List.of("VENDOR_RECOMMEND")),
                                Map.entry(
                                        "[POST] [/tools/v1/web/fetch]",
                                        List.of("VENDOR_RECOMMEND")),
                                Map.entry(
                                        "[POST] [/tools/v1/quotes/{quoteId}/extract]",
                                        List.of("QUOTE_EXTRACT")),
                                Map.entry(
                                        "[POST] [/tools/v1/purchase-request-lines/{purchaseRequestLineId}/comparisons]",
                                        List.of("QUOTE_COMPARE")),
                                Map.entry(
                                        "[GET] [/tools/v1/purchase-request-lines/{purchaseRequestLineId}/comparisons]",
                                        List.of("QUOTE_COMPARE")),
                                Map.entry(
                                        "[POST] [/tools/v1/vendors/{vendorId}/observations]",
                                        List.of("VENDOR_RECOMMEND"))));
    }

    /** T-12·T-30. 권한을 통과하면 빈 본문이라 422, 아니면 본문을 보기 전에 403이다. */
    @ParameterizedTest
    @CsvSource({
        "ERP_EVENT, VENDOR_RECOMMEND, metadata, 422",
        "ERP_EVENT, VENDOR_RECOMMEND, recommendation, 403",
        "ERP_EVENT, VENDOR_RECOMMEND, negotiation, 403",
        "SCHEDULE, QUOTE_COMPARE, metadata, 403"
    })
    void onlyTheMetadataAgentReadsWebPagesAndSavesObservations(
            String kind, String task, String agent, int status) throws Exception {
        UUID run = run("RUNNING", "SYSTEM", LINE, kind, task);
        for (String path :
                List.of(
                        "/tools/v1/web/search",
                        "/tools/v1/web/fetch",
                        "/tools/v1/vendors/1014/observations")) {
            mvc.perform(
                            onToolPort(
                                    post(path)
                                            .header("Authorization", "Bearer agent-token")
                                            .header("X-Run-Id", run)
                                            .header("X-Agent-Id", agent)
                                            .header("X-Pr-Line-Id", LINE)
                                            .header("Idempotency-Key", UUID.randomUUID())
                                            .contentType("application/json")
                                            .content("{}")))
                    .andExpect(status().is(status));
        }
    }

    /** T-07. 업체 추천만 부른다. 통과하면 빈 본문이라 422다. */
    @ParameterizedTest
    @CsvSource({
        "ERP_EVENT, VENDOR_RECOMMEND, recommendation, 422",
        "ERP_EVENT, VENDOR_RECOMMEND, intake, 403",
        "SCHEDULE, QUOTE_COMPARE, recommendation, 403"
    })
    void onlyTheRecommendationAgentSearchesVendors(
            String kind, String task, String agent, int status) throws Exception {
        UUID run = run("RUNNING", "SYSTEM", LINE, kind, task);
        mvc.perform(
                        onToolPort(
                                post("/tools/v1/vendors/candidates")
                                        .header("Authorization", "Bearer agent-token")
                                        .header("X-Run-Id", run)
                                        .header("X-Agent-Id", agent)
                                        .header("X-Pr-Line-Id", LINE)
                                        .contentType("application/json")
                                        .content("{}")))
                .andExpect(status().is(status));
    }

    /** T-25. 업체 추천만 부른다. 통과하면 빈 본문이라 422다. */
    @ParameterizedTest
    @CsvSource({
        "ERP_EVENT, VENDOR_RECOMMEND, recommendation, 422",
        "ERP_EVENT, VENDOR_RECOMMEND, metadata, 403",
        "SCHEDULE, QUOTE_COMPARE, recommendation, 403"
    })
    void onlyTheRecommendationAgentReadsTheGraph(String kind, String task, String agent, int status)
            throws Exception {
        UUID run = run("RUNNING", "SYSTEM", LINE, kind, task);
        mvc.perform(
                        onToolPort(
                                post("/tools/v1/graph/query")
                                        .header("Authorization", "Bearer agent-token")
                                        .header("X-Run-Id", run)
                                        .header("X-Agent-Id", agent)
                                        .header("X-Pr-Line-Id", LINE)
                                        .contentType("application/json")
                                        .content("{}")))
                .andExpect(status().is(status));
    }

    /** T-32. 업체 추천만 부른다. 통과하면 스키마가 없어 404다. */
    @ParameterizedTest
    @CsvSource({
        "ERP_EVENT, VENDOR_RECOMMEND, recommendation, 404",
        "ERP_EVENT, VENDOR_RECOMMEND, metadata, 403",
        "ERP_EVENT, VENDOR_RECOMMEND, intake, 403",
        "SCHEDULE, QUOTE_COMPARE, recommendation, 403"
    })
    void onlyTheRecommendationAgentReadsSpecSchemas(
            String kind, String task, String agent, int status) throws Exception {
        UUID run = run("RUNNING", "SYSTEM", LINE, kind, task);
        mvc.perform(
                        onToolPort(
                                get("/tools/v1/specs/no-such-spec/schema")
                                        .header("Authorization", "Bearer agent-token")
                                        .header("X-Run-Id", run)
                                        .header("X-Agent-Id", agent)
                                        .header("X-Pr-Line-Id", LINE)))
                .andExpect(status().is(status));
    }

    static final List<String> MODEL_TASKS =
            List.of("VENDOR_RECOMMEND", "REMINDER_DRAFT", "QUOTE_COMPARE", "QUOTE_EXTRACT");

    /** T-24, T-33은 모델을 부르는 실행이면 채팅 종류나 작업과 관계없이 쓰지만, 대상 확인은 그대로 한다. */
    @Test
    void everyRunThatCallsAModelChecksItsBudget() throws Exception {
        jdbc.sql(
                        """
                        INSERT INTO venfit.app_config (config_key, tenant_id, value) VALUES ('limits', '00000000-0000-4000-8000-0000000000c1',
                          '{"perModel": {"m": {"calls": 5, "tokens": 100, "costUsd": "1"}}, "totalCostUsd": "1", "recommendationTimeSec": 900, "concurrentCalls": 3, "maxInputTokensPerCall": 100, "metadataCalls": 3}')
                        ON CONFLICT (config_key) DO UPDATE SET value = EXCLUDED.value
                        """)
                .update();
        try {
            UUID differentRequest = otherRequest();
            UUID work = run("RUNNING", "P20101", LINE, "USER_ACTION", "RFQ_DRAFT");
            budget(work, "quotation", "X-Pr-Line-Id", LINE)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.remaining.calls").value(5))
                    .andExpect(jsonPath("$.data.metadataCalls.purchaseRequestLineId").value(LINE));
            refused(budget(work, "quotation"), 422, "VALIDATION_FAILED");
            refused(budget(work, "negotiation", "X-Pr-Line-Id", LINE), 403, "ACTION_NOT_ALLOWED");
            refused(
                    budget(work, "quotation", "X-Pr-Line-Id", LINE, "X-Pr-Id", differentRequest),
                    404,
                    "NOT_FOUND");
            budget(
                            run("RUNNING", "SYSTEM", LINE, "MAIL_RECEIVED", "QUOTE_EXTRACT"),
                            "event",
                            "X-Pr-Line-Id",
                            LINE)
                    .andExpect(status().isOk());

            // 품목별 대화는 실행이 아닌 대화에만 품목행이 연결된다.
            UUID buyerChat = chat("BUYER", null, LINE, "P20101");
            jdbc.sql(
                            """
                            INSERT INTO venfit.llm_usage (tenant_id, task_run_id, purchase_request_id, judgment_name, agent, model_id, model_tier, model_policy_version, region, prompt_version, input_hash, status, estimated_cost_usd)
                            SELECT tenant_id, task_run_id, ?::uuid, 'comparison', 'quotation', 'm', 'MID', 1, 'local', '1', 'x', 'STARTED', 0.10
                            FROM venfit.task_run WHERE task_run_id = ?
                            """)
                    .params(REQUEST, work)
                    .update();
            budget(buyerChat, "buyer")
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.remaining.calls").value(4))
                    .andExpect(jsonPath("$.data.metadataCalls.purchaseRequestLineId").value(LINE));
            refused(budget(buyerChat, "buyer", "X-Pr-Id", differentRequest), 404, "NOT_FOUND");
            refused(
                    budget(buyerChat, "buyer", "X-Pr-Line-Id", UUID.randomUUID()),
                    404,
                    "NOT_FOUND");

            requesterLogin("REQUESTER");
            UUID chat = chat("REQUESTER", null, null);
            budget(chat, "intake").andExpect(status().isOk());
            budget(chat, "requester", "X-Pr-Id", REQUEST).andExpect(status().isOk());
            refused(budget(chat("BUYER", null, null), "buyer"), 404, "NOT_FOUND");
            jdbc.sql("UPDATE venfit.purchase_request SET requester_emp_no = 'M99999'").update();
            refused(budget(chat, "requester", "X-Pr-Id", REQUEST), 404, "NOT_FOUND");

            requesterLogin("BUYER");
            budget(chat("BUYER", null, null), "buyer").andExpect(status().isOk());
            refused(budget(chat, "requester"), 404, "NOT_FOUND");
        } finally {
            jdbc.sql("DELETE FROM venfit.app_config WHERE config_key = 'limits'").update();
        }
    }

    /** 다른 예약이 한도에 걸려 실행이 멈춰도, 진행 중이던 호출의 실제 사용량은 남는다. */
    @Test
    void aCallInFlightIsRecordedAfterTheRunStops() throws Exception {
        jdbc.sql(
                        """
                        INSERT INTO venfit.app_config (config_key, tenant_id, value) VALUES ('limits', '00000000-0000-4000-8000-0000000000c1',
                          '{"perModel": {"m": {"calls": 1, "tokens": 100, "costUsd": "1"}}, "totalCostUsd": "1", "recommendationTimeSec": 900, "concurrentCalls": 3, "maxInputTokensPerCall": 100, "metadataCalls": 3}')
                        ON CONFLICT (config_key) DO UPDATE SET value = EXCLUDED.value
                        """)
                .update();
        String reservation =
                "{\"status\":\"STARTED\",\"agent\":\"quotation\",\"judgmentName\":\"mail_draft\",\"modelId\":\"m\",\"modelTier\":\"MID\",\"modelPolicyVersion\":1,\"region\":\"r\",\"promptVersion\":\"1\",\"inputHash\":\"h\",\"fieldsUsed\":[\"unitPrice\"],\"estimatedCostUsd\":0.1,\"estimatedInputTokens\":10,\"maxOutputTokens\":10}";
        try {
            UUID run = run("RUNNING", "P20101", LINE, "USER_ACTION", "RFQ_DRAFT");
            // 예약(STARTED)에는 Idempotency-Key가 필수다
            rejected(usage(run, null, reservation), 422, "VALIDATION_FAILED");
            String firstKey = UUID.randomUUID().toString();
            String id = JsonPath.read(body(usage(run, firstKey, reservation)), "$.data.llmUsageId");
            // 같은 키로 재전송하면 한도가 찬 뒤에도 최초 응답을 돌려준다
            assertThat(
                            (String)
                                    JsonPath.read(
                                            body(usage(run, firstKey, reservation)),
                                            "$.data.llmUsageId"))
                    .isEqualTo(id);
            rejected(
                    usage(
                            run,
                            firstKey,
                            reservation.replace(
                                    "\"estimatedInputTokens\":10", "\"estimatedInputTokens\":11")),
                    409,
                    "IDEMPOTENCY_CONFLICT");
            rejected(
                    usage(run, UUID.randomUUID().toString(), reservation),
                    429,
                    "USAGE_LIMIT_REACHED");
            // 멈춘 실행으로 새로 예약할 수는 없다
            rejected(
                    usage(run, UUID.randomUUID().toString(), reservation),
                    403,
                    "ACTION_NOT_ALLOWED");
            usage(
                            run,
                            null,
                            "{\"status\":\"PASS\",\"llmUsageId\":\""
                                    + id
                                    + "\",\"inputTokens\":70,\"outputTokens\":5,\"costUsd\":0.3}")
                    .andExpect(status().isOk());
            // 정산 후에도 같은 예약 키 재전송은 최초 응답을 돌려주고 정산 결과를 유지한다
            assertThat(
                            (String)
                                    JsonPath.read(
                                            body(usage(run, firstKey, reservation)),
                                            "$.data.llmUsageId"))
                    .isEqualTo(id);
            assertThat(
                            jdbc.sql(
                                            "SELECT status || input_tokens || fields_used[1] FROM venfit.llm_usage WHERE cost_usd = 0.3")
                                    .query(String.class)
                                    .single())
                    .isEqualTo("PASS70unitPrice");

            // 품목별 구매 담당자 채팅에서 X-Pr-Line-Id를 생략해도 대화의 품목행으로 구매요청 한도를 검사한다
            UUID lineChat = chat("BUYER", null, LINE, "P20101");
            rejected(
                    mvc.perform(
                            onToolPort(
                                    post("/tools/v1/runs/" + lineChat + "/usage")
                                            .header("Authorization", "Bearer agent-token")
                                            .header("X-Run-Id", lineChat)
                                            .header("X-Agent-Id", "buyer")
                                            .header("Idempotency-Key", UUID.randomUUID().toString())
                                            .contentType("application/json")
                                            .content(reservation))),
                    429,
                    "USAGE_LIMIT_REACHED");
        } finally {
            jdbc.sql("DELETE FROM venfit.llm_usage").update();
            jdbc.sql("DELETE FROM venfit.app_config WHERE config_key = 'limits'").update();
        }
    }

    private ResultActions usage(UUID run, String idempotencyKey, String body) throws Exception {
        var request =
                post("/tools/v1/runs/" + run + "/usage")
                        .header("Authorization", "Bearer agent-token")
                        .header("X-Run-Id", run)
                        .header("X-Agent-Id", "quotation")
                        .header("X-Pr-Line-Id", LINE)
                        .contentType("application/json")
                        .content(body);
        if (idempotencyKey != null) {
            request.header("Idempotency-Key", idempotencyKey);
        }
        return mvc.perform(onToolPort(request));
    }

    private ResultActions budget(UUID run, String agent, Object... headers) throws Exception {
        var request =
                get("/tools/v1/runs/" + run + "/budget")
                        .header("Authorization", "Bearer agent-token")
                        .header("X-Run-Id", run)
                        .header("X-Agent-Id", agent);
        for (int i = 0; i < headers.length; i += 2) {
            request.header((String) headers[i], headers[i + 1]);
        }
        return mvc.perform(onToolPort(request));
    }

    @Test
    void finishingARunTwiceKeepsTheFirstResult() throws Exception {
        UUID run = run("RUNNING", "P20101", LINE, "USER_ACTION", "QUOTE_COMPARE");
        String stopped = "{\"status\":\"STOPPED\",\"reason\":\"TIME_LIMIT\"}";
        for (int i = 0; i < 2; i++) {
            finish(run, run, stopped)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.taskRunId").value(run.toString()))
                    .andExpect(jsonPath("$.data.status").value("STOPPED"));
        }
        for (String other :
                List.of(
                        "{\"status\":\"DONE\"}",
                        "{\"status\":\"STOPPED\",\"reason\":\"COST_LIMIT\"}",
                        "{\"status\":\"FAILED\",\"reason\":\"TIME_LIMIT\"}")) {
            rejected(finish(run, run, other), 403, "ACTION_NOT_ALLOWED");
        }
        assertThat(
                        jdbc.sql(
                                        "SELECT status || stop_reason FROM venfit.task_run WHERE ended_at IS NOT NULL")
                                .query(String.class)
                                .single())
                .isEqualTo("STOPPEDTIME_LIMIT");
        // 끝난 실행으로 다른 도구는 쓸 수 없다
        refused(call(run), 403, "ACTION_NOT_ALLOWED");
    }

    @Test
    void refusesCallbacksAndToolsAfterRecommendationTimeout() throws Exception {
        UUID run = run("RUNNING", "SYSTEM", LINE, "ERP_EVENT", "VENDOR_RECOMMEND");
        jdbc.sql(
                        """
                        UPDATE venfit.task_run SET started_at = now() - interval '31 minutes'
                        WHERE task_run_id = ?
                        """)
                .param(run)
                .update();
        staleRuns.expire();

        rejected(
                finish(run, run, "{\"status\":\"DONE\"}", "recommendation"),
                403,
                "ACTION_NOT_ALLOWED");
        rejected(
                finish(
                        run,
                        run,
                        "{\"status\":\"FAILED\",\"reason\":\"FINISH_TIMEOUT\"}",
                        "recommendation"),
                403,
                "ACTION_NOT_ALLOWED");
        rejected(
                mvc.perform(
                        onToolPort(
                                post("/tools/v1/vendors/candidates")
                                        .header("Authorization", "Bearer agent-token")
                                        .header("X-Run-Id", run)
                                        .header("X-Agent-Id", "recommendation")
                                        .header("X-Pr-Line-Id", LINE)
                                        .contentType("application/json")
                                        .content("{}"))),
                403,
                "ACTION_NOT_ALLOWED");
    }

    @Test
    void timeoutAndFinishAgreeOnOneOutcome() throws Exception {
        jdbc.sql("DELETE FROM venfit.notification").update();
        jdbc.sql("UPDATE venfit.purchase_request SET buyer_emp_no = 'P20101'").update();
        jdbc.sql("UPDATE venfit.eval_run SET status = 'RANKING', completed_at = NULL").update();
        UUID run = run("RUNNING", "SYSTEM", LINE, "ERP_EVENT", "VENDOR_RECOMMEND");
        jdbc.sql(
                        """
                        UPDATE venfit.task_run SET started_at = now() - interval '31 minutes',
                            payload = jsonb_build_object('evalRunId', (SELECT eval_run_id FROM venfit.eval_run))
                        WHERE task_run_id = ?
                        """)
                .param(run)
                .update();

        var timeout = CompletableFuture.runAsync(staleRuns::expire);
        var callback = finish(run, run, "{\"status\":\"DONE\"}", "recommendation");
        timeout.get(10, TimeUnit.SECONDS);

        int status = callback.andReturn().getResponse().getStatus();
        assertThat(status).isIn(200, 403);
        String expected = status == 200 ? "DONE" : "FAILED";
        assertThat(
                        jdbc.sql("SELECT status FROM venfit.task_run WHERE task_run_id = ?")
                                .param(run)
                                .query(String.class)
                                .single())
                .isEqualTo(expected);
        assertThat(jdbc.sql("SELECT status FROM venfit.eval_run").query(String.class).single())
                .isEqualTo(expected);
        assertThat(
                        jdbc.sql(
                                        "SELECT count(*) FROM venfit.notification WHERE kind = 'RECOMMEND_DONE'")
                                .query(Integer.class)
                                .single())
                .isEqualTo(1);
    }

    /** 후보가 없어 T-13을 한 번도 부르지 않은 추천도 끝난다. */
    @ParameterizedTest
    @CsvSource(
            nullValues = "-",
            value = {
                "DONE, RECOMMENDABLE, RECOMMENDED, -",
                "DONE, EXCLUDED, NONE, -",
                "DONE, -, NONE, NO_CANDIDATE",
                "FAILED, -, -, -",
                "STOPPED, RECOMMENDABLE, -, -"
            })
    void automaticRecommendationClosesItsEvaluation(
            String state, String candidate, String result, String noneReason) throws Exception {
        jdbc.sql(
                        "UPDATE venfit.eval_run SET status = 'RANKING', result = NULL, none_reason = NULL, completed_at = NULL")
                .update();
        if (candidate == null) {
            jdbc.sql("DELETE FROM venfit.eval_candidate").update();
        } else {
            jdbc.sql("UPDATE venfit.eval_candidate SET status = ?").param(candidate).update();
        }
        UUID run = run("RUNNING", "SYSTEM", LINE, "ERP_EVENT", "VENDOR_RECOMMEND");
        jdbc.sql(
                        "UPDATE venfit.task_run SET payload = jsonb_build_object('evalRunId', (SELECT eval_run_id FROM venfit.eval_run))")
                .update();
        finish(
                        run,
                        run,
                        "{\"status\":\"" + state + "\",\"reason\":\"TIME_LIMIT\"}",
                        "recommendation")
                .andExpect(status().isOk());
        var closed =
                jdbc.sql(
                                "SELECT status, result, none_reason FROM venfit.eval_run WHERE completed_at IS NOT NULL")
                        .query()
                        .singleRow();
        assertThat(closed)
                .containsEntry("status", state)
                .containsEntry("result", result)
                .containsEntry("none_reason", noneReason);
    }

    /** T-28은 담당자가 화면(U-040)에서 보는 것과 같은 추천을 준다. */
    @ParameterizedTest
    @CsvSource({
        "CHAT_TURN, CHAT, buyer",
        "USER_ACTION, RECOMMEND_MORE, recommendation",
        "USER_ACTION, FINAL_REVIEW, handoff"
    })
    void savedRecommendationIsTheSameAsOnTheScreen(String kind, String task, String agent)
            throws Exception {
        UUID run = run("RUNNING", "P20101", LINE, kind, task);
        var tokens = idp.refresh(new LoginSessions.Tokens("old", "refresh"));
        var session = new Cookie(Cookies.SESSION, sessions.create("P20101", tokens));
        String screen =
                body(
                        mvc.perform(
                                get("/api/v1/purchase-request-lines/" + LINE + "/recommendation")
                                        .cookie(session)));
        assertThat(screen).contains("\"vendors\":[{");
        assertThat(body(recommendation(run, agent, LINE, ""))).isEqualTo(screen);
        String evalRun = JsonPath.read(screen, "$.data.runs[0].evalRunId");
        assertThat(body(recommendation(run, agent, LINE, "?evalRunId=" + evalRun)))
                .isEqualTo(screen);
    }

    @Test
    void savedRecommendationIsRefusedOutsideTheEmployeesRun() throws Exception {
        UUID chat = run("RUNNING", "P20101", LINE);
        rejected(recommendation(chat, "quotation", LINE, ""), 403, "ACTION_NOT_ALLOWED");
        rejected(recommendation(chat, "buyer", UUID.randomUUID().toString(), ""), 404, "NOT_FOUND");
        rejected(
                recommendation(chat, "buyer", LINE, "?evalRunId=" + UUID.randomUUID()),
                404,
                "NOT_FOUND");
        jdbc.sql("UPDATE venfit.purchase_request SET buyer_emp_no = 'P99999'").update();
        rejected(recommendation(chat, "buyer", LINE, ""), 404, "NOT_FOUND");
    }

    @Test
    void automaticRecommendationReadsAndSavesOnlyItsOwnEvaluation() throws Exception {
        UUID run = run("RUNNING", "SYSTEM", LINE, "ERP_EVENT", "VENDOR_RECOMMEND");
        UUID evalRun =
                jdbc.sql(
                                """
                                UPDATE venfit.eval_run
                                SET status = 'RANKING', result = NULL, completed_at = NULL,
                                    criteria = '[{"key":"SPEC_1","source":"PR_EXTRA","importance":"REQUIRED","meta_code":"product_spec"},
                                                 {"key":"CAPABILITY","source":"BASE","importance":"REFERENCE"}]'
                                RETURNING eval_run_id
                                """)
                        .query(UUID.class)
                        .single();
        jdbc.sql(
                        "UPDATE venfit.task_run SET payload = jsonb_build_object('evalRunId', ?::text) WHERE task_run_id = ?")
                .params(evalRun, run)
                .update();
        UUID newer =
                jdbc.sql(
                                """
                                INSERT INTO venfit.eval_run (tenant_id, purchase_request_line_id, trigger, parent_run_id, request_key, status, criteria, created_at)
                                SELECT tenant_id, purchase_request_line_id, 'ADDED_CONDITION', eval_run_id, 'newer', 'RANKING', '[]', now() + interval '1 second'
                                FROM venfit.eval_run WHERE eval_run_id = ?
                                RETURNING eval_run_id
                                """)
                        .param(evalRun)
                        .query(UUID.class)
                        .single();
        String response = body(recommendation(run, "recommendation", LINE, ""));
        assertThat(JsonPath.<List<String>>read(response, "$.data.runs[*].evalRunId"))
                .containsExactly(evalRun.toString());
        assertThat(body(recommendation(run, "recommendation", LINE, "?evalRunId=" + evalRun)))
                .isEqualTo(response);
        var criteria = json.readTree(response).at("/data/runs/0/criteria");
        assertThat(criteria.get(0).path("criterionSource").asString()).isEqualTo("BASE");
        assertThat(criteria.get(0).has("metaCode")).isFalse();
        var spec = criteria.get(1);
        assertThat(spec.path("metaCode").asString()).isEqualTo("product_spec");
        String key = spec.path("criterionKey").asString();
        assertThat(key).isEqualTo("SPEC_1");
        mvc.perform(
                        onToolPort(
                                put("/tools/v1/eval-runs/" + evalRun + "/vendors/1014")
                                        .header("Authorization", "Bearer agent-token")
                                        .header("X-Run-Id", run)
                                        .header("X-Agent-Id", "recommendation")
                                        .header("X-Pr-Line-Id", LINE)
                                        .header("X-Pr-Id", REQUEST)
                                        .header("X-Stage", "RECOMMEND")
                                        .contentType("application/json")
                                        .content(
                                                """
                                                {"status":"EXCLUDED","erpTradingStatus":"TRADABLE","reason":"규격 미확인",
                                                 "reasonEvidenceIds":[],"specMatch":"PENDING",
                                                 "itemMatch":{"matchedSpecCount":0,"totalSpecCount":1,"matches":[]},
                                                 "judgments":[{"criterionKey":"%s","round":"FIRST","isRequired":true,"verdict":"UNKNOWN",
                                                  "judgedBy":"LLM","reason":"규격 미확인","unknownReason":"NO_RESULT","evidenceIds":[]}]}
                                                """
                                                        .formatted(key))))
                .andExpect(status().isOk());
        assertThat(
                        jdbc.sql(
                                        """
                                        SELECT j.criterion_key FROM venfit.eval_judgment j
                                        JOIN venfit.eval_candidate c USING (eval_candidate_id)
                                        WHERE c.eval_run_id = ? AND c.vendor_id = 1014
                                        """)
                                .param(evalRun)
                                .query(String.class)
                                .single())
                .isEqualTo(key);

        rejected(
                recommendation(run, "recommendation", LINE, "?evalRunId=" + newer),
                404,
                "NOT_FOUND");
        rejected(
                recommendation(run, "recommendation", secondLine().toString(), ""),
                404,
                "NOT_FOUND");
        UUID otherTask = run("RUNNING", "SYSTEM", LINE, "ERP_EVENT", "RECOMMEND_RERUN");
        rejected(recommendation(otherTask, "recommendation", LINE, ""), 403, "ACTION_NOT_ALLOWED");
        jdbc.sql(
                        "UPDATE venfit.task_run SET tenant_id = '00000000-0000-4000-8000-0000000000c2' WHERE task_run_id = ?")
                .param(run)
                .update();
        rejected(recommendation(run, "recommendation", LINE, ""), 404, "NOT_FOUND");
    }

    /** 담당자가 맡긴 재추천은 자기 평가에 판정을 저장하고, 끝나면 그 평가도 닫힌다. */
    @Test
    void rerunSavesToItsOwnEvaluationAndClosesIt() throws Exception {
        UUID run = run("RUNNING", "P20101", LINE, "USER_ACTION", "RECOMMEND_RERUN");
        UUID evalRun =
                jdbc.sql(
                                """
                                INSERT INTO venfit.eval_run (tenant_id, purchase_request_line_id, trigger, parent_run_id, request_key, status, criteria, created_at)
                                SELECT tenant_id, purchase_request_line_id, 'ADDED_CONDITION', eval_run_id, 'rerun', 'CANDIDATE_LOOKUP',
                                    '[{"key":"BUYER_x","source":"BUYER_ADDED","text":"빠른 곳","importance":"REFERENCE"}]', now() + interval '1 second'
                                FROM venfit.eval_run RETURNING eval_run_id
                                """)
                        .query(UUID.class)
                        .single();
        jdbc.sql(
                        "UPDATE venfit.task_run SET payload = jsonb_build_object('evalRunId', ?::text) WHERE task_run_id = ?")
                .params(evalRun, run)
                .update();
        mvc.perform(
                        onToolPort(
                                put("/tools/v1/eval-runs/" + evalRun + "/vendors/1014")
                                        .header("Authorization", "Bearer agent-token")
                                        .header("X-Run-Id", run)
                                        .header("X-Agent-Id", "recommendation")
                                        .header("X-Pr-Line-Id", LINE)
                                        .header("X-Pr-Id", REQUEST)
                                        .header("X-Stage", "RECOMMEND")
                                        .contentType("application/json")
                                        .content(
                                                """
                                                {"status":"EXCLUDED","erpTradingStatus":"TRADABLE","reason":"규격 미확인",
                                                 "reasonEvidenceIds":[],"specMatch":"PENDING",
                                                 "itemMatch":{"matchedSpecCount":0,"totalSpecCount":0,"matches":[]},
                                                 "judgments":[{"criterionKey":"BUYER_x","round":"FIRST","isRequired":false,"verdict":"UNKNOWN",
                                                  "judgedBy":"LLM","reason":"뜻이 여럿임","unknownReason":"AMBIGUOUS","evidenceIds":[]}]}
                                                """)))
                .andExpect(status().isOk());
        recommendation(run, "recommendation", LINE, "")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.runs[0].evalRunId").value(evalRun.toString()))
                .andExpect(jsonPath("$.data.runs[0].criteria[0].text").value("빠른 곳"))
                .andExpect(jsonPath("$.data.runs[0].criteria[0].isAmbiguous").value(true));
        // 더 최신 실행이 있어도 자기 평가만 받는다
        String newer =
                jdbc.sql(
                                """
                                INSERT INTO venfit.eval_run (tenant_id, purchase_request_line_id, trigger, parent_run_id, request_key, status, criteria, created_at)
                                SELECT tenant_id, purchase_request_line_id, 'ADDED_CONDITION', eval_run_id, 'newer', 'RANKING', '[]', now() + interval '2 second'
                                FROM venfit.eval_run WHERE eval_run_id = ?
                                RETURNING eval_run_id
                                """)
                        .param(evalRun)
                        .query(String.class)
                        .single();
        assertThat(
                        JsonPath.<List<String>>read(
                                body(recommendation(run, "recommendation", LINE, "")),
                                "$.data.runs[*].evalRunId"))
                .containsExactly(evalRun.toString());
        rejected(
                recommendation(run, "recommendation", LINE, "?evalRunId=" + newer),
                404,
                "NOT_FOUND");
        finish(run, run, "{\"status\":\"DONE\"}", "recommendation").andExpect(status().isOk());
        assertThat(
                        jdbc.sql(
                                        "SELECT status || '/' || result FROM venfit.eval_run WHERE eval_run_id = ?")
                                .param(evalRun)
                                .query(String.class)
                                .single())
                .isEqualTo("DONE/NONE");
    }

    /** 추천이 없으면 오류가 아니라 빈 목록이고, 다른 품목행의 평가는 번호를 알아도 읽지 못한다. */
    @Test
    void recommendationOfAnotherLineIsNotReturned() throws Exception {
        UUID chat = run("RUNNING", "P20101", LINE);
        String saved =
                jdbc.sql(
                                "UPDATE venfit.eval_run SET purchase_request_line_id = ? RETURNING eval_run_id")
                        .param(secondLine())
                        .query(String.class)
                        .single();
        recommendation(chat, "buyer", LINE, "")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.runs").isEmpty());
        rejected(recommendation(chat, "buyer", LINE, "?evalRunId=" + saved), 404, "NOT_FOUND");
    }

    private UUID secondLine() {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.purchase_request_line (tenant_id, purchase_request_id, line_no, raw_text, item_name, erp_item_code,
                            specs, requested_qty, requested_uom, erp_qty, erp_uom, requested_delivery_date, line_status, erp_line_ref)
                        SELECT tenant_id, purchase_request_id, 2, raw_text, item_name, erp_item_code,
                            specs, requested_qty, requested_uom, erp_qty, erp_uom, requested_delivery_date, line_status, '00002'
                        FROM venfit.purchase_request_line
                        RETURNING purchase_request_line_id
                        """)
                .query(UUID.class)
                .single();
    }

    private ResultActions recommendation(UUID run, String agent, String line, String query)
            throws Exception {
        return mvc.perform(
                onToolPort(
                        get("/tools/v1/purchase-request-lines/" + line + "/recommendation" + query)
                                .header("Authorization", "Bearer agent-token")
                                .header("X-Run-Id", run)
                                .header("X-Agent-Id", agent)
                                .header("X-Pr-Id", REQUEST)
                                .header("X-Stage", "RECOMMEND")
                                .header("X-Pr-Line-Id", LINE)));
    }

    private static String body(ResultActions result) throws Exception {
        return result.andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    @Test
    void finishDoesNotEndAChat() throws Exception {
        UUID chat = run("RUNNING", "P20101", LINE);
        rejected(finish(chat, chat, "{\"status\":\"DONE\"}"), 403, "ACTION_NOT_ALLOWED");
        call(chat)
                .andExpect(request().attribute(ToolRun.NAME, new ToolRun(chat, "CHAT", "P20101")));
    }

    @Test
    void longReasonIsCutInsteadOfLeavingTheRunOpen() throws Exception {
        UUID run = run("RUNNING", "P20101", LINE, "USER_ACTION", "QUOTE_COMPARE");
        String body = "{\"status\":\"FAILED\",\"reason\":\"" + "가".repeat(2000) + "\"}";
        finish(run, run, body).andExpect(status().isOk());
        finish(run, run, body).andExpect(status().isOk());
        assertThat(
                        jdbc.sql("SELECT length(result ->> 'reason') FROM venfit.task_run")
                                .query(Integer.class)
                                .single())
                .isEqualTo(500);
    }

    @Test
    void finishNeedsAReasonAndItsOwnRun() throws Exception {
        UUID run = run("RUNNING", "P20101", LINE, "USER_ACTION", "QUOTE_COMPARE");
        for (String body :
                List.of(
                        "{}",
                        "{\"status\":\"RUNNING\"}",
                        "{\"status\":\"FAILED\"}",
                        "{\"status\":\"STOPPED\",\"reason\":\" \"}",
                        "{\"status\":\"STOPPED\",\"reason\":\"OTHER\"}")) {
            rejected(finish(run, run, body), 422, "VALIDATION_FAILED");
        }
        UUID other = run("RUNNING", "P20101", LINE, "USER_ACTION", "QUOTE_COMPARE");
        rejected(finish(run, other, "{\"status\":\"DONE\"}"), 404, "NOT_FOUND");
        UUID waiting = run("PENDING", "P20101", LINE, "USER_ACTION", "QUOTE_COMPARE");
        rejected(finish(waiting, waiting, "{\"status\":\"DONE\"}"), 403, "ACTION_NOT_ALLOWED");
        assertThat(
                        jdbc.sql("SELECT count(*) FROM venfit.task_run WHERE ended_at IS NOT NULL")
                                .query(Integer.class)
                                .single())
                .isZero();
    }

    @Test
    void everyToolSaysWhoMayCallIt() {
        var tools =
                mappings.getHandlerMethods().entrySet().stream()
                        .filter(e ->
                                e.getKey().getPatternValues().stream()
                                        .anyMatch(p -> p.startsWith("/tools/")))
                        .toList();
        assertThat(tools).isNotEmpty();
        assertThat(tools)
                .allSatisfy(e ->
                        assertThat(e.getValue().getMethodAnnotation(ToolCallers.class))
                                .isNotNull());
    }

    @Test
    void laptopCheckNeedsAValue() {
        assertThat(new LocalToolCaller("").isAgent("")).isFalse();
        assertThat(new LocalToolCaller("a").isAgent("b")).isFalse();
        assertThat(new LocalToolCaller("a").isAgent("a")).isTrue();
        assertThat(server.getBean(ToolCaller.class)).isInstanceOf(KubernetesToolCaller.class);
    }

    /** T-02. 초안이 없는 채팅은 대상 헤더 없이 조회한다. */
    @Test
    void requesterChatFindsItemsWithoutATarget(CapturedOutput output) throws Exception {
        requesterLogin("REQUESTER");
        UUID run = chat("REQUESTER", null, null);
        items(run)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.result").value("NONE"))
                .andExpect(jsonPath("$.data.items").isEmpty());
        assertThat(erpQuery).isEqualTo("name=비밀 품목&50A");
        assertThat(SignedJWT.parse(erpToken).getJWTClaimsSet().getStringClaim("empNo"))
                .isEqualTo("M20101");

        String item =
                "{\"itemCode\":\"%s\",\"standardName\":\"핀\",\"spec\":\"6mm\",\"orderUnit\":\"EA\",\"packageRule\":{\"unit\":\"BOX\",\"qty\":\"10\"}}";
        erp(200, "{\"data\":{\"result\":\"SINGLE\",\"items\":[" + item.formatted("A") + "]}}");
        items(run)
                .andExpect(jsonPath("$.data.result").value("SINGLE"))
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].itemCode").value("A"))
                .andExpect(jsonPath("$.data.items[0].packageRule.qty").value("10"));
        erp(
                200,
                "{\"data\":{\"result\":\"MULTIPLE\",\"items\":["
                        + item.formatted("A")
                        + ","
                        + item.formatted("B")
                        + "]}}");
        items(run)
                .andExpect(jsonPath("$.data.result").value("MULTIPLE"))
                .andExpect(jsonPath("$.data.items[1].itemCode").value("B"));
        assertThat(output).doesNotContain("비밀 품목", erpToken, "agent-token");
    }

    /** 조회 실패는 후보 없음이 아니고, 다시 부르면 조회된다. 어느 쪽도 저장하지 않는다. */
    @Test
    void itemLookupFailuresStayErrorsAndStoreNothing() throws Exception {
        requesterLogin("REQUESTER");
        UUID run = chat("REQUESTER", REQUEST, LINE);
        String before = stored();
        String error = "{\"error\":{\"code\":\"%s\",\"message\":\"x\",\"details\":[]}}";
        erp(403, error.formatted("ERP_FORBIDDEN"));
        rejected(items(run), 403, "ERP_FORBIDDEN");
        erp(422, error.formatted("VALIDATION_FAILED"));
        rejected(items(run), 422, "VALIDATION_FAILED");
        for (int code : List.of(503, 404, 401)) {
            erp(code, error.formatted(code == 404 ? "NOT_FOUND" : "ERP_UNAVAILABLE"));
            rejected(items(run), 503, "ERP_UNAVAILABLE");
        }
        for (String broken :
                List.of("<html>", "{}", "{\"data\":null}", "{\"data\":{\"items\":[]}}")) {
            erp(200, broken);
            rejected(items(run), 503, "ERP_UNAVAILABLE");
        }
        erp(200, "{\"data\":{\"result\":\"NONE\",\"items\":[]}}");
        items(run).andExpect(status().isOk());
        assertThat(stored()).isEqualTo(before);

        jdbc.sql("DELETE FROM venfit_auth.login_session").update();
        erpQuery = null;
        refused(items(run), 401, "AUTH_REQUIRED");
        assertThat(erpQuery).isNull();
    }

    @Test
    void uomPreviewUsesTheStoredQuantityAndLeavesTheDraftUntouched() throws Exception {
        var run = conversionRun();
        String before = stored();
        String item =
                """
                {"itemCode":"A","orderUnit":"EA","packageRule":{"unit":"BOX","qty":"10.000"}}
                """;
        conversionItem(item);
        conversion(
                        run,
                        """
                        {"itemCode":"A","requestedQty":"99.000","requestedUom":"EA"}
                        """)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.erpQty").value("30.000"))
                .andExpect(jsonPath("$.data.erpUom").value("EA"))
                .andExpect(jsonPath("$.data.conversionEvidence.kind").value("ERP_PACK"))
                .andExpect(jsonPath("$.data.conversionEvidence.itemCode").value("A"))
                .andExpect(jsonPath("$.data.conversionEvidence.fromUnit").value("BOX"))
                .andExpect(jsonPath("$.data.conversionEvidence.toUnit").value("EA"))
                .andExpect(jsonPath("$.data.conversionEvidence.conversionFactor").value("10.000"));
        assertThat(erpQuery).isEqualTo("code=A");
        assertThat(SignedJWT.parse(erpToken).getJWTClaimsSet().getStringClaim("empNo"))
                .isEqualTo("M20101");
        assertThat(stored()).isEqualTo(before);

        conversionItem(
                """
                {"itemCode":"A","orderUnit":"BOX"}
                """);
        conversion(run, "{\"itemCode\":\"A\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.erpQty").value("3.000"))
                .andExpect(jsonPath("$.data.erpUom").value("BOX"))
                .andExpect(jsonPath("$.data.conversionEvidence.kind").value("ERP_PACK"))
                .andExpect(jsonPath("$.data.conversionEvidence.conversionFactor").value("1.000"));
        assertThat(stored()).isEqualTo(before);
    }

    @Test
    void uomPreviewUsesManualInputOnlyWithoutAnApplicableErpRule() throws Exception {
        var run = conversionRun();
        String before = stored();
        String manual =
                """
                {"itemCode":"A","manualConversion":{"quantityPerUnit":%s,"unit":"%s"}}
                """;
        conversionItem("{\"itemCode\":\"A\",\"orderUnit\":\"EA\"}");
        rejected(conversion(run, "{\"itemCode\":\"A\"}"), 422, "CONVERSION_UNKNOWN");
        conversion(run, manual.formatted("\"100.000\"", "개"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.erpQty").value("300.000"))
                .andExpect(jsonPath("$.data.erpUom").value("EA"))
                .andExpect(jsonPath("$.data.conversionEvidence.kind").value("REQUESTER_ANSWER"))
                .andExpect(jsonPath("$.data.conversionEvidence.conversionFactor").value("100.000"));
        for (String invalid :
                List.of("100.000", "\"100\"", "\"0.000\"", "\"-1.000\"", "\"1.0001\"")) {
            rejected(conversion(run, manual.formatted(invalid, "EA")), 422, "VALIDATION_FAILED");
        }
        rejected(conversion(run, manual.formatted("\"100.000\"", "BOX")), 422, "VALIDATION_FAILED");
        conversionItem(
                """
                {"itemCode":"A","orderUnit":"EA","packageRule":{"unit":"PALLET","qty":"10.000"}}
                """);
        rejected(conversion(run, "{\"itemCode\":\"A\"}"), 422, "CONVERSION_UNKNOWN");
        rejected(conversion(run, manual.formatted("\"100.000\"", "EA")), 422, "VALIDATION_FAILED");
        conversionItem(
                """
                {"itemCode":"A","orderUnit":"EA","packageRule":{"unit":"BOX","qty":"10.000"}}
                """);
        rejected(conversion(run, manual.formatted("\"100.000\"", "EA")), 422, "VALIDATION_FAILED");
        conversionItem(
                """
                {"itemCode":"A","orderUnit":"BOX"}
                """);
        rejected(conversion(run, manual.formatted("\"100.000\"", "BOX")), 422, "VALIDATION_FAILED");
        assertThat(stored()).isEqualTo(before);
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "2  | 박스 | ,'packageRule':{'unit':'BOX','qty':'10.000'} | 20.000",
                "2  | 박스 | ,'packageRule':{'unit':'BX','qty':'10.000'}  | 20.000",
                "30 | 개   |                                             | 30.000",
                "2  | 박스 |                                             |",
                "2  | 묶음 | ,'packageRule':{'unit':'BOX','qty':'10.000'} |"
            })
    void uomPreviewComparesAliasesWithoutChangingTheDraft(
            int qty, String unit, String pack, String erpQty) throws Exception {
        var run = conversionRun();
        jdbc.sql("UPDATE venfit.purchase_request_line SET requested_qty = ?, requested_uom = ?")
                .params(qty, unit)
                .update();
        String before = stored();
        conversionItem(
                ("{'itemCode':'A','orderUnit':'EA'" + (pack == null ? "" : pack) + "}")
                        .replace('\'', '"'));
        var result = conversion(run, "{\"itemCode\":\"A\"}");
        if (erpQty == null) {
            rejected(result, 422, "CONVERSION_UNKNOWN");
        } else {
            result.andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.erpQty").value(erpQty))
                    .andExpect(jsonPath("$.data.erpUom").value("EA"))
                    .andExpect(jsonPath("$.data.conversionEvidence.fromUnit").value(unit))
                    .andExpect(jsonPath("$.data.conversionEvidence.toUnit").value("EA"));
        }
        assertThat(stored()).isEqualTo(before);
    }

    @Test
    void uomPreviewRequiresExactPrecisionAndKeepsLookupFailuresDistinct() throws Exception {
        var run = conversionRun();
        String before = stored();
        String selection = "{\"itemCode\":\"A\"}";
        rejected(conversion(run, selection), 422, "ITEM_NOT_FOUND");
        String item =
                """
                {"itemCode":"A","orderUnit":"EA","packageRule":{"unit":"BOX","qty":"0.125"}%s}
                """;
        erp(
                200,
                "{\"data\":{\"result\":\"MULTIPLE\",\"items\":[%s,%s]}}"
                        .formatted(item.formatted(""), item.formatted("")));
        rejected(conversion(run, selection), 422, "ITEM_AMBIGUOUS");
        erp(503, "{\"error\":{\"code\":\"ERP_UNAVAILABLE\",\"message\":\"x\",\"details\":[]}}");
        rejected(conversion(run, selection), 503, "ERP_UNAVAILABLE");
        erp(200, "{\"data\":{\"result\":\"NONE\"}}");
        rejected(conversion(run, selection), 503, "ERP_UNAVAILABLE");
        for (String precision : List.of("", ",\"orderUnitDecimals\":2")) {
            conversionItem(item.formatted(precision));
            rejected(conversion(run, selection), 422, "CONVERSION_UNKNOWN");
        }
        conversionItem(item.formatted(",\"orderUnitDecimals\":3"));
        conversion(run, selection)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.erpQty").value("0.375"));
        assertThat(stored()).isEqualTo(before);
    }

    @Test
    void uomPreviewChecksTheRunAndLineBeforeLookingUpTheItem() throws Exception {
        var run = conversionRun();
        String selection = "{\"itemCode\":\"A\"}";
        String before = stored();
        refused(
                conversion(chat("REQUESTER", otherRequest().toString(), null), selection),
                404,
                "NOT_FOUND");
        refused(
                mvc.perform(conversionTool(run, LINE, "quotation", selection)),
                403,
                "ACTION_NOT_ALLOWED");
        rejected(
                mvc.perform(conversionTool(run, UUID.randomUUID().toString(), "intake", selection)),
                404,
                "NOT_FOUND");
        assertThat(stored()).isEqualTo(before);

        var otherLine =
                jdbc.sql(
                                """
                                INSERT INTO venfit.purchase_request_line
                                    (tenant_id, purchase_request_id, line_no, raw_text, line_status)
                                SELECT tenant_id, purchase_request_id, 2, '다른 품목', 'DRAFT'
                                FROM venfit.purchase_request WHERE purchase_request_id = ?::uuid
                                RETURNING purchase_request_line_id
                                """)
                        .param(REQUEST)
                        .query(UUID.class)
                        .single();
        refused(
                conversion(chat("REQUESTER", REQUEST, otherLine.toString()), selection),
                404,
                "NOT_FOUND");

        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET closed_at = now(), closed_reason = 'LINE_DELETED'")
                .update();
        rejected(conversion(run, selection), 409, "LINE_CLOSED");
        jdbc.sql(
                        "UPDATE venfit.purchase_request SET requester_emp_no = 'M99999' WHERE purchase_request_id = ?::uuid")
                .param(REQUEST)
                .update();
        refused(conversion(run, selection), 404, "NOT_FOUND");
        jdbc.sql(
                        """
                        UPDATE venfit.purchase_request
                        SET requester_emp_no = 'M20101', tenant_id = '00000000-0000-4000-8000-0000000000c2'
                        WHERE purchase_request_id = ?::uuid
                        """)
                .param(REQUEST)
                .update();
        refused(conversion(run, selection), 404, "NOT_FOUND");
        assertThat(erpQuery).isNull();
    }

    @Test
    void requesterTargetsAreCheckedEvenWithoutHeaders() throws Exception {
        requesterLogin("REQUESTER");
        UUID free = chat("REQUESTER", null, null);
        UUID linked = chat("REQUESTER", REQUEST, null);
        UUID onLine = chat("REQUESTER", null, LINE);
        UUID otherRequest = otherRequest();
        for (UUID run : List.of(free, linked, onLine)) {
            items(run).andExpect(status().isOk());
            items(run, "X-Pr-Id", REQUEST, "X-Pr-Line-Id", LINE).andExpect(status().isOk());
            // 없는 품목행, 같은 요청자의 다른 구매요청에 붙인 품목행
            refused(items(run, "X-Pr-Line-Id", UUID.randomUUID()), 404, "NOT_FOUND");
            refused(items(run, "X-Pr-Id", otherRequest, "X-Pr-Line-Id", LINE), 404, "NOT_FOUND");
            refused(items(run, "X-Pr-Id", "x"), 422, "VALIDATION_FAILED");
        }
        // 자기 것이라도 실행에 연결된 구매요청이 아니면 안 된다
        items(free, "X-Pr-Id", otherRequest).andExpect(status().isOk());
        refused(items(linked, "X-Pr-Id", otherRequest), 404, "NOT_FOUND");

        erpQuery = null;
        for (String change :
                List.of(
                        "requester_emp_no = 'M99999'",
                        "requester_emp_no = 'M20101', tenant_id = '00000000-0000-4000-8000-0000000000c2'")) {
            jdbc.sql("UPDATE venfit.purchase_request SET " + change).update();
            refused(items(linked), 404, "NOT_FOUND");
            refused(items(onLine), 404, "NOT_FOUND");
            refused(items(free, "X-Pr-Id", REQUEST), 404, "NOT_FOUND");
            refused(items(free, "X-Pr-Line-Id", LINE), 404, "NOT_FOUND");
        }
        jdbc.sql("UPDATE venfit.task_run SET tenant_id = '00000000-0000-4000-8000-0000000000c2'")
                .update();
        refused(items(free), 404, "NOT_FOUND");
        assertThat(erpQuery).isNull();
    }

    @Test
    void onlyTheRequestersChatUsesTheItemTool() throws Exception {
        requesterLogin("REQUESTER", "BUYER");
        refused(items(chat("BUYER", null, null)), 403, "ACTION_NOT_ALLOWED");
        UUID run = chat("REQUESTER", null, null);
        for (String agent : List.of("requester", "buyer", "recommendation", "event", "INTAKE")) {
            refused(
                    mvc.perform(itemTool(run, agent).header("Authorization", "Bearer agent-token")),
                    403,
                    "ACTION_NOT_ALLOWED");
        }
        refused(
                mvc.perform(itemTool(run, "intake").header("Authorization", "")),
                403,
                "ACTION_NOT_ALLOWED");
        // 요청자 도구가 아니면 요청자 채팅에서도 품목행 헤더가 있어야 한다
        refused(
                mvc.perform(
                        onToolPort(
                                get(TOOL)
                                        .header("Authorization", "Bearer agent-token")
                                        .header("X-Run-Id", run)
                                        .header("X-Agent-Id", "quotation"))),
                422,
                "VALIDATION_FAILED");
        refused(items(run("RUNNING", "SYSTEM", LINE)), 403, "ACTION_NOT_ALLOWED");
        refused(
                items(run("RUNNING", "SYSTEM", LINE, "ERP_EVENT", "VENDOR_RECOMMEND")),
                403,
                "ACTION_NOT_ALLOWED");
        jdbc.sql("UPDATE venfit.task_run SET actor = 'SYSTEM', start_kind = 'SCHEDULE'").update();
        refused(items(run), 403, "ACTION_NOT_ALLOWED");
        jdbc.sql("UPDATE venfit.task_run SET actor = 'M20101', start_kind = 'CHAT_TURN'").update();
        items(run).andExpect(status().isOk());

        requesterLogin("BUYER");
        refused(items(run), 404, "NOT_FOUND");
        jdbc.sql("UPDATE venfit.task_run SET status = 'DONE', ended_at = now()").update();
        refused(items(run), 403, "ACTION_NOT_ALLOWED");
        assertThat(erpQuery).isEqualTo("name=비밀 품목&50A");
    }

    /** 실행이 다른 사람이나 다른 고객사의 대화에 잘못 이어졌으면 요청자 채팅으로 보지 않는다. */
    @ParameterizedTest
    @ValueSource(
            strings = {"emp_no = 'M99999'", "tenant_id = '00000000-0000-4000-8000-0000000000c2'"})
    void itemToolNeedsTheRequestersOwnConversation(String change) throws Exception {
        requesterLogin("REQUESTER");
        UUID run = chat("REQUESTER", null, null);
        items(run).andExpect(status().isOk());
        erpQuery = null;
        jdbc.sql("UPDATE venfit.conversation SET " + change).update();
        refused(items(run), 403, "ACTION_NOT_ALLOWED");
        assertThat(erpQuery).isNull();
    }

    /** T-03. 경로, 헤더, 실행에 연결된 초안이 모두 같은 본인 초안이어야 한다. */
    @Test
    void draftIsSavedOnlyThroughItsOwnRun(CapturedOutput output) throws Exception {
        requesterLogin("REQUESTER");
        UUID draft = otherRequest();
        UUID other = otherRequestOf(draft);
        UUID run = chat("REQUESTER", draft.toString(), null);
        refused(save(run, draft, other), 404, "NOT_FOUND");
        rejected(save(run, other, draft), 404, "NOT_FOUND");
        refused(save(run, other, other), 404, "NOT_FOUND");
        rejected(save(run, draft, null), 422, "VALIDATION_FAILED");
        refused(items(run, "X-Pr-Id", other), 404, "NOT_FOUND");
        // 초안이 연결되지 않은 실행
        rejected(save(chat("REQUESTER", null, null), draft, draft), 404, "NOT_FOUND");
        refused(
                save(chat("BUYER", draft.toString(), null), draft, draft),
                403,
                "ACTION_NOT_ALLOWED");
        for (String change :
                List.of(
                        "requester_emp_no = 'M99999'",
                        "requester_emp_no = 'M20101', tenant_id = '00000000-0000-4000-8000-0000000000c2'")) {
            jdbc.sql("UPDATE venfit.purchase_request SET " + change).update();
            refused(save(run, draft, draft), 404, "NOT_FOUND");
            refused(items(run), 404, "NOT_FOUND");
        }
        assertThat(
                        jdbc.sql(
                                        "SELECT count(*) FROM venfit.purchase_request_line WHERE purchase_request_id <> ?::uuid")
                                .param(REQUEST)
                                .query(Integer.class)
                                .single())
                .isZero();

        jdbc.sql(
                        "UPDATE venfit.purchase_request SET tenant_id = '00000000-0000-4000-8000-0000000000c1'")
                .update();
        save(run, draft, draft)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.purchaseRequestId").value(draft.toString()))
                .andExpect(jsonPath("$.data.versionNo").value(2));
        assertThat(output).doesNotContain("비밀 볼트");
    }

    /** T-38. U-010과 같은 내용을 본인 초안만 주고, 409 뒤 읽은 버전으로 다시 저장된다. */
    @Test
    void draftIsReadLikeTheScreenAndSavedAgain() throws Exception {
        requesterLogin("REQUESTER");
        var screen =
                new Cookie(
                        Cookies.SESSION,
                        sessions.create(
                                "M20101", idp.refresh(new LoginSessions.Tokens("old", "refresh"))));
        UUID draft = otherRequest();
        UUID other = otherRequestOf(draft);
        UUID run = chat("REQUESTER", draft.toString(), null);
        save(run, draft, draft).andExpect(status().isOk());
        rejected(save(run, draft, draft), 409, "VERSION_MISMATCH");

        String tool = body(read(run, "intake", draft, draft));
        assertThat(tool)
                .isEqualTo(
                        body(
                                mvc.perform(
                                        get("/api/v1/purchase-requests/" + draft + "/draft")
                                                .cookie(screen))));
        int version = JsonPath.<Integer>read(tool, "$.data.versionNo");
        assertThat(version).isEqualTo(2);
        String line = JsonPath.read(tool, "$.data.lines[0].purchaseRequestLineId");
        mvc.perform(
                        onToolPort(
                                put("/tools/v1/purchase-requests/" + draft + "/draft")
                                        .header("Authorization", "Bearer agent-token")
                                        .header("X-Run-Id", run)
                                        .header("X-Agent-Id", "intake")
                                        .header("X-Pr-Id", draft)
                                        .header("X-Pr-Line-Id", line)
                                        .header("If-Match", version)
                                        .contentType("application/json")
                                        .content(
                                                "{\"versionNo\":2,\"lines\":[{\"lineNo\":1,\"rawText\":\"볼트\",\"missingFields\":[]}]}")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.versionNo").value(3));

        refused(read(run, "quotation", draft, draft), 403, "ACTION_NOT_ALLOWED");
        refused(read(run, "intake", other, other), 404, "NOT_FOUND");
        rejected(read(run, "intake", other, draft), 404, "NOT_FOUND");
        rejected(read(run, "intake", draft, null), 422, "VALIDATION_FAILED");
        // 초안이 연결되지 않은 실행도 없는 대상은 주지 않는다
        UUID unlinked = chat("REQUESTER", null, null);
        UUID missing = UUID.randomUUID();
        refused(read(unlinked, "intake", missing, missing), 404, "NOT_FOUND");
        for (String change :
                List.of(
                        "requester_emp_no = 'M99999'",
                        "requester_emp_no = 'M20101', tenant_id = '00000000-0000-4000-8000-0000000000c2'")) {
            jdbc.sql("UPDATE venfit.purchase_request SET " + change).update();
            refused(read(run, "intake", draft, draft), 404, "NOT_FOUND");
        }
    }

    private ResultActions read(UUID run, String agent, UUID path, UUID header) throws Exception {
        var request =
                get("/tools/v1/purchase-requests/" + path + "/draft")
                        .header("Authorization", "Bearer agent-token")
                        .header("X-Run-Id", run)
                        .header("X-Agent-Id", agent);
        if (header != null) {
            request.header("X-Pr-Id", header);
        }
        return mvc.perform(onToolPort(request));
    }

    private ResultActions save(UUID run, UUID path, UUID header) throws Exception {
        var request =
                put("/tools/v1/purchase-requests/" + path + "/draft")
                        .header("Authorization", "Bearer agent-token")
                        .header("X-Run-Id", run)
                        .header("X-Agent-Id", "intake")
                        .header("If-Match", "1")
                        .contentType("application/json")
                        .content(
                                "{\"versionNo\":1,\"lines\":[{\"lineNo\":1,\"rawText\":\"비밀 볼트\",\"missingFields\":[]}]}");
        if (header != null) {
            request.header("X-Pr-Id", header);
        }
        return mvc.perform(onToolPort(request));
    }

    private UUID otherRequestOf(UUID draft) {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.purchase_request (tenant_id, conversation_id, requester_emp_no, status)
                        SELECT tenant_id, conversation_id, requester_emp_no, 'DRAFTING' FROM venfit.purchase_request WHERE purchase_request_id = ?
                        RETURNING purchase_request_id
                        """)
                .param(draft)
                .query(UUID.class)
                .single();
    }

    /** 화면의 검색과 조건, 결과가 같고, 실행을 시작한 직원의 그 채팅만 찾는다. */
    @Test
    void orchestratorsSearchOnlyTheEmployeesOwnConversations() throws Exception {
        requesterLogin("REQUESTER", "BUYER");
        UUID buyer = chat("BUYER", null, null);
        jdbc.sql("UPDATE venfit.purchase_request SET buyer_emp_no = 'M20101'").update();
        UUID requester = chat("REQUESTER", null, null);
        jdbc.sql(
                        "INSERT INTO venfit.conversation (tenant_id, emp_no, channel, status) SELECT tenant_id, 'M99999', channel, 'OPEN' FROM venfit.conversation")
                .update();
        for (var run : Map.of("requester", requester, "buyer", buyer).entrySet()) {
            String[] mine =
                    jdbc.sql(
                                    "SELECT conversation_id::text FROM venfit.conversation WHERE emp_no = 'M20101' AND channel = upper(?)")
                            .param(run.getKey())
                            .query(String.class)
                            .list()
                            .toArray(String[]::new);
            assertThat(mine).isNotEmpty();
            sessions(run.getValue(), run.getKey(), "")
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[*].conversationId", containsInAnyOrder(mine)));
        }
        sessions(requester, "requester", "?prNo=PR-NONE")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());
        String line =
                jdbc.sql(
                                """
                                INSERT INTO venfit.conversation (tenant_id, emp_no, channel, status, purchase_request_line_id, session_key)
                                SELECT tenant_id, 'M20101', 'BUYER', 'OPEN', purchase_request_line_id, 'tool-test'
                                FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?::uuid RETURNING conversation_id::text
                                """)
                        .param(LINE)
                        .query(String.class)
                        .single();
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET erp_item_code = 'CODE-1', item_name = '볼트' WHERE purchase_request_line_id = ?::uuid")
                .param(LINE)
                .update();
        for (String query : List.of("?itemCode=CODE-1", "?itemName=볼트")) {
            sessions(buyer, "buyer", query)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[*].conversationId", contains(line)));
        }
        sessions(buyer, "buyer", "?prNo=CODE-1").andExpect(jsonPath("$.data").isEmpty());
        // 헤더로 온 품목행은 담당인지 확인하고, 담당이 바뀐 품목행의 대화는 찾지 않는다
        mvc.perform(sessionTool(buyer, "buyer", "").header("X-Pr-Line-Id", LINE))
                .andExpect(status().isOk());
        jdbc.sql("UPDATE venfit.purchase_request SET buyer_emp_no = 'P30101'").update();
        refused(
                mvc.perform(sessionTool(buyer, "buyer", "").header("X-Pr-Line-Id", LINE)),
                404,
                "NOT_FOUND");
        sessions(buyer, "buyer", "?itemCode=CODE-1").andExpect(jsonPath("$.data").isEmpty());
        rejected(sessions(requester, "requester", "?from=yesterday"), 400, "INVALID_QUERY");
        for (String agent : List.of("intake", "quotation", "REQUESTER")) {
            refused(sessions(requester, agent, ""), 403, "ACTION_NOT_ALLOWED");
        }
        refused(sessions(buyer, "requester", ""), 403, "ACTION_NOT_ALLOWED");
        refused(sessions(requester, "buyer", ""), 403, "ACTION_NOT_ALLOWED");
    }

    @Test
    void toolResponsesUseRunTraceIdOnlyAfterPassingAllChecks() throws Exception {
        String runTrace = "abcdef0123456789abcdef0123456789";
        String forged = "11111111111111111111111111111111";
        requesterLogin("REQUESTER");
        UUID run = chat("REQUESTER", null, null);
        jdbc.sql("UPDATE venfit.task_run SET trace_id = ? WHERE task_run_id = ?")
                .params(runTrace, run)
                .update();

        // 모든 검사를 통과하면 성공 응답 헤더와 ERP 호출 헤더에 실행의 trace_id를 쓴다
        var ok =
                items(run, "X-Trace-Id", forged)
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse();
        assertThat(ok.getHeaders("X-Trace-Id")).containsExactly(runTrace);
        assertThat(erpTrace).isEqualTo(runTrace);
        assertThat(MDC.get("trace_id")).isNull();

        // 검사를 통과한 뒤 도구 안에서 오류가 나도 실행의 trace_id를 헤더와 오류 본문에 쓴다
        var toolError =
                mvc.perform(
                                sessionTool(run, "requester", "?from=yesterday")
                                        .header("X-Trace-Id", forged))
                        .andExpect(status().isBadRequest())
                        .andReturn()
                        .getResponse();
        assertThat(toolError.getHeaders("X-Trace-Id")).containsExactly(runTrace);
        assertThat(JsonPath.<String>read(toolError.getContentAsString(), "$.error.traceId"))
                .isEqualTo(runTrace);
        assertThat(MDC.get("trace_id")).isNull();

        // 실행의 trace_id가 비어 있으면 새로 만든 번호를 그대로 쓴다
        for (String empty : List.of("", "   ")) {
            jdbc.sql("UPDATE venfit.task_run SET trace_id = ? WHERE task_run_id = ?")
                    .params(empty.isEmpty() ? null : empty, run)
                    .update();
            var fallback =
                    items(run, "X-Trace-Id", forged)
                            .andExpect(status().isOk())
                            .andReturn()
                            .getResponse();
            assertThat(fallback.getHeaders("X-Trace-Id"))
                    .singleElement()
                    .asString()
                    .matches("[0-9a-f]{32}")
                    .isNotEqualTo(forged);
            assertThat(erpTrace).isEqualTo(fallback.getHeader("X-Trace-Id"));
            assertThat(MDC.get("trace_id")).isNull();
        }

        // 인증이나 실행 검사에서 거절하면 실행의 trace_id와 바깥 헤더를 쓰지 않는다
        jdbc.sql("UPDATE venfit.task_run SET trace_id = ? WHERE task_run_id = ?")
                .params(runTrace, run)
                .update();
        var badAgent =
                mvc.perform(
                                itemTool(run, "buyer")
                                        .header("Authorization", "Bearer agent-token")
                                        .header("X-Trace-Id", forged))
                        .andExpect(status().isForbidden())
                        .andReturn()
                        .getResponse();
        assertRefusedTrace(badAgent, runTrace, forged);

        var badCaller =
                mvc.perform(
                                itemTool(run, "intake")
                                        .header("Authorization", "")
                                        .header("X-Trace-Id", forged))
                        .andExpect(status().isForbidden())
                        .andReturn()
                        .getResponse();
        assertRefusedTrace(badCaller, runTrace, forged);

        // 다른 직원의 실행으로 거절한 경우에도 그 실행의 번호를 알려 주지 않는다
        IDP.reset();
        login();
        UUID buyerRun = run("RUNNING", "P20101", LINE);
        jdbc.sql("UPDATE venfit.task_run SET trace_id = ? WHERE task_run_id = ?")
                .params(runTrace, buyerRun)
                .update();
        jdbc.sql("UPDATE venfit.purchase_request SET buyer_emp_no = 'P99999'").update();
        var otherEmployee =
                mvc.perform(
                                tool(buyerRun)
                                        .header("Authorization", "Bearer agent-token")
                                        .header("X-Trace-Id", forged))
                        .andExpect(status().isNotFound())
                        .andReturn()
                        .getResponse();
        assertRefusedTrace(otherEmployee, runTrace, forged);
    }

    private static void assertRefusedTrace(
            MockHttpServletResponse response, String runTrace, String forged) throws Exception {
        String header = response.getHeader("X-Trace-Id");
        assertThat(response.getHeaders("X-Trace-Id")).singleElement();
        assertThat(header).matches("[0-9a-f]{32}").isNotEqualTo(runTrace).isNotEqualTo(forged);
        assertThat(JsonPath.<String>read(response.getContentAsString(), "$.error.traceId"))
                .isEqualTo(header);
        assertThat(MDC.get("trace_id")).isNull();
    }

    private ResultActions sessions(UUID run, String agent, String query) throws Exception {
        return mvc.perform(sessionTool(run, agent, query));
    }

    private MockHttpServletRequestBuilder sessionTool(UUID run, String agent, String query) {
        return onToolPort(
                get("/tools/v1/sessions" + query)
                        .header("Authorization", "Bearer agent-token")
                        .header("X-Run-Id", run)
                        .header("X-Agent-Id", agent));
    }

    /** T-05. 요청자 조회·검색, 후보 0·1·다건과 20건 상한, 타 직원·타 고객사·담당 요청·초안 제외. */
    @Test
    void requesterChecksOwnStatusAndSearchesRegisteredRequests() throws Exception {
        requesterLogin("REQUESTER", "BUYER");
        jdbc.sql(
                        """
                        INSERT INTO venfit.work_record (tenant_id, purchase_request_id, purchase_request_line_id, kind, actor_kind)
                        SELECT tenant_id, purchase_request_id, purchase_request_line_id, 'RECOMMEND_DONE', 'SYSTEM'
                        FROM venfit.purchase_request_line WHERE purchase_request_line_id = ?::uuid
                        """)
                .param(LINE)
                .update();

        UUID direct = chat("REQUESTER", REQUEST, null);
        var directTree =
                json.readTree(body(mvc.perform(requesterStatusTool(direct, REQUEST, REQUEST, ""))));
        assertThat(directTree.path("data").propertyNames()).containsExactly("status");
        var directStatus = directTree.path("data").path("status");
        assertThat(directStatus.propertyNames())
                .containsExactlyInAnyOrder(
                        "purchaseRequestId", "erpPrNo", "stage", "lines", "asOf");
        assertThat(directStatus.path("purchaseRequestId").asString()).isEqualTo(REQUEST);
        assertThat(directStatus.path("erpPrNo").asString()).isEqualTo("0010001046");
        assertThat(directStatus.path("stage").asString()).isEqualTo("RECOMMEND");
        assertThat(directStatus.path("asOf").asString()).endsWith("Z");
        assertThat(directStatus.path("lines").path(0).propertyNames())
                .containsExactlyInAnyOrder(
                        "lineNo",
                        "itemName",
                        "specs",
                        "requestedQty",
                        "requestedUom",
                        "erpQty",
                        "erpUom",
                        "conversionEvidence",
                        "requestedDeliveryDate",
                        "stage",
                        "onHold");
        // 빈 문자열 조건은 없는 것으로 본다
        mvc.perform(
                        requesterStatusTool(direct, REQUEST, REQUEST, "")
                                .param("erpPrNo", "")
                                .param("itemName", "  "))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status.purchaseRequestId").value(REQUEST))
                .andExpect(jsonPath("$.data.candidates").doesNotExist());
        for (String field : List.of("erpPrNo", "itemName")) {
            rejected(
                    mvc.perform(
                            requesterStatusTool(direct, REQUEST, REQUEST, "")
                                    .queryParam(field, "검색\0값")),
                    400,
                    "INVALID_QUERY");
        }

        // 초안이 연결된 채팅: 조건 없으면 초안 상태, 조건 있으면 본인 등록 요청만 검색한다
        UUID draft = otherRequest();
        insertStatusLine(draft, 1, "글라스 리프트 핀");
        UUID confirmWait =
                insertStatusRequest(
                        "00000000-0000-4000-8000-0000000000c1",
                        "M20101",
                        null,
                        "CONFIRM_WAIT",
                        null,
                        "2026-12-01T00:00:00Z");
        insertStatusLine(confirmWait, 1, "글라스 리프트 핀");
        // 같은 품목명의 다른 직원 요청, 본인에게 담당 배정된 요청, 다른 고객사 요청은 후보와 건수에 섞이지 않는다
        UUID otherEmp =
                insertStatusRequest(
                        "00000000-0000-4000-8000-0000000000c1",
                        "M99999",
                        "P20101",
                        "REGISTERED",
                        "PR-OTHER-EMP",
                        "2026-12-02T00:00:00Z");
        insertStatusLine(otherEmp, 1, "글라스 리프트 핀");
        UUID assignedAsBuyer =
                insertStatusRequest(
                        "00000000-0000-4000-8000-0000000000c1",
                        "M99999",
                        "M20101",
                        "REGISTERED",
                        "PR-AS-BUYER",
                        "2026-12-03T00:00:00Z");
        insertStatusLine(assignedAsBuyer, 1, "글라스 리프트 핀");
        UUID otherTenant =
                insertStatusRequest(
                        "00000000-0000-4000-8000-0000000000c2",
                        "M20101",
                        "P20101",
                        "REGISTERED",
                        "PR-OTHER-TENANT",
                        "2026-12-04T00:00:00Z");
        insertStatusLine(otherTenant, 1, "글라스 리프트 핀");

        UUID draftRun = chat("REQUESTER", draft.toString(), null);
        mvc.perform(requesterStatusTool(draftRun, draft.toString(), draft.toString(), ""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status.purchaseRequestId").value(draft.toString()))
                .andExpect(jsonPath("$.data.status.erpPrNo").isEmpty())
                .andExpect(jsonPath("$.data.status.stage").isEmpty())
                .andExpect(jsonPath("$.data.candidates").doesNotExist());

        // 본인 등록 건만 1건 맞으면 candidates 대신 status를 바로 돌려준다
        mvc.perform(
                        requesterStatusTool(
                                draftRun, draft.toString(), draft.toString(), "?itemName=글라스"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status.purchaseRequestId").value(REQUEST))
                .andExpect(jsonPath("$.data.status.erpPrNo").value("0010001046"))
                .andExpect(jsonPath("$.data.candidates").doesNotExist());

        // erpPrNo와 itemName이 모두 오면 둘 다 맞는 것만 찾는다
        mvc.perform(
                        requesterStatusTool(
                                draftRun,
                                draft.toString(),
                                draft.toString(),
                                "?erpPrNo=0010001046&itemName=글라스"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status.purchaseRequestId").value(REQUEST));
        var none =
                json.readTree(
                        body(
                                mvc.perform(
                                        requesterStatusTool(
                                                draftRun,
                                                draft.toString(),
                                                draft.toString(),
                                                "?erpPrNo=0010001046&itemName=없는품목"))));
        assertThat(none.path("data").propertyNames()).containsExactly("candidates");
        assertThat(none.path("data").path("candidates")).isEmpty();

        // 삭제된 등록 요청도 검색된다
        UUID deleted =
                insertStatusRequest(
                        "00000000-0000-4000-8000-0000000000c1",
                        "M20101",
                        "P20101",
                        "DELETED",
                        "PR-DEL-01",
                        "2026-12-05T00:00:00Z");
        UUID deletedLine = insertStatusLine(deleted, 1, "삭제품목");
        jdbc.sql(
                        "UPDATE venfit.purchase_request_line SET closed_at = '2026-12-28T00:00:00Z', closed_reason = 'PR_DELETED' WHERE purchase_request_line_id = ?")
                .param(deletedLine)
                .update();
        mvc.perform(
                        requesterStatusTool(
                                draftRun, draft.toString(), draft.toString(), "?erpPrNo=PR-DEL-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status.purchaseRequestId").value(deleted.toString()))
                .andExpect(jsonPath("$.data.status.lines[0].closedReason").value("PR_DELETED"))
                .andExpect(
                        jsonPath("$.data.status.lines[0].closedAt").value("2026-12-28T00:00:00Z"));

        // 후보가 여러 건이면 최근 순으로 목록 기본 건수(20건)까지 돌려준다
        for (int i = 1; i <= 25; i++) {
            UUID pr =
                    insertStatusRequest(
                            "00000000-0000-4000-8000-0000000000c1",
                            "M20101",
                            "P20101",
                            "REGISTERED",
                            "PR-VALVE-" + String.format("%02d", i),
                            "2026-12-" + String.format("%02d", i) + "T00:00:00Z");
            insertStatusLine(pr, 1, "벨브");
            if (i == 25) {
                insertStatusLine(pr, 2, "개스킷");
            }
        }
        var many =
                json.readTree(
                        body(
                                mvc.perform(
                                        requesterStatusTool(
                                                draftRun,
                                                draft.toString(),
                                                draft.toString(),
                                                "?itemName=벨브"))));
        assertThat(many.path("data").propertyNames()).containsExactly("candidates");
        var candidates = many.path("data").path("candidates");
        assertThat(candidates.size()).isEqualTo(20);
        assertThat(candidates.path(0).propertyNames())
                .containsExactlyInAnyOrder("purchaseRequestId", "erpPrNo", "itemNames");
        assertThat(candidates.path(0).path("erpPrNo").asString()).isEqualTo("PR-VALVE-25");
        assertThat(candidates.path(0).path("itemNames").toString()).isEqualTo("[\"벨브\",\"개스킷\"]");
        assertThat(candidates.path(19).path("erpPrNo").asString()).isEqualTo("PR-VALVE-06");
    }

    /** T-05. 헤더·경로 대조, 담당자 품목별 채팅 제한, 허용하지 않은 에이전트 거절. */
    @Test
    void statusToolEnforcesScopeHeadersAndAgents() throws Exception {
        requesterLogin("REQUESTER", "BUYER");
        UUID secondReq = otherRequest();
        UUID reqRun = chat("REQUESTER", REQUEST, null);
        // X-Pr-Id 누락은 422, 경로 불일치와 타인·타 고객사 대상은 404
        rejected(
                mvc.perform(
                        onToolPort(
                                get("/tools/v1/purchase-requests/" + REQUEST + "/status")
                                        .header("Authorization", "Bearer agent-token")
                                        .header("X-Run-Id", reqRun)
                                        .header("X-Agent-Id", "requester"))),
                422,
                "VALIDATION_FAILED");
        rejected(
                mvc.perform(requesterStatusTool(reqRun, REQUEST, secondReq.toString(), "")),
                404,
                "NOT_FOUND");
        refused(
                mvc.perform(
                        requesterStatusTool(
                                reqRun, secondReq.toString(), secondReq.toString(), "")),
                404,
                "NOT_FOUND");
        UUID otherEmp =
                insertStatusRequest(
                        "00000000-0000-4000-8000-0000000000c1",
                        "M99999",
                        "P20101",
                        "REGISTERED",
                        "PR-EMP-99",
                        "2026-12-01T00:00:00Z");
        UUID otherTenant =
                insertStatusRequest(
                        "00000000-0000-4000-8000-0000000000c2",
                        "M20101",
                        "P20101",
                        "REGISTERED",
                        "PR-TEN-99",
                        "2026-12-01T00:00:00Z");
        UUID freeReq = chat("REQUESTER", null, null);
        refused(
                mvc.perform(
                        requesterStatusTool(freeReq, otherEmp.toString(), otherEmp.toString(), "")),
                404,
                "NOT_FOUND");
        refused(
                mvc.perform(
                        requesterStatusTool(
                                freeReq, otherTenant.toString(), otherTenant.toString(), "")),
                404,
                "NOT_FOUND");
        // 구매 담당자 채팅에서는 요청자 에이전트로 부를 수 없다
        UUID buyerChatNoLine = chat("BUYER", null, null);
        refused(
                mvc.perform(requesterStatusTool(buyerChatNoLine, REQUEST, REQUEST, "")),
                403,
                "ACTION_NOT_ALLOWED");
        // 역할이 없으면 404
        requesterLogin("BUYER");
        refused(mvc.perform(requesterStatusTool(reqRun, REQUEST, REQUEST, "")), 404, "NOT_FOUND");

        // 구매 담당자: 품목별 채팅에서만 쓰고, 경로가 품목행의 구매요청이 아니면 404, 검색 조건은 400
        jdbc.sql("DELETE FROM venfit_auth.login_session").update();
        IDP.reset();
        login();
        UUID buyerRun = chat("BUYER", null, LINE, "P20101");
        var buyerTree =
                json.readTree(
                        body(mvc.perform(buyerStatusTool(buyerRun, "buyer", LINE, REQUEST, ""))));
        assertThat(buyerTree.path("data").propertyNames()).containsExactly("status");
        assertThat(buyerTree.path("data").path("status").propertyNames())
                .containsExactlyInAnyOrder(
                        "purchaseRequestId", "erpPrNo", "stage", "lines", "asOf");
        assertThat(buyerTree.path("data").path("status").path("purchaseRequestId").asString())
                .isEqualTo(REQUEST);
        mvc.perform(
                        buyerStatusTool(buyerRun, "buyer", LINE, REQUEST, "")
                                .param("erpPrNo", "")
                                .param("itemName", " "))
                .andExpect(status().isOk());
        for (String query :
                List.of("?erpPrNo=0010001046", "?itemName=핀", "?erpPrNo=0010001046&itemName=핀")) {
            rejected(
                    mvc.perform(buyerStatusTool(buyerRun, "buyer", LINE, REQUEST, query)),
                    400,
                    "INVALID_QUERY");
        }
        // 같은 담당자가 맡은 다른 구매요청이라도 X-Pr-Line-Id의 구매요청이 아니면 404
        rejected(
                mvc.perform(buyerStatusTool(buyerRun, "buyer", LINE, otherEmp.toString(), "")),
                404,
                "NOT_FOUND");
        rejected(
                mvc.perform(buyerStatusTool(buyerRun, "buyer", LINE, otherTenant.toString(), "")),
                404,
                "NOT_FOUND");
        UUID otherRequestLine = insertStatusLine(otherEmp, 1, "다른 요청 품목");
        rejected(
                mvc.perform(
                        buyerStatusTool(
                                buyerRun,
                                "buyer",
                                otherRequestLine.toString(),
                                otherEmp.toString(),
                                "")),
                404,
                "NOT_FOUND");
        UUID sameRequestLine = insertStatusLine(UUID.fromString(REQUEST), 2, "같은 요청의 다른 품목");
        rejected(
                mvc.perform(
                        buyerStatusTool(
                                buyerRun, "buyer", sameRequestLine.toString(), REQUEST, "")),
                404,
                "NOT_FOUND");
        UUID generalBuyerRun = chat("BUYER", null, null, "P20101");
        rejected(
                mvc.perform(buyerStatusTool(generalBuyerRun, "buyer", LINE, REQUEST, "")),
                404,
                "NOT_FOUND");
        rejected(
                mvc.perform(
                        buyerStatusTool(
                                chat("REQUESTER", REQUEST, null, "P20101"),
                                "buyer",
                                LINE,
                                REQUEST,
                                "")),
                404,
                "NOT_FOUND");
        // 품목행 헤더는 필수다
        refused(
                mvc.perform(
                        onToolPort(
                                get("/tools/v1/purchase-requests/" + REQUEST + "/status")
                                        .header("Authorization", "Bearer agent-token")
                                        .header("X-Run-Id", generalBuyerRun)
                                        .header("X-Agent-Id", "buyer"))),
                422,
                "VALIDATION_FAILED");
        // 허용하지 않은 에이전트와 자동 작업·종료 실행은 거절된다
        for (String agent :
                List.of(
                        "intake",
                        "recommendation",
                        "metadata",
                        "quotation",
                        "negotiation",
                        "handoff",
                        "event",
                        "REQUESTER",
                        "BUYER",
                        "")) {
            refused(
                    mvc.perform(buyerStatusTool(buyerRun, agent, LINE, REQUEST, "")),
                    403,
                    "ACTION_NOT_ALLOWED");
        }
        refused(
                mvc.perform(
                        buyerStatusTool(
                                run("RUNNING", "SYSTEM", LINE, "SCHEDULE", "QUOTE_COMPARE"),
                                "buyer",
                                LINE,
                                REQUEST,
                                "")),
                403,
                "ACTION_NOT_ALLOWED");
        refused(
                mvc.perform(
                        buyerStatusTool(run("DONE", "P20101", LINE), "buyer", LINE, REQUEST, "")),
                403,
                "ACTION_NOT_ALLOWED");
    }

    private MockHttpServletRequestBuilder requesterStatusTool(
            UUID run, String headerPrId, String pathPrId, String query) {
        return onToolPort(
                get("/tools/v1/purchase-requests/" + pathPrId + "/status" + query)
                        .header("Authorization", "Bearer agent-token")
                        .header("X-Run-Id", run)
                        .header("X-Agent-Id", "requester")
                        .header("X-Pr-Id", headerPrId));
    }

    private MockHttpServletRequestBuilder buyerStatusTool(
            UUID run, String agent, String lineId, String pathPrId, String query) {
        return onToolPort(
                get("/tools/v1/purchase-requests/" + pathPrId + "/status" + query)
                        .header("Authorization", "Bearer agent-token")
                        .header("X-Run-Id", run)
                        .header("X-Agent-Id", agent)
                        .header("X-Pr-Line-Id", lineId));
    }

    @Test
    void briefingUsesTheBuyerChatActorsAssignmentsWithoutTargetHeaders() throws Exception {
        UUID otherBuyer =
                insertStatusRequest(
                        "00000000-0000-4000-8000-0000000000c1",
                        "M20101",
                        "P20102",
                        "REGISTERED",
                        "PR-EMP-02",
                        "2026-12-01T00:00:00Z");
        insertStatusLine(otherBuyer, 1, "다른 담당자 품목");
        UUID buyer = chat("BUYER", null, null, "P20101");
        mvc.perform(briefingTool(buyer, "buyer"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.groups.NO_DUE[*].purchaseRequestId", contains(REQUEST)))
                .andExpect(jsonPath("$.data.groups.NO_DUE[0].type").value("RECOMMENDATION_DONE"))
                .andExpect(jsonPath("$.data.asOf").exists())
                .andExpect(jsonPath("$.meta").doesNotExist());
        refused(mvc.perform(briefingTool(buyer, "quotation")), 403, "ACTION_NOT_ALLOWED");
        refused(
                mvc.perform(briefingTool(buyer, "buyer").header("X-Pr-Line-Id", UUID.randomUUID())),
                404,
                "NOT_FOUND");

        requesterLogin("REQUESTER");
        UUID requester = chat("REQUESTER", null, null);
        refused(mvc.perform(briefingTool(requester, "buyer")), 403, "ACTION_NOT_ALLOWED");
    }

    @Test
    void termResolveRejectsDisallowedAgentsAndTasks() throws Exception {
        UUID quoteRun = run("RUNNING", "SYSTEM", LINE, "MAIL_RECEIVED", "QUOTE_EXTRACT");
        refused(
                mvc.perform(
                        onToolPort(
                                post("/tools/v1/terms/resolve")
                                        .contentType("application/json")
                                        .header("Authorization", "Bearer agent-token")
                                        .header("X-Run-Id", quoteRun)
                                        .header("X-Agent-Id", "quotation")
                                        .header("X-Pr-Line-Id", LINE)
                                        .content("{\"text\":\"밸브\"}"))),
                403,
                "ACTION_NOT_ALLOWED");
        UUID recommendRun = run("RUNNING", "SYSTEM", LINE, "ERP_EVENT", "VENDOR_RECOMMEND");
        refused(
                mvc.perform(
                        onToolPort(
                                post("/tools/v1/terms/resolve")
                                        .contentType("application/json")
                                        .header("Authorization", "Bearer agent-token")
                                        .header("X-Run-Id", recommendRun)
                                        .header("X-Agent-Id", "buyer")
                                        .header("X-Pr-Line-Id", LINE)
                                        .content("{\"text\":\"밸브\"}"))),
                403,
                "ACTION_NOT_ALLOWED");
        UUID compareRun = run("RUNNING", "SYSTEM", LINE, "MAIL_RECEIVED", "QUOTE_COMPARE");
        refused(
                mvc.perform(
                        onToolPort(
                                post("/tools/v1/terms/resolve")
                                        .contentType("application/json")
                                        .header("Authorization", "Bearer agent-token")
                                        .header("X-Run-Id", compareRun)
                                        .header("X-Agent-Id", "quotation")
                                        .header("X-Pr-Line-Id", LINE)
                                        .content("{\"text\":\"밸브\"}"))),
                403,
                "ACTION_NOT_ALLOWED");
    }

    private MockHttpServletRequestBuilder briefingTool(UUID run, String agent) {
        return onToolPort(
                get("/tools/v1/briefing")
                        .header("Authorization", "Bearer agent-token")
                        .header("X-Run-Id", run)
                        .header("X-Agent-Id", agent));
    }

    private UUID insertStatusRequest(
            String tenantId,
            String requester,
            String buyer,
            String status,
            String erpPrNo,
            String createdAt) {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.purchase_request (tenant_id, conversation_id, requester_emp_no, buyer_emp_no, status, request_key, erp_pr_no, created_at)
                        VALUES (?::uuid, '10000000-0000-4000-8000-0000000000f1'::uuid, ?, ?, ?, ?, ?, ?::timestamptz)
                        RETURNING purchase_request_id
                        """)
                .params(tenantId, requester, buyer, status, erpPrNo, erpPrNo, createdAt)
                .query(UUID.class)
                .single();
    }

    private UUID insertStatusLine(UUID purchaseRequestId, int lineNo, String itemName) {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.purchase_request_line (tenant_id, purchase_request_id, line_no, raw_text, item_name, line_status)
                        SELECT tenant_id, purchase_request_id, ?, ?, ?, 'REGISTERED'
                        FROM venfit.purchase_request WHERE purchase_request_id = ?
                        RETURNING purchase_request_line_id
                        """)
                .params(lineNo, itemName, itemName, purchaseRequestId)
                .query(UUID.class)
                .single();
    }

    private static void erp(int status, String answer) {
        erpStatus = status;
        erpAnswer = answer;
    }

    private UUID conversionRun() {
        requesterLogin("REQUESTER");
        jdbc.sql(
                        "UPDATE venfit.purchase_request SET status = 'DRAFTING', requester_emp_no = 'M20101'")
                .update();
        jdbc.sql(
                        """
                        UPDATE venfit.purchase_request_line
                        SET requested_qty = 3.000, requested_uom = 'BOX', line_status = 'QTY_HOLD',
                            hold_reason = 'CONVERSION_UNKNOWN'
                        """)
                .update();
        return chat("REQUESTER", REQUEST, LINE);
    }

    private static void conversionItem(String item) {
        erp(200, "{\"data\":{\"result\":\"SINGLE\",\"items\":[%s]}}".formatted(item));
    }

    private ResultActions conversion(UUID run, String body) throws Exception {
        return mvc.perform(conversionTool(run, LINE, "intake", body));
    }

    private MockHttpServletRequestBuilder conversionTool(
            UUID run, String pathLine, String agent, String body) {
        return onToolPort(
                post("/tools/v1/purchase-request-lines/" + pathLine + "/uom-conversion")
                        .header("Authorization", "Bearer agent-token")
                        .header("X-Run-Id", run)
                        .header("X-Pr-Id", REQUEST)
                        .header("X-Pr-Line-Id", LINE)
                        .header("X-Agent-Id", agent)
                        .contentType("application/json")
                        .content(body));
    }

    private void requesterLogin(String... roles) {
        jdbc.sql("DELETE FROM venfit_auth.login_session").update();
        IDP.empNo = "M20101";
        IDP.roles = List.of(roles);
        sessions.create("M20101", idp.refresh(new LoginSessions.Tokens("old", "refresh")));
    }

    /** 채팅 서비스가 만드는 것과 같은 모양의 실행. */
    private UUID chat(String channel, String request, String line) {
        return chat(channel, request, line, "M20101");
    }

    private UUID chat(String channel, String request, String line, String actor) {
        boolean buyer = "BUYER".equals(channel);
        UUID run = run("RUNNING", actor, buyer ? null : line);
        jdbc.sql(
                        """
                        WITH c AS (
                          INSERT INTO venfit.conversation (tenant_id, emp_no, channel, purchase_request_line_id, session_key, status)
                          SELECT tenant_id, actor, :channel, :line::uuid, :line::text, 'OPEN' FROM venfit.task_run WHERE task_run_id = :run
                          RETURNING conversation_id, tenant_id),
                        m AS (
                          INSERT INTO venfit.chat_message (tenant_id, conversation_id, turn_id, role, content)
                          SELECT tenant_id, conversation_id, gen_random_uuid(), 'USER', '질문' FROM c
                          RETURNING chat_message_id)
                        UPDATE venfit.task_run SET purchase_request_id = :request::uuid, chat_message_id = (SELECT chat_message_id FROM m)
                        WHERE task_run_id = :run
                        """)
                .param("channel", channel)
                .param("line", buyer ? line : null)
                .param("request", request)
                .param("run", run)
                .update();
        return run;
    }

    /** 같은 요청자의 다른 구매요청. */
    private UUID otherRequest() {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.purchase_request (tenant_id, conversation_id, requester_emp_no, status)
                        SELECT tenant_id, conversation_id, requester_emp_no, 'DRAFTING' FROM venfit.purchase_request
                        RETURNING purchase_request_id
                        """)
                .query(UUID.class)
                .single();
    }

    private String stored() {
        return jdbc.sql(
                        "SELECT p::text || l::text || (SELECT count(*) FROM venfit.tenant_code_map) FROM venfit.purchase_request p JOIN venfit.purchase_request_line l USING (purchase_request_id)")
                .query(String.class)
                .single();
    }

    private ResultActions items(UUID run, Object... headers) throws Exception {
        var request = itemTool(run, "intake").header("Authorization", "Bearer agent-token");
        for (int i = 0; i < headers.length; i += 2) {
            request.header((String) headers[i], headers[i + 1]);
        }
        return mvc.perform(request);
    }

    private MockHttpServletRequestBuilder itemTool(UUID run, String agent) {
        return onToolPort(
                get("/tools/v1/erp/items")
                        .param("name", "비밀 품목&50A")
                        .header("X-Run-Id", run)
                        .header("X-Agent-Id", agent));
    }

    private void login() {
        sessions.create("P20101", idp.refresh(new LoginSessions.Tokens("old", "refresh")));
    }

    private UUID run(String state, String actor, String line) {
        return run(state, actor, line, "CHAT_TURN", "CHAT");
    }

    private UUID run(String state, String actor, String line, String kind, String task) {
        asked = null;
        return jdbc.sql(
                        """
                        INSERT INTO venfit.task_run (tenant_id, start_kind, event_id, task, status, purchase_request_line_id, actor, started_at, ended_at)
                        VALUES ('00000000-0000-4000-8000-0000000000c1', :kind, gen_random_uuid()::text, :task, :state, :line::uuid, :actor,
                                now(), CASE WHEN :state IN ('PENDING', 'RUNNING') THEN NULL ELSE now() END)
                        RETURNING task_run_id
                        """)
                .param("state", state)
                .param("kind", kind)
                .param("task", task)
                .param("line", line)
                .param("actor", actor)
                .query(UUID.class)
                .single();
    }

    private ResultActions call(UUID run) throws Exception {
        return mvc.perform(tool(run).header("Authorization", "Bearer agent-token"));
    }

    private MockHttpServletRequestBuilder tool(UUID run, String agent) {
        return onToolPort(
                get(TOOL)
                        .header("Authorization", "Bearer agent-token")
                        .header("X-Run-Id", run)
                        .header("X-Agent-Id", agent)
                        .header("X-Pr-Line-Id", LINE));
    }

    private MockHttpServletRequestBuilder tool(UUID run) {
        return onToolPort(
                get(TOOL)
                        .header("X-Run-Id", run)
                        .header("X-Agent-Id", "quotation")
                        .header("X-Pr-Line-Id", LINE));
    }

    private MockHttpServletRequestBuilder onToolPort(MockHttpServletRequestBuilder request) {
        int tools = toolPort();
        return request.with(r -> {
            r.setLocalPort(tools);
            return r;
        });
    }

    private static void refused(ResultActions result, int status, String code) throws Exception {
        result.andExpect(status().is(status))
                .andExpect(jsonPath("$.error.code").value(code))
                .andExpect(request().attribute(ToolRun.NAME, (Object) null));
    }

    private ResultActions finish(UUID header, UUID path, String body) throws Exception {
        return finish(header, path, body, "quotation");
    }

    private ResultActions finish(UUID header, UUID path, String body, String agent)
            throws Exception {
        return mvc.perform(
                onToolPort(
                        post("/tools/v1/runs/" + path + "/finish")
                                .header("Authorization", "Bearer agent-token")
                                .header("X-Run-Id", header)
                                .header("X-Agent-Id", agent)
                                .header("X-Pr-Line-Id", LINE)
                                .contentType("application/json")
                                .content(body)));
    }

    private static void rejected(ResultActions result, int status, String code) throws Exception {
        result.andExpect(status().is(status)).andExpect(jsonPath("$.error.code").value(code));
    }

    private int toolPort() {
        var connectors =
                ((TomcatWebServer) server.getWebServer()).getTomcat().getService().findConnectors();
        return List.of(connectors).stream()
                .mapToInt(Connector::getLocalPort)
                .filter(p -> p != port)
                .findFirst()
                .orElseThrow();
    }

    private static int send(int port, String path, UUID run) throws Exception {
        try (var http = HttpClient.newHttpClient()) {
            return http.send(
                            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                                    .header("Authorization", "Bearer agent-token")
                                    .header("X-Run-Id", run.toString())
                                    .header("X-Agent-Id", "quotation")
                                    .header("X-Pr-Line-Id", LINE)
                                    .build(),
                            BodyHandlers.discarding())
                    .statusCode();
        }
    }

    private static String reviewed(boolean authenticated, String user, String audience) {
        return """
        {"apiVersion":"authentication.k8s.io/v1","kind":"TokenReview","metadata":{},
         "status":{"authenticated":%s,"user":{"username":"%s","uid":"1","groups":["system:authenticated"]},"audiences":["%s"]}}
        """
                .formatted(authenticated, user, audience);
    }
}
