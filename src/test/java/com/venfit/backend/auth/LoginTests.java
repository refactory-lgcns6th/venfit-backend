package com.venfit.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.util.UriComponentsBuilder;

/** 임시 사용자 없이 실제 보안 설정으로 도는 시험. */
@SpringBootTest
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class LoginTests {

	static final FakeIdp IDP = new FakeIdp();

	@Autowired
	MockMvc mvc;

	@Autowired
	JdbcClient jdbc;

	@DynamicPropertySource
	static void properties(DynamicPropertyRegistry registry) {
		registry.add("venfit.auth.issuer", IDP::issuer);
		registry.add("venfit.auth.base-url", () -> "https://localhost:8000");
		registry.add("venfit.auth.allowed-cidrs", () -> "127.0.0.1/32,10.40.0.0/16");
		registry.add("venfit.auth.trusted-proxies", () -> "10.30.0.0/16");
	}

	@BeforeEach
	void clean() {
		IDP.reset();
		jdbc.sql("DELETE FROM venfit_auth.login_session").update();
		jdbc.sql("DELETE FROM venfit.app_config WHERE config_key = 'auth/logout'").update();
	}

	@Test
	void loginGoesToTheIdpAndComesBackToTheScreen() throws Exception {
		MockHttpServletResponse started = start("/rfqs/1?tab=%ED%9A%8C%EC%8B%A0");
		var sent = UriComponentsBuilder.fromUriString(started.getRedirectedUrl()).build().getQueryParams();
		assertThat(started.getRedirectedUrl()).startsWith(IDP.issuer() + "/protocol/openid-connect/auth?");
		assertThat(sent.getFirst("code_challenge_method")).isEqualTo("S256");
		assertThat(sent.getFirst("redirect_uri")).isEqualTo("https://localhost:8000/api/v1/auth/callback");

		MockHttpServletResponse done = finish(started, state(started));
		assertThat(done.getRedirectedUrl()).isEqualTo("https://localhost:8000/rfqs/1?tab=%ED%9A%8C%EC%8B%A0");
		assertThat(IDP.tokenCalls.getFirst()).containsKeys("code_verifier", "code");
		assertThat(done.getCookie(Cookies.SESSION)).satisfies(c -> {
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

	@ParameterizedTest
	@ValueSource(strings = { "https://evil.example/", "//evil.example/", "/\\evil.example", "javascript:alert(1)", "rfqs", "/a\r\nSet-Cookie: x=1" })
	void returnToOutsideIsRejected(String returnTo) throws Exception {
		mvc.perform(get(LoginController.LOGIN).param("returnTo", returnTo)).andExpect(status().isUnprocessableContent());
	}

	@Test
	void wrongStateIsRejected() throws Exception {
		assertThat(finish(start("/"), "other").getStatus()).isEqualTo(401);
		mvc.perform(get(LoginController.CALLBACK).param("code", "c").param("state", "s")).andExpect(status().isUnauthorized())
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
		mvc.perform(get("/api/v1/me")).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.error.code").value("AUTH_REQUIRED"));
		mvc.perform(post(LoginController.LOGOUT)).andExpect(status().isUnauthorized());
		mvc.perform(get("/api/v1/me").cookie(new Cookie(Cookies.SESSION, "made-up"))).andExpect(status().isUnauthorized());
		mvc.perform(get("/readyz")).andExpect(status().isOk());
	}

	@ParameterizedTest
	@ValueSource(strings = { "last_activity_at = now() - interval '31 minutes'", "created_at = now() - interval '601 minutes'" })
	void sessionEnds(String change) throws Exception {
		Cookie session = login();
		jdbc.sql("UPDATE venfit_auth.login_session SET created_at = now() - interval '9 hours'").update();
		jdbc.sql("UPDATE venfit_auth.login_session SET " + change).update();
		mvc.perform(get("/api/v1/me").cookie(session)).andExpect(status().isUnauthorized());
	}

	@Test
	void onlyUserActivityExtendsTheSession() throws Exception {
		Cookie session = login();
		jdbc.sql("UPDATE venfit_auth.login_session SET created_at = now() - interval '9 hours', last_activity_at = now() - interval '20 minutes'").update();
		mvc.perform(get("/api/v1/me").cookie(session)).andExpect(status().isOk());
		assertThat(jdbc.sql("SELECT last_activity_at > now() - interval '1 minute' AND created_at < now() - interval '8 hours' FROM venfit_auth.login_session")
			.query(Boolean.class).single()).isTrue();
	}

	@Test
	void expiredTokenIsRenewedOnceForConcurrentRequests() throws Exception {
		IDP.life = -1;
		Cookie session = login();
		IDP.life = 300;
		IDP.roles = List.of("REQUESTER");
		Callable<Integer> call = () -> mvc.perform(get("/api/v1/me").cookie(session)).andExpect(jsonPath("$.data.roles[*]").value("REQUESTER"))
			.andReturn().getResponse().getStatus();
		try (var pool = Executors.newFixedThreadPool(4)) {
			for (var f : pool.invokeAll(List.of(call, call, call, call))) {
				assertThat(f.get()).isEqualTo(200);
			}
		}
		assertThat(IDP.tokenCalls).filteredOn(c -> c.get("grant_type").equals("refresh_token")).singleElement()
			.satisfies(c -> assertThat(c).containsEntry("refresh_token", "refresh-1"));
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

	@Test
	void tokenForAnotherClientIsRejected() throws Exception {
		IDP.azp = "other";
		mvc.perform(get("/api/v1/me").cookie(login())).andExpect(status().isUnauthorized());
	}

	@Test
	void writesNeedTheCsrfHeader() throws Exception {
		Cookie session = login();
		Cookie csrf = new Cookie("XSRF-TOKEN", "abc");
		mvc.perform(post(LoginController.LOGOUT).cookie(session)).andExpect(status().isForbidden()).andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
		mvc.perform(post(LoginController.LOGOUT).cookie(session, csrf).header("X-XSRF-TOKEN", "abd")).andExpect(status().isForbidden());
		assertThat(sessionCount()).isOne();
		mvc.perform(post(LoginController.LOGOUT).cookie(session, csrf).header("X-XSRF-TOKEN", "abc")).andExpect(status().isNoContent())
			.andExpect(r -> assertThat(r.getResponse().getCookie(Cookies.SESSION).getMaxAge()).isZero())
			.andExpect(r -> assertThat(r.getResponse().getCookie("XSRF-TOKEN").getMaxAge()).isZero());
		assertThat(sessionCount()).isZero();
		assertThat(IDP.logoutCalls).singleElement().satisfies(c -> assertThat(c).containsEntry("refresh_token", "refresh-1"));
	}

	@Test
	void failedIdpLogoutIsReportedButTheLocalSessionIsGone() throws Exception {
		Cookie session = login();
		IDP.failure = 500;
		IDP.failureCode = "server_error";
		mvc.perform(logout(session)).andExpect(status().isServiceUnavailable())
			.andExpect(r -> assertThat(r.getResponse().getCookie(Cookies.SESSION).getMaxAge()).isZero());
		assertThat(sessionCount()).isZero();
	}

	@Test
	void customerCanKeepTheIdpSession() throws Exception {
		jdbc.sql("INSERT INTO venfit.app_config (config_key, tenant_id, value) VALUES ('auth/logout', ?, '{\"idpLogout\": false}')")
			.param(UUID.fromString("00000000-0000-4000-8000-0000000000c1")).update();
		mvc.perform(logout(login())).andExpect(status().isNoContent());
		assertThat(IDP.logoutCalls).isEmpty();
	}

	@Test
	void onlyTheCompanyNetworkGetsIn() throws Exception {
		mvc.perform(from("203.0.113.5")).andExpect(status().isForbidden()).andExpect(jsonPath("$.error.code").value("NETWORK_NOT_ALLOWED"));
		mvc.perform(from("203.0.113.5").header("X-Forwarded-For", "10.40.0.10")).andExpect(status().isForbidden());
		mvc.perform(from("10.30.1.7")).andExpect(status().isForbidden());
		mvc.perform(from("10.30.1.7").header("X-Forwarded-For", "10.40.0.10, 203.0.113.5")).andExpect(status().isForbidden());
		mvc.perform(from("10.30.1.7").header("X-Forwarded-For", "not-an-address")).andExpect(status().isForbidden());
		mvc.perform(from("10.30.1.7").header("X-Forwarded-For", "203.0.113.5, 10.40.0.10")).andExpect(status().isFound());
	}

	@Test
	void tokensStayOutOfTheTableTheResponsesAndTheLog(CapturedOutput log) throws Exception {
		MockHttpServletResponse started = start("/");
		MockHttpServletResponse done = finish(started, state(started));
		String id = done.getCookie(Cookies.SESSION).getValue();
		byte[] stored = jdbc.sql("SELECT token_ciphertext FROM venfit_auth.login_session").query(byte[].class).single();
		assertThat(new String(stored, StandardCharsets.ISO_8859_1)).doesNotContain("refresh-1", "eyJ");
		assertThat(done.getHeaders("Set-Cookie").toString() + done.getContentAsString()).doesNotContain("refresh-1", "eyJ");
		assertThat(log.getAll()).doesNotContain("refresh-1", "eyJ", id);
	}

	private MockHttpServletRequestBuilder from(String address) {
		return get(LoginController.LOGIN).with(r -> {
			r.setRemoteAddr(address);
			return r;
		});
	}

	private static MockHttpServletRequestBuilder logout(Cookie session) {
		return post(LoginController.LOGOUT).cookie(session, new Cookie("XSRF-TOKEN", "abc")).header("X-XSRF-TOKEN", "abc");
	}

	private Cookie login() throws Exception {
		MockHttpServletResponse started = start("/");
		return finish(started, state(started)).getCookie(Cookies.SESSION);
	}

	private MockHttpServletResponse start(String returnTo) throws Exception {
		return mvc.perform(get(LoginController.LOGIN).param("returnTo", returnTo)).andExpect(status().isFound()).andExpect(header().exists("Location"))
			.andReturn().getResponse();
	}

	private MockHttpServletResponse finish(MockHttpServletResponse started, String state) throws Exception {
		IDP.nonce = UriComponentsBuilder.fromUriString(started.getRedirectedUrl()).build().getQueryParams().getFirst("nonce");
		return callback(started, state);
	}

	private MockHttpServletResponse callback(MockHttpServletResponse started, String state) throws Exception {
		return mvc.perform(get(LoginController.CALLBACK).param("code", "c").param("state", state).cookie(started.getCookie(Cookies.LOGIN))).andReturn()
			.getResponse();
	}

	private static String state(MockHttpServletResponse started) {
		return URLDecoder.decode(UriComponentsBuilder.fromUriString(started.getRedirectedUrl()).build().getQueryParams().getFirst("state"),
				StandardCharsets.UTF_8);
	}

	private int sessionCount() {
		return jdbc.sql("SELECT count(*) FROM venfit_auth.login_session").query(Integer.class).single();
	}

}
