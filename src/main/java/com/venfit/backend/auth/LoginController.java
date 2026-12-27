package com.venfit.backend.auth;

import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.CurrentUser.Role;
import com.venfit.backend.common.Data;
import com.venfit.backend.common.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Arrays;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestCustomizers;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** U-143 로그인 시작, U-145 로그아웃, U-119 내 정보. U-144 로그인 완료는 SecurityConfig가 처리한다. */
@RestController
class LoginController {

    static final String LOGIN = "/api/v1/auth/login";

    static final String CALLBACK = "/api/v1/auth/callback";

    static final String LOGOUT = "/api/v1/auth/logout";

    private final DefaultOAuth2AuthorizationRequestResolver resolver;

    private final LoginRequests requests;

    private final LoginSessions sessions;

    private final Cookies cookies;

    private final CsrfTokenRepository csrf;

    private final Idp idp;

    private final JdbcClient jdbc;

    LoginController(
            ClientRegistrationRepository registrations,
            LoginRequests requests,
            LoginSessions sessions,
            Cookies cookies,
            CsrfTokenRepository csrf,
            Idp idp,
            JdbcClient jdbc) {
        this.resolver = new DefaultOAuth2AuthorizationRequestResolver(registrations, LOGIN);
        this.resolver.setAuthorizationRequestCustomizer(
                OAuth2AuthorizationRequestCustomizers.withPkce());
        this.requests = requests;
        this.sessions = sessions;
        this.cookies = cookies;
        this.csrf = csrf;
        this.idp = idp;
        this.jdbc = jdbc;
    }

    @GetMapping(LOGIN)
    ResponseEntity<Void> login(
            @RequestParam(defaultValue = "/") String returnTo,
            HttpServletRequest request,
            HttpServletResponse response) {
        String target = inside(returnTo);
        OAuth2AuthorizationRequest started =
                OAuth2AuthorizationRequest.from(
                                resolver.resolve(request, idp.registration().getRegistrationId()))
                        .attributes(a -> a.put(LoginRequests.RETURN_TO, target))
                        .build();
        requests.saveAuthorizationRequest(started, request, response);
        return ResponseEntity.status(HttpStatus.FOUND)
                .location(URI.create(started.getAuthorizationRequestUri()))
                .build();
    }

    /** 벤핏의 세션과 쿠키를 먼저 지운다. 회사 로그인을 끝내지 못해도 되살리지 않고, 실패했다고 알린다. */
    @PostMapping(LOGOUT)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void logout(
            @AuthenticationPrincipal Login login,
            HttpServletRequest request,
            HttpServletResponse response) {
        sessions.delete(login.sessionId());
        cookies.expire(response, Cookies.SESSION);
        csrf.saveToken(null, request, response);
        if (sessions.endsIdpSession()) {
            idp.logout(login.tokens());
        }
    }

    @GetMapping("/api/v1/me")
    Data<Me> me(@AuthenticationPrincipal Login login) {
        var roles = login.user().roles();
        return new Data<>(
                new Me(
                        login.user().empNo(),
                        login.displayName(),
                        Arrays.stream(Role.values()).filter(roles::contains).toList(),
                        roles.contains(Role.REQUESTER) || roles.contains(Role.BUYER)
                                ? List.of("erp.write")
                                : List.of()));
    }

    /** 다른 사이트로 보내는 데 쓰이지 않게 벤핏 안의 경로만 받는다. */
    private static String inside(String returnTo) {
        try {
            URI uri = new URI(returnTo);
            if (!uri.isAbsolute()
                    && uri.getRawAuthority() == null
                    && returnTo.startsWith("/")
                    && !returnTo.startsWith("//")) {
                return uri.toASCIIString();
            }
        } catch (URISyntaxException e) {
            // 아래에서 거절한다
        }
        throw new ApiException(
                ErrorCode.VALIDATION_FAILED, "돌아갈 화면의 주소가 올바르지 않습니다.", List.of("returnTo"));
    }

    record Me(String empNo, String displayName, List<Role> roles, List<String> erpScopes) {}
}
