package com.venfit.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import jakarta.servlet.http.Cookie;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.util.UriComponentsBuilder;

/** 임시 사용자 없이 실제 보안 설정으로 도는 시험. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class LoginTests {

    static final FakeIdp IDP = new FakeIdp();

    @Autowired MockMvc mvc;

    @Autowired JdbcClient jdbc;

    @Autowired LoginSessions sessions;

    @LocalServerPort int port;

    @Value("${venfit.tenant-id}")
    String tenant;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("venfit.auth.issuer", IDP::issuer);
        registry.add("venfit.auth.base-url", () -> "https://localhost:8000");
        registry.add("venfit.auth.allowed-cidrs", () -> "127.0.0.1/32,10.40.0.0/16");
        registry.add("venfit.auth.trusted-proxies", () -> "10.30.0.0/16");
        registry.add("venfit.notification.check-interval", () -> "1s");
    }

    @BeforeEach
    void clean() {
        IDP.reset();
        jdbc.sql("DELETE FROM venfit_auth.login_session").update();
        jdbc.sql("DELETE FROM venfit.app_config WHERE config_key = 'auth/logout'").update();
        jdbc.sql("DELETE FROM venfit.notification").update();
    }

    @Test
    void loginGoesToTheIdpAndComesBackToTheScreen() throws Exception {
        MockHttpServletResponse started = start("/rfqs/1?tab=%ED%9A%8C%EC%8B%A0");
        var sent =
                UriComponentsBuilder.fromUriString(started.getRedirectedUrl())
                        .build()
                        .getQueryParams();
        assertThat(started.getRedirectedUrl())
                .startsWith(IDP.issuer() + "/protocol/openid-connect/auth?");
        assertThat(sent.getFirst("code_challenge_method")).isEqualTo("S256");
        assertThat(sent.getFirst("redirect_uri"))
                .isEqualTo("https://localhost:8000/api/v1/auth/callback");

        MockHttpServletResponse done = finish(started, state(started));
        assertThat(done.getRedirectedUrl())
                .isEqualTo("https://localhost:8000/rfqs/1?tab=%ED%9A%8C%EC%8B%A0");
        assertThat(IDP.tokenCalls.getFirst()).containsKeys("code_verifier", "code");
        assertThat(done.getCookie(Cookies.SESSION))
                .satisfies(c -> {
                    assertThat(c.isHttpOnly()).isTrue();
                    assertThat(c.getSecure()).isTrue();
                    assertThat(c.getAttribute("SameSite")).isEqualTo("Lax");
                });
        assertThat(done.getCookie("XSRF-TOKEN").isHttpOnly()).isFalse();
        mvc.perform(get("/api/v1/me").cookie(done.getCookie(Cookies.SESSION)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.empNo").value("P20101"))
                .andExpect(jsonPath("$.data.displayName").value("P20101"))
                .andExpect(jsonPath("$.data.roles[*]").value("BUYER"))
                .andExpect(jsonPath("$.data.erpScopes[*]").value("erp.write"));
    }

    @Nested
    class RoleAccessTests {

        @Test
        void employeeWithoutRolesCanSignInReadTheirProfileAndSignOut() throws Exception {
            IDP.roles = List.of("offline_access");
            Cookie session = login();

            mvc.perform(get("/api/v1/me").cookie(session))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.empNo").value("P20101"))
                    .andExpect(jsonPath("$.data.roles").isEmpty())
                    .andExpect(jsonPath("$.data.erpScopes").isEmpty());
            mvc.perform(logout(session)).andExpect(status().isNoContent());
            assertThat(sessionCount()).isZero();
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "https://evil.example/",
                "//evil.example/",
                "/\\evil.example",
                "javascript:alert(1)",
                "rfqs",
                "/a\r\nSet-Cookie: x=1"
            })
    void returnToOutsideIsRejected(String returnTo) throws Exception {
        mvc.perform(get(LoginController.LOGIN).param("returnTo", returnTo))
                .andExpect(status().isUnprocessableContent());
    }

    @Test
    void wrongStateIsRejected() throws Exception {
        assertThat(finish(start("/"), "other").getStatus()).isEqualTo(401);
        mvc.perform(get(LoginController.CALLBACK).param("code", "c").param("state", "s"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("AUTH_REQUIRED"));
        assertThat(IDP.tokenCalls).isEmpty();
    }

    @Test
    void idTokenOfAnotherLoginIsRejected() throws Exception {
        MockHttpServletResponse started = start("/");
        IDP.nonce = "other";
        assertThat(callback(started, state(started)).getStatus()).isEqualTo(401);
        assertThat(sessionCount()).isZero();
    }

    @Test
    void employeeWithoutNumberCannotLogIn() throws Exception {
        IDP.empNo = null;
        MockHttpServletResponse started = start("/");
        assertThat(finish(started, state(started)).getStatus()).isEqualTo(401);
        assertThat(sessionCount()).isZero();
    }

    @Test
    void requestWithoutSessionNeedsLogin() throws Exception {
        mvc.perform(get("/api/v1/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("AUTH_REQUIRED"));
        mvc.perform(post(LoginController.LOGOUT)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/me").cookie(new Cookie(Cookies.SESSION, "made-up")))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(LoginController.LOGIN + "/idp")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/me").accept("text/event-stream"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("AUTH_REQUIRED"));
        mvc.perform(get("/readyz")).andExpect(status().isOk());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "last_activity_at = now() - interval '31 minutes'",
                "created_at = now() - interval '601 minutes'"
            })
    void sessionEnds(String change) throws Exception {
        Cookie session = login();
        jdbc.sql("UPDATE venfit_auth.login_session SET created_at = now() - interval '9 hours'")
                .update();
        jdbc.sql("UPDATE venfit_auth.login_session SET " + change).update();
        mvc.perform(get("/api/v1/me").cookie(session)).andExpect(status().isUnauthorized());
    }

    @Test
    void onlyUserActivityExtendsTheSession() throws Exception {
        Cookie session = login();
        jdbc.sql(
                        "UPDATE venfit_auth.login_session SET created_at = now() - interval '9 hours', last_activity_at = now() - interval '20 minutes'")
                .update();
        mvc.perform(get("/api/v1/me").cookie(session)).andExpect(status().isOk());
        assertThat(
                        jdbc.sql(
                                        "SELECT last_activity_at > now() - interval '1 minute' AND created_at < now() - interval '8 hours' FROM venfit_auth.login_session")
                                .query(Boolean.class)
                                .single())
                .isTrue();
    }

    /** 화면이 켜져만 있어도 부르는 알림 조회와 실시간 연결은 만료를 늦추지 않고, 만료된 세션도 받지 않는다. */
    @Test
    void openScreenDoesNotExtendTheSession() throws Exception {
        Cookie session = login();
        age("20 minutes");
        mvc.perform(get("/api/v1/notifications").cookie(session)).andExpect(status().isOk());
        try (var stream = stream(session)) {
            assertThat(stream.readLine()).isEqualTo(":"); // 연결 중의 확인도 지났다
        }
        assertThat(active()).isFalse();
        mvc.perform(
                        post("/api/v1/notifications/" + UUID.randomUUID() + "/read")
                                .cookie(session, new Cookie("XSRF-TOKEN", "abc"))
                                .header("X-XSRF-TOKEN", "abc"))
                .andExpect(status().isNotFound());
        assertThat(active()).isTrue();
        age("31 minutes");
        mvc.perform(get("/api/v1/notifications").cookie(session))
                .andExpect(status().isUnauthorized());
        assertThat(open(session).statusCode()).isEqualTo(401);
    }

    @Test
    void streamSendsOnlyMyNewNotifications() throws Exception {
        Cookie session = login();
        notify("P20101", "연결하기 전");
        try (var stream = stream(session)) {
            notify("P30101", "남의 알림");
            notify("00000000-0000-4000-8000-0000000000c2", "P20101", "다른 고객사의 알림");
            String id = notify("P20101", "새 알림");
            var event = event(stream);
            assertThat(event.getFirst()).isEqualTo("id: " + id);
            assertThat(event.get(1)).isEqualTo("event: HUMAN_REVIEW");
            assertThat(event.get(2))
                    .startsWith("data: {\"notificationId\":\"" + id)
                    .contains("\"message\":\"새 알림\"", "\"targetRef\":{\"a\": 1}");
            // 같은 알림을 되풀이하지 않는다
            String next = notify("P20101", "다음 알림");
            assertThat(event(stream).getFirst()).isEqualTo("id: " + next);
        }
        // HEAD는 화면이 끊어도 알 수 없어 연결을 열지 않는다
        mvc.perform(head("/api/v1/notifications/stream").cookie(session))
                .andExpect(status().isOk())
                .andExpect(request().asyncNotStarted());
        IDP.roles = List.of("ADMIN");
        assertThat(open(login()).statusCode()).isEqualTo(403);
    }

    /** 연결 중에 로그아웃했거나 로그인 서버에서 철회됐거나 확인하지 못하면, 새 알림을 보내지 않고 끊는다. */
    @ParameterizedTest
    @ValueSource(strings = {"LOGOUT", "LOGOUT_WHILE_CHECKING", "REVOKED", "ROLE", "IDP_DOWN"})
    void streamEndsWithTheLogin(String why) throws Exception {
        IDP.life = why.equals("ROLE") ? 3 : 300;
        Cookie session = login();
        IDP.life = 300;
        try (var stream = stream(session)) {
            switch (why) {
                case "LOGOUT" -> mvc.perform(logout(session));
                // 회사 로그인은 두고 세션만 지우는 고객사에서는 로그인 서버가 계속 살아 있다고 답한다
                case "LOGOUT_WHILE_CHECKING" ->
                        IDP.beforeAnswer = () -> sessions.delete(session.getValue());
                case "REVOKED" -> IDP.failure = 400;
                case "ROLE" -> {
                    IDP.roles = List.of("ADMIN"); // 갱신한 토큰에서 드러난다
                    Thread.sleep(3_500);
                }
                default -> {
                    IDP.failure = 500;
                    IDP.failureCode = "server_error";
                }
            }
            notify("P20101", "보내면 안 되는 알림");
            assertThat(stream.lines().toList()).noneMatch(l -> l.startsWith("id"));
        }
    }

    @Test
    void concurrentRequestsSurviveTokenRenewal() throws Exception {
        IDP.life = -1;
        Cookie session = login();
        IDP.life = 300;
        IDP.roles = List.of("REQUESTER");
        Callable<Integer> call =
                () ->
                        mvc.perform(get("/api/v1/me").cookie(session))
                                .andExpect(jsonPath("$.data.roles[*]").value("REQUESTER"))
                                .andReturn()
                                .getResponse()
                                .getStatus();
        try (var pool = Executors.newFixedThreadPool(4)) {
            for (var f : pool.invokeAll(List.of(call, call, call, call))) {
                assertThat(f.get()).isEqualTo(200);
            }
        }
        int calls = IDP.tokenCalls.size();
        mvc.perform(get("/api/v1/me").cookie(session)).andExpect(status().isOk());
        assertThat(IDP.tokenCalls).hasSize(calls);
    }

    @Test
    void sessionIsDeletedWhenTheIdpEndedItAndKeptWhenTheIdpIsDown() throws Exception {
        IDP.life = -1;
        Cookie session = login();
        IDP.failure = 500;
        IDP.failureCode = "server_error";
        mvc.perform(get("/api/v1/me").cookie(session)).andExpect(status().isServiceUnavailable());
        assertThat(sessionCount()).isOne();
        IDP.failure = 400;
        IDP.failureCode = "invalid_grant";
        mvc.perform(get("/api/v1/me").cookie(session)).andExpect(status().isUnauthorized());
        assertThat(sessionCount()).isZero();
    }

    /** 토큰이 살아 있으면 로그인 확인이, 만료됐으면 갱신이 늦는 경우다. */
    @ParameterizedTest
    @ValueSource(ints = {300, -1})
    void sessionStaysWhenTheIdpAnswersTooLate(int life) throws Exception {
        IDP.life = life;
        Cookie session = login();
        var slow = new CountDownLatch(1);
        IDP.slow = slow;
        try {
            mvc.perform(get("/api/v1/me").cookie(session))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.error.code").value("ERP_UNAVAILABLE"));
        } finally {
            IDP.slow = null;
            slow.countDown();
        }
        assertThat(sessionCount()).isOne();

        IDP.life = 300;
        mvc.perform(get("/api/v1/me").cookie(session)).andExpect(status().isOk());
    }

    /** 토큰이 만료되기 전이라도 관리자가 세션을 철회하면 다음 요청부터 막는다. */
    @Test
    void revokedLoginIsRefusedOnTheNextRequest() throws Exception {
        Cookie session = login();
        mvc.perform(get("/api/v1/data/mirror/status").cookie(session)).andExpect(status().isOk());
        IDP.failure = 400;
        mvc.perform(get("/api/v1/data/mirror/status").cookie(session))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("AUTH_REQUIRED"));
        assertThat(sessionCount()).isZero();

        IDP.failure = 0;
        IDP.roles = List.of("offline_access");
        mvc.perform(get("/api/v1/data/mirror/status").cookie(login()))
                .andExpect(status().isForbidden());
    }

    @Test
    void requestStopsButTheSessionStaysWhenTheIdpCannotBeAsked() throws Exception {
        Cookie session = login();
        IDP.failure = 500;
        IDP.failureCode = "server_error";
        mvc.perform(get("/api/v1/me").cookie(session)).andExpect(status().isServiceUnavailable());
        IDP.failure = 401;
        IDP.failureCode = "invalid_client";
        mvc.perform(get("/api/v1/me").cookie(session)).andExpect(status().isServiceUnavailable());
        assertThat(sessionCount()).isOne();
        IDP.failure = 0;
        mvc.perform(get("/api/v1/me").cookie(session)).andExpect(status().isOk());
    }

    /** 앞단 프록시가 대신 답한 경우. 확인할 때와 갱신할 때 모두 요청만 막고 세션은 둔다. */
    @ParameterizedTest
    @CsvSource({"400, <html>", "400, ''", "200, <html>", "200, ''", "204, ''", "302, ''"})
    void unreadableIdpAnswerStopsOnlyTheRequest(int status, String body) throws Exception {
        for (int life : new int[] {300, -1}) {
            IDP.reset();
            IDP.life = life;
            Cookie session = login();
            IDP.failure = status;
            IDP.rawBody = body;
            mvc.perform(get("/api/v1/me").cookie(session))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.error.code").value("ERP_UNAVAILABLE"));
        }
        assertThat(sessionCount()).isEqualTo(2);
    }

    /** 다른 요청이 철회 직전에 갱신한 토큰을 받아 와도 통과하지 않는다. */
    @Test
    void renewedTokenOfARevokedLoginIsRefused() throws Exception {
        IDP.life = -1;
        Cookie session = login();
        IDP.life = 300;
        IDP.revoked = true;
        mvc.perform(get("/api/v1/me").cookie(session)).andExpect(status().isUnauthorized());
        assertThat(sessionCount()).isZero();
    }

    /** 갱신 토큰을 한 번만 쓰게 한 로그인 서버에서는 늦은 요청이 거절되지만, 먼저 온 요청이 저장한 토큰으로 이어 간다. */
    @Test
    void loserOfARenewalUsesTheWinnersTokens() throws Exception {
        String id = login().getValue();
        var old = sessions.touch(id).orElseThrow();
        assertThat(sessions.renew(id, old, t -> new LoginSessions.Tokens("new", "new")))
                .isPresent();
        assertThat(
                        sessions.renew(
                                        id,
                                        old,
                                        t -> {
                                            throw new ApiException(ErrorCode.AUTH_REQUIRED, "");
                                        })
                                .orElseThrow()
                                .tokens()
                                .access())
                .isEqualTo("new");
        assertThat(
                        sessions.renew(id, old, t -> new LoginSessions.Tokens("late", "late"))
                                .orElseThrow()
                                .tokens()
                                .access())
                .isEqualTo("new");
        sessions.delete(id);
        assertThat(sessions.renew(id, old, t -> new LoginSessions.Tokens("late", "late")))
                .isEmpty();
        assertThat(sessionCount()).isZero();
    }

    @Test
    void tokenForAnotherClientIsRejected() throws Exception {
        IDP.azp = "other";
        mvc.perform(get("/api/v1/me").cookie(login())).andExpect(status().isUnauthorized());
    }

    @Test
    void writesNeedTheCsrfHeader() throws Exception {
        Cookie session = login();
        Cookie csrf = new Cookie("XSRF-TOKEN", "abc");
        mvc.perform(post(LoginController.LOGOUT).cookie(session))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
        mvc.perform(
                        post(LoginController.LOGOUT)
                                .cookie(session, csrf)
                                .header("X-XSRF-TOKEN", "abd"))
                .andExpect(status().isForbidden());
        assertThat(sessionCount()).isOne();
        mvc.perform(
                        post(LoginController.LOGOUT)
                                .cookie(session, csrf)
                                .header("X-XSRF-TOKEN", "abc"))
                .andExpect(status().isNoContent())
                .andExpect(r ->
                        assertThat(r.getResponse().getCookie(Cookies.SESSION).getMaxAge()).isZero())
                .andExpect(r ->
                        assertThat(r.getResponse().getCookie("XSRF-TOKEN").getMaxAge()).isZero());
        assertThat(sessionCount()).isZero();
        assertThat(IDP.logoutCalls)
                .singleElement()
                .satisfies(c -> assertThat(c).containsEntry("refresh_token", "refresh-1"));
    }

    @Test
    void failedIdpLogoutIsReportedButTheLocalSessionIsGone() throws Exception {
        Cookie session = login();
        IDP.failure = 500;
        IDP.failureCode = "server_error";
        mvc.perform(logout(session))
                .andExpect(status().isServiceUnavailable())
                .andExpect(r ->
                        assertThat(r.getResponse().getCookie(Cookies.SESSION).getMaxAge())
                                .isZero());
        assertThat(sessionCount()).isZero();
    }

    @Test
    void customerCanKeepTheIdpSession() throws Exception {
        jdbc.sql(
                        "INSERT INTO venfit.app_config (config_key, tenant_id, value) VALUES ('auth/logout', ?, '{\"idpLogout\": false}')")
                .param(UUID.fromString("00000000-0000-4000-8000-0000000000c1"))
                .update();
        mvc.perform(logout(login())).andExpect(status().isNoContent());
        assertThat(IDP.logoutCalls).isEmpty();
    }

    /** MockMvc는 톰캣의 오류 화면 이동을 하지 않아 실제 포트로 부른다. */
    @Test
    void serverErrorsAreNotTurnedIntoLoginErrors() throws Exception {
        Cookie session = login();
        var request =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/nothing"))
                        .header("Cookie", session.getName() + "=" + session.getValue());
        try (var http = HttpClient.newHttpClient()) {
            assertThat(http.send(request.build(), BodyHandlers.discarding()).statusCode())
                    .isEqualTo(404);
        }
    }

    @Test
    void onlyTheCompanyNetworkGetsIn() throws Exception {
        mvc.perform(from("203.0.113.5"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("NETWORK_NOT_ALLOWED"));
        mvc.perform(from("203.0.113.5").header("X-Forwarded-For", "10.40.0.10"))
                .andExpect(status().isForbidden());
        mvc.perform(
                        get(URI.create("/%61pi/v1/auth/login"))
                                .with(r -> {
                                    r.setRemoteAddr("203.0.113.5");
                                    return r;
                                }))
                .andExpect(status().isForbidden());
        mvc.perform(from("10.30.1.7")).andExpect(status().isForbidden());
        mvc.perform(from("10.30.1.7").header("X-Forwarded-For", "10.40.0.10, 203.0.113.5"))
                .andExpect(status().isForbidden());
        mvc.perform(from("10.30.1.7").header("X-Forwarded-For", "not-an-address"))
                .andExpect(status().isForbidden());
        mvc.perform(from("10.30.1.7").header("X-Forwarded-For", "203.0.113.5, 10.40.0.10"))
                .andExpect(status().isFound());
    }

    @Test
    void tokensStayOutOfTheTableTheResponsesAndTheLog(CapturedOutput log) throws Exception {
        MockHttpServletResponse started = start("/");
        MockHttpServletResponse done = finish(started, state(started));
        String id = done.getCookie(Cookies.SESSION).getValue();
        byte[] stored =
                jdbc.sql("SELECT token_ciphertext FROM venfit_auth.login_session")
                        .query(byte[].class)
                        .single();
        assertThat(new String(stored, StandardCharsets.ISO_8859_1))
                .doesNotContain("refresh-1", "eyJ");
        assertThat(done.getHeaders("Set-Cookie").toString() + done.getContentAsString())
                .doesNotContain("refresh-1", "eyJ");
        assertThat(log.getAll()).doesNotContain("refresh-1", "eyJ", id);
    }

    @Test
    void everyScreenResponseHasGeneratedTraceIdAndCleansMdc() throws Exception {
        String forged = "00000000000000000000000000000000";
        Cookie session = login();

        // 성공 응답은 바깥 헤더를 무시하고 새 번호를 준다
        var ok =
                mvc.perform(get("/api/v1/me").cookie(session).header("X-Trace-Id", forged))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse();
        assertThat(ok.getHeaders("X-Trace-Id"))
                .singleElement()
                .asString()
                .matches("[0-9a-f]{32}")
                .isNotEqualTo(forged);
        assertThat(MDC.get("trace_id")).isNull();

        // 인증·사내망·세션·CSRF 필터가 먼저 막은 오류 응답에도 헤더와 본문의 번호가 같다
        assertErrorTrace(
                mvc.perform(get("/api/v1/me").header("X-Trace-Id", forged))
                        .andExpect(status().isUnauthorized())
                        .andReturn()
                        .getResponse(),
                forged);
        assertErrorTrace(
                mvc.perform(from("203.0.113.5").header("X-Trace-Id", forged))
                        .andExpect(status().isForbidden())
                        .andReturn()
                        .getResponse(),
                forged);
        assertErrorTrace(
                mvc.perform(
                                post(LoginController.LOGOUT)
                                        .cookie(session)
                                        .header("X-Trace-Id", forged))
                        .andExpect(status().isForbidden())
                        .andReturn()
                        .getResponse(),
                forged);
        IDP.failure = 400;
        assertErrorTrace(
                mvc.perform(get("/api/v1/me").cookie(session).header("X-Trace-Id", forged))
                        .andExpect(status().isUnauthorized())
                        .andReturn()
                        .getResponse(),
                forged);
        IDP.failure = 0;

        // 알림 SSE 응답에도 추적 번호가 붙는다
        var sse = open(login());
        try (var ignored = sse.body()) {
            assertThat(sse.statusCode()).isEqualTo(200);
            assertThat(sse.headers().allValues("X-Trace-Id"))
                    .singleElement()
                    .asString()
                    .matches("[0-9a-f]{32}");
        }
    }

    private static void assertErrorTrace(MockHttpServletResponse response, String forged)
            throws Exception {
        String header = response.getHeader("X-Trace-Id");
        assertThat(response.getHeaders("X-Trace-Id")).singleElement();
        assertThat(header).matches("[0-9a-f]{32}").isNotEqualTo(forged);
        assertThat(JsonPath.<String>read(response.getContentAsString(), "$.error.traceId"))
                .isEqualTo(header);
        assertThat(MDC.get("trace_id")).isNull();
    }

    private MockHttpServletRequestBuilder from(String address) {
        return get(LoginController.LOGIN)
                .with(r -> {
                    r.setRemoteAddr(address);
                    return r;
                });
    }

    private HttpResponse<InputStream> open(Cookie session) throws Exception {
        return HttpClient.newHttpClient()
                .send(
                        HttpRequest.newBuilder(
                                        URI.create(
                                                "http://127.0.0.1:"
                                                        + port
                                                        + "/api/v1/notifications/stream"))
                                .header("Cookie", Cookies.SESSION + "=" + session.getValue())
                                .timeout(Duration.ofSeconds(10))
                                .build(),
                        BodyHandlers.ofInputStream());
    }

    private BufferedReader stream(Cookie session) throws Exception {
        var response = open(session);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type").orElseThrow())
                .startsWith("text/event-stream");
        return new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8));
    }

    /** 연결 유지 신호를 건너뛰고 다음 이벤트의 세 줄을 읽는다. */
    private static List<String> event(BufferedReader stream) throws Exception {
        String line = stream.readLine();
        while (line.isEmpty() || line.equals(":")) {
            line = stream.readLine();
        }
        return List.of(line, stream.readLine(), stream.readLine());
    }

    private String notify(String empNo, String message) {
        return notify(tenant, empNo, message);
    }

    private String notify(String tenant, String empNo, String message) {
        return jdbc.sql(
                        """
                        INSERT INTO venfit.notification (tenant_id, recipient_emp_no, kind, target_ref, message, status)
                        VALUES (?::uuid, ?, 'HUMAN_REVIEW', '{"a": 1}', ?, 'PENDING')
                        RETURNING notification_id::text\
                        """)
                .params(tenant, empNo, message)
                .query(String.class)
                .single();
    }

    private void age(String idle) {
        jdbc.sql(
                        "UPDATE venfit_auth.login_session SET created_at = now() - interval '9 hours', last_activity_at = now() - ?::interval")
                .param(idle)
                .update();
    }

    private boolean active() {
        return jdbc.sql(
                        "SELECT last_activity_at > now() - interval '1 minute' FROM venfit_auth.login_session")
                .query(Boolean.class)
                .single();
    }

    private static MockHttpServletRequestBuilder logout(Cookie session) {
        return post(LoginController.LOGOUT)
                .cookie(session, new Cookie("XSRF-TOKEN", "abc"))
                .header("X-XSRF-TOKEN", "abc");
    }

    private Cookie login() throws Exception {
        MockHttpServletResponse started = start("/");
        return finish(started, state(started)).getCookie(Cookies.SESSION);
    }

    private MockHttpServletResponse start(String returnTo) throws Exception {
        return mvc.perform(get(LoginController.LOGIN).param("returnTo", returnTo))
                .andExpect(status().isFound())
                .andExpect(header().exists("Location"))
                .andReturn()
                .getResponse();
    }

    private MockHttpServletResponse finish(MockHttpServletResponse started, String state)
            throws Exception {
        IDP.nonce =
                UriComponentsBuilder.fromUriString(started.getRedirectedUrl())
                        .build()
                        .getQueryParams()
                        .getFirst("nonce");
        return callback(started, state);
    }

    private MockHttpServletResponse callback(MockHttpServletResponse started, String state)
            throws Exception {
        return mvc.perform(
                        get(LoginController.CALLBACK)
                                .param("code", "c")
                                .param("state", state)
                                .cookie(started.getCookie(Cookies.LOGIN)))
                .andReturn()
                .getResponse();
    }

    private static String state(MockHttpServletResponse started) {
        return URLDecoder.decode(
                UriComponentsBuilder.fromUriString(started.getRedirectedUrl())
                        .build()
                        .getQueryParams()
                        .getFirst("state"),
                StandardCharsets.UTF_8);
    }

    private int sessionCount() {
        return jdbc.sql("SELECT count(*) FROM venfit_auth.login_session")
                .query(Integer.class)
                .single();
    }
}
