package com.venfit.backend.auth;

import com.venfit.backend.auth.LoginSessions.Tokens;
import com.venfit.backend.common.ApiException;
import com.venfit.backend.common.ErrorCode;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.Set;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.oauth2.jwt.JwtDecoderFactory;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.CsrfTokenRepository;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.servlet.HandlerExceptionResolver;

@Configuration
@EnableConfigurationProperties(AuthProperties.class)
class SecurityConfig {

    /** 필터도 Spring과 같은 방식으로 주소를 맞춘다. 글자로 비교하면 /%61pi처럼 인코딩한 주소가 빠져나간다. */
    static final RequestMatcher API = PathPatternRequestMatcher.withDefaults().matcher("/api/**");

    private static final Set<String> READ_ONLY = Set.of("GET", "HEAD", "OPTIONS", "TRACE");

    @Bean
    SecurityFilterChain security(
            HttpSecurity http,
            AuthProperties properties,
            Idp idp,
            LoginRequests requests,
            LoginSessions sessions,
            LiveLogins logins,
            Cookies cookies,
            CsrfTokenRepository csrf,
            @Qualifier("handlerExceptionResolver") HandlerExceptionResolver errors)
            throws Exception {
        return http.authorizeHttpRequests(a ->
                        a
                                // 서버 오류를 알리는 내부 이동까지 막으면 500과 404가 401로 바뀐다
                                .dispatcherTypeMatchers(DispatcherType.ERROR)
                                .permitAll()
                                .requestMatchers("/healthz", "/readyz", LoginController.LOGIN)
                                .permitAll()
                                .requestMatchers(API)
                                .authenticated()
                                .anyRequest()
                                .denyAll())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(c -> c.disable())
                .logout(l -> l.disable())
                .csrf(c ->
                        c.spa()
                                .csrfTokenRepository(csrf)
                                .requireCsrfProtectionMatcher(SecurityConfig::needsCsrf))
                .addFilterBefore(new NetworkFilter(properties, errors), CsrfFilter.class)
                .addFilterBefore(new SessionFilter(sessions, logins, errors), CsrfFilter.class)
                .oauth2Login(o ->
                        o.authorizationEndpoint(e ->
                                        e.authorizationRequestResolver(new StartedByController())
                                                .authorizationRequestRepository(requests))
                                .redirectionEndpoint(e -> e.baseUri(LoginController.CALLBACK))
                                .tokenEndpoint(e -> e.accessTokenResponseClient(idp::exchangeCode))
                                .authorizedClientRepository(new RequestOnly())
                                .successHandler((request, response, user) ->
                                        finish(
                                                request,
                                                response,
                                                user,
                                                properties,
                                                sessions,
                                                cookies,
                                                errors))
                                .failureHandler((request, response, e) ->
                                        errors.resolveException(
                                                request, response, null, loginFailed())))
                .exceptionHandling(e ->
                        e.authenticationEntryPoint((request, response, x) ->
                                        errors.resolveException(
                                                request,
                                                response,
                                                null,
                                                new ApiException(
                                                        ErrorCode.AUTH_REQUIRED, "로그인이 필요합니다.")))
                                .accessDeniedHandler((request, response, x) ->
                                        errors.resolveException(
                                                request,
                                                response,
                                                null,
                                                new ApiException(
                                                        ErrorCode.FORBIDDEN,
                                                        "요청을 확인하지 못했습니다. 화면을 새로 고친 뒤 다시 시도해 주세요."))))
                .build();
    }

    /** Swagger를 켰을 때만 그 주소를 연다. 도구 포트는 순서가 앞선 ToolSecurity가 먼저 막는다. */
    @Bean
    @Order(2)
    @ConditionalOnBooleanProperty("springdoc.api-docs.enabled")
    SecurityFilterChain swagger(HttpSecurity http) throws Exception {
        return http.securityMatcher("/v3/api-docs/**", "/swagger-ui/**")
                .authorizeHttpRequests(a -> a.anyRequest().permitAll())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .build();
    }

    @Bean
    ClientRegistrationRepository registrations(Idp idp) {
        return new InMemoryClientRegistrationRepository(idp.registration());
    }

    @Bean
    JwtDecoderFactory<ClientRegistration> idTokens(Idp idp) {
        var decoder = idp.idTokens();
        return registration -> decoder;
    }

    @Bean
    CsrfTokenRepository csrfTokens(Cookies cookies) {
        var repository = CookieCsrfTokenRepository.withHttpOnlyFalse();
        repository.setCookiePath("/");
        repository.setCookieCustomizer(c -> c.secure(cookies.secure).sameSite("Lax"));
        return repository;
    }

    /** 쿠키로 로그인한 요청만 본다. 로그인하지 않았으면 403이 아니라 401을 주어야 한다. */
    private static boolean needsCsrf(HttpServletRequest request) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        return !READ_ONLY.contains(request.getMethod())
                && authentication != null
                && authentication.getPrincipal() instanceof Login;
    }

    private static void finish(
            HttpServletRequest request,
            HttpServletResponse response,
            Authentication authentication,
            AuthProperties properties,
            LoginSessions sessions,
            Cookies cookies,
            HandlerExceptionResolver errors)
            throws IOException {
        String empNo = ((OidcUser) authentication.getPrincipal()).getClaimAsString("empNo");
        var tokens = (Tokens) request.getAttribute(RequestOnly.TOKENS);
        if (empNo == null || empNo.isBlank() || tokens == null) {
            errors.resolveException(request, response, null, loginFailed());
            return;
        }
        String old = Cookies.read(request, Cookies.SESSION);
        if (old != null) {
            sessions.delete(old);
        }
        cookies.write(
                response, Cookies.SESSION, sessions.create(empNo, tokens), Duration.ofSeconds(-1));
        response.sendRedirect(properties.baseUrl() + request.getAttribute(LoginRequests.RETURN_TO));
    }

    private static ApiException loginFailed() {
        return new ApiException(ErrorCode.AUTH_REQUIRED, "로그인하지 못했습니다. 처음부터 다시 로그인해 주세요.");
    }

    /** 로그인은 LoginController만 시작한다. Spring이 따로 여는 로그인 주소를 끈다. */
    private static class StartedByController implements OAuth2AuthorizationRequestResolver {

        @Override
        public OAuth2AuthorizationRequest resolve(HttpServletRequest request) {
            return null;
        }

        @Override
        public OAuth2AuthorizationRequest resolve(
                HttpServletRequest request, String registrationId) {
            return null;
        }
    }

    /** 기본 구현은 토큰을 파드의 메모리(HttpSession)에 둔다. 여기서는 세션 표에 넣을 때까지만 요청에 들고 있는다. */
    private static class RequestOnly implements OAuth2AuthorizedClientRepository {

        static final String TOKENS = Tokens.class.getName();

        @Override
        public <T extends OAuth2AuthorizedClient> T loadAuthorizedClient(
                String id, Authentication principal, HttpServletRequest request) {
            return null;
        }

        @Override
        public void saveAuthorizedClient(
                OAuth2AuthorizedClient client,
                Authentication principal,
                HttpServletRequest request,
                HttpServletResponse response) {
            if (client.getRefreshToken() != null) {
                request.setAttribute(
                        TOKENS,
                        new Tokens(
                                client.getAccessToken().getTokenValue(),
                                client.getRefreshToken().getTokenValue()));
            }
        }

        @Override
        public void removeAuthorizedClient(
                String id,
                Authentication principal,
                HttpServletRequest request,
                HttpServletResponse response) {}
    }
}
