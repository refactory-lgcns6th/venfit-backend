package com.venfit.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import com.venfit.backend.auth.LoginSessions.Tokens;
import com.venfit.backend.common.Access;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.ErrorCode;
import com.venfit.backend.common.ToolRun;
import com.venfit.backend.erpclient.ErpClient;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** 로그인 토큰을 ERP용으로 바꾸고, ERP가 401을 주면 한 번만 다시 부른다. */
@SpringBootTest
@ExtendWith(OutputCaptureExtension.class)
class ErpTokenTests {

    static final FakeIdp IDP = new FakeIdp();

    /** 어댑터가 받은 토큰과 요청 키. */
    static final List<List<String>> CALLS = Collections.synchronizedList(new ArrayList<>());

    /** 어댑터가 앞으로 401로 답할 횟수. */
    static volatile int refusals;

    @Autowired Access access;

    @Autowired ErpClient erp;

    @Autowired LoginSessions sessions;

    @Autowired Idp idp;

    @Autowired JdbcClient jdbc;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        HttpServer adapter = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        adapter.createContext(
                "/",
                x -> {
                    x.getRequestBody().readAllBytes();
                    CALLS.add(
                            List.of(
                                    x.getRequestHeaders().getFirst(ErpClient.TOKEN),
                                    String.valueOf(x.getRequestHeaders().getFirst(ErpClient.KEY))));
                    boolean refused = refusals-- > 0;
                    byte[] body =
                            (refused
                                            ? "{\"error\":{\"code\":\"AUTH_REQUIRED\",\"message\":\"\",\"details\":[]}}"
                                            : "{\"data\":{\"prNo\":\"1\",\"lines\":[]}}")
                                    .getBytes();
                    x.getResponseHeaders().add("Content-Type", "application/json");
                    x.sendResponseHeaders(refused ? 401 : 200, body.length);
                    x.getResponseBody().write(body);
                    x.close();
                });
        adapter.start();
        registry.add(
                "spring.http.serviceclient.erp.base-url",
                () -> "http://127.0.0.1:" + adapter.getAddress().getPort());
        registry.add("venfit.auth.issuer", IDP::issuer);
    }

    @BeforeEach
    void login() {
        RequestContextHolder.resetRequestAttributes(); // 시험 도구가 넣어 둔 요청을 비운다
        IDP.reset();
        CALLS.clear();
        refusals = 0;
        login(300);
        IDP.tokenCalls.clear();
    }

    @AfterEach
    void logout() {
        SecurityContextHolder.clearContext();
        RequestContextHolder.resetRequestAttributes();
        jdbc.sql("DELETE FROM venfit_auth.login_session").update();
    }

    private String login(int life) {
        IDP.life = life;
        Tokens tokens = idp.refresh(new Tokens("", "refresh-0"));
        IDP.life = 300;
        String id = sessions.create("P20101", tokens);
        var login = new Login(id, new CurrentUser("P20101", Set.of(Role.BUYER)), "P20101", tokens);
        SecurityContextHolder.getContext()
                .setAuthentication(
                        UsernamePasswordAuthenticationToken.authenticated(login, null, List.of()));
        return id;
    }

    @Test
    void employeeTokenIsExchangedForTheConnectedErpOnly() throws Exception {
        var read = claims(access.erpToken(false));
        assertThat(read.getAudience()).containsExactly("erp-vdf");
        assertThat(read.getStringClaim("empNo")).isEqualTo("P20101");
        assertThat(claims(access.erpToken(true)).getStringClaim("scope")).contains("erp.write");
        assertThat(IDP.tokenCalls)
                .extracting(c -> c.get("scope"))
                .containsExactly("erp-vdf-aud", "erp-vdf-aud erp.write");
        assertThat(IDP.tokenCalls)
                .allSatisfy(c ->
                        assertThat(c)
                                .containsEntry(
                                        "grant_type",
                                        "urn:ietf:params:oauth:grant-type:token-exchange"));
    }

    @Test
    void missingWriteScopeStopsBeforeTheErp() {
        IDP.erpWrite = false;
        assertCode(() -> access.erpToken(true), ErrorCode.ERP_FORBIDDEN);
        assertThat(access.erpToken(false)).isNotBlank();
    }

    @Test
    void tokenForAnotherErpIsNotUsed() {
        IDP.erpAudience = List.of("erp-vdf", "erp-dodam");
        assertCode(() -> access.erpToken(false), ErrorCode.ERP_UNAVAILABLE);
        assertCode(access::erpReadToken, ErrorCode.ERP_UNAVAILABLE);
    }

    @Test
    void workWithoutAPersonUsesTheReadOnlyAccount() throws Exception {
        SecurityContextHolder.clearContext();
        assertThat(claims(access.erpReadToken()).getStringClaim("empNo")).isEqualTo("VENFIT_COMM");
        assertThat(IDP.tokenCalls)
                .singleElement()
                .satisfies(c ->
                        assertThat(c)
                                .containsEntry("client_id", "svc-erp-vdf-read")
                                .doesNotContainKey("scope"));
        assertCode(() -> access.erpToken(false), ErrorCode.AUTH_REQUIRED);
    }

    @Test
    void refusedCallIsRetriedOnceWithTheSameKeyAndKindOfToken() throws Exception {
        refusals = 1;
        erp.createPr(access.erpToken(true), "key-1", new ErpClient.PrCreate("P20101", List.of()));
        assertThat(CALLS).hasSize(2).extracting(c -> c.get(1)).containsOnly("key-1");
        assertThat(CALLS.get(1).get(0)).isNotEqualTo(CALLS.get(0).get(0));
        assertThat(claims(CALLS.get(1).get(0)).getStringClaim("scope")).contains("erp.write");

        CALLS.clear();
        refusals = 1;
        erp.pr(access.erpReadToken(), "1");
        assertThat(claims(CALLS.get(1).get(0)).getStringClaim("azp")).isEqualTo("svc-erp-vdf-read");
    }

    @Test
    void secondRefusalIsNotALoginProblem(CapturedOutput output) {
        refusals = 5;
        String token = access.erpToken(false);
        assertNotProcessed(token);
        assertThat(CALLS).hasSize(2);
        assertThat(output.getAll())
                .contains("새로 받은 토큰도 거절함")
                .doesNotContain(token, CALLS.get(1).get(0));
    }

    @Test
    void refusalFollowedByABrokenIdpIsKnownNotToBeProcessed() {
        String token = access.erpToken(false);
        refusals = 1;
        IDP.failure = 500;
        assertNotProcessed(token);
        assertThat(CALLS).hasSize(1);
    }

    @Test
    void loginTokenTheIdpSeesAsExpiredIsRenewedOnce() {
        IDP.refusedLogin = loginToken();
        assertThat(access.erpToken(true)).isNotBlank();
        assertThat(IDP.tokenCalls)
                .extracting(c -> c.get("grant_type"))
                .filteredOn("refresh_token"::equals)
                .hasSize(1);
    }

    private void assertNotProcessed(String token) {
        assertThatThrownBy(() -> erp.pr(token, "1"))
                .isInstanceOfSatisfying(
                        ApiException.class,
                        e -> {
                            assertThat(e.code()).isEqualTo(ErrorCode.ERP_UNAVAILABLE);
                            assertThat(e.details()).containsExactly(ErpClient.NOT_PROCESSED);
                        });
    }

    private static String loginToken() {
        return ((Login) SecurityContextHolder.getContext().getAuthentication().getPrincipal())
                .tokens()
                .access();
    }

    @Test
    void endedLoginIsNotReplacedByTheReadOnlyAccount() {
        String token = access.erpToken(false);
        refusals = 5;
        IDP.refusedLogin = loginToken();
        IDP.failure = 400;
        assertCode(() -> erp.pr(token, "1"), ErrorCode.AUTH_REQUIRED);
        assertThat(CALLS).hasSize(1);
        assertThat(IDP.tokenCalls).noneMatch(c -> c.get("grant_type").equals("client_credentials"));
    }

    @Test
    void loginTokenExpiredDuringTheRequestIsRenewed() {
        String id = login(-1);
        assertThat(access.erpToken(false)).isNotBlank();
        assertThat(IDP.tokenCalls).extracting(c -> c.get("grant_type")).contains("refresh_token");
        login(-1);
        sessions.delete(
                ((Login) SecurityContextHolder.getContext().getAuthentication().getPrincipal())
                        .sessionId());
        assertCode(() -> access.erpToken(false), ErrorCode.AUTH_REQUIRED);
        assertThat(sessions.touch(id)).isPresent();
    }

    @Test
    void brokenIdpIsNotALoginProblem() {
        IDP.failure = 500;
        assertCode(() -> access.erpToken(false), ErrorCode.ERP_UNAVAILABLE);
        assertCode(access::erpReadToken, ErrorCode.ERP_UNAVAILABLE);
        IDP.failure = 401;
        IDP.failureCode = "invalid_client";
        assertCode(() -> access.erpToken(false), ErrorCode.ERP_UNAVAILABLE);
        IDP.failure = 400;
        IDP.failureCode = "invalid_request";
        IDP.failureText = "Standard token exchange is not enabled for the requested client";
        assertCode(() -> access.erpToken(false), ErrorCode.ERP_UNAVAILABLE);
    }

    @Test
    void unknownErpOrMissingSecretStopsTheServer() {
        assertThatThrownBy(() -> properties("SAP", Map.of("sap", "x")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> properties("DODAM", Map.of("vdf", "x", "dodam", "")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(properties("DODAM", Map.of("dodam", "x")).erp()).isEqualTo("dodam");
    }

    @Test
    void erpTokensStayOutOfTheLog(CapturedOutput output) {
        refusals = 5;
        String token = access.erpToken(true);
        assertCode(() -> erp.pr(token, "1"), ErrorCode.ERP_UNAVAILABLE);
        CALLS.forEach(c -> assertThat(output.getAll()).doesNotContain(c.get(0)));
    }

    /** 도구 요청에는 화면 로그인이 없다. */
    private static ToolRun run(String actor) {
        SecurityContextHolder.clearContext();
        return new ToolRun(UUID.randomUUID(), "CHAT", actor);
    }

    @Test
    void toolUsesTheEmployeeWhoStartedTheRunAndNeverExtendsTheSession() throws Exception {
        jdbc.sql(
                        "UPDATE venfit_auth.login_session SET created_at = now() - interval '1 hour', last_activity_at = now() - interval '20 minutes'")
                .update();
        var token = claims(access.erpToken(run("P20101")));
        assertThat(token.getStringClaim("empNo")).isEqualTo("P20101");
        assertThat(token.getStringClaim("scope")).doesNotContain("erp.write");
        assertThat(
                        jdbc.sql(
                                        "SELECT last_activity_at < now() - interval '19 minutes' FROM venfit_auth.login_session")
                                .query(Boolean.class)
                                .single())
                .isTrue();
        assertThat(claims(access.erpToken(run("SYSTEM"))).getStringClaim("empNo"))
                .isEqualTo("VENFIT_COMM");
    }

    @Test
    void toolGetsANewTokenOfTheSameEmployeeWhenTheErpRefuses(CapturedOutput output)
            throws Exception {
        String token = access.erpToken(run("P20101"));
        refusals = 1;
        erp.pr(token, "1");
        assertThat(CALLS).hasSize(2);
        assertThat(CALLS.get(1).get(0)).isNotEqualTo(token);
        assertThat(claims(CALLS.get(1).get(0)).getStringClaim("empNo")).isEqualTo("P20101");
        assertThat(output.getAll()).doesNotContain(token, CALLS.get(1).get(0));
    }

    @Test
    void toolRenewsALoginTheIdpSeesAsExpired() {
        IDP.refusedLogin = loginToken();
        assertThat(access.erpToken(run("P20101"))).isNotBlank();
        assertThat(IDP.tokenCalls)
                .extracting(c -> c.get("grant_type"))
                .filteredOn("refresh_token"::equals)
                .hasSize(1);
    }

    @Test
    void toolDoesNotFallBackToTheReadOnlyAccountWhenTheLoginEnded() {
        String token = access.erpToken(run("P20101"));
        assertCode(() -> access.erpToken(run("P99999")), ErrorCode.AUTH_REQUIRED);
        jdbc.sql("DELETE FROM venfit_auth.login_session").update();
        assertCode(() -> access.erpToken(run("P20101")), ErrorCode.AUTH_REQUIRED);
        refusals = 1;
        assertCode(() -> erp.pr(token, "1"), ErrorCode.AUTH_REQUIRED);
        assertThat(IDP.tokenCalls).noneMatch(c -> c.get("grant_type").equals("client_credentials"));
    }

    private static void request() {
        RequestContextHolder.setRequestAttributes(
                new ServletRequestAttributes(new MockHttpServletRequest()));
    }

    @Test
    void sameRequestReusesATokenOnlyForTheSamePersonAndScope() throws Exception {
        request();
        String read = access.erpToken(false);
        String write = access.erpToken(true);
        String readOnly = access.erpReadToken();
        assertThat(access.erpToken(false)).isEqualTo(read);
        assertThat(access.erpToken(true)).isEqualTo(write);
        assertThat(access.erpReadToken()).isEqualTo(readOnly);
        assertThat(IDP.tokenCalls).hasSize(3);
        assertThat(claims(read).getStringClaim("scope")).doesNotContain("erp.write");
        assertThat(claims(write).getStringClaim("scope")).contains("erp.write");
        assertThat(claims(readOnly).getStringClaim("empNo")).isEqualTo("VENFIT_COMM");

        request();
        assertThat(access.erpToken(false)).isNotEqualTo(read);
        assertThat(IDP.tokenCalls).hasSize(4);
    }

    @Test
    void workOutsideARequestNeverReusesAToken() {
        assertThat(access.erpReadToken()).isNotEqualTo(access.erpReadToken());
        assertThat(IDP.tokenCalls).hasSize(2);
    }

    @Test
    void refusedTokenIsNotReusedInTheSameRequest() {
        request();
        String old = access.erpToken(false);
        refusals = 1;
        erp.pr(old, "1");
        String renewed = CALLS.get(1).get(0);
        assertThat(renewed).isNotEqualTo(old);
        assertThat(access.erpToken(false)).isEqualTo(renewed);

        refusals = 1;
        IDP.failure = 500;
        assertNotProcessed(renewed);
        IDP.failure = 0;
        assertThat(access.erpToken(false)).isNotIn(old, renewed);
    }

    @Test
    void toolReusesTheTokenOnlyForTheSameEmployee() throws Exception {
        request();
        ToolRun run = run("P20101");
        String token = access.erpToken(run);
        assertThat(access.erpToken(run)).isEqualTo(token);
        assertThat(claims(access.erpToken(run("SYSTEM"))).getStringClaim("empNo"))
                .isEqualTo("VENFIT_COMM");
        assertCode(() -> access.erpToken(run("P99999")), ErrorCode.AUTH_REQUIRED);

        refusals = 1;
        erp.pr(token, "1");
        assertThat(access.erpToken(run)).isEqualTo(CALLS.get(1).get(0)).isNotEqualTo(token);
    }

    private static AuthProperties properties(String erp, Map<String, String> secrets) {
        return new AuthProperties("", "", "", "", "", List.of(), List.of(), erp, secrets);
    }

    private static JWTClaimsSet claims(String token) throws Exception {
        return SignedJWT.parse(token).getJWTClaimsSet();
    }

    private static void assertCode(
            org.assertj.core.api.ThrowableAssert.ThrowingCallable call, ErrorCode code) {
        assertThatThrownBy(call)
                .isInstanceOfSatisfying(
                        ApiException.class, e -> assertThat(e.code()).isEqualTo(code));
    }
}
